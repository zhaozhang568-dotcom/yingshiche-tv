package com.feiplay.nativeui;

import android.graphics.Color;
import android.os.Bundle;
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
 * IJK 手动内核页：详情解码菜单手动选 IJK 才进，只接已解析
 * url+headers+进度。失败停在本页报错，返回键回详情；
 * 不自动跳 EXO/MPV、不自动换源。遥控：确认暂停/继续，
 * 左右快退/快进 10 秒，返回退出。
 */
public class YscIjkActivity extends TvActivity
        implements SurfaceHolder.Callback {
    private IjkMediaPlayer player;
    private TextView status;
    private String url = "";
    private String title = "";
    private final Map<String, String> headers = new HashMap<>();
    private boolean prepared = false;
    private long startPosition = 0;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        url = getIntent() == null ? "" : getIntent().getStringExtra("url");
        if (url == null) url = "";
        startPosition = getIntent() == null ? 0
                : getIntent().getLongExtra("position", 0);
        title = getIntent() == null ? "" : getIntent().getStringExtra("title");
        if (title == null) title = "";
        try {
            String raw = getIntent() == null ? null
                    : getIntent().getStringExtra("headers");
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
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));
        status = Ui.text(this, "IJK 内核"
                + (title.isEmpty() ? "" : " · " + title)
                + "\n正在起播…", 16, Ui.TEXT);
        status.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        root.addView(status, lp);
        setContentView(root);
        if (url.isEmpty())
            status.setText("没有播放地址，返回换一条线路");
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (url.isEmpty() || player != null) return;
        try {
            // 显式验库：缺件/架构不对在这里明确报错，不吞错
            IjkMediaPlayer.loadLibrariesOnce(null);
            IjkMediaPlayer.native_profileBegin("libijkplayer.so");
            player = new IjkMediaPlayer();
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER,
                    "mediacodec", 1);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_PLAYER,
                    "opensles", 0);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT,
                    "http-detect-range-support", 0);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_FORMAT,
                    "probesize", 1024 * 1024);
            player.setOption(IjkMediaPlayer.OPT_CATEGORY_CODEC,
                    "skip_loop_filter", 48);
            player.setSurface(holder.getSurface());
            player.setDataSource(url, PlayResolve.checkUa(headers));
            player.setOnPreparedListener(mp -> {
                prepared = true;
                status.setVisibility(android.view.View.GONE);
                if (startPosition > 0) {
                    try { mp.seekTo(startPosition); } catch (Throwable ignored) {}
                    startPosition = 0;
                }
                mp.start();
            });
            player.setOnErrorListener((mp, what, extra) -> {
                prepared = false;
                status.setVisibility(android.view.View.VISIBLE);
                status.setText("IJK 播放出错（" + what + "/" + extra
                        + "），已停在本页，返回可手动换线路或内核");
                return true;
            });
            player.setOnCompletionListener(mp -> finish());
            player.prepareAsync();
        } catch (Throwable t) {
            status.setText("IJK 内核启动失败：" + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " " + t.getMessage())
                    + "\n返回可手动换内核");
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {}

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) { release(); }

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
        if (event.getAction() == KeyEvent.ACTION_DOWN && prepared
                && player != null) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_DPAD_CENTER
                    || code == KeyEvent.KEYCODE_ENTER
                    || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                if (player.isPlaying()) player.pause(); else player.start();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                long delta = code == KeyEvent.KEYCODE_DPAD_LEFT
                        ? -10_000 : 10_000;
                long target = Math.max(0,
                        player.getCurrentPosition() + delta);
                long dur = player.getDuration();
                if (dur > 0) target = Math.min(target, dur);
                player.seekTo(target);
                return true;
            }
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
        super.onDestroy();
    }
}
