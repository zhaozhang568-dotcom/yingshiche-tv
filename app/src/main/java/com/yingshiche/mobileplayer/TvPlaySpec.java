package com.yingshiche.mobileplayer;

import com.github.tvbox.osc.util.DefaultConfig;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * TV 侧起播数据载体：地址 + headers + 画质/字幕/弹幕。
 * 解析本身走手机端 MobilePlayResolver，本类只承载结果与
 * result 里的画质/字幕/弹幕字段读取（TV 界面消费）。
 */
public final class TvPlaySpec {

    public static final String PLAYBACK_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    public static final String HEADER_FORMAT = "TVBox-Format";

    public String url = "";
    public Map<String, String> headers = new LinkedHashMap<>();
    public final List<Quality> qualities = new ArrayList<>();
    public int qualityIndex = 0;
    /** 外挂字幕：[label, url] */
    public final List<String[]> subs = new ArrayList<>();
    public String danmakuUrl = "";
    /** 解析器名（手机端 Result.from），空 = 直连 */
    public String parseFrom = "";
    public boolean parsed = false;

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

    public static Map<String, String> copyHeaders(Map<String, String> map) {
        return map == null ? new LinkedHashMap<>() : new LinkedHashMap<>(map);
    }

    /** 播放层 UA 保底：源/解析给了 UA 就用给的，没给补 run30 能播版浏览器 UA。
     * 自家 UA 会被解析 CDN 拒（run55 EXO 取流失败），不要再改回自家 UA。 */
    public static Map<String, String> checkUa(Map<String, String> headers) {
        Map<String, String> out = copyHeaders(headers);
        String ua = null;
        for (Map.Entry<String, String> e : out.entrySet())
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("User-Agent"))
                ua = e.getValue();
        if (ua == null || ua.trim().isEmpty())
            out.put("User-Agent", PLAYBACK_UA);
        return out;
    }

    /** 画质列表：qualities 数组或 url 成对数组；按记忆名选档。 */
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
                qualities.add(new Quality(
                        name.isEmpty() ? "画质" + (qualities.size() + 1) : name,
                        DefaultConfig.checkReplaceProxy(qUrl), headers));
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
                                DefaultConfig.checkReplaceProxy(qUrl), headers));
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

    /** 网页地址判定：非媒体扩展名的 http(s) 页面（预载资格判定用）。 */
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
}
