package com.yingshiche.nativeui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.view.View;

/**
 * 设置细件自绘 View（照现版 A SettingsKit/DanmakuStyleEditor/ColorPicker 数值）：
 * 全部静态 Canvas 绘制，零 Bitmap、零动画、零模糊/阴影；只在状态变化时 invalidate 自身，
 * 不触发整栏重绘。尺寸照 A：开关轨道 52×32（Material3 Switch）、勾选框 20、
 * 色池圆 32、渐变块 64×28、取色 SV 面板高 170 / 色相条高 22、占比条高 6/4。
 */
final class SettingsDetailViews {
    private SettingsDetailViews() {}

    /** 绘制复用 Path（主线程绘制，无嵌套），免每帧分配。 */
    private static final Path TMP_PATH = new Path();

    /** 控件本身拿焦点时画焦点圈（直接调行：焦点落开关/勾选本身，不整行白底）。 */
    static void drawFocusRing(View v, Canvas cv, Paint paint) {
        if (!v.isFocused()) return;
        // 焦点圈画在控件外圈留白里，一眼看清落哪行；细圈不粗框
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(Math.max(2f, Ui.dp(v.getContext(), 2.5f)));
        paint.setColor(Ui.focusColor());
        float inset = paint.getStrokeWidth() / 2f + Ui.dp(v.getContext(), 0.5f);
        float r = Math.min(v.getWidth(), v.getHeight()) / 2f;
        cv.drawRoundRect(inset, inset, v.getWidth() - inset,
                v.getHeight() - inset, r, r, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    static boolean parentFocused(View v) {
        for (int s : v.getDrawableState()) {
            if (s == android.R.attr.state_focused) return true;
        }
        return v.isFocused();
    }

    /** 真开关：轨道 52×32、圆角全圆；开=强调色轨道+白钮，关=淡轨道+灰钮+描边。 */
    static final class SwitchView extends View {
        boolean checked;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        SwitchView(Context c, boolean checked) {
            super(c);
            this.checked = checked;
            setFocusable(false);
            setDuplicateParentStateEnabled(true);
            setElevation(0);
            setStateListAnimator(null);
        }

        void setChecked(boolean v) {
            if (checked != v) { checked = v; invalidate(); }
        }

        @Override protected void onMeasure(int w, int h) {
            setMeasuredDimension(Ui.dp(getContext(), 58), Ui.dp(getContext(), 34));
        }

        @Override protected void onDraw(Canvas cv) {
            // 轨道 48x25 居中，四周留 5dp 给焦点圈，不贴边不被剪
            float padX = Ui.dp(getContext(), 5), padY = Ui.dp(getContext(), 4.5f);
            float width = getWidth() - padX * 2, height = getHeight() - padY * 2;
            float r = height / 2f;
            cv.save();
            cv.translate(padX, padY);
            boolean focused = parentFocused(this) && !isFocused();
            paint.setStyle(Paint.Style.FILL);
            if (checked) paint.setColor(Ui.PINK); // 绘制时读主题强调色，换主题当场跟
            else paint.setColor(focused ? Color.argb(46, 20, 20, 51)
                    : Color.argb(38, 255, 255, 255));
            cv.drawRoundRect(0, 0, width, height, r, r, paint);
            if (!checked) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(1f, Ui.dp(getContext(), 1)));
                paint.setColor(focused ? Color.argb(90, 20, 20, 51)
                        : Color.argb(90, 255, 255, 255));
                float inset = paint.getStrokeWidth() / 2f;
                cv.drawRoundRect(inset, inset, width - inset, height - inset,
                        r, r, paint);
                paint.setStyle(Paint.Style.FILL);
            }
            float thumbR = Ui.dp(getContext(), checked ? 11 : 8);
            float cx = checked ? width - r : r;
            paint.setColor(checked ? Color.WHITE
                    : (focused ? Color.argb(160, 20, 20, 51) : Color.argb(190, 255, 255, 255)));
            cv.drawCircle(cx, r, thumbR, paint);
            cv.restore();
            drawFocusRing(this, cv, paint);
        }

        @Override protected void onFocusChanged(boolean gain, int dir,
                android.graphics.Rect prev) {
            super.onFocusChanged(gain, dir, prev);
            invalidate();
        }
    }

    /** 勾选框：20dp 圆角 4 框，选中强调色实底+白勾（照 A Checkbox 选中色=强调色）。 */
    static final class CheckView extends View {
        boolean checked;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        CheckView(Context c, boolean checked) {
            super(c);
            this.checked = checked;
            setFocusable(false);
            setDuplicateParentStateEnabled(true);
            setElevation(0);
            setStateListAnimator(null);
        }

        void setChecked(boolean v) {
            if (checked != v) { checked = v; invalidate(); }
        }

        @Override protected void onMeasure(int w, int h) {
            int s = Ui.dp(getContext(), 22);
            setMeasuredDimension(s, s);
        }

        @Override protected void onDraw(Canvas cv) {
            float s = getWidth();
            float box = Ui.dp(getContext(), 20);
            float l = (s - box) / 2f, t = (getHeight() - box) / 2f;
            float rad = Ui.dp(getContext(), Ui.cornerDp(4));
            boolean focused = parentFocused(this) && !isFocused();
            paint.setStyle(Paint.Style.FILL);
            if (checked) {
                paint.setColor(Ui.PINK); // 绘制时读主题强调色，换主题当场跟
                cv.drawRoundRect(l, t, l + box, t + box, rad, rad, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStrokeWidth(Ui.dp(getContext(), 2.2f));
                paint.setColor(Color.WHITE);
                Path p = TMP_PATH; p.reset();
                p.moveTo(l + box * 0.24f, t + box * 0.52f);
                p.lineTo(l + box * 0.43f, t + box * 0.71f);
                p.lineTo(l + box * 0.78f, t + box * 0.30f);
                cv.drawPath(p, paint);
            } else {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(1f, Ui.dp(getContext(), 1.6f)));
                paint.setColor(focused ? Color.argb(140, 20, 20, 51)
                        : Color.argb(150, 255, 255, 255));
                float inset = paint.getStrokeWidth() / 2f;
                cv.drawRoundRect(l + inset, t + inset,
                        l + box - inset, t + box - inset, rad, rad, paint);
            }
            drawFocusRing(this, cv, paint);
        }

        @Override protected void onFocusChanged(boolean gain, int dir,
                android.graphics.Rect prev) {
            super.onFocusChanged(gain, dir, prev);
            invalidate();
        }
    }

    /** 单选圆：18dp，选中实心圆+白勾，未选空心圈（照 A 子配置 CheckCircle/Radio）。 */
    static final class RadioView extends View {
        boolean checked;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        RadioView(Context c, boolean checked) {
            super(c);
            this.checked = checked;
            setFocusable(false);
            setDuplicateParentStateEnabled(true);
            setElevation(0);
            setStateListAnimator(null);
        }

        void setChecked(boolean v) {
            if (checked == v) return;
            checked = v;
            invalidate();
        }

        @Override protected void onMeasure(int w, int h) {
            int s = Ui.dp(getContext(), 20);
            setMeasuredDimension(s, s);
        }

        @Override protected void onDraw(Canvas cv) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Ui.dp(getContext(), 9);
            boolean focused = parentFocused(this) && !isFocused();
            if (checked) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Ui.PINK);
                cv.drawCircle(cx, cy, r, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                paint.setStrokeWidth(Ui.dp(getContext(), 2));
                paint.setColor(Color.WHITE);
                Path p = TMP_PATH; p.reset();
                p.moveTo(cx - r * 0.48f, cy + r * 0.02f);
                p.lineTo(cx - r * 0.14f, cy + r * 0.38f);
                p.lineTo(cx + r * 0.52f, cy - r * 0.42f);
                cv.drawPath(p, paint);
            } else {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(1f, Ui.dp(getContext(), 1.6f)));
                paint.setColor(focused ? Color.argb(140, 20, 20, 51)
                        : Color.argb(150, 255, 255, 255));
                cv.drawCircle(cx, cy, r - paint.getStrokeWidth() / 2f, paint);
            }
            drawFocusRing(this, cv, paint);
        }

        @Override protected void onFocusChanged(boolean gain, int dir,
                android.graphics.Rect prev) {
            super.onFocusChanged(gain, dir, prev);
            invalidate();
        }
    }

    /** 占比条：底 white 7%，填充实色，圆角半高（照 A ShareBar，高 6/4，无动画）。 */
    static final class ShareBarView extends View {
        float fraction;
        int color;
        final int heightDp;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ShareBarView(Context c, float fraction, int color, int heightDp) {
            super(c);
            this.fraction = Math.max(0f, Math.min(1f, fraction));
            this.color = color;
            this.heightDp = heightDp;
            setFocusable(false);
            setDuplicateParentStateEnabled(true);
            setElevation(0);
            setStateListAnimator(null);
        }

        void setShare(float f) { fraction = Math.max(0f, Math.min(1f, f)); invalidate(); }

        @Override protected void onMeasure(int w, int h) {
            int width = MeasureSpec.getMode(w) == MeasureSpec.UNSPECIFIED
                    ? Ui.dp(getContext(), 48) : MeasureSpec.getSize(w);
            setMeasuredDimension(width, Ui.dp(getContext(), heightDp));
        }

        @Override protected void onDraw(Canvas cv) {
            float width = getWidth(), height = getHeight(), r = height / 2f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(parentFocused(this) ? Color.argb(30, 20, 20, 51)
                    : Color.argb(18, 255, 255, 255));
            cv.drawRoundRect(0, 0, width, height, r, r, paint);
            if (fraction > 0f) {
                paint.setColor(color);
                float fw = Math.max(height, width * fraction);
                cv.drawRoundRect(0, 0, Math.min(width, fw), height, r, r, paint);
            }
        }
    }

    /** 状态点：8dp 实心圆（照 A 备份状态点）。 */
    static final class DotView extends View {
        final int color;
        final int sizeDp;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        DotView(Context c, int color, int sizeDp) {
            super(c);
            this.color = color;
            this.sizeDp = sizeDp;
            setFocusable(false);
            setElevation(0);
            setStateListAnimator(null);
        }

        @Override protected void onMeasure(int w, int h) {
            int s = Ui.dp(getContext(), sizeDp);
            setMeasuredDimension(s, s);
        }

        @Override protected void onDraw(Canvas cv) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            cv.drawCircle(getWidth() / 2f, getHeight() / 2f,
                    Math.min(getWidth(), getHeight()) / 2f, paint);
        }
    }

    /**
     * 取色 SV 面板：高 170、圆角 12，横向白→纯色、纵向透明→黑叠加（照 A ColorPicker）；
     * 方向键步长饱和度/明度 0.04，游标环半径 11（黑 4 + 白 2.5 描边），焦点白框 2.5。
     * Shader 只在色相/尺寸变化时重建，绘制零分配。
     */
    static final class SvView extends View {
        float hue, sat, value;
        Runnable onChange;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private LinearGradient hueGrad, shadeGrad;
        private float gradHue = -1f;
        private int gradW, gradH;

        SvView(Context c, float hue, float sat, float value) {
            super(c);
            this.hue = hue; this.sat = sat; this.value = value;
            setFocusable(true);
            setFocusableInTouchMode(false);
            setElevation(0);
            setStateListAnimator(null);
        }

        int color() {
            return Color.HSVToColor(new float[]{hue, sat, value});
        }

        void setHsv(float h, float s, float v) {
            hue = h;
            sat = Math.max(0f, Math.min(1f, s));
            value = Math.max(0f, Math.min(1f, v));
            invalidate();
            if (onChange != null) onChange.run();
        }

        @Override protected void onDraw(Canvas cv) {
            float width = getWidth(), height = getHeight();
            float rad = Ui.dp(getContext(), Ui.cornerDp(12));
            if (hueGrad == null || gradHue != hue || gradW != getWidth()
                    || gradH != getHeight()) {
                gradHue = hue; gradW = getWidth(); gradH = getHeight();
                hueGrad = new LinearGradient(0, 0, width, 0,
                        Color.WHITE, Color.HSVToColor(new float[]{hue, 1f, 1f}),
                        Shader.TileMode.CLAMP);
                shadeGrad = new LinearGradient(0, 0, 0, height,
                        Color.TRANSPARENT, Color.BLACK, Shader.TileMode.CLAMP);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(hueGrad);
            cv.drawRoundRect(0, 0, width, height, rad, rad, paint);
            paint.setShader(shadeGrad);
            cv.drawRoundRect(0, 0, width, height, rad, rad, paint);
            paint.setShader(null);
            if (isFocused()) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Ui.dp(getContext(), 2.5f));
                paint.setColor(Ui.focusColor()); // 跟焦点样式走，不写死白框
                float inset = paint.getStrokeWidth() / 2f;
                cv.drawRoundRect(inset, inset, width - inset, height - inset,
                        rad, rad, paint);
            }
            float ringR = Ui.dp(getContext(), 11);
            // 游标环贴边时收进面板内，不被裁掉一半
            float cx = Math.max(ringR, Math.min(width - ringR, sat * width));
            float cy = Math.max(ringR, Math.min(height - ringR, (1f - value) * height));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Ui.dp(getContext(), 4));
            paint.setColor(Color.argb(89, 0, 0, 0));
            cv.drawCircle(cx, cy, ringR, paint);
            paint.setStrokeWidth(Ui.dp(getContext(), 2.5f));
            paint.setColor(Color.WHITE);
            cv.drawCircle(cx, cy, ringR, paint);
        }

        @Override protected void onFocusChanged(boolean gain, int dir,
                android.graphics.Rect prev) {
            super.onFocusChanged(gain, dir, prev);
            invalidate(); // 焦点框出现/消失当场重绘
        }
    }

    /** 色相条：高 22、圆角 11，七段彩虹，方向键步长 6°（照 A HueStops）。 */
    static final class HueView extends View {
        float hue;
        Runnable onChange;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private LinearGradient grad;
        private int gradW;

        HueView(Context c, float hue) {
            super(c);
            this.hue = hue;
            setFocusable(true);
            setFocusableInTouchMode(false);
            setElevation(0);
            setStateListAnimator(null);
        }

        void setHue(float h) {
            hue = h;
            invalidate();
            if (onChange != null) onChange.run();
        }

        @Override protected void onDraw(Canvas cv) {
            float width = getWidth(), height = getHeight(), r = height / 2f;
            if (grad == null || gradW != getWidth()) {
                gradW = getWidth();
                grad = new LinearGradient(0, 0, width, 0,
                        new int[]{0xFFFF0000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF,
                                0xFF0000FF, 0xFFFF00FF, 0xFFFF0000},
                        null, Shader.TileMode.CLAMP);
            }
            paint.setStyle(Paint.Style.FILL);
            paint.setShader(grad);
            cv.drawRoundRect(0, 0, width, height, r, r, paint);
            paint.setShader(null);
            float cx = Math.max(r, Math.min(width - r, hue / 360f * width));
            paint.setColor(Color.HSVToColor(new float[]{hue, 1f, 1f}));
            cv.drawCircle(cx, r, r - Ui.dp(getContext(), 3), paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Ui.dp(getContext(), 2.5f));
            paint.setColor(Color.WHITE);
            cv.drawCircle(cx, r, r - Ui.dp(getContext(), 2), paint);
            if (isFocused()) {
                paint.setStrokeWidth(Ui.dp(getContext(), 2.5f));
                paint.setColor(Ui.focusColor()); // 跟焦点样式走，不写死白框
                float inset = paint.getStrokeWidth() / 2f;
                cv.drawRoundRect(inset, inset, width - inset, height - inset,
                        r, r, paint);
            }
        }

        @Override protected void onFocusChanged(boolean gain, int dir,
                android.graphics.Rect prev) {
            super.onFocusChanged(gain, dir, prev);
            invalidate();
        }
    }

    /**
     * 首页布局迷你示意图（照 A TvThemePane 四种版式几何）：
     * 0 海报墙=四张等高竖卡 72 高；1 奇异果=大横幅 44 高（权重1.9）+右侧两卡 19 高+海报行 22；
     * 2 腾讯=横幅 44 高橙框+右侧三小图 26×11+横版卡行；3 Emby=深绿横幅+队列三条 12 高
     * +胶片齿孔 8×5 十个+卡行。静态绘制，无动画。
     */
    static final class LayoutDiagramView extends View {
        final int kind;
        final int fill, line;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        LayoutDiagramView(Context c, int kind, int fill, int line) {
            super(c);
            this.kind = kind;
            this.fill = fill;
            this.line = line;
            setFocusable(false);
            setElevation(0);
            setStateListAnimator(null);
        }

        private void box(Canvas cv, float l, float t, float r, float b,
                         int color, float radDp, int strokeColor, float strokeDp) {
            float rad = Ui.dp(getContext(), Ui.cornerDp(radDp));
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(color);
            cv.drawRoundRect(l, t, r, b, rad, rad, paint);
            if (strokeColor != 0) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Ui.dp(getContext(), strokeDp));
                paint.setColor(strokeColor);
                float inset = paint.getStrokeWidth() / 2f;
                cv.drawRoundRect(l + inset, t + inset, r - inset, b - inset,
                        rad, rad, paint);
            }
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth();
            float gap = Ui.dp(getContext(), 6);
            // 四种示意图内容高不同（72/72/72/约87）：统一贴底对齐，
            // 并排卡片底边齐，不一高一低悬空。
            float contentH = Ui.dp(getContext(), kind == 3 ? 87 : 72);
            if (getHeight() > contentH) cv.translate(0, getHeight() - contentH);
            if (kind == 0) {
                float cw = (w - gap * 3) / 4f;
                float h = Ui.dp(getContext(), 72);
                for (int i = 0; i < 4; i++) {
                    float l = i * (cw + gap);
                    box(cv, l, 0, l + cw, h, fill, 8, i == 0 ? Color.WHITE : 0, 2);
                }
            } else if (kind == 1) {
                float bannerW = (w - gap) * 1.9f / 2.9f;
                float bh = Ui.dp(getContext(), 44);
                box(cv, 0, 0, bannerW, bh, fill, 8, Color.WHITE, 2);
                float sideL = bannerW + gap;
                float sideH = Ui.dp(getContext(), 19);
                box(cv, sideL, 0, w, sideH, fill, 6, 0, 0);
                box(cv, sideL, bh - sideH, w, bh, fill, 6, 0, 0);
                float rowT = bh + gap, rowH = Ui.dp(getContext(), 22);
                float cw = (w - gap * 3) / 4f;
                for (int i = 0; i < 4; i++) {
                    float l = i * (cw + gap);
                    box(cv, l, rowT, l + cw, rowT + rowH, fill, 6, 0, 0);
                }
            } else if (kind == 2) {
                float bh = Ui.dp(getContext(), 44);
                box(cv, 0, 0, w, bh, fill, 8, 0xFFFF7A1A, 2);
                float thumbW = Ui.dp(getContext(), 26), thumbH = Ui.dp(getContext(), 11);
                float thumbL = w - Ui.dp(getContext(), 6) - thumbW;
                float step = thumbH + Ui.dp(getContext(), 3);
                float top = (bh - (step * 2 + thumbH)) / 2f;
                for (int i = 0; i < 3; i++) {
                    float t = top + i * step;
                    box(cv, thumbL, t, thumbL + thumbW, t + thumbH,
                            line, 3, i == 0 ? 0xFFFF7A1A : 0, 1.5f);
                }
                float rowT = bh + gap, rowH = Ui.dp(getContext(), 22);
                float cw = (w - gap * 2) / 3f;
                for (int i = 0; i < 3; i++) {
                    float l = i * (cw + gap);
                    box(cv, l, rowT, l + cw, rowT + rowH, fill, 6, 0, 0);
                }
            } else {
                int green = 0xFF0E2418, greenLine = 0xFF52B54B, tooth = 0xFF2E4A38;
                float bannerW = (w - gap) * 1.9f / 2.9f;
                float bh = Ui.dp(getContext(), 44);
                box(cv, 0, 0, bannerW, bh, green, 8, Color.WHITE, 2);
                float sideL = bannerW + gap;
                float itemH = Ui.dp(getContext(), 12);
                float itemGap = Ui.dp(getContext(), 4);
                for (int i = 0; i < 3; i++) {
                    float t = i * (itemH + itemGap);
                    box(cv, sideL, t, w, t + itemH, green, 4, greenLine, 1);
                }
                float toothT = bh + gap;
                float toothW = Ui.dp(getContext(), 8), toothH = Ui.dp(getContext(), 5);
                float pad = Ui.dp(getContext(), 4);
                float span = w - pad * 2 - toothW;
                for (int i = 0; i < 10; i++) {
                    float l = pad + span * i / 9f;
                    box(cv, l, toothT, l + toothW, toothT + toothH, tooth, 2, 0, 0);
                }
                float rowT = toothT + toothH + Ui.dp(getContext(), 4);
                float rowH = Ui.dp(getContext(), 22);
                float cw = (w - gap * 2) / 3f;
                for (int i = 0; i < 3; i++) {
                    float l = i * (cw + gap);
                    box(cv, l, rowT, l + cw, rowT + rowH, green, 6, 0, 0);
                }
            }
        }
    }

    /** Trakt 头像底：46dp 红圆 #ED1C24 + 首字 / 圆环勾（照 A Avatar，图片加载成功才盖上）。 */
    static final class AvatarBaseView extends View {
        final String initial;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        AvatarBaseView(Context c, String initial) {
            super(c);
            this.initial = initial;
            setFocusable(false);
            setElevation(0);
            setStateListAnimator(null);
        }

        @Override protected void onDraw(Canvas cv) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Math.min(cx, cy);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0xFFED1C24);
            cv.drawCircle(cx, cy, r, paint);
            if (initial != null && !initial.isEmpty()) {
                paint.setColor(Color.WHITE);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                paint.setStyle(Paint.Style.FILL);
                paint.setTextSize(Math.min(Ui.sp(getContext(), 19), r * 0.82f));
                Paint.FontMetrics fm = paint.getFontMetrics();
                cv.drawText(initial, cx, cy - (fm.ascent + fm.descent) / 2f, paint);
            } else {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Ui.dp(getContext(), 2.5f));
                paint.setColor(Color.WHITE);
                cv.drawCircle(cx, cy, r * 0.56f, paint);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);
                Path p = TMP_PATH; p.reset();
                float s = r * 0.34f;
                p.moveTo(cx - s * 0.55f, cy + s * 0.05f);
                p.lineTo(cx - s * 0.15f, cy + s * 0.45f);
                p.lineTo(cx + s * 0.6f, cy - s * 0.45f);
                cv.drawPath(p, paint);
            }
        }
    }
}
