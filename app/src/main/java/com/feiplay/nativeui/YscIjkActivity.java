package com.feiplay.nativeui;

import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import tv.danmaku.ijk.media.player.IjkMediaPlayer;

/**
 * IJK 内核播放页：设置里切到 IJK 时详情/直播起播进这里。
 * 方向键左右快退/快进 10 秒，确认暂停/播放，返回退出。
 */
public class YscIjkActivity extends TvActivity implements SurfaceHolder.Callback {
    private IjkMediaPlayer player;
    private TextView status;
    private String url = "";
    private final Map<String, String> headers = new HashMap<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean prepared = false;
    private long startPosition = 0;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        url = getIntent() == null ? "" : getIntent().getStringExtra("url");
        if (url == null) url = "";
        startPosition = getIntent() == null ? 0
                : getIntent().getLongExtra("position", 0);
        String title = getIntent() == null ? "" : getIntent().getStringExtra("title");
        try {
            String raw = getIntent() == null ? null : getIntent().getStringExtra("headers");
            if (raw != null && !raw.isEmpty()) {
                JSONObject obj = new JSONObject(raw);
                Iterator<String> keys = obj.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    headers.put(k, obj.optString(k));
                }
            }
        } catch (Throwable ignored) {}
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        SurfaceView surface = new SurfaceView(this);
        surface.getHolder().addCallback(this);
        root.addView(surface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        status = Ui.text(this, "IJK 内核" + (title == null || title.isEmpty() ? "" : " · " + title)
                + "\n正在起播…", 16, Ui.TEXT);
        status.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        root.addView(status, lp);
        setContentView(root);
        if (url.isEmpty()) status.setText("没有播放地址，返回换一条线路");
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (url.isEmpty() || player != null) return;
        try {
            IjkMediaPlayer.loadLibrariesOnce(null);
            IjkMediaPlayer.native_profileBegin("libijkplayer.so");
            player = new IjkMediaPlayer();
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "mediacodec", 1);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER, "opensles", 0);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "http-detect-range-support", 0);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT, "probesize", 1024 * 1024);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC, "skip_loop_filter", 48);
            player.setSurface(holder.getSurface());
            player.setDataSource(url, headers);
            player.setOnPreparedListener(mp -> {
                prepared = true;
                status.setVisibility(android.view.View.GONE);
                // 播放中切内核进来：续到切换前进度
                if (startPosition > 0) {
                    try { mp.seekTo(startPosition); } catch (Throwable ignored) {}
                    startPosition = 0;
                }
                mp.start();
            });
            player.setOnErrorListener((mp, what, extra) -> {
                status.setVisibility(android.view.View.VISIBLE);
                status.setText("IJK 播放出错，返回换线路或切回 EXO 内核");
                return true;
            });
            player.setOnCompletionListener(mp -> finish());
            player.prepareAsync();
        } catch (Throwable t) {
            status.setText("IJK 内核启动失败，返回切回 EXO 内核");
        }
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {}
    @Override public void surfaceDestroyed(SurfaceHolder holder) { release(); }

    private void release() {
        try {
            if (player != null) {
                player.stop();
                player.release();
            }
        } catch (Throwable ignored) {}
        player = null;
        prepared = false;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && player != null && prepared) {
            try {
                switch (event.getKeyCode()) {
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        player.seekTo(Math.max(0, player.getCurrentPosition() - 10_000));
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        player.seekTo(player.getCurrentPosition() + 10_000);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER:
                    case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                        if (player.isPlaying()) player.pause(); else player.start();
                        return true;
                    default:
                        break;
                }
            } catch (Throwable ignored) {}
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            if (player != null && player.isPlaying()) player.pause();
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onDestroy() {
        release();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
