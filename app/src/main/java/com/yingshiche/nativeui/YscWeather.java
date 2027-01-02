package com.yingshiche.nativeui;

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
    private static volatile boolean restored = false;
    private static final long PROCESS_START = System.currentTimeMillis();

    static String manualCity() {
        try { return com.orhanobut.hawk.Hawk.get("ysc_weather_city", ""); }
        catch (Throwable ignored) { return ""; }
    }

    static void setManualCity(String city) {
        try {
            com.orhanobut.hawk.Hawk.put("ysc_weather_city", city == null ? "" : city.trim());
            com.orhanobut.hawk.Hawk.put("ysc_weather_text", "");
            com.orhanobut.hawk.Hawk.put("ysc_weather_at", 0L);
        } catch (Throwable ignored) {}
        cached = "";
        fetchedAt = 0;
        restored = true;
    }

    private static void restore() {
        if (restored) return;
        restored = true;
        try {
            cached = com.orhanobut.hawk.Hawk.get("ysc_weather_text", "");
            Object at = com.orhanobut.hawk.Hawk.get("ysc_weather_at", null);
            if (at instanceof Number) fetchedAt = ((Number) at).longValue();
        } catch (Throwable ignored) {}
    }

    /** 天气是否该刷新（顶栏时钟据此决定 5 秒刷还是整分钟刷）。 */
    static boolean needsRefresh() {
        restore();
        long now = System.currentTimeMillis();
        long ttl = cached.isEmpty() ? 30_000L : 30 * 60_000L;
        return now - fetchedAt > ttl;
    }

    static String text() {
        restore();
        long now = System.currentTimeMillis();
        // 上次天气先显示；冷启动前 12 秒不发天气请求，让首页首批
        // 分类/海报先走，之后时钟 tick 会触发刷新。
        if (needsRefresh() && !fetching
                && now - PROCESS_START >= 12_000L) {
            fetching = true;
            Thread t = new Thread(() -> {
                try {
                    String got = fetch();
                    if (got != null && !got.isEmpty()) {
                        cached = got;
                        try {
                            com.orhanobut.hawk.Hawk.put("ysc_weather_text", got);
                            com.orhanobut.hawk.Hawk.put("ysc_weather_at",
                                    System.currentTimeMillis());
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {
                } finally {
                    fetchedAt = System.currentTimeMillis();
                    fetching = false;
                }
            }, "ysc-weather");
            t.setPriority(Thread.MIN_PRIORITY);
            t.start();
        }
        return cached;
    }

    private static String fetch() {
        String manual = manualCity();
        if (!manual.isEmpty()) {
            String got = fetchCity(manual);
            if (got != null && !got.isEmpty()) return got;
        }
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

    private static String fetchCity(String city) {
        try {
            String q = java.net.URLEncoder.encode(city, "UTF-8");
            JSONObject g = null;
            for (String scheme : new String[]{"http", "https"}) {
                try {
                    g = getJson(scheme + "://geocoding-api.open-meteo.com/v1/search?name="
                            + q + "&count=1&language=zh&format=json");
                    break;
                } catch (Throwable ignored) {}
            }
            if (g == null) return null;
            JSONArray results = g.optJSONArray("results");
            if (results == null || results.length() == 0) return null;
            JSONObject first = results.optJSONObject(0);
            double lat = first.optDouble("latitude", Double.NaN);
            double lon = first.optDouble("longitude", Double.NaN);
            if (Double.isNaN(lat) || Double.isNaN(lon)) return null;
            String name = first.optString("name", city);
            JSONObject w = null;
            for (String scheme : new String[]{"http", "https"}) {
                try {
                    w = getJson(scheme + "://api.open-meteo.com/v1/forecast?latitude="
                            + lat + "&longitude=" + lon + "&current=temperature_2m,weather_code");
                    break;
                } catch (Throwable ignored) {}
            }
            if (w == null) return null;
            JSONObject cur = w.optJSONObject("current");
            if (cur == null) return null;
            int code = cur.optInt("weather_code", -1);
            double temp = cur.optDouble("temperature_2m", Double.NaN);
            StringBuilder sb = new StringBuilder();
            sb.append(name).append(' ').append(desc(code));
            if (!Double.isNaN(temp)) sb.append(' ').append(Math.round(temp)).append("°C");
            return sb.toString().trim();
        } catch (Throwable ignored) {
            return null;
        }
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
