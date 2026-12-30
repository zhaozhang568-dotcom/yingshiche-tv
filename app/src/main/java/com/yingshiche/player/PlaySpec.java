package com.yingshiche.player;

import android.net.Uri;
import android.os.Bundle;

import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 一次起播的完整规格（按默影视 PlaySpec 行为重写）：
 * 地址 + 一份 headers 拷贝 + 画质/字幕/弹幕。
 * headers 进出都拷贝，解析/预载/切集之间不串扰；删 Range 与危险头；
 * checkUa 只在播放层保底补自家 UA，不伪装浏览器；
 * headers 绑进 MediaItem extras，预载/缓存按 headers 哈希隔离。
 */
public final class PlaySpec {

    public static final String PLAYBACK_UA = "YingshicheTV/1.7.9 (Android TV)";
    public static final String EXTRA_HEADERS = "ysc_headers";
    public static final String EXTRA_HEADERS_HASH = "ysc_headers_hash";
    public static final String HEADER_FORMAT = "TVBox-Format";

    private static final Set<String> DANGEROUS = new HashSet<>(Arrays.asList(
            "host", "content-length", "connection", "transfer-encoding",
            "proxy-connection", "proxy-authorization", "keep-alive",
            "te", "trailer", "upgrade", "accept-encoding",
            "if-range", "if-none-match", "if-modified-since", "range"));

    public String url = "";
    public Map<String, String> headers = new LinkedHashMap<>();
    public final List<Quality> qualities = new ArrayList<>();
    public int qualityIndex = 0;
    /** 外挂字幕：[label, url] */
    public final List<String[]> subs = new ArrayList<>();
    public String danmakuUrl = "";

    public static final class Quality {
        public final String name;
        public final String url;
        public final Map<String, String> headers;

        public Quality(String name, String url, Map<String, String> headers) {
            this.name = name == null ? "" : name;
            this.url = url == null ? "" : url;
            this.headers = copyHeaders(headers);
        }
    }

    public void setHeaders(Map<String, String> map) {
        headers = copyHeaders(map);
    }

    public PlaySpec copy() {
        PlaySpec out = new PlaySpec();
        out.url = url;
        out.headers = copyHeaders(headers);
        out.qualities.addAll(qualities);
        out.qualityIndex = qualityIndex;
        out.subs.addAll(subs);
        out.danmakuUrl = danmakuUrl;
        return out;
    }

    // ------------------------------------------------------------ headers

    public static Map<String, String> copyHeaders(Map<String, String> map) {
        return map == null ? new LinkedHashMap<>() : new LinkedHashMap<>(map);
    }

    static void putHeader(Map<String, String> out, String name, String value) {
        if (name == null || value == null) return;
        String n = name.trim();
        String v = value.trim();
        if (n.isEmpty() || v.isEmpty() || "null".equalsIgnoreCase(v)) return;
        String existing = null;
        for (String key : out.keySet())
            if (key.equalsIgnoreCase(n)) existing = key;
        if (existing != null && !existing.equals(n)) out.remove(existing);
        out.put(n, v);
    }

    /** 一份 headers 定版：拷贝、删危险头与 Range、checkUa 保底。绝不与另一份合并。 */
    public static Map<String, String> finalizeHeaders(Map<String, String> map) {
        Map<String, String> out = new LinkedHashMap<>();
        if (map != null) {
            for (Map.Entry<String, String> e : map.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                if (DANGEROUS.contains(e.getKey().trim().toLowerCase(Locale.ROOT)))
                    continue;
                putHeader(out, e.getKey(), e.getValue());
            }
        }
        return checkUa(out);
    }

    /** 播放层 UA 保底：源/赢家给了 UA 就用给的，没给补自家 UA。 */
    public static Map<String, String> checkUa(Map<String, String> headers) {
        Map<String, String> out = copyHeaders(headers);
        String ua = null;
        for (Map.Entry<String, String> e : out.entrySet())
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("User-Agent"))
                ua = e.getValue();
        if (ua == null || ua.trim().isEmpty())
            putHeader(out, "User-Agent", PLAYBACK_UA);
        return out;
    }

    /** 缓存隔离键：同一地址不同 headers（Referer/Cookie）不许串缓存。 */
    public static String headersHash(Map<String, String> headers) {
        try {
            List<String> parts = new ArrayList<>();
            if (headers != null)
                for (Map.Entry<String, String> e : headers.entrySet())
                    if (e.getKey() != null && e.getValue() != null)
                        parts.add(e.getKey().toLowerCase(Locale.ROOT)
                                + "=" + e.getValue().trim());
            java.util.Collections.sort(parts);
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(String.join("\n", parts).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "0";
        }
    }

    public String format() {
        for (Map.Entry<String, String> e : headers.entrySet())
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(HEADER_FORMAT))
                return e.getValue() == null ? "" : e.getValue().trim()
                        .toLowerCase(Locale.ROOT);
        return "";
    }

    // ------------------------------------------------------------ MediaItem

    /** headers 绑 MediaItem extras：预载入队/缓存消费时不丢。 */
    public MediaItem toMediaItem() {
        Bundle extras = new Bundle();
        JSONObject obj = new JSONObject();
        try {
            for (Map.Entry<String, String> e : finalizeHeaders(headers).entrySet())
                obj.put(e.getKey(), e.getValue());
        } catch (Exception ignored) {}
        extras.putString(EXTRA_HEADERS, obj.toString());
        extras.putString(EXTRA_HEADERS_HASH, headersHash(headers));
        MediaItem.Builder builder = new MediaItem.Builder()
                .setUri(url)
                .setRequestMetadata(new MediaItem.RequestMetadata.Builder()
                        .setExtras(extras).build());
        List<MediaItem.SubtitleConfiguration> subConfigs = subtitleConfigurations();
        if (!subConfigs.isEmpty()) builder.setSubtitleConfigurations(subConfigs);
        return builder.build();
    }

    public List<MediaItem.SubtitleConfiguration> subtitleConfigurations() {
        List<MediaItem.SubtitleConfiguration> out = new ArrayList<>();
        for (String[] sub : subs) {
            if (sub == null || sub.length < 2) continue;
            String mime = subtitleMime(sub[1]);
            if (mime == null) continue;
            out.add(new MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub[1]))
                    .setMimeType(mime)
                    .setLabel("外挂 · " + sub[0])
                    .setSelectionFlags(androidx.media3.common.C.SELECTION_FLAG_DEFAULT)
                    .build());
        }
        return out;
    }

    public static String subtitleMime(String url) {
        if (url == null) return null;
        String u = url.toLowerCase(Locale.ROOT);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        if (u.endsWith(".srt")) return MimeTypes.APPLICATION_SUBRIP;
        if (u.endsWith(".vtt")) return MimeTypes.TEXT_VTT;
        if (u.endsWith(".ass") || u.endsWith(".ssa")) return MimeTypes.TEXT_SSA;
        if (u.endsWith(".ttml") || u.endsWith(".xml")) return MimeTypes.APPLICATION_TTML;
        return null;
    }

    // ------------------------------------------------------------ result 读取

    /** 源 result 的一份 headers：header/headers 两处写法归一，顶层 ua/referer/cookie 也认。 */
    public static Map<String, String> headersOf(JSONObject result) {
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
        putHeader(out, HEADER_FORMAT, result.optString("format"));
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
                String key = keys.next();
                putHeader(out, key, obj.optString(key, ""));
            }
        } else if (value instanceof JSONArray) {
            JSONArray arr = (JSONArray) value;
            for (int i = 0; i < arr.length(); i++) {
                Object item = arr.opt(i);
                if (item instanceof JSONObject) {
                    mergeHeaderValue(out, item);
                } else if (item instanceof JSONArray) {
                    JSONArray pair = (JSONArray) item;
                    if (pair.length() >= 2)
                        putHeader(out, pair.optString(0), pair.optString(1));
                } else if (item instanceof String) {
                    mergeHeaderText(out, (String) item);
                }
            }
        } else if (value instanceof String) {
            String text = ((String) value).trim();
            if (text.startsWith("{")) {
                try {
                    mergeHeaderValue(out, new JSONObject(text));
                    return;
                } catch (Exception ignored) {}
            }
            mergeHeaderText(out, text);
        }
    }

    private static void mergeHeaderText(Map<String, String> out, String text) {
        if (text == null) return;
        for (String line : text.split("[\\r\\n]+")) {
            int colon = line.indexOf(':');
            if (colon > 0)
                putHeader(out, line.substring(0, colon), line.substring(colon + 1));
        }
    }

    /** 画质列表：url 为成对数组或 qualities 数组；按记忆名选档。 */
    public void readQualities(JSONObject result, String preferredName) {
        qualities.clear();
        qualityIndex = 0;
        if (result == null) return;
        JSONArray arr = result.optJSONArray("qualities");
        if (arr == null) arr = result.optJSONArray("quality");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject q = arr.optJSONObject(i);
                if (q == null) continue;
                String qUrl = q.optString("url", "").trim();
                if (qUrl.isEmpty()) continue;
                String name = q.optString("name", q.optString("quality", "")).trim();
                Map<String, String> qHeaders = headersOf(q);
                if (qHeaders.isEmpty()) qHeaders = headers;
                qualities.add(new Quality(
                        name.isEmpty() ? "画质" + (qualities.size() + 1) : name,
                        qUrl, qHeaders));
            }
        }
        if (qualities.isEmpty()) {
            Object rawUrl = result.opt("url");
            if (rawUrl instanceof JSONArray) {
                JSONArray paired = (JSONArray) rawUrl;
                for (int i = 0; i + 1 < paired.length(); i += 2) {
                    String name = paired.optString(i, "").trim();
                    String qUrl = paired.optString(i + 1, "").trim();
                    if (!qUrl.isEmpty())
                        qualities.add(new Quality(
                                name.isEmpty() ? "画质" + (qualities.size() + 1) : name,
                                qUrl, headers));
                }
            }
        }
        if (preferredName != null && !preferredName.isEmpty()) {
            for (int i = 0; i < qualities.size(); i++) {
                if (preferredName.equals(qualities.get(i).name)) {
                    qualityIndex = i;
                    break;
                }
            }
        }
    }

    /** 字幕/弹幕：subs/subtitles 数组、danmaku 字段。 */
    public void readSubsAndDanmaku(JSONObject result) {
        subs.clear();
        danmakuUrl = "";
        if (result == null) return;
        JSONArray arr = result.optJSONArray("subs");
        if (arr == null) arr = result.optJSONArray("subtitles");
        if (arr == null) arr = result.optJSONArray("subtitle");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) {
                    String subUrl = o.optString("url", "").trim();
                    if (subUrl.isEmpty()) subUrl = o.optString("api", "").trim();
                    if (!subUrl.isEmpty()) {
                        String label = o.optString("name",
                                o.optString("label", o.optString("lang", "字幕")));
                        subs.add(new String[]{label, subUrl});
                    }
                } else {
                    String subUrl = arr.optString(i, "").trim();
                    if (!subUrl.isEmpty()) subs.add(new String[]{"字幕", subUrl});
                }
            }
        }
        String dm = result.optString("danmaku", "").trim();
        if (dm.isEmpty()) {
            JSONObject dmObj = result.optJSONObject("danmaku");
            if (dmObj != null) dm = dmObj.optString("url", "").trim();
        }
        danmakuUrl = dm;
    }

    /** 网页地址判定：非媒体扩展名的 http(s) 页面。 */
    public static boolean isWebPage(String url) {
        if (url == null) return false;
        String u = url.trim().toLowerCase(Locale.ROOT);
        if (!u.startsWith("http://") && !u.startsWith("https://")) return false;
        if (u.contains("/proxy?") || u.contains("proxy://")) return false;
        String path = u.contains("?") ? u.substring(0, u.indexOf('?')) : u;
        String[] media = {".m3u8", ".mpd", ".mp4", ".mkv", ".mov", ".flv",
                ".webm", ".avi", ".ts", ".mp3", ".aac", ".m4a", ".iso"};
        for (String ext : media) if (path.endsWith(ext)) return false;
        return true;
    }

    public static boolean isLocalProxy(String url) {
        if (url == null) return false;
        String u = url.toLowerCase(Locale.ROOT);
        return u.startsWith("proxy://")
                || ((u.contains("127.0.0.1") || u.contains("localhost"))
                && u.contains("/proxy"));
    }
}
