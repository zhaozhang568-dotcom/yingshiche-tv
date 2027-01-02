package com.yingshiche.nativeui;

import android.content.Intent;
import android.net.Uri;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.lifecycle.Observer;
import com.github.tvbox.osc.bean.AbsSortXml;
import com.github.tvbox.osc.bean.AbsXml;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;

import com.bumptech.glide.Glide;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.MovieSort;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.cache.RoomDataManger;
import com.github.tvbox.osc.util.OkGoHelper;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

/**
 * 短剧页：照现版 A 剧场 C 版搬（Koh 2026-12-26 定版选 C、这次下令搬现版保流畅），
 * Koh 2026-12-26 晚改：不要左侧导航栏，导航（推荐/剧场/换源/历史/首页）放上边、
 * 内容全屏宽；分类行横滚、胶囊固定测宽不挤压（右上「恐怖」竖排就是被挤的）。
 * 分类青底胶囊行（第一组筛选作排序、搜索圆钮在顶导航右端）+ 292dp 大横幅轮播
 * （12 秒切、焦点在横幅内暂停）+ 热播推荐/全部短剧 8 列行架。
 * 点海报/横幅播放进本页推荐流：照 A 横屏推荐流长相——左舞台竖屏保比例居中、
 * 两侧封面小图压暗（深蓝垫底，不做实时模糊保流畅），右 380dp 面板
 * （封面 84×117+标题 18+标签+简介 13.5/6 行+选集圆格 6 列全量可滚+
 * 收藏/选集 44dp 胶囊+看全集 48dp 渐变钮），面板全真数据；
 * 上下刷换剧（舞台焦点时），右键进面板，选集格方向键到全部/收藏/选集/看全集全通。
 * 横幅「选集」进 DetailActivity 详情选集。
 * 流畅做法：原生 RecyclerView 单列表、itemAnimator 关、海报按卡尺寸解码、
 * 横幅背景小图压暗不做实时模糊、无阴影无放大动画、焦点严格同列。
 * 数据层沿用原逻辑：找含「短剧」的站源，找不到用首页站源的短剧分类。
 * 历史/收藏/浏览键与 A 互认（short_drama_history/favorites/browse_<接口md5>，
 * DramaProgress JSON），同时镜像 Room 收藏/历史给收藏页；换源落盘
 * short_drama_selected_<md5>。源内搜索只搜当前短剧源。评论走源扩展
 * commentContent/comment，源没实现时明说，不摆设。
 */
public class ShortDramaActivity extends TvActivity {
    @Override protected boolean keepScreenOnPage() { return true; } // 播放页常亮，播放中不进屏保
    private static final int COLUMNS = 8;
    // 短剧页色跟全局主题：胶囊底/强调/字/页底/栏底/弱字全主题派生，
    // 品牌红渐变与金色保留。onCreate 建界面前刷新。
    private static int CHIP_FILL = Color.parseColor("#1C2F47");
    private static int CHIP_CYAN = Color.parseColor("#3EC6E0");
    private static int CHIP_TEXT = Color.parseColor("#D7E3F2");
    private static final int DARK_TEXT = Color.parseColor("#0B1B2E");
    private static final int GOLD = Color.parseColor("#F2C879");
    private static int RAIL_BG = Color.parseColor("#121216");
    private static int PAGE_BG = Color.parseColor("#0E0E11");
    private static int TERTIARY = Color.parseColor("#6E6F79");
    private static void refreshShortPalette() {
        CHIP_FILL = Ui.chipColor();
        CHIP_CYAN = Ui.PINK;
        CHIP_TEXT = Ui.text2Color();
        RAIL_BG = Ui.PANEL;
        PAGE_BG = Ui.BG;
        TERTIARY = Ui.faintColor();
    }
    private final Handler main = new Handler(Looper.getMainLooper());

    private TextView status;
    private Button backBtn;
    private Button[] railBtns = new Button[5];
    private TextView railSourceTv;
    private RecyclerView categoryList;
    private LinearLayout sortRow;
    private HorizontalScrollView sortScroll;
    private Button searchBtn;
    private RecyclerView contentList;
    private CategoryAdapter categoryAdapter;
    private ContentAdapter contentAdapter;

    private String sourceKey = "";
    private String sourceName = "";
    private boolean dedicatedSource = false;
    private List<MovieSort.SortData> categories = new ArrayList<>();
    private int categoryIndex = -1;
    private int page = 1;
    private int pageCount = 1;
    private boolean loadingList = false;
    private int listGeneration = 0;
    // 上一页/分类请求的 VM 必须留句柄：每请求新建 VM 又不取消旧的，
    // 旧请求占着 core 单线程爬虫池排队，新分类只能等它跑完（旧请求堵）。
    private SourceViewModel listVm;
    private Observer<AbsXml> listObserver;
    private String listVmSourceKey = "";
    private Runnable pendingListLoad;
    private boolean listSubmitForce = false;
    private int lastCardPos = -1;
    private boolean openedDetail = false;
    private boolean sortHandled = false;
    private int bannerIndex = 0;
    private boolean bannerFocused = false;
    // 焦点导航代次：用户每按一次方向键递增，延迟重试/刷新恢复发现代次变了
    // 就放弃，不许把焦点从全部排抢回横幅（立即播放又变白、上不去就是它）。
    private int focusNavGen = 0;
    private final java.util.List<Runnable> observerCleanups = new ArrayList<>();
    private volatile boolean destroyed = false;
    private boolean resumed = false;
    private boolean feedWasPlaying = false;
    private final Runnable bannerTick = new Runnable() {
        @Override public void run() {
            if (destroyed || isFinishing() || isDestroyed()) return;
            if (!resumed) { main.postDelayed(this, 12000); return; }
            try {
                // 64：推荐流播放中/搜索·历史覆盖层/站源弹窗开着时停轮播，
                // 不在覆盖层底下换横幅绑图抢主线程（关掉后下一轮自动续）
                boolean covered = feedOpen
                        || (searchOverlay != null
                            && searchOverlay.getVisibility() == View.VISIBLE)
                        || (historyOverlay != null
                            && historyOverlay.getVisibility() == View.VISIBLE)
                        || (sourceDialog != null && sourceDialog.isShowing());
                if (!covered && !bannerFocused && contentAdapter != null && contentAdapter.bannerCount() > 1
                        && contentList != null && !contentList.isComputingLayout()) {
                    bannerIndex = (bannerIndex + 1) % contentAdapter.bannerCount();
                    contentAdapter.notifyItemChanged(0);
                }
            } catch (Throwable ignored) {}
            main.postDelayed(this, 12000);
        }
    };

    // 推荐流播放（本页内，上下刷换剧）
    private FrameLayout feedOverlay;
    private FrameLayout feedStage;
    private ImageView feedBg;
    private SurfaceView feedSurface;
    private ImageView feedCover;
    private TextView feedTitle;
    private TextView feedMeta;
    private TextView feedDesc;
    private TextView feedPeople;
    private Button feedAllBtn;
    private RecyclerView feedEpGrid;
    private FeedEpAdapter feedEpAdapter;
    private Button feedSideFavBtn;
    private Button feedSideEpBtn;
    private Button feedWatchBtn;
    private int feedEpShown = -1;
    private String feedPicShown = null;
    private TextView feedStatus;
    private LinearLayout feedBar;
    private final List<Button> feedBtns = new ArrayList<>();
    private Button feedQualityBtn;
    private Button feedLineBtn;
    private Button feedFavBtn;
    private LinearLayout feedPanel;
    private TextView feedPanelTitle;
    private TextView feedPanelEmpty;
    private RecyclerView feedPanelList;
    private FeedPanelAdapter feedPanelAdapter;
    private ExoPlayer feedPlayer;
    private boolean feedOpen = false;
    private boolean feedBarVisible = false;
    private int feedPanelKind = 0; // 1 选集 2 线路 3 清晰度 4 评论
    private Button feedPanelOpener;
    private int feedPanelOpenerKind = 0;
    private android.app.Dialog sourceDialog; // 18 站源弹窗字段，退页 dismiss
    private final Runnable feedStatusHide = () -> {
        if (feedStatus != null) feedStatus.setVisibility(View.GONE);
    };
    private List<Movie.Video> feedQueue = new ArrayList<>();
    private int feedIndex = -1;
    private Movie.Video feedItem;
    private Movie.Video feedDetail;
    private int feedLine = 0;
    private int feedEp = 0;
    private int feedGen = 0;
    private int feedVideoW = 0;
    private int feedVideoH = 0;
    private long feedResumePos = 0;
    private int pendingResumeLine = -1;
    private int pendingResumeEp = -1;
    private final List<String[]> feedQualities = new ArrayList<>(); // [名称, 地址]
    private final List<Map<String, String>> feedQualityHeaders = new ArrayList<>();
    private int feedQuality = 0;
    // 画质记忆（照上游带画质名走）：换集按名匹配同档，找不到回第一档
    private String preferredFeedQuality = "";
    // 共用解析独立取消令牌：换集/关 feed 只取消自己这一轮
    private PlayResolve.Token feedResolveToken;
    private final List<JSONObject> feedComments = new ArrayList<>();
    private int commentPage = 0;
    private boolean commentHasMore = false;
    private boolean commentLoading = false;
    private String commentError = "";
    // 评论独立代次：换剧/关 feed 作废旧评论线程，旧回包不许清新加载的标志
    private int commentGen = 0;
    private final Runnable hideFeedBar = () -> {
        View f = getCurrentFocus();
        if (f != null && feedBtns.contains(f)) return;
        hideFeedBar();
    };
    private final Runnable feedProgressTick = new Runnable() {
        @Override public void run() {
            if (!feedOpen || destroyed || !resumed) return;
            saveFeedProgress(false);
            main.postDelayed(this, 15000);
        }
    };
    // 源内搜索 / 历史面板
    private FrameLayout searchOverlay;
    private EditText searchInput;
    private Button searchGoBtn;
    private TextView searchStatus;
    private RecyclerView searchList;
    private SimpleRowAdapter searchAdapter;
    private final List<Movie.Video> searchResults = new ArrayList<>();
    private int searchGen = 0;
    private FrameLayout historyOverlay;
    private TextView historyEmpty;
    private RecyclerView historyList;
    private SimpleRowAdapter historyAdapter;
    private final List<JSONObject> historyRows = new ArrayList<>();
    // 收藏回读缓存（A 键 + Room）
    private final Set<String> favIds = new HashSet<>();

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        refreshShortPalette();
        // 进页全路径守卫：任何一步抛异常都落空状态中文提示，不许闪退回主页
        try {
            buildUi();
        } catch (Throwable e) {
            TextView fallback = Ui.text(this, "短剧页打开失败，返回重试。", 18, Ui.TEXT);
            fallback.setGravity(Gravity.CENTER);
            setContentView(fallback);
            return;
        }
        try {
            resolveSource();
        } catch (Throwable e) {
            showEmpty("短剧站源识别失败，返回首页换个接口再试。");
        }
        resumed = true;
        if (!Ui.lite32()) main.postDelayed(bannerTick, 12000); // 轻量档不轮播（同首页）
        if (railBtns[1] != null) railBtns[1].post(() -> {
            try { railBtns[1].requestFocus(); } catch (Throwable ignored) {}
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        main.removeCallbacks(feedProgressTick);
        if (feedOpen) {
            saveFeedProgress(true);
            feedWasPlaying = feedPlayer != null && feedPlayer.isPlaying();
            if (feedWasPlaying) feedPlayer.pause();
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (feedResolveToken != null) feedResolveToken.cancel();
        resumed = false;
        main.removeCallbacks(bannerTick);
        main.removeCallbacks(feedProgressTick);
        main.removeCallbacks(hideFeedBar);
        main.removeCallbacks(feedStatusHide);
        if (pendingListLoad != null) main.removeCallbacks(pendingListLoad);
        if (listVm != null) {
            try { listVm.cancelList(listVmSourceKey); } catch (Throwable ignored) {}
        }
        if (feedPlayer != null) { feedPlayer.release(); feedPlayer = null; }
        // 18/35：站源弹窗退页 dismiss 不泄漏窗口；进度池 shutdown
        // （已排队保存跑完，不 shutdownNow 丢最后进度）；状态提示计时清
        if (sourceDialog != null) {
            try { sourceDialog.dismiss(); } catch (Throwable ignored) {}
            sourceDialog = null;
        }
        main.removeCallbacks(feedStatusHide);
        progressIo.shutdown();
        // observeForever 不摘的话，退页后数据回来还会绑海报/Glide 载图，销毁后载图直接崩
        for (Runnable r : observerCleanups) {
            try { r.run(); } catch (Throwable ignored) {}
        }
        observerCleanups.clear();
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        refreshFavCache();
        // 回前台续播推荐流（只续退后台前在播的），进度 tick 一并恢复
        if (feedOpen) {
            main.removeCallbacks(feedProgressTick);
            main.postDelayed(feedProgressTick, 15000);
            if (feedWasPlaying && feedPlayer != null && !feedPlayer.isPlaying())
                feedPlayer.play();
        }
        feedWasPlaying = false;
        if (openedDetail) {
            openedDetail = false;
            if (lastCardPos >= 0) {
                final long keyAtResume = keySeq;
                contentList.post(() -> {
                    if (keySeq == keyAtResume) focusCard(lastCardPos);
                });
            }
        }
    }

    // ------------------------------------------------------------ 界面
    // Koh 2026-12-26 晚：不要左侧导航栏，导航放上边，内容全屏宽。
    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(PAGE_BG);
        root.addView(buildTopNav(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout pageCol = new LinearLayout(this);
        pageCol.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, 28);
        pageCol.setPadding(pad, Ui.dp(this, 8), pad, 0);

        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        chipRow.setGravity(Gravity.CENTER_VERTICAL);
        categoryList = new RecyclerView(this);
        categoryList.setLayoutManager(new LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false));
        // 容器本身不抢焦，焦点只落胶囊子项；不许焦点停在列表容器上方向键没反应
        categoryList.setFocusable(false);
        categoryList.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        Ui.tune(categoryList);
        categoryList.setClipToPadding(false);
        categoryList.setPadding(0, Ui.dp(this, 2), Ui.dp(this, 4), Ui.dp(this, 2));
        categoryAdapter = new CategoryAdapter();
        categoryList.setAdapter(categoryAdapter);
        // 分类行横滚：占满剩余宽，胶囊固定测宽（见 dramaChip），滚出屏的裁掉不挤压
        chipRow.addView(categoryList, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sortRow = new LinearLayout(this);
        sortRow.setOrientation(LinearLayout.HORIZONTAL);
        // 排序行限宽横滚：胶囊多了只在自己限宽里滚，不许把左边
        // 分类行挤没（旧版 sortRow WRAP_CONTENT 先测宽，分类 weight
        // 只能分到剩下的，排序一多分类就没了）。宽度在
        // resizeSortScroll 按胶囊总宽钳到上限。
        sortScroll = new HorizontalScrollView(this);
        sortScroll.setHorizontalScrollBarEnabled(false);
        sortScroll.setFocusable(false);
        sortScroll.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        sortScroll.addView(sortRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams sortLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT);
        sortLp.leftMargin = Ui.dp(this, 16);
        chipRow.addView(sortScroll, sortLp);
        pageCol.addView(chipRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        status = Ui.text(this, "正在找短剧站源…", 15, Ui.MUTED);
        status.setSingleLine(true);
        status.setEllipsize(TextUtils.TruncateAt.END);
        status.setGravity(Gravity.CENTER_VERTICAL);
        // 状态行定高常驻：空时只隐形不收高，加载提示出现/消失
        // 横幅与卡片不上下跳（旧版空时 GONE，提示一出整页下顶）。
        status.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                status.setVisibility(e == null || e.length() == 0
                        ? View.INVISIBLE : View.VISIBLE);
            }
        });
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 24));
        stlp.topMargin = Ui.dp(this, 8);
        pageCol.addView(status, stlp);
        backBtn = Ui.capsule(this, "返回");
        backBtn.setVisibility(View.GONE);
        backBtn.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        backLp.topMargin = Ui.dp(this, 12);
        pageCol.addView(backBtn, backLp);

        contentList = new RecyclerView(this);
        GridLayoutManager glm = new GridLayoutManager(this, COLUMNS);
        glm.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            @Override public int getSpanSize(int pos) {
                return contentAdapter.isFullSpan(pos) ? COLUMNS : 1;
            }
        });
        contentList.setLayoutManager(glm);
        contentList.setFocusable(false);
        contentList.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        Ui.tune(contentList);
        contentList.setHasFixedSize(true);
        contentAdapter = new ContentAdapter();
        contentList.setAdapter(contentAdapter);
        contentList.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                if (dy <= 0 || loadingList || page >= pageCount) return;
                GridLayoutManager lm = (GridLayoutManager) rv.getLayoutManager();
                if (lm != null && lm.findLastVisibleItemPosition()
                        >= contentAdapter.getItemCount() - COLUMNS * 2) {
                    loadPage(page + 1, false);
                }
            }
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        clp.topMargin = Ui.dp(this, 6);
        pageCol.addView(contentList, clp);
        root.addView(pageCol, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        FrameLayout frame = new FrameLayout(this);
        frame.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        buildFeedOverlay(frame);
        buildSearchOverlay(frame);
        buildHistoryOverlay(frame);
        setContentView(frame);
    }

    /** 顶导航：推荐/剧场/换源（渐变）+当前源名/历史/首页，右端搜索圆钮。 */
    private View buildTopNav() {
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        nav.setBackgroundColor(RAIL_BG);
        nav.setPadding(Ui.dp(this, 28), Ui.dp(this, 12), Ui.dp(this, 28), Ui.dp(this, 10));
        String[] names = {"▶ 推荐", "▦ 剧场", "⇄ 换源", "◷ 历史", "⌂ 首页"};
        for (int i = 0; i < 5; i++) {
            final int idx = i;
            Button b = new Button(this);
            b.setText(names[i]);
            b.setAllCaps(false);
            b.setSingleLine(true);
            b.setTextSize(Ui.sp(this, 15));
            boolean selected = i == 1;
            b.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            b.setStateListAnimator(null);
            b.setElevation(0);
            b.setMinWidth(0);
            b.setMinHeight(0);
            b.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), 0);
            if (i == 2) {
                b.setTextColor(Color.WHITE);
                StateListDrawable s = new StateListDrawable();
                GradientDrawable gf = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                        Ui.brandGradient());
                gf.setCornerRadius(Ui.dp(this, 999));
                gf.setStroke(Ui.dp(this, 2), Ui.focusColor());
                GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                        Ui.brandGradient());
                g.setCornerRadius(Ui.dp(this, 999));
                s.addState(new int[]{android.R.attr.state_focused}, gf);
                s.addState(new int[]{}, g);
                b.setBackground(s);
            } else {
                b.setTextColor(new ColorStateList(
                        new int[][]{{android.R.attr.state_focused}, {}},
                        new int[]{DARK_TEXT, selected ? DARK_TEXT : CHIP_TEXT}));
                StateListDrawable s = new StateListDrawable();
                s.addState(new int[]{android.R.attr.state_focused},
                        round(Ui.focusColor(), Ui.focusColor(), Ui.dp(this, 2), 999));
                s.addState(new int[]{}, round(selected ? CHIP_CYAN : CHIP_FILL, 0, 0, 999));
                b.setBackground(s);
            }
            b.setOnClickListener(v -> onRail(idx));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 44));
            if (i > 0) lp.leftMargin = Ui.dp(this, 10);
            nav.addView(b, lp);
            railBtns[i] = b;
            if (i == 2) {
                railSourceTv = Ui.text(this, "换源", 12.5f, Ui.MUTED);
                railSourceTv.setSingleLine(true);
                railSourceTv.setEllipsize(TextUtils.TruncateAt.END);
                railSourceTv.setMaxWidth(Ui.dp(this, 160));
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                slp.leftMargin = Ui.dp(this, 8);
                nav.addView(railSourceTv, slp);
            }
        }
        View spacer = new View(this);
        nav.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        searchBtn = new Button(this);
        searchBtn.setText("搜");
        searchBtn.setTextSize(Ui.sp(this, 15));
        searchBtn.setTextColor(new ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}},
                new int[]{DARK_TEXT, Color.WHITE}));
        StateListDrawable searchBg = new StateListDrawable();
        searchBg.addState(new int[]{android.R.attr.state_focused}, round(Ui.focusColor(), Ui.focusColor(), Ui.dp(this, 2), 999));
        searchBg.addState(new int[]{}, round(CHIP_FILL, 0, 0, 999));
        searchBtn.setBackground(searchBg);
        searchBtn.setStateListAnimator(null);
        searchBtn.setElevation(0);
        searchBtn.setMinWidth(0);
        searchBtn.setMinHeight(0);
        searchBtn.setPadding(0, 0, 0, 0);
        searchBtn.setContentDescription("搜索短剧");
        searchBtn.setOnClickListener(v -> openSourceSearch());
        nav.addView(searchBtn, new LinearLayout.LayoutParams(Ui.dp(this, 42), Ui.dp(this, 42)));
        return nav;
    }

    private void onRail(int idx) {
        switch (idx) {
            case 0: // 推荐：进推荐流，上下刷换剧
                if (contentAdapter.bannerCount() > 0) openItem(contentAdapter.bannerItem(0), true);
                else Toast.makeText(this, "暂无推荐内容", Toast.LENGTH_SHORT).show();
                break;
            case 1:
                break;
            case 2:
                showSourcePanel();
                break;
            case 3:
                openDramaHistory();
                break;
            case 4:
                finish();
                break;
        }
    }

    private void showSourcePanel() {
        if (!resumed || isFinishing() || isDestroyed()) return; // 18
        List<SourceBean> list = ApiConfig.get().getSourceBeanList();
        if (list == null || list.isEmpty()) {
            Toast.makeText(this, "还没加载接口", Toast.LENGTH_SHORT).show();
            return;
        }
        List<String> labels = new ArrayList<>();
        int selected = -1;
        // 换源只列自动归类好的短剧源，没归类的去掉不显示，
        // 不再把接口全部站源都放进来选；默认仍是当前短剧源。
        final List<SourceBean> filtered = new ArrayList<>();
        for (SourceBean b : list) {
            if (b == null || TextUtils.isEmpty(b.getKey())
                    || TextUtils.isEmpty(b.getName())) continue;
            if (isAutoShortDramaSource(b)) filtered.add(b);
        }
        list = filtered;
        if (list.isEmpty()) {
            Toast.makeText(this, "还没有自动归类的短剧源",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            SourceBean bean = list.get(i);
            labels.add(bean.getName());
            if (bean.getKey().equals(sourceKey)) selected = i;
        }
        android.app.Dialog dialog = new android.app.Dialog(this);
        sourceDialog = dialog;
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.argb(170, 0, 0, 0));
        panel.setPadding(Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 24));
        TextView title = Ui.text(this, "选择短剧站源", 20, Ui.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        panel.addView(title);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        LinearLayout listCol = new LinearLayout(this);
        listCol.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listCol);
        float density = getResources().getDisplayMetrics().density;
        int screenDp = density > 0
                ? (int) (Ui.realMetrics(this).heightPixels / density) : 720;
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 228),
                Ui.dp(this, Math.max(240, Math.min(420, screenDp - 160))));
        scrollLp.topMargin = Ui.dp(this, 16);
        panel.addView(scroll, scrollLp);
        Button focusBtn = null;
        for (int i = 0; i < labels.size(); i++) {
            final int pos = i;
            Button chip = Ui.capsule(this, (pos == selected ? "● " : "") + labels.get(pos));
            chip.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            chip.setSingleLine(true);
            chip.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = Ui.dp(this, 8);
            chip.setOnClickListener(v -> {
                dialog.dismiss();
                if (pos < 0 || pos >= filtered.size()) return;
                SourceBean bean = filtered.get(pos);
                dedicatedSource = true;
                sourceKey = bean.getKey();
                // 换源落盘（照 A scoped selected），下次进页直接用这个源
                try {
                    Hawk.put(Prefs.shortDramaScoped("selected"), sourceKey);
                } catch (Throwable ignored) {}
                sourceName = bean.getName() == null ? "" : bean.getName();
                railSourceTv.setText(sourceName.isEmpty() ? "换源" : sourceName);
                sortHandled = false;
                categories = new ArrayList<>();
                categoryIndex = -1;
                bannerIndex = 0;
                contentAdapter.setItems(new ArrayList<>());
                loadSort();
                railBtns[2].requestFocus();
            });
            listCol.addView(chip, lp);
            if (pos == selected) focusBtn = chip;
        }
        dialog.setContentView(panel);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        }
        dialog.setOnDismissListener(d -> {
            if (sourceDialog == dialog) sourceDialog = null;
            // 18：退页/不在前台不抢焦；焦点已在别处有效位置不拽回
            if (!resumed || isFinishing() || isDestroyed()) return;
            View cur = getCurrentFocus();
            if (cur == null || !cur.isShown() || cur == railBtns[2])
                railBtns[2].requestFocus();
        });
        if (isFinishing() || isDestroyed()) return;
        try {
            dialog.show();
        } catch (Throwable e) {
            return;
        }
        if (focusBtn != null) focusBtn.requestFocus();
    }

    private GradientDrawable round(int fill, int stroke, int strokeW, float radiusDp) {
        GradientDrawable d = (fill == Ui.focusColor() || stroke == Ui.focusColor())
                ? Ui.focusDrawable() : new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(Ui.dp(this, radiusDp));
        if (strokeW > 0) d.setStroke(strokeW, stroke);
        return d;
    }

    /** 现版胶囊：分类选中青底、排序选中白底、聚焦白底深字+青边。 */
    private Button dramaChip(String text, boolean selected, boolean sort) {
        Button b = new Button(this);
        applyChip(b, text, selected, sort);
        return b;
    }

    /** 胶囊样式原地刷（分类行复用同一颗按钮，刷新不重建、不毁焦点）。 */
    private void applyChip(Button b, String text, boolean selected, boolean sort) {
        // 35：空名分类不留可聚焦空胶囊，给中文兜底名
        if (text == null || text.trim().isEmpty())
            text = sort ? "默认" : "未命名分类";
        b.setFocusable(true);
        b.setFocusableInTouchMode(true);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(Ui.sp(this, 15));
        b.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        b.setTextColor(new ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}},
                new int[]{DARK_TEXT, selected ? DARK_TEXT : CHIP_TEXT}));
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused},
                round(Ui.focusColor(), Ui.focusColor(), Ui.dp(this, 2), 999));
        s.addState(new int[]{}, round(selected ? (sort ? Color.WHITE : CHIP_CYAN) : CHIP_FILL, 0, 0, 999));
        b.setBackground(s);
        b.setStateListAnimator(null);
        b.setElevation(0);
        b.setMinHeight(0);
        b.setSingleLine(true);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 20), Ui.dp(this, 8));
        // 固定测宽：横滚行里最后一个胶囊被剩余宽挤成竖排（真机「恐怖」）就是没定宽，
        // 按文字实测+左右内边距定最小宽，装不下就滚出屏裁掉，绝不挤压换行
        int textW = (int) Math.ceil(b.getPaint().measureText(text == null ? "" : text));
        b.setMinWidth(textW + Ui.dp(this, 40));
    }

    // ------------------------------------------------------------ 站源与分类
    private void resolveSource() {
        List<SourceBean> list;
        try {
            list = ApiConfig.get().getSourceBeanList();
        } catch (Throwable e) {
            showEmpty("接口还没加载好，先回首页等加载完再进短剧。");
            return;
        }
        if (list == null || list.isEmpty()) {
            showEmpty("还没加载接口，先去设置填接口地址。");
            return;
        }
        SourceBean found = null;
        String selected = "";
        try { selected = Prefs.str(Prefs.shortDramaScoped("selected"), ""); }
        catch (Throwable ignored) {}
        if (!selected.isEmpty()) {
            for (SourceBean bean : list) {
                // 旧版换源选过的未自动归类源不再默认沿用
                if (bean != null && selected.equals(bean.getKey())
                        && !TextUtils.isEmpty(bean.getName())
                        && isAutoShortDramaSource(bean)) { found = bean; break; }
            }
        }
        for (SourceBean bean : list) {
            if (found != null) break;
            // 名字为空的站源 core getSort 里 getName().length() 会空指针，直接跳过
            if (bean == null || TextUtils.isEmpty(bean.getKey())
                    || TextUtils.isEmpty(bean.getName())) continue;
            if (isAutoShortDramaSource(bean)) { found = bean; break; }
        }
        if (found != null) {
            dedicatedSource = true;
            sourceKey = found.getKey();
            sourceName = found.getName() == null ? "" : found.getName();
        } else {
            SourceBean home = ApiConfig.get().getHomeSourceBean();
            if (home == null || TextUtils.isEmpty(home.getKey())
                    || TextUtils.isEmpty(home.getName())) {
                showEmpty("接口里没有短剧站源");
                return;
            }
            dedicatedSource = false;
            sourceKey = home.getKey();
            sourceName = home.getName() == null ? "" : home.getName();
        }
        railSourceTv.setText(sourceName.isEmpty() ? "换源" : sourceName);
        loadSort();
    }

    private boolean isAutoShortDramaSource(SourceBean bean) {
        // 自动归类：名/key/category/genre 含短剧（与设置页 autoShort 同口径）
        return containsShort(bean.getName()) || containsShort(bean.getKey())
                || containsShort(bean.getCategory()) || containsShort(bean.getGenre());
    }

    private boolean isShortDramaSource(SourceBean bean) {
        if (isAutoShortDramaSource(bean)) return true;
        try { return Prefs.shortDramaManualKeys().contains(bean.getKey()); }
        catch (Throwable e) { return false; }
    }

    private boolean containsShort(String s) {
        if (TextUtils.isEmpty(s)) return false;
        return s.contains("短剧") || s.toLowerCase(Locale.ROOT).contains("shortdrama");
    }

    private void showEmpty(String msg) {
        status.setText(msg);
        backBtn.setVisibility(View.VISIBLE);
    }

    /** 空状态返回钮只在空/失败时露：分类或列表一旦加载成功就
     *  收起，不许成功后还占一行压着横幅（旧版只 show 不 hide，
     *  换源重试成功后返回钮一直留着）。焦点正停在它上面时
     *  先把焦点交回内容/顶导航，不留无焦点死区。 */
    private void hideEmptyBackBtn() {
        if (backBtn == null || backBtn.getVisibility() != View.VISIBLE) return;
        boolean hadFocus = backBtn.isFocused();
        backBtn.setVisibility(View.GONE);
        if (hadFocus && contentList != null) {
            contentList.post(() -> {
                if (contentAdapter != null && contentAdapter.bannerCount() > 0) {
                    focusAdapterPos(0);
                } else if (railBtns[1] != null) {
                    railBtns[1].requestFocus();
                }
            });
        }
    }

    private void loadSort() {
        status.setText("正在加载分类…");
        if (TextUtils.isEmpty(sourceKey)) {
            showEmpty("接口里没有短剧站源");
            return;
        }
        SourceViewModel sortVm = new SourceViewModel();
        Observer<AbsSortXml> observer = data -> {
          try {
            if (isFinishing() || isDestroyed()) return;
            if (data == null || sourceKey == null || !sourceKey.equals(data.sourceKey)) return;
            if (sortHandled) return;
            List<MovieSort.SortData> all = new ArrayList<>();
            if (data.classes != null && data.classes.sortList != null) all.addAll(data.classes.sortList);
            categories = new ArrayList<>();
            for (MovieSort.SortData s : all) {
                if (s == null) continue;
                if (dedicatedSource || (s.name != null && s.name.contains("短剧"))) {
                    categories.add(s);
                }
            }
            // 先定当前分类再刷新，否则第一颗「全部」绑出来不是选中青底
            categoryIndex = categories.isEmpty() ? -1 : 0;
            categoryAdapter.notifyDataSetChanged();
            if (categories.isEmpty()) {
                showEmpty(dedicatedSource
                        ? (data.requestFailed ? "短剧分类加载失败，返回重试" : "这个短剧站源没有分类")
                        : "接口里没有短剧站源");
                return;
            }
            sortHandled = true;
            buildSortRow();
            if (dedicatedSource) {
                List<Movie.Video> home = data.videoList != null ? data.videoList
                        : (data.list != null ? data.list.videoList : null);
                if (home != null && !home.isEmpty()) {
                    contentAdapter.setItems(home);
                    status.setText("");
                    hideEmptyBackBtn();
                }
            }
            loadCurrentCategory();
          } catch (Throwable e) {
            if (!isFinishing() && !isDestroyed()) showEmpty("短剧分类加载失败，返回重试");
          }
        };
        sortVm.sortResult.observeForever(observer);
        observerCleanups.add(() -> sortVm.sortResult.removeObserver(observer));
        try {
            sortVm.getSort(sourceKey);
        } catch (Throwable e) {
            showEmpty("短剧分类加载失败，返回重试");
        }
    }

    /** 第一组筛选作排序胶囊平铺（照现版），其余组暂不展示。 */
    private void buildSortRow() {
      try { buildSortRowInner(); } catch (Throwable ignored) {}
    }

    private void buildSortRowInner() {
        // 焦点在排序行时重建会毁焦点掉回顶导航，记住第几颗、建完落回去
        View cur = getCurrentFocus();
        int focusIdx = cur != null && isDescendant(sortRow, cur)
                ? sortRow.indexOfChild(cur) : -1;
        sortRow.removeAllViews();
        if (categoryIndex < 0 || categoryIndex >= categories.size()) {
            resizeSortScroll();
            return;
        }
        MovieSort.SortData sort = categories.get(categoryIndex);
        if (sort.filters == null || sort.filters.isEmpty()) {
            resizeSortScroll();
            return;
        }
        MovieSort.SortFilter filter = sort.filters.get(0);
        if (filter.values == null || filter.values.isEmpty()) {
            resizeSortScroll();
            return;
        }
        String current = sort.filterSelect == null ? null : sort.filterSelect.get(filter.key);
        for (java.util.Map.Entry<String, String> e : filter.values.entrySet()) {
            // 35：排序 key 为空跳过，不建空胶囊占焦点位
            if (e.getKey() == null || e.getKey().trim().isEmpty()) continue;
            Button chip = dramaChip(e.getKey(), e.getValue() != null && e.getValue().equals(current), true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (sortRow.getChildCount() > 0) lp.leftMargin = Ui.dp(this, 10);
            chip.setOnFocusChangeListener((v, has) -> {
                if (has) scrollSortChipIntoView(v);
            });
            chip.setOnClickListener(v -> {
                if (sort.filterSelect == null) sort.filterSelect = new java.util.HashMap<>();
                if (e.getValue() != null
                        && !e.getValue().equals(sort.filterSelect.get(filter.key))) {
                    sort.filterSelect.put(filter.key, e.getValue());
                    buildSortRow();
                    loadCurrentCategory();
                }
            });
            sortRow.addView(chip, lp);
        }
        resizeSortScroll();
        if (focusIdx >= 0 && sortRow.getChildCount() > 0) {
            focusSortChip(Math.min(focusIdx, sortRow.getChildCount() - 1));
        } else if (sortScroll != null) {
            sortScroll.scrollTo(0, 0);
        }
    }

    /** 排序行宽度 = 胶囊总宽钳到上限（不超过整行 2/5），
     *  分类行永远留得下；没胶囊时整行收起不占宽。 */
    private void resizeSortScroll() {
        if (sortScroll == null || sortRow == null) return;
        int total = 0;
        int unspecified = View.MeasureSpec.makeMeasureSpec(
                0, View.MeasureSpec.UNSPECIFIED);
        for (int i = 0; i < sortRow.getChildCount(); i++) {
            View chip = sortRow.getChildAt(i);
            chip.measure(unspecified, unspecified);
            total += chip.getMeasuredWidth();
            if (chip.getLayoutParams() instanceof LinearLayout.LayoutParams)
                total += ((LinearLayout.LayoutParams) chip.getLayoutParams()).leftMargin;
        }
        int cap = Ui.dp(this, 440);
        Object parent = sortScroll.getParent();
        if (parent instanceof View && ((View) parent).getWidth() > 0)
            cap = Math.min(cap, ((View) parent).getWidth() * 2 / 5);
        sortScroll.setVisibility(total > 0 ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams lp =
                (LinearLayout.LayoutParams) sortScroll.getLayoutParams();
        int w = Math.min(total, cap);
        if (lp.width != w) {
            lp.width = w;
            sortScroll.setLayoutParams(lp);
        }
    }

    /** 排序胶囊落焦先滚进屏：屏外胶囊先把横滚挪到它整颗可见，
     *  再落焦（焦点监听兜底，任何路径落进来都滚）。 */
    private void scrollSortChipIntoView(View chip) {
        if (sortScroll == null || chip == null) return;
        Runnable scroll = () -> {
            int viewW = sortScroll.getWidth();
            if (viewW <= 0 || chip.getWidth() <= 0) return;
            int cur = sortScroll.getScrollX();
            int target = cur;
            if (chip.getLeft() < cur)
                target = Math.max(0, chip.getLeft() - Ui.dp(this, 4));
            else if (chip.getRight() > cur + viewW)
                target = chip.getRight() - viewW + Ui.dp(this, 4);
            if (target != cur) sortScroll.scrollTo(target, 0);
        };
        scroll.run();
        sortScroll.post(scroll);
        sortScroll.postDelayed(scroll, 50);
    }

    private void focusSortChip(int idx) {
        if (idx < 0 || idx >= sortRow.getChildCount()) return;
        View chip = sortRow.getChildAt(idx);
        scrollSortChipIntoView(chip);
        chip.requestFocus();
    }

    private void loadCurrentCategory() {
        if (categoryIndex < 0 || categoryIndex >= categories.size()) return;
        page = 1; pageCount = 1;
        bannerIndex = 0;
        loadPage(1, true);
    }

    private void loadPage(int targetPage, boolean replace) {
        if (categoryIndex < 0 || categoryIndex >= categories.size()) {
            listSubmitForce = false;
            return;
        }
        if (!replace && loadingList) return;
        final MovieSort.SortData sort = categories.get(categoryIndex);
        if (replace && loadingList && !listSubmitForce) {
            // 忙时连切分类/筛选：旧请求已占 core 单线程池且取消不掉排队中的
            // 爬虫任务（getList 该重载没登记 Future），再逐个提交只会排长队。
            // 先取消旧 VM（HTTP 型真取消）并作废其回包，250ms 内连切只合并
            // 提交最后一次；空闲时不走这里，首载/单切不加延迟。
            ++listGeneration;
            if (listVm != null) {
                try { listVm.cancelList(listVmSourceKey); } catch (Throwable ignored) {}
            }
            status.setText("正在加载「" + sort.name + "」…");
            if (pendingListLoad != null) main.removeCallbacks(pendingListLoad);
            pendingListLoad = () -> {
                pendingListLoad = null;
                listSubmitForce = true;
                loadPage(1, true);
            };
            main.postDelayed(pendingListLoad, 250);
            return;
        }
        listSubmitForce = false;
        if (pendingListLoad != null) {
            main.removeCallbacks(pendingListLoad);
            pendingListLoad = null;
        }
        loadingList = true;
        final int gen = ++listGeneration;
        if (replace) status.setText("正在加载「" + sort.name + "」…");
        if (listVm != null) {
            try { listVm.cancelList(listVmSourceKey); } catch (Throwable ignored) {}
        }
        // 35：换 VM 前摘旧观察者，清理表不再只增到销毁才摘
        if (listVm != null && listObserver != null) {
            try { listVm.listResult.removeObserver(listObserver); }
            catch (Throwable ignored) {}
        }
        final SourceViewModel vm = new SourceViewModel();
        listVm = vm;
        listVmSourceKey = sourceKey;
        Observer<AbsXml> observer = data -> {
          try {
            if (isFinishing() || isDestroyed()) return;
            if (gen != listGeneration) return;
            loadingList = false;
            if (data == null || data.movie == null || data.movie.videoList == null
                    || data.movie.videoList.isEmpty()) {
                if (replace) {
                    contentAdapter.setItems(new ArrayList<>());
                    status.setText("「" + sort.name + "」加载失败或为空，换个分类试试");
                } else {
                    pageCount = page;
                }
                return;
            }
            page = Math.max(1, data.movie.page);
            pageCount = data.movie.pagecount > page ? data.movie.pagecount : page + 1;
            if (replace) contentAdapter.setItems(data.movie.videoList);
            else contentAdapter.appendItems(data.movie.videoList);
            status.setText("");
            hideEmptyBackBtn();
          } catch (Throwable e) {
            loadingList = false;
            if (replace && !isFinishing() && !isDestroyed()) status.setText("加载失败，换个分类试试");
          }
        };
        listObserver = observer;
        vm.listResult.observeForever(observer);
        observerCleanups.add(() -> vm.listResult.removeObserver(observer));
        try {
            vm.getList(sourceKey, sort.id, targetPage, sort.filterSelect);
        } catch (Throwable e) {
            loadingList = false;
            if (replace) status.setText("加载失败，换个分类试试");
        }
    }

    private void openItem(Movie.Video v, boolean dramaMode) {
        if (v == null || TextUtils.isEmpty(v.id)) {
            Toast.makeText(this, "这一部没有可播放的编号", Toast.LENGTH_SHORT).show();
            return;
        }
        if (dramaMode) {
            // 推荐流：队列=当前列表，上下刷换剧
            List<Movie.Video> items = contentAdapter.itemsSnapshot();
            int idx = -1;
            for (int i = 0; i < items.size(); i++) {
                Movie.Video it = items.get(i);
                if (it != null && v.id.equals(it.id)
                        && TextUtils.equals(
                                TextUtils.isEmpty(it.sourceKey) ? sourceKey : it.sourceKey,
                                TextUtils.isEmpty(v.sourceKey) ? sourceKey : v.sourceKey)) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) {
                items = new ArrayList<>();
                items.add(v);
                idx = 0;
            }
            openFeed(items, idx, -1, -1, 0);
            return;
        }
        openedDetail = true;
        Intent intent = new Intent(this, DetailActivity.class);
        intent.putExtra("sourceKey", TextUtils.isEmpty(v.sourceKey) ? sourceKey : v.sourceKey);
        intent.putExtra("vodId", v.id);
        intent.putExtra("name", v.name);
        intent.putExtra("pic", v.pic);
        intent.putExtra("drama", dramaMode);
        startActivity(intent);
    }

    // ------------------------------------------------------------ 焦点
    private int cachedCardWidth = -1;
    private int cachedCardScreen = -1;

    private int cardWidth() {
        // 绑卡热路径：旧写法每张卡两次 realMetrics 查 WindowManager，缓存按屏宽
        int screen = Ui.realMetrics(this).widthPixels;
        if (cachedCardWidth > 0 && cachedCardScreen == screen) return cachedCardWidth;
        int content = screen - Ui.dp(this, 56); // 顶导航后内容全屏宽，只剩左右 28 边距
        cachedCardScreen = screen;
        cachedCardWidth = Math.max(Ui.dp(this, 40),
                (content - Ui.dp(this, 12) * (COLUMNS - 1)) / COLUMNS);
        return cachedCardWidth;
    }
    private int cardHeight() { return Math.max(Ui.dp(this, 56), (int) (cardWidth() / 0.72f)); }

    private void focusAdapterPos(int pos) {
        final int gen = focusNavGen;
        RecyclerView.ViewHolder vh = contentList.findViewHolderForAdapterPosition(pos);
        if (vh != null && vh.itemView.getWidth() > 0 && focusBannerPlay(vh.itemView)) return;
        contentList.scrollToPosition(pos);
        contentList.post(() -> {
            if (gen != focusNavGen) return;
            RecyclerView.ViewHolder v2 = contentList.findViewHolderForAdapterPosition(pos);
            if (v2 != null && focusBannerPlay(v2.itemView)) return;
            // 还没挂上/布局没完再等一帧重试，不许一次失败就原地不动像没反应
            contentList.postDelayed(() -> {
                if (gen != focusNavGen) return;
                RecyclerView.ViewHolder v3 = contentList.findViewHolderForAdapterPosition(pos);
                if (v3 != null && focusBannerPlay(v3.itemView)) return;
                if (pos == 0 && contentAdapter.cardCount() > 0) {
                    // 横幅落点没挂上就退到第一张海报
                    focusCard(0);
                } else if (pos != 0 && contentAdapter.bannerCount() > 0) {
                    focusAdapterPos(0);
                }
            }, 120);
        });
    }

    private boolean focusBannerPlay(View banner) {
        Object tag = banner.getTag();
        View target = banner;
        if (tag instanceof Object[] && ((Object[]) tag).length > 6
                && ((Object[]) tag)[6] instanceof View) {
            target = (View) ((Object[]) tag)[6];
        }
        // requestFocus 返回 true 不算数，真落到目标上才算（回收行会假成功）
        return target.requestFocus() && getCurrentFocus() == target;
    }

    private void focusCard(int cardPos) {
        int pos = contentAdapter.adapterPosOfCard(cardPos);
        if (pos >= 0) focusAdapterPos(pos);
    }

    // 分类落焦失败的退路按按键方向定，绝不反向弹回：
    // 上键来（回分类行）失败退顶导航；下键来（顶部往下）失败直接进内容区，
    // 旧版一律退顶导航，顶部下键落不上分类就弹回剧场，看着像下不来；
    // 左右来失败原地不动。
    private static final int CAT_FALLBACK_STAY = 0;
    private static final int CAT_FALLBACK_RAIL = 1;
    private static final int CAT_FALLBACK_CONTENT = 2;

    private void focusCategory(int pos) { focusCategory(pos, CAT_FALLBACK_RAIL); }

    private boolean tryFocusCategory(int pos) {
        RecyclerView.ViewHolder vh = categoryList.findViewHolderForAdapterPosition(pos);
        return vh != null && vh.itemView.getWidth() > 0
                && vh.itemView.requestFocus()
                && getCurrentFocus() == vh.itemView;
    }

    private void focusCategory(int pos, int fallback) {
        final int gen = focusNavGen;
        if (pos < 0 || pos >= categories.size()) {
            if (fallback == CAT_FALLBACK_CONTENT) focusContentStart();
            else if (fallback == CAT_FALLBACK_RAIL) railBtns[1].requestFocus();
            return;
        }
        if (tryFocusCategory(pos)) return;
        categoryList.scrollToPosition(pos);
        categoryList.post(() -> {
            if (gen != focusNavGen) return;
            if (tryFocusCategory(pos)) return;
            categoryList.postDelayed(() -> {
                if (gen != focusNavGen) return;
                if (tryFocusCategory(pos)) return;
                categoryList.postDelayed(() -> {
                    if (gen != focusNavGen) return;
                    if (tryFocusCategory(pos)) return;
                    if (fallback == CAT_FALLBACK_CONTENT) focusContentStart();
                    else if (fallback == CAT_FALLBACK_RAIL) railBtns[1].requestFocus();
                }, 160);
            }, 80);
        });
    }

    /** 焦点进内容区：有横幅落横幅播放钮，否则落第一张海报；都没有不动。 */
    private void focusContentStart() {
        if (contentAdapter.bannerCount() > 0) focusAdapterPos(0);
        else if (contentAdapter.cardCount() > 0) focusCard(0);
    }

    private int focusedPos(RecyclerView rv, View cur) {
        View v = cur;
        while (v != null && v.getParent() != rv) {
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        return v == null ? -1 : rv.getChildAdapterPosition(v);
    }

    private boolean isDescendant(View root, View cur) {
        View v = cur;
        while (v != null) {
            if (v == root) return true;
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        return false;
    }

    @Override
    public void onBackPressed() {
        if (feedOpen) {
            if (feedPanelKind != 0) closeFeedPanel();
            else if (feedBarVisible) hideFeedBar();
            else if (isFeedSideFocus(getCurrentFocus())) feedOverlay.requestFocus();
            else closeFeed();
            return;
        }
        if (searchOverlay != null && searchOverlay.getVisibility() == View.VISIBLE) {
            closeSourceSearch();
            return;
        }
        if (historyOverlay != null && historyOverlay.getVisibility() == View.VISIBLE) {
            closeDramaHistory();
            return;
        }
        View cur = getCurrentFocus();
        boolean onNav = cur == searchBtn;
        for (Button b : railBtns) if (cur == b) onNav = true;
        if (!onNav) {
            // 焦点不在顶导航先回顶导航「剧场」，再返回才退出。
            railBtns[1].requestFocus();
            return;
        }
        super.onBackPressed();
    }

    private boolean dispatchFeedKey(int code, View f, KeyEvent e) {
        boolean center = code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER;
        // 抽屉面板（选集全量/线路/清晰度/评论）：上下逐行滚，左/返回关闭回打开钮
        if (feedPanelKind != 0) {
            int pos = f == null ? -1 : feedPanelList.getChildAdapterPosition(f);
            switch (code) {
                case KeyEvent.KEYCODE_BACK:
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    closeFeedPanel();
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (pos > 0) focusSimpleRow(feedPanelList, pos - 1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (pos >= 0 && pos + 1 < feedPanelAdapter.getItemCount()) {
                        focusSimpleRow(feedPanelList, pos + 1);
                    } else if (feedPanelKind == 4 && pos >= 0
                            && pos >= feedComments.size() - 1
                            && commentHasMore && !commentLoading) {
                        loadFeedComments(false);
                    }
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    return true;
                default:
                    if (center) return super.dispatchKeyEvent(e);
                    return true;
            }
        }
        // 菜单底栏
        if (feedBarVisible && f != null && feedBtns.contains(f)) {
            int idx = feedBtns.indexOf(f);
            switch (code) {
                case KeyEvent.KEYCODE_BACK:
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    hideFeedBar();
                    feedOverlay.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (idx > 0) feedBtns.get(idx - 1).requestFocus();
                    showFeedBar(false);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (idx + 1 < feedBtns.size()) feedBtns.get(idx + 1).requestFocus();
                    showFeedBar(false);
                    return true;
                default:
                    if (center) return super.dispatchKeyEvent(e);
                    showFeedBar(false);
                    return true;
            }
        }
        // 频道键/媒体键：面板焦点时也能换剧/暂停
        if (code == KeyEvent.KEYCODE_CHANNEL_UP) { switchFeedDrama(-1); return true; }
        if (code == KeyEvent.KEYCODE_CHANNEL_DOWN) { switchFeedDrama(1); return true; }
        if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || code == KeyEvent.KEYCODE_MEDIA_PLAY
                || code == KeyEvent.KEYCODE_MEDIA_PAUSE) {
            if (feedPlayer != null) {
                if (feedPlayer.isPlaying()) feedPlayer.pause();
                else feedPlayer.play();
            }
            return true;
        }
        if (code == KeyEvent.KEYCODE_MENU) { showFeedBar(true); return true; }

        // 右面板焦点链：圆格 ↔ 全部/收藏/选集/看全集，左键回舞台，确认真生效
        int epPos = f == null ? -1 : feedEpGrid.getChildAdapterPosition(f);
        if (epPos >= 0) {
            int total = feedEpisodes().size();
            int col = epPos % 6;
            switch (code) {
                case KeyEvent.KEYCODE_BACK:
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (col > 0) focusFeedEp(epPos - 1);
                    else feedOverlay.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (col < 5 && epPos + 1 < total) focusFeedEp(epPos + 1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (epPos >= 6) focusFeedEp(epPos - 6);
                    else feedAllBtn.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (epPos + 6 < total) focusFeedEp(epPos + 6);
                    else if (col < 3) feedSideFavBtn.requestFocus();
                    else feedSideEpBtn.requestFocus();
                    return true;
                default:
                    if (center) return super.dispatchKeyEvent(e);
                    return true;
            }
        }
        if (f == feedAllBtn) {
            switch (code) {
                case KeyEvent.KEYCODE_BACK:
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    feedOverlay.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    focusFeedEp(feedEp);
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    return true;
                default:
                    if (center) return super.dispatchKeyEvent(e);
                    return true;
            }
        }
        if (f == feedSideFavBtn || f == feedSideEpBtn) {
            boolean fav = f == feedSideFavBtn;
            switch (code) {
                case KeyEvent.KEYCODE_BACK:
                    feedOverlay.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (fav) feedOverlay.requestFocus();
                    else feedSideFavBtn.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (fav) feedSideEpBtn.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP: {
                    int total = feedEpisodes().size();
                    if (total > 0) {
                        int lastRowStart = (total - 1) / 6 * 6;
                        focusFeedEp(Math.min(lastRowStart + (fav ? 1 : 4), total - 1));
                    } else {
                        feedAllBtn.requestFocus();
                    }
                    return true;
                }
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    feedWatchBtn.requestFocus();
                    return true;
                default:
                    if (center) return super.dispatchKeyEvent(e);
                    return true;
            }
        }
        if (f == feedWatchBtn) {
            switch (code) {
                case KeyEvent.KEYCODE_BACK:
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    feedOverlay.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    feedSideFavBtn.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    return true;
                default:
                    if (center) return super.dispatchKeyEvent(e);
                    return true;
            }
        }

        // 舞台焦点：上下刷换剧、左快退、右进右面板（落当前集圆格）、确认暂停/播放
        switch (code) {
            case KeyEvent.KEYCODE_BACK:
                closeFeed();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                switchFeedDrama(-1);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                switchFeedDrama(1);
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (feedPlayer != null) {
                    feedPlayer.seekTo(Math.max(0,
                            feedPlayer.getCurrentPosition() - 30000));
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                focusFeedEp(feedEp);
                return true;
            default:
                if (center) {
                    if (feedPlayer != null) {
                        if (feedPlayer.isPlaying()) {
                            feedPlayer.pause();
                            setFeedStatus("已暂停 · " + feedEpisodeName()
                                    + "，右键选集，上下刷换剧");
                        } else {
                            feedPlayer.play();
                            setFeedStatus("正在播放 · " + feedEpisodeName());
                        }
                    }
                    return true;
                }
                return true;
        }
    }

    private boolean dispatchSearchKey(int code, View f, KeyEvent e) {
        boolean center = code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER;
        int pos = f == null ? -1 : searchList.getChildAdapterPosition(f);
        if (code == KeyEvent.KEYCODE_BACK) { closeSourceSearch(); return true; }
        if (f == searchInput) {
            if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                searchGoBtn.requestFocus();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT
                    && searchInput.getSelectionStart()
                            >= (searchInput.getText() == null ? 0
                                    : searchInput.getText().length())) {
                searchGoBtn.requestFocus();
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
        if (f == searchGoBtn) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_UP) {
                searchInput.requestFocus();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_DOWN && !searchResults.isEmpty()) {
                focusSimpleRow(searchList, 0);
                return true;
            }
            if (center) return super.dispatchKeyEvent(e);
            return true;
        }
        if (pos >= 0) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (pos - 4 >= 0) focusSimpleRow(searchList, pos - 4);
                    else searchGoBtn.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (pos + 4 < searchResults.size()) {
                        focusSimpleRow(searchList, pos + 4);
                    }
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (pos % 4 > 0) focusSimpleRow(searchList, pos - 1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (pos % 4 < 3 && pos + 1 < searchResults.size()) {
                        focusSimpleRow(searchList, pos + 1);
                    }
                    return true;
                default:
                    if (center) return super.dispatchKeyEvent(e);
                    return true;
            }
        }
        if (center) return super.dispatchKeyEvent(e);
        return true;
    }

    private boolean dispatchHistoryKey(int code, View f, KeyEvent e) {
        boolean center = code == KeyEvent.KEYCODE_DPAD_CENTER
                || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER;
        int pos = f == null ? -1 : historyList.getChildAdapterPosition(f);
        if (code == KeyEvent.KEYCODE_BACK) { closeDramaHistory(); return true; }
        if (pos >= 0) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (pos - 4 >= 0) focusSimpleRow(historyList, pos - 4);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (pos + 4 < historyRows.size()) {
                        focusSimpleRow(historyList, pos + 4);
                    }
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (pos % 4 > 0) focusSimpleRow(historyList, pos - 1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (pos % 4 < 3 && pos + 1 < historyRows.size()) {
                        focusSimpleRow(historyList, pos + 1);
                    }
                    return true;
                default:
                    if (center) return super.dispatchKeyEvent(e);
                    return true;
            }
        }
        return true;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
      try {
        noteUserKey(event);
        // 音量/静音一律交系统：feed/源内搜索/历史各分支 default return true
        // 会把音量键吞掉，播放中按音量没反应。DOWN/UP/长按重复都放行。
        int kc = event.getKeyCode();
        if (kc == KeyEvent.KEYCODE_VOLUME_UP || kc == KeyEvent.KEYCODE_VOLUME_DOWN
                || kc == KeyEvent.KEYCODE_VOLUME_MUTE) {
            return super.dispatchKeyEvent(event);
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT
                    || code == KeyEvent.KEYCODE_DPAD_CENTER) {
                focusNavGen++;
            }
            View cur = getCurrentFocus();
            if (feedOpen) return dispatchFeedKey(code, cur, event);
            if (searchOverlay != null
                    && searchOverlay.getVisibility() == View.VISIBLE) {
                return dispatchSearchKey(code, cur, event);
            }
            if (historyOverlay != null
                    && historyOverlay.getVisibility() == View.VISIBLE) {
                return dispatchHistoryKey(code, cur, event);
            }
            if (cur == null) {
                // 焦点被刷新回收丢了：四个方向都先回顶导航，不许上键没反应
                if (code == KeyEvent.KEYCODE_DPAD_DOWN
                        || code == KeyEvent.KEYCODE_DPAD_RIGHT
                        || code == KeyEvent.KEYCODE_DPAD_UP
                        || code == KeyEvent.KEYCODE_DPAD_LEFT) {
                    railBtns[1].requestFocus();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            // 横幅三钮（立即播放/选集/收藏）按 id 直判：holder 被回收时
            // focusedPos 可能算出 -1 落到系统焦点搜索，上键就上不去全部排。
            if (cur.getId() == ContentAdapter.ID_BANNER_PLAY
                    || cur.getId() == ContentAdapter.ID_BANNER_DETAIL
                    || cur.getId() == ContentAdapter.ID_BANNER_FAV) {
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    if (!categories.isEmpty()) {
                        focusCategory(Math.max(0, categoryIndex));
                    } else {
                        railBtns[1].requestFocus();
                    }
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (contentAdapter.cardCount() > 0) focusCard(0);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT
                        || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    android.view.ViewParent p = cur.getParent();
                    if (p instanceof ViewGroup) {
                        ViewGroup row = (ViewGroup) p;
                        int idx = row.indexOfChild(cur);
                        int next = idx + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                        if (next >= 0 && next < row.getChildCount()) {
                            row.getChildAt(next).requestFocus();
                        }
                    }
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            // 焦点停在列表容器本身（刷新回收后常见）：下键进分类/内容，上键回导航
            if (cur == categoryList || cur == contentList) {
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (cur == categoryList) focusContentStart();
                    else focusCard(Math.max(0, lastCardPos));
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    railBtns[1].requestFocus();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            // 顶导航（推荐/剧场/换源/历史/首页+搜索）：左右走导航，下键进分类/内容
            for (int i = 0; i < railBtns.length; i++) {
                if (cur == railBtns[i]) {
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                        if (i > 0) railBtns[i - 1].requestFocus();
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        if (i + 1 < railBtns.length) railBtns[i + 1].requestFocus();
                        else searchBtn.requestFocus();
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_UP) return true;
                    if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                        if (!categories.isEmpty()) {
                            focusCategory(Math.max(0, categoryIndex), CAT_FALLBACK_CONTENT);
                        } else {
                            focusContentStart();
                        }
                        return true;
                    }
                    return super.dispatchKeyEvent(event);
                }
            }
            if (cur == searchBtn) {
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                    railBtns[railBtns.length - 1].requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT
                        || code == KeyEvent.KEYCODE_DPAD_UP) return true;
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (!categories.isEmpty()) {
                        focusCategory(categories.size() - 1, CAT_FALLBACK_CONTENT);
                    } else {
                        focusContentStart();
                    }
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            // 分类胶囊：左右横滚逐个走（滚出屏的先 scroll 再落焦），上回顶导航，下进横幅/海报
            int catPos = focusedPos(categoryList, cur);
            if (catPos >= 0) {
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                    if (catPos > 0) focusCategory(catPos - 1, CAT_FALLBACK_STAY);
                    else railBtns[1].requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (catPos + 1 < categories.size()) focusCategory(catPos + 1, CAT_FALLBACK_STAY);
                    else if (sortRow.getChildCount() > 0) focusSortChip(0);
                    else searchBtn.requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    railBtns[1].requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    focusContentStart();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            // 排序行
            if (isDescendant(sortRow, cur)) {
                int idx = sortRow.indexOfChild(cur);
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                    if (idx > 0) focusSortChip(idx - 1);
                    else if (!categories.isEmpty()) focusCategory(categories.size() - 1, CAT_FALLBACK_STAY);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (idx + 1 < sortRow.getChildCount()) {
                        focusSortChip(idx + 1);
                    } else {
                        searchBtn.requestFocus();
                    }
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    railBtns[1].requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    focusContentStart();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            // 内容区：横幅三钮 / 海报卡，严格同列；上键逐级回分类→顶导航
            int pos = focusedPos(contentList, cur);
            if (pos >= 0) {
                int type = contentAdapter.typeAt(pos);
                if (type == ContentAdapter.TYPE_BANNER) {
                    int id = cur.getId();
                    if (code == KeyEvent.KEYCODE_DPAD_UP) {
                        if (!categories.isEmpty()) {
                            focusCategory(Math.max(0, categoryIndex));
                        } else {
                            railBtns[1].requestFocus();
                        }
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                        if (contentAdapter.cardCount() > 0) focusCard(0);
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT
                            || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        View banner = cur;
                        while (banner != null && banner.getParent() != contentList) {
                            android.view.ViewParent parent = banner.getParent();
                            banner = parent instanceof View ? (View) parent : null;
                        }
                        Object tag = banner == null ? null : banner.getTag();
                        if (tag instanceof Object[]) {
                            Object[] parts = (Object[]) tag;
                            int curBtn = id == ContentAdapter.ID_BANNER_DETAIL ? 7
                                    : id == ContentAdapter.ID_BANNER_FAV ? 8 : 6;
                            int nextBtn = curBtn + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                            if (nextBtn >= 6 && nextBtn <= 8
                                    && parts[nextBtn] instanceof View) {
                                ((View) parts[nextBtn]).requestFocus();
                            }
                        }
                        return true;
                    }
                    return super.dispatchKeyEvent(event);
                }
                int card = contentAdapter.cardPosAt(pos);
                if (card >= 0) {
                    int count = contentAdapter.cardCount();
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                        if (card % COLUMNS > 0) focusCard(card - 1);
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        if (card % COLUMNS != COLUMNS - 1 && card + 1 < count) focusCard(card + 1);
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_UP) {
                        if (card < COLUMNS) {
                            if (contentAdapter.bannerCount() > 0) focusAdapterPos(0);
                            else if (!categories.isEmpty()) {
                                focusCategory(Math.max(0, categoryIndex));
                            } else {
                                railBtns[1].requestFocus();
                            }
                        } else focusCard(card - COLUMNS);
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                        if (card / COLUMNS < (count - 1) / COLUMNS) {
                            // 下一行不满时落最近的格子（最后一个），不卡死
                            focusCard(Math.min(card + COLUMNS, count - 1));
                            if (!loadingList && page < pageCount
                                    && card + COLUMNS * 2 >= count) loadPage(page + 1, false);
                        } else if (!loadingList && page < pageCount) loadPage(page + 1, false);
                        return true;
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event);
      } catch (Throwable e) {
        return super.dispatchKeyEvent(event);
      }
    }

    // ------------------------------------------------------------ 历史/收藏键（与 A 互认）
    private String dramaItemSource(Movie.Video v) {
        return v == null || TextUtils.isEmpty(v.sourceKey) ? sourceKey : v.sourceKey;
    }

    private JSONObject dramaItemJson(Movie.Video v) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", v.id == null ? "" : v.id);
            o.put("name", v.name == null ? "" : v.name);
            o.put("pic", v.pic == null ? "" : v.pic);
            o.put("remarks", v.note == null ? "" : v.note);
            o.put("content", v.des == null ? "" : v.des);
            o.put("tag", v.tag == null ? "" : v.tag);
            o.put("sourceKey", dramaItemSource(v));
            o.put("year", v.year > 0 ? String.valueOf(v.year)
                    : (v.yearText == null ? "" : v.yearText));
            o.put("type", v.type == null ? "" : v.type);
            o.put("actor", v.actor == null ? "" : v.actor);
            o.put("director", v.director == null ? "" : v.director);
            o.put("action", "");
        } catch (Throwable ignored) {}
        return o;
    }

    private List<JSONObject> readDramaProgress(String key) {
        List<JSONObject> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(Prefs.str(Prefs.shortDramaScoped(key), "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && o.optJSONObject("item") != null) out.add(o);
            }
        } catch (Throwable ignored) {}
        out.sort((a, b) -> Long.compare(b.optLong("updatedAt"), a.optLong("updatedAt")));
        return out;
    }

    private void writeDramaProgress(String key, List<JSONObject> rows) {
        try {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < Math.min(200, rows.size()); i++) arr.put(rows.get(i));
            Hawk.put(Prefs.shortDramaScoped(key), arr.toString());
        } catch (Throwable ignored) {}
    }

    private boolean sameDrama(JSONObject row, String src, String id) {
        JSONObject item = row.optJSONObject("item");
        return item != null && src.equals(item.optString("sourceKey"))
                && id.equals(item.optString("id"));
    }

    private JSONObject findDramaProgress(String key, String src, String id) {
        for (JSONObject row : readDramaProgress(key)) {
            if (sameDrama(row, src, id)) return row;
        }
        return null;
    }

    // 35：进度池有界队列（旧版单线程+无界队列）+ 销毁 shutdown；
    // 满了丢最旧排队保存（新进度覆盖旧进度，丢旧不丢新）
    private final java.util.concurrent.ExecutorService progressIo =
            new java.util.concurrent.ThreadPoolExecutor(1, 1,
                    30, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(8),
                    r -> {
                        Thread t = new Thread(r, "drama-progress-io");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor
                            .DiscardOldestPolicy());

    private void saveDramaProgress(String key, Movie.Video v, int line, int ep,
                                   String epName, long pos, long dur, int historyType) {
        saveDramaProgress(key, v, line, ep, epName, pos, dur, historyType, false);
    }

    private void saveDramaProgress(String key, Movie.Video v, int line, int ep,
                                   String epName, long pos, long dur, int historyType,
                                   boolean async) {
        if (v == null || TextUtils.isEmpty(v.id)) return;
        String src = dramaItemSource(v);
        List<JSONObject> rows = new ArrayList<>();
        JSONObject row = new JSONObject();
        try {
            row.put("item", dramaItemJson(v));
            row.put("sourceIndex", line);
            row.put("episodeIndex", ep);
            row.put("episodeName", epName == null ? "" : epName);
            row.put("positionMs", Math.max(0, pos));
            row.put("durationMs", Math.max(0, dur));
            row.put("updatedAt", System.currentTimeMillis());
            row.put("historyType", historyType);
        } catch (Throwable ignored) {}
        if (async) {
            // 播放中 15 秒一存：读-改-写（解析/排序/序列化最多 200 行）挪单线程
            // 后台保序，主线程只建本行 JSON，不再周期性卡一帧。
            try {
                progressIo.execute(() -> {
                    rows.add(row);
                    for (JSONObject old : readDramaProgress(key)) {
                        if (!sameDrama(old, src, v.id)) rows.add(old);
                    }
                    writeDramaProgress(key, rows);
                });
            } catch (Throwable ignored) {
                // 池已 shutdown（退页后迟到保存）：同步落盘不丢最后进度
                rows.add(row);
                for (JSONObject old : readDramaProgress(key)) {
                    if (!sameDrama(old, src, v.id)) rows.add(old);
                }
                writeDramaProgress(key, rows);
            }
            return;
        }
        rows.add(row);
        for (JSONObject old : readDramaProgress(key)) {
            if (!sameDrama(old, src, v.id)) rows.add(old);
        }
        writeDramaProgress(key, rows);
    }

    private boolean isDramaFavorite(Movie.Video v) {
        if (v == null || TextUtils.isEmpty(v.id)) return false;
        // 只查 favIds 缓存（onCreate/onResume refreshFavCache 灌入、切换时同步维护）；
        // 旧写法未命中就主线程读 Hawk 解析收藏 JSON，横幅每次绑定都付一遍。
        return favIds.contains(dramaItemSource(v) + "|" + v.id);
    }

    private void refreshFavCache() {
        favIds.clear();
        for (JSONObject row : readDramaProgress("favorites")) {
            JSONObject item = row.optJSONObject("item");
            if (item != null) {
                favIds.add(item.optString("sourceKey") + "|" + item.optString("id"));
            }
        }
        // Room 收藏也回读（收藏页/详情页收藏的短剧，横幅要显示已收藏）
        new Thread(() -> {
            try {
                List<com.github.tvbox.osc.cache.VodCollect> collects =
                        RoomDataManger.getAllVodCollect();
                if (collects == null) return;
                Set<String> room = new HashSet<>();
                for (com.github.tvbox.osc.cache.VodCollect c : collects) {
                    if (c != null && !TextUtils.isEmpty(c.vodId)) {
                        room.add((c.sourceKey == null ? "" : c.sourceKey)
                                + "|" + c.vodId);
                    }
                }
                main.post(() -> {
                    if (favIds.addAll(room) && contentAdapter != null
                            && contentAdapter.bannerCount() > 0) {
                        contentAdapter.notifyItemChanged(0);
                    }
                });
            } catch (Throwable ignored) {}
        }, "drama-fav-cache").start();
    }

    private boolean toggleDramaFavorite(Movie.Video v, int line, int ep) {
        if (v == null || TextUtils.isEmpty(v.id)) return false;
        String src = dramaItemSource(v);
        boolean now = !isDramaFavorite(v);
        List<JSONObject> rows = new ArrayList<>();
        if (now) {
            JSONObject row = new JSONObject();
            try {
                row.put("item", dramaItemJson(v));
                row.put("sourceIndex", line);
                row.put("episodeIndex", ep);
                row.put("episodeName", "");
                row.put("positionMs", 0);
                row.put("durationMs", 0);
                row.put("updatedAt", System.currentTimeMillis());
                row.put("historyType", 1);
            } catch (Throwable ignored) {}
            rows.add(row);
        }
        for (JSONObject old : readDramaProgress("favorites")) {
            if (!sameDrama(old, src, v.id)) rows.add(old);
        }
        writeDramaProgress("favorites", rows);
        if (now) favIds.add(src + "|" + v.id);
        else favIds.remove(src + "|" + v.id);
        VodInfo info = new VodInfo();
        info.id = v.id;
        info.name = v.name;
        info.pic = v.pic;
        info.note = v.note;
        info.sourceKey = src;
        new Thread(() -> {
            try { RoomDataManger.setVodCollect(src, info, now); } catch (Throwable ignored) {}
        }, "drama-fav").start();
        return now;
    }

    // ------------------------------------------------------------ 推荐流播放
    // 照 A 横屏推荐流长相（Koh 照片）：左舞台竖屏居中、两侧封面压暗深蓝，
    // 右 380dp 面板封面/标题/标签/简介/选集圆格/收藏/选集/看全集，数值照 A 原版。
    private void buildFeedOverlay(FrameLayout frame) {
        feedOverlay = new FrameLayout(this);
        feedOverlay.setBackgroundColor(Color.BLACK);
        feedOverlay.setFocusable(true);
        feedOverlay.setFocusableInTouchMode(true);
        feedOverlay.setVisibility(View.GONE);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        feedOverlay.addView(row, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------- 左舞台 ----------
        feedStage = new FrameLayout(this);
        feedStage.setBackgroundColor(Ui.BG);
        feedStage.setClipToPadding(true);
        row.addView(feedStage, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        // 两侧留白垫封面小图压暗（不做实时模糊保流畅）：小图拉满+深蓝罩，竖屏两侧即照片的深蓝
        feedBg = new ImageView(this);
        feedBg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        feedBg.setAlpha(0.55f);
        feedStage.addView(feedBg, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        View dim = new View(this);
        dim.setBackgroundColor(Color.argb(165, 8, 20, 58));
        feedStage.addView(dim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        feedSurface = new SurfaceView(this);
        FrameLayout.LayoutParams surfLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        surfLp.gravity = Gravity.CENTER;
        feedStage.addView(feedSurface, surfLp);
        feedStage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, orr, ob) -> {
            if (r - l != orr - ol || b - t != ob - ot) applyFeedAspect();
        });
        feedStatus = Ui.text(this, "", 14, Color.WHITE);
        feedStatus.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        feedStatus.setBackground(round(Color.argb(170, 0, 0, 0), 0, 0, 999));
        feedStatus.setSingleLine(true);
        feedStatus.setEllipsize(TextUtils.TruncateAt.END);
        feedStatus.setVisibility(View.GONE); // 35 空文字不显黑 pill
        FrameLayout.LayoutParams statusLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        statusLp.bottomMargin = Ui.dp(this, 28);
        feedStage.addView(feedStatus, statusLp);

        // 菜单底栏（菜单键呼出：上下集/选集/线路/清晰度/评论/收藏/退出），只占舞台宽
        feedBar = new LinearLayout(this);
        feedBar.setOrientation(LinearLayout.HORIZONTAL);
        feedBar.setGravity(Gravity.CENTER);
        feedBar.setBackgroundColor(Color.argb(200, 8, 12, 20));
        feedBar.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 10));
        feedBar.setVisibility(View.GONE);
        addFeedBtn("上一集", v -> playFeedEpisode(feedEp - 1));
        addFeedBtn("下一集", v -> playFeedEpisode(feedEp + 1));
        addFeedBtn("选集", v -> openFeedPanel(1));
        feedLineBtn = addFeedBtn("线路", v -> openFeedPanel(2));
        feedQualityBtn = addFeedBtn("清晰度", v -> openFeedPanel(3));
        addFeedBtn("评论", v -> openFeedPanel(4));
        feedFavBtn = addFeedBtn("收藏", v -> toggleFeedFavorite());
        addFeedBtn("退出", v -> closeFeed());
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.gravity = Gravity.BOTTOM;
        feedStage.addView(feedBar, barLp);

        // ---------- 右信息面板 380dp（照 A：内边距 24/20、底 #0E0F12） ----------
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Ui.PANEL);
        panel.setPadding(Ui.dp(this, 24), Ui.dp(this, 20), Ui.dp(this, 24), Ui.dp(this, 20));
        row.addView(panel, new LinearLayout.LayoutParams(Ui.dp(this, 380),
                ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        feedCover = new ImageView(this);
        feedCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        feedCover.setBackgroundColor(Ui.PANEL);
        headRow.addView(feedCover, new LinearLayout.LayoutParams(
                Ui.dp(this, 84), Ui.dp(this, 117)));
        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        feedTitle = Ui.text(this, "", 18, Color.WHITE);
        feedTitle.setTypeface(Typeface.DEFAULT_BOLD);
        feedTitle.setMaxLines(3);
        feedTitle.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(feedTitle);
        // 标签行：源 type 真数据（爱情/都市爱情/…），没有才退备注/年份
        feedMeta = Ui.text(this, "", 12.5f, Color.argb(153, 255, 255, 255));
        feedMeta.setMaxLines(2);
        feedMeta.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = Ui.dp(this, 8);
        titleCol.addView(feedMeta, metaLp);
        LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tcLp.leftMargin = Ui.dp(this, 14);
        headRow.addView(titleCol, tcLp);
        panel.addView(headRow);

        feedDesc = Ui.text(this, "", 13.5f, Color.argb(184, 255, 255, 255));
        feedDesc.setMaxLines(6);
        feedDesc.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        descLp.topMargin = Ui.dp(this, 18);
        panel.addView(feedDesc, descLp);
        feedPeople = Ui.text(this, "", 12.5f, Color.argb(128, 255, 255, 255));
        feedPeople.setMaxLines(2);
        feedPeople.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams peopleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        peopleLp.topMargin = Ui.dp(this, 8);
        panel.addView(feedPeople, peopleLp);

        // 选集头：左「选集」，右「全部 N 集 ›」可聚焦可点，开全量选集面板
        LinearLayout epHead = new LinearLayout(this);
        epHead.setOrientation(LinearLayout.HORIZONTAL);
        epHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView epLabel = Ui.text(this, "选集", 15, Color.WHITE);
        epLabel.setTypeface(Typeface.DEFAULT_BOLD);
        epHead.addView(epLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        feedAllBtn = new Button(this);
        feedAllBtn.setText("全部 0 集 ›");
        feedAllBtn.setAllCaps(false);
        feedAllBtn.setSingleLine(true);
        feedAllBtn.setTextSize(Ui.sp(this, 12.5f));
        feedAllBtn.setTextColor(new ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}},
                new int[]{Color.WHITE, Color.argb(140, 255, 255, 255)}));
        StateListDrawable allBg = new StateListDrawable();
        allBg.addState(new int[]{android.R.attr.state_focused},
                round(Color.argb(46, 255, 255, 255), Ui.focusColor(), Ui.dp(this, 1), 8));
        allBg.addState(new int[]{}, round(Color.TRANSPARENT, 0, 0, 8));
        feedAllBtn.setBackground(allBg);
        feedAllBtn.setStateListAnimator(null);
        feedAllBtn.setElevation(0);
        feedAllBtn.setMinWidth(0);
        feedAllBtn.setMinHeight(0);
        feedAllBtn.setPadding(Ui.dp(this, 8), Ui.dp(this, 5), Ui.dp(this, 8), Ui.dp(this, 5));
        feedAllBtn.setOnClickListener(v -> openFeedPanel(1));
        epHead.addView(feedAllBtn);
        LinearLayout.LayoutParams epHeadLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        epHeadLp.topMargin = Ui.dp(this, 22);
        panel.addView(epHead, epHeadLp);

        // 选集圆格：6 列全量（75 集就 75 格，数字全显），占满剩余高、内部可滚
        feedEpGrid = new RecyclerView(this);
        feedEpGrid.setLayoutManager(new GridLayoutManager(this, 6));
        Ui.tune(feedEpGrid);
        feedEpGrid.setClipToPadding(false);
        feedEpAdapter = new FeedEpAdapter();
        feedEpGrid.setAdapter(feedEpAdapter);
        LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = Ui.dp(this, 10);
        panel.addView(feedEpGrid, gridLp);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        feedSideFavBtn = feedPillBtn("收藏", v -> toggleFeedFavorite());
        actionRow.addView(feedSideFavBtn, new LinearLayout.LayoutParams(0, Ui.dp(this, 44), 1f));
        feedSideEpBtn = feedPillBtn("选集", v -> openFeedPanel(1));
        LinearLayout.LayoutParams epBtnLp = new LinearLayout.LayoutParams(0, Ui.dp(this, 44), 1f);
        epBtnLp.leftMargin = Ui.dp(this, 10);
        actionRow.addView(feedSideEpBtn, epBtnLp);
        LinearLayout.LayoutParams actionLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionLp.topMargin = Ui.dp(this, 16);
        panel.addView(actionRow, actionLp);

        feedWatchBtn = new Button(this);
        feedWatchBtn.setText("▶ 看全集");
        feedWatchBtn.setAllCaps(false);
        feedWatchBtn.setSingleLine(true);
        feedWatchBtn.setTextSize(Ui.sp(this, 15));
        feedWatchBtn.setTypeface(Typeface.DEFAULT_BOLD);
        feedWatchBtn.setTextColor(Color.WHITE);
        StateListDrawable watchBg = new StateListDrawable();
        GradientDrawable watchFocus = Ui.focusGradient(Ui.brandGradient());
        watchFocus.setCornerRadius(Ui.dp(this, 999));
        watchFocus.setStroke(Ui.dp(this, 2), Ui.focusColor());
        GradientDrawable watchNormal = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                Ui.brandGradient());
        watchNormal.setCornerRadius(Ui.dp(this, 999));
        watchBg.addState(new int[]{android.R.attr.state_focused}, watchFocus);
        watchBg.addState(new int[]{}, watchNormal);
        feedWatchBtn.setBackground(watchBg);
        feedWatchBtn.setStateListAnimator(null);
        feedWatchBtn.setElevation(0);
        feedWatchBtn.setMinWidth(0);
        feedWatchBtn.setMinHeight(0);
        feedWatchBtn.setOnClickListener(v -> openFeedWatchAll());
        LinearLayout.LayoutParams watchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 48));
        watchLp.topMargin = Ui.dp(this, 10);
        panel.addView(feedWatchBtn, watchLp);

        // 右侧抽屉面板（选集全量/线路/清晰度/评论共用，盖右面板同宽 380）
        feedPanel = new LinearLayout(this);
        feedPanel.setOrientation(LinearLayout.VERTICAL);
        feedPanel.setBackgroundColor(Ui.cardColor());
        feedPanel.setPadding(Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18), Ui.dp(this, 18));
        feedPanel.setVisibility(View.GONE);
        feedPanelTitle = Ui.text(this, "", 18, Color.WHITE);
        feedPanelTitle.setTypeface(Typeface.DEFAULT_BOLD);
        feedPanel.addView(feedPanelTitle);
        FrameLayout panelArea = new FrameLayout(this);
        feedPanelList = new RecyclerView(this);
        feedPanelList.setLayoutManager(new LinearLayoutManager(this));
        Ui.tune(feedPanelList);
        feedPanelAdapter = new FeedPanelAdapter();
        feedPanelList.setAdapter(feedPanelAdapter);
        panelArea.addView(feedPanelList, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        feedPanelEmpty = Ui.text(this, "", 13, Ui.MUTED);
        feedPanelEmpty.setGravity(Gravity.CENTER);
        feedPanelEmpty.setVisibility(View.GONE);
        panelArea.addView(feedPanelEmpty, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams areaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        areaLp.topMargin = Ui.dp(this, 12);
        feedPanel.addView(panelArea, areaLp);
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 380), ViewGroup.LayoutParams.MATCH_PARENT);
        panelLp.gravity = Gravity.END;
        feedOverlay.addView(feedPanel, panelLp);

        frame.addView(feedOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /** 面板胶囊钮（收藏/选集）：细白边透明底，聚焦白底深字（照照片）。 */
    private Button feedPillBtn(String text, View.OnClickListener click) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setSingleLine(true);
        b.setTextSize(Ui.sp(this, 13.5f));
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(new ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}},
                new int[]{DARK_TEXT, Color.WHITE}));
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused},
                round(Ui.focusColor(), Ui.focusColor(), Ui.dp(this, 1), 999));
        s.addState(new int[]{}, round(Color.argb(20, 255, 255, 255),
                Color.argb(160, 255, 255, 255), Ui.dp(this, 1), 999));
        b.setBackground(s);
        b.setStateListAnimator(null);
        b.setElevation(0);
        b.setMinWidth(0);
        b.setMinHeight(0);
        b.setOnClickListener(click);
        return b;
    }

    private void toggleFeedFavorite() {
        if (feedItem == null) return;
        boolean now = toggleDramaFavorite(feedItem, feedLine, feedEp);
        String label = now ? "♥ 已收藏" : "收藏";
        if (feedFavBtn != null) feedFavBtn.setText(label);
        if (feedSideFavBtn != null) feedSideFavBtn.setText(label);
        setFeedStatus(now ? "已收藏" : "已取消收藏");
    }

    /** 看全集：进详情短剧播放页（左舞台+右面板同长相），先停推荐流不双播。 */
    private void openFeedWatchAll() {
        if (feedItem == null || TextUtils.isEmpty(feedItem.id)) {
            setFeedStatus("还没加载好，稍等再看全集");
            return;
        }
        Movie.Video v = feedItem;
        closeFeed();
        openedDetail = true;
        Intent intent = new Intent(this, DetailActivity.class);
        intent.putExtra("sourceKey", dramaItemSource(v));
        intent.putExtra("vodId", v.id);
        intent.putExtra("name", v.name);
        intent.putExtra("pic", v.pic);
        intent.putExtra("drama", true);
        intent.putExtra("episodeIndex", feedEp);
        intent.putExtra("lineIndex", feedLine);
        startActivity(intent);
    }

    /** 右面板真数据同步：封面/标题/标签/简介/主演导演/全部集数/看全集/收藏态/圆格。 */
    private void syncFeedSidePanel(boolean reloadGrid) {
        Movie.Video v = feedDetail != null ? feedDetail : feedItem;
        if (v == null) return;
        feedTitle.setText(v.name == null ? "" : v.name);
        String tags = v.type == null ? "" : v.type.trim();
        if (tags.isEmpty() && feedItem != null && !TextUtils.isEmpty(feedItem.type)) {
            tags = feedItem.type.trim();
        }
        if (tags.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            if (!TextUtils.isEmpty(v.note)) sb.append(v.note.trim());
            String year = v.year > 0 ? String.valueOf(v.year)
                    : (v.yearText == null ? "" : v.yearText.trim());
            if (!year.isEmpty()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(year);
            }
            tags = sb.toString();
        }
        feedMeta.setText(tags);
        feedMeta.setVisibility(tags.isEmpty() ? View.GONE : View.VISIBLE);
        String desc = stripDramaText(v.des);
        if (desc.isEmpty() && feedItem != null) desc = stripDramaText(feedItem.des);
        feedDesc.setText(desc);
        feedDesc.setVisibility(desc.isEmpty() ? View.GONE : View.VISIBLE);
        StringBuilder people = new StringBuilder();
        if (!TextUtils.isEmpty(v.actor)) people.append("主演  ").append(v.actor.trim());
        if (!TextUtils.isEmpty(v.director)) {
            if (people.length() > 0) people.append("\n");
            people.append("导演  ").append(v.director.trim());
        }
        feedPeople.setText(people.toString());
        feedPeople.setVisibility(people.length() == 0 ? View.GONE : View.VISIBLE);
        int total = feedEpisodes().size();
        feedAllBtn.setText(total > 0 ? "全部 " + total + " 集 ›" : "全部 ›");
        feedWatchBtn.setText(total > 0 ? "▶ 看全集 · 共" + total + "集" : "▶ 看全集");
        String favLabel = feedItem != null && isDramaFavorite(feedItem)
                ? "♥ 已收藏" : "收藏";
        feedSideFavBtn.setText(favLabel);
        if (feedFavBtn != null) feedFavBtn.setText(favLabel);
        // 封面没换不重载（切集时 sync 会反复进来，重载闪图）
        if (v.pic != null && v.pic.equals(feedPicShown)) {
            if (reloadGrid && feedEpAdapter != null) {
                feedEpShown = feedEp;
                feedEpAdapter.notifyDataSetChanged();
            }
            return;
        }
        feedPicShown = v.pic;
        Object model = Ui.picModel(v.pic);
        if (model == null) {
            Glide.with(this).clear(feedCover);
            Glide.with(this).clear(feedBg);
            feedCover.setImageDrawable(null);
            feedBg.setImageDrawable(null);
        } else {
            Glide.with(this).load(model)
                    .override(Ui.imgDim(Ui.dp(this, 84)),
                            Ui.imgDim(Ui.dp(this, 117)))
                    .dontAnimate().centerCrop().into(feedCover);
            Glide.with(this).load(model)
                    .override(Ui.imgDim(96), Ui.imgDim(96))
                    .dontAnimate().centerCrop().into(feedBg);
        }
        if (reloadGrid && feedEpAdapter != null) {
            feedEpShown = feedEp;
            feedEpAdapter.notifyDataSetChanged();
        }
    }

    private String stripDramaText(String raw) {
        if (TextUtils.isEmpty(raw)) return "";
        return raw.replaceAll("<[^>]+>", " ")
                .replace("&nbsp;", " ").replace("&amp;", "&")
                .replaceAll("\\s+", " ").trim();
    }

    /** 选集圆格：全量集数逐格数字（10 集以后也显数字，不许空圆），当前集青字、聚焦白底。 */
    private class FeedEpAdapter extends RecyclerView.Adapter<FeedEpAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            Button btn;
            Holder(Button b) { super(b); btn = b; }
        }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            Button b = new Button(ShortDramaActivity.this);
            b.setAllCaps(false);
            b.setSingleLine(true);
            b.setTextSize(Ui.sp(ShortDramaActivity.this, 13.5f));
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setStateListAnimator(null);
            b.setElevation(0);
            b.setMinWidth(0);
            b.setMinHeight(0);
            b.setPadding(0, 0, 0, 0);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(ShortDramaActivity.this, 47));
            int m = Ui.dp(ShortDramaActivity.this, 4);
            lp.setMargins(m, m, m, m);
            b.setLayoutParams(lp);
            return new Holder(b);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            boolean current = pos == feedEp;
            h.btn.setText(String.valueOf(pos + 1));
            h.btn.setTextColor(new ColorStateList(
                    new int[][]{{android.R.attr.state_focused}, {}},
                    new int[]{DARK_TEXT, current ? CHIP_CYAN : Color.argb(230, 255, 255, 255)}));
            StateListDrawable s = new StateListDrawable();
            s.addState(new int[]{android.R.attr.state_focused},
                    round(Ui.focusColor(), Ui.focusColor(), Ui.dp(ShortDramaActivity.this, 1), 999));
            s.addState(new int[]{}, round(Color.TRANSPARENT,
                    Color.argb(current ? 255 : 150, 255, 255, 255),
                    Ui.dp(ShortDramaActivity.this, 1), 999));
            h.btn.setBackground(s);
            h.btn.setContentDescription("第" + (pos + 1) + "集");
            h.btn.setOnClickListener(v -> playFeedEpisode(pos));
        }
        @Override public int getItemCount() { return feedEpisodes().size(); }
    }

    private void focusFeedEp(int pos) {
        int total = feedEpisodes().size();
        if (total <= 0) { feedWatchBtn.requestFocus(); return; }
        int target = Math.max(0, Math.min(pos, total - 1));
        RecyclerView.ViewHolder vh = feedEpGrid.findViewHolderForAdapterPosition(target);
        if (vh != null) { vh.itemView.requestFocus(); return; }
        feedEpGrid.scrollToPosition(target);
        feedEpGrid.postDelayed(() -> {
            RecyclerView.ViewHolder v2 = feedEpGrid.findViewHolderForAdapterPosition(target);
            if (v2 != null) v2.itemView.requestFocus();
            else feedEpGrid.postDelayed(() -> {
                RecyclerView.ViewHolder v3 = feedEpGrid.findViewHolderForAdapterPosition(target);
                if (v3 != null) v3.itemView.requestFocus();
            }, 80);
        }, 60);
    }

    private boolean isFeedSideFocus(View f) {
        return f != null && (f == feedAllBtn || f == feedSideFavBtn
                || f == feedSideEpBtn || f == feedWatchBtn
                || isDescendant(feedEpGrid, f));
    }

    private Button addFeedBtn(String text, View.OnClickListener click) {
        Button b = Ui.capsule(this, text);
        b.setSingleLine(true);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (!feedBtns.isEmpty()) lp.leftMargin = Ui.dp(this, 8);
        feedBar.addView(b, lp);
        feedBtns.add(b);
        return b;
    }

    private void ensureFeedPlayer() {
        if (feedPlayer != null) return;
        // 起播优化（32/64 同）：短剧刷剧小窗原来裸播放器（默认攒
        // 2.5 秒才播），挂同一套低门槛缓冲。
        feedPlayer = new ExoPlayer.Builder(this)
                .setLoadControl(Ui.shortDramaLoadControl()).build();
        feedPlayer.setVideoSurfaceView(feedSurface);
        feedPlayer.addListener(new Player.Listener() {
            @Override public void onPlayerError(
                    @NonNull androidx.media3.common.PlaybackException e) {
                if (destroyed) return;
                setFeedStatus("播放出错，可换线路/清晰度或上下刷换剧");
                Toast.makeText(ShortDramaActivity.this,
                        "播放出错，可换线路/清晰度或上下刷换剧",
                        Toast.LENGTH_LONG).show();
            }
            @Override public void onVideoSizeChanged(
                    @NonNull androidx.media3.common.VideoSize size) {
                if (size.width > 0 && size.height > 0) {
                    feedVideoW = size.width;
                    feedVideoH = size.height;
                    applyFeedAspect();
                }
            }
            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY) {
                    setFeedStatus("正在播放 · " + feedEpisodeName());
                    saveFeedProgress(false);
                } else if (state == Player.STATE_ENDED && feedOpen && resumed
                        && !destroyed) {
                    if (feedEp + 1 < feedEpisodes().size()) playFeedEpisode(feedEp + 1);
                    else switchFeedDrama(1);
                }
            }
        });
    }

    private void applyFeedAspect() {
        if (feedStage == null || feedSurface == null) return;
        // 竖屏在左舞台内保比例居中（舞台宽=全屏-380 面板），两侧压暗垫底
        int fw = feedStage.getWidth();
        int fh = feedStage.getHeight();
        if (fw <= 0 || fh <= 0 || feedVideoW <= 0 || feedVideoH <= 0) return;
        float scale = Math.min((float) fw / feedVideoW, (float) fh / feedVideoH);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Math.max(1, Math.round(feedVideoW * scale)),
                Math.max(1, Math.round(feedVideoH * scale)));
        lp.gravity = Gravity.CENTER;
        feedSurface.setLayoutParams(lp);
    }

    private void setFeedStatus(String s) {
        if (feedStatus == null) return;
        String text = s == null ? "" : s.trim();
        main.removeCallbacks(feedStatusHide);
        if (text.isEmpty()) {
            feedStatus.setText("");
            feedStatus.setVisibility(View.GONE);
            return;
        }
        feedStatus.setText(text);
        feedStatus.setVisibility(View.VISIBLE);
        // 35：提示自动消失（旧版常驻黑 pill）；进行中提示给长一点，
        // 被新状态替换时旧计时作废
        boolean ongoing = text.contains("正在") || text.contains("加载中");
        main.postDelayed(feedStatusHide, ongoing ? 12000 : 4000);
    }

    private void openFeed(List<Movie.Video> queue, int index,
                          int resumeLine, int resumeEp, long resumePos) {
        if (queue == null || queue.isEmpty() || index < 0 || index >= queue.size()) {
            Toast.makeText(this, "暂无可播放的短剧", Toast.LENGTH_SHORT).show();
            return;
        }
        ensureFeedPlayer();
        feedQueue = new ArrayList<>(queue);
        feedIndex = index;
        pendingResumeLine = resumeLine;
        pendingResumeEp = resumeEp;
        feedResumePos = resumePos;
        feedOpen = true;
        feedOverlay.setVisibility(View.VISIBLE);
        feedOverlay.bringToFront();
        main.removeCallbacks(feedProgressTick);
        main.postDelayed(feedProgressTick, 15000);
        loadFeedDrama();
        hideFeedBar();
        feedOverlay.requestFocus();
    }

    private void closeFeed() {
        saveFeedProgress(true);
        feedOpen = false;
        feedGen++;
        commentGen++;
        commentLoading = false;
        main.removeCallbacks(feedProgressTick);
        main.removeCallbacks(hideFeedBar);
        if (feedPlayer != null) feedPlayer.pause();
        feedPanelKind = 0;
        feedPanel.setVisibility(View.GONE);
        hideFeedBar();
        feedOverlay.setVisibility(View.GONE);
        refreshFavCache();
        if (contentAdapter != null) contentAdapter.notifyItemChanged(0);
        if (lastCardPos >= 0) {
            final long keyAtClose = keySeq;
            contentList.post(() -> {
                if (keySeq == keyAtClose) focusCard(lastCardPos);
            });
        } else railBtns[0].requestFocus();
    }

    private void switchFeedDrama(int delta) {
        // 队列尾部先从当前列表补新页，再判断有没有下一部
        if (delta > 0 && feedIndex + 1 >= feedQueue.size()) {
            List<Movie.Video> items = contentAdapter.itemsSnapshot();
            if (items.size() > feedQueue.size()) feedQueue = items;
        }
        int next = feedIndex + delta;
        if (next < 0) {
            setFeedStatus("已经是第一部了");
            return;
        }
        if (next >= feedQueue.size()) {
            if (!loadingList && page < pageCount) {
                setFeedStatus("正在加载更多短剧…");
                loadPage(page + 1, false);
                main.postDelayed(() -> {
                    if (!feedOpen) return;
                    List<Movie.Video> items = contentAdapter.itemsSnapshot();
                    if (items.size() > feedQueue.size()) {
                        feedQueue = items;
                        switchFeedDrama(1);
                    } else {
                        setFeedStatus("已经是最后一部了");
                    }
                }, 2500);
            } else {
                setFeedStatus("已经是最后一部了");
            }
            return;
        }
        saveFeedProgress(true);
        feedIndex = next;
        pendingResumeLine = -1;
        pendingResumeEp = -1;
        feedResumePos = 0;
        loadFeedDrama();
    }

    private List<Movie.Video.UrlBean.UrlInfo> feedLines() {
        if (feedDetail == null || feedDetail.urlBean == null
                || feedDetail.urlBean.infoList == null) return new ArrayList<>();
        List<Movie.Video.UrlBean.UrlInfo> out = new ArrayList<>();
        for (Movie.Video.UrlBean.UrlInfo line : feedDetail.urlBean.infoList) {
            // 站源工具伪线路「摸鱼弹幕搜索」全局删（Koh 2026-12-27），短剧同样不进
            if (line != null && Movie.Video.UrlBean.UrlInfo.isToolFlag(line.flag))
                continue;
            if (line != null && line.beanList != null && !line.beanList.isEmpty()) {
                out.add(line);
            }
        }
        return out;
    }

    private List<Movie.Video.UrlBean.UrlInfo.InfoBean> feedEpisodes() {
        List<Movie.Video.UrlBean.UrlInfo> lines = feedLines();
        if (feedLine < 0 || feedLine >= lines.size()) return new ArrayList<>();
        return lines.get(feedLine).beanList;
    }

    private String feedEpisodeName() {
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = feedEpisodes();
        if (feedEp >= 0 && feedEp < eps.size()
                && !TextUtils.isEmpty(eps.get(feedEp).name)) {
            return eps.get(feedEp).name;
        }
        return "第" + (feedEp + 1) + "集";
    }

    private void loadFeedDrama() {
        Movie.Video v = feedQueue.get(feedIndex);
        feedItem = v;
        feedDetail = null;
        feedQualities.clear();
        feedQualityHeaders.clear();
        feedQuality = 0;
        feedComments.clear();
        commentPage = 0;
        commentHasMore = false;
        commentError = "";
        // 换剧必须清 commentLoading 并作废旧线程：旧评论卡住时标志不清，
        // 新剧评论面板永远停在「加载中」且不再发起请求。
        commentGen++;
        commentLoading = false;
        String src = dramaItemSource(v);
        feedEp = 0;
        syncFeedSidePanel(true);
        feedLineBtn.setText("线路");
        feedQualityBtn.setText("清晰度");
        setFeedStatus("正在加载「" + (v.name == null ? "" : v.name) + "」…");
        saveDramaProgress("browse", v, 0, 0, "", 0, 0, 0);
        final int gen = ++feedGen;
        SourceViewModel vm = new SourceViewModel();
        Observer<AbsXml> observer = data -> {
            if (destroyed || gen != feedGen || !feedOpen) return;
            if (data == null || data.movie == null || data.movie.videoList == null
                    || data.movie.videoList.isEmpty()) {
                setFeedStatus("详情加载失败，上下刷换一部或返回换源");
                return;
            }
            feedDetail = data.movie.videoList.get(0);
            if (!TextUtils.isEmpty(feedDetail.name)) {
                feedItem.name = feedDetail.name;
                feedTitle.setText(feedDetail.name);
            }
            if (!TextUtils.isEmpty(feedDetail.pic)) feedItem.pic = feedDetail.pic;
            if (!TextUtils.isEmpty(feedDetail.note)) feedItem.note = feedDetail.note;
            if (!TextUtils.isEmpty(feedDetail.des)) feedItem.des = feedDetail.des;
            if (!TextUtils.isEmpty(feedDetail.type)) feedItem.type = feedDetail.type;
            if (!TextUtils.isEmpty(feedDetail.actor)) feedItem.actor = feedDetail.actor;
            if (!TextUtils.isEmpty(feedDetail.director)) feedItem.director = feedDetail.director;
            syncFeedSidePanel(true);
            List<Movie.Video.UrlBean.UrlInfo> lines = feedLines();
            if (lines.isEmpty()) {
                setFeedStatus("这一部没有可播放的线路，上下刷换一部");
                return;
            }
            // 续播：显式 resume 优先，其次 A 历史记录的线/集/进度
            int line = pendingResumeLine;
            int ep = pendingResumeEp;
            if (line < 0 || ep < 0) {
                JSONObject hist = findDramaProgress("history", src, v.id);
                if (hist != null) {
                    if (line < 0) line = hist.optInt("sourceIndex", 0);
                    if (ep < 0) {
                        ep = hist.optInt("episodeIndex", 0);
                        if (feedResumePos <= 0) {
                            feedResumePos = hist.optLong("positionMs", 0);
                        }
                    }
                }
            }
            feedLine = Math.max(0, Math.min(line < 0 ? 0 : line, lines.size() - 1));
            List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = feedEpisodes();
            feedEp = Math.max(0, Math.min(ep < 0 ? 0 : ep, eps.size() - 1));
            pendingResumeLine = -1;
            pendingResumeEp = -1;
            syncFeedBarLabels();
            playFeedEpisode(feedEp);
        };
        vm.detailResult.observeForever(observer);
        observerCleanups.add(() -> vm.detailResult.removeObserver(observer));
        try {
            vm.getDetail(src, v.id);
        } catch (Throwable e) {
            setFeedStatus("详情加载失败，上下刷换一部或返回换源");
        }
    }

    private void syncFeedBarLabels() {
        List<Movie.Video.UrlBean.UrlInfo> lines = feedLines();
        feedLineBtn.setText(lines.size() > 1
                ? "线路 " + (feedLine + 1) + "/" + lines.size() : "线路");
        feedQualityBtn.setText(feedQualities.size() > 1
                ? feedQualities.get(feedQuality)[0] : "清晰度");
        syncFeedSidePanel(false);
        // 圆格当前集高亮只刷前后两格，不整表刷新丢焦点
        if (feedEpAdapter != null && feedEpShown != feedEp) {
            int prev = feedEpShown;
            feedEpShown = feedEp;
            if (prev >= 0) feedEpAdapter.notifyItemChanged(prev);
            if (feedEp >= 0) feedEpAdapter.notifyItemChanged(feedEp);
        }
    }

    private void playFeedEpisode(int ep) {
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = feedEpisodes();
        if (ep < 0) {
            setFeedStatus("已经是第一集了");
            return;
        }
        if (ep >= eps.size()) {
            setFeedStatus("已经是最后一集了");
            return;
        }
        if (ep != feedEp) feedResumePos = 0;
        feedEp = ep;
        syncFeedBarLabels();
        Movie.Video.UrlBean.UrlInfo.InfoBean episode = eps.get(ep);
        String flag = feedLines().get(feedLine).flag;
        String src = dramaItemSource(feedItem);
        setFeedStatus("正在解析「" + feedEpisodeName() + "」…");
        final int gen = ++feedGen;
        if (feedResolveToken != null) feedResolveToken.cancel();
        final PlayResolve.Token token = new PlayResolve.Token();
        feedResolveToken = token;
        SourceViewModel vm = new SourceViewModel();
        Observer<JSONObject> observer = result -> {
            if (destroyed || gen != feedGen || !feedOpen || token.cancelled())
                return;
            if (result == null) {
                setFeedStatus("解析失败，换线路或上下刷换剧");
                return;
            }
            // 共用解析入口（与点播详情同一套）：请求头合并、画质按记忆名
            // 选档、网页 JSON 解析->嗅探->直连兜底，独立令牌可取消。
            PlayResolve.resolve(this, main, token, src, result,
                    preferredFeedQuality, true,
                    stage -> {
                        if (gen != feedGen || !feedOpen) return;
                        if ("json".equals(stage))
                            setFeedStatus("正在网页解析「" + feedEpisodeName() + "」…");
                        else if ("sniff".equals(stage))
                            setFeedStatus("正在网页嗅探「" + feedEpisodeName() + "」…");
                    },
                    (resolved, error, webPage) -> {
                        if (destroyed || gen != feedGen || !feedOpen
                                || token.cancelled()) return;
                        if (resolved == null
                                || TextUtils.isEmpty(resolved.url)) {
                            setFeedStatus(webPage
                                    ? "网页嗅探没拿到地址，换一条线路"
                                    : "没拿到播放地址，换线路试试");
                            return;
                        }
                        feedQualities.clear();
                        feedQualityHeaders.clear();
                        if (resolved.qualities.size() > 1) {
                            for (PlayResolve.Quality q : resolved.qualities) {
                                feedQualities.add(new String[]{q.name, q.url});
                                feedQualityHeaders.add(q.headers);
                            }
                            feedQuality = resolved.qualityIndex;
                        } else {
                            String name = resolved.qualities.isEmpty()
                                    ? "默认" : resolved.qualities.get(0).name;
                            feedQualities.add(new String[]{name, resolved.url});
                            feedQualityHeaders.add(resolved.headers);
                            feedQuality = 0;
                        }
                        startFeedQuality(feedQuality, feedResumePos);
                        feedResumePos = 0;
                        if (!TextUtils.isEmpty(resolved.from))
                            Toast.makeText(this,
                                    "解析来自：" + resolved.from.trim(),
                                    Toast.LENGTH_SHORT).show();
                    });
        };
        vm.playResult.observeForever(observer);
        observerCleanups.add(() -> vm.playResult.removeObserver(observer));
        try {
            vm.getPlay(src, flag, feedItem.id + "|" + flag + "|" + ep, episode.url, "");
        } catch (Throwable e) {
            setFeedStatus("解析失败，换线路或上下刷换剧");
        }
    }

    private void startFeedQuality(int idx, long pos) {
        if (idx < 0 || idx >= feedQualities.size() || feedPlayer == null) return;
        feedQuality = idx;
        String url = feedQualities.get(idx)[1];
        Map<String, String> headers = feedQualityHeaders.get(idx);
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true);
        boolean hasUa = false;
        for (String k : headers.keySet()) if (k.equalsIgnoreCase("User-Agent")) hasUa = true;
        if (!hasUa) {
            http.setUserAgent("Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                    + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
        }
        if (!headers.isEmpty()) http.setDefaultRequestProperties(headers);
        if (feedQualities.size() > 1)
            preferredFeedQuality = feedQualities.get(idx)[0];
        // 续播落点随起播请求带起始位置，不等准备好再 seek 闪开头
        androidx.media3.exoplayer.source.MediaSource source =
                new DefaultMediaSourceFactory(http)
                        .createMediaSource(MediaItem.fromUri(Uri.parse(url)));
        if (pos > 0) feedPlayer.setMediaSource(source, pos);
        else feedPlayer.setMediaSource(source);
        feedPlayer.prepare();
        feedPlayer.play();
        syncFeedBarLabels();
        setFeedStatus("正在播放 · " + feedEpisodeName()
                + (feedQualities.size() > 1 ? " · " + feedQualities.get(idx)[0] : ""));
        saveFeedProgress(false);
    }

    private void saveFeedProgress(boolean withPosition) {
        if (!feedOpen || feedItem == null || feedDetail == null) return;
        long pos = 0;
        long dur = 0;
        if (feedPlayer != null) {
            pos = Math.max(0, feedPlayer.getCurrentPosition());
            dur = Math.max(0, feedPlayer.getDuration());
        }
        saveDramaProgress("history", feedItem, feedLine, feedEp,
                feedEpisodeName(), pos, dur, 1, true);
        VodInfo info = new VodInfo();
        info.id = feedItem.id;
        info.name = feedItem.name;
        info.pic = feedItem.pic;
        info.note = feedItem.note;
        info.sourceKey = dramaItemSource(feedItem);
        List<Movie.Video.UrlBean.UrlInfo> lines = feedLines();
        info.playFlag = feedLine >= 0 && feedLine < lines.size()
                ? lines.get(feedLine).flag : "";
        info.playIndex = feedEp;
        info.watchedEpisodeIndex = feedEp;
        info.watchedEpisodeName = feedEpisodeName();
        info.watchedEpisodeCount = feedEpisodes().size();
        info.playPosition = pos;
        info.totalDuration = dur;
        String src = info.sourceKey;
        new Thread(() -> {
            try { RoomDataManger.insertVodRecord(src, info); } catch (Throwable ignored) {}
        }, "drama-history").start();
    }

    private void showFeedBar(boolean focus) {
        if (!feedOpen) return;
        feedBarVisible = true;
        feedBar.setVisibility(View.VISIBLE);
        feedBar.bringToFront();
        if (feedPanelKind != 0) feedPanel.bringToFront();
        main.removeCallbacks(hideFeedBar);
        main.postDelayed(hideFeedBar, 5000);
        if (focus && !feedBtns.isEmpty()) feedBtns.get(2).requestFocus();
    }

    private void hideFeedBar() {
        feedBarVisible = false;
        main.removeCallbacks(hideFeedBar);
        if (feedBar != null) feedBar.setVisibility(View.GONE);
        View f = getCurrentFocus();
        if (feedOpen && feedPanelKind == 0 && f != null && feedBtns.contains(f)) {
            feedOverlay.requestFocus();
        }
    }

    private void openFeedPanel(int kind) {
        View curFocus = getCurrentFocus();
        feedPanelOpener = curFocus instanceof Button ? (Button) curFocus : null;
        feedPanelOpenerKind = kind;
        if (kind == 2 && feedLines().size() <= 1) {
            setFeedStatus("只有一条线路，没法换线");
            return;
        }
        if (kind == 3 && feedQualities.size() <= 1) {
            setFeedStatus(feedQualities.isEmpty()
                    ? "还没拿到清晰度信息" : "只有一种清晰度：" + feedQualities.get(0)[0]);
            return;
        }
        feedPanelKind = kind;
        feedPanel.setVisibility(View.VISIBLE);
        feedPanel.bringToFront();
        String[] titles = {"", "选集", "选择线路", "清晰度", "评论"};
        feedPanelTitle.setText(titles[kind]);
        // 评论为空就拉（含上次失败/暂无评论后重开重试）：旧条件要求
        // commentError 为空，失败一次后重开面板永远只显示旧错误不再重试。
        if (kind == 4 && feedComments.isEmpty() && !commentLoading) {
            loadFeedComments(true);
        }
        refreshFeedPanel();
        int target = feedPanelAdapter.targetRow();
        feedPanelList.scrollToPosition(Math.max(0, target));
        feedPanelList.post(() -> focusSimpleRow(feedPanelList, target));
    }

    private void closeFeedPanel() {
        int kind = feedPanelOpenerKind;
        feedPanelKind = 0;
        feedPanel.setVisibility(View.GONE);
        // 35：焦点回打开它的钮，从哪进回哪。底栏钮在面板开着时
        // 被自动隐藏的，先恢复底栏再落回原钮（旧版退到侧栏选集，
        // 线路/清晰度/评论全回错位）；原钮真没了按功能同位兜底。
        Button opener = feedPanelOpener;
        if (opener != null && feedBtns.contains(opener)
                && !opener.isShown()) {
            showFeedBar(false);
        }
        if (opener != null && opener.isShown()) {
            opener.requestFocus();
            return;
        }
        Button fallback = kind == 2 ? feedLineBtn
                : kind == 3 ? feedQualityBtn
                : kind == 1 ? feedSideEpBtn : null;
        if (fallback != null && feedBtns.contains(fallback)
                && !fallback.isShown()) {
            showFeedBar(false);
        }
        if (fallback != null && fallback.isShown()) {
            fallback.requestFocus();
        } else if (feedSideEpBtn != null) {
            feedSideEpBtn.requestFocus();
        }
    }

    private void refreshFeedPanel() {
        if (feedPanelAdapter != null) feedPanelAdapter.notifyDataSetChanged();
        boolean empty = feedPanelAdapter == null || feedPanelAdapter.getItemCount() == 0;
        feedPanelEmpty.setText(feedPanelKind == 4
                ? (commentLoading ? "评论加载中…"
                        : !commentError.isEmpty() ? commentError : "还没有评论")
                : "暂无内容");
        feedPanelEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
    }

    private class FeedPanelAdapter extends RecyclerView.Adapter<FeedPanelAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            TextView title;
            TextView sub;
            Holder(View root, TextView t, TextView s) { super(root); title = t; sub = s; }
        }
        int targetRow() {
            if (feedPanelKind == 1) return Math.max(0, feedEp);
            if (feedPanelKind == 2) return Math.max(0, feedLine);
            if (feedPanelKind == 3) return Math.max(0, feedQuality);
            return 0;
        }
        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            LinearLayout row = new LinearLayout(ShortDramaActivity.this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setFocusable(true);
            row.setFocusableInTouchMode(true);
            row.setPadding(Ui.dp(ShortDramaActivity.this, 14), Ui.dp(ShortDramaActivity.this, 10),
                    Ui.dp(ShortDramaActivity.this, 14), Ui.dp(ShortDramaActivity.this, 10));
            row.setForeground(rowFrameDrama(12));
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Ui.dp(ShortDramaActivity.this, 6);
            row.setLayoutParams(lp);
            TextView title = Ui.text(ShortDramaActivity.this, "", 15, Color.WHITE);
            title.setMaxLines(3);
            title.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(title);
            TextView sub = Ui.text(ShortDramaActivity.this, "", 12, Ui.MUTED);
            sub.setMaxLines(2);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = Ui.dp(ShortDramaActivity.this, 3);
            row.addView(sub, subLp);
            return new Holder(row, title, sub);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            boolean current = false;
            String title = "";
            String sub = "";
            if (feedPanelKind == 1) {
                List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = feedEpisodes();
                if (pos >= eps.size()) return;
                Movie.Video.UrlBean.UrlInfo.InfoBean ep = eps.get(pos);
                title = TextUtils.isEmpty(ep.name) ? "第" + (pos + 1) + "集" : ep.name;
                sub = TextUtils.isEmpty(ep.subtitle) ? "" : ep.subtitle;
                current = pos == feedEp;
            } else if (feedPanelKind == 2) {
                List<Movie.Video.UrlBean.UrlInfo> lines = feedLines();
                if (pos >= lines.size()) return;
                Movie.Video.UrlBean.UrlInfo line = lines.get(pos);
                title = TextUtils.isEmpty(line.flag) ? "线路" + (pos + 1) : line.flag;
                sub = "共" + line.beanList.size() + "集";
                current = pos == feedLine;
            } else if (feedPanelKind == 3) {
                if (pos >= feedQualities.size()) return;
                title = feedQualities.get(pos)[0];
                current = pos == feedQuality;
            } else if (feedPanelKind == 4) {
                if (pos < feedComments.size()) {
                    JSONObject c = feedComments.get(pos);
                    JSONObject author = c.optJSONObject("author");
                    String name = author == null ? "" : author.optString("name", "");
                    if (name.isEmpty()) name = c.optString("authorName", "匿名用户");
                    String replyTo = c.optJSONObject("replyTo") == null ? ""
                            : c.optJSONObject("replyTo").optString("name", "");
                    String body = c.optString("content", "");
                    title = replyTo.isEmpty() ? body : "回复 @" + replyTo + "：" + body;
                    int likes = c.optInt("likeCount", 0);
                    int replies = Math.max(c.optInt("replyCount", 0),
                            c.optJSONArray("replies") == null ? 0
                                    : c.optJSONArray("replies").length());
                    sub = name + (c.optString("timeText", "").isEmpty() ? ""
                            : " · " + c.optString("timeText"))
                            + (likes > 0 ? " · ♥ " + likes : "")
                            + (replies > 0 ? " · " + replies + "条回复" : "");
                } else {
                    title = commentLoading ? "正在加载更多评论…"
                            : commentHasMore ? "加载更多评论" : "没有更多评论了";
                }
            }
            h.title.setText((current ? "● " : "") + title);
            h.title.setTextColor(current ? CHIP_CYAN : Color.WHITE);
            h.title.setTypeface(current ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            h.sub.setText(sub);
            h.sub.setVisibility(sub.isEmpty() ? View.GONE : View.VISIBLE);
            h.itemView.setBackground(round(current
                    ? Ui.heroColor() : Color.argb(90, 255, 255, 255), 0, 0, 12));
            h.itemView.setOnClickListener(v -> onFeedPanelRow(pos));
        }
        @Override public int getItemCount() {
            if (feedPanelKind == 1) return feedEpisodes().size();
            if (feedPanelKind == 2) return feedLines().size();
            if (feedPanelKind == 3) return feedQualities.size();
            if (feedPanelKind == 4) {
                return feedComments.size()
                        + (feedComments.isEmpty() ? 0 : 1);
            }
            return 0;
        }
    }

    private android.graphics.drawable.StateListDrawable rowFrameDrama(float radius) {
        GradientDrawable focused = Ui.focusDrawable();
        focused.setColor(Color.TRANSPARENT);
        focused.setCornerRadius(Ui.dp(this, radius));
        focused.setStroke(Ui.dp(this, 2), Ui.focusColor());
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(Color.TRANSPARENT);
        normal.setCornerRadius(Ui.dp(this, radius));
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, focused);
        s.addState(new int[]{}, normal);
        return s;
    }

    private void onFeedPanelRow(int pos) {
        if (feedPanelKind == 1) {
            closeFeedPanel();
            if (pos != feedEp) playFeedEpisode(pos);
        } else if (feedPanelKind == 2) {
            closeFeedPanel();
            if (pos != feedLine && pos < feedLines().size()) {
                // 多线换线：保持集号与进度
                feedResumePos = feedPlayer == null ? 0
                        : Math.max(0, feedPlayer.getCurrentPosition());
                feedLine = pos;
                feedEp = Math.min(feedEp, feedEpisodes().size() - 1);
                syncFeedBarLabels();
                playFeedEpisode(feedEp);
            }
        } else if (feedPanelKind == 3) {
            closeFeedPanel();
            if (pos != feedQuality) {
                long posMs = feedPlayer == null ? 0
                        : Math.max(0, feedPlayer.getCurrentPosition());
                startFeedQuality(pos, posMs);
            }
        } else if (feedPanelKind == 4) {
            if (pos >= feedComments.size() && commentHasMore && !commentLoading) {
                loadFeedComments(false);
            }
        }
    }

    // ------------------------------------------------------------ 评论（源扩展，真拉）
    private void loadFeedComments(boolean first) {
        if (commentLoading || feedItem == null) return;
        if (!first && !commentHasMore) return;
        commentLoading = true;
        if (first) {
            commentError = "";
            commentPage = 0;
        }
        refreshFeedPanel();
        final int gen = ++commentGen;
        final int page = first ? 1 : commentPage + 1;
        final String src = dramaItemSource(feedItem);
        final List<String> ids = new ArrayList<>();
        ids.add(feedItem.id);
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = feedEpisodes();
        if (feedEp >= 0 && feedEp < eps.size()
                && !TextUtils.isEmpty(eps.get(feedEp).url)) {
            ids.add(eps.get(feedEp).url.trim());
        }
        new Thread(() -> {
            JSONObject result = null;
            String error = "";
            SourceBean source = null;
            try { source = ApiConfig.get().getSource(src); } catch (Throwable ignored) {}
            if (source == null) {
                error = "该短剧源已不存在";
            } else {
                String[] methods;
                try {
                    methods = new String[]{"commentContent", "comment"};
                } catch (Throwable e) {
                    methods = new String[]{"commentContent", "comment"};
                }
                for (String method : methods) {
                    try {
                        String raw;
                        if (source.getType() == 3) {
                            Map<String, Object> args = new HashMap<>();
                            args.put("ids", ids);
                            args.put("pg", page);
                            args.put("page", page);
                            raw = ApiConfig.get().getCSP(source)
                                    .callExtension(method, args);
                        } else {
                            raw = fetchCommentHttp(source, ids, page);
                        }
                        if (TextUtils.isEmpty(raw)) {
                            error = "该源未实现评论接口";
                            continue;
                        }
                        JSONObject json = new JSONObject(raw);
                        JSONArray list = json.optJSONArray("list");
                        boolean declared = json.has("hasMore") || json.has("pageSize")
                                || json.has("pageCount") || json.has("version");
                        if (list == null || !declared) {
                            error = "该源未实现评论接口";
                            continue;
                        }
                        result = json;
                        error = "";
                        break;
                    } catch (Throwable e) {
                        error = "该源未实现评论接口";
                    }
                }
            }
            final JSONObject finalResult = result;
            final String finalError = error;
            main.post(() -> {
                // 旧线程回包不许清新一轮的 commentLoading（会放行重复请求/
                // 误判加载结束）；代次对不上直接丢弃，标志归新请求管。
                if (gen != commentGen) return;
                commentLoading = false;
                if (!feedOpen) return;
                if (finalResult == null) {
                    commentError = finalError.isEmpty()
                            ? "评论加载失败" : finalError;
                    setFeedStatus(commentError);
                } else {
                    commentError = "";
                    JSONArray list = finalResult.optJSONArray("list");
                    if (list == null) list = finalResult.optJSONArray("comments");
                    if (list == null) list = finalResult.optJSONArray("items");
                    int added = 0;
                    if (list != null) {
                        Set<String> known = new HashSet<>();
                        if (!first) {
                            for (JSONObject c : feedComments) {
                                known.add(c.optString("id", c.toString()));
                            }
                        } else {
                            feedComments.clear();
                        }
                        for (int i = 0; i < list.length(); i++) {
                            JSONObject c = list.optJSONObject(i);
                            if (c == null) continue;
                            String key = c.optString("id", c.toString());
                            if (known.add(key)) {
                                feedComments.add(c);
                                added++;
                            }
                        }
                    }
                    commentPage = Math.max(page, finalResult.optInt("page", page));
                    if (finalResult.has("hasMore")) {
                        commentHasMore = finalResult.optBoolean("hasMore");
                    } else if (finalResult.has("has_more")) {
                        commentHasMore = finalResult.optBoolean("has_more");
                    } else if (finalResult.has("pageCount")) {
                        commentHasMore = commentPage < finalResult.optInt("pageCount");
                    } else if (finalResult.has("pagecount")) {
                        commentHasMore = commentPage < finalResult.optInt("pagecount");
                    } else {
                        commentHasMore = false;
                    }
                    commentHasMore = commentHasMore && added > 0;
                    if (feedComments.isEmpty()) commentError = "还没有评论，暂时安静";
                }
                refreshFeedPanel();
            });
        }, "drama-comments").start();
    }


    private String fetchCommentHttp(SourceBean source, List<String> ids, int page)
            throws Exception {
        StringBuilder url = new StringBuilder(source.getApi());
        url.append(url.indexOf("?") >= 0 ? "&" : "?");
        url.append("ac=comment");
        url.append("&ids=").append(java.net.URLEncoder.encode(
                String.join(",", ids), "UTF-8"));
        url.append("&pg=").append(page).append("&page=").append(page);
        if (!TextUtils.isEmpty(source.getExt())) {
            url.append("&extend=").append(
                    java.net.URLEncoder.encode(source.getExt(), "UTF-8"));
        }
        okhttp3.OkHttpClient client = OkGoHelper.getDefaultClient();
        if (client == null) client = com.github.catvod.net.OkHttp.client();
        if (client == null) throw new IllegalStateException("no client");
        okhttp3.Request.Builder request =
                new okhttp3.Request.Builder().url(url.toString());
        if (!TextUtils.isEmpty(source.getHeader())) {
            try {
                JSONObject header = new JSONObject(source.getHeader());
                Iterator<String> keys = header.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    request.header(k, header.optString(k, ""));
                }
            } catch (Throwable ignored) {}
        }
        try (okhttp3.Response resp = client.newCall(request.build()).execute()) {
            if (!resp.isSuccessful() || resp.body() == null) {
                throw new IllegalStateException("HTTP " + resp.code());
            }
            return resp.body().string();
        }
    }

    // ------------------------------------------------------------ 源内搜索
    private void buildSearchOverlay(FrameLayout frame) {
        searchOverlay = new FrameLayout(this);
        searchOverlay.setBackgroundColor(Color.argb(235, 10, 14, 22));
        searchOverlay.setVisibility(View.GONE);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Ui.dp(this, 48), Ui.dp(this, 36), Ui.dp(this, 48), Ui.dp(this, 36));
        TextView title = Ui.text(this, "源内搜索", 22, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        searchInput = new EditText(this);
        searchInput.setHint("输入剧名，只搜当前短剧源");
        searchInput.setTextColor(Color.WHITE);
        searchInput.setHintTextColor(Ui.MUTED);
        searchInput.setSingleLine(true);
        searchInput.setBackground(round(CHIP_FILL, CHIP_CYAN, Ui.dp(this, 1), 12));
        searchInput.setPadding(Ui.dp(this, 16), Ui.dp(this, 12),
                Ui.dp(this, 16), Ui.dp(this, 12));
        searchInput.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        searchInput.setOnEditorActionListener((v, actionId, event) -> {
            doSourceSearch();
            return true;
        });
        row.addView(searchInput, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        searchGoBtn = Ui.capsule(this, "搜索");
        searchGoBtn.setOnClickListener(v -> doSourceSearch());
        LinearLayout.LayoutParams goLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        goLp.leftMargin = Ui.dp(this, 12);
        row.addView(searchGoBtn, goLp);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = Ui.dp(this, 16);
        col.addView(row, rowLp);
        searchStatus = Ui.text(this, "", 13, Ui.MUTED);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = Ui.dp(this, 10);
        col.addView(searchStatus, stLp);
        searchList = new RecyclerView(this);
        searchList.setLayoutManager(new GridLayoutManager(this, 4));
        Ui.tune(searchList);
        searchAdapter = new SimpleRowAdapter(true);
        searchList.setAdapter(searchAdapter);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        listLp.topMargin = Ui.dp(this, 8);
        col.addView(searchList, listLp);
        searchOverlay.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        frame.addView(searchOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void openSourceSearch() {
        if (TextUtils.isEmpty(sourceKey)) {
            Toast.makeText(this, "还没加载短剧站源", Toast.LENGTH_SHORT).show();
            return;
        }
        searchOverlay.setVisibility(View.VISIBLE);
        searchOverlay.bringToFront();
        searchStatus.setText("当前源：" + sourceName + "（只搜这个源）");
        searchInput.requestFocus();
    }

    private void closeSourceSearch() {
        // 关面板作废在飞搜索：不作废的话结果迟到还会把焦点抢到已隐藏的
        // 结果列表（或重开后正编辑输入框时被抢走）。
        searchGen++;
        searchOverlay.setVisibility(View.GONE);
        searchBtn.requestFocus();
    }

    private void doSourceSearch() {
        String wd = searchInput.getText() == null ? ""
                : searchInput.getText().toString().trim();
        if (wd.isEmpty()) {
            searchStatus.setText("先输入剧名再搜");
            return;
        }
        searchStatus.setText("正在「" + sourceName + "」里搜「" + wd + "」…");
        final int gen = ++searchGen;
        final int navGen = focusNavGen;
        SourceViewModel vm = new SourceViewModel();
        Observer<AbsXml> observer = data -> {
            if (gen != searchGen || destroyed || isFinishing() || isDestroyed()) return;
            if (searchOverlay == null
                    || searchOverlay.getVisibility() != View.VISIBLE) return;
            searchResults.clear();
            if (data != null && data.movie != null && data.movie.videoList != null) {
                for (Movie.Video v : data.movie.videoList) {
                    if (v == null || TextUtils.isEmpty(v.id)) continue;
                    if (TextUtils.isEmpty(v.sourceKey)) v.sourceKey = sourceKey;
                    searchResults.add(v);
                }
            }
            searchAdapter.notifyDataSetChanged();
            searchStatus.setText(searchResults.isEmpty()
                    ? "「" + sourceName + "」里没搜到「" + wd + "」"
                    : "搜到 " + searchResults.size() + " 部，确认键播放");
            // 等待期间用户已按方向键挪走焦点（如回输入框改词）就不抢焦，
            // 结果照常摆好，用户下键自己进；没挪过才照旧落第一条。
            if (!searchResults.isEmpty() && navGen == focusNavGen) {
                searchList.post(() -> {
                    if (gen == searchGen && navGen == focusNavGen
                            && searchOverlay.getVisibility() == View.VISIBLE) {
                        focusSimpleRow(searchList, 0);
                    }
                });
            }
        };
        vm.searchResult.observeForever(observer);
        observerCleanups.add(() -> vm.searchResult.removeObserver(observer));
        // 爬虫型源 getSearch 是同步阻塞调用，在主线程跑会冻住界面连返回键
        // 都按不动；放后台线程，结果经 LiveData 回主线程。
        new Thread(() -> {
            try {
                vm.getSearch(sourceKey, wd);
            } catch (Throwable e) {
                main.post(() -> {
                    if (gen == searchGen) searchStatus.setText("搜索失败，换个词试试");
                });
            }
        }, "drama-source-search").start();
    }

    // ------------------------------------------------------------ 短剧历史（A 键）
    private void buildHistoryOverlay(FrameLayout frame) {
        historyOverlay = new FrameLayout(this);
        historyOverlay.setBackgroundColor(Color.argb(235, 10, 14, 22));
        historyOverlay.setVisibility(View.GONE);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Ui.dp(this, 48), Ui.dp(this, 36), Ui.dp(this, 48), Ui.dp(this, 36));
        TextView title = Ui.text(this, "短剧历史", 22, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(title);
        FrameLayout area = new FrameLayout(this);
        historyList = new RecyclerView(this);
        historyList.setLayoutManager(new GridLayoutManager(this, 4));
        Ui.tune(historyList);
        historyAdapter = new SimpleRowAdapter(false);
        historyList.setAdapter(historyAdapter);
        area.addView(historyList, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        historyEmpty = Ui.text(this, "暂无短剧历史，看过的短剧会出现在这里", 14, Ui.MUTED);
        historyEmpty.setGravity(Gravity.CENTER);
        historyEmpty.setVisibility(View.GONE);
        area.addView(historyEmpty, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams areaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        areaLp.topMargin = Ui.dp(this, 16);
        col.addView(area, areaLp);
        historyOverlay.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        frame.addView(historyOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void openDramaHistory() {
        historyRows.clear();
        historyRows.addAll(readDramaProgress("history"));
        historyAdapter.notifyDataSetChanged();
        historyEmpty.setVisibility(historyRows.isEmpty() ? View.VISIBLE : View.GONE);
        historyOverlay.setVisibility(View.VISIBLE);
        historyOverlay.bringToFront();
        if (!historyRows.isEmpty()) {
            historyList.post(() -> focusSimpleRow(historyList, 0));
        } else {
            railBtns[3].requestFocus();
        }
    }

    private void closeDramaHistory() {
        historyOverlay.setVisibility(View.GONE);
        railBtns[3].requestFocus();
    }

    private void focusSimpleRow(RecyclerView rv, int pos) {
        if (pos < 0) return;
        RecyclerView.ViewHolder vh = rv.findViewHolderForAdapterPosition(pos);
        if (vh != null) { vh.itemView.requestFocus(); return; }
        rv.scrollToPosition(pos);
        rv.postDelayed(() -> {
            RecyclerView.ViewHolder v2 = rv.findViewHolderForAdapterPosition(pos);
            if (v2 != null) v2.itemView.requestFocus();
            else rv.postDelayed(() -> {
                RecyclerView.ViewHolder v3 = rv.findViewHolderForAdapterPosition(pos);
                if (v3 != null) v3.itemView.requestFocus();
            }, 80);
        }, 60);
    }

    private class SimpleRowAdapter extends RecyclerView.Adapter<SimpleRowAdapter.Holder> {
        private final boolean search;
        SimpleRowAdapter(boolean search) { this.search = search; }
        class Holder extends RecyclerView.ViewHolder {
            ImageView img;
            TextView title;
            TextView sub;
            Holder(View root, ImageView i, TextView t, TextView s) {
                super(root); img = i; title = t; sub = s;
            }
        }
        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            LinearLayout card = new LinearLayout(ShortDramaActivity.this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setFocusable(true);
            card.setFocusableInTouchMode(true);
            card.setElevation(0);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = Ui.dp(ShortDramaActivity.this, 12);
            lp.bottomMargin = Ui.dp(ShortDramaActivity.this, 16);
            card.setLayoutParams(lp);
            FrameLayout frame = new FrameLayout(ShortDramaActivity.this);
            frame.setDuplicateParentStateEnabled(true);
            ImageView img = new ImageView(ShortDramaActivity.this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackgroundColor(Ui.PANEL);
            frame.addView(img, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(ShortDramaActivity.this, 220)));
            View ring = new View(ShortDramaActivity.this);
            ring.setBackground(Ui.posterFrame(ShortDramaActivity.this));
            ring.setDuplicateParentStateEnabled(true);
            frame.addView(ring, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(ShortDramaActivity.this, 220)));
            card.addView(frame);
            TextView title = Ui.text(ShortDramaActivity.this, "", 15,
                    Color.parseColor("#F3F3F6"));
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tLp.topMargin = Ui.dp(ShortDramaActivity.this, 8);
            card.addView(title, tLp);
            TextView sub = Ui.text(ShortDramaActivity.this, "", 12.5f, TERTIARY);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(sub);
            return new Holder(card, img, title, sub);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            String name = "";
            String pic = "";
            String sub = "";
            if (search) {
                if (pos >= searchResults.size()) return;
                Movie.Video v = searchResults.get(pos);
                name = v.name == null ? "" : v.name;
                pic = v.pic;
                sub = TextUtils.isEmpty(v.note) ? sourceName : v.note;
                h.itemView.setOnClickListener(view -> {
                    closeSourceSearch();
                    openFeed(new ArrayList<>(searchResults), pos, -1, -1, 0);
                });
            } else {
                if (pos >= historyRows.size()) return;
                JSONObject row = historyRows.get(pos);
                JSONObject item = row.optJSONObject("item");
                if (item == null) return;
                name = item.optString("name", "");
                pic = item.optString("pic", "");
                String epName = row.optString("episodeName", "");
                long posMs = row.optLong("positionMs", 0);
                sub = (epName.isEmpty() ? "第" + (row.optInt("episodeIndex", 0) + 1) + "集"
                        : epName)
                        + (posMs > 0 ? " · 看到 " + (posMs / 60000) + ":"
                                + String.format(Locale.ROOT, "%02d", posMs / 1000 % 60)
                                : "");
                final String hName = name, hPic = pic;
                h.itemView.setOnClickListener(view -> {
                    Movie.Video v = new Movie.Video();
                    v.id = item.optString("id", "");
                    v.name = hName;
                    v.pic = hPic;
                    v.note = item.optString("remarks", "");
                    v.des = item.optString("content", "");
                    v.sourceKey = item.optString("sourceKey", sourceKey);
                    closeDramaHistory();
                    List<Movie.Video> queue = new ArrayList<>();
                    queue.add(v);
                    openFeed(queue, 0, row.optInt("sourceIndex", 0),
                            row.optInt("episodeIndex", 0), posMs);
                });
            }
            h.title.setText(name);
            h.sub.setText(sub);
            Ui.loadPoster(ShortDramaActivity.this, h.img, pic,
                    Ui.dp(ShortDramaActivity.this, 220),
                    Ui.dp(ShortDramaActivity.this, 220), 0);
        }
        @Override public int getItemCount() {
            return search ? searchResults.size() : historyRows.size();
        }
    }
    // ------------------------------------------------------------ 分类胶囊
    private class CategoryAdapter extends RecyclerView.Adapter<CategoryAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            Button chip;
            Holder(Button b) { super(b); chip = b; }
        }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            // 条目本身就是胶囊按钮（照首页分类行）：套一层容器再在 bind 里
            // removeAllViews 重建新按钮，焦点落点会被刷新毁掉、掉回顶导航第一行。
            Button chip = dramaChip("分类", false, false);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = Ui.dp(ShortDramaActivity.this, 10);
            chip.setLayoutParams(lp);
            return new Holder(chip);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            if (pos < 0 || pos >= categories.size()) return;
            MovieSort.SortData s = categories.get(pos);
            if (s == null) return;
            applyChip(h.chip, s.name == null ? "" : s.name, pos == categoryIndex, false);
            // 照现版：焦点划过不切换，确认才切换。只刷新旧两颗，焦点不毁。
            h.chip.setOnClickListener(v -> {
                if (pos >= 0 && pos < categories.size() && pos != categoryIndex) {
                    int old = categoryIndex;
                    categoryIndex = pos;
                    if (old >= 0) notifyItemChanged(old);
                    notifyItemChanged(pos);
                    buildSortRow();
                    loadCurrentCategory();
                }
            });
        }
        @Override public int getItemCount() { return categories.size(); }
    }

    // ------------------------------------------------------------ 内容：横幅+行架
    private class ContentAdapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        static final int TYPE_BANNER = 0;
        static final int TYPE_TITLE = 1;
        static final int TYPE_CARD = 2;
        static final int ID_BANNER_PLAY = 0xD001;
        static final int ID_BANNER_DETAIL = 0xD002;
        static final int ID_BANNER_FAV = 0xD003;

        private final List<Movie.Video> items = new ArrayList<>();
        // rows: 每项 {type, cardPos或-1, title}
        private final List<Object[]> rows = new ArrayList<>();

        int bannerCount() { return Math.min(5, items.size()); }
        List<Movie.Video> itemsSnapshot() { return new ArrayList<>(items); }
        Movie.Video bannerItem(int i) {
            return i >= 0 && i < items.size() ? items.get(i) : null;
        }
        // 行架结构确定（横幅+标题+卡，满 COLUMNS 张插「全部短剧」标题），
        // 卡数/卡位置公式直算：旧版每次方向键都线性扫全部 rows，
        // 分页越多按键越慢。
        private int skipCount() {
            return items.size() > bannerCount() + 4 ? bannerCount() : 0;
        }
        int cardCount() {
            return Math.max(0, items.size() - skipCount());
        }
        boolean isFullSpan(int pos) {
            return pos >= 0 && pos < rows.size() && (int) rows.get(pos)[0] != TYPE_CARD;
        }
        int typeAt(int pos) {
            return pos >= 0 && pos < rows.size() ? (int) rows.get(pos)[0] : -1;
        }
        int cardPosAt(int pos) {
            return pos >= 0 && pos < rows.size() ? (int) rows.get(pos)[1] : -1;
        }
        int adapterPosOfCard(int cardPos) {
            if (cardPos < 0 || cardPos >= cardCount()) return -1;
            return 2 + cardPos + (cardPos >= COLUMNS ? 1 : 0);
        }

        void setItems(List<Movie.Video> list) {
            items.clear();
            if (list != null) {
                for (Movie.Video v : list) if (v != null) items.add(v);
            }
            rebuild();
        }
        void appendItems(List<Movie.Video> list) {
            int oldRows = rows.size();
            int oldCount = items.size();
            int oldSkip = skipCount();
            if (list != null) {
                for (Movie.Video v : list) if (v != null) items.add(v);
            }
            if (oldRows == 0 || skipCount() != oldSkip) {
                // 首批或跨过横幅跳过阈值（卡映射整体平移）才全量重建
                rebuild(true, oldRows, oldSkip);
                return;
            }
            // 常规分页只增量补新行：旧版每翻一页 clear 后重造全部
            // Object[] 行（O(总条数)），且整表刷新还要恢复焦点。
            int startRow = rows.size();
            for (int i = oldCount; i < items.size(); i++) {
                int card = i - oldSkip;
                if (card == COLUMNS) rows.add(new Object[]{TYPE_TITLE, -1, "全部短剧"});
                rows.add(new Object[]{TYPE_CARD, card, items.get(i)});
            }
            if (rows.size() == startRow) return;
            Runnable notify = () ->
                    notifyItemRangeInserted(startRow, rows.size() - startRow);
            if (contentList != null && contentList.isComputingLayout()) {
                contentList.post(notify);
            } else {
                notify.run();
            }
        }
        private void rebuild() { rebuild(false, 0, 0); }
        private void rebuild(boolean append, int oldRows, int oldSkip) {
            // 刷新前记住焦点在内容区的哪一格：整表刷新会回收焦点行，
            // 焦点掉回顶导航第一行就是「下不去」。焦点不在内容区不抢。
            View cur = getCurrentFocus();
            int focusPos = cur == null ? -1 : focusedPos(contentList, cur);
            int focusCard = focusPos >= 0 ? cardPosAt(focusPos) : -1;
            boolean focusBanner = focusPos >= 0 && typeAt(focusPos) == TYPE_BANNER;
            final int restoreGen = focusNavGen;
            rows.clear();
            int skip = 0;
            if (!items.isEmpty()) {
                rows.add(new Object[]{TYPE_BANNER, -1, null});
                rows.add(new Object[]{TYPE_TITLE, -1, "热播推荐"});
                skip = items.size() > bannerCount() + 4 ? bannerCount() : 0;
                int card = 0;
                for (int i = skip; i < items.size(); i++) {
                    if (card == COLUMNS) rows.add(new Object[]{TYPE_TITLE, -1, "全部短剧"});
                    rows.add(new Object[]{TYPE_CARD, card, items.get(i)});
                    card++;
                }
            }
            final int skipFinal = skip;
            Runnable notify = () -> {
                if (append && oldRows > 0 && skipFinal == oldSkip && rows.size() > oldRows) {
                    notifyItemRangeInserted(oldRows, rows.size() - oldRows);
                } else {
                    notifyDataSetChanged();
                }
                if (focusPos >= 0 && contentList != null) {
                    contentList.post(() -> {
                        // 用户已经按方向键去全部排/顶导航了，刷新恢复不许抢回横幅
                        if (restoreGen != focusNavGen) return;
                        View now = getCurrentFocus();
                        if (now != null && focusedPos(contentList, now) < 0) return;
                        if (now != null && focusedPos(contentList, now) >= 0) return;
                        if (focusBanner && bannerCount() > 0) focusAdapterPos(0);
                        else if (focusCard >= 0 && cardCount() > 0)
                            focusCard(Math.min(focusCard, cardCount() - 1));
                    });
                }
            };
            if (contentList != null && contentList.isComputingLayout()) {
                contentList.post(notify);
            } else {
                notify.run();
            }
        }

        @Override public int getItemViewType(int pos) {
            return pos >= 0 && pos < rows.size() ? (int) rows.get(pos)[0] : TYPE_TITLE;
        }
        @Override public int getItemCount() { return rows.size(); }

        @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(
                @NonNull ViewGroup parent, int vt) {
            if (vt == TYPE_BANNER) return new BannerHolder(buildBanner());
            if (vt == TYPE_TITLE) {
                LinearLayout row = new LinearLayout(ShortDramaActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                TextView t = Ui.text(ShortDramaActivity.this, "", 21, Color.parseColor("#F3F3F6"));
                t.setTypeface(Typeface.DEFAULT_BOLD);
                row.addView(t, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                TextView hint = Ui.text(ShortDramaActivity.this, "", 13, TERTIARY);
                row.addView(hint);
                row.setTag(new TextView[]{t, hint});
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                row.setLayoutParams(lp);
                return new RecyclerView.ViewHolder(row) {};
            }
            return new CardHolder(buildCard());
        }

        private View buildCard() {
            LinearLayout card = new LinearLayout(ShortDramaActivity.this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setFocusable(true);
            card.setFocusableInTouchMode(true);
            card.setElevation(0);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = Ui.dp(ShortDramaActivity.this, 12);
            lp.bottomMargin = Ui.dp(ShortDramaActivity.this, 16);
            card.setLayoutParams(lp);
            FrameLayout frame = new FrameLayout(ShortDramaActivity.this);
            frame.setDuplicateParentStateEnabled(true);
            ImageView img = new ImageView(ShortDramaActivity.this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackgroundColor(Ui.PANEL);
            frame.addView(img, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, cardHeight()));
            // 集数压图底：静态渐变，不做实时模糊
            TextView remarks = Ui.text(ShortDramaActivity.this, "", 12, Color.WHITE);
            remarks.setSingleLine(true);
            remarks.setEllipsize(TextUtils.TruncateAt.END);
            remarks.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{Color.TRANSPARENT, Color.argb(168, 0, 0, 0)}));
            remarks.setPadding(Ui.dp(ShortDramaActivity.this, 8), Ui.dp(ShortDramaActivity.this, 24),
                    Ui.dp(ShortDramaActivity.this, 8), Ui.dp(ShortDramaActivity.this, 7));
            FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.gravity = Gravity.BOTTOM;
            frame.addView(remarks, rlp);
            View ring = new View(ShortDramaActivity.this);
            ring.setBackground(Ui.posterFrame(ShortDramaActivity.this));
            ring.setDuplicateParentStateEnabled(true);
            frame.addView(ring, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, cardHeight()));
            card.addView(frame);
            TextView title = Ui.text(ShortDramaActivity.this, "", 15, Color.parseColor("#F3F3F6"));
            title.setTypeface(Typeface.DEFAULT_BOLD);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = Ui.dp(ShortDramaActivity.this, 8);
            card.addView(title, tlp);
            TextView meta = Ui.text(ShortDramaActivity.this, " ", 12.5f, TERTIARY);
            meta.setSingleLine(true);
            meta.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(meta);
            card.setTag(new Object[]{img, remarks, title, meta});
            return card;
        }

        private class CardHolder extends RecyclerView.ViewHolder {
            CardHolder(View v) { super(v); }
        }
        private class BannerHolder extends RecyclerView.ViewHolder {
            BannerHolder(View v) { super(v); }
        }

        private View buildBanner() {
            // Koh 定：横海报铺满整幅，右小竖海报删掉，不再竖图+小图叠两层。
            FrameLayout banner = new FrameLayout(ShortDramaActivity.this);
            banner.setBackground(round(Ui.cardColor(), 0, 0, 16));
            banner.setClipToOutline(true);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(ShortDramaActivity.this, 292));
            banner.setLayoutParams(lp);
            ImageView bg = new ImageView(ShortDramaActivity.this);
            bg.setScaleType(ImageView.ScaleType.CENTER_CROP);
            banner.addView(bg, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            // 只留左侧渐变压暗保文字可读，右侧横海报原样露出，不盖整片蓝。
            View grad = new View(ShortDramaActivity.this);
            grad.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[]{Color.argb(216, 10, 22, 38), Color.argb(128, 10, 22, 38),
                            Color.TRANSPARENT}));
            banner.addView(grad, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            // 前景图右贴边满高：横图 519dp 宽整幅显示不裁，竖海报 210dp 宽
            // 满高显示不裁；都不是浮在右边的小框小海报。底图同图压暗垫满。
            ImageView fit = new ImageView(ShortDramaActivity.this);
            fit.setScaleType(ImageView.ScaleType.CENTER_CROP);
            fit.setVisibility(View.GONE);
            FrameLayout.LayoutParams fitLp = new FrameLayout.LayoutParams(
                    Ui.dp(ShortDramaActivity.this, 210), ViewGroup.LayoutParams.MATCH_PARENT);
            fitLp.gravity = Gravity.END;
            banner.addView(fit, fitLp);

            LinearLayout col = new LinearLayout(ShortDramaActivity.this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_VERTICAL);
            FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            clp.leftMargin = Ui.dp(ShortDramaActivity.this, 44);
            // 默认按竖海报 210 避让，绑横版剧照时改 519+24（见 bindBanner）
            clp.rightMargin = Ui.dp(ShortDramaActivity.this, 234);
            banner.addView(col, clp);
            LinearLayout kickerRow = new LinearLayout(ShortDramaActivity.this);
            kickerRow.setOrientation(LinearLayout.HORIZONTAL);
            kickerRow.setGravity(Gravity.CENTER_VERTICAL);
            View bar = new View(ShortDramaActivity.this);
            bar.setBackgroundColor(CHIP_CYAN);
            kickerRow.addView(bar, new LinearLayout.LayoutParams(
                    Ui.dp(ShortDramaActivity.this, 4), Ui.dp(ShortDramaActivity.this, 20)));
            TextView kicker = Ui.text(ShortDramaActivity.this, "", 16, CHIP_CYAN);
            kicker.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            klp.leftMargin = Ui.dp(ShortDramaActivity.this, 10);
            kickerRow.addView(kicker, klp);
            col.addView(kickerRow);
            TextView title = Ui.text(ShortDramaActivity.this, "", 46, Color.WHITE);
            title.setTypeface(Typeface.create(Typeface.SERIF, Typeface.BOLD));
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.topMargin = Ui.dp(ShortDramaActivity.this, 12);
            col.addView(title, tlp);
            TextView meta = Ui.text(ShortDramaActivity.this, "", 16, GOLD);
            meta.setSingleLine(true);
            meta.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.topMargin = Ui.dp(ShortDramaActivity.this, 8);
            col.addView(meta, mlp);
            TextView desc = Ui.text(ShortDramaActivity.this, "", 15, Color.argb(209, 255, 255, 255));
            desc.setSingleLine(true);
            desc.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.topMargin = Ui.dp(ShortDramaActivity.this, 6);
            col.addView(desc, dlp);
            LinearLayout btnRow = new LinearLayout(ShortDramaActivity.this);
            btnRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams brlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            brlp.topMargin = Ui.dp(ShortDramaActivity.this, 20);
            col.addView(btnRow, brlp);
            Button play = bannerButton("▶ 立即播放", true);
            play.setId(ID_BANNER_PLAY);
            Button detail = bannerButton("选集", false);
            detail.setId(ID_BANNER_DETAIL);
            Button fav = bannerButton("＋ 收藏", false);
            fav.setId(ID_BANNER_FAV);
            btnRow.addView(play);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.leftMargin = Ui.dp(ShortDramaActivity.this, 14);
            btnRow.addView(detail, blp);
            LinearLayout.LayoutParams blp2 = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp2.leftMargin = Ui.dp(ShortDramaActivity.this, 14);
            btnRow.addView(fav, blp2);
            TextView dots = Ui.text(ShortDramaActivity.this, "", 12, Color.WHITE);
            FrameLayout.LayoutParams dotsLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            dotsLp.gravity = Gravity.BOTTOM | Gravity.END;
            dotsLp.rightMargin = Ui.dp(ShortDramaActivity.this, 28);
            dotsLp.bottomMargin = Ui.dp(ShortDramaActivity.this, 22);
            banner.addView(dots, dotsLp);
            // tag[1]=前景图，tag[10]=当前图地址，tag[11]=文字列（绑时按图宽避让）
            banner.setTag(new Object[]{bg, fit, kicker, title, meta, desc, play, detail, fav, dots, "", col});
            View.OnFocusChangeListener focusWatch = (v, f) -> {
                bannerFocused = f || isDescendant(banner, getCurrentFocus());
                v.refreshDrawableState();
            };
            play.setOnFocusChangeListener(focusWatch);
            detail.setOnFocusChangeListener(focusWatch);
            fav.setOnFocusChangeListener(focusWatch);
            return banner;
        }

        private Button bannerButton(String text, boolean primary) {
            Button b = new Button(ShortDramaActivity.this);
            b.setFocusable(true);
            b.setFocusableInTouchMode(true);
            b.setText(text);
            b.setAllCaps(false);
            b.setTextSize(Ui.sp(ShortDramaActivity.this, 16));
            b.setTypeface(Typeface.DEFAULT_BOLD);
            b.setTextColor(new ColorStateList(
                    new int[][]{{android.R.attr.state_focused}, {}},
                    new int[]{DARK_TEXT, Color.WHITE}));
            StateListDrawable s = new StateListDrawable();
            s.addState(new int[]{android.R.attr.state_focused},
                    round(Ui.focusColor(), Ui.focusColor(), Ui.dp(ShortDramaActivity.this, 2), 999));
            // 立即播放未聚焦绝不白底/浅青底：深海军底+青边+白字，
            // 白底只代表真焦点，焦点在选集时一眼能分清。
            s.addState(new int[]{}, round(primary ? Ui.heroColor()
                            : Color.argb(179, 28, 47, 71),
                    primary ? CHIP_CYAN : Color.argb(140, 255, 255, 255),
                    Ui.dp(ShortDramaActivity.this, primary ? 2 : 1), 999));
            b.setBackground(s);
            b.setStateListAnimator(null);
            b.setElevation(0);
            b.setMinWidth(0);
            b.setMinHeight(0);
            b.setPadding(Ui.dp(ShortDramaActivity.this, 30), Ui.dp(ShortDramaActivity.this, 11),
                    Ui.dp(ShortDramaActivity.this, 30), Ui.dp(ShortDramaActivity.this, 11));
            return b;
        }

        @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder h, int pos) {
          try { bindRow(h, pos); } catch (Throwable ignored) {}
        }

        private void bindRow(@NonNull RecyclerView.ViewHolder h, int pos) {
            if (pos < 0 || pos >= rows.size()) return;
            Object[] row = rows.get(pos);
            int type = (int) row[0];
            if (type == TYPE_TITLE) {
                TextView[] tvs = (TextView[]) h.itemView.getTag();
                tvs[0].setText((String) row[2]);
                tvs[1].setText("热播推荐".equals(row[2]) ? "左右选片 · 下键翻行" : "");
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) h.itemView.getLayoutParams();
                lp.topMargin = Ui.dp(ShortDramaActivity.this, "热播推荐".equals(row[2]) ? 18 : 6);
                lp.bottomMargin = Ui.dp(ShortDramaActivity.this, 12);
                return;
            }
            if (type == TYPE_BANNER) {
                bindBanner(h.itemView);
                return;
            }
            Movie.Video v = (Movie.Video) row[2];
            if (v == null) return;
            int cardPos = (int) row[1];
            // 末列不留右距：每张卡都带 12dp 右距时末列比其它列窄、
            // 右边还多一条空带，与横幅/标题右缘对不齐。回收复用
            // 必须每次绑都重设，末列 0、其余 12。
            if (h.itemView.getLayoutParams() instanceof RecyclerView.LayoutParams) {
                RecyclerView.LayoutParams cardLp =
                        (RecyclerView.LayoutParams) h.itemView.getLayoutParams();
                int wantRight = cardPos % COLUMNS == COLUMNS - 1
                        ? 0 : Ui.dp(ShortDramaActivity.this, 12);
                if (cardLp.rightMargin != wantRight) {
                    cardLp.rightMargin = wantRight;
                    h.itemView.setLayoutParams(cardLp);
                }
            }
            Object[] parts = (Object[]) h.itemView.getTag();
            ImageView img = (ImageView) parts[0];
            TextView remarks = (TextView) parts[1];
            TextView title = (TextView) parts[2];
            TextView meta = (TextView) parts[3];
            title.setText(v.name == null ? "" : v.name);
            remarks.setText(v.note == null ? "" : v.note);
            remarks.setVisibility(TextUtils.isEmpty(v.note) ? View.GONE : View.VISIBLE);
            String metaText = joinMeta(v.type, v.year > 0 ? String.valueOf(v.year) : v.yearText);
            meta.setText(metaText.isEmpty() ? " " : metaText);
            Ui.loadPoster(ShortDramaActivity.this, img, v.pic,
                    cardWidth(), cardHeight(), 0xFF222228);
            h.itemView.setOnClickListener(view -> {
                lastCardPos = cardPos;
                openItem(v, true);
            });
            h.itemView.setOnFocusChangeListener((view, focused) -> {
                if (focused) lastCardPos = cardPos;
            });
        }

        private void bindBanner(View banner) {
            if (items.isEmpty() || bannerCount() <= 0) return;
            bannerIndex = Math.max(0, Math.min(bannerIndex, bannerCount() - 1));
            Movie.Video v = items.get(bannerIndex);
            if (v == null) return;
            Object[] p = (Object[]) banner.getTag();
            ImageView bg = (ImageView) p[0];
            TextView kicker = (TextView) p[2];
            TextView title = (TextView) p[3];
            TextView meta = (TextView) p[4];
            TextView desc = (TextView) p[5];
            Button play = (Button) p[6];
            Button detail = (Button) p[7];
            Button fav = (Button) p[8];
            TextView dots = (TextView) p[9];
            String catName = categoryIndex >= 0 && categoryIndex < categories.size()
                    ? categories.get(categoryIndex).name : "";
            kicker.setText("今日热播" + (TextUtils.isEmpty(catName) ? "" : " · " + catName));
            title.setText(v.name == null ? "" : v.name);
            meta.setText(joinMeta(v.note, v.year > 0 ? String.valueOf(v.year) : v.yearText, v.type));
            desc.setText(v.des == null ? "" : v.des);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < bannerCount(); i++) sb.append(i == bannerIndex ? "● " : "○ ");
            dots.setText(sb.toString().trim());
            // 横幅图：优先横版剧照 backdrop（vod_pic_slide），没有才用 pic。
            // 旧版拿竖海报 pic 硬裁 1224×292 只剩中间一条，人头标题全切。
            // 现在前景图右贴边满高整幅显示：横图 519dp 宽（16:9 不裁），
            // 竖海报 210dp 宽满高不裁；底图同图小图压暗垫满整幅。
            String pic = !TextUtils.isEmpty(v.backdrop) ? v.backdrop : v.pic;
            boolean isBackdrop = !TextUtils.isEmpty(v.backdrop);
            if (TextUtils.isEmpty(pic)) {
                for (int i = 0; i < bannerCount(); i++) {
                    Movie.Video cand = items.get((bannerIndex + i) % bannerCount());
                    if (cand == null) continue;
                    if (!TextUtils.isEmpty(cand.backdrop)) {
                        pic = cand.backdrop; isBackdrop = true; break;
                    }
                    if (!TextUtils.isEmpty(cand.pic)) { pic = cand.pic; break; }
                }
            }
            ImageView fit = (ImageView) p[1];
            p[10] = pic == null ? "" : pic;
            Object model = Ui.picModel(pic);
            // 横幅先定框：绑时按已知类型定前景宽（横版剧照 519、
            // 竖海报 210），文字列右距同步避开图宽。解码回调绝不
            // 再改宽/改缩放——旧版图到了才放宽，文字先压图、图
            // 到后整幅跳一下。无 backdrop 标记的横图按竖框裁，
            // 不为它回调改框。
            final int fitWdp = isBackdrop ? 519 : 210;
            FrameLayout.LayoutParams fitLp =
                    (FrameLayout.LayoutParams) fit.getLayoutParams();
            fitLp.width = Ui.dp(ShortDramaActivity.this, fitWdp);
            fitLp.gravity = Gravity.END;
            fit.setLayoutParams(fitLp);
            if (p.length > 11 && p[11] instanceof View) {
                FrameLayout.LayoutParams colLp = (FrameLayout.LayoutParams)
                        ((View) p[11]).getLayoutParams();
                int wantRight = Ui.dp(ShortDramaActivity.this,
                        model == null ? 44 : fitWdp + 24);
                if (colLp.rightMargin != wantRight) {
                    colLp.rightMargin = wantRight;
                    ((View) p[11]).setLayoutParams(colLp);
                }
            }
            if (model == null) {
                Glide.with(ShortDramaActivity.this).clear(bg);
                Glide.with(ShortDramaActivity.this).clear(fit);
                bg.setImageDrawable(null);
                fit.setVisibility(View.GONE);
            } else {
                int bh = Ui.dp(ShortDramaActivity.this, 292);
                // 底图按横幅实际宽解码再压暗：旧版 96 小图拉满整幅
                // 糊成一片。不做实时模糊保流畅，但不拿小图硬拉。
                bg.setColorFilter(Color.argb(150, 10, 22, 38),
                        android.graphics.PorterDuff.Mode.SRC_OVER);
                int bgW = Math.max(Ui.dp(ShortDramaActivity.this, 519),
                        Ui.realMetrics(ShortDramaActivity.this).widthPixels);
                Glide.with(ShortDramaActivity.this).load(model)
                        .override(Ui.lite32() ? 640 : Ui.imgDim(bgW), Ui.imgDim(bh))
                        .format(com.bumptech.glide.load.DecodeFormat.PREFER_RGB_565)
                        .placeholder(new android.graphics.drawable.ColorDrawable(
                                Ui.cardColor()))
                        .error(new android.graphics.drawable.ColorDrawable(
                                Ui.cardColor()))
                        .dontAnimate().centerCrop().into(bg);
                fit.setVisibility(View.VISIBLE);
                fit.setScaleType(ImageView.ScaleType.CENTER_CROP);
                Glide.with(ShortDramaActivity.this).load(model)
                        .override(Ui.imgDim(Ui.dp(ShortDramaActivity.this, fitWdp)), Ui.imgDim(bh))
                        .placeholder(new android.graphics.drawable.ColorDrawable(
                                Ui.cardColor()))
                        .error(new android.graphics.drawable.ColorDrawable(
                                Ui.cardColor()))
                        .dontAnimate().centerCrop()
                        .into(fit);
                // 预解码下一张，切图不闪（32 位轻量档不预解码）
                if (!Ui.lite32() && bannerCount() > 1) {
                    Movie.Video nv = items.get((bannerIndex + 1) % bannerCount());
                    String npic = nv == null ? ""
                            : (!TextUtils.isEmpty(nv.backdrop) ? nv.backdrop : nv.pic);
                    Object next = Ui.picModel(npic);
                    if (next != null) Glide.with(ShortDramaActivity.this).load(next)
                            .override(Ui.imgDim(Ui.dp(
                                            ShortDramaActivity.this, 519)),
                                    Ui.imgDim(bh))
                            .preload();
                }
            }
            play.setOnClickListener(view -> openItem(v, true));
            detail.setOnClickListener(view -> openItem(v, false));
            // 横幅收藏回读：A 键 + Room 任一有记录都显示已收藏，可取消
            fav.setText(isDramaFavorite(v) ? "♥ 已收藏" : "＋ 收藏");
            fav.setOnClickListener(view -> {
                boolean now = toggleDramaFavorite(v, 0, 0);
                fav.setText(now ? "♥ 已收藏" : "＋ 收藏");
                Toast.makeText(ShortDramaActivity.this,
                        now ? "已收藏" : "已取消收藏", Toast.LENGTH_SHORT).show();
            });
        }

        private String joinMeta(String... parts) {
            StringBuilder sb = new StringBuilder();
            for (String s : parts) {
                if (TextUtils.isEmpty(s)) continue;
                if (sb.length() > 0) sb.append(" · ");
                sb.append(s);
            }
            return sb.toString();
        }
    }
}
