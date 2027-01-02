package com.feiplay.nativeui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.icu.util.ChineseCalendar;
import android.os.SystemClock;
import android.view.View;

import com.orhanobut.hawk.Hawk;

import java.io.InputStream;
import java.util.Calendar;

/**
 * 电视版节日启动页：本地日历引擎（公历 + 农历 + 节气窗口），不联网。
 * 平时保持原启动视频；节日窗口内显示本动态图，遥控任意键跳过。
 * 每节日专属满屏元素 + 机器人原形象配饰，与手机端同标准。
 * 原 Logo / 原图标不动，机器人用原形象图。
 */
public final class YscFestivalSplash {
    private YscFestivalSplash() {}

    public enum Kind { NEW_YEAR, XIAONIAN, CHUXI, SPRING, LANTERN, QINGMING, MAY_DAY,
        DRAGON_BOAT, QIXI, MID_AUTUMN, NATIONAL, CHONGYANG, WINTER, CHRISTMAS }

    public static final class Theme {
        public final Kind kind; public final String name, greeting, subtitle, badge;
        public final int primary, secondary, glow;
        Theme(Kind k, String n, String g, String s, int p, int sec, int gl, String b) {
            kind = k; name = n; greeting = g; subtitle = s;
            primary = p; secondary = sec; glow = gl; badge = b;
        }
    }

    private static final String KEY_ENABLED = "festival_splash_enabled";
    private static final String KEY_LAST_FULL = "festival_splash_last_full_date";

    public static boolean enabled() {
        try { Boolean b = Hawk.get(KEY_ENABLED, true); return b == null || b; }
        catch (Throwable t) { return true; }
    }
    public static void setEnabled(boolean on) {
        try { Hawk.put(KEY_ENABLED, on); } catch (Throwable ignored) {}
    }
    /** 同日只完整播放一次；之后仍显示节日页但缩短。 */
    public static boolean claimFullToday() {
        String key = todayKey();
        try {
            String last = Hawk.get(KEY_LAST_FULL, "");
            if (key.equals(last)) return false;
            Hawk.put(KEY_LAST_FULL, key);
        } catch (Throwable ignored) {}
        return true;
    }
    private static String todayKey() {
        Calendar now = Calendar.getInstance();
        return String.format("%04d-%02d-%02d", now.get(Calendar.YEAR),
                now.get(Calendar.MONTH) + 1, now.get(Calendar.DAY_OF_MONTH));
    }

    public static Theme theme(Kind kind) {
        switch (kind) {
            case SPRING: return new Theme(kind, "春节", "新春快乐", "福灯高挂，好片开场", 0xFFE53935, 0xFFFFC107, 0xFFFFD54F, "福");
            case MID_AUTUMN: return new Theme(kind, "中秋", "中秋团圆", "月圆人圆，好片相伴", 0xFF3949AB, 0xFFFFD54F, 0xFFFFECB3, "月");
            case LANTERN: return new Theme(kind, "元宵", "元宵喜乐", "花灯如昼，团圆开场", 0xFFD81B60, 0xFFFFB300, 0xFFFFF59D, "灯");
            case DRAGON_BOAT: return new Theme(kind, "端午", "端午安康", "粽香传情，好片相伴", 0xFF00897B, 0xFFAED581, 0xFFE6EE9C, "粽");
            case QIXI: return new Theme(kind, "七夕", "七夕快乐", "星河有约，好片相逢", 0xFF7B1FA2, 0xFFF48FB1, 0xFFF8BBD0, "星");
            case NATIONAL: return new Theme(kind, "国庆", "国庆快乐", "山河锦绣，好片开场", 0xFFC62828, 0xFFFFCA28, 0xFFFFE082, "庆");
            case NEW_YEAR: return new Theme(kind, "元旦", "新年快乐", "新岁启程，好片开场", 0xFF1565C0, 0xFF80DEEA, 0xFFB3E5FC, "新");
            case CHRISTMAS: return new Theme(kind, "圣诞", "圣诞快乐", "暖灯初上，好片相伴", 0xFF2E7D32, 0xFFE53935, 0xFFFFF9C4, "铃");
            case QINGMING: return new Theme(kind, "清明", "清明时节", "春和景明，静享好片", 0xFF558B2F, 0xFFAED581, 0xFFDCEDC8, "春");
            case WINTER: return new Theme(kind, "冬至", "冬至安康", "暖意渐长，好片相伴", 0xFF455A64, 0xFFFFAB91, 0xFFFFE0B2, "暖");
            case XIAONIAN: return new Theme(kind, "小年", "小年快乐", "糖瓜粘甜，年味渐浓", 0xFFD84315, 0xFFFFB300, 0xFFFFE082, "糖");
            case CHUXI: return new Theme(kind, "除夕", "除夕团圆", "守岁迎春，好片相伴", 0xFFB71C1C, 0xFFFFC107, 0xFFFFD54F, "守");
            case MAY_DAY: return new Theme(kind, "五一", "五一快乐", "致敬劳动，乐享假期", 0xFFEF6C00, 0xFFFFCA28, 0xFFFFE082, "劳");
            case CHONGYANG: default:
                return new Theme(kind, "重阳", "重阳安康", "登高望远，菊香满庭", 0xFF6A1B9A, 0xFFFFB300, 0xFFFFF59D, "菊");
        }
    }

    public static String[] previewNames() {
        Kind[] kinds = Kind.values();
        String[] names = new String[kinds.length];
        for (int i = 0; i < kinds.length; i++) names[i] = theme(kinds[i]).name + "启动页";
        return names;
    }

    /** 窗口优先级：春节 > 中秋 > 元宵/端午/七夕 > 国庆 > 元旦/圣诞 > 节气（与手机端一致）。 */
    public static Theme today() {
        Calendar now = Calendar.getInstance();
        int m = now.get(Calendar.MONTH) + 1, d = now.get(Calendar.DAY_OF_MONTH);
        int[] lunar = lunarMonthDay(now);
        if (lunar != null) {
            int lm = lunar[0], ld = lunar[1]; boolean leap = lunar[2] == 1;
            Calendar tomorrow = Calendar.getInstance();
            tomorrow.setTimeInMillis(now.getTimeInMillis());
            tomorrow.add(Calendar.DAY_OF_MONTH, 1);
            int[] tm = lunarMonthDay(tomorrow);
            if (!leap && lm == 12 && tm != null && tm[0] == 1 && tm[1] == 1) return theme(Kind.CHUXI);
            if (!leap && lm == 12 && ld == 23) return theme(Kind.XIAONIAN);
            if (!leap && lm == 1 && ld <= 7) return theme(Kind.SPRING);
            if (!leap && lm == 8 && ld >= 13 && ld <= 17) return theme(Kind.MID_AUTUMN);
            if (!leap && lm == 1 && ld >= 14 && ld <= 16) return theme(Kind.LANTERN);
            if (!leap && lm == 5 && ld >= 4 && ld <= 6) return theme(Kind.DRAGON_BOAT);
            if (!leap && lm == 7 && ld >= 6 && ld <= 8) return theme(Kind.QIXI);
            if (!leap && lm == 9 && ld >= 8 && ld <= 10) return theme(Kind.CHONGYANG);
        }
        if (m == 10 && d >= 1 && d <= 7) return theme(Kind.NATIONAL);
        if ((m == 12 && d == 31) || (m == 1 && d <= 2)) return theme(Kind.NEW_YEAR);
        if (m == 12 && d >= 24 && d <= 26) return theme(Kind.CHRISTMAS);
        if (m == 4 && d >= 4 && d <= 6) return theme(Kind.QINGMING);
        if (m == 12 && d >= 21 && d <= 23) return theme(Kind.WINTER);
        if (m == 5 && d >= 1 && d <= 3) return theme(Kind.MAY_DAY);
        return null;
    }

    /**
     * 全软件背景图：与节日启动页同节日、同窗口、同开关。
     * 开关开且在节日窗口内用对应节日纯背景（无字无 Logo、已压暗），
     * 非节日用平时默认背景；开关关返回 null，各页恢复原主题背景。
     * 平时启动视频不受影响（启动页不走这里）。
     */
    public static String backgroundAsset() {
        if (!enabled()) return null;
        Theme t = null;
        try { t = today(); } catch (Throwable ignored) {}
        if (t == null) return "festival_bg/00-default.jpg";
        switch (t.kind) {
            case NEW_YEAR: return "festival_bg/01-yuandan.jpg";
            case XIAONIAN: return "festival_bg/02-xiaonian.jpg";
            case CHUXI: return "festival_bg/03-chuxi.jpg";
            case SPRING: return "festival_bg/04-chunjie.jpg";
            case LANTERN: return "festival_bg/05-yuanxiao.jpg";
            case QINGMING: return "festival_bg/06-qingming.jpg";
            case MAY_DAY: return "festival_bg/07-wuyi.jpg";
            case DRAGON_BOAT: return "festival_bg/08-duanwu.jpg";
            case QIXI: return "festival_bg/09-qixi.jpg";
            case MID_AUTUMN: return "festival_bg/10-zhongqiu.jpg";
            case NATIONAL: return "festival_bg/11-guoqing.jpg";
            case CHONGYANG: return "festival_bg/12-chongyang.jpg";
            case WINTER: return "festival_bg/13-dongzhi.jpg";
            case CHRISTMAS: default: return "festival_bg/14-shengdan.jpg";
        }
    }

    private static Bitmap bgCache;
    private static String bgCacheName;

    /** 背景图降采样解码并全进程缓存一张：32 位弱机不反复解 1920 图。 */
    public static synchronized Bitmap backgroundBitmap(Context c, String asset) {
        if (c == null || asset == null) return null;
        if (asset.equals(bgCacheName) && bgCache != null && !bgCache.isRecycled())
            return bgCache;
        try (InputStream in = c.getAssets().open(asset)) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = 2;
            Bitmap bmp = BitmapFactory.decodeStream(in, null, o);
            if (bmp != null) { bgCache = bmp; bgCacheName = asset; }
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int[] lunarMonthDay(Calendar now) {
        try {
            ChineseCalendar c = new ChineseCalendar();
            c.setTimeInMillis(now.getTimeInMillis());
            int month = c.get(ChineseCalendar.MONTH) + 1;
            int day = c.get(ChineseCalendar.DAY_OF_MONTH);
            int leap = c.get(ChineseCalendar.IS_LEAP_MONTH) == 1 ? 1 : 0;
            if (month >= 1 && month <= 12 && day >= 1 && day <= 30)
                return new int[]{month, day, leap};
        } catch (Throwable ignored) {}
        return null;
    }

    /** 节日动态图 View：本地 Canvas 绘制，动画自驱动。 */
    public static final class SplashView extends View {
        private final Theme theme;
        private final long durationMs;
        private final boolean preview;
        private final long start = SystemClock.uptimeMillis();
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Bitmap logo, robot, assetImage;

        public SplashView(Context c, Theme theme, long durationMs, boolean preview) {
            super(c);
            this.theme = theme; this.durationMs = durationMs; this.preview = preview;
            try {
                int id = c.getResources().getIdentifier("ic_launcher", "mipmap", c.getPackageName());
                if (id != 0) logo = BitmapFactory.decodeResource(c.getResources(), id);
            } catch (Throwable ignored) {}
            try {
                int id = c.getResources().getIdentifier("ysc_robot", "drawable", c.getPackageName());
                if (id != 0) robot = BitmapFactory.decodeResource(c.getResources(), id);
            } catch (Throwable ignored) {}
            // 望舒素材包整图：本地 assets 打包，不联网。整图已含原 Logo、
            // 「影视车」大字、「打造一站式观影体验」、祥云、节日专属元素、
            // 机器人吉祥物与节日徽章；缺失时回退下方 Canvas 版。
            try (InputStream in = c.getAssets().open(assetName(theme.kind))) {
                assetImage = BitmapFactory.decodeStream(in);
            } catch (Throwable ignored) {}
        }

        private static int alpha(int color, float a) {
            return Color.argb((int) (255 * Math.max(0f, Math.min(1f, a))),
                    Color.red(color), Color.green(color), Color.blue(color));
        }
        private static int darken(int color, float f) {
            return Color.rgb((int) (Color.red(color) * f), (int) (Color.green(color) * f),
                    (int) (Color.blue(color) * f));
        }
        private static float hash(int i) {
            int x = i * 1103515245 + 12345; x ^= x >>> 13; x *= 1274126177;
            return ((x >>> 8) & 0xFFFF) / 65535f;
        }

        private static String assetName(Kind kind) {
            switch (kind) {
                case NEW_YEAR: return "festival_splash/01-yuandan.jpg";
                case XIAONIAN: return "festival_splash/02-xiaonian.jpg";
                case CHUXI: return "festival_splash/03-chuxi.jpg";
                case SPRING: return "festival_splash/04-chunjie.jpg";
                case LANTERN: return "festival_splash/05-yuanxiao.jpg";
                case QINGMING: return "festival_splash/06-qingming.jpg";
                case MAY_DAY: return "festival_splash/07-wuyi.jpg";
                case DRAGON_BOAT: return "festival_splash/08-duanwu.jpg";
                case QIXI: return "festival_splash/09-qixi.jpg";
                case MID_AUTUMN: return "festival_splash/10-zhongqiu.jpg";
                case NATIONAL: return "festival_splash/11-guoqing.jpg";
                case CHONGYANG: return "festival_splash/12-chongyang.jpg";
                case WINTER: return "festival_splash/13-dongzhi.jpg";
                case CHRISTMAS: default: return "festival_splash/14-shengdan.jpg";
            }
        }

        /** 素材包整图 + 轻粒子层（TV 降档）+ 真实进度/跳过提示。 */
        private void drawAssetSplash(Canvas cv, float w, float h, float t, float enter, float s) {
            int srcW = assetImage.getWidth();
            int srcH = Math.max(1, (int) (assetImage.getHeight() * 0.935f));
            float zoom = 1f + 0.03f * enter;
            float scale = Math.max(w / srcW, h / srcH) * zoom;
            float dstW = srcW * scale, dstH = srcH * scale;
            float left = (w - dstW) / 2f, top = (h - dstH) / 2f;
            p.setShader(null);
            p.setStyle(Paint.Style.FILL);
            p.setAlpha((int) (255 * enter));
            cv.drawBitmap(assetImage, new Rect(0, 0, srcW, srcH),
                    new RectF(left, top, left + dstW, top + dstH), p);
            p.setAlpha(255);
            float phase = (t / 6f) % 1f;
            // 轻粒子：清明细雨、冬至/圣诞雪花、七夕星点、烟花节绽放、其余金粒缓升
            if (theme.kind == Kind.QINGMING) {
                p.setStrokeWidth(2f * s); p.setStrokeCap(Paint.Cap.ROUND);
                for (int i = 0; i < 36; i++) {
                    float x = hash(i * 3 + 1) * w;
                    float y = ((hash(i * 3 + 2) + phase * 1.3f) % 1f) * h;
                    p.setColor(alpha(0xFFDCEFE2, 0.38f * enter));
                    cv.drawLine(x, y, x - 8 * s, y + 34 * s, p);
                }
            } else if (theme.kind == Kind.WINTER || theme.kind == Kind.CHRISTMAS) {
                for (int i = 0; i < 36; i++) {
                    float x = hash(i * 3 + 1) * w
                            + (float) Math.sin(phase * Math.PI * 2 + i) * 18 * s;
                    float y = ((hash(i * 3 + 2) + phase * 0.5f) % 1f) * h;
                    p.setColor(alpha(Color.WHITE, 0.72f * enter));
                    cv.drawCircle(x, y, (2.4f + i % 4) * s, p);
                }
            } else if (theme.kind == Kind.QIXI) {
                for (int i = 0; i < 36; i++) {
                    float tw = 0.35f + 0.65f * (0.5f + 0.5f
                            * (float) Math.sin(phase * Math.PI * 6 + i));
                    p.setColor(alpha(0xFFFFD7EC, 0.75f * tw * enter));
                    cv.drawCircle(hash(i * 3 + 1) * w, hash(i * 3 + 2) * h * 0.72f,
                            (2.2f + i % 3) * s, p);
                }
            } else if (theme.kind == Kind.NEW_YEAR || theme.kind == Kind.CHUXI
                    || theme.kind == Kind.SPRING || theme.kind == Kind.NATIONAL) {
                float[][] centers = {{0.16f, 0.16f}, {0.84f, 0.13f}, {0.68f, 0.30f}};
                for (int ci = 0; ci < centers.length; ci++) {
                    float local = (phase * 2f + ci * 0.37f) % 1f;
                    float radius = Math.min(w, h) * (0.035f + local * 0.13f);
                    for (int i = 0; i < 16; i++) {
                        double a = i / 16.0 * Math.PI * 2;
                        p.setColor(alpha(i % 3 == 0 ? 0xFFFFD54F : 0xFFFFF3C4,
                                (1f - local) * 0.85f * enter));
                        cv.drawCircle(w * centers[ci][0] + (float) Math.cos(a) * radius,
                                h * centers[ci][1] + (float) Math.sin(a) * radius, 2.8f * s, p);
                    }
                }
                for (int i = 0; i < 20; i++) {
                    float y = h * (1f - ((hash(i * 3 + 2) + phase * 0.45f) % 1f));
                    p.setColor(alpha(0xFFFFD54F, 0.55f * enter));
                    cv.drawCircle(hash(i * 3 + 1) * w, y, (2f + i % 3) * s, p);
                }
            } else {
                for (int i = 0; i < 32; i++) {
                    float drift = (hash(i * 3 + 2) + phase * 0.45f) % 1f;
                    float y = h * (1f - drift);
                    float x = hash(i * 3 + 1) * w
                            + (float) Math.sin(phase * Math.PI * 2 + i) * 12 * s;
                    p.setColor(alpha(0xFFFFD54F,
                            (0.25f + 0.55f * (1f - Math.abs(drift - 0.5f) * 2f)) * enter));
                    cv.drawCircle(x, y, (2f + i % 3) * s, p);
                }
            }
            // 真实进度条 + 遥控跳过提示（整图示意进度已裁掉，不双份）
            float progress = preview ? 1f
                    : Math.min(1f, (SystemClock.uptimeMillis() - start) / (float) durationMs);
            float px = w * 0.06f, pw = w * 0.88f, py = h * 0.955f;
            p.setStyle(Paint.Style.FILL);
            p.setColor(alpha(Color.WHITE, 0.22f));
            cv.drawRoundRect(new RectF(px, py, px + pw, py + 6 * s), 3 * s, 3 * s, p);
            p.setShader(new LinearGradient(px, 0, px + pw, 0,
                    theme.primary, theme.secondary, Shader.TileMode.CLAMP));
            cv.drawRoundRect(new RectF(px, py, px + pw * progress, py + 6 * s), 3 * s, 3 * s, p);
            p.setShader(null);
            p.setColor(alpha(theme.glow, enter));
            cv.drawCircle(px + pw * progress, py + 3 * s, 7 * s, p);
            p.setTextAlign(Paint.Align.LEFT);
            p.setTypeface(Typeface.DEFAULT);
            p.setTextSize(24 * s);
            p.setColor(alpha(0xFFC9D6EA, 0.92f * enter));
            cv.drawText(preview ? "预览中 · 按任意键返回" : "遥控按任意键跳过",
                    px, py - 22 * s, p);
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float t = (SystemClock.uptimeMillis() - start) / 1000f;
            float enter = Math.min(1f, t / 0.55f);
            float s = h / 1080f;
            if (assetImage != null) {
                drawAssetSplash(cv, w, h, t, enter, s);
                postInvalidateDelayed(33);
                return;
            }
            // 背景：主题深色渐变 + 暗角
            p.setShader(new LinearGradient(0, 0, 0, h,
                    darken(theme.primary, 0.42f), 0xFF060A18, Shader.TileMode.CLAMP));
            p.setStyle(Paint.Style.FILL);
            cv.drawRect(0, 0, w, h, p);
            p.setShader(null);
            drawStars(cv, w, h, t, enter);
            drawSceneBack(cv, w, h, t, enter, s);
            // 中央原 Logo + 精致双环光晕（与手机同标准）
            float cx = w * 0.5f, cy = h * 0.36f;
            drawHalo(cv, cx, cy, h * 0.27f, t, enter, s);
            if (logo != null) {
                float ls = h * 0.34f * (0.92f + 0.08f * enter);
                p.setAlpha((int) (255 * enter));
                cv.drawBitmap(logo, null,
                        new RectF(cx - ls / 2, cy - ls / 2, cx + ls / 2, cy + ls / 2), p);
                p.setAlpha(255);
            }
            drawSceneFront(cv, w, h, t, enter, s);
            // 文案：问候 + 徽字 + 分隔线 + 副文案
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setColor(alpha(Color.WHITE, enter));
            p.setTextSize(66 * s);
            p.setShadowLayer(18 * s, 0, 0, alpha(theme.glow, 0.85f * enter));
            float titleW = p.measureText(theme.greeting);
            cv.drawText(theme.greeting, cx, h * 0.685f, p);
            p.clearShadowLayer();
            float badge = 52 * s;
            float bx = cx + titleW / 2 + 18 * s, by = h * 0.685f - 58 * s;
            p.setColor(alpha(theme.primary, enter));
            cv.drawRoundRect(new RectF(bx, by, bx + badge, by + badge), 14 * s, 14 * s, p);
            p.setColor(alpha(Color.WHITE, enter));
            p.setTextSize(34 * s);
            cv.drawText(theme.badge, bx + badge / 2, by + badge * 0.72f, p);
            // 菱形分隔线
            float dy = h * 0.72f;
            p.setStrokeWidth(2.5f * s); p.setStyle(Paint.Style.STROKE);
            p.setColor(alpha(theme.secondary, 0.8f * enter));
            cv.drawLine(cx - 150 * s, dy, cx - 22 * s, dy, p);
            cv.drawLine(cx + 22 * s, dy, cx + 150 * s, dy, p);
            p.setStyle(Paint.Style.FILL);
            Path dia = new Path();
            dia.moveTo(cx, dy - 10 * s); dia.lineTo(cx + 14 * s, dy);
            dia.lineTo(cx, dy + 10 * s); dia.lineTo(cx - 14 * s, dy); dia.close();
            cv.drawPath(dia, p);
            p.setTypeface(Typeface.DEFAULT);
            p.setTextSize(31 * s);
            p.setColor(alpha(0xFFE8EEF7, 0.92f * enter));
            cv.drawText(theme.subtitle, cx, h * 0.775f, p);
            drawRobot(cv, w, h, t, enter, s);
            // 进度条 + 遥控跳过提示
            float progress = preview ? 1f
                    : Math.min(1f, (SystemClock.uptimeMillis() - start) / (float) durationMs);
            float px = w * 0.06f, pw = w * 0.88f, py = h * 0.955f;
            p.setColor(alpha(Color.WHITE, 0.22f));
            cv.drawRoundRect(new RectF(px, py, px + pw, py + 6 * s), 3 * s, 3 * s, p);
            p.setShader(new LinearGradient(px, 0, px + pw, 0,
                    theme.primary, theme.secondary, Shader.TileMode.CLAMP));
            cv.drawRoundRect(new RectF(px, py, px + pw * progress, py + 6 * s), 3 * s, 3 * s, p);
            p.setShader(null);
            p.setColor(alpha(theme.glow, enter));
            cv.drawCircle(px + pw * progress, py + 3 * s, 7 * s, p);
            p.setTextAlign(Paint.Align.LEFT);
            p.setTextSize(24 * s);
            p.setColor(alpha(0xFFC9D6EA, 0.9f * enter));
            cv.drawText(preview ? "预览中 · 按任意键返回" : "遥控按任意键跳过",
                    px, py - 22 * s, p);
            postInvalidateDelayed(33);
        }

        private void drawStars(Canvas cv, float w, float h, float t, float enter) {
            p.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 90; i++) {
                float x = hash(i * 3 + 1) * w;
                float y = hash(i * 3 + 2) * h;
                float tw = 0.35f + 0.65f * (0.5f + 0.5f * (float) Math.sin(t * 1.6 + i));
                p.setColor(alpha(i % 5 == 0 ? theme.glow : Color.WHITE, 0.55f * tw * enter));
                cv.drawCircle(x, y, (1.6f + hash(i) * 2.6f) * (h / 1080f), p);
            }
            // 上升微粒
            for (int i = 0; i < 26; i++) {
                float x = hash(i * 7 + 3) * w;
                float y = h - ((hash(i * 7 + 4) * h + t * (26 + hash(i) * 40) * (h / 1080f)) % h);
                p.setColor(alpha(theme.secondary, 0.5f * enter));
                cv.drawCircle(x, y, 3.2f * (h / 1080f), p);
            }
        }

        private void drawHalo(Canvas cv, float cx, float cy, float r, float t, float enter, float s) {
            p.setStyle(Paint.Style.FILL);
            for (int i = 4; i >= 1; i--) {
                p.setColor(alpha(theme.primary, 0.05f * enter));
                cv.drawCircle(cx, cy, r * (0.72f + i * 0.16f), p);
            }
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(3 * s);
            p.setColor(alpha(theme.secondary, 0.85f * enter));
            cv.drawCircle(cx, cy, r, p);
            p.setStrokeWidth(1.8f * s);
            p.setColor(alpha(theme.glow, 0.55f * enter));
            cv.drawCircle(cx, cy, r * 1.09f, p);
            // 双环刻度
            for (int i = 0; i < 72; i++) {
                double a = i * Math.PI / 36 + t * 0.12;
                float r1 = r * 1.09f, r2 = r * (i % 6 == 0 ? 1.17f : 1.13f);
                p.setColor(alpha(theme.secondary, (i % 6 == 0 ? 0.9f : 0.45f) * enter));
                cv.drawLine(cx + (float) Math.cos(a) * r1, cy + (float) Math.sin(a) * r1,
                        cx + (float) Math.cos(a) * r2, cy + (float) Math.sin(a) * r2, p);
            }
            // 轨道光点拖尾
            p.setStyle(Paint.Style.FILL);
            for (int k = 0; k < 3; k++) {
                double base = t * (0.55 + k * 0.22) + k * 2.1;
                for (int j = 0; j < 7; j++) {
                    double a = base - j * 0.055;
                    float rr = r * (1.0f + k * 0.09f);
                    p.setColor(alpha(k == 1 ? theme.glow : theme.secondary,
                            (0.95f - j * 0.13f) * enter));
                    cv.drawCircle(cx + (float) Math.cos(a) * rr, cy + (float) Math.sin(a) * rr,
                            (6 - j * 0.65f) * s, p);
                }
            }
        }

        private void firework(Canvas cv, float cx, float cy, float r, int color,
                              float t, float enter, float s, float seed) {
            float phase = (t * 0.45f + seed) % 1f;
            float rr = r * (0.35f + 0.65f * phase);
            float a = (1f - phase) * enter;
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3 * s);
            for (int i = 0; i < 24; i++) {
                double ang = i * Math.PI / 12;
                float x1 = cx + (float) Math.cos(ang) * rr * 0.55f;
                float y1 = cy + (float) Math.sin(ang) * rr * 0.55f
                        + phase * phase * 30 * s;
                float x2 = cx + (float) Math.cos(ang) * rr;
                float y2 = cy + (float) Math.sin(ang) * rr + phase * phase * 30 * s;
                p.setColor(alpha(color, a));
                cv.drawLine(x1, y1, x2, y2, p);
            }
            p.setStyle(Paint.Style.FILL);
            p.setColor(alpha(Color.WHITE, a));
            cv.drawCircle(cx, cy + phase * phase * 30 * s, 5 * s, p);
        }

        private void lantern(Canvas cv, float cx, float top, float lw, float lh,
                             String ch, float t, float enter, float s, float swaySeed) {
            float sway = (float) Math.sin(t * 1.3 + swaySeed) * 10 * s;
            cx += sway;
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2.5f * s);
            p.setColor(alpha(theme.secondary, 0.9f * enter));
            cv.drawLine(cx - sway, top - lh * 0.55f, cx, top, p);
            p.setStyle(Paint.Style.FILL);
            for (int i = 3; i >= 1; i--) {
                p.setColor(alpha(theme.primary, 0.10f * enter));
                cv.drawOval(new RectF(cx - lw * (0.55f + i * 0.14f), top - lh * i * 0.10f,
                        cx + lw * (0.55f + i * 0.14f), top + lh * (1 + i * 0.10f)), p);
            }
            p.setShader(new LinearGradient(cx - lw / 2, 0, cx + lw / 2, 0,
                    darken(theme.primary, 0.75f), theme.primary, Shader.TileMode.CLAMP));
            cv.drawOval(new RectF(cx - lw / 2, top, cx + lw / 2, top + lh), p);
            p.setShader(null);
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2 * s);
            p.setColor(alpha(theme.secondary, 0.75f * enter));
            for (int i = -2; i <= 2; i++) {
                float inset = lw * (0.5f - Math.abs(i) * 0.17f);
                cv.drawOval(new RectF(cx - inset, top, cx + inset, top + lh), p);
            }
            p.setStyle(Paint.Style.FILL);
            p.setColor(alpha(theme.secondary, enter));
            cv.drawRoundRect(new RectF(cx - lw * 0.22f, top - 14 * s,
                    cx + lw * 0.22f, top + 4 * s), 5 * s, 5 * s, p);
            cv.drawRoundRect(new RectF(cx - lw * 0.22f, top + lh - 4 * s,
                    cx + lw * 0.22f, top + lh + 14 * s), 5 * s, 5 * s, p);
            p.setStrokeWidth(2.5f * s); p.setStyle(Paint.Style.STROKE);
            for (int i = -3; i <= 3; i++) {
                cv.drawLine(cx + i * 7 * s, top + lh + 14 * s,
                        cx + i * 10 * s + sway * 0.4f, top + lh + 74 * s, p);
            }
            p.setStyle(Paint.Style.FILL);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTypeface(Typeface.DEFAULT_BOLD);
            p.setTextSize(lh * 0.42f);
            p.setColor(alpha(theme.glow, enter));
            cv.drawText(ch, cx, top + lh * 0.66f, p);
        }

        private void snow(Canvas cv, float w, float h, float t, float enter, float s) {
            p.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 110; i++) {
                float x = (hash(i * 5 + 1) * w + (float) Math.sin(t + i) * 18 * s + w) % w;
                float y = (hash(i * 5 + 2) * h + t * (34 + hash(i) * 55) * s) % h;
                p.setColor(alpha(Color.WHITE, (0.35f + hash(i * 5 + 3) * 0.6f) * enter));
                cv.drawCircle(x, y, (2 + hash(i * 5 + 4) * 3.4f) * s, p);
            }
        }

        private void confetti(Canvas cv, float w, float h, float t, float enter, float s) {
            int[] cols = {theme.primary, theme.secondary, theme.glow, Color.WHITE};
            p.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 70; i++) {
                float x = hash(i * 9 + 1) * w;
                float y = (hash(i * 9 + 2) * h + t * (40 + hash(i) * 60) * s) % h;
                cv.save(); cv.translate(x, y); cv.rotate((t * 90 + i * 37) % 360);
                p.setColor(alpha(cols[i % 4], 0.85f * enter));
                cv.drawRect(-7 * s, -3.5f * s, 7 * s, 3.5f * s, p);
                cv.restore();
            }
        }

        private void waves(Canvas cv, float w, float h, float t, float enter, int color) {
            for (int layer = 0; layer < 3; layer++) {
                Path path = new Path();
                float baseY = h * (0.86f + layer * 0.045f);
                path.moveTo(0, h);
                for (float x = 0; x <= w; x += w / 48f) {
                    float y = baseY + (float) Math.sin(x / w * Math.PI * 6
                            + t * 1.6 + layer * 1.4) * h * 0.016f;
                    path.lineTo(x, y);
                }
                path.lineTo(w, h); path.close();
                p.setStyle(Paint.Style.FILL);
                p.setColor(alpha(color, (0.20f + layer * 0.16f) * enter));
                cv.drawPath(path, p);
            }
        }

        private void mountains(Canvas cv, float w, float h, float enter, int color) {
            p.setStyle(Paint.Style.FILL);
            for (int layer = 0; layer < 2; layer++) {
                Path path = new Path();
                float baseY = h * (0.88f + layer * 0.05f);
                path.moveTo(0, h);
                for (int i = 0; i <= 8; i++) {
                    float x = w * i / 8f;
                    float y = baseY - (i % 2 == 0 ? h * (0.10f - layer * 0.03f)
                            : h * 0.02f) * (0.7f + hash(i + layer * 20) * 0.6f);
                    path.lineTo(x, y);
                }
                path.lineTo(w, h); path.close();
                p.setColor(alpha(color, (0.22f + layer * 0.20f) * enter));
                cv.drawPath(path, p);
            }
        }

        private void flower(Canvas cv, float cx, float cy, float r, int color,
                            float t, float enter, float s) {
            p.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 12; i++) {
                cv.save(); cv.translate(cx, cy);
                cv.rotate(i * 30 + t * 6);
                p.setColor(alpha(color, 0.85f * enter));
                cv.drawOval(new RectF(-r * 0.16f, -r, r * 0.16f, -r * 0.25f), p);
                cv.restore();
            }
            p.setColor(alpha(theme.glow, enter));
            cv.drawCircle(cx, cy, r * 0.28f, p);
        }

        private void pine(Canvas cv, float cx, float baseY, float ph, float enter, float s) {
            p.setStyle(Paint.Style.FILL);
            p.setColor(alpha(0xFF5D4037, enter));
            cv.drawRect(cx - 9 * s, baseY - ph * 0.12f, cx + 9 * s, baseY, p);
            for (int i = 0; i < 3; i++) {
                float tw = ph * (0.62f - i * 0.15f);
                float ty = baseY - ph * (0.10f + i * 0.27f);
                Path tri = new Path();
                tri.moveTo(cx - tw / 2, ty); tri.lineTo(cx + tw / 2, ty);
                tri.lineTo(cx, ty - ph * 0.42f); tri.close();
                p.setColor(alpha(darken(theme.primary, 0.8f + i * 0.12f), enter));
                cv.drawPath(tri, p);
                p.setColor(alpha(Color.WHITE, 0.75f * enter));
                cv.drawOval(new RectF(cx - tw * 0.30f, ty - ph * 0.05f,
                        cx + tw * 0.30f, ty + ph * 0.015f), p);
            }
            p.setColor(alpha(theme.secondary, enter));
            cv.drawCircle(cx, baseY - ph * 1.02f, 8 * s, p);
        }

        private void tanghulu(Canvas cv, float cx, float top, float len,
                              float t, float enter, float s, float seed) {
            float sway = (float) Math.sin(t * 1.4 + seed) * 8 * s;
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(4 * s);
            p.setColor(alpha(0xFFBCAAA4, enter));
            cv.drawLine(cx, top, cx + sway, top + len, p);
            p.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 5; i++) {
                float fx = cx + sway * (i + 1) / 6f;
                float fy = top + len * (0.14f + i * 0.17f);
                float r = len * 0.085f;
                p.setColor(alpha(0xFFD32F2F, enter));
                cv.drawCircle(fx, fy, r, p);
                p.setColor(alpha(Color.WHITE, 0.55f * enter));
                cv.drawCircle(fx - r * 0.35f, fy - r * 0.35f, r * 0.28f, p);
            }
        }

        private void zongzi(Canvas cv, float cx, float cy, float size,
                            float rot, float enter, float s) {
            cv.save(); cv.translate(cx, cy); cv.rotate(rot);
            Path tri = new Path();
            tri.moveTo(0, -size); tri.lineTo(size * 0.85f, size * 0.7f);
            tri.lineTo(-size * 0.85f, size * 0.7f); tri.close();
            p.setStyle(Paint.Style.FILL);
            p.setColor(alpha(0xFF2E7D32, enter));
            cv.drawPath(tri, p);
            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3 * s);
            p.setColor(alpha(theme.glow, 0.9f * enter));
            cv.drawLine(-size * 0.55f, size * 0.25f, size * 0.55f, size * 0.25f, p);
            cv.drawLine(0, -size, 0, size * 0.7f, p);
            cv.restore();
        }

        /** 每节日专属满屏元素（后景层）。 */
        private void drawSceneBack(Canvas cv, float w, float h, float t, float enter, float s) {
            switch (theme.kind) {
                case SPRING: case CHUXI:
                    firework(cv, w * 0.14f, h * 0.20f, h * 0.17f, theme.secondary, t, enter, s, 0.1f);
                    firework(cv, w * 0.86f, h * 0.16f, h * 0.15f, theme.primary, t, enter, s, 0.45f);
                    firework(cv, w * 0.72f, h * 0.34f, h * 0.11f, theme.glow, t, enter, s, 0.75f);
                    // 金币雨
                    p.setStyle(Paint.Style.FILL);
                    for (int i = 0; i < 36; i++) {
                        float x = hash(i * 11 + 1) * w;
                        float y = (hash(i * 11 + 2) * h + t * (46 + hash(i) * 50) * s) % h;
                        p.setColor(alpha(theme.secondary, 0.8f * enter));
                        cv.drawCircle(x, y, 7 * s, p);
                        p.setColor(alpha(darken(theme.primary, 0.6f), 0.8f * enter));
                        cv.drawRect(x - 3 * s, y - 3 * s, x + 3 * s, y + 3 * s, p);
                    }
                    // 底部金色祥云
                    p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(4 * s);
                    for (int i = 0; i < 7; i++) {
                        float cx = w * (0.06f + i * 0.15f);
                        p.setColor(alpha(theme.secondary, 0.55f * enter));
                        cv.drawArc(new RectF(cx - 70 * s, h * 0.90f, cx + 70 * s, h * 0.985f),
                                180, 180, false, p);
                        cv.drawArc(new RectF(cx - 40 * s, h * 0.915f, cx + 40 * s, h * 0.985f),
                                180, 180, false, p);
                    }
                    break;
                case LANTERN:
                    firework(cv, w * 0.5f, h * 0.14f, h * 0.12f, theme.secondary, t, enter, s, 0.3f);
                    waves(cv, w, h, t, enter, theme.primary);
                    break;
                case MID_AUTUMN: {
                    float mx = w * 0.84f, my = h * 0.22f, mr = h * 0.155f;
                    p.setStyle(Paint.Style.FILL);
                    for (int i = 3; i >= 1; i--) {
                        p.setColor(alpha(theme.glow, 0.10f * enter));
                        cv.drawCircle(mx, my, mr * (1 + i * 0.22f), p);
                    }
                    p.setShader(new LinearGradient(mx - mr, my - mr, mx + mr, my + mr,
                            0xFFFFF8E1, theme.secondary, Shader.TileMode.CLAMP));
                    cv.drawCircle(mx, my, mr, p);
                    p.setShader(null);
                    p.setColor(alpha(0xFFE8C87A, 0.55f * enter));
                    cv.drawCircle(mx - mr * 0.35f, my - mr * 0.2f, mr * 0.16f, p);
                    cv.drawCircle(mx + mr * 0.3f, my + mr * 0.35f, mr * 0.12f, p);
                    cv.drawCircle(mx + mr * 0.45f, my - mr * 0.45f, mr * 0.09f, p);
                    // 云纹飘过月面
                    p.setColor(alpha(Color.WHITE, 0.35f * enter));
                    for (int i = 0; i < 4; i++) {
                        float cx = (hash(i * 13 + 1) * w + t * 26 * s) % (w * 1.2f) - w * 0.1f;
                        float cy = h * (0.12f + i * 0.09f);
                        cv.drawOval(new RectF(cx - 130 * s, cy - 20 * s, cx + 130 * s, cy + 20 * s), p);
                        cv.drawOval(new RectF(cx - 80 * s, cy - 38 * s, cx + 80 * s, cy + 14 * s), p);
                    }
                    mountains(cv, w, h, enter, theme.primary);
                    break;
                }
                case QINGMING: {
                    // 垂柳满屏顶部
                    p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3 * s);
                    for (int i = 0; i < 34; i++) {
                        float x = w * i / 33f;
                        float len = h * (0.16f + hash(i) * 0.16f);
                        float sway = (float) Math.sin(t * 1.2 + i) * 14 * s;
                        p.setColor(alpha(theme.secondary, 0.75f * enter));
                        Path path = new Path();
                        path.moveTo(x, -10);
                        path.quadTo(x + sway * 0.4f, len * 0.55f, x + sway, len);
                        cv.drawPath(path, p);
                        p.setStyle(Paint.Style.FILL);
                        p.setColor(alpha(theme.glow, 0.8f * enter));
                        cv.drawOval(new RectF(x + sway - 6 * s, len - 4 * s,
                                x + sway + 6 * s, len + 16 * s), p);
                        p.setStyle(Paint.Style.STROKE);
                    }
                    mountains(cv, w, h, enter, theme.primary);
                    // 花瓣飘
                    p.setStyle(Paint.Style.FILL);
                    for (int i = 0; i < 40; i++) {
                        float x = (hash(i * 7 + 1) * w + t * 30 * s) % w;
                        float y = (hash(i * 7 + 2) * h + t * (24 + hash(i) * 30) * s) % h;
                        p.setColor(alpha(0xFFF8BBD0, 0.75f * enter));
                        cv.drawOval(new RectF(x - 8 * s, y - 5 * s, x + 8 * s, y + 5 * s), p);
                    }
                    break;
                }
                case DRAGON_BOAT:
                    waves(cv, w, h, t, enter, theme.primary);
                    for (int i = 0; i < 6; i++) {
                        float x = w * (0.08f + i * 0.17f);
                        float y = h * (0.16f + (i % 2) * 0.10f)
                                + (float) Math.sin(t * 1.4 + i * 2) * 12 * s;
                        zongzi(cv, x, y, 44 * s, (float) Math.sin(t + i) * 14, enter, s);
                    }
                    break;
                case QIXI: {
                    // 银河斜带 + 鹊桥弧
                    p.setStyle(Paint.Style.FILL);
                    for (int i = 0; i < 160; i++) {
                        float u = hash(i * 17 + 1);
                        float x = u * w;
                        float y = h * (0.08f + u * 0.55f)
                                + (hash(i * 17 + 2) - 0.5f) * h * 0.16f;
                        p.setColor(alpha(i % 4 == 0 ? theme.secondary : Color.WHITE,
                                (0.3f + hash(i) * 0.7f) * enter));
                        cv.drawCircle(x, y, (1.8f + hash(i * 17 + 3) * 3) * s, p);
                    }
                    p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(4 * s);
                    p.setColor(alpha(theme.secondary, 0.65f * enter));
                    cv.drawArc(new RectF(w * 0.16f, h * 0.30f, w * 0.84f, h * 0.86f),
                            200, 140, false, p);
                    for (int i = 0; i < 9; i++) {
                        double a = Math.toRadians(205 + i * 16);
                        float x = w * 0.5f + (float) Math.cos(a) * w * 0.34f;
                        float y = h * 0.58f + (float) Math.sin(a) * h * 0.28f;
                        p.setStyle(Paint.Style.FILL);
                        p.setColor(alpha(Color.WHITE, 0.9f * enter));
                        cv.drawOval(new RectF(x - 16 * s, y - 7 * s, x + 16 * s, y + 7 * s), p);
                        cv.drawCircle(x + 16 * s, y - 6 * s, 7 * s, p);
                    }
                    break;
                }
                case NATIONAL:
                    firework(cv, w * 0.15f, h * 0.18f, h * 0.16f, theme.secondary, t, enter, s, 0.2f);
                    firework(cv, w * 0.85f, h * 0.20f, h * 0.14f, theme.glow, t, enter, s, 0.6f);
                    // 红绸波浪满屏
                    for (int layer = 0; layer < 2; layer++) {
                        Path path = new Path();
                        float baseY = h * (0.84f + layer * 0.06f);
                        path.moveTo(0, h);
                        for (float x = 0; x <= w; x += w / 40f) {
                            path.lineTo(x, baseY + (float) Math.sin(x / w * Math.PI * 4
                                    + t * 1.8 + layer * 2) * h * 0.025f);
                        }
                        path.lineTo(w, h); path.close();
                        p.setStyle(Paint.Style.FILL);
                        p.setColor(alpha(theme.primary, (0.35f + layer * 0.25f) * enter));
                        cv.drawPath(path, p);
                    }
                    break;
                case NEW_YEAR:
                    firework(cv, w * 0.18f, h * 0.22f, h * 0.16f, theme.secondary, t, enter, s, 0.15f);
                    firework(cv, w * 0.82f, h * 0.18f, h * 0.15f, theme.glow, t, enter, s, 0.55f);
                    confetti(cv, w, h, t, enter, s);
                    break;
                case CHRISTMAS: {
                    snow(cv, w, h, t, enter, s);
                    // 顶部彩灯串
                    p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(2.5f * s);
                    p.setColor(alpha(Color.WHITE, 0.5f * enter));
                    Path wire = new Path();
                    wire.moveTo(0, h * 0.04f);
                    wire.quadTo(w * 0.5f, h * 0.13f, w, h * 0.04f);
                    cv.drawPath(wire, p);
                    int[] cols = {0xFFE53935, 0xFFFFC107, 0xFF42A5F5, 0xFF66BB6A, 0xFFAB47BC};
                    p.setStyle(Paint.Style.FILL);
                    for (int i = 0; i <= 24; i++) {
                        float u = i / 24f;
                        float x = u * w;
                        float y = h * 0.04f + (float) (2 * u * (1 - u)) * h * 0.09f;
                        float tw = 0.55f + 0.45f * (float) Math.sin(t * 3 + i * 1.7);
                        p.setColor(alpha(cols[i % 5], tw * enter));
                        cv.drawCircle(x, y + 12 * s, 8 * s, p);
                        p.setColor(alpha(cols[i % 5], 0.25f * tw * enter));
                        cv.drawCircle(x, y + 12 * s, 17 * s, p);
                    }
                    pine(cv, w * 0.07f, h * 0.97f, h * 0.52f, enter, s);
                    pine(cv, w * 0.93f, h * 0.97f, h * 0.44f, enter, s);
                    break;
                }
                case XIAONIAN:
                    tanghulu(cv, w * 0.09f, h * 0.10f, h * 0.52f, t, enter, s, 0);
                    tanghulu(cv, w * 0.91f, h * 0.10f, h * 0.52f, t, enter, s, 2.2f);
                    confetti(cv, w, h, t, enter, s);
                    break;
                case MAY_DAY: {
                    // 朝阳光芒左上满屏
                    float sx = w * 0.10f, sy = h * 0.14f;
                    p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(5 * s);
                    for (int i = 0; i < 16; i++) {
                        double a = i * Math.PI / 8 + t * 0.08;
                        p.setColor(alpha(theme.secondary, 0.55f * enter));
                        cv.drawLine(sx + (float) Math.cos(a) * h * 0.10f,
                                sy + (float) Math.sin(a) * h * 0.10f,
                                sx + (float) Math.cos(a) * h * 0.20f,
                                sy + (float) Math.sin(a) * h * 0.20f, p);
                    }
                    p.setStyle(Paint.Style.FILL);
                    p.setColor(alpha(theme.secondary, enter));
                    cv.drawCircle(sx, sy, h * 0.085f, p);
                    p.setColor(alpha(theme.glow, enter));
                    cv.drawCircle(sx, sy, h * 0.065f, p);
                    // 麦穗两侧
                    for (int side = 0; side < 2; side++) {
                        float bx = side == 0 ? w * 0.05f : w * 0.95f;
                        for (int i = 0; i < 5; i++) {
                            float x = bx + (side == 0 ? 1 : -1) * i * 26 * s;
                            p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3.5f * s);
                            p.setColor(alpha(theme.secondary, 0.85f * enter));
                            cv.drawLine(x, h * 0.97f, x + (side == 0 ? 18 : -18) * s, h * 0.58f, p);
                            p.setStyle(Paint.Style.FILL);
                            for (int j = 0; j < 6; j++) {
                                float gy = h * (0.60f + j * 0.045f);
                                float gx = x + (side == 0 ? 18 : -18) * s * (1 - j * 0.12f);
                                cv.save(); cv.translate(gx, gy);
                                cv.rotate(side == 0 ? -32 : 32);
                                p.setColor(alpha(theme.glow, 0.9f * enter));
                                cv.drawOval(new RectF(-8 * s, -20 * s, 8 * s, 20 * s), p);
                                cv.restore();
                            }
                        }
                    }
                    break;
                }
                case CHONGYANG:
                    mountains(cv, w, h, enter, theme.primary);
                    flower(cv, w * 0.08f, h * 0.80f, 74 * s, theme.secondary, t, enter, s);
                    flower(cv, w * 0.17f, h * 0.88f, 52 * s, 0xFFF48FB1, t, enter, s);
                    flower(cv, w * 0.92f, h * 0.78f, 66 * s, theme.secondary, t, enter, s);
                    flower(cv, w * 0.84f, h * 0.90f, 46 * s, Color.WHITE, t, enter, s);
                    flower(cv, w * 0.10f, h * 0.16f, 44 * s, 0xFFF48FB1, t, enter, s);
                    flower(cv, w * 0.90f, h * 0.14f, 50 * s, theme.secondary, t, enter, s);
                    break;
                case WINTER: {
                    snow(cv, w, h, t, enter, s);
                    // 枯枝梅点缀顶部
                    p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(5 * s);
                    p.setColor(alpha(0xFF4E342E, enter));
                    Path branch = new Path();
                    branch.moveTo(-20, h * 0.10f);
                    branch.quadTo(w * 0.18f, h * 0.02f, w * 0.34f, h * 0.12f);
                    cv.drawPath(branch, p);
                    Path branch2 = new Path();
                    branch2.moveTo(w + 20, h * 0.08f);
                    branch2.quadTo(w * 0.84f, h * 0.0f, w * 0.68f, h * 0.10f);
                    cv.drawPath(branch2, p);
                    p.setStyle(Paint.Style.FILL);
                    for (int i = 0; i < 16; i++) {
                        float x = (i < 8 ? w * (0.03f + i * 0.04f) : w * (0.97f - (i - 8) * 0.04f));
                        float y = h * (0.05f + hash(i) * 0.09f);
                        flower(cv, x, y, 20 * s, 0xFFF48FB1, t, enter, s);
                    }
                    // 底部饺子
                    for (int i = 0; i < 6; i++) {
                        float cx = w * (0.10f + i * 0.16f);
                        float cy = h * 0.93f;
                        p.setStyle(Paint.Style.FILL);
                        p.setColor(alpha(0xFFFFF3E0, 0.95f * enter));
                        cv.drawArc(new RectF(cx - 62 * s, cy - 44 * s, cx + 62 * s, cy + 44 * s),
                                180, 180, true, p);
                        p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(3 * s);
                        p.setColor(alpha(0xFFD7CCC8, enter));
                        for (int j = -2; j <= 2; j++) {
                            cv.drawArc(new RectF(cx + j * 24 * s - 13 * s, cy - 46 * s,
                                    cx + j * 24 * s + 13 * s, cy - 8 * s), 180, 180, false, p);
                        }
                    }
                    break;
                }
                default: break;
            }
        }

        /** 前景层：灯笼等压在光晕两侧。 */
        private void drawSceneFront(Canvas cv, float w, float h, float t, float enter, float s) {
            if (theme.kind == Kind.SPRING || theme.kind == Kind.LANTERN
                    || theme.kind == Kind.CHUXI) {
                String ch = theme.kind == Kind.SPRING ? "福"
                        : theme.kind == Kind.LANTERN ? "灯" : "守";
                lantern(cv, w * 0.13f, h * 0.16f, w * 0.105f, h * 0.30f, ch, t, enter, s, 0);
                lantern(cv, w * 0.87f, h * 0.16f, w * 0.105f, h * 0.30f, ch, t, enter, s, 1.8f);
                lantern(cv, w * 0.27f, h * 0.07f, w * 0.065f, h * 0.19f, ch, t, enter, s, 3.4f);
                lantern(cv, w * 0.73f, h * 0.07f, w * 0.065f, h * 0.19f, ch, t, enter, s, 5.1f);
            }
            if (theme.kind == Kind.SPRING) {
                // 梅枝斜入
                p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(5 * s);
                p.setColor(alpha(0xFF4E342E, enter));
                Path branch = new Path();
                branch.moveTo(w * 0.02f, h * 0.62f);
                branch.quadTo(w * 0.14f, h * 0.52f, w * 0.26f, h * 0.56f);
                cv.drawPath(branch, p);
                for (int i = 0; i < 7; i++) {
                    flower(cv, w * (0.05f + i * 0.032f),
                            h * (0.585f - (i % 3) * 0.022f), 22 * s, 0xFFF48FB1, t, enter, s);
                }
            }
        }

        private void drawRobot(Canvas cv, float w, float h, float t, float enter, float s) {
            if (robot == null) return;
            float rh = h * 0.30f;
            float rw = rh * robot.getWidth() / (float) robot.getHeight();
            float bob = (float) Math.sin(t * 2.0) * 8 * s;
            float rx = w - w * 0.045f - rw;
            float ry = h - h * 0.075f - rh + bob;
            // 光圈底影
            p.setStyle(Paint.Style.FILL);
            p.setColor(alpha(theme.primary, 0.35f * enter));
            cv.drawOval(new RectF(rx - 16 * s, ry + rh - 26 * s,
                    rx + rw + 16 * s, ry + rh + 14 * s), p);
            p.setAlpha((int) (255 * enter));
            cv.drawBitmap(robot, null, new RectF(rx, ry, rx + rw, ry + rh), p);
            p.setAlpha(255);
            drawAccessory(cv, rx, ry, rw, rh, t, enter, s);
        }

        /** 机器人节日配饰（原形象上叠加，与手机同口径）。 */
        private void drawAccessory(Canvas cv, float rx, float ry, float rw, float rh,
                                   float t, float enter, float s) {
            float headCx = rx + rw * 0.52f, headTop = ry + rh * 0.04f;
            p.setStyle(Paint.Style.FILL);
            switch (theme.kind) {
                case SPRING: case LANTERN: case CHUXI: {
                    String ch = theme.kind == Kind.SPRING ? "福"
                            : theme.kind == Kind.LANTERN ? "灯" : "守";
                    lantern(cv, rx + rw * 0.06f, ry + rh * 0.52f,
                            rw * 0.34f, rh * 0.20f, ch, t, enter, s * 0.55f, 0.7f);
                    break;
                }
                case XIAONIAN:
                    tanghulu(cv, rx + rw * 0.04f, ry + rh * 0.38f, rh * 0.34f, t, enter, s, 1.1f);
                    break;
                case QINGMING: {
                    p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(4 * s);
                    p.setColor(alpha(theme.primary, enter));
                    Path sprig = new Path();
                    sprig.moveTo(headCx - rw * 0.10f, headTop + rh * 0.05f);
                    sprig.quadTo(headCx + rw * 0.05f, headTop - rh * 0.06f,
                            headCx + rw * 0.22f, headTop - rh * 0.02f);
                    cv.drawPath(sprig, p);
                    p.setStyle(Paint.Style.FILL);
                    for (int i = 0; i < 5; i++) {
                        float x = headCx + rw * (-0.02f + i * 0.06f);
                        float y = headTop - rh * (0.015f + (i % 2) * 0.02f);
                        p.setColor(alpha(theme.secondary, enter));
                        cv.drawOval(new RectF(x - 7 * s, y - 16 * s, x + 7 * s, y + 10 * s), p);
                    }
                    break;
                }
                case DRAGON_BOAT:
                    zongzi(cv, headCx, headTop - rh * 0.01f, rw * 0.20f, -8, enter, s);
                    break;
                case QIXI: {
                    float cx = headCx + rw * 0.24f, cy = headTop + rh * 0.03f;
                    Path star = new Path();
                    for (int i = 0; i < 10; i++) {
                        double a = -Math.PI / 2 + i * Math.PI / 5;
                        float r = (i % 2 == 0 ? 26 : 11) * s;
                        float x = cx + (float) Math.cos(a) * r;
                        float y = cy + (float) Math.sin(a) * r;
                        if (i == 0) star.moveTo(x, y); else star.lineTo(x, y);
                    }
                    star.close();
                    p.setColor(alpha(theme.secondary, enter));
                    cv.drawPath(star, p);
                    break;
                }
                case MID_AUTUMN: {
                    float cx = rx + rw * 0.86f, cy = ry + rh * 0.58f;
                    p.setColor(alpha(theme.secondary, enter));
                    cv.drawCircle(cx, cy, rw * 0.15f, p);
                    p.setColor(alpha(0xFFE8C87A, enter));
                    cv.drawCircle(cx - rw * 0.05f, cy - rw * 0.04f, rw * 0.045f, p);
                    p.setTextAlign(Paint.Align.CENTER);
                    p.setTypeface(Typeface.DEFAULT_BOLD);
                    p.setTextSize(rw * 0.15f);
                    p.setColor(alpha(darken(theme.primary, 0.8f), enter));
                    cv.drawText("月", cx, cy + rw * 0.055f, p);
                    break;
                }
                case NATIONAL: {
                    float px = rx + rw * 0.94f, py = ry + rh * 0.30f;
                    p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(4 * s);
                    p.setColor(alpha(0xFFBCAAA4, enter));
                    cv.drawLine(px, py + rh * 0.34f, px, py - rh * 0.10f, p);
                    p.setStyle(Paint.Style.FILL);
                    Path flag = new Path();
                    float wave = (float) Math.sin(t * 5) * 6 * s;
                    flag.moveTo(px, py - rh * 0.10f);
                    flag.quadTo(px + rw * 0.20f, py - rh * 0.13f + wave,
                            px + rw * 0.38f, py - rh * 0.08f);
                    flag.lineTo(px + rw * 0.38f, py + rh * 0.05f);
                    flag.quadTo(px + rw * 0.20f, py + rh * 0.02f + wave, px, py + rh * 0.04f);
                    flag.close();
                    p.setColor(alpha(theme.primary, enter));
                    cv.drawPath(flag, p);
                    p.setColor(alpha(theme.secondary, enter));
                    cv.drawCircle(px + rw * 0.10f, py - rh * 0.03f, 9 * s, p);
                    break;
                }
                case WINTER: {
                    // 暖围巾
                    p.setColor(alpha(0xFFE53935, enter));
                    cv.drawRoundRect(new RectF(rx + rw * 0.24f, ry + rh * 0.335f,
                            rx + rw * 0.80f, ry + rh * 0.405f), 18 * s, 18 * s, p);
                    cv.drawRoundRect(new RectF(rx + rw * 0.64f, ry + rh * 0.39f,
                            rx + rw * 0.78f, ry + rh * 0.56f), 10 * s, 10 * s, p);
                    p.setColor(alpha(theme.glow, enter));
                    cv.drawRect(rx + rw * 0.24f, ry + rh * 0.362f, rx + rw * 0.80f, ry + rh * 0.378f, p);
                    break;
                }
                case NEW_YEAR: {
                    Path cone = new Path();
                    cone.moveTo(headCx - rw * 0.17f, headTop + rh * 0.06f);
                    cone.lineTo(headCx + rw * 0.17f, headTop + rh * 0.06f);
                    cone.lineTo(headCx + rw * 0.03f, headTop - rh * 0.17f);
                    cone.close();
                    p.setColor(alpha(theme.primary, enter));
                    cv.drawPath(cone, p);
                    p.setColor(alpha(theme.secondary, enter));
                    cv.drawCircle(headCx + rw * 0.03f, headTop - rh * 0.17f, 13 * s, p);
                    p.setStrokeWidth(5 * s); p.setStyle(Paint.Style.STROKE);
                    cv.drawLine(headCx - rw * 0.11f, headTop + rh * 0.015f,
                            headCx + rw * 0.12f, headTop + rh * 0.015f, p);
                    p.setStyle(Paint.Style.FILL);
                    break;
                }
                case CHRISTMAS: {
                    p.setColor(alpha(0xFFC62828, enter));
                    Path hat = new Path();
                    hat.moveTo(headCx - rw * 0.24f, headTop + rh * 0.07f);
                    hat.quadTo(headCx, headTop - rh * 0.16f, headCx + rw * 0.30f, headTop - rh * 0.05f);
                    hat.quadTo(headCx + rw * 0.34f, headTop + rh * 0.03f, headCx + rw * 0.24f, headTop + rh * 0.07f);
                    hat.close();
                    cv.drawPath(hat, p);
                    p.setColor(alpha(Color.WHITE, enter));
                    cv.drawRoundRect(new RectF(headCx - rw * 0.27f, headTop + rh * 0.045f,
                            headCx + rw * 0.27f, headTop + rh * 0.105f), 14 * s, 14 * s, p);
                    cv.drawCircle(headCx + rw * 0.31f, headTop - rh * 0.02f, 15 * s, p);
                    break;
                }
                case MAY_DAY: {
                    p.setColor(alpha(theme.primary, enter));
                    cv.drawArc(new RectF(headCx - rw * 0.26f, headTop - rh * 0.075f,
                            headCx + rw * 0.26f, headTop + rh * 0.11f), 180, 180, true, p);
                    p.setColor(alpha(darken(theme.primary, 0.75f), enter));
                    cv.drawRoundRect(new RectF(headCx - rw * 0.30f, headTop + rh * 0.035f,
                            headCx + rw * 0.30f, headTop + rh * 0.085f), 10 * s, 10 * s, p);
                    p.setTextAlign(Paint.Align.CENTER);
                    p.setTypeface(Typeface.DEFAULT_BOLD);
                    p.setTextSize(rw * 0.13f);
                    p.setColor(alpha(Color.WHITE, enter));
                    cv.drawText("劳", headCx, headTop + rh * 0.035f, p);
                    break;
                }
                case CHONGYANG:
                    flower(cv, headCx + rw * 0.26f, headTop + rh * 0.02f, 34 * s,
                            theme.secondary, t, enter, s);
                    break;
                default: break;
            }
        }
    }
}
