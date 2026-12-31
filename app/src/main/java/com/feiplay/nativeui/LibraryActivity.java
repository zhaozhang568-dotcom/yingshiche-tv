package com.feiplay.nativeui;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.cache.RoomDataManger;
import com.github.tvbox.osc.cache.VodCollect;
import com.github.tvbox.osc.cache.VodRecord;
import com.github.tvbox.osc.data.AppDataManager;
import com.github.tvbox.osc.cache.VodRecordDao;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.HistoryHelper;
import com.google.gson.Gson;
import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 收藏 / 历史页：照原版 A 影院版式（LibraryWide.kt）原生 View 重写。
 * Intent extra "mode" = "collect"（收藏）或 "history"（历史），默认收藏。
 *
 * 实现选型：单个 RecyclerView 多视图类型（主视觉/货架/工具条/段头/海报/
 * 片库/空状态），与原版 LazyVerticalGrid 同构。理由：整页只有一条滚动轴，
 * 焦点目标行未挂载时可先滚后落焦（停靠机制防焦点闪到顶栏）；海报行按
 * 显示尺寸解码、回收复用，滚动不整页重绑。顶栏与多选坞是悬浮层（原版
 * CinemaScaffold 同样），不进列表，搜索输入时列表重建不丢输入焦点。
 *
 * 数值照原版 TV 档量：画布 1280×720dp，顶栏 64、主视觉 (720-64)×0.58=380、
 * 主海报高 380×0.72=274 宽 183、边距 40、海报格 148+间隔 22（7 列）、
 * 继续观看卡 344×194、进度条 300×6、主按钮 54。历史主视觉接刮削
 * 横图铺底+渐变压暗（Koh 2026-12-30 定），无模糊/倒影/视差/淡入、
 * 无阴影、轮播瞬切；收藏仍实色面板。
 */
public class LibraryActivity extends TvActivity {
    private static final int ROW_HERO = 0, ROW_SHELF = 1, ROW_TOOLBAR = 2,
            ROW_HEADER = 3, ROW_POSTER = 4, ROW_SOURCES = 5, ROW_EMPTY = 6,
            ROW_NORESULT = 7;
    private static final int HERO_MAX = 6;
    private static final long HERO_INTERVAL_MS = 12000L;
    private static final float FINISHED_RATIO = 0.95f;

    private final Handler main = new Handler(Looper.getMainLooper());

    // ------------------------------------------------------------ 数据模型
    private static class Item {
        String key, sourceKey, vodId, name, pic, sourceName, watchedText;
        int collectId = -1;
        VodInfo info;
        int episodeIndex = -1;
        long resumePos = 0, updateTime = 0;
        String playFlag;
        boolean hasProgress, inProgress, finished;
        float progressRatio;
    }

    private static class Row {
        final int type;
        Item item;
        String label, hint, trailing;
        int flat = -1;      // 海报在 visible 中的序号
        int section = -1;   // 海报所属段（历史分段用）
        Row(int type) { this.type = type; }
    }

    /** 焦点身份：刷新/返回后按身份找原控件，不按位置（条目会挪位）。 */
    private static class Fid {
        static final int BACK = 1, SEARCH = 2, SEARCH_EDIT = 3, SEARCH_CLOSE = 4,
                MANAGE = 5, CLEAR_ALL = 6, DONE = 7, HERO_PLAY = 8, HERO_DEL = 9,
                DOT = 10, STACK = 11, SHELF = 12, CHIP = 13, CLOSABLE = 14,
                POSTER = 15, SOURCE = 16, DOCK_ALL = 17, DOCK_DEL = 18;
        final int kind;
        final String key;
        final int idx;
        Fid(int kind, String key, int idx) { this.kind = kind; this.key = key; this.idx = idx; }
        static Fid of(int kind) { return new Fid(kind, null, -1); }
        static Fid key(int kind, String key) { return new Fid(kind, key, -1); }
        static Fid idx(int kind, int idx) { return new Fid(kind, null, idx); }
        boolean same(Fid o) {
            return o != null && kind == o.kind && idx == o.idx
                    && (key == null ? o.key == null : key.equals(o.key));
        }
    }

    private boolean historyMode;
    private boolean firstLoadDone = false;
    private boolean resumed = false;
    private String loadError = null;

    // 进页缓存先显（全局加载慢排查）：上次数据静态留存，首帧先画、后台刷新。
    // 缓存带接口身份：历史按接口分表，切接口后旧缓存不许再当种子展示
    // （旧版不记身份，切接口进历史先闪上一接口的记录、加载失败还留着）。
    private static final List<Item> cacheHistory = new ArrayList<>();
    private static final List<Item> cacheCollect = new ArrayList<>();

    /** 32：静态缓存存取都复制 Item。旧版种子展示与静态缓存共享同一批
     *  可变 Item，删除/进度/来源名改动串到缓存和下个 Library 实例。
     *  info 只读不改、共享引用。 */
    private static Item copyItem(Item it) {
        Item c = new Item();
        c.key = it.key; c.sourceKey = it.sourceKey; c.vodId = it.vodId;
        c.name = it.name; c.pic = it.pic; c.sourceName = it.sourceName;
        c.watchedText = it.watchedText; c.collectId = it.collectId;
        c.info = it.info; c.episodeIndex = it.episodeIndex;
        c.resumePos = it.resumePos; c.updateTime = it.updateTime;
        c.playFlag = it.playFlag; c.hasProgress = it.hasProgress;
        c.inProgress = it.inProgress; c.finished = it.finished;
        c.progressRatio = it.progressRatio;
        return c;
    }

    private static List<Item> copyItems(List<Item> src) {
        List<Item> out = new ArrayList<>(src.size());
        for (Item it : src) out.add(copyItem(it));
        return out;
    }
    private static String cacheHistoryApi = null;
    private static String cacheCollectApi = null;
    // loadData 单飞：onCreate+onResume 曾各发一轮全表查询，
    // 在飞时新请求合并为一轮补跑，不并发查两遍。
    private boolean loadInFlight = false;
    private boolean loadPending = false;
    private Fid loadPendingRestore = null;
    private boolean loadPendingInitial = false;
    private boolean loadFromCreate = false;
    private boolean loadPendingForce = false;
    // 行内容指纹：结构同序时只重绑内容真变了的行
    private final List<String> rowFingerprints = new ArrayList<>();
    // 刮削回调合并刷新货架/主视觉（每刮到一部整行重绑太贵）
    private boolean scrapeShelfDirty = false;
    // 分批续刮代次：新一轮 loadData 刮削作废旧批次链，不叠加打 TMDB
    private int scrapeGen = 0;
    private final Runnable scrapeRefresh = this::flushScrapeRefresh;

    private void flushScrapeRefresh() {
        if (!scrapeShelfDirty) return;
        scrapeShelfDirty = false;
        int shelf = rowPosOfType(ROW_SHELF);
        if (shelf >= 0) adapter.notifyItemChanged(shelf);
        int hero = rowPosOfType(ROW_HERO);
        if (hero >= 0) adapter.notifyItemChanged(hero);
        int sources = rowPosOfType(ROW_SOURCES);
        if (sources >= 0) adapter.notifyItemChanged(sources);
    }
    private final List<Item> all = new ArrayList<>();
    private final List<Item> watching = new ArrayList<>();
    private final List<Item> pool = new ArrayList<>();
    private final List<Item> visible = new ArrayList<>();
    private final List<List<Item>> sections = new ArrayList<>();
    private final List<String[]> sectionMeta = new ArrayList<>(); // label, hint
    private final List<String> sourceNames = new ArrayList<>();
    private final Map<String, List<Item>> sourceGroups = new LinkedHashMap<>();
    private long totalWatchedMs = 0;

    private int heroIndex = 0;
    private String heroKey = null;        // 收藏大图跟随焦点海报
    private int filter = 0;               // 历史：0全部 1在看 2看完
    private boolean byName = false;       // 收藏排序
    private String sourceFilter = null;   // 收藏站源筛选
    private String query = "";
    private boolean searchOpen = false;
    private boolean editing = false;
    private final Set<String> selected = new HashSet<>();

    private Fid currentFid = null;
    private Fid lastOpenFid = null;
    private String lastPosterKey = null;
    private String lastShelfKey = null;
    private String lastSourceName = null;
    private boolean parked = false;
    private long parkedAt = 0;
    // 落焦代次：每次新的落焦意图 +1，旧重试链发现代次变了立即作废，
    // 防多条重试链互相抢焦（内层货架/站源重试同理）。
    private int focusGen = 0;

    // 版式量（dp，按屏算，1280×720 时即原版数值）
    private float screenDpW = 1280, screenDpH = 720;
    private int cols = 7;
    private float heroH = 380, heroPosterH = 274, heroPosterW = 183;
    private float posterW = 149, posterH = 224;
    private boolean compact = false;

    // ------------------------------------------------------------ 控件
    private RecyclerView list;
    private GridLayoutManager glm;
    private RowAdapter adapter;
    private final List<Row> rows = new ArrayList<>();
    private String rowsSignature = "";

    private View backBtn, searchPill, searchBtn, searchClose, manageBtn,
            clearAllBtn, doneBtn, dock, dockAllBtn, dockDelBtn;
    private TextView titleTv, subtitleTv, dockCountTv;
    private EditText searchEdit;

    private final Runnable carouselTick = () -> {
        if (!carouselEligible()) { restartCarousel(); return; }
        heroIndex = (heroIndex + 1) % pool.size();
        int pos = rowPosOfType(ROW_HERO);
        if (pos >= 0) adapter.notifyItemChanged(pos);
        restartCarousel();
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        historyMode = "history".equals(getIntent().getStringExtra("mode"));
        measureMetrics();
        buildUi();
        // 首帧焦点停靠列表本身（无视觉）：数据回来前不让焦点闪到顶栏按钮。
        parkOnList();
        String apiNow = Hawk.get(HawkConfig.API_URL, "");
        // 接口身份口径统一 trim（旧版收藏不 trim、历史 trim）
        boolean seedValid = historyMode
                ? apiNow.trim().equals(cacheHistoryApi)
                : apiNow.trim().equals(cacheCollectApi);
        List<Item> seed = !seedValid ? new ArrayList<>()
                : copyItems(historyMode ? cacheHistory : cacheCollect);
        if (!seed.isEmpty()) {
            all.addAll(seed);
            firstLoadDone = true;
            derive();
            rebuildRows(Fid.of(Fid.HERO_PLAY), false);
            updateTopBar();
        }
        loadData(null, true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        restartCarousel();
        // 从详情回来：进度/收藏可能变了，刷新一遍，焦点按身份回原处。
        if (firstLoadDone) {
            Fid restore = lastOpenFid != null ? lastOpenFid : currentFid;
            lastOpenFid = null;
            loadData(restore, false);
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(carouselTick);
        super.onPause();
    }

    private void measureMetrics() {
        float density = getResources().getDisplayMetrics().density;
        android.util.DisplayMetrics real = Ui.realMetrics(this);
        if (density > 0) {
            screenDpW = real.widthPixels / density;
            screenDpH = real.heightPixels / density;
        }
        // 原版 CinemaMetrics 横屏 TV 档
        heroH = clamp((screenDpH - 64f) * 0.58f, 300f, 430f);
        compact = heroH < 340f || screenDpW < 760f;
        heroPosterH = heroH * (compact ? 0.74f : 0.72f);
        heroPosterW = heroPosterH * 2f / 3f;
        float avail = screenDpW - 80f;
        cols = Math.max(3, (int) ((avail + 22f) / (148f + 22f)));
        posterW = avail / cols - 22f;
        posterH = posterW * 1.5f;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private int dp(float v) { return Ui.dp(this, v); }

    // ------------------------------------------------------------ 顶栏/多选坞
    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);
        root.setClipChildren(false);

        list = new RecyclerView(this);
        glm = new GridLayoutManager(this, cols);
        glm.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            @Override public int getSpanSize(int position) {
                return position >= 0 && position < rows.size()
                        && rows.get(position).type == ROW_POSTER ? 1 : cols;
            }
        });
        list.setLayoutManager(glm);
        Ui.tune(list);
        list.setClipChildren(false);
        list.setClipToPadding(false);
        list.setPadding(dp(Ui.SPACE_PAGE), 0, dp(Ui.SPACE_PAGE), dp(112));
        adapter = new RowAdapter();
        list.setAdapter(adapter);
        root.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        root.addView(buildTopBar(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(64), Gravity.TOP));
        dock = buildDock();
        FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        dlp.bottomMargin = dp(22);
        root.addView(dock, dlp);
        setContentView(root);
    }

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(34), 0, dp(34), 0);
        // 滚动态顶栏底色：列表滚过主视觉后给实底，防海报透到标题下（原版 collapse）
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                // 一滚动就给顶栏实底：旧版滚过主视觉 60% 才实底，
                // 焦点落到货架时列表小滚一段，眉题/叠层海报正好
                // 透到副标题、搜索和管理钮下重叠看不清。
                boolean collapsed = glm.findFirstVisibleItemPosition() > 0
                        || rv.computeVerticalScrollOffset() > dp(2);
                bar.setBackgroundColor(collapsed ? Ui.BG : Color.TRANSPARENT);
            }
        });

        backBtn = iconBtn(IconView.BACK, 44, Fid.of(Fid.BACK), v -> onBackPressed());
        bar.addView(backBtn);
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setGravity(Gravity.CENTER_VERTICAL);
        titleTv = Ui.text(this, historyMode ? "播放历史" : "我的收藏", Ui.SP_TITLE, Ui.TEXT);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setSingleLine(true);
        subtitleTv = Ui.text(this, "正在加载…", Ui.SP_SMALL, Ui.secondaryColor());
        subtitleTv.setSingleLine(true);
        subtitleTv.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(titleTv);
        titles.addView(subtitleTv);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = dp(14);
        bar.addView(titles, tlp);

        // 搜索胶囊：44 圆钮展开成 280 输入框（原版 SearchPill）
        searchPill = buildSearchPill();
        bar.addView(searchPill);
        manageBtn = pillBtn("管理", false, Fid.of(Fid.MANAGE), v -> setEditing(true, true));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        mlp.leftMargin = dp(10);
        bar.addView(manageBtn, mlp);
        clearAllBtn = pillBtn("清空全部", false, Fid.of(Fid.CLEAR_ALL), v -> confirmClearAll());
        ((TextView) ((LinearLayout) clearAllBtn).getChildAt(0))
                .setTextColor(Color.parseColor("#FF6B6B"));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        clp.leftMargin = dp(10);
        clearAllBtn.setVisibility(View.GONE);
        bar.addView(clearAllBtn, clp);
        doneBtn = pillBtn("完成", true, Fid.of(Fid.DONE), v -> setEditing(false, true));
        LinearLayout.LayoutParams dnlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        dnlp.leftMargin = dp(10);
        doneBtn.setVisibility(View.GONE);
        bar.addView(doneBtn, dnlp);
        return bar;
    }

    private View buildSearchPill() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(glassBg(999));
        pill.setPadding(dp(12), 0, dp(4), 0);
        IconView icon = new IconView(this, IconView.SEARCH, Ui.TEXT);
        pill.addView(icon, new LinearLayout.LayoutParams(dp(20), dp(20)));
        searchEdit = new EditText(this);
        searchEdit.setHint(historyMode ? "搜索看过的影片" : "搜索收藏的影片");
        searchEdit.setHintTextColor(Ui.MUTED);
        searchEdit.setTextColor(Ui.TEXT);
        searchEdit.setTextSize(Ui.scaledSp(this, Ui.SP_BODY));
        searchEdit.setSingleLine(true);
        searchEdit.setBackground(null);
        searchEdit.setPadding(dp(8), 0, 0, 0);
        searchEdit.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchEdit.setTag(Fid.of(Fid.SEARCH_EDIT));
        searchEdit.setOnFocusChangeListener((v, f) -> {
            onAnyFocus(Fid.of(Fid.SEARCH_EDIT), f);
            // 展开态焦点在输入框，整条胶囊亮白框（原版 hasFocus 白框）
            pill.setBackground(f ? roundBg(Color.argb(33, 255, 255, 255),
                    Color.WHITE, 3, 999) : glassBg(999));
        });
        searchEdit.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                String q = s == null ? "" : s.toString();
                if (!q.equals(query)) {
                    query = q;
                    derive();
                    rebuildRows(null, true);
                    updateTopBar();
                    restartCarousel();
                }
            }
        });
        searchEdit.setVisibility(View.GONE);
        pill.addView(searchEdit, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        searchClose = iconBtn(IconView.CLOSE, 36, Fid.of(Fid.SEARCH_CLOSE),
                v -> closeSearch(true));
        searchClose.setBackground(null);
        searchClose.setVisibility(View.GONE);
        pill.addView(searchClose);
        // 圆钮态整颗可聚焦点击展开；展开态焦点在输入框/关闭钮
        searchBtn = pill;
        pill.setFocusable(true);
        pill.setFocusableInTouchMode(true);
        pill.setTag(Fid.of(Fid.SEARCH));
        pill.setOnFocusChangeListener((v, f) -> onAnyFocus(Fid.of(Fid.SEARCH), f));
        pill.setOnClickListener(v -> { if (!searchOpen) openSearch(); });
        pill.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
        return pill;
    }

    private View buildDock() {
        LinearLayout d = new LinearLayout(this);
        d.setOrientation(LinearLayout.HORIZONTAL);
        d.setGravity(Gravity.CENTER_VERTICAL);
        d.setBackground(roundBg(Ui.PANEL, Color.argb(90, 255, 255, 255), 1, 999));
        d.setPadding(dp(6), dp(6), dp(6), dp(6));
        dockCountTv = Ui.text(this, "点选海报", Ui.SP_BODY, Ui.TEXT);
        dockCountTv.setTypeface(Typeface.DEFAULT_BOLD);
        dockCountTv.setPadding(dp(18), 0, dp(18), 0);
        d.addView(dockCountTv);
        dockAllBtn = pillBtn("全选", false, Fid.of(Fid.DOCK_ALL), v -> toggleSelectAll());
        d.addView(dockAllBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44)));
        dockDelBtn = pillBtn("删除", false, Fid.of(Fid.DOCK_DEL), v -> confirmDeleteSelected());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(44));
        lp.leftMargin = dp(6);
        d.addView(dockDelBtn, lp);
        d.setVisibility(View.GONE);
        return d;
    }

    // ------------------------------------------------------------ 通用小件
    /** 玻璃胶囊底：白 13% + 细边，聚焦白描边 3dp（原版 libraryWhiteRing）。 */
    private Drawable glassBg(float radiusDp) {
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused},
                roundBg(Color.argb(33, 255, 255, 255), Ui.focusColor(), 3, radiusDp));
        s.addState(new int[]{},
                roundBg(Color.argb(33, 255, 255, 255),
                        Color.argb(23, 255, 255, 255), 1, radiusDp));
        return s;
    }

    private GradientDrawable roundBg(int fill, int stroke, float strokeDp, float radiusDp) {
        GradientDrawable d = (fill == Ui.focusColor() || stroke == Ui.focusColor())
                ? Ui.focusDrawable() : new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(Ui.cornerDp(radiusDp)));
        if (strokeDp > 0) d.setStroke(dp(strokeDp), stroke);
        return d;
    }

    /** 焦点框 overlay（只圈图片/卡面，标题在框外）：走 Ui.posterFrame
     *  双色描边（外白/粉+内深黑，Koh 2026-12-29 定方案二）。 */
    private View ringOverlay(float radiusDp) {
        View ring = new View(this);
        ring.setBackground(Ui.posterFrame(this, radiusDp));
        ring.setDuplicateParentStateEnabled(true);
        return ring;
    }

    private Drawable ringBg(float radiusDp) {
        return Ui.posterFrame(this, radiusDp);
    }

    private void makeFocusable(View v, Fid fid, View.OnClickListener click,
                               View.OnLongClickListener longClick) {
        v.setFocusable(true);
        v.setFocusableInTouchMode(true);
        v.setTag(fid);
        v.setElevation(0);
        v.setOnFocusChangeListener((view, f) -> onAnyFocus(fid, f));
        if (click != null) v.setOnClickListener(click);
        if (longClick != null) v.setOnLongClickListener(longClick);
    }

    private View iconBtn(int iconKind, float sizeDp, Fid fid, View.OnClickListener click) {
        FrameLayout btn = new FrameLayout(this);
        btn.setBackground(glassBg(999));
        IconView icon = new IconView(this, iconKind, Ui.TEXT);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(
                dp(sizeDp * 0.46f), dp(sizeDp * 0.46f), Gravity.CENTER);
        btn.addView(icon, ilp);
        btn.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        makeFocusable(btn, fid, click, null);
        return btn;
    }

    /** 文字胶囊 44 高（原版 TextPill）：filled=白底深字，其余玻璃底。 */
    private View pillBtn(String text, boolean filled, Fid fid, View.OnClickListener click) {
        LinearLayout btn = new LinearLayout(this);
        btn.setOrientation(LinearLayout.HORIZONTAL);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(18), 0, dp(18), 0);
        if (filled) {
            StateListDrawable s = new StateListDrawable();
            s.addState(new int[]{android.R.attr.state_focused},
                    roundBg(Ui.focusColor(), Color.BLACK, 2, 999));
            s.addState(new int[]{}, roundBg(Color.WHITE, Color.TRANSPARENT, 0, 999));
            btn.setBackground(s);
        } else {
            btn.setBackground(glassBg(999));
        }
        TextView tv = Ui.text(this, text, Ui.SP_BODY, filled ? Color.parseColor("#10141A") : Ui.TEXT);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        btn.addView(tv);
        makeFocusable(btn, fid, click, null);
        return btn;
    }

    private void setPillText(View pill, String text) {
        ((TextView) ((LinearLayout) pill).getChildAt(0)).setText(text);
    }

    private TextView boldText(String t, float sp, int color) {
        TextView tv = Ui.text(this, t, sp, color);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    /** 进度条：轨道 + 填充，圆角（原版 ProgressBar，无动画保流畅）。 */
    private static class ProgressView extends View {
        private float ratio;
        private int fillColor;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        ProgressView(android.content.Context c) { super(c); }
        void set(float r, int color) {
            ratio = Math.max(0f, Math.min(1f, r));
            fillColor = color;
            invalidate();
        }
        @Override protected void onDraw(Canvas canvas) {
            float h = getHeight(), w = getWidth();
            paint.setColor(Color.argb(36, 255, 255, 255));
            canvas.drawRoundRect(new RectF(0, 0, w, h), h / 2, h / 2, paint);
            if (ratio > 0) {
                paint.setColor(fillColor);
                float fw = Math.max(h, w * ratio);
                canvas.drawRoundRect(new RectF(0, 0, fw, h), h / 2, h / 2, paint);
            }
        }
    }

    /** 线条图标（返回/搜索/删除/播放/勾/关闭/爱心/历史），Canvas 描，不引资源。 */
    private static class IconView extends View {
        static final int BACK = 1, SEARCH = 2, TRASH = 3, PLAY = 4, CHECK = 5,
                CLOSE = 6, HEART = 7, HISTORY = 8, SEARCH_OFF = 9;
        private final int kind;
        private int color;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        IconView(android.content.Context c, int kind, int color) {
            super(c);
            this.kind = kind;
            this.color = color;
        }
        void setColor(int c) { color = c; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float s = Math.min(w, h);
            float cx = w / 2f, cy = h / 2f;
            paint.setColor(color);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            Path p = new Path();
            switch (kind) {
                case PLAY:
                    paint.setStyle(Paint.Style.FILL);
                    p.moveTo(cx - s * 0.28f, cy - s * 0.38f);
                    p.lineTo(cx + s * 0.42f, cy);
                    p.lineTo(cx - s * 0.28f, cy + s * 0.38f);
                    p.close();
                    canvas.drawPath(p, paint);
                    break;
                case BACK:
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(s * 0.11f);
                    p.moveTo(cx + s * 0.32f, cy);
                    p.lineTo(cx - s * 0.30f, cy);
                    p.moveTo(cx - s * 0.02f, cy - s * 0.30f);
                    p.lineTo(cx - s * 0.32f, cy);
                    p.lineTo(cx - s * 0.02f, cy + s * 0.30f);
                    canvas.drawPath(p, paint);
                    break;
                case SEARCH: case SEARCH_OFF:
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(s * 0.11f);
                    canvas.drawCircle(cx - s * 0.10f, cy - s * 0.10f, s * 0.30f, paint);
                    p.moveTo(cx + s * 0.12f, cy + s * 0.12f);
                    p.lineTo(cx + s * 0.38f, cy + s * 0.38f);
                    canvas.drawPath(p, paint);
                    if (kind == SEARCH_OFF) {
                        p.reset();
                        p.moveTo(cx - s * 0.24f, cy - s * 0.24f);
                        p.lineTo(cx + s * 0.04f, cy + s * 0.04f);
                        p.moveTo(cx + s * 0.04f, cy - s * 0.24f);
                        p.lineTo(cx - s * 0.24f, cy + s * 0.04f);
                        canvas.drawPath(p, paint);
                    }
                    break;
                case TRASH:
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(s * 0.09f);
                    p.moveTo(cx - s * 0.34f, cy - s * 0.26f);
                    p.lineTo(cx + s * 0.34f, cy - s * 0.26f);
                    p.moveTo(cx - s * 0.14f, cy - s * 0.26f);
                    p.lineTo(cx - s * 0.14f, cy - s * 0.40f);
                    p.lineTo(cx + s * 0.14f, cy - s * 0.40f);
                    p.lineTo(cx + s * 0.14f, cy - s * 0.26f);
                    p.moveTo(cx - s * 0.26f, cy - s * 0.26f);
                    p.lineTo(cx - s * 0.20f, cy + s * 0.40f);
                    p.lineTo(cx + s * 0.20f, cy + s * 0.40f);
                    p.lineTo(cx + s * 0.26f, cy - s * 0.26f);
                    p.moveTo(cx - s * 0.09f, cy - s * 0.08f);
                    p.lineTo(cx - s * 0.07f, cy + s * 0.24f);
                    p.moveTo(cx + s * 0.09f, cy - s * 0.08f);
                    p.lineTo(cx + s * 0.07f, cy + s * 0.24f);
                    canvas.drawPath(p, paint);
                    break;
                case CHECK:
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(s * 0.14f);
                    p.moveTo(cx - s * 0.32f, cy + s * 0.02f);
                    p.lineTo(cx - s * 0.08f, cy + s * 0.28f);
                    p.lineTo(cx + s * 0.34f, cy - s * 0.28f);
                    canvas.drawPath(p, paint);
                    break;
                case CLOSE:
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(s * 0.11f);
                    p.moveTo(cx - s * 0.26f, cy - s * 0.26f);
                    p.lineTo(cx + s * 0.26f, cy + s * 0.26f);
                    p.moveTo(cx + s * 0.26f, cy - s * 0.26f);
                    p.lineTo(cx - s * 0.26f, cy + s * 0.26f);
                    canvas.drawPath(p, paint);
                    break;
                case HEART:
                    paint.setStyle(Paint.Style.FILL);
                    p.moveTo(cx, cy + s * 0.38f);
                    p.cubicTo(cx - s * 0.55f, cy + s * 0.02f, cx - s * 0.42f,
                            cy - s * 0.42f, cx - s * 0.18f, cy - s * 0.42f);
                    p.cubicTo(cx - s * 0.05f, cy - s * 0.42f, cx, cy - s * 0.30f,
                            cx, cy - s * 0.22f);
                    p.cubicTo(cx, cy - s * 0.30f, cx + s * 0.05f, cy - s * 0.42f,
                            cx + s * 0.18f, cy - s * 0.42f);
                    p.cubicTo(cx + s * 0.42f, cy - s * 0.42f, cx + s * 0.55f,
                            cy + s * 0.02f, cx, cy + s * 0.38f);
                    p.close();
                    canvas.drawPath(p, paint);
                    break;
                case HISTORY:
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(s * 0.10f);
                    canvas.drawArc(new RectF(cx - s * 0.36f, cy - s * 0.36f,
                            cx + s * 0.36f, cy + s * 0.36f), -60, 300, false, paint);
                    p.moveTo(cx - s * 0.42f, cy - s * 0.34f);
                    p.lineTo(cx - s * 0.20f, cy - s * 0.34f);
                    p.lineTo(cx - s * 0.30f, cy - s * 0.12f);
                    p.moveTo(cx, cy - s * 0.20f);
                    p.lineTo(cx, cy);
                    p.lineTo(cx + s * 0.16f, cy + s * 0.10f);
                    canvas.drawPath(p, paint);
                    break;
                default:
                    break;
            }
        }
    }

    // ------------------------------------------------------------ 数据
    /** 封面地址：刮到的 TMDB 海报优先，源图兜底。源图常带防盗链/
     *  过期签名，下边海报墙整排蓝块多是源图死了；刮削图是稳定直链。 */
    private String posterUrl(Item it) {
        HeroArt art = HeroArt.cachedByKey(this, it.sourceKey, it.vodId);
        if (art != null && art.poster != null && !art.poster.isEmpty())
            return art.poster;
        return it.pic;
    }

    /** 同一部片各处同一封面链：刮削海报 → 源图 → 刮削横图。
     *  主视觉堆叠/继续观看货架（含底图）/海报墙/站源扇形全走这里，
     *  不再有的地方用刮削图、有的地方用源图。 */
    private List<String> coverUrls(Item it) {
        List<String> urls = new ArrayList<>();
        HeroArt art = HeroArt.cachedByKey(this, it.sourceKey, it.vodId);
        if (art != null && art.poster != null && !art.poster.isEmpty())
            urls.add(art.poster);
        if (it.pic != null && !it.pic.isEmpty() && !urls.contains(it.pic))
            urls.add(it.pic);
        if (art != null && art.backdrop != null && !art.backdrop.isEmpty()
                && !urls.contains(art.backdrop))
            urls.add(art.backdrop);
        return urls;
    }

    private void loadCover(android.widget.ImageView img, Item it, int w, int h) {
        loadCover(img, it, w, h, Ui.BG);
    }

    private void loadCover(android.widget.ImageView img, Item it, int w, int h,
                           int placeholderColor) {
        List<String> urls = coverUrls(it);
        if (urls.isEmpty()) {
            // 没刮到且源图也没有：直接生成片名封面，不留空位/蓝块。
            // placeholderColor=0 是货架底图（不要占位），保持透明。
            if (placeholderColor != 0) showTitleCover(img, it, w, h);
            else Ui.loadPoster(this, img, null, w, h, placeholderColor);
            return;
        }
        loadCoverAt(img, urls, 0, w, h, placeholderColor, it);
    }

    // 片名封面缓存：同名同尺寸复用，容量有界防长列表涨内存
    private final Map<String, Bitmap> titleCoverCache =
            new LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, Bitmap> e) { return size() > (Ui.lite32() ? 32 : 96); }
            };

    // 64：片名封面后台生成池（2 线程有界队列），主线程只贴图；
    // 在途登记防同封面滚动重绑重复生成。32 位保持原主线程路径不回退。
    private final java.util.concurrent.ThreadPoolExecutor titleCoverIo =
            new java.util.concurrent.ThreadPoolExecutor(2, 2,
                    30, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(32),
                    r -> {
                        Thread t = new Thread(r, "title-cover");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor
                            .DiscardOldestPolicy());
    { titleCoverIo.allowCoreThreadTimeOut(true); } // 空闲 30 秒回收，不常驻
    private final java.util.Set<String> titleCoverInFlight =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /** 生成片名封面：深色渐变（色相按片名散列、避开纯蓝块）+ 片名
     *  居中多行 + 站源小字。刮到真图后重绑即被真图替换。 */
    private void showTitleCover(ImageView img, Item it, int w, int h) {
        if (w <= 0 || h <= 0) return;
        String name = clean(it.name);
        if (name.isEmpty()) name = "未命名";
        float fontFactor = Ui.sp(this, 1f); // 字体档系数（sp(1)=档位倍率）
        // 64：缓存键带站源名——封面右下画站源小字，旧键只看片名，
        // 同名不同站源串用同一张、站源字是别人的。32 位键不变。
        String cacheKey = Ui.lite32()
                ? name + "|" + w + "x" + h + "|" + fontFactor
                : name + "|" + (it.sourceName == null ? "" : it.sourceName)
                        + "|" + w + "x" + h + "|" + fontFactor;
        Bitmap bmp;
        synchronized (titleCoverCache) { bmp = titleCoverCache.get(cacheKey); }
        if ((bmp == null || bmp.isRecycled()) && !Ui.lite32()) {
            // 64：缓存未命中不在主线程画（StaticLayout+渐变绑格时
            // 卡帧），先贴页底占位，后台画好 tag 还对得上才贴回；
            // 视图已换绑别的条目就不贴，不串图。
            com.bumptech.glide.Glide.with(this).clear(img);
            String tag = "titlecover|" + cacheKey;
            img.setTag(tag);
            img.setImageDrawable(new android.graphics.drawable.ColorDrawable(Ui.BG));
            if (titleCoverInFlight.add(cacheKey)) {
                final String fName = name;
                final String fSource = it.sourceName;
                try {
                    titleCoverIo.execute(() -> {
                        Bitmap made = null;
                        try {
                            made = makeTitleCover(fName, fSource, w, h, fontFactor);
                        } catch (Throwable ignored) {}
                        titleCoverInFlight.remove(cacheKey);
                        if (made == null) return;
                        synchronized (titleCoverCache) {
                            titleCoverCache.put(cacheKey, made);
                        }
                        final Bitmap fb = made;
                        img.post(() -> {
                            if (tag.equals(img.getTag()))
                                img.setImageDrawable(new BitmapDrawable(
                                        getResources(), fb));
                        });
                    });
                } catch (Throwable e) {
                    titleCoverInFlight.remove(cacheKey);
                }
            }
            return;
        }
        if (bmp == null || bmp.isRecycled()) {
            bmp = makeTitleCover(name, it.sourceName, w, h, fontFactor);
            synchronized (titleCoverCache) { titleCoverCache.put(cacheKey, bmp); }
        }
        // 清掉回收前在途的 Glide 请求，防它回来盖掉片名封面
        com.bumptech.glide.Glide.with(this).clear(img);
        img.setTag("titlecover|" + cacheKey);
        img.setImageDrawable(new BitmapDrawable(getResources(), bmp));
    }

    /** 片名封面绘制本体（64 后台线程 / 32 主线程共用，长相不变）。 */
    private Bitmap makeTitleCover(String name, String sourceName,
                                  int w, int h, float fontFactor) {
        {
            Bitmap bmp = Bitmap.createBitmap(Ui.imgDim(w), Ui.imgDim(h),
                    Ui.lite32() ? Bitmap.Config.RGB_565 : Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            if (Ui.lite32()) canvas.scale(0.66f, 0.66f); // 按降尺寸位图等比画
            float hue = Math.abs(name.hashCode() % 360);
            if (hue > 200f && hue < 250f) hue = 160f; // 不生成蓝块
            int top = Color.HSVToColor(new float[]{hue, 0.45f, 0.30f});
            int bottom = Color.HSVToColor(new float[]{hue, 0.55f, 0.13f});
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setShader(new LinearGradient(0, 0, 0, h, top, bottom,
                    Shader.TileMode.CLAMP));
            canvas.drawRect(0, 0, w, h, paint);
            paint.setShader(null);
            // 片名：按宽折行至多 4 行，字号随封面宽
            // 46：Paint.setTextSize 是像素，旧版只按封面宽算、不跟
            // 字体档；乘档位系数，封面布局不变
            float textSize = Math.max(dp(11), w * 0.11f) * fontFactor;
            paint.setColor(Color.WHITE);
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            paint.setTextSize(textSize);
            paint.setTextAlign(Paint.Align.CENTER);
            android.text.StaticLayout layout = android.text.StaticLayout.Builder
                    .obtain(name, 0, name.length(),
                            new android.text.TextPaint(paint),
                            Math.max(1, (int) (w * 0.82f)))
                    .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
                    .setMaxLines(4)
                    .setEllipsize(TextUtils.TruncateAt.END)
                    .build();
            canvas.save();
            canvas.translate((w - layout.getWidth()) / 2f,
                    (h - layout.getHeight()) / 2f);
            layout.draw(canvas);
            canvas.restore();
            if (sourceName != null && !sourceName.isEmpty()
                    && h > dp(70)) {
                paint.setTypeface(Typeface.DEFAULT);
                paint.setTextSize(Math.max(dp(9), w * 0.055f) * fontFactor);
                paint.setColor(Color.argb(200, 255, 255, 255));
                canvas.drawText(sourceName, w / 2f, h - dp(10), paint);
            }
            return bmp;
        }
    }

    // 32：坏图轮询按 ImageView 登记去重。旧版每次绑定都新起一条
    // postDelayed 轮询链（至多 16 次），同图重绑/滚动回绑叠多条链
    // 一起盯 tag、白烧主线程。WeakHashMap 视图回收自动清登记。
    private final java.util.Map<android.widget.ImageView, String> coverPolling =
            new java.util.WeakHashMap<>();

    private void loadCoverAt(android.widget.ImageView img, List<String> urls,
                             int idx, int w, int h, int placeholderColor,
                             Item it) {
        String url = urls.get(idx);
        String pollKey = url + "|" + Ui.imgDim(w) + "x" + Ui.imgDim(h)
                + "|" + idx;
        if (pollKey.equals(coverPolling.get(img))) return; // 已有链在盯
        coverPolling.put(img, pollKey);
        // 占位用页底色不用 PANEL 蓝：源图死了、备图还没回来时不留蓝块。
        Ui.loadPoster(this, img, url, w, h, placeholderColor);
        // Ui.loadPoster 全链（Glide→直连）失败后 tag=key|bad，
        // 负缓存命中即刻是 bad；盯到 bad 就换下一张走同一链，
        // 最后一张也死则落片名封面兜底（旧版停在页底色空位）。
        // tag 变了说明视图已换绑别的条目，停，不抢新图。
        // Ui.loadPoster 内部按 imgDim 降尺寸拼 tag，32 位这里不降
        // 就永远对不上，坏图换备图/片名封面链在轻量档整条失效
        String prefix = url + "|" + Ui.imgDim(w) + "x" + Ui.imgDim(h);
        Runnable[] check = new Runnable[1];
        int[] tries = {0};
        check[0] = () -> {
            // 链结束/视图脱离窗口/已换绑：清登记停链，重绑时新链再起
            if (isFinishing() || isDestroyed()
                    || !img.isAttachedToWindow()) {
                coverPolling.remove(img, pollKey);
                return;
            }
            Object tag = img.getTag();
            if (!(tag instanceof String)
                    || !((String) tag).startsWith(prefix + "|")) {
                coverPolling.remove(img, pollKey);
                return;
            }
            if (((String) tag).equals(prefix + "|bad")) {
                coverPolling.remove(img, pollKey);
                if (idx + 1 < urls.size())
                    loadCoverAt(img, urls, idx + 1, w, h, placeholderColor, it);
                else if (placeholderColor != 0)
                    showTitleCover(img, it, w, h);
                return;
            }
            if (((String) tag).equals(prefix + "|ok")) {
                coverPolling.remove(img, pollKey);
                return;
            }
            if (++tries[0] < 16)
                main.postDelayed(check[0], tries[0] < 2 ? 1200 : 2000);
            else coverPolling.remove(img, pollKey);
        };
        main.postDelayed(check[0], 300);
    }

    /** 给历史/收藏条目刮 TMDB 封面（集成开+填了 Token 才跑，没填不假装）。
     *  刮到一部只刷它那一行海报+货架/主视觉，不整表刷新抢焦点。 */
    private void scrapeCovers() {
        final int gen = ++scrapeGen;
        if (!HeroArt.active() || all.isEmpty()) return;
        List<Movie.Video> stubs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Item it : all) {
            if (it.vodId == null || it.vodId.isEmpty()
                    || it.name == null || it.name.isEmpty()) continue;
            if (!seen.add(it.sourceKey + ":" + it.vodId)) continue;
            HeroArt hit = HeroArt.cachedByKey(this, it.sourceKey, it.vodId);
            // 海报和横图都有才算刮完：只看海报会把缺横图的条目
            // 永久跳过，历史主视觉背景永远等不到图。
            if (hit != null && hit.poster != null && !hit.poster.isEmpty()
                    && hit.backdrop != null && !hit.backdrop.isEmpty())
                continue;
            Movie.Video v = new Movie.Video();
            v.id = it.vodId;
            v.name = clean(it.name);
            v.pic = it.pic;
            v.sourceKey = it.sourceKey;
            stubs.add(v);
        }
        if (stubs.isEmpty()) return;
        // 回调按 key 查 map，货架/主视觉 300ms 合并刷一次，
        // 不每部整行重绑内层列表。
        Map<String, Item> byArtKey = new HashMap<>();
        for (Item it : all) byArtKey.put(it.sourceKey + ":" + it.vodId, it);
        // 分批续刮：每批 40 部、批间隔 2.5s 续下一批，全部刮完为止
        // （旧版只刮前 40 部，40 名以后永远源图/空位）。HeroArt 自带
        // 在途去重+失败冷却，批次链只负责不一次性全压上去。
        scrapeBatch(stubs, 0, gen, byArtKey);
    }

    private void scrapeBatch(List<Movie.Video> stubs, int from, int gen,
                             Map<String, Item> byArtKey) {
        if (gen != scrapeGen || isFinishing() || isDestroyed()) return;
        int to = Math.min(stubs.size(),
                from + (Ui.lite32() ? 16 : 40));
        HeroArt.load(this, null,
                new ArrayList<>(stubs.subList(from, to)), (key, art) -> {
            if (isFinishing() || isDestroyed()) return;
            if (art == null || ((art.poster == null || art.poster.isEmpty())
                    && (art.backdrop == null || art.backdrop.isEmpty())))
                return;
            Item it = byArtKey.get(key);
            if (it != null) {
                int pos = posterRowPos(it.key);
                if (pos >= 0) adapter.notifyItemChanged(pos);
            }
            if (!scrapeShelfDirty) {
                scrapeShelfDirty = true;
                main.postDelayed(scrapeRefresh, 300);
            }
        });
        if (to < stubs.size()) {
            // 上一批还没跑完不续批：刮削只有 2 线程，定时续批会把
            // 全部历史塞进无界队列，退页后还跟首页/详情抢线程。
            Runnable[] next = new Runnable[1];
            next[0] = () -> {
                if (gen != scrapeGen || isFinishing() || isDestroyed()) return;
                if (HeroArt.inFlightCount() > 4) {
                    main.postDelayed(next[0], 3000);
                    return;
                }
                scrapeBatch(stubs, to, gen, byArtKey);
            };
            main.postDelayed(next[0], Ui.lite32() ? 5000 : 2500);
        }
    }

    private void loadData(Fid restore, boolean initial) {
        // 单飞合并：onCreate 与紧随的 onResume 曾各查一轮全表；
        // 在飞期间的新请求（删后刷新/详情回来）合并成一轮补跑。
        if (loadInFlight) {
            // 首载在飞时紧随的 onResume 刷新与首载同批数据，合并掉
            // 不补跑；删除/清空后的刷新 loadPendingForce 标记必须补跑。
            if (loadFromCreate && !loadPendingForce && !initial) return;
            loadPending = true;
            if (restore != null) loadPendingRestore = restore;
            loadPendingInitial = loadPendingInitial || initial;
            return;
        }
        loadInFlight = true;
        loadFromCreate = initial;
        loadPendingForce = false;
        final String apiAtLoad = Hawk.get(HawkConfig.API_URL, "");
        new Thread(() -> {
            List<Item> items = new ArrayList<>();
            long watched = 0;
            String error = null;
            try {
                if (historyMode) {
                    // 单查 VodRecord 一张表：updateTime 就在行上。
                    // 旧版 getAllVodRecord 全表读+逐条解析 dataJson，
                    // 再把同一张表全查一遍只为对 updateTime（全表两次）。
                    // 口径照 RoomDataManger.getAllVodRecord：按 updateTime
                    // 倒序、合并同名去重、上限 hisNum、超限修剪旧记录；
                    // 非合并时 SQL 限量（多取一些容错坏行），不整表进内存。
                    String api = RoomDataManger.currentHistoryApi();
                    int hisNum = HistoryHelper.getHisNum(
                            Hawk.get(HawkConfig.HISTORY_NUM, 0));
                    boolean merge = Hawk.get(HawkConfig.HISTORY_MERGE, false);
                    VodRecordDao dao = AppDataManager.get().getVodRecordDao();
                    int sqlLimit = merge ? Integer.MAX_VALUE
                            : Math.max(hisNum * 3, hisNum + 30);
                    List<VodRecord> recs = dao.getAll(api, sqlLimit);
                    Gson gson = new Gson();
                    Set<String> names = merge ? new HashSet<>() : null;
                    if (recs != null) for (VodRecord r : recs) {
                        if (items.size() >= hisNum) break;
                        VodInfo info = null;
                        try {
                            if (r.dataJson != null && !r.dataJson.isEmpty()) {
                                info = gson.fromJson(r.dataJson, VodInfo.class);
                                if (info != null) info.sourceKey = r.sourceKey;
                                if (info != null && info.name == null) info = null;
                            }
                        } catch (Throwable ignored) {}
                        if (info == null) continue;
                        if (merge) {
                            String name = info.name.trim();
                            if (!name.isEmpty() && !names.add(name)) continue;
                        }
                        Item it = fromHistory(info);
                        it.updateTime = r.updateTime;
                        items.add(it);
                    }
                    try {
                        if (dao.getCount(api) > hisNum) dao.reserver(api, hisNum);
                    } catch (Throwable ignored) {}
                    // 累计观看照原版口径：实际播放墙钟累计（WatchTime，
                    // 详情页播放时写入），不再拿历史进度合计冒充。
                    watched = WatchTime.totalMs(LibraryActivity.this, api);
                } else {
                    List<VodCollect> list = AppDataManager.get().getVodCollectDao().getAll();
                    if (list != null) for (VodCollect c : list) items.add(fromCollect(c));
                }
            } catch (Throwable e) {
                error = e.getMessage();
            }
            final String err = error;
            final long watchedMs = watched;
            main.post(() -> {
                loadInFlight = false;
                if (isFinishing() || isDestroyed()) return;
                boolean wasFirst = !firstLoadDone;
                firstLoadDone = true;
                loadError = err;
                if (err != null && !all.isEmpty()) {
                    // 加载失败保旧数据/旧缓存，不清屏不失效：
                    // 旧版失败也 all.clear()+缓存清空，闪一下空页。
                    updateTopBar();
                    restartCarousel();
                    drainPendingLoad();
                    return;
                }
                all.clear();
                all.addAll(items);
                // 原版：按 updateTime 倒序，历史按 key 去重
                Collections.sort(all, (a, b) -> Long.compare(b.updateTime, a.updateTime));
                if (historyMode) {
                    Set<String> seen = new HashSet<>();
                    all.removeIf(it -> !seen.add(it.key));
                }
                totalWatchedMs = watchedMs;
                selected.retainAll(keySet(all));
                if (all.isEmpty()) editing = false;
                if (sourceFilter != null && !historyMode) {
                    boolean stillThere = false;
                    for (Item it : all) if (sourceFilter.equals(sourceLabel(it))) stillThere = true;
                    if (!stillThere) sourceFilter = null;
                }
                if (err == null) {
                    List<Item> cache = historyMode ? cacheHistory : cacheCollect;
                    cache.clear();
                    cache.addAll(copyItems(all)); // 32 复制存入不共享
                    if (historyMode) cacheHistoryApi = apiAtLoad.trim();
                    else cacheCollectApi = apiAtLoad.trim();
                }
                derive();
                Fid target = restore;
                if (target == null && (wasFirst || initial))
                    target = all.isEmpty() ? Fid.of(Fid.BACK) : Fid.of(Fid.HERO_PLAY);
                rebuildRows(target, false);
                scrapeCovers();
                updateTopBar();
                restartCarousel();
                drainPendingLoad();
            });
        }, "library-load").start();
    }

    private void drainPendingLoad() {
        if (!loadPending) return;
        loadPending = false;
        Fid restore = loadPendingRestore;
        boolean initial = loadPendingInitial;
        loadPendingRestore = null;
        loadPendingInitial = false;
        loadData(restore, initial);
    }

    private static Set<String> keySet(List<Item> items) {
        Set<String> s = new HashSet<>();
        for (Item it : items) s.add(it.key);
        return s;
    }

    private String sourceNameOf(String sourceKey) {
        if (sourceKey == null || sourceKey.isEmpty()) return null;
        if ("tmdb".equals(sourceKey)) return "TMDB";
        try {
            SourceBean bean = ApiConfig.get().getSource(sourceKey);
            if (bean != null && bean.getName() != null
                    && !bean.getName().trim().isEmpty()) return bean.getName().trim();
        } catch (Throwable ignored) {}
        return null;
    }

    private Item fromCollect(VodCollect c) {
        Item it = new Item();
        it.collectId = c.getId();
        it.sourceKey = c.sourceKey;
        it.vodId = c.vodId;
        it.name = c.name;
        it.pic = c.pic;
        it.updateTime = c.updateTime;
        it.sourceName = sourceNameOf(c.sourceKey);
        it.key = "f:" + it.collectId;
        return it;
    }

    private Item fromHistory(VodInfo v) {
        Item it = new Item();
        it.info = v;
        it.sourceKey = v.sourceKey;
        it.vodId = v.id;
        it.name = v.name;
        it.pic = v.pic;
        it.playFlag = v.playFlag;
        it.sourceName = sourceNameOf(v.sourceKey);
        it.key = v.sourceKey + ":" + v.id;
        if (v.watchedEpisodeIndex >= 0) it.episodeIndex = v.watchedEpisodeIndex;
        else if (v.playIndex > 0 || v.playPosition > 0) it.episodeIndex = v.playIndex;
        if (v.playPosition > 0) it.resumePos = v.playPosition;
        it.hasProgress = v.playPosition > 0 && v.totalDuration > 0;
        it.progressRatio = it.hasProgress
                ? clamp((float) v.playPosition / (float) v.totalDuration, 0f, 1f) : 0f;
        it.inProgress = it.hasProgress && it.progressRatio < FINISHED_RATIO;
        it.finished = it.hasProgress && !it.inProgress;
        if (!TextUtils.isEmpty(v.watchedEpisodeName)) {
            it.watchedText = "看到「" + v.watchedEpisodeName.trim() + "」";
        } else if (!TextUtils.isEmpty(v.playNote)) {
            it.watchedText = "看到 " + v.playNote.trim();
        } else if (it.episodeIndex >= 0 && (v.watchedEpisodeCount > 1
                || v.playPosition > 0)) {
            it.watchedText = "看到第 " + (it.episodeIndex + 1) + " 集";
        } else if (!TextUtils.isEmpty(v.note)) {
            it.watchedText = clean(v.note);
        }
        return it;
    }

    private String sourceLabel(Item it) {
        return it.sourceName != null ? it.sourceName : "未知站源";
    }

    private boolean searching() { return !query.trim().isEmpty(); }
    private boolean heroVisible() { return !all.isEmpty() && !searching(); }
    private boolean shelfVisible() {
        return historyMode && !searching() && filter == 0 && watching.size() >= 2;
    }
    private boolean sourcesVisible() {
        return !historyMode && !searching() && sourceGroups.size() >= 2;
    }

    /** 由 all 派生 watching/pool/visible/分段/片库，口径照原版。 */
    private void derive() {
        watching.clear();
        for (Item it : all) if (it.inProgress) watching.add(it);
        pool.clear();
        if (historyMode) {
            // 主视觉先轮在看的，再补最近看过的（原版 pool）
            for (Item it : watching) if (pool.size() < HERO_MAX) pool.add(it);
            for (Item it : all) {
                if (pool.size() >= HERO_MAX) break;
                if (!it.inProgress) pool.add(it);
            }
            if (heroIndex >= pool.size()) heroIndex = 0;
        }
        visible.clear();
        String q = query.trim().toLowerCase(Locale.ROOT);
        for (Item it : all) {
            if (!q.isEmpty() && !clean(it.name).toLowerCase(Locale.ROOT).contains(q))
                continue;
            if (historyMode) {
                if (filter == 1 && !it.inProgress) continue;
                if (filter == 2 && !(it.hasProgress
                        && it.progressRatio >= FINISHED_RATIO)) continue;
            } else if (sourceFilter != null && !sourceFilter.equals(sourceLabel(it))) {
                continue;
            }
            visible.add(it);
        }
        if (!historyMode && byName) {
            java.text.Collator collator = java.text.Collator.getInstance(Locale.CHINA);
            Collections.sort(visible, (a, b) ->
                    collator.compare(clean(a.name), clean(b.name)));
        }
        sections.clear();
        sectionMeta.clear();
        if (historyMode) groupByDay();
        sourceGroups.clear();
        sourceNames.clear();
        if (!historyMode) {
            Map<String, List<Item>> grouped = new LinkedHashMap<>();
            for (Item it : all)
                grouped.computeIfAbsent(sourceLabel(it), k -> new ArrayList<>()).add(it);
            List<Map.Entry<String, List<Item>>> entries =
                    new ArrayList<>(grouped.entrySet());
            Collections.sort(entries, (a, b) ->
                    Integer.compare(b.getValue().size(), a.getValue().size()));
            for (Map.Entry<String, List<Item>> e : entries) {
                sourceGroups.put(e.getKey(), e.getValue());
                sourceNames.add(e.getKey());
            }
        }
    }

    /** 今天/昨天/本周/近一个月/更早（原版 groupByDay 口径）。 */
    private void groupByDay() {
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        long start = cal.getTimeInMillis();
        long day = 86_400_000L;
        String[] labels = {"今天", "昨天", "本周", "近一个月", "更早"};
        String[] hints = {formatDay(start), formatDay(start - day),
                "近 7 天", "近 30 天", "一个月以前"};
        List<List<Item>> buckets = new ArrayList<>();
        for (int i = 0; i < 5; i++) buckets.add(new ArrayList<>());
        for (Item it : visible) {
            long t = it.updateTime;
            int b = t >= start ? 0 : t >= start - day ? 1
                    : t >= start - 6 * day ? 2 : t >= start - 29 * day ? 3 : 4;
            buckets.get(b).add(it);
        }
        for (int i = 0; i < 5; i++) {
            if (buckets.get(i).isEmpty()) continue;
            sections.add(buckets.get(i));
            sectionMeta.add(new String[]{labels[i], hints[i]});
        }
    }

    // ------------------------------------------------------------ 行模型/刷新
    private List<Row> buildRows() {
        List<Row> out = new ArrayList<>();
        if (!firstLoadDone) return out;
        if (all.isEmpty()) {
            out.add(new Row(ROW_EMPTY));
            return out;
        }
        if (heroVisible()) out.add(new Row(ROW_HERO));
        if (shelfVisible()) out.add(new Row(ROW_SHELF));
        out.add(new Row(ROW_TOOLBAR));
        if (visible.isEmpty()) {
            Row r = new Row(ROW_NORESULT);
            r.label = searching() ? "没有找到「" + query.trim() + "」"
                    : historyMode ? "这个筛选下没有记录" : "这个站源下没有收藏";
            out.add(r);
        } else if (historyMode) {
            int flat = 0;
            for (int s = 0; s < sections.size(); s++) {
                Row h = new Row(ROW_HEADER);
                h.label = sectionMeta.get(s)[0];
                h.hint = sectionMeta.get(s)[1];
                h.trailing = sections.get(s).size() + " 部";
                h.section = s;
                out.add(h);
                for (Item it : sections.get(s)) {
                    Row r = new Row(ROW_POSTER);
                    r.item = it;
                    r.flat = flat++;
                    r.section = s;
                    out.add(r);
                }
            }
        } else {
            for (int i = 0; i < visible.size(); i++) {
                Row r = new Row(ROW_POSTER);
                r.item = visible.get(i);
                r.flat = i;
                out.add(r);
            }
        }
        if (sourcesVisible()) out.add(new Row(ROW_SOURCES));
        return out;
    }

    /** 结构签名：行类型+条目身份顺序。变了才整表刷新（会回收焦点控件）。 */
    private String signatureOf(List<Row> list) {
        StringBuilder sb = new StringBuilder();
        sb.append(historyMode ? 'h' : 'f').append('|')
                .append(filter).append(byName ? 1 : 0).append('|')
                .append(sourceFilter).append('|').append(query.trim()).append('|');
        for (Row r : list) {
            sb.append(r.type);
            if (r.item != null) sb.append(':').append(r.item.key);
            if (r.type == ROW_HEADER) sb.append(':').append(r.label);
            if (r.type == ROW_SHELF)
                for (Item it : watching) sb.append(':').append(it.key);
            if (r.type == ROW_SOURCES)
                for (String n : sourceNames) sb.append(':').append(n);
            sb.append(';');
        }
        return sb.toString();
    }

    /**
     * 刷新列表并保焦点：
     * - 结构同序：只刷行内容，焦点控件不被回收，焦点原地不动（旧版
     *   isFullRefresh 同理，真机确认不闪）；
     * - 结构变了：焦点在列表内先停靠列表本身再整表刷新，布局后按身份
     *   落回原控件，全程不经过顶栏「管理/清空」；焦点在顶栏/坞上则
     *   不抢（搜索输入时列表重建不丢字）。
     */
    /** 行内容指纹：绑定真正用到的字段。结构同序时只重绑指纹变了的行，
     *  旧版 notifyItemRangeChanged 全行重绑（主视觉/货架内层列表跟着
     *  整排重绑），每次回页/进出编辑都卡一下。 */
    private String itemFingerprint(Item it) {
        if (it == null) return "";
        return it.key + '|' + it.name + '|' + posterUrl(it) + '|'
                + it.updateTime + '|' + it.watchedText + '|'
                + it.progressRatio + '|' + it.hasProgress + it.finished
                + it.inProgress + '|' + it.sourceName + '|'
                + editing + selected.contains(it.key);
    }

    private String rowFingerprint(Row r) {
        switch (r.type) {
            case ROW_POSTER:
                return "p" + itemFingerprint(r.item);
            case ROW_HERO: {
                StringBuilder sb = new StringBuilder("hero");
                sb.append(heroIndex).append('|').append(heroKey).append('|')
                        .append(editing);
                for (Item it : pool) sb.append('|').append(itemFingerprint(it));
                Item hi = heroItem();
                if (hi != null) sb.append('|').append(itemFingerprint(hi));
                return sb.toString();
            }
            case ROW_SHELF: {
                StringBuilder sb = new StringBuilder("shelf");
                for (Item it : watching)
                    sb.append('|').append(itemFingerprint(it));
                return sb.toString();
            }
            case ROW_TOOLBAR:
                return "tb" + filter + byName + editing + sourceFilter
                        + all.size() + '|' + watching.size() + '|'
                        + visible.size() + '|' + totalWatchedMs;
            case ROW_SOURCES: {
                StringBuilder sb = new StringBuilder("src");
                sb.append(sourceFilter);
                for (Map.Entry<String, List<Item>> e : sourceGroups.entrySet())
                    sb.append('|').append(e.getKey()).append(':')
                            .append(e.getValue().size());
                return sb.toString();
            }
            default:
                return "r" + r.type + '|' + r.label + '|' + r.hint
                        + '|' + r.trailing;
        }
    }

    /** 只重绑内容真变了的行；指纹表与行数对不上时整表刷并重建指纹。 */
    private void refreshChangedRows() {
        if (rowFingerprints.size() != rows.size()) {
            rowFingerprints.clear();
            for (Row r : rows) rowFingerprints.add(rowFingerprint(r));
            if (!rows.isEmpty()) adapter.notifyItemRangeChanged(0, rows.size());
            return;
        }
        for (int i = 0; i < rows.size(); i++) {
            String fp = rowFingerprint(rows.get(i));
            if (!fp.equals(rowFingerprints.get(i))) {
                rowFingerprints.set(i, fp);
                adapter.notifyItemChanged(i);
            }
        }
    }

    private void rebuildRows(Fid restore, boolean scrollTop) {
        List<Row> next = buildRows();
        String sig = signatureOf(next);
        boolean full = !sig.equals(rowsSignature);
        rows.clear();
        rows.addAll(next);
        rowsSignature = sig;
        if (!full) {
            refreshChangedRows();
            // 结构同序早退也要保焦点：从详情返回同签名时焦点可能已丢
            // （null/停在 list 本身），旧版直接 return 就再也落不回来。
            // 焦点正常在顶栏/搜索输入/多选坞时不抢；restore 明确给了
            // 身份、或焦点已丢（且非停靠期）时，布局后按身份落焦。
            View cur = getCurrentFocus();
            boolean focusOutsideList = cur != null && cur != list && !isFocusInList();
            boolean focusLost = !parked && (cur == null || cur == list);
            if (!focusOutsideList && (restore != null || focusLost)) {
                Fid t = restore != null ? restore
                        : currentFid != null ? currentFid : defaultFid();
                final int genAtSchedule = focusGen;
                list.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (focusGen != genAtSchedule) return; // 已有更新的落焦意图
                    // post 期间焦点若已被用户带到顶栏/搜索，不抢
                    View now = getCurrentFocus();
                    if (now != null && now != list && !isFocusInList()) return;
                    focusIdentity(t, true);
                });
            }
            return;
        }
        boolean focusInList = isFocusInList();
        Fid target = restore != null ? restore : currentFid;
        if (target == null && focusInList) target = defaultFid();
        rowFingerprints.clear();
        for (Row r : rows) rowFingerprints.add(rowFingerprint(r));
        // 整表刷新先停靠走 Ui 公共入口（须在 parkOnList 封子孙之前，
        // 否则 Ui 记下的「停靠前状态」就是封锁态、恢复时又封回去）；
        // 刷完再 parkOnList 接管本页停靠标记/超时保险。
        boolean park = focusInList || restore != null;
        Ui.notifyGridDataSetChanged(list, park);
        if (park) parkOnList();
        if (scrollTop) list.scrollToPosition(0);
        if (target != null && (focusInList || restore != null)) {
            final Fid t = target;
            final int genAtSchedule = focusGen;
            list.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                // 期间已有更新的落焦意图（如关搜索回胶囊），旧恢复作废不抢
                if (focusGen != genAtSchedule) return;
                focusIdentity(t, true);
            });
        } else {
            // 焦点在顶栏/搜索且无恢复身份：作废旧落焦重试链防抢焦
            focusGen++;
            if (parked) unparkList();
        }
    }

    private boolean isFocusInList() {
        View cur = getCurrentFocus();
        if (cur == null || cur == list) return true;
        View v = cur;
        while (v != null) {
            if (v == list) return true;
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        return false;
    }

    private int rowPosOfType(int type) {
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).type == type) return i;
        return -1;
    }

    private int posterRowPos(String key) {
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (r.type == ROW_POSTER && r.item != null && r.item.key.equals(key))
                return i;
        }
        return -1;
    }

    private Item itemByKey(String key) {
        if (key == null) return null;
        for (Item it : all) if (it.key.equals(key)) return it;
        return null;
    }

    private int visibleFlatOf(String key) {
        for (int i = 0; i < visible.size(); i++)
            if (visible.get(i).key.equals(key)) return i;
        return -1;
    }

    // ------------------------------------------------------------ 顶栏/坞状态
    private void updateTopBar() {
        boolean empty = firstLoadDone && all.isEmpty();
        searchPill.setVisibility(empty || editing ? View.GONE : View.VISIBLE);
        manageBtn.setVisibility(empty || editing ? View.GONE : View.VISIBLE);
        clearAllBtn.setVisibility(!empty && editing ? View.VISIBLE : View.GONE);
        doneBtn.setVisibility(!empty && editing ? View.VISIBLE : View.GONE);
        dock.setVisibility(editing && !empty ? View.VISIBLE : View.GONE);
        if (!firstLoadDone) {
            subtitleTv.setText("正在加载…");
        } else if (loadError != null) {
            subtitleTv.setText((historyMode ? "历史" : "收藏") + "加载失败：" + loadError);
        } else if (editing) {
            subtitleTv.setText(selected.isEmpty()
                    ? (historyMode ? "点选要删除的记录" : "点选要移除的影片")
                    : historyMode ? "已选 " + selected.size() + " 条记录"
                    : "已选 " + selected.size() + " 部");
        } else if (all.isEmpty()) {
            subtitleTv.setText(historyMode ? "看过的影片会按时间排在这里"
                    : "在详情页点按爱心，喜欢的影片会出现在这里");
        } else if (historyMode) {
            subtitleTv.setText(all.size() + " 条记录 · " + watching.size() + " 部在看");
        } else {
            subtitleTv.setText(all.size() + " 部影片 · 来自 "
                    + sourceGroups.size() + " 个站源");
        }
        dockCountTv.setText(selected.isEmpty() ? "点选海报"
                : "已选 " + selected.size() + " 项");
        setPillText(dockAllBtn,
                !visible.isEmpty() && selected.size() >= visible.size()
                        ? "取消全选" : "全选");
        dockDelBtn.setAlpha(selected.isEmpty() ? 0.4f : 1f);
    }

    // ------------------------------------------------------------ 搜索/管理
    private void openSearch() {
        searchOpen = true;
        searchPill.setFocusable(false);
        searchEdit.setVisibility(View.VISIBLE);
        searchClose.setVisibility(View.VISIBLE);
        searchPill.setLayoutParams(new LinearLayout.LayoutParams(dp(280), dp(44)));
        focusIdentity(Fid.of(Fid.SEARCH_EDIT), false);
        InputMethodManager imm = (InputMethodManager)
                getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(searchEdit, InputMethodManager.SHOW_IMPLICIT);
    }

    private void closeSearch(boolean refocus) {
        boolean wasSearching = searching();
        searchOpen = false;
        query = "";
        if (!searchEdit.getText().toString().isEmpty()) searchEdit.setText("");
        searchEdit.setVisibility(View.GONE);
        searchClose.setVisibility(View.GONE);
        searchPill.setFocusable(true);
        searchPill.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));
        InputMethodManager imm = (InputMethodManager)
                getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(searchEdit.getWindowToken(), 0);
        if (wasSearching) {
            derive();
            rebuildRows(null, true);
            updateTopBar();
            restartCarousel();
        }
        if (refocus) focusIdentity(Fid.of(Fid.SEARCH), false);
    }

    private void setEditing(boolean on, boolean moveFocus) {
        if (editing == on) return;
        editing = on;
        if (!on) selected.clear();
        updateTopBar();
        refreshChangedRows();
        restartCarousel();
        if (moveFocus) focusIdentity(Fid.of(on ? Fid.DONE : Fid.MANAGE), false);
    }

    private void startEditWith(Item it) {
        editing = true;
        selected.clear();
        selected.add(it.key);
        updateTopBar();
        refreshChangedRows();
        restartCarousel();
    }

    private void toggleSelect(Item it) {
        if (!selected.remove(it.key)) selected.add(it.key);
        updateTopBar();
        int pos = posterRowPos(it.key);
        if (pos >= 0) adapter.notifyItemChanged(pos);
        int shelfPos = rowPosOfType(ROW_SHELF);
        if (shelfPos >= 0) adapter.notifyItemChanged(shelfPos);
    }

    private void toggleSelectAll() {
        if (!visible.isEmpty() && selected.size() >= visible.size()) selected.clear();
        else for (Item it : visible) selected.add(it.key);
        updateTopBar();
        refreshChangedRows();
    }

    // ------------------------------------------------------------ 打开/删除
    private void openItem(Item it, Fid from) { openItem(it, from, false); }

    private void openItem(Item it, Fid from, boolean force) {
        if (editing && !force) { toggleSelect(it); return; }
        lastOpenFid = from;
        if (!historyMode && "tmdb".equals(it.sourceKey)
                && it.vodId != null && it.vodId.contains(":")) {
            String[] parts = it.vodId.split(":", 2);
            Intent tmdb = new Intent(this, TmdbDetailActivity.class);
            try {
                tmdb.putExtra("tmdbId", Integer.parseInt(parts[1]));
            } catch (Throwable ignored) {}
            tmdb.putExtra("isMovie", "movie".equals(parts[0]));
            tmdb.putExtra("title", it.name);
            tmdb.putExtra("poster", posterUrl(it));
            startActivity(tmdb);
            return;
        }
        Intent intent = Ui.detailIntent(this, it.sourceKey, it.vodId, it.name, posterUrl(it));
        if (historyMode) {
            if (it.episodeIndex >= 0) intent.putExtra("episodeIndex", it.episodeIndex);
            // 续播钳制：已看完/距片尾不足 15s 不带续播位置，本集从头播，
            // 不一进详情就播完跳下一集；其余钳到片尾前 15s 以内。
            long resume = it.resumePos;
            if (it.info != null && it.info.totalDuration > 0) {
                long tail = it.info.totalDuration - 15_000L;
                resume = (it.finished || resume >= tail) ? 0
                        : Math.min(resume, Math.max(0, tail));
            }
            if (resume > 0) intent.putExtra("resumePos", resume);
            if (!TextUtils.isEmpty(it.playFlag)) intent.putExtra("playFlag", it.playFlag);
        }
        startActivity(intent);
    }

    /** 删除两步确认：先弹确认框（原版 ConfirmWide），确认才真删。 */
    private void confirmDelete(List<Item> targets, Fid after) {
        if (targets.isEmpty()) return;
        String title, message, confirm;
        if (historyMode) {
            title = targets.size() == 1 ? "删除这条记录"
                    : "删除 " + targets.size() + " 条记录";
            message = targets.size() == 1
                    ? "「" + clean(targets.get(0).name) + "」的播放记录和续播位置会一起删除。"
                    : "选中的 " + targets.size() + " 条播放记录和续播位置会一起删除。";
            confirm = "删除";
        } else {
            title = targets.size() == 1 ? "取消收藏"
                    : "移除 " + targets.size() + " 部收藏";
            message = targets.size() == 1
                    ? "把「" + clean(targets.get(0).name) + "」从收藏里移除？"
                    : "选中的 " + targets.size() + " 部影片会从收藏里移除。";
            confirm = "移除";
        }
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton(confirm, (d, w) -> deleteItems(targets, after))
                .show();
    }

    private void confirmDeleteSelected() {
        if (selected.isEmpty()) return;
        List<Item> targets = new ArrayList<>();
        for (Item it : all) if (selected.contains(it.key)) targets.add(it);
        // 删后落相邻海报：取第一个被删条目在 visible 中的邻居
        Fid after = Fid.of(Fid.DOCK_ALL);
        for (int i = 0; i < visible.size(); i++) {
            if (!selected.contains(visible.get(i).key)) continue;
            for (int j = i + 1; j < visible.size(); j++)
                if (!selected.contains(visible.get(j).key)) {
                    after = Fid.key(Fid.POSTER, visible.get(j).key);
                    break;
                }
            if (after.kind == Fid.DOCK_ALL)
                for (int j = i - 1; j >= 0; j--)
                    if (!selected.contains(visible.get(j).key)) {
                        after = Fid.key(Fid.POSTER, visible.get(j).key);
                        break;
                    }
            break;
        }
        confirmDelete(targets, after);
    }

    private void deleteItems(List<Item> targets, Fid after) {
        new Thread(() -> {
            boolean ok = true;
            for (Item it : targets) {
                try {
                    if (historyMode) RoomDataManger.deleteVodRecord(it.sourceKey, it.info);
                    else AppDataManager.get().getVodCollectDao().delete(it.collectId);
                } catch (Throwable e) {
                    ok = false;
                }
            }
            final boolean done = ok;
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                Toast.makeText(this, done ? "已删除" : "删除失败",
                        Toast.LENGTH_SHORT).show();
                if (done) {
                    Set<String> gone = new HashSet<>();
                    for (Item it : targets) gone.add(it.key);
                    (historyMode ? cacheHistory : cacheCollect)
                            .removeIf(it -> gone.contains(it.key));
                }
                for (Item it : targets) selected.remove(it.key);
                lastOpenFid = null;
                loadPendingForce = true;
                loadData(after, false);
            });
        }, "library-delete").start();
    }

    private void confirmClearAll() {
        if (all.isEmpty()) return;
        String title = historyMode ? "清空播放历史" : "清空收藏";
        String message = historyMode
                ? "当前接口的 " + all.size() + " 条记录都会删除，续播位置也一起清掉。此操作不能撤销。"
                : "全部 " + all.size() + " 部收藏都会移除。此操作不能撤销。";
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setNegativeButton("取消", null)
                .setPositiveButton("全部清空", (d, w) -> clearAll())
                .show();
    }

    private void clearAll() {
        new Thread(() -> {
            boolean ok = true;
            try {
                if (historyMode) {
                    AppDataManager.get().getVodRecordDao()
                            .deleteAll(RoomDataManger.currentHistoryApi());
                } else {
                    AppDataManager.get().getVodCollectDao().deleteAll();
                }
            } catch (Throwable e) {
                ok = false;
            }
            final boolean done = ok;
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                Toast.makeText(this, done
                        ? (historyMode ? "历史已清空" : "收藏已清空") : "清空失败",
                        Toast.LENGTH_SHORT).show();
                if (done) {
                    if (historyMode) { cacheHistory.clear(); cacheHistoryApi = null; }
                    else { cacheCollect.clear(); cacheCollectApi = null; }
                }
                editing = false;
                selected.clear();
                lastOpenFid = null;
                lastPosterKey = null;
                loadPendingForce = true;
                loadData(Fid.of(Fid.BACK), false);
            });
        }, "library-clear").start();
    }

    // ------------------------------------------------------------ 轮播
    private boolean carouselEligible() {
        if (Ui.lite32() || !historyMode || !resumed || editing || searching()
                || pool.size() < 2 || !heroVisible()) return false;
        // 焦点在叠层/圆点/主视觉按钮时暂停：换片不把聚焦控件甩走
        if (currentFid != null && (currentFid.kind == Fid.STACK
                || currentFid.kind == Fid.DOT || currentFid.kind == Fid.HERO_PLAY
                || currentFid.kind == Fid.HERO_DEL)) return false;
        return true;
    }

    private void restartCarousel() {
        main.removeCallbacks(carouselTick);
        if (carouselEligible()) main.postDelayed(carouselTick, HERO_INTERVAL_MS);
    }

    private void selectHero(int index) {
        if (pool.isEmpty()) return;
        heroIndex = ((index % pool.size()) + pool.size()) % pool.size();
        int pos = rowPosOfType(ROW_HERO);
        if (pos >= 0) adapter.notifyItemChanged(pos);
        restartCarousel();
    }

    private Item heroItem() {
        if (historyMode) return pool.isEmpty() ? null : pool.get(heroIndex % pool.size());
        Item it = itemByKey(heroKey);
        return it != null ? it : (all.isEmpty() ? null : all.get(0));
    }

    // ------------------------------------------------------------ 焦点引擎
    private void onAnyFocus(Fid fid, boolean focused) {
        if (!focused) return;
        currentFid = fid;
        if (fid.kind == Fid.POSTER) {
            lastPosterKey = fid.key;
            if (!historyMode && !editing && heroVisible()
                    && fid.key != null && !fid.key.equals(heroKey)) {
                // 收藏大图跟随货架焦点瞬切（原版 D 版，无轮播）
                heroKey = fid.key;
                list.post(() -> {
                    int pos = rowPosOfType(ROW_HERO);
                    if (pos >= 0) adapter.notifyItemChanged(pos);
                });
            }
        } else if (fid.kind == Fid.SHELF) {
            lastShelfKey = fid.key;
        } else if (fid.kind == Fid.SOURCE) {
            lastSourceName = fid.key;
        }
        restartCarousel();
    }

    /** 焦点停靠列表本身：封死子孙焦点，刷新回收控件时系统没机会把焦点
     *  塞给顶栏按钮（旧版 parkFocusOnGrid 同理，真机确认不闪）。
     *  同一停靠期内重复停靠不刷新 parkedAt，超时保险照常生效。 */
    private void parkOnList() {
        if (!parked) parkedAt = System.currentTimeMillis();
        parked = true;
        list.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        list.setFocusable(true);
        list.setFocusableInTouchMode(false);
        list.requestFocus();
        if (!list.isFocused()) {
            // 停靠本身没落上（布局未就绪）：下一帧仍在停靠期再停一次，
            // 不让焦点留在将被回收的子控件上被系统乱塞。
            list.postDelayed(() -> {
                if (parked && getCurrentFocus() != list
                        && !isFinishing() && !isDestroyed()) {
                    list.setDescendantFocusability(
                            ViewGroup.FOCUS_BLOCK_DESCENDANTS);
                    list.requestFocus();
                }
            }, 50);
        }
    }

    private void unparkList() {
        parked = false;
        list.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
    }

    /** 验真落焦：requestFocus 后 isFocused() 为真才算成功。弱电视滚动后
     *  目标未挂载/未可见/被 descendant-block 挡住时 requestFocus 返回
     *  false，旧版不验就当成功，焦点停在 list 本身且 parked 已清，
     *  dispatchKeyEvent 跳过 handleDpad、方向键被原生滚动吞掉——
     *  真机「无可见焦点、上不去、货架选不到」即此。 */
    private boolean grabFocus(View v) {
        if (v == null) return false;
        if (v.isFocused()) return true;
        return v.requestFocus() && v.isFocused();
    }

    /** 无身份/身份失效时的默认落点：主视觉→货架→工具条→返回。 */
    private Fid defaultFid() {
        if (all.isEmpty()) return Fid.of(Fid.BACK);
        if (heroVisible()) return Fid.of(Fid.HERO_PLAY);
        if (shelfVisible() && !watching.isEmpty())
            return Fid.key(Fid.SHELF, watching.get(0).key);
        if (rowPosOfType(ROW_TOOLBAR) >= 0) return Fid.idx(Fid.CHIP, 0);
        return Fid.of(Fid.BACK);
    }

    /** 身份在当前数据里是否还存在（自救落焦前先核，失效走方向默认）。 */
    private boolean identityExists(Fid fid) {
        if (fid == null) return false;
        View direct = directView(fid);
        if (direct != null) return direct.isShown();
        switch (fid.kind) {
            case Fid.HERO_PLAY: case Fid.HERO_DEL:
                return heroVisible();
            case Fid.DOT:
                return heroVisible() && fid.idx >= 0 && fid.idx < pool.size();
            case Fid.STACK:
                return historyMode && heroVisible() && fid.idx >= 0
                        && fid.idx < Math.min(3, pool.size());
            case Fid.SHELF:
                if (!shelfVisible()) return false;
                for (Item it : watching) if (it.key.equals(fid.key)) return true;
                return false;
            case Fid.CHIP:
                return rowPosOfType(ROW_TOOLBAR) >= 0 && fid.idx >= 0
                        && fid.idx < (historyMode ? 3 : 2);
            case Fid.CLOSABLE:
                return !historyMode && sourceFilter != null
                        && rowPosOfType(ROW_TOOLBAR) >= 0;
            case Fid.POSTER:
                return visibleFlatOf(fid.key) >= 0;
            case Fid.SOURCE:
                return sourcesVisible() && ("全部收藏".equals(fid.key)
                        || sourceNames.contains(fid.key));
            default:
                return false;
        }
    }

    /**
     * 按身份落焦：目标行已挂载直接落（验真）；未挂载先停靠、滚到目标行
     * （海报行停在视口 30% 处、工具条/货架 22%，原版 focusAfterScroll
     * 口径），布局后落焦，落不上每 50ms 重试至多 20 次，绝不丢给系统
     * 乱找。身份不存在或重试到底，一律退到兜底身份/返回键并验真，
     * 不许停在 list 本身装死（fallback 参数保留调用口径，兜底恒生效）。
     */
    private void focusIdentity(Fid fid, boolean fallback) {
        int gen = ++focusGen;
        if (fid == null) fid = defaultFid();
        focusIdentityGen(fid, gen);
    }

    private void focusIdentityGen(Fid fid, int gen) {
        if (gen != focusGen) return;
        View direct = directView(fid);
        if (direct != null) {
            if (!direct.isShown()) { focusFallback(fid, gen); return; }
            unparkList();
            if (grabFocus(direct)) return;
            retryDirect(fid, gen, 0);
            return;
        }
        int rowPos = rowPosFor(fid);
        if (rowPos < 0) { focusFallback(fid, gen); return; }
        RecyclerView.ViewHolder vh = list.findViewHolderForAdapterPosition(rowPos);
        if (vh != null) {
            View target = viewInHolder(vh, fid, gen);
            // 目标行已挂载但在视口外（预取挂的）：直接 requestFocus
            // 焦点落上去了画面不跟滚，看着像没焦点/上不去。先滚到
            // 目标行再落，收藏海报上键回排序/大卡回不去即此类。
            boolean rowOnScreen = vh.itemView.getTop() >= -dp(8)
                    && vh.itemView.getBottom() <= list.getHeight() + dp(8);
            if (target != null && rowOnScreen) {
                unparkList();
                if (isInnerPending(target, fid)) {
                    // 内层卡片未挂载：focusInnerItem 已启动内层重试链，
                    // 由它验真落卡/兜底；这里先把焦点停到内层列表。
                    grabFocus(target);
                    return;
                }
                if (grabFocus(target)) return;
                // 已挂载但没落上（未可见/布局未就绪）：走停靠+滚动重试，
                // 不当成功返回。
            }
        }
        parkOnList();
        glm.scrollToPositionWithOffset(rowPos, scrollOffsetFor(fid));
        retryFocusInRow(fid, gen, 0);
    }

    private int scrollOffsetFor(Fid fid) {
        if (fid.kind == Fid.CHIP || fid.kind == Fid.CLOSABLE) return dp(72);
        float frac = fid.kind == Fid.POSTER ? 0.30f
                : fid.kind == Fid.HERO_PLAY || fid.kind == Fid.HERO_DEL
                || fid.kind == Fid.DOT || fid.kind == Fid.STACK ? 0f : 0.22f;
        return (int) (list.getHeight() * frac);
    }

    /** 兜底落焦：退到 fallbackFid（与原身份不同才试），再不行落返回键
     *  并验真；返回键也落不上就解除停靠，留给 dispatchKeyEvent 自救，
     *  绝不无限重试/停靠装死。fallbackFid 链必终止：其结果再失败时
     *  fallbackFid(结果) 与结果相同，直接落返回键。 */
    private void focusFallback(Fid fid, int gen) {
        if (gen != focusGen) return;
        Fid fb = fallbackFid(fid);
        if (fb != null && !fb.same(fid)) { focusIdentityGen(fb, gen); return; }
        unparkList();
        if (grabFocus(backBtn)) return;
        retryDirect(Fid.of(Fid.BACK), gen, 0);
    }

    /** 顶栏/坞直达控件落焦重试：控件在但一时落不上（布局未就绪）时
     *  每 50ms 重试至多 20 次，到底走兜底。 */
    private void retryDirect(Fid fid, int gen, int attempt) {
        list.postDelayed(() -> {
            if (isFinishing() || isDestroyed() || gen != focusGen) return;
            View direct = directView(fid);
            unparkList();
            if (direct != null && direct.isShown() && grabFocus(direct)) return;
            if (attempt < 20) { retryDirect(fid, gen, attempt + 1); return; }
            if (fid.kind == Fid.BACK) { unparkList(); return; }
            focusFallback(fid, gen);
        }, 50);
    }

    /** 落焦重试到底：每 50ms 重试至多 20 次（1 秒），期间停靠吃键防
     *  乱跑；每轮按身份重算行号（数据刷新后行号会变）；成功须验真，
     *  失败重新停靠（parked 不清），到底走兜底落焦。 */
    private void retryFocusInRow(Fid fid, int gen, int attempt) {
        list.postDelayed(() -> {
            if (isFinishing() || isDestroyed() || gen != focusGen) return;
            int rowPos = rowPosFor(fid);
            if (rowPos < 0) { focusFallback(fid, gen); return; }
            if (tryFocusInRow(rowPos, fid, gen)) return;
            if (attempt < 20) {
                // 目标行仍未挂载时补滚一次，防弱电视布局没跟上
                if (list.findViewHolderForAdapterPosition(rowPos) == null)
                    glm.scrollToPositionWithOffset(rowPos, scrollOffsetFor(fid));
                retryFocusInRow(fid, gen, attempt + 1);
                return;
            }
            focusFallback(fid, gen);
        }, attempt == 0 ? 0 : 50);
    }

    private boolean tryFocusInRow(int rowPos, Fid fid, int gen) {
        RecyclerView.ViewHolder vh = list.findViewHolderForAdapterPosition(rowPos);
        if (vh == null) { parkOnList(); return false; }
        View target = viewInHolder(vh, fid, gen);
        if (target == null) { parkOnList(); return false; }
        unparkList();
        if (isInnerPending(target, fid)) {
            grabFocus(target);
            return true; // 内层重试链负责验真落卡/兜底
        }
        if (grabFocus(target)) return true;
        parkOnList(); // 没落上：恢复停靠，焦点不许停在 list 本身裸奔
        return false;
    }

    /** 货架/站源内层卡片未挂载时 viewInHolder 返回内层列表本身，
     *  真正的落卡由 retryFocusInner 验真完成。 */
    private boolean isInnerPending(View target, Fid fid) {
        return target instanceof RecyclerView
                && (fid.kind == Fid.SHELF || fid.kind == Fid.SOURCE);
    }

    private View directView(Fid fid) {
        switch (fid.kind) {
            case Fid.BACK: return backBtn;
            case Fid.SEARCH: return searchOpen ? null : searchPill;
            case Fid.SEARCH_EDIT: return searchOpen ? searchEdit : null;
            case Fid.SEARCH_CLOSE: return searchOpen ? searchClose : null;
            case Fid.MANAGE: return editing ? null : manageBtn;
            case Fid.CLEAR_ALL: return editing ? clearAllBtn : null;
            case Fid.DONE: return editing ? doneBtn : null;
            case Fid.DOCK_ALL: return editing ? dockAllBtn : null;
            case Fid.DOCK_DEL: return editing ? dockDelBtn : null;
            default: return null;
        }
    }

    private int rowPosFor(Fid fid) {
        switch (fid.kind) {
            case Fid.HERO_PLAY: case Fid.HERO_DEL: case Fid.DOT: case Fid.STACK:
                return rowPosOfType(ROW_HERO);
            case Fid.SHELF: return rowPosOfType(ROW_SHELF);
            case Fid.CHIP: case Fid.CLOSABLE: return rowPosOfType(ROW_TOOLBAR);
            case Fid.SOURCE: return rowPosOfType(ROW_SOURCES);
            case Fid.POSTER: return posterRowPos(fid.key);
            default: return -1;
        }
    }

    private View viewInHolder(RecyclerView.ViewHolder vh, Fid fid, int gen) {
        if (vh instanceof HeroHolder) {
            HeroHolder h = (HeroHolder) vh;
            switch (fid.kind) {
                case Fid.HERO_PLAY: return h.playBtn;
                case Fid.HERO_DEL: return h.delBtn;
                case Fid.DOT:
                    return fid.idx >= 0 && fid.idx < h.dots.size()
                            && h.dots.get(fid.idx).getVisibility() == View.VISIBLE
                            ? h.dots.get(fid.idx) : null;
                case Fid.STACK:
                    return fid.idx >= 0 && fid.idx < h.stack.size()
                            && h.stack.get(fid.idx).getVisibility() == View.VISIBLE
                            ? h.stack.get(fid.idx) : null;
                default: return null;
            }
        }
        if (vh instanceof ShelfHolder && fid.kind == Fid.SHELF) {
            ShelfHolder h = (ShelfHolder) vh;
            int pos = h.adapter.posOfKey(fid.key);
            if (pos < 0) return null;
            RecyclerView.ViewHolder inner =
                    h.inner.findViewHolderForAdapterPosition(pos);
            if (inner != null) {
                // 上一轮内层停靠的 descendant-block 可能残留，先解除
                // 再落卡，否则 requestFocus 必失败（货架选不到即此）。
                h.inner.setDescendantFocusability(
                        ViewGroup.FOCUS_AFTER_DESCENDANTS);
                return inner.itemView;
            }
            // 内层未挂载：停靠内层列表滚动后落焦，不闪外层
            focusInnerItem(h.inner, pos, fid, gen);
            return h.inner;
        }
        if (vh instanceof SourcesHolder && fid.kind == Fid.SOURCE) {
            SourcesHolder h = (SourcesHolder) vh;
            int pos = h.adapter.posOfName(fid.key);
            if (pos < 0) return null;
            RecyclerView.ViewHolder inner =
                    h.inner.findViewHolderForAdapterPosition(pos);
            if (inner != null) {
                h.inner.setDescendantFocusability(
                        ViewGroup.FOCUS_AFTER_DESCENDANTS);
                return inner.itemView;
            }
            focusInnerItem(h.inner, pos, fid, gen);
            return h.inner;
        }
        if (vh instanceof ToolbarHolder) {
            ToolbarHolder h = (ToolbarHolder) vh;
            if (fid.kind == Fid.CLOSABLE)
                return h.closable.getVisibility() == View.VISIBLE ? h.closable : null;
            if (fid.kind == Fid.CHIP)
                return fid.idx >= 0 && fid.idx < h.chips.size()
                        ? h.chips.get(fid.idx) : null;
            return null;
        }
        if (vh instanceof PosterHolder && fid.kind == Fid.POSTER) return vh.itemView;
        return null;
    }

    private void focusInnerItem(RecyclerView inner, int pos, Fid fid, int gen) {
        // 先同步焦点身份：落焦期间按键按目标身份走，不按旧身份乱跳；
        // 内层未挂载重试到底并验真，失败走兜底，不停在内层列表装死。
        currentFid = fid;
        inner.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        inner.setFocusable(true);
        inner.setFocusableInTouchMode(false);
        inner.requestFocus();
        inner.scrollToPosition(pos);
        retryFocusInner(inner, fid, gen, 0);
    }

    /** 内层当前身份对应的位置（数据刷新后位置会变，每轮重算）。 */
    private int innerPosOf(RecyclerView inner, Fid fid) {
        RecyclerView.Adapter<?> a = inner.getAdapter();
        if (a instanceof ShelfAdapter) return ((ShelfAdapter) a).posOfKey(fid.key);
        if (a instanceof SourcesAdapter) return ((SourcesAdapter) a).posOfName(fid.key);
        return -1;
    }

    private void retryFocusInner(RecyclerView inner, Fid fid, int gen, int attempt) {
        inner.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            if (gen != focusGen) {
                // 已有更新的落焦意图：解除内层封锁，不残留挡后续落卡
                inner.setDescendantFocusability(
                        ViewGroup.FOCUS_AFTER_DESCENDANTS);
                return;
            }
            int pos = innerPosOf(inner, fid);
            if (pos < 0) {
                inner.setDescendantFocusability(
                        ViewGroup.FOCUS_AFTER_DESCENDANTS);
                focusFallback(fid, gen);
                return;
            }
            RecyclerView.ViewHolder v = inner.findViewHolderForAdapterPosition(pos);
            if (v != null) {
                inner.setDescendantFocusability(
                        ViewGroup.FOCUS_AFTER_DESCENDANTS);
                unparkList();
                if (grabFocus(v.itemView)) return;
                // 卡已挂载但没落上：重新封锁停靠内层，继续重试验真
                inner.setDescendantFocusability(
                        ViewGroup.FOCUS_BLOCK_DESCENDANTS);
                inner.requestFocus();
            } else {
                inner.scrollToPosition(pos);
            }
            if (attempt < 20) {
                retryFocusInner(inner, fid, gen, attempt + 1);
            } else {
                inner.setDescendantFocusability(
                        ViewGroup.FOCUS_AFTER_DESCENDANTS);
                focusFallback(fid, gen);
            }
        }, attempt == 0 ? 0 : 50);
    }

    private Fid fallbackFid(Fid fid) {
        if (all.isEmpty()) return Fid.of(Fid.BACK);
        if (fid.kind == Fid.POSTER && !visible.isEmpty())
            return Fid.key(Fid.POSTER, visible.get(0).key);
        if (fid.kind == Fid.SHELF && !watching.isEmpty())
            return Fid.key(Fid.SHELF, watching.get(0).key);
        if (heroVisible()) return Fid.of(Fid.HERO_PLAY);
        if (shelfVisible() && !watching.isEmpty())
            return Fid.key(Fid.SHELF, watching.get(0).key);
        return Fid.idx(Fid.CHIP, 0);
    }

    private void focusPosterFlat(int flat) {
        if (flat < 0 || flat >= visible.size()) return;
        focusIdentity(Fid.key(Fid.POSTER, visible.get(flat).key), false);
    }

    private void focusBelowHero() {
        if (historyMode) {
            if (shelfVisible() && !watching.isEmpty())
                focusIdentity(Fid.key(Fid.SHELF,
                        lastShelfKey != null && itemByKey(lastShelfKey) != null
                                && watching.contains(itemByKey(lastShelfKey))
                                ? lastShelfKey : watching.get(0).key), true);
            else focusIdentity(Fid.idx(Fid.CHIP, 0), true);
        } else {
            // 收藏大卡下来先到排序行，再下到海报，与上键链对称
            focusIdentity(Fid.idx(Fid.CHIP, 0), true);
        }
    }

    private void focusAboveToolbar() {
        if (shelfVisible() && !watching.isEmpty())
            focusIdentity(Fid.key(Fid.SHELF,
                    lastShelfKey != null && identityExists(
                            Fid.key(Fid.SHELF, lastShelfKey))
                            ? lastShelfKey : watching.get(0).key), true);
        else if (heroVisible()) focusIdentity(Fid.of(Fid.HERO_PLAY), true);
        else focusIdentity(Fid.of(Fid.BACK), false);
    }

    /** 海报上下：段内同列，跨段落相邻段末行/首行同列（原版 movePoster）。 */
    private boolean movePosterVertical(int flat, int delta) {
        if (flat < 0 || flat >= visible.size()) return true;
        if (!historyMode) {
            int row = flat / cols, col = flat % cols;
            int lastRow = (visible.size() - 1) / cols;
            int targetRow = row + delta;
            if (targetRow >= 0 && targetRow <= lastRow) {
                focusPosterFlat(Math.min(targetRow * cols + col, visible.size() - 1));
            } else if (targetRow < 0) {
                focusIdentity(Fid.idx(Fid.CHIP, 0), true);
            } else if (editing) {
                focusIdentity(Fid.of(Fid.DOCK_ALL), false);
            } else if (sourcesVisible()) {
                focusIdentity(Fid.key(Fid.SOURCE,
                        lastSourceName != null ? lastSourceName : "全部收藏"), true);
            }
            return true;
        }
        int sectionStart = 0;
        for (int s = 0; s < sections.size(); s++) {
            int size = sections.get(s).size();
            if (flat >= sectionStart && flat < sectionStart + size) {
                int local = flat - sectionStart;
                int rowIn = local / cols, col = local % cols;
                int rowsIn = (size + cols - 1) / cols;
                int targetRow = rowIn + delta;
                if (targetRow >= 0 && targetRow < rowsIn) {
                    focusPosterFlat(sectionStart
                            + Math.min(targetRow * cols + col, size - 1));
                } else if (targetRow < 0) {
                    if (s == 0) {
                        focusIdentity(Fid.idx(Fid.CHIP, 0), true);
                    } else {
                        int prevSize = sections.get(s - 1).size();
                        int prevStart = sectionStart - prevSize;
                        int prevLastRowStart = prevStart + ((prevSize - 1) / cols) * cols;
                        focusPosterFlat(Math.min(prevLastRowStart + col,
                                sectionStart - 1));
                    }
                } else {
                    if (s + 1 < sections.size()) {
                        int nextSize = sections.get(s + 1).size();
                        focusPosterFlat(Math.min(sectionStart + size + col,
                                sectionStart + size + nextSize - 1));
                    } else if (editing) {
                        focusIdentity(Fid.of(Fid.DOCK_ALL), false);
                    }
                    // 最底行非管理：停住，不逃到顶栏
                }
                return true;
            }
            sectionStart += size;
        }
        return true;
    }

    @Override
    public void onBackPressed() {
        if (editing) {
            boolean focusOnTools = currentFid != null
                    && (currentFid.kind == Fid.DONE
                    || currentFid.kind == Fid.CLEAR_ALL
                    || currentFid.kind == Fid.DOCK_ALL
                    || currentFid.kind == Fid.DOCK_DEL);
            setEditing(false, focusOnTools);
            return;
        }
        if (searching() || searchOpen) { closeSearch(true); return; }
        super.onBackPressed();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        noteUserKey(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            boolean dpad = code >= KeyEvent.KEYCODE_DPAD_UP
                    && code <= KeyEvent.KEYCODE_DPAD_RIGHT;
            if (dpad && parked) {
                // 停靠超时保险：落焦链被打断时不许无限吃键装死；
                // 超时解除停靠后走下面的丢焦自救，不放给原生滚动。
                if (System.currentTimeMillis() - parkedAt < 1500) return true;
                unparkList();
            }
            if (dpad) {
                View cur = getCurrentFocus();
                if (cur == null || cur == list) {
                    // 丢焦自救：焦点停在 list 本身/为 null 时旧版跳过
                    // handleDpad，方向键被 RecyclerView 原生滚动吞掉，
                    // 无可见焦点且上不去。现吃掉该键按身份重新落焦。
                    rescueFocus(code);
                    return true;
                }
                if (currentFid != null && handleDpad(code)) return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** 丢焦自救落点：身份还在就按身份落回原控件（下一键起方向链
     *  恢复正常）；身份失效/无身份时上键优先往上（主视觉→返回），
     *  下键往货架/工具条，左右落默认身份。原生焦点机制，不模拟框。 */
    private void rescueFocus(int code) {
        if (identityExists(currentFid)) {
            // 焦点丢了但身份还在：按这一键的方向从原身份继续走
            // （海报第一行上键就去排序行），旧版只落回原海报，
            // 这一键被自救吃掉，用户连按上也回不到最上边。
            if (handleDpad(code)) return;
            focusIdentity(currentFid, true);
            return;
        }
        if (code == KeyEvent.KEYCODE_DPAD_UP) {
            if (heroVisible() && !all.isEmpty())
                focusIdentity(Fid.of(Fid.HERO_PLAY), true);
            else focusIdentity(Fid.of(Fid.BACK), true);
        } else if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
            if (shelfVisible() && !watching.isEmpty())
                focusIdentity(Fid.key(Fid.SHELF,
                        lastShelfKey != null && identityExists(
                                Fid.key(Fid.SHELF, lastShelfKey))
                                ? lastShelfKey : watching.get(0).key), true);
            else if (!all.isEmpty() && rowPosOfType(ROW_TOOLBAR) >= 0)
                focusIdentity(Fid.idx(Fid.CHIP, 0), true);
            else focusIdentity(Fid.of(Fid.BACK), true);
        } else {
            focusIdentity(defaultFid(), true);
        }
    }

    private boolean handleDpad(int code) {
        Fid f = currentFid;
        boolean up = code == KeyEvent.KEYCODE_DPAD_UP;
        boolean down = code == KeyEvent.KEYCODE_DPAD_DOWN;
        boolean left = code == KeyEvent.KEYCODE_DPAD_LEFT;
        boolean right = code == KeyEvent.KEYCODE_DPAD_RIGHT;
        switch (f.kind) {
            case Fid.BACK: case Fid.SEARCH: case Fid.SEARCH_CLOSE:
            case Fid.MANAGE: case Fid.CLEAR_ALL: case Fid.DONE: {
                if (up) return true;
                if (down) {
                    // 从海报墙深处上到顶栏后，下键回原来那张海报（原版）
                    int first = glm.findFirstVisibleItemPosition();
                    int toolbarPos = rowPosOfType(ROW_TOOLBAR);
                    int flat = lastPosterKey == null ? -1
                            : visibleFlatOf(lastPosterKey);
                    if (flat >= 0 && toolbarPos >= 0 && first > toolbarPos)
                        focusPosterFlat(flat);
                    else if (all.isEmpty()) return true;
                    else if (heroVisible())
                        focusIdentity(Fid.of(Fid.HERO_PLAY), true);
                    else if (shelfVisible() && !watching.isEmpty())
                        focusIdentity(Fid.key(Fid.SHELF, watching.get(0).key), true);
                    else focusIdentity(Fid.idx(Fid.CHIP, 0), true);
                    return true;
                }
                // 顶栏横向链：返回 → 搜索(展开时关闭钮) → 管理/清空+完成
                List<Fid> chain = new ArrayList<>();
                chain.add(Fid.of(Fid.BACK));
                if (!all.isEmpty() && !editing)
                    chain.add(Fid.of(searchOpen ? Fid.SEARCH_CLOSE : Fid.SEARCH));
                if (!all.isEmpty()) {
                    if (editing) {
                        chain.add(Fid.of(Fid.CLEAR_ALL));
                        chain.add(Fid.of(Fid.DONE));
                    } else chain.add(Fid.of(Fid.MANAGE));
                }
                int idx = -1;
                for (int i = 0; i < chain.size(); i++)
                    if (chain.get(i).kind == f.kind) idx = i;
                if (idx < 0) { focusIdentity(Fid.of(Fid.BACK), false); return true; }
                int next = idx + (right ? 1 : -1);
                if (next >= 0 && next < chain.size())
                    focusIdentity(chain.get(next), false);
                return true;
            }
            case Fid.SEARCH_EDIT: {
                if (up) return true;
                if (down) {
                    if (!visible.isEmpty()) focusPosterFlat(0);
                    else focusIdentity(Fid.idx(Fid.CHIP, 0), true);
                    return true;
                }
                return false; // 左右留给输入框光标
            }
            case Fid.HERO_PLAY: case Fid.HERO_DEL: {
                if (up) { focusIdentity(Fid.of(Fid.BACK), false); return true; }
                if (down) { focusBelowHero(); return true; }
                if (left && f.kind == Fid.HERO_DEL)
                    focusIdentity(Fid.of(Fid.HERO_PLAY), false);
                else if (right && f.kind == Fid.HERO_PLAY)
                    focusIdentity(Fid.of(Fid.HERO_DEL), false);
                else if (right && f.kind == Fid.HERO_DEL && historyMode) {
                    if (pool.size() > 1) focusIdentity(Fid.idx(Fid.DOT, 0), false);
                    else focusIdentity(Fid.idx(Fid.STACK, 0), false);
                }
                return true;
            }
            case Fid.DOT: {
                if (up) { focusIdentity(Fid.of(Fid.HERO_PLAY), false); return true; }
                if (down) { focusBelowHero(); return true; }
                if (f.idx < 0 || f.idx >= pool.size()) {
                    focusIdentity(Fid.of(Fid.HERO_PLAY), true);
                    return true;
                }
                if (left) {
                    if (f.idx > 0) focusIdentity(Fid.idx(Fid.DOT, f.idx - 1), false);
                    else focusIdentity(Fid.of(Fid.HERO_DEL), false);
                } else if (right) {
                    if (f.idx + 1 < pool.size())
                        focusIdentity(Fid.idx(Fid.DOT, f.idx + 1), false);
                    else focusIdentity(Fid.idx(Fid.STACK, 0), false);
                }
                return true;
            }
            case Fid.STACK: {
                if (up) { focusIdentity(Fid.of(Fid.HERO_PLAY), false); return true; }
                if (down) { focusBelowHero(); return true; }
                int slots = Math.min(3, pool.size());
                if (f.idx < 0 || f.idx >= slots) {
                    focusIdentity(Fid.of(Fid.HERO_PLAY), true);
                    return true;
                }
                if (left) {
                    if (f.idx > 0) focusIdentity(Fid.idx(Fid.STACK, f.idx - 1), false);
                    else if (pool.size() > 1)
                        focusIdentity(Fid.idx(Fid.DOT, pool.size() - 1), false);
                    else focusIdentity(Fid.of(Fid.HERO_DEL), false);
                } else if (right && f.idx + 1 < slots) {
                    focusIdentity(Fid.idx(Fid.STACK, f.idx + 1), false);
                }
                return true;
            }
            case Fid.SHELF: {
                if (up) {
                    if (heroVisible()) focusIdentity(Fid.of(Fid.HERO_PLAY), true);
                    else focusIdentity(Fid.of(Fid.BACK), false);
                    return true;
                }
                if (down) { focusIdentity(Fid.idx(Fid.CHIP, 0), true); return true; }
                int pos = -1;
                for (int i = 0; i < watching.size(); i++)
                    if (watching.get(i).key.equals(f.key)) pos = i;
                int next = pos + (right ? 1 : -1);
                if (pos < 0) {
                    // 身份已不在货架（刷新重绑）：落回首卡不装死
                    if (!watching.isEmpty())
                        focusIdentity(Fid.key(Fid.SHELF, watching.get(0).key), true);
                    else focusIdentity(Fid.idx(Fid.CHIP, 0), true);
                } else if (next >= 0 && next < watching.size())
                    focusIdentity(Fid.key(Fid.SHELF, watching.get(next).key), false);
                return true;
            }
            case Fid.CHIP: case Fid.CLOSABLE: {
                if (up) { focusAboveToolbar(); return true; }
                if (down) {
                    if (!visible.isEmpty()) {
                        // 下来落回原海报列（从哪列上去回哪列）
                        int last = lastPosterKey == null ? -1
                                : visibleFlatOf(lastPosterKey);
                        int col = last >= 0 ? last % cols : 0;
                        focusPosterFlat(Math.min(col, visible.size() - 1));
                    }
                    else if (editing) focusIdentity(Fid.of(Fid.DOCK_ALL), false);
                    else if (sourcesVisible())
                        focusIdentity(Fid.key(Fid.SOURCE, "全部收藏"), true);
                    return true;
                }
                int chipCount = historyMode ? 3 : 2;
                if (f.kind == Fid.CHIP && (f.idx < 0 || f.idx >= chipCount)) {
                    focusIdentity(Fid.idx(Fid.CHIP, 0), true);
                    return true;
                }
                boolean hasClosable = !historyMode && sourceFilter != null;
                if (f.kind == Fid.CLOSABLE) {
                    if (right) focusIdentity(Fid.idx(Fid.CHIP, 0), false);
                } else if (left) {
                    if (f.idx > 0) focusIdentity(Fid.idx(Fid.CHIP, f.idx - 1), false);
                    else if (hasClosable) focusIdentity(Fid.of(Fid.CLOSABLE), false);
                } else if (right && f.idx + 1 < chipCount) {
                    focusIdentity(Fid.idx(Fid.CHIP, f.idx + 1), false);
                }
                return true;
            }
            case Fid.POSTER: {
                int flat = visibleFlatOf(f.key);
                if (flat < 0) {
                    // 身份已不在可见列表（刷新重绑/筛选变化）：按方向回链
                    if (up) focusIdentity(Fid.idx(Fid.CHIP, 0), true);
                    else if (!visible.isEmpty()) focusPosterFlat(0);
                    else focusIdentity(Fid.idx(Fid.CHIP, 0), true);
                    return true;
                }
                if (up) return movePosterVertical(flat, -1);
                if (down) return movePosterVertical(flat, 1);
                int next = flat + (right ? 1 : -1);
                if (flat >= 0 && next >= 0 && next < visible.size())
                    focusPosterFlat(next);
                return true;
            }
            case Fid.SOURCE: {
                if (up) {
                    int flat = lastPosterKey == null ? -1
                            : visibleFlatOf(lastPosterKey);
                    if (flat >= 0) focusPosterFlat(flat);
                    else if (!visible.isEmpty()) focusPosterFlat(visible.size() - 1);
                    else if (heroVisible()) focusIdentity(Fid.of(Fid.HERO_PLAY), true);
                    else focusIdentity(Fid.idx(Fid.CHIP, 0), true);
                    return true;
                }
                if (down) {
                    if (editing) focusIdentity(Fid.of(Fid.DOCK_ALL), false);
                    return true;
                }
                List<String> cards = new ArrayList<>();
                cards.add("全部收藏");
                cards.addAll(sourceNames);
                int pos = cards.indexOf(f.key);
                int next = pos + (right ? 1 : -1);
                if (pos < 0)
                    focusIdentity(Fid.key(Fid.SOURCE, "全部收藏"), true);
                else if (next >= 0 && next < cards.size())
                    focusIdentity(Fid.key(Fid.SOURCE, cards.get(next)), false);
                return true;
            }
            case Fid.DOCK_ALL: case Fid.DOCK_DEL: {
                if (up) {
                    int flat = lastPosterKey == null ? -1
                            : visibleFlatOf(lastPosterKey);
                    if (flat >= 0) focusPosterFlat(flat);
                    else if (sourcesVisible())
                        focusIdentity(Fid.key(Fid.SOURCE,
                                lastSourceName != null ? lastSourceName : "全部收藏"), true);
                    else if (!visible.isEmpty()) focusPosterFlat(visible.size() - 1);
                    else focusIdentity(Fid.idx(Fid.CHIP, 0), true);
                    return true;
                }
                if (down) return true;
                if (right && f.kind == Fid.DOCK_ALL) focusIdentity(Fid.of(Fid.DOCK_DEL), false);
                else if (left && f.kind == Fid.DOCK_DEL) focusIdentity(Fid.of(Fid.DOCK_ALL), false);
                return true;
            }
            default:
                return false;
        }
    }

    // ------------------------------------------------------------ 行适配器
    private class RowAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        @Override public int getItemViewType(int pos) { return rows.get(pos).type; }
        @Override public int getItemCount() { return rows.size(); }

        @NonNull @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            switch (vt) {
                case ROW_HERO: return buildHeroHolder();
                case ROW_SHELF: return buildShelfHolder();
                case ROW_TOOLBAR: return buildToolbarHolder();
                case ROW_HEADER: return buildHeaderHolder();
                case ROW_SOURCES: return buildSourcesHolder();
                case ROW_EMPTY: return buildEmptyHolder();
                case ROW_NORESULT: return buildNoResultHolder();
                default: return buildPosterHolder();
            }
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder h, int pos) {
            Row row = rows.get(pos);
            if (h instanceof HeroHolder) bindHero((HeroHolder) h);
            else if (h instanceof ShelfHolder) bindShelf((ShelfHolder) h);
            else if (h instanceof ToolbarHolder) bindToolbar((ToolbarHolder) h);
            else if (h instanceof HeaderHolder) {
                HeaderHolder hh = (HeaderHolder) h;
                hh.title.setText(row.label);
                hh.hint.setText(row.hint);
                hh.trailing.setText(row.trailing);
            } else if (h instanceof PosterHolder) bindPoster((PosterHolder) h, row);
            else if (h instanceof SourcesHolder) bindSources((SourcesHolder) h);
            else if (h instanceof EmptyHolder) bindEmpty((EmptyHolder) h);
            else if (h instanceof NoResultHolder)
                ((NoResultHolder) h).text.setText(row.label);
        }
    }

    private RecyclerView.LayoutParams fullRowLp(int heightDp) {
        return new RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                heightDp < 0 ? ViewGroup.LayoutParams.WRAP_CONTENT : dp(heightDp));
    }

    // ------------------------------------------------------------ 主视觉
    private class HeroHolder extends RecyclerView.ViewHolder {
        TextView eyebrow, eyebrowTrail, title, watched, pct, duration;
        View eyebrowDot, progressRow, durationRow, chipRow;
        ImageView bgImg;
        ProgressView progress;
        View playBtn, delBtn;
        TextView playText;
        IconView playIcon, delIcon;
        final List<View> dots = new ArrayList<>();
        final List<View> dotBars = new ArrayList<>();
        final List<View> stack = new ArrayList<>();
        final List<ImageView> stackImgs = new ArrayList<>();
        final List<View> stackDims = new ArrayList<>();
        final List<TextView> metaChips = new ArrayList<>();
        HeroHolder(View root) { super(root); }
    }

    private HeroHolder buildHeroHolder() {
        FrameLayout root = new FrameLayout(this);
        root.setLayoutParams(fullRowLp((int) (64 + heroH)));
        root.setClipChildren(false);
        // 列表已有 40 边距，主视觉内容再往外扩回屏边后自带 40（原版 bleed）
        root.setPadding(-dp(40), 0, -dp(40), 0);

        ImageView bgImg = null;
        if (historyMode) {
            // 历史主视觉背景：刮削横图整幅铺底（只用横图，不拿
            // 竖海报硬裁，免得图到了再突变）。没刮到时透明，
            // 露出页底色；刮到后 scrapeRefresh 重绑主视觉即出图。
            bgImg = new ImageView(this);
            bgImg.setScaleType(ImageView.ScaleType.CENTER_CROP);
            bgImg.setAlpha(0.92f);
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            blp.setMargins(-dp(40), 0, -dp(40), 0);
            root.addView(bgImg, blp);
            // 左压暗保文字、上下渐变融进页底（顶栏下也读得清）
            View shade = new View(this);
            shade.setBackground(new LayerDrawable(new Drawable[]{
                    new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                            new int[]{argbBg(224), argbBg(150), argbBg(28)}),
                    new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                            new int[]{argbBg(170), Color.TRANSPARENT,
                                    Color.TRANSPARENT, Ui.BG}),
            }));
            FrameLayout.LayoutParams shlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
            shlp.setMargins(-dp(40), 0, -dp(40), 0);
            root.addView(shade, shlp);
        }
        FrameLayout panel = new FrameLayout(this);
        if (!historyMode) {
            // 收藏 D 版：实色面板+细边、方角
            panel.setBackground(roundBg(Ui.PANEL,
                    Color.argb(115, 255, 255, 255), 1, 0));
            FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            plp.setMargins(dp(40), dp(72), dp(40), dp(4));
            root.addView(panel, plp);
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.BOTTOM);
        row.setClipChildren(false);
        if (historyMode) {
            row.setPadding(dp(40), dp(72), dp(40), dp(compact ? 6 : 14));
            root.addView(row, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(compact ? 24 : 36), dp(compact ? 18 : 24),
                    dp(compact ? 24 : 36), dp(compact ? 18 : 24));
            panel.addView(row, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        }

        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setClipChildren(false);
        float reflection = heroPosterH * (compact ? 0.12f : 0.20f);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ilp.rightMargin = dp(compact ? 20 : 48);
        if (historyMode) ilp.bottomMargin = dp(reflection + 8);
        row.addView(info, ilp);

        // 眉题：粉点 + 继续观看 · 刚刚
        LinearLayout eyebrowRow = new LinearLayout(this);
        eyebrowRow.setOrientation(LinearLayout.HORIZONTAL);
        eyebrowRow.setGravity(Gravity.CENTER_VERTICAL);
        View dot = new View(this);
        dot.setBackground(roundBg(Ui.PINK, Color.TRANSPARENT, 0, 999));
        eyebrowRow.addView(dot, new LinearLayout.LayoutParams(dp(8), dp(8)));
        TextView eyebrow = boldText("", historyMode ? Ui.SP_BODY_S : Ui.SP_BODY, Ui.PINK);
        eyebrow.setLetterSpacing(0.12f);
        eyebrow.setSingleLine(true);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.leftMargin = dp(9);
        eyebrowRow.addView(eyebrow, elp);
        TextView eyebrowTrail = Ui.text(this, "", Ui.SP_BODY_S,
                Ui.secondaryColor());
        eyebrowTrail.setSingleLine(true);
        eyebrowRow.addView(eyebrowTrail);
        info.addView(eyebrowRow);

        // 标题口径统一（历史/收藏同）：最多 2 行、恒占 2 行高，
        // 1 行/2 行标题之间切换时下方按钮行不逐部跳位。
        TextView title = boldText("", historyMode
                ? (compact ? Ui.SP_HERO_COMPACT : Ui.SP_HERO)
                : (compact ? 34 : 46), Ui.TEXT);
        title.setSingleLine(false);
        title.setMaxLines(2);
        title.setMinLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(compact ? 8 : 10);
        info.addView(title, tlp);

        TextView watched = Ui.text(this, "", compact ? Ui.SP_BODY_L : 18,
                Ui.secondaryStrongColor());
        watched.setTypeface(Typeface.DEFAULT_BOLD);
        watched.setSingleLine(true);
        watched.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wlp.topMargin = dp(compact ? 4 : 8);
        info.addView(watched, wlp);

        // 收藏 meta 胶囊（站源/收藏于/相对时间，只放真实字段）
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setMinimumHeight(dp(28));
        LinearLayout.LayoutParams crlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        crlp.topMargin = dp(compact ? 10 : 14);
        info.addView(chipRow, crlp);

        // 进度：300×6 条 + 百分比，下行时长/剩余
        LinearLayout progressRow = new LinearLayout(this);
        progressRow.setOrientation(LinearLayout.HORIZONTAL);
        progressRow.setGravity(Gravity.CENTER_VERTICAL);
        ProgressView progress = new ProgressView(this);
        progressRow.addView(progress, new LinearLayout.LayoutParams(
                dp(compact ? 200 : 300), dp(compact ? 4 : 6)));
        TextView pct = boldText("", 13, Ui.TEXT);
        LinearLayout.LayoutParams pclp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pclp.leftMargin = dp(12);
        progressRow.addView(pct, pclp);
        LinearLayout.LayoutParams prlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prlp.topMargin = dp(compact ? 10 : 14);
        info.addView(progressRow, prlp);
        TextView duration = Ui.text(this, "", Ui.SP_SMALL, Ui.secondaryColor());
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = dp(8);
        info.addView(duration, dlp);

        // 按钮行：继续播放白胶囊 54 + 删除圆钮 + 轮播圆点（同行右端）
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);
        btnRow.setClipChildren(false);
        LinearLayout.LayoutParams brlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(compact ? 44 : 54));
        brlp.topMargin = dp(historyMode ? (compact ? 12 : 16) : (compact ? 14 : 20));
        info.addView(btnRow, brlp);

        LinearLayout playBtn = new LinearLayout(this);
        playBtn.setOrientation(LinearLayout.HORIZONTAL);
        playBtn.setGravity(Gravity.CENTER);
        playBtn.setPadding(dp(compact ? 18 : 24), 0, dp(compact ? 22 : 30), 0);
        StateListDrawable playBg = new StateListDrawable();
        playBg.addState(new int[]{android.R.attr.state_focused},
                roundBg(Ui.focusColor(), Color.BLACK, 2, 999));
        // 历史页底色改深色：白底时白焦点框看不见（Koh 真机）；聚焦变白底深字
        playBg.addState(new int[]{}, roundBg(
                historyMode ? Color.parseColor("#2A3444") : Color.argb(51, 255, 255, 255),
                Color.TRANSPARENT, 0, 999));
        playBtn.setBackground(playBg);
        IconView playIcon = new IconView(this, IconView.PLAY, Ui.TEXT);
        float iconSize = compact ? 22 : 27;
        playBtn.addView(playIcon, new LinearLayout.LayoutParams(
                dp(iconSize), dp(iconSize)));
        TextView playText = boldText("", compact ? 15 : 17, Ui.TEXT);
        LinearLayout.LayoutParams ptlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ptlp.leftMargin = dp(8);
        playBtn.addView(playText, ptlp);
        // 白焦点框 overlay 挂按钮外层
        FrameLayout playWrap = new FrameLayout(this);
        // 焦点在 playWrap 本身：绝不能开 duplicateParentState，那会用父级
        // 状态覆盖自身，state_focused 永远到不了 foreground 白框
        // （真机历史页看不见焦点即此）。内层按钮复制父级状态显聚焦底。
        playBtn.setDuplicateParentStateEnabled(true);
        // 内层 WRAP + 白框走 foreground：MATCH_PARENT 子控件会把
        // WRAP 胶囊撑满整行（真机「继续播放」胶囊过长即此）
        playWrap.addView(playBtn, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        playWrap.setForeground(ringBg(999));
        makeFocusable(playWrap, Fid.of(Fid.HERO_PLAY), v -> {
            Item it = heroItem();
            if (it == null) return;
            if (editing && !historyMode) return;
            openItem(it, Fid.of(Fid.HERO_PLAY), true);
        }, null);
        {
            playWrap.setOnFocusChangeListener((v, f) -> {
                onAnyFocus(Fid.of(Fid.HERO_PLAY), f);
                int c = f ? Color.parseColor("#10141A") : Ui.TEXT;
                playText.setTextColor(c);
                playIcon.setColor(c);
            });
        }
        btnRow.addView(playWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(compact ? 44 : 54)));

        float delSize = compact ? 44 : 54;
        FrameLayout delBtn = new FrameLayout(this);
        delBtn.setBackground(glassBg(999));
        IconView delIcon = new IconView(this,
                historyMode ? IconView.TRASH : IconView.HEART,
                historyMode ? Ui.TEXT : Color.parseColor("#FF4D6D"));
        delBtn.addView(delIcon, new FrameLayout.LayoutParams(
                dp(delSize * 0.46f), dp(delSize * 0.46f), Gravity.CENTER));
        makeFocusable(delBtn, Fid.of(Fid.HERO_DEL), v -> {
            Item it = heroItem();
            if (it == null) return;
            // 删后落相邻：主视觉下一部优先，否则海报墙邻居/返回
            Fid after = Fid.of(Fid.BACK);
            if (historyMode && pool.size() > 1)
                after = Fid.of(Fid.HERO_PLAY);
            else if (!visible.isEmpty()) {
                int flat = visibleFlatOf(it.key);
                if (flat >= 0 && visible.size() > 1)
                    after = Fid.key(Fid.POSTER,
                            visible.get(flat + 1 < visible.size()
                                    ? flat + 1 : flat - 1).key);
            }
            confirmDelete(Collections.singletonList(it), after);
        }, null);
        LinearLayout.LayoutParams dellp = new LinearLayout.LayoutParams(
                dp(delSize), dp(delSize));
        dellp.leftMargin = dp(12);
        btnRow.addView(delBtn, dellp);

        View spacer = new View(this);
        btnRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        // 轮播圆点（历史）：当前拉长 30，其余 7。圆点条存平行列表，
        // 不借 dotWrap 的 tag：makeFocusable 会把 tag 写成焦点身份 Fid，
        // 借 tag 存 bar 再强转 View 必 ClassCastException（历史页进页闪退）。
        List<View> dots = new ArrayList<>();
        List<View> dotBars = new ArrayList<>();
        if (historyMode) {
            LinearLayout dotRow = new LinearLayout(this);
            dotRow.setOrientation(LinearLayout.HORIZONTAL);
            dotRow.setGravity(Gravity.CENTER_VERTICAL);
            for (int i = 0; i < HERO_MAX; i++) {
                final int idx = i;
                FrameLayout dotWrap = new FrameLayout(this);
                dotWrap.setPadding(dp(3), dp(10), dp(3), dp(10));
                View bar = new View(this);
                bar.setBackground(roundBg(Color.argb(217, 255, 255, 255),
                        Color.TRANSPARENT, 0, 999));
                dotWrap.addView(bar, new FrameLayout.LayoutParams(dp(7), dp(7),
                        Gravity.CENTER));
                dotWrap.setForeground(ringBg(999));
                makeFocusable(dotWrap, Fid.idx(Fid.DOT, idx),
                        v -> selectHero(idx), null);
                dotRow.addView(dotWrap);
                dots.add(dotWrap);
                dotBars.add(bar);
            }
            btnRow.addView(dotRow);
        }

        // 海报叠层：前排 183×274，后排 0.84/0.70 缩放压暗错开（原版 Stack 表）
        FrameLayout stackBox = new FrameLayout(this);
        stackBox.setClipChildren(false);
        float stackH = historyMode ? heroPosterH + 8 + reflection
                : heroH - (compact ? 52 : 64);
        float favPosterH = stackH;
        float favPosterW = favPosterH * 2f / 3f;
        float stackW = historyMode ? heroPosterW * 1.74f : favPosterW + 68;
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                dp(stackW), dp(stackH));
        if (historyMode) {
            slp.bottomMargin = 0;
            // 叠层顶对齐（内容区已避开 64 顶栏）：旧版随行底对齐，
            // 屏矮/字大时海报顶冲进顶栏盖住搜索和管理钮。
            slp.gravity = Gravity.TOP;
        }
        row.addView(stackBox, slp);
        List<View> stack = new ArrayList<>();
        List<ImageView> stackImgs = new ArrayList<>();
        List<View> stackDims = new ArrayList<>();
        float[] stackX = {0f, 0.46f, 0.80f};
        float[] stackScale = {1f, 0.84f, 0.70f};
        float[] stackAlpha = {1f, 0.92f, 0.62f};
        for (int slot = 2; slot >= 0; slot--) {
            final int s = slot;
            FrameLayout card = new FrameLayout(this);
            float pw = historyMode ? heroPosterW : favPosterW;
            float ph = historyMode ? heroPosterH : favPosterH;
            ImageView img = new ImageView(this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackgroundColor(Ui.BG);
            if (historyMode) clipRound(img, 16);
            card.addView(img, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            View dim = new View(this);
            dim.setBackgroundColor(Color.BLACK);
            card.addView(dim, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            if (historyMode) {
                View ring = ringOverlay(16);
                card.addView(ring, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
            } else if (slot == 0) {
                View border = new View(this);
                border.setBackground(roundBg(Color.TRANSPARENT, Color.WHITE, 3, 0));
                card.addView(border, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
            }
            FrameLayout.LayoutParams clp;
            if (historyMode) {
                clp = new FrameLayout.LayoutParams(dp(pw), dp(ph));
                clp.leftMargin = dp(stackX[slot] * pw);
                card.setPivotX(dp(pw) / 2f);
                card.setPivotY(dp(ph) / 2f);
                card.setScaleX(stackScale[slot]);
                card.setScaleY(stackScale[slot]);
                card.setAlpha(stackAlpha[slot]);
                dim.setAlpha(slot == 0 ? 0f : slot == 1 ? 0.30f : 0.50f);
                makeFocusable(card, Fid.idx(Fid.STACK, slot), v -> {
                    if (editing) return;
                    if (s == 0) {
                        Item it = heroItem();
                        if (it != null) openItem(it, Fid.idx(Fid.STACK, 0));
                    } else {
                        selectHero(heroIndex + s);
                    }
                }, null);
            } else {
                float h = ph * (1f - 0.05f * slot);
                clp = new FrameLayout.LayoutParams(dp(pw), dp(h), Gravity.CENTER_VERTICAL);
                clp.leftMargin = dp(68 - 34 * slot);
                dim.setAlpha(slot == 0 ? 0f : 0.22f * slot + 0.14f);
            }
            stackBox.addView(card, clp);
            stack.add(0, card);
            stackImgs.add(0, img);
            stackDims.add(0, dim);
        }

        HeroHolder holder = new HeroHolder(root);
        holder.bgImg = bgImg;
        holder.eyebrow = eyebrow;
        holder.eyebrowTrail = eyebrowTrail;
        holder.eyebrowDot = dot;
        holder.title = title;
        holder.watched = watched;
        holder.chipRow = chipRow;
        holder.progressRow = progressRow;
        holder.progress = progress;
        holder.pct = pct;
        holder.duration = duration;
        holder.durationRow = duration;
        holder.playBtn = playWrap;
        holder.playText = playText;
        holder.playIcon = playIcon;
        holder.delBtn = delBtn;
        holder.delIcon = delIcon;
        holder.dots.addAll(dots);
        holder.dotBars.addAll(dotBars);
        holder.stack.addAll(stack);
        holder.stackImgs.addAll(stackImgs);
        holder.stackDims.addAll(stackDims);
        for (int i = 0; i < 4; i++) {
            TextView chip = Ui.text(this, "", Ui.SP_SMALL,
                    Ui.secondaryStrongColor());
            chip.setSingleLine(true);
            chip.setEllipsize(TextUtils.TruncateAt.END);
            chip.setMaxWidth(dp(180));
            chip.setBackground(roundBg(Color.argb(20, 255, 255, 255),
                    Color.argb(26, 255, 255, 255), 1, 999));
            chip.setPadding(dp(12), dp(5), dp(12), dp(5));
            LinearLayout.LayoutParams chlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) chlp.leftMargin = dp(8);
            chipRow.addView(chip, chlp);
            holder.metaChips.add(chip);
        }
        return holder;
    }

    private void clipRound(View v, float radiusDp) {
        v.setClipToOutline(true);
        v.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                        dp(Ui.cornerDp(radiusDp)));
            }
        });
    }

    /** 页底色带透明度（背景渐变用，跟主题走）。 */
    private static int argbBg(int alpha) {
        return Color.argb(alpha, Color.red(Ui.BG), Color.green(Ui.BG),
                Color.blue(Ui.BG));
    }

    /** 历史主视觉背景只接刮削横图：没刮到/刮不到就清掉露页底，
     *  不拿竖海报垫（垫了横图到时突变，右小卡同教训）；
     *  换条目先清旧图，不挂上一部的背景。 */
    private void bindHeroBackdrop(HeroHolder h, Item it) {
        if (h.bgImg == null) return;
        HeroArt art = HeroArt.cachedByKey(this, it.sourceKey, it.vodId);
        String backdrop = art != null && art.backdrop != null
                ? art.backdrop : "";
        Object tag = h.bgImg.getTag();
        boolean same = !backdrop.isEmpty() && tag instanceof String
                && ((String) tag).startsWith(backdrop + "|");
        if (!same) {
            com.bumptech.glide.Glide.with(this).clear(h.bgImg);
            h.bgImg.setTag(null);
            h.bgImg.setImageDrawable(null);
        }
        if (backdrop.isEmpty()) return;
        // 解码尺寸封顶 1280 宽（32 位再经 imgDim 降档），
        // 背景有渐变压暗，不必按物理屏全尺寸解码占内存。
        int w = Math.min(dp(1280), dp(screenDpW));
        int hh = dp(64 + heroH);
        Ui.loadPoster(this, h.bgImg, backdrop, w, hh, 0);
    }

    private void bindHero(HeroHolder h) {
        Item it = heroItem();
        if (it == null) return;
        if (historyMode) {
            bindHeroBackdrop(h, it);
            h.eyebrow.setText(it.inProgress ? "继续观看" : "最近看过");
            h.eyebrowTrail.setText("  ·  " + relativeTime(it.updateTime));
            h.eyebrowDot.setVisibility(View.VISIBLE);
            h.title.setText(clean(it.name));
            h.watched.setText(it.watchedText == null ? "" : it.watchedText);
            // 无 watched/进度/时长时 INVISIBLE 占位恒高，按钮不逐部跳
            h.watched.setVisibility(it.watchedText == null
                    || it.watchedText.isEmpty()
                    ? View.INVISIBLE : View.VISIBLE);
            for (TextView chip : h.metaChips) chip.setVisibility(View.GONE);
            h.chipRow.setVisibility(View.GONE);
            h.progressRow.setVisibility(it.hasProgress
                    ? View.VISIBLE : View.INVISIBLE);
            h.durationRow.setVisibility(compact ? View.GONE
                    : it.hasProgress ? View.VISIBLE : View.INVISIBLE);
            if (it.hasProgress) {
                h.progress.set(it.progressRatio, Ui.PINK);
                h.pct.setText(it.progressRatio < 0.01f ? "刚开始"
                        : (int) (it.progressRatio * 100) + "%");
                h.duration.setText(fmtDuration(it.info.playPosition / 1000)
                        + " / " + fmtDuration(it.info.totalDuration / 1000)
                        + "  ·  " + remainText(it));
            }
            h.playText.setText(it.inProgress ? "继续播放" : "再看一遍");
            for (int i = 0; i < h.dots.size(); i++) {
                View dotWrap = h.dots.get(i);
                dotWrap.setVisibility(pool.size() > 1 && i < pool.size()
                        ? View.VISIBLE : View.GONE);
                View bar = h.dotBars.get(i);
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)
                        bar.getLayoutParams();
                lp.width = dp(i == heroIndex % Math.max(1, pool.size()) ? 30 : 7);
                bar.setLayoutParams(lp);
                bar.setAlpha(i == heroIndex % Math.max(1, pool.size()) ? 1f : 0.35f);
            }
            for (int slot = 0; slot < h.stack.size(); slot++) {
                if (slot >= pool.size()) {
                    h.stack.get(slot).setVisibility(View.GONE);
                    continue;
                }
                h.stack.get(slot).setVisibility(View.VISIBLE);
                Item si = pool.get((heroIndex + slot) % pool.size());
                loadCover(h.stackImgs.get(slot), si,
                        dp(heroPosterW), dp(heroPosterH));
            }
        } else {
            int idx = all.indexOf(it);
            h.eyebrow.setText(idx == 0 ? "最近收藏 · 共 " + all.size() + " 部"
                    : "全部收藏 · 共 " + all.size() + " 部 · 第 " + (idx + 1) + " 部");
            h.eyebrowTrail.setText("");
            h.eyebrowDot.setVisibility(View.GONE);
            h.title.setText(clean(it.name));
            h.watched.setVisibility(View.GONE);
            h.chipRow.setVisibility(View.VISIBLE);
            h.progressRow.setVisibility(View.GONE);
            h.durationRow.setVisibility(View.GONE);
            List<String> chips = new ArrayList<>();
            if (it.sourceName != null) chips.add(it.sourceName);
            if (it.updateTime > 0) {
                chips.add("收藏于 " + formatDay(it.updateTime));
                chips.add(relativeTime(it.updateTime) + "加入");
            }
            for (int i = 0; i < h.metaChips.size(); i++) {
                TextView chip = h.metaChips.get(i);
                if (i < chips.size()) {
                    chip.setText(chips.get(i));
                    chip.setVisibility(View.VISIBLE);
                } else chip.setVisibility(View.GONE);
            }
            h.playText.setText("查看详情");
            for (int slot = 0; slot < h.stack.size(); slot++) {
                if (idx < 0 || (slot > 0 && all.size() <= slot)) {
                    h.stack.get(slot).setVisibility(View.GONE);
                    continue;
                }
                h.stack.get(slot).setVisibility(View.VISIBLE);
                Item si = all.get((idx + slot) % all.size());
                float ph = heroH - (compact ? 52 : 64);
                loadCover(h.stackImgs.get(slot), si,
                        dp(ph * 2f / 3f), dp(ph));
            }
        }
    }

    // ------------------------------------------------------------ 继续观看货架
    private class ShelfHolder extends RecyclerView.ViewHolder {
        RecyclerView inner;
        ShelfAdapter adapter;
        TextView trailing;
        ShelfHolder(View root) { super(root); }
    }

    private ShelfHolder buildShelfHolder() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setClipChildren(false);
        root.setPadding(-dp(40), 0, -dp(40), 0);
        root.setLayoutParams(fullRowLp(-1));
        LinearLayout header = sectionHeader("继续观看", "还没看完的", "");
        header.setPadding(dp(40), dp(6), dp(40), dp(2));
        root.addView(header);
        RecyclerView inner = new RecyclerView(this);
        inner.setLayoutManager(new LinearLayoutManager(
                this, LinearLayoutManager.HORIZONTAL, false));
        Ui.tune(inner);
        inner.setClipChildren(false);
        inner.setClipToPadding(false);
        inner.setPadding(dp(40), dp(2), dp(40), dp(14));
        ShelfAdapter adapter = new ShelfAdapter();
        inner.setAdapter(adapter);
        float cardH = (compact ? 280 : 344) * 9f / 16f;
        root.addView(inner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(cardH + 16)));
        ShelfHolder h = new ShelfHolder(root);
        h.inner = inner;
        h.adapter = adapter;
        h.trailing = (TextView) header.getChildAt(2);
        return h;
    }

    private void bindShelf(ShelfHolder h) {
        h.trailing.setText(watching.size() + " 部");
        h.adapter.setItems(watching, h.inner);
    }

    private class ShelfAdapter extends RecyclerView.Adapter<ShelfAdapter.Holder> {
        private final List<Item> items = new ArrayList<>();
        void setItems(List<Item> list, RecyclerView inner) {
            boolean same = list.size() == items.size();
            if (same) for (int i = 0; i < items.size(); i++)
                if (!items.get(i).key.equals(list.get(i).key)) { same = false; break; }
            if (same) {
                // 同批只刷内容变了的卡，不整排重绑
                for (int i = 0; i < items.size(); i++) {
                    if (!itemFingerprint(items.get(i))
                            .equals(itemFingerprint(list.get(i)))) {
                        items.set(i, list.get(i));
                        notifyItemChanged(i);
                    }
                }
                return;
            }
            items.clear();
            items.addAll(list);
            // 整表刷新先停靠：焦点在货架内时防被回收甩到顶栏；
            // 布局后解除停靠并按身份落回原卡，不留封锁。
            boolean park = inner != null && inner.hasFocus();
            Ui.notifyGridDataSetChanged(inner, park);
            if (park) inner.post(() -> {
                Ui.releaseGridPark(inner);
                if (currentFid != null && currentFid.kind == Fid.SHELF)
                    focusIdentity(currentFid, true);
            });
        }
        int posOfKey(String key) {
            for (int i = 0; i < items.size(); i++)
                if (items.get(i).key.equals(key)) return i;
            return -1;
        }
        class Holder extends RecyclerView.ViewHolder {
            ImageView bgImg, poster;
            TextView title, watched, source, remain;
            ProgressView progress;
            View check;
            Holder(View root) { super(root); }
        }
        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            float cardW = compact ? 280 : 344;
            float cardH = cardW * 9f / 16f;
            FrameLayout card = new FrameLayout(LibraryActivity.this);
            card.setBackground(roundBg(Ui.cardColor(),
                    Color.argb(26, 255, 255, 255), 1, 20));
            clipRound(card, 20);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    dp(cardW), dp(cardH));
            lp.rightMargin = dp(compact ? 14 : 18);
            card.setLayoutParams(lp);
            ImageView bgImg = new ImageView(LibraryActivity.this);
            bgImg.setScaleType(ImageView.ScaleType.CENTER_CROP);
            bgImg.setAlpha(0.55f);
            card.addView(bgImg, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            View shade = new View(LibraryActivity.this);
            GradientDrawable shadeBg = new GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[]{Color.argb(158, 0, 0, 0), Color.argb(56, 0, 0, 0)});
            shade.setBackground(shadeBg);
            card.addView(shade, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            LinearLayout row = new LinearLayout(LibraryActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(dp(12), dp(12), dp(12), dp(12));
            card.addView(row, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            ImageView poster = new ImageView(LibraryActivity.this);
            poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
            poster.setBackgroundColor(Ui.BG);
            clipRound(poster, 12);
            float posterHgt = cardH - 24;
            row.addView(poster, new LinearLayout.LayoutParams(
                    dp(posterHgt * 2f / 3f), dp(posterHgt)));
            LinearLayout col = new LinearLayout(LibraryActivity.this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(0, dp(2), 0, dp(2));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            clp.leftMargin = dp(14);
            row.addView(col, clp);
            TextView title = boldText("", compact ? Ui.SP_BODY_L : Ui.SP_SUBTITLE, Color.WHITE);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(title);
            TextView watched = Ui.text(LibraryActivity.this, "", Ui.SP_BODY_S,
                    Ui.secondaryStrongColor());
            watched.setSingleLine(true);
            watched.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            wlp.topMargin = dp(4);
            col.addView(watched, wlp);
            // 站源胶囊：卡片中间空位（看到下面、还剩上面），
            // 每张卡带自己站源，取不到不显示
            TextView source = Ui.text(LibraryActivity.this, "", Ui.SP_BODY_S,
                    Color.rgb(255, 220, 120));
            source.setSingleLine(true);
            source.setEllipsize(TextUtils.TruncateAt.END);
            source.setPadding(dp(12), dp(4), dp(12), dp(4));
            source.setBackground(roundBg(Color.argb(150, 0, 0, 0),
                    Color.argb(220, 255, 255, 255), 1, 999));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = dp(10);
            col.addView(source, slp);
            View spacer = new View(LibraryActivity.this);
            col.addView(spacer, new LinearLayout.LayoutParams(1, 0, 1f));
            LinearLayout remainRow = new LinearLayout(LibraryActivity.this);
            remainRow.setOrientation(LinearLayout.HORIZONTAL);
            remainRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView remain = Ui.text(LibraryActivity.this, "", 12,
                    Color.argb(224, 255, 255, 255));
            remain.setTypeface(Typeface.DEFAULT_BOLD);
            remain.setSingleLine(true);
            remainRow.addView(remain, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            FrameLayout playCircle = new FrameLayout(LibraryActivity.this);
            playCircle.setBackground(roundBg(Color.WHITE, Color.TRANSPARENT, 0, 999));
            IconView playIcon = new IconView(LibraryActivity.this,
                    IconView.PLAY, Color.BLACK);
            playCircle.addView(playIcon, new FrameLayout.LayoutParams(
                    dp(19), dp(19), Gravity.CENTER));
            remainRow.addView(playCircle,
                    new LinearLayout.LayoutParams(dp(30), dp(30)));
            col.addView(remainRow);
            ProgressView progress = new ProgressView(LibraryActivity.this);
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
            plp.topMargin = dp(9);
            col.addView(progress, plp);
            View check = checkBadge();
            FrameLayout.LayoutParams chlp = new FrameLayout.LayoutParams(
                    dp(26), dp(26), Gravity.TOP | Gravity.END);
            chlp.setMargins(0, dp(8), dp(8), 0);
            card.addView(check, chlp);
            View ring = ringOverlay(20);
            card.addView(ring, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            Holder h = new Holder(card);
            h.bgImg = bgImg;
            h.poster = poster;
            h.title = title;
            h.watched = watched;
            h.source = source;
            h.remain = remain;
            h.progress = progress;
            h.check = check;
            return h;
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            Item it = items.get(pos);
            h.title.setText(clean(it.name));
            h.watched.setText(it.watchedText == null ? "" : it.watchedText);
            h.watched.setVisibility(it.watchedText == null
                    || it.watchedText.isEmpty() ? View.GONE : View.VISIBLE);
            if (it.sourceName != null && !it.sourceName.isEmpty()) {
                h.source.setText("站源：" + it.sourceName);
                h.source.setVisibility(View.VISIBLE);
            } else {
                h.source.setVisibility(View.GONE);
            }
            // 末卡右边距归零：右端与内层右 padding 40 对齐，不多 18
            RecyclerView.LayoutParams cardLp =
                    (RecyclerView.LayoutParams) h.itemView.getLayoutParams();
            cardLp.rightMargin = dp(pos == items.size() - 1 ? 0
                    : compact ? 14 : 18);
            h.itemView.setLayoutParams(cardLp);
            h.remain.setText(remainText(it));
            h.progress.set(it.progressRatio, Ui.PINK);
            // 底图小图解码拉大即柔（原版 TV 48px），不做实时模糊
            loadCover(h.bgImg, it, dp(64), dp(36), 0);
            float cardH = (compact ? 280 : 344) * 9f / 16f;
            loadCover(h.poster, it,
                    dp((cardH - 24) * 2f / 3f), dp(cardH - 24));
            bindCheck(h.check, selected.contains(it.key));
            h.check.setVisibility(editing ? View.VISIBLE : View.GONE);
            makeFocusable(h.itemView, Fid.key(Fid.SHELF, it.key),
                    v -> openItem(it, Fid.key(Fid.SHELF, it.key)),
                    v -> {
                        if (editing) toggleSelect(it);
                        else startEditWith(it);
                        return true;
                    });
        }
        @Override public int getItemCount() { return items.size(); }
    }

    private View checkBadge() {
        FrameLayout badge = new FrameLayout(this);
        badge.setTag(new IconView(this, IconView.CHECK, Color.WHITE));
        IconView icon = (IconView) badge.getTag();
        badge.addView(icon, new FrameLayout.LayoutParams(
                dp(17), dp(17), Gravity.CENTER));
        return badge;
    }

    private void bindCheck(View badge, boolean isSelected) {
        badge.setBackground(roundBg(isSelected ? Ui.PINK
                        : Color.argb(77, 0, 0, 0),
                isSelected ? Color.TRANSPARENT : Color.argb(230, 255, 255, 255),
                isSelected ? 0 : 1.5f, 999));
        ((IconView) badge.getTag()).setVisibility(
                isSelected ? View.VISIBLE : View.INVISIBLE);
    }

    private LinearLayout sectionHeader(String title, String hint, String trailing) {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.BOTTOM);
        TextView t = boldText(title, Ui.SP_SECTION, Ui.TEXT);
        t.setSingleLine(true);
        header.addView(t);
        TextView hintTv = Ui.text(this, hint, Ui.SP_BODY_S, Ui.secondaryColor());
        hintTv.setSingleLine(true);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.leftMargin = dp(12);
        header.addView(hintTv, hlp);
        TextView trailingTv = Ui.text(this, trailing, Ui.SP_BODY_S, Ui.secondaryColor());
        trailingTv.setGravity(Gravity.END | Gravity.BOTTOM);
        header.addView(trailingTv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return header;
    }

    // ------------------------------------------------------------ 工具条
    private class ToolbarHolder extends RecyclerView.ViewHolder {
        final List<View> chips = new ArrayList<>();
        final List<TextView> chipTexts = new ArrayList<>();
        View closable;
        TextView closableText, headerTitle, headerHint;
        LinearLayout statsBox;
        final List<View> statDividers = new ArrayList<>();
        final List<TextView> statValues = new ArrayList<>();
        final List<TextView> statLabels = new ArrayList<>();
        ToolbarHolder(View root) { super(root); }
    }

    private ToolbarHolder buildToolbarHolder() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setClipChildren(false);
        root.setLayoutParams(fullRowLp(-1));
        ToolbarHolder h = new ToolbarHolder(root);
        if (!historyMode) {
            // 收藏货架头：全部收藏/搜索结果/站源名 + 提示 + 站源胶囊 + 排序
            TextView title = boldText("全部收藏", Ui.SP_SECTION, Ui.TEXT);
            title.setSingleLine(true);
            root.addView(title);
            h.headerTitle = title;
            TextView hint = Ui.text(this, "", Ui.SP_BODY_S, Ui.secondaryColor());
            hint.setSingleLine(true);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.leftMargin = dp(12);
            root.addView(hint, hlp);
            h.headerHint = hint;
            View spacer = new View(this);
            root.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
            LinearLayout closable = new LinearLayout(this);
            closable.setOrientation(LinearLayout.HORIZONTAL);
            closable.setGravity(Gravity.CENTER_VERTICAL);
            closable.setPadding(dp(14), 0, dp(10), 0);
            closable.setBackground(roundBg(
                    Color.argb(36, Color.red(Ui.PINK), Color.green(Ui.PINK),
                            Color.blue(Ui.PINK)),
                    Color.argb(115, Color.red(Ui.PINK), Color.green(Ui.PINK),
                            Color.blue(Ui.PINK)), 1, 999));
            TextView closableText = boldText("", 13, Ui.PINK);
            closableText.setSingleLine(true);
            closableText.setEllipsize(TextUtils.TruncateAt.END);
            closableText.setMaxWidth(dp(180));
            closable.addView(closableText);
            IconView closeIcon = new IconView(this, IconView.CLOSE, Ui.PINK);
            LinearLayout.LayoutParams cilp = new LinearLayout.LayoutParams(dp(16), dp(16));
            cilp.leftMargin = dp(6);
            closable.addView(closeIcon, cilp);
            makeFocusable(closable, Fid.of(Fid.CLOSABLE), v -> {
                sourceFilter = null;
                derive();
                rebuildRows(Fid.idx(Fid.CHIP, 0), false);
                updateTopBar();
            }, null);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(36));
            clp.rightMargin = dp(12);
            root.addView(closable, clp);
            h.closable = closable;
            h.closableText = closableText;
        } else {
            h.closable = new View(this);
            h.closable.setVisibility(View.GONE);
        }
        // 分段筛选胶囊组
        LinearLayout segment = new LinearLayout(this);
        segment.setOrientation(LinearLayout.HORIZONTAL);
        segment.setBackground(glassBg(999));
        segment.setPadding(dp(4), dp(4), dp(4), dp(4));
        int chipCount = historyMode ? 3 : 2;
        for (int i = 0; i < chipCount; i++) {
            final int idx = i;
            FrameLayout chip = new FrameLayout(this);
            TextView tv = Ui.text(this, "", 13.5f, Ui.MUTED);
            tv.setTypeface(Typeface.DEFAULT_BOLD);
            tv.setSingleLine(true);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(16), dp(8), dp(16), dp(8));
            chip.addView(tv, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            // 白框走 foreground：MATCH_PARENT overlay 子控件会把
            // WRAP 胶囊撑满（真机「全部」胶囊过长即此）
            chip.setForeground(ringBg(999));
            makeFocusable(chip, Fid.idx(Fid.CHIP, idx), v -> onChipSelected(idx), null);
            segment.addView(chip);
            h.chips.add(chip);
            h.chipTexts.add(tv);
        }
        root.addView(segment);
        if (historyMode) {
            View spacer = new View(this);
            root.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
            LinearLayout stats = new LinearLayout(this);
            stats.setOrientation(LinearLayout.HORIZONTAL);
            stats.setGravity(Gravity.CENTER_VERTICAL);
            for (int i = 0; i < 3; i++) {
                if (i > 0) {
                    View divider = new View(this);
                    divider.setBackgroundColor(Color.argb(115, 255, 255, 255));
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                            dp(1), dp(26));
                    dlp.leftMargin = dp(18);
                    dlp.rightMargin = dp(18);
                    stats.addView(divider, dlp);
                    h.statDividers.add(divider);
                }
                LinearLayout col = new LinearLayout(this);
                col.setOrientation(LinearLayout.VERTICAL);
                TextView value = boldText("", Ui.SP_SUBTITLE, Ui.TEXT);
                value.setSingleLine(true);
                TextView label = Ui.text(this, "", Ui.SP_CAPTION, Ui.secondaryColor());
                label.setSingleLine(true);
                col.addView(value);
                col.addView(label);
                stats.addView(col);
                h.statValues.add(value);
                h.statLabels.add(label);
            }
            root.addView(stats);
            h.statsBox = stats;
        }
        return h;
    }

    private void onChipSelected(int idx) {
        if (historyMode) {
            if (filter == idx) return;
            filter = idx;
        } else {
            boolean target = idx == 1;
            if (byName == target) return;
            byName = target;
        }
        derive();
        rebuildRows(Fid.idx(Fid.CHIP, idx), false);
        updateTopBar();
        restartCarousel();
    }

    private void bindToolbar(ToolbarHolder h) {
        h.itemView.setPadding(0, dp(heroVisible() ? (historyMode ? 8 : 20) : 4), 0, 0);
        if (historyMode) {
            int watchingCount = 0, finishedCount = 0;
            for (Item it : all) {
                if (it.inProgress) watchingCount++;
                if (it.hasProgress && it.progressRatio >= FINISHED_RATIO)
                    finishedCount++;
            }
            String[] labels = {"全部  " + all.size(), "在看  " + watchingCount,
                    "看完  " + finishedCount};
            for (int i = 0; i < h.chips.size(); i++)
                bindChip(h, i, labels[i], filter == i);
            long weekStart = System.currentTimeMillis() - 7 * 86_400_000L;
            int weekCount = 0;
            Set<String> sources = new HashSet<>();
            for (Item it : all) {
                if (it.updateTime >= weekStart) weekCount++;
                if (it.sourceName != null) sources.add(it.sourceName);
            }
            String[][] stats = {
                    {weekCount + " 部", "本周看过"},
                    {formatWatched(totalWatchedMs), "累计观看"},
                    {sources.size() + " 个", "站源"}};
            for (int i = 0; i < 3; i++) {
                boolean show = i < 2 || sources.size() > 0;
                h.statValues.get(i).setText(stats[i][0]);
                h.statLabels.get(i).setText(stats[i][1]);
                ((View) h.statValues.get(i).getParent())
                        .setVisibility(show ? View.VISIBLE : View.GONE);
                if (i == 2 && h.statDividers.size() > 1)
                    h.statDividers.get(1).setVisibility(
                            show ? View.VISIBLE : View.GONE);
            }
        } else {
            h.headerTitle.setText(searching() ? "搜索结果"
                    : sourceFilter != null ? sourceFilter : "全部收藏");
            h.headerHint.setText(searching() || sourceFilter != null
                    ? "共 " + visible.size() + " 部" : "左右选片 · 下翻还有更多");
            h.closable.setVisibility(sourceFilter != null
                    ? View.VISIBLE : View.GONE);
            if (sourceFilter != null) h.closableText.setText(sourceFilter);
            bindChip(h, 0, "最近添加", !byName);
            bindChip(h, 1, "按名称", byName);
        }
    }

    private void bindChip(ToolbarHolder h, int i, String label, boolean selectedChip) {
        h.chipTexts.get(i).setText(label);
        h.chipTexts.get(i).setTextColor(selectedChip
                ? Color.parseColor("#10141A") : Ui.MUTED);
        // 恒加粗只变色：选中加粗会改宽，胶囊组逐项跳位
        h.chips.get(i).setBackground(roundBg(
                selectedChip ? Color.WHITE : Color.TRANSPARENT,
                Color.TRANSPARENT, 0, 999));
    }

    // ------------------------------------------------------------ 段头/海报墙
    private class HeaderHolder extends RecyclerView.ViewHolder {
        TextView title, hint, trailing;
        HeaderHolder(View root) { super(root); }
    }

    private HeaderHolder buildHeaderHolder() {
        LinearLayout header = sectionHeader("", "", "");
        header.setPadding(0, dp(18), 0, dp(2));
        header.setLayoutParams(fullRowLp(-1));
        HeaderHolder h = new HeaderHolder(header);
        h.title = (TextView) header.getChildAt(0);
        h.hint = (TextView) header.getChildAt(1);
        h.trailing = (TextView) header.getChildAt(2);
        return h;
    }

    private class PosterHolder extends RecyclerView.ViewHolder {
        ImageView img;
        TextView title, meta, badge, pct;
        View shade, progressRow, check, dim;
        ProgressView progress;
        PosterHolder(View root) { super(root); }
    }

    private PosterHolder buildPosterHolder() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(11), dp(13), dp(11), dp(13));
        card.setLayoutParams(new RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout frame = new FrameLayout(this);
        frame.setDuplicateParentStateEnabled(true);
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setBackgroundColor(Ui.BG);
        if (historyMode) clipRound(img, Ui.RADIUS_CARD);
        frame.addView(img, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(posterH)));
        View shade = new View(this);
        GradientDrawable shadeBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.TRANSPARENT, Color.argb(158, 0, 0, 0)});
        shade.setBackground(shadeBg);
        FrameLayout.LayoutParams shlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46), Gravity.BOTTOM);
        frame.addView(shade, shlp);
        LinearLayout progressRow = new LinearLayout(this);
        progressRow.setOrientation(LinearLayout.HORIZONTAL);
        progressRow.setGravity(Gravity.CENTER_VERTICAL);
        progressRow.setPadding(dp(9), dp(9), dp(9), dp(9));
        ProgressView progress = new ProgressView(this);
        progressRow.addView(progress, new LinearLayout.LayoutParams(
                0, dp(3.5f), 1f));
        TextView pct = boldText("", 10.5f, Color.WHITE);
        LinearLayout.LayoutParams pclp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        pclp.leftMargin = dp(7);
        progressRow.addView(pct, pclp);
        frame.addView(progressRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        TextView badge = boldText("", 10.5f, Color.WHITE);
        badge.setSingleLine(true);
        badge.setPadding(dp(7), dp(3), dp(9), dp(3));
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        blp.setMargins(dp(8), dp(8), 0, 0);
        frame.addView(badge, blp);
        View dim = new View(this);
        dim.setBackgroundColor(Color.BLACK);
        frame.addView(dim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(posterH)));
        View check = checkBadge();
        FrameLayout.LayoutParams chlp = new FrameLayout.LayoutParams(
                dp(26), dp(26), Gravity.TOP | Gravity.END);
        chlp.setMargins(0, dp(8), dp(8), 0);
        frame.addView(check, chlp);
        View ring = ringOverlay(historyMode ? Ui.RADIUS_CARD : 0);
        frame.addView(ring, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(posterH)));
        card.addView(frame);
        TextView title = Ui.text(this, "", Ui.SP_BODY, Ui.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(10);
        card.addView(title, tlp);
        TextView meta = Ui.text(this, "", Ui.SP_SMALL, Ui.secondaryColor());
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(2);
        card.addView(meta, mlp);
        PosterHolder h = new PosterHolder(card);
        h.img = img;
        h.title = title;
        h.meta = meta;
        h.badge = badge;
        h.pct = pct;
        h.shade = shade;
        h.progressRow = progressRow;
        h.progress = progress;
        h.check = check;
        h.dim = dim;
        return h;
    }

    private void bindPoster(PosterHolder h, Row row) {
        Item it = row.item;
        h.title.setText(clean(it.name));
        loadCover(h.img, it, dp(posterW), dp(posterH));
        if (historyMode) {
            String meta = it.watchedText != null && !it.watchedText.isEmpty()
                    ? it.watchedText + " · " + relativeTime(it.updateTime)
                    : relativeTime(it.updateTime);
            h.meta.setText(meta);
            if (it.finished) {
                h.badge.setText("✓ 已看完");
                h.badge.setTextColor(Color.WHITE);
                h.badge.setBackground(roundBg(Color.argb(128, 0, 0, 0),
                        Color.TRANSPARENT, 0, 999));
                h.badge.setVisibility(View.VISIBLE);
                h.shade.setVisibility(View.GONE);
                h.progressRow.setVisibility(View.GONE);
            } else if (it.hasProgress && it.progressRatio >= 0.01f) {
                h.badge.setVisibility(View.GONE);
                h.shade.setVisibility(View.VISIBLE);
                h.progressRow.setVisibility(View.VISIBLE);
                h.progress.set(it.progressRatio, Ui.PINK);
                h.pct.setText((int) (it.progressRatio * 100) + "%");
            } else {
                h.badge.setVisibility(View.GONE);
                h.shade.setVisibility(View.GONE);
                h.progressRow.setVisibility(View.GONE);
            }
        } else {
            String meta = it.sourceName != null
                    ? it.sourceName + " · " + relativeTime(it.updateTime)
                    : relativeTime(it.updateTime);
            h.meta.setText(meta);
            h.shade.setVisibility(View.GONE);
            h.progressRow.setVisibility(View.GONE);
            boolean fresh = !editing && isFresh(it);
            h.badge.setText("新");
            h.badge.setTextColor(Color.WHITE);
            h.badge.setBackground(roundBg(Ui.PINK, Color.TRANSPARENT, 0, 999));
            h.badge.setVisibility(fresh ? View.VISIBLE : View.GONE);
        }
        boolean isSelected = selected.contains(it.key);
        h.dim.setVisibility(editing ? View.VISIBLE : View.GONE);
        h.dim.setAlpha(isSelected ? 0.12f : 0.34f);
        h.check.setVisibility(editing ? View.VISIBLE : View.GONE);
        bindCheck(h.check, isSelected);
        makeFocusable(h.itemView, Fid.key(Fid.POSTER, it.key),
                v -> openItem(it, Fid.key(Fid.POSTER, it.key)),
                v -> {
                    if (editing) toggleSelect(it);
                    else startEditWith(it);
                    return true;
                });
    }

    private boolean isFresh(Item it) {
        int idx = all.indexOf(it);
        return idx >= 0 && idx < 3
                && System.currentTimeMillis() - it.updateTime < 3 * 86_400_000L;
    }

    // ------------------------------------------------------------ 片库（收藏按站源）
    private class SourcesHolder extends RecyclerView.ViewHolder {
        RecyclerView inner;
        SourcesAdapter adapter;
        TextView trailing;
        SourcesHolder(View root) { super(root); }
    }

    private SourcesHolder buildSourcesHolder() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setClipChildren(false);
        root.setPadding(-dp(40), 0, -dp(40), 0);
        root.setLayoutParams(fullRowLp(-1));
        LinearLayout header = sectionHeader("片库", "按站源浏览", "");
        header.setPadding(dp(40), dp(6), dp(40), dp(2));
        root.addView(header);
        RecyclerView inner = new RecyclerView(this);
        inner.setLayoutManager(new LinearLayoutManager(
                this, LinearLayoutManager.HORIZONTAL, false));
        Ui.tune(inner);
        inner.setClipChildren(false);
        inner.setClipToPadding(false);
        inner.setPadding(dp(40), dp(2), dp(40), dp(12));
        SourcesAdapter adapter = new SourcesAdapter();
        inner.setAdapter(adapter);
        root.addView(inner, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp((compact ? 108 : 128) + 14)));
        SourcesHolder h = new SourcesHolder(root);
        h.inner = inner;
        h.adapter = adapter;
        h.trailing = (TextView) header.getChildAt(2);
        return h;
    }

    private void bindSources(SourcesHolder h) {
        h.trailing.setText(sourceGroups.size() + " 个站源");
        List<String> cards = new ArrayList<>();
        cards.add("全部收藏");
        cards.addAll(sourceNames);
        h.adapter.setCards(cards, h.inner);
    }

    private class SourcesAdapter extends RecyclerView.Adapter<SourcesAdapter.Holder> {
        private final List<String> cards = new ArrayList<>();
        void setCards(List<String> list, RecyclerView inner) {
            boolean same = list.equals(cards);
            cards.clear();
            cards.addAll(list);
            if (same) {
                if (!cards.isEmpty()) notifyItemRangeChanged(0, cards.size());
            } else {
                boolean park = inner != null && inner.hasFocus();
                Ui.notifyGridDataSetChanged(inner, park);
                if (park) inner.post(() -> {
                    Ui.releaseGridPark(inner);
                    if (currentFid != null && currentFid.kind == Fid.SOURCE)
                        focusIdentity(currentFid, true);
                });
            }
        }
        int posOfName(String name) { return cards.indexOf(name); }
        class Holder extends RecyclerView.ViewHolder {
            final List<ImageView> fanImgs = new ArrayList<>();
            final List<View> fanDims = new ArrayList<>();
            View fan;
            TextView title, count;
            Holder(View root) { super(root); }
        }
        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            float cardH = compact ? 108 : 128;
            LinearLayout card = new LinearLayout(LibraryActivity.this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(dp(12), dp(12), dp(12), dp(12));
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(cardH));
            lp.rightMargin = dp(14);
            card.setLayoutParams(lp);
            float fanH = cardH - 24;
            float fanW = fanH * 2f / 3f;
            float step = fanW * 0.34f;
            FrameLayout fan = new FrameLayout(LibraryActivity.this);
            fan.setDuplicateParentStateEnabled(true);
            fan.setClipChildren(false);
            Holder h = new Holder(card);
            for (int j = 2; j >= 0; j--) {
                FrameLayout one = new FrameLayout(LibraryActivity.this);
                ImageView img = new ImageView(LibraryActivity.this);
                img.setScaleType(ImageView.ScaleType.CENTER_CROP);
                img.setBackgroundColor(Ui.BG);
                one.addView(img, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                View dim = new View(LibraryActivity.this);
                dim.setBackgroundColor(Color.BLACK);
                dim.setAlpha(0.18f * j);
                one.addView(dim, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(
                        dp(fanW), dp(fanH));
                olp.leftMargin = dp(step * j);
                float s = 1f - j * 0.12f;
                one.setPivotX(dp(fanW));
                one.setPivotY(dp(fanH) / 2f);
                one.setScaleX(s);
                one.setScaleY(s);
                fan.addView(one, olp);
                h.fanImgs.add(0, img);
                h.fanDims.add(0, dim);
            }
            View ring = ringOverlay(0);
            fan.addView(ring, new FrameLayout.LayoutParams(
                    dp(fanW + step * 2), dp(fanH)));
            card.addView(fan, new LinearLayout.LayoutParams(
                    dp(fanW + step * 2), dp(fanH)));
            h.fan = fan;
            LinearLayout col = new LinearLayout(LibraryActivity.this);
            col.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.leftMargin = dp(14);
            clp.rightMargin = dp(10);
            card.addView(col, clp);
            TextView title = boldText("", 15, Ui.TEXT);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setMaxWidth(dp(150));
            col.addView(title);
            TextView count = Ui.text(LibraryActivity.this, "", Ui.SP_SMALL, Ui.secondaryColor());
            LinearLayout.LayoutParams cntlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            cntlp.topMargin = dp(4);
            col.addView(count, cntlp);
            h.title = title;
            h.count = count;
            return h;
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            String name = cards.get(pos);
            boolean isAll = pos == 0;
            List<Item> group = isAll ? all : sourceGroups.get(name);
            if (group == null) group = Collections.emptyList();
            boolean isSelected = isAll ? sourceFilter == null
                    : name.equals(sourceFilter);
            h.title.setText(name);
            h.title.setTextColor(isSelected ? Ui.PINK : Ui.TEXT);
            h.count.setText(group.size() + " 部");
            float fanH = (compact ? 108 : 128) - 24;
            // 少于 3 部扇形整张隐藏（旧版缺位留黑 dim 块）；卡片本身保留，
            // 小站源仍可点选筛选。末卡右边距归零与左 40 对齐。
            h.fan.setVisibility(group.size() >= 3 ? View.VISIBLE : View.GONE);
            RecyclerView.LayoutParams cardLp =
                    (RecyclerView.LayoutParams) h.itemView.getLayoutParams();
            cardLp.rightMargin = dp(pos == cards.size() - 1 ? 0 : 14);
            h.itemView.setLayoutParams(cardLp);
            if (group.size() >= 3) for (int j = 0; j < h.fanImgs.size(); j++) {
                h.fanImgs.get(j).setVisibility(View.VISIBLE);
                h.fanDims.get(j).setVisibility(View.VISIBLE);
                loadCover(h.fanImgs.get(j), group.get(j),
                        dp(fanH * 2f / 3f), dp(fanH));
            }
            makeFocusable(h.itemView, Fid.key(Fid.SOURCE, name), v -> {
                sourceFilter = isAll || name.equals(sourceFilter) ? null : name;
                derive();
                rebuildRows(Fid.key(Fid.SOURCE, name), false);
                updateTopBar();
            }, null);
        }
        @Override public int getItemCount() { return cards.size(); }
    }

    // ------------------------------------------------------------ 空状态/无结果
    private class EmptyHolder extends RecyclerView.ViewHolder {
        TextView statValue, statLabel, title, message;
        LinearLayout statBox;
        IconView icon;
        EmptyHolder(View root) { super(root); }
    }

    private EmptyHolder buildEmptyHolder() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(24), dp(64), dp(24), dp(48));
        root.setLayoutParams(fullRowLp((int) (screenDpH - 64)));
        EmptyHolder h = new EmptyHolder(root);
        LinearLayout stat = new LinearLayout(this);
        stat.setOrientation(LinearLayout.VERTICAL);
        stat.setGravity(Gravity.CENTER_HORIZONTAL);
        h.statValue = boldText("", Ui.SP_SUBTITLE, Ui.TEXT);
        h.statLabel = Ui.text(this, "累计观看", Ui.SP_CAPTION, Ui.secondaryColor());
        stat.addView(h.statValue);
        stat.addView(h.statLabel);
        root.addView(stat);
        h.statBox = stat;
        View spacer1 = new View(this);
        root.addView(spacer1, new LinearLayout.LayoutParams(1, dp(24)));
        FrameLayout iconBox = new FrameLayout(this);
        iconBox.setBackground(roundBg(Ui.PINK, Color.TRANSPARENT, 0, 32));
        h.icon = new IconView(this,
                historyMode ? IconView.HISTORY : IconView.HEART, Color.WHITE);
        iconBox.addView(h.icon, new FrameLayout.LayoutParams(
                dp(48), dp(48), Gravity.CENTER));
        root.addView(iconBox, new LinearLayout.LayoutParams(dp(100), dp(100)));
        h.title = boldText("", 26, Ui.TEXT);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(16);
        root.addView(h.title, tlp);
        h.message = Ui.text(this, "", Ui.SP_BODY_L, Ui.secondaryColor());
        h.message.setGravity(Gravity.CENTER);
        h.message.setLineSpacing(0, 1.5f);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(10);
        root.addView(h.message, mlp);
        return h;
    }

    private void bindEmpty(EmptyHolder h) {
        h.statBox.setVisibility(historyMode ? View.VISIBLE : View.GONE);
        h.statValue.setText(formatWatched(totalWatchedMs));
        h.title.setText(historyMode ? "还没有播放记录" : "还没有收藏");
        h.message.setText(historyMode
                ? "播放过的影片会出现在这里，\n下次一点就能从上次停下的地方接着看"
                : "在详情页点按爱心，\n喜欢的影片会收进这面海报墙");
    }

    private class NoResultHolder extends RecyclerView.ViewHolder {
        TextView text;
        NoResultHolder(View root) { super(root); }
    }

    private NoResultHolder buildNoResultHolder() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(0, dp(64), 0, dp(64));
        root.setLayoutParams(fullRowLp(-1));
        IconView icon = new IconView(this, IconView.SEARCH_OFF, Ui.MUTED);
        root.addView(icon, new LinearLayout.LayoutParams(dp(40), dp(40)));
        TextView text = Ui.text(this, "", Ui.SP_BODY_L, Ui.secondaryColor());
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(12);
        root.addView(text, tlp);
        NoResultHolder h = new NoResultHolder(root);
        h.text = text;
        return h;
    }

    // ------------------------------------------------------------ 格式（照原版）
    private static String clean(String text) {
        if (text == null) return "";
        return text.replaceAll("<[^>]*>", "")
                .replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&nbsp;", " ").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&amp;", "&").trim();
    }

    private static String relativeTime(long timeMillis) {
        if (timeMillis <= 0) return "刚刚";
        long diff = System.currentTimeMillis() - timeMillis;
        long days = diff / (24 * 3600_000L);
        long hours = diff / 3600_000L;
        long minutes = diff / 60_000L;
        if (days > 0) return days + "天前";
        if (hours > 0) return hours + "小时前";
        if (minutes > 0) return minutes + "分钟前";
        return "刚刚";
    }

    private static String remainText(Item it) {
        long left = Math.max(0,
                (it.info.totalDuration - it.info.playPosition) / 60_000L);
        return left > 0 ? "还剩 " + left + " 分钟" : "即将看完";
    }

    private static String formatWatched(long ms) {
        long minutes = Math.max(0, ms) / 60_000L;
        if (ms <= 0) return "0 分钟";
        if (minutes == 0) return "不足1分钟";
        if (minutes < 60) return minutes + " 分钟";
        return (minutes / 60) + " 小时 " + (minutes % 60) + " 分钟";
    }

    private static String fmtDuration(long seconds) {
        if (seconds < 0) return "00:00";
        long h = seconds / 3600, m = (seconds % 3600) / 60, s = seconds % 60;
        return h > 0 ? String.format(Locale.ROOT, "%02d:%02d:%02d", h, m, s)
                : String.format(Locale.ROOT, "%02d:%02d", m, s);
    }

    private static String formatDay(long ms) {
        String[] weeks = {"日", "一", "二", "三", "四", "五", "六"};
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ms);
        return (c.get(Calendar.MONTH) + 1) + "月"
                + c.get(Calendar.DAY_OF_MONTH) + "日 星期"
                + weeks[c.get(Calendar.DAY_OF_WEEK) - 1];
    }
}
