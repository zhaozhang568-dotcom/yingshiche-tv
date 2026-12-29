package com.feiplay.nativeui;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** 顶栏天气：IP 定位城市 + open-meteo 免费接口，无密钥；失败静默只留日期星期。 */
final class YscWeather {
    private static volatile String cached = "";
    private static volatile long fetchedAt = 0;
    private static volatile boolean fetching = false;

    static String text() {
        long now = System.currentTimeMillis();
        if (now - fetchedAt > 30 * 60_000L && !fetching) {
            fetching = true;
            new Thread(() -> {
                try {
                    JSONObject loc = getJson("https://ipapi.co/json/");
                    double lat = loc.optDouble("latitude", Double.NaN);
                    double lon = loc.optDouble("longitude", Double.NaN);
                    String city = loc.optString("city", "");
                    if (!Double.isNaN(lat) && !Double.isNaN(lon)) {
                        JSONObject w = getJson("https://api.open-meteo.com/v1/forecast?latitude="
                                + lat + "&longitude=" + lon + "&current=temperature_2m,weather_code");
                        JSONObject cur = w.optJSONObject("current");
                        if (cur != null) {
                            int code = cur.optInt("weather_code", -1);
                            double temp = cur.optDouble("temperature_2m", Double.NaN);
                            StringBuilder sb = new StringBuilder();
                            if (!city.isEmpty()) sb.append(city).append(' ');
                            sb.append(desc(code));
                            if (!Double.isNaN(temp)) sb.append(' ').append(Math.round(temp)).append("°C");
                            cached = sb.toString().trim();
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    fetchedAt = System.currentTimeMillis();
                    fetching = false;
                }
            }, "ysc-weather").start();
        }
        return cached;
    }

    private static JSONObject getJson(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(5000);
        c.setRequestProperty("User-Agent", "yingshiche-tv");
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            return new JSONObject(sb.toString());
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
