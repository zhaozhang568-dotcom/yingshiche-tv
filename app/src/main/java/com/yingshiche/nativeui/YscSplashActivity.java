package com.yingshiche.nativeui;

import android.content.Intent;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.VideoView;

import com.orhanobut.hawk.Hawk;

/**
 * 启动页：平时先播启动视频（任意键跳过）；节日窗口内改播节日动态图
 * （14 个节日专属满屏元素 + 机器人配饰，遥控任意键跳过），过后自动回启动视频。
 * 首次部署未完成时其后切小白图 +「系统首次启动，正在部署请稍候……」，
 * 部署标记落盘后进主页。老用户已有部署标记直接进主页，不误判首次、不闪退。
 */
public class YscSplashActivity extends TvActivity {
    private static final String KEY_DEPLOYED = "ysc_tv_first_deployed";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean entered = false;
    private boolean videoDone = false;
    private FrameLayout root;
    private VideoView video;
    private boolean festivalShowing = false;
    private boolean previewMode = false;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);
        // 启动视频期间低优先级预热：迁移接口行、预解析首页快照、
        // 预加载当前接口配置与主 JAR，主页进来直接消费。
        // 视频解码优先，预热线程最低优先级，不抢画面。
        Thread preheat = new Thread(() -> {
            try { YscLogin.migrateApiUrl(); } catch (Throwable ignored) {}
            try { MainActivity.preheatHomeCache(); } catch (Throwable ignored) {}
            try {
                com.github.tvbox.osc.api.ApiConfig.get().preheatCurrentConfig();
            } catch (Throwable ignored) {}
        }, "ysc-startup-preheat");
        preheat.setPriority(Thread.MIN_PRIORITY);
        preheat.start();
        boolean first = !Hawk.get(KEY_DEPLOYED, false);
        // 节日启动页：设置预览指定节日，或开关开且今天在节日窗口内。
        // 平时不进这里，原启动视频原样保留。
        String previewKind = getIntent() != null
                ? getIntent().getStringExtra("festival_preview") : null;
        YscFestivalSplash.Theme festival = null;
        if (previewKind != null) {
            try {
                festival = YscFestivalSplash.theme(
                        YscFestivalSplash.Kind.valueOf(previewKind));
                previewMode = true;
            } catch (Throwable ignored) {}
        } else if (YscFestivalSplash.enabled()) {
            try { festival = YscFestivalSplash.today(); } catch (Throwable ignored) {}
        }
        if (festival != null) {
            festivalShowing = true;
            long duration = previewMode ? 60_000
                    : (YscFestivalSplash.claimFullToday() ? 3_200 : 1_800);
            root.addView(new YscFestivalSplash.SplashView(this, festival, duration, previewMode),
                    new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT));
            if (!previewMode) handler.postDelayed(() -> onVideoDone(first), duration);
            return;
        }
        try {
            video = new VideoView(this);
            int resId = getResources().getIdentifier("splash_video", "raw", getPackageName());
            if (resId == 0) throw new IllegalStateException("no splash video");
            video.setVideoURI(Uri.parse("android.resource://" + getPackageName() + "/" + resId));
            video.setOnCompletionListener(mp -> onVideoDone(first));
            video.setOnErrorListener((mp, what, extra) -> {
                onVideoDone(first);
                return true;
            });
            root.addView(video, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            TextView skip = Ui.text(this, "按任意键跳过", 14, Ui.MUTED);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.BOTTOM | Gravity.END;
            lp.rightMargin = Ui.dp(this, 32);
            lp.bottomMargin = Ui.dp(this, 24);
            root.addView(skip, lp);
            video.start();
            handler.postDelayed(() -> onVideoDone(first), 12_000);
        } catch (Throwable t) {
            onVideoDone(first);
        }
    }

    private void onVideoDone(boolean first) {
        if (previewMode) { finish(); return; }
        if (videoDone || entered || isFinishing()) return;
        videoDone = true;
        festivalShowing = false;
        handler.removeCallbacksAndMessages(null);
        try {
            if (video != null) video.stopPlayback();
        } catch (Throwable ignored) {}
        if (!first) {
            enterHome();
            return;
        }
        // 首次部署页：小白图 + 部署提示，标记落盘后自动进主页
        root.removeAllViews();
        root.setBackgroundColor(Color.WHITE);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        col.addView(Ui.wordmark(this, 2.4f));
        ImageView logo = new ImageView(this);
        int iconId = getResources().getIdentifier("ic_launcher", "mipmap", getPackageName());
        if (iconId != 0) logo.setImageResource(iconId);
        col.addView(logo, new LinearLayout.LayoutParams(Ui.dp(this, 120), Ui.dp(this, 120)));
        TextView tip = Ui.text(this, "系统首次启动，正在部署请稍候……", 18, Color.DKGRAY);
        tip.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tipLp.topMargin = Ui.dp(this, 20);
        col.addView(tip, tipLp);
        FrameLayout.LayoutParams colLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        colLp.gravity = Gravity.CENTER;
        root.addView(col, colLp);
        new Thread(() -> {
            try {
                // 给 core 首次初始化/本地服务留部署时间，标记落盘防老用户误判
                Thread.sleep(1500);
                Hawk.put(KEY_DEPLOYED, true);
            } catch (Throwable ignored) {
            }
            handler.post(this::enterHome);
        }, "ysc-first-deploy").start();
        handler.postDelayed(this::enterHome, 15_000);
    }

    private void enterHome() {
        if (entered || isFinishing()) return;
        entered = true;
        handler.removeCallbacksAndMessages(null);
        startActivity(new Intent(this, MainActivity.class));
        finish();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && festivalShowing) {
            // 节日动态图：遥控任意键跳过（预览则返回设置）
            boolean first = !Hawk.get(KEY_DEPLOYED, false);
            onVideoDone(first);
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN && !videoDone) {
            boolean first = !Hawk.get(KEY_DEPLOYED, false);
            onVideoDone(first);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}

