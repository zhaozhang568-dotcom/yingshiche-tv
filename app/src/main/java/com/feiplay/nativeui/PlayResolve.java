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
        // proxy:// 与写死别家端口的本机 /proxy 地址都换成本壳代理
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
        return needsWebParse(result, url, result.optString("flag", ""));
    }

    static boolean needsWebParse(JSONObject result, String url,
                                 String effectiveFlag) {
        if (TextUtils.isEmpty(url)) return false;
        String playUrl = result.optString("playUrl", "").trim();
        if (url.startsWith("video://")) return true;
        if (playUrl.startsWith("json:") || playUrl.startsWith("parse:")) return true;
        if (result.optInt("jx", 0) == 1) return true;
        if (playUrl.isEmpty() && isVipFlag(effectiveFlag)) return true;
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
        if (result == null) {
            cb.onDone(null, "解析失败", false);
            return;
        }
        Resolved resolved = new Resolved();
        // 照手机端：线路 flag 由详情页传入，蜘蛛 playerContent 不回
        // flag 时也不能丢。丢了 VIP 判定失效，腾讯线不走默认解析，
        // 落 JSON 抢答拿坏地址就播放失败换源。
        String effectiveFlag = result.optString("flag", "");
        if (TextUtils.isEmpty(effectiveFlag)) effectiveFlag = lineFlag == null ? "" : lineFlag;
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
        if (!needsWebParse(result, rawUrl, effectiveFlag)) {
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
                jsonParse(main, token, pageUrl, "", only, effectiveFlag,
                        (parsedUrl, parsedHeaders, parsedFrom) -> {
                            if (token.cancelled()) return;
                            if (!TextUtils.isEmpty(parsedUrl)) {
                                resolved.from = TextUtils.isEmpty(parsedFrom)
                                        ? only.getName() : parsedFrom;
                                resolved.url = attachSiteKey(
                                        normalizeUrl(parsedUrl), sourceKey);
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
        // 接口要解析列表（jx=1 / VIP flag，如腾讯视频线）时照手机端
        // 超级解析竞速：JSON 并发与默认解析嗅探谁先拿到验活通过的
        // 地址谁起播（见下面 type0 分支）。指定解析器（parse:名字）
        // 已在上面处理，
        // playUrl 非空的源解析前缀不走这条。
        boolean userJxList = result.optInt("jx", 0) == 1
                || (playUrl.isEmpty()
                        && isVipFlag(effectiveFlag));
        if (userJxList && specifiedName.isEmpty() && playUrl.isEmpty()) {
            ParseBean def = null;
            try {
                def = ApiConfig.get().getDefaultParse();
                // 解析器 ext 里声明了处理这个 flag（如腾讯视频）的
                // type0 优先（如手机端提示的 4K官解）：TV 默认解析
                // 是自动选的，不一定就是它，按 flag 对上才算调用对。
                String flag = effectiveFlag;
                List<ParseBean> beans =
                        ApiConfig.get().getParseBeanList();
                if (beans != null) for (ParseBean b : beans) {
                    if (b != null && b.getType() == 0
                            && !TextUtils.isEmpty(b.getUrl())
                            && parserMatchesFlag(b, flag)) {
                        def = b;
                        break;
                    }
                }
            } catch (Throwable ignored) {}
            if (def != null && def.getType() == 0
                    && !TextUtils.isEmpty(def.getUrl())) {
                // 不能只跑默认 type0 网页嗅探：嗅探候选逐个试、单候选
                // 等待又长，之前 JSON 并发秒回的腾讯线会被拖成半天
                // 嗅探。照手机端超级解析的竞速口径：JSON 并发先跑，
                // 2.5 秒没结果才把默认解析嗅探并行拉起来兜底，
                // 谁先拿到验活通过的地址谁起播，另一边立刻取消。
                // JSON 赢家是本地死地址（探活不过）不算赢，等嗅探；
                // 两边都失败才报错/直连，不再串行等满两段。
                final ParseBean defBean = def;
                Map<String, String> defHeaders = parseBeanHeaders(defBean);
                final Map<String, String> sniffHeaders =
                        defHeaders.isEmpty() ? mainHeaders : defHeaders;
                final String sniffClick =
                        TextUtils.isEmpty(click) ? defBean.getClick() : click;
                Token jsonToken = new Token();
                Token sniffToken = new Token();
                token.setCancelAction(() -> {
                    jsonToken.cancel();
                    sniffToken.cancel();
                });
                boolean[] done = {false};
                boolean[] jsonDone = {false};
                boolean[] sniffStarted = {false};
                boolean[] sniffDone = {false};
                String[] sniffError = {null};
                Runnable[] startSniffRace = new Runnable[1];
                Runnable[] finishIfBothFailed = new Runnable[1];
                finishIfBothFailed[0] = () -> {
                    if (done[0] || token.cancelled()) return;
                    if (!jsonDone[0] || !sniffDone[0]) return;
                    done[0] = true;
                    if (isWebPage(pageUrl)) {
                        cb.onDone(null, TextUtils.isEmpty(sniffError[0])
                                ? "网页嗅探没找到视频，换一条线路"
                                : sniffError[0], true);
                    } else {
                        if (stage != null) stage.onStage("direct");
                        resolved.url = attachSiteKey(pageUrl, sourceKey);
                        resolved.headers = urlHeaders == null
                                ? new HashMap<>() : urlHeaders;
                        applyUrlAuth(resolved);
                        cb.onDone(resolved, null, false);
                    }
                };
                startSniffRace[0] = () -> {
                    if (done[0] || sniffStarted[0] || token.cancelled())
                        return;
                    sniffStarted[0] = true;
                    if (stage != null) stage.onStage("sniff");
                    webSniff(activity, sniffToken, pageUrl,
                            defBean.getUrl(), sniffHeaders, sniffClick,
                            sourceKey, interactive, defBean.getName(),
                            (sniffedUrl, sniffedHeaders, sniffedFrom,
                             error) -> {
                                if (done[0] || token.cancelled()) return;
                                if (!TextUtils.isEmpty(sniffedUrl)) {
                                    done[0] = true;
                                    jsonToken.cancel();
                                    resolved.from = sniffedFrom == null
                                            ? "" : sniffedFrom;
                                    resolved.url = attachSiteKey(
                                            normalizeUrl(sniffedUrl),
                                            sourceKey);
                                    resolved.headers =
                                            sniffedHeaders == null
                                                    ? new HashMap<>()
                                                    : sniffedHeaders;
                                    applyUrlAuth(resolved);
                                    cb.onDone(resolved, null, false);
                                } else {
                                    sniffDone[0] = true;
                                    sniffError[0] = error;
                                    finishIfBothFailed[0].run();
                                }
                            });
                };
                if (stage != null) stage.onStage("json");
                jsonParse(main, jsonToken, pageUrl, "", null,
                        effectiveFlag,
                        (parsedUrl, parsedHeaders, parsedFrom) -> {
                            if (done[0] || token.cancelled()) return;
                            if (TextUtils.isEmpty(parsedUrl)) {
                                jsonDone[0] = true;
                                // JSON 已失败就别再等延时，立刻嗅探
                                startSniffRace[0].run();
                                finishIfBothFailed[0].run();
                                return;
                            }
                            String candidate = attachSiteKey(
                                    normalizeUrl(parsedUrl), sourceKey);
                            Map<String, String> candidateHeaders =
                                    parsedHeaders == null
                                            ? new HashMap<>()
                                            : parsedHeaders;
                            probeLoopback(main, jsonToken, candidate,
                                    candidateHeaders, ok -> {
                                if (done[0] || token.cancelled()) return;
                                if (ok) {
                                    done[0] = true;
                                    sniffToken.cancel();
                                    resolved.from = parsedFrom == null
                                            ? "" : parsedFrom;
                                    resolved.url = candidate;
                                    resolved.headers = candidateHeaders;
                                    applyUrlAuth(resolved);
                                    cb.onDone(resolved, null, false);
                                } else {
                                    // 本地死地址不算赢，等嗅探兜底
                                    jsonDone[0] = true;
                                    startSniffRace[0].run();
                                    finishIfBothFailed[0].run();
                                }
                            });
                        });
                main.postDelayed(() -> startSniffRace[0].run(), 2500);
                return;
            }
            if (def != null && def.getType() != 0) {
                final ParseBean only = def;
                final String fallbackPlayUrl = playUrl;
                if (stage != null) stage.onStage("json");
                jsonParse(main, token, pageUrl, "", only,
                        effectiveFlag,
                        (parsedUrl, parsedHeaders, parsedFrom) -> {
                            if (token.cancelled()) return;
                            if (!TextUtils.isEmpty(parsedUrl)) {
                                String candidate = attachSiteKey(
                                        normalizeUrl(parsedUrl), sourceKey);
                                Map<String, String> candidateHeaders =
                                        parsedHeaders == null
                                                ? new HashMap<>()
                                                : parsedHeaders;
                                probeLoopback(main, token, candidate,
                                        candidateHeaders, ok -> {
                                    if (token.cancelled()) return;
                                    if (ok) {
                                        resolved.from = TextUtils.isEmpty(
                                                parsedFrom)
                                                ? only.getName()
                                                : parsedFrom;
                                        resolved.url = candidate;
                                        resolved.headers = candidateHeaders;
                                        applyUrlAuth(resolved);
                                        cb.onDone(resolved, null, false);
                                    } else {
                                        startSniff(activity, main, token,
                                                resolved, pageUrl, fallbackPlayUrl,
                                                mainHeaders, click,
                                                sourceKey, interactive,
                                                stage, urlHeaders,
                                                "源解析", cb);
                                    }
                                });
                            } else {
                                startSniff(activity, main, token, resolved,
                                        pageUrl, fallbackPlayUrl, mainHeaders,
                                        click, sourceKey, interactive,
                                        stage, urlHeaders, "源解析", cb);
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
        jsonParse(main, token, url, parserPlayUrl,
                (parsedUrl, parsedHeaders, parsedFrom) -> {
            if (token.cancelled()) return;
            if (!TextUtils.isEmpty(parsedUrl)) {
                String candidate = attachSiteKey(
                        normalizeUrl(parsedUrl), sourceKey);
                Map<String, String> candidateHeaders = parsedHeaders == null
                        ? new HashMap<>() : parsedHeaders;
                // JSON 并发抢答只认第一个非空地址，不验活：赢家给的
                // 本地代理地址在有些盒子上直接 404（处理器没挂上），
                // 接受了就 EXO 出错、重解析还是它、切 MPV 同地址
                // 还是 404。本地地址先探活，404 就当没解析成，
                // 落到网页嗅探（默认解析器）兜底。远程地址不探，
                // 防一次性签名地址被探活请求烧掉。
                probeLoopback(main, token, candidate, candidateHeaders, ok -> {
                    if (token.cancelled()) return;
                    if (ok) {
                        resolved.from = "源解析".equals(parsedFrom)
                                && !"源解析".equals(sniffFirstName)
                                ? sniffFirstName
                                : (parsedFrom == null ? "" : parsedFrom);
                        resolved.url = candidate;
                        resolved.headers = candidateHeaders;
                        applyUrlAuth(resolved);
                        cb.onDone(resolved, null, false);
                    } else {
                        startSniff(activity, main, token, resolved,
                                pageUrl, parserPlayUrl, mainHeaders, click,
                                sourceKey, interactive, stage, urlHeaders,
                                sniffFirstName, cb);
                    }
                });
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
                        // 状态码 200 也可能是代理回的纯文本错误页：
                        // m3u8 地址必须真回播放列表才算活，否则落嗅探
                        // 用默认解析器兜底，不拿错误页去起播换源。
                        boolean wantM3u8 = url.contains("kind=m3u8")
                                || url.contains(".m3u8");
                        try (InputStream in = conn.getInputStream()) {
                            byte[] buf = new byte[512];
                            int n = in.read(buf);
                            if (wantM3u8) {
                                String head = n > 0
                                        ? new String(buf, 0, n, "UTF-8")
                                        : "";
                                ok = head.contains("#EXTM3U");
                            }
                        } catch (Throwable ignored) {
                            if (wantM3u8) ok = false;
                        }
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
        void onResult(String url, Map<String, String> headers, String from);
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
                if (beans != null) for (ParseBean bean : beans) {
                    if (bean == null) continue;
                    if (bean.getType() == 1) {
                        String u = bean.getUrl();
                        if (TextUtils.isEmpty(u) || !u.startsWith("http")) continue;
                        try { u = bean.mixUrl(); } catch (Throwable ignored) {}
                        jx.put(TextUtils.isEmpty(bean.getName())
                                ? "解析" + jx.size() : bean.getName(), u);
                    } else if (bean.getType() == 2 || bean.getType() == 3) {
                        extBeans.add(bean);
                    }
                }
            } catch (Throwable ignored) {}
        }
        if (jx.isEmpty() && extBeans.isEmpty()) { cb.onResult(null, null, null); return; }
        try {
        PARSE_POOL.execute(() -> {
            String parsedUrl = null;
            Map<String, String> parsedHeaders = null;
            String parsedFrom = null;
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
                        parsedFrom = bean.getName();
                    }
                }
            } catch (Throwable ignored) {}
            String fu = parsedUrl;
            Map<String, String> fh = parsedHeaders;
            String ff = parsedFrom;
            main.post(() -> { if (!token.cancelled()) cb.onResult(fu, fh, ff); });
        });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 解析池满：回失败让调用方走嗅探/直连，不无限排队等
            main.post(() -> { if (!token.cancelled()) cb.onResult(null, null, null); });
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
            for (ParseBean b : (matched.isEmpty() ? all : matched)) {
                if (b.getType() != 1) continue; // type0 走后续嗅探候选
                String u = b.getUrl();
                try { u = b.mixUrl(); } catch (Throwable ignored) {}
                if (!TextUtils.isEmpty(u) && u.startsWith("http"))
                    jx.put(TextUtils.isEmpty(b.getName()) ? "解析" + jx.size() : b.getName(), u);
            }
        } catch (Throwable ignored) {}
    }

    private static boolean parserMatchesFlag(ParseBean bean, String flag) {
        if (TextUtils.isEmpty(flag)) return false;
        try {
            JSONObject ext = new JSONObject(bean.getExt() == null ? "" : bean.getExt());
            JSONArray flags = ext.optJSONArray("flag");
            if (flags == null) return false;
            for (int i = 0; i < flags.length(); i++) {
                String f = flags.optString(i);
                if (flag.equals(f) || flag.contains(f) || f.contains(flag))
                    return true;
                // ext 里常写 qq/qiyi/youku/mgtv，线路 flag 是中文名
                String[][] alias = {{"qq", "腾讯"}, {"qiyi", "爱奇艺"},
                        {"youku", "优酷"}, {"mgtv", "芒果"},
                        {"bilibili", "哔哩"}, {"bili", "哔哩"}};
                for (String[] a : alias)
                    if ((a[0].equalsIgnoreCase(f) && flag.contains(a[1]))
                            || (a[1].equals(f) && flag.toLowerCase(Locale.ROOT).contains(a[0])))
                        return true;
            }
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
        // 默认解析器先行时首候选与默认候选会重复，同一地址只嗅一次
        java.util.Set<String> seen = new java.util.HashSet<>();
        candidates.removeIf(c -> !seen.add(c.url));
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
