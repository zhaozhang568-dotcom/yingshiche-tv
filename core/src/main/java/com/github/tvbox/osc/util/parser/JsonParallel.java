package com.github.tvbox.osc.util.parser;

import android.util.Base64;

import com.github.catvod.crawler.SpiderDebug;
import com.github.tvbox.osc.util.BoundedBody;
import com.github.tvbox.osc.util.DefaultConfig;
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
        int threads = android.os.Process.is64Bit() ? 5 : 3;
        ThreadPoolExecutor executor = new ThreadPoolExecutor(threads, threads, 0,
                TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32), r -> {
                    Thread thread = new Thread(r, "json-parse");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.DiscardPolicy());
        OkHttpClient base = OkGoHelper.getDefaultClient();
        OkHttpClient client = (base != null ? base.newBuilder() : new OkHttpClient.Builder())
                .callTimeout(8, TimeUnit.SECONDS)
                .build();
        CompletionService<JSONObject> completion = new ExecutorCompletionService<>(executor);
        List<Future<JSONObject>> futures = new ArrayList<>();
        List<Call> calls = new ArrayList<>();
        try {
            int submitted = 0;
            for (final String jxName : jx.keySet()) {
                if (submitted++ >= 32) break;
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
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            JSONObject shellFallback = null;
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
                // 空壳本地代理（do/vid 动作地址）先记兜底、继续等真地址，
                // 不能第一个非空就取消全部；但也不能无条件丢弃——
                // 壳子 1.6.4 直接收它喂本地 jar 代理，jar 就绪后能播，
                // 咱无条件拒绝就是刷新多少次都播不了（run90）。
                // 全竞速无真地址时回兜底，调用方归一端口喂 proxyLocal。
                if (result != null && result.length() > 0) {
                    if (DefaultConfig.isEmptyShellLocalProxy(
                            result.optString("url", ""))) {
                        if (shellFallback == null) {
                            shellFallback = result;
                            // 空壳快速转嗅探（run95 能播但慢）：空壳到手
                            // 只再给真地址 2.5 秒宽限，不等满竞速截止/
                            // 其余慢解析器，超时回空壳让调用方立刻嗅探。
                            long grace = System.nanoTime()
                                    + TimeUnit.MILLISECONDS.toNanos(2500);
                            if (grace < deadline) deadline = grace;
                        }
                    } else {
                        return result;
                    }
                }
            }
            if (shellFallback != null) return shellFallback;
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
