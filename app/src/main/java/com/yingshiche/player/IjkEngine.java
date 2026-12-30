package com.yingshiche.player;

import android.content.Context;
import android.view.Surface;

import java.util.Map;

import tv.danmaku.ijk.media.player.IMediaPlayer;
import tv.danmaku.ijk.media.player.IjkMediaPlayer;

/**
 * IJK 内核（按默影视 IJK 引擎行为重写）：手动选才进，
 * headers 一份定版后随数据源，失败停当前内核报错不自动跳。
 * 原生库在 player 模块 jniLibs（双架构），包装库已改名隔离。
 */
public final class IjkEngine implements PlayerEngine {

    private final Context appContext;
    private IjkMediaPlayer player;
    private Listener listener;
    private String url = "";
    private Map<String, String> headers;
    private Surface surface;

    public IjkEngine(Context context) {
        appContext = context.getApplicationContext();
    }

    @Override public Type type() { return Type.IJK; }

    @Override public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Override public void attachSurface(Surface surface, int width, int height) {
        this.surface = surface;
        if (player != null && surface != null) player.setSurface(surface);
    }

    @Override public void detachSurface() {
        if (player != null) {
            try { player.setSurface(null); } catch (Throwable ignored) {}
        }
        surface = null;
    }

    @Override public void setDataSource(String url, Map<String, String> headers) {
        this.url = url == null ? "" : url;
        this.headers = PlaySpec.finalizeHeaders(headers);
    }

    @Override public void prepare() {
        releasePlayer();
        try {
            player = new IjkMediaPlayer();
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER,
                    "mediacodec", 1);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER,
                    "mediacodec-auto-rotate", 1);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER,
                    "mediacodec-handle-resolution-change", 1);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT,
                    "reconnect", 1);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT,
                    "user_agent", PlaySpec.PLAYBACK_UA);
            if (surface != null) player.setSurface(surface);
            player.setOnPreparedListener(mp -> {
                if (listener != null) listener.onPrepared();
            });
            player.setOnErrorListener((mp, what, extra) -> {
                if (listener != null)
                    listener.onError("IJK 播放失败（" + what + "/" + extra
                            + "），已停在当前内核，可手动换内核/线路");
                return true;
            });
            player.setOnCompletionListener(mp -> {
                if (listener != null) listener.onEnded();
            });
            player.setOnInfoListener((mp, what, extra) -> {
                if (listener != null) {
                    if (what == IMediaPlayer.MEDIA_INFO_BUFFERING_START)
                        listener.onBuffering(true);
                    else if (what == IMediaPlayer.MEDIA_INFO_BUFFERING_END)
                        listener.onBuffering(false);
                }
                return false;
            });
            player.setDataSource(url, headers);
            player.prepareAsync();
        } catch (Throwable t) {
            if (listener != null)
                listener.onError("IJK 起播失败：" + t.getMessage());
        }
    }

    @Override public void play() {
        if (player != null) player.start();
    }

    @Override public void pause() {
        if (player != null && player.isPlaying()) player.pause();
    }

    @Override public void stop() {
        if (player != null) {
            try { player.stop(); } catch (Throwable ignored) {}
        }
    }

    @Override public void release() {
        releasePlayer();
    }

    private void releasePlayer() {
        if (player != null) {
            try {
                player.stop();
                player.release();
            } catch (Throwable ignored) {}
            player = null;
        }
    }

    @Override public void seekTo(long positionMs) {
        if (player != null) player.seekTo(Math.max(0, positionMs));
    }

    @Override public long positionMs() {
        return player == null ? 0 : Math.max(0, player.getCurrentPosition());
    }

    @Override public long durationMs() {
        return player == null ? 0 : Math.max(0, player.getDuration());
    }

    @Override public boolean isPlaying() {
        return player != null && player.isPlaying();
    }
}
