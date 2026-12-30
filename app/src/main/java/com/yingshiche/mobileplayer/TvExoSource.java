package com.yingshiche.mobileplayer;

import android.content.Context;
import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MergingMediaSource;
import androidx.media3.exoplayer.source.SingleSampleMediaSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;
import xyz.doikki.videoplayer.exo.MobileDecodeTrackSelector;
import xyz.doikki.videoplayer.exo.OkHttpDataSource;

/**
 * TV 适配层：EXO 数据源整套走手机端 ExoMediaSourceHelper
 * （OkGoHelper 注入的 OkHttp 客户端、headers/format 处理、
 * HLS/DASH/ISO/预缓存消费都在手机逻辑里）。
 */
public final class TvExoSource {

    private TvExoSource() {}

    /** 解码选轨器：手机端 MobileDecodeTrackSelector（自动/系统/FFmpeg）。 */
    public static MobileDecodeTrackSelector decodeTrackSelector(Context context) {
        return new MobileDecodeTrackSelector(context);
    }

    public static MediaSource mediaSource(Context context, String url,
                                          Map<String, String> headers) {
        return ExoMediaSourceHelper.getInstance(context)
                .getMediaSource(url, TvPlaySpec.checkUa(headers));
    }

    public static MediaSource mediaSource(Context context, String url,
                                          Map<String, String> headers,
                                          List<MediaItem.SubtitleConfiguration> subs) {
        Map<String, String> req = TvPlaySpec.checkUa(headers);
        MediaSource source = ExoMediaSourceHelper.getInstance(context)
                .getMediaSource(url, req);
        if (subs == null || subs.isEmpty()) return source;
        // 外挂字幕侧载合并（与手机端 PGS 侧载同路子，文本字幕走 SingleSample）
        List<MediaSource> parts = new ArrayList<>();
        parts.add(source);
        for (MediaItem.SubtitleConfiguration sub : subs) {
            parts.add(new SingleSampleMediaSource.Factory(
                    dataSourceFactory(context, req))
                    .createMediaSource(sub, C.TIME_UNSET));
        }
        return new MergingMediaSource(parts.toArray(new MediaSource[0]));
    }

    /** 预载消费：手机端 NextEpisodeMediaCache 只读缓存（helper 内判定）。 */
    public static MediaSource preloadedMediaSource(Context context, String url,
                                                   Map<String, String> headers,
                                                   String cacheKey) {
        return ExoMediaSourceHelper.getInstance(context)
                .getPreloadedMediaSource(url, TvPlaySpec.checkUa(headers),
                        cacheKey, null, null);
    }

    private static DataSource.Factory dataSourceFactory(
            Context context, Map<String, String> headers) {
        Map<String, String> req = TvPlaySpec.checkUa(headers);
        String ua = TvPlaySpec.PLAYBACK_UA;
        java.util.Map<String, String> rest = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, String> e : req.entrySet()) {
            if (e.getKey().equalsIgnoreCase("User-Agent")) ua = e.getValue();
            else if (!e.getKey().equalsIgnoreCase(TvPlaySpec.HEADER_FORMAT))
                rest.put(e.getKey(), e.getValue());
        }
        OkHttpDataSource.Factory okFactory =
                new OkHttpDataSource.Factory(
                        com.github.tvbox.osc.util.OkGoHelper.getDefaultClient() != null
                                ? com.github.tvbox.osc.util.OkGoHelper.getDefaultClient()
                                : new okhttp3.OkHttpClient())
                        .setUserAgent(ua);
        okFactory.setDefaultRequestProperties(rest);
        return new DefaultDataSource.Factory(context, okFactory);
    }
}
