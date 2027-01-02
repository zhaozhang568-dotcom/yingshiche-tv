package com.yingshiche.nativeui;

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
import android.widget.Toast;

import com.orhanobut.hawk.Hawk;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import tv.danmaku.ijk.media.player.IjkMediaPlayer;

/**
 * IJK 内核播放页：设置里切到 IJK 时详情/直播起播进这里。
 * 左右快退/快进 10 秒；确认/菜单/上下呼出控件（暂停、进度、
 * 切 EXO/IJK/MPV、返回），控件显示时返回收起、隐藏时返回退出。
 */
public class YscIjkActivity extends TvActivity implements SurfaceHolder.Callback {
    @Override protected boolean keepScreenOnPage() { return true; } // 播放页常亮，播放中不进屏保
    private IjkMediaPlayer player;
    private TextView status;
    private String url = "";
    private final Map<String, String> headers = new HashMap<>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean prepared = false;
    private long startPosition = 0;
    private String title = "";
    private String headersJson = "";
    private YscNativeControls controls;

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
            if (raw != null) headersJson = raw;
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
        controls = new YscNativeControls(this, new YscNativeControls.Host() {
            @Override public boolean isPlaying() {
                return player != null && prepared && player.isPlaying();
            }
            @Override public long positionMs() {
                return player == null ? 0 : player.getCurrentPosition();
            }
            @Override public long durationMs() {
                return player == null ? 0 : player.getDuration();
            }
            @Override public void togglePlay() {
                if (player == null || !prepared) return;
                if (player.isPlaying()) player.pause(); else player.start();
            }
            @Override public void seekBy(long deltaMs) {
                if (player == null || !prepared) return;
                long target = Math.max(0, player.getCurrentPosition() + deltaMs);
                long dur = player.getDuration();
                if (dur > 0) target = Math.min(target, dur);
                player.seekTo(target);
            }
            @Override public String currentKernel() { return "ijk"; }
            @Override public void switchKernel(String kernel) {
                switchToKernel(kernel);
            }
            @Override public void exit() { finish(); }
        }, title);
        controls.attachTo(root);
        setContentView(root);
        // 进全屏先亮控件（与详情全屏一致），起播后自动隐藏；
        // 之后点按画面/确认键再呼出，不用返回缩小再全屏。
        controls.show();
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

    /** 控件里切内核：偏好与详情/直播/设置同一键。切 MPV 带当前
     *  地址和进度直接进 MPV 页；切 EXO 写回切标记（时刻/进度/地址/
     *  请求头）后返回，详情/直播回前台据此用 EXO 续播，不再要
     *  用户返回详情手动再选一次。 */
    private void switchToKernel(String kernel) {
        try {
            long pos = player == null ? 0 : player.getCurrentPosition();
            Hawk.put("ysc_player_kernel", kernel);
            Toast.makeText(this, "播放器："
                    + ("mpv".equals(kernel) ? "MPV" : "EXO"),
                    Toast.LENGTH_SHORT).show();
            if ("mpv".equals(kernel)) {
                startActivity(new android.content.Intent(this,
                        YscMpvActivity.class)
                        .putExtra("url", url)
                        .putExtra("title", title)
                        .putExtra("position", Math.max(0, pos))
                        .putExtra("headers", headersJson));
            } else {
                Hawk.put("ysc_native_switch_exo_at",
                        System.currentTimeMillis());
                Hawk.put("ysc_native_switch_exo_pos", Math.max(0, pos));
                Hawk.put("ysc_native_switch_exo_url", url);
                Hawk.put("ysc_native_switch_exo_headers", headersJson);
            }
            finish();
        } catch (Throwable ignored) {}
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // 起播未完成/出错时也能呼出控件切回 EXO，不被 prepared 挡住
        if (controls != null && controls.handleKey(event)) return true;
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
        if (controls != null) controls.dispose();
        release();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
