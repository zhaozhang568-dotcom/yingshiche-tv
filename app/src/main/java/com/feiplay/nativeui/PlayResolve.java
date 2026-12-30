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
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 播放解析管线（整套重写，行为等价参考播放器的 ParseJob + PlaySpec）：
 *
 * 判定：needParse = parse==1 || jx==1；
 *       shouldUseParse = playUrl 为空且 flag 在接口配置 flags 里，或 jx==1。
 *       playUrl 是 json:/parse: 指定解析器时按指定走。
 *       三者都不成立才直连（真地址 = playUrl 前缀 + url）。
 * 执行：普通解析单发（默认解析器 = 配置存名匹配，否则 parses[0]），
 *       15 秒超时；只有接口自己配置的 type4 超级解析才竞速
 *       （JSON 并发 + Web 串行，首胜只回调一次，整体 90 秒）。
 *       needParse 但不 shouldUseParse 时走网页解析（playUrl 前缀 + 页面地址，
 *       前缀为空就嗅探页面本身），不拿默认解析器乱试。
 * 成功判定：解析返回 url 长度大于 40 且不等于页面地址；本地 proxy
 *       短地址例外（127.0.0.1/localhost/proxy:// 的 /proxy 地址本身
 *       可以短于 40，误杀会把站 spider 的直链判死）。
 * headers：一份到底，不合并。直连用源一份；解析成功用赢家一份
 *       （赢家为空才回源一份）；PlaySpec 拷贝防串扰；删 Range 与
 *       危险头（Host/Content-Length/Connection 等）；checkUa 保底
 *       只补播放层 UA。源 Host/Referer 不残留到赢家地址上。
 * 失败：停在当前线路明确报错，不自动换解析器/换源/换线/切内核，
 *       换靠手动选线路、刷新（重新解析）或手动切内核。
 */
final class PlayResolve {

    private PlayResolve() {}

    /** 解析执行池封顶：普通单发与超级竞速共用，取消只摘自己这一轮。 */
    private static final java.util.concurrent.ExecutorService PARSE_POOL =
            new java.util.concurrent.ThreadPoolExecutor(
                    Ui.lite32() ? 2 : 4, Ui.lite32() ? 2 : 4,
                    30, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(
                            Ui.lite32() ? 8 : 16),
                    r -> {
                        Thread t = new Thread(r, "parse-job");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    private static final int TIMEOUT_PARSE_DEF_SEC = 15;
    private static final int TIMEOUT_PARSE_SUPER_SEC = 90;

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
            this.headers = copyHeaders(headers);
        }
    }

    /**
     * PlaySpec 等价物：一次起播的地址 + 一份 headers 拷贝 + 画质/字幕/弹幕。
     * headers 进出都拷贝，解析/预载/切集之间不串扰。
     */
    static final class Resolved {
        String url = "";
        Map<String, String> headers = new LinkedHashMap<>();
        final List<Quality> qualities = new ArrayList<>();
        int qualityIndex = 0;
        final List<String[]> subs = new ArrayList<>();
        String danmakuUrl = "";

        void setHeaders(Map<String, String> map) {
            headers = copyHeaders(map);
        }
    }

    interface Callback {
        void onDone(Resolved resolved, String error, boolean webPage);
    }

    interface StageListener {
        void onStage(String stage);
    }

    // ------------------------------------------------------------ headers

    /** 危险头黑名单：带到赢家地址上会让服务端按错 Host/长度拒请求（403/404）。 */
    private static final Set<String> DANGEROUS_HEADERS = new HashSet<>(
            java.util.Arrays.asList(
                    "host", "content-length", "connection", "transfer-encoding",
                    "proxy-connection", "proxy-authorization", "keep-alive",
                    "te", "trailer", "upgrade", "accept-encoding",
                    "if-range", "if-none-match", "if-modified-since"));

    static Map<String, String> copyHeaders(Map<String, String> map) {
        return map == null ? new LinkedHashMap<>() : new LinkedHashMap<>(map);
    }

    /**
     * 一份 headers 定版：拷贝、删危险头与 Range、checkUa 保底。
     * 只处理这一份，绝不与另一份合并。
     */
    static Map<String, String> finalizeHeaders(Map<String, String> map) {
        Map<String, String> out = new LinkedHashMap<>();
        if (map != null) {
            for (Map.Entry<String, String> e : map.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                String name = e.getKey().trim();
                String value = e.getValue().trim();
                if (name.isEmpty() || value.isEmpty()
                        || "null".equalsIgnoreCase(value)) continue;
                String lower = name.toLowerCase(Locale.ROOT);
                if (DANGEROUS_HEADERS.contains(lower)
                        || "range".equals(lower)) continue;
                putHeader(out, name, value);
            }
        }
        return checkUa(out);
    }

    /**
     * 解析成功 headers：赢家一份；赢家为空才用源一份（参考实现
     * getHeader 为空回 parse 的 header，parse 的 header 即源 header）。
     */
    private static Map<String, String> winnerHeaders(
            Map<String, String> winner, Map<String, String> source) {
        if (winner != null && !winner.isEmpty())
            return finalizeHeaders(winner);
        return finalizeHeaders(source);
    }

    /** 播放层 UA 保底：自家 UA，不伪装浏览器；源/赢家给了 UA 就用给的。 */
    static final String PLAYBACK_UA = "YingshicheTV/1.7.9 (Android TV)";

    static Map<String, String> checkUa(Map<String, String> headers) {
        Map<String, String> out = copyHeaders(headers);
        String ua = null;
        for (Map.Entry<String, String> e : out.entrySet())
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("User-Agent"))
                ua = e.getValue();
        if (ua == null || ua.trim().isEmpty())
            putHeader(out, "User-Agent", PLAYBACK_UA);
        return out;
    }

    /**
     * 源 result 的 headers 读取：header 与 headers 两处都认（对象/数组/
     * JSON 字符串/文本行），顶层 ua/referer/cookie 也认。这是同一份
     * 源 headers 的不同写法归一，不是源与赢家合并。
     */
    static Map<String, String> headers(JSONObject result) {
        Map<String, String> out = new LinkedHashMap<>();
        if (result == null) return out;
        mergeHeaderValue(out, result.opt("header"));
        mergeHeaderValue(out, result.opt("headers"));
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

    private static void mergeHeaderValue(Map<String, String> out, Object value) {
        if (value == null || value == JSONObject.NULL) return;
        if (value instanceof JSONObject) {
            JSONObject obj = (JSONObject) value;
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
        String existing = null;
        for (String key : out.keySet()) {
            if (key.equalsIgnoreCase(k)) { existing = key; break; }
        }
        if (existing != null && !existing.equals(k)) out.remove(existing);
        out.put(k, v);
    }

    // ------------------------------------------------------------ 画质/字幕/弹幕

    static List<Quality> qualities(JSONObject result,
                                   Map<String, String> mainHeaders) {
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

    static List<String[]> subs(JSONObject result) {
        List<String[]> out = new ArrayList<>();
        if (result == null) return out;
        String[] keys = {"subtitle", "subtitles", "subs", "subt"};
        for (String key : keys) collectSubs(result.opt(key), out);
        Set<String> seen = new HashSet<>();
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
                        || item.startsWith("rtsp://") || item.startsWith("rtmp://")
                        || item.startsWith("proxy://"))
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
        return path.endsWith(".html") || path.endsWith(".htm")
                || path.endsWith(".php") || path.endsWith(".asp")
                || path.endsWith(".aspx") || path.endsWith(".jsp");
    }

    static boolean isDirectVideo(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.ROOT);
        return u.contains(".m3u8") || u.contains(".mp4") || u.contains(".mkv")
                || u.contains(".flv") || u.contains(".ts") || u.contains(".mpd")
                || u.startsWith("rtsp://") || u.startsWith("rtmp://");
    }

    private static final Set<String> MEDIA_EXT = new HashSet<>(
            java.util.Arrays.asList("m3u8", "mpd", "mp4", "m4v", "webm", "flv",
                    "avi", "mkv", "mov", "rm", "rmvb", "wmv", "mpg", "mpeg",
                    "mp3", "m4a", "aac", "ogg", "wav", "flac"));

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
     * 地址归一：video:// 剥前缀、// 补 https、proxy:// 换自家 9978。
     * 写死别家端口的 loopback 地址原样保留照播，不探活不改写：
     * 端口活着是人家本地服务，死了明确连接被拒报错，手动刷新。
     * HLS/DASH 直链永不改道。
     */
    static String normalizeUrl(String raw) {
        String url = raw == null ? "" : raw.trim();
        if (url.startsWith("video://")) url = url.substring(8);
        if (url.startsWith("//")) url = "https:" + url;
        if (url.startsWith("proxy://"))
            url = DefaultConfig.checkReplaceProxy(url);
        return url;
    }

    /** 本地 proxy 地址：站 spider 的直链入口，长度可以短于 40。 */
    static boolean isLocalProxyUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String u = url.trim();
        if (u.startsWith("proxy://")) return true;
        try {
            java.net.URI uri = new java.net.URI(u);
            String host = uri.getHost();
            if (!"127.0.0.1".equals(host)
                    && !"localhost".equalsIgnoreCase(host == null ? "" : host))
                return false;
            String path = uri.getPath() == null ? "" : uri.getPath();
            return path.equals("/proxy") || path.startsWith("/proxy/");
        } catch (Throwable e) { return false; }
    }

    /**
     * 解析成功判定：url 长度大于 40 且不等于页面地址。
     * 本地 proxy 短地址例外：http://127.0.0.1:9978/proxy?do=py 这类
     * 地址不到 40 字也是真直链，误杀会判死站 spider 返回。
     */
    static boolean validParsedUrl(String url, String pageUrl) {
        if (TextUtils.isEmpty(url) || url.equals(pageUrl)) return false;
        return url.length() > 40 || isLocalProxyUrl(url);
    }

    // ------------------------------------------------------------ 解析判定

    static boolean needParse(JSONObject result) {
        return result != null
                && (result.optInt("parse", 0) == 1
                || result.optInt("jx", 0) == 1);
    }

    static boolean shouldUseParse(JSONObject result) {
        if (result == null) return false;
        if (result.optInt("jx", 0) == 1) return true;
        String playUrl = result.optString("playUrl", "").trim();
        return playUrl.isEmpty() && isVipFlag(result.optString("flag", ""));
    }

    private static boolean isVipFlag(String flag) {
        if (TextUtils.isEmpty(flag)) return false;
        try {
            List<String> flags = ApiConfig.get().getVipParseFlags();
            return flags != null && flags.contains(flag);
        } catch (Throwable e) { return false; }
    }

    static boolean needsWebParse(JSONObject result, String url) {
        if (TextUtils.isEmpty(url) || result == null) return false;
        String playUrl = result.optString("playUrl", "").trim();
        return playUrl.startsWith("json:") || playUrl.startsWith("parse:")
                || needParse(result) || shouldUseParse(result);
    }

    // ------------------------------------------------------------ ParseJob

    /**
     * 把一次 playerContent 结果解析成可起播地址（详情/短剧/预载共用）。
     * interactive=false 是预载：嗅探不弹验证窗。结果回来先核 token。
     */
    static void resolve(Activity activity, Handler main, Token token,
                        String sourceKey, JSONObject result,
                        String wantQualityName, boolean interactive,
                        StageListener stage, Callback cb) {
        if (result == null) {
            cb.onDone(null, "解析失败", false);
            return;
        }
        Resolved spec = new Resolved();
        Map<String, String> sourceHeaders = headers(result);
        spec.qualities.addAll(qualities(result, sourceHeaders));
        for (int i = 0; i < spec.qualities.size(); i++) {
            Quality q = spec.qualities.get(i);
            Resolved tmp = new Resolved();
            tmp.url = q.url;
            tmp.setHeaders(q.headers);
            applyUrlAuth(tmp);
            if (!tmp.url.equals(q.url)
                    || tmp.headers.size() != q.headers.size()) {
                spec.qualities.set(i,
                        new Quality(q.name, tmp.url, tmp.headers));
            }
        }
        spec.qualityIndex = qualityIndexForName(spec.qualities, wantQualityName);
        spec.subs.addAll(subs(result));
        spec.danmakuUrl = danmakuUrl(result);

        String playUrl = result.optString("playUrl", "").trim();
        String flag = result.optString("flag", "");
        String click = result.optString("click", "");
        boolean specified = playUrl.startsWith("json:")
                || playUrl.startsWith("parse:");
        boolean need = needParse(result);
        boolean useParse = shouldUseParse(result);

        String mainUrl = pickPlayUrl(result.optString("url", ""));
        String url = mainUrl;
        Map<String, String> urlHeaders = sourceHeaders;
        if (!need && !useParse && !specified
                && spec.qualities.size() > 1) {
            url = spec.qualities.get(spec.qualityIndex).url;
            urlHeaders = spec.qualities.get(spec.qualityIndex).headers;
        }
        if (TextUtils.isEmpty(url) && !spec.qualities.isEmpty()) {
            url = spec.qualities.get(spec.qualityIndex).url;
            urlHeaders = spec.qualities.get(spec.qualityIndex).headers;
        }
        if (TextUtils.isEmpty(url)) {
            cb.onDone(null, "没拿到播放地址", false);
            return;
        }
        String pageUrl = normalizeUrl(url);

        if (!need && !useParse && !specified) {
            spec.url = normalizeUrl(playUrl + pageUrl);
            spec.setHeaders(finalizeHeaders(urlHeaders));
            applyUrlAuth(spec);
            cb.onDone(spec, null, false);
            return;
        }

        Job job = new Job(activity, main, token, sourceKey, interactive,
                stage, cb, spec, sourceHeaders, pageUrl, flag, click);
        if (playUrl.startsWith("json:")) {
            LinkedHashMap<String, String> jx = new LinkedHashMap<>();
            jx.put("指定解析", playUrl.substring(5));
            job.json(jx, TIMEOUT_PARSE_DEF_SEC, null);
            return;
        }
        if (playUrl.startsWith("parse:")) {
            String want = playUrl.substring(6);
            ParseBean named = findParse(want);
            if (named == null) {
                cb.onDone(null, "未找到指定解析器：" + want
                        + "，换一条线路", false);
                return;
            }
            job.runParser(named);
            return;
        }
        if (useParse) {
            ParseBean def = null;
            try { def = ApiConfig.get().getDefaultParse(); }
            catch (Throwable ignored) {}
            if (def == null) {
                cb.onDone(null, "接口未配置解析器（parses 为空），无法解析，"
                        + "请换接口或换一条线路", false);
                return;
            }
            job.runParser(def);
            return;
        }
        job.web(playUrl + pageUrl, sourceHeaders);
    }

    private static ParseBean findParse(String name) {
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            if (beans != null) for (ParseBean b : beans)
                if (b != null && name.equals(b.getName())) return b;
        } catch (Throwable ignored) {}
        return null;
    }

    /** 一轮解析任务：首胜只回调一次，失败停当前线路报错。 */
    private static final class Job {
        private final Activity activity;
        private final Handler main;
        private final Token token;
        private final String sourceKey;
        private final boolean interactive;
        private final StageListener stage;
        private final Callback cb;
        private final Resolved spec;
        private final Map<String, String> sourceHeaders;
        private final String pageUrl;
        private final String flag;
        private final String click;
        private final AtomicBoolean done = new AtomicBoolean(false);

        Job(Activity activity, Handler main, Token token, String sourceKey,
                boolean interactive, StageListener stage, Callback cb,
                Resolved spec, Map<String, String> sourceHeaders,
                String pageUrl, String flag, String click) {
            this.activity = activity;
            this.main = main;
            this.token = token;
            this.sourceKey = sourceKey;
            this.interactive = interactive;
            this.stage = stage;
            this.cb = cb;
            this.spec = spec;
            this.sourceHeaders = copyHeaders(sourceHeaders);
            this.pageUrl = pageUrl;
            this.flag = flag == null ? "" : flag;
            this.click = click == null ? "" : click;
        }

        private void success(String url, Map<String, String> winner) {
            if (token.cancelled() || !done.compareAndSet(false, true)) return;
            spec.url = normalizeUrl(url);
            spec.setHeaders(winnerHeaders(winner, sourceHeaders));
            applyUrlAuth(spec);
            cb.onDone(spec, null, false);
        }

        private void error(String msg) {
            if (token.cancelled() || !done.compareAndSet(false, true)) return;
            cb.onDone(null, msg, true);
        }

        void runParser(ParseBean bean) {
            int type = bean.getType();
            if (type == 0) {
                String prefix = bean.getUrl() == null ? "" : bean.getUrl();
                web(prefix + pageUrl, sourceHeaders,
                        TextUtils.isEmpty(click) ? bean.getClick() : click);
                return;
            }
            if (type == 1) {
                String u = bean.getUrl();
                try { u = bean.mixUrl(); } catch (Throwable ignored) {}
                if (TextUtils.isEmpty(u) || !u.startsWith("http")) {
                    error("解析器「" + bean.getName()
                            + "」没有可用地址，换一条线路");
                    return;
                }
                LinkedHashMap<String, String> jx = new LinkedHashMap<>();
                jx.put(TextUtils.isEmpty(bean.getName())
                        ? "解析" : bean.getName(), u);
                json(jx, TIMEOUT_PARSE_DEF_SEC, null);
                return;
            }
            if (type == 2 || type == 3) {
                extension(bean);
                return;
            }
            if (type == 4) {
                superParse();
                return;
            }
            error("解析器「" + bean.getName() + "」类型不支持，换一条线路");
        }

        private void superParse() {
            LinkedHashMap<String, String> jx = new LinkedHashMap<>();
            List<ParseBean> webs = new ArrayList<>();
            collectSuperParse(jx, webs, flag);
            if (jx.isEmpty() && webs.isEmpty()) {
                error("超级解析没有可用解析器，换一条线路");
                return;
            }
            long deadline = System.currentTimeMillis()
                    + TIMEOUT_PARSE_SUPER_SEC * 1000L;
            if (jx.isEmpty()) {
                webSerial(webs, deadline);
                return;
            }
            json(jx, TIMEOUT_PARSE_SUPER_SEC,
                    () -> webSerial(webs, deadline));
        }

        private void webSerial(List<ParseBean> webs, long deadlineMs) {
            if (token.cancelled() || done.get()) return;
            if (webs.isEmpty()
                    || System.currentTimeMillis() >= deadlineMs) {
                error("超级解析没找到视频，换一条线路");
                return;
            }
            if (stage != null) stage.onStage("sniff");
            List<WebSniffer.Candidate> candidates = new ArrayList<>();
            for (ParseBean web : webs) {
                String prefix = web.getUrl() == null ? "" : web.getUrl();
                candidates.add(new WebSniffer.Candidate(prefix + pageUrl,
                        copyHeaders(sourceHeaders),
                        TextUtils.isEmpty(click) ? web.getClick() : click));
            }
            sniff(candidates, deadlineMs,
                    "超级解析没找到视频，换一条线路");
        }

        void web(String url, Map<String, String> headers) {
            web(url, headers, click);
        }

        private void web(String url, Map<String, String> headers,
                         String clickSelector) {
            if (stage != null) stage.onStage("sniff");
            List<WebSniffer.Candidate> candidates = new ArrayList<>();
            candidates.add(new WebSniffer.Candidate(url,
                    copyHeaders(headers), clickSelector));
            sniff(candidates, 0, "网页解析没找到视频，换一条线路");
        }

        private void sniff(List<WebSniffer.Candidate> candidates,
                           long deadlineMs, String failMsg) {
            Runnable cancel = WebSniffer.sniffCandidates(
                    activity, candidates, sourceKey, interactive,
                    (url, headers, err) -> {
                        if (token.cancelled() || done.get()) return;
                        if (!TextUtils.isEmpty(url)) success(url, headers);
                        else error(TextUtils.isEmpty(err) ? failMsg : err);
                    }, deadlineMs);
            token.setCancelAction(cancel);
        }

        void json(LinkedHashMap<String, String> jx, int timeoutSec,
                  Runnable onFail) {
            if (stage != null) stage.onStage("json");
            try {
                PARSE_POOL.execute(() -> {
                    JSONObject payload = null;
                    try {
                        if (!token.cancelled()) {
                            JSONObject r = JsonParallel.parse(jx, pageUrl,
                                    copyHeaders(sourceHeaders), timeoutSec);
                            if (r != null && r.length() > 0) payload = r;
                        }
                    } catch (Throwable ignored) {}
                    JSONObject result = payload;
                    main.post(() -> {
                        if (token.cancelled() || done.get()) return;
                        if (result != null && checkResult(result)) return;
                        if (onFail != null) onFail.run();
                        else error("解析没返回播放地址，换一条线路");
                    });
                });
            } catch (java.util.concurrent.RejectedExecutionException e) {
                main.post(() -> {
                    if (onFail != null) onFail.run();
                    else error("解析忙，请稍后刷新重试");
                });
            }
        }

        private void extension(ParseBean bean) {
            if (stage != null) stage.onStage("json");
            try {
                PARSE_POOL.execute(() -> {
                    JSONObject payload = null;
                    try {
                        if (!token.cancelled()) {
                            JSONObject r = extensionParse(bean, flag, pageUrl);
                            if (r != null) {
                                JSONObject data = r.optJSONObject("data");
                                payload = !TextUtils.isEmpty(
                                        r.optString("url", ""))
                                        ? r : (data != null ? data : r);
                            }
                        }
                    } catch (Throwable ignored) {}
                    JSONObject result = payload;
                    main.post(() -> {
                        if (token.cancelled() || done.get()) return;
                        if (result != null && checkResult(result)) return;
                        error("解析没返回播放地址，换一条线路");
                    });
                });
            } catch (java.util.concurrent.RejectedExecutionException e) {
                main.post(() -> error("解析忙，请稍后刷新重试"));
            }
        }

        private boolean checkResult(JSONObject payload) {
            String u = payload.optString("url", "").trim();
            if (u.startsWith("//")) u = "https:" + u;
            String full = normalizeUrl(
                    payload.optString("playUrl", "") + normalizeUrl(u));
            if (TextUtils.isEmpty(full)) return false;
            Map<String, String> winner = headers(payload);
            if (needParse(payload)) {
                web(full, winner.isEmpty() ? sourceHeaders : winner);
                return true;
            }
            if (!validParsedUrl(full, pageUrl)) return false;
            success(full, winner);
            return true;
        }
    }

    private static void collectSuperParse(LinkedHashMap<String, String> jx,
                                          List<ParseBean> webs,
                                          String flag) {
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            if (beans == null) return;
            List<ParseBean> matched = new ArrayList<>();
            List<ParseBean> all = new ArrayList<>();
            for (ParseBean b : beans) {
                if (b == null || (b.getType() != 0 && b.getType() != 1))
                    continue;
                all.add(b);
                if (parserMatchesFlag(b, flag)) matched.add(b);
            }
            for (ParseBean b : (matched.isEmpty() ? all : matched)) {
                if (b.getType() == 0) { webs.add(b); continue; }
                String u = b.getUrl();
                try { u = b.mixUrl(); } catch (Throwable ignored) {}
                if (!TextUtils.isEmpty(u) && u.startsWith("http"))
                    jx.put(TextUtils.isEmpty(b.getName())
                            ? "解析" + jx.size() : b.getName(), u);
            }
        } catch (Throwable ignored) {}
    }

    private static boolean parserMatchesFlag(ParseBean bean, String flag) {
        if (TextUtils.isEmpty(flag)) return false;
        try {
            JSONObject ext = new JSONObject(
                    bean.getExt() == null ? "" : bean.getExt());
            JSONArray flags = ext.optJSONArray("flag");
            if (flags == null) return false;
            for (int i = 0; i < flags.length(); i++)
                if (flag.equals(flags.optString(i))) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private static JSONObject extensionParse(ParseBean bean, String flag,
                                             String pageUrl) {
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            if (bean.getType() == 2) {
                LinkedHashMap<String, String> jsonParsers =
                        new LinkedHashMap<>();
                if (beans != null) for (ParseBean b : beans) {
                    if (b != null && b.getType() == 1) {
                        String u = b.getUrl();
                        try { u = b.mixUrl(); } catch (Throwable ignored) {}
                        jsonParsers.put(b.getName(), u);
                    }
                }
                return ApiConfig.get().jsonExt(bean.getUrl(), jsonParsers,
                        pageUrl);
            }
            LinkedHashMap<String, HashMap<String, String>> all =
                    new LinkedHashMap<>();
            if (beans != null) for (ParseBean b : beans) {
                if (b == null) continue;
                HashMap<String, String> m = new HashMap<>();
                m.put("url", b.getUrl());
                m.put("type", String.valueOf(b.getType()));
                m.put("ext", b.getExt() == null ? "" : b.getExt());
                all.put(b.getName(), m);
            }
            return ApiConfig.get().jsonExtMix(flag, bean.getUrl(),
                    bean.getName(), all, pageUrl);
        } catch (Throwable e) { return null; }
    }

    // ------------------------------------------------------------ 账号

    private static void applyUrlAuth(Resolved spec) {
        if (spec == null || TextUtils.isEmpty(spec.url)) return;
        if (spec.headers == null) spec.headers = new LinkedHashMap<>();
        String auth = UrlAuth.basicAuthHeader(spec.url);
        if (auth != null) {
            spec.url = UrlAuth.stripBasicAuth(spec.url);
        } else {
            try {
                String api = com.orhanobut.hawk.Hawk.get(
                        com.github.tvbox.osc.util.HawkConfig.API_URL, "");
                String apiAuth = UrlAuth.basicAuthHeader(api);
                if (apiAuth != null) {
                    String playHost = new java.net.URI(spec.url).getHost();
                    String apiHost = new java.net.URI(
                            UrlAuth.stripBasicAuth(api)).getHost();
                    if (playHost != null && playHost.equalsIgnoreCase(apiHost))
                        auth = apiAuth;
                }
            } catch (Throwable ignored) {}
        }
        if (auth != null && !hasHeader(spec.headers, "Authorization"))
            spec.headers.put("Authorization", auth);
    }

    private static boolean hasHeader(Map<String, String> headers, String name) {
        for (String k : headers.keySet())
            if (k.equalsIgnoreCase(name)) return true;
        return false;
    }
}
