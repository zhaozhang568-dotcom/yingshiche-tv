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
        JSONObject data = jsonPlayData.optJSONObject("data");
        // 保留原始 JSON：parse/jx/playUrl/click/header/headers/cookie 等
        // 全部带回上层（照手机 resolveJson），data 里的字段并到顶层，
        // 不再只留 url+UA/Referer 把二段嗅探和完整请求头削掉。
        JSONObject taskResult = new JSONObject(jsonPlayData.toString());
        if (data != null) {
            java.util.Iterator<String> keys = data.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                taskResult.put(k, data.opt(k));
            }
        }
        String url = taskResult.optString("url", "").trim();
        if (url.startsWith("//")) url = "https:" + url;
        boolean secondStage = taskResult.optInt("parse", 0) == 1
                || taskResult.optInt("jx", 0) == 1
                || url.startsWith("video://");
        if (url.isEmpty()) {
            // 没地址但明确要二段解析且带 playUrl 前缀：留给上层嗅探
            if (secondStage && !taskResult.optString("playUrl", "").trim().isEmpty()) {
                taskResult.put("url", input);
                return taskResult;
            }
            return null;
        }
        if (!url.startsWith("http") && !url.startsWith("video://")) return null;
        if (url.equals(input) && !secondStage) {
            if (isVip(url) || !isVideoFormat(url)) return null;
        }
        if (Utils.isBlackVodUrl(input, url)) return null;
        taskResult.put("url", url);
        // 完整请求头原样保留，只补 UA/Referer 散字段与站点修正，
        // 不覆盖解析器已经给的 header/headers（含 Cookie）。
        JSONObject headers = taskResult.optJSONObject("header");
        if (headers == null) {
            headers = new JSONObject();
            taskResult.put("header", headers);
        }
        String ua = taskResult.optString("user-agent", "");
        if (ua.trim().length() > 0 && !headers.has("User-Agent"))
            headers.put("User-Agent", " " + ua);
        String referer = taskResult.optString("referer", "");
        if (referer.trim().length() > 0 && !headers.has("Referer"))
            headers.put("Referer", " " + referer);
        headers = Utils.fixJsonVodHeader(headers, input, url);
        taskResult.put("header", headers);
        return taskResult;
    }
}
