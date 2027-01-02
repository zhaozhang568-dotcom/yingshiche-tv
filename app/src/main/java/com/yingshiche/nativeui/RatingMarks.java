package com.yingshiche.nativeui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

/** 评分源图标，照原版 A RatingMarks：豆瓣翠绿圆角「豆」徽，
 *  其余六源用原版精灵图 tmdb_rating_marks 按格裁切
 *  （imdb/trakt/tmdb/letterboxd/tomatoes/popcorn），15dp 与原版对齐。 */
final class RatingMarks {
    private RatingMarks() {}

    private static Bitmap sprite;
    private static boolean spriteTried;
    private static final Bitmap[] cuts = new Bitmap[6]; // 切图缓存不每绑重切

    private static int tile(String source) {
        switch (source == null ? "" : source) {
            case "imdb": return 0;
            case "trakt": return 1;
            case "tmdb": return 2;
            case "letterboxd": return 3;
            case "tomatoes": return 4;
            case "popcorn": return 5;
            default: return -1;
        }
    }

    private static Bitmap sprite(Context c) {
        if (!spriteTried) {
            spriteTried = true;
            try {
                Bitmap b = BitmapFactory.decodeResource(
                        c.getResources(), R.drawable.tmdb_rating_marks);
                if (b != null && b.getHeight() > 0
                        && b.getWidth() >= b.getHeight() * 6) sprite = b;
            } catch (Throwable ignored) {}
        }
        return sprite;
    }

    /** 图标 View；无图标的源返回 null，调用方回退文字简称。 */
    static View mark(Context c, String source, float sizeDp) {
        int size = Ui.dp(c, sizeDp);
        if ("douban".equals(source)) {
            TextView tv = new TextView(c);
            tv.setText("豆");
            tv.setTextColor(Color.WHITE);
            // 47：徽标字号跟字体档（旧版裸 dp 数当 sp、不跟档）
            tv.setTextSize(Ui.sp(c, sizeDp * 0.64f));
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setGravity(Gravity.CENTER);
            tv.setIncludeFontPadding(false);
            tv.setSingleLine(true);
            tv.setPadding(0, 0, 0, 0);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF00B51D);
            bg.setCornerRadius(size * 0.24f);
            tv.setBackground(bg);
            tv.setLayoutParams(new android.widget.LinearLayout.LayoutParams(size, size));
            return tv;
        }
        int t = tile(source);
        Bitmap sp = t >= 0 ? sprite(c) : null;
        if (sp == null) return null;
        int cell = sp.getHeight();
        Bitmap cut = cuts[t];
        if (cut == null || cut.isRecycled()) {
            cut = Bitmap.createBitmap(sp, t * cell, 0, cell, cell);
            cuts[t] = cut;
        }
        ImageView iv = new ImageView(c);
        iv.setImageBitmap(cut);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        iv.setLayoutParams(new android.widget.LinearLayout.LayoutParams(size, size));
        return iv;
    }
}
