package com.yingshiche.nativeui;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.util.DisplayMetrics;

import me.jessyan.autosize.AutoSizeCompat;

/**
 * 所有页面共用基类。尺寸适配照搬 OK影视/FongMi TV 已验证的方法：
 * 设计稿 1280×720dp（清单 meta-data，与现版 A 同画布），AutoSize 读物理屏宽
 * 把密度换算成「屏宽像素 ÷ 1280」，界面在任何电视上占比一致；每次取 Resources 都重刷一遍，
 * 系统或别的库改了密度也盖不掉。字号 sp 跟随同一密度。
 * 前两包错在：没给 AutoSize 设计稿尺寸，它按默认手机稿 360dp 宽换算，
 * 密度被放大 1280/360≈3.56 倍，界面就巨大化；第二包自己改的密度又被它盖掉，
 * 还叠了 4/3，所以越修越大。
 */
public abstract class TvActivity extends Activity {
    private int appliedW = -1, appliedH = -1;
    private int builtTheme = -1; // 本页控件按哪套主题建的
    private int builtFocus = 0; // 本页建时焦点色（白/粉）
    private float appliedDensity = -1f, appliedScaledDensity = -1f;

    /** 用户按键序号：各页 dispatchKeyEvent 在 ACTION_DOWN 时递增。
     *  延迟落焦（post/postDelayed）排队前记下序号，执行时序号变了
     *  说明用户已自己按键移焦，旧落焦必须放弃，不许延迟抢焦（30）。 */
    protected long keySeq = 0;

    /** 播放类页面常亮：子类覆写 true。播放中（暂停/缓冲/切集都算）
     *  窗口挂 FLAG_KEEP_SCREEN_ON，系统闲置计时不触发屏保；
     *  主页等非播放页不挂，闲置照常进系统屏保。 */
    protected boolean keepScreenOnPage() { return false; }

    // ---- 节日主题背景（与节日启动页同节日/同窗口/同开关）----
    // 基类统一在页面内容下垫背景图 + 主题色压暗层，内容可读优先；
    // 全屏主题底色容器透掉让背景露出来，卡片/面板/播放黑底不动。
    // 启动页不垫：平时启动视频、节日启动图原样保留。
    private android.widget.FrameLayout festivalWrap;
    private android.widget.ImageView festivalIv;
    private android.view.View festivalContent;
    private String festivalApplied;

    @Override
    public void setContentView(android.view.View view) {
        festivalContent = view;
        if (view == null || this instanceof YscSplashActivity
                || !applyFestivalBackground(view)) {
            festivalWrap = null; festivalIv = null; festivalApplied = null;
            super.setContentView(view);
        }
    }

    @Override
    public void setContentView(android.view.View view,
            android.view.ViewGroup.LayoutParams params) {
        festivalContent = view;
        if (view == null || this instanceof YscSplashActivity
                || !applyFestivalBackground(view)) {
            festivalWrap = null; festivalIv = null; festivalApplied = null;
            super.setContentView(view, params);
        }
    }

    @Override
    public void setContentView(int layoutResID) {
        setContentView(getLayoutInflater().inflate(layoutResID, null));
    }

    /** 开关/日期变了就地刷新背景：设置里关掉当场恢复原背景，
     *  返回其它页时 onResume 也会调这里对齐。 */
    protected void refreshFestivalBackground() {
        if (festivalContent == null || this instanceof YscSplashActivity) return;
        String asset = null;
        try { asset = YscFestivalSplash.backgroundAsset(); }
        catch (Throwable ignored) {}
        if (asset == null) {
            if (festivalWrap != null) {
                festivalWrap.removeView(festivalContent);
                festivalWrap = null; festivalIv = null; festivalApplied = null;
                super.setContentView(festivalContent);
                try {
                    if (getWindow() != null) {
                        getWindow().setBackgroundDrawable(
                                new android.graphics.drawable.ColorDrawable(Ui.BG));
                        getWindow().getDecorView().setBackgroundColor(Ui.BG);
                    }
                } catch (Throwable ignored) {}
            }
            return;
        }
        if (festivalWrap == null) {
            setContentView(festivalContent);
        } else if (!asset.equals(festivalApplied)) {
            android.graphics.Bitmap bmp =
                    YscFestivalSplash.backgroundBitmap(this, asset);
            if (bmp != null && festivalIv != null) {
                festivalIv.setImageBitmap(bmp);
                festivalApplied = asset;
            }
            stripThemeBackgrounds(festivalContent, 0);
        } else {
            stripThemeBackgrounds(festivalContent, 0);
        }
    }

    private boolean applyFestivalBackground(android.view.View view) {
        try {
            String asset = YscFestivalSplash.backgroundAsset();
            if (asset == null) return false;
            android.graphics.Bitmap bmp =
                    YscFestivalSplash.backgroundBitmap(this, asset);
            if (bmp == null) return false;
            stripThemeBackgrounds(view, 0);
            android.widget.FrameLayout wrap = new android.widget.FrameLayout(this);
            wrap.setBackgroundColor(Ui.BG);
            android.widget.ImageView iv = new android.widget.ImageView(this);
            iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
            iv.setImageBitmap(bmp);
            iv.setFocusable(false);
            iv.setClickable(false);
            wrap.addView(iv, new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT));
            // 压暗层：图本身已压暗，再叠一层主题色半透，文字/卡片可读优先
            android.view.View scrim = new android.view.View(this);
            scrim.setBackgroundColor(android.graphics.Color.argb(128,
                    android.graphics.Color.red(Ui.BG),
                    android.graphics.Color.green(Ui.BG),
                    android.graphics.Color.blue(Ui.BG)));
            scrim.setFocusable(false);
            scrim.setClickable(false);
            wrap.addView(scrim, new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT));
            if (view.getParent() instanceof android.view.ViewGroup)
                ((android.view.ViewGroup) view.getParent()).removeView(view);
            android.view.ViewGroup.LayoutParams lp = view.getLayoutParams();
            if (lp == null || lp.width == android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
                lp = new android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT);
            wrap.addView(view, lp);
            festivalWrap = wrap; festivalIv = iv; festivalApplied = asset;
            if (getWindow() != null)
                getWindow().setBackgroundDrawable(
                        new android.graphics.drawable.ColorDrawable(Ui.BG));
            super.setContentView(wrap);
            return true;
        } catch (Throwable ignored) {
            festivalWrap = null; festivalIv = null; festivalApplied = null;
            return false;
        }
    }

    /** 透掉全屏主题底色容器（根布局/嵌套根/全屏覆盖层），
     *  只认四套主题底色与短剧页底色；卡片面板色、播放黑底不碰。
     *  限深 4 层且不进 RecyclerView，免得遍历整棵卡片树。 */
    private void stripThemeBackgrounds(android.view.View v, int depth) {
        if (v == null || depth > 4) return;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            android.view.ViewGroup.LayoutParams lp = v.getLayoutParams();
            boolean full = depth == 0 || (lp != null
                    && lp.width == android.view.ViewGroup.LayoutParams.MATCH_PARENT
                    && lp.height == android.view.ViewGroup.LayoutParams.MATCH_PARENT);
            if (full && v.getBackground()
                    instanceof android.graphics.drawable.ColorDrawable) {
                int c = ((android.graphics.drawable.ColorDrawable)
                        v.getBackground()).getColor();
                int rgb = c & 0x00FFFFFF;
                if (android.graphics.Color.alpha(c) == 255
                        && (rgb == (Ui.BG & 0x00FFFFFF)
                        || rgb == 0x060B14 || rgb == 0x071426 || rgb == 0x0B0B0D
                        || rgb == 0x071A12 || rgb == 0x1D0A16 || rgb == 0x0E0E11))
                    v.setBackgroundColor(android.graphics.Color.TRANSPARENT);
            }
            if (v instanceof androidx.recyclerview.widget.RecyclerView) return;
            for (int i = 0; i < g.getChildCount(); i++)
                stripThemeBackgrounds(g.getChildAt(i), depth + 1);
        }
    }

    private void applyKeepScreenOn() {
        if (keepScreenOnPage() && getWindow() != null)
            getWindow().addFlags(
                    android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    protected void noteUserKey(android.view.KeyEvent event) {
        if (event != null
                && event.getAction() == android.view.KeyEvent.ACTION_DOWN)
            keySeq++;
    }

    /** 焦点还站得住：已聚焦、可见、可聚焦、还在窗口树上。 */
    protected static boolean focusStillValid(android.view.View v) {
        return v != null && v.isShown() && v.isFocusable()
                && v.getWindowToken() != null;
    }

    @Override
    public Resources getResources() {
        Resources resources = super.getResources();
        // 流畅度：getResources() 在绑卡/绘制热路径被调几千次（Ui.dp 每次都走这里），
        // 旧写法每次都跑一遍 AutoSizeCompat（十几次单例取用+SparseArray 查找+写
        // DisplayMetrics/Configuration）。密度没被系统或别的库改掉就跳过，
        // 漂移了才重刷，适配结果不变。
        DisplayMetrics dm = resources.getDisplayMetrics();
        if (dm.density != appliedDensity || dm.scaledDensity != appliedScaledDensity) {
            try {
                AutoSizeCompat.autoConvertDensityOfGlobal(resources);
            } catch (Throwable ignored) {}
            appliedDensity = dm.density;
            appliedScaledDensity = dm.scaledDensity;
        }
        return resources;
    }

    static final int REQ_STORAGE_PERMISSION = 4201;

    /** 文件访问是否已够用：Android 11+ 看「所有文件访问」，旧版看读写权限。 */
    boolean hasStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 申请文件访问：Android 11+ 跳系统「所有文件访问」页（清单已声明
     *  MANAGE_EXTERNAL_STORAGE），旧版走运行时权限弹窗。本地脚本目录/
     *  本地直播文件/备份导出都靠它，之前全应用没人申请过。 */
    void requestStorageAccess() {
        if (hasStorageAccess()) return;
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(intent);
                return;
            } catch (Throwable ignored) {}
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                return;
            } catch (Throwable ignored) {}
        }
        requestPermissions(new String[]{
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE},
                REQ_STORAGE_PERMISSION);
    }

    @Override
    protected void onCreate(android.os.Bundle saved) {
        super.onCreate(saved);
        applyKeepScreenOn();
        // 主题应用绝不许拖崩启动：任何异常都退默认色继续进页
        try { Ui.applyTheme(); } catch (Throwable ignored) {}
        try { builtTheme = Ui.themeIndex(); } catch (Throwable ignored) { builtTheme = 0; }
        try { builtFocus = Ui.focusColor(); } catch (Throwable ignored) { builtFocus = 0; }
        DisplayMetrics real = Ui.realMetrics(this);
        appliedW = real.widthPixels;
        appliedH = real.heightPixels;
    }

    /** 返回前台时主题变了就地换色（设置选完主题回首页/直播当场变，
     *  不重建、不丢焦点滚动播放）；新开页面建时已是新主题色。 */
    @Override
    protected void onResume() {
        super.onResume();
        applyKeepScreenOn(); // 回前台/重建后补挂，防屏保回来丢常亮
        // 换主题整树换色/重绑可能把焦点行回收掉（22）：换色前记下
        // 当前焦点，换完焦点真丢了才落回原位；焦点还在绝不抢。
        final android.view.View focusBefore = getCurrentFocus();
        final long keyAtResume = keySeq;
        // 换色整段隔离：首页出来后退的嫌疑段之一，异常只放弃换色不崩页
        try {
        try { Ui.applyTheme(); } catch (Throwable ignored) {}
        if (Ui.focusColor() != builtFocus) {
            builtFocus = Ui.focusColor();
            try {
                if (getWindow() != null)
                    Ui.invalidateTree(getWindow().getDecorView());
            } catch (Throwable ignored) {}
        }
        int cur = Ui.themeIndex();
        if (builtTheme >= 0 && cur != builtTheme) {
            int old = builtTheme;
            try { Ui.applyTheme(); } catch (Throwable ignored) {}
            builtTheme = cur;
            try {
                android.view.Window w = getWindow();
                if (w != null) {
                    Ui.recolorTree(w.getDecorView(), old, cur);
                    // 窗口底色无条件跟新主题（旧版 decor 无背景时不设，
                    // 露边一圈旧色/系统底，看着像背景没变）
                    w.setBackgroundDrawable(new android.graphics.drawable
                            .ColorDrawable(Ui.BG));
                    w.getDecorView().setBackgroundColor(Ui.BG);
                }
            } catch (Throwable ignored) {}
        }
        } catch (Throwable ignored) {}
        // 节日背景对齐开关/日期（设置里关掉返回即恢复原背景）；
        // 放在焦点快照之后，拆装背景丢焦时下方 post 能落回原位
        try { refreshFestivalBackground(); } catch (Throwable ignored) {}
        if (focusBefore != null) {
            android.view.View decor = getWindow() == null ? null
                    : getWindow().getDecorView();
            if (decor != null) decor.post(() -> {
                if (keySeq != keyAtResume || isFinishing() || isDestroyed())
                    return;
                android.view.View now = getCurrentFocus();
                if (now != null && now.isShown() && now.isFocusable()) return;
                if (focusStillValid(focusBefore)) focusBefore.requestFocus();
            });
        }
    }

    // 全局无转场动画：搜索选剧进详情等页面切换直接完整界面，不闪卡
    @Override
    public void startActivity(android.content.Intent intent) {
        super.startActivity(intent);
        overridePendingTransition(0, 0);
    }

    @Override
    public void finish() {
        super.finish();
        overridePendingTransition(0, 0);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // HDMI 分辨率中途变了：物理像素变了就重建页面按新屏宽排版。
        DisplayMetrics real = Ui.realMetrics(this);
        if (appliedW > 0 && (real.widthPixels != appliedW || real.heightPixels != appliedH)) {
            recreate();
        }
    }
}
