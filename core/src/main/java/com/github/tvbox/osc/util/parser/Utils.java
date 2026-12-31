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

    private static void copyHeaderFields(JSONObject headers, JSONObject from)
            throws JSONException {
        JSONObject header = from.optJSONObject("header");
        if (header != null) {
            java.util.Iterator<String> keys = header.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                headers.put(k, header.optString(k, ""));
            }
        }
        String ua = from.optString("user-agent", from.optString("ua", ""));
        if (ua.trim().length() > 0) headers.put("User-Agent", ua.trim());
        String referer = from.optString("referer", "");
        if (referer.trim().length() > 0) headers.put("Referer", referer.trim());
        String cookie = from.optString("cookie", "");
        if (cookie.trim().length() > 0) headers.put("Cookie", cookie.trim());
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
        // 空壳本地代理（只有 do/vid、没真地址参数）照壳子 1.6.4 口径不丢弃：
        // 它是 jar 代理动作地址，jar 加载好后本壳 proxyLocal 能接住
        // （壳子刷新两次能播就是 jar 就绪后这条路通了）。
        // 竞速层（JsonParallel）把它作兜底：先等带真地址的结果，
        // 全无真地址才用它，不能无条件拒绝否则刷新多少次都播不了。
        // headers 全透传（照手机 resolveJson）：顶层与 data 两层的
        // header/headers 对象、ua/user-agent/referer/cookie 都带出，
        // playUrl/format 一并保留；旧口径只抽顶层 ua/referer，
        // data 里带的防盗链头整份丢弃，解析出地址也播 403。
        JSONObject data = jsonPlayData.optJSONObject("data");
        JSONObject headers = new JSONObject();
        copyHeaderFields(headers, jsonPlayData);
        if (data != null) copyHeaderFields(headers, data);
        headers = Utils.fixJsonVodHeader(headers, input, url);
        JSONObject taskResult = new JSONObject();
        taskResult.put("header", headers);
        if (jsonPlayData.has("headers"))
            taskResult.put("headers", jsonPlayData.opt("headers"));
        if (data != null && data.has("headers"))
            taskResult.put("headers", data.opt("headers"));
        String playUrl = jsonPlayData.optString("playUrl", "");
        if (data != null && !data.optString("playUrl", "").isEmpty())
            playUrl = data.optString("playUrl", "");
        if (!playUrl.isEmpty()) taskResult.put("playUrl", playUrl);
        String format = jsonPlayData.optString("format", "");
        if (data != null && !data.optString("format", "").isEmpty())
            format = data.optString("format", "");
        if (!format.isEmpty()) taskResult.put("format", format);
        taskResult.put("url", url);
        return taskResult;
    }
}
