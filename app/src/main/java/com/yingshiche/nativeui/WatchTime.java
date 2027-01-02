package com.yingshiche.nativeui;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Map;

/**
 * 累计观看（照原版 A WatchTimeStore 移植，同存储 watch_time 同键格式）：
 * 实际播放的墙钟时间，按接口地址分开累计，独立于续播位置和可删除的历史。
 * 内存累加，攒够 15 秒或 flush 时落盘。历史页「累计观看」读这里，
 * 不再拿历史进度合计冒充。
 */
final class WatchTime {

    private static final long SAVE_INTERVAL_MS = 15_000L;
    private static SharedPreferences preferences;
    // 24：按接口地址封顶（旧版只增不清理），淘汰前落盘不丢累计
    private static final int MAX_COUNTERS = 64;
    private static final Map<String, Counter> counters =
            new java.util.LinkedHashMap<String, Counter>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, Counter> e) {
                    if (size() <= MAX_COUNTERS) return false;
                    Counter old = e.getValue();
                    if (preferences != null && old.saved != old.total) {
                        preferences.edit().putLong(old.key, old.total).apply();
                        old.saved = old.total;
                    }
                    return true;
                }
            };

    private static final class Counter {
        final String key;
        long saved;
        long total;

        Counter(String key, long saved) {
            this.key = key;
            this.saved = saved;
            this.total = saved;
        }
    }

    private WatchTime() {}

    static synchronized void initialize(Context context) {
        if (preferences == null && context != null)
            preferences = context.getApplicationContext()
                    .getSharedPreferences("watch_time", Context.MODE_PRIVATE);
    }

    private static Counter counter(String apiUrl) {
        String api = apiUrl == null ? "" : apiUrl;
        Counter c = counters.get(api);
        if (c == null) {
            String key = "total_watched_ms:" + api;
            long saved = preferences == null ? 0L
                    : Math.max(0L, preferences.getLong(key, 0L));
            c = new Counter(key, saved);
            counters.put(api, c);
        }
        return c;
    }

    static synchronized long totalMs(Context context, String apiUrl) {
        initialize(context);
        return counter(apiUrl).total;
    }

    static synchronized void add(Context context, String apiUrl, long deltaMs) {
        if (deltaMs <= 0) return;
        initialize(context);
        Counter c = counter(apiUrl);
        c.total += deltaMs;
        if (c.total - c.saved >= SAVE_INTERVAL_MS) flushLocked(apiUrl);
    }

    static synchronized void flush(String apiUrl) {
        flushLocked(apiUrl == null ? "" : apiUrl);
    }

    private static void flushLocked(String apiUrl) {
        Counter c = counters.get(apiUrl);
        if (c == null || preferences == null || c.saved == c.total) return;
        preferences.edit().putLong(c.key, c.total).apply();
        c.saved = c.total;
    }
}
