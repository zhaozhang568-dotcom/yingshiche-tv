package com.yingshiche.nativeui;

import com.orhanobut.hawk.Hawk;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 缓存效果统计（照原版 A CacheStats 移植，同键 kp_cache_stats_v1 同格式）：
 * TMDB 命中/过期命中/联网次数、冷启动首页出现与最新内容到齐耗时。
 * 计数先在内存累加，攒够一批或设置页来读时才写 Hawk。
 * 设置「存储与缓存」三指标卡读这里，不再是永远 0 的假数。
 */
final class CacheStats {

    private static final String KEY = "kp_cache_stats_v1";

    static final class Totals {
        final long hits, stale, network, instantMs, liveMs, at;

        Totals(long hits, long stale, long network,
               long instantMs, long liveMs, long at) {
            this.hits = hits;
            this.stale = stale;
            this.network = network;
            this.instantMs = instantMs;
            this.liveMs = liveMs;
            this.at = at;
        }
    }

    private static final AtomicLong hits = new AtomicLong();
    private static final AtomicLong stale = new AtomicLong();
    private static final AtomicLong network = new AtomicLong();
    private static final AtomicInteger pending = new AtomicInteger();
    private static final Object LOCK = new Object();
    private static volatile Totals base;
    private static boolean dirty = false;

    private CacheStats() {}

    static void tmdbHit() { bump(hits); }
    static void tmdbStale() { bump(stale); }
    static void tmdbNetwork() { bump(network); }

    /** 冷启动：快照出现耗时（无快照 -1）+ 最新内容到齐耗时，进程起算。 */
    static void recordHomeStartup(long instantMs, long liveMs) {
        synchronized (LOCK) {
            Totals b = base();
            base = new Totals(b.hits, b.stale, b.network,
                    instantMs, liveMs, System.currentTimeMillis());
            dirty = true;
            flushLocked();
        }
    }

    static Totals snapshot() {
        synchronized (LOCK) {
            flushLocked();
            return base();
        }
    }

    private static void bump(AtomicLong counter) {
        counter.incrementAndGet();
        if (pending.incrementAndGet() >= 24) {
            synchronized (LOCK) { flushLocked(); }
        }
    }

    private static Totals base() {
        Totals b = base;
        if (b != null) return b;
        synchronized (LOCK) {
            if (base == null) {
                Totals loaded = new Totals(0, 0, 0, -1, -1, 0);
                try {
                    JSONObject o = new JSONObject(Prefs.str(KEY, "{}"));
                    loaded = new Totals(o.optLong("hits", 0),
                            o.optLong("stale", 0), o.optLong("network", 0),
                            o.optLong("instant", -1), o.optLong("live", -1),
                            o.optLong("at", 0));
                } catch (Throwable ignored) { /* 旧统计坏了从 0 开始，不挡设置页 */ }
                base = loaded;
            }
            return base;
        }
    }

    private static void flushLocked() {
        long h = hits.getAndSet(0);
        long s = stale.getAndSet(0);
        long n = network.getAndSet(0);
        pending.set(0);
        Totals b = base();
        if (h == 0 && s == 0 && n == 0 && !dirty) return;
        dirty = false;
        Totals next = new Totals(b.hits + h, b.stale + s, b.network + n,
                b.instantMs, b.liveMs, b.at);
        base = next;
        try {
            Hawk.put(KEY, new JSONObject()
                    .put("hits", next.hits).put("stale", next.stale)
                    .put("network", next.network)
                    .put("instant", next.instantMs).put("live", next.liveMs)
                    .put("at", next.at).toString());
        } catch (Throwable ignored) { /* 写统计失败丢这一批，不影响使用 */ }
    }
}
