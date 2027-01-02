package com.yingshiche.nativeui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.net.Uri;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;

import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.LoadControl;
import androidx.recyclerview.widget.RecyclerView;
import android.view.Gravity;
import android.widget.Button;
import android.widget.Toast;
import android.widget.TextView;

import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.load.model.LazyHeaders;

import org.json.JSONObject;

import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.WeakHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** 全局样式：深底、白框焦点、无阴影。焦点框只圈图片，标题在框外。 */
final class Ui {
    // 32 位轻量档（Koh 定）：只在 32 位进程生效，64 位包/进程一字不降。
    // 按进程位数判（不是盒子支不支持 64）：32 位包装到 64 盒子上也轻量，
    // 64 位包永远全量。海报解码降尺寸、预取/缓存减半、动画关、启动延后
    // 都挂这一开关；布局尺寸/焦点/功能不动，只是图糊一点、翻页等一下。
    private static Boolean lite32Cache;
    static boolean lite32() {
        if (lite32Cache == null)
            lite32Cache = !android.os.Process.is64Bit();
        return lite32Cache;
    }
    /** 轻量档图片解码边长：0.66 倍（像素量约 44%），显示框不变靠放大填。 */
    static int imgDim(int px) {
        if (!lite32() || px <= 0) return px;
        return Math.max(1, Math.round(px * 0.66f));
    }
    /** 64 位小堆电视（堆 <384MB）：图片缓存/解码倍数/回收池带图
     *  格子按堆封顶，只降小堆 64 位；大堆 64 位保留原值，32 位
     *  轻量档已有自己的降档、不经这里、不回退。 */
    static boolean smallHeap64() {
        return !lite32()
                && Runtime.getRuntime().maxMemory() < 384L * 1024 * 1024;
    }

    // 空 catch 收口（审计 54）：预期内的兜底失败不再无声吞掉，
    // 按位置限频记日志（同位置 60 秒一条，绘制/绑卡热路径不刷屏），
    // 行为与原来一致（仍走兜底），只是真机日志能定位是哪一处在失败。
    private static final java.util.Map<String, Long> IGNORED_LOG_AT =
            new java.util.HashMap<>();
    static void logIgnored(String where, Throwable e) {
        if (e instanceof InterruptedException)
            Thread.currentThread().interrupt();
        long now = System.currentTimeMillis();
        synchronized (IGNORED_LOG_AT) {
            Long at = IGNORED_LOG_AT.get(where);
            if (at != null && now - at < 60_000L) return;
            if (IGNORED_LOG_AT.size() > 64) IGNORED_LOG_AT.clear();
            IGNORED_LOG_AT.put(where, now);
        }
        android.util.Log.w("YingshicheUi", where + ": " + e);
    }
    // 主题色（设置-主题与外观四套实心深色，照现版 A FluentTheme；无模糊无阴影）
    static int BG = Color.parseColor("#060B14");
    static int PANEL = Color.parseColor("#16233B");
    static final int TEXT = Color.WHITE;
    static int MUTED = Color.parseColor("#A9B7CC");
    static int PINK = Color.parseColor("#FF5C8A");
    static final String[] THEME_NAMES = {"深海蓝", "石墨黑", "墨绿", "暗紫红"};
    // 四套底色必须一眼分得出：旧版四套底都在 #06~#14 之间，
    // 换色链路通了也看不出变没变（Koh 真机问主页背景没变）。
    // 深海蓝偏蓝、石墨纯黑、墨绿偏绿、暗紫红偏红，面板同步拉开，
    // 白字/弱字对比仍够（底最亮一档白字对比 >12 倍）。
    private static final int[][] THEMES = {
            {0xFF071426, 0xFF12233D, 0xFFA9B7CC, 0xFF4CC9F0},
            {0xFF0B0B0D, 0xFF1A1A1E, 0xFFA8A8B0, 0xFFF5B63F},
            {0xFF071A12, 0xFF0F2A1E, 0xFFA3B8AC, 0xFF3ED598},
            {0xFF1D0A16, 0xFF33162A, 0xFFBCA6B4, 0xFFF06BA8},
    };

    /** 播放缓冲（Koh 2026-12-29 定）：64 位改回旧版，往前囤
     *  300 秒、时长优先、目标 384MB，不按内存封顶；32 位不改回，
     *  保持改小封顶那套（与核心层 ExoPlayer 32 位分支同口径：
     *  最多 60 秒、字节上限按堆比例减半、下限 12MB、时长优先关，
     *  否则字节上限不生效）。 */
    static LoadControl playerLoadControl() {
        if (lite32()) {
            int mode = Prefs.integer("exo_buffer_mode", 0);
            DefaultLoadControl.Builder builder = new DefaultLoadControl.Builder()
                    .setPrioritizeTimeOverSizeThresholds(false)
                    .setBackBuffer(0, false);
            if (mode == 1) {
                builder.setBufferDurationsMs(15_000, 60_000, 500, 1_000);
                builder.setTargetBufferBytes(bufferCapBytes32(4, 96));
            } else {
                builder.setBufferDurationsMs(15_000, 60_000, 700, 1_400);
                builder.setTargetBufferBytes(bufferCapBytes32(3, 128));
            }
            return builder.build();
        }
        return new DefaultLoadControl.Builder()
                .setPrioritizeTimeOverSizeThresholds(true)
                .setBackBuffer(0, false)
                .setBufferDurationsMs(30_000, 300_000, 1_500, 3_000)
                .setTargetBufferBytes(384 * 1024 * 1024)
                .build();
    }

    /** 32 位播放缓冲字节上限：可用堆的 1/divisor 再减半，
     *  下限 12MB 保起播、上限 capMb 防无谓囤缓冲。 */
    private static int bufferCapBytes32(int divisor, int capMb) {
        long cap = Runtime.getRuntime().maxMemory() / divisor / 2;
        long min = 12L * 1024 * 1024;
        long max = (long) capMb * 1024 * 1024;
        return (int) Math.max(min, Math.min(max, cap));
    }

    /** 短剧刷剧小窗缓冲：32 位轻量档单独小档（一集一两分钟，
     *  不跟 4K 详情同档囤），64 位与详情同档不变。 */
    static LoadControl shortDramaLoadControl() {
        if (!lite32()) return playerLoadControl();
        return new DefaultLoadControl.Builder()
                .setPrioritizeTimeOverSizeThresholds(false)
                .setBackBuffer(0, false)
                .setBufferDurationsMs(5_000, 15_000, 500, 1_000)
                .setTargetBufferBytes(12 * 1024 * 1024)
                .build();
    }

    /**
     * 详情入口路由（照 A）：TMDB 集成开且（内联播放开或样式二开）时先进
     * TMDB 详情页（样式二在此生效），带站源引用，播放钮直达普通详情播；
     * 否则普通详情。样式二开但没填 Token 也进（种子资料+明说），不假装没开。
     */
    /** 站源匹配开关（照 A TmdbStore.isSourceMatchEnabled，默认启用）。 */
    static boolean tmdbSourceMatchEnabled(String sourceKey) {
        return tmdbSourceConfigEnabled("t4_tmdb_match_config", sourceKey);
    }

    /** 逐站源匹配失败提示开关（照 A isSourceMatchPromptEnabled，默认启用）。 */
    static boolean tmdbSourceMatchPromptEnabled(String sourceKey) {
        return tmdbSourceConfigEnabled("t4_tmdb_match_prompt_config", sourceKey);
    }

    private static boolean tmdbSourceConfigEnabled(String configKey, String sourceKey) {
        if (sourceKey == null || sourceKey.isEmpty()) return true;
        try {
            String raw = Prefs.str(configKey, "");
            if (raw.isEmpty()) return true;
            JSONObject map = new JSONObject(raw);
            return !map.has(sourceKey) || map.optBoolean(sourceKey, true);
        } catch (Throwable e) {
            return true;
        }
    }

    /** 豆瓣荐片条目判定：分类名或站源名/键带豆瓣荐片字样。
     *  这类条目本身不是可播站源，带站源引用进详情只会加载失败为空，
     *  详情页「搜索播放」须走全站搜索。 */
    static boolean isDoubanRecommend(String sourceKey, String categoryName) {
        String cat = categoryName == null ? "" : categoryName;
        if (cat.contains("豆瓣") || cat.contains("荐片")) return true;
        String key = sourceKey == null ? "" : sourceKey;
        String lower = key.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("douban") || key.contains("豆瓣")
                || key.contains("荐片")) return true;
        try {
            com.github.tvbox.osc.bean.SourceBean bean =
                    com.github.tvbox.osc.api.ApiConfig.get().getSource(sourceKey);
            String beanName = bean == null || bean.getName() == null
                    ? "" : bean.getName();
            return beanName.contains("豆瓣") || beanName.contains("荐片");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 豆瓣荐片条目级判定（分类名识别不到时兜底）：荐片源在聚合接口里
     *  站源名/键不带豆瓣字样、子分类叫「热门电影」这类，分类名判定会漏；
     *  但条目本身带 folder 标签、备注是「评分: 8.9」、封面走豆瓣图床，
     *  三者任一命中即荐片伪条目。普通可播条目备注也有评分，所以评分
     *  信号只在 folder 标签条目上认，不误伤直达详情的真片。 */
    static boolean isDoubanRecommendItem(
            com.github.tvbox.osc.bean.Movie.Video v,
            String sourceKey, String categoryName) {
        if (v == null) return false;
        // 子分类/开关卡不是影片：照常下钻/执行，不当荐片搜
        String nm = v.name == null ? "" : v.name.trim();
        if (nm.contains("开关") || nm.contains("筛选")
                || nm.equals("热门电影") || nm.equals("热播剧集")
                || nm.equals("热门动漫") || nm.equals("热播综艺")
                || nm.equals("豆瓣荐片") || nm.contains("荐片|")
                || nm.contains("|荐片")) return false;
        String nt = v.note == null ? "" : stripTags(v.note).trim();
        if (nt.matches("^(共)?\\d+个(子)?分类.*")) return false;
        if (isDoubanRecommend(sourceKey, categoryName)) return true;
        String pic = v.pic == null ? "" : v.pic.toLowerCase(java.util.Locale.ROOT);
        if (pic.contains("doubanio.com") || pic.contains("douban.com")) return true;
        String tag = v.tag == null ? "" : v.tag.toLowerCase(java.util.Locale.ROOT);
        if (tag.contains("douban")) return true;
        if (isFolder(v)) {
            String note = v.note == null ? "" : stripTags(v.note);
            if (note.contains("评分") || note.contains("豆瓣")) return true;
        }
        return false;
    }

    /** 豆瓣荐片点片直接全站搜索（照推荐页搜索播放逻辑：keyword+allSources，
     *  全部可搜索站源搜片名），不先进详情再点搜索播放。 */
    static Intent doubanSearchIntent(Activity act, String name) {
        Intent it = new Intent(act, SearchActivity.class);
        it.putExtra("keyword", name == null ? "" : name.trim());
        it.putExtra("allSources", true);
        return it;
    }

    static Intent detailIntent(Activity act, String sourceKey, String vodId,
                               String name, String pic) {
        return detailIntent(act, sourceKey, vodId, name, pic, "");
    }

    static Intent detailIntent(Activity act, String sourceKey, String vodId,
                               String name, String pic, String categoryName,
                               boolean forceDoubanRecommend) {
        if (forceDoubanRecommend && name != null && !name.trim().isEmpty()) {
            Intent it = new Intent(act, TmdbDetailActivity.class);
            it.putExtra("title", name.trim());
            it.putExtra("poster", pic == null ? "" : pic);
            it.putExtra("doubanRecommend", true);
            String vid = vodId == null ? "" : vodId.trim();
            String digits = vid.replaceAll("^douban[_-]?", "");
            if (digits.matches("\\d+")) it.putExtra("doubanId", digits);
            return it;
        }
        return detailIntent(act, sourceKey, vodId, name, pic, categoryName);
    }

    static Intent detailIntent(Activity act, String sourceKey, String vodId,
                               String name, String pic, String categoryName) {
        // 豆瓣荐片点片：不带站源引用进详情（带了详情按该源拉取为空、
        // 搜索播放被直达分支绕过不搜索），只带片名/海报进详情页，
        // 「搜索播放」走全站搜索全部站源。
        if (isDoubanRecommend(sourceKey, categoryName)
                && name != null && !name.trim().isEmpty()) {
            Intent it = new Intent(act, TmdbDetailActivity.class);
            it.putExtra("title", name.trim());
            it.putExtra("poster", pic == null ? "" : pic);
            it.putExtra("doubanRecommend", true);
            String vid = vodId == null ? "" : vodId.trim();
            String digits = vid.replaceAll("^douban[_-]?", "");
            if (digits.matches("\\d+")) it.putExtra("doubanId", digits);
            return it;
        }
        boolean integration = Prefs.bool("tmdbIntegrationEnabled", true);
        boolean style2 = integration && Prefs.bool("tmdbInlinePlaybackStyle2Enabled", false);
        boolean inline = integration && Prefs.bool("tmdbDisableDetailJump", false)
                && !Prefs.str("tmdbAccessToken", "").isEmpty();
        // 站源匹配管理里关了的站源：点击跳过 TMDB 匹配直进普通详情（照 A TmdbNavigator）
        if ((style2 || inline) && tmdbSourceMatchEnabled(sourceKey)
                && name != null && !name.isEmpty()
                && vodId != null && !vodId.isEmpty()) {
            Intent it = new Intent(act, TmdbDetailActivity.class);
            it.putExtra("title", name);
            it.putExtra("poster", pic == null ? "" : pic);
            it.putExtra("sourceKey", sourceKey == null ? "" : sourceKey);
            it.putExtra("vodId", vodId);
            it.putExtra("vodName", name);
            it.putExtra("vodPic", pic == null ? "" : pic);
            return it;
        }
        Intent it = new Intent(act, DetailActivity.class);
        it.putExtra("sourceKey", sourceKey);
        it.putExtra("vodId", vodId);
        it.putExtra("name", name);
        it.putExtra("pic", pic);
        return it;
    }

    static int themeIndex() {
        try {
            Integer v = com.orhanobut.hawk.Hawk.get("native_theme", 0);
            return v == null ? 0 : Math.max(0, Math.min(3, v));
        } catch (Throwable e) { return 0; }
    }

    static void applyTheme() {
        int[] th = THEMES[themeIndex()];
        BG = th[0]; PANEL = th[1]; MUTED = th[2]; PINK = th[3];
        refreshThemeOptions();
    }

    /** 两色按比例混合（t=0 全 a，t=1 全 b），主题派生色统一走这里。 */
    static int blend(int a, int b, float t) {
        return Color.rgb(
                Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
    }

    // 主题派生色：卡/英雄块/描边/弱字/次字/胶囊底都从当前主题算，
    // 四套主题下设置与各页同一套层级，不再各页写死中性灰。
    static int cardColor() { return blend(PANEL, Color.WHITE, 0.06f); }
    static int heroColor() { return blend(PANEL, Color.WHITE, 0.12f); }
    static int chipColor() { return blend(PANEL, Color.WHITE, 0.17f); }
    static int lineColor() { return blend(PANEL, MUTED, 0.45f); }
    static int faintColor() { return blend(MUTED, BG, 0.38f); }
    static int text2Color() { return blend(Color.WHITE, MUTED, 0.28f); }
    /** 导航胶囊未聚焦底：带主题色调的半透明面板色（旧版半透明纯黑，
     *  换主题胶囊不变色，整页看着像没换）。 */
    static int capsuleColor() {
        int c = blend(PANEL, Color.BLACK, 0.25f);
        return Color.argb(190, Color.red(c), Color.green(c), Color.blue(c));
    }

    /** 某套主题的完整色板（基础四色+派生六色），换色映射按下标对应。 */
    private static int[] paletteFor(int idx) {
        int[] th = THEMES[Math.max(0, Math.min(3, idx))];
        int bg = th[0], panel = th[1], muted = th[2], accent = th[3];
        return new int[]{bg, panel, muted, accent,
                blend(panel, Color.WHITE, 0.06f),
                blend(panel, Color.WHITE, 0.12f),
                blend(panel, muted, 0.45f),
                blend(muted, bg, 0.38f),
                blend(Color.WHITE, muted, 0.28f),
                blend(panel, Color.WHITE, 0.17f),
                blend(panel, Color.BLACK, 0.25f)};
    }

    /**
     * 已建页面就地换主题色：颜色在建控件时烘进 drawable/字色，
     * applyTheme 只改全局变量，底下已建好的首页/直播页不会自己变
     * （Koh 真机：设置选完主题返回首页没变色，根因在此）。
     * 返回前台时把整棵 View 树里旧色板颜色换成新色板对应色，
     * 品牌/语义色不在色板里、不动；不重建页面，焦点/滚动/播放都不丢。
     */
    static void recolorTree(View root, int oldIdx, int newIdx) {
        if (root == null || oldIdx == newIdx) return;
        try {
            int[] from = paletteFor(oldIdx), to = paletteFor(newIdx);
            java.util.Map<Integer, Integer> map = new java.util.HashMap<>();
            for (int i = 0; i < from.length; i++)
                map.put(from[i] & 0x00FFFFFF, to[i] & 0x00FFFFFF);
            recolorView(root, map, new java.util.IdentityHashMap<>());
        } catch (Throwable e) { logIgnored("recolorTree", e); }
    }

    private static int mapColor(int color, java.util.Map<Integer, Integer> map) {
        Integer hit = map.get(color & 0x00FFFFFF);
        return hit == null ? color : (color & 0xFF000000) | hit;
    }

    private static ColorStateList mapStateList(ColorStateList csl,
            java.util.Map<Integer, Integer> map) {
        if (csl == null) return null;
        int def = csl.getDefaultColor();
        int foc = csl.getColorForState(
                new int[]{android.R.attr.state_focused}, def);
        int nDef = mapColor(def, map), nFoc = mapColor(foc, map);
        if (nDef == def && nFoc == foc) return csl;
        return new ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}},
                new int[]{nFoc, nDef});
    }

    private static void recolorDrawable(Drawable d,
            java.util.Map<Integer, Integer> map,
            java.util.IdentityHashMap<Drawable, Boolean> seen) {
        if (d == null || seen.put(d, Boolean.TRUE) != null) return;
        try {
            if (d instanceof android.graphics.drawable.ColorDrawable) {
                android.graphics.drawable.ColorDrawable cd =
                        (android.graphics.drawable.ColorDrawable) d;
                cd.setColor(mapColor(cd.getColor(), map));
            } else if (d instanceof GradientDrawable) {
                GradientDrawable gd = (GradientDrawable) d;
                int[] cols = gd.getColors();
                if (cols != null && cols.length > 0) {
                    int[] next = new int[cols.length];
                    boolean changed = false;
                    for (int i = 0; i < cols.length; i++) {
                        next[i] = mapColor(cols[i], map);
                        if (next[i] != cols[i]) changed = true;
                    }
                    if (changed) gd.setColors(next);
                } else if (gd.getColor() != null) {
                    int cur = gd.getColor().getDefaultColor();
                    int next = mapColor(cur, map);
                    if (next != cur) gd.setColor(next);
                }
            } else if (d instanceof LayerDrawable) {
                LayerDrawable ld = (LayerDrawable) d;
                for (int i = 0; i < ld.getNumberOfLayers(); i++)
                    recolorDrawable(ld.getDrawable(i), map, seen);
            } else if (d instanceof android.graphics.drawable.DrawableContainer) {
                android.graphics.drawable.DrawableContainer.DrawableContainerState st =
                        (android.graphics.drawable.DrawableContainer.DrawableContainerState)
                                d.getConstantState();
                if (st != null) {
                    for (Drawable child : st.getChildren())
                        recolorDrawable(child, map, seen);
                }
            } else if (d instanceof android.graphics.drawable.InsetDrawable) {
                recolorDrawable(((android.graphics.drawable.InsetDrawable) d)
                        .getDrawable(), map, seen);
            }
        } catch (Throwable e) { logIgnored("recolorDrawable", e); }
    }

    private static void recolorView(View v,
            java.util.Map<Integer, Integer> map,
            java.util.IdentityHashMap<Drawable, Boolean> seen) {
        recolorDrawable(v.getBackground(), map, seen);
        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            ColorStateList tc = mapStateList(tv.getTextColors(), map);
            if (tc != null && tc != tv.getTextColors()) tv.setTextColor(tc);
            ColorStateList hc = mapStateList(tv.getHintTextColors(), map);
            if (hc != null && hc != tv.getHintTextColors())
                tv.setHintTextColor(hc);
        }
        if (v instanceof android.widget.SeekBar) {
            android.widget.SeekBar bar = (android.widget.SeekBar) v;
            ColorStateList p = mapStateList(bar.getProgressTintList(), map);
            if (p != null && p != bar.getProgressTintList())
                bar.setProgressTintList(p);
            ColorStateList t = mapStateList(bar.getThumbTintList(), map);
            if (t != null && t != bar.getThumbTintList())
                bar.setThumbTintList(t);
        }
        if (v instanceof android.widget.ImageView) {
            android.widget.ImageView iv = (android.widget.ImageView) v;
            ColorStateList tint = mapStateList(iv.getImageTintList(), map);
            if (tint != null && tint != iv.getImageTintList())
                iv.setImageTintList(tint);
        }
        if (v instanceof RecyclerView) {
            RecyclerView.Adapter<?> ad = ((RecyclerView) v).getAdapter();
            if (ad != null) {
                try { ad.notifyDataSetChanged(); } catch (Throwable e) { logIgnored("recolorNotify", e); }
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++)
                recolorView(g.getChildAt(i), map, seen);
        }
        v.invalidate();
    }


    // 主题子项真消费（themeConfig 与现版 A 互认）：字体大小/卡片圆角/界面风格/
    // 保留模块品牌色。值缓存，applyTheme 时刷新，sp()/圆角走热路径不读 Hawk。
    private static float fontScaleFactor = 1f;
    private static float cornerFactor = 1f;
    private static boolean modernStyle = false;
    private static boolean brandColorsOn = true;
    private static boolean focusPink = false;
    private static boolean themeOptionsLoaded = false;

    static void refreshThemeOptions() {
        themeOptionsLoaded = true;
        try {
            JSONObject cfg = Prefs.themeConfig();
            switch (cfg.optString("fontScale", "NORMAL")) {
                case "SMALL": fontScaleFactor = 0.9f; break;
                case "LARGE": fontScaleFactor = 1.1f; break;
                case "XLARGE": fontScaleFactor = 1.2f; break;
                default: fontScaleFactor = 1f; break;
            }
            switch (cfg.optString("corner", "STANDARD")) {
                case "SQUARE": cornerFactor = 0.25f; break;
                case "ROUND": cornerFactor = 1.8f; break;
                default: cornerFactor = 1f; break;
            }
            modernStyle = "MODERN".equals(cfg.optString("uiStyle", "CLASSIC"));
            brandColorsOn = !cfg.has("brandColors") || cfg.optBoolean("brandColors", true);
            focusPink = "PINK".equals(cfg.optString("focusStyle", "WHITE"));
        } catch (Throwable e) { logIgnored("refreshThemeOptions", e); }
    }

    private static void ensureThemeOptions() {
        if (!themeOptionsLoaded) refreshThemeOptions();
    }

    /** 卡片圆角档位换算：方正收小、圆润放大，胶囊(999)不受影响。 */
    static float cornerDp(float base) {
        ensureThemeOptions();
        return base >= 100f ? base : base * cornerFactor;
    }

    static boolean brandColors() {
        ensureThemeOptions();
        return brandColorsOn;
    }

    /** 焦点样式（themeConfig.focusStyle）：白框默认 / 粉框，选上直接生效。 */
    static int focusColor() {
        ensureThemeOptions();
        return focusPink ? 0xFFFF7896 : Color.WHITE;
    }

    /** 短剧品牌红渐变（照 A DramaGradient）：保留品牌色关时换主题强调色。 */
    static int[] brandGradient() {
        return brandColors()
                ? new int[]{0xFFFF7A45, 0xFFFF3B4E}
                : new int[]{PINK, PINK};
    }

    /** 详情页标题字号（themeConfig.detailTitleSizeSp，默认 16）：按比例缩放
     *  C 版各布局的标题基准字号，默认档与原样一致。 */
    static float detailTitleScale() {
        try {
            int sp = Prefs.themeConfig().optInt("detailTitleSizeSp", 16);
            if (sp < 12 || sp > 36) sp = 16;
            return sp / 16f;
        } catch (Throwable e) {
            return 1f;
        }
    }

    // ------------------------------------------------------------ 定档入口
    // 字号小表（sp，基准值；实际走 sp() 统一乘字体档/设置页缩放）。
    // 新代码只从这张表取，裸写字号逐步收敛到最近一档，不再各页自创。
    static final float SP_CAPTION = 11.5f;   // 统计标签/角标
    static final float SP_SMALL = 12.5f;     // 次级说明/时长
    static final float SP_BODY_S = 13f;      // 眉题/段头提示/胶囊小字
    static final float SP_BODY = 14f;        // 正文/胶囊/海报标题
    static final float SP_BODY_L = 15f;      // 空状态/货架标题(紧凑)
    static final float SP_SUBTITLE = 17f;    // 统计值/按钮大字
    static final float SP_TITLE = 22f;       // 页标题
    static final float SP_SECTION = 23f;     // 段头标题
    static final float SP_HERO = 38f;        // 主视觉标题
    static final float SP_HERO_COMPACT = 28f;
    // 间距档（dp）
    static final float SPACE_L = 16f;
    static final float SPACE_PAGE = 40f;     // 全页左右边距
    // 圆角档（dp，实际走 cornerDp 乘圆角档；胶囊不受档位影响）
    static final float RADIUS_CARD = 14f;
    static final float RADIUS_PILL = 999f;

    /** 次级字色定档：弱字=MUTED、次字=text2、更弱=faint。
     *  各页不再裸写 argb(白,153/199/224…) 自创灰阶，主题切换才跟得上。 */
    static int secondaryColor() { return MUTED; }
    static int secondaryStrongColor() { return text2Color(); }

    private Ui() {}

    /** 设计稿 1280×720dp（与现版 A 同画布）；布局常量原按 960 写，改画布后整体等比缩小到 3/4。 */
    static final float DESIGN_W = 1280f;
    static final float DESIGN_H = 720f;

    /** 按物理像素算目标密度：等比适配宽高，取小者保证整屏装得下。 */
    static float targetDensity(int widthPx, int heightPx) {
        int longSide = Math.max(widthPx, heightPx);
        int shortSide = Math.min(widthPx, heightPx);
        if (longSide <= 0 || shortSide <= 0) return 1f;
        return Math.min(longSide / DESIGN_W, shortSide / DESIGN_H);
    }

    /** 物理像素（getRealMetrics），不是被 density 换算过的逻辑尺寸。 */
    static DisplayMetrics realMetrics(Context c) {
        DisplayMetrics dm = new DisplayMetrics();
        try {
            WindowManager wm = (WindowManager) c.getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) {
                wm.getDefaultDisplay().getRealMetrics(dm);
                if (dm.widthPixels > 0 && dm.heightPixels > 0) return dm;
            }
        } catch (Throwable e) { logIgnored("realMetrics", e); }
        return c.getResources().getDisplayMetrics();
    }

    /** 密度由 AutoSize 按物理屏宽 ÷ 1280 设计稿换算，这里直接用 dp。 */
    static int dp(Context c, float v) {
        // DIP 换算就是乘 density；dp() 在绑卡/绘制热路径被调几千次，
        // 不走 TypedValue.applyDimension 的分支与 DisplayMetrics 字段读取。
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /** 字号统一缩放入口：定档字号经此换算（字体档+设置页整体缩放）。
     *  与 sp() 同义，新代码用此名表明走的是定档表。 */
    static float scaledSp(Context c, float tokenSp) { return sp(c, tokenSp); }

    /** 间距统一换算入口：定档间距经此转 px。 */
    static int space(Context c, float tokenDp) { return dp(c, tokenDp); }

    /** 圆角统一换算入口：定档圆角经 cornerDp 档位后转 px。 */
    static int radiusPx(Context c, float tokenDp) {
        return dp(c, cornerDp(tokenDp));
    }

    /** 字号用 sp，跟随同一密度换算；再乘主题「字体大小」档位（设置里改完
     *  调 applyTheme 刷新缓存，新建页面即生效，已建页面下次进入生效）。 */
    static float sp(Context c, float v) {
        ensureThemeOptions();
        // 设置页字体整体缩一档（Koh：缩就整体缩，左栏右栏标题
        // 行卡按钮全按比例）：15 项一页全显示不用滚、右边内容
        // 显示全不剪。设置页所有字都走 Ui.text/heroText→sp，
        // 这里一处缩放全页生效，其他页不受影响。
        float scale = c instanceof SettingsActivity ? 0.88f : 1f;
        return v * fontScaleFactor * scale;
    }

    /**
     * 焦点 drawable：绘制时读当前 focusColor，不把建控件时的白/粉烘死。
     * 旧版颜色建时烘入，设置里改白框/粉框后已建首页导航胶囊还是旧色、
     * 新绑海报框是新色，同屏一会白一会粉。现聚焦填充/描边每次绘制
     * 跟当前所选走，已建页面不用重建、不用退出重进也全页统一。
     * 只给聚焦态用：setColor(白/粉) 视为焦点填充，setStroke(白/粉)
     * 视为焦点描边；其它颜色（面板底、透明、品牌渐变）原样保留。
     */
    static class FocusDrawable extends GradientDrawable {
        private boolean focusFill = false;
        private int focusStrokeW = 0;
        private int appliedFill = 0, appliedStroke = 0;
        FocusDrawable() { super(); }
        FocusDrawable(Orientation o, int[] colors) { super(o, colors); }
        static boolean isFocusColor(int c) {
            return c == Color.WHITE || c == 0xFFFF7896;
        }
        @Override public void setColor(int color) {
            if (isFocusColor(color)) { focusFill = true; super.setColor(focusColor()); }
            else { focusFill = false; super.setColor(color); }
        }
        @Override public void setStroke(int width, int color) {
            if (isFocusColor(color)) { focusStrokeW = width; super.setStroke(width, focusColor()); }
            else { focusStrokeW = 0; super.setStroke(width, color); }
        }
        private float focusDashW = 0, focusDashGap = 0;
        @Override public void setStroke(int width, int color,
                float dashWidth, float dashGap) {
            if (isFocusColor(color)) {
                focusStrokeW = width;
                focusDashW = dashWidth; focusDashGap = dashGap;
                super.setStroke(width, focusColor(), dashWidth, dashGap);
            } else {
                focusStrokeW = 0;
                super.setStroke(width, color, dashWidth, dashGap);
            }
        }
        @Override public void setColor(ColorStateList colors) {
            if (colors != null && isFocusColor(colors.getDefaultColor())) {
                focusFill = true;
                super.setColor(focusColor());
            } else {
                focusFill = false;
                super.setColor(colors);
            }
        }
        @Override public void draw(android.graphics.Canvas canvas) {
            try {
                int fc = focusColor();
                if ((focusFill && appliedFill != fc)
                        || (focusStrokeW > 0 && appliedStroke != fc)) {
                    // draw 中换色绝不触发 invalidateSelf：旧写法 setColor/
                    // setStroke 在绘制里请求重绘，个别电视 ROM 上会重绘
                    // 循环把首页拖死。摘掉 callback 换色、换完恢复，
                    // 本帧直接按新色画，不再排下一帧。
                    android.graphics.drawable.Drawable.Callback cb = getCallback();
                    setCallback(null);
                    try {
                        if (focusFill && appliedFill != fc) {
                            appliedFill = fc; super.setColor(fc);
                        }
                        if (focusStrokeW > 0 && appliedStroke != fc) {
                            appliedStroke = fc;
                            if (focusDashW > 0 || focusDashGap > 0)
                                super.setStroke(focusStrokeW, fc,
                                        focusDashW, focusDashGap);
                            else super.setStroke(focusStrokeW, fc);
                        }
                    } finally { setCallback(cb); }
                }
            } catch (Throwable e) { logIgnored("focusDrawableDraw", e); }
            try { super.draw(canvas); } catch (Throwable e) { logIgnored("focusDrawableSuperDraw", e); }
        }
    }

    static GradientDrawable focusDrawable() { return new FocusDrawable(); }

    /** 整树重绘：焦点样式白/粉切换后已建页面当场统一（FocusDrawable
     *  绘制时读当前色，只差一次 invalidate，不重建不丢焦点）。 */
    static void invalidateTree(android.view.View v) {
        if (v == null) return;
        try {
            v.invalidate();
            if (v instanceof android.view.ViewGroup) {
                android.view.ViewGroup g = (android.view.ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++)
                    invalidateTree(g.getChildAt(i));
            }
        } catch (Throwable e) { logIgnored("invalidateTree", e); }
    }

    static GradientDrawable focusGradient(int[] colors) {
        return new FocusDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors);
    }

    private static GradientDrawable round(int fill, int stroke, int strokeW, float radius) {
        GradientDrawable d = (FocusDrawable.isFocusColor(fill)
                || FocusDrawable.isFocusColor(stroke))
                ? focusDrawable() : new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radius);
        if (strokeW > 0) d.setStroke(strokeW, stroke);
        return d;
    }

    /** 胶囊/导航按钮：未聚焦半透明深底细白边，聚焦实心白底深字。 */
    static StateListDrawable capsuleBg(Context c) {
        ensureThemeOptions();
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused},
                round(focusColor(), focusColor(), dp(c, 1), radiusPx(c, RADIUS_PILL)));
        // 界面风格：经典=半透明深底细白边；现代=主题面板实底+强调色描边（无阴影无模糊）
        s.addState(new int[]{}, modernStyle
                ? round(PANEL, PINK, dp(c, 1), radiusPx(c, RADIUS_PILL))
                : round(capsuleColor(), Color.argb(160, 255, 255, 255), dp(c, 1), radiusPx(c, RADIUS_PILL)));
        return s;
    }

    /**
     * 胶囊文字颜色状态列表：聚焦深字、未聚焦用传入色（白/粉/置灰）。
     * 只用状态列表，绝不在焦点监听里 setTextColor(int)：那会把状态列表
     * 整个覆盖成单色，之后焦点恢复不触发监听时就白底白字（真机「热门电影」
     * 字很淡就是这个）。需要变未聚焦色的地方（选集粉色、dock 置灰）换整张列表。
     */
    private static final java.util.Map<Integer, ColorStateList> CAP_TEXT_CACHE =
            new java.util.HashMap<>();

    static ColorStateList capsuleTextColor(int unfocused) {
        // 未聚焦色只有白/粉/灰几种，绑卡时反复 new 状态列表纯属分配垃圾；
        // ColorStateList 不可变，可安全共享。
        synchronized (CAP_TEXT_CACHE) {
            ColorStateList hit = CAP_TEXT_CACHE.get(unfocused);
            if (hit != null) return hit;
            ColorStateList made = new ColorStateList(
                    new int[][]{{android.R.attr.state_focused}, {}},
                    new int[]{Color.BLACK, unfocused});
            if (CAP_TEXT_CACHE.size() < 32) CAP_TEXT_CACHE.put(unfocused, made);
            return made;
        }
    }

    /** 搜索键盘键（照原版 TvKeyboard）：方圆 10dp、深灰底、细白边，聚焦白底深字。 */
    static StateListDrawable keyBg(Context c, boolean primary) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused},
                round(focusColor(), Color.TRANSPARENT, 0, dp(c, cornerDp(10))));
        s.addState(new int[]{}, round(
                primary ? chipColor() : cardColor(),
                Color.argb(38, 255, 255, 255), dp(c, 1), dp(c, cornerDp(10))));
        return s;
    }

    /**
     * 胶囊文案归一：选中前缀「● 」恒占位——未选占位「○ 」/全角空格
     * 一律换成同字形透明 ●，与选中同宽，切换不跳位；选中 ● 粉色加粗
     * 标示，正文不加粗（加粗会改宽、同排胶囊跟着跳）。
     * 无前缀的普通胶囊原样返回，不强加占位。
     */
    static CharSequence capsuleLabel(String text) {
        if (text == null) return "";
        boolean selected = text.startsWith("\u25cf ");
        boolean placeholder = text.startsWith("\u25cb ")
                || text.startsWith("\u3000");
        if (!selected && !placeholder) return text;
        String rest = placeholder && text.startsWith("\u3000")
                ? text.substring(1).trim() : text.substring(2);
        android.text.SpannableString span =
                new android.text.SpannableString("\u25cf " + rest);
        span.setSpan(new android.text.style.ForegroundColorSpan(
                        selected ? PINK : Color.TRANSPARENT),
                0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (selected) span.setSpan(
                new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return span;
    }

    /** 选中胶囊文案：选中「● 名」、未选同宽透明占位，切换选中时
     *  胶囊宽度/同排位置不跳。调用方拼文案走这里，不再手写 ● 前缀。 */
    static String selectedLabel(String label, boolean selected) {
        return (selected ? "\u25cf " : "\u25cb ") + (label == null ? "" : label);
    }

    static Button capsule(Context c, String text, boolean selected) {
        return capsule(c, selectedLabel(text, selected));
    }

    static Button capsule(Context c, String text) {
        Button b = new Button(c);
        b.setText(capsuleLabel(text));
        b.setAllCaps(false);
        b.setTextSize(scaledSp(c, SP_BODY));
        // 文字垂直居中：关字体内边距（中文上下留白不对称，字看着偏下，
        // 站源胶囊「片单精选」真机即此），gravity 写死居中不靠 Button 默认
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        b.setTextColor(capsuleTextColor(TEXT));
        b.setBackground(capsuleBg(c));
        b.setStateListAnimator(null);
        b.setElevation(0);
        int px = space(c, SPACE_L), py = dp(c, 7);
        b.setPadding(px, py, px, py);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setMinimumWidth(0);
        b.setMinimumHeight(0);
        // 焦点字色重申状态列表（不写单色）：真机「首页」白底白字，
        // 焦点变化时把整张列表重新挂上并刷新状态，聚焦恒黑字。
        b.setOnFocusChangeListener((v, hasFocus) -> {
            Button btn = (Button) v;
            if (btn.getTextColors() == null
                    || btn.getTextColors().getColorForState(
                            new int[]{android.R.attr.state_focused}, Color.WHITE) != Color.BLACK) {
                btn.setTextColor(capsuleTextColor(TEXT));
            }
            btn.refreshDrawableState();
        });
        return b;
    }

    /**
     * 文件夹/分类条目判定（照原版 A VodItem.isCategoryEntry）：
     * vod_tag=tag 为 folder/cover 即分类入口，点击下钻不进详情。
     * tag 容错：源给的可能是 "Folder"、"folder "、"folder,xxx" 这类写法，
     * 精确 equals 会漏判，漏判后条目落到 action 分发原地刷新，看着像
     * 「只在当前界面变、没进子界面」（抖音源游戏等真机即此）。
     * 兜底：个别源不给 tag、备注写「N 个分类」，同样按分类入口处理；
     * 备注先剥 HTML、全角数字转半角、去掉全部空白（含不换行空格/全角
     * 空格/零宽字符，Java \s 不认这些，旧正则就是栽在这），再匹配；
     * 普通影片备注是集数/评分，不会误判。
     */
    private static final java.util.regex.Pattern TAG_PATTERN =
            java.util.regex.Pattern.compile("<[^>]*>");
    private static final java.util.regex.Pattern FOLDER_NOTE_PATTERN =
            java.util.regex.Pattern.compile("^(共)?\\d+个(子)?分类([·|/].*)?$");

    /** 去 HTML 标签：无 '<' 直接原串返回（绝大多数备注），有才走预编译正则。
     *  旧写法绑卡时 replaceAll 每次现编译正则。 */
    static String stripTags(String s) {
        if (s == null || s.indexOf('<') < 0) return s == null ? "" : s;
        return TAG_PATTERN.matcher(s).replaceAll("");
    }

    static boolean isFolder(com.github.tvbox.osc.bean.Movie.Video v) {
        if (v == null) return false;
        if (v.tag != null) {
            for (String t : v.tag.toLowerCase(java.util.Locale.ROOT).split("[^a-z]+")) {
                if ("folder".equals(t) || "cover".equals(t)) return true;
            }
        }
        if (v.note == null) return false;
        StringBuilder sb = new StringBuilder();
        for (char c : stripTags(v.note).toCharArray()) {
            if (c >= '０' && c <= '９') c = (char) (c - '０' + '0');
            if (Character.isWhitespace(c) || c == '\u00A0' || c == '\u3000'
                    || c == '\u200B' || c == '\uFEFF') continue;
            sb.append(c);
        }
        return FOLDER_NOTE_PATTERN.matcher(sb.toString()).matches();
    }

    /** 海报图片焦点框：黑衬边+白框两描边，白底/黑底封面都看得见。只圈图片。
     *  旧版黑5+白4+内黑2叠在图内共吃约11dp边缘，选中时封面看着被裁一圈、
     *  没选中完整（Koh真机照片大横幅）。改细框黑1+白2共3dp贴边，
     *  不再吃图。 */
    static Drawable posterFrame(Context c) {
        GradientDrawable outer = round(Color.TRANSPARENT, Color.BLACK, dp(c, 1), dp(c, cornerDp(10)));
        GradientDrawable mid = round(Color.TRANSPARENT, focusColor(), dp(c, 2), dp(c, cornerDp(9)));
        LayerDrawable layer = new LayerDrawable(new Drawable[]{outer, mid});
        int i1 = dp(c, 1);
        layer.setLayerInset(1, i1, i1, i1, i1);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, layer);
        s.addState(new int[]{}, round(Color.TRANSPARENT, Color.TRANSPARENT, 0, dp(c, cornerDp(8))));
        return s;
    }

    /**
     * 封面地址解析，规则同现版 A 的 Pic.kt / core ImgUtil.getUrl：
     * 地址可带 @Headers={json}、@Cookie=、@User-Agent=、@Referer= 后缀，
     * 拆出来作请求头；没带 Referer 时按域名补（豆瓣/腾讯/优酷等图源防盗链，
     * 裸请求 403，海报只剩蓝色空块就是没走这层）。返回 Glide 可直接 load 的模型。
     */
    // 封面模型缓存：绑卡热路径每次都拆 @Headers、toLowerCase 全串、Uri.parse，
    // 滚动回绑同一批海报全是重复活。GlideUrl/String 不可变，LRU 共享安全。
    // 键/过期（审计 42）：键用降档+trim 后的地址（同图不同空白/大档
    // 不重复建模型）；带 @Cookie/@Headers 的模型里烘着可能过期的
    // 凭据，30 分钟过期重建，不把旧 Cookie 用到进程死；data: 大串
    // 与超长地址不进缓存（键值同串、占内存无收益）。
    private static final long PIC_MODEL_TTL_MS = 30 * 60 * 1000L;
    private static final class PicModelEntry {
        final Object model; final long at;
        PicModelEntry(Object m, long a) { model = m; at = a; }
    }
    private static final java.util.Map<String, PicModelEntry> PIC_MODEL_CACHE =
            new java.util.LinkedHashMap<String, PicModelEntry>(256, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, PicModelEntry> e) {
                    return size() > 512;
                }
            };

    /**
     * 32 位轻量档 TMDB 图降档协调（总共只降一档）：
     * 生成处（HeroArt.img / DetailActivity.tmdbImg，不在本文件）
     * 已按意图尺寸降一档（w1280→w780→w500→w342），加载处若再
     * 无条件降一档，横图 w1280 就变 w500、海报 w780 变 w342，
     * 总降两档无谓糊。故 Ui 侧只降「生成处降不到」的地址：
     * ① w1280——轻量档生成处永远不会产出 w1280，见到必是落盘
     *    旧地址（64 位时期存的）/站源直给/代理烘焙大档，降 w780
     *    正好一档；② original 原图（生成处不产出、站源/旧地址
     *    才有，无界大图）降 w780 封顶；③ 代理地址不带 /t/p 的
     *    形态（代理填 https://代理/w1280/图、或代理基址后直接拼
     *    尺寸），只认配置里填的图片代理基址前缀才改写，普通
     *    CDN 的 /w1280/ 路径段不碰，免得改出 404 误伤。
     * w780/w500 一律不再降：它们要么已是生成处降过一档的产物，
     * 要么是意图尺寸本身，解码侧 imgDim 仍封顶像素量。
     */
    private static volatile String liteProxyBaseCache = null;
    private static volatile long liteProxyBaseAt = 0L;
    private static String liteImageProxyBase() {
        long now = System.currentTimeMillis();
        if (liteProxyBaseCache == null || now - liteProxyBaseAt > 5_000L) {
            String base = Prefs.str("tmdbImageProxy", "").trim()
                    .replaceAll("/+$", "");
            liteProxyBaseCache = base;
            liteProxyBaseAt = now;
        }
        return liteProxyBaseCache;
    }

    static String liteTmdbUrl(String url) {
        if (!lite32() || url == null) return url;
        if (url.contains("/t/p/w1280/"))
            return url.replace("/t/p/w1280/", "/t/p/w780/");
        if (url.contains("/t/p/original/"))
            return url.replace("/t/p/original/", "/t/p/w780/");
        // 代理无 /t/p 形态：只改配置代理基址打头的地址，
        // 基址后紧跟的尺寸段降一档（w1280/original→w780），
        // 其余尺寸已是生成处降过/意图尺寸，不动。
        String base = liteImageProxyBase();
        if (!base.isEmpty() && url.startsWith(base)) {
            String rest = url.substring(base.length());
            if (rest.startsWith("/w1280/"))
                return base + "/w780/" + rest.substring("/w1280/".length());
            if (rest.startsWith("/original/"))
                return base + "/w780/" + rest.substring("/original/".length());
        }
        return url;
    }
    static Object picModel(String raw) {
        if (raw != null) raw = liteTmdbUrl(raw.trim());
        if (TextUtils.isEmpty(raw)) return null;
        boolean cacheable = !raw.startsWith("data:") && raw.length() <= 2048;
        if (cacheable) {
            synchronized (PIC_MODEL_CACHE) {
                PicModelEntry hit = PIC_MODEL_CACHE.get(raw);
                if (hit != null) {
                    if (System.currentTimeMillis() - hit.at < PIC_MODEL_TTL_MS)
                        return hit.model;
                    PIC_MODEL_CACHE.remove(raw);
                }
            }
        }
        Object made = picModelUncached(raw);
        if (made != null && cacheable) {
            synchronized (PIC_MODEL_CACHE) {
                PIC_MODEL_CACHE.put(raw,
                        new PicModelEntry(made, System.currentTimeMillis()));
            }
        }
        return made;
    }

    private static Object picModelUncached(String raw) {
        String s = raw.trim();
        if (s.startsWith("data:")) return s;
        String url = s.split("@", 2)[0];
        if (TextUtils.isEmpty(url)) return null;
        Map<String, String> headers = new LinkedHashMap<>();
        String encoded = headerValue(s, "@Headers=");
        if (!TextUtils.isEmpty(encoded)) {
            try {
                JSONObject json = new JSONObject(URLDecoder.decode(encoded, "UTF-8"));
                Iterator<String> keys = json.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    headers.put(k, json.optString(k));
                }
            } catch (Throwable e) { logIgnored("picModelHeaders", e); }
        }
        putHeader(headers, "Cookie", headerValue(s, "@Cookie="));
        putHeader(headers, "User-Agent", headerValue(s, "@User-Agent="));
        putHeader(headers, "Referer", headerValue(s, "@Referer="));
        boolean hasReferer = false;
        for (String k : headers.keySet()) if (k.equalsIgnoreCase("Referer")) hasReferer = true;
        if (!hasReferer) putHeader(headers, "Referer", autoReferer(url));
        if (headers.isEmpty()) return url;
        LazyHeaders.Builder builder = new LazyHeaders.Builder();
        for (Map.Entry<String, String> e : headers.entrySet()) builder.setHeader(e.getKey(), e.getValue());
        return new GlideUrl(url, builder.build());
    }

    private static String headerValue(String s, String key) {
        int i = s.indexOf(key);
        if (i < 0) return null;
        String rest = s.substring(i + key.length());
        int at = rest.indexOf('@');
        return at >= 0 ? rest.substring(0, at) : rest;
    }

    private static void putHeader(Map<String, String> headers, String key, String value) {
        if (!TextUtils.isEmpty(key) && !TextUtils.isEmpty(value)) headers.put(key, value.trim());
    }

    /** 按域名补 Referer：豆瓣、腾讯、优酷这些图源都有防盗链（同现版 A）。 */
    private static String autoReferer(String url) {
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("doubanio.com") || lower.contains("douban.com")) return "https://movie.douban.com/";
        if (lower.contains("qpic.cn") || lower.contains("v.qq.com")) return "https://v.qq.com/";
        if (lower.contains("ykimg.com") || lower.contains("youku.com")) return "https://www.youku.com/";
        if (lower.contains("iqiyipic.com") || lower.contains("iqiyi.com")) return "https://www.iqiyi.com/";
        if (lower.contains("mgtv.com") || lower.contains("hunantv.com")) return "https://www.mgtv.com/";
        if (lower.contains("sohucs.com") || lower.contains("sohu.com")) return "https://tv.sohu.com/";
        if (lower.contains("sinaimg.cn") || lower.contains("weibo.com")) return "https://weibo.com/";
        if (lower.contains("126.net") || lower.contains("163.com")) return "https://music.163.com/";
        if (lower.contains("hdslb.com") || lower.contains("bilibili.com")) return "https://www.bilibili.com/";
        if (lower.contains("tmdb.org") || lower.contains("themoviedb.org")) return "https://www.themoviedb.org/";
        try {
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            if (!TextUtils.isEmpty(host)) {
                String scheme = uri.getScheme();
                return (TextUtils.isEmpty(scheme) ? "http" : scheme) + "://" + host + "/";
            }
        } catch (Throwable e) { logIgnored("autoReferer", e); }
        return null;
    }

    /**
     * 海报墙方向键严格按格移动：上/下同列 ±cols，左/右同行 ±1，
     * 不交给系统几何找焦点（海报高、下一行只露一半时系统会跳列/跳到
     * 导航分类，Koh 真机「只摁上下焦点跳别的地方」就是这个）。
     * 第一行上键、第一列左键走调用方给的原焦点链；其余边缘停原地。
     * nearEnd 在焦点接近尾部时回调（分页预加载），可为 null。
     * 返回 true 表示已处理，调用方不要再走默认分发。
     */
    static boolean moveGridFocus(RecyclerView rv, int cols, int count, int pos, int code,
                                 Runnable firstRowUp, Runnable firstColLeft, Runnable nearEnd) {
        if (count <= 0 || cols <= 0) return false;
        // 列表在后台被换短时焦点格下标可能越界：钳到末格继续移动，
        // 不返回 false 把方向键丢给系统几何找焦点（会跳导航）。
        if (pos < 0) pos = 0;
        if (pos >= count) pos = count - 1;
        int target;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (pos % cols == 0) {
                    if (firstColLeft != null) firstColLeft.run();
                    return true;
                }
                target = pos - 1;
                break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (pos % cols == cols - 1 || pos >= count - 1) return true;
                target = pos + 1;
                break;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (pos < cols) {
                    if (firstRowUp != null) firstRowUp.run();
                    return true;
                }
                target = pos - cols;
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (pos / cols >= (count - 1) / cols) {
                    // 已在最后一行：停原地，尾部下键触发下一页加载
                    if (nearEnd != null) nearEnd.run();
                    return true;
                }
                // 下一行不满、同列没格子时落下一行最近的格子（最后一个），不卡死
                target = Math.min(pos + cols, count - 1);
                break;
            default:
                return false;
        }
        focusGridItem(rv, target);
        if (nearEnd != null && target >= count - cols * 2) nearEnd.run();
        return true;
    }

    // 落焦代次/停靠前 descendantFocusability：重试链只认最新一次意图，
    // 停靠嵌套时恢复的是最初值，不把 FOCUS_BLOCK_DESCENDANTS 留成常态
    // （旧版落焦失败后焦点停在 RecyclerView 本身、子孙又被封死，
    // 方向键全被吞，海报墙彻底死掉只能杀进程）。
    private static final Map<RecyclerView, Integer> GRID_FOCUS_GEN =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<RecyclerView, Integer> GRID_PARK_OLD_DESC =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** 焦点落到指定格：已挂载直接落（RecyclerView 最小滚动跟随，不整页翻）；
     *  未挂载先滚到该格再落，多轮重试并验真；实在落不上目标格就落
     *  第一个可见格，绝不把焦点留在列表本身让方向键死掉。 */
    static void focusGridItem(RecyclerView rv, int pos) {
        focusGridItem(rv, pos, null);
    }

    /** 带守卫落焦：守卫变假（如落焦重试期间用户已按键移走焦点）
     *  立刻放弃，含第一次尝试与停靠，不抢已移走的焦点。 */
    static void focusGridItemGuarded(RecyclerView rv, int pos,
                                     BooleanSupplier guard) {
        focusGridItem(rv, pos, guard);
    }

    private static boolean guardOk(BooleanSupplier guard) {
        if (guard == null) return true;
        try { return guard.getAsBoolean(); } catch (Throwable e) { return false; }
    }

    private static void focusGridItem(RecyclerView rv, int pos,
                                      BooleanSupplier guard) {
        if (!guardOk(guard)) return;
        if (rv == null || rv.getAdapter() == null) return;
        int count = rv.getAdapter().getItemCount();
        if (count <= 0) return;
        final int target = Math.max(0, Math.min(pos, count - 1));
        final int gen;
        synchronized (GRID_FOCUS_GEN) {
            Integer g = GRID_FOCUS_GEN.get(rv);
            gen = (g == null ? 0 : g) + 1;
            GRID_FOCUS_GEN.put(rv, gen);
        }
        RecyclerView.ViewHolder vh = rv.findViewHolderForAdapterPosition(target);
        if (vh != null && vh.itemView.requestFocus()) {
            restoreGridDescendants(rv);
            return;
        }
        // 目标格未挂载：先把焦点交给 RecyclerView 本身再滚。直接
        // scrollToPosition 会回收当前焦点格，焦点丢失后系统找第一个
        // 可聚焦控件（首页导航闪一下）。停靠期间封死子孙焦点，焦点
        // 真停在列表本身（无视觉），落到目标格后再恢复。
        synchronized (GRID_PARK_OLD_DESC) {
            if (!GRID_PARK_OLD_DESC.containsKey(rv))
                GRID_PARK_OLD_DESC.put(rv, rv.getDescendantFocusability());
        }
        rv.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        rv.setFocusable(true);
        rv.setFocusableInTouchMode(false);
        rv.requestFocus();
        rv.scrollToPosition(target);
        attemptGridFocus(rv, target, gen, 0, guard);
    }

    /** 整表替换前停靠焦点：焦点格被 notifyDataSetChanged 回收时，
     *  系统会先把焦点甩到第一个可聚焦控件（首页导航闪一下），
     *  下一帧落焦代码才拉回海报。先把焦点交给列表本身（无视觉），
     *  换完表 focusGridItem 落回目标格时自动恢复子孙焦点。 */
    static void parkGridFocus(RecyclerView rv) {
        if (rv == null) return;
        synchronized (GRID_PARK_OLD_DESC) {
            if (!GRID_PARK_OLD_DESC.containsKey(rv))
                GRID_PARK_OLD_DESC.put(rv, rv.getDescendantFocusability());
        }
        rv.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        rv.setFocusable(true);
        rv.setFocusableInTouchMode(false);
        rv.requestFocus();
    }

    /** 停靠后无格可落（空表）时解除停靠，焦点由调用方另行安放。 */
    static void releaseGridPark(RecyclerView rv) {
        if (rv != null) restoreGridDescendants(rv);
    }

    /**
     * 整表刷新统一入口：先停靠焦点（焦点在表内或调用方要求时）再
     * notifyDataSetChanged，防焦点格被回收时系统把焦点甩到表外控件闪一下。
     * 刷完由调用方 focusGridItem/focusGridItemGuarded 按身份落回，
     * 落焦时自动解除停靠；无格可落时 releaseGridPark。
     */
    static void notifyGridDataSetChanged(RecyclerView rv, boolean parkFirst) {
        if (rv == null || rv.getAdapter() == null) return;
        if (parkFirst) parkGridFocus(rv);
        rv.getAdapter().notifyDataSetChanged();
    }

    private static void restoreGridDescendants(RecyclerView rv) {
        Integer old;
        synchronized (GRID_PARK_OLD_DESC) { old = GRID_PARK_OLD_DESC.remove(rv); }
        if (old != null) rv.setDescendantFocusability(old);
    }

    private static void attemptGridFocus(RecyclerView rv, int target, int gen,
                                         int attempt, BooleanSupplier guard) {
        Runnable step = () -> {
            // 每轮重试（含第一轮）先查守卫：期间用户按键移走焦点就放弃，
            // 解除停靠封锁，不把焦点抢回列表（搜索开搜落「全部」小窗口）。
            if (!guardOk(guard)) { restoreGridDescendants(rv); return; }
            synchronized (GRID_FOCUS_GEN) {
                Integer g = GRID_FOCUS_GEN.get(rv);
                if (g == null || g != gen) return; // 已有更新的落焦意图
            }
            // 期间用户已把焦点带到列表外（返回/切导航）：不抢回。
            View focused = rv.getRootView() == null ? null
                    : rv.getRootView().findFocus();
            if (attempt > 0 && focused != null && focused != rv
                    && !isDescendantOf(rv, focused)) {
                restoreGridDescendants(rv);
                return;
            }
            RecyclerView.ViewHolder vh =
                    rv.findViewHolderForAdapterPosition(target);
            if (vh != null) {
                restoreGridDescendants(rv);
                if (vh.itemView.requestFocus()) return;
            }
            if (attempt < 4) {
                // 布局/滚动还没跟上：再滚一次对齐目标后重试，间隔递增。
                rv.scrollToPosition(target);
                attemptGridFocus(rv, target, gen, attempt + 1, guard);
                return;
            }
            // 目标格始终挂不上（数据又变/行高异常）：落第一个可见格，
            // 方向键从那里继续能走，不死在列表本身。
            if (!guardOk(guard)) { restoreGridDescendants(rv); return; }
            restoreGridDescendants(rv);
            for (int i = 0; i < rv.getChildCount(); i++) {
                View child = rv.getChildAt(i);
                if (child.getVisibility() == View.VISIBLE
                        && child.isFocusable() && child.requestFocus()) return;
            }
            rv.requestFocus();
        };
        if (attempt == 0) rv.post(step);
        else rv.postDelayed(step, 50L * attempt);
    }

    private static boolean isDescendantOf(View parent, View child) {
        View v = child;
        while (v != null) {
            if (v == parent) return true;
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        return false;
    }

    /**
     * 列表统一调校（不改长相/焦点规则）：关条目动画、关边缘辉光与滚动条绘制、
     * 绑卡缓存与回收池放大到一屏量级，方向键连按/滚动时少建新 Holder、少绑卡。
     * 回收池只放大前几个 viewType；Holder 里留的是已解码小图，量级可控。
     */
    static void tune(RecyclerView rv) {
        if (rv == null) return;
        rv.setItemAnimator(null);
        rv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        rv.setVerticalScrollBarEnabled(false);
        rv.setHorizontalScrollBarEnabled(false);
        // 回收池格子带已解码图：64 位小堆封顶（绑卡缓存 12→8、
        // 每类回收格 16→10），大堆 64 位保留，32 位轻量档不变。
        rv.setItemViewCacheSize(lite32() ? 6 : smallHeap64() ? 8 : 12);
        RecyclerView.RecycledViewPool pool = rv.getRecycledViewPool();
        for (int t = 0; t < 4; t++)
            pool.setMaxRecycledViews(t,
                    lite32() ? 8 : smallHeap64() ? 10 : 16);
    }

    private static RecyclerView.RecycledViewPool sharedRowPool;

    /** 内层横排列表共享回收池：推荐/TMDB 每行新建内层 RV，
     *  不共享时每行 Holder 都从零建。 */
    static RecyclerView.RecycledViewPool sharedRowPool() {
        if (sharedRowPool == null) {
            sharedRowPool = new RecyclerView.RecycledViewPool();
            // 共享行池格子同样带图：64 位小堆 24→16，大堆保留。
            sharedRowPool.setMaxRecycledViews(0,
                    lite32() ? 12 : smallHeap64() ? 16 : 24);
        }
        return sharedRowPool;
    }

    /**
     * 海报加载统一入口：同图同尺寸重绑直接跳过（notifyDataSetChanged/焦点刷新
     * 会把可见海报整批重绑，旧写法每张都 Glide.clear+load 闪占位、查缓存解码）。
     * 加载失败清标记，下次重绑还能重试；空图清图清标记。
     */
    // 坏图负缓存：Glide+直连+Glide 三路都失败的地址 3 分钟内不再发请求。
    // 旧版失败清标记，每次滚动重绑都重打三路网络，坏封面整排拖慢滚动；
    // 3 分钟后自动重试（签名过期/网络抖动能自愈），容量有界。
    private static final long BAD_IMG_TTL_MS = 180_000L;
    private static final Map<String, Long> BAD_IMG =
            new LinkedHashMap<String, Long>(128, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, Long> e) { return size() > 256; }
            };

    private static boolean isBadImg(String raw) {
        if (raw == null) return false;
        synchronized (BAD_IMG) {
            Long at = BAD_IMG.get(raw);
            if (at == null) return false;
            if (System.currentTimeMillis() - at < BAD_IMG_TTL_MS) return true;
            BAD_IMG.remove(raw);
            return false;
        }
    }

    private static void markBadImg(String raw) {
        if (raw == null) return;
        synchronized (BAD_IMG) { BAD_IMG.put(raw, System.currentTimeMillis()); }
    }

    private static void clearBadImg(String raw) {
        if (raw == null) return;
        synchronized (BAD_IMG) { BAD_IMG.remove(raw); }
    }

    static void loadPoster(Activity act, android.widget.ImageView img, String raw,
                           int wPx, int hPx) {
        loadPoster(act, img, raw, wPx, hPx, PANEL);
    }

    /** placeholderColor=0 表示不设占位/错误图（保持各页原有加载长相）。 */
    static void loadPoster(Activity act, android.widget.ImageView img, String raw,
                           int wPx, int hPx, int placeholderColor) {
        loadPosterInternal(act, img, raw, imgDim(wPx), imgDim(hPx),
                placeholderColor, false);
    }

    /** 横幅竖海报/logo 的 Fit 版：同去重/负缓存，不裁切。旧版这些图
     *  每次 fillBanner 都裸发 Glide.into，onResume/轮播整横幅重刷。 */
    static void loadImageFit(Activity act, android.widget.ImageView img,
                             String raw, int wPx, int hPx) {
        loadImageFit(act, img, raw, wPx, hPx, PANEL);
    }

    /** placeholderColor=0 时不垫不透明块，露出下层柔底。 */
    static void loadImageFit(Activity act, android.widget.ImageView img,
                             String raw, int wPx, int hPx,
                             int placeholderColor) {
        loadPosterInternal(act, img, raw, imgDim(wPx), imgDim(hPx),
                placeholderColor, true);
    }

    private static void loadPosterInternal(Activity act,
            android.widget.ImageView img, String raw,
            int wPxIn, int hPxIn, int placeholderColor, boolean fit) {
        if (act == null || img == null) return;
        // 尺寸入口统一收口：调用方已按 imgDim 降过（loadPoster/
        // loadImageFit），这里只守卫 0/负尺寸不喂 Glide override。
        final int wPx = Math.max(1, wPxIn), hPx = Math.max(1, hPxIn);
        Object model = picModel(raw);
        if (model == null) {
            if (img.getTag() != null) {
                img.setTag(null);
                com.bumptech.glide.Glide.with(act).clear(img);
                img.setImageDrawable(null);
            }
            return;
        }
        String key = raw + "|" + wPx + "x" + hPx + (fit ? "|fit" : "");
        // 已出图的同图同尺寸先放行：坏图标记可能是别的尺寸/别的
        // 视图失败时记下的，不能把眼前已显示的好图清成占位块。
        Object tag0 = img.getTag();
        if (tag0 instanceof String && tag0.equals(key + "|ok")
                && img.getDrawable() != null) return;
        if (isBadImg(raw)) {
            if (!(key + "|bad").equals(img.getTag())) {
                img.setTag(key + "|bad");
                com.bumptech.glide.Glide.with(act).clear(img);
                img.setImageDrawable(placeholderColor != 0
                        ? new android.graphics.drawable.ColorDrawable(placeholderColor)
                        : null);
            }
            return;
        }
        // tag 带状态：ok=已出图，loading:<时刻>=在途。旧写法只记 key，
        // 占位图也算 drawable，重绑时直接跳过——请求若已被 Glide 因
        // 视图脱离/回收取消，占位蓝块就永远留着（历史海报墙全蓝即此，
        // 货架先绑先出图、海报墙后绑被取消后无人重试）。
        Object tag = tag0;
        if (tag instanceof String) {
            String t = (String) tag;
            if (t.equals(key + "|ok") && img.getDrawable() != null) return;
            if (t.startsWith(key + "|loading:")) {
                long since = 0;
                try { since = Long.parseLong(t.substring(key.length() + 9)); }
                catch (Throwable e) { logIgnored("posterLoadingTag", e); }
                if (System.currentTimeMillis() - since < 4000) return;
                // 在途超 4 秒还没出图：请求多半已死，往下重新发
            }
        }
        img.setTag(key + "|loading:" + System.currentTimeMillis());
        // 兜底重试：在途请求死了又没人重绑时，4 秒后自查一次重发，
        // 不让占位块永久挂着。tag 变了（已出图/已换图）就不动。
        img.postDelayed(() -> {
            Object now = img.getTag();
            if (now instanceof String
                    && ((String) now).startsWith(key + "|loading:")
                    && img.isShown() && !act.isFinishing() && !act.isDestroyed()) {
                img.setTag(null);
                loadPosterInternal(act, img, raw, wPx, hPx, placeholderColor, fit);
            }
        }, 4200);
        com.bumptech.glide.RequestBuilder<android.graphics.drawable.Drawable> req =
                com.bumptech.glide.Glide.with(act).load(model)
                .override(wPx, hPx)
                .dontAnimate()
                .diskCacheStrategy(
                        com.bumptech.glide.load.engine.DiskCacheStrategy.ALL);
        // 海报/封面墙用 RGB_565 解码省一半内存（192MB 堆星河封面墙
        // 爆满）；横幅/logo 的 fit 图保留全彩，渐变不色带。
        req = fit ? req.fitCenter()
                : req.centerCrop().format(
                        com.bumptech.glide.load.DecodeFormat.PREFER_RGB_565);
        if (placeholderColor != 0) {
            req = req.placeholder(
                            new android.graphics.drawable.ColorDrawable(placeholderColor))
                    .error(new android.graphics.drawable.ColorDrawable(placeholderColor));
        }
        req
                .listener(new com.bumptech.glide.request.RequestListener<
                        android.graphics.drawable.Drawable>() {
                    @Override public boolean onLoadFailed(
                            com.bumptech.glide.load.engine.GlideException e, Object m,
                            com.bumptech.glide.request.target.Target<
                                    android.graphics.drawable.Drawable> t,
                            boolean first) {
                      try {
                        Object curTag = img.getTag();
                        if (curTag instanceof String
                                && ((String) curTag).startsWith(key + "|")) {
                            img.setTag(null);
                            // Glide(catvod 客户端)失败不留蓝块等重绑：
                            // 立刻换直连再试（搜索/历史封面蓝块同此链）。
                            // 直连也失败才停，tag 已清、下次重绑还能重试。
                            if (!act.isFinishing() && !act.isDestroyed()
                                    && img.isShown())
                                loadDirectImageScaled(act, img, raw, wPx, hPx,
                                    () -> {
                                        // 三路全灭才记坏图；期间已换图不误伤新图
                                        Object t2 = img.getTag();
                                        if (t2 == null || (t2 instanceof String
                                                && ((String) t2).startsWith(key + "|"))) {
                                            markBadImg(raw);
                                            img.setTag(key + "|bad");
                                        }
                                    },
                                    () -> {
                                        // 直连出图回写 ok：旧版不回写，
                                        // 每次重绑又先打一轮注定失败的 Glide
                                        Object t2 = img.getTag();
                                        if (t2 == null || (t2 instanceof String
                                                && ((String) t2).startsWith(key + "|"))) {
                                            clearBadImg(raw);
                                            img.setTag(key + "|ok");
                                        }
                                    });
                        }
                      } catch (Throwable th) { logIgnored("posterOnLoadFailed", th); }
                        return false;
                    }
                    @Override public boolean onResourceReady(
                            android.graphics.drawable.Drawable r, Object m,
                            com.bumptech.glide.request.target.Target<
                                    android.graphics.drawable.Drawable> t,
                            com.bumptech.glide.load.DataSource src, boolean first) {
                        Object curTag = img.getTag();
                        if (curTag instanceof String
                                && ((String) curTag).startsWith(key + "|")) {
                            clearBadImg(raw);
                            img.setTag(key + "|ok");
                        }
                        return false;
                    }
                })
                .into(img);
    }

    // ---- TMDB 图片直连加载 ----
    // 真机实证：TMDB 资料（HttpURLConnection 直连）能到，图片走 Glide→
    // catvod OkHttp（自定义 DNS/代理规则/SSL 兼容）全灭——头图蓝空、
    // logo 不见、分集卡蓝空，资料却都在。原版 A 图片走 Coil+Ktor 直连、
    // TMDB API 也是自有直连客户端，不吃站源代理/DNS。这里照 A 口径：
    // 直连优先（与 API 同一条路），失败换图片代理再试，最后才落 Glide
    // （站源代理真需要时还有路）。失败清标记可重试，绝不永久占位。
    // 直连图内存缓存按堆封顶：32 位 4MB 不变；64 位取堆/16、
    // 封顶 8MB（堆>=128MB 保留 8MB，更小堆按比例收、64MB 堆
    // 4MB），下限 4MB 保横幅+logo 同屏。
    private static int directImgCacheBytes() {
        if (lite32()) return 4 * 1024 * 1024;
        long byHeap = Runtime.getRuntime().maxMemory() / 16;
        return (int) Math.max(4L * 1024 * 1024,
                Math.min(8L * 1024 * 1024, byHeap));
    }
    private static final android.util.LruCache<String, android.graphics.Bitmap>
            DIRECT_IMG_CACHE = new android.util.LruCache<String,
                    android.graphics.Bitmap>(directImgCacheBytes()) {
                @Override protected int sizeOf(String k,
                        android.graphics.Bitmap v) {
                    return v.getByteCount();
                }
            };
    /** 系统内存吃紧时主动吐缓存：直连图全清、Glide 按等级收缩，
     *  不等堆爆满在任意线程崩。主线程调用（onTrimMemory）。 */
    static void trimImageMemory(android.content.Context ctx, int level) {
        try { DIRECT_IMG_CACHE.evictAll(); } catch (Throwable e) { logIgnored("trimDirectCache", e); }
        try {
            com.bumptech.glide.Glide.get(ctx).trimMemory(level);
        } catch (Throwable e) { logIgnored("trimGlide", e); }
    }

    private static final java.util.concurrent.ExecutorService DIRECT_IMG_IO =
            java.util.concurrent.Executors.newFixedThreadPool(lite32() ? 2 : 4);
    // 直连加载的在途标记不能占 View 的普通 tag：样式二大字 logo 的
    // tag 是焦点身份 int[]，updateHero2 每次刷新都会重写它。旧写法
    // 把加载 key 写进 tag，刷新一覆盖，图回来时校验不过被直接丢弃，
    // 文字标题又因 hasLogo 被藏——左上大字整块消失（顶栏小 logo
    // 没焦点 tag 所以还在）。标记改存弱引用表，与焦点 tag 互不干扰。
    private static final Map<android.widget.ImageView, String> DIRECT_IMG_KEYS =
            java.util.Collections.synchronizedMap(
                    new java.util.WeakHashMap<>());

    /** 回调隔离：图片回调异常绝不许拖崩页面（首页出来后退嫌疑段）。 */
    private static void safeRun(Runnable r) {
        if (r == null) return;
        try { r.run(); } catch (Throwable e) { logIgnored("safeRun", e); }
    }

    /** 直连加载图片到 ImageView；onFail 在主线程回调（可为 null）。 */
    static void loadDirectImage(Activity act, android.widget.ImageView img,
                                String raw, int wPx, int hPx, Runnable onFail) {
        loadDirectImage(act, img, raw, wPx, hPx, onFail, null);
    }

    // 直连图落盘缓存：旧版只有 12MB 内存缓存，进程一杀横幅 w1280
    // 横图每次冷启动重新下载，字（本地数据）先画、图慢慢出来就是
    // 这条。原图字节落 cacheDir/direct_img（按地址哈希），下次冷
    // 启动读盘解码秒出；封顶约 64MB/300 个文件删最旧。
    private static Context directCtx;
    private static final java.util.Map<String,
            java.util.List<java.util.function.Consumer<Boolean>>>
            DIRECT_IN_FLIGHT = new java.util.HashMap<>();

    /** 登记在途下载：返回 true=本调用是下载者；false=已有同图在途，
     *  waiter 已挂上（可为 null，预取不挂），下载完带成败唤醒：
     *  成功重走入口吃缓存，失败直接落 Glide，不重复下同一张坏图。 */
    private static boolean directRegister(String key,
            java.util.function.Consumer<Boolean> waiter) {
        synchronized (DIRECT_IN_FLIGHT) {
            java.util.List<java.util.function.Consumer<Boolean>> waiters =
                    DIRECT_IN_FLIGHT.get(key);
            if (waiters != null) {
                if (waiter != null) waiters.add(waiter);
                return false;
            }
            DIRECT_IN_FLIGHT.put(key, new ArrayList<>());
            return true;
        }
    }

    private static void directDrain(String key, boolean ok) {
        java.util.List<java.util.function.Consumer<Boolean>> waiters;
        synchronized (DIRECT_IN_FLIGHT) {
            waiters = DIRECT_IN_FLIGHT.remove(key);
        }
        if (waiters == null) return;
        for (java.util.function.Consumer<Boolean> w : waiters) {
            try { w.accept(ok); } catch (Throwable e) {
                logIgnored("directDrain", e);
            }
        }
    }

    private static java.io.File directCacheFile(String url,
            Map<String, String> headers) {
        if (directCtx == null) return null;
        try {
            // 键带鉴权头（Cookie/Authorization）：同地址不同账号的图
            // 不串缓存；Referer/UA 不进键，预取（无头）与直连（自动
            // Referer）仍命中同一份落盘，预取不白预。
            StringBuilder material = new StringBuilder(url);
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey().equalsIgnoreCase("Cookie")
                            || e.getKey().equalsIgnoreCase("Authorization"))
                        material.append('\n').append(e.getKey().toLowerCase(
                                java.util.Locale.ROOT)).append('=')
                                .append(e.getValue());
                }
            }
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(material.toString().getBytes("UTF-8"));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b));
            return new java.io.File(new java.io.File(
                    directCtx.getCacheDir(), "direct_img"), hex + ".img");
        } catch (Throwable e) { return null; }
    }

    private static void directCacheTrim(java.io.File dir) {
        try {
            java.io.File[] files = dir == null ? null : dir.listFiles();
            if (files == null) return;
            java.util.Arrays.sort(files,
                    (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            long total = 0;
            for (java.io.File f : files) total += f.length();
            // 数量与总量都达标才停；剩余数要自己递减（files.length 不随删除变，
            // 旧写法 301 个文件会把整个缓存删光、<=300 时总量上限永不执行）
            int remain = files.length;
            for (java.io.File f : files) {
                if (remain <= 300 && total <= 64L * 1024 * 1024) break;
                total -= f.length();
                remain--;
                f.delete();
            }
        } catch (Throwable e) { logIgnored("directCacheTrim", e); }
    }

    /** 内存里已有这张图（同尺寸）：调用方不用垫底图、直接出。 */
    static boolean hasDirectCached(String raw, int wPx, int hPx) {
        if (TextUtils.isEmpty(raw)) return false;
        // 钥匙与预取/直连同口径：先降档再拼，32 位才查得到预取的那张
        String url = liteTmdbUrl(raw.trim().split("@", 2)[0]);
        android.graphics.Bitmap hit = DIRECT_IMG_CACHE.get(
                "direct|" + url + "|" + imgDim(wPx) + "x" + imgDim(hPx));
        return hit != null && !hit.isRecycled();
    }

    /** 预取直连图进内存+落盘（横幅下一张轮播图先备好，轮到秒出）。 */
    static void prefetchDirectImage(Context ctx, String raw, int wPx, int hPx) {
        if (ctx == null || TextUtils.isEmpty(raw)) return;
        final int fw = imgDim(wPx), fh = imgDim(hPx);
        wPx = fw; hPx = fh;
        if (directCtx == null) directCtx = ctx.getApplicationContext();
        String url = liteTmdbUrl(raw.trim().split("@", 2)[0]);
        String key = "direct|" + url + "|" + wPx + "x" + hPx;
        if (DIRECT_IMG_CACHE.get(key) != null) return;
        if (!directRegister(key, null)) return;
        DIRECT_IMG_IO.execute(() -> {
            boolean ok = false;
            try {
                android.graphics.Bitmap bmp =
                        fetchDirectBitmap(url, fw, fh, null);
                if (bmp == null && url.contains("/t/p/")) {
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("/t/p/((?:w\\d+|h\\d+|original)/[^?#]+)")
                            .matcher(url);
                    if (m.find()) {
                        String canonical = "https://image.tmdb.org/t/p/"
                                + m.group(1);
                        if (!canonical.equals(url))
                            bmp = fetchDirectBitmap(canonical, fw, fh, null);
                    }
                }
                if (bmp != null) {
                    DIRECT_IMG_CACHE.put(key, bmp);
                    ok = true;
                }
            } catch (Throwable e) {
                logIgnored("prefetchDirectImage", e);
            } finally {
                directDrain(key, ok);
            }
        });
    }

    static void loadDirectImage(Activity act, android.widget.ImageView img,
                                String raw, int wPx, int hPx, Runnable onFail,
                                Runnable onSuccess) {
        loadDirectImageScaled(act, img, raw, imgDim(wPx), imgDim(hPx),
                onFail, onSuccess);
    }

    private static void loadDirectImageScaled(Activity act,
            android.widget.ImageView img, String raw, int wPx, int hPx,
            Runnable onFail, Runnable onSuccess) {
        if (act == null || img == null || TextUtils.isEmpty(raw)) {
            safeRun(onFail);
            return;
        }
        if (directCtx == null) directCtx = act.getApplicationContext();
        // 直连也走降档（旧版裸用原地址：32 位直连下 w780/w1280 原图，
        // 且内存/落盘钥匙与预取的降档地址对不上，预取等于白预）
        String url = liteTmdbUrl(raw.trim().split("@", 2)[0]);
        String key = "direct|" + url + "|" + wPx + "x" + hPx;
        if (key.equals(DIRECT_IMG_KEYS.get(img))
                && img.getDrawable() != null) {
            safeRun(onSuccess);
            return;
        }
        DIRECT_IMG_KEYS.put(img, key);
        android.graphics.Bitmap hit = DIRECT_IMG_CACHE.get(key);
        if (hit != null && !hit.isRecycled()) {
            // 取消同视图垫底 Glide，防源图后到盖掉刮削图
            try { com.bumptech.glide.Glide.with(act).clear(img); }
            catch (Throwable e) { logIgnored("directCacheHitClear", e); }
            img.setImageBitmap(hit);
            safeRun(onSuccess);
            return;
        }
        // 在途去重（审计 42）：同图同尺寸已有视图/预取在下，本视图
        // 挂等待者不重复发请求；下载完回主线程重走入口吃内存缓存。
        // 等待期间视图已换图（key 变了）就不抢回。
        if (!directRegister(key, ok -> img.post(() -> {
            if (key.equals(DIRECT_IMG_KEYS.get(img))
                    && !act.isFinishing() && !act.isDestroyed()) {
                DIRECT_IMG_KEYS.remove(img);
                if (ok) loadDirectImageScaled(act, img, raw, wPx, hPx,
                        onFail, onSuccess);
                else directGlideFallback(act, img, raw, wPx, hPx, key,
                        onFail, onSuccess);
            }
        }))) return;
        // 站源封面防盗链头照 picModel 同口径带上（@Referer/@Cookie 等），
        // 没带就按域名自动补 Referer，直连不裸奔。
        Map<String, String> headers = new LinkedHashMap<>();
        String encoded = headerValue(raw.trim(), "@Headers=");
        if (!TextUtils.isEmpty(encoded)) {
            try {
                JSONObject json = new JSONObject(
                        URLDecoder.decode(encoded, "UTF-8"));
                Iterator<String> keys = json.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    headers.put(k, json.optString(k));
                }
            } catch (Throwable e) { logIgnored("directHeaders", e); }
        }
        putHeader(headers, "Cookie", headerValue(raw.trim(), "@Cookie="));
        putHeader(headers, "User-Agent",
                headerValue(raw.trim(), "@User-Agent="));
        putHeader(headers, "Referer", headerValue(raw.trim(), "@Referer="));
        boolean hasReferer = false;
        for (String k : headers.keySet())
            if (k.equalsIgnoreCase("Referer")) hasReferer = true;
        if (!hasReferer) putHeader(headers, "Referer", autoReferer(url));
        DIRECT_IMG_IO.execute(() -> {
          boolean ok = false;
          try {
            android.graphics.Bitmap bmp =
                    fetchDirectBitmap(url, wPx, hPx, headers);
            if (bmp == null) {
                // TMDB 图：填的图片代理死了就回官方图床，再不行换图片
                // 代理兜底（只作兜底，成功图与原图一致）。API 代理与
                // 图片代理是两套，接口通不代表图片代理通。
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("/t/p/((?:w\\d+|h\\d+|original)/[^?#]+)")
                        .matcher(url);
                if (m.find()) {
                    String canonical = "https://image.tmdb.org/t/p/"
                            + m.group(1);
                    if (!canonical.equals(url))
                        bmp = fetchDirectBitmap(canonical, wPx, hPx, null);
                    if (bmp == null) {
                        // 32 位代理兜底带目标宽：wsrv 先缩再下，
                        // 不把原图整张拉回来再采样（64 位保持原样）
                        String proxied = "https://wsrv.nl/?url="
                                + Uri.encode(canonical
                                        .replaceFirst("^https?://", ""))
                                + (lite32() ? "&w=" + Math.max(1, wPx) : "");
                        bmp = fetchDirectBitmap(proxied, wPx, hPx, null);
                    }
                }
            }
            // 先入内存缓存再唤醒等待者（finally 里 drain），
            // 等待者重走入口直接命中，不重复下载
            if (bmp != null) {
                DIRECT_IMG_CACHE.put(key, bmp);
                ok = true;
            }
            final android.graphics.Bitmap result = bmp;
            img.post(() -> { try {
                if (!key.equals(DIRECT_IMG_KEYS.get(img))) return; // 已换图，旧结果作废
                if (act.isFinishing() || act.isDestroyed()) return;
                if (result != null) {
                    DIRECT_IMG_CACHE.put(key, result);
                    try { com.bumptech.glide.Glide.with(act).clear(img); }
                    catch (Throwable e) { logIgnored("directResultClear", e); }
                    img.setImageBitmap(result);
                    safeRun(onSuccess);
                } else {
                    directGlideFallback(act, img, raw, wPx, hPx, key,
                            onFail, onSuccess);
                }
            } catch (Throwable e) { logIgnored("loadDirectImage.post", e); } });
        } catch (Throwable e) {
            logIgnored("loadDirectImage.io", e);
        } finally {
            directDrain(key, ok);
        } });
    }

    /** 直连+代理都失败：最后落 Glide（catvod 客户端）再试一次，
     *  仍失败清标记，下次重绑/重进还能重试，不永久蓝块。
     *  在途等待者失败时也走这里，不重复下载同一张坏图。 */
    private static void directGlideFallback(Activity act,
            android.widget.ImageView img, String raw, int wPx, int hPx,
            String key, Runnable onFail, Runnable onSuccess) {
        DIRECT_IMG_KEYS.remove(img);
        Object model = picModel(raw);
        if (model == null) { safeRun(onFail); return; }
        com.bumptech.glide.Glide.with(act).load(model)
                .override(Math.max(1, wPx), Math.max(1, hPx))
                .dontAnimate()
                .diskCacheStrategy(com.bumptech.glide.load.engine
                        .DiskCacheStrategy.ALL)
                .listener(new com.bumptech.glide.request
                        .RequestListener<Drawable>() {
                    @Override public boolean onLoadFailed(
                            com.bumptech.glide.load.engine
                                    .GlideException e, Object m,
                            com.bumptech.glide.request.target
                                    .Target<Drawable> t,
                            boolean first) {
                        String cur = DIRECT_IMG_KEYS.get(img);
                        if (cur == null || cur.equals(key))
                            safeRun(onFail);
                        return false;
                    }
                    @Override public boolean onResourceReady(
                            Drawable r, Object m,
                            com.bumptech.glide.request.target
                                    .Target<Drawable> t,
                            com.bumptech.glide.load.DataSource src,
                            boolean first) {
                        String cur = DIRECT_IMG_KEYS.get(img);
                        if (cur == null || cur.equals(key))
                            safeRun(onSuccess);
                        return false;
                    }
                })
                .into(img);
    }

    private static android.graphics.Bitmap decodeSampled(byte[] bytes,
            int wPx, int hPx) {
        android.graphics.BitmapFactory.Options bounds =
                new android.graphics.BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeByteArray(
                bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        int tw = Math.max(1, wPx), th = Math.max(1, hPx);
        // 按目标像素量采样：旧写法宽高都够才采样，右小卡 720x280
        // 打 w1280 横图整张 1280x720 解码，横幅+右卡+logo 一批
        // 大图同时进内存，低内存电视首页出来就被系统杀。解码像素
        // 封顶目标框倍数：32 位 1 倍不变，64 位大堆 2 倍保留、
        // 小堆收 1.5 倍（采样档位不变时不糊，临界大图少占一截）。
        float pixelFactor = lite32() ? 1f : smallHeap64() ? 1.5f : 2f;
        while ((long) (bounds.outWidth / sample)
                * (bounds.outHeight / sample)
                > (long) (tw * (long) th * pixelFactor))
            sample *= 2;
        android.graphics.BitmapFactory.Options opts =
                new android.graphics.BitmapFactory.Options();
        opts.inSampleSize = sample;
        if (lite32())
            opts.inPreferredConfig = android.graphics.Bitmap.Config.RGB_565;
        return android.graphics.BitmapFactory.decodeByteArray(
                bytes, 0, bytes.length, opts);
    }

    private static android.graphics.Bitmap fetchDirectBitmap(String url,
            int wPx, int hPx, Map<String, String> headers) {
        // 落盘缓存先行：冷启动读盘解码，不等网络（字图一起出）
        java.io.File cache = directCacheFile(url, headers);
        if (cache != null && cache.isFile() && cache.length() > 6L * 1024 * 1024) cache.delete();
        // 落盘过期（审计 42）：30 天没被用过的图删掉重下，不把
        // 旧图/已换图地址的字节永久留着；常用图命中时 touch 续期。
        if (cache != null && cache.isFile()
                && System.currentTimeMillis() - cache.lastModified()
                        > 30L * 24 * 60 * 60 * 1000)
            cache.delete();
        if (cache != null && cache.isFile() && cache.length() > 0) {
            try {
                byte[] bytes = new byte[(int) cache.length()];
                try (java.io.FileInputStream in =
                        new java.io.FileInputStream(cache)) {
                    int off = 0, n;
                    while (off < bytes.length
                            && (n = in.read(bytes, off, bytes.length - off)) > 0)
                        off += n;
                }
                android.graphics.Bitmap bmp = decodeSampled(bytes, wPx, hPx);
                if (bmp != null) {
                    cache.setLastModified(System.currentTimeMillis());
                    return bmp;
                }
                cache.delete(); // 坏缓存删掉走网络，不毒化
            } catch (Throwable e) { logIgnored("directDiskRead", e); }
        }
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection)
                    new java.net.URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("User-Agent", "Yingshiche/1.0");
            conn.setRequestProperty("Accept", "image/*");
            if (headers != null)
                for (Map.Entry<String, String> e : headers.entrySet())
                    conn.setRequestProperty(e.getKey(), e.getValue());
            if (conn.getResponseCode() != 200) return null;
            byte[] bytes;
            try (java.io.InputStream in = conn.getInputStream();
                 java.io.ByteArrayOutputStream out =
                         new java.io.ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > 6 * 1024 * 1024) return null;
                }
                bytes = out.toByteArray();
            }
            android.graphics.Bitmap bmp = decodeSampled(bytes, wPx, hPx);
            if (bmp != null && cache != null) {
                try {
                    if (cache.getParentFile() != null)
                        cache.getParentFile().mkdirs();
                    java.io.File tmp = new java.io.File(
                            cache.getPath() + "." + System.nanoTime() + ".tmp");
                    try {
                        try (java.io.FileOutputStream out =
                                new java.io.FileOutputStream(tmp)) {
                            out.write(bytes);
                        }
                        if (!tmp.renameTo(cache)) {
                            cache.delete();
                            tmp.renameTo(cache);
                        }
                    } finally {
                        if (tmp.exists()) tmp.delete();
                    }
                    directCacheTrim(cache.getParentFile());
                } catch (Throwable e) { logIgnored("directDiskWrite", e); }
            }
            return bmp;
        } catch (Throwable e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** U6 书法挑尾字标（Koh 选定，照现版 A CustomNavigation 参数描）：
     *  衬线斜体 Fei 白 / Play 浅蓝 #8EC9E8，25sp；下划线 104×12dp，
     *  金色 #F5A623 左粗右细一挑上扬，青色 #35C4DC 副线托右半。宽 120dp 防尾字被切。 */
    static View wordmark(Context c) { return wordmark(c, 1f); }

    /** 字标按倍数真画（关于页大字标用），不靠缩放小图溢出被剪。 */
    static View wordmark(Context c, float scale) {
        return new View(c) {
            private final android.graphics.Paint paint =
                    new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            private final android.graphics.Path sub = new android.graphics.Path();
            private final android.graphics.Path main = new android.graphics.Path();
            private float feiW = -1f;
            private float drawnTextPx = -1f;
            private int drawnH = -1;
            @Override protected void onMeasure(int wSpec, int hSpec) {
                setMeasuredDimension(dp(getContext(), 136 * scale),
                        dp(getContext(), 40 * scale));
            }
            @Override protected void onDraw(android.graphics.Canvas canvas) {
                Context ctx = getContext();
                ensureThemeOptions();
                // 字标 25sp：Paint.setTextSize 单位是像素，须 sp 值
                // 乘字体档再乘密度换像素（旧 dp(25) 不跟字体大小档，
                // 设置里改大字体字标纹丝不动、与同排文字脱节）
                float textPx = dp(ctx, 25 * scale * fontScaleFactor);
                if (feiW < 0 || textPx != drawnTextPx
                        || getHeight() != drawnH) {
                    drawnTextPx = textPx;
                    drawnH = getHeight();
                    paint.setTypeface(android.graphics.Typeface.create(
                            android.graphics.Typeface.SERIF,
                            android.graphics.Typeface.BOLD_ITALIC));
                    paint.setTextSize(textPx);
                    feiW = paint.measureText("影视");
                    float w = dp(ctx, 104 * scale), h = dp(ctx, 12 * scale);
                    float top = getHeight() - h;
                    sub.reset();
                    sub.moveTo(w * 0.42f, top + h * 0.82f);
                    sub.quadTo(w * 0.72f, top + h * 0.95f, w * 0.98f, top + h * 0.30f);
                    main.reset();
                    main.moveTo(w * 0.01f, top + h * 0.55f);
                    main.quadTo(w * 0.45f, top + h * 0.92f, w * 1.0f, top + h * 0.05f);
                    main.quadTo(w * 0.48f, top + h * 0.62f, w * 0.02f, top + h * 0.88f);
                    main.close();
                }
                float baseline = dp(ctx, 27 * scale);
                // 影视车艺术字：逐字错落上扬 + 渐变填充 + 深描边 + 投影，
                // “车”金色收尾，与下方金挑线呼应（照 Yingshiche 字标气质加工）
                String[] glyphs = {"影", "视", "车"};
                float[] lifts = {0f, -0.06f, -0.13f};
                float[] rots = {-3f, -1.5f, 2f};
                float gx = dp(ctx, 2 * scale);
                paint.setLetterSpacing(0.04f);
                for (int i = 0; i < glyphs.length; i++) {
                    float gw = paint.measureText(glyphs[i]);
                    float gy = baseline + lifts[i] * textPx;
                    canvas.save();
                    canvas.rotate(rots[i], gx + gw / 2f, gy);
                    paint.setStyle(android.graphics.Paint.Style.STROKE);
                    paint.setStrokeWidth(textPx * 0.10f);
                    paint.setStrokeJoin(android.graphics.Paint.Join.ROUND);
                    paint.setShader(null);
                    paint.setColor(0xCC0B1E33);
                    paint.setShadowLayer(textPx * 0.08f, 0, textPx * 0.05f, 0x99000000);
                    canvas.drawText(glyphs[i], gx, gy, paint);
                    paint.setStyle(android.graphics.Paint.Style.FILL);
                    paint.setShadowLayer(0, 0, 0, 0);
                    int top = i == 2 ? 0xFFFFE3A3 : 0xFFFFFFFF;
                    int bottom = i == 2 ? 0xFFF5A623 : 0xFF8EC9E8;
                    paint.setShader(new android.graphics.LinearGradient(
                            gx, gy - textPx, gx, gy + textPx * 0.15f,
                            top, bottom, android.graphics.Shader.TileMode.CLAMP));
                    canvas.drawText(glyphs[i], gx, gy, paint);
                    canvas.restore();
                    gx += gw + textPx * 0.10f;
                }
                paint.setShader(null);
                paint.setLetterSpacing(0f);
                float h = dp(ctx, 12 * scale);
                paint.setColor(0xFF35C4DC);
                paint.setStyle(android.graphics.Paint.Style.STROKE);
                paint.setStrokeWidth(h * 0.14f);
                paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
                canvas.drawPath(sub, paint);
                paint.setColor(0xFFF5A623);
                paint.setStyle(android.graphics.Paint.Style.FILL);
                canvas.drawPath(main, paint);
            }
        };
    }


    /** 全页统一视觉边距（dp）：胶囊右缘、海报图右缘、分类行右端都对齐到距屏边 28dp。
     *  海报卡自带 6dp 外边距，网格容器需反向 -6dp 外扩（见各页 plp/glp），
     *  这样卡图边缘 = 28dp，与顶部胶囊右缘同线（几何实测：1280 设计宽下
     *  右缘 x=1252dp；旧版胶囊 28 / 海报 34 / 分类末项 38 三条线不齐）。 */
    static final int EDGE_DP = 28;
    static final int CARD_MARGIN_DP = 6;

    // 首页布局档位（照原版 A ThemeState.HomeLayoutStyle，键 themeConfig.homeLayout）
    static final int HOME_POSTER_WALL = 0;   // 现行海报墙：6 列竖卡，无横幅
    // 1 = 奇异果大横幅（HOME_LAYOUT_NAMES 下标，无代码按常量引用）
    static final int HOME_TENCENT = 2;       // 腾讯风格：横幅 + 5 列横卡
    static final int HOME_EMBY = 3;          // Emby影院：横幅 + 5 列横卡
    private static final String[] HOME_LAYOUT_NAMES = {
            "POSTER_WALL", "QIYIGUO_BANNER", "TENCENT_HOME", "EMBY_CINEMA"};

    /** 读首页布局档位：优先原版 A 的 themeConfig JSON（homeLayout 字段），
     *  其次原生键 native_home_layout（同名字符串或序号），都没有回海报墙。 */
    static int homeLayout() {
        try {
            String cfg = com.orhanobut.hawk.Hawk.get("themeConfig", "");
            if (cfg != null && !cfg.trim().isEmpty()) {
                String v = new JSONObject(cfg).optString("homeLayout", "");
                for (int i = 0; i < HOME_LAYOUT_NAMES.length; i++) {
                    if (HOME_LAYOUT_NAMES[i].equalsIgnoreCase(v.trim())) return i;
                }
            }
            String v = com.orhanobut.hawk.Hawk.get("native_home_layout", "");
            if (v != null) {
                for (int i = 0; i < HOME_LAYOUT_NAMES.length; i++) {
                    if (HOME_LAYOUT_NAMES[i].equalsIgnoreCase(v.trim())) return i;
                }
                int n = Integer.parseInt(v.trim());
                if (n >= 0 && n < HOME_LAYOUT_NAMES.length) return n;
            }
        } catch (Throwable e) { logIgnored("homeLayout", e); }
        return HOME_POSTER_WALL;
    }

    // ------------------------------------------------------------ 站源 action 条目
    // 照原版 A MobileActionHandler 分发：action 是 JSON 弹交互框（input/multiInput/
    // menu/select/msgbox/browser），是普通字符串调爬虫 action（type3 走
    // Spider.action，其余走 HTTP ac=action）；返回 JSON 的 toast/actionId 再分发
    // __keep__/__detail__/__self_search__/__refresh__/__copy__/下一层弹窗。
    // 原生无二维码库：qrcode 字段以文本呈现，initAction 轮询照常跑，
    // 扫码登录完成仍能被轮询结果推进。旋转验证码（captcha）只提交字段不做手势。

    private static final java.util.Set<String> ACTION_APIS = new java.util.HashSet<>(
            java.util.Arrays.asList("csp_Introduce", "csp_Config", "csp_Push"));

    static boolean isActionItem(com.github.tvbox.osc.bean.Movie.Video v, String sourceKey) {
        if (v == null) return false;
        if (!TextUtils.isEmpty(v.action)) return true;
        // tag 写法不一（action / folder,action / Action）：分词认，别只认整串相等，
        // 否则开关类条目被当普通影片进详情、详情又空，看着就是点不动。
        if (v.tag != null) {
            for (String t : v.tag.toLowerCase(java.util.Locale.ROOT).split("[^a-z]+")) {
                if ("action".equals(t)) return true;
            }
        }
        // 无 tag/action 的开关伪条目（如「盘搜开关: 已关闭 / 点击开启盘搜」）：
        // 名字带开关、备注写点击的，按 action 执行源内切换，不进详情。
        if (v.name != null && v.name.contains("\u5f00\u5173")
                && v.note != null && stripTags(v.note).contains("\u70b9\u51fb")) return true;
        try {
            com.github.tvbox.osc.bean.SourceBean bean =
                    com.github.tvbox.osc.api.ApiConfig.get().getSource(sourceKey);
            return bean != null && ACTION_APIS.contains(bean.getApi());
        } catch (Throwable e) { return false; }
    }

    /** 执行 action 条目。onRefresh 供 __refresh__ 回调（可为 null）；returnFocus 弹窗关后回焦。 */
    static void handleAction(Activity act, com.github.tvbox.osc.bean.Movie.Video v,
                             String sourceKey, Runnable onRefresh, View returnFocus) {
        if (act == null || v == null) return;
        String action = !TextUtils.isEmpty(v.action) ? v.action : v.id;
        if (TextUtils.isEmpty(action)) return;
        JSONObject config = parseJsonObject(action);
        if (config != null) {
            presentAction(act, config, sourceKey, onRefresh, returnFocus);
            return;
        }
        submitAction(act, action, null, sourceKey, onRefresh, returnFocus, v.id);
    }

    private static JSONObject parseJsonObject(String s) {
        if (s == null) return null;
        try {
            JSONObject o = new JSONObject(s.trim());
            return o;
        } catch (Throwable e) { return null; }
    }

    private static void toast(Activity act, String msg) {
        if (msg == null || msg.trim().isEmpty()) return;
        act.runOnUiThread(() -> Toast.makeText(act, msg, Toast.LENGTH_SHORT).show());
    }

    private static void submitAction(Activity act, String action, String value,
                                     String sourceKey, Runnable onRefresh, View returnFocus,
                                     String fallbackDetailId) {
        if (TextUtils.isEmpty(action)) return;
        // 进按源分队与同源详情/播放串行，不再裸线程直调爬虫
        com.github.tvbox.osc.bean.SourceBean actionBean =
                com.github.tvbox.osc.api.ApiConfig.get().getSource(sourceKey);
        com.github.tvbox.osc.viewmodel.SourceViewModel.submitSpiderTask(actionBean, () -> {
            String result;
            try {
                result = callAction(sourceKey, action, value);
            } catch (Throwable e) {
                toast(act, "调用失败：" + (e.getMessage() == null ? "" : e.getMessage()));
                return;
            }
            boolean empty = result == null || result.trim().isEmpty()
                    || (parseJsonObject(result) != null && parseJsonObject(result).length() == 0);
            if (empty && !TextUtils.isEmpty(fallbackDetailId) && isActionSource(sourceKey)) {
                // 照 A：动作源空回包时补调 detailContent 触发源内逻辑
                try {
                    com.github.tvbox.osc.bean.SourceBean bean =
                            com.github.tvbox.osc.api.ApiConfig.get().getSource(sourceKey);
                    if (bean != null) com.github.tvbox.osc.api.ApiConfig.get().getCSP(bean)
                            .detailContent(java.util.Collections.singletonList(fallbackDetailId));
                } catch (Throwable e) { logIgnored("actionDetailFallback", e); }
                // detailContent 触发的开关切换同样要清缓存刷新，不然状态不变
                act.runOnUiThread(() -> refreshAfterAction(sourceKey, onRefresh));
                return;
            }
            if (empty) {
                // 空回包也可能已在源内切换状态（如盘搜开关）：清缓存刷新列表，
                // 旧版直接吞掉，点完毫无反应看着像点不动。
                act.runOnUiThread(() -> refreshAfterAction(sourceKey, onRefresh));
                return;
            }
            act.runOnUiThread(() -> handleActionResult(act, result, sourceKey, onRefresh, returnFocus));
        });
    }

    private static boolean isActionSource(String sourceKey) {
        try {
            com.github.tvbox.osc.bean.SourceBean bean =
                    com.github.tvbox.osc.api.ApiConfig.get().getSource(sourceKey);
            return bean != null && ACTION_APIS.contains(bean.getApi());
        } catch (Throwable e) { return false; }
    }

    private static String callAction(String sourceKey, String action, String value) throws Exception {
        com.github.tvbox.osc.bean.SourceBean source =
                com.github.tvbox.osc.api.ApiConfig.get().getSource(sourceKey);
        if (source == null) return "";
        if (source.getType() == 3) {
            // 照 A：type3 源只传 action 字符串（value 不下传，A 同此行为）
            com.github.catvod.crawler.Spider spider =
                    com.github.tvbox.osc.api.ApiConfig.get().getCSP(source);
            String r = spider == null ? null : spider.action(action);
            return r == null ? "" : r;
        }
        android.net.Uri.Builder b = android.net.Uri.parse(source.getApi()).buildUpon()
                .appendQueryParameter("ac", "action")
                .appendQueryParameter("action", action);
        if (!TextUtils.isEmpty(value)) b.appendQueryParameter("value", value);
        if (!TextUtils.isEmpty(source.getExt())) b.appendQueryParameter("extend", source.getExt());
        String r = com.github.catvod.net.OkHttp.string(b.build().toString());
        return r == null ? "" : r;
    }

    /** action 执行后刷新：先清该源分类/列表缓存再回调，不然刷新吃 5 分钟
     *  列表缓存、开关状态还是旧的，点完跟没点一样。 */
    private static void refreshAfterAction(String sourceKey, Runnable onRefresh) {
        try {
            com.github.tvbox.osc.viewmodel.SourceViewModel.clearSortCache(sourceKey);
        } catch (Throwable e) { logIgnored("actionClearCache", e); }
        if (onRefresh != null) onRefresh.run();
    }

    private static void handleActionResult(Activity act, String result, String sourceKey,
                                           Runnable onRefresh, View returnFocus) {
        if (result == null || result.trim().isEmpty()) {
            refreshAfterAction(sourceKey, onRefresh);
            return;
        }
        JSONObject json = parseJsonObject(result);
        if (json == null) {
            toast(act, result);
            refreshAfterAction(sourceKey, onRefresh);
            return;
        }
        String toastText = json.optString("toast", "");
        if (!toastText.isEmpty()) toast(act, toastText);
        JSONObject actionMap = null;
        Object data = json.opt("action");
        if (data instanceof JSONObject) actionMap = (JSONObject) data;
        else if (data instanceof String) actionMap = parseJsonObject((String) data);
        else if (json.has("type") || json.has("actionId")) actionMap = json;
        if (actionMap == null) {
            // 只有 toast（如「已开启」）也刷新列表，开关状态跟着变
            if (!toastText.isEmpty()) refreshAfterAction(sourceKey, onRefresh);
            return;
        }
        String actionId = actionMap.optString("actionId", "");
        switch (actionId) {
            case "__keep__": {
                String msg = actionMap.optString("msg", "");
                if (!msg.isEmpty()) {
                    JSONObject cfg = new JSONObject();
                    try {
                        cfg.put("type", "input").put("title", "消息")
                                .put("msg", msg).put("button", 1);
                    } catch (Throwable e) { logIgnored("actionKeepMsg", e); }
                    presentAction(act, cfg, sourceKey, onRefresh, returnFocus);
                }
                break;
            }
            case "__detail__": {
                String ids = actionMap.optString("ids", "");
                if (!ids.isEmpty()) {
                    String skey = actionMap.optString("skey", "");
                    Intent it = detailIntent(act,
                            skey.isEmpty() ? sourceKey : skey, ids,
                            actionMap.optString("name", ""), actionMap.optString("pic", ""));
                    act.startActivity(it);
                }
                break;
            }
            case "__self_search__": {
                String keyword = actionMap.optString("tid", "");
                if (!keyword.isEmpty()) {
                    String skey = actionMap.optString("skey", "");
                    Intent it = new Intent(act, SearchActivity.class);
                    it.putExtra("keyword", keyword);
                    // skey 非空即限定单源搜（照 A restrictSourceKey）
                    if (!skey.isEmpty()) it.putExtra("sourceKey", skey);
                    act.startActivity(it);
                }
                break;
            }
            case "__refresh__":
                refreshAfterAction(sourceKey, onRefresh);
                break;
            case "__copy__":
                // 电视版不走剪贴板，直接显示内容
                toast(act, actionMap.optString("text", ""));
                break;
            default:
                if (actionMap.has("type")) {
                    presentAction(act, actionMap, sourceKey, onRefresh, returnFocus);
                }
                break;
        }
    }

    private static void presentAction(Activity act, JSONObject config, String sourceKey,
                                      Runnable onRefresh, View returnFocus) {
        String type = config.optString("type", "input");
        if (type.isEmpty()) type = "input";
        if ("browser".equals(type)) {
            String url = config.optString("url", "");
            if (url.isEmpty()) { toast(act, "URL 为空"); return; }
            // 电视版不打开浏览器，地址直接显示
            toast(act, url);
            return;
        }
        final String fType = type;
        AlertDialog.Builder builder = new AlertDialog.Builder(act);
        String title = config.optString("title", "");
        builder.setTitle(title.isEmpty() ? "输入" : title);
        android.widget.LinearLayout box = new android.widget.LinearLayout(act);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = dp(act, 20);
        box.setPadding(pad, dp(act, 8), pad, 0);
        String msg = config.optString("msg", "");
        if ("msgbox".equals(fType) && msg.isEmpty()) {
            msg = config.optString("htmlMsg", "").replaceAll("<[^>]*>", "");
        }
        if (!msg.isEmpty()) {
            TextView tv = text(act, msg, SP_BODY, MUTED);
            box.addView(tv);
        }
        String imageUrl = config.optString("imageUrl", "");
        if (!imageUrl.isEmpty()) {
            android.widget.ImageView img = new android.widget.ImageView(act);
            img.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
            int h = Math.max(120, Math.min(300, config.optInt("imageHeight", 200)));
            android.widget.LinearLayout.LayoutParams ilp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(act, h));
            ilp.topMargin = dp(act, 10);
            box.addView(img, ilp);
            Object model = picModel(imageUrl);
            if (model != null) com.bumptech.glide.Glide.with(act).load(model)
                    .override(imgDim(960), imgDim(dp(act, h))).fitCenter().into(img);
        }
        String qrcode = config.optString("qrcode", "");
        if (!qrcode.isEmpty()) {
            TextView tv = text(act, "二维码内容：" + qrcode, SP_BODY_S, TEXT);
            android.widget.LinearLayout.LayoutParams qlp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            qlp.topMargin = dp(act, 10);
            box.addView(tv, qlp);
        }
        final java.util.List<android.widget.EditText> edits = new ArrayList<>();
        final java.util.List<String> editIds = new ArrayList<>();
        final java.util.List<String> menuActions = new ArrayList<>();
        final java.util.List<String> selectActions = new ArrayList<>();
        final boolean[] selectChecked;
        if ("menu".equals(fType)) {
            org.json.JSONArray options = config.optJSONArray("option");
            java.util.List<String> names = new ArrayList<>();
            if (options != null) {
                for (int i = 0; i < options.length(); i++) {
                    Object o = options.opt(i);
                    if (o instanceof JSONObject) {
                        names.add(((JSONObject) o).optString("name", ""));
                        menuActions.add(((JSONObject) o).optString("action", ""));
                    } else if (o != null) {
                        String t = String.valueOf(o);
                        int dollar = t.indexOf('$');
                        if (dollar >= 0) {
                            names.add(t.substring(0, dollar));
                            menuActions.add(t.substring(dollar + 1));
                        } else { names.add(t); menuActions.add(t); }
                    }
                }
            }
            builder.setItems(names.toArray(new CharSequence[0]), (d, which) -> {
                if (which >= 0 && which < menuActions.size()
                        && !menuActions.get(which).isEmpty()) {
                    submitAction(act, menuActions.get(which), null,
                            sourceKey, onRefresh, returnFocus, null);
                }
            });
            selectChecked = new boolean[0];
        } else if ("select".equals(fType)) {
            org.json.JSONArray options = config.optJSONArray("option");
            java.util.List<String> names = new ArrayList<>();
            java.util.List<Boolean> checked = new ArrayList<>();
            if (options != null) {
                for (int i = 0; i < options.length(); i++) {
                    Object o = options.opt(i);
                    if (o instanceof JSONObject) {
                        names.add(((JSONObject) o).optString("name", ""));
                        selectActions.add(((JSONObject) o).optString("action", ""));
                        checked.add(((JSONObject) o).optBoolean("selected", false));
                    } else if (o != null) {
                        String t = String.valueOf(o);
                        int dollar = t.indexOf('$');
                        if (dollar >= 0) {
                            names.add(t.substring(0, dollar));
                            selectActions.add(t.substring(dollar + 1));
                        } else { names.add(t); selectActions.add(t); }
                        checked.add(false);
                    }
                }
            }
            selectChecked = new boolean[checked.size()];
            for (int i = 0; i < checked.size(); i++) selectChecked[i] = checked.get(i);
            builder.setMultiChoiceItems(names.toArray(new CharSequence[0]), selectChecked,
                    (d, which, isChecked) -> selectChecked[which] = isChecked);
            builder.setPositiveButton("确定", (d, which) -> {
                String actionId = config.optString("actionId", "");
                if (actionId.isEmpty()) return;
                org.json.JSONArray selected = new org.json.JSONArray();
                for (int i = 0; i < selectActions.size(); i++) {
                    if (i < selectChecked.length && selectChecked[i]
                            && !selectActions.get(i).isEmpty()) {
                        selected.put(selectActions.get(i));
                    }
                }
                JSONObject value = new JSONObject();
                try { value.put("selected", selected); } catch (Throwable e) { logIgnored("actionSelectValue", e); }
                submitAction(act, actionId, value.toString(),
                        sourceKey, onRefresh, returnFocus, null);
            });
        } else if ("multiInput".equals(fType) || "multiInputX".equals(fType)) {
            selectChecked = new boolean[0];
            org.json.JSONArray inputs = config.optJSONArray("input");
            if (inputs != null) {
                for (int i = 0; i < inputs.length(); i++) {
                    JSONObject in = inputs.optJSONObject(i);
                    if (in == null) continue;
                    String id = in.optString("id", "");
                    android.widget.EditText et = new android.widget.EditText(act);
                    et.setHint(in.optString("tip", in.optString("name", "请输入")));
                    et.setText(in.optString("value", ""));
                    et.setSingleLine(true);
                    box.addView(et);
                    edits.add(et);
                    editIds.add(id);
                }
            }
            builder.setPositiveButton("确定", (d, which) -> {
                String actionId = config.optString("actionId", "");
                if (actionId.isEmpty()) return;
                JSONObject value = new JSONObject();
                for (int i = 0; i < edits.size(); i++) {
                    try {
                        value.put(editIds.get(i), edits.get(i).getText().toString());
                    } catch (Throwable e) { logIgnored("actionMultiValue", e); }
                }
                submitAction(act, actionId, value.toString(),
                        sourceKey, onRefresh, returnFocus, null);
            });
        } else if ("msgbox".equals(fType)) {
            selectChecked = new boolean[0];
            builder.setPositiveButton("确定", (d, which) -> {
                String actionId = config.optString("actionId", "");
                if (!actionId.isEmpty()) {
                    submitAction(act, actionId, null, sourceKey, onRefresh, returnFocus, null);
                }
            });
        } else {
            // input（默认）：button=1 只展示消息不输入；4 带清空
            selectChecked = new boolean[0];
            int button = config.optInt("button", 2);
            if (button != 1) {
                android.widget.EditText et = new android.widget.EditText(act);
                String tip = config.optString("tip", "");
                et.setHint(tip.isEmpty() ? "请输入" : tip);
                et.setText(config.optString("value", ""));
                boolean longText = "long_text".equals(config.optString("msgType", ""));
                et.setSingleLine(!longText);
                if (longText) et.setMaxLines(5);
                box.addView(et);
                edits.add(et);
                editIds.add(config.optString("id", "value"));
                if (button == 4) {
                    builder.setNeutralButton("清空", (d, which) -> et.setText(""));
                }
                builder.setPositiveButton("确定", (d, which) -> {
                    String actionId = config.optString("actionId", "");
                    if (actionId.isEmpty()) return;
                    JSONObject value = new JSONObject();
                    String id = editIds.get(0);
                    try {
                        value.put(id.isEmpty() ? "value" : id, et.getText().toString());
                    } catch (Throwable e) { logIgnored("actionInputValue", e); }
                    submitAction(act, actionId, value.toString(),
                            sourceKey, onRefresh, returnFocus, null);
                });
            }
        }
        if (box.getChildCount() > 0 && !"menu".equals(fType) && !"select".equals(fType)) {
            android.widget.ScrollView scroll = new android.widget.ScrollView(act);
            scroll.addView(box);
            builder.setView(scroll);
        }
        builder.setNegativeButton("取消", (d, which) -> {
            String cancel = config.optString("cancelAction", "");
            if (!cancel.isEmpty()) {
                new Thread(() -> {
                    try { callAction(sourceKey, cancel, config.optString("cancelValue", "")); }
                    catch (Throwable e) { logIgnored("actionCancel", e); }
                }, "vod-action-cancel").start();
            }
        });
        AlertDialog dialog = builder.create();
        dialog.setOnDismissListener(d -> {
            if (returnFocus != null) returnFocus.post(returnFocus::requestFocus);
        });
        dialog.show();
        // 扫码/登录类：打开即跑 initAction，结果回来替换当前弹窗（照 A startPolling）
        String initAction = config.optString("initAction", "");
        if (!initAction.isEmpty()) {
            new Thread(() -> {
                String result;
                try {
                    result = callAction(sourceKey, initAction,
                            config.optString("initValue", ""));
                } catch (Throwable e) {
                    toast(act, "轮询失败：" + (e.getMessage() == null ? "" : e.getMessage()));
                    return;
                }
                act.runOnUiThread(() -> {
                    if (!dialog.isShowing()) return;
                    dialog.dismiss();
                    handleActionResult(act, result, sourceKey, onRefresh, returnFocus);
                });
            }, "vod-action-poll").start();
        }
    }

    static TextView text(Context c, String t, float sp, int color) {
        TextView tv = new TextView(c);
        tv.setText(t);
        tv.setTextSize(sp(c, sp));
        tv.setTextColor(color);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        return tv;
    }
}
