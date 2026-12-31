package com.feiplay.nativeui;

import android.app.Activity;
import android.os.Handler;
import android.text.TextUtils;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.ParseBean;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.parser.JsonParallel;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;

/**
 * 共用播放解析入口（照上游 2.0.0 一套解析多处共用）：
 * 点播详情 / TMDB 详情（经详情页）/ 短剧 / 下一集预载都走这里——
 * 请求头合并（对象 / 对象数组 / JSON 字符串，header 与 headers 两处都认）
 * -> 画质列表（qualities 数组 + url 成对数组，按记忆画质名选档）
 * -> 外挂字幕 / 源自带弹幕 -> 网页地址走 JSON 解析 -> 网页嗅探 -> 直连兜底。
 * 每次请求一个独立 Token：取消只取消自己这一轮（嗅探会话单独摘），
 * 旧结果回来先核 Token，取消了就丢弃，不盖新集、不串别的请求。
 */
final class PlayResolve {

    private PlayResolve() {}

    /** JSON 解析共用线程池封顶：旧版每次解析 new 一个线程，
     *  详情+预载+换源+短剧叠起来线程无上限（32 位栈内存金贵），
     *  取消也停不掉已起的线程。池满直接回失败走嗅探/直连兜底。 */
    private static final java.util.concurrent.ExecutorService PARSE_POOL =
            new java.util.concurrent.ThreadPoolExecutor(
                    Ui.lite32() ? 2 : 4, Ui.lite32() ? 2 : 4,
                    30, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(
                            Ui.lite32() ? 8 : 16),
                    r -> {
                        Thread t = new Thread(r, "json-parse");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    /** 一次解析请求的独立取消令牌。 */
    static final class Token {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile Runnable cancelAction;

        boolean cancelled() { return cancelled.get(); }

        void setCancelAction(Runnable action) {
            cancelAction = action;
            if (cancelled.get() && action != null) {
                try { action.run(); } catch (Throwable ignored) {}
            }
        }

        void cancel() {
            if (!cancelled.compareAndSet(false, true)) return;
            Runnable action = cancelAction;
            if (action != null) {
                try { action.run(); } catch (Throwable ignored) {}
            }
        }
    }

    /** 交付失败过的解析候选（解析器名）：同集重解析时排除，
     *  不再同一赢家循环。10 分钟过期，手动刷新后自然恢复。 */
    private static final Map<String, Long> FAILED_CANDIDATES =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static String candidateKey(String sourceKey, String pageUrl,
                                       String flag) {
        return (sourceKey == null ? "" : sourceKey) + "\n"
                + (flag == null ? "" : flag) + "\n"
                + (pageUrl == null ? "" : pageUrl);
    }

    static void markFailedCandidate(String sourceKey, String pageUrl,
                                    String flag, String name) {
        if (TextUtils.isEmpty(name) || TextUtils.isEmpty(pageUrl)) return;
        FAILED_CANDIDATES.put(candidateKey(sourceKey, pageUrl, flag)
                + "\n" + name.trim(), System.currentTimeMillis());
    }

    private static java.util.Set<String> excludedCandidates(String key) {
        java.util.Set<String> out = new java.util.HashSet<>();
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> e : FAILED_CANDIDATES.entrySet()) {
            if (now - e.getValue() > 10 * 60_000L) {
                FAILED_CANDIDATES.remove(e.getKey());
            } else if (e.getKey().startsWith(key + "\n")) {
                out.add(e.getKey().substring(key.length() + 1));
            }
        }
        return out;
    }

    /** 最近一次交付成功的解析候选（按站源）：播放器出错重解析时
     *  把它排除，换下一候选，不再同一赢家循环。 */
    private static final Map<String, String[]> LAST_CANDIDATE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 手动刷新清失败排除：用户亲手按刷新就是要再调用一遍，
     *  不许上一轮的排除名单把默认/4K 解析关在门外刷几次都不行。 */
    static void clearFailedCandidates() {
        FAILED_CANDIDATES.clear();
    }

    private static void rememberCandidate(String sourceKey, String pageUrl,
                                          String flag, String name) {
        rememberCandidate(sourceKey, pageUrl, flag, name, false);
    }

    private static void rememberCandidate(String sourceKey, String pageUrl,
                                          String flag, String name,
                                          boolean deterministic) {
        if (TextUtils.isEmpty(name)) return;
        LAST_CANDIDATE.put(sourceKey == null ? "" : sourceKey,
                new String[]{candidateKey(sourceKey, pageUrl, flag),
                        name.trim(), deterministic ? "1" : "0"});
    }

    static void markLastCandidateFailed(String sourceKey) {
        String[] last = LAST_CANDIDATE.get(sourceKey == null ? "" : sourceKey);
        if (last == null) return;
        // 官源确定性候选（默认/4K）播放出错不黑名单 10 分钟：
        // 重解析同候选拿新地址重试，地址过期/空响应靠重试救，
        // 关小黑屋只会让刷新几次都调用不到它、被迫落通用嗅探。
        if (last.length > 2 && "1".equals(last[2])) return;
        FAILED_CANDIDATES.put(last[0] + "\n" + last[1],
                System.currentTimeMillis());
    }

    /** 本机 /proxy（如 JAR 12360 空壳）：是 jar 代理的播放地址，
     *  不是解析网页，绝不能送网页嗅探（嗅探排除主框架入口、
     *  又排除 .ts 分片，清单当网页必嗅不到）。 */
    static boolean isLoopbackProxy(String url) {
        if (TextUtils.isEmpty(url)) return false;
        try {
            URI uri = new URI(normalizeUrl(url));
            String host = uri.getHost();
            boolean loopback = "127.0.0.1".equals(host)
                    || "localhost".equalsIgnoreCase(host)
                    || "::1".equals(host) || "[::1]".equalsIgnoreCase(host);
            String path = uri.getPath();
            return loopback && path != null
                    && (path.endsWith("/proxy") || path.contains("/proxy/"));
        } catch (Throwable e) { return false; }
    }

    /** 别家本机代理（非本壳 9978，如 12360）：回的是 HLS 清单/重定向，
     *  无 format 提示时给 EXO 补 HLS 类型判定，免得按 Progressive
     *  吃清单出错 0；已有 format 原样尊重，不覆盖。 */
    static void applyLoopbackProxyFormat(String url,
                                         Map<String, String> headers) {
        if (headers == null || !isLoopbackProxy(url)) return;
        try {
            if (new URI(normalizeUrl(url)).getPort()
                    == com.github.tvbox.osc.server.RemoteServer.serverPort)
                return;
        } catch (Throwable e) { return; }
        if (!hasHeader(headers, "TVBox-Format"))
            headers.put("TVBox-Format", "hls");
    }

    /** 可直喂 EXO 的地址形态：本机 /proxy 空壳、媒体扩展名直链、
     *  或原始 JSON 明示 format。带 parse/jx 标志也不进二段嗅探。 */
    static boolean isDirectDeliverable(JSONObject raw, String url) {
        if (TextUtils.isEmpty(url)) return false;
        String u = normalizeUrl(url);
        if (isLoopbackProxy(u) || hasMediaExtension(u)) return true;
        if (raw != null && !raw.optString("format", "").trim().isEmpty())
            return true;
        return raw != null && hasHeader(headers(raw), "TVBox-Format");
    }

    static boolean isSecondStage(JSONObject raw, String url) {
        // 形态豁免优先：12360 空壳/媒体直链/format 明示直喂 EXO，
        // 只对真解析网页做二段嗅探。
        if (isDirectDeliverable(raw, url)) return false;
        if (raw != null && (raw.optInt("parse", 0) == 1
                || raw.optInt("jx", 0) == 1)) return true;
        return url != null && url.startsWith("video://");
    }

    static final class Quality {
        final String name;
        final String url;
        final Map<String, String> headers;

        Quality(String name, String url, Map<String, String> headers) {
            this.name = name;
            this.url = url;
            this.headers = headers == null ? new HashMap<>() : headers;
        }
    }

    /** 解析结果：起播地址+请求头、整份画质清单、选中档、外挂字幕、源弹幕、
     *  解析来自（解析器名，直连/裸页面嗅探为空，起播时提示用）。 */
    static final class Resolved {
        String url = "";
        String from = "";
        Map<String, String> headers = new HashMap<>();
        final List<Quality> qualities = new ArrayList<>();
        int qualityIndex = 0;
        final List<String[]> subs = new ArrayList<>();
        String danmakuUrl = "";
    }

    interface Callback {
        /** 成功：resolved.url 非空。失败：resolved 为 null，error 是给用户看的原因，
         *  webPage=true 表示网页嗅探没找到（不是直连地址问题）。主线程回调。 */
        void onDone(Resolved resolved, String error, boolean webPage);
    }

    interface StageListener {
        /** 阶段提示（正在网页解析/嗅探），调用方刷状态行；可为 null。 */
        void onStage(String stage);
    }

    // ------------------------------------------------------------ 请求头

    /**
     * 请求头合并（照上游）：header 与 headers 两处都读、后者覆盖同名；
     * 每处认三种写法——对象 {"Referer":"…"}、对象数组 [{"Referer":"…"},…]
     * （也认 {"name":"Referer","value":"…"} 与 ["Referer","…"] 成对、
     * "Referer: …" 字符串行）、JSON 字符串（对象串或数组串）。
     * 旧版只认对象与对象串，数组写法整份丢弃，带防盗链头的源直接 403。
     */
    static Map<String, String> headers(JSONObject result) {
        Map<String, String> out = new LinkedHashMap<>();
        if (result == null) return out;
        mergeHeaderValue(out, result.opt("header"));
        mergeHeaderValue(out, result.opt("headers"));
        // 顶层散字段也认（照上游 resultHeaders）：ua/referer/cookie/format
        Iterator<String> keys = result.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (key.equalsIgnoreCase("ua") || key.equalsIgnoreCase("user-agent")
                    || key.equalsIgnoreCase("userAgent")) {
                putHeader(out, "User-Agent", result.optString(key));
            } else if (key.equalsIgnoreCase("referer")) {
                putHeader(out, "Referer", result.optString(key));
            } else if (key.equalsIgnoreCase("cookie")) {
                putHeader(out, "Cookie", result.optString(key));
            }
        }
        putHeader(out, "TVBox-Format", result.optString("format"));
        return out;
    }

    static void mergeHeaderValue(Map<String, String> out, Object value) {
        if (value == null || value == JSONObject.NULL) return;
        if (value instanceof JSONObject) {
            JSONObject obj = (JSONObject) value;
            // 单对写法 {"name":"Referer","value":"…"} / {"key":…,"value":…}
            String pairName = obj.optString("name", obj.optString("key", "")).trim();
            if (!pairName.isEmpty() && obj.has("value") && obj.length() <= 3) {
                putHeader(out, pairName, obj.optString("value", ""));
                return;
            }
            Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                Object v = obj.opt(k);
                if (v instanceof JSONObject || v instanceof JSONArray) {
                    mergeHeaderValue(out, v);
                } else if (v != null && v != JSONObject.NULL) {
                    putHeader(out, k, String.valueOf(v));
                }
            }
            return;
        }
        if (value instanceof JSONArray) {
            JSONArray arr = (JSONArray) value;
            // 成对写法 ["Referer","https://…"]：两项且都是字符串、首项像头名
            if (arr.length() == 2 && arr.opt(0) instanceof String
                    && arr.opt(1) instanceof String
                    && isHeaderName(arr.optString(0))) {
                putHeader(out, arr.optString(0), arr.optString(1));
                return;
            }
            for (int i = 0; i < arr.length(); i++) mergeHeaderValue(out, arr.opt(i));
            return;
        }
        if (value instanceof String) {
            String s = ((String) value).trim();
            if (s.isEmpty()) return;
            if (s.startsWith("{")) {
                try { mergeHeaderValue(out, new JSONObject(s)); return; }
                catch (Throwable ignored) {}
            } else if (s.startsWith("[")) {
                try { mergeHeaderValue(out, new JSONArray(s)); return; }
                catch (Throwable ignored) {}
            }
            // 纯文本行写法："Referer: https://…\nUser-Agent: …"
            for (String line : s.split("\\r?\\n")) {
                int colon = line.indexOf(':');
                if (colon > 0 && isHeaderName(line.substring(0, colon).trim())) {
                    putHeader(out, line.substring(0, colon).trim(),
                            line.substring(colon + 1).trim());
                }
            }
        }
    }

    private static boolean isHeaderName(String s) {
        if (s == null) return false;
        String t = s.trim();
        return !t.isEmpty() && t.length() <= 64
                && t.matches("[A-Za-z0-9!#$%&'*+\\-.^_`|~]+");
    }

    private static void putHeader(Map<String, String> out, String name, String value) {
        if (name == null || value == null) return;
        String k = name.trim();
        String v = value.trim();
        if (k.isEmpty() || v.isEmpty() || "null".equalsIgnoreCase(v)) return;
        // 同名不同大小写只留一份，后写的覆盖（headers 覆盖 header）
        String existing = null;
        for (String key : out.keySet()) {
            if (key.equalsIgnoreCase(k)) { existing = key; break; }
        }
        if (existing != null && !existing.equals(k)) out.remove(existing);
        out.put(k, v);
    }

    // ------------------------------------------------------------ 画质/字幕/弹幕

    /**
     * 画质清单：qualities/quality 对象数组（每档可带自己的请求头）+
     * url 成对数组 ["高清","地址","标清","地址"]。同名同址去重。
     * 只有一档时也返回这一档，调用方按 size 判断要不要显画质面板。
     */
    static List<Quality> qualities(JSONObject result, Map<String, String> mainHeaders) {
        List<Quality> out = new ArrayList<>();
        if (result == null) return out;
        JSONArray arr = result.optJSONArray("qualities");
        if (arr == null) arr = result.optJSONArray("quality");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject q = arr.optJSONObject(i);
                if (q == null) continue;
                String name = q.optString("name", q.optString("quality", "")).trim();
                String url = q.optString("url", "").trim();
                if (name.isEmpty() || url.isEmpty()) continue;
                Map<String, String> h = headers(q);
                if (h.isEmpty()) h = mainHeaders;
                addQuality(out, name, url, h);
            }
        }
        String raw = result.optString("url", "").trim();
        if (raw.startsWith("[") && raw.endsWith("]")) {
            try {
                JSONArray paired = new JSONArray(raw);
                List<Quality> items = new ArrayList<>();
                for (int i = 0; i + 1 < paired.length(); i += 2) {
                    String name = paired.optString(i, "").trim();
                    String url = paired.optString(i + 1, "").trim();
                    if (!name.isEmpty() && !url.isEmpty())
                        items.add(new Quality(name, url, mainHeaders));
                }
                // 成对数组至少两档才算多画质（照详情旧口径，单对不冒充多档）
                if (paired.length() >= 4 && paired.length() % 2 == 0
                        && items.size() > 1) {
                    for (Quality q : items) addQuality(out, q.name, q.url, q.headers);
                }
            } catch (Throwable ignored) {}
        }
        return out;
    }

    private static void addQuality(List<Quality> out, String name, String url,
                                   Map<String, String> headers) {
        url = normalizeUrl(url);
        for (Quality q : out) {
            if (q.name.equals(name) && q.url.equals(url)) return;
        }
        out.add(new Quality(name, url, headers));
    }

    /** 按记忆的画质名选档（照上游带画质名走）：同名命中用它，找不到回第一档。 */
    static int qualityIndexForName(List<Quality> qualities, String wantName) {
        if (qualities == null || qualities.isEmpty()) return 0;
        if (wantName != null && !wantName.trim().isEmpty()) {
            String want = wantName.trim();
            for (int i = 0; i < qualities.size(); i++) {
                if (want.equalsIgnoreCase(qualities.get(i).name.trim())) return i;
            }
        }
        return 0;
    }

    /** 外挂字幕（subtitle/subtitles/subs/subt，字符串/对象/数组都认）。 */
    static List<String[]> subs(JSONObject result) {
        List<String[]> out = new ArrayList<>();
        if (result == null) return out;
        String[] keys = {"subtitle", "subtitles", "subs", "subt"};
        for (String key : keys) collectSubs(result.opt(key), out);
        java.util.Set<String> seen = new java.util.HashSet<>();
        out.removeIf(sub -> !seen.add(sub[1]));
        return out;
    }

    private static void collectSubs(Object value, List<String[]> subs) {
        if (value instanceof JSONArray) {
            JSONArray arr = (JSONArray) value;
            for (int i = 0; i < arr.length(); i++) collectSubs(arr.opt(i), subs);
            return;
        }
        String url = null, label = "";
        if (value instanceof String) {
            url = ((String) value).trim();
        } else if (value instanceof JSONObject) {
            JSONObject o = (JSONObject) value;
            url = o.optString("url", "").trim();
            String[] labelKeys = {"name", "label", "title", "lang", "language"};
            for (String k : labelKeys) {
                label = o.optString(k, "").trim();
                if (!label.isEmpty()) break;
            }
        }
        if (url == null || url.isEmpty() || url.equals("null")) return;
        if (label.isEmpty()) label = "字幕" + (subs.size() + 1);
        subs.add(new String[]{label, url});
    }

    /** 源自带弹幕地址（danmaku/danmu，含 extra 里嵌的；字符串/对象/数组）。 */
    static String danmakuUrl(JSONObject result) {
        if (result == null) return "";
        String url = danmakuValue(result.opt("danmaku"));
        if (TextUtils.isEmpty(url)) url = danmakuValue(result.opt("danmu"));
        if (TextUtils.isEmpty(url)) {
            JSONObject extra = result.optJSONObject("extra");
            if (extra != null) {
                url = danmakuValue(extra.opt("danmaku"));
                if (TextUtils.isEmpty(url)) url = danmakuValue(extra.opt("danmu"));
            }
        }
        return url == null ? "" : url.trim();
    }

    private static String danmakuValue(Object v) {
        if (v instanceof String) return (String) v;
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            String url = o.optString("url", "");
            return TextUtils.isEmpty(url) ? o.optString("api", "") : url;
        }
        if (v instanceof JSONArray) {
            JSONArray arr = (JSONArray) v;
            for (int i = 0; i < arr.length(); i++) {
                String url = danmakuValue(arr.opt(i));
                if (!TextUtils.isEmpty(url)) return url;
            }
        }
        return "";
    }

    // ------------------------------------------------------------ 地址判定

    /** url 可能是 ["清晰度","地址",...] 数组串或 {"url":…} 对象串，取真地址。 */
    static String pickPlayUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("{")) {
            try {
                JSONObject obj = new JSONObject(s);
                String u = obj.optString("url", obj.optString("playUrl", ""));
                if (!u.isEmpty()) return pickPlayUrl(u);
            } catch (Throwable ignored) {}
            return "";
        }
        if (!s.startsWith("[")) return s;
        try {
            JSONArray array = new JSONArray(s);
            for (int i = 0; i < array.length(); i++) {
                String item = array.optString(i, "");
                if (item.startsWith("http://") || item.startsWith("https://")
                        || item.startsWith("rtsp://") || item.startsWith("rtmp://"))
                    return item;
            }
        } catch (Throwable ignored) {}
        return "";
    }

    static boolean isWebPage(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.ROOT);
        int q = u.indexOf('?');
        String path = q >= 0 ? u.substring(0, q) : u;
        return path.endsWith(".html") || path.endsWith(".htm") || path.endsWith(".php")
                || path.endsWith(".asp") || path.endsWith(".aspx") || path.endsWith(".jsp");
    }

    static boolean isDirectVideo(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.ROOT);
        return u.contains(".m3u8") || u.contains(".mp4") || u.contains(".mkv")
                || u.contains(".flv") || u.contains(".ts") || u.contains(".mpd")
                || u.startsWith("rtsp://") || u.startsWith("rtmp://");
    }

    /** 地址归一（照原版 normalizeUrl）：video:// 剥前缀、// 补 https、proxy:// 换本机代理。 */
    static String normalizeUrl(String raw) {
        String url = raw == null ? "" : raw.trim();
        if (url.startsWith("video://")) url = url.substring(8);
        if (url.startsWith("//")) url = "https:" + url;
        // 只把 proxy:// 换成本壳代理；本机 /proxy（如 12360）原样保留
        url = DefaultConfig.checkReplaceProxy(url);
        return url;
    }

    private static final java.util.Set<String> MEDIA_EXT = new java.util.HashSet<>(
            java.util.Arrays.asList("m3u8", "mpd", "mp4", "m4v", "webm", "flv",
                    "avi", "mkv", "mov", "rm", "rmvb", "wmv", "mpg", "mpeg",
                    "mp3", "m4a", "aac", "ogg", "wav", "flac"));

    /** 路径扩展名是媒体才算直链（照原版 hasMediaExtension，不看参数里嵌的扩展名）。 */
    static boolean hasMediaExtension(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String u = url.trim();
        if (u.regionMatches(true, 0, "rtmp://", 0, 7)
                || u.regionMatches(true, 0, "rtmps://", 0, 8)) return true;
        try {
            String path = new java.net.URI(u).getPath();
            if (path == null) return false;
            int slash = path.lastIndexOf('/');
            int dot = path.lastIndexOf('.');
            if (dot <= slash) return false;
            return MEDIA_EXT.contains(path.substring(dot + 1).toLowerCase(Locale.ROOT));
        } catch (Throwable e) { return false; }
    }

    /**
     * 是否需解析（照原版 MobilePlayResolver 判定顺序）：parse 明确给了按它；
     * 没给时 playUrl 为空且地址是媒体扩展名/proxy 才直连，其余默认解析；
     * jx=1 或 flag 在接口 VIP 解析列表里走解析；playUrl 是 json:/parse:
     * 指定解析器也走解析。parse=0 且 playUrl 是普通前缀时不解析，
     * 真地址 = playUrl + url（代理前缀，resolve 里拼）。
     */
    static boolean needsWebParse(JSONObject result, String url) {
        if (TextUtils.isEmpty(url)) return false;
        String playUrl = result.optString("playUrl", "").trim();
        if (url.startsWith("video://")) return true;
        if (playUrl.startsWith("json:") || playUrl.startsWith("parse:")) return true;
        if (result.optInt("jx", 0) == 1) return true;
        if (playUrl.isEmpty() && isVipFlag(result.optString("flag", ""))) return true;
        boolean parse = result.has("parse")
                ? result.optInt("parse", 0) == 1
                : !(playUrl.isEmpty() && (hasMediaExtension(url)
                        || url.startsWith("proxy://")));
        return parse;
    }

    private static boolean isVipFlag(String flag) {
        if (TextUtils.isEmpty(flag)) return false;
        try {
            List<String> flags = ApiConfig.get().getVipParseFlags();
            return flags != null && flags.contains(flag);
        } catch (Throwable e) { return false; }
    }

    // ------------------------------------------------------------ 共用解析主入口

    /**
     * 把一次 playerContent 结果解析成可起播地址（详情/短剧/预载共用）：
     * 画质按 wantQualityName 选档；网页地址先 JSON 解析（源 playUrl +
     * 接口 type1/2 并发）、再网页嗅探（type0 候选依次试）、嗅探失败且
     * 不是明确网页时试直连（无扩展名 CDN 直链不误杀）。
     * interactive=false 是预载：嗅探不弹验证窗。
     * 结果回来先核 token：已取消直接丢弃，不回调。
     */
    static void resolve(Activity activity, Handler main, Token token,
                        String sourceKey, JSONObject result,
                        String wantQualityName, boolean interactive,
                        StageListener stage, Callback cb) {
        if (result == null) {
            cb.onDone(null, "解析失败", false);
            return;
        }
        Resolved resolved = new Resolved();
        // 本地代理 do=tencent 这类地址靠当前播放站源找爬虫处理器：
        // 不记 sourceKey 时 proxyLocal 只能落首页源，首页源不是当前源
        // 的盒子上处理器找不到，本地代理直接 404（EXO/MPV 都一样）。
        try {
            if (!TextUtils.isEmpty(sourceKey))
                ApiConfig.get().setCurrentPlaySourceKey(sourceKey);
        } catch (Throwable ignored) {}
        Map<String, String> mainHeaders = headers(result);
        resolved.qualities.addAll(qualities(result, mainHeaders));
        // 每档画质地址同样带账号（切画质走档位自己的地址+头）
        for (int i = 0; i < resolved.qualities.size(); i++) {
            Quality q = resolved.qualities.get(i);
            Resolved tmp = new Resolved();
            tmp.url = attachSiteKey(q.url, sourceKey);
            tmp.headers = new HashMap<>(q.headers);
            applyUrlAuth(tmp);
            if (!tmp.url.equals(q.url) || tmp.headers.size() != q.headers.size()) {
                resolved.qualities.set(i, new Quality(q.name, tmp.url, tmp.headers));
            }
        }
        resolved.qualityIndex = qualityIndexForName(resolved.qualities, wantQualityName);
        resolved.subs.addAll(subs(result));
        resolved.danmakuUrl = danmakuUrl(result);
        String url = resolved.qualities.size() > 1
                ? resolved.qualities.get(resolved.qualityIndex).url
                : pickPlayUrl(result.optString("url", ""));
        if (TextUtils.isEmpty(url) && !resolved.qualities.isEmpty()) {
            url = resolved.qualities.get(resolved.qualityIndex).url;
        }
        if (TextUtils.isEmpty(url)) {
            cb.onDone(null, "没拿到播放地址", false);
            return;
        }
        Map<String, String> urlHeaders = resolved.qualities.size() > 1
                ? resolved.qualities.get(resolved.qualityIndex).headers
                : mainHeaders;
        String rawUrl = url;
        url = normalizeUrl(url);
        String playUrl = result.optString("playUrl", "").trim();
        if (!needsWebParse(result, rawUrl)) {
            // parse=0 + 普通 playUrl 前缀：真地址 = 前缀 + 地址（照原版）
            resolved.url = attachSiteKey(normalizeUrl(playUrl + url), sourceKey);
            resolved.headers = urlHeaders == null ? new HashMap<>() : urlHeaders;
            applyUrlAuth(resolved);
            cb.onDone(resolved, null, false);
            return;
        }
        String click = result.optString("click", "");
        final String pageUrl = url;
        final String origPlayUrl = playUrl;
        final String flag = result.optString("flag", "");
        String specifiedName = "";
        // 指定解析器：json:<地址> 只跑这一条 JSON 解析；parse:<名字> 只跑同名解析器
        if (playUrl.startsWith("json:")) playUrl = playUrl.substring(5);
        else if (playUrl.startsWith("parse:")) {
            String want = playUrl.substring(6);
            ParseBean named = null;
            try {
                List<ParseBean> beans = ApiConfig.get().getParseBeanList();
                if (beans != null) for (ParseBean b : beans)
                    if (b != null && want.equals(b.getName())) { named = b; break; }
            } catch (Throwable ignored) {}
            if (named == null) {
                cb.onDone(null, "未找到指定解析器：" + want, false);
                return;
            }
            if (named.getType() == 0) specifiedName = named.getName();
            playUrl = named.getType() == 0 ? named.getUrl() : playUrl;
            if (named.getType() != 0) {
                // JSON/插件/聚合指定解析器：确定性通道，不看失败排除
                // 名单（指定了就必须调用到），空响应同解析器重试，
                // 不黑名单、不被别的候选抢路。
                final ParseBean only = named;
                if (stage != null) stage.onStage("json");
                final int[] onlyAttempts = {0};
                final Runnable[] onlyRef = new Runnable[1];
                JsonCallback onlyCb =
                        (parsedUrl, parsedHeaders, parsedFrom, parsedRaw) -> {
                            if (token.cancelled()) return;
                            if (TextUtils.isEmpty(parsedUrl)) {
                                if (onlyAttempts[0] < 3 && onlyRef[0] != null) {
                                    onlyRef[0].run();
                                } else {
                                    cb.onDone(null, "指定解析器没返回播放地址，换一条线路", true);
                                }
                                return;
                            }
                            Map<String, String> merged = new LinkedHashMap<>();
                            if (mainHeaders != null) merged.putAll(mainHeaders);
                            if (parsedHeaders != null) {
                                for (Map.Entry<String, String> e
                                        : parsedHeaders.entrySet())
                                    putHeader(merged, e.getKey(), e.getValue());
                            }
                            String fromName = TextUtils.isEmpty(parsedFrom)
                                    ? only.getName() : parsedFrom;
                            if (isSecondStage(parsedRaw, parsedUrl)) {
                                // 指定解析器返回 parse/jx：二段嗅探
                                if (stage != null) stage.onStage("sniff");
                                String rawPlayUrl = parsedRaw == null ? ""
                                        : parsedRaw.optString("playUrl", "").trim();
                                String sniffPage = normalizeUrl(parsedUrl);
                                if (rawPlayUrl.startsWith("http")
                                        && !sniffPage.startsWith(rawPlayUrl))
                                    sniffPage = rawPlayUrl + sniffPage;
                                String rawClick = parsedRaw == null ? ""
                                        : parsedRaw.optString("click", "");
                                List<WebSniffer.Candidate> one = new ArrayList<>();
                                one.add(new WebSniffer.Candidate(sniffPage,
                                        merged, TextUtils.isEmpty(rawClick)
                                        ? click : rawClick, fromName));
                                Runnable cancel = WebSniffer.sniffCandidates(
                                        activity, one, sourceKey, interactive,
                                        (sniffedUrl, sniffedHeaders,
                                         sniffedFrom, error) -> {
                                            if (token.cancelled()) return;
                                            if (!TextUtils.isEmpty(sniffedUrl)) {
                                                rememberCandidate(sourceKey,
                                                        pageUrl, flag, fromName,
                                                        true);
                                                resolved.from = fromName;
                                                resolved.url = attachSiteKey(
                                                        normalizeUrl(sniffedUrl),
                                                        sourceKey);
                                                resolved.headers =
                                                        sniffedHeaders == null
                                                        || sniffedHeaders.isEmpty()
                                                        ? merged : sniffedHeaders;
                                                applyUrlAuth(resolved);
                                                cb.onDone(resolved, null, false);
                                            } else if (onlyAttempts[0] < 3
                                                    && onlyRef[0] != null) {
                                                onlyRef[0].run();
                                            } else {
                                                cb.onDone(null,
                                                        "指定解析器没返回播放地址，换一条线路",
                                                        true);
                                            }
                                        });
                                token.setCancelAction(cancel);
                                return;
                            }
                            String candidate = attachSiteKey(
                                    normalizeUrl(parsedUrl), sourceKey);
                            applyLoopbackProxyFormat(candidate, merged);
                            probeLoopback(main, token, candidate, merged,
                                    ok -> {
                                if (token.cancelled()) return;
                                if (!ok) {
                                    if (onlyAttempts[0] < 3
                                            && onlyRef[0] != null) {
                                        onlyRef[0].run();
                                    } else {
                                        cb.onDone(null,
                                                "指定解析器没返回播放地址，换一条线路",
                                                true);
                                    }
                                    return;
                                }
                                rememberCandidate(sourceKey, pageUrl, flag,
                                        fromName, true);
                                resolved.from = fromName;
                                resolved.url = candidate;
                                resolved.headers = merged;
                                applyUrlAuth(resolved);
                                cb.onDone(resolved, null, false);
                            });
                        };
                onlyRef[0] = () -> {
                    onlyAttempts[0]++;
                    jsonParse(main, token, pageUrl, "", only,
                            result.optString("flag", ""),
                            java.util.Collections.emptySet(),
                            true, false, onlyCb);
                };
                onlyRef[0].run();
                return;
            }
        }
        if (stage != null) stage.onStage("json");
        final String parserPlayUrl = playUrl;
        // 官源确定性调度：jx / VIP flag 只跑默认解析器（具名）或
        // 默认超级解析的 flag 匹配候选，不再全部 type1 抢答把 4K
        // 稀释/取消、被非匹配二段赢家抢先落通用嗅探。非官源照
        // 原版全部 type1 并发 + type2/3 + type0 嗅探。确定性候选
        // 不看失败排除名单，空响应/交付失败同候选重试拿新地址。
        final boolean userJxList = result.optInt("jx", 0) == 1
                || (origPlayUrl.isEmpty() && isVipFlag(flag));
        // 指定 type0 解析器的前缀在 JSON 段叫「源解析」、嗅探段是首候选，
        // 两段成功都记指定解析器名，不记「源解析」。
        final String sniffFirstName = TextUtils.isEmpty(specifiedName)
                ? "源解析" : specifiedName;
        final java.util.Set<String> excluded = excludedCandidates(
                candidateKey(sourceKey, pageUrl, flag));
        final int[] attempts = {0};
        final Runnable[] attemptRef = new Runnable[1];
        JsonCallback jsonCb =
                (parsedUrl, parsedHeaders, parsedFrom, parsedRaw) -> {
            if (token.cancelled()) return;
            if (TextUtils.isEmpty(parsedUrl)) {
                // 官源空响应：同确定性候选重试（4K 空了再叫一次
                // 拿新地址），重试耗尽才落通用嗅探，不直接转嗅探。
                if (userJxList && attempts[0] < 3 && attemptRef[0] != null) {
                    attemptRef[0].run();
                    return;
                }
                startSniff(activity, main, token, resolved,
                        pageUrl, parserPlayUrl, mainHeaders, click,
                        sourceKey, interactive, stage, urlHeaders,
                        sniffFirstName, userJxList, flag, null, cb);
                return;
            }
            // 完整请求头：源头打底、解析返回的头覆盖（含 Cookie）
            Map<String, String> candidateHeaders = new LinkedHashMap<>();
            if (mainHeaders != null) candidateHeaders.putAll(mainHeaders);
            if (parsedHeaders != null) {
                for (Map.Entry<String, String> e : parsedHeaders.entrySet())
                    putHeader(candidateHeaders, e.getKey(), e.getValue());
            }
            String fromName = "源解析".equals(parsedFrom)
                    && !"源解析".equals(sniffFirstName)
                    ? sniffFirstName
                    : (parsedFrom == null ? "" : parsedFrom);
            Runnable failCandidate = () -> {
                // 交付失败：非官源排除这个候选换下一个；官源确定性
                // 候选不排除、不黑名单，同候选重试拿新地址（4K 地址
                // 过期/空壳没起靠重试），耗尽才落网页嗅探。
                if (!userJxList && !TextUtils.isEmpty(parsedFrom)) {
                    excluded.add(parsedFrom);
                    markFailedCandidate(sourceKey, pageUrl, flag, parsedFrom);
                }
                if (attempts[0] < 3 && attemptRef[0] != null) attemptRef[0].run();
                else startSniff(activity, main, token, resolved,
                        pageUrl, parserPlayUrl, mainHeaders, click,
                        sourceKey, interactive, stage, urlHeaders,
                        sniffFirstName, userJxList, flag, null, cb);
            };
            if (isSecondStage(parsedRaw, parsedUrl)) {
                // 原始 JSON 带 parse/jx：照手机二段嗅探，解析页 =
                // playUrl 前缀 + 地址，click/完整头一起带上。
                if (stage != null) stage.onStage("sniff");
                String rawPlayUrl = parsedRaw == null ? ""
                        : parsedRaw.optString("playUrl", "").trim();
                String sniffPage = normalizeUrl(parsedUrl);
                if (rawPlayUrl.startsWith("http")
                        && !sniffPage.startsWith(rawPlayUrl))
                    sniffPage = rawPlayUrl + sniffPage;
                String rawClick = parsedRaw == null ? ""
                        : parsedRaw.optString("click", "");
                List<WebSniffer.Candidate> one = new ArrayList<>();
                one.add(new WebSniffer.Candidate(sniffPage, candidateHeaders,
                        TextUtils.isEmpty(rawClick) ? click : rawClick,
                        fromName));
                Runnable cancel = WebSniffer.sniffCandidates(
                        activity, one, sourceKey, interactive,
                        (sniffedUrl, sniffedHeaders, sniffedFrom, error) -> {
                            if (token.cancelled()) return;
                            if (!TextUtils.isEmpty(sniffedUrl)) {
                                rememberCandidate(sourceKey, pageUrl, flag,
                                        parsedFrom, userJxList);
                                resolved.from = TextUtils.isEmpty(sniffedFrom)
                                        ? fromName : sniffedFrom;
                                resolved.url = attachSiteKey(
                                        normalizeUrl(sniffedUrl), sourceKey);
                                resolved.headers = sniffedHeaders == null
                                        || sniffedHeaders.isEmpty()
                                        ? candidateHeaders : sniffedHeaders;
                                applyUrlAuth(resolved);
                                cb.onDone(resolved, null, false);
                            } else {
                                failCandidate.run();
                            }
                        });
                token.setCancelAction(cancel);
                return;
            }
            String candidate = attachSiteKey(
                    normalizeUrl(parsedUrl), sourceKey);
            applyLoopbackProxyFormat(candidate, candidateHeaders);
            probeLoopback(main, token, candidate, candidateHeaders, ok -> {
                if (token.cancelled()) return;
                if (ok) {
                    rememberCandidate(sourceKey, pageUrl, flag, parsedFrom,
                            userJxList);
                    resolved.from = fromName;
                    resolved.url = candidate;
                    resolved.headers = candidateHeaders;
                    applyUrlAuth(resolved);
                    cb.onDone(resolved, null, false);
                } else {
                    failCandidate.run();
                }
            });
        };
        final String attemptUrl = url;
        // 指定 type0 解析器时其网页前缀不作 JSON 候选（嗅探段首候选）；
        // 其余源 playUrl 前缀照原版作一条 type1 候选，官源同理。
        final String attemptPlayUrl = userJxList
                && !TextUtils.isEmpty(specifiedName) ? "" : parserPlayUrl;
        final boolean sourceJsonSpecified =
                origPlayUrl.startsWith("json:");
        attemptRef[0] = () -> {
            attempts[0]++;
            jsonParse(main, token, attemptUrl, attemptPlayUrl, null, flag,
                    excluded, userJxList, sourceJsonSpecified, jsonCb);
        };
        attemptRef[0].run();
    }

    /** 网页嗅探兜底（JSON 没解析成或本地地址探活 404 时走这里）。 */
    private static void startSniff(Activity activity, Handler main, Token token,
                                   Resolved resolved, String pageUrl,
                                   String parserPlayUrl,
                                   Map<String, String> mainHeaders, String click,
                                   String sourceKey, boolean interactive,
                                   StageListener stage,
                                   Map<String, String> urlHeaders,
                                   String sniffFirstName, boolean userJxList,
                                   String flag, ParseBean onlyParser, Callback cb) {
            if (stage != null) stage.onStage("sniff");
            webSniff(activity, token, pageUrl, parserPlayUrl, mainHeaders, click,
                    sourceKey, interactive, sniffFirstName,
                    userJxList, flag, onlyParser,
                    (sniffedUrl, sniffedHeaders, sniffedFrom, error) -> {
                        if (token.cancelled()) return;
                        if (!TextUtils.isEmpty(sniffedUrl)) {
                            resolved.from = sniffedFrom == null
                                    ? "" : sniffedFrom;
                            resolved.url = attachSiteKey(
                                    normalizeUrl(sniffedUrl), sourceKey);
                            resolved.headers = sniffedHeaders == null
                                    ? new HashMap<>() : sniffedHeaders;
                            applyUrlAuth(resolved);
                            cb.onDone(resolved, null, false);
                        } else if (isWebPage(pageUrl)) {
                            cb.onDone(null, TextUtils.isEmpty(error)
                                    ? "网页嗅探没找到视频，换一条线路" : error, true);
                        } else {
                            if (stage != null) stage.onStage("direct");
                            resolved.url = attachSiteKey(pageUrl, sourceKey);
                            resolved.headers = urlHeaders == null
                                    ? new HashMap<>() : urlHeaders;
                            applyUrlAuth(resolved);
                            cb.onDone(resolved, null, false);
                        }
                    });
    }

    /** 本地 /proxy 地址没带 siteKey 时补上当前站源：本壳 proxyLocal
     *  靠它找对应爬虫处理 do=tencent 等动作，没带只能猜首页源，
     *  猜错就 404。已带 siteKey 或非本地代理地址原样返回。 */
    static String attachSiteKey(String url, String sourceKey) {
        if (TextUtils.isEmpty(url) || TextUtils.isEmpty(sourceKey)) return url;
        try {
            URI uri = new URI(url);
            String host = uri.getHost();
            boolean loopback = "127.0.0.1".equals(host)
                    || "localhost".equalsIgnoreCase(host)
                    || "::1".equals(host);
            String path = uri.getPath();
            if (!loopback || path == null || !path.endsWith("/proxy"))
                return url;
            // 只给本壳 9978 代理补 siteKey；别家本机代理（如 JAR 的
            // 12360）原样交付，不加参数、不换端口。
            if (uri.getPort() != com.github.tvbox.osc.server.RemoteServer.serverPort)
                return url;
            String query = uri.getRawQuery();
            if (query != null && query.contains("siteKey=")) return url;
            return url + (url.contains("?") ? "&" : "?")
                    + "siteKey=" + URLEncoder.encode(sourceKey, "UTF-8");
        } catch (Throwable e) {
            return url;
        }
    }

    private interface ProbeCallback {
        void onResult(boolean ok);
    }

    /** 本地地址探活：非本地地址直接放行；本地地址 GET 一次，
     *  2xx/3xx 算活，4xx/5xx 或连不上算死。探活本身出意外放行，
     *  不因探活把能播的地址误杀。主线程回调。 */
    private static void probeLoopback(Handler main, Token token, String url,
                                      Map<String, String> headers,
                                      ProbeCallback cb) {
        boolean loopback = false;
        try {
            String host = new URI(url).getHost();
            loopback = "127.0.0.1".equals(host)
                    || "localhost".equalsIgnoreCase(host)
                    || "::1".equals(host);
        } catch (Throwable ignored) {}
        if (!loopback) { cb.onResult(true); return; }
        // 别家本机 /proxy（如 JAR 12360）不发 HTTP 探活误杀/烧地址：
        // 只做 TCP 连接就绪判定（不发请求），端口没监听说明 jar
        // 代理没起、地址喂 EXO 必出错，判失败换下一候选；
        // 端口在听就原样交付。地址本身不改写、不换端口。
        try {
            URI uri = new URI(url);
            String path = uri.getPath();
            if (path != null && path.endsWith("/proxy")
                    && uri.getPort() != com.github.tvbox.osc.server.RemoteServer.serverPort) {
                final int port = uri.getPort();
                final String host = uri.getHost();
                try {
                    PARSE_POOL.execute(() -> {
                        boolean ready = false;
                        java.net.Socket socket = null;
                        try {
                            socket = new java.net.Socket();
                            socket.connect(new java.net.InetSocketAddress(
                                    host, port), 800);
                            ready = true;
                        } catch (Throwable ignored) {
                        } finally {
                            if (socket != null) try { socket.close(); }
                            catch (Throwable ignored) {}
                        }
                        boolean result = ready;
                        main.post(() -> {
                            if (!token.cancelled()) cb.onResult(result);
                        });
                    });
                } catch (Throwable e) {
                    cb.onResult(true);
                }
                return;
            }
        } catch (Throwable ignored) {}
        try {
            PARSE_POOL.execute(() -> {
                boolean ok = true;
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(url).openConnection();
                    conn.setConnectTimeout(4000);
                    conn.setReadTimeout(4000);
                    conn.setRequestProperty("User-Agent",
                            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                                    + "AppleWebKit/537.36 (KHTML, like Gecko) "
                                    + "Chrome/120.0 Safari/537.36");
                    if (headers != null) {
                        for (Map.Entry<String, String> e : headers.entrySet()) {
                            String k = e.getKey() == null ? "" : e.getKey().trim();
                            String v = e.getValue() == null ? "" : e.getValue().trim();
                            if (k.isEmpty() || v.isEmpty()) continue;
                            if ("Host".equalsIgnoreCase(k)
                                    || "Range".equalsIgnoreCase(k)
                                    || "Connection".equalsIgnoreCase(k)
                                    || "Accept-Encoding".equalsIgnoreCase(k))
                                continue;
                            conn.setRequestProperty(k, v);
                        }
                    }
                    int code = conn.getResponseCode();
                    ok = code >= 200 && code < 400;
                    if (ok) {
                        try (InputStream in = conn.getInputStream()) {
                            byte[] buf = new byte[256];
                            in.read(buf);
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable e) {
                    // 连不上本地代理 = 地址是死的，落嗅探兜底
                    ok = false;
                } finally {
                    if (conn != null) conn.disconnect();
                }
                boolean result = ok;
                main.post(() -> { if (!token.cancelled()) cb.onResult(result); });
            });
        } catch (Throwable e) {
            cb.onResult(true);
        }
    }

    /**
     * 播放带账号：播放地址自带 user:pass@ 的，剥出来转 Authorization 头
     * （播放器不会自己带，裸播 401）；地址与当前接口同域名、接口带账号的
     * （代理播放地址），把接口账号带上。已有 Authorization 不覆盖。
     */
    private static void applyUrlAuth(Resolved resolved) {
        if (resolved == null || TextUtils.isEmpty(resolved.url)) return;
        if (resolved.headers == null) resolved.headers = new HashMap<>();
        String auth = UrlAuth.basicAuthHeader(resolved.url);
        if (auth != null) {
            resolved.url = UrlAuth.stripBasicAuth(resolved.url);
        } else {
            try {
                String api = com.orhanobut.hawk.Hawk.get(
                        com.github.tvbox.osc.util.HawkConfig.API_URL, "");
                String apiAuth = UrlAuth.basicAuthHeader(api);
                if (apiAuth != null) {
                    String playHost = new java.net.URI(resolved.url).getHost();
                    String apiHost = new java.net.URI(
                            UrlAuth.stripBasicAuth(api)).getHost();
                    if (playHost != null && playHost.equalsIgnoreCase(apiHost)) {
                        auth = apiAuth;
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (auth != null && !hasHeader(resolved.headers, "Authorization")) {
            resolved.headers.put("Authorization", auth);
        }
    }

    private static boolean hasHeader(Map<String, String> headers, String name) {
        for (String k : headers.keySet()) if (k.equalsIgnoreCase(name)) return true;
        return false;
    }

    private interface JsonCallback {
        void onResult(String url, Map<String, String> headers, String from,
                      JSONObject raw);
    }

    /**
     * JSON/插件/聚合解析：type1 走 JsonParallel 并发；type2 插件
     * jsonExt、type3 插件 jsonExtMix、type4 聚合按 flag 匹配候选。
     * only 非空只跑指定解析器。官源 deterministic=true 时恢复确定性
     * 调用路：源 json: 指定只跑它；默认具名解析器只跑它；默认超级
     * 解析只跑 flag 匹配候选；默认 type0/无默认只跑 flag 匹配，
     * 无匹配才回全部候选兜底。确定性候选不看失败排除名单，
     * 免得 4K 被抢答稀释、被排除名单关门、刷新几次都调用不到。
     * 非官源照原版全部 type1 并发 + type2/3 随后逐个试。
     */
    private static void jsonParse(Handler main, Token token, String pageUrl,
                                  String playUrl, ParseBean only, String flag,
                                  java.util.Set<String> excluded,
                                  boolean deterministic,
                                  boolean sourceJsonSpecified,
                                  JsonCallback cb) {
        if (excluded == null) excluded = java.util.Collections.emptySet();
        LinkedHashMap<String, String> jx = new LinkedHashMap<>();
        Map<String, Integer> seenNames = new HashMap<>();
        List<ParseBean> extBeans = new ArrayList<>();
        java.util.Set<String> noExclude = java.util.Collections.emptySet();
        if (only != null) {
            if (only.getType() == 1) {
                String u = only.getUrl();
                try { u = only.mixUrl(); } catch (Throwable ignored) {}
                if (!TextUtils.isEmpty(u))
                    putJx(jx, only.getName(), u, noExclude, seenNames);
            } else if (only.getType() == 2 || only.getType() == 3) {
                extBeans.add(only);
            } else if (only.getType() == 4) {
                collectSuperParse(jx, extBeans, flag, noExclude);
            }
        } else if (sourceJsonSpecified) {
            // 源明确指定 json: 解析地址：只跑这一条，不抢答。
            if (!TextUtils.isEmpty(playUrl) && playUrl.startsWith("http"))
                putJx(jx, "源解析", playUrl, noExclude, seenNames);
        } else {
            try {
                List<ParseBean> beans = ApiConfig.get().getParseBeanList();
                ParseBean def = null;
                try { def = ApiConfig.get().getDefaultParse(); }
                catch (Throwable ignored) {}
                boolean deterministicDone = false;
                if (deterministic && def != null && def.getType() == 4) {
                    // 默认超级解析：只跑 flag 匹配候选（无匹配 collect
                    // 内部回全部），非匹配二段赢家不许抢先落嗅探。
                    collectSuperParse(jx, extBeans, flag, noExclude);
                    deterministicDone = !jx.isEmpty() || !extBeans.isEmpty();
                } else if (deterministic && def != null
                        && def.getType() != 0) {
                    // 默认具名解析器（如 4K官解）：只跑它一条。
                    if (def.getType() == 1) {
                        String u = def.getUrl();
                        try { u = def.mixUrl(); } catch (Throwable ignored) {}
                        if (!TextUtils.isEmpty(u) && u.startsWith("http"))
                            putJx(jx, def.getName(), u, noExclude, seenNames);
                    } else if (def.getType() == 2 || def.getType() == 3) {
                        extBeans.add(def);
                    }
                    deterministicDone = !jx.isEmpty() || !extBeans.isEmpty();
                } else if (deterministic) {
                    // 默认 type0/无默认：只跑 flag 匹配的 type1/2/3。
                    if (beans != null) for (ParseBean bean : beans) {
                        if (bean == null || !parserMatchesFlag(bean, flag))
                            continue;
                        if (bean.getType() == 1) {
                            String u = bean.getUrl();
                            if (TextUtils.isEmpty(u)
                                    || !u.startsWith("http")) continue;
                            try { u = bean.mixUrl(); }
                            catch (Throwable ignored) {}
                            putJx(jx, bean.getName(), u, noExclude,
                                    seenNames);
                        } else if (bean.getType() == 2
                                || bean.getType() == 3) {
                            extBeans.add(bean);
                        }
                    }
                    deterministicDone = !jx.isEmpty() || !extBeans.isEmpty();
                }
                if (!deterministicDone) {
                    // 非官源，或官源无默认/无 flag 匹配的兜底：
                    // 源 playUrl + 全部 type1 并发、type2/3 随后。
                    if (!TextUtils.isEmpty(playUrl)
                            && playUrl.startsWith("http"))
                        putJx(jx, "源解析", playUrl, excluded, seenNames);
                    List<ParseBean> ordered = new ArrayList<>();
                    if (def != null) ordered.add(def);
                    if (beans != null) for (ParseBean bean : beans)
                        if (bean != null && bean != def) ordered.add(bean);
                    for (ParseBean bean : ordered) {
                        if (bean.getType() == 1) {
                            String u = bean.getUrl();
                            if (TextUtils.isEmpty(u)
                                    || !u.startsWith("http")) continue;
                            try { u = bean.mixUrl(); }
                            catch (Throwable ignored) {}
                            putJx(jx, bean.getName(), u, excluded,
                                    seenNames);
                        } else if (bean.getType() == 2
                                || bean.getType() == 3) {
                            if (!excluded.contains(bean.getName()))
                                extBeans.add(bean);
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (jx.isEmpty() && extBeans.isEmpty()) { cb.onResult(null, null, null, null); return; }
        try {
        PARSE_POOL.execute(() -> {
            String parsedUrl = null;
            Map<String, String> parsedHeaders = null;
            String parsedFrom = null;
            JSONObject parsedRaw = null;
            // 两段各自兜错：JSON 并发解析抛错不许连带插件解析器一起跳过
            // （旧版一个 try 包两段，第一段抛了第二段永远轮不到）。
            try {
                if (!jx.isEmpty() && !token.cancelled()) {
                    JSONObject r = JsonParallel.parse(jx, pageUrl);
                    if (r != null) {
                        String u = r.optString("url", "");
                        boolean second = isSecondStage(r, u);
                        if (TextUtils.isEmpty(u)) {
                            // 空响应保留候选名/raw/msg 回上层重试，
                            // 不把 4K 空了这件事吞成无名失败落嗅探。
                            parsedFrom = r.optString("jxFrom", "");
                            parsedRaw = r;
                            parsedHeaders = headers(r);
                        } else if (!TextUtils.isEmpty(u)
                                && (second || !u.equals(pageUrl))) {
                            // 二段解析不拼 playUrl（上层嗅探时拼）；
                            // 直喂形态（12360 空壳/媒体/format）是绝对
                            // 地址，同样不拼前缀，拼了就成坏地址。
                            parsedUrl = second || isDirectDeliverable(r, u)
                                    ? normalizeUrl(u)
                                    : normalizeUrl(r.optString("playUrl", "")
                                            + normalizeUrl(u));
                            parsedHeaders = headers(r);
                            parsedFrom = r.optString("jxFrom", "");
                            parsedRaw = r;
                        }
                    }
                }
            } catch (Throwable ignored) {}
            try {
                // 插件解析器（type2/3）逐个试，拿到地址就停
                for (ParseBean bean : extBeans) {
                    if (parsedUrl != null || token.cancelled()) break;
                    JSONObject r = extensionParse(bean, flag, pageUrl);
                    if (r == null) continue;
                    JSONObject data = r.optJSONObject("data");
                    if (data == null) {
                        String dataText = r.optString("data", "").trim();
                        if (dataText.startsWith("{")) {
                            try { data = new JSONObject(dataText); }
                            catch (Throwable ignored) {}
                        }
                    }
                    // 原始 JSON 保留，顶层 url 优先：data 只补顶层
                    // 缺失/为空字段，空 data.url 不盖顶层有效地址；
                    // parse/jx/playUrl/click/完整头都不丢。
                    JSONObject raw = new JSONObject(r.toString());
                    if (data != null) {
                        java.util.Iterator<String> pk = data.keys();
                        while (pk.hasNext()) {
                            String k = pk.next();
                            if (("parse".equals(k) || "jx".equals(k))
                                    && data.optInt(k, 0) == 1) {
                                raw.put(k, 1);
                                continue;
                            }
                            Object top = raw.opt(k);
                            boolean topEmpty = top == null
                                    || top == JSONObject.NULL
                                    || (top instanceof String
                                        && ((String) top).trim().isEmpty());
                            if (topEmpty) raw.put(k, data.opt(k));
                        }
                    }
                    String u = raw.optString("url", "");
                    if (TextUtils.isEmpty(u) && parsedFrom == null) {
                        parsedFrom = bean.getName();
                        parsedRaw = raw;
                        parsedHeaders = headers(raw);
                    }
                    boolean second = isSecondStage(raw, u);
                    if (TextUtils.isEmpty(u) && second
                            && !raw.optString("playUrl", "").trim().isEmpty())
                        u = pageUrl;
                    if (!TextUtils.isEmpty(u)
                            && (second || !u.equals(pageUrl))) {
                        parsedUrl = second || isDirectDeliverable(raw, u)
                                ? normalizeUrl(u)
                                : normalizeUrl(raw.optString("playUrl",
                                        r.optString("playUrl", ""))
                                        + normalizeUrl(u));
                        parsedHeaders = headers(raw);
                        parsedFrom = bean.getName();
                        parsedRaw = raw;
                    }
                }
            } catch (Throwable ignored) {}
            String fu = parsedUrl;
            Map<String, String> fh = parsedHeaders;
            String ff = parsedFrom;
            JSONObject fr = parsedRaw;
            main.post(() -> {
                if (!token.cancelled()) cb.onResult(fu, fh, ff, fr);
            });
        });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 解析池满：回失败让调用方走嗅探/直连，不无限排队等
            main.post(() -> {
                if (!token.cancelled()) cb.onResult(null, null, null, null);
            });
        }
    }

    /** type4 聚合：type0/1 候选里 flag 匹配的优先（照原版 superParse 口径）。 */
    private static void collectSuperParse(LinkedHashMap<String, String> jx,
                                          List<ParseBean> extBeans, String flag,
                                          java.util.Set<String> excluded) {
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            if (beans == null) return;
            // 照手机 superParse：按 type 分别 flag 筛选，某 type 无匹配
            // 用该 type 全部；不能跨 type  pooled，免得 type0 匹配把
            // type1 候选整段挤掉（或反过来）。
            List<ParseBean> matched = new ArrayList<>();
            List<ParseBean> all = new ArrayList<>();
            Map<String, Integer> seenNames = new HashMap<>();
            for (ParseBean b : beans) {
                if (b == null || b.getType() != 1) continue;
                all.add(b);
                if (parserMatchesFlag(b, flag)) matched.add(b);
            }
            for (ParseBean b : (matched.isEmpty() ? all : matched)) {
                if (b.getType() != 1) continue; // type0 走后续嗅探候选
                String u = b.getUrl();
                try { u = b.mixUrl(); } catch (Throwable ignored) {}
                if (!TextUtils.isEmpty(u) && u.startsWith("http"))
                    putJx(jx, b.getName(), u, excluded, seenNames);
            }
            // flag 匹配的插件解析器（type2/3）也进确定性候选，
            // 4K 若是插件型不被超级解析漏掉。
            for (ParseBean b : beans) {
                if (b == null || (b.getType() != 2 && b.getType() != 3))
                    continue;
                if (!parserMatchesFlag(b, flag)) continue;
                if (excluded != null && excluded.contains(b.getName()))
                    continue;
                extBeans.add(b);
            }
        } catch (Throwable ignored) {}
    }

    /** 同名解析器不互相覆盖：LinkedHashMap 同 key 后来者盖掉先来者，
     *  名单里同名 type1 实际只跑一条。同名后续加 #2/#3 区分，
     *  排除名单按这个唯一名记，失败换候选才排除得准。 */
    private static void putJx(LinkedHashMap<String, String> jx, String name,
                              String url, java.util.Set<String> excluded,
                              Map<String, Integer> seenNames) {
        String base = TextUtils.isEmpty(name) ? "解析" : name;
        int occurrence = seenNames.getOrDefault(base, 0) + 1;
        seenNames.put(base, occurrence);
        String key = occurrence == 1 ? base : base + "#" + occurrence;
        if (excluded != null && excluded.contains(key)) return;
        jx.put(key, url);
    }

    private static boolean parserMatchesFlag(ParseBean bean, String flag) {
        if (TextUtils.isEmpty(flag)) return false;
        try {
            JSONObject ext = new JSONObject(bean.getExt() == null ? "" : bean.getExt());
            JSONArray flags = ext.optJSONArray("flag");
            if (flags == null) return false;
            for (int i = 0; i < flags.length(); i++)
                if (flag.equals(flags.optString(i))) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    /** type2/3 插件解析（照原版 extension）：type2 jsonExt，type3 jsonExtMix。 */
    private static JSONObject extensionParse(ParseBean bean, String flag, String pageUrl) {
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            if (bean.getType() == 2) {
                LinkedHashMap<String, String> jsonParsers = new LinkedHashMap<>();
                Map<String, Integer> seenNames = new HashMap<>();
                if (beans != null) for (ParseBean b : beans) {
                    if (b != null && b.getType() == 1) {
                        String u = b.getUrl();
                        try { u = b.mixUrl(); } catch (Throwable ignored) {}
                        putJx(jsonParsers, b.getName(), u, null, seenNames);
                    }
                }
                return ApiConfig.get().jsonExt(bean.getUrl(), jsonParsers, pageUrl);
            }
            LinkedHashMap<String, HashMap<String, String>> all = new LinkedHashMap<>();
            if (beans != null) for (ParseBean b : beans) {
                if (b == null) continue;
                HashMap<String, String> m = new HashMap<>();
                m.put("url", b.getUrl());
                m.put("type", String.valueOf(b.getType()));
                m.put("ext", b.getExt() == null ? "" : b.getExt());
                all.put(b.getName(), m);
            }
            return ApiConfig.get().jsonExtMix(flag, bean.getUrl(), bean.getName(), all, pageUrl);
        } catch (Throwable e) { return null; }
    }

    /**
     * type0 网页嗅探候选：源 playUrl 网页前缀 -> 接口默认解析（type0）->
     * 其余 type0 解析器 -> 裸页面地址；解析器 ext 里的请求头优先于源请求头。
     * 嗅探会话挂到 token 上：取消这一轮只摘自己，不误伤别的请求。
     */
    private static void webSniff(Activity activity, Token token, String pageUrl,
                                 String playUrl, Map<String, String> headers,
                                 String click, String sourceKey,
                                 boolean interactive, String firstName,
                                 boolean userJxList, String flag,
                                 ParseBean onlyParser,
                                 WebSniffer.Callback cb) {
        List<WebSniffer.Candidate> candidates = new ArrayList<>();
        if (!userJxList && !TextUtils.isEmpty(playUrl) && playUrl.startsWith("http")
                && !playUrl.startsWith("json:") && !playUrl.startsWith("parse:"))
            candidates.add(new WebSniffer.Candidate(playUrl + pageUrl, headers,
                    click, firstName));
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            ParseBean def = null;
            try { def = ApiConfig.get().getDefaultParse(); } catch (Throwable ignored) {}
            // 全部 type0 都嗅探、不截断；排序 flag 匹配优先，
            // 其次默认 type0，再其余 type0，裸页面垫底（下方）。
            // 旧版默认排第一、不看 flag，官源 flag 对口的解析器
            // 排在后面又被截断，根本轮不到。onlyParser 已不用，
            // 保留参数免动调用签名。
            List<ParseBean> ordered = new ArrayList<>();
            if (beans != null) for (ParseBean bean : beans) {
                if (bean != null && bean.getType() == 0
                        && parserMatchesFlag(bean, flag))
                    ordered.add(bean);
            }
            if (def != null && def.getType() == 0
                    && !ordered.contains(def)) ordered.add(def);
            if (beans != null) for (ParseBean bean : beans) {
                if (bean != null && bean.getType() == 0
                        && !ordered.contains(bean))
                    ordered.add(bean);
            }
            for (ParseBean bean : ordered) {
                String prefix = bean.getUrl();
                if (prefix == null) prefix = "";
                Map<String, String> beanHeaders = parseBeanHeaders(bean);
                candidates.add(new WebSniffer.Candidate(prefix + pageUrl,
                        beanHeaders.isEmpty() ? headers : beanHeaders,
                        TextUtils.isEmpty(click) ? bean.getClick() : click,
                        bean.getName()));
            }
        } catch (Throwable ignored) {}
        // 嗅探输入带账号：地址自带 user:pass 或与接口同域名时转 Authorization 头，
        // 地址本身剥掉账号（WebView 裸带 userinfo 会弹登录框/401）
        Map<String, String> sniffHeaders = headers == null
                ? new HashMap<>() : new HashMap<>(headers);
        Resolved authTmp = new Resolved();
        authTmp.url = pageUrl;
        authTmp.headers = sniffHeaders;
        applyUrlAuth(authTmp);
        candidates.add(new WebSniffer.Candidate(authTmp.url, sniffHeaders, click));
        Runnable cancel = WebSniffer.sniffCandidates(
                activity, candidates, sourceKey, interactive, cb);
        token.setCancelAction(cancel);
    }

    /** 解析器 ext 里的请求头：ext JSON 走同一套请求头合并口径，ua/referer/cookie 兜底。 */
    private static Map<String, String> parseBeanHeaders(ParseBean bean) {
        Map<String, String> out = new HashMap<>();
        try {
            String ext = bean.getExt();
            if (ext == null || !ext.trim().startsWith("{")) return out;
            JSONObject extObj = new JSONObject(ext);
            JSONObject holder = new JSONObject();
            holder.put("header", extObj);
            out.putAll(headers(holder));
            if (!extObj.optString("ua").isEmpty())
                out.put("User-Agent", extObj.optString("ua"));
            if (!extObj.optString("referer").isEmpty())
                out.put("Referer", extObj.optString("referer"));
            if (!extObj.optString("cookie").isEmpty())
                out.put("Cookie", extObj.optString("cookie"));
        } catch (Throwable ignored) {}
        return out;
    }
}
