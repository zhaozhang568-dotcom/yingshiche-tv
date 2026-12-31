package com.github.tvbox.osc.util.parser;

import android.util.Base64;

import com.github.catvod.crawler.SpiderDebug;
import com.github.tvbox.osc.util.BoundedBody;
import com.github.tvbox.osc.util.OkGoHelper;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Headers;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 并发解析，直到获得第一个结果。
 * 每次 parse 用自己的客户端/线程池/任务表，不再静态共享互相覆盖；
 * cancelTasks 通过活跃请求登记表取消全部在飞请求。
 */
public class JsonParallel {

    private static final Set<Call> ACTIVE_CALLS = ConcurrentHashMap.newKeySet();
    private static final Set<Future<?>> ACTIVE_FUTURES = ConcurrentHashMap.newKeySet();

    public static JSONObject parse(LinkedHashMap<String, String> jx, String url) {
        if (jx == null || jx.isEmpty() || url == null) return new JSONObject();
        // 公平调度：旧版 32 位只有 3 线程、总截止 35 秒，前几个
        // 挂满时排队候选只剩约 5 秒，名单再长也只试了头几个。
        // 网络线程便宜，32/64 位都开 8 条；队列按候选数开，
        // 不再提交上限 32 把后面的候选直接丢掉。
        int threads = 8;
        ThreadPoolExecutor executor = new ThreadPoolExecutor(threads, threads, 0,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(64, jx.size())), r -> {
                    Thread thread = new Thread(r, "json-parse");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.DiscardPolicy());
        OkHttpClient base = OkGoHelper.getDefaultClient();
        OkHttpClient client = (base != null ? base.newBuilder() : new OkHttpClient.Builder())
                .callTimeout(30, TimeUnit.SECONDS)
                .build();
        CompletionService<JSONObject> completion = new ExecutorCompletionService<>(executor);
        List<Future<JSONObject>> futures = new ArrayList<>();
        List<Call> calls = new ArrayList<>();
        try {
            int submitted = 0;
            for (final String jxName : jx.keySet()) {
                submitted++;
                final String parseUrl = jx.get(jxName);
                Future<JSONObject> future = completion.submit(() -> {
                    Call call = null;
                    try {
                        HashMap<String, String> reqHeaders = getReqHeader(parseUrl);
                        String realUrl = reqHeaders.remove("url");
                        Request request = new Request.Builder()
                                .url(realUrl + url)
                                .headers(Headers.of(reqHeaders))
                                .tag("ParseTag")
                                .build();
                        call = client.newCall(request);
                        synchronized (calls) { calls.add(call); }
                        ACTIVE_CALLS.add(call);
                        try (Response response = call.execute()) {
                            String json = response.body() == null ? ""
                                    : BoundedBody.string(response.body());
                            JSONObject result = Utils.jsonParse(url, json);
                            if (result != null) result.put("jxFrom", jxName);
                            return result;
                        }
                    } catch (Throwable th) {
                        return null;
                    } finally {
                        if (call != null) ACTIVE_CALLS.remove(call);
                    }
                });
                futures.add(future);
                ACTIVE_FUTURES.add(future);
            }
            // 总截止按批放宽：每多一批排队候选多给 20 秒，
            // 让排在后面的候选真跑到（单请求 callTimeout 30 秒
            // 封顶，挂死的不会无限拖）。上限 150 秒防无界等。
            int batches = Math.max(1, (submitted + threads - 1) / threads);
            long deadlineSec = Math.min(150L, 35L + (batches - 1) * 20L);
            long deadline = System.nanoTime()
                    + TimeUnit.SECONDS.toNanos(deadlineSec);
            // 空响应（url 为空但带候选名/msg）不是赢家：先记下第一条，
            // 继续等别的候选；全空才把空响应回上层同候选重试，
            // 不让一条空响应堵死整轮、也不把候选名丢掉。
            JSONObject emptyResult = null;
            for (int i = 0; i < futures.size(); i++) {
                long waitMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (waitMs <= 0) break;
                Future<JSONObject> completed = completion.poll(waitMs, TimeUnit.MILLISECONDS);
                if (completed == null) break;
                JSONObject result = null;
                try {
                    result = completed.get();
                } catch (Throwable th) {
                    SpiderDebug.log(th);
                }
                if (result != null && result.length() > 0) {
                    if (!result.optString("url", "").trim().isEmpty())
                        return result;
                    if (emptyResult == null) emptyResult = result;
                }
            }
            if (emptyResult != null) return emptyResult;
        } catch (Throwable th) {
            SpiderDebug.log(th);
        } finally {
            synchronized (calls) {
                for (Call call : calls) {
                    call.cancel();
                    ACTIVE_CALLS.remove(call);
                }
            }
            for (Future<JSONObject> future : futures) {
                future.cancel(true);
                ACTIVE_FUTURES.remove(future);
            }
            executor.shutdownNow();
        }
        return new JSONObject();
    }

    public static void cancelTasks() {
        for (Call call : ACTIVE_CALLS) call.cancel();
        for (Future<?> future : ACTIVE_FUTURES) future.cancel(true);
    }

    public static HashMap<String, String> getReqHeader(String url) {
        HashMap<String, String> reqHeaders = new HashMap<>();
        reqHeaders.put("url", url);
        if (url != null && url.contains("cat_ext")) {
            try {
                int start = url.indexOf("cat_ext=");
                int end = url.indexOf("&", start);
                if (end < 0) end = url.length();
                String ext = url.substring(start + 8, end);
                ext = new String(Base64.decode(ext, Base64.DEFAULT | Base64.URL_SAFE | Base64.NO_WRAP));
                String newUrl = end < url.length()
                        ? url.substring(0, start) + url.substring(end + 1)
                        : url.substring(0, start);
                JSONObject jsonObject = new JSONObject(ext);
                if (jsonObject.has("header")) {
                    JSONObject headerJson = jsonObject.optJSONObject("header");
                    if (headerJson != null) {
                        Iterator<String> keys = headerJson.keys();
                        while (keys.hasNext()) {
                            String key = keys.next();
                            reqHeaders.put(key, headerJson.optString(key, ""));
                        }
                    }
                }
                reqHeaders.put("url", newUrl);
            } catch (Throwable th) {
                SpiderDebug.log(th);
            }
        }
        return reqHeaders;
    }
}
