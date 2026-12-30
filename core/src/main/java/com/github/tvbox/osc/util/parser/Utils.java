package com.github.tvbox.osc.util.parser;

import android.annotation.TargetApi;
import android.os.Build;
import android.webkit.ValueCallback;
import android.webkit.WebView;

import org.json.JSONException;
import org.json.JSONObject;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

@TargetApi(Build.VERSION_CODES.KITKAT)
public class Utils {

    public static final Pattern RULE = Pattern.compile("http((?!http).){12,}?\\.(m3u8|mp4|flv|avi|mkv|rm|wmv|mpg|m4a|mp3)\\?.*|http((?!http).){12,}\\.(m3u8|mp4|flv|avi|mkv|rm|wmv|mpg|m4a|mp3)|http((?!http).)*?video/tos*");
    // 嗅探/网页层浏览器 UA：网页解析页只认浏览器 UA，自家播放 UA
    // 塞进 WebView 会被解析站拒（参考实现嗅探层剥非浏览器 UA）。
    public static final String UaWinChrome = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/94.0.4606.54 Safari/537.36";
    public static final String UaMobile = "AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.1 Mobile/15E148 Safari/604.1";

    public static boolean isVip(String url) {
        List<String> hosts = Arrays.asList("iqiyi.com", "v.qq.com", "youku.com", "le.com", "tudou.com", "mgtv.com", "sohu.com", "acfun.cn", "bilibili.com", "baofeng.com", "pptv.com");
        for (String host : hosts) if (url.contains(host)) return true;
        return false;
    }

    public static boolean isVideoFormat(String url) {
        if (url.contains("url=http") || url.contains(".js") || url.contains(".css") || url.contains(".html")) return false;
        return RULE.matcher(url).find();
    }

    public static String substring(String text) {
        return substring(text, 1);
    }

    public static String substring(String text, int num) {
        if (text != null && text.length() > num) {
            return text.substring(0, text.length() - num);
        } else {
            return text;
        }
    }

    public static void loadUrl(WebView webView, String script) {
        loadUrl(webView, script, null);
    }

    public static void loadUrl(WebView webView, String script, ValueCallback<String> callback) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) webView.evaluateJavascript(script, callback);
        else webView.loadUrl(script);
    }



    public static boolean isBlackVodUrl(String input, String url) {
        if (url.contains("973973.xyz") || url.contains(".fit:"))
            return true;
        return false;
    }

    /**
     * JSON 解析返回定版：url 取顶层或 data.url；proxy:// 与本地
     * proxy 地址也是真地址不误杀。赢家 headers 只取
     * User-Agent/Referer/Cookie（顶层与 header/headers 对象里），
     * 一份到底，不拼源 headers、不强制改 UA/Referer。
     */
    public static JSONObject fixJsonVodHeader(JSONObject headers, String input, String url) throws JSONException {
        if (headers == null)
            headers = new JSONObject();
        if (input.contains("www.mgtv.com")) {
            headers.put("Referer", " ");
            headers.put("User-Agent", " Mozilla/5.0");
        } else if (url.contains("titan.mgtv")) {
            headers.put("Referer", " ");
            headers.put("User-Agent", " Mozilla/5.0");
        } else if (input.contains("bilibili")) {
            headers.put("Referer", " https://www.bilibili.com/");
            headers.put("User-Agent", " " + UaWinChrome);
        }
        return headers;
    }
    public static JSONObject jsonParse(String input, String json) throws JSONException {
        JSONObject jsonPlayData = new JSONObject(json);
        JSONObject data = jsonPlayData.optJSONObject("data");
        String url = jsonPlayData.optString("url", "");
        if (url.isEmpty() && data != null) url = data.optString("url", "");
        if (url.startsWith("//")) url = "https:" + url;
        if (!url.startsWith("http") && !url.startsWith("proxy://")) {
            return null;
        }
        if (url.equals(input) && (isVip(url) || !isVideoFormat(url))) {
            return null;
        }
        if (Utils.isBlackVodUrl(input, url)) {
            return null;
        }
        JSONObject headers = new JSONObject();
        collectWinnerHeader(headers, jsonPlayData);
        if (data != null) collectWinnerHeader(headers, data);
        headers = Utils.fixJsonVodHeader(headers, input, url);
        JSONObject taskResult = new JSONObject();
        taskResult.put("header", headers);
        String playUrl = jsonPlayData.optString("playUrl",
                data == null ? "" : data.optString("playUrl", ""));
        if (!playUrl.isEmpty()) taskResult.put("playUrl", playUrl);
        String format = jsonPlayData.optString("format", "");
        if (!format.isEmpty()) taskResult.put("format", format);
        int parse = jsonPlayData.optInt("parse",
                data == null ? 0 : data.optInt("parse", 0));
        int jx = jsonPlayData.optInt("jx",
                data == null ? 0 : data.optInt("jx", 0));
        if (parse == 1) taskResult.put("parse", 1);
        if (jx == 1) taskResult.put("jx", 1);
        taskResult.put("url", url);
        return taskResult;
    }

    private static void collectWinnerHeader(JSONObject out, JSONObject src)
            throws JSONException {
        String ua = src.optString("user-agent", src.optString("ua", ""));
        if (!ua.trim().isEmpty() && !out.has("User-Agent"))
            out.put("User-Agent", ua.trim());
        String referer = src.optString("referer", "");
        if (!referer.trim().isEmpty() && !out.has("Referer"))
            out.put("Referer", referer.trim());
        String cookie = src.optString("cookie", "");
        if (!cookie.trim().isEmpty() && !out.has("Cookie"))
            out.put("Cookie", cookie.trim());
        for (String key : new String[]{"header", "headers"}) {
            JSONObject obj = src.optJSONObject(key);
            if (obj == null) continue;
            java.util.Iterator<String> keys = obj.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                String v = obj.optString(k, "").trim();
                if (v.isEmpty()) continue;
                if (k.equalsIgnoreCase("User-Agent") && !out.has("User-Agent"))
                    out.put("User-Agent", v);
                else if (k.equalsIgnoreCase("Referer") && !out.has("Referer"))
                    out.put("Referer", v);
                else if (k.equalsIgnoreCase("Cookie") && !out.has("Cookie"))
                    out.put("Cookie", v);
            }
        }
    }
}
