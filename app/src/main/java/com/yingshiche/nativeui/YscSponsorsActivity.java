package com.yingshiche.nativeui;

import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 赞助荣誉墙：换回原来的样式（与手机端同一套）——左侧顶部荣誉卡
 * （金色勋章 + 头像叠排 + 更新药丸）+ 说明组，右侧「赞助者」分组
 * 名单行（头像 + 名字/留言 + 金属名次徽章 + #名次）。
 * 名单与官网 sponsors.json 同步；前三名未满时虚位以待占位，
 * 有人上榜自动顶掉。遥控方向键在名单行间移动，页面随焦点滚动。
 */
public class YscSponsorsActivity extends TvActivity {
    // 原样式深色档金色（手机端 dark 分支同值）
    private static final int GOLD = 0xFFE6C27A;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private LinearLayout content;

    private static class Entry {
        final String name, amount, message;
        Entry(String name, String amount, String message) {
            this.name = name; this.amount = amount; this.message = message;
        }
    }

    private static class Data {
        String description = "", note = "", updatedAt = "";
        final List<Entry> entries = new ArrayList<>();
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setPadding(Ui.dp(this, 48), Ui.dp(this, 28), Ui.dp(this, 48), Ui.dp(this, 28));

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Ui.text(this, "赞助荣誉墙", 28, Ui.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(title, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button site = Ui.capsule(this, "官网");
        site.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://yingshiche.pages.dev/")));
            } catch (Throwable t) {
                Toast.makeText(this, "无法打开链接，请使用浏览器访问",
                        Toast.LENGTH_SHORT).show();
            }
        });
        titleRow.addView(site, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 44)));
        root.addView(titleRow);

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        cLp.topMargin = Ui.dp(this, 16);
        root.addView(content, cLp);
        setContentView(root);
        render(null, false);
        load();
    }

    private void load() {
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(
                        "https://yingshiche.pages.dev/sponsors.json").openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setRequestProperty("Cache-Control", "no-cache");
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(
                        c.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                } finally {
                    c.disconnect();
                }
                JSONObject rootJson = new JSONObject(sb.toString());
                Data data = new Data();
                data.description = rootJson.optString("description");
                data.note = rootJson.optString("note");
                data.updatedAt = rootJson.optString("updatedAt");
                JSONArray arr = rootJson.optJSONArray("entries");
                if (arr != null) {
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject e = arr.optJSONObject(i);
                        if (e == null) continue;
                        String name = e.optString("name");
                        data.entries.add(new Entry(
                                name.isEmpty() ? "热心朋友" : name,
                                e.optString("amount"), e.optString("message")));
                    }
                }
                handler.post(() -> render(data, false));
            } catch (Throwable t) {
                handler.post(() -> render(null, true));
            }
        }, "ysc-sponsors").start();
    }

    /** 前三名没满时虚位以待占位（与官网/手机端一致）。 */
    private static List<Entry> rowsOf(Data data) {
        List<Entry> rows = new ArrayList<>();
        if (data != null) rows.addAll(data.entries);
        while (rows.size() < 3) rows.add(null);
        return rows;
    }

    private void render(Data data, boolean failed) {
        content.removeAllViews();
        boolean loading = data == null && !failed;

        // 左列：荣誉卡 + 说明组（原宽屏 aside 布局）
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.addView(headerCard(data, loading), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        noteLp.topMargin = Ui.dp(this, 18);
        left.addView(noteGroup(data, failed), noteLp);
        content.addView(left, new LinearLayout.LayoutParams(
                Ui.dp(this, 400), LinearLayout.LayoutParams.MATCH_PARENT));

        // 右列：「赞助者」分组名单
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.addView(groupLabel("赞助者"));
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundBg(Ui.cardColor(), 0, 0, 16));
        card.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        View firstFocus = null;
        if (loading) {
            card.addView(messageRow("正在同步赞助名单…"));
        } else if (failed) {
            card.addView(messageRow("赞助名单同步失败，检查网络后点下方重试。"));
        } else {
            List<Entry> rows = rowsOf(data);
            for (int i = 0; i < rows.size(); i++) {
                View row = sponsorRow(i + 1, rows.get(i));
                card.addView(row, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
                if (firstFocus == null) firstFocus = row;
                if (i < rows.size() - 1) card.addView(divider());
            }
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(card);
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        scLp.topMargin = Ui.dp(this, 8);
        right.addView(scroll, scLp);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        rLp.leftMargin = Ui.dp(this, 24);
        content.addView(right, rLp);

        if (firstFocus != null) {
            View target = firstFocus;
            target.post(target::requestFocus);
        }
    }

    // ---------------------------------------------------------- 荣誉卡

    /** 顶部荣誉卡：金色光晕 + 同心圆底纹、金属勋章、头像叠排、更新药丸。 */
    private View headerCard(Data data, boolean loading) {
        GlowLayout card = new GlowLayout();
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setBackground(roundBg(Ui.cardColor(),
                Color.argb(87, 230, 194, 122), Ui.dp(this, 1), 16));
        int pad = Ui.dp(this, 20);
        card.setPadding(pad, pad, pad, pad);

        MedalView medal = new MedalView();
        card.addView(medal, new LinearLayout.LayoutParams(
                Ui.dp(this, 68), Ui.dp(this, 68)));

        TextView title = Ui.text(this, "赞助荣誉墙", 17, Ui.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tLp = wrap();
        tLp.topMargin = Ui.dp(this, 10);
        card.addView(title, tLp);

        List<Entry> entries = data == null ? new ArrayList<>() : data.entries;
        String sub;
        if (loading) sub = "正在同步赞助名单…";
        else if (entries.isEmpty())
            sub = data != null && !data.note.isEmpty() ? data.note : "虚位以待，等你来上榜。";
        else sub = entries.size() + " 位赞助者 · 感谢每一位支持影视车的朋友";
        TextView subTv = Ui.text(this, sub, 12.5f, Ui.MUTED);
        subTv.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams sLp = wrap();
        sLp.topMargin = Ui.dp(this, 4);
        card.addView(subTv, sLp);

        // 头像叠排：前 6 位，38dp 头像、30dp 步进重叠，带卡底色描边圈
        List<Entry> shown = rowsOf(data);
        if (shown.size() > 6) shown = shown.subList(0, 6);
        FrameLayout stack = new FrameLayout(this);
        int avatar = Ui.dp(this, 38), step = Ui.dp(this, 30);
        for (int i = 0; i < shown.size(); i++) {
            FrameLayout ring = new FrameLayout(this);
            ring.setBackground(circleBg(Ui.cardColor()));
            View inner = avatarView(shown.get(i), 34);
            FrameLayout.LayoutParams iLp = new FrameLayout.LayoutParams(
                    Ui.dp(this, 34), Ui.dp(this, 34), Gravity.CENTER);
            ring.addView(inner, iLp);
            FrameLayout.LayoutParams rLp = new FrameLayout.LayoutParams(avatar, avatar);
            rLp.leftMargin = step * i;
            stack.addView(ring, rLp);
        }
        LinearLayout.LayoutParams stackLp = new LinearLayout.LayoutParams(
                avatar + step * (shown.size() - 1), avatar);
        stackLp.topMargin = Ui.dp(this, 14);
        card.addView(stack, stackLp);

        String pillText = data != null && !data.updatedAt.isEmpty()
                ? "名单更新于 " + data.updatedAt : "虚位以待 · 等你来上榜";
        TextView pill = Ui.text(this, pillText, 11, GOLD);
        pill.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        pill.setGravity(Gravity.CENTER);
        pill.setBackground(roundBg(Color.argb(33, 230, 194, 122),
                Color.argb(71, 230, 194, 122), Ui.dp(this, 1), 999));
        pill.setPadding(Ui.dp(this, 10), Ui.dp(this, 3),
                Ui.dp(this, 10), Ui.dp(this, 3));
        LinearLayout.LayoutParams pLp = wrap();
        pLp.topMargin = Ui.dp(this, 12);
        card.addView(pill, pLp);
        return card;
    }

    /** 荣誉卡底纹：金色径向光晕 + 三圈同心圆（原样式 drawBehind）。 */
    private class GlowLayout extends LinearLayout {
        GlowLayout() {
            super(YscSponsorsActivity.this);
            setWillNotDraw(false);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() * 0.5f, cy = Ui.dp(getContext(), 54);
            float radius = getWidth() * 0.55f;
            Path clip = new Path();
            clip.addRoundRect(new RectF(0, 0, getWidth(), getHeight()),
                    Ui.dp(getContext(), 16), Ui.dp(getContext(), 16), Path.Direction.CW);
            canvas.save();
            canvas.clipPath(clip);
            Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
            glow.setShader(new RadialGradient(cx, cy, radius,
                    new int[]{Color.argb(41, 230, 194, 122),
                            Color.argb(10, 230, 194, 122), Color.TRANSPARENT},
                    new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, radius, glow);
            Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(Ui.dp(getContext(), 1) * 0.6f);
            ring.setColor(Color.argb(20, 230, 194, 122));
            for (int r : new int[]{48, 76, 108})
                canvas.drawCircle(cx, cy, Ui.dp(getContext(), r), ring);
            canvas.restore();
        }
    }

    /** 金属勋章：金环渐变 + 深色内芯 + 金色爱心。 */
    private class MedalView extends View {
        MedalView() { super(YscSponsorsActivity.this); }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f, r = Math.min(w, h) / 2f;
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setShader(new LinearGradient(0, 0, w, h,
                    new int[]{0xFFFFF0C4, 0xFFE0B45A, 0xFF9C6D22},
                    null, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, r, paint);
            paint.setShader(new LinearGradient(0, 0, 0, h,
                    new int[]{0xFF262118, 0xFF14120E}, null, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, r - Ui.dp(getContext(), 3), paint);
            // 爱心（原勋章中央 Favorite 图标）
            float s = Ui.dp(getContext(), 30) / 24f;
            canvas.save();
            canvas.translate(cx - 12 * s, cy - 12 * s);
            canvas.scale(s, s);
            Path heart = new Path();
            heart.moveTo(12f, 21.35f);
            heart.cubicTo(10.55f, 20.03f, 2f, 15.4f, 2f, 8.5f);
            heart.cubicTo(2f, 5.42f, 4.42f, 3f, 7.5f, 3f);
            heart.cubicTo(9.24f, 3f, 10.91f, 3.81f, 12f, 5.09f);
            heart.cubicTo(13.09f, 3.81f, 14.76f, 3f, 16.5f, 3f);
            heart.cubicTo(19.58f, 3f, 22f, 5.42f, 22f, 8.5f);
            heart.cubicTo(22f, 15.4f, 13.45f, 20.03f, 12f, 21.35f);
            heart.close();
            Paint hp = new Paint(Paint.ANTI_ALIAS_FLAG);
            hp.setColor(GOLD);
            canvas.drawPath(heart, hp);
            canvas.restore();
        }
    }

    // ---------------------------------------------------------- 名单行

    private View sponsorRow(int rank, Entry entry) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setFocusable(true);
        row.setBackground(rowBg());
        row.setMinimumHeight(Ui.dp(this, 64));
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 10),
                Ui.dp(this, 12), Ui.dp(this, 10));

        row.addView(avatarView(entry, 40), new LinearLayout.LayoutParams(
                Ui.dp(this, 40), Ui.dp(this, 40)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = Ui.text(this, entry == null ? "虚位以待" : entry.name, 15,
                entry == null ? Ui.MUTED : Ui.TEXT);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name);
        String subtitle;
        if (entry == null) subtitle = "虚位以待 · 等你来上榜";
        else if (!entry.message.isEmpty() && !entry.amount.isEmpty())
            subtitle = entry.amount + " · " + entry.message;
        else if (!entry.message.isEmpty()) subtitle = entry.message;
        else if (!entry.amount.isEmpty()) subtitle = entry.amount;
        else subtitle = "感谢支持影视车";
        TextView sub = Ui.text(this, subtitle, 12, Ui.MUTED);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams subLp = wrap();
        subLp.topMargin = Ui.dp(this, 2);
        texts.addView(sub, subLp);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tLp.leftMargin = Ui.dp(this, 14);
        row.addView(texts, tLp);

        BadgeView badge = new BadgeView(rank, entry == null);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 24), Ui.dp(this, 24));
        bLp.leftMargin = Ui.dp(this, 10);
        row.addView(badge, bLp);

        TextView rankTv = Ui.text(this, "#" + rank, 12,
                Color.argb(191, Color.red(Ui.MUTED),
                        Color.green(Ui.MUTED), Color.blue(Ui.MUTED)));
        rankTv.setTypeface(Typeface.MONOSPACE);
        rankTv.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        rankTv.setMinWidth(Ui.dp(this, 26));
        LinearLayout.LayoutParams rkLp = wrap();
        rkLp.leftMargin = Ui.dp(this, 6);
        row.addView(rankTv, rkLp);
        return row;
    }

    /** 名次小徽章：前三金/银/铜金属色，其余钛银；虚位以待用空心环。 */
    private class BadgeView extends View {
        private final int rank;
        private final boolean placeholder;

        BadgeView(int rank, boolean placeholder) {
            super(YscSponsorsActivity.this);
            this.rank = rank;
            this.placeholder = placeholder;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int hi, mid, deep;
            switch (rank) {
                case 1: hi = 0xFFFFF0C2; mid = 0xFFE0B45A; deep = 0xFF96681D; break;
                case 2: hi = 0xFFF4F7FC; mid = 0xFFBAC5D8; deep = 0xFF6B778C; break;
                case 3: hi = 0xFFFFDFD2; mid = 0xFFD99A82; deep = 0xFF8F543F; break;
                default: hi = 0xFFDCEBFF; mid = 0xFF93B3DB; deep = 0xFF526D91; break;
            }
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f, r = Math.min(w, h) / 2f;
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setShader(new LinearGradient(0, 0, w, h,
                    new int[]{hi, mid, deep}, null, Shader.TileMode.CLAMP));
            if (placeholder) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Ui.dp(getContext(), 2) * 0.8f);
                canvas.drawCircle(cx, cy, r * 0.92f, paint);
                return;
            }
            canvas.drawCircle(cx, cy, r, paint);
            paint.setShader(new LinearGradient(0, 0, 0, h,
                    new int[]{0xFF282217, 0xFF17130D}, null, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, r * 0.78f, paint);
            // 中央四芒星，和贡献者徽章同一徽纹
            float outer = r * 0.5f, inner = r * 0.15f;
            Path star = new Path();
            star.moveTo(cx, cy - outer);
            star.quadTo(cx + inner * 0.55f, cy - inner * 0.55f, cx + outer, cy);
            star.quadTo(cx + inner * 0.55f, cy + inner * 0.55f, cx, cy + outer);
            star.quadTo(cx - inner * 0.55f, cy + inner * 0.55f, cx - outer, cy);
            star.quadTo(cx - inner * 0.55f, cy - inner * 0.55f, cx, cy - outer);
            star.close();
            paint.setShader(new LinearGradient(0, 0, w, h,
                    new int[]{hi, mid, deep}, null, Shader.TileMode.CLAMP));
            canvas.drawPath(star, paint);
        }
    }

    /** 头像：金色淡底 + 首字，虚位以待为灰底问号。 */
    private View avatarView(Entry entry, int sizeDp) {
        TextView tv = Ui.text(this,
                entry == null ? "?" : entry.name.substring(0, 1), 15,
                entry == null
                        ? Color.argb(166, Color.red(Ui.MUTED),
                                Color.green(Ui.MUTED), Color.blue(Ui.MUTED))
                        : GOLD);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(circleBg(entry == null
                ? Ui.chipColor() : Color.argb(56, 230, 194, 122)));
        tv.setLayoutParams(new LinearLayout.LayoutParams(
                Ui.dp(this, sizeDp), Ui.dp(this, sizeDp)));
        return tv;
    }

    // ---------------------------------------------------------- 说明组

    private View noteGroup(Data data, boolean failed) {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        group.addView(groupLabel("说明"));
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(roundBg(Ui.cardColor(), 0, 0, 16));
        int padH = Ui.dp(this, 16), padV = Ui.dp(this, 14);
        card.setPadding(padH, padV, padH, padV);
        String desc = data != null && !data.description.isEmpty()
                ? data.description
                : "感谢每一位支持影视车的朋友。是你们的喜爱与鼓励，让影视车一步步变得更好；每一份支持，我们都记在心里。";
        TextView descTv = Ui.text(this, desc, 13, Ui.MUTED);
        descTv.setLineSpacing(Ui.dp(this, 6), 1f);
        card.addView(descTv);
        if (failed) {
            TextView retry = Ui.text(this, "重新同步", 13, Ui.PINK);
            retry.setTypeface(Typeface.DEFAULT_BOLD);
            retry.setFocusable(true);
            retry.setBackground(rowBg());
            retry.setPadding(Ui.dp(this, 8), Ui.dp(this, 4),
                    Ui.dp(this, 8), Ui.dp(this, 4));
            retry.setOnClickListener(v -> {
                render(null, false);
                load();
            });
            LinearLayout.LayoutParams rLp = wrap();
            rLp.topMargin = Ui.dp(this, 10);
            card.addView(retry, rLp);
            retry.post(retry::requestFocus);
        }
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = Ui.dp(this, 8);
        group.addView(card, cLp);
        TextView footer = Ui.text(this, "感谢支持，影视车会继续变得更好。", 12, Ui.MUTED);
        LinearLayout.LayoutParams fLp = wrap();
        fLp.topMargin = Ui.dp(this, 8);
        fLp.leftMargin = Ui.dp(this, 4);
        group.addView(footer, fLp);
        return group;
    }

    // ---------------------------------------------------------- 小件

    private TextView groupLabel(String text) {
        TextView tv = Ui.text(this, text, 13, Ui.MUTED);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(Ui.dp(this, 4), 0, 0, 0);
        return tv;
    }

    private View messageRow(String text) {
        TextView tv = Ui.text(this, text, 13, Ui.MUTED);
        tv.setGravity(Gravity.CENTER);
        tv.setMinimumHeight(Ui.dp(this, 64));
        tv.setPadding(Ui.dp(this, 16), Ui.dp(this, 14),
                Ui.dp(this, 16), Ui.dp(this, 14));
        return tv;
    }

    private View divider() {
        View v = new View(this);
        int line = Ui.lineColor();
        v.setBackgroundColor(Color.argb(90, Color.red(line),
                Color.green(line), Color.blue(line)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(this, 1));
        lp.leftMargin = Ui.dp(this, 68);
        v.setLayoutParams(lp);
        return v;
    }

    /** 名单行焦点框：原 TV 样式 2.5dp 描边圆角 12。 */
    private StateListDrawable rowBg() {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused},
                roundBg(Color.TRANSPARENT, Ui.focusColor(),
                        Math.max(1, Ui.dp(this, 3) * 5 / 6), 12));
        s.addState(new int[]{}, roundBg(Color.TRANSPARENT, 0, 0, 12));
        return s;
    }

    private GradientDrawable roundBg(int fill, int stroke, int strokeW, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(Ui.dp(this, radiusDp));
        if (strokeW > 0) d.setStroke(strokeW, stroke);
        return d;
    }

    private GradientDrawable circleBg(int fill) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fill);
        return d;
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
