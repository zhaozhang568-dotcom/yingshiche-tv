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
        return parse(jx, url, null, 15);
    }

    /**
     * JSON 解析执行：jx 一条单发、多条竞速首胜。请求带源 headers
     * 一份（解析器 cat_ext 自带 header 同名覆盖）；危险头不带。
     * 成功判定 url 长度大于 40 且不等于页面地址，本地 proxy
     * 短地址例外。超时：普通 15 秒、超级竞速 90 秒（调用方给）。
     */
    public static JSONObject parse(LinkedHashMap<String, String> jx, String url,
                                   java.util.Map<String, String> sourceHeaders,
                                   int timeoutSec) {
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
                .callTimeout(timeoutSec, TimeUnit.SECONDS)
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
                        HashMap<String, String> reqHeaders = new HashMap<>();
                        if (sourceHeaders != null) {
                            for (java.util.Map.Entry<String, String> e
                                    : sourceHeaders.entrySet()) {
                                if (e.getKey() == null || e.getValue() == null)
                                    continue;
                                String lower = e.getKey().trim()
                                        .toLowerCase(java.util.Locale.ROOT);
                                if (lower.equals("host")
                                        || lower.equals("content-length")
                                        || lower.equals("connection")
                                        || lower.equals("range")
                                        || lower.equals("tvbox-format"))
                                    continue;
                                reqHeaders.put(e.getKey().trim(),
                                        e.getValue().trim());
                            }
                        }
                        HashMap<String, String> extHeaders = getReqHeader(parseUrl);
                        String realUrl = extHeaders.remove("url");
                        reqHeaders.putAll(extHeaders);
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
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec);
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
                // 首胜判定：url 长度大于 40 且不等于页面地址才算成功，
                // 本地 proxy 短地址例外；自带 parse/jx 的结果也算成功
                // （上层转网页解析），不挡后面解析器的真地址。
                if (result != null && result.length() > 0) {
                    String winUrl = result.optString("url", "");
                    String winFull = result.optString("playUrl", "") + winUrl;
                    if (!winUrl.equals(url) && (winFull.length() > 40
                            || isLocalProxy(winFull)
                            || result.optInt("parse", 0) == 1
                            || result.optInt("jx", 0) == 1))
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

    private static boolean isLocalProxy(String url) {
        if (url == null) return false;
        if (url.startsWith("proxy://")) return true;
        try {
            java.net.URI uri = new java.net.URI(url);
            String host = uri.getHost();
            if (!"127.0.0.1".equals(host)
                    && !"localhost".equalsIgnoreCase(host == null ? "" : host))
                return false;
            String path = uri.getPath() == null ? "" : uri.getPath();
            return path.equals("/proxy") || path.startsWith("/proxy/");
        } catch (Throwable e) { return false; }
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
