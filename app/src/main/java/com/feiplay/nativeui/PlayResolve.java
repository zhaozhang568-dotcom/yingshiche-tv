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

    /** 解析结果：起播地址+请求头、整份画质清单、选中档、外挂字幕、源弹幕。 */
    static final class Resolved {
        String url = "";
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
        for (Quality q : out) {
            if (q.name.equals(name) && q.url.equals(url)) return;
        }
        out.add(new Quality(name, normalizeUrl(url), headers));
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

    /** 地址归一：video:// 剥前缀、// 补 https、本机代理（proxy:// 及
     *  写死的 127.0.0.1:任意端口/proxy）统一换成本壳代理。 */
    static String normalizeUrl(String raw) {
        String url = raw == null ? "" : raw.trim();
        if (url.startsWith("video://")) url = url.substring(8);
        if (url.startsWith("//")) url = "https:" + url;
        url = DefaultConfig.checkReplaceProxy(url);
        return url == null ? "" : url;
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
        resolve(activity, main, token, sourceKey, result, "",
                wantQualityName, interactive, stage, cb);
    }

    static void resolve(Activity activity, Handler main, Token token,
                        String sourceKey, JSONObject result, String lineFlag,
                        String wantQualityName, boolean interactive,
                        StageListener stage, Callback cb) {
        // 照手机 effectiveFlag：result flag 为空时用线路 flag，
        // 不能只认 result（源返回 flag:"" 时 has() 还挡住补写）。
        final String effectiveFlag = !TextUtils.isEmpty(result == null ? ""
                : result.optString("flag", "").trim())
                ? result.optString("flag", "").trim()
                : (lineFlag == null ? "" : lineFlag.trim());
        if (result == null) {
            cb.onDone(null, "解析失败", false);
            return;
        }
        Resolved resolved = new Resolved();
        Map<String, String> mainHeaders = headers(result);
        resolved.qualities.addAll(qualities(result, mainHeaders));
        // 每档画质地址同样带账号（切画质走档位自己的地址+头）
        for (int i = 0; i < resolved.qualities.size(); i++) {
            Quality q = resolved.qualities.get(i);
            Resolved tmp = new Resolved();
            tmp.url = q.url;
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
        if (TextUtils.isEmpty(result.optString("flag", "").trim())
                && !effectiveFlag.isEmpty()) {
            try { result.put("flag", effectiveFlag); } catch (Throwable ignored) {}
        }
        if (!needsWebParse(result, rawUrl)) {
            // parse=0 + 普通 playUrl 前缀：真地址 = 前缀 + 地址（照原版）
            resolved.url = normalizeUrl(playUrl + url);
            resolved.headers = urlHeaders == null ? new HashMap<>() : urlHeaders;
            applyUrlAuth(resolved);
            cb.onDone(resolved, null, false);
            return;
        }
        String click = result.optString("click", "");
        final String pageUrl = url;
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
            playUrl = named.getType() == 0 ? named.getUrl() : playUrl;
            if (named.getType() != 0) {
                // JSON/插件/聚合指定解析器：走 jsonParse 的指定通道
                final ParseBean only = named;
                if (stage != null) stage.onStage("json");
                jsonParse(main, token, pageUrl, "", only, effectiveFlag,
                        (parsedUrl, parsedHeaders) -> {
                            if (token.cancelled()) return;
                            if (!TextUtils.isEmpty(parsedUrl)) {
                                resolved.url = normalizeUrl(parsedUrl);
                                resolved.headers = parsedHeaders == null
                                        ? new HashMap<>() : parsedHeaders;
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
        // 真并发竞速（照手机 superParse）：JSON/插件解析与网页嗅探同时跑，
        // 先拿到地址者胜并取消另一边；不再 JSON 等满超时才开始嗅探、
        // 嗅探再逐个候选等满。预载不抢 WebView，保持顺序省资源。
        Token jsonToken = new Token();
        Token sniffToken = new Token();
        token.setCancelAction(() -> { jsonToken.cancel(); sniffToken.cancel(); });
        AtomicBoolean done = new AtomicBoolean(false);
        AtomicBoolean jsonDone = new AtomicBoolean(false);
        AtomicBoolean sniffDone = new AtomicBoolean(false);
        String[] sniffError = {null};
        Runnable finishFail = () -> {
            if (!jsonDone.get() || !sniffDone.get()) return;
            if (!done.compareAndSet(false, true) || token.cancelled()) return;
            if (isWebPage(pageUrl)) {
                cb.onDone(null, TextUtils.isEmpty(sniffError[0])
                        ? "网页嗅探没找到视频，换一条线路" : sniffError[0], true);
            } else {
                if (stage != null) stage.onStage("direct");
                resolved.url = pageUrl;
                resolved.headers = urlHeaders == null
                        ? new HashMap<>() : urlHeaders;
                applyUrlAuth(resolved);
                cb.onDone(resolved, null, false);
            }
        };
        java.util.function.BiConsumer<String, Map<String, String>> finishOk =
                (winUrl, winHeaders) -> {
                    if (!done.compareAndSet(false, true) || token.cancelled()) return;
                    jsonToken.cancel();
                    sniffToken.cancel();
                    resolved.url = normalizeUrl(winUrl);
                    resolved.headers = winHeaders == null
                            ? new HashMap<>() : winHeaders;
                    applyUrlAuth(resolved);
                    cb.onDone(resolved, null, false);
                };
        Runnable startSniff = () -> webSniff(activity, sniffToken, pageUrl,
                parserPlayUrl, mainHeaders, click, sourceKey, interactive,
                effectiveFlag, (sniffedUrl, sniffedHeaders, error) -> {
                    if (token.cancelled() || done.get()) return;
                    if (!TextUtils.isEmpty(sniffedUrl)) {
                        finishOk.accept(sniffedUrl, sniffedHeaders);
                    } else {
                        sniffError[0] = error;
                        sniffDone.set(true);
                        finishFail.run();
                    }
                });
        jsonParse(main, jsonToken, url, parserPlayUrl, null,
                effectiveFlag, (parsedUrl, parsedHeaders) -> {
                    if (token.cancelled() || done.get()) return;
                    if (!TextUtils.isEmpty(parsedUrl)) {
                        finishOk.accept(parsedUrl, parsedHeaders);
                    } else {
                        jsonDone.set(true);
                        if (!interactive) {
                            if (stage != null) stage.onStage("sniff");
                            startSniff.run();
                        } else {
                            finishFail.run();
                        }
                    }
                });
        if (interactive) startSniff.run();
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
        void onResult(String url, Map<String, String> headers);
    }

    private static void jsonParse(Handler main, Token token, String pageUrl,
                                  String playUrl, JsonCallback cb) {
        jsonParse(main, token, pageUrl, playUrl, null, "", cb);
    }

    /**
     * JSON/插件/聚合解析（照原版 resolveParser）：type1 走 JsonParallel 并发；
     * type2 插件 jsonExt、type3 插件 jsonExtMix、type4 聚合按 flag 匹配
     * type0/1 候选。only 非空时只跑指定解析器（playUrl=parse:名字）。
     * 源 playUrl 前缀（json: 已剥）只作一条 type1 候选。
     */
    private static void jsonParse(Handler main, Token token, String pageUrl,
                                  String playUrl, ParseBean only, String flag,
                                  JsonCallback cb) {
        LinkedHashMap<String, String> jx = new LinkedHashMap<>();
        List<ParseBean> extBeans = new ArrayList<>();
        if (only != null) {
            if (only.getType() == 1) {
                String u = only.getUrl();
                try { u = only.mixUrl(); } catch (Throwable ignored) {}
                if (!TextUtils.isEmpty(u)) jx.put(only.getName(), u);
            } else if (only.getType() == 2 || only.getType() == 3) {
                extBeans.add(only);
            } else if (only.getType() == 4) {
                collectSuperParse(jx, extBeans, flag);
            }
        } else {
            if (!TextUtils.isEmpty(playUrl) && playUrl.startsWith("http"))
                jx.put("源解析", playUrl);
            try {
                List<ParseBean> beans = ApiConfig.get().getParseBeanList();
                // 照手机超级解析口径：flag 匹配的 type1 优先并发，
                // 有匹配只跑匹配的，没有才跑全部 type1；type2/3 带 flag。
                // flag 匹配只排优先，不砍候选：匹配的死了其余照样竞速
                // （run66 只跑匹配的，匹配全死就只剩嗅探）。同名解析器
                // 键去重防 LinkedHashMap 互相覆盖丢候选。
                List<ParseBean> ordered = new ArrayList<>();
                List<ParseBean> rest = new ArrayList<>();
                List<ParseBean> extRest = new ArrayList<>();
                if (beans != null) for (ParseBean bean : beans) {
                    if (bean == null) continue;
                    if (bean.getType() == 1) {
                        if (parserMatchesFlag(bean, flag)) ordered.add(bean);
                        else rest.add(bean);
                    } else if (bean.getType() == 2 || bean.getType() == 3) {
                        if (parserMatchesFlag(bean, flag)) extBeans.add(bean);
                        else extRest.add(bean);
                    }
                }
                ordered.addAll(rest);
                extBeans.addAll(extRest);
                for (ParseBean bean : ordered) {
                    String u = bean.getUrl();
                    if (TextUtils.isEmpty(u) || !u.startsWith("http")) continue;
                    try { u = bean.mixUrl(); } catch (Throwable ignored) {}
                    putParser(jx, bean.getName(), u);
                }
            } catch (Throwable ignored) {}
        }
        if (jx.isEmpty() && extBeans.isEmpty()) { cb.onResult(null, null); return; }
        try {
        PARSE_POOL.execute(() -> {
            String parsedUrl = null;
            Map<String, String> parsedHeaders = null;
            // 两段各自兜错：JSON 并发解析抛错不许连带插件解析器一起跳过
            // （旧版一个 try 包两段，第一段抛了第二段永远轮不到）。
            try {
                if (!jx.isEmpty() && !token.cancelled()) {
                    JSONObject r = JsonParallel.parse(jx, pageUrl);
                    if (r != null) {
                        String u = r.optString("url", "");
                        if (!TextUtils.isEmpty(u) && !u.equals(pageUrl)) {
                            parsedUrl = normalizeUrl(
                                    r.optString("playUrl", "") + normalizeUrl(u));
                            parsedHeaders = headers(r);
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
                    JSONObject payload = !TextUtils.isEmpty(r.optString("url", ""))
                            ? r : (data != null ? data : r);
                    String u = payload.optString("url", "");
                    if (!TextUtils.isEmpty(u) && !u.equals(pageUrl)) {
                        parsedUrl = normalizeUrl(payload.optString("playUrl",
                                r.optString("playUrl", "")) + normalizeUrl(u));
                        parsedHeaders = headers(payload);
                        if (parsedHeaders.isEmpty()) parsedHeaders = headers(r);
                    }
                }
            } catch (Throwable ignored) {}
            String fu = parsedUrl;
            Map<String, String> fh = parsedHeaders;
            main.post(() -> { if (!token.cancelled()) cb.onResult(fu, fh); });
        });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 解析池满：回失败让调用方走嗅探/直连，不无限排队等
            main.post(() -> { if (!token.cancelled()) cb.onResult(null, null); });
        }
    }

    /** type4 聚合：type0/1 候选里 flag 匹配的优先（照原版 superParse 口径）。 */
    private static void collectSuperParse(LinkedHashMap<String, String> jx,
                                          List<ParseBean> extBeans, String flag) {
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
            List<ParseBean> ordered = new ArrayList<>(matched);
            for (ParseBean b : all) if (!ordered.contains(b)) ordered.add(b);
            for (ParseBean b : ordered) {
                if (b.getType() != 1) continue; // type0 走后续嗅探候选
                String u = b.getUrl();
                try { u = b.mixUrl(); } catch (Throwable ignored) {}
                if (!TextUtils.isEmpty(u) && u.startsWith("http"))
                    putParser(jx, b.getName(), u);
            }
        } catch (Throwable ignored) {}
    }

    private static void putParser(LinkedHashMap<String, String> jx,
                                  String name, String url) {
        String key = TextUtils.isEmpty(name) ? "解析" + jx.size() : name;
        int n = 2;
        String base = key;
        while (jx.containsKey(key)) key = base + "#" + (n++);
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
                if (beans != null) for (ParseBean b : beans) {
                    if (b != null && b.getType() == 1) {
                        String u = b.getUrl();
                        try { u = b.mixUrl(); } catch (Throwable ignored) {}
                        putParser(jsonParsers, b.getName(), u);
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
                                 boolean interactive, String flag,
                                 WebSniffer.Callback cb) {
        List<WebSniffer.Candidate> candidates = new ArrayList<>();
        if (!TextUtils.isEmpty(playUrl) && playUrl.startsWith("http")
                && !playUrl.startsWith("json:") && !playUrl.startsWith("parse:"))
            candidates.add(new WebSniffer.Candidate(playUrl + pageUrl, headers, click));
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            ParseBean def = null;
            try { def = ApiConfig.get().getDefaultParse(); } catch (Throwable ignored) {}
            // 默认解析在前、flag 匹配次之、其余兜底，不砍候选
            // （嗅探链本身封顶 4 个，顺序即优先级）。
            List<ParseBean> ordered = new ArrayList<>();
            if (def != null && def.getType() == 0) ordered.add(def);
            if (beans != null) for (ParseBean bean : beans) {
                if (bean != null && bean.getType() == 0 && bean != def
                        && parserMatchesFlag(bean, flag)) ordered.add(bean);
            }
            if (beans != null) for (ParseBean bean : beans) {
                if (bean != null && bean.getType() == 0
                        && !ordered.contains(bean)) ordered.add(bean);
            }
            for (ParseBean bean : ordered) {
                String prefix = bean.getUrl();
                if (prefix == null) prefix = "";
                Map<String, String> beanHeaders = parseBeanHeaders(bean);
                candidates.add(new WebSniffer.Candidate(prefix + pageUrl,
                        beanHeaders.isEmpty() ? headers : beanHeaders,
                        TextUtils.isEmpty(click) ? bean.getClick() : click));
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
