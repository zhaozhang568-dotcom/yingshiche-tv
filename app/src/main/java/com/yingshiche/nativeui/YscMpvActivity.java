package com.yingshiche.nativeui;

import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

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
 * 左右快退/快进 10 秒；确认/菜单/上下呼出控件（暂停、进度、
 * 切 EXO/IJK/MPV、返回），控件显示时返回收起、隐藏时返回退出。
 */
public class YscMpvActivity extends TvActivity implements SurfaceHolder.Callback {
    @Override protected boolean keepScreenOnPage() { return true; } // 播放页常亮，播放中不进屏保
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
    // 画面冻住看门狗：以 avsync 偏离、vf 帧率塌陷、丢帧激增等真实信号判定，
    // 自动降 vo/hwdec 阶梯。estimated-frame-number 声音在走它就涨，测不到冻帧，不用。
    // 阶梯持久化键 v2：含义改为「健康播放验证可播后才存」，旧键直接弃用不读，
    // 免得未验证的旧阶梯把后续播放钉死。
    private static final String STAGE_KEY = "ysc_mpv_stage_v2";
    private int mpvStage = 0;
    private Runnable freezeWatchdog;
    private long lastPos = -1;
    private long lastDropTotal = -1;
    private int freezeCount = 0;
    private int healthyCount = 0;
    private boolean stagePersisted = false;
    private boolean largeChecked = false;
    private long preparedAt = 0;
    private long seekGraceUntil = 0;
    private boolean lutSuppressed = false;
    private YscNativeControls controls;
    private String headersJson = "";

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
            Object v = Hawk.get(STAGE_KEY, null);
            if (v instanceof Number) mpvStage = Math.max(0, Math.min(3, ((Number) v).intValue()));
        } catch (Throwable ignored) {}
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
        status = Ui.text(this, "MPV 内核" + (title.isEmpty() ? "" : " · " + title)
                + "\n正在起播…", 16, Ui.TEXT);
        status.setGravity(Gravity.CENTER);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        root.addView(status, lp);
        controls = new YscNativeControls(this, new YscNativeControls.Host() {
            @Override public boolean isPlaying() {
                return player != null && player.isPlaying();
            }
            @Override public long positionMs() {
                return player == null ? 0 : player.getCurrentPosition();
            }
            @Override public long durationMs() {
                return player == null ? 0 : player.getDuration();
            }
            @Override public void togglePlay() {
                if (player == null) return;
                if (player.isPlaying()) player.pause(); else player.start();
            }
            @Override public void seekBy(long deltaMs) {
                if (player == null || !prepared) return;
                seekGraceUntil = System.currentTimeMillis() + 4000;
                freezeCount = 0;
                long target = Math.max(0, player.getCurrentPosition() + deltaMs);
                long dur = player.getDuration();
                if (dur > 0) target = Math.min(target, dur);
                player.seekTo(target);
            }
            @Override public String currentKernel() { return "mpv"; }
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
                        preparedAt = System.currentTimeMillis();
                        healthyCount = 0;
                        freezeCount = 0;
                        lastPos = -1;
                        lastDropTotal = -1;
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
                        // LUT 调色走 vo 均衡器轻量方式；降级过本会话不再挂 CPU 滤镜
                        if (!lutSuppressed) {
                            YscLut.apply(YscMpvActivity.this, player);
                            status.postDelayed(() -> {
                                if (player != null && prepared && !lutSuppressed)
                                    YscLut.apply(YscMpvActivity.this, player);
                            }, 800);
                        }
                        startFreezeWatchdog();
                    });
                }
                @Override public void onVideoSizeChanged(int width, int height) {
                    // 持久化的软解阶梯遇大画面先跳回直出硬解，不被旧阶梯钉死；
                    // 只查起播这一次，本会话内冻帧降到软解后不再弹回，避免来回跳
                    if (largeChecked || width <= 0 || height <= 0) return;
                    largeChecked = true;
                    if (mpvStage == 3 && (width >= 1920 || height >= 1080)
                            && player != null) {
                        mpvStage = 0;
                        lutSuppressed = false;
                        stagePersisted = false;
                        healthyCount = 0;
                        freezeCount = 0;
                        prepared = false;
                        PlaybackEventLog.log("MPV 大画面 " + width + "x" + height
                                + "，软解阶梯跳回直出硬解验证");
                        status.setVisibility(View.VISIBLE);
                        status.setText("正在换硬解播放…");
                        player.applyDegradeStage(0);
                    }
                }
            });
            player.setDegradeStage(mpvStage);
            try {
                android.graphics.Rect frame = holder.getSurfaceFrame();
                if (frame != null && frame.width() > 0 && frame.height() > 0) {
                    surfaceW = frame.width();
                    surfaceH = frame.height();
                    player.setSurfaceSize(surfaceW, surfaceH);
                }
            } catch (Throwable ignored) {}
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
        if (player == null) return;
        // 所有阶梯尺寸变化都要更新：直出/copy/软解写 android-surface-size
        // （直出不 detach，防把 vo 打冻）；embed 不写该项，靠重绑 Surface 更新
        player.setSurfaceSize(w, h);
        if (prepared && mpvStage != 0) {
            try {
                player.setDisplay(null);
                player.setDisplay(holder);
            } catch (Throwable ignored) {}
        }
    }
    @Override public void surfaceDestroyed(SurfaceHolder holder) { release(); }

    private void startFreezeWatchdog() {
        stopFreezeWatchdog();
        lastPos = -1;
        lastDropTotal = -1;
        freezeCount = 0;
        freezeWatchdog = new Runnable() {
            @Override public void run() {
                if (player == null || !prepared) return;
                try {
                    long now = System.currentTimeMillis();
                    Boolean pausedCache = player.mpvGetPropertyBoolean("paused-for-cache");
                    // 暂停/缓冲/seek 中不误判：重置计数与丢帧基线，下一周期再看
                    if (!player.isPlaying() || Boolean.TRUE.equals(pausedCache)
                            || player.isBufferingState() || player.isSeekPending()
                            || now < seekGraceUntil || now - preparedAt < 5000) {
                        lastPos = -1;
                        lastDropTotal = -1;
                        freezeCount = 0;
                    } else {
                        long pos = player.getCurrentPosition();
                        long posDelta = lastPos < 0 ? -1 : pos - lastPos;
                        // 真实冻帧信号（任一命中即记一票，持续两个采样周期才降级）
                        Double avsync = player.mpvGetPropertyDouble("avsync");
                        Double vfFps = player.mpvGetPropertyDouble("estimated-vf-fps");
                        Double containerFps =
                                player.mpvGetPropertyDouble("container-fps");
                        Long voDrop = player.mpvGetPropertyLong("frame-drop-count");
                        Long decDrop =
                                player.mpvGetPropertyLong("decoder-frame-drop-count");
                        long dropTotal = (voDrop == null ? 0 : voDrop)
                                + (decDrop == null ? 0 : decDrop);
                        long dropDelta = (voDrop == null && decDrop == null)
                                || lastDropTotal < 0 ? -1 : dropTotal - lastDropTotal;
                        boolean avsyncBad = avsync != null && Math.abs(avsync) >= 1.0;
                        // 低帧率内容本身 vf 帧率就低，不拿它判冻帧
                        boolean vfBad = vfFps != null && vfFps < 2.0
                                && (containerFps == null || containerFps > 5.0);
                        boolean dropBad = dropDelta >= 20;
                        boolean signal = avsyncBad || vfBad || dropBad;
                        if (posDelta >= 500 && signal) {
                            freezeCount++;
                            healthyCount = 0;
                            PlaybackEventLog.log("MPV 冻帧信号 阶梯=" + mpvStage
                                    + " avsync=" + avsync + " vfFps=" + vfFps
                                    + " 丢帧增量=" + dropDelta
                                    + " 连续=" + freezeCount + " pos=" + pos);
                        } else if (posDelta >= 500) {
                            freezeCount = 0;
                            healthyCount++;
                            // 健康播放验证可播后才持久化阶梯，未验证不存
                            if (!stagePersisted && healthyCount >= 2) {
                                stagePersisted = true;
                                try { Hawk.put(STAGE_KEY, mpvStage); }
                                catch (Throwable ignored) {}
                                PlaybackEventLog.log("MPV 阶梯验证可播，已保存 阶梯="
                                        + mpvStage);
                            }
                        } else {
                            // 进度没在走（缓冲/刚起播等），不判冻帧也不算健康
                            freezeCount = 0;
                        }
                        lastPos = pos;
                        lastDropTotal = (voDrop == null && decDrop == null)
                                ? -1 : dropTotal;
                        if (freezeCount >= 2) {
                            freezeCount = 0;
                            lastPos = -1;
                            lastDropTotal = -1;
                            healthyCount = 0;
                            if (mpvStage < 3) {
                                mpvStage++;
                                lutSuppressed = true;
                                stagePersisted = false;
                                prepared = false;
                                status.setVisibility(View.VISIBLE);
                                status.setText("画面卡住，正在换解码方式…");
                                PlaybackEventLog.log("MPV 冻帧降级到阶梯 " + mpvStage
                                        + "（验证可播后才保存）");
                                player.applyDegradeStage(mpvStage);
                                return; // 重载后 onPrepared 重新起看门狗
                            }
                            // 阶梯用完不停表：继续采样记录，提示返回切内核
                            PlaybackEventLog.log("MPV 阶梯已用完仍冻帧，继续监测");
                            status.setVisibility(View.VISIBLE);
                            status.setText("MPV 画面还是卡住，返回切回 EXO 内核");
                        }
                    }
                } catch (Throwable ignored) {}
                main.postDelayed(this, 2500);
            }
        };
        main.postDelayed(freezeWatchdog, 2500);
    }

    private void stopFreezeWatchdog() {
        if (freezeWatchdog != null) {
            main.removeCallbacks(freezeWatchdog);
            freezeWatchdog = null;
        }
    }

    private void release() {
        stopFreezeWatchdog();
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

    /** 控件里切内核：偏好与详情/直播/设置同一键。切 IJK 带当前
     *  地址和进度直接进 IJK 页；切 EXO 写回切标记（时刻/进度/地址/
     *  请求头）后返回，详情/直播回前台据此用 EXO 续播，不再要
     *  用户返回详情手动再选一次。 */
    private void switchToKernel(String kernel) {
        try {
            long pos = player == null ? 0 : player.getCurrentPosition();
            Hawk.put("ysc_player_kernel", kernel);
            Toast.makeText(this, "播放器："
                    + ("ijk".equals(kernel) ? "IJK" : "EXO"),
                    Toast.LENGTH_SHORT).show();
            if ("ijk".equals(kernel)) {
                startActivity(new android.content.Intent(this,
                        YscIjkActivity.class)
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
        if (controls != null) controls.dispose();
        release();
        super.onDestroy();
    }
}
