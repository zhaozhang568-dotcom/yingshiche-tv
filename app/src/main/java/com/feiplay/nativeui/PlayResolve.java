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
        /** 诊断：这条地址是哪条解析线路赢的（失败提示里显示，定位用）。 */
        String diag = "";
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

    /** 解析结果 headers 全透传（照手机 resolveJson）：顶层与 data/payload
     *  两层 header/headers/ua/referer/cookie/format 都合并，payload 覆盖
     *  同名；旧口径只取顶层，data 里带的防盗链头整份丢弃播 403。 */
    static Map<String, String> resultHeaders(JSONObject result) {
        Map<String, String> out = new LinkedHashMap<>(headers(result));
        if (result != null) {
            JSONObject data = result.optJSONObject("data");
            if (data == null) {
                try { data = new JSONObject(result.optString("data", "")); }
                catch (Throwable ignored) {}
            }
            if (data != null) for (Map.Entry<String, String> e
                    : headers(data).entrySet())
                putHeader(out, e.getKey(), e.getValue());
        }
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
        url = DefaultConfig.checkReplaceProxy(url);
        return url;
    }

    /**
     * 诊断用地址分类（只出类型/host/参数名，不出参数值防泄露签名）：
     * 本地代理带 do 动作与参数名、真地址参数（h/u/url）有无——
     * 空壳代理地址（只有 do/vid 没真址）一眼能认出来。
     */
    static String describeUrl(String url, Map<String, String> headers) {
        StringBuilder sb = new StringBuilder();
        if (TextUtils.isEmpty(url)) {
            sb.append("地址=空");
        } else if (DefaultConfig.isLocalProxy(url)) {
            sb.append("地址=本地代理");
            try {
                android.net.Uri uri = android.net.Uri.parse(url);
                java.util.Set<String> names = uri.getQueryParameterNames();
                sb.append("(do=").append(uri.getQueryParameter("do"));
                sb.append(",参数=").append(names);
                boolean hasReal = names.contains("h") || names.contains("u")
                        || names.contains("url");
                sb.append(",真址参数=").append(hasReal ? "有" : "无");
                String vid = uri.getQueryParameter("vid");
                if (vid != null) sb.append(",vid长=").append(vid.length());
                sb.append(")");
            } catch (Throwable ignored) {}
        } else {
            String host = "";
            try { host = new java.net.URI(url).getHost(); } catch (Throwable ignored) {}
            String type = isDirectVideo(url) ? (url.toLowerCase(Locale.ROOT).contains(".m3u8")
                    ? "m3u8直链" : "媒体直链")
                    : isWebPage(url) ? "网页地址" : "其他地址";
            sb.append("地址=").append(type);
            if (host != null && !host.isEmpty()) sb.append("(").append(host).append(")");
        }
        boolean ua = false, referer = false;
        int n = 0;
        if (headers != null) for (String k : headers.keySet()) {
            if (k == null) continue;
            n++;
            if (k.equalsIgnoreCase("User-Agent")) ua = true;
            if (k.equalsIgnoreCase("Referer")) referer = true;
        }
        sb.append(",头=").append(n).append("(UA").append(ua ? "有" : "无")
                .append("/Referer").append(referer ? "有" : "无").append(")");
        return sb.toString();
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
                        || DefaultConfig.isLocalProxy(url)));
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
        // 不登记当前站源：壳子 1.6.4 全仓无人调 setCurrentPlaySourceKey，
        // 聚合解析 do= 动作走默认 jar 路（recent/主 jar）才接得住；
        // 登记后 proxyLocal 改走 type3 站源爬虫先行，run92 仍 404。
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
            cb.onDone(null, "没拿到播放地址 flag=" + result.optString("flag", ""), false);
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
            resolved.diag = "直连(不解析) flag=" + result.optString("flag", "");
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
                jsonParse(main, token, pageUrl, "", only, result.optString("flag", ""),
                        (parsedUrl, parsedHeaders, parseDiag) -> {
                            if (token.cancelled()) return;
                            if (!TextUtils.isEmpty(parsedUrl)) {
                                resolved.diag = parseDiag;
                                resolved.url = normalizeUrl(parsedUrl);
                                resolved.headers = parsedHeaders == null
                                        ? new HashMap<>() : parsedHeaders;
                                applyUrlAuth(resolved);
                                cb.onDone(resolved, null, false);
                            } else {
                                cb.onDone(null, "指定解析器没返回播放地址，换一条线路（" + parseDiag + "）", true);
                            }
                        });
                return;
            }
        }
        // 照手机 MobilePlayResolver.superParse 调度：type0 网页嗅探与
        // type1/2/3/4 JSON/插件/聚合不再串行排队，两路并发竞速，
        // 先出真地址者赢、另一路立即取消；flag 匹配候选优先（jsonParse/
        // webSniff 内部分别排），并发封顶 4（嗅探候选上限 4 + 解析池
        // 封顶 4/32 位 2），两路全失败重试共 3 轮（间隔 800ms*轮次，
        // 等于手动刷新，冷启动 jar/WebView 没就绪时靠重试救回）。
        // 旧串行口径空壳 JSON 先赢或嗅探轮不到就 404/无果（run90-92）。
        if (stage != null) stage.onStage("json");
        superParseRace(activity, main, token, resolved, pageUrl, playUrl,
                mainHeaders, urlHeaders, click, sourceKey,
                result.optString("flag", ""), interactive, stage, cb, 0);
    }

    private static void superParseRace(Activity activity, Handler main,
                                       Token token, Resolved resolved,
                                       String pageUrl, String playUrl,
                                       Map<String, String> mainHeaders,
                                       Map<String, String> urlHeaders,
                                       String click, String sourceKey,
                                       String flag, boolean interactive,
                                       StageListener stage, Callback cb,
                                       int round) {
        if (token.cancelled()) return;
        Token jsonToken = new Token();
        Token sniffToken = new Token();
        // 父令牌取消（换集/退页）连带取消两路子任务
        token.setCancelAction(() -> { jsonToken.cancel(); sniffToken.cancel(); });
        AtomicBoolean done = new AtomicBoolean(false);
        // 本轮终局/重试只许判定一次：看门狗、空壳宽限、两路全失败
        // 三者谁先到谁定局，防重复回调/重复重试（run93 卡嗅探）。
        AtomicBoolean settled = new AtomicBoolean(false);
        long roundStart = android.os.SystemClock.uptimeMillis();
        java.util.concurrent.atomic.AtomicInteger pending =
                new java.util.concurrent.atomic.AtomicInteger(2);
        String[] diags = {"", ""};
        String[] sniffError = {null};
        // 空壳代理地址不立即赢竞速：先扣住等嗅探真地址，嗅探也无果
        // 才作兜底。但嗅探链是 4 候选串行*单候选20秒=最长80秒/轮，
        // 再重试3轮就是4分钟，空壳一直扣着不交付=界面卡死（run93）。
        // 空壳到手后只给嗅探15秒宽限，超时取消嗅探交付空壳兜底。
        String[] shellUrl = {null};
        Map<String, String>[] shellHeaders = new Map[1];
        Runnable deliverShell = () -> {
            if (token.cancelled() || shellUrl[0] == null) return;
            if (!settled.compareAndSet(false, true)) return;
            if (!done.compareAndSet(false, true)) return;
            sniffToken.cancel();
            resolved.diag = diags[0] + "（并发第" + (round + 1)
                    + "轮,嗅探宽限超时交付空壳）";
            resolved.url = shellUrl[0];
            resolved.headers = mergeFallbackHeaders(
                    shellHeaders[0], mainHeaders);
            applyUrlAuth(resolved);
            cb.onDone(resolved, null, false);
        };
        Runnable bothFailed = () -> {
            if (token.cancelled() || done.get()) return;
            if (!settled.compareAndSet(false, true)) return;
            // 重试只救快速失败（冷启动 jar/WebView 没就绪，两路很快
            // 全灭）；本轮已耗20秒以上说明嗅探真跑满了超时，再重试
            // 只是把同一批候选再卡两遍，直接定局交付兜底/报错。
            boolean fastFail = android.os.SystemClock.uptimeMillis()
                    - roundStart < 20_000L;
            if (round < 2 && fastFail) {
                main.postDelayed(() -> superParseRace(activity, main, token,
                        resolved, pageUrl, playUrl, mainHeaders, urlHeaders,
                        click, sourceKey, flag, interactive, stage, cb,
                        round + 1), 800L * (round + 1));
            } else if (shellUrl[0] != null
                    && done.compareAndSet(false, true)) {
                resolved.diag = diags[0] + "（并发第" + (round + 1) + "轮）";
                resolved.url = shellUrl[0];
                resolved.headers = mergeFallbackHeaders(
                        shellHeaders[0], mainHeaders);
                applyUrlAuth(resolved);
                cb.onDone(resolved, null, false);
            } else if (isWebPage(pageUrl)) {
                cb.onDone(null, (TextUtils.isEmpty(sniffError[0])
                        ? "网页嗅探没找到视频，换一条线路" : sniffError[0])
                        + "（" + diags[0] + "；重试3轮）", true);
            } else {
                if (stage != null) stage.onStage("direct");
                resolved.diag = diags[0] + "->并发解析无果直连兜底 flag=" + flag;
                resolved.url = pageUrl;
                resolved.headers = urlHeaders == null
                        ? new HashMap<>() : urlHeaders;
                applyUrlAuth(resolved);
                cb.onDone(resolved, null, false);
            }
        };
        // 整轮看门狗45秒：无空壳时嗅探链80秒/轮同样卡死界面，
        // 超时取消两路按全失败定局（慢失败不重试，见 bothFailed）。
        // 验证窗暂停超时等极端情况也由它兜底，不无限挂。
        main.postDelayed(() -> {
            if (token.cancelled() || done.get() || settled.get()) return;
            jsonToken.cancel();
            sniffToken.cancel();
            if (shellUrl[0] != null) deliverShell.run();
            else bothFailed.run();
        }, 45_000L);
        jsonParse(main, jsonToken, pageUrl, playUrl, null, flag,
                (parsedUrl, parsedHeaders, parseDiag) -> {
                    if (token.cancelled() || done.get()) return;
                    diags[0] = parseDiag;
                    if (!TextUtils.isEmpty(parsedUrl)
                            && DefaultConfig.isEmptyShellLocalProxy(parsedUrl)) {
                        shellUrl[0] = parsedUrl;
                        shellHeaders[0] = parsedHeaders;
                        main.postDelayed(deliverShell, 15_000L);
                        if (pending.decrementAndGet() == 0) bothFailed.run();
                    } else if (!TextUtils.isEmpty(parsedUrl)
                            && done.compareAndSet(false, true)) {
                        sniffToken.cancel();
                        resolved.diag = parseDiag + "（并发第" + (round + 1) + "轮）";
                        resolved.url = parsedUrl;
                        resolved.headers = mergeFallbackHeaders(
                                parsedHeaders, mainHeaders);
                        applyUrlAuth(resolved);
                        cb.onDone(resolved, null, false);
                    } else if (pending.decrementAndGet() == 0) {
                        bothFailed.run();
                    }
                });
        if (stage != null) stage.onStage("sniff");
        webSniff(activity, sniffToken, pageUrl, playUrl, mainHeaders, click,
                sourceKey, flag, interactive,
                (sniffedUrl, sniffedHeaders, error) -> {
                    if (token.cancelled() || done.get()) return;
                    sniffError[0] = error;
                    if (!TextUtils.isEmpty(sniffedUrl)
                            && done.compareAndSet(false, true)) {
                        jsonToken.cancel();
                        resolved.diag = "网页嗅探赢家 flag=" + flag
                                + "（并发第" + (round + 1) + "轮）";
                        resolved.url = sniffedUrl;
                        resolved.headers = mergeFallbackHeaders(
                                sniffedHeaders, mainHeaders);
                        applyUrlAuth(resolved);
                        cb.onDone(resolved, null, false);
                    } else if (pending.decrementAndGet() == 0) {
                        bothFailed.run();
                    }
                });
    }

    /** headers 透传（照手机 headersOrFallback）：解析结果自带头优先，
     *  没有 HTTP 头时用源请求头兜底，TVBox-Format 始终保留。 */
    private static Map<String, String> mergeFallbackHeaders(
            Map<String, String> preferred, Map<String, String> fallback) {
        Map<String, String> out = new LinkedHashMap<>();
        boolean hasHttp = false;
        if (preferred != null) for (String k : preferred.keySet())
            if (!k.equalsIgnoreCase("TVBox-Format")) hasHttp = true;
        if (!hasHttp && fallback != null) out.putAll(fallback);
        if (preferred != null) for (Map.Entry<String, String> e
                : preferred.entrySet()) putHeader(out, e.getKey(), e.getValue());
        return out;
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
        void onResult(String url, Map<String, String> headers, String diag);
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
                // flag 优先（照手机 superParse）：type1 有 flag 匹配的只跑
                // 匹配的，无匹配才全量；不匹配的解析器抢赢空壳/错线路
                // 正是旧口径 404 来源之一。type2/3/4 不受影响。
                boolean hasMatchedType1 = false;
                if (beans != null) for (ParseBean bean : beans)
                    if (bean != null && bean.getType() == 1
                            && parserMatchesFlag(bean, flag))
                        hasMatchedType1 = true;
                if (beans != null) for (ParseBean bean : beans) {
                    if (bean == null) continue;
                    if (bean.getType() == 1) {
                        if (hasMatchedType1 && !parserMatchesFlag(bean, flag))
                            continue;
                        String u = bean.getUrl();
                        if (TextUtils.isEmpty(u) || !u.startsWith("http")) continue;
                        try { u = bean.mixUrl(); } catch (Throwable ignored) {}
                        jx.put(TextUtils.isEmpty(bean.getName())
                                ? "解析" + jx.size() : bean.getName(), u);
                    } else if (bean.getType() == 2 || bean.getType() == 3) {
                        extBeans.add(bean);
                    } else if (bean.getType() == 4) {
                        // 聚合解析按 flag 匹配候选，默认通道也不能漏
                        collectSuperParse(jx, extBeans, flag);
                    }
                }
            } catch (Throwable ignored) {}
        }
        String listDiag = parseListDiag();
        if (jx.isEmpty() && extBeans.isEmpty()) {
            cb.onResult(null, null, "无可用解析器(" + listDiag + ") flag=" + flag);
            return;
        }
        try {
        PARSE_POOL.execute(() -> {
            String parsedUrl = null;
            Map<String, String> parsedHeaders = null;
            String parseDiag = "解析无返回(JSON候选" + jx.size()
                    + "/插件候选" + extBeans.size() + " " + listDiag
                    + ") flag=" + flag;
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
                            parsedHeaders = resultHeaders(r);
                            parseDiag = "JSON解析赢家=" + r.optString("jxFrom", "?")
                                    + (DefaultConfig.isEmptyShellLocalProxy(u)
                                            ? "(空壳代理兜底)" : "")
                                    + " flag=" + flag;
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
                    // Mix 聚合回 parse=1 的 SuperParse iframe 页不是播放地址：
                    // 不喂播放器，留给后续 type0 嗅探候选（同一批解析器）。
                    if (payload.optInt("parse", 0) == 1
                            || u.contains("go=SuperParse")) continue;
                    // 空壳本地代理（do/vid 动作地址）照壳子口径作兜底收下：
                    // 归一到本壳代理端口喂 proxyLocal，jar 就绪后能接住；
                    // 前面 JSON 竞速已优先等过真地址，这里不再无条件拒绝。
                    if (!TextUtils.isEmpty(u) && !u.equals(pageUrl)) {
                        parsedUrl = normalizeUrl(payload.optString("playUrl",
                                r.optString("playUrl", "")) + normalizeUrl(u));
                        parsedHeaders = resultHeaders(r);
                        parseDiag = "插件解析赢家=" + bean.getName()
                                + "(type" + bean.getType() + ") flag=" + flag;
                    }
                }
            } catch (Throwable ignored) {}
            String fu = parsedUrl;
            Map<String, String> fh = parsedHeaders;
            String fd = parseDiag;
            main.post(() -> { if (!token.cancelled()) cb.onResult(fu, fh, fd); });
        });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // 解析池满：回失败让调用方走嗅探/直连，不无限排队等
            main.post(() -> { if (!token.cancelled())
                    cb.onResult(null, null, "解析池满 flag=" + flag); });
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

    /** 解析列表构成诊断：候选只有 1 时先分清是接口本身少，还是过滤丢了。 */
    private static String parseListDiag() {
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            if (beans == null) return "解析列表null";
            int[] counts = new int[5];
            for (ParseBean b : beans)
                if (b != null && b.getType() >= 0 && b.getType() < 5)
                    counts[b.getType()]++;
            return "解析列表" + beans.size() + "(type0=" + counts[0]
                    + "/1=" + counts[1] + "/2=" + counts[2]
                    + "/3=" + counts[3] + "/4=" + counts[4] + ")";
        } catch (Throwable e) { return "解析列表?"; }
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
     * type0 网页嗅探候选：源 playUrl 网页前缀 -> flag 匹配的 type0 解析器
     * （照手机 superParse 口径：匹配优先、无匹配才全量）-> 接口默认解析
     * （type0）-> 其余 type0 解析器 -> 裸页面地址。嗅探链只试前 4 个候选，
     * 匹配的排不进前 4 就永远轮不到（run90 候选 1+1 后嗅探无果）。
     * 解析器 ext 里的请求头优先于源请求头。
     * 嗅探会话挂到 token 上：取消这一轮只摘自己，不误伤别的请求。
     */
    private static void webSniff(Activity activity, Token token, String pageUrl,
                                 String playUrl, Map<String, String> headers,
                                 String click, String sourceKey, String flag,
                                 boolean interactive, WebSniffer.Callback cb) {
        List<WebSniffer.Candidate> candidates = new ArrayList<>();
        if (!TextUtils.isEmpty(playUrl) && playUrl.startsWith("http")
                && !playUrl.startsWith("json:") && !playUrl.startsWith("parse:"))
            candidates.add(new WebSniffer.Candidate(playUrl + pageUrl, headers, click));
        try {
            List<ParseBean> beans = ApiConfig.get().getParseBeanList();
            ParseBean def = null;
            try { def = ApiConfig.get().getDefaultParse(); } catch (Throwable ignored) {}
            List<ParseBean> ordered = new ArrayList<>();
            if (beans != null) for (ParseBean bean : beans) {
                if (bean != null && bean.getType() == 0
                        && parserMatchesFlag(bean, flag))
                    ordered.add(bean);
            }
            if (def != null && def.getType() == 0 && !ordered.contains(def))
                ordered.add(def);
            if (beans != null) for (ParseBean bean : beans) {
                if (bean != null && bean.getType() == 0 && !ordered.contains(bean))
                    ordered.add(bean);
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
