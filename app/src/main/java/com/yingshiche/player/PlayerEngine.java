package com.yingshiche.player;

import android.view.Surface;

import java.util.Map;

/**
 * 内核接口（按默影视 PlayerManager/引擎分层重写）：
 * EXO/IJK/MPV/System 只能手动选，删自动跳——
 * 失败同地址瞬时重试不超过 2 次后停当前分类报错，
 * 不自动降级到下一内核（与默影视自动降级的差异，哥哥定）。
 */
public interface PlayerEngine {

    enum Type { EXO, IJK, MPV, SYSTEM }

    interface Listener {
        void onPrepared();
        void onError(String message);
        void onEnded();
        void onBuffering(boolean buffering);
    }

    Type type();

    void setListener(Listener listener);

    void attachSurface(Surface surface, int width, int height);

    void detachSurface();

    void setDataSource(String url, Map<String, String> headers);

    void prepare();

    void play();

    void pause();

    void stop();

    void release();

    void seekTo(long positionMs);

    long positionMs();

    long durationMs();

    boolean isPlaying();
}
