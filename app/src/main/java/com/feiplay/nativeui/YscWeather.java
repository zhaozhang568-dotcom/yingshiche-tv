package com.feiplay.nativeui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** 顶栏天气：IP 定位城市 + open-meteo 免费接口，无密钥；多源兜底，失败短间隔重试。 */
final class YscWeather {
    private static volatile String cached = "";
    private static volatile long fetchedAt = 0;
    private static volatile boolean fetching = false;

    static String text() {
        long now = System.currentTimeMillis();
        // 成功缓存 30 分钟；失败（cached 空）30 秒就重试，不再半小时没天气。
        long ttl = cached.isEmpty() ? 30_000L : 30 * 60_000L;
        if (now - fetchedAt > ttl && !fetching) {
            fetching = true;
            new Thread(() -> {
                try {
                    String got = fetch();
                    if (got != null && !got.isEmpty()) cached = got;
                } catch (Throwable ignored) {
                } finally {
                    fetchedAt = System.currentTimeMillis();
                    fetching = false;
                }
            }, "ysc-weather").start();
        }
        return cached;
    }

    private static String fetch() {
        // 定位多源：ipapi.co 常限流（返回 error 无经纬度），不能只靠它。
        String[][] locApis = {
                // url, latKey, lonKey, cityKey
                {"http://ip-api.com/json/?lang=zh-CN&fields=status,city,lat,lon", "lat", "lon", "city"},
                {"http://ipwho.is/", "latitude", "longitude", "city"},
                {"https://ipapi.co/json/", "latitude", "longitude", "city"},
        };
        for (String[] api : locApis) {
            try {
                JSONObject loc = getJson(api[0]);
                if (loc.has("error") && loc.optBoolean("error")) continue;
                if (loc.has("success") && !loc.optBoolean("success", true)) continue;
                if (loc.has("status") && !"success".equals(loc.optString("status"))) continue;
                double lat = loc.optDouble(api[1], Double.NaN);
                double lon = loc.optDouble(api[2], Double.NaN);
                String city = loc.optString(api[3], "");
                if (Double.isNaN(lat) || Double.isNaN(lon)) continue;
                // 电视盒子老系统 https 证书/TLS 常握手失败，天气先走 http
                // （实测 open-meteo http 直回 200 不跳转），不行再试 https。
                JSONObject w = null;
                for (String scheme : new String[]{"http", "https"}) {
                    try {
                        w = getJson(scheme + "://api.open-meteo.com/v1/forecast?latitude="
                                + lat + "&longitude=" + lon + "&current=temperature_2m,weather_code");
                        break;
                    } catch (Throwable ignored) {
                    }
                }
                if (w == null) continue;
                JSONObject cur = w.optJSONObject("current");
                if (cur == null) continue;
                int code = cur.optInt("weather_code", -1);
                double temp = cur.optDouble("temperature_2m", Double.NaN);
                StringBuilder sb = new StringBuilder();
                if (!city.isEmpty()) sb.append(city).append(' ');
                sb.append(desc(code));
                if (!Double.isNaN(temp)) sb.append(' ').append(Math.round(temp)).append("°C");
                String out = sb.toString().trim();
                if (!out.isEmpty()) return out;
            } catch (Throwable ignored) {
            }
        }
        // 定位全挂时 wttr.in 按 IP 直接给天气。
        try {
            JSONObject w = null;
            for (String scheme : new String[]{"http", "https"}) {
                try { w = getJson(scheme + "://wttr.in/?format=j1"); break; }
                catch (Throwable ignored) { }
            }
            if (w == null) return null;
            JSONArray curArr = w.optJSONArray("current_condition");
            JSONArray areaArr = w.optJSONArray("nearest_area");
            if (curArr != null && curArr.length() > 0) {
                JSONObject cur = curArr.optJSONObject(0);
                String city = "";
                if (areaArr != null && areaArr.length() > 0) {
                    JSONArray names = areaArr.optJSONObject(0).optJSONArray("areaName");
                    if (names != null && names.length() > 0)
                        city = names.optJSONObject(0).optString("value", "");
                }
                String temp = cur.optString("temp_C", "");
                StringBuilder sb = new StringBuilder();
                if (!city.isEmpty()) sb.append(city).append(' ');
                if (!temp.isEmpty()) sb.append(temp).append("°C");
                String out = sb.toString().trim();
                if (!out.isEmpty()) return out;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static JSONObject getJson(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(3000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 yingshiche-tv");
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new java.io.IOException("http " + code);
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
                return new JSONObject(sb.toString());
            }
        } finally {
            c.disconnect();
        }
    }

    private static String desc(int code) {
        if (code == 0) return "晴";
        if (code <= 2) return "多云";
        if (code == 3) return "阴";
        if (code == 45 || code == 48) return "雾";
        if (code >= 51 && code <= 57) return "毛毛雨";
        if (code >= 61 && code <= 67) return "雨";
        if (code >= 71 && code <= 77) return "雪";
        if (code >= 80 && code <= 82) return "阵雨";
        if (code == 85 || code == 86) return "阵雪";
        if (code >= 95) return "雷雨";
        return "";
    }
}
