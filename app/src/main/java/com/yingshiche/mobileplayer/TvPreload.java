package com.yingshiche.mobileplayer;

import android.content.Context;

import java.util.Map;

import xyz.doikki.videoplayer.exo.NextEpisodeMediaCache;

/**
 * TV 适配层：下一集预缓存整套走手机端 NextEpisodeMediaCache。
 */
public final class TvPreload {

    public interface Callback {
        void onProgress(String key, long bytes);
        void onCompleted(String key, long bytes);
        void onFailed(String key, String reason);
    }

    private final NextEpisodeMediaCache cache;

    private TvPreload(Context context) {
        cache = NextEpisodeMediaCache.get(context);
    }

    public static synchronized TvPreload get(Context context) {
        return new TvPreload(context);
    }

    public void startPrecache(String key, String url,
                              Map<String, String> headers,
                              long startPositionMs, long durationMs,
                              long maxBytes, Callback callback) {
        cache.startPrecache(key, url, TvPlaySpec.checkUa(headers),
                startPositionMs, durationMs, maxBytes,
                callback == null ? null : new NextEpisodeMediaCache.PrecacheCallback() {
                    @Override public void onProgress(String k, long bytes) {
                        callback.onProgress(k, bytes);
                    }
                    @Override public void onCompleted(String k, long bytes) {
                        callback.onCompleted(k, bytes);
                    }
                    @Override public void onFailed(String k, String reason) {
                        callback.onFailed(k, reason);
                    }
                });
    }

    public void stopPrecache() { cache.stopPrecache(); }

    public long cachedBytesFor(String key) { return cache.cachedBytesFor(key); }

    public void evict(String key) { cache.evict(key); }

    public void evictAllUnused() { cache.evictAllUnused(); }
}
