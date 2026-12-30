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
        int threads = android.os.Process.is64Bit() ? 5 : 3;
        ThreadPoolExecutor executor = new ThreadPoolExecutor(threads, threads, 0,
                TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32), r -> {
                    Thread thread = new Thread(r, "json-parse");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.DiscardPolicy());
        OkHttpClient base = OkGoHelper.getDefaultClient();
        OkHttpClient client = (base != null ? base.newBuilder() : new OkHttpClient.Builder())
                .callTimeout(15, TimeUnit.SECONDS)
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
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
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
                    // 首胜不验活会选死地址（真机 EXO/MPV 同址 404）：
                    // 明确 404/410 或 HLS 首分片死才排除，继续收其余候选；
                    // 探活不确定 fail-open，不误杀活赢家。
                    if (isDeadStream(result)) continue;
                    return result;
                }
            }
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

    private static boolean isDeadStream(JSONObject result) {
        try {
            String u = result.optString("url", "").trim();
            String playUrl = result.optString("playUrl", "").trim();
            if (!playUrl.isEmpty() && !u.startsWith("http")) u = playUrl + u;
            if (!u.startsWith("http://") && !u.startsWith("https://")) return false;
            java.util.Map<String,String> h = new java.util.HashMap<>();
            collectHeaders(h, result.opt("header"));
            collectHeaders(h, result.opt("headers"));
            if (!result.optString("ua","").isEmpty()) h.put("User-Agent", result.optString("ua"));
            if (!h.containsKey("User-Agent"))
                h.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
            OkHttpClient c = new OkHttpClient.Builder()
                    .connectTimeout(4, TimeUnit.SECONDS)
                    .readTimeout(4, TimeUnit.SECONDS).build();
            boolean hls = u.toLowerCase().contains(".m3u8");
            Request.Builder b = new Request.Builder().url(u);
            for (java.util.Map.Entry<String,String> e : h.entrySet()) {
                try { b.header(e.getKey(), e.getValue()); } catch (Throwable ignored) {}
            }
            if (hls) b.header("Range", "bytes=0-8191");
            try (Response r = c.newCall(b.build()).execute()) {
                int code = r.code();
                if (code == 404 || code == 410) return true;
                if (!hls || code >= 400) return false;
                String body = r.body() == null ? "" : r.body().string();
                if (!body.contains("#EXTM3U")) return true;
                // 列表活但首分片死同样播不了：验首个非注释行
                for (String line : body.split("\n")) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    String seg = line.startsWith("http") ? line
                            : new java.net.URL(new java.net.URL(u), line).toString();
                    Request.Builder sb = new Request.Builder().url(seg)
                            .header("Range", "bytes=0-1023");
                    for (java.util.Map.Entry<String,String> e : h.entrySet()) {
                        try { sb.header(e.getKey(), e.getValue()); } catch (Throwable ignored) {}
                    }
                    try (Response sr = c.newCall(sb.build()).execute()) {
                        return sr.code() == 404 || sr.code() == 410;
                    } catch (Throwable t) { return false; }
                }
                return false;
            }
        } catch (Throwable t) { return false; }
    }

    private static void collectHeaders(java.util.Map<String,String> out, Object v) {
        try {
            if (v instanceof JSONObject) {
                JSONObject o = (JSONObject) v;
                java.util.Iterator<String> it = o.keys();
                while (it.hasNext()) { String k = it.next(); out.put(k, o.optString(k, "")); }
            } else if (v instanceof String && ((String) v).trim().startsWith("{")) {
                collectHeaders(out, new JSONObject((String) v));
            }
        } catch (Throwable ignored) {}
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
