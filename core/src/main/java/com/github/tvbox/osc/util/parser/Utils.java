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
        String url;
        if (jsonPlayData.has("data")) {
            url = jsonPlayData.getJSONObject("data").getString("url");
        } else {
            url = jsonPlayData.getString("url");
        }
        if (url.startsWith("//")) {
            url = "https:" + url;
        }
        if (!url.startsWith("http")) {
            return null;
        }
        if (url.equals(input)) {
            if (isVip(url) || !isVideoFormat(url)) {
                return null;
            }
        }
        if (Utils.isBlackVodUrl(input, url)) {
            return null;
        }
        // 解析赢家 headers 全保留：header/headers 两处原样带回，
        // 顶层 ua/referer/cookie 补齐，不只剩 UA+Referer 丢 Cookie
        JSONObject taskResult = new JSONObject();
        JSONObject data = jsonPlayData.optJSONObject("data");
        JSONObject headerObj = jsonPlayData.optJSONObject("header");
        if (headerObj == null && data != null) headerObj = data.optJSONObject("header");
        if (headerObj != null) taskResult.put("header", headerObj);
        Object headersObj = jsonPlayData.opt("headers");
        if (headersObj == null && data != null) headersObj = data.opt("headers");
        if (headersObj != null) taskResult.put("headers", headersObj);
        JSONObject headers = headerObj == null ? new JSONObject() : headerObj;
        String ua = jsonPlayData.optString("user-agent",
                jsonPlayData.optString("ua", ""));
        if (ua.trim().length() > 0 && !headers.has("User-Agent")) {
            headers.put("User-Agent", ua.trim());
        }
        String referer = jsonPlayData.optString("referer", "");
        if (referer.trim().length() > 0 && !headers.has("Referer")) {
            headers.put("Referer", referer.trim());
        }
        String cookie = jsonPlayData.optString("cookie", "");
        if (cookie.trim().length() > 0 && !headers.has("Cookie")) {
            headers.put("Cookie", cookie.trim());
        }
        headers = Utils.fixJsonVodHeader(headers, input, url);
        taskResult.put("header", headers);
        String playUrl = jsonPlayData.optString("playUrl",
                data == null ? "" : data.optString("playUrl", ""));
        if (!playUrl.isEmpty()) taskResult.put("playUrl", playUrl);
        String format = jsonPlayData.optString("format", "");
        if (!format.isEmpty()) taskResult.put("format", format);
        taskResult.put("url", url);
        return taskResult;
    }
}
