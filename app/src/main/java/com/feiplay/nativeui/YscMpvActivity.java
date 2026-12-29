package com.feiplay.nativeui;

import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONObject;

import com.orhanobut.hawk.Hawk;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import xyz.doikki.videoplayer.mpv.MpvPlayer;
import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.PlaybackEventLog;

/**
 * MPV 内核播放页：设置里手动切到 MPV 时详情/直播起播进这里。
 * 自动换源/自动切内核不走 MPV，避免原生内核自动轮换。
 * 方向键左右快退/快进 10 秒，确认暂停/播放，返回退出。
 */
public class YscMpvActivity extends TvActivity implements SurfaceHolder.Callback {
    private MpvPlayer player;
    private TextView status;
    private String url = "";
    private String title = "";
    private final Map<String, String> headers = new HashMap<>();
    private boolean prepared = false;
    private long startPosition = 0;
    private boolean wasPlayingBeforePause = false;
    private final android.os.Handler main =
            new android.os.Handler(android.os.Looper.getMainLooper());
    private Runnable startWatchdog;
    private int surfaceW = 0;
    private int surfaceH = 0;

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
        status = Ui.text(this, "MPV 内核" + (title.isEmpty() ? "" : " · " + title)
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
            player = new MpvPlayer(this);
            player.setPlayerEventListener(new AbstractPlayer.PlayerEventListener() {
                @Override public void onError() {
                    // 记出错时刻：返回详情时据此自动切回 EXO 重播
                    try { Hawk.put("ysc_native_kernel_error",
                            System.currentTimeMillis()); }
                    catch (Throwable ignored) {}
                    runOnUiThread(() -> {
                        prepared = false;
                        status.setVisibility(View.VISIBLE);
                        String detail = PlaybackEventLog.lastErrorDetail();
                        status.setText("MPV 播放出错，返回换线路或切回 EXO 内核"
                                + (detail == null || detail.isEmpty() ? "" : "\n" + detail));
                    });
                }
                @Override public void onCompletion() { runOnUiThread(() -> finish()); }
                @Override public void onInfo(int what, int extra) {
                    if (what == AbstractPlayer.MEDIA_INFO_RENDERING_START) {
                        runOnUiThread(() -> status.setVisibility(View.GONE));
                    }
                }
                @Override public void onPrepared() {
                    runOnUiThread(() -> {
                        prepared = true;
                        try { Hawk.put("ysc_native_kernel_error", 0L); }
                        catch (Throwable ignored) {}
                        if (startWatchdog != null) {
                            main.removeCallbacks(startWatchdog);
                            startWatchdog = null;
                        }
                        status.setVisibility(View.GONE);
                        // 播放中切内核进来：续到切换前进度
                        if (startPosition > 0) {
                            try { player.seekTo(startPosition); } catch (Throwable ignored) {}
                            startPosition = 0;
                        }
                        // LUT 调色挂 lut3d 滤镜；起播后补挂一次防 vf 链被重置
                        YscLut.apply(YscMpvActivity.this, player);
                        status.postDelayed(() -> {
                            if (player != null && prepared)
                                YscLut.apply(YscMpvActivity.this, player);
                        }, 800);
                    });
                }
                @Override public void onVideoSizeChanged(int width, int height) {}
            });
            player.initPlayer();
            player.setDisplay(holder);
            player.setDataSource(url, headers);
            player.prepareAsync();
            // 起播看门狗：地址半死不活（网速只剩 1KB/s）时 MPV 可能
            // 长时间不出画也不报错，30 秒没 prepared 就明说，不黑屏干等
            if (startWatchdog != null) main.removeCallbacks(startWatchdog);
            startWatchdog = () -> {
                if (!prepared && player != null) {
                    try { Hawk.put("ysc_native_kernel_error",
                            System.currentTimeMillis()); }
                    catch (Throwable ignored) {}
                    status.setVisibility(View.VISIBLE);
                    status.setText("MPV 起播太久还没出画，地址可能太慢"
                            + "\n返回换线路，或切回 EXO 内核");
                }
            };
            main.postDelayed(startWatchdog, 30_000);
        } catch (Throwable t) {
            status.setText("MPV 内核启动失败，返回切回 EXO 内核");
        }
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
        // surfaceCreated时尺寸常还没定，vo按小尺寸出画会冻在左上角小窗；
        // 尺寸变化后重绑Surface让vo按全屏尺寸重建重绘
        if (w <= 0 || h <= 0 || (w == surfaceW && h == surfaceH)) return;
        surfaceW = w;
        surfaceH = h;
        if (player != null) {
            try {
                player.setDisplay(null);
                player.setDisplay(holder);
            } catch (Throwable ignored) {}
        }
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder) { release(); }

    private void release() {
        if (startWatchdog != null) {
            main.removeCallbacks(startWatchdog);
            startWatchdog = null;
        }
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
            wasPlayingBeforePause = player != null && prepared
                    && player.isPlaying();
            if (player != null) player.pause();
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 退后台暂停后回前台续播（旧版只暂停不续，回来黑屏停住）
        try {
            if (wasPlayingBeforePause && player != null && prepared)
                player.start();
        } catch (Throwable ignored) {}
        wasPlayingBeforePause = false;
    }

    @Override
    protected void onDestroy() {
        release();
        super.onDestroy();
    }
}
