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

import xyz.doikki.videoplayer.mpv.MpvPlayer;
import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.PlaybackEventLog;

/**
 * MPV 手动内核页：详情解码菜单手动选 MPV 才进，只接已解析
 * url+headers+进度。原生库整套隔离加载（MpvLibLoader）。
 * 失败停在本页报错，返回键回详情；不自动跳 EXO/IJK、
 * 不自动换源、不自动降阶梯。遥控：确认暂停/继续，
 * 左右快退/快进 10 秒，返回退出。
 */
public class YscMpvActivity extends TvActivity
        implements SurfaceHolder.Callback {
    private MpvPlayer player;
    private TextView status;
    private String url = "";
    private String title = "";
    private final Map<String, String> headers = new HashMap<>();
    private boolean prepared = false;
    private long startPosition = 0;
    private final android.os.Handler main =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable startWatchdog;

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
        status = Ui.text(this, "MPV 内核"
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
        // 隔离库先加载，失败明确报错停本页，不假装能播
        if (!MpvLibLoader.ensureLoaded(this)) {
            status.setText(MpvLibLoader.error()
                    + "\n返回可手动换内核");
            return;
        }
        try {
            player = new MpvPlayer(this);
            player.setPlayerEventListener(
                    new AbstractPlayer.PlayerEventListener() {
                @Override public void onError() {
                    runOnUiThread(() -> {
                        prepared = false;
                        status.setVisibility(android.view.View.VISIBLE);
                        String detail = PlaybackEventLog.lastErrorDetail();
                        status.setText("MPV 播放出错，已停在本页，"
                                + "返回可手动换线路或内核"
                                + (detail == null || detail.isEmpty()
                                        ? "" : "\n" + detail));
                    });
                }
                @Override public void onCompletion() {
                    runOnUiThread(() -> finish());
                }
                @Override public void onInfo(int what, int extra) {
                    if (what == AbstractPlayer.MEDIA_INFO_RENDERING_START) {
                        runOnUiThread(() -> status.setVisibility(
                                android.view.View.GONE));
                    }
                }
                @Override public void onPrepared() {
                    runOnUiThread(() -> {
                        prepared = true;
                        if (startWatchdog != null) {
                            main.removeCallbacks(startWatchdog);
                            startWatchdog = null;
                        }
                        status.setVisibility(android.view.View.GONE);
                        if (startPosition > 0 && player != null) {
                            try { player.seekTo(startPosition); }
                            catch (Throwable ignored) {}
                            startPosition = 0;
                        }
                    });
                }
                @Override public void onVideoSizeChanged(int w, int h) {}
            });
            try {
                android.graphics.Rect frame = holder.getSurfaceFrame();
                if (frame != null && frame.width() > 0 && frame.height() > 0)
                    player.setSurfaceSize(frame.width(), frame.height());
            } catch (Throwable ignored) {}
            player.initPlayer();
            player.setDisplay(holder);
            player.setDataSource(url, PlayResolve.checkUa(headers));
            player.prepareAsync();
            startWatchdog = () -> {
                if (!prepared && player != null) {
                    status.setVisibility(android.view.View.VISIBLE);
                    status.setText("MPV 起播太久还没出画，地址可能太慢"
                            + "\n已停在本页，返回可手动换线路或内核");
                }
            };
            main.postDelayed(startWatchdog, 30_000);
        } catch (Throwable t) {
            status.setText("MPV 内核启动失败："
                    + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " " + t.getMessage())
                    + "\n返回可手动换内核");
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
        if (w > 0 && h > 0 && player != null)
            player.setSurfaceSize(w, h);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) { release(); }

    private void release() {
        if (startWatchdog != null) {
            main.removeCallbacks(startWatchdog);
            startWatchdog = null;
        }
        try {
            if (player != null) player.release();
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
