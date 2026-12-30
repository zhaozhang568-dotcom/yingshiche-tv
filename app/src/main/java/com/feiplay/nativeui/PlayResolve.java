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
            this.headers = headers == null ? new LinkedHashMap<>()
                    : new LinkedHashMap<>(headers);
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
        if (url.startsWith("proxy://")
                || url.startsWith("http://127.0.0.1:")
                || url.startsWith("http://localhost:"))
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
     * 是否需解析（照默影视判定）：needParse = parse==1 || jx==1；
     * shouldUseParse = playUrl 为空且 flag 在接口配置 flags 里，或 jx==1。
     * playUrl 是 json:/parse: 指定解析器也走解析。线路名（如腾讯视频）
     * 绝不参与判定，直链/本地代理不被送解析换坏地址；parse/jx/flag
     * 都没给就不解析，原地址直连。
     */
    static boolean needsWebParse(JSONObject result, String url) {
        if (TextUtils.isEmpty(url)) return false;
        String playUrl = result.optString("playUrl", "").trim();
        if (playUrl.startsWith("json:") || playUrl.startsWith("parse:")) return true;
        if (result.optInt("jx", 0) == 1) return true;
        if (result.optInt("parse", 0) == 1) return true;
        return playUrl.isEmpty() && isVipFlag(result.optString("flag", ""));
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
        // 当前播放站源真实写入：本地 proxy 按它分流，不按首页源猜
        try { ApiConfig.get().setCurrentPlaySourceKey(sourceKey); }
        catch (Throwable ignored) {}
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
        if (!needsWebParse(result, rawUrl)) {
            // parse=0 + 普通 playUrl 前缀：真地址 = 前缀 + 地址（照原版）
            resolved.url = normalizeUrl(playUrl + url);
            resolved.headers = checkUa(urlHeaders);
            applyUrlAuth(resolved);
            cb.onDone(resolved, null, false);
            return;
        }
        String click = result.optString("click", "");
        final String pageUrl = url;
        final Map<String, String> sourceHeaders = urlHeaders;
        final String flag = result.optString("flag", "");
        // 解析执行照默影视：普通解析单发（默认解析器，配置存名匹配
        // 否则 parses[0]，含自动加的超级解析）；只有 type4 超级解析
        // 才竞速。失败停在这里报错，不自动换解析器/换源/跳内核，
        // 换靠手动选解析器或换线路。
        if (playUrl.startsWith("json:")) {
            String jsonPrefix = playUrl.substring(5);
            if (stage != null) stage.onStage("json");
            LinkedHashMap<String, String> jx = new LinkedHashMap<>();
            jx.put("指定解析", jsonPrefix);
            jsonParse(main, token, pageUrl, jx, new ArrayList<>(), flag,
                    (parsedUrl, parsedHeaders) -> finishParsed(token, resolved,
                            sourceHeaders, parsedUrl, parsedHeaders,
                            "指定解析器没返回播放地址，换一条线路", cb));
            return;
        }
        if (playUrl.startsWith("parse:")) {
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
            runParser(activity, main, token, sourceKey, interactive, stage,
                    click, flag, pageUrl, sourceHeaders, resolved, cb, named);
            return;
        }
        if (!playUrl.isEmpty() && playUrl.startsWith("http")) {
            // 源 playUrl 前缀：单发网页解析（前缀+页面地址嗅探一次）
            if (stage != null) stage.onStage("sniff");
            List<WebSniffer.Candidate> candidates = new ArrayList<>();
            candidates.add(new WebSniffer.Candidate(
                    playUrl + pageUrl, checkUa(mainHeaders), click));
            webSniff(activity, token, sourceKey, interactive, candidates,
                    (sniffedUrl, sniffedHeaders, error) -> {
                        if (token.cancelled()) return;
                        if (!TextUtils.isEmpty(sniffedUrl)) {
                            finishParsed(token, resolved, sourceHeaders,
                                    sniffedUrl, sniffedHeaders, null, cb);
                        } else {
                            cb.onDone(null, TextUtils.isEmpty(error)
                                    ? "网页解析没找到视频，换一条线路" : error, true);
                        }
                    });
            return;
        }
        ParseBean def = null;
        try { def = ApiConfig.get().getDefaultParse(); } catch (Throwable ignored) {}
        if (def == null) {
            try {
                List<ParseBean> beans = ApiConfig.get().getParseBeanList();
                if (beans != null && !beans.isEmpty()) def = beans.get(0);
            } catch (Throwable ignored) {}
        }
        if (def == null) {
            cb.onDone(null, "接口未配置解析器（parses 为空），无法解析，"
                    + "请换接口或在设置里选解析器", false);
            return;
        }
        runParser(activity, main, token, sourceKey, interactive, stage,
                click, flag, pageUrl, sourceHeaders, resolved, cb, def);
    }

    /** 解析成功统一收尾：headers 源+赢家合并、删 Range、checkUa、带账号。 */
    private static void finishParsed(Token token, Resolved resolved,
                                     Map<String, String> sourceHeaders,
                                     String parsedUrl,
                                     Map<String, String> parsedHeaders,
                                     String failError, Callback cb) {
        if (token.cancelled()) return;
        if (TextUtils.isEmpty(parsedUrl)) {
            cb.onDone(null, failError == null
                    ? "解析没返回播放地址，换一条线路" : failError, true);
            return;
        }
        resolved.url = normalizeUrl(parsedUrl);
        resolved.headers = mergedHeaders(sourceHeaders, parsedHeaders);
        applyUrlAuth(resolved);
        cb.onDone(resolved, null, false);
    }

    /**
     * 单发一个解析器（type4 除外）：type0 网页嗅探一次、type1 JSON
     * 单发、type2/3 插件单发；type4 超级解析 JSON 并发竞速，失败再
     * Web 候选串行嗅探。首胜只回调一次（jsonParse/webSniff 内部保证）。
     */
    private static void runParser(Activity activity, Handler main, Token token,
                                  String sourceKey, boolean interactive,
                                  StageListener stage, String click, String flag,
                                  String pageUrl,
                                  Map<String, String> sourceHeaders,
                                  Resolved resolved, Callback cb,
                                  ParseBean bean) {
        int type = bean.getType();
        if (type == 0) {
            if (stage != null) stage.onStage("sniff");
            String prefix = bean.getUrl() == null ? "" : bean.getUrl();
            Map<String, String> candHeaders = mergedHeaders(
                    sourceHeaders, parseBeanHeaders(bean));
            List<WebSniffer.Candidate> candidates = new ArrayList<>();
            candidates.add(new WebSniffer.Candidate(prefix + pageUrl,
                    candHeaders, TextUtils.isEmpty(click) ? bean.getClick() : click));
            webSniff(activity, token, sourceKey, interactive, candidates,
                    (sniffedUrl, sniffedHeaders, error) -> {
                        if (token.cancelled()) return;
                        if (!TextUtils.isEmpty(sniffedUrl)) {
                            finishParsed(token, resolved, sourceHeaders,
                                    sniffedUrl, sniffedHeaders, null, cb);
                        } else {
                            cb.onDone(null, TextUtils.isEmpty(error)
                                    ? "网页解析没找到视频，换一条线路" : error, true);
                        }
                    });
            return;
        }
        if (stage != null) stage.onStage("json");
        LinkedHashMap<String, String> jx = new LinkedHashMap<>();
        List<ParseBean> extBeans = new ArrayList<>();
        List<ParseBean> webBeans = new ArrayList<>();
        if (type == 1) {
            String u = bean.getUrl();
            try { u = bean.mixUrl(); } catch (Throwable ignored) {}
            if (!TextUtils.isEmpty(u) && u.startsWith("http"))
                jx.put(TextUtils.isEmpty(bean.getName()) ? "解析" : bean.getName(), u);
        } else if (type == 2 || type == 3) {
            extBeans.add(bean);
        } else if (type == 4) {
            collectSuperParse(jx, extBeans, webBeans, flag);
        }
        if (jx.isEmpty() && extBeans.isEmpty() && webBeans.isEmpty()) {
            cb.onDone(null, "解析器「" + bean.getName()
                    + "」没有可用地址，换一条线路", true);
            return;
        }
        jsonParse(main, token, pageUrl, jx, extBeans, flag,
                (parsedUrl, parsedHeaders) -> {
                    if (token.cancelled()) return;
                    if (!TextUtils.isEmpty(parsedUrl)) {
                        finishParsed(token, resolved, sourceHeaders,
                                parsedUrl, parsedHeaders, null, cb);
                        return;
                    }
                    if (webBeans.isEmpty()) {
                        cb.onDone(null, "解析没返回播放地址，换一条线路", true);
                        return;
                    }
                    // 超级解析 Web 候选串行嗅探（JSON 竞速全败后才走）
                    if (stage != null) stage.onStage("sniff");
                    List<WebSniffer.Candidate> candidates = new ArrayList<>();
                    for (ParseBean web : webBeans) {
                        String prefix = web.getUrl() == null ? "" : web.getUrl();
                        candidates.add(new WebSniffer.Candidate(prefix + pageUrl,
                                mergedHeaders(sourceHeaders, parseBeanHeaders(web)),
                                TextUtils.isEmpty(click) ? web.getClick() : click));
                    }
                    webSniff(activity, token, sourceKey, interactive, candidates,
                            (sniffedUrl, sniffedHeaders, error) -> {
                                if (token.cancelled()) return;
                                if (!TextUtils.isEmpty(sniffedUrl)) {
                                    finishParsed(token, resolved, sourceHeaders,
                                            sniffedUrl, sniffedHeaders, null, cb);
                                } else {
                                    cb.onDone(null, TextUtils.isEmpty(error)
                                            ? "超级解析没找到视频，换一条线路"
                                            : error, true);
                                }
                            });
                });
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

    /** 自家 UA 保底：不伪装浏览器。源/解析器给了 UA 就用给的。 */
    static final String OWN_UA = "YingshicheTV/1.7.9 (Android TV)";

    static Map<String, String> checkUa(Map<String, String> headers) {
        Map<String, String> out = headers == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(headers);
        String ua = null;
        for (Map.Entry<String, String> e : out.entrySet())
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("User-Agent"))
                ua = e.getValue();
        if (ua == null || ua.trim().isEmpty())
            putHeader(out, "User-Agent", OWN_UA);
        return out;
    }

    /**
     * 源 headers 与解析赢家 headers 合并（赢家同名覆盖，源的
     * Referer/Cookie/UA 不被赢家整份替换丢掉）；解析成功删 Range，
     * 拷贝防串扰，最后 checkUa 保底。
     */
    static Map<String, String> mergedHeaders(Map<String, String> source,
                                             Map<String, String> winner) {
        Map<String, String> out = new LinkedHashMap<>();
        if (source != null)
            for (Map.Entry<String, String> e : source.entrySet())
                putHeader(out, e.getKey(), e.getValue());
        if (winner != null)
            for (Map.Entry<String, String> e : winner.entrySet())
                putHeader(out, e.getKey(), e.getValue());
        java.util.Iterator<String> it = out.keySet().iterator();
        while (it.hasNext())
            if ("Range".equalsIgnoreCase(it.next())) it.remove();
        return checkUa(out);
    }

    /** 解析成功地址有效性：非空、不等于页面地址、长度大于 40。 */
    private static boolean validParsedUrl(String url, String pageUrl) {
        return !TextUtils.isEmpty(url) && url.length() > 40
                && !url.equals(pageUrl);
    }

    private interface JsonCallback {
        void onResult(String url, Map<String, String> headers);
    }

    /**
     * JSON/插件解析执行：jx 是已选定的候选表——普通解析只有一条
     * （单发），超级解析才是多条并发竞速（JsonParallel 首胜返回）。
     * 成功判定 url 长度大于 40 且不等于页面地址。插件解析器同理：
     * 普通单发一条，超级解析不含插件。回调只发一次。
     */
    private static void jsonParse(Handler main, Token token, String pageUrl,
                                  LinkedHashMap<String, String> jx,
                                  List<ParseBean> extBeans, String flag,
                                  JsonCallback cb) {
        if (jx.isEmpty() && extBeans.isEmpty()) { cb.onResult(null, null); return; }
        try {
        PARSE_POOL.execute(() -> {
            String parsedUrl = null;
            Map<String, String> parsedHeaders = null;
            try {
                if (!jx.isEmpty() && !token.cancelled()) {
                    JSONObject r = JsonParallel.parse(jx, pageUrl);
                    if (r != null) {
                        String u = r.optString("url", "");
                        String full = normalizeUrl(
                                r.optString("playUrl", "") + normalizeUrl(u));
                        if (validParsedUrl(full, pageUrl)) {
                            parsedUrl = full;
                            parsedHeaders = headers(r);
                        }
                    }
                }
            } catch (Throwable ignored) {}
            try {
                for (ParseBean bean : extBeans) {
                    if (parsedUrl != null || token.cancelled()) break;
                    JSONObject r = extensionParse(bean, flag, pageUrl);
                    if (r == null) continue;
                    JSONObject data = r.optJSONObject("data");
                    JSONObject payload = !TextUtils.isEmpty(r.optString("url", ""))
                            ? r : (data != null ? data : r);
                    String u = payload.optString("url", "");
                    String full = normalizeUrl(payload.optString("playUrl",
                            r.optString("playUrl", "")) + normalizeUrl(u));
                    if (validParsedUrl(full, pageUrl)) {
                        parsedUrl = full;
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
            main.post(() -> { if (!token.cancelled()) cb.onResult(null, null); });
        }
    }

    /**
     * type4 超级解析候选：flag 匹配的 type0/1 优先（无匹配用全部）；
     * type1 进 JSON 并发竞速表，type0 进 Web 串行嗅探表。
     */
    private static void collectSuperParse(LinkedHashMap<String, String> jx,
                                          List<ParseBean> extBeans,
                                          List<ParseBean> webBeans,
                                          String flag) {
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
                if (b.getType() == 0) { webBeans.add(b); continue; }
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
     * 网页嗅探：候选由调用方选定（普通解析一条、超级解析串行多条），
     * 不再自己把全部 type0 解析器加裸页面地址排队试。嗅探会话挂到
     * token 上：取消这一轮只摘自己，不误伤别的请求。
     */
    private static void webSniff(Activity activity, Token token,
                                 String sourceKey, boolean interactive,
                                 List<WebSniffer.Candidate> candidates,
                                 WebSniffer.Callback cb) {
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
