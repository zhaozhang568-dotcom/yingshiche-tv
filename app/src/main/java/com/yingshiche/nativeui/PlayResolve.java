package com.yingshiche.nativeui;

import android.app.Activity;
import android.os.Handler;
import android.text.TextUtils;

import com.github.catvod.crawler.JarLoader;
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


    /** 本机 /proxy（如 JAR 12360 空壳）：jar 代理的播放地址原样交付，
     *  不换端口、不加 siteKey；无 format 时补 HLS 类型提示，免得
     *  EXO 按 Progressive 吃清单/重定向播放出错（r102 地址流为空）。 */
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

    /** 交付请求头合并：源头打底、解析返回头覆盖（含 Cookie/format），
     *  r102 只带解析的 UA/Referer，缺头时地址拿到也播不出流。 */
    private static Map<String, String> mergeDeliveryHeaders(
            Map<String, String> mainHeaders,
            Map<String, String> parsedHeaders) {
        Map<String, String> out = new LinkedHashMap<>();
        if (mainHeaders != null) out.putAll(mainHeaders);
        if (parsedHeaders != null) {
            for (Map.Entry<String, String> e : parsedHeaders.entrySet())
                putHeader(out, e.getKey(), e.getValue());
        }
        return out;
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

    /** 按记忆的画质名选档：同名/规范化同名命中用它；档名写法变了
     *  对不上时按档位等级回退（不低于记忆档的最低一档，没有则最高档），
     *  不再直接回第一档落到低画质；无记忆时选最高档。 */
    static int qualityIndexForName(List<Quality> qualities, String wantName) {
        if (qualities == null || qualities.isEmpty()) return 0;
        if (wantName != null && !wantName.trim().isEmpty()) {
            String want = wantName.trim();
            for (int i = 0; i < qualities.size(); i++) {
                if (want.equalsIgnoreCase(qualities.get(i).name.trim())) return i;
            }
            String wantNorm = normalizeQualityName(want);
            for (int i = 0; i < qualities.size(); i++) {
                String nameNorm = normalizeQualityName(qualities.get(i).name);
                if (!wantNorm.isEmpty() && (wantNorm.equals(nameNorm)
                        || (qualityScoreName(want) == qualityScoreName(qualities.get(i).name)
                        && (nameNorm.contains(wantNorm)
                        || wantNorm.contains(nameNorm))))) return i;
            }
            int wantScore = qualityScoreName(want);
            if (wantScore > 0) {
                int bestAtOrAbove = -1;
                int bestAtOrAboveScore = Integer.MAX_VALUE;
                int highest = -1;
                int highestScore = 0;
                for (int i = 0; i < qualities.size(); i++) {
                    int score = qualityScoreName(qualities.get(i).name);
                    if (score > highestScore) {
                        highestScore = score;
                        highest = i;
                    }
                    if (score >= wantScore && score < bestAtOrAboveScore) {
                        bestAtOrAboveScore = score;
                        bestAtOrAbove = i;
                    }
                }
                if (bestAtOrAbove >= 0) return bestAtOrAbove;
                if (highest >= 0) return highest;
            }
        }
        int highest = 0;
        int highestScore = 0;
        for (int i = 0; i < qualities.size(); i++) {
            int score = qualityScoreName(qualities.get(i).name);
            if (score > highestScore) {
                highestScore = score;
                highest = i;
            }
        }
        return highestScore > 0 ? highest : 0;
    }

    private static String normalizeQualityName(String name) {
        if (name == null) return "";
        return name.trim().toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[\\s\\-_·|/\\\\()\\[\\]]+", "");
    }

    /** 画质档名等级（以纵向分辨率档位计，未知为 0）。 */
    static int qualityScoreName(String name) {
        if (name == null) return 0;
        String t = name.trim().toLowerCase(java.util.Locale.ROOT);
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
        lastSourceKey = sourceKey == null ? "" : sourceKey;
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
                // JSON/插件/聚合指定解析器：走 jsonParse 的指定通道
                final ParseBean only = named;
                if (stage != null) stage.onStage("json");
                jsonParse(main, token, pageUrl, "", only, result.optString("flag", ""),
                        mainHeaders, stage,
                        (parsedUrl, parsedHeaders, parsedFrom) -> {
                            if (token.cancelled()) return;
                            if (!TextUtils.isEmpty(parsedUrl)) {
                                resolved.from = TextUtils.isEmpty(parsedFrom)
                                        ? only.getName() : parsedFrom;
                                resolved.url = attachSiteKey(
                                        normalizeUrl(parsedUrl), sourceKey);
                                resolved.headers = mergeDeliveryHeaders(
                                        mainHeaders, parsedHeaders);
                                applyLoopbackProxyFormat(resolved.url,
                                        resolved.headers);
                                applyUrlAuth(resolved);
                                cb.onDone(resolved, null, false);
                            } else {
                                cb.onDone(null, "指定解析器没返回播放地址，换一条线路", true);
                            }
                        });
                return;
            }
        }
        if (stage != null) stage.onStage("json");
        final String parserPlayUrl = playUrl;
        // 指定 type0 解析器的前缀在 JSON 段叫「源解析」、嗅探段是首候选，
        // 两段成功都记指定解析器名，不记「源解析」。
        final String sniffFirstName = TextUtils.isEmpty(specifiedName)
                ? "源解析" : specifiedName;
        jsonParse(main, token, url, parserPlayUrl, null,
                result.optString("flag", ""), mainHeaders, stage,
                (parsedUrl, parsedHeaders, parsedFrom) -> {
            if (token.cancelled()) return;
            if (!TextUtils.isEmpty(parsedUrl)) {
                String candidate = attachSiteKey(
                        normalizeUrl(parsedUrl), sourceKey);
                Map<String, String> candidateHeaders =
                        mergeDeliveryHeaders(mainHeaders, parsedHeaders);
                applyLoopbackProxyFormat(candidate, candidateHeaders);
                // 播放器当门槛：短地址/12360没监听也先喂播放器，
                // 不探活拦截落嗅探；播放器拒绝后 Detail 换下一候选。
                resolved.from = "源解析".equals(parsedFrom)
                        && !"源解析".equals(sniffFirstName)
                        ? sniffFirstName
                        : (parsedFrom == null ? "" : parsedFrom);
                resolved.url = candidate;
                resolved.headers = candidateHeaders;
                applyUrlAuth(resolved);
                cb.onDone(resolved, null, false);
                return;
            }
            startSniff(activity, main, token, resolved,
                    pageUrl, parserPlayUrl, mainHeaders, click,
                    sourceKey, interactive, stage, urlHeaders,
                    sniffFirstName, cb);
        });
    }

    /** 网页嗅探兜底（JSON 没解析成或本地地址探活 404 时走这里）。 */
    private static void startSniff(Activity activity, Handler main, Token token,
                                   Resolved resolved, String pageUrl,
                                   String parserPlayUrl,
                                   Map<String, String> mainHeaders, String click,
                                   String sourceKey, boolean interactive,
                                   StageListener stage,
                                   Map<String, String> urlHeaders,
                                   String sniffFirstName, Callback cb) {
            if (stage != null) stage.onStage("sniff");
            webSniff(activity, token, pageUrl, parserPlayUrl, mainHeaders, click,
                    sourceKey, interactive, sniffFirstName,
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
    private static volatile String lastFallbackDiag = "";

    /** 本机 /proxy 交付改口（照手机端 checkReplaceProxy）：原端口
     *  有监听原样保留，没监听改本壳 9978，query 原样、补 siteKey，
     *  经 proxyLocal 转 jar Proxy 处理 do=。5575 是弹幕口，绝不
     *  再改到日志解析的实际端口。探活在后台线程做（主线程探活会
     *  被 NetworkOnMainThreadException 拦恒判不通）。最终喂给
     *  播放器的端口写进诊断行上屏。 */
    static String fallbackLoopbackProxy(String url) {
        if (TextUtils.isEmpty(url)) return url;
        final URI uri;
        final String host;
        final int port;
        try {
            uri = new URI(url);
            host = uri.getHost();
            boolean loopback = "127.0.0.1".equals(host)
                    || "localhost".equalsIgnoreCase(host)
                    || "::1".equals(host);
            String path = uri.getPath();
            port = uri.getPort();
            if (!loopback || path == null
                    || !(path.endsWith("/proxy") || path.contains("/proxy/"))
                    || port <= 0)
                return url;
            if (port == com.github.tvbox.osc.server.RemoteServer.serverPort) {
                lastFallbackDiag = "最终端口=" + port + "（本壳）";
                return url;
            }
        } catch (Throwable e) {
            return url;
        }
        java.util.concurrent.Callable<String> decide =
                () -> decideLoopbackProxy(url, host, port);
        // 已在解析后台线程时直接跑，不往同池提交再 join 自堵。
        if ("json-parse".equals(Thread.currentThread().getName())) {
            try { return decide.call(); }
            catch (Throwable e) { return cachedActualRewrite(url, port); }
        }
        try {
            java.util.concurrent.Future<String> future =
                    PARSE_POOL.submit(decide);
            return future.get(3000, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            // 探活超时/池满：有缓存实际端口就改实际端口，没有就原样
            // 交付让播放器当门槛，绝不因探活失败误落 9978 错门。
            return cachedActualRewrite(url, port);
        }
    }

    /** 后台决策（照手机端）：原端口通原样，不通改本壳 9978。 */
    private static String decideLoopbackProxy(String url, String host,
                                              int port) {
        if (tcpQuick(host, port)) {
            lastFallbackDiag = "最终端口=" + port + "（原端口通，原样）";
            return url;
        }
        int shell = com.github.tvbox.osc.server.RemoteServer.serverPort;
        lastFallbackDiag = "最终端口=" + shell + "（原" + port
                + "不通，改本壳+siteKey）";
        return rewriteLoopbackPort(url, shell);
    }

    /** 探活没跑成时的兜底（照手机端）：改本壳 9978 转 jar 处理，
     *  不原样喂没监听的原端口，也不改弹幕口。 */
    private static String cachedActualRewrite(String url, int port) {
        int shell = com.github.tvbox.osc.server.RemoteServer.serverPort;
        lastFallbackDiag = "最终端口=" + shell + "（原" + port
                + "探活未成，改本壳+siteKey）";
        return rewriteLoopbackPort(url, shell);
    }

    /** 只换 authority 里的端口，path/query 原样保留。 */
    private static String rewriteLoopbackPort(String url, int target) {
        int authStart = url.indexOf("://");
        if (authStart < 0) return url;
        authStart += 3;
        int authEnd = url.length();
        for (int i = authStart; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') { authEnd = i; break; }
        }
        String authority = url.substring(authStart, authEnd);
        int colon = authority.lastIndexOf(':');
        if (colon < 0) return url;
        return url.substring(0, authStart)
                + authority.substring(0, colon + 1)
                + target
                + url.substring(authEnd);
    }

    /** 单次快速 TCP 判定。只许后台线程调，主线程调会被系统拦。 */
    private static boolean tcpQuick(String host, int port) {
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), 600);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    static String attachSiteKey(String url, String sourceKey) {
        if (TextUtils.isEmpty(url)) return url;
        // 本机 /proxy（如 JAR 12360）原样交付：不改口本壳 9978
        // （jar Proxy 不认 do=，改口只会 404），不加 siteKey。
        // 只有 proxy:// 归一出的本壳 9978 地址才补 siteKey。
        try {
            URI u0 = new URI(url);
            String h0 = u0.getHost();
            String p0 = u0.getPath();
            boolean lb0 = "127.0.0.1".equals(h0)
                    || "localhost".equalsIgnoreCase(h0)
                    || "::1".equals(h0);
            if (lb0 && p0 != null
                    && (p0.endsWith("/proxy") || p0.contains("/proxy/"))
                    && u0.getPort() > 0
                    && u0.getPort() != com.github.tvbox.osc.server.RemoteServer.serverPort)
                lastFallbackDiag = "最终端口=" + u0.getPort() + "（原样）";
        } catch (Throwable ignored) {}
        if (TextUtils.isEmpty(sourceKey)) return url;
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
        // 别家本机 /proxy（如 JAR 12360）绕过探针门，原样喂播放器
        // 当门槛：探针拒掉只会误落嗅探/9978 错门，诊断行仍显示
        // 12360tcp 通/不通。本壳 9978 仍 HTTP 探活。
        try {
            URI uri = new URI(url);
            String path = uri.getPath();
            if (path != null && (path.endsWith("/proxy") || path.contains("/proxy/"))
                    && uri.getPort() != com.github.tvbox.osc.server.RemoteServer.serverPort) {
                cb.onResult(true);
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

    /** TCP 就绪判定（12360 空壳）：只连不发 HTTP、不烧一次性地址，
     *  连 3 次给 jar 代理起服务的窗口。 */
    static boolean tcpReady(String u) {
        try {
            URI uri = new URI(u);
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

    /** 播放器当门槛：非空且不等于页面就喂播放器，短地址与
     *  12360没监听都不直接落嗅探；拒绝后换下一候选。 */
    static boolean isWinnerUrl(String candidate, String pageUrl) {
        if (TextUtils.isEmpty(candidate)) return false;
        return !candidate.trim().equals(pageUrl);
    }

    static final class Alternate {
        String url = "";
        String from = "";
        Map<String, String> headers = new HashMap<>();
    }

    private static volatile Map<String, String> lastMainHeaders;
    private static volatile String lastSourceKey = "";
    private static volatile String lastPageUrl = "";

    private static volatile String lastDeliveryHeaderNames = "";
    private static volatile String lastHttpDiag = "";

    /** 交付请求头键名上屏（只键名不值）：startPlayback 时记。 */
    static void recordDeliveryHeaders(Map<String, String> headers) {
        java.util.TreeSet<String> names = new java.util.TreeSet<>(
                String.CASE_INSENSITIVE_ORDER);
        boolean ua = false;
        if (headers != null) for (String k : headers.keySet()) {
            if (k == null || k.trim().isEmpty()) continue;
            if (k.equalsIgnoreCase("TVBox-Format")) continue;
            names.add(k.trim());
            if (k.equalsIgnoreCase("User-Agent")) ua = true;
        }
        if (!ua) names.add("User-Agent(默认)");
        names.add("Host(自动)");
        lastDeliveryHeaderNames = "请求头键名:" + String.join(",", names);
    }

    /** 播放器拒绝后后台复探最终本机 /proxy 地址：真实 HTTP 状态、
     *  Content-Type、响应头键名、打码短 body 上屏，不露 token。
     *  只探本机代理，绝不探外网地址。 */
    static void probeProxyHttpDiag(String url, Map<String, String> headers,
                                   java.util.function.Consumer<String> cb) {
        try {
            URI uri = new URI(url);
            String host = uri.getHost();
            boolean loopback = "127.0.0.1".equals(host)
                    || "localhost".equalsIgnoreCase(host) || "::1".equals(host);
            String path = uri.getPath();
            if (!loopback || path == null
                    || !(path.endsWith("/proxy") || path.contains("/proxy/")))
                return;
        } catch (Throwable e) { return; }
        Thread t = new Thread(() -> {
            String diag;
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(6000);
                conn.setInstanceFollowRedirects(false);
                boolean ua = false;
                if (headers != null) for (Map.Entry<String, String> e
                        : headers.entrySet()) {
                    String k = e.getKey() == null ? "" : e.getKey().trim();
                    String v = e.getValue() == null ? "" : e.getValue().trim();
                    if (k.isEmpty() || v.isEmpty()) continue;
                    if (k.equalsIgnoreCase("TVBox-Format")
                            || k.equalsIgnoreCase("Host")
                            || k.equalsIgnoreCase("Range")
                            || k.equalsIgnoreCase("Connection")
                            || k.equalsIgnoreCase("Accept-Encoding")) continue;
                    conn.setRequestProperty(k, v);
                    if (k.equalsIgnoreCase("User-Agent")) ua = true;
                }
                if (!ua) conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                                + "AppleWebKit/537.36 (KHTML, like Gecko) "
                                + "Chrome/124.0.0.0 Safari/537.36");
                int code = conn.getResponseCode();
                java.util.TreeSet<String> respNames = new java.util.TreeSet<>(
                        String.CASE_INSENSITIVE_ORDER);
                for (String k : conn.getHeaderFields().keySet())
                    if (k != null && !k.trim().isEmpty()) respNames.add(k.trim());
                String body = "";
                try {
                    InputStream in = code >= 400 ? conn.getErrorStream()
                            : conn.getInputStream();
                    if (in != null) {
                        byte[] buf = new byte[512];
                        int n = in.read(buf);
                        if (n > 0) body = new String(buf, 0, n, "UTF-8");
                        in.close();
                    }
                } catch (Throwable ignored) {}
                String masked = JarLoader.maskDiag(body);
                if (masked.length() > 160) masked = masked.substring(0, 160);
                diag = "本机探针 http=" + code
                        + " type=" + conn.getContentType()
                        + " 响应头键名:" + String.join(",", respNames)
                        + " body打码:" + (masked.isEmpty() ? "空" : masked);
            } catch (Throwable e) {
                diag = "本机探针异常:" + e.getClass().getSimpleName()
                        + " " + JarLoader.maskDiag(String.valueOf(e.getMessage()));
            } finally {
                if (conn != null) conn.disconnect();
            }
            lastHttpDiag = diag;
            if (cb != null) cb.accept(diag);
        }, "proxy-http-diag");
        t.setDaemon(true);
        t.start();
    }

    static String diagSnapshot() {
        StringBuilder sb = new StringBuilder(JsonParallel.LAST_DIAG);
        try { sb.append("\n代理:").append(JarLoader.proxyDiag()); }
        catch (Throwable ignored) {}
        if (!lastFallbackDiag.isEmpty())
            sb.append("\n").append(lastFallbackDiag);
        if (!lastDeliveryHeaderNames.isEmpty())
            sb.append("\n").append(lastDeliveryHeaderNames);
        if (!lastHttpDiag.isEmpty())
            sb.append("\n").append(lastHttpDiag);
        try {
            sb.append("\n").append(
                    com.github.tvbox.osc.server.RemoteServer.lastProxyDiag());
        } catch (Throwable ignored) {}
        try {
            sb.append("\n").append(
                    com.github.tvbox.osc.api.ApiConfig.lastProxyBranchDiag());
        } catch (Throwable ignored) {}
        return sb.toString();
    }

    /** 播放器拒绝后取下一候选（后台收集的替补），跳过已试地址。 */
    static Alternate nextAlternate(java.util.Set<String> triedUrls) {
        synchronized (JsonParallel.LAST_ALTERNATES) {
            for (JSONObject r : JsonParallel.LAST_ALTERNATES) {
                String u = r.optString("url", "").trim();
                if (u.isEmpty() || u.equals(lastPageUrl)) continue;
                String full = attachSiteKey(normalizeUrl(
                        r.optString("playUrl", "") + normalizeUrl(u)),
                        lastSourceKey);
                if (triedUrls != null && triedUrls.contains(full)) continue;
                Alternate alt = new Alternate();
                alt.url = full;
                alt.from = r.optString("jxFrom", "");
                alt.headers = mergeDeliveryHeaders(lastMainHeaders, headers(r));
                applyLoopbackProxyFormat(alt.url, alt.headers);
                Resolved tmp = new Resolved();
                tmp.url = alt.url; tmp.headers = alt.headers;
                applyUrlAuth(tmp);
                alt.url = tmp.url; alt.headers = tmp.headers;
                return alt;
            }
        }
        return null;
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
        void onResult(String url, Map<String, String> headers, String from);
    }

    /**
     * JSON/插件/聚合解析（照原版 resolveParser）：type1 走 JsonParallel 并发；
     * type2 插件 jsonExt、type3 插件 jsonExtMix、type4 聚合按 flag 匹配
     * type0/1 候选。only 非空时只跑指定解析器（playUrl=parse:名字）。
     * 源 playUrl 前缀（json: 已剥）只作一条 type1 候选。
     */
    private static void jsonParse(Handler main, Token token, String pageUrl,
                                  String playUrl, ParseBean only, String flag,
                                  Map<String, String> mainHeaders,
                                  StageListener stage, JsonCallback cb) {
        lastMainHeaders = mainHeaders;
        lastPageUrl = pageUrl;
        LinkedHashMap<String, String> jx = new LinkedHashMap<>();
        Map<String, Map<String, String>> jxHeaders = new HashMap<>();
        List<ParseBean> extBeans = new ArrayList<>();
        if (only != null) {
            if (only.getType() == 1) {
                addJxCandidate(jx, jxHeaders, only, mainHeaders);
            } else if (only.getType() == 2 || only.getType() == 3) {
                extBeans.add(only);
            } else if (only.getType() == 4) {
                collectSuperParse(jx, jxHeaders, extBeans, flag, mainHeaders);
            }
        } else {
            // r102 路子不变：全部 type1 并发先把 4K 调用起来；
            // 只改提交顺序——默认解析器第一、flag 匹配随后、源解析
            // 与其余候选在后，32 位线程少时优先的先真跑到。
            try {
                List<ParseBean> beans = ApiConfig.get().getParseBeanList();
                ParseBean def = null;
                try { def = ApiConfig.get().getDefaultParse(); }
                catch (Throwable ignored) {}
                List<ParseBean> ordered = new ArrayList<>();
                if (beans != null) {
                    for (ParseBean b : beans)
                        if (b != null && b.getType() == 1 && def != null
                                && b.getName() != null
                                && b.getName().equals(def.getName()))
                            ordered.add(b);
                    for (ParseBean b : beans)
                        if (b != null && b.getType() == 1
                                && !ordered.contains(b)
                                && parserMatchesFlag(b, flag))
                            ordered.add(b);
                    for (ParseBean b : beans)
                        if (b != null && b.getType() == 1
                                && !ordered.contains(b))
                            ordered.add(b);
                    for (ParseBean bean : beans) {
                        if (bean != null && (bean.getType() == 2
                                || bean.getType() == 3))
                            extBeans.add(bean);
                    }
                }
                if (isMangoFlag(flag)) sortMangoParsersFirst(ordered);
                for (ParseBean bean : ordered)
                    addJxCandidate(jx, jxHeaders, bean, mainHeaders);
            } catch (Throwable ignored) {}
            if (!TextUtils.isEmpty(playUrl) && playUrl.startsWith("http")) {
                String key = uniqueJxKey(jx, "源解析");
                jx.put(key, playUrl);
                if (mainHeaders != null && !mainHeaders.isEmpty())
                    jxHeaders.put(key, new HashMap<>(mainHeaders));
            }
        }
        final String diagHeader = diagHeader(jx, extBeans, only, flag);
        if (jx.isEmpty() && extBeans.isEmpty()) {
            cb.onResult(null, null, null); return;
        }
        try {
        PARSE_POOL.execute(() -> {
            String parsedUrl = null;
            Map<String, String> parsedHeaders = null;
            String parsedFrom = null;
            StringBuilder extDiag = new StringBuilder();
            // 两段各自兜错：JSON 并发解析抛错不许连带插件解析器一起跳过
            // （旧版一个 try 包两段，第一段抛了第二段永远轮不到）。
            try {
                if (!jx.isEmpty() && !token.cancelled()) {
                    JSONObject r = JsonParallel.parse(jx, pageUrl, jxHeaders);
                    if (r != null) {
                        String u = r.optString("url", "");
                        if (!TextUtils.isEmpty(u) && !u.equals(pageUrl)) {
                            parsedUrl = normalizeUrl(
                                    r.optString("playUrl", "") + normalizeUrl(u));
                            parsedHeaders = headers(r);
                            parsedFrom = r.optString("jxFrom", "");
                        }
                    }
                }
            } catch (Throwable ignored) {}
            try {
                // 插件解析器（type2/3）逐个试，拿到地址就停
                for (ParseBean bean : extBeans) {
                    if (parsedUrl != null || token.cancelled()) break;
                    JSONObject r = extensionParse(bean, flag, pageUrl);
                    if (r == null) {
                        extDiag.append("\n").append(bean.getName())
                                .append("(t").append(bean.getType())
                                .append(") 空");
                        continue;
                    }
                    JSONObject data = r.optJSONObject("data");
                    JSONObject payload = !TextUtils.isEmpty(r.optString("url", ""))
                            ? r : (data != null ? data : r);
                    String u = payload.optString("url", "");
                    extDiag.append("\n").append(bean.getName())
                            .append("(t").append(bean.getType()).append(") ")
                            .append(JsonParallel.hostPath(u))
                            .append(" len=").append(u.trim().length())
                            .append(u.trim().isEmpty() ? " 空" : " 喂播放器");
                    if (!TextUtils.isEmpty(u) && isWinnerUrl(u, pageUrl)) {
                        parsedUrl = normalizeUrl(payload.optString("playUrl",
                                r.optString("playUrl", "")) + normalizeUrl(u));
                        parsedHeaders = headers(payload);
                        if (parsedHeaders.isEmpty()) parsedHeaders = headers(r);
                        parsedFrom = bean.getName();
                    }
                }
            } catch (Throwable ignored) {}
            String fu = parsedUrl;
            Map<String, String> fh = parsedHeaders;
            String ff = parsedFrom;
            String diag = diagHeader
                    + (jx.isEmpty() ? "" : "\n" + JsonParallel.LAST_DIAG)
                    + extDiag
                    + "\n赢家:" + (TextUtils.isEmpty(ff) ? "无" : ff);
            main.post(() -> {
                if (token.cancelled()) return;
                cb.onResult(fu, fh, ff);
            });
        });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 解析池满：回失败让调用方走嗅探/直连，不无限排队等
            main.post(() -> { if (!token.cancelled()) cb.onResult(null, null, null); });
        }
    }


    /** 诊断版状态行头：候选 type 构成、默认解析器、提交顺序。
     *  只露名字与 type，绝不露接口/解析地址与 token。 */
    private static String diagHeader(LinkedHashMap<String, String> jx,
                                     List<ParseBean> extBeans,
                                     ParseBean only, String flag) {
        int[] counts = new int[5];
        String defText = "无";
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            if (beans != null) for (ParseBean b : beans) {
                if (b != null && b.getType() >= 0 && b.getType() < counts.length)
                    counts[b.getType()]++;
            }
            ParseBean def = ApiConfig.get().getDefaultParse();
            if (def != null) defText = def.getName() + "(t" + def.getType() + ")";
        } catch (Throwable ignored) {}
        StringBuilder sb = new StringBuilder("诊断 flag=")
                .append(TextUtils.isEmpty(flag) ? "-" : flag)
                .append(" 默认=").append(defText)
                .append(" parses t0=").append(counts[0])
                .append(" t1=").append(counts[1])
                .append(" t2=").append(counts[2])
                .append(" t3=").append(counts[3])
                .append(" t4=").append(counts[4]);
        if (only != null) sb.append(" 指定=").append(only.getName())
                .append("(t").append(only.getType()).append(")");
        sb.append("\n候选顺序:");
        boolean first = true;
        for (String key : jx.keySet()) {
            if (!first) sb.append(">");
            sb.append(key.split("\u0001")[0]);
            first = false;
        }
        for (ParseBean b : extBeans) {
            if (!first) sb.append(">");
            sb.append(b.getName()).append("(t").append(b.getType()).append(")");
            first = false;
        }
        if (first) sb.append("无");
        try { sb.append("\n代理:").append(JarLoader.proxyDiag()); }
        catch (Throwable ignored) {}
        return sb.toString();
    }

    /** 同名解析器不互相覆盖：键带序号，显示名在 JsonParallel 剥回。 */
    private static String uniqueJxKey(LinkedHashMap<String, String> jx,
                                      String name) {
        String base = TextUtils.isEmpty(name) ? "解析" : name;
        return jx.containsKey(base) ? base + "\u0001" + jx.size() : base;
    }

    /** 一条 type1 候选入并发名单：ext 头直取、为空源头兜底（默影视）。 */
    private static void addJxCandidate(LinkedHashMap<String, String> jx,
                                       Map<String, Map<String, String>> jxHeaders,
                                       ParseBean bean,
                                       Map<String, String> mainHeaders) {
        String u = bean.getUrl();
        if (TextUtils.isEmpty(u) || !u.startsWith("http")) return;
        try { u = bean.mixUrl(); } catch (Throwable ignored) {}
        if (TextUtils.isEmpty(u)) return;
        String key = uniqueJxKey(jx, bean.getName());
        jx.put(key, u);
        Map<String, String> h = parseBeanHeaders(bean);
        if (h.isEmpty() && mainHeaders != null) h = new HashMap<>(mainHeaders);
        if (!h.isEmpty()) jxHeaders.put(key, h);
    }

    /** type4 聚合：type0/1 候选里 flag 匹配的优先（照原版 superParse 口径）。 */
    private static void collectSuperParse(LinkedHashMap<String, String> jx,
                                          Map<String, Map<String, String>> jxHeaders,
                                          List<ParseBean> extBeans, String flag,
                                          Map<String, String> mainHeaders) {
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            if (beans == null) return;
            List<ParseBean> matched = new ArrayList<>();
            List<ParseBean> all = new ArrayList<>();
            for (ParseBean b : beans) {
                if (b == null || (b.getType() != 0 && b.getType() != 1)) continue;
                all.add(b);
                if (parserMatchesFlag(b, flag)) matched.add(b);
            }
            List<ParseBean> pool = matched.isEmpty() ? all : matched;
            ParseBean def = null;
            try { def = ApiConfig.get().getDefaultParse(); }
            catch (Throwable ignored) {}
            List<ParseBean> ordered = new ArrayList<>();
            for (ParseBean b : pool)
                if (b.getType() == 1 && def != null && b.getName() != null
                        && b.getName().equals(def.getName()))
                    ordered.add(b);
            for (ParseBean b : pool)
                if (b.getType() == 1 && !ordered.contains(b))
                    ordered.add(b);
            if (isMangoFlag(flag)) sortMangoParsersFirst(ordered);
            for (ParseBean b : ordered)
                addJxCandidate(jx, jxHeaders, b, mainHeaders);
        } catch (Throwable ignored) {}
    }

    /** 芒果 flag 判定（站源 flag 常见 mgtv/芒果/imgo）。 */
    private static boolean isMangoFlag(String flag) {
        if (TextUtils.isEmpty(flag)) return false;
        String f = flag.toLowerCase(java.util.Locale.ROOT);
        return f.contains("mgtv") || f.contains("imgo")
                || f.contains("mango") || f.contains("芒果");
    }

    /** 芒果排除超级解析抢先：官解/官方/4K 解析排到最前先提交，
     *  超级解析排最后只作失败回退，其余短窗收集选最高。 */
    private static void sortMangoParsersFirst(List<ParseBean> ordered) {
        ordered.sort((a, b) -> Integer.compare(
                mangoParserPriority(b), mangoParserPriority(a)));
    }

    private static int mangoParserPriority(ParseBean bean) {
        if (bean == null) return 0;
        String name = bean.getName() == null ? ""
                : bean.getName().toLowerCase(java.util.Locale.ROOT);
        String url = bean.getUrl() == null ? "" : bean.getUrl();
        if (name.contains("官解") || name.contains("官方")
                || JsonParallel.isLoopbackProxy(url)) return 100;
        if (name.contains("超级")) return -10;
        if (name.contains("4k") || name.contains("2160")
                || name.contains("原画") || name.contains("uhd")) return 80;
        return 0;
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
                if (beans != null) for (ParseBean b : beans) {
                    if (b != null && b.getType() == 1) {
                        String u = b.getUrl();
                        try { u = b.mixUrl(); } catch (Throwable ignored) {}
                        jsonParsers.put(b.getName(), u);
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
                                 WebSniffer.Callback cb) {
        List<WebSniffer.Candidate> candidates = new ArrayList<>();
        if (!TextUtils.isEmpty(playUrl) && playUrl.startsWith("http")
                && !playUrl.startsWith("json:") && !playUrl.startsWith("parse:"))
            candidates.add(new WebSniffer.Candidate(playUrl + pageUrl, headers,
                    click, firstName));
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            ParseBean def = null;
            try { def = ApiConfig.get().getDefaultParse(); } catch (Throwable ignored) {}
            List<ParseBean> ordered = new ArrayList<>();
            if (def != null && def.getType() == 0) ordered.add(def);
            if (beans != null) for (ParseBean bean : beans) {
                if (bean != null && bean.getType() == 0 && bean != def)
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
            if (extObj.has("header")) holder.put("header", extObj.opt("header"));
            if (extObj.has("headers")) holder.put("headers", extObj.opt("headers"));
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
