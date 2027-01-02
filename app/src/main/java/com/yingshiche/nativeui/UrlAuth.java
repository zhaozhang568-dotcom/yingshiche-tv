package com.yingshiche.nativeui;

import android.util.Base64;

import java.nio.charset.StandardCharsets;

/** 带账号地址（user:pass@host）工具：测速/播放带 Authorization 用。 */
final class UrlAuth {
    private UrlAuth() {}

    private static final java.util.regex.Pattern AUTH_PATTERN =
            java.util.regex.Pattern.compile("^(https?)://([^/@]+)@",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    static boolean isCatUrl(String url) {
        if (url == null) return false;
        String u = url.trim();
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        return u.endsWith("index.js.md5");
    }

    static String basicAuthHeader(String url) {
        if (url == null) return null;
        java.util.regex.Matcher m = AUTH_PATTERN.matcher(url.trim());
        if (!m.find()) return null;
        String raw = m.group(2);
        String credentials = raw;
        try {
            credentials = java.net.URLDecoder.decode(raw, "UTF-8");
        } catch (Throwable e) {
            // 百分号编码不合法时按原文带账号：旧版直接放弃，
            // 地址剥了账号又没 Authorization 头，裸播必 401。
            credentials = raw;
        }
        if (credentials.isEmpty()) return null;
        return "Basic " + Base64.encodeToString(
                credentials.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    static String stripBasicAuth(String url) {
        if (url == null) return "";
        return AUTH_PATTERN.matcher(url.trim()).replaceFirst("$1://");
    }
}
