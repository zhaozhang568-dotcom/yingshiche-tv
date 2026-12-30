package com.yingshiche.player;

import android.content.Context;
import android.net.Uri;

import androidx.media3.common.MediaItem;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.CacheWriter;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.extractor.DefaultExtractorsFactory;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 下一集预载（按默影视预载行为重写）：默认关，用户开才预载；
 * 失败熔断（连续失败停预载，不抢当前播放）；headers 随
 * MediaItem/数据源一份带，缓存键含 headers 哈希隔离。
 */
public final class Preload {

    public interface Callback {
        void onProgress(String key, long bytes);
        void onCompleted(String key, long bytes);
        void onFailed(String key, String reason);
    }

    private static final String PREF = "mobile_next_preload_v2";
    private static final int MAX_FAILURES = 3;

    private static Preload shared;
    private final Context appContext;
    private SimpleCache cache;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ysc-preload");
        t.setDaemon(true);
        return t;
    });
    private Future<?> activeTask;
    private final AtomicInteger failures = new AtomicInteger(0);

    private Preload(Context context) {
        appContext = context.getApplicationContext();
    }

    public static synchronized Preload get(Context context) {
        if (shared == null) shared = new Preload(context);
        return shared;
    }

    /** 默认关：设置里没开就不预载。 */
    public static boolean enabled(Context context) {
        try {
            Boolean value = com.orhanobut.hawk.Hawk.get(PREF, false);
            return value != null && value;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public boolean circuitOpen() {
        return failures.get() >= MAX_FAILURES;
    }

    private synchronized SimpleCache store() {
        if (cache == null) {
            File dir = new File(appContext.getCacheDir(), "ysc-preload");
            cache = new SimpleCache(dir,
                    new LeastRecentlyUsedCacheEvictor(256L * 1024 * 1024));
        }
        return cache;
    }

    private static String cacheKey(String key, Map<String, String> headers) {
        return (key == null ? "" : key) + "#" + PlaySpec.headersHash(headers);
    }

    public synchronized void startPrecache(String key, String url,
                                           Map<String, String> headers,
                                           long startPositionMs,
                                           long durationMs, long maxBytes,
                                           Callback callback) {
        stopPrecache();
        if (!enabled(appContext) || circuitOpen()
                || key == null || url == null || url.isEmpty()) {
            if (callback != null) callback.onFailed(key, "disabled");
            return;
        }
        String fullKey = cacheKey(key, headers);
        activeTask = executor.submit(() -> {
            try {
                DataSource dataSource = ExoEngine
                        .dataSourceFactory(appContext, headers).createDataSource();
                CacheDataSource cacheSource = new CacheDataSource(
                        store(), dataSource,
                        CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
                DataSpec spec = new DataSpec.Builder()
                        .setUri(Uri.parse(url))
                        .setKey(fullKey)
                        .setLength(maxBytes)
                        .build();
                CacheWriter writer = new CacheWriter(cacheSource, spec, new byte[64 * 1024],
                        (requestLength, bytesCached, newBytesCached) -> {
                            if (callback != null)
                                callback.onProgress(key, bytesCached);
                        });
                writer.cache();
                failures.set(0);
                if (callback != null)
                    callback.onCompleted(key, cachedBytesFor(key, headers));
            } catch (Throwable t) {
                failures.incrementAndGet();
                if (callback != null)
                    callback.onFailed(key,
                            t.getMessage() == null ? "precache failed"
                                    : t.getMessage());
            }
        });
    }

    public synchronized void stopPrecache() {
        if (activeTask != null) {
            activeTask.cancel(true);
            activeTask = null;
        }
    }

    public long cachedBytesFor(String key) {
        return cachedBytesFor(key, null);
    }

    public long cachedBytesFor(String key, Map<String, String> headers) {
        try {
            long total = 0;
            for (androidx.media3.datasource.cache.CacheSpan span
                    : store().getCachedSpans(cacheKey(key, headers))) {
                total += span.length;
            }
            return total;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public boolean hasCachedData(String key, Map<String, String> headers) {
        return cachedBytesFor(key, headers) > 0;
    }

    public void evict(String key) {
        try {
            for (String cachedKey : store().getKeys()) {
                if (key == null || cachedKey.startsWith(key + "#"))
                    store().removeResource(cachedKey);
            }
        } catch (Throwable ignored) {}
    }

    public void evictAllUnused() {
        // LRU 上限已封顶；退页只停任务，不清用户预载缓存
        stopPrecache();
    }

    /** 预载消费源：只读缓存优先，miss 回源，headers 同一份。 */
    public static MediaSource mediaSource(Context context, String url,
                                          Map<String, String> headers,
                                          String key) {
        Preload preload = get(context);
        DataSource.Factory upstream =
                ExoEngine.dataSourceFactory(context, headers);
        String fullKey = cacheKey(key, headers);
        DataSource.Factory factory = () -> new CacheDataSource(
                preload.store(), upstream.createDataSource(),
                CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR);
        PlaySpec spec = new PlaySpec();
        spec.url = url;
        spec.setHeaders(headers);
        MediaItem item = spec.toMediaItem().buildUpon()
                .setUri(url)
                .setCustomCacheKey(fullKey)
                .build();
        return new DefaultMediaSourceFactory(factory,
                new DefaultExtractorsFactory()).createMediaSource(item);
    }
}
