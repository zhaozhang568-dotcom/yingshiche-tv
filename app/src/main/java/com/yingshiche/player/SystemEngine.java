package com.yingshiche.player;

import android.content.Context;
import android.media.MediaPlayer;
import android.net.Uri;
import android.view.Surface;

import java.util.Map;

/** 系统内核：手动选才进，失败停当前报错不自动跳。 */
public final class SystemEngine implements PlayerEngine {

    private final Context appContext;
    private MediaPlayer player;
    private Listener listener;
    private String url = "";
    private Map<String, String> headers;
    private Surface surface;

    public SystemEngine(Context context) {
        appContext = context.getApplicationContext();
    }

    @Override public Type type() { return Type.SYSTEM; }
    @Override public void setListener(Listener listener) { this.listener = listener; }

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
            player = new MediaPlayer();
            if (surface != null) player.setSurface(surface);
            player.setOnPreparedListener(mp -> {
                if (listener != null) listener.onPrepared();
            });
            player.setOnErrorListener((mp, what, extra) -> {
                if (listener != null)
                    listener.onError("系统内核播放失败（" + what + "/" + extra
                            + "），已停在当前内核，可手动换内核/线路");
                return true;
            });
            player.setOnCompletionListener(mp -> {
                if (listener != null) listener.onEnded();
            });
            player.setOnInfoListener((mp, what, extra) -> {
                if (listener != null) {
                    if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START)
                        listener.onBuffering(true);
                    else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END)
                        listener.onBuffering(false);
                }
                return false;
            });
            player.setDataSource(appContext, Uri.parse(url), headers);
            player.prepareAsync();
        } catch (Throwable t) {
            if (listener != null)
                listener.onError("系统内核起播失败：" + t.getMessage());
        }
    }

    @Override public void play() { if (player != null) player.start(); }
    @Override public void pause() {
        if (player != null && player.isPlaying()) player.pause();
    }
    @Override public void stop() {
        if (player != null) {
            try { player.stop(); } catch (Throwable ignored) {}
        }
    }
    @Override public void release() { releasePlayer(); }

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
        if (player != null) player.seekTo((int) Math.max(0, positionMs));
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
