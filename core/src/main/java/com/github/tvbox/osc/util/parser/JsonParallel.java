package com.github.tvbox.osc.util.parser;

import android.util.Base64;

import com.github.catvod.crawler.SpiderDebug;
import com.github.tvbox.osc.util.BoundedBody;
import com.github.tvbox.osc.util.OkGoHelper;

import org.json.JSONArray;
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

    /** 诊断版：上一轮每候选返回形态（host+path打码、无query/token）。 */
    public static volatile String LAST_DIAG = "";
    /** 播放器当门槛：首个可喂地址先起播，其余候选后台继续收集，
     *  播放器拒绝时上层从这里换下一个，不直接报错/落嗅探。 */
    public static final List<JSONObject> LAST_ALTERNATES =
            java.util.Collections.synchronizedList(new ArrayList<>());

    /** 首个可用结果到达后短窗收集其余候选、按画质评分选最高，
     *  不再先到先得（低码率解析先回来会把后集画质拉低）；
     *  已拿到 4K 级结果或候选全部返回时不等满窗口。 */
    private static final long QUALITY_WINDOW_MS = 2000;
    /** 芒果页首个可用结果后，若 4K 官解还在飞，短窗放宽到
     *  3.5 秒等它回来选最高；官解已返回或失败则立即收窗，不傻等。 */
    private static final long MANGO_OFFICIAL_WINDOW_MS = 3500;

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
        LAST_ALTERNATES.clear();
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
        boolean mango = isMangoPage(url);
        List<String> orderedKeys = new ArrayList<>(jx.keySet());
        if (mango) {
            // 芒果排除超级解析抢先：官解/官方/4K 解析先提交先真跑，
            // 超级解析排最后只作回退，不再抢先回低画质把后集拉低。
            orderedKeys.sort((a, b) -> Integer.compare(
                    parserPriority(b, jx.get(b)), parserPriority(a, jx.get(a))));
        }
        Map<Future<JSONObject>, String> futureKeys = new HashMap<>();
        Set<String> consumedKeys = ConcurrentHashMap.newKeySet();
        JSONObject emptyResult = null;
        List<Call> calls = new ArrayList<>();
        List<String> diagLines = java.util.Collections.synchronizedList(new ArrayList<>());
        boolean[] handedOff = {false};
        Set<String> diagDone = ConcurrentHashMap.newKeySet();
        try {
            int submitIndex = 0;
            for (final String jxName : orderedKeys) {
                final int jxIndex = submitIndex++;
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
                            JSONObject result = null;
                            String diagErr = "";
                            try { result = Utils.jsonParse(url, json); }
                            catch (Throwable e) {
                                diagErr = " 非JSON:" + e.getClass().getSimpleName();
                            }
                            diagLines.add(diagLine(jxName.split("\u0001")[0],
                                    response.code(), json, result, url) + diagErr);
                            diagDone.add(jxName);
                            if (result != null) {
                                result.put("jxFrom",
                                        jxName.split("\u0001")[0]);
                                result.put("jxIndex", jxIndex);
                                result.put("jxPriority",
                                        parserPriority(jxName, parseUrl));
                            }
                            return result;
                        }
                    } catch (Throwable th) {
                        diagLines.add(jxName.split("\u0001")[0]
                                + " 异常:" + th.getClass().getSimpleName());
                        diagDone.add(jxName);
                        return null;
                    } finally {
                        if (call != null) ACTIVE_CALLS.remove(call);
                    }
                });
                futures.add(future);
                futureKeys.put(future, jxName);
                ACTIVE_FUTURES.add(future);
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(50);
            List<JSONObject> candidates = new ArrayList<>();
            long windowEnd = 0;
            int consumed = 0;
            for (int i = 0; i < futures.size(); i++) {
                long limit = candidates.isEmpty() ? deadline
                        : Math.min(deadline, windowEnd);
                long waitMs = TimeUnit.NANOSECONDS.toMillis(limit - System.nanoTime());
                if (waitMs <= 0) break;
                Future<JSONObject> completed = completion.poll(waitMs, TimeUnit.MILLISECONDS);
                if (completed == null) break;
                consumed = i + 1;
                String doneKey = futureKeys.get(completed);
                if (doneKey != null) consumedKeys.add(doneKey);
                JSONObject result = null;
                try {
                    result = completed.get();
                } catch (Throwable th) {
                    SpiderDebug.log(th);
                }
                // 播放器当门槛：非空且不等于页面的地址都算可用候选，
                // 短地址/12360没监听不因长度或TCP直接落嗅探；
                // 首个可用后短窗收集、按画质评分选最高再喂播放器，
                // 其余候选留作替补，播放器拒绝后上层换下一个。
                if (result != null && result.length() > 0) {
                    if (isPlausible(result.optString("url", ""), url)) {
                        if (candidates.isEmpty()) {
                            long windowMs = mango && hasPendingOfficial(
                                    orderedKeys, jx, consumedKeys)
                                    ? MANGO_OFFICIAL_WINDOW_MS
                                    : QUALITY_WINDOW_MS;
                            windowEnd = System.nanoTime()
                                    + TimeUnit.MILLISECONDS.toNanos(windowMs);
                        }
                        candidates.add(result);
                        // 超级解析先回也不收窗；非官解先回 4K 也不抢跑：
                        // 官解还在飞就等短窗，官解 4K 回来立即赢，
                        // 官解失败/超时才用已收集最高，超级只作回退。
                        if (qualityScore(result) >= 2160
                                && (!mango || (!isSuperResult(result)
                                && (isOfficialResult(result)
                                || !hasPendingOfficial(orderedKeys, jx,
                                        consumedKeys))))) break;
                    } else if (emptyResult == null) emptyResult = result;
                }
            }
            if (!candidates.isEmpty()) {
                candidates.sort((a, b) -> compareCandidates(a, b, mango));
                JSONObject winner = candidates.get(0);
                for (int i = 1; i < candidates.size(); i++)
                    LAST_ALTERNATES.add(candidates.get(i));
                LAST_DIAG = buildDiag(jx, diagLines, diagDone,
                        winner.optString("jxFrom", ""));
                handedOff[0] = true;
                collectAlternatesAsync(completion, futures, calls,
                        executor, jx, diagLines, diagDone, url,
                        winner.optString("jxFrom", ""), deadline,
                        futures.size() - consumed);
                return winner;
            }
        } catch (Throwable th) {
            SpiderDebug.log(th);
        } finally {
            if (!handedOff[0]) {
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
        }
        LAST_DIAG = buildDiag(jx, diagLines, diagDone, "");
        if (emptyResult != null) return emptyResult;
        return new JSONObject();
    }



    static boolean isMangoPage(String pageUrl) {
        if (pageUrl == null) return false;
        String u = pageUrl.toLowerCase(java.util.Locale.ROOT);
        return u.contains("mgtv.com") || u.contains("imgo.tv")
                || u.contains("芒果");
    }

    /** 解析器优先级：官解/官方/本机官源代理最高，名字带
     *  4K/2160/原画次之，普通解析为 0，超级解析为负数排最后回退。 */
    static int parserPriority(String name, String parseUrl) {
        String n = name == null ? "" : name.split("\u0001")[0]
                .toLowerCase(java.util.Locale.ROOT);
        if (n.contains("官解") || n.contains("官方")
                || isLoopbackProxy(parseUrl == null ? "" : parseUrl)) return 100;
        if (n.contains("超级")) return -10;
        if (n.contains("4k") || n.contains("2160")
                || n.contains("原画") || n.contains("uhd")) return 80;
        return 0;
    }

    private static boolean hasPendingOfficial(List<String> orderedKeys,
                                              Map<String, String> jx,
                                              Set<String> consumedKeys) {
        for (String key : orderedKeys) {
            if (!consumedKeys.contains(key)
                    && parserPriority(key, jx.get(key)) >= 80) return true;
        }
        return false;
    }

    private static boolean isOfficialResult(JSONObject result) {
        return result != null
                && (isLoopbackProxy(result.optString("url", ""))
                || result.optInt("jxPriority", 0) >= 80);
    }

    private static boolean isSuperResult(JSONObject result) {
        return result != null && (result.optInt("jxPriority", 0) < 0
                || result.optString("jxFrom", "").contains("超级"));
    }

    /** 候选排序：芒果超级解析只作回退，有非超级可用候选时排最后；
     *  非超级之间画质最高优先，同画质官解优先，再按提交顺序。 */
    static int compareCandidates(JSONObject a, JSONObject b, boolean mango) {
        if (mango) {
            int bySuper = Integer.compare(
                    isSuperResult(a) ? 1 : 0, isSuperResult(b) ? 1 : 0);
            if (bySuper != 0) return bySuper;
        }
        int byScore = Integer.compare(qualityScore(b), qualityScore(a));
        if (byScore != 0) return byScore;
        if (mango) {
            int byOfficial = Integer.compare(
                    isOfficialResult(b) ? 1 : 0,
                    isOfficialResult(a) ? 1 : 0);
            if (byOfficial != 0) return byOfficial;
            int byPriority = Integer.compare(b.optInt("jxPriority", 0),
                    a.optInt("jxPriority", 0));
            if (byPriority != 0) return byPriority;
        }
        return Integer.compare(a.optInt("jxIndex", Integer.MAX_VALUE),
                b.optInt("jxIndex", Integer.MAX_VALUE));
    }

    /** 解析结果画质评分（以纵向分辨率档位计，未知为 0）：
     *  本机官源代理按 4K 级、结构化画质字段/档名优先，
     *  地址里带明确档位标记（2160p/1080p 等）也认。 */
    static int qualityScore(JSONObject result) {
        if (result == null) return 0;
        String url = result.optString("url", "");
        if (isLoopbackProxy(url)) return 2160;
        int score = 0;
        score = Math.max(score, scoreValue(result.opt("height")));
        score = Math.max(score, scoreValue(result.opt("resolution")));
        score = Math.max(score, scoreValue(result.opt("quality")));
        score = Math.max(score, scoreValue(result.opt("name")));
        score = Math.max(score, scoreValue(result.opt("label")));
        JSONArray qualities = result.optJSONArray("qualities");
        if (qualities == null) qualities = result.optJSONArray("quality");
        if (qualities != null) {
            for (int i = 0; i < qualities.length(); i++) {
                JSONObject q = qualities.optJSONObject(i);
                if (q != null) {
                    score = Math.max(score, scoreValue(q.opt("height")));
                    score = Math.max(score, scoreValue(q.opt("name")));
                    score = Math.max(score, scoreValue(q.opt("quality")));
                } else {
                    score = Math.max(score, scoreText(qualities.optString(i, "")));
                }
            }
        }
        JSONObject data = result.optJSONObject("data");
        if (data != null && data != result)
            score = Math.max(score, qualityScore(data));
        score = Math.max(score, scoreUrl(url));
        return score;
    }

    private static int scoreValue(Object value) {
        if (value == null) return 0;
        if (value instanceof Number) {
            int n = ((Number) value).intValue();
            return n >= 240 && n <= 4320 ? n : 0;
        }
        return scoreText(String.valueOf(value));
    }

    static int scoreText(String text) {
        if (text == null) return 0;
        String t = text.trim().toLowerCase(java.util.Locale.ROOT);
        if (t.isEmpty()) return 0;
        if (t.contains("2160") || t.contains("4k") || t.contains("uhd")
                || t.contains("超高清") || t.contains("蓝光")
                || t.contains("原画") || t.contains("臻彩")) return 2160;
        if (t.contains("1440") || t.contains("2k") || t.contains("qhd")) return 1440;
        if (t.contains("1080") || t.contains("fhd") || t.contains("超清")) return 1080;
        if (t.contains("720") || t.contains("高清")) return 720;
        if (t.contains("480") || t.contains("标清")) return 480;
        if (t.contains("360") || t.contains("流畅")) return 360;
        if (t.contains("240")) return 240;
        return 0;
    }

    private static int scoreUrl(String url) {
        if (url == null) return 0;
        String u = url.toLowerCase(java.util.Locale.ROOT);
        int[] tiers = {2160, 1440, 1080, 720, 480, 360};
        for (int tier : tiers) {
            String n = String.valueOf(tier);
            if (u.contains(n + "p") || u.contains("/" + n + "/")
                    || u.contains("_" + n + "_") || u.contains("-" + n + "-")
                    || u.contains("=" + n + "&") || u.contains("=" + n + "#"))
                return tier;
        }
        if (u.contains("/4k/") || u.contains("_4k_") || u.contains("-4k-")
                || u.contains("4k.m3u8") || u.contains("4k.mp4")) return 2160;
        return 0;
    }

    static boolean isPlausible(String candidate, String pageUrl) {
        if (candidate == null) return false;
        String u = candidate.trim();
        return !u.isEmpty() && !u.equals(pageUrl);
    }

    /** 首个可喂地址起播后，后台继续收其余候选作替补（不取消请求），
     *  播放器拒绝时换下一个；到截止时间或全部返回后收尾。 */
    private static void collectAlternatesAsync(
            CompletionService<JSONObject> completion,
            List<Future<JSONObject>> futures, List<Call> calls,
            ThreadPoolExecutor executor,
            LinkedHashMap<String, String> jx, List<String> diagLines,
            Set<String> diagDone, String pageUrl, String winner,
            long deadline, int remaining) {
        Thread t = new Thread(() -> {
            try {
                for (int i = 0; i < remaining; i++) {
                    long waitMs = TimeUnit.NANOSECONDS.toMillis(
                            deadline - System.nanoTime());
                    if (waitMs <= 0) break;
                    Future<JSONObject> done = completion.poll(waitMs,
                            TimeUnit.MILLISECONDS);
                    if (done == null) break;
                    JSONObject r = null;
                    try { r = done.get(); } catch (Throwable ignored) {}
                    if (r != null && isPlausible(r.optString("url", ""), pageUrl)) {
                        // 失败回退也按画质/官解排序，不按迟到顺序乱换；
                        // 同地址不重复入替补。
                        synchronized (LAST_ALTERNATES) {
                            String ru = r.optString("url", "").trim();
                            boolean dup = false;
                            for (JSONObject old : LAST_ALTERNATES) {
                                if (ru.equals(old.optString("url", "").trim())) {
                                    dup = true; break;
                                }
                            }
                            if (!dup) {
                                LAST_ALTERNATES.add(r);
                                LAST_ALTERNATES.sort((a, b) ->
                                        compareCandidates(a, b,
                                                isMangoPage(pageUrl)));
                            }
                        }
                    }
                    LAST_DIAG = buildDiag(jx, diagLines, diagDone, winner);
                }
            } catch (Throwable ignored) {
            } finally {
                LAST_DIAG = buildDiag(jx, diagLines, diagDone, winner);
                synchronized (calls) {
                    for (Call call : calls) {
                        call.cancel();
                        ACTIVE_CALLS.remove(call);
                    }
                }
                for (Future<JSONObject> f : futures) {
                    f.cancel(true);
                    ACTIVE_FUTURES.remove(f);
                }
                executor.shutdownNow();
            }
        }, "json-alternates");
        t.setDaemon(true);
        t.start();
    }

    private static String buildDiag(LinkedHashMap<String, String> jx,
                                    List<String> lines, Set<String> done,
                                    String winner) {
        StringBuilder sb = new StringBuilder();
        synchronized (lines) {
            for (String line : lines) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(line);
            }
        }
        for (String name : jx.keySet()) {
            if (!done.contains(name)) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(name.split("\u0001")[0]).append(" 未返回/被取消");
            }
        }
        if (sb.length() > 0) sb.append("\n");
        sb.append("赢家:").append(winner == null || winner.isEmpty()
                ? "无" : winner);
        return sb.toString();
    }

    /** 一候选诊断行：只露返回url的host+path形态（长段打码、去query），
     *  绝不露接口地址、query与token。 */
    private static String diagLine(String name, int http, String json,
                                   JSONObject result, String pageUrl) {
        String rawUrl = "";
        try {
            JSONObject raw = new JSONObject(json == null ? "" : json);
            rawUrl = raw.optString("url", "").trim();
            if (rawUrl.isEmpty()) {
                JSONObject data = raw.optJSONObject("data");
                if (data != null) rawUrl = data.optString("url", "").trim();
            }
        } catch (Throwable ignored) {}
        String u = result == null ? "" : result.optString("url", "").trim();
        String verdict;
        if (u.isEmpty()) verdict = rawUrl.isEmpty() ? "空" : "被判空";
        else if (u.equals(pageUrl)) verdict = "等于页面";
        else if (isLoopbackProxy(u)) verdict = "喂播放器";
        else verdict = u.length() > 40 ? "喂播放器" : "短<=40 喂播放器";
        StringBuilder sb = new StringBuilder();
        sb.append(name).append(" http").append(http).append(" ")
                .append(hostPath(rawUrl.isEmpty() ? u : rawUrl))
                .append(" len=").append((rawUrl.isEmpty() ? u : rawUrl).length());
        if (result != null) {
            sb.append(" parse=").append(result.has("parse")
                            ? String.valueOf(result.optInt("parse", -1)) : "-")
                    .append(" jx=").append(result.has("jx")
                            ? String.valueOf(result.optInt("jx", -1)) : "-");
            String format = result.optString("format", "").trim();
            if (!format.isEmpty() && format.length() <= 12)
                sb.append(" format=").append(format);
            String code = result.optString("code", "").trim();
            if (!code.isEmpty() && code.length() <= 12)
                sb.append(" code=").append(code);
        }
        sb.append(" ").append(verdict);
        return sb.toString();
    }

    public static String hostPath(String u) {
        if (u == null || u.trim().isEmpty()) return "(空)";
        try {
            java.net.URI uri = new java.net.URI(u.trim());
            String host = uri.getHost();
            if (host == null) return "(无host)";
            StringBuilder sb = new StringBuilder(host);
            if (uri.getPort() > 0) sb.append(":").append(uri.getPort());
            String path = uri.getPath();
            if (path != null && !path.isEmpty() && !"/".equals(path)) {
                for (String seg : path.split("/")) {
                    if (seg.isEmpty()) continue;
                    sb.append("/");
                    if (seg.length() > 16) {
                        int dot = seg.lastIndexOf('.');
                        sb.append("***");
                        if (dot > 0 && seg.length() - dot <= 6)
                            sb.append(seg.substring(dot));
                    } else sb.append(seg);
                }
            }
            return sb.toString();
        } catch (Throwable e) { return "(形态异常)"; }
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

    public static boolean isLoopbackProxy(String u) {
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
