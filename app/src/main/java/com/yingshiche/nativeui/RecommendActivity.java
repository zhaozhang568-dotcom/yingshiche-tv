package com.yingshiche.nativeui;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Executors;

/**
 * 追剧推荐整页，照原版 A RecommendScreen 全量搬原生 View：
 * 横幅双卡（TV 不自动轮播，照 A 流畅版）随纵向列表一起滚走；
 * 主货架（今日剧集精选/热门电影/国产热播/热播综艺/人气动漫/国漫热番）
 * 与影业厂牌/国产剧场/流媒体厂牌/口碑典藏按 A 顺序穿插；
 * 卡型照 A：16:9 logo 宽幕卡、2:3 纯海报卡、16:9 剧照卡、3 海报扇形片单卡、
 * 厂牌卡；分区头「全部 ›」进二级页（左栏+海报墙/宽幕画廊，分页 24）。
 * 点条目照 A 先进 TMDB 详情页（TmdbDetailActivity，豆瓣条目同页豆瓣资料填充），
 * 详情页「搜索播放」走全站搜索，全部站源搜片名。
 * 无模糊无阴影无动画，焦点原生白框只圈图。
 */
public class RecommendActivity extends TvActivity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io =
            Executors.newFixedThreadPool(Ui.lite32() ? 2 : 4);

    private static final int ROW_HERO = 0, ROW_SHELF = 1, ROW_COMPANIES = 2,
            ROW_THEATER = 3, ROW_STUDIOS = 4, ROW_COLLECTOR = 5,
            ROW_ERROR = 6, ROW_HINT = 7;

    private static class Row {
        int type;
        RecommendData.Shelf shelf;
        List<RecommendData.Item> items; // null=加载中
        List<RecommendData.Entry> entries;
        Map<String, List<RecommendData.Item>> deckItems = new HashMap<>();
        Map<String, String> backdrops = new HashMap<>();
        List<RecommendData.Shelf> deckShelves;
        Row(int type) { this.type = type; }
    }

    private Button backBtn, refreshBtn;
    private RecyclerView list;
    private RowAdapter adapter;
    private final List<Row> rows = new ArrayList<>();
    private int generation = 0;
    private boolean heroFocusedOnce = false;
    // 本轮加载的全部后台任务：刷新/退出时取消，旧任务不再占线程池堵新一轮
    private final List<Future<?>> loadFutures = new ArrayList<>();
    private String boundKey = "", boundName = "";

    // 二级页
    private FrameLayout shelfOverlay;
    private RecommendData.Shelf openShelf;
    private final List<RecommendData.Item> shelfItems = new ArrayList<>();
    private GridAdapter gridAdapter;
    private RecyclerView shelfGrid;
    private TextView shelfCountTv, shelfMoreBtn;
    private Button shelfBackBtn;
    private int shelfPage = 0;
    private boolean shelfLoading = false, shelfHasMore = true, shelfError = false;
    // 二级页代次：关/重开同一货架时旧页结果不许串进来（旧版只比 shelf 对象，
    // 同一对象重开身份相同，旧结果会改新页的 page/loading 状态）
    private int shelfGeneration = 0;
    private int returnRow = -1, returnPos = 0;
    // 37：刷新前焦点行列，数据回来焦点真丢了才落回原位
    private int pendingFocusRow = -1, pendingFocusPos = 0;
    private long pendingFocusKeySeq = -1;

    /** 50：卡宽按实际屏宽 dp 等比（1280 设计稿为基准，正常电视
     *  AutoSize 下恒为 1 不改长相；密度异常/分屏时不写死溢出）。 */
    private int screenDpW() {
        float density = getResources().getDisplayMetrics().density;
        return density > 0
                ? Math.round(Ui.realMetrics(this).widthPixels / density)
                : 1280;
    }

    private int scaledCardW(int designDp) {
        float scale = Math.max(0.8f, Math.min(1.2f, screenDpW() / 1280f));
        return Math.round(designDp * scale);
    }

    /** 文字行最小高随字体档（48/50：固定行高放大裁切）。 */
    private int textRowH(int designDp) {
        return Ui.dp(this, Math.round(designDp * Ui.sp(this, 1f)));
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        boundKey = Prefs.str("recommendBoundSourceKey", "");
        boundName = Prefs.str("recommendBoundSourceName", "");
        buildUi();
        backBtn.requestFocus();
        loadAll(false);
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.TOP | Gravity.START);
        int pad = Ui.dp(this, 28);
        col.setPadding(pad, Ui.dp(this, 10), pad, 0);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(Ui.wordmark(this));
        TextView title = Ui.text(this, "追剧推荐", 24, Ui.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = Ui.dp(this, 18);
        header.addView(title, tlp);
        View spacer = new View(this);
        header.addView(spacer, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        refreshBtn = Ui.capsule(this, "刷新");
        refreshBtn.setOnClickListener(v -> loadAll(true));
        header.addView(refreshBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 38)));
        backBtn = Ui.capsule(this, "返回");
        backBtn.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 38));
        blp.leftMargin = Ui.dp(this, 12);
        header.addView(backBtn, blp);
        col.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 48)));

        list = new RecyclerView(this);
        list.setLayoutManager(new LinearLayoutManager(this));
        Ui.tune(list);
        adapter = new RowAdapter();
        list.setAdapter(adapter);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        llp.topMargin = Ui.dp(this, 10);
        col.addView(list, llp);
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        shelfOverlay = new FrameLayout(this);
        shelfOverlay.setBackgroundColor(Ui.BG);
        shelfOverlay.setVisibility(View.GONE);
        root.addView(shelfOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    // ---------- 数据加载（照 A ViewModel 顺序与批量） ----------
    private void loadAll(boolean force) {
        final int gen = ++generation;
        // 37：整表刷新前记下焦点行列（旧版 rows.clear+整表 notify
        // 焦点直接丢，hero 回来只认返回钮、落刷新钮/无焦点就死）
        View focusBefore = getCurrentFocus();
        if (focusBefore != null && focusBefore.getTag() instanceof int[]) {
            int[] t = (int[]) focusBefore.getTag();
            pendingFocusRow = t[0];
            pendingFocusPos = Math.max(0, t[1]);
            pendingFocusKeySeq = keySeq;
        } else {
            pendingFocusRow = -1;
        }
        // 取消上一轮还没跑完的任务（排队中的直接丢，运行中的靠 gen 丢结果）
        synchronized (loadFutures) {
            for (Future<?> f : loadFutures) f.cancel(true);
            loadFutures.clear();
        }
        if (force) RecommendData.clearMatchCache();
        heroFocusedOnce = false;
        rows.clear();
        if (!Prefs.bool("recommendCalendarEnabled", false)) {
            Row r = new Row(ROW_ERROR);
            r.shelf = null;
            rows.add(r);
            adapter.notifyDataSetChanged();
            return;
        }
        RecommendData.Shelf hero = RecommendData.hero();
        List<RecommendData.Shelf> mods = RecommendData.mainModules();
        List<RecommendData.Shelf> decks = RecommendData.collectorDecks();
        List<RecommendData.Shelf> theaters = RecommendData.theaterDecks();
        List<RecommendData.Entry> companies = RecommendData.companies();
        List<RecommendData.Entry> studios = RecommendData.studios();

        Row heroRow = new Row(ROW_HERO);
        heroRow.shelf = hero;
        rows.add(heroRow);
        List<Row> shelfRows = new ArrayList<>();
        for (int i = 0; i < mods.size(); i++) {
            Row r = new Row(ROW_SHELF);
            r.shelf = mods.get(i);
            rows.add(r);
            shelfRows.add(r);
            if (i == 1 && !companies.isEmpty()) {
                Row c = new Row(ROW_COMPANIES);
                c.entries = companies;
                rows.add(c);
            }
            if (i == 2 && !theaters.isEmpty()) {
                Row t = new Row(ROW_THEATER);
                t.entries = null;
                t.shelf = null;
                t.deckShelves = theaters;
                rows.add(t);
            }
            if (i == 3 && !studios.isEmpty()) {
                Row s = new Row(ROW_STUDIOS);
                s.entries = studios;
                rows.add(s);
            }
            if (i == 4 && !decks.isEmpty()) {
                Row d = new Row(ROW_COLLECTOR);
                d.deckShelves = decks;
                rows.add(d);
            }
        }
        if (mods.size() <= 4 && !decks.isEmpty()) {
            Row d = new Row(ROW_COLLECTOR);
            d.deckShelves = decks;
            rows.add(d);
        }
        if (!RecommendData.tmdbReady()) rows.add(new Row(ROW_HINT));
        adapter.notifyDataSetChanged();

        // 并行加载：旧版单任务串行 hero→货架→片单→厂牌背图，一处慢全页等。
        // 现在各行独立任务进 4 线程池，谁先回来谁先上屏；货架过滤 hero
        // 重复时等 hero 任务完成（加载本身已并行，不串行等网络）。
        List<Row> deckRows = new ArrayList<>();
        List<Row> entryRows = new ArrayList<>();
        for (Row r : rows) {
            if (r.deckShelves != null) deckRows.add(r);
            if (r.entries != null) entryRows.add(r);
        }
        int taskCount = 1 + shelfRows.size();
        for (Row r : deckRows) taskCount += r.deckShelves.size();
        for (Row r : entryRows) taskCount += r.entries.size();
        final AtomicInteger ok = new AtomicInteger(0);
        final AtomicInteger remaining = new AtomicInteger(taskCount);
        final java.util.concurrent.CountDownLatch heroDone =
                new java.util.concurrent.CountDownLatch(1);
        final Set<String> heroKeys = java.util.Collections.synchronizedSet(new HashSet<>());

        submitLoad(gen, () -> {
            try {
                RecommendData.Page heroPage = RecommendData.load(hero, 0, 10, true);
                List<RecommendData.Item> heroItems = new ArrayList<>();
                if (heroPage != null) {
                    List<RecommendData.Item> clean = new ArrayList<>(), rest = new ArrayList<>();
                    for (RecommendData.Item it : heroPage.items)
                        (!it.backdrop.isEmpty() ? clean : rest).add(it);
                    clean.addAll(rest);
                    Set<String> seen = new HashSet<>();
                    for (RecommendData.Item it : clean)
                        if (seen.add(it.id)) heroItems.add(it);
                    int count = Math.min(heroItems.size(), 10);
                    count -= count % 2;
                    heroItems = new ArrayList<>(heroItems.subList(0, count));
                }
                final List<RecommendData.Item> finalHero = heroItems;
                for (RecommendData.Item it : finalHero) {
                    heroKeys.add(it.id);
                    heroKeys.add(it.title + "|" + it.year);
                }
                if (!finalHero.isEmpty()) ok.incrementAndGet();
                main.post(() -> {
                    if (gen != generation || isFinishing() || isDestroyed()) return;
                    heroRow.items = finalHero;
                    notifyRow(heroRow);
                    // hero 不抢焦：只有焦点还停在初始「返回」时才落第一张；
                    // 用户已移到刷新/其他卡时绝不拽走（刷新后同理）。
                    View curFocus = getCurrentFocus();
                    boolean focusLost = curFocus == null || !curFocus.isShown()
                            || !curFocus.isFocusable();
                    if (!finalHero.isEmpty() && !heroFocusedOnce
                            && pendingFocusRow < 0
                            && (curFocus == backBtn || focusLost)) {
                        heroFocusedOnce = true;
                        list.post(() -> {
                            View c = getCurrentFocus();
                            if (gen == generation && openShelf == null
                                    && (c == backBtn || c == null
                                        || !c.isShown()))
                                focusRowCard(0, 0);
                        });
                    }
                });
            } finally {
                heroDone.countDown();
                finishLoadTask(gen, heroRow, ok, remaining);
            }
        });

        for (Row r : shelfRows) {
            submitLoad(gen, () -> {
                try {
                    boolean needLogo = r.shelf.style == RecommendData.STYLE_LOGO;
                    RecommendData.Page p = RecommendData.load(r.shelf, 0, 14, needLogo);
                    if (p == null) {
                        main.post(() -> {
                            if (gen != generation || isFinishing() || isDestroyed()) return;
                            r.items = new ArrayList<>();
                            notifyRow(r);
                        });
                        return;
                    }
                    ok.incrementAndGet();
                    try { heroDone.await(10, java.util.concurrent.TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
                    List<RecommendData.Item> filtered = new ArrayList<>();
                    for (RecommendData.Item it : p.items)
                        if (!heroKeys.contains(it.id)
                                && !heroKeys.contains(it.title + "|" + it.year))
                            filtered.add(it);
                    final List<RecommendData.Item> items =
                            filtered.isEmpty() ? p.items : filtered;
                    main.post(() -> {
                        if (gen != generation || isFinishing() || isDestroyed()) return;
                        r.items = items;
                        notifyRow(r);
                    });
                } finally {
                    finishLoadTask(gen, heroRow, ok, remaining);
                }
            });
        }
        for (Row r : deckRows) {
            for (RecommendData.Shelf sh : r.deckShelves) {
                submitLoad(gen, () -> {
                    try {
                        RecommendData.Page p = RecommendData.load(sh, 0, 5, false);
                        if (p != null) {
                            ok.incrementAndGet();
                            main.post(() -> {
                                if (gen != generation || isFinishing() || isDestroyed()) return;
                                r.deckItems.put(sh.key, p.items);
                                notifyRow(r);
                            });
                        }
                    } finally {
                        finishLoadTask(gen, heroRow, ok, remaining);
                    }
                });
            }
        }
        for (Row r : entryRows) {
            for (RecommendData.Entry e : r.entries) {
                submitLoad(gen, () -> {
                    try {
                        String art = RecommendData.entryBackdrop(e);
                        if (!art.isEmpty()) main.post(() -> {
                            if (gen != generation || isFinishing() || isDestroyed()) return;
                            r.backdrops.put(e.key, art);
                            notifyRow(r);
                        });
                    } finally {
                        finishLoadTask(gen, heroRow, ok, remaining);
                    }
                });
            }
        }
    }

    private void submitLoad(int gen, Runnable task) {
        Future<?> f = io.submit(() -> {
            if (gen != generation) return; // 排队期间已被新一轮顶掉
            task.run();
        });
        synchronized (loadFutures) { loadFutures.add(f); }
    }

    private void finishLoadTask(int gen, Row heroRow,
                                AtomicInteger ok, AtomicInteger remaining) {
        if (remaining.decrementAndGet() != 0 || ok.get() != 0) return;
        main.post(() -> {
            if (gen != generation || isFinishing() || isDestroyed()) return;
            if (heroRow.items == null) {
                heroRow.items = new ArrayList<>();
                notifyRow(heroRow);
            }
        });
    }

    @Override
    protected void onDestroy() {
        generation++;
        shelfGeneration++;
        // 23：二级页封锁底层列表，销毁路径一并解除不残留
        if (list != null)
            list.setDescendantFocusability(
                    ViewGroup.FOCUS_AFTER_DESCENDANTS);
        synchronized (loadFutures) {
            for (Future<?> f : loadFutures) f.cancel(true);
            loadFutures.clear();
        }
        io.shutdownNow();
        super.onDestroy();
    }

    private void notifyRow(Row r) {
        int i = rows.indexOf(r);
        if (i >= 0) adapter.notifyItemChanged(i);
        // 37：刷新后原行数据回来、焦点真丢了且用户没按键移焦，
        // 落回刷新前行列；焦点还在有效处/已按键绝不抢
        if (i >= 0 && i == pendingFocusRow && openShelf == null) {
            if (keySeq != pendingFocusKeySeq) {
                pendingFocusRow = -1;
                return;
            }
            View cur = getCurrentFocus();
            boolean lost = cur == null || !cur.isShown()
                    || !cur.isFocusable() || cur == list;
            if (lost && rowCardCount(i) > 0) {
                int pos = pendingFocusPos;
                pendingFocusRow = -1;
                list.post(() -> {
                    if (openShelf == null
                            && keySeq == pendingFocusKeySeq)
                        focusRowCard(i, pos);
                });
            }
        }
    }

    /** 照 A 点条目先进 TMDB 详情（豆瓣未匹配同页豆瓣资料填充），种子数据即时首屏；
     *  详情页「搜索播放」走全站搜索，全部站源搜片名。 */
    private void openItem(RecommendData.Item it) {
        Intent detail = new Intent(this, TmdbDetailActivity.class);
        detail.putExtra("tmdbId", it.tmdbId);
        detail.putExtra("isMovie", it.isMovie());
        detail.putExtra("title", it.title);
        detail.putExtra("year", it.year);
        detail.putExtra("poster", it.poster);
        detail.putExtra("backdrop", it.backdrop);
        detail.putExtra("logo", it.logo);
        detail.putExtra("genre", it.genre);
        detail.putExtra("desc", it.desc);
        detail.putExtra("sub", it.sub);
        detail.putExtra("episodes", it.episodes);
        detail.putExtra("doubanId", it.doubanId);
        detail.putExtra("doubanRecommend", true);
        detail.putExtra("rating", it.rating);
        detail.putExtra("doubanRating", it.doubanRating);
        startActivity(detail);
    }

    // ---------- 卡片构建 ----------
    private GradientDrawable roundBg(int fill, int stroke, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(Ui.dp(this, radiusDp));
        if (stroke != 0) d.setStroke(Ui.dp(this, 1), stroke);
        return d;
    }

    /** 统一裁圆角：海报图方角不戳出圆角框/焦点框。 */
    private void clipRound(View v, float radiusDp) {
        v.setClipToOutline(true);
        v.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View view, android.graphics.Outline o) {
                o.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                        Ui.dp(RecommendActivity.this, radiusDp));
            }
        });
    }

    private FrameLayout imageBox(int wDp, int hDp, String url, float radiusDp) {
        FrameLayout box = new FrameLayout(this);
        box.setDuplicateParentStateEnabled(true);
        clipRound(box, radiusDp);
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setBackground(roundBg(Ui.PANEL, 0, radiusDp));
        box.addView(img, new FrameLayout.LayoutParams(
                Ui.dp(this, wDp), Ui.dp(this, hDp)));
        // TMDB 图走直连（Glide/catvod 打图床真机全灭，推荐页
        // 横图海报蓝块即此）；非 TMDB 才走 Glide。
        if (url != null && url.contains("/t/p/")) {
            Ui.loadDirectImage(this, img, url,
                    Ui.dp(this, wDp), Ui.dp(this, hDp), null);
        } else {
            Object model = Ui.picModel(url);
            if (model != null) {
                Glide.with(this).load(model)
                        .override(Ui.imgDim(Ui.dp(this, wDp)), Ui.imgDim(Ui.dp(this, hDp)))
                        .placeholder(new android.graphics.drawable.ColorDrawable(Ui.PANEL))
                        .error(new android.graphics.drawable.ColorDrawable(Ui.PANEL))
                        .dontAnimate().centerCrop().into(img);
            }
        }
        View ring = new View(this);
        ring.setBackground(Ui.posterFrame(this));
        ring.setDuplicateParentStateEnabled(true);
        box.addView(ring, new FrameLayout.LayoutParams(
                Ui.dp(this, wDp), Ui.dp(this, hDp)));
        return box;
    }

    private LinearLayout cardRoot(int wDp) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setElevation(0);
        RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                Ui.dp(this, wDp), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = Ui.dp(this, 12);
        card.setLayoutParams(lp);
        return card;
    }

    private TextView oneLine(String t, float sp, int color, boolean bold) {
        TextView tv = Ui.text(this, t == null ? "" : t, sp, color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setIncludeFontPadding(false);
        return tv;
    }

    private String scoreText(RecommendData.Item it, boolean doubanPrefix) {
        double s = it.doubanRating > 0 ? it.doubanRating : it.rating;
        if (s <= 0) return "";
        if (doubanPrefix && it.doubanRating > 0)
            return "豆瓣 " + String.format(Locale.US, "%.1f", s);
        return "★ " + String.format(Locale.US, "%.1f", s);
    }

    /** logo 槽位：先显标题字（同高），logo 出图换 logo，失败保留标题字。
     *  旧版 logo 失败只留空槽，整卡没片名。返回槽位容器。 */
    private FrameLayout logoOrTitle(String logo, String title, float titleSp,
                                    int wDp, int hDp) {
        FrameLayout slot = new FrameLayout(this);
        TextView t = oneLine(title, titleSp, Color.WHITE, true);
        t.setGravity(Gravity.CENTER_VERTICAL);
        slot.addView(t, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, hDp)));
        if (logo == null || logo.isEmpty()) return slot;
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.FIT_START);
        img.setVisibility(View.GONE);
        slot.addView(img, new FrameLayout.LayoutParams(
                Ui.dp(this, wDp), Ui.dp(this, hDp)));
        Ui.loadDirectImage(this, img, logo, Ui.dp(this, wDp), Ui.dp(this, hDp),
                () -> { img.setVisibility(View.GONE); t.setVisibility(View.VISIBLE); },
                () -> { img.setVisibility(View.VISIBLE); t.setVisibility(View.GONE); });
        return slot;
    }

    private View heroCard(RecommendData.Item it, int rowIdx, int pos) {
        int w = (screenDpW() - 56 - 14) / 2; // 50 按实际屏宽算不写死
        int h = Math.round(286 * w / 605f);
        LinearLayout card = cardRoot(w);
        FrameLayout box = imageBox(w, h, it.heroArt(), 20);
        // 底部压暗 + logo/标题 + 评分行（照 A LandscapeHeroTile）
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setBackgroundColor(Color.argb(150, 8, 10, 18));
        texts.setPadding(Ui.dp(this, 18), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 15));
        texts.addView(logoOrTitle(it.logo, it.title, 21, 320, 38),
                new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 38)));
        List<String> parts = new ArrayList<>();
        String score = scoreText(it, true);
        if (!score.isEmpty()) parts.add(score);
        if (!it.year.isEmpty()) parts.add(it.year);
        if (!it.genre.isEmpty()) parts.add(it.genre);
        if (!parts.isEmpty()) {
            TextView meta = oneLine(String.join("  ·  ", parts), 12.5f,
                    Color.argb(230, 255, 255, 255), false);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.topMargin = Ui.dp(this, 5);
            texts.addView(meta, mlp);
        }
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.BOTTOM;
        box.addView(texts, tlp);
        card.addView(box);
        card.setOnClickListener(v -> openItem(it));
        card.setTag(new int[]{rowIdx, pos});
        return card;
    }

    private View shelfCard(RecommendData.Shelf shelf, RecommendData.Item it,
                           int rowIdx, int pos) {
        LinearLayout card;
        if (shelf.style == RecommendData.STYLE_POSTER) {
            int cw = scaledCardW(144);
            card = cardRoot(cw);
            card.addView(imageBox(cw, cw * 3 / 2, !it.poster.isEmpty() ? it.poster : it.backdrop, 13));
            TextView t = oneLine(it.title, 13, Ui.TEXT, true);
            t.setMinHeight(textRowH(17));
            LinearLayout.LayoutParams tlp = wrapLp(7);
            card.addView(t, tlp);
            List<String> parts = new ArrayList<>();
            if (!it.year.isEmpty()) parts.add(it.year);
            String s = scoreText(it, false);
            if (!s.isEmpty()) parts.add(s);
            LinearLayout.LayoutParams mlp2 = wrapLp(2);
            TextView meta = oneLine(parts.isEmpty() ? " "
                    : String.join(" · ", parts), 11, Ui.MUTED, false);
            meta.setMinHeight(textRowH(15)); // 评分行高随字体档不裁
            card.addView(meta, mlp2);
        } else if (shelf.style == RecommendData.STYLE_STILL) {
            int cw = scaledCardW(268);
            card = cardRoot(cw);
            card.addView(imageBox(cw, cw * 151 / 268, it.heroArt(), 14));
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER_VERTICAL);
            TextView t = oneLine(it.title, 14, Ui.TEXT, true);
            line.addView(t, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            String s = scoreText(it, true);
            // 评分色口径统一跟焦点框，不豆瓣青/TMDB 金两份
            if (!s.isEmpty()) line.addView(oneLine(s, 11.5f,
                    Ui.focusColor(), true));
            LinearLayout.LayoutParams llp2 = wrapLp(8);
            line.setMinimumHeight(textRowH(18));
            card.addView(line, llp2);
            String summary = Ui.stripTags(!it.desc.isEmpty() ? it.desc : it.sub);
            LinearLayout.LayoutParams slp2 = wrapLp(3);
            TextView sumTv = oneLine(summary.isEmpty() ? " " : summary,
                    11.5f, Ui.MUTED, false);
            sumTv.setMinHeight(textRowH(15));
            card.addView(sumTv, slp2);
        } else { // LOGO 宽幕卡 304×171（按屏宽等比）
            int cw = scaledCardW(304);
            card = cardRoot(cw);
            FrameLayout box = imageBox(cw, cw * 171 / 304, it.heroArt(), 16);
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setBackgroundColor(Color.argb(140, 10, 11, 16));
            texts.setPadding(Ui.dp(this, 14), Ui.dp(this, 6), Ui.dp(this, 14), Ui.dp(this, 12));
            // 宽幕卡片名只出现一次：图内槽位 logo/标题字二选一，
            // 图下行只放年份评分，不再重复片名（没 logo/ logo 失败都不重）。
            texts.addView(logoOrTitle(it.logo, it.title, 16, 210, 38),
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 38)));
            FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.gravity = Gravity.BOTTOM;
            box.addView(texts, tlp);
            card.addView(box);
            LinearLayout line = new LinearLayout(this);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER_VERTICAL);
            List<String> parts = new ArrayList<>();
            if (!it.year.isEmpty()) parts.add(it.year);
            String s = scoreText(it, false);
            if (!s.isEmpty()) parts.add(s);
            line.addView(oneLine(parts.isEmpty() ? " " : String.join(" · ", parts),
                    11.5f, Ui.MUTED, false));
            LinearLayout.LayoutParams llp3 = wrapLp(8);
            line.setMinimumHeight(textRowH(18));
            card.addView(line, llp3);
        }
        card.setOnClickListener(v -> openItem(it));
        card.setTag(new int[]{rowIdx, pos});
        return card;
    }

    private LinearLayout.LayoutParams wrapLp(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, topDp);
        return lp;
    }

    private View deckCard(RecommendData.Shelf shelf, List<RecommendData.Item> items,
                          int rowIdx, int pos) {
        LinearLayout card = cardRoot(scaledCardW(204)); // 50 卡宽等比
        card.setBackground(roundBg(Ui.PANEL, shelf.accent, 20));
        card.setPadding(Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14), Ui.dp(this, 14));
        FrameLayout fan = new FrameLayout(this);
        fan.setDuplicateParentStateEnabled(true);
        List<RecommendData.Item> top3 = items == null ? new ArrayList<>()
                : items.subList(0, Math.min(3, items.size()));
        int[] order = {1, 2, 0};
        for (int idx : order) {
            if (idx >= top3.size()) continue;
            RecommendData.Item it = top3.get(idx);
            ImageView img = new ImageView(this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackground(roundBg(Ui.BG, 0, 10));
            clipRound(img, 10);
            String fanPic = !it.poster.isEmpty() ? it.poster : it.backdrop;
            if (fanPic.contains("/t/p/")) {
                Ui.loadDirectImage(this, img, fanPic,
                        Ui.dp(this, 72), Ui.dp(this, 104), null);
            } else {
                Object model = Ui.picModel(fanPic);
                if (model != null) Glide.with(this).load(model)
                        .override(Ui.dp(this, 72), Ui.dp(this, 104))
                        .dontAnimate().centerCrop().into(img);
            }
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    Ui.dp(this, 72), Ui.dp(this, 104));
            lp.gravity = Gravity.CENTER;
            if (idx == 1) { lp.leftMargin = -Ui.dp(this, 80); img.setRotation(-10f); img.setAlpha(0.85f); }
            if (idx == 2) { lp.leftMargin = Ui.dp(this, 80); img.setRotation(10f); img.setAlpha(0.85f); }
            fan.addView(img, lp);
        }
        View ring = new View(this);
        ring.setBackground(Ui.posterFrame(this));
        ring.setDuplicateParentStateEnabled(true);
        fan.addView(ring, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 114)));
        card.addView(fan, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 114)));
        card.addView(oneLine(shelf.title, 15.5f, Ui.TEXT, true), wrapLp(10));
        String leaderLine = shelf.subtitle;
        if (!top3.isEmpty()) {
            RecommendData.Item leader = top3.get(0);
            double s = leader.doubanRating > 0 ? leader.doubanRating : leader.rating;
            leaderLine = s > 0 ? leader.title + " · "
                    + String.format(Locale.US, "%.1f", s) + "分" : leader.title;
        }
        card.addView(oneLine(leaderLine, 11.5f, Ui.MUTED, false), wrapLp(3));
        card.setOnClickListener(v -> openShelf(shelf, rowIdx, pos));
        card.setTag(new int[]{rowIdx, pos});
        return card;
    }

    private View entryCard(RecommendData.Entry e, String backdrop, boolean company,
                           int rowIdx, int pos) {
        int w = scaledCardW(company ? 184 : 156); // 50 卡宽等比
        int h = Math.round(w * (company ? 102f / 184f : 84f / 156f));
        FrameLayout card = new FrameLayout(this);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setElevation(0);
        card.setBackground(roundBg(e.tint, e.accent, company ? 17 : 15));
        clipRound(card, company ? 17 : 15);
        RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                Ui.dp(this, w), Ui.dp(this, h));
        lp.rightMargin = Ui.dp(this, 12);
        card.setLayoutParams(lp);
        if (!TextUtils.isEmpty(backdrop)) {
            ImageView img = new ImageView(this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setAlpha(company ? 0.56f : 0.30f);
            if (backdrop.contains("/t/p/")) {
                Ui.loadDirectImage(this, img, backdrop,
                        Ui.dp(this, w), Ui.dp(this, h), null);
            } else {
                Object model = Ui.picModel(backdrop);
                if (model != null) Glide.with(this).load(model)
                        .override(Ui.imgDim(Ui.dp(this, w)), Ui.imgDim(Ui.dp(this, h)))
                        .dontAnimate().centerCrop().into(img);
            }
            card.addView(img, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setGravity(Gravity.CENTER_VERTICAL);
        texts.setPadding(Ui.dp(this, company ? 22 : 14), 0, Ui.dp(this, 12), 0);
        if (company && !e.nativeTag.isEmpty())
            texts.addView(oneLine(e.nativeTag, 9, Color.argb(160, 255, 255, 255), true));
        texts.addView(oneLine(e.name, company ? 18 : 17, Color.WHITE, true));
        texts.addView(oneLine(e.subtitle, company ? 10.5f : 11,
                Color.argb(200, 255, 255, 255), false));
        card.addView(texts, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        View ring = new View(this);
        ring.setBackground(Ui.posterFrame(this));
        ring.setDuplicateParentStateEnabled(true);
        card.addView(ring, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card.setOnClickListener(v -> openShelf(e.shelf, rowIdx, pos));
        card.setTag(new int[]{rowIdx, pos});
        return card;
    }

    // ---------- 纵向行适配器 ----------
    private class RowAdapter extends RecyclerView.Adapter<RowAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            LinearLayout root;
            Row boundRow;
            String boundSig = "";
            Holder(LinearLayout r) { super(r); root = r; }
        }

        // 行内容签名：数据没变的行重绑直接跳过，不 removeAllViews 毁焦点/重建卡
        private String rowSig(Row row) {
            StringBuilder sb = new StringBuilder();
            sb.append(row.type).append('|');
            sb.append(row.items == null ? -1 : row.items.size()).append('|');
            if (row.items != null && !row.items.isEmpty())
                sb.append(row.items.get(0).id).append('|');
            sb.append(row.entries == null ? -1 : row.entries.size()).append('|');
            sb.append(row.backdrops.size()).append('|');
            if (row.deckShelves != null)
                for (RecommendData.Shelf sh : row.deckShelves) {
                    List<RecommendData.Item> d = row.deckItems.get(sh.key);
                    sb.append(sh.key).append(':').append(d == null ? -1 : d.size()).append(',');
                }
            return sb.toString();
        }

        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            LinearLayout root = new LinearLayout(RecommendActivity.this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new Holder(root);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int pos) {
            Row row = rows.get(pos);
            String sig = rowSig(row);
            if (h.boundRow == row && sig.equals(h.boundSig)
                    && h.root.getChildCount() > 0) return;
            // 整行重建前记下行内焦点位置，建完还原，焦点不被 removeAllViews 毁掉
            int focusPos = -1;
            View cur = getCurrentFocus();
            if (cur != null && cur.getTag() instanceof int[]
                    && isDescendant(h.root, cur)) {
                focusPos = ((int[]) cur.getTag())[1];
            }
            h.boundRow = row;
            h.boundSig = sig;
            h.root.removeAllViews();
            switch (row.type) {
                case ROW_HERO: bindHero(h.root, row, pos); break;
                case ROW_SHELF: bindShelf(h.root, row, pos); break;
                case ROW_COMPANIES:
                    bindEntries(h.root, row, pos, "影业与动画厂牌",
                            "电影 · 剧集 · 顶级动画制作社", true);
                    break;
                case ROW_STUDIOS:
                    bindEntries(h.root, row, pos, "流媒体厂牌",
                            "海外旗舰与国内五大平台热剧综艺", false);
                    break;
                case ROW_THEATER:
                    bindDecks(h.root, row, pos, "国产招牌剧场",
                            "迷雾 · 白夜 · X 剧场 · 恋恋 · 季风全收录");
                    break;
                case ROW_COLLECTOR:
                    bindDecks(h.root, row, pos, "口碑典藏片单",
                            "影史电影 · 动画神作 · 全球高分剧集");
                    break;
                case ROW_ERROR: {
                    TextView tv = Ui.text(RecommendActivity.this,
                            "追剧推荐未开启：去「设置 → 追剧推荐」打开「启用剧集推荐」。",
                            15, Ui.MUTED);
                    tv.setPadding(0, Ui.dp(RecommendActivity.this, 40), 0, 0);
                    h.root.addView(tv);
                    break;
                }
                case ROW_HINT: {
                    TextView tv = Ui.text(RecommendActivity.this,
                            "在「设置 → TMDB 配置」填入 Key 后，将自动解锁官方透明 Logo、无字高清剧照、完整海外流媒体与影业全集。",
                            12, Ui.MUTED);
                    tv.setBackground(roundBg(Ui.PANEL, 0, 14));
                    tv.setPadding(Ui.dp(RecommendActivity.this, 16),
                            Ui.dp(RecommendActivity.this, 12),
                            Ui.dp(RecommendActivity.this, 16),
                            Ui.dp(RecommendActivity.this, 12));
                    LinearLayout.LayoutParams lp = wrapLp(20);
                    lp.bottomMargin = Ui.dp(RecommendActivity.this, 24);
                    h.root.addView(tv, lp);
                    break;
                }
            }
            if (focusPos >= 0) {
                final int fp = focusPos;
                final long keyAtBind = keySeq;
                h.root.post(() -> {
                    // 37：只在焦点真丢时落回；旧版焦点不在列表就抢，
                    // 二级页开着也会把焦点拽回底层行
                    if (openShelf != null || keySeq != keyAtBind) return;
                    View curFocus = getCurrentFocus();
                    if (curFocus != null && curFocus.isShown() && curFocus.isFocusable()
                            && curFocus != list) return;
                    View card = findCard(h.root, fp);
                    if (card != null) card.requestFocus();
                });
            }
        }

        @Override public int getItemCount() { return rows.size(); }
    }

    private LinearLayout sectionHeader(String title, String subtitle,
                                       RecommendData.Shelf moreShelf,
                                       int rowIdx) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(oneLine(title, 19, Ui.TEXT, true));
        if (subtitle != null && !subtitle.isEmpty())
            texts.addView(oneLine(subtitle, 11.5f, Ui.MUTED, false));
        head.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (moreShelf != null) {
            Button more = Ui.capsule(this, "全部 ›");
            more.setOnClickListener(v -> openShelf(moreShelf, rowIdx, -1));
            more.setTag(new int[]{rowIdx, -1});
            head.addView(more, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 34)));
        }
        return head;
    }

    private RecyclerView horizontalRow(List<View> cards, int rowIdx) {
        RecyclerView rv = new RecyclerView(this);
        rv.setLayoutManager(new LinearLayoutManager(this,
                LinearLayoutManager.HORIZONTAL, false));
        Ui.tune(rv);
        rv.setRecycledViewPool(Ui.sharedRowPool());
        rv.setClipToPadding(false);
        rv.setTag(rowIdx);
        rv.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @NonNull @Override
            public RecyclerView.ViewHolder onCreateViewHolder(
                    @NonNull ViewGroup parent, int vt) {
                FrameLayout f = new FrameLayout(RecommendActivity.this);
                f.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerView.ViewHolder(f) {};
            }
            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int p) {
                FrameLayout f = (FrameLayout) holder.itemView;
                View card = cards.get(p);
                // 末卡右边距清零：滚到底右缘与页面边距同线，不多出一截
                if (card.getLayoutParams() instanceof RecyclerView.LayoutParams) {
                    RecyclerView.LayoutParams clp =
                            (RecyclerView.LayoutParams) card.getLayoutParams();
                    int rm = Ui.dp(RecommendActivity.this,
                            p == cards.size() - 1 ? 0 : 12);
                    if (clp.rightMargin != rm) {
                        clp.rightMargin = rm;
                        card.setLayoutParams(clp);
                    }
                }
                if (f.getChildCount() == 1 && f.getChildAt(0) == card) return;
                boolean hadFocus = card.hasFocus();
                f.removeAllViews();
                if (card.getParent() != null)
                    ((ViewGroup) card.getParent()).removeView(card);
                f.addView(card);
                if (hadFocus) {
                    final long keyAtBind = keySeq;
                    card.post(() -> {
                        // 37：用户已按键移走/二级页开着不延迟抢回
                        if (openShelf != null || keySeq != keyAtBind) return;
                        View cur = getCurrentFocus();
                        if (cur == null || !cur.isShown()
                                || cur == card) card.requestFocus();
                    });
                }
            }
            @Override public int getItemCount() { return cards.size(); }
        });
        return rv;
    }

    /** 占位卡与真卡等高：图高 + 图下文字行总高（extraDp）一起占，
     *  数据回来换真卡整行不跳。 */
    private List<View> placeholders(int w, int h, int n, int extraDp) {
        List<View> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            LinearLayout card = cardRoot(w);
            card.setFocusable(false);
            View box = new View(this);
            box.setBackground(roundBg(Ui.PANEL, 0, 14));
            card.addView(box, new LinearLayout.LayoutParams(
                    Ui.dp(this, w), Ui.dp(this, h)));
            if (extraDp > 0) {
                View below = new View(this);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        Ui.dp(this, w), Ui.dp(this, extraDp));
                card.addView(below, blp);
            }
            out.add(card);
        }
        return out;
    }

    private void bindHero(LinearLayout root, Row row, int pos) {
        if (row.items == null) {
            int hw = (screenDpW() - 56 - 14) / 2;
            root.addView(horizontalRow(
                    placeholders(hw, Math.round(286 * hw / 605f), 2, 0), pos));
            // 指示点行同高占位：数据回来加点不顶下面货架
            View dotsSpacer = new View(this);
            LinearLayout.LayoutParams dsp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4));
            dsp.topMargin = Ui.dp(this, 10);
            root.addView(dotsSpacer, dsp);
            return;
        }
        if (row.items.isEmpty()) {
            Button retry = Ui.capsule(this, "暂时无法连接豆瓣与 TMDB，请检查网络后重试 · 按确认键重试");
            retry.setOnClickListener(v -> loadAll(true));
            retry.setTag(new int[]{pos, 0});
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 44));
            lp.topMargin = Ui.dp(this, 24);
            lp.bottomMargin = Ui.dp(this, 24);
            root.addView(retry, lp);
            return;
        }
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < row.items.size(); i++)
            cards.add(heroCard(row.items.get(i), pos, i));
        root.addView(horizontalRow(cards, pos));
        // 指示点（纯展示，照 A TV 不可聚焦）
        LinearLayout dots = new LinearLayout(this);
        dots.setOrientation(LinearLayout.HORIZONTAL);
        dots.setGravity(Gravity.CENTER);
        for (int i = 0; i < row.items.size(); i++) {
            View dot = new View(this);
            int fc = Ui.focusColor();
            dot.setBackground(roundBg(i == 0 ? fc
                    : Color.argb(60, Color.red(fc), Color.green(fc), Color.blue(fc)), 0, 2));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    Ui.dp(this, i == 0 ? 18 : 5), Ui.dp(this, 4));
            dlp.leftMargin = Ui.dp(this, 3);
            dlp.rightMargin = Ui.dp(this, 3);
            dots.addView(dot, dlp);
        }
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = Ui.dp(this, 10);
        root.addView(dots, dlp);
    }

    private void bindShelf(LinearLayout root, Row row, int pos) {
        LinearLayout.LayoutParams hlp = wrapLp(24);
        root.addView(sectionHeader(row.shelf.title, null, row.shelf, pos), hlp);
        if (row.items == null) {
            int w = scaledCardW(row.shelf.style == RecommendData.STYLE_POSTER ? 144
                    : row.shelf.style == RecommendData.STYLE_STILL ? 268 : 304);
            int h = row.shelf.style == RecommendData.STYLE_POSTER ? w * 3 / 2
                    : row.shelf.style == RecommendData.STYLE_STILL
                            ? w * 151 / 268 : w * 171 / 304;
            // 图下行高与真卡逐项对齐（随字体档）：海报/剧照/宽幕
            float ff = Ui.sp(this, 1f);
            int extra = Math.round((row.shelf.style == RecommendData.STYLE_POSTER ? 41
                    : row.shelf.style == RecommendData.STYLE_STILL ? 44 : 26) * ff);
            root.addView(horizontalRow(placeholders(w, h, 4, extra), pos), wrapLp(12));
            return;
        }
        if (row.items.isEmpty()) {
            // 空货架也占真卡同高，下面货架不因数据回来上下跳
            int cw = scaledCardW(row.shelf.style == RecommendData.STYLE_POSTER ? 144
                    : row.shelf.style == RecommendData.STYLE_STILL ? 268 : 304);
            int h = row.shelf.style == RecommendData.STYLE_POSTER ? cw * 3 / 2
                    : row.shelf.style == RecommendData.STYLE_STILL
                            ? cw * 151 / 268 : cw * 171 / 304;
            int extra = Math.round((row.shelf.style == RecommendData.STYLE_POSTER ? 41
                    : row.shelf.style == RecommendData.STYLE_STILL ? 44 : 26)
                    * Ui.sp(this, 1f));
            LinearLayout.LayoutParams elp = wrapLp(12);
            elp.height = Ui.dp(this, h + extra);
            root.addView(oneLine("暂无内容", 13, Ui.MUTED, false), elp);
            return;
        }
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < row.items.size(); i++)
            cards.add(shelfCard(row.shelf, row.items.get(i), pos, i));
        root.addView(horizontalRow(cards, pos), wrapLp(12));
    }

    private void bindEntries(LinearLayout root, Row row, int pos,
                             String title, String subtitle, boolean company) {
        root.addView(sectionHeader(title, subtitle, null, pos), wrapLp(26));
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < row.entries.size(); i++) {
            RecommendData.Entry e = row.entries.get(i);
            cards.add(entryCard(e, row.backdrops.get(e.key), company, pos, i));
        }
        root.addView(horizontalRow(cards, pos), wrapLp(12));
    }

    private void bindDecks(LinearLayout root, Row row, int pos,
                           String title, String subtitle) {
        root.addView(sectionHeader(title, subtitle, null, pos), wrapLp(26));
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < row.deckShelves.size(); i++) {
            RecommendData.Shelf s = row.deckShelves.get(i);
            cards.add(deckCard(s, row.deckItems.get(s.key), pos, i));
        }
        root.addView(horizontalRow(cards, pos), wrapLp(12));
    }

    // ---------- 二级页 ----------
    private void openShelf(RecommendData.Shelf shelf, int rowIdx, int pos) {
        shelfGeneration++;
        openShelf = shelf;
        returnRow = rowIdx;
        returnPos = Math.max(0, pos);
        shelfItems.clear();
        shelfPage = 0;
        shelfHasMore = true;
        shelfError = false;
        shelfLoading = false;
        buildShelfUi();
        shelfOverlay.setVisibility(View.VISIBLE);
        // 加载中焦点只许在二级页内：先封底层列表/顶栏，再落返回钮，
        // 数据回来落首卡（loadShelfPage）。旧版焦点留在底层卡上，
        // 方向键/确认键会操作看不见的底层。
        list.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        backBtn.setFocusable(false);
        refreshBtn.setFocusable(false);
        if (shelfBackBtn != null) shelfBackBtn.post(() -> {
            View cur = getCurrentFocus();
            if (openShelf == shelf
                    && (cur == null || !isDescendant(shelfOverlay, cur)))
                shelfBackBtn.requestFocus();
        });
        loadShelfPage();
    }

    private void closeShelf() {
        shelfGeneration++; // 在飞的二级页结果作废
        shelfLoading = false;
        shelfOverlay.setVisibility(View.GONE);
        openShelf = null;
        list.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        backBtn.setFocusable(true);
        refreshBtn.setFocusable(true);
        final long keyAtClose = keySeq;
        list.post(() -> {
            if (keySeq == keyAtClose) focusRowCard(returnRow, returnPos);
        });
    }

    private void buildShelfUi() {
        shelfOverlay.removeAllViews();
        boolean wide = openShelf.archetype == RecommendData.ARCH_WIDE;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(wide ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        root.setBackgroundColor(YscFestivalSplash.backgroundAsset() != null
                ? Color.TRANSPARENT : Ui.BG);
        int pad = Ui.dp(this, 26);

        if (wide) {
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.setPadding(pad, Ui.dp(this, 10), pad, Ui.dp(this, 6));
            Button back = Ui.capsule(this, "‹ 返回");
            back.setOnClickListener(v -> closeShelf());
            back.setTag("shelfBack");
            shelfBackBtn = back;
            head.addView(back, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 38)));
            TextView t = oneLine(openShelf.title + "  ·  " + openShelf.subtitle,
                    18.5f, Ui.TEXT, true);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tlp.leftMargin = Ui.dp(this, 14);
            head.addView(t, tlp);
            shelfCountTv = oneLine("", 12, Ui.MUTED, false);
            head.addView(shelfCountTv);
            root.addView(head);
        } else {
            LinearLayout rail = new LinearLayout(this);
            rail.setOrientation(LinearLayout.VERTICAL);
            rail.setBackgroundColor(Ui.PANEL);
            rail.setPadding(Ui.dp(this, 20), Ui.dp(this, 16),
                    Ui.dp(this, 20), Ui.dp(this, 16));
            Button back = Ui.capsule(this, "‹ 返回");
            back.setOnClickListener(v -> closeShelf());
            back.setTag("shelfBack");
            shelfBackBtn = back;
            rail.addView(back, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 38)));
            TextView t = Ui.text(this, openShelf.title, 24, Ui.TEXT);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            rail.addView(t, wrapLp(20));
            View line = new View(this);
            line.setBackgroundColor(openShelf.accent);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 44), Ui.dp(this, 3));
            llp.topMargin = Ui.dp(this, 10);
            rail.addView(line, llp);
            TextView sub = Ui.text(this, openShelf.subtitle, 13, Ui.MUTED);
            rail.addView(sub, wrapLp(10));
            shelfCountTv = oneLine("", 12, Ui.MUTED, false);
            rail.addView(shelfCountTv, wrapLp(14));
            // 50：左栏随字体档放宽（上限 300），大字档标题/副题不挤
            root.addView(rail, new LinearLayout.LayoutParams(
                    Ui.dp(this, railWidthDp()),
                    ViewGroup.LayoutParams.MATCH_PARENT));
        }

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        shelfGrid = new RecyclerView(this);
        int cols = wide ? 3 : 5;
        shelfGrid.setLayoutManager(new GridLayoutManager(this, cols));
        Ui.tune(shelfGrid);
        shelfGrid.setPadding(Ui.dp(this, 18), Ui.dp(this, 14),
                Ui.dp(this, 18), Ui.dp(this, 14));
        shelfGrid.setClipToPadding(false);
        gridAdapter = new GridAdapter(wide, cols);
        shelfGrid.setAdapter(gridAdapter);
        shelfGrid.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                GridLayoutManager lm = (GridLayoutManager) rv.getLayoutManager();
                if (lm != null && lm.findLastVisibleItemPosition()
                        >= shelfItems.size() - cols * 2) loadShelfPage();
            }
        });
        right.addView(shelfGrid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        shelfMoreBtn = Ui.capsule(this, "继续加载更多");
        shelfMoreBtn.setGravity(Gravity.CENTER);
        shelfMoreBtn.setOnClickListener(v -> loadShelfPage());
        shelfMoreBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 40));
        mlp.gravity = Gravity.CENTER_HORIZONTAL;
        mlp.bottomMargin = Ui.dp(this, 12);
        right.addView(shelfMoreBtn, mlp);
        root.addView(right, new LinearLayout.LayoutParams(
                wide ? ViewGroup.LayoutParams.MATCH_PARENT : 0,
                wide ? 0 : ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        shelfOverlay.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private int railWidthDp() {
        return Math.min(300, Math.round(238 * Ui.sp(this, 1f)));
    }

    private void loadShelfPage() {
        if (openShelf == null || shelfLoading || !shelfHasMore) return;
        shelfLoading = true;
        final RecommendData.Shelf shelf = openShelf;
        final int page = shelfPage;
        final int gen = shelfGeneration;
        final long keyAtLoad = keySeq;
        io.execute(() -> {
            boolean wide = shelf.archetype == RecommendData.ARCH_WIDE;
            RecommendData.Page p = RecommendData.load(shelf, page, 24,
                    page == 0 && wide);
            main.post(() -> {
                if (gen != shelfGeneration || openShelf != shelf
                        || isFinishing() || isDestroyed()) return;
                shelfLoading = false;
                if (p == null) {
                    shelfError = true;
                    shelfMoreBtn.setText("加载失败 · 按确认键重试");
                    shelfMoreBtn.setVisibility(View.VISIBLE);
                    // 37：用户已在二级页内按键移焦不抢到重试钮
                    if (shelfItems.isEmpty() && keySeq == keyAtLoad)
                        shelfMoreBtn.requestFocus();
                    return;
                }
                shelfError = false;
                Set<String> seen = new HashSet<>();
                for (RecommendData.Item it : shelfItems) seen.add(it.id);
                int before = shelfItems.size();
                for (RecommendData.Item it : p.items)
                    if (seen.add(it.id)) shelfItems.add(it);
                shelfHasMore = p.hasMore && shelfItems.size() > before;
                shelfPage = page + 1;
                // 分页追加只通知新增段，可见格不整批重绑重建
                if (before == 0) gridAdapter.notifyDataSetChanged();
                else if (shelfItems.size() > before)
                    gridAdapter.notifyItemRangeInserted(before, shelfItems.size() - before);
                shelfCountTv.setText("已加载 " + shelfItems.size() + " 部");
                shelfMoreBtn.setText("继续加载更多");
                shelfMoreBtn.setVisibility(shelfHasMore ? View.VISIBLE : View.GONE);
                if (before == 0 && !shelfItems.isEmpty()) {
                    shelfGrid.scrollToPosition(0);
                    // 37：加载期间用户没按键才自动落首卡；已主动
                    // 回返回钮/移焦就不延迟抢走
                    if (keySeq == keyAtLoad) {
                        shelfGrid.post(() -> {
                            if (keySeq == keyAtLoad) focusGridCard(0);
                        });
                        shelfGrid.postDelayed(() -> {
                            View cur = getCurrentFocus();
                            boolean onCard = cur != null
                                    && cur.getTag() instanceof int[]
                                    && ((int[]) cur.getTag())[0] == -2;
                            if (openShelf == shelf && !onCard
                                    && keySeq == keyAtLoad)
                                focusGridCard(0);
                        }, 120);
                    }
                }
                if (shelfItems.isEmpty()) {
                    shelfMoreBtn.setText("暂无可展示内容 · 按确认键重试");
                    shelfMoreBtn.setVisibility(View.VISIBLE);
                    if (keySeq == keyAtLoad) shelfMoreBtn.requestFocus();
                    shelfHasMore = true;
                    shelfPage = 0;
                }
            });
        });
    }

    private void focusGridCard(int pos) {
        RecyclerView.ViewHolder h = shelfGrid.findViewHolderForAdapterPosition(pos);
        if (h != null) {
            View card = ((ViewGroup) h.itemView).getChildAt(0);
            if (card != null) card.requestFocus();
        }
    }

    private class GridAdapter extends RecyclerView.Adapter<GridAdapter.Holder> {
        private final boolean wide;
        private final int cols;
        GridAdapter(boolean wide, int cols) { this.wide = wide; this.cols = cols; }

        class Holder extends RecyclerView.ViewHolder {
            FrameLayout root;
            Holder(FrameLayout r) { super(r); root = r; }
        }

        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            FrameLayout f = new FrameLayout(RecommendActivity.this);
            f.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new Holder(f);
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int pos) {
            boolean hadFocus = h.root.getChildCount() > 0
                    && h.root.getChildAt(0).hasFocus();
            h.root.removeAllViews();
            RecommendData.Item it = shelfItems.get(pos);
            View card;
            if (wide) {
                int w = (screenDpW() - 52 - 36 - 24) / 3;
                LinearLayout c = cardRoot(w);
                RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) c.getLayoutParams();
                lp.rightMargin = Ui.dp(RecommendActivity.this,
                        pos % cols == cols - 1 ? 0 : 12); // 末列右边距清
                lp.bottomMargin = Ui.dp(RecommendActivity.this, 16);
                FrameLayout box = imageBox(w, w * 9 / 16, it.heroArt(), 14);
                if (!it.logo.isEmpty()) {
                    ImageView logo = new ImageView(RecommendActivity.this);
                    logo.setScaleType(ImageView.ScaleType.FIT_START);
                    // logo 失败藏槽位，片名在图下行照常显示不重复
                    Ui.loadDirectImage(RecommendActivity.this, logo, it.logo, Ui.dp(RecommendActivity.this, 180), Ui.dp(RecommendActivity.this, 34),
                            () -> logo.setVisibility(View.GONE));
                    FrameLayout.LayoutParams llp = new FrameLayout.LayoutParams(
                            Ui.dp(RecommendActivity.this, 180),
                            Ui.dp(RecommendActivity.this, 34));
                    llp.gravity = Gravity.BOTTOM | Gravity.START;
                    llp.leftMargin = Ui.dp(RecommendActivity.this, 14);
                    llp.bottomMargin = Ui.dp(RecommendActivity.this, 10);
                    box.addView(logo, llp);
                }
                c.addView(box);
                c.addView(oneLine(it.title, 14, Ui.TEXT, true), wrapLp(8));
                List<String> parts = new ArrayList<>();
                String s = scoreText(it, true);
                if (!s.isEmpty()) parts.add(s);
                if (!it.year.isEmpty()) parts.add(it.year);
                if (!it.genre.isEmpty()) parts.add(it.genre);
                c.addView(oneLine(String.join(" · ", parts), 11.5f, Ui.MUTED, false),
                        wrapLp(3));
                card = c;
            } else {
                int w = (screenDpW() - railWidthDp() - 36 - 48) / 5;
                LinearLayout c = cardRoot(w);
                RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) c.getLayoutParams();
                lp.rightMargin = Ui.dp(RecommendActivity.this,
                        pos % cols == cols - 1 ? 0 : 12); // 末列右边距清
                lp.bottomMargin = Ui.dp(RecommendActivity.this, 16);
                c.addView(imageBox(w, w * 3 / 2,
                        !it.poster.isEmpty() ? it.poster : it.backdrop, 13));
                c.addView(oneLine(it.title, 13, Ui.TEXT, true), wrapLp(7));
                List<String> parts = new ArrayList<>();
                if (!it.year.isEmpty()) parts.add(it.year);
                String s = scoreText(it, false);
                if (!s.isEmpty()) parts.add(s);
                c.addView(oneLine(parts.isEmpty() ? " " : String.join(" · ", parts),
                        11, Ui.MUTED, false), wrapLp(2));
                card = c;
            }
            card.setTag(new int[]{-2, pos});
            card.setOnClickListener(v -> openItem(it));
            h.root.addView(card);
            if (hadFocus) {
                final long keyAtBind = keySeq;
                card.post(() -> {
                    if (openShelf == null || keySeq != keyAtBind) return;
                    View cur = getCurrentFocus();
                    if (cur == null || !cur.isShown() || cur == card)
                        card.requestFocus();
                });
            }
        }

        @Override public int getItemCount() { return shelfItems.size(); }
    }

    // ---------- 焦点 ----------
    private boolean isDescendant(View parent, View child) {
        View v = child;
        while (v != null) {
            if (v == parent) return true;
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        return false;
    }

    private void focusRowCard(int rowIdx, int pos) {
        if (rowIdx < 0 || rowIdx >= rows.size()) return;
        int count = rowCardCount(rowIdx);
        if (count <= 0) return;
        // 序号超了钳到本行最后一张：上一行第 10 张往下、下一行只有
        // 4 张时落第 4 张，不许找不存在的卡把焦点卡死在原地。
        final int target = Math.min(Math.max(0, pos), count - 1);
        final View before = getCurrentFocus();
        final long keyAtStart = keySeq;
        list.scrollToPosition(rowIdx);
        list.post(() -> {
            RecyclerView.ViewHolder h = list.findViewHolderForAdapterPosition(rowIdx);
            if (h == null) return;
            // 行内横滚先滚到目标卡再落焦：屏外卡还没绑出来，
            // 直接 findCard 找不到，左右/上下都会卡在屏边。
            RecyclerView inner = findRowList(h.itemView, rowIdx);
            if (inner != null) inner.scrollToPosition(target);
            Runnable land = () -> {
                // 连按时旧落焦放弃，不盖用户最新意图；二级页开着不抢底层
                if (keySeq != keyAtStart || openShelf != null) return;
                View card = findCard(h.itemView, target);
                if (card != null) card.requestFocus();
                else if (getCurrentFocus() == before || getCurrentFocus() == null)
                    list.postDelayed(() -> {
                        if (keySeq != keyAtStart || openShelf != null) return;
                        View retry = findCard(h.itemView, target);
                        if (retry != null
                                && (getCurrentFocus() == before
                                    || getCurrentFocus() == null))
                            retry.requestFocus();
                    }, 80);
            };
            if (inner != null) inner.post(land); else land.run();
        });
    }

    private RecyclerView findRowList(View root, int rowIdx) {
        if (root instanceof RecyclerView
                && Integer.valueOf(rowIdx).equals(root.getTag()))
            return (RecyclerView) root;
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                RecyclerView found = findRowList(g.getChildAt(i), rowIdx);
                if (found != null) return found;
            }
        }
        return null;
    }

    private View findCard(View root, int pos) {
        if (root.getTag() instanceof int[]) {
            int[] t = (int[]) root.getTag();
            if (t[1] == pos && root.isFocusable()) return root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            View fallback = null;
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = findCard(g.getChildAt(i), pos);
                if (found != null) {
                    int[] t = (int[]) found.getTag();
                    if (t[1] == pos) return found;
                    if (fallback == null) fallback = found;
                }
            }
            return fallback;
        }
        return null;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        noteUserKey(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (openShelf != null) {
                if (code == KeyEvent.KEYCODE_BACK) { closeShelf(); return true; }
                View cur = getCurrentFocus();
                if (cur == null || !isDescendant(shelfOverlay, cur)) {
                    // 焦点不在二级页内（加载中被回收/底层残留）：方向/确认
                    // 一律先拉回返回钮，不许穿透到底层卡。
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT
                            || code == KeyEvent.KEYCODE_DPAD_RIGHT
                            || code == KeyEvent.KEYCODE_DPAD_UP
                            || code == KeyEvent.KEYCODE_DPAD_DOWN
                            || code == KeyEvent.KEYCODE_DPAD_CENTER) {
                        if (shelfBackBtn != null) shelfBackBtn.requestFocus();
                        return true;
                    }
                    return super.dispatchKeyEvent(event);
                }
                if (cur == shelfBackBtn) {
                    if (code == KeyEvent.KEYCODE_DPAD_DOWN
                            || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        if (!shelfItems.isEmpty()) {
                            shelfGrid.scrollToPosition(0);
                            shelfGrid.post(() -> focusGridCard(0));
                        } else if (shelfMoreBtn.getVisibility() == View.VISIBLE) {
                            shelfMoreBtn.requestFocus();
                        }
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT
                            || code == KeyEvent.KEYCODE_DPAD_UP) return true;
                    return super.dispatchKeyEvent(event);
                }
                if (cur != null && cur.getTag() instanceof int[]) {
                    int[] t = (int[]) cur.getTag();
                    if (t[0] == -2) {
                        int cols = openShelf.archetype
                                == RecommendData.ARCH_WIDE ? 3 : 5;
                        int pos = t[1];
                        int target = -1;
                        if (code == KeyEvent.KEYCODE_DPAD_LEFT && pos % cols > 0)
                            target = pos - 1;
                        else if (code == KeyEvent.KEYCODE_DPAD_RIGHT
                                && pos % cols < cols - 1
                                && pos + 1 < shelfItems.size()) target = pos + 1;
                        else if (code == KeyEvent.KEYCODE_DPAD_UP && pos >= cols)
                            target = pos - cols;
                        else if (code == KeyEvent.KEYCODE_DPAD_DOWN
                                && pos + cols < shelfItems.size()) target = pos + cols;
                        else if (code == KeyEvent.KEYCODE_DPAD_DOWN
                                && pos / cols < (shelfItems.size() - 1) / cols)
                            // 末行不满：同列序号超了钳到最后一张
                            target = shelfItems.size() - 1;
                        else if (code == KeyEvent.KEYCODE_DPAD_DOWN
                                && shelfHasMore) {
                            loadShelfPage();
                            return true;
                        }
                        if (target >= 0) {
                            shelfGrid.scrollToPosition(target);
                            final int ft = target;
                            shelfGrid.post(() -> focusGridCard(ft));
                            return true;
                        }
                        if ((code == KeyEvent.KEYCODE_DPAD_UP && pos < cols)
                                || (code == KeyEvent.KEYCODE_DPAD_LEFT
                                    && pos % cols == 0)) {
                            if (shelfBackBtn != null) shelfBackBtn.requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_LEFT
                                || code == KeyEvent.KEYCODE_DPAD_RIGHT
                                || code == KeyEvent.KEYCODE_DPAD_UP
                                || code == KeyEvent.KEYCODE_DPAD_DOWN)
                            return true;
                    }
                }
                return super.dispatchKeyEvent(event);
            }
            View cur = getCurrentFocus();
            if (cur == backBtn || cur == refreshBtn) {
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    for (int r = 0; r < rows.size(); r++)
                        if (rowCardCount(r) > 0) { focusRowCard(r, 0); break; }
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            if (cur != null && cur.getTag() instanceof int[]) {
                int[] t = (int[]) cur.getTag();
                int rowIdx = t[0], pos = t[1];
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    // 跳过加载中/空/提示行（无可聚焦卡），一路到顶回返回钮；
                    // 序号由 focusRowCard 按目标行张数钳位。
                    int r = rowIdx - 1;
                    while (r >= 0 && rowCardCount(r) <= 0) r--;
                    if (r < 0) backBtn.requestFocus();
                    else focusRowCard(r, Math.max(0, pos));
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    int r = rowIdx + 1;
                    while (r < rows.size() && rowCardCount(r) <= 0) r++;
                    if (r < rows.size()) focusRowCard(r, Math.max(0, pos));
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT && pos <= 0) return true;
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    int count = rowCardCount(rowIdx);
                    if (pos >= count - 1) return true;
                    focusRowCard(rowIdx, pos + 1);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                    focusRowCard(rowIdx, pos - 1);
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** 本行真正可聚焦的卡数：加载中占位/空货架/提示行是 0，
     *  上下换行跳过它们，序号钳位也按这个数。 */
    private int rowCardCount(int rowIdx) {
        if (rowIdx < 0 || rowIdx >= rows.size()) return 0;
        Row r = rows.get(rowIdx);
        if (r.type == ROW_HERO)
            return r.items == null ? 0 : Math.max(1, r.items.size());
        if (r.type == ROW_SHELF)
            return r.items == null ? 0 : r.items.size();
        if (r.entries != null) return r.entries.size();
        if (r.deckShelves != null) return r.deckShelves.size();
        return 0;
    }
}
