package com.yingshiche.nativeui;

import android.app.Activity;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * MPV/IJK 独立播放页共用控件层。
 * 根因：独立页此前只有左右快进退/确认暂停/返回，没有任何控件视图，
 * 切内核必须返回详情再选。现与详情全屏同口径：确认/菜单/上下呼出，
 * 触屏点按画面呼出/收起（详情 EXO 全屏就是点按切换，独立页此前
 * 只有遥控按键、没挂任何触摸监听，触屏全屏点画面毫无反应，只能
 * 返回缩小再全屏），左右仍快进退；控件显示时左右移焦点、返回/菜单
 * 收起、6 秒自动隐藏（暂停时不隐藏）。进页先亮控件，起播后自动
 * 隐藏。媒体播放/暂停键任何时候直达暂停/播放。
 */
class YscNativeControls {
    interface Host {
        boolean isPlaying();
        long positionMs();
        long durationMs();
        void togglePlay();
        void seekBy(long deltaMs);
        String currentKernel(); // exo / ijk / mpv
        void switchKernel(String kernel);
        void exit();
    }

    private final Activity activity;
    private final Host host;
    private final String title;
    private final LinearLayout bar;
    private final TextView timeTv;
    private final ProgressBar progress;
    private final Button playBtn;
    private final List<Button> buttons = new ArrayList<>();
    private final Button[] kernelBtns = new Button[3];
    private static final String[] KERNELS = {"exo", "ijk", "mpv"};
    private static final String[] KERNEL_NAMES = {"EXO", "IJK", "MPV"};
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean visible = false;
    private boolean hideScheduled = false;

    private final Runnable hideRunnable = this::hide;
    private final Runnable tickRunnable = new Runnable() {
        @Override public void run() {
            if (!visible) return;
            refresh();
            // 进页亮控件时还在起播、没排自动隐藏：真播起来后补排，
            // 不然控件一直挂在画面上。已排的不重复顺延。
            if (!hideScheduled) {
                try {
                    if (host.isPlaying()) poke();
                } catch (Throwable ignored) {}
            }
            main.postDelayed(this, 500);
        }
    };

    YscNativeControls(Activity activity, Host host, String title) {
        this.activity = activity;
        this.host = host;
        this.title = title == null ? "" : title;
        bar = new LinearLayout(activity);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(Color.argb(200, 0, 0, 0));
        int pad = Ui.dp(activity, 28);
        bar.setPadding(pad, Ui.dp(activity, 16), pad, Ui.dp(activity, 20));
        bar.setVisibility(View.GONE);

        String kernelName = KERNEL_NAMES[kernelIndex()];
        TextView titleTv = Ui.text(activity,
                kernelName + " 内核" + (this.title.isEmpty() ? "" : " · " + this.title),
                17, Ui.TEXT);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(titleTv);

        timeTv = Ui.text(activity, "--:-- / --:--", 14, Ui.TEXT);
        LinearLayout.LayoutParams timeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        timeLp.topMargin = Ui.dp(activity, 6);
        bar.addView(timeTv, timeLp);

        progress = new ProgressBar(activity, null,
                android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progress.setFocusable(false);
        LinearLayout.LayoutParams progLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(activity, 6));
        progLp.topMargin = Ui.dp(activity, 6);
        bar.addView(progress, progLp);

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = Ui.dp(activity, 14);
        bar.addView(row, rowLp);

        playBtn = addButton(row, "暂停", v -> {
            host.togglePlay();
            refresh();
            poke();
        });
        addButton(row, "快退 10 秒", v -> {
            host.seekBy(-10_000);
            refresh();
            poke();
        });
        addButton(row, "快进 10 秒", v -> {
            host.seekBy(10_000);
            refresh();
            poke();
        });
        for (int i = 0; i < KERNELS.length; i++) {
            final String kernel = KERNELS[i];
            kernelBtns[i] = addButton(row, KERNEL_NAMES[i], v -> {
                if (kernel.equals(host.currentKernel())) {
                    hide();
                } else {
                    host.switchKernel(kernel);
                }
            });
        }
        addButton(row, "返回", v -> host.exit());

        TextView hint = Ui.text(activity,
                "点按画面/确认呼出控件 · 左右快进退 10 秒 · 控件显示时左右选按钮，返回收起",
                12, Color.argb(200, 255, 255, 255));
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = Ui.dp(activity, 10);
        bar.addView(hint, hintLp);
    }

    private Button addButton(LinearLayout row, String label,
            View.OnClickListener click) {
        Button b = Ui.capsule(activity, label);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        if (!buttons.isEmpty()) lp.leftMargin = Ui.dp(activity, 10);
        row.addView(b, lp);
        buttons.add(b);
        return b;
    }

    void attachTo(FrameLayout root) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        root.addView(bar, lp);
        // 触屏点按画面切换控件，与详情 EXO 全屏 playerFrame 点按同口径。
        // SurfaceView/状态文字都不消费触摸，点按落到根布局；控件栏
        // 自己消费，点栏内空白不误收起，按钮照常点。根布局不抢遥控焦点。
        bar.setClickable(true);
        root.setOnClickListener(v -> toggle());
        root.setFocusable(false);
    }

    void toggle() {
        if (visible) hide(); else show();
    }

    private int kernelIndex() {
        for (int i = 0; i < KERNELS.length; i++)
            if (KERNELS[i].equals(host.currentKernel())) return i;
        return 0;
    }

    boolean isVisible() {
        return visible;
    }

    void show() {
        visible = true;
        bar.setVisibility(View.VISIBLE);
        bar.bringToFront();
        refresh();
        playBtn.requestFocus();
        main.removeCallbacks(tickRunnable);
        main.postDelayed(tickRunnable, 500);
        poke();
    }

    void hide() {
        visible = false;
        hideScheduled = false;
        main.removeCallbacks(hideRunnable);
        main.removeCallbacks(tickRunnable);
        View f = activity.getCurrentFocus();
        if (f != null) f.clearFocus();
        bar.setVisibility(View.GONE);
    }

    void dispose() {
        hideScheduled = false;
        main.removeCallbacks(hideRunnable);
        main.removeCallbacks(tickRunnable);
    }

    /** 有操作就顺延自动隐藏；暂停时常驻，免得找不到播放钮。 */
    private void poke() {
        main.removeCallbacks(hideRunnable);
        hideScheduled = false;
        boolean playing;
        try {
            playing = host.isPlaying();
        } catch (Throwable t) {
            playing = false;
        }
        if (visible && playing) {
            main.postDelayed(hideRunnable, 6000);
            hideScheduled = true;
        }
    }

    private void refresh() {
        try {
            playBtn.setText(host.isPlaying() ? "暂停" : "播放");
            long pos = Math.max(0, host.positionMs());
            long dur = Math.max(0, host.durationMs());
            timeTv.setText(formatTime(pos) + " / "
                    + (dur > 0 ? formatTime(dur) : "--:--"));
            progress.setProgress(dur > 0
                    ? (int) Math.min(1000, pos * 1000 / dur) : 0);
            int cur = kernelIndex();
            for (int i = 0; i < kernelBtns.length; i++) {
                kernelBtns[i].setText(Ui.capsuleLabel(
                        Ui.selectedLabel(KERNEL_NAMES[i], i == cur)));
            }
        } catch (Throwable ignored) {}
    }

    private static String formatTime(long ms) {
        long s = ms / 1000;
        if (s >= 3600) {
            return String.format(Locale.ROOT, "%d:%02d:%02d",
                    s / 3600, (s % 3600) / 60, s % 60);
        }
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    /**
     * 按键分发：返回 true=已消费。确认键在控件隐藏时呼出（与详情
     * 全屏一致），不再直接暂停；暂停走控件首钮（呼出后焦点就在
     * 暂停钮，再按确认即暂停）或媒体播放/暂停键。
     */
    boolean handleKey(KeyEvent event) {
        int code = event.getKeyCode();
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            // 呼出/收起那次按下的抬起不许落到按钮上误触发点击
            return code == KeyEvent.KEYCODE_MENU
                    || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        }
        try {
            if (!visible) {
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER:
                    case KeyEvent.KEYCODE_MENU:
                    case KeyEvent.KEYCODE_DPAD_UP:
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        show();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        host.seekBy(-10_000);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        host.seekBy(10_000);
                        return true;
                    case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                        host.togglePlay();
                        return true;
                    default:
                        return false;
                }
            }
            switch (code) {
                case KeyEvent.KEYCODE_BACK:
                case KeyEvent.KEYCODE_MENU:
                    hide();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    moveFocus(-1);
                    poke();
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    moveFocus(1);
                    poke();
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    poke();
                    return true;
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                    host.togglePlay();
                    refresh();
                    poke();
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                    // 长按重复不许穿到按钮；首按放行给焦点按钮点击
                    if (event.getRepeatCount() > 0) return true;
                    poke();
                    return false;
                default:
                    return false;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void moveFocus(int delta) {
        int idx = -1;
        for (int i = 0; i < buttons.size(); i++) {
            if (buttons.get(i).hasFocus()) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            playBtn.requestFocus();
            return;
        }
        int next = Math.max(0, Math.min(buttons.size() - 1, idx + delta));
        buttons.get(next).requestFocus();
    }
}
