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
import java.util.Map;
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
        return parse(jx, url, null);
    }

    /** reqHeadersByName：解析器 ext 头直取（照默影视 ext.header 优先、
     *  为空上层已用源头兜底），不再只靠 cat_ext 塞进 URL 提取——
     *  解析地址没 "?" 时 mixUrl 会把 ext 整个丢掉，4K 带残缺头请求。 */
    public static JSONObject parse(LinkedHashMap<String, String> jx, String url,
                                   Map<String, Map<String, String>> reqHeadersByName) {
        if (jx == null || jx.isEmpty() || url == null) return new JSONObject();
        int threads = android.os.Process.is64Bit() ? 5 : 4;
        ThreadPoolExecutor executor = new ThreadPoolExecutor(threads, threads, 0,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.max(32, jx.size())), r -> {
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
        JSONObject emptyResult = null;
        List<Call> calls = new ArrayList<>();
        try {
            for (final String jxName : jx.keySet()) {
                final String parseUrl = jx.get(jxName);
                Future<JSONObject> future = completion.submit(() -> {
                    Call call = null;
                    try {
                        HashMap<String, String> reqHeaders = getReqHeader(parseUrl);
                        String realUrl = reqHeaders.remove("url");
                        Map<String, String> direct = reqHeadersByName == null
                                ? null : reqHeadersByName.get(jxName);
                        if (direct != null && !direct.isEmpty()) {
                            reqHeaders.clear();
                            reqHeaders.putAll(direct);
                        }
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
                            if (result != null) result.put("jxFrom",
                                    jxName.split("\u0001")[0]);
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
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(50);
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
                // 赢家收紧（照默影视）：空、等于页面、短垃圾地址都不赢，
                // 继续等别的候选，不让垃圾抢赢取消真正的 4K。
                // 本机 /proxy 空壳（如 12360）例外认长度，但要 TCP 就绪。
                if (result != null && result.length() > 0) {
                    if (isWinner(result.optString("url", ""), url))
                        return result;
                    if (emptyResult == null) emptyResult = result;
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
        if (emptyResult != null) return emptyResult;
        return new JSONObject();
    }

    /** 赢家判定：url 长度 >40（默影视口径）且不等于页面地址；
     *  本机 /proxy 空壳地址可短于 40，但端口必须 TCP 就绪，
     *  没监听的 12360 不赢、换别的候选，不烧地址（只连不发 HTTP）。 */
    static boolean isWinner(String candidate, String pageUrl) {
        if (candidate == null) return false;
        String u = candidate.trim();
        if (u.isEmpty() || u.equals(pageUrl)) return false;
        if (isLoopbackProxy(u)) return tcpReady(u);
        return u.length() > 40;
    }

    static boolean isLoopbackProxy(String u) {
        try {
            java.net.URI uri = new java.net.URI(u);
            String host = uri.getHost();
            boolean loopback = "127.0.0.1".equals(host)
                    || "localhost".equalsIgnoreCase(host)
                    || "::1".equals(host) || "[::1]".equalsIgnoreCase(host);
            String path = uri.getPath();
            return loopback && path != null
                    && (path.endsWith("/proxy") || path.contains("/proxy/"));
        } catch (Throwable e) { return false; }
    }

    static boolean tcpReady(String u) {
        try {
            java.net.URI uri = new java.net.URI(u);
            String host = uri.getHost();
            int port = uri.getPort();
            if (host == null || port <= 0) return false;
            for (int i = 0; i < 3; i++) {
                try (java.net.Socket socket = new java.net.Socket()) {
                    socket.connect(new java.net.InetSocketAddress(host, port), 1200);
                    return true;
                } catch (Throwable e) {
                    if (i < 2) Thread.sleep(400);
                }
            }
        } catch (Throwable ignored) {}
        return false;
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
