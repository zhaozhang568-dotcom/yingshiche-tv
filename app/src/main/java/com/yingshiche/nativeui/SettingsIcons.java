package com.yingshiche.nativeui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.StateListDrawable;

/**
 * 设置页自创图标第二批（Koh：再换一批）：14 项原生 Canvas 自绘实心图形，
 * 不抄原版素材、不引图库。统一语言：实心圆徽章 + 粗实心剪影 + 底色镂空细节，
 * 像一枚枚小印章；聚焦时徽章翻白、剪影变 accent 色。无模糊无阴影，
 * 每行只多一个 28dp 小 Drawable，滚动零负担。
 * 顺序与 SettingsActivity 左栏 14 项一致。
 */
final class SettingsIcons {
    private SettingsIcons() {}

    /** 绘制复用 Path（主线程绘制，无嵌套），免每帧分配。 */
    private static final Path TMP_PATH = new Path();

    private static final int COUNT = 14;

    /** 左栏行图标：状态列表，聚焦/未聚焦两态。 */
    static Drawable icon(Context c, int index) {
        int i = Math.max(0, Math.min(COUNT - 1, index));
        int size = Ui.dp(c, 24);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, new IconDrawable(i, true, size));
        s.addState(new int[]{}, new IconDrawable(i, false, size));
        s.setBounds(0, 0, size, size);
        return s;
    }

    /** 选中态（白胶囊）图标：不依赖焦点，左栏选中项常显黑线。 */
    static Drawable iconSelected(Context c, int index, boolean selected) {
        int i = Math.max(0, Math.min(COUNT - 1, index));
        int size = Ui.dp(c, 24);
        IconDrawable d = new IconDrawable(i, selected, size);
        d.setBounds(0, 0, size, size);
        return d;
    }

    private static final class IconDrawable extends Drawable {
        private final int index;
        private final boolean focused;
        private final int size;
        private int alpha = 255;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        IconDrawable(int index, boolean focused, int size) {
            this.index = index;
            this.focused = focused;
            this.size = size;
        }

        @Override public int getIntrinsicWidth() { return size; }
        @Override public int getIntrinsicHeight() { return size; }
        @Override public void setAlpha(int alpha) {
            this.alpha = alpha;
            invalidateSelf();
        }
        @Override public void setColorFilter(ColorFilter cf) {
            paint.setColorFilter(cf);
            invalidateSelf();
        }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }

        // 单位坐标（0..1）换算到像素，图形区内缩 22%
        private float x(float u) { return size * (0.22f + 0.56f * u); }
        private float y(float u) { return size * (0.22f + 0.56f * u); }
        private float w(float u) { return size * 0.56f * u; }

        private void line(Canvas cv, float x1, float y1, float x2, float y2) {
            cv.drawLine(x(x1), y(y1), x(x2), y(y2), paint);
        }

        private void circle(Canvas cv, float cx, float cy, float r, boolean fill) {
            paint.setStyle(fill ? Paint.Style.FILL : Paint.Style.STROKE);
            cv.drawCircle(x(cx), y(cy), w(r), paint);
            paint.setStyle(Paint.Style.STROKE);
        }

        private void rect(Canvas cv, float l, float t, float r, float b, float rad, boolean fill) {
            paint.setStyle(fill ? Paint.Style.FILL : Paint.Style.STROKE);
            cv.drawRoundRect(x(l), y(t), x(r), y(b), w(rad), w(rad), paint);
            paint.setStyle(Paint.Style.STROKE);
        }

        private void path(Canvas cv, boolean fill, float... pts) {
            Path p = TMP_PATH; p.reset();
            p.moveTo(x(pts[0]), y(pts[1]));
            for (int i = 2; i + 1 < pts.length; i += 2) p.lineTo(x(pts[i]), y(pts[i + 1]));
            if (fill) p.close();
            paint.setStyle(fill ? Paint.Style.FILL : Paint.Style.STROKE);
            cv.drawPath(p, paint);
            paint.setStyle(Paint.Style.STROKE);
        }

        @Override public void draw(Canvas cv) {
            // 按实际 bounds 画（不假设左上角 0,0、边长等于预设 size），
            // 宿主给的框偏了图标不跟着偏位；alpha 在 setColor 后补回。
            android.graphics.Rect b = getBounds();
            int save = cv.save();
            if (b.left != 0 || b.top != 0) cv.translate(b.left, b.top);
            if (b.width() > 0 && b.width() != size) {
                cv.scale(b.width() / (float) size, b.height() / (float) size);
            }
            // 定版图：圆角小方框 + 线条图标；选中白胶囊上框和线变黑
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(size * 0.055f);
            paint.setColor(focused ? 0xFF111116 : 0xFF55555F);
            paint.setAlpha(alpha);
            float inset = size * 0.06f;
            cv.drawRoundRect(inset, inset, size - inset, size - inset,
                    size * 0.22f, size * 0.22f, paint);
            paint.setStrokeWidth(size * 0.085f);
            paint.setColor(focused ? 0xFF111116 : 0xFFD8D8E0);
            paint.setAlpha(alpha);
            glyph(cv);
            cv.restoreToCount(save);
        }

        private void glyph(Canvas cv) {
            switch (index) {
                case 0: // 接口：插头
                    rect(cv, 0.34f, 0.34f, 0.66f, 0.62f, 0.08f, true);
                    line(cv, 0.42f, 0.34f, 0.42f, 0.16f);
                    line(cv, 0.58f, 0.34f, 0.58f, 0.16f);
                    line(cv, 0.50f, 0.62f, 0.50f, 0.86f);
                    break;
                case 1: // 直播：电视+天线
                    line(cv, 0.50f, 0.34f, 0.28f, 0.14f);
                    line(cv, 0.50f, 0.34f, 0.72f, 0.14f);
                    rect(cv, 0.16f, 0.34f, 0.84f, 0.82f, 0.10f, true);
                    break;
                case 2: // 短剧：叠卡
                    rect(cv, 0.30f, 0.10f, 0.78f, 0.78f, 0.12f, true);
                    rect(cv, 0.16f, 0.24f, 0.62f, 0.92f, 0.12f, true);
                    break;
                case 3: // TMDB：胶片
                    rect(cv, 0.16f, 0.20f, 0.84f, 0.80f, 0.08f, true);
                    break;
                case 4: // 播放：大三角
                    path(cv, true, 0.34f, 0.20f, 0.34f, 0.80f, 0.82f, 0.50f);
                    break;
                case 5: // 弹幕：气泡
                    rect(cv, 0.14f, 0.20f, 0.86f, 0.68f, 0.20f, true);
                    path(cv, true, 0.30f, 0.68f, 0.30f, 0.88f, 0.52f, 0.68f);
                    break;
                case 6: // 主题：调色盘圆点
                    circle(cv, 0.34f, 0.34f, 0.16f, true);
                    circle(cv, 0.66f, 0.34f, 0.16f, true);
                    circle(cv, 0.34f, 0.66f, 0.16f, true);
                    circle(cv, 0.66f, 0.66f, 0.16f, true);
                    break;
                case 7: // 追剧推荐：星
                    path(cv, true, 0.50f, 0.10f, 0.62f, 0.38f, 0.92f, 0.40f,
                            0.68f, 0.58f, 0.76f, 0.88f, 0.50f, 0.70f,
                            0.24f, 0.88f, 0.32f, 0.58f, 0.08f, 0.40f, 0.38f, 0.38f);
                    break;
                case 8: // 追更与剧评：铃
                    path(cv, true, 0.50f, 0.12f, 0.72f, 0.34f, 0.76f, 0.72f,
                            0.24f, 0.72f, 0.28f, 0.34f);
                    circle(cv, 0.50f, 0.84f, 0.09f, true);
                    break;
                case 9: // 备份与同步：云
                    circle(cv, 0.38f, 0.58f, 0.22f, true);
                    circle(cv, 0.62f, 0.48f, 0.26f, true);
                    rect(cv, 0.20f, 0.56f, 0.82f, 0.80f, 0.12f, true);
                    break;
                case 10: // 存储与缓存：数据库
                    rect(cv, 0.22f, 0.24f, 0.78f, 0.82f, 0.10f, true);
                    break;
                case 11: // 日志与诊断：扳手斜杠+圆头
                    circle(cv, 0.34f, 0.34f, 0.20f, true);
                    line(cv, 0.46f, 0.46f, 0.80f, 0.80f);
                    break;
                case 12: // 更新日志：清单三行
                    circle(cv, 0.24f, 0.28f, 0.07f, true);
                    circle(cv, 0.24f, 0.50f, 0.07f, true);
                    circle(cv, 0.24f, 0.72f, 0.07f, true);
                    line(cv, 0.42f, 0.28f, 0.82f, 0.28f);
                    line(cv, 0.42f, 0.50f, 0.82f, 0.50f);
                    line(cv, 0.42f, 0.72f, 0.82f, 0.72f);
                    break;
                default: // 关于：实心 F
                    rect(cv, 0.32f, 0.16f, 0.48f, 0.84f, 0.04f, true);
                    rect(cv, 0.32f, 0.16f, 0.76f, 0.32f, 0.04f, true);
                    rect(cv, 0.32f, 0.42f, 0.66f, 0.56f, 0.04f, true);
                    break;
            }
        }
    }
}
