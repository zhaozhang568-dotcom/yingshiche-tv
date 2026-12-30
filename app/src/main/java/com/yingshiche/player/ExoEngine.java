package com.yingshiche.player;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.MergingMediaSource;
import androidx.media3.exoplayer.source.SingleSampleMediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.extractor.DefaultExtractorsFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

/**
 * EXO 引擎（按默影视 ExoPlayerEngine/MediaSourceFactory 行为重写）：
 * 单一 OkHttp 数据源链 30 秒超时，UA 从 headers 抽出单独设；
 * HLS/DASH 直喂 EXO 带 headers，永不改道本地代理；
 * 外挂字幕侧载进 MediaItem（同一条数据源链，不切链）；
 * 音轨/字幕选择持久化恢复；解码模式选轨（自动/系统/FFmpeg）。
 */
public final class ExoEngine {

    private static volatile OkHttpClient sharedClient;

    private ExoEngine() {}

    public static OkHttpClient httpClient() {
        if (sharedClient == null) {
            synchronized (ExoEngine.class) {
                if (sharedClient == null) {
                    sharedClient = new OkHttpClient.Builder()
                            .connectTimeout(30, TimeUnit.SECONDS)
                            .readTimeout(30, TimeUnit.SECONDS)
                            .writeTimeout(30, TimeUnit.SECONDS)
                            .retryOnConnectionFailure(true)
                            .build();
                }
            }
        }
        return sharedClient;
    }

    /** 数据源工厂：headers 一份定版后注入，UA 单独设。 */
    public static DataSource.Factory dataSourceFactory(
            Context context, Map<String, String> headers) {
        Map<String, String> req = PlaySpec.finalizeHeaders(headers);
        String ua = PlaySpec.PLAYBACK_UA;
        Map<String, String> rest = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : req.entrySet()) {
            if (e.getKey().equalsIgnoreCase("User-Agent")) ua = e.getValue();
            else if (!e.getKey().equalsIgnoreCase(PlaySpec.HEADER_FORMAT))
                rest.put(e.getKey(), e.getValue());
        }
        xyz.doikki.videoplayer.exo.OkHttpDataSource.Factory okFactory =
                new xyz.doikki.videoplayer.exo.OkHttpDataSource.Factory(httpClient())
                        .setUserAgent(ua)
                        .setDefaultRequestProperties(rest);
        return new DefaultDataSource.Factory(context, okFactory);
    }

    public static MediaSource mediaSource(Context context, PlaySpec spec) {
        return mediaSource(context, spec.url, spec.headers,
                spec.subtitleConfigurations());
    }

    public static MediaSource mediaSource(Context context, String url,
                                          Map<String, String> headers) {
        return mediaSource(context, url, headers, null);
    }

    public static MediaSource mediaSource(
            Context context, String url, Map<String, String> headers,
            List<MediaItem.SubtitleConfiguration> subs) {
        PlaySpec spec = new PlaySpec();
        spec.url = url;
        spec.setHeaders(headers);
        MediaItem item = spec.toMediaItem();
        if (subs != null && !subs.isEmpty()) {
            item = item.buildUpon().setSubtitleConfigurations(subs).build();
        }
        // HLS/DASH/渐进统一 DefaultMediaSourceFactory 直喂，
        // 容器按地址/format 识别，不改道本地代理
        DefaultMediaSourceFactory factory = new DefaultMediaSourceFactory(
                dataSourceFactory(context, headers),
                new DefaultExtractorsFactory());
        MediaSource source = factory.createMediaSource(item);
        if (subs != null && !subs.isEmpty()) {
            // 字幕侧载：与视频同一数据源链合并，不切第二条链
            List<MediaSource> parts = new ArrayList<>();
            parts.add(source);
            for (MediaItem.SubtitleConfiguration sub : subs) {
                parts.add(new SingleSampleMediaSource.Factory(
                        dataSourceFactory(context, headers))
                        .createMediaSource(sub, C.TIME_UNSET));
            }
            source = new MergingMediaSource(
                    parts.toArray(new MediaSource[0]));
        }
        return source;
    }

    /** 预载消费：只读缓存 + 同一份 headers（随 MediaItem）。 */
    public static MediaSource preloadedMediaSource(
            Context context, String url, Map<String, String> headers,
            String cacheKey) {
        return Preload.mediaSource(context, url, headers, cacheKey);
    }

    // ------------------------------------------------------------ 解码选轨

    /** 解码模式选轨器：0 自动 / 1 系统 / 2 FFmpeg 软解。 */
    public static final class DecodeTrackSelector extends DefaultTrackSelector {
        public static final int AUTO = 0;
        public static final int PLATFORM = 1;
        public static final int SOFTWARE = 2;

        private int audioMode = AUTO;
        private int videoMode = AUTO;

        public DecodeTrackSelector(Context context) {
            super(context);
        }

        public void setDecodeModes(int audioMode, int videoMode) {
            this.audioMode = audioMode;
            this.videoMode = videoMode;
        }

        public boolean prefersRenderer(String name, int trackType) {
            boolean ffmpeg = name != null && name.startsWith("Ffmpeg");
            int mode = trackType == C.TRACK_TYPE_VIDEO ? videoMode : audioMode;
            return mode == SOFTWARE ? ffmpeg : !ffmpeg;
        }
    }

    // ------------------------------------------------------------ 音轨/字幕持久化

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("ysc_player_tracks",
                Context.MODE_PRIVATE);
    }

    /** 记住音轨/字幕选择（按语言+标签），下次起播恢复。 */
    public static void rememberTrack(Context context, int trackType,
                                     String language, String label) {
        prefs(context).edit()
                .putString("track_" + trackType,
                        (language == null ? "" : language) + "|"
                                + (label == null ? "" : label))
                .apply();
    }

    public static void restoreTracks(Context context, ExoPlayer player) {
        if (player == null) return;
        Tracks tracks = player.getCurrentTracks();
        for (int type : new int[]{C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT}) {
            String saved = prefs(context).getString("track_" + type, "");
            if (saved == null || saved.isEmpty()) continue;
            String[] parts = saved.split("\\|", 2);
            String wantLang = parts.length > 0 ? parts[0] : "";
            String wantLabel = parts.length > 1 ? parts[1] : "";
            for (Tracks.Group group : tracks.getGroups()) {
                if (group.getType() != type) continue;
                for (int i = 0; i < group.length; i++) {
                    if (!group.isTrackSupported(i)) continue;
                    androidx.media3.common.Format format =
                            group.getTrackFormat(i);
                    boolean langMatch = wantLang.isEmpty()
                            || wantLang.equalsIgnoreCase(
                            format.language == null ? "" : format.language);
                    boolean labelMatch = wantLabel.isEmpty()
                            || wantLabel.equals(format.label);
                    if (langMatch && labelMatch) {
                        player.setTrackSelectionParameters(
                                player.getTrackSelectionParameters()
                                        .buildUpon()
                                        .setOverrideForType(
                                                new TrackSelectionOverride(
                                                        group.getMediaTrackGroup(), i))
                                        .build());
                        break;
                    }
                }
            }
        }
    }

    public static String guessFormat(String url, Map<String, String> headers) {
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() != null
                        && e.getKey().equalsIgnoreCase(PlaySpec.HEADER_FORMAT)
                        && e.getValue() != null && !e.getValue().trim().isEmpty())
                    return e.getValue().trim().toLowerCase(Locale.ROOT);
            }
        }
        if (url == null) return "";
        String u = url.toLowerCase(Locale.ROOT);
        if (u.contains(".m3u8")) return "hls";
        if (u.contains(".mpd")) return "dash";
        return "";
    }

    public static String mimeForFormat(String format) {
        if ("hls".equals(format)) return MimeTypes.APPLICATION_M3U8;
        if ("dash".equals(format)) return MimeTypes.APPLICATION_MPD;
        return null;
    }

    public static Uri uri(String url) {
        return Uri.parse(url == null ? "" : url);
    }
}
