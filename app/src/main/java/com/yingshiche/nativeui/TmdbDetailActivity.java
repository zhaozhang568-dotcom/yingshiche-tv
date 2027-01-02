package com.yingshiche.nativeui;

import android.content.Intent;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.graphics.Bitmap;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.cache.RoomDataManger;
import com.github.tvbox.osc.data.AppDataManager;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * TMDB 详情页，照现版 A 横屏版式（TmdbLandscapeLayout，样式一默认）全搬原生 View：
 * 整屏无字剧照固定背景（w1280，滚动渐压暗，无模糊）、左下信息列（边距 56/40dp、
 * 文宽屏宽 38% 钳 340–520dp，字标 0.78 文宽×88dp 或片名 34sp，类型签+评分+年份·
 * 类型·时长，简介两行，多平台评分行，46dp 白色「搜索播放」主按钮）；
 * 分区顺序照 A：分集（季胶囊+288dp 16:9 卡）→ 演员（92dp 宽、84dp 圆头像）→
 * 主创团队 → 全部季（128×192）→ 剧照（320dp 16:9）→
 * 猜你喜欢/相似推荐（136×204）→ 关于（简介全文+资料表）。
 * 数据走现有 TMDB Token/代理（HeroArt.token/apiBase/img，键与 A 同名）：
 * 主详情一次 append credits,images,external_ids,recommendations,similar,
 * keywords（A 分路请求，字段等价、少往返保流畅），季详情按需拉；
 * 评分复用 MdbRatings/DoubanRatings（同 DetailActivity 消费方式）。
 * 豆瓣条目照 A：先进本页，先按片名+年份精确匹配 TMDB，匹配上走 TMDB 详情，
 * 未匹配用豆瓣资料填充（种子数据即时首屏 + 豆瓣条目详情补简介/演职）。
 * 没填 Token/加载失败：明说原因，种子资料照常显示，「搜索播放」照常可用，不白屏。
 * 无 Compose、无毛玻璃/阴影/动画；焦点原生白框只圈图，返回回原卡（上一页不重建）。
 */
public class TmdbDetailActivity extends TvActivity {
    private final Handler main = new Handler(Looper.getMainLooper());
    // 队列有界：旧版固定池+无界队列，详情/评分/季/家长指导任务
    // 可无限堆；满了丢最旧排队任务（代次守卫本就会作废旧任务）。
    private final ExecutorService io =
            new java.util.concurrent.ThreadPoolExecutor(
                    Ui.lite32() ? 2 : 4, Ui.lite32() ? 2 : 4,
                    60, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(48),
                    r -> {
                        Thread t = new Thread(r, "tmdb-detail-io");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor
                            .DiscardOldestPolicy());

    // 页底跟全局主题（样式二固定主题底不取色换底，取色只压暗）
    private static final int GUTTER = 56;         // 照 A Gutter
    private static final int ROW_HERO = 0, ROW_NOTICE = 1, ROW_EPISODES = 2,
            ROW_CAST = 3, ROW_CREW = 4, ROW_SEASONS = 5,
            ROW_STILLS = 7, ROW_RECS = 8, ROW_SIMILAR = 9, ROW_ABOUT = 10,
            ROW_TEAM = 11, ROW_GUIDE = 12, ROW_GENRES = 13, ROW_GALLERY = 14,
            ROW_STUDIO = 15;
    // 样式二照 A TmdbStyle2Page/Layout 横屏数值（1280×720dp 画布）
    
    private static final int S2_HERO_H = 587; // 720×0.76+40
    private boolean style2 = false;
    private static final int KIND_CARD = 0, KIND_CHIP = 1, KIND_HERO = 2;
    // hero 焦点稳定标识：数据回来 logo/简介出现会移位，按标识恢复不按旧序号
    private static final int HERO_LOGO = 0, HERO_OVERVIEW = 1, HERO_PLAY = 2,
            HERO_CYCLE = 3, HERO_FAV = 4, HERO_EDIT = 5, HERO_DOTS = 6;

    // ---- 种子（推荐页条目即时首屏） ----
    private int tmdbId = 0;
    private boolean isMovie = true;
    private String seedTitle = "", seedYear = "", seedPoster = "", seedBackdrop = "";
    private String seedLogo = "", seedGenre = "", seedDesc = "", seedSub = "";
    private String seedEpisodes = "", doubanId = "";
    private boolean doubanRecommend = false; // 豆瓣荐片入口：搜索播放全站搜
    private double seedRating = 0, seedDoubanRating = 0;

    // ---- 详情数据 ----
    private static class Person {
        int id; String name = "", role = "", subtitle = "", avatar = "";
    }
    private static class Season {
        int number, episodeCount; String name = "", poster = "", airDate = "";
    }
    private static class Episode {
        int number, runtime; String name = "", overview = "", still = "", airDate = "";
        double vote;
    }
    private static class Work {
        int id; boolean movie; String title = "", poster = "", backdrop = "";
        String year = "", overview = ""; double vote;
    }
    private String title = "", tagline = "", overview = "", date = "", year = "";
    private String backdrop = "", poster = "", logo = "", imdbId = "";
    private final List<String> genres = new ArrayList<>();
    private final List<String> companies = new ArrayList<>();
    private final List<String> keywords = new ArrayList<>();
    private double vote = 0;
    private int runtimeMin = 0, epRuntimeMin = 0, numSeasons = 0, numEpisodes = 0;
    private final List<Person> cast = new ArrayList<>();
    private final List<Person> crew = new ArrayList<>();
    private final List<Season> seasons = new ArrayList<>();
    private final List<String> stills = new ArrayList<>();
    private final List<Work> recs = new ArrayList<>();
    private final List<Work> similar = new ArrayList<>();
    private final Map<Integer, List<Episode>> seasonEpisodes = new HashMap<>();
    private int selectedSeason = -1;
    private boolean seasonLoading = false, detailLoaded = false, doubanLoaded = false;
    private int seasonLoadingNumber = -1, pendingSeason = -1;
    private boolean pendingSeasonFocus = false;
    private String notice = "";
    private boolean noticeRetry = false;
    private JSONArray ratings = null;
    // 样式二专属数据
    private String country = "", certification = "", studioName = "", studioLogo = "";
    private int studioId = 0, heroIndex = 0, galleryTab = 0;
    private final List<String> heroSlides = new ArrayList<>();
    private final List<String> galleryBackdrops = new ArrayList<>();
    private final List<String> galleryPosters = new ArrayList<>();
    private final List<String> galleryLogos = new ArrayList<>(); // path 原值
    private final List<String[]> parentalGuide = new ArrayList<>(); // 类别,程度,票,总票
    private String lockedLogoPath = "";

    private static class Row {
        final int type; int count = 0;
        Row(int type) { this.type = type; }
    }
    private final List<Row> rows = new ArrayList<>();
    private List<String> lastRowSigs = new ArrayList<>();

    private RecyclerView list;
    private RowAdapter adapter;
    private ImageView backdropIv;
    private View darkenView;
    private FrameLayout rootView;
    private View scrimView, vgradView;
    // 取色页底（照 A sampleArtworkColors seam）：头图下沿加权色压暗，固定色兜底
    private int pageColor = 0;
    private String coloredBackdrop = "";
    private static final Map<String, Integer> COLOR_CACHE =
            new java.util.LinkedHashMap<String, Integer>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, Integer> e) {
                    return size() > 64; // LRU 淘汰，不整表清空重取色
                }
            };
    // 收藏/编辑匹配：带站源进页用 vodRef（照 A），推荐进页用 TMDB 伪源进收藏页
    private String vodSourceKey = "", vodId = "", vodName = "", vodPic = "";
    private boolean favoriteSaved = false, favoriteLoaded = false;
    private Button favBtn;
    private int heroPlayPos = 0;
    private TextView topTitle;
    private ImageView topLogoIv;
    private String topLogoUrl = null;
    private String keywordTitle = "";
    // 样式二 hero 常驻视图：数据分批回来只原地更新，绝不整树重绑毁焦点/闪帧
    private FrameLayout hero2Root;
    private ImageView hero2LogoIv;
    private TextView hero2TitleTv, hero2MetaTv, hero2CertTv, hero2RtTv, hero2OverviewTv;
    private LinearLayout hero2RatingsBox, hero2Dots;
    private Button hero2PlayBtn, hero2CycleBtn, hero2EditBtn;
    private String hero2LogoUrl = null;
    private Button backBtn;
    private FrameLayout overlay;
    private int generation = 0;
    private boolean initialFocusDone = false;
    private boolean userNavigated = false; // 用户没动过键前，焦点定「搜索播放」
    private boolean playFocusSettled = false; // 播放钮已成功定焦过一次
    private int[] overlayReturnTag = null;
    private int overlayReturnType = -1;
    private int stillIndex = -1;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        overridePendingTransition(0, 0);
        Intent in = getIntent();
        tmdbId = in.getIntExtra("tmdbId", 0);
        isMovie = in.getBooleanExtra("isMovie", true);
        seedTitle = str(in, "title");
        seedYear = str(in, "year");
        seedPoster = str(in, "poster");
        seedBackdrop = str(in, "backdrop");
        seedLogo = str(in, "logo");
        seedGenre = str(in, "genre");
        seedDesc = str(in, "desc");
        seedSub = str(in, "sub");
        seedEpisodes = str(in, "episodes");
        doubanId = str(in, "doubanId");
        doubanRecommend = in.getBooleanExtra("doubanRecommend", false);
        vodSourceKey = str(in, "sourceKey");
        vodId = str(in, "vodId");
        vodName = str(in, "vodName");
        if (vodName.isEmpty()) vodName = str(in, "name");
        vodPic = str(in, "vodPic");
        if (vodPic.isEmpty()) vodPic = str(in, "pic");
        keywordTitle = str(in, "keyword");
        seedRating = in.getDoubleExtra("rating", 0);
        seedDoubanRating = in.getDoubleExtra("doubanRating", 0);
        style2 = Prefs.bool("tmdbIntegrationEnabled", true)
                && Prefs.bool("tmdbInlinePlaybackStyle2Enabled", false);
        // 工具名数据入口清：种子/站源/关键词里混的工具条目名入口即丢，
        // 后面标题/搜索/收藏全链拿不到；再退到真名兜底。
        seedTitle = cleanTopTitle(seedTitle);
        vodName = cleanTopTitle(vodName);
        keywordTitle = cleanTopTitle(keywordTitle);
        // 种子名可能是站源工具条目名（如「摸鱼弹幕搜索」），不是片名：
        // 入口即清洗，退到站源条目真名；左上动态剧名只显真片名。
        if (cleanTopTitle(seedTitle).isEmpty()
                && !cleanTopTitle(vodName).isEmpty()) seedTitle = vodName;
        // 种子名就是站源名/工具名（如「摸鱼弹幕搜索」）时不是片名，
        // 退到搜索关键词（用户搜的剧名），左上动态剧名显它。
        if (isToolName(seedTitle) && !cleanTopTitle(keywordTitle).isEmpty())
            seedTitle = keywordTitle;
        if (isToolName(vodName) && !cleanTopTitle(keywordTitle).isEmpty())
            vodName = keywordTitle;
        title = cleanTopTitle(seedTitle);
        year = seedYear;
        poster = seedPoster;
        backdrop = seedBackdrop; // 竖海报带字不当横图，右上不冒重复剧名
        logo = seedLogo;
        overview = seedDesc;
        vote = seedRating;
        if (!seedGenre.isEmpty())
            for (String g : seedGenre.split("\\s*/\\s*")) if (!g.isEmpty()) genres.add(g);
        // 首帧种子补齐：预取/首页刮削已查到的素材直接上首屏，
        // 横图/logo/简介/评分不用等详情分批回来（进页即加载完的样子）。
        HeroArt.init(this);
        HeroArt art = HeroArt.cachedByKey(this, vodSourceKey, vodId);
        if (art != null && art.tmdbId > 0) {
            // 已刮到的 TMDB id 直接用：历史入口不再靠现搜匹配，
            // 搜索一抖就整页加载失败（九重紫蓝屏即此链）。
            if (tmdbId <= 0) {
                tmdbId = art.tmdbId;
                isMovie = art.isMovie;
            }
            if (backdrop.isEmpty()) backdrop = art.backdrop;
            if (logo.isEmpty()) logo = art.logo;
            if (overview.isEmpty()) overview = art.overview;
            if (tagline.isEmpty()) tagline = art.tagline;
            if (year.isEmpty()) year = art.year;
            if (vote <= 0 && !art.rating.isEmpty()) {
                try { vote = Double.parseDouble(art.rating); }
                catch (Throwable ignored) {}
            }
            if (genres.isEmpty() && !art.genres.isEmpty())
                for (String g : art.genres.split("\\s*/\\s*"))
                    if (!g.isEmpty()) genres.add(g);
            if (poster.isEmpty()) poster = art.poster;
        }
        buildUi();
        rebuildRows();
        load();
    }

    private static String str(Intent in, String key) {
        String v = in.getStringExtra(key);
        return v == null ? "" : v;
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 窗口获焦时框架可能先给 Logo/返回钮；用户没动过方向键就
        // 立刻收回搜索播放。动过之后绝不抢（照 A 只入口落焦）。
        if (hasFocus && style2 && initialFocusDone && !userNavigated
                && overlay.getVisibility() != View.VISIBLE) ensurePlayFocus();
    }

    @Override
    protected void onDestroy() {
        generation++;
        io.shutdownNow();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 界面骨架
    private void buildUi() {
        pageColor = Ui.BG;
        // 窗口背景与根布局同色（主题底），
        // 进页/滚动露边就是一圈蓝空。
        getWindow().setBackgroundDrawable(
                new android.graphics.drawable.ColorDrawable(pageColor));
        FrameLayout root = new FrameLayout(this);
        rootView = root;
        root.setBackgroundColor(pageColor);
        // 样式二进页定焦照 A：只有「搜索播放」一个落焦权威。hero 绑好前
        // 先封子孙焦点，窗口初始焦点不许抢先落 Logo/返回钮再跳播放；
        // bindHero2 解封并同步落焦（首帧前完成，不闪）。
        if (style2) root.setDescendantFocusability(
                ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        backdropIv = new ImageView(this);
        backdropIv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(backdropIv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        applyBackdrop();
        // 左下暗角托文字（照 A 径向暗角的原生等价：左下渐变实色块，无模糊）
        // 样式二照 A 横屏双渐变：左→右 pageColor .84/.46/.08/0 + 上→下压暗
        View scrim = new View(this);
        scrimView = scrim;
        scrim.setBackground(scrimGradient());
        root.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (style2) {
            View vgrad = new View(this);
            vgradView = vgrad;
            vgrad.setBackground(vgradGradient());
            FrameLayout.LayoutParams vlp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, S2_HERO_H + 144));
            root.addView(vgrad, vlp);
        }
        darkenView = new View(this);
        darkenView.setBackgroundColor(pageColor);
        darkenView.setAlpha(0f);
        root.addView(darkenView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        list = new RecyclerView(this);
        list.setLayoutManager(new LinearLayoutManager(this));
        Ui.tune(list);
        adapter = new RowAdapter();
        list.setAdapter(adapter);
        list.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                // 照 A：滚动进度 / (屏高×0.75)，背景压暗 0.62，顶栏标题淡入；只改 alpha 不动画
                float heroPx = Ui.dp(TmdbDetailActivity.this, style2 ? S2_HERO_H : 720);
                float progress = Math.max(0f, Math.min(1f,
                        rv.computeVerticalScrollOffset() / (heroPx * 0.75f)));
                darkenView.setAlpha(progress * (style2 ? 0.9f : 0.62f));
                // 样式二 pin 108dp：顶栏标题提前淡入（照 A）
                float titleAlpha = style2 ? 1f
                        : Math.max(0f, Math.min(1f, (progress - 0.25f) / 0.35f));
                topTitle.setAlpha(titleAlpha);
                boolean logoShown = style2 && topLogoIv != null
                        && topLogoIv.getVisibility() == View.VISIBLE;
                topTitle.setVisibility(!logoShown && titleAlpha > 0f
                        ? View.VISIBLE : View.INVISIBLE);
            }
        });
        root.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 浮动顶栏（照 A TopControls：左 44/右 32/上下 12，38dp 圆钮）
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        // 样式二顶栏：左右 gutter 56、上 9 下 8、40dp 圆钮（照 A）
        top.setPadding(Ui.dp(this, style2 ? GUTTER : GUTTER - 12),
                Ui.dp(this, style2 ? 9 : 12),
                Ui.dp(this, style2 ? GUTTER : 32), Ui.dp(this, style2 ? 8 : 12));
        backBtn = new Button(this);
        backBtn.setText("‹");
        backBtn.setAllCaps(false);
        backBtn.setTextSize(Ui.sp(this, 20));
        backBtn.setGravity(Gravity.CENTER);
        backBtn.setIncludeFontPadding(false);
        backBtn.setPadding(0, 0, 0, Ui.dp(this, 2));
        backBtn.setMinWidth(0); backBtn.setMinHeight(0);
        backBtn.setMinimumWidth(0); backBtn.setMinimumHeight(0);
        backBtn.setStateListAnimator(null);
        backBtn.setElevation(0);
        backBtn.setTextColor(Ui.capsuleTextColor(Color.WHITE));
        StateListDrawable round = new StateListDrawable();
        round.addState(new int[]{android.R.attr.state_focused},
                circleBg(Ui.focusColor(), Ui.focusColor()));
        round.addState(new int[]{},
                circleBg(Color.argb(56, 0, 0, 0), Color.argb(41, 255, 255, 255)));
        backBtn.setBackground(round);
        backBtn.setContentDescription("返回");
        backBtn.setOnClickListener(v -> finish());
        int navBtn = style2 ? 40 : 38;
        top.addView(backBtn, new LinearLayout.LayoutParams(
                Ui.dp(this, navBtn), Ui.dp(this, navBtn)));
        // 顶栏不拿入口种子名（可能是站源工具条目名如「摸鱼弹幕搜索」），
        // 只显详情真实片名；首屏隐藏，滚动后才淡入
        // 样式二左上动态剧名：进页首帧即显真片名，数据回来随真名更新
        topTitle = oneLine(displayTitle(), style2 ? 14 : 17, Color.WHITE, true);
        topTitle.setAlpha(style2 ? 1f : 0f);
        topTitle.setVisibility(style2 ? View.VISIBLE : View.INVISIBLE);
        // 样式二左上与海报 Logo 同一张图（艺术字），无 Logo 才退纯文字剧名
        topLogoIv = new ImageView(this);
        topLogoIv.setScaleType(ImageView.ScaleType.FIT_START);
        topLogoIv.setAdjustViewBounds(true);
        topLogoIv.setVisibility(View.GONE);
        // 样式二左上剧名/艺术字小logo不要（Koh 2026-12-27），hero大字保留；
        // 顶栏只留返回+弹性空位。样式一顶栏剧名照旧。
        if (!style2) {
            LinearLayout.LayoutParams tllp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 28));
            tllp.leftMargin = Ui.dp(this, 8);
            top.addView(topLogoIv, tllp);
            LinearLayout.LayoutParams ttlp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            ttlp.leftMargin = Ui.dp(this, 14);
            top.addView(topTitle, ttlp);
        } else {
            topTitle.setVisibility(View.GONE);
            topLogoIv.setVisibility(View.GONE);
            top.addView(new View(this), new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        syncTopTitle();
        // 右上摸鱼暗斑已撤：背景图是 TMDB 横图没水印，不无条件盖暗斑
        // 遮画面；工具名在数据入口清（onCreate/parseDetail），不靠遮。
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP;
        root.addView(top, topLp);
        // 右上摸鱼标全局删（Koh 2026-12-27 真机）：
        // 本仓顶栏只建返回/剧名/logo，鱼标来路不在本仓；绘制前强制
        // 顶栏只许这三件，多出的孩子画出来之前摘掉，不闪现。
        top.getViewTreeObserver().addOnPreDrawListener(() -> {
            for (int i = top.getChildCount() - 1; i >= 0; i--) {
                View c = top.getChildAt(i);
                if (c != backBtn && c != topTitle && c != topLogoIv
                        && c.getClass() != View.class)
                    top.removeViewAt(i);
            }
            return true;
        });

        overlay = new FrameLayout(this);
        overlay.setBackgroundColor(pageColor);
        overlay.setVisibility(View.GONE);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    private GradientDrawable circleBg(int fill, int stroke) {
        GradientDrawable d = (fill == Ui.focusColor() || stroke == Ui.focusColor())
                ? Ui.focusDrawable() : new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(fill);
        d.setStroke(Math.max(1, Ui.dp(this, 0.5f)), stroke);
        return d;
    }

    private String appliedBackdrop = null;

    private void applyBackdrop() {
        // 样式二绝不拿竖海报铺底：竖图 centerCrop 铺满再换横图必跳变，
        // 无横图就清空留主题纯底（与窗口/根同色，不蓝空）。
        // 样式一保留种子海报铺底（搜索入口无横图时进页即有图）。
        String url = backdrop == null || backdrop.isEmpty()
                ? (style2 ? "" : poster) : backdrop;
        if (url != null && url.equals(appliedBackdrop)) return;
        appliedBackdrop = url;
        if (url == null || url.isEmpty()) {
            backdropIv.setTag(null);
            backdropIv.setImageDrawable(new android.graphics.drawable.ColorDrawable(
                    YscFestivalSplash.backgroundAsset() != null
                            ? Color.TRANSPARENT : pageColor));
            return;
        }
        // 直连加载（与 TMDB API 同路）；全失败清标记，下次重建行重试，
        // 不再一次失败永久蓝空。
        Ui.loadDirectImage(this, backdropIv, url,
                Ui.dp(this, 960), Ui.dp(this, 540),
                () -> appliedBackdrop = null);
        // 样式二页底固定主题底，不取色换底（取色把底换成图色，
        // 与窗口/渐变对不上就是蓝空）；取色只样式一。
        if (!style2) samplePageColor(url);
    }

    private GradientDrawable scrimGradient() {
        int r = Color.red(pageColor), g = Color.green(pageColor),
                b = Color.blue(pageColor);
        return style2
                ? new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                        new int[]{Color.argb(214, r, g, b),
                                Color.argb(117, r, g, b),
                                Color.argb(20, r, g, b), Color.TRANSPARENT})
                : new GradientDrawable(GradientDrawable.Orientation.BL_TR,
                        new int[]{Color.argb(225, r, g, b),
                                Color.argb(140, r, g, b), Color.TRANSPARENT});
    }

    private GradientDrawable vgradGradient() {
        int r = Color.red(pageColor), g = Color.green(pageColor),
                b = Color.blue(pageColor);
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.argb(41, 0, 0, 0), Color.TRANSPARENT,
                        Color.argb(163, r, g, b), pageColor});
    }

    private void applyPageColor(int color) {
        if (style2) return; // 样式二固定主题底，取色不换底
        if (color == pageColor) return;
        pageColor = color;
        if (YscFestivalSplash.backgroundAsset() == null) {
            getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(pageColor));
            if (rootView != null) rootView.setBackgroundColor(pageColor);
        }
        if (darkenView != null) darkenView.setBackgroundColor(pageColor);
        if (scrimView != null) scrimView.setBackground(scrimGradient());
        if (vgradView != null) vgradView.setBackground(vgradGradient());
        if (overlay != null && overlay.getVisibility() != View.VISIBLE)
            overlay.setBackgroundColor(pageColor);
    }

    /**
     * 取色照 A sampleArtworkColors seam：小图下沿 12% 带加权平均，
     * 红×0.45 绿/蓝×0.38 压暗成页底。后台采样、按图缓存，不卡滚动。
     */
    private void samplePageColor(String url) {
        if (url == null || url.isEmpty() || url.equals(coloredBackdrop)) return;
        coloredBackdrop = url;
        Integer cached;
        synchronized (COLOR_CACHE) { cached = COLOR_CACHE.get(url); }
        if (cached != null) { applyPageColor(cached); return; }
        io.execute(() -> {
            try {
                Object model = Ui.picModel(url);
                if (model == null) return;
                Bitmap bmp = Glide.with(getApplicationContext()).asBitmap()
                        .load(model).override(96, 54).submit().get();
                if (bmp == null) return;
                int w = bmp.getWidth(), h = bmp.getHeight();
                int start = Math.max(0, h - (int) (h * 0.12f));
                long rr = 0, gg = 0, bb = 0, weight = 0;
                int[] px = new int[w];
                for (int y = start; y < h; y++) {
                    bmp.getPixels(px, 0, w, 0, y, w, 1);
                    for (int x = 0; x < w; x++) {
                        int a = px[x] >>> 24;
                        if (a == 0) continue;
                        rr += ((px[x] >> 16) & 255) * (long) a;
                        gg += ((px[x] >> 8) & 255) * (long) a;
                        bb += (px[x] & 255) * (long) a;
                        weight += a;
                    }
                }
                if (weight == 0) return;
                int color = Color.rgb(
                        (int) (rr / (float) weight * 0.45f),
                        (int) (gg / (float) weight * 0.38f),
                        (int) (bb / (float) weight * 0.38f));
                synchronized (COLOR_CACHE) {
                    COLOR_CACHE.put(url, color);
                }
                main.post(() -> {
                    if (!isFinishing() && url.equals(coloredBackdrop))
                        applyPageColor(color);
                });
            } catch (Throwable ignored) {}
        });
    }

    // ---------------------------------------------------------------- 数据加载
    private void load() {
        final int gen = ++generation;
        fetchRatings(); // 豆瓣评分与详情并行，不等详情回来才拉
        io.execute(() -> {
            try {
                if (tmdbId <= 0 && HeroArt.active()) matchTmdbByTitle();
                if (tmdbId > 0 && HeroArt.active()) {
                    JSONObject d;
                    try {
                        d = new JSONObject(
                                tmdbGet(HeroArt.detailPath(isMovie, tmdbId)));
                    } catch (Throwable fetchErr) {
                        // 详情拉不到多半是匹配记忆毒化（id/电影剧集类型对不上 404）：
                        // 丢掉旧 id 按片名重匹配一次，换到新 id 再拉，别整页蓝屏。
                        if (!hasVodRef() || seedTitle.isEmpty()) throw fetchErr;
                        int oldId = tmdbId;
                        boolean oldMovie = isMovie;
                        tmdbId = 0;
                        matchTmdbByTitle(true);
                        if (tmdbId <= 0 || (tmdbId == oldId && isMovie == oldMovie)) {
                            tmdbId = oldId;
                            isMovie = oldMovie;
                            throw fetchErr;
                        }
                        HeroArt.saveMatch(matchSaveKey(), tmdbId, isMovie,
                                seedTitle, "");
                        d = new JSONObject(
                                tmdbGet(HeroArt.detailPath(isMovie, tmdbId)));
                    }
                    final JSONObject detailJson = d;
                    // 大 JSON（演职/图片/推荐）遍历解析在 io 线程做完，
                    // 主线程只刷界面；旧版 parseDetail 在 main.post 里跑，
                    // 进页卡一帧就是它。代次过期不解析，免得污染新一轮字段。
                    if (gen == generation) parseDetail(detailJson);
                    main.post(() -> {
                        if (gen != generation || isFinishing()) return;
                        detailLoaded = true;
                        if (!isMovie) selectedSeason = pickFeaturedSeason();
                        notice = "";
                        noticeRetry = false;
                        syncTopTitle();
                        applyBackdrop();
                        rebuildRows();
                        fetchRatings();
                        loadFavoriteState();
                        if (style2) fetchParentalGuide();
                        if (!isMovie) loadSeason(pickFeaturedSeason(), false);
                    });
                } else {
                    // 没 Token 或豆瓣未匹配：种子/豆瓣资料照常，搜索播放照常
                    String why;
                    if (!HeroArt.active())
                        why = "未填 TMDB Token：去「设置 → TMDB 配置」填入后显示完整资料；"
                                + "现在可直接搜索播放。";
                    else if (hasVodRef())
                        why = "未匹配到 TMDB 资料，可直接搜索播放。";
                    else
                        why = "豆瓣条目未匹配到 TMDB，以下为豆瓣资料；可直接搜索播放。";
                    main.post(() -> {
                        if (gen != generation || isFinishing()) return;
                        notice = why;
                        rebuildRows();
                        fetchRatings();
                        loadFavoriteState();
                    });
                    if (!doubanId.isEmpty()) loadDoubanSubject(gen);
                }
            } catch (Throwable e) {
                main.post(() -> {
                    if (gen != generation || isFinishing()) return;
                    notice = "TMDB 资料加载失败，可直接搜索播放，或重试。";
                    noticeRetry = true;
                    rebuildRows();
                    fetchRatings();
                });
            }
        });
    }

    private String tmdbGet(String path) throws Exception {
        // 走响应缓存（照 A TmdbResponseCache）：预取/上次进页拉过的
        // 匹配、详情、季信息直接给缓存，进页不再现拉分批刷。
        return HeroArt.tmdbGetCached(path);
    }

    /** 豆瓣条目先精确匹配 TMDB（照 RecommendData.enrichOne：同名+年份差≤1）。 */
    private void matchTmdbByTitle() { matchTmdbByTitle(false); }

    private void matchTmdbByTitle(boolean ignoreSaved) {
        if (!ignoreSaved && applySavedMatch()) return;
        // 带站源进页不知电影/剧集：两种都搜，同名优先（照 A 匹配防串片）。
        // 两类并行拉、仍按 tv 优先选，结果与串行一致，首次进页少等一轮。
        boolean[] kinds = hasVodRef() ? new boolean[]{false, true}
                : new boolean[]{isMovie};
        final JSONObject[] found = new JSONObject[kinds.length];
        Thread[] threads = new Thread[kinds.length];
        for (int k = 0; k < kinds.length; k++) {
            final int idx = k;
            final boolean kind = kinds[k];
            threads[k] = new Thread(() -> {
                try {
                    String path = (kind ? "/search/movie" : "/search/tv")
                            + "?query=" + URLEncoder.encode(seedTitle, "UTF-8");
                    JSONArray rows = new JSONObject(tmdbGet(path)).optJSONArray("results");
                    if (rows == null) return;
                    JSONObject best = null;
                    for (int i = 0; i < rows.length(); i++) {
                        JSONObject o = rows.optJSONObject(i);
                        if (o == null) continue;
                        String name = o.optString("title", o.optString("name", ""));
                        String d = o.optString("release_date",
                                o.optString("first_air_date", ""));
                        String y = d.length() >= 4 ? d.substring(0, 4) : "";
                        if (name.equals(seedTitle) && (seedYear.isEmpty() || y.isEmpty()
                                || Math.abs(parseInt(y) - parseInt(seedYear)) <= 1)) {
                            best = o; break;
                        }
                        if (best == null && name.equals(seedTitle)) best = o;
                    }
                    found[idx] = best;
                } catch (Throwable ignored) {}
            });
            threads[k].start();
        }
        for (Thread t : threads) {
            try { t.join(15000); } catch (Throwable ignored) {}
        }
        for (int k = 0; k < kinds.length; k++) {
            JSONObject best = found[k];
            if (best != null && best.optInt("id", 0) > 0) {
                tmdbId = best.optInt("id", 0);
                isMovie = kinds[k];
                return;
            }
        }
    }

    private void parseDetail(JSONObject d) {
        String t = cleanTopTitle(d.optString("title", d.optString("name", "")));
        if (!t.isEmpty()) title = t;
        tagline = d.optString("tagline", "").trim();
        String ov = d.optString("overview", "").trim();
        if (!ov.isEmpty()) overview = ov;
        date = d.optString("release_date", d.optString("first_air_date", ""));
        if (date.length() >= 4) year = date.substring(0, 4);
        double v = d.optDouble("vote_average", 0);
        if (v > 0) vote = v;
        runtimeMin = d.optInt("runtime", 0);
        JSONArray ert = d.optJSONArray("episode_run_time");
        if (ert != null && ert.length() > 0) epRuntimeMin = ert.optInt(0, 0);
        numSeasons = d.optInt("number_of_seasons", 0);
        numEpisodes = d.optInt("number_of_episodes", 0);
        genres.clear();
        JSONArray gs = d.optJSONArray("genres");
        if (gs != null) for (int i = 0; i < gs.length(); i++) {
            JSONObject g = gs.optJSONObject(i);
            if (g != null && !g.optString("name", "").isEmpty())
                genres.add(g.optString("name"));
        }
        companies.clear();
        JSONArray pc = d.optJSONArray("production_companies");
        if (pc != null) for (int i = 0; i < pc.length() && companies.size() < 3; i++) {
            JSONObject c = pc.optJSONObject(i);
            if (c != null && !c.optString("name", "").isEmpty())
                companies.add(c.optString("name"));
        }
        // 样式二：国家 / 分级 / 厂牌（networks 优先，照 A style2Studio）
        String cc = "";
        JSONArray oc = d.optJSONArray("origin_country");
        if (oc != null && oc.length() > 0) cc = oc.optString(0, "");
        if (cc.isEmpty()) {
            JSONArray pcs = d.optJSONArray("production_countries");
            if (pcs != null && pcs.length() > 0 && pcs.optJSONObject(0) != null)
                cc = pcs.optJSONObject(0).optString("iso_3166_1", "");
        }
        country = countryName(cc);
        certification = certificationText(d);
        JSONObject studio = null;
        JSONArray networks = d.optJSONArray("networks");
        if (networks != null && networks.length() > 0) studio = networks.optJSONObject(0);
        if (studio == null && pc != null && pc.length() > 0) studio = pc.optJSONObject(0);
        if (studio != null) {
            studioId = studio.optInt("id", 0);
            studioName = studio.optString("name", "");
            studioLogo = HeroArt.img(studio.optString("logo_path", ""), "w300");
        }
        String bp = d.optString("backdrop_path", "");
        String pp = d.optString("poster_path", "");
        if (!pp.isEmpty()) poster = HeroArt.img(pp, "w780");
        // 图片：无字横图优先（照 A cleanBackdrops 评分序）、中文 logo 优先
        JSONObject images = d.optJSONObject("images");
        stills.clear();
        String clean = "";
        double cleanScore = -1;
        if (images != null) {
            JSONArray bds = images.optJSONArray("backdrops");
            List<String[]> scored = new ArrayList<>();
            if (bds != null) for (int i = 0; i < bds.length(); i++) {
                JSONObject o = bds.optJSONObject(i);
                if (o == null || o.optString("file_path", "").isEmpty()) continue;
                String lang = o.isNull("iso_639_1") ? "" : o.optString("iso_639_1", "");
                double score = o.optDouble("vote_average", 0) * 100
                        + o.optInt("width", 0) / 1000.0;
                scored.add(new String[]{o.optString("file_path"),
                        String.valueOf(score), lang});
                if ((lang.isEmpty() || "null".equals(lang)) && score > cleanScore) {
                    cleanScore = score;
                    clean = o.optString("file_path");
                }
            }
            scored.sort((a, b) -> Double.compare(
                    Double.parseDouble(b[1]), Double.parseDouble(a[1])));
            Set<String> seen = new HashSet<>();
            for (String[] s : scored)
                if (!s[0].equals(clean) && seen.add(s[0]) && stills.size() < 16)
                    stills.add(HeroArt.img(s[0], "w780"));
            // 样式二头图轮播：无字横图评分序 → 原 backdrop → 其余横图，去重取 7（照 A）
            heroSlides.clear();
            Set<String> slideSeen = new HashSet<>();
            for (String[] s : scored) {
                boolean cleanLang = s[2].isEmpty() || "null".equals(s[2]);
                if (cleanLang && slideSeen.add(s[0]) && heroSlides.size() < 7)
                    heroSlides.add(HeroArt.img(s[0], "w1280"));
            }
            if (!bp.isEmpty() && slideSeen.add(bp) && heroSlides.size() < 7)
                heroSlides.add(HeroArt.img(bp, "w1280"));
            for (String[] s : scored)
                if (slideSeen.add(s[0]) && heroSlides.size() < 7)
                    heroSlides.add(HeroArt.img(s[0], "w1280"));
            heroIndex = 0;
            // 相册三类（照 A：背景/海报取 24、Logo 取 18 按语言序）
            galleryBackdrops.clear(); galleryPosters.clear(); galleryLogos.clear();
            if (bds != null) for (int i = 0; i < bds.length()
                    && galleryBackdrops.size() < 24; i++) {
                JSONObject o = bds.optJSONObject(i);
                if (o != null && !o.optString("file_path", "").isEmpty())
                    galleryBackdrops.add(HeroArt.img(o.optString("file_path"), "w780"));
            }
            JSONArray posters = images.optJSONArray("posters");
            if (posters != null) for (int i = 0; i < posters.length()
                    && galleryPosters.size() < 24; i++) {
                JSONObject o = posters.optJSONObject(i);
                if (o != null && !o.optString("file_path", "").isEmpty())
                    galleryPosters.add(HeroArt.img(o.optString("file_path"), "w342"));
            }
            JSONArray logos = images.optJSONArray("logos");
            String bestLogo = "", bestZh = "";
            double bs = -1, bzs = -1;
            if (logos != null) for (int i = 0; i < logos.length(); i++) {
                JSONObject o = logos.optJSONObject(i);
                if (o == null || o.optString("file_path", "").isEmpty()
                        || o.optString("file_path", "").toLowerCase(java.util.Locale.ROOT).endsWith(".svg")) continue;
                double aspect = o.optDouble("aspect_ratio", 1);
                double score = o.optDouble("vote_average", 0) * 10
                        + o.optInt("width", 0) / 1000.0
                        + (aspect >= 1.2 && aspect <= 6.5 ? 15 : 0);
                if (score > bs) { bs = score; bestLogo = o.optString("file_path"); }
                String lang = o.isNull("iso_639_1") ? "" : o.optString("iso_639_1", "");
                if ("zh".equalsIgnoreCase(lang.trim()) && score > bzs) {
                    bzs = score; bestZh = o.optString("file_path");
                }
            }
            String chosen = bestZh.isEmpty() ? bestLogo : bestZh;
            if (!chosen.isEmpty()) logo = HeroArt.img(chosen, "w500");
            // 相册 Logo：语言序 zh>en>ja>其他 再评分（照 A），存 path 供锁定
            if (logos != null) {
                List<JSONObject> logoList = new ArrayList<>();
                for (int i = 0; i < logos.length(); i++) {
                    JSONObject o = logos.optJSONObject(i);
                    if (o != null && !o.optString("file_path", "").isEmpty())
                        logoList.add(o);
                }
                logoList.sort((a, b) -> {
                    int la = logoLangScore(a), lb = logoLangScore(b);
                    if (la != lb) return Integer.compare(lb, la);
                    return Double.compare(b.optDouble("vote_average", 0),
                            a.optDouble("vote_average", 0));
                });
                for (JSONObject o : logoList) {
                    if (galleryLogos.size() >= 18) break;
                    galleryLogos.add(o.optString("file_path"));
                }
            }
            lockedLogoPath = readLockedLogo();
            if (!lockedLogoPath.isEmpty())
                logo = HeroArt.img(lockedLogoPath, "w500");
        }
        if (style2 && !heroSlides.isEmpty()) backdrop = heroSlides.get(0);
        else if (!clean.isEmpty()) backdrop = HeroArt.img(clean, "w1280");
        else if (!bp.isEmpty()) backdrop = HeroArt.img(bp, "w1280");
        else backdrop = "";
        // 无横图明确清空（旧版不赋值，种子竖海报冒充横图留着不走），
        // applyBackdrop 据此清图留纯底，绝不拿带字竖海报铺满。

        cast.clear(); crew.clear();
        JSONObject credits = d.optJSONObject("credits");
        if (credits != null) {
            // 样式二剧集演员走 aggregate_credits（照 A），角色取 roles[0]
            JSONArray ca = null;
            if (!isMovie) {
                JSONObject agg = d.optJSONObject("aggregate_credits");
                if (agg != null) ca = agg.optJSONArray("cast");
                if (ca != null && ca.length() == 0) ca = null;
            }
            boolean aggregate = ca != null;
            if (ca == null) ca = credits.optJSONArray("cast");
            if (ca != null) for (int i = 0; i < ca.length() && cast.size() < 30; i++) {
                JSONObject o = ca.optJSONObject(i);
                if (o == null || o.optString("name", "").isEmpty()) continue;
                Person p = new Person();
                p.id = o.optInt("id", 0);
                p.name = o.optString("name");
                String character = o.optString("character", "");
                if (aggregate) {
                    JSONArray roles = o.optJSONArray("roles");
                    if (roles != null && roles.length() > 0
                            && roles.optJSONObject(0) != null)
                        character = roles.optJSONObject(0)
                                .optString("character", character);
                }
                p.role = character;
                p.subtitle = character;
                p.avatar = HeroArt.img(o.optString("profile_path", ""), "w185");
                cast.add(p);
            }
            // 主创 Creator（照 A created_by 取 3，排团队演员后导演前）
            JSONArray creators = d.optJSONArray("created_by");
            if (creators != null) for (int i = 0; i < creators.length()
                    && i < 3; i++) {
                JSONObject o = creators.optJSONObject(i);
                if (o == null || o.optString("name", "").isEmpty()) continue;
                Person p = new Person();
                p.id = o.optInt("id", 0);
                p.name = o.optString("name");
                p.role = "主创";
                p.subtitle = "Creator";
                p.avatar = HeroArt.img(o.optString("profile_path", ""), "w185");
                crew.add(p);
            }
            JSONArray cr = credits.optJSONArray("crew");
            Set<String> seenCrew = new HashSet<>();
            if (cr != null) for (int i = 0; i < cr.length() && crew.size() < 20; i++) {
                JSONObject o = cr.optJSONObject(i);
                if (o == null) continue;
                String job = o.optString("job", "");
                String label = jobLabel(job);
                if (label.isEmpty()) continue;
                if (!seenCrew.add(o.optInt("id", 0) + "|" + label)) continue;
                Person p = new Person();
                p.id = o.optInt("id", 0);
                p.name = o.optString("name", "");
                p.role = label;
                p.subtitle = job;
                p.avatar = HeroArt.img(o.optString("profile_path", ""), "w185");
                if (!p.name.isEmpty()) crew.add(p);
            }
        }
        seasons.clear();
        JSONArray ss = d.optJSONArray("seasons");
        if (ss != null) for (int i = 0; i < ss.length(); i++) {
            JSONObject o = ss.optJSONObject(i);
            if (o == null || o.optInt("season_number", 0) <= 0) continue;
            Season s = new Season();
            s.number = o.optInt("season_number");
            s.name = o.optString("name", "");
            s.episodeCount = o.optInt("episode_count", 0);
            s.poster = HeroArt.img(o.optString("poster_path", ""), "w342");
            s.airDate = o.optString("air_date", "");
            seasons.add(s);
        }
        parseWorks(d.optJSONObject("recommendations"), recs);
        parseWorks(d.optJSONObject("similar"), similar);
        keywords.clear();
        JSONObject kw = d.optJSONObject("keywords");
        JSONArray kws = kw == null ? null
                : (kw.optJSONArray("results") != null
                ? kw.optJSONArray("results") : kw.optJSONArray("keywords"));
        if (kws != null) for (int i = 0; i < kws.length() && keywords.size() < 12; i++) {
            JSONObject o = kws.optJSONObject(i);
            if (o != null && !o.optString("name", "").isEmpty())
                keywords.add(o.optString("name"));
        }
        JSONObject ext = d.optJSONObject("external_ids");
        if (ext != null) imdbId = ext.optString("imdb_id", "");
    }

    private static int logoLangScore(JSONObject o) {
        String lang = o.isNull("iso_639_1") ? "" : o.optString("iso_639_1", "");
        switch (lang.toLowerCase(Locale.ROOT)) {
            case "zh": return 3;
            case "en": return 2;
            case "ja": return 1;
            default: return 0;
        }
    }

    private static String countryName(String code) {
        switch (code == null ? "" : code) {
            case "GB": return "英国"; case "US": return "美国";
            case "CN": return "中国大陆"; case "HK": return "中国香港";
            case "TW": return "中国台湾"; case "JP": return "日本";
            case "KR": return "韩国"; case "FR": return "法国";
            case "DE": return "德国"; case "CA": return "加拿大";
            case "AU": return "澳大利亚"; case "ES": return "西班牙";
            case "IT": return "意大利"; case "SE": return "瑞典";
            case "DK": return "丹麦"; case "NO": return "挪威";
            case "NZ": return "新西兰"; case "IN": return "印度";
            case "TH": return "泰国"; case "RU": return "俄罗斯";
            case "IE": return "爱尔兰"; case "BE": return "比利时";
            case "NL": return "荷兰"; case "MX": return "墨西哥";
            case "BR": return "巴西"; default: return code == null ? "" : code;
        }
    }

    /** 分级照 A certificationText：电影 US release_dates，剧集 US/GB content_ratings。 */
    private String certificationText(JSONObject d) {
        if (isMovie) {
            JSONObject rd = d.optJSONObject("release_dates");
            JSONArray regions = rd == null ? null : rd.optJSONArray("results");
            if (regions == null) return "";
            for (int i = 0; i < regions.length(); i++) {
                JSONObject region = regions.optJSONObject(i);
                if (region == null || !"US".equals(region.optString("iso_3166_1")))
                    continue;
                JSONArray dates = region.optJSONArray("release_dates");
                if (dates == null) continue;
                for (int j = 0; j < dates.length(); j++) {
                    JSONObject o = dates.optJSONObject(j);
                    String v = o == null ? "" : o.optString("certification", "").trim();
                    if (!v.isEmpty()) return v;
                }
            }
            return "";
        }
        JSONObject cr = d.optJSONObject("content_ratings");
        JSONArray results = cr == null ? null : cr.optJSONArray("results");
        if (results == null) return "";
        for (String countryCode : new String[]{"US", "GB"})
            for (int i = 0; i < results.length(); i++) {
                JSONObject o = results.optJSONObject(i);
                if (o != null && countryCode.equals(o.optString("iso_3166_1"))
                        && !o.optString("rating", "").trim().isEmpty())
                    return o.optString("rating").trim();
            }
        for (int i = 0; i < results.length(); i++) {
            JSONObject o = results.optJSONObject(i);
            if (o != null && !o.optString("rating", "").trim().isEmpty())
                return o.optString("rating").trim();
        }
        return "";
    }

    /** Logo 锁定照 A：键 tmdbTitleLogoLocks，JSON map movie/id|tv/id。 */
    private String readLockedLogo() {
        if (tmdbId <= 0) return "";
        try {
            String raw = Hawk.get("tmdbTitleLogoLocks", "");
            if (raw == null || raw.isEmpty()) return "";
            return new JSONObject(raw).optString(
                    (isMovie ? "movie/" : "tv/") + tmdbId, "");
        } catch (Throwable e) { return ""; }
    }

    private boolean writeLockedLogo(String path) {
        if (tmdbId <= 0) return false;
        try {
            String raw = Hawk.get("tmdbTitleLogoLocks", "");
            JSONObject map = raw == null || raw.isEmpty()
                    ? new JSONObject() : new JSONObject(raw);
            String key = (isMovie ? "movie/" : "tv/") + tmdbId;
            if (path == null || path.isEmpty()) map.remove(key);
            else map.put(key, path);
            return Hawk.put("tmdbTitleLogoLocks", map.toString());
        } catch (Throwable e) { return false; }
    }

    /** 家长指导照 A ImdbParentalGuide：IMDb GraphQL，五类顺序固定。 */
    private void fetchParentalGuide() {
        final String id = imdbId;
        if (id == null || !id.matches("tt[0-9]+")) return;
        final int gen = generation;
        io.execute(() -> {
            // 家长指导缓存：旧版每次进样式二都现拉 IMDb GraphQL。
            // 有结果缓存 7 天，空结果缓存 1 天（防无指导的片每次重试）。
            try {
                String rawCache = Hawk.get("tmdbParentalGuideCache", "");
                if (rawCache != null && !rawCache.isEmpty()) {
                    JSONObject hit = new JSONObject(rawCache).optJSONObject(id);
                    if (hit != null) {
                        long age = System.currentTimeMillis() - hit.optLong("at", 0);
                        JSONArray cachedRows = hit.optJSONArray("rows");
                        boolean hasRows = cachedRows != null && cachedRows.length() > 0;
                        if (age >= 0 && age < (hasRows ? 7L : 1L) * 24 * 3600_000L) {
                            if (!hasRows) return;
                            List<String[]> cached = new ArrayList<>();
                            for (int i = 0; i < cachedRows.length(); i++) {
                                JSONArray r = cachedRows.optJSONArray(i);
                                if (r != null && r.length() >= 4)
                                    cached.add(new String[]{r.optString(0), r.optString(1),
                                            r.optString(2), r.optString(3)});
                            }
                            if (!cached.isEmpty()) {
                                main.post(() -> {
                                    if (gen != generation || isFinishing()) return;
                                    parentalGuide.clear();
                                    parentalGuide.addAll(cached);
                                    rebuildRows();
                                });
                                return;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
            try {
                JSONObject payload = new JSONObject()
                        .put("operationName", "TitleParentalGuide")
                        .put("query", "query TitleParentalGuide($id: ID!) { title(id: $id) { id parentsGuide { categories { category { id } severity { id } totalSeverityVotes severityBreakdown { id votedFor } } } } }")
                        .put("variables", new JSONObject().put("id", id));
                HttpURLConnection conn = (HttpURLConnection) new URL(
                        "https://api.graphql.imdb.com/").openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(12000);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Accept", "application/json");
                conn.setRequestProperty("Referer", "https://www.imdb.com/");
                conn.setRequestProperty("x-imdb-client-name", "imdb-web-next");
                conn.setRequestProperty("x-imdb-user-country", "US");
                conn.setRequestProperty("User-Agent", "Koreplay/IMDbParentalGuide");
                try (java.io.OutputStream os = conn.getOutputStream()) {
                    os.write(payload.toString().getBytes("UTF-8"));
                }
                if (conn.getResponseCode() != 200) return;
                StringBuilder sb = new StringBuilder();
                try (java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                JSONObject resp = new JSONObject(sb.toString());
                if (resp.optJSONArray("errors") != null
                        && resp.optJSONArray("errors").length() > 0) return;
                JSONObject titleObj = resp.getJSONObject("data").getJSONObject("title");
                if (!id.equals(titleObj.optString("id"))) return;
                JSONObject guide = titleObj.optJSONObject("parentsGuide");
                JSONArray cats = guide == null ? null : guide.optJSONArray("categories");
                if (cats == null) { saveParentalGuideCache(id, null); return; }
                String[][] order = {{"NUDITY", "性与裸露"}, {"VIOLENCE", "暴力与血腥"},
                        {"PROFANITY", "粗俗语言"}, {"ALCOHOL", "烟酒与药物"},
                        {"FRIGHTENING", "惊悚与紧张"}};
                Map<String, String> sevLabel = new HashMap<>();
                sevLabel.put("noneVotes", "无"); sevLabel.put("mildVotes", "轻度");
                sevLabel.put("moderateVotes", "中度"); sevLabel.put("severeVotes", "严重");
                Map<String, String[]> found = new HashMap<>();
                for (int i = 0; i < cats.length(); i++) {
                    JSONObject item = cats.optJSONObject(i);
                    if (item == null) continue;
                    String catId = item.optJSONObject("category") == null ? ""
                            : item.optJSONObject("category").optString("id", "");
                    String sevId = item.optJSONObject("severity") == null ? ""
                            : item.optJSONObject("severity").optString("id", "");
                    String sev = sevLabel.get(sevId);
                    if (sev == null) continue;
                    long total = item.optLong("totalSeverityVotes", -1);
                    long votes = -1;
                    JSONArray breakdown = item.optJSONArray("severityBreakdown");
                    if (breakdown != null) for (int j = 0; j < breakdown.length(); j++) {
                        JSONObject level = breakdown.optJSONObject(j);
                        if (level != null && sevId.equals(level.optString("id")))
                            votes = level.optLong("votedFor", -1);
                    }
                    found.put(catId, new String[]{sev,
                            String.valueOf(votes), String.valueOf(total)});
                }
                List<String[]> out = new ArrayList<>();
                for (String[] pair : order) {
                    String[] v = found.get(pair[0]);
                    if (v != null) out.add(new String[]{pair[1], v[0], v[1], v[2]});
                }
                if (out.isEmpty()) { saveParentalGuideCache(id, null); return; }
                saveParentalGuideCache(id, out);
                main.post(() -> {
                    if (gen != generation || isFinishing()) return;
                    parentalGuide.clear();
                    parentalGuide.addAll(out);
                    rebuildRows();
                });
            } catch (Throwable ignored) {}
        });
    }

    /** 家长指导落缓存（io 线程调用）：按 imdb id 存 {at, rows}，超 60 条清旧。 */
    private void saveParentalGuideCache(String id, List<String[]> rows) {
        try {
            String raw = Hawk.get("tmdbParentalGuideCache", "");
            JSONObject map = raw == null || raw.isEmpty()
                    ? new JSONObject() : new JSONObject(raw);
            if (map.length() > 60) map = new JSONObject();
            JSONArray arr = new JSONArray();
            if (rows != null) for (String[] r : rows) {
                JSONArray row = new JSONArray();
                for (String v : r) row.put(v == null ? "" : v);
                arr.put(row);
            }
            map.put(id, new JSONObject()
                    .put("at", System.currentTimeMillis()).put("rows", arr));
            Hawk.put("tmdbParentalGuideCache", map.toString());
        } catch (Throwable ignored) {}
    }

    private void parseWorks(JSONObject obj, List<Work> out) {
        out.clear();
        JSONArray rowsArr = obj == null ? null : obj.optJSONArray("results");
        if (rowsArr == null) return;
        for (int i = 0; i < rowsArr.length() && out.size() < 20; i++) {
            JSONObject o = rowsArr.optJSONObject(i);
            if (o == null || o.optInt("id", 0) <= 0) continue;
            String mt = o.optString("media_type", "");
            Work w = new Work();
            w.id = o.optInt("id");
            w.movie = mt.isEmpty() ? isMovie : "movie".equals(mt);
            w.title = cleanTopTitle(o.optString("title", o.optString("name", "")));
            if (w.title.isEmpty()) continue; // 工具名条目不进推荐数据
            w.poster = HeroArt.img(o.optString("poster_path", ""), "w342");
            w.backdrop = HeroArt.img(o.optString("backdrop_path", ""), "w780");
            String d = o.optString("release_date", o.optString("first_air_date", ""));
            w.year = d.length() >= 4 ? d.substring(0, 4) : "";
            w.overview = o.optString("overview", "").trim();
            w.vote = o.optDouble("vote_average", 0);
            out.add(w);
        }
    }

    private static String jobLabel(String job) {
        switch (job == null ? "" : job) {
            case "Director": return "导演";
            case "Writer": case "Screenplay": return "编剧";
            case "Creator": return "主创";
            case "Producer": return "制片人";
            case "Executive Producer": return "执行制片";
            default: return "";
        }
    }

    /** 豆瓣条目详情补资料（照 A DoubanLocal.subject 字段；rexxar 直连，失败保留种子）。 */
    private void loadDoubanSubject(int gen) {
        try {
            String type = isMovie ? "movie" : "tv";
            String url = "https://m.douban.com/rexxar/api/v2/" + type + "/"
                    + URLEncoder.encode(doubanId, "UTF-8");
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Referer", "https://movie.douban.com/");
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36");
            if (conn.getResponseCode() != 200) return;
            StringBuilder sb = new StringBuilder();
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            JSONObject j = new JSONObject(sb.toString());
            if (!j.has("id")) return;
            main.post(() -> {
                if (gen != generation || isFinishing() || detailLoaded) return;
                String intro = j.optString("intro", j.optString("summary", "")).trim();
                if (!intro.isEmpty()) overview = intro;
                JSONArray gs = j.optJSONArray("genres");
                if (gs != null && gs.length() > 0) {
                    genres.clear();
                    for (int i = 0; i < gs.length(); i++) {
                        String g = gs.optString(i, "").trim();
                        if (!g.isEmpty()) genres.add(g);
                    }
                }
                JSONObject rating = j.optJSONObject("rating");
                if (rating != null && rating.optDouble("value", 0) > 0)
                    seedDoubanRating = rating.optDouble("value");
                String epInfo = j.optString("episodes_info", "").trim();
                if (!epInfo.isEmpty()) seedEpisodes = epInfo;
                int epCount = j.optInt("episodes_count", 0);
                if (epCount > 0) numEpisodes = epCount;
                JSONArray durations = j.optJSONArray("durations");
                if (durations != null && durations.length() > 0) {
                    java.util.regex.Matcher m = java.util.regex.Pattern
                            .compile("\\d+").matcher(durations.optString(0, ""));
                    if (m.find()) runtimeMin = parseInt(m.group());
                }
                cast.clear(); crew.clear();
                JSONArray actors = j.optJSONArray("actors");
                if (actors == null) actors = j.optJSONArray("casts");
                if (actors != null) for (int i = 0; i < actors.length()
                        && cast.size() < 20; i++) {
                    String name = nameOf(actors.opt(i));
                    if (name.isEmpty()) continue;
                    Person p = new Person();
                    p.name = name;
                    cast.add(p);
                }
                JSONArray directors = j.optJSONArray("directors");
                if (directors != null) for (int i = 0; i < directors.length(); i++) {
                    String name = nameOf(directors.opt(i));
                    if (name.isEmpty()) continue;
                    Person p = new Person();
                    p.name = name;
                    p.role = "导演";
                    crew.add(p);
                }
                doubanLoaded = true;
                rebuildRows();
            });
        } catch (Throwable ignored) {}
    }

    private static String nameOf(Object o) {
        if (o instanceof JSONObject) return ((JSONObject) o).optString("name", "").trim();
        return o == null ? "" : String.valueOf(o).trim();
    }

    /** 多平台评分（同 DetailActivity：豆瓣合并首位 + MDBList 六源，暖缓存先显）。 */
    private String ratingsKey = "";
    private void fetchRatings() {
        final int id = tmdbId;
        String key = id + "|" + isMovie + "|" + title + "|" + year;
        if (key.equals(ratingsKey)) return;
        ratingsKey = key;
        final boolean movie = isMovie;
        final String t = title, y = year;
        final double v = vote;
        String apiKey = Prefs.str("tmdbMdbListApiKey", "");
        boolean hasKey = apiKey != null && !apiKey.trim().isEmpty() && id > 0;
        JSONObject warmDb = DoubanRatings.cachedItem(this, id, movie, t, y);
        JSONArray warmMdb = hasKey ? MdbRatings.cachedDetail(this, id, movie, apiKey) : null;
        JSONArray warm = DoubanRatings.merge(warmMdb, warmDb, v);
        if (warm.length() > 0) { ratings = warm; refreshHeroPreserveFocus(); }
        io.execute(() -> {
            JSONObject db = DoubanRatings.loadItem(this, id, movie, t, y);
            JSONArray mdb = hasKey ? MdbRatings.loadDetail(this, id, movie, apiKey)
                    : new JSONArray();
            JSONArray merged = DoubanRatings.merge(mdb, db, v);
            if (merged.length() == 0) return;
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                ratings = merged;
                refreshHeroPreserveFocus();
            });
        });
    }

    private int pickFeaturedSeason() {
        // 照 A：最新一季（有集数优先）
        Season best = null;
        for (Season s : seasons)
            if (best == null || s.number > best.number) best = s;
        if (best != null && best.episodeCount > 0) return best.number;
        for (int i = seasons.size() - 1; i >= 0; i--)
            if (seasons.get(i).episodeCount > 0) return seasons.get(i).number;
        return best == null ? -1 : best.number;
    }

    private void loadSeason(int number, boolean focusFirst) {
        if (number <= 0 || tmdbId <= 0) return;
        selectedSeason = number;
        if (seasonEpisodes.containsKey(number)) {
            if (pendingSeason == number) pendingSeason = -1;
            rebuildRows();
            if (focusFirst) focusEpisodes();
            return;
        }
        if (seasonLoading) {
            // 串季根源：旧版加载中切季直接 return，旧季回来后新季永远
            // 没人加载（选中新季却显示空/旧集）。记下最新待加载季，
            // 在途的回来立刻接着拉它；连切只认最后一季。
            if (number != seasonLoadingNumber) {
                pendingSeason = number;
                pendingSeasonFocus = focusFirst;
            } else if (focusFirst) {
                pendingSeasonFocus = true;
                pendingSeason = number;
            }
            rebuildRows();
            return;
        }
        seasonLoading = true;
        seasonLoadingNumber = number;
        rebuildRows();
        final int gen = generation;
        io.execute(() -> {
            List<Episode> eps = new ArrayList<>();
            boolean ok = false;
            try {
                JSONObject sd = new JSONObject(tmdbGet("/tv/" + tmdbId
                        + "/season/" + number));
                JSONArray arr = sd.optJSONArray("episodes");
                if (arr != null) for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    Episode ep = new Episode();
                    ep.number = o.optInt("episode_number", i + 1);
                    ep.name = o.optString("name", "");
                    ep.overview = o.optString("overview", "").trim();
                    ep.still = HeroArt.img(o.optString("still_path", ""), "w500");
                    ep.airDate = o.optString("air_date", "");
                    ep.runtime = o.isNull("runtime") ? 0 : o.optInt("runtime", 0);
                    ep.vote = o.optDouble("vote_average", 0);
                    eps.add(ep);
                }
                ok = true;
            } catch (Throwable ignored) {}
            final boolean success = ok;
            main.post(() -> {
                seasonLoading = false;
                if (gen != generation || isFinishing()) return;
                seasonLoadingNumber = -1;
                // 失败不缓存空集：重选该季还能重试，不永久「暂无分集」
                if (success) seasonEpisodes.put(number, eps);
                int next = pendingSeason;
                boolean nextFocus = pendingSeasonFocus;
                pendingSeason = -1;
                pendingSeasonFocus = false;
                if (next > 0 && next != number
                        && !seasonEpisodes.containsKey(next)) {
                    loadSeason(next, nextFocus);
                } else {
                    rebuildRows();
                    if (next == number && nextFocus) focusEpisodes();
                    else if (focusFirst && selectedSeason == number) focusEpisodes();
                }
            });
        });
    }

    /** 顶栏标题清洗：站源工具条目名不是片名，不上顶栏。 */
    private static String cleanTopTitle(String t) {
        if (t == null) return "";
        String v = t.trim();
        if (v.contains("摸鱼") || v.contains("弹幕搜索")) return "";
        return v;
    }

    /** 工具名判定：含摸鱼/弹幕搜索，或与当前站源名完全相同。 */
    private boolean isToolName(String t) {
        if (t == null || t.trim().isEmpty()) return true;
        if (cleanTopTitle(t).isEmpty()) return true;
        try {
            for (com.github.tvbox.osc.bean.SourceBean b :
                    com.github.tvbox.osc.api.ApiConfig.get().getSourceBeanList()) {
                if (b.getKey() != null && b.getKey().equals(vodSourceKey)
                        && t.trim().equals(b.getName())) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** 左上动态剧名：TMDB 真名优先，种子/站源真名/搜索关键词兜底，工具名永不显示。 */
    private String displayTitle() {
        String t = cleanTopTitle(title);
        if (!t.isEmpty() && !isToolName(t)) return t;
        t = cleanTopTitle(vodName);
        if (!t.isEmpty() && !isToolName(t)) return t;
        t = cleanTopTitle(seedTitle);
        if (!t.isEmpty() && !isToolName(t)) return t;
        return cleanTopTitle(keywordTitle);
    }

    private void syncTopTitle() {
        if (topTitle == null) return;
        if (style2) { // 左上剧名不要，恒隐藏（hero大字不动）
            topTitle.setVisibility(View.GONE);
            if (topLogoIv != null) topLogoIv.setVisibility(View.GONE);
            return;
        }
        topTitle.setText(displayTitle());
        boolean showLogo = style2 && logo != null && !logo.isEmpty() && topLogoIv != null;
        if (showLogo) {
            if (!logo.equals(topLogoUrl)) {
                topLogoUrl = logo;
                Ui.loadDirectImage(this, topLogoIv, logo,
                        Ui.dp(this, 200), Ui.dp(this, 56), () -> {
                            // logo 图挂了恢复文字标题，不留双不见
                            topLogoUrl = null;
                            topLogoIv.setVisibility(View.GONE);
                            topTitle.setAlpha(1f);
                            topTitle.setVisibility(View.VISIBLE);
                        });
            }
            topLogoIv.setVisibility(View.VISIBLE);
            topTitle.setVisibility(View.INVISIBLE);
        } else {
            if (topLogoIv != null) topLogoIv.setVisibility(View.GONE);
            if (style2) {
                topTitle.setAlpha(1f);
                topTitle.setVisibility(View.VISIBLE);
            }
        }
    }

    /** 当前数据下「搜索播放」在 hero 焦点序中的位置（logo/简介在它前面）。 */
    private int heroPlayPosition() {
        if (!style2) return 0;
        return (logo.isEmpty() ? 0 : 1) + (overview.isEmpty() ? 0 : 1);
    }

    /** hero 稳定标识 -> 当前焦点序位置；标识已不存在返回 -1。 */
    private int heroPosForId(int id) {
        int pos = 0;
        if (style2) {
            if (!logo.isEmpty()) { if (id == HERO_LOGO) return pos; pos++; }
            if (!overview.isEmpty()) { if (id == HERO_OVERVIEW) return pos; pos++; }
            if (id == HERO_PLAY) return pos; pos++;
            if (id == HERO_CYCLE) return pos; pos++;
            if (id == HERO_FAV) return pos; pos++;
            if (id == HERO_EDIT) return pos; pos++;
            if (heroSlides.size() > 1 && id == HERO_DOTS) return pos;
            return -1;
        }
        if (id == HERO_PLAY) return pos; pos++;
        if (id == HERO_FAV) return pos; pos++;
        if (id == HERO_EDIT) return pos;
        return -1;
    }

    // ---------------------------------------------------------------- 行构建
    private String rowSig(Row r) {
        StringBuilder sb = new StringBuilder();
        if (r.type == ROW_HERO && style2) {
            // 样式二 hero 常驻原地更新，签名真定住（连 count 都不带）：
            // logo/简介/剧照点数据回来 count 变也不 notifyItemChanged(0)
            // 重绑毁焦点，rebuildRows 已 updateHero2(0) 原地刷。
            return "hero2";
        }
        sb.append(r.type).append(':').append(r.count);
        if (false) {
        } else if (r.type == ROW_HERO) {
            sb.append('|').append(displayTitle()).append('|').append(logo)
                    .append('|').append(overview).append('|').append(year)
                    .append('|').append(genres).append('|')
                    .append(ratings == null ? "" : ratings.toString())
                    .append('|').append(favoriteSaved).append('|').append(heroIndex)
                    .append('|').append(heroSlides.size()).append('|').append(vote)
                    .append('|').append(seedDoubanRating).append('|').append(detailLoaded);
        } else if (r.type == ROW_NOTICE) sb.append('|').append(notice);
        else if (r.type == ROW_GALLERY) sb.append('|').append(galleryTab);
        else if (r.type == ROW_EPISODES) sb.append('|').append(selectedSeason);
        return sb.toString();
    }

    private void rebuildRows() {
        syncTopTitle();
        List<String> oldSigs = lastRowSigs;
        int[] focusTag = currentTag();
        int focusType = focusTag != null && focusTag[0] >= 0
                && focusTag[0] < rows.size() ? rows.get(focusTag[0]).type : -1;
        rows.clear();
        Row hero = new Row(ROW_HERO);
        hero.count = style2 ? heroFocusCount() : 3; // 播放/收藏/编辑匹配
        rows.add(hero);
        if (!notice.isEmpty()) {
            Row n = new Row(ROW_NOTICE);
            n.count = noticeRetry ? 1 : 0;
            rows.add(n);
        }
        if (!isMovie && detailLoaded && !seasons.isEmpty()) {
            Row r = new Row(ROW_EPISODES);
            List<Episode> eps = seasonEpisodes.get(selectedSeason);
            r.count = eps == null ? 0 : eps.size();
            rows.add(r);
        }
        if (style2) {
            // 照 A Style2DetailBody 顺序：团队→家长指导→类型→相册→厂牌→相似作品
            List<Person> team = teamPeople();
            if (!team.isEmpty()) {
                Row r = new Row(ROW_TEAM); r.count = team.size(); rows.add(r);
            }
            if (!parentalGuide.isEmpty()) rows.add(new Row(ROW_GUIDE));
            if (!genres.isEmpty()) rows.add(new Row(ROW_GENRES));
            if (!galleryBackdrops.isEmpty() || !galleryPosters.isEmpty()
                    || !galleryLogos.isEmpty()) {
                Row r = new Row(ROW_GALLERY);
                r.count = galleryCurrent().size();
                rows.add(r);
            }
            if (!studioName.isEmpty()) rows.add(new Row(ROW_STUDIO));
            List<Work> merged = mergedSimilar();
            if (!merged.isEmpty()) {
                Row r = new Row(ROW_SIMILAR); r.count = merged.size(); rows.add(r);
            }
        } else {
            if (!cast.isEmpty()) { Row r = new Row(ROW_CAST); r.count = cast.size(); rows.add(r); }
            if (!crew.isEmpty()) { Row r = new Row(ROW_CREW); r.count = crew.size(); rows.add(r); }
            if (!isMovie && seasons.size() > 1) {
                Row r = new Row(ROW_SEASONS); r.count = seasons.size(); rows.add(r);
            }
            if (!stills.isEmpty()) {
                Row r = new Row(ROW_STILLS); r.count = stills.size(); rows.add(r);
            }
            if (!recs.isEmpty()) { Row r = new Row(ROW_RECS); r.count = recs.size(); rows.add(r); }
            if (!similar.isEmpty()) {
                Row r = new Row(ROW_SIMILAR); r.count = similar.size(); rows.add(r);
            }
            if (!overview.isEmpty() || !tagline.isEmpty() || !genres.isEmpty()) {
                rows.add(new Row(ROW_ABOUT));
            }
        }
        // 进页直接完整界面、不闪卡：数据分批回来只刷变化的行，
        // hero 签名没变绝不整表重绑（重绑会重载 logo/海报闪一帧）。
        List<String> newSigs = new ArrayList<>();
        for (Row r : rows) newSigs.add(rowSig(r));
        if (oldSigs.isEmpty()) {
            adapter.notifyDataSetChanged();
        } else {
            int prefix = 0;
            while (prefix < Math.min(oldSigs.size(), newSigs.size())
                    && oldSigs.get(prefix).equals(newSigs.get(prefix))) prefix++;
            int oldEnd = oldSigs.size(), newEnd = newSigs.size();
            while (oldEnd > prefix && newEnd > prefix
                    && oldSigs.get(oldEnd - 1).equals(newSigs.get(newEnd - 1))) {
                oldEnd--; newEnd--;
            }
            if (oldEnd > prefix && newEnd > prefix
                    && oldEnd - prefix == newEnd - prefix) {
                for (int i = prefix; i < newEnd; i++) adapter.notifyItemChanged(i);
            } else {
                if (oldEnd > prefix) adapter.notifyItemRangeRemoved(prefix, oldEnd - prefix);
                if (newEnd > prefix) adapter.notifyItemRangeInserted(prefix, newEnd - prefix);
            }
        }
        lastRowSigs = newSigs;
        if (style2 && hero2Root != null) updateHero2(0);
        if (style2 && !userNavigated && initialFocusDone) {
            // 进页定焦搜索播放：同步落焦，不 list.post 两级异步——旧版
            // 每批数据（详情/评分/家长指导/季）都 post 一次 focusTag，
            // 与 refreshHeroPreserveFocus 的旧 tag 恢复互相追赶，
            // 焦点在 Logo↔播放间跳闪。已在播放钮上不动。
            ensurePlayFocus();
        } else if (focusTag != null && initialFocusDone) {
            // 行增减（提示行消失等）后按分区类型找回原焦点，不按旧行号乱落
            int[] restore = focusTag;
            if (focusType >= 0) {
                for (int i = 0; i < rows.size(); i++) {
                    if (rows.get(i).type == focusType) {
                        int pos = focusTag[1];
                        if (focusType == ROW_HERO && focusTag.length > 3) {
                            int mapped = heroPosForId(focusTag[3]);
                            pos = mapped >= 0 ? mapped : heroPlayPosition();
                        }
                        restore = new int[]{i, pos,
                                focusTag.length > 2 ? focusTag[2] : KIND_CARD,
                                focusTag.length > 3 ? focusTag[3] : -1};
                        break;
                    }
                }
            }
            final int[] target = restore;
            list.post(() -> {
                // 排队期间用户没动过方向键：旧 tag（可能是框架抢落的
                // Logo）一律作废，只定搜索播放，不许恢复回去跳闪。
                if (style2 && !userNavigated) { ensurePlayFocus(); return; }
                focusTag(target, false);
            });
        }
    }

    /** 样式二唯一落焦权威（36）：首次同步把焦点定在「搜索播放」；
     *  定焦成功后，后续数据批次/窗口获焦/hero 重绑只在焦点真丢
     *  （空/不可见/不可聚焦）时才恢复。旧版只要没按过方向键就
     *  反复抢回播放钮，用户点选/返回子页后停在返回/收藏钮也会被拽走。
     *  覆盖层开着绝不抢；播放钮还没建也要解除根布局焦点封锁（23）。 */
    private void ensurePlayFocus() {
        if (rootView != null) rootView.setDescendantFocusability(
                ViewGroup.FOCUS_AFTER_DESCENDANTS);
        if (hero2PlayBtn == null) return;
        if (overlay != null && overlay.getVisibility() == View.VISIBLE)
            return;
        View cur = getCurrentFocus();
        if (cur == hero2PlayBtn) { playFocusSettled = true; return; }
        boolean focusValid = cur != null && cur.isShown()
                && cur.isFocusable();
        if (playFocusSettled && focusValid) return;
        if (userNavigated && focusValid) return;
        if (hero2PlayBtn.requestFocus()
                && getCurrentFocus() == hero2PlayBtn)
            playFocusSettled = true;
    }

    private void refreshHeroPreserveFocus() {
        if (style2 && hero2Root != null) {
            // 原地更新不重绑：焦点视图身份不变，无需旧 tag 异步恢复
            // （评分/收藏/换图多批回来正是它与定焦追赶跳闪）。
            updateHero2(0);
            if (!userNavigated && initialFocusDone) ensurePlayFocus();
            return;
        }
        int[] tag = currentTag();
        adapter.notifyItemChanged(0);
        if (tag != null && tag[0] == 0) {
            int pos = tag[1];
            if (tag.length > 3) {
                int mapped = heroPosForId(tag[3]);
                pos = mapped >= 0 ? mapped : heroPlayPosition();
            }
            final int[] target = new int[]{0, pos, KIND_HERO,
                    tag.length > 3 ? tag[3] : -1};
            final long keyAtRefresh = keySeq;
            list.post(() -> {
                if (keySeq == keyAtRefresh
                        && (overlay == null
                            || overlay.getVisibility() != View.VISIBLE))
                    focusTag(target, false);
            });
        }
    }

    private int[] currentTag() {
        View cur = getCurrentFocus();
        return cur != null && cur.getTag() instanceof int[]
                ? ((int[]) cur.getTag()).clone() : null;
    }

    private class RowAdapter extends RecyclerView.Adapter<RowAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            LinearLayout root;
            Holder(LinearLayout r) { super(r); root = r; }
        }
        @NonNull @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            LinearLayout root = new LinearLayout(TmdbDetailActivity.this);
            root.setOrientation(LinearLayout.VERTICAL);
            root.setLayoutParams(new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            return new Holder(root);
        }
        @Override
        public void onBindViewHolder(@NonNull Holder h, int pos) {
            Row row = rows.get(pos);
            boolean keepHero = style2 && row.type == ROW_HERO && hero2Root != null
                    && hero2Root.getParent() == h.root;
            if (!keepHero) h.root.removeAllViews();
            switch (row.type) {
                case ROW_HERO: bindHero(h.root, pos); break;
                case ROW_NOTICE: bindNotice(h.root, pos); break;
                case ROW_EPISODES: bindEpisodes(h.root, pos); break;
                case ROW_CAST: bindPeople(h.root, pos, "演员", cast); break;
                case ROW_CREW: bindPeople(h.root, pos, "主创团队", crew); break;
                case ROW_SEASONS: bindSeasons(h.root, pos); break;
                case ROW_STILLS: bindStills(h.root, pos); break;
                case ROW_RECS: bindWorks(h.root, pos, "猜你喜欢", recs); break;
                case ROW_SIMILAR:
                    if (style2) bindSimilar2(h.root, pos);
                    else bindWorks(h.root, pos, "相似推荐", similar);
                    break;
                case ROW_ABOUT: bindAbout(h.root); break;
                case ROW_TEAM: bindTeam(h.root, pos); break;
                case ROW_GUIDE: bindGuide(h.root); break;
                case ROW_GENRES: bindGenres2(h.root); break;
                case ROW_GALLERY: bindGallery(h.root, pos); break;
                case ROW_STUDIO: bindStudio(h.root); break;
            }
        }
        @Override public int getItemCount() { return rows.size(); }
    }

    // ---- 样式二数据拼装 ----
    private int heroFocusCount() {
        int n = 4; // 搜索播放 + 切换剧照 + 收藏 + 编辑匹配
        if (heroSlides.size() > 1) n++;
        if (!overview.isEmpty()) n++;
        if (!logo.isEmpty()) n++;
        return n;
    }

    /** 团队照 A style2People：演员 18 + 主创 3 + 导演/编剧 4，按 id 去重。 */
    private List<Person> teamPeople() {
        List<Person> out = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < cast.size() && i < 18; i++) {
            Person p = cast.get(i);
            if (p.id > 0 && !seen.add(p.id)) continue;
            out.add(p);
        }
        int crewAdded = 0;
        for (Person p : crew) {
            boolean creator = "主创".equals(p.role);
            boolean directorWriter = "导演".equals(p.role) || "编剧".equals(p.role);
            if (!creator && !directorWriter) continue;
            if (directorWriter && crewAdded >= 4) continue;
            if (p.id > 0 && !seen.add(p.id)) continue;
            if (directorWriter) crewAdded++;
            out.add(p);
        }
        return out;
    }

    /** 相似作品照 A：推荐+相似合并去重取 14，有海报优先。 */
    private List<Work> mergedSimilar() {
        List<Work> out = new ArrayList<>();
        Set<Integer> seen = new HashSet<>();
        for (List<Work> src : new List[]{recs, similar})
            for (Work w : src) {
                if (out.size() >= 14) return out;
                if (w.id == tmdbId || w.poster.isEmpty()) continue;
                if (seen.add(w.id)) out.add(w);
            }
        return out;
    }

    private List<String> galleryCurrent() {
        return galleryTab == 1 ? galleryPosters
                : galleryTab == 2 ? galleryLogos : galleryBackdrops;
    }

    private TextView oneLine(String t, float sp, int color, boolean bold) {
        TextView tv = Ui.text(this, t == null ? "" : t, sp, color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setIncludeFontPadding(false);
        return tv;
    }

    private LinearLayout.LayoutParams wrapLp(int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, topDp);
        return lp;
    }

    private GradientDrawable roundBg(int fill, int stroke, float radiusDp) {
        GradientDrawable d = (fill == Ui.focusColor() || stroke == Ui.focusColor())
                ? Ui.focusDrawable() : new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(Ui.dp(this, radiusDp));
        if (stroke != 0) d.setStroke(Math.max(1, Ui.dp(this, 1)), stroke);
        return d;
    }

    /** 卡图容器真裁圆角：只给 ImageView 圆角背景没用，位图方角会盖住
     *  圆角底。容器 clipToOutline 后图、遮罩、底栏一起按同半径裁。
     *  半径过 Ui.cornerDp 与焦点框同口径（方正/圆润档一起变）。 */
    private void clipRound(View v, float radiusDp) {
        final float r = Ui.dp(this, Ui.cornerDp(radiusDp));
        v.setClipToOutline(true);
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                float rad = Math.min(r,
                        Math.min(view.getWidth(), view.getHeight()) / 2f);
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), rad);
            }
        });
    }

    /** 卡图焦点框：照 Ui.posterFrame 两层描边（黑衬+白/粉框），
     *  但半径跟卡图走——posterFrame 写死 10dp，12/14/16 的卡框图对不上。
     *  radiusDp 传 999 即圆框（圆头像）。 */
    private StateListDrawable cardFrame(float radiusDp) {
        float r = Ui.cornerDp(radiusDp);
        // 细框黑1+白2贴边（同 Ui.posterFrame）：旧三层共11dp吃图边缘，
        // 选中看着封面被裁。
        LayerDrawable layer = new LayerDrawable(new android.graphics.drawable.Drawable[]{
                frameLayer(Color.BLACK, 1, r),
                frameLayer(Ui.focusColor(), 2, Math.max(0, r - 1))});
        int i1 = Ui.dp(this, 1);
        layer.setLayerInset(1, i1, i1, i1, i1);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, layer);
        s.addState(new int[]{}, roundBg(Color.TRANSPARENT, 0, Math.max(0, r - 2)));
        return s;
    }

    private GradientDrawable frameLayer(int stroke, int strokeDp, float radiusDp) {
        GradientDrawable d = stroke == Ui.focusColor()
                ? Ui.focusDrawable() : new GradientDrawable();
        d.setColor(Color.TRANSPARENT);
        d.setCornerRadius(Ui.dp(this, radiusDp));
        d.setStroke(Ui.dp(this, strokeDp), stroke);
        return d;
    }

    private String minutesText(int minutes) {
        int h = minutes / 60, m = minutes % 60;
        if (h == 0) return m + "分钟";
        if (m == 0) return h + "小时";
        return h + "小时" + m + "分";
    }

    // ---- 首屏信息列（照 A HeroInfo） ----
    private void bindHero(LinearLayout root, int rowIdx) {
        if (style2) { bindHero2(root, rowIdx); return; }
        FrameLayout hero = new FrameLayout(this);
        int textWidth = Math.max(340, Math.min(520, (int) (1280 * 0.38f)));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        if (!logo.isEmpty()) {
            ImageView logoIv = new ImageView(this);
            logoIv.setScaleType(ImageView.ScaleType.FIT_START);
            Ui.loadDirectImage(this, logoIv, logo,
                    Ui.dp(this, (int) (textWidth * 0.78f)), Ui.dp(this, 88),
                    null);
            col.addView(logoIv, new LinearLayout.LayoutParams(
                    Ui.dp(this, (int) (textWidth * 0.78f)), Ui.dp(this, 88)));
        } else {
            TextView t = Ui.text(this, displayTitle(), 34, Color.WHITE);
            t.setTypeface(Typeface.DEFAULT_BOLD);
            t.setMaxLines(2);
            t.setEllipsize(TextUtils.TruncateAt.END);
            t.setLineSpacing(0, 38f / 34f);
            t.setIncludeFontPadding(false);
            col.addView(t, new LinearLayout.LayoutParams(Ui.dp(this, textWidth),
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        // 元数据行：类型签 + 评分 + 年份 · 类型 · 时长（照 A MetaLine）
        LinearLayout meta = new LinearLayout(this);
        meta.setOrientation(LinearLayout.HORIZONTAL);
        meta.setGravity(Gravity.CENTER_VERTICAL);
        String eyebrow = isMovie ? "电影"
                : (seasons.size() > 1 || numSeasons > 1
                ? "剧集 · 共 " + Math.max(seasons.size(), numSeasons) + " 季" : "剧集");
        TextView tag = oneLine(eyebrow, 11, Color.WHITE, true);
        tag.setBackground(roundBg(Color.TRANSPARENT,
                Color.argb(140, 255, 255, 255), 4));
        tag.setPadding(Ui.dp(this, 6), Ui.dp(this, 1), Ui.dp(this, 6), Ui.dp(this, 1));
        meta.addView(tag);
        boolean hasRatings = ratings != null && ratings.length() > 0;
        List<String> parts = new ArrayList<>();
        if (!hasRatings && vote > 0)
            parts.add("★ " + String.format(Locale.US, "%.1f", vote) + " TMDB");
        if (!hasRatings && seedDoubanRating > 0 && tmdbId <= 0)
            parts.add("豆瓣 " + String.format(Locale.US, "%.1f", seedDoubanRating));
        if (!year.isEmpty()) parts.add(year);
        if (!genres.isEmpty())
            parts.add(String.join(" · ", genres.subList(0, Math.min(3, genres.size()))));
        if (isMovie && runtimeMin > 0) parts.add(minutesText(runtimeMin));
        if (!isMovie && epRuntimeMin > 0) parts.add("每集" + minutesText(epRuntimeMin));
        if (!isMovie && !seedEpisodes.isEmpty() && !detailLoaded) parts.add(seedEpisodes);
        if (!parts.isEmpty()) {
            TextView mt = oneLine(String.join("  ·  ", parts), 13.5f,
                    Color.argb(199, 255, 255, 255), false);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                    Ui.dp(this, textWidth), ViewGroup.LayoutParams.WRAP_CONTENT);
            mlp.leftMargin = Ui.dp(this, 12);
            meta.addView(mt, mlp);
        }
        col.addView(meta, wrapLp(14));
        if (!overview.isEmpty()) {
            TextView ov = Ui.text(this, overview, 13.5f,
                    Color.argb(199, 255, 255, 255));
            ov.setMaxLines(2);
            ov.setEllipsize(TextUtils.TruncateAt.END);
            ov.setLineSpacing(0, 20f / 13.5f);
            ov.setIncludeFontPadding(false);
            LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                    Ui.dp(this, textWidth), ViewGroup.LayoutParams.WRAP_CONTENT);
            olp.topMargin = Ui.dp(this, 10);
            col.addView(ov, olp);
        }
        if (hasRatings) {
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    Ui.dp(this, textWidth), ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = Ui.dp(this, 10);
            View ratingRow = MdbRatings.buildRow(this, ratings);
            // 票数缺失占位基线齐（同 Detail 口径）：没票数的格补空行
            if (ratingRow instanceof ViewGroup
                    && ((ViewGroup) ratingRow).getChildCount() > 0
                    && ((ViewGroup) ratingRow).getChildAt(0) instanceof ViewGroup) {
                ViewGroup firstRow =
                        (ViewGroup) ((ViewGroup) ratingRow).getChildAt(0);
                for (int i = 0; i < firstRow.getChildCount(); i++) {
                    View cell = firstRow.getChildAt(i);
                    if (cell instanceof ViewGroup
                            && ((ViewGroup) cell).getChildCount() == 1) {
                        TextView ph = Ui.text(this, " ", 10, Ui.MUTED);
                        ph.setSingleLine(true);
                        ((ViewGroup) cell).addView(ph);
                    }
                }
            }
            col.addView(ratingRow, rlp);
        }
        // 操作行：白色主按钮 46dp + 次级胶囊（照 A PlayButton/GlassAction 等高）
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        String subtitle = "";
        if (isMovie && runtimeMin > 0) subtitle = minutesText(runtimeMin);
        else if (!isMovie) {
            List<Episode> eps = seasonEpisodes.get(selectedSeason);
            if (eps != null && !eps.isEmpty())
                subtitle = "第 " + selectedSeason + " 季 · " + eps.size() + " 集";
            else if (numEpisodes > 0) subtitle = "全 " + numEpisodes + " 集";
        }
        Button play = new Button(this);
        play.setText("▶ 搜索播放" + (subtitle.isEmpty() ? "" : "  ·  " + subtitle));
        play.setAllCaps(false);
        play.setTextSize(Ui.sp(this, 15));
        play.setTypeface(Typeface.DEFAULT_BOLD);
        play.setGravity(Gravity.CENTER);
        play.setIncludeFontPadding(false);
        play.setPadding(Ui.dp(this, 22), 0, Ui.dp(this, 22), 0);
        play.setMinWidth(0); play.setMinHeight(0);
        play.setMinimumWidth(0); play.setMinimumHeight(0);
        play.setStateListAnimator(null);
        play.setElevation(0);
        play.setTextColor(Color.rgb(7, 8, 10));
        StateListDrawable playBg = new StateListDrawable();
        GradientDrawable focused = roundBg(Ui.focusColor(), Ui.focusColor(), 23);
        focused.setStroke(Ui.dp(this, 3), Ui.focusColor());
        playBg.addState(new int[]{android.R.attr.state_focused}, focused);
        playBg.addState(new int[]{}, roundBg(Color.WHITE, 0, 23));
        play.setBackground(playBg);
        play.setTag(new int[]{rowIdx, 0, KIND_HERO, HERO_PLAY});
        heroPlayPos = 0;
        play.setOnClickListener(v -> openSearch(-1, -1));
        actions.addView(play, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 46)));
        int actionPos = 1;
        favBtn = Ui.capsule(this, favoriteSaved ? "★ 已收藏" : "☆ 收藏");
        favBtn.setTag(new int[]{rowIdx, actionPos++, KIND_HERO, HERO_FAV});
        favBtn.setOnClickListener(v -> toggleFavorite());
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 46));
        flp.leftMargin = Ui.dp(this, 10);
        actions.addView(favBtn, flp);
        Button editMatch = Ui.capsule(this, "编辑匹配");
        editMatch.setTag(new int[]{rowIdx, actionPos, KIND_HERO, HERO_EDIT});
        editMatch.setOnClickListener(v -> openEditMatch());
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 46));
        elp.leftMargin = Ui.dp(this, 10);
        actions.addView(editMatch, elp);
        col.addView(actions, wrapLp(20));
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.BOTTOM | Gravity.START;
        clp.leftMargin = Ui.dp(this, GUTTER);
        clp.bottomMargin = Ui.dp(this, 40);
        hero.addView(col, clp);
        root.addView(hero, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 720)));
        if (!initialFocusDone) {
            initialFocusDone = true;
            final long keyAtBind = keySeq;
            play.post(() -> {
                if (keySeq != keyAtBind || userNavigated) return;
                View cur = getCurrentFocus();
                if (cur == null || !cur.isShown() || cur == backBtn)
                    play.requestFocus();
            });
        }
    }

    // ================= 样式二（照 A TmdbStyle2Page 横屏，静态原生绘制） =================
    private void bindHero2(LinearLayout root, int rowIdx) {
        if (hero2Root != null) {
            if (hero2Root.getParent() != root) {
                if (hero2Root.getParent() instanceof ViewGroup)
                    ((ViewGroup) hero2Root.getParent()).removeView(hero2Root);
                root.removeAllViews();
                root.addView(hero2Root, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, S2_HERO_H)));
            }
            updateHero2(rowIdx);
            if (!initialFocusDone) {
                initialFocusDone = true;
                ensurePlayFocus();
            } else if (!userNavigated) ensurePlayFocus();
            return;
        }
        int infoWidth = 512;
        FrameLayout hero = new FrameLayout(this);
        hero2Root = hero;
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        // Logo/片名同盒常驻，数据回来只切显隐，不重建
        FrameLayout logoBox = new FrameLayout(this);
        hero2LogoIv = new ImageView(this);
        hero2LogoIv.setScaleType(ImageView.ScaleType.FIT_START);
        hero2LogoIv.setFocusableInTouchMode(true);
        hero2LogoIv.setBackground(focusRingBg(12));
        hero2LogoIv.setContentDescription("查看标题标志");
        hero2LogoIv.setOnClickListener(v -> openGalleryLightbox(2,
                Math.max(0, galleryLogos.indexOf(lockedLogoPath))));
        FrameLayout.LayoutParams llp = new FrameLayout.LayoutParams(
                Ui.dp(this, 300), Ui.dp(this, 84));
        llp.gravity = Gravity.BOTTOM | Gravity.START;
        logoBox.addView(hero2LogoIv, llp);
        hero2TitleTv = Ui.text(this, displayTitle(), 30, Color.WHITE);
        hero2TitleTv.setTypeface(Typeface.DEFAULT_BOLD);
        hero2TitleTv.setMaxLines(2);
        hero2TitleTv.setEllipsize(TextUtils.TruncateAt.END);
        hero2TitleTv.setLineSpacing(0, 34.5f / 30f);
        hero2TitleTv.setIncludeFontPadding(false);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                Ui.dp(this, infoWidth), ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.gravity = Gravity.BOTTOM | Gravity.START;
        logoBox.addView(hero2TitleTv, tlp);
        col.addView(logoBox, new LinearLayout.LayoutParams(
                Ui.dp(this, infoWidth), Ui.dp(this, 84)));
        LinearLayout meta = new LinearLayout(this);
        meta.setOrientation(LinearLayout.HORIZONTAL);
        meta.setGravity(Gravity.CENTER_VERTICAL);
        hero2MetaTv = oneLine("", 11.5f, Color.argb(222, 255, 255, 255), false);
        meta.addView(hero2MetaTv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        hero2CertTv = oneLine("", 11.5f, Color.argb(222, 255, 255, 255), false);
        hero2CertTv.setBackground(roundBg(Color.TRANSPARENT,
                Color.argb(51, 255, 255, 255), 4));
        hero2CertTv.setPadding(Ui.dp(this, 5), 0, Ui.dp(this, 5), 0);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.leftMargin = Ui.dp(this, 6);
        meta.addView(hero2CertTv, clp);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                Ui.dp(this, infoWidth), Ui.dp(this, 20));
        metaLp.topMargin = Ui.dp(this, 10);
        col.addView(meta, metaLp);
        hero2RtTv = oneLine("", 11.5f, Color.argb(173, 255, 255, 255), false);
        LinearLayout.LayoutParams rtLp = new LinearLayout.LayoutParams(
                Ui.dp(this, infoWidth), Ui.dp(this, 16));
        rtLp.topMargin = Ui.dp(this, 7);
        col.addView(hero2RtTv, rtLp);
        // 简介常驻占位 40dp，数据回来填字不顶布局
        hero2OverviewTv = Ui.text(this, "", 12.5f, Color.argb(235, 255, 255, 255));
        hero2OverviewTv.setMaxLines(2);
        hero2OverviewTv.setEllipsize(TextUtils.TruncateAt.END);
        hero2OverviewTv.setLineSpacing(0, 20f / 12.5f);
        hero2OverviewTv.setIncludeFontPadding(false);
        hero2OverviewTv.setFocusableInTouchMode(true);
        hero2OverviewTv.setBackground(focusRingBg(10));
        hero2OverviewTv.setOnClickListener(v -> openSynopsis());
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                Ui.dp(this, infoWidth), Ui.dp(this, 40));
        olp.topMargin = Ui.dp(this, 10);
        col.addView(hero2OverviewTv, olp);
        // 评分容器常驻定高，评分晚到只换容器内子视图
        hero2RatingsBox = new LinearLayout(this);
        hero2RatingsBox.setOrientation(LinearLayout.VERTICAL);
        hero2RatingsBox.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                Ui.dp(this, infoWidth), Ui.dp(this, 38));
        rlp.topMargin = Ui.dp(this, 8);
        col.addView(hero2RatingsBox, rlp);
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        hero2PlayBtn = new Button(this);
        hero2PlayBtn.setText("▶ 搜索播放");
        hero2PlayBtn.setAllCaps(false);
        hero2PlayBtn.setTextSize(Ui.sp(this, 16));
        hero2PlayBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        hero2PlayBtn.setGravity(Gravity.CENTER);
        hero2PlayBtn.setIncludeFontPadding(false);
        hero2PlayBtn.setPadding(0, 0, 0, 0);
        hero2PlayBtn.setMinWidth(0); hero2PlayBtn.setMinHeight(0);
        hero2PlayBtn.setMinimumWidth(0); hero2PlayBtn.setMinimumHeight(0);
        hero2PlayBtn.setStateListAnimator(null);
        hero2PlayBtn.setElevation(0);
        hero2PlayBtn.setTextColor(s2CapsuleText());
        StateListDrawable playBg = new StateListDrawable();
        playBg.addState(new int[]{android.R.attr.state_focused},
                roundBg(Ui.focusColor(), Ui.focusColor(), 22));
        playBg.addState(new int[]{}, roundBg(Color.argb(32, 255, 255, 255),
                Color.argb(32, 255, 255, 255), 22));
        hero2PlayBtn.setBackground(playBg);
        hero2PlayBtn.setOnClickListener(v -> openSearch(-1, -1));
        actions.addView(hero2PlayBtn, new LinearLayout.LayoutParams(
                Ui.dp(this, 180), Ui.dp(this, 44)));
        LinearLayout iconGroup = new LinearLayout(this);
        iconGroup.setOrientation(LinearLayout.HORIZONTAL);
        iconGroup.setBackground(roundBg(Color.argb(32, 255, 255, 255),
                Color.argb(32, 255, 255, 255), 22));
        hero2CycleBtn = new Button(this);
        hero2CycleBtn.setText("↻");
        hero2CycleBtn.setAllCaps(false);
        hero2CycleBtn.setTextSize(Ui.sp(this, 18));
        hero2CycleBtn.setGravity(Gravity.CENTER);
        hero2CycleBtn.setIncludeFontPadding(false);
        hero2CycleBtn.setPadding(0, 0, 0, 0);
        hero2CycleBtn.setMinWidth(0); hero2CycleBtn.setMinHeight(0);
        hero2CycleBtn.setMinimumWidth(0); hero2CycleBtn.setMinimumHeight(0);
        hero2CycleBtn.setStateListAnimator(null);
        hero2CycleBtn.setElevation(0);
        hero2CycleBtn.setTextColor(s2CapsuleText());
        StateListDrawable cycleBg = new StateListDrawable();
        cycleBg.addState(new int[]{android.R.attr.state_focused},
                roundBg(Ui.focusColor(), Ui.focusColor(), 22));
        cycleBg.addState(new int[]{}, roundBg(Color.TRANSPARENT, 0, 22));
        hero2CycleBtn.setBackground(cycleBg);
        hero2CycleBtn.setContentDescription("切换剧照");
        hero2CycleBtn.setOnClickListener(v -> cycleArtwork());
        iconGroup.addView(hero2CycleBtn, new LinearLayout.LayoutParams(
                Ui.dp(this, 39), Ui.dp(this, 44)));
        favBtn = s2IconButton("☆", "收藏");
        favBtn.setOnClickListener(v -> toggleFavorite());
        iconGroup.addView(favBtn, new LinearLayout.LayoutParams(
                Ui.dp(this, 39), Ui.dp(this, 44)));
        hero2EditBtn = s2IconButton("✎", "编辑匹配");
        hero2EditBtn.setOnClickListener(v -> openEditMatch());
        iconGroup.addView(hero2EditBtn, new LinearLayout.LayoutParams(
                Ui.dp(this, 39), Ui.dp(this, 44)));
        LinearLayout.LayoutParams igLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 44));
        igLp.leftMargin = Ui.dp(this, 12);
        actions.addView(iconGroup, igLp);
        col.addView(actions, wrapLp(12));
        FrameLayout.LayoutParams colLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        colLp.gravity = Gravity.BOTTOM | Gravity.START;
        colLp.leftMargin = Ui.dp(this, GUTTER);
        colLp.rightMargin = Ui.dp(this, GUTTER);
        colLp.bottomMargin = Ui.dp(this, 18);
        hero.addView(col, colLp);
        hero2Dots = new LinearLayout(this);
        hero2Dots.setOrientation(LinearLayout.VERTICAL);
        hero2Dots.setGravity(Gravity.CENTER);
        hero2Dots.setFocusableInTouchMode(true);
        hero2Dots.setPadding(0, Ui.dp(this, 6), 0, Ui.dp(this, 6));
        StateListDrawable dotsBg = new StateListDrawable();
        dotsBg.addState(new int[]{android.R.attr.state_focused},
                roundBg(Color.argb(90, 255, 255, 255), Ui.focusColor(), 12));
        dotsBg.addState(new int[]{}, roundBg(Color.argb(36, 255, 255, 255),
                Color.argb(82, 255, 255, 255), 12));
        hero2Dots.setBackground(dotsBg);
        hero2Dots.setContentDescription("切换头图");
        hero2Dots.setOnClickListener(v -> cycleArtwork());
        FrameLayout.LayoutParams dotsLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 22), ViewGroup.LayoutParams.WRAP_CONTENT);
        dotsLp.gravity = Gravity.CENTER_VERTICAL | Gravity.END;
        dotsLp.rightMargin = Ui.dp(this, GUTTER);
        hero.addView(hero2Dots, dotsLp);
        root.addView(hero, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, S2_HERO_H)));
        updateHero2(rowIdx);
        if (!initialFocusDone) {
            initialFocusDone = true;
            // 同步落焦（绑定期在首帧绘制前）：旧版 post 排队，窗口
            // 初始焦点先落 Logo 露一帧再跳播放。同步失败才 post 重试，
            // 且重试时用户已动方向键就放弃，不抢。
            ensurePlayFocus();
            if (getCurrentFocus() != hero2PlayBtn)
                hero2PlayBtn.post(() -> {
                    if (!userNavigated) ensurePlayFocus();
                });
        }
    }

    /** 样式二 hero 原地更新：焦点视图身份不变，数据回来不闪不跳。 */
    private void updateHero2(int rowIdx) {
        syncTopTitle();
        int focusPos = 0;
        boolean hasLogo = !logo.isEmpty();
        // 当前焦点视图将被关 focusable/隐藏时，先把焦点交给搜索播放，
        // 不许框架清焦后自行挑第一个可聚焦（Logo）造成跳闪。
        View curFocus = getCurrentFocus();
        if (curFocus != null && curFocus != hero2PlayBtn
                && ((curFocus == hero2LogoIv && !hasLogo)
                || (curFocus == hero2OverviewTv && overview.isEmpty())
                || (curFocus == hero2Dots && heroSlides.size() <= 1)))
            ensurePlayFocus();
        hero2LogoIv.setVisibility(hasLogo ? View.VISIBLE : View.GONE);
        hero2LogoIv.setFocusable(hasLogo);
        // 大字 logo 图没到之前先显文字标题占位，图到了再换艺术字，
        // 不许整块空白（图挂了 onFail 同样恢复文字）。
        boolean logoShown = hasLogo && hero2LogoIv.getDrawable() != null
                && logo.equals(hero2LogoUrl);
        hero2TitleTv.setVisibility(logoShown ? View.GONE : View.VISIBLE);
        if (!logoShown) hero2TitleTv.setText(displayTitle());
        if (hasLogo) {
            hero2LogoIv.setTag(new int[]{rowIdx, focusPos++, KIND_HERO, HERO_LOGO});
            if (!logo.equals(hero2LogoUrl)) {
                hero2LogoUrl = logo;
                Ui.loadDirectImage(this, hero2LogoIv, logo,
                        Ui.dp(this, 300), Ui.dp(this, 84), () -> {
                            // logo 图挂了恢复文字标题，不留双不见
                            hero2LogoUrl = null;
                            hero2LogoIv.setVisibility(View.GONE);
                            hero2TitleTv.setText(displayTitle());
                            hero2TitleTv.setVisibility(View.VISIBLE);
                        }, () -> {
                            // 艺术字到了，撤掉文字占位
                            hero2LogoIv.setVisibility(View.VISIBLE);
                            hero2TitleTv.setVisibility(View.GONE);
                        });
            }
        }
        List<String> metaParts = new ArrayList<>();
        if (!country.isEmpty()) metaParts.add(country);
        for (int i = 0; i < genres.size() && i < 2; i++) metaParts.add(genres.get(i));
        hero2MetaTv.setText(String.join("　•　", metaParts));
        hero2CertTv.setText(certification);
        hero2CertTv.setVisibility(certification.isEmpty() ? View.GONE : View.VISIBLE);
        int runtime = isMovie ? runtimeMin : epRuntimeMin;
        String runtimeText;
        if (isMovie) {
            List<String> parts = new ArrayList<>();
            if (!year.isEmpty()) parts.add(year);
            if (runtime > 0) parts.add(runtime + "分钟");
            runtimeText = String.join(" · ", parts);
        } else {
            runtimeText = runtime > 0 ? runtime + "分钟" : year;
        }
        hero2RtTv.setText(runtimeText);
        boolean hasOverview = !overview.isEmpty();
        hero2OverviewTv.setText(overview);
        hero2OverviewTv.setVisibility(hasOverview ? View.VISIBLE : View.INVISIBLE);
        hero2OverviewTv.setFocusable(hasOverview);
        if (hasOverview)
            hero2OverviewTv.setTag(new int[]{rowIdx, focusPos++, KIND_HERO, HERO_OVERVIEW});
        hero2RatingsBox.removeAllViews();
        hero2RatingsBox.addView(style2Ratings(512));
        heroPlayPos = focusPos;
        hero2PlayBtn.setTag(new int[]{rowIdx, focusPos++, KIND_HERO, HERO_PLAY});
        hero2CycleBtn.setTag(new int[]{rowIdx, focusPos++, KIND_HERO, HERO_CYCLE});
        favBtn.setText(favoriteSaved ? "★" : "☆");
        favBtn.setContentDescription(favoriteSaved ? "取消收藏" : "收藏");
        favBtn.setTag(new int[]{rowIdx, focusPos++, KIND_HERO, HERO_FAV});
        hero2EditBtn.setTag(new int[]{rowIdx, focusPos++, KIND_HERO, HERO_EDIT});
        boolean hasDots = heroSlides.size() > 1;
        hero2Dots.setVisibility(hasDots ? View.VISIBLE : View.GONE);
        hero2Dots.setFocusable(hasDots);
        if (hasDots) {
            hero2Dots.setTag(new int[]{rowIdx, focusPos, KIND_HERO, HERO_DOTS});
            hero2Dots.removeAllViews();
            int shown = Math.min(heroSlides.size(), 3);
            for (int i = 0; i < shown; i++) {
                boolean active = heroIndex % shown == i;
                View dot = new View(this);
                dot.setBackground(circleBg(active ? Color.WHITE
                        : Color.argb(140, 255, 255, 255), 0));
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                        Ui.dp(this, active ? 8 : 4), Ui.dp(this, active ? 8 : 4));
                if (i > 0) dlp.topMargin = Ui.dp(this, 3);
                hero2Dots.addView(dot, dlp);
            }
        }
    }

    private Button s2IconButton(String glyph, String desc) {
        Button b = new Button(this);
        b.setText(glyph);
        b.setAllCaps(false);
        b.setTextSize(Ui.sp(this, 17));
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0); b.setMinHeight(0);
        b.setMinimumWidth(0); b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        b.setElevation(0);
        b.setTextColor(s2CapsuleText());
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused},
                roundBg(Ui.focusColor(), Ui.focusColor(), 22));
        bg.addState(new int[]{}, roundBg(Color.TRANSPARENT, 0, 22));
        b.setBackground(bg);
        b.setContentDescription(desc);
        return b;
    }

    private android.content.res.ColorStateList s2CapsuleText() {
        return new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}},
                new int[]{Color.rgb(16, 20, 26), Color.argb(242, 255, 255, 255)});
    }

    private StateListDrawable focusRingBg(float radiusDp) {
        StateListDrawable bg = new StateListDrawable();
        GradientDrawable f = roundBg(Color.argb(26, 255, 255, 255), Ui.focusColor(),
                radiusDp);
        f.setStroke(Ui.dp(this, 2), Ui.focusColor());
        bg.addState(new int[]{android.R.attr.state_focused}, f);
        bg.addState(new int[]{}, roundBg(Color.TRANSPARENT, 0, radiusDp));
        return bg;
    }

    private void cycleArtwork() {
        if (heroSlides.size() <= 1) {
            Toast.makeText(this, "当前没有更多可切换图片", Toast.LENGTH_SHORT).show();
            return;
        }
        heroIndex = (heroIndex + 1) % heroSlides.size();
        backdrop = heroSlides.get(heroIndex);
        applyBackdrop();
        refreshHeroPreserveFocus();
    }

    /** 样式二评分行照 A Style2HeroRatings：单行、源标+分+票数，无评分显 TMDB%。 */
    private View style2Ratings(int widthDp) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.TOP); // 各格顶基线齐，不按高矮居中错位
        if ((ratings == null || ratings.length() == 0) && !detailLoaded) {
            row.setLayoutParams(new LinearLayout.LayoutParams(
                    Ui.dp(this, widthDp), ViewGroup.LayoutParams.WRAP_CONTENT));
            return row; // 加载中留空，不先闪「暂无评分」
        }
        if (ratings == null || ratings.length() == 0) {
            View mark = RatingMarks.mark(this, "tmdb", 15);
            if (mark != null) row.addView(mark);
            else row.addView(oneLine("TMDB", 8, Color.rgb(116, 201, 189), true));
            TextView value = oneLine(vote > 0
                    ? Math.round(vote * 10) + "%" : "暂无评分", 12, Color.WHITE, false);
            LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            vlp.leftMargin = Ui.dp(this, 4);
            row.addView(value, vlp);
            row.setLayoutParams(new LinearLayout.LayoutParams(
                    Ui.dp(this, widthDp), ViewGroup.LayoutParams.WRAP_CONTENT));
            return row;
        }
        android.icu.text.CompactDecimalFormat fmt =
                android.icu.text.CompactDecimalFormat.getInstance(Locale.US,
                        android.icu.text.CompactDecimalFormat.CompactStyle.SHORT);
        fmt.setMaximumFractionDigits(1);
        for (int i = 0; i < ratings.length(); i++) {
            JSONObject item = ratings.optJSONObject(i);
            if (item == null) continue;
            String source = item.optString("source", "");
            double v = item.optDouble("value", 0);
            String suffix = item.optBoolean("normalized") ? "%"
                    : ("douban".equals(source) || "imdb".equals(source)
                    || "tmdb".equals(source) || "letterboxd".equals(source)
                    ? "" : "%");
            String num = v == Math.rint(v) ? String.valueOf((long) v)
                    : new java.math.BigDecimal(String.valueOf(v))
                            .stripTrailingZeros().toPlainString();
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            cell.setPadding(Ui.dp(this, 2), 0, Ui.dp(this, 2), 0);
            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            View mark = RatingMarks.mark(this, source, 15);
            if (mark != null) top.addView(mark);
            else top.addView(oneLine(source, 9, Color.argb(191, 255, 255, 255), true));
            TextView score = oneLine(num + suffix, 13, Color.WHITE, true);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.leftMargin = Ui.dp(this, 3);
            top.addView(score, slp);
            cell.addView(top);
            long votes = item.optLong("votes", -1);
            // 票数缺失占位基线齐：没票数也占一行同字号空位，
            // 同排各格等高、分数顶基线对齐。票数文案中文统一「x 票」。
            TextView voteTv = oneLine(votes >= 0
                    ? fmt.format(votes) + " 票" : " ", 9,
                    Color.argb(184, 255, 255, 255), false);
            LinearLayout.LayoutParams vtlp = wrapLp(2);
            vtlp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
            cell.addView(voteTv, vtlp);
            LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) cellLp.leftMargin = Ui.dp(this, 10);
            row.addView(cell, cellLp);
        }
        row.setLayoutParams(new LinearLayout.LayoutParams(
                Ui.dp(this, widthDp), ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private void openSynopsis() {
        captureOverlayReturn();
        overlay.removeAllViews();
        overlay.setBackgroundColor(Color.argb(242, 16, 21, 26));
        overlay.setVisibility(View.VISIBLE);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_VERTICAL);
        col.setPadding(Ui.dp(this, 280), Ui.dp(this, 48),
                Ui.dp(this, 280), Ui.dp(this, 48));
        TextView t = Ui.text(this, displayTitle(), 24, Color.WHITE);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setIncludeFontPadding(false);
        col.addView(t);
        List<String> parts = new ArrayList<>();
        if (!country.isEmpty()) parts.add(country);
        if (!year.isEmpty()) parts.add(year);
        if (!genres.isEmpty()) parts.add(String.join(" / ", genres));
        if (!parts.isEmpty())
            col.addView(oneLine(String.join("  ·  ", parts), 13,
                    Color.argb(179, 255, 255, 255), false), wrapLp(10));
        TextView ov = Ui.text(this, overview, 15, Color.argb(230, 255, 255, 255));
        ov.setLineSpacing(0, 24f / 15f);
        ov.setIncludeFontPadding(false);
        col.addView(ov, wrapLp(18));
        TextView hint = oneLine("返回键关闭", 12,
                Color.argb(140, 255, 255, 255), false);
        col.addView(hint, wrapLp(24));
        overlay.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void s2Heading(LinearLayout root, String text, int topDp, int count) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.BOTTOM);
        row.addView(oneLine(text, 17, Color.WHITE, true));
        if (count >= 0) {
            TextView c = oneLine(String.valueOf(count), 13,
                    Color.argb(115, 255, 255, 255), false);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.leftMargin = Ui.dp(this, 8);
            clp.bottomMargin = Ui.dp(this, 1);
            row.addView(c, clp);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, GUTTER);
        lp.rightMargin = Ui.dp(this, GUTTER);
        lp.topMargin = Ui.dp(this, topDp);
        lp.bottomMargin = Ui.dp(this, 12);
        root.addView(row, lp);
    }

    private RecyclerView s2Row(List<View> cards) {
        RecyclerView rv = horizontalRow(cards);
        rv.setPadding(Ui.dp(this, GUTTER), 0, Ui.dp(this, GUTTER), 0);
        return rv;
    }

    private void bindTeam(LinearLayout root, int rowIdx) {
        s2Heading(root, "团队", 28, -1);
        List<Person> team = teamPeople();
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < team.size(); i++) {
            Person p = team.get(i);
            boolean castMember = i < Math.min(18, cast.size());
            LinearLayout card = cardRoot(86, 12, rowIdx, i);
            FrameLayout box = new FrameLayout(this);
            box.setDuplicateParentStateEnabled(true);
            clipRound(box, 12);
            box.setBackground(roundBg(Color.argb(20, 255, 255, 255),
                    Color.argb(15, 255, 255, 255), Ui.cornerDp(12)));
            TextView initial = Ui.text(this,
                    p.name.length() >= 2 ? p.name.substring(0, 2) : p.name,
                    20, Color.rgb(138, 153, 168));
            initial.setGravity(Gravity.CENTER);
            box.addView(initial, new FrameLayout.LayoutParams(
                    Ui.dp(this, 86), Ui.dp(this, 116)));
            ImageView avatar = new ImageView(this);
            avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
            box.addView(avatar, new FrameLayout.LayoutParams(
                    Ui.dp(this, 86), Ui.dp(this, 116)));
            deferImage(avatar, p.avatar, Ui.dp(this, 86), Ui.dp(this, 116));
            View ring = new View(this);
            ring.setBackground(cardFrame(12));
            ring.setDuplicateParentStateEnabled(true);
            box.addView(ring, new FrameLayout.LayoutParams(
                    Ui.dp(this, 86), Ui.dp(this, 116)));
            card.addView(box, new LinearLayout.LayoutParams(
                    Ui.dp(this, 86), Ui.dp(this, 116)));
            card.addView(oneLine(p.name, 12.5f,
                    Color.argb(242, 255, 255, 255), true), wrapLp(6));
            card.addView(oneLine(p.subtitle.isEmpty() ? " " : p.subtitle, 11,
                    Color.argb(140, 255, 255, 255), false), wrapLp(2));
            card.addView(oneLine(castMember ? "演员"
                    : p.role.isEmpty() ? " " : p.role, 10.5f,
                    Color.argb(102, 255, 255, 255), false), wrapLp(0));
            card.setOnClickListener(v -> openPerson(p));
            cards.add(card);
        }
        LinearLayout.LayoutParams lp = wrapLp(0);
        lp.bottomMargin = Ui.dp(this, 8);
        root.addView(s2Row(cards), lp);
    }

    private void bindGuide(LinearLayout root) {
        s2Heading(root, "家长指导", 28, -1);
        List<View> cards = new ArrayList<>();
        for (String[] g : parentalGuide) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackground(roundBg(Color.argb(18, 255, 255, 255),
                    Color.argb(18, 255, 255, 255), 12));
            card.setPadding(Ui.dp(this, 14), Ui.dp(this, 12),
                    Ui.dp(this, 14), Ui.dp(this, 12));
            int tone = "严重".equals(g[1]) ? Color.rgb(239, 65, 72)
                    : "中度".equals(g[1]) ? Color.rgb(224, 163, 22)
                    : "轻度".equals(g[1]) ? Color.rgb(67, 184, 90)
                    : Color.rgb(142, 155, 167);
            View bar = new View(this);
            bar.setBackground(roundBg(tone, 0, 3));
            card.addView(bar, new LinearLayout.LayoutParams(
                    Ui.dp(this, 4), Ui.dp(this, 34)));
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = Ui.dp(this, 10);
            texts.addView(oneLine(g[0], 14,
                    Color.argb(242, 255, 255, 255), true));
            long votes = parseLong(g[2]), total = parseLong(g[3]);
            String summary = g[1] + (votes >= 0 && total > 0 && votes <= total
                    ? " · " + votes + "/" + total : "");
            texts.addView(oneLine(summary, 12,
                    Color.argb(148, 255, 255, 255), false), wrapLp(2));
            card.addView(texts, tlp);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = Ui.dp(this, 10);
            card.setLayoutParams(lp);
            cards.add(card);
        }
        root.addView(s2Row(cards));
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (Throwable e) { return -1; }
    }

    private void bindGenres2(LinearLayout root) {
        s2Heading(root, "类型", 28, -1);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (String genre : genres) {
            TextView chip = oneLine(genre, 13,
                    Color.argb(217, 255, 255, 255), false);
            chip.setBackground(roundBg(Color.argb(20, 255, 255, 255),
                    Color.argb(15, 255, 255, 255), 999));
            chip.setPadding(Ui.dp(this, 16), Ui.dp(this, 6),
                    Ui.dp(this, 16), Ui.dp(this, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = Ui.dp(this, 10);
            row.addView(chip, lp);
        }
        if (row.getChildCount() > 0) {
            View last = row.getChildAt(row.getChildCount() - 1);
            LinearLayout.LayoutParams lp =
                    (LinearLayout.LayoutParams) last.getLayoutParams();
            lp.rightMargin = 0; // 末签右距清零
            last.setLayoutParams(lp);
        }
        LinearLayout.LayoutParams lp = wrapLp(0);
        lp.leftMargin = Ui.dp(this, GUTTER);
        lp.rightMargin = Ui.dp(this, GUTTER);
        root.addView(row, lp);
    }

    private void bindGallery(LinearLayout root, int rowIdx) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(oneLine("相册", 17, Color.WHITE, true));
        TextView count = oneLine(String.valueOf(galleryCurrent().size()), 13,
                Color.argb(115, 255, 255, 255), false);
        LinearLayout.LayoutParams countLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        countLp.leftMargin = Ui.dp(this, 8);
        head.addView(count, countLp);
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setBackground(roundBg(Color.argb(18, 255, 255, 255),
                Color.argb(15, 255, 255, 255), 999));
        tabs.setPadding(Ui.dp(this, 4), Ui.dp(this, 4),
                Ui.dp(this, 4), Ui.dp(this, 4));
        String[] labels = {"背景", "海报", "Logo"};
        for (int i = 0; i < labels.length; i++) {
            boolean selected = galleryTab == i;
            Button tab = new Button(this);
            tab.setText(labels[i]);
            tab.setAllCaps(false);
            tab.setTextSize(Ui.sp(this, 12.5f));
            tab.setGravity(Gravity.CENTER);
            tab.setIncludeFontPadding(false);
            tab.setPadding(Ui.dp(this, 14), Ui.dp(this, 4),
                    Ui.dp(this, 14), Ui.dp(this, 4));
            tab.setMinWidth(0); tab.setMinHeight(0);
            tab.setMinimumWidth(0); tab.setMinimumHeight(0);
            tab.setStateListAnimator(null);
            tab.setElevation(0);
            tab.setTextColor(new android.content.res.ColorStateList(
                    new int[][]{{android.R.attr.state_focused}, {}},
                    new int[]{Color.WHITE, selected ? Color.WHITE
                            : Color.argb(140, 255, 255, 255)}));
            StateListDrawable bg = new StateListDrawable();
            GradientDrawable f = roundBg(Color.argb(70, 255, 255, 255),
                    Ui.focusColor(), 999);
            f.setStroke(Ui.dp(this, 2), Ui.focusColor());
            bg.addState(new int[]{android.R.attr.state_focused}, f);
            bg.addState(new int[]{}, roundBg(selected
                    ? Color.argb(46, 255, 255, 255) : Color.TRANSPARENT, 0, 999));
            tab.setBackground(bg);
            tab.setTag(new int[]{rowIdx, i, KIND_CHIP});
            final int tabIdx = i;
            tab.setOnClickListener(v -> {
                if (galleryTab != tabIdx) {
                    galleryTab = tabIdx;
                    rebuildRows();
                }
            });
            tabs.addView(tab, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        head.addView(tabs);
        LinearLayout.LayoutParams headLp = wrapLp(28);
        headLp.leftMargin = Ui.dp(this, GUTTER);
        headLp.rightMargin = Ui.dp(this, GUTTER);
        root.addView(head, headLp);
        List<String> items = galleryCurrent();
        if (items.isEmpty()) {
            TextView empty = oneLine("暂无此类相册资源", 13,
                    Color.argb(115, 255, 255, 255), false);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 104));
            lp.leftMargin = Ui.dp(this, GUTTER);
            empty.setGravity(Gravity.CENTER_VERTICAL);
            root.addView(empty, lp);
            return;
        }
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            int w = galleryTab == 0 ? 264 : galleryTab == 1 ? 126 : 156;
            int h = galleryTab == 0 ? 149 : galleryTab == 1 ? 189 : 88;
            LinearLayout card = cardRoot(w, 12, rowIdx, i);
            if (galleryTab == 2) {
                FrameLayout box = new FrameLayout(this);
                box.setDuplicateParentStateEnabled(true);
                clipRound(box, 14);
                box.setBackground(roundBg(Color.argb(18, 255, 255, 255),
                        Color.argb(18, 255, 255, 255), Ui.cornerDp(14)));
                ImageView img = new ImageView(this);
                img.setScaleType(ImageView.ScaleType.FIT_CENTER);
                FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(
                        Ui.dp(this, w - 32), Ui.dp(this, h - 32));
                ilp.gravity = Gravity.CENTER;
                box.addView(img, ilp);
                deferImage(img, HeroArt.img(items.get(i), "w500"), Ui.dp(this, w - 32), Ui.dp(this, h - 32));
                View ring = new View(this);
                ring.setBackground(cardFrame(14));
                ring.setDuplicateParentStateEnabled(true);
                box.addView(ring, new FrameLayout.LayoutParams(
                        Ui.dp(this, w), Ui.dp(this, h)));
                card.addView(box, new LinearLayout.LayoutParams(
                        Ui.dp(this, w), Ui.dp(this, h)));
            } else {
                card.addView(imageBox(w, h, items.get(i), 14));
            }
            final int index = i;
            final int tab = galleryTab;
            card.setOnClickListener(v -> openGalleryLightbox(tab, index));
            cards.add(card);
        }
        LinearLayout.LayoutParams lp = wrapLp(12);
        lp.bottomMargin = Ui.dp(this, 12);
        root.addView(s2Row(cards), lp);
    }

    private void bindStudio(LinearLayout root) {
        FrameLayout box = new FrameLayout(this);
        if (studioId == 1024 || studioName.toLowerCase(Locale.ROOT)
                .contains("prime video")
                || studioName.toLowerCase(Locale.ROOT).contains("amazon")) {
            TextView prime = oneLine("亚马逊视频", 19,
                    Color.rgb(0, 168, 225), true);
            prime.setGravity(Gravity.CENTER);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER;
            box.addView(prime, lp);
        } else if (!studioLogo.isEmpty()) {
            FrameLayout pill = new FrameLayout(this);
            pill.setBackground(roundBg(Color.argb(15, 255, 255, 255),
                    Color.argb(15, 255, 255, 255), 16));
            ImageView img = new ImageView(this);
            img.setScaleType(ImageView.ScaleType.FIT_CENTER);
            img.setColorFilter(Color.argb(217, 255, 255, 255));
            FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(
                    Ui.dp(this, 140), Ui.dp(this, 28));
            ilp.gravity = Gravity.CENTER;
            ilp.leftMargin = Ui.dp(this, 20); ilp.rightMargin = Ui.dp(this, 20);
            ilp.topMargin = Ui.dp(this, 10); ilp.bottomMargin = Ui.dp(this, 10);
            pill.addView(img, ilp);
            Ui.loadDirectImage(this, img, studioLogo, Ui.dp(this, 140), Ui.dp(this, 28), null);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER;
            box.addView(pill, lp);
        } else {
            TextView name = oneLine(studioName.toUpperCase(Locale.ROOT), 14,
                    Color.argb(128, 255, 255, 255), true);
            name.setGravity(Gravity.CENTER);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.CENTER;
            box.addView(name, lp);
        }
        LinearLayout.LayoutParams lp = wrapLp(28);
        lp.bottomMargin = Ui.dp(this, 28);
        lp.leftMargin = Ui.dp(this, GUTTER);
        lp.rightMargin = Ui.dp(this, GUTTER);
        root.addView(box, lp);
    }

    private void bindSimilar2(LinearLayout root, int rowIdx) {
        s2Heading(root, "相似作品", studioName.isEmpty() ? 28 : 8, -1);
        List<Work> works = mergedSimilar();
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < works.size(); i++) {
            Work w = works.get(i);
            LinearLayout card = cardRoot(360, 20, rowIdx, i);
            card.addView(imageBox(360, 203,
                    w.backdrop.isEmpty() ? w.poster : w.backdrop, 12));
            card.addView(oneLine(w.title.isEmpty() ? " " : w.title, 15, Color.WHITE, true), wrapLp(10));
            // 年份空占位同排等高
            card.addView(oneLine(w.year.isEmpty() ? " " : w.year, 12.5f,
                    Color.argb(128, 255, 255, 255), false), wrapLp(2));
            int filled = (int) Math.round(w.vote / 2);
            StringBuilder stars = new StringBuilder();
            for (int s = 0; s < 5; s++) stars.append(s < filled ? "★" : "☆");
            card.addView(oneLine(stars + "  "
                    + (w.vote > 0 ? String.format(Locale.US, "%.1f", w.vote)
                    : "暂无评分"), 12, Color.rgb(250, 204, 21), true), wrapLp(4));
            // 空简介不塞假文案：空占位恒三行高，同排卡等高
            TextView ov = Ui.text(this, w.overview,
                    12, Color.argb(140, 255, 255, 255));
            ov.setMaxLines(3);
            ov.setMinLines(3);
            ov.setEllipsize(TextUtils.TruncateAt.END);
            ov.setLineSpacing(0, 18.24f / 12f);
            ov.setIncludeFontPadding(false);
            card.addView(ov, wrapLp(6));
            card.setOnClickListener(v -> openWork(w));
            cards.add(card);
        }
        LinearLayout.LayoutParams lp = wrapLp(0);
        lp.bottomMargin = Ui.dp(this, 64);
        root.addView(s2Row(cards), lp);
    }

    // 相册灯箱：左右切、确认设头图/锁定 Logo（照 A）
    private int lightboxTab = -1, lightboxIndex = 0;

    private void openGalleryLightbox(int tab, int index) {
        List<String> items = tab == 1 ? galleryPosters
                : tab == 2 ? galleryLogos : galleryBackdrops;
        if (items.isEmpty()) return;
        captureOverlayReturn();
        lightboxTab = tab;
        lightboxIndex = Math.max(0, Math.min(index, items.size() - 1));
        showGalleryLightbox();
    }

    private void showGalleryLightbox() {
        List<String> items = lightboxTab == 1 ? galleryPosters
                : lightboxTab == 2 ? galleryLogos : galleryBackdrops;
        if (items.isEmpty()) return;
        overlay.removeAllViews();
        overlay.setBackgroundColor(Color.argb(245, 10, 13, 17));
        overlay.setVisibility(View.VISIBLE);
        String item = items.get(lightboxIndex);
        String url = lightboxTab == 2 ? HeroArt.img(item, "w500") : item;
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (lightboxTab == 2)
            img.setBackgroundColor(Color.rgb(112, 117, 121));
        Ui.loadDirectImage(this, img, url, Ui.dp(this, 960), Ui.dp(this, 540), null);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(
                Ui.dp(this, 960), Ui.dp(this, 540));
        ilp.gravity = Gravity.CENTER;
        ilp.bottomMargin = Ui.dp(this, 70);
        overlay.addView(img, ilp);
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView caption = oneLine((lightboxIndex + 1) + " / " + items.size()
                + " · 左右键切换", 13, Color.WHITE, false);
        bar.addView(caption);
        Button action = Ui.capsule(this, lightboxTab == 2
                ? (item.equals(lockedLogoPath) ? "解除 Logo 锁定" : "锁定此 Logo")
                : "设为头图");
        action.setOnClickListener(v -> {
            if (lightboxTab == 2) {
                boolean lock = !item.equals(lockedLogoPath);
                if (writeLockedLogo(lock ? item : "")) {
                    lockedLogoPath = lock ? item : "";
                    if (lock) logo = HeroArt.img(item, "w500");
                    refreshHeroPreserveFocus();
                    showGalleryLightbox();
                } else {
                    Toast.makeText(this, "Logo 保存失败，请重试",
                            Toast.LENGTH_SHORT).show();
                }
            } else {
                backdrop = item;
                heroSlides.remove(item);
                heroSlides.add(0, item);
                heroIndex = 0;
                applyBackdrop();
                refreshHeroPreserveFocus();
                closeOverlay();
                list.scrollToPosition(0);
            }
        });
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 40));
        alp.leftMargin = Ui.dp(this, 16);
        bar.addView(action, alp);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        blp.bottomMargin = Ui.dp(this, 24);
        overlay.addView(bar, blp);
        action.post(action::requestFocus);
    }

    private void bindNotice(LinearLayout root, int rowIdx) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setBackground(roundBg(Color.argb(200, 22, 26, 36), 0, 14));
        box.setPadding(Ui.dp(this, 18), Ui.dp(this, 12), Ui.dp(this, 18), Ui.dp(this, 12));
        TextView tv = Ui.text(this, notice, 13, Color.argb(220, 255, 255, 255));
        box.addView(tv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (noticeRetry) {
            Button retry = Ui.capsule(this, "重试");
            retry.setTag(new int[]{rowIdx, 0, KIND_CARD});
            retry.setOnClickListener(v -> load());
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 38));
            rlp.leftMargin = Ui.dp(this, 14);
            box.addView(retry, rlp);
        }
        LinearLayout.LayoutParams lp = wrapLp(6);
        lp.leftMargin = Ui.dp(this, GUTTER);
        lp.rightMargin = Ui.dp(this, 32);
        root.addView(box, lp);
    }

    // ---- 分区通用 ----
    private void shelfTitle(LinearLayout root, String text) {
        TextView t = oneLine(text, 18, Color.WHITE, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, GUTTER);
        lp.rightMargin = Ui.dp(this, 32);
        lp.topMargin = Ui.dp(this, 30);
        lp.bottomMargin = Ui.dp(this, 14);
        root.addView(t, lp);
    }

    private RecyclerView horizontalRow(List<View> cards) {
        // 末卡右距清零：行右内边距已是边距，不再叠一层卡距
        if (cards != null && !cards.isEmpty()) {
            View last = cards.get(cards.size() - 1);
            if (last.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams lp =
                        (ViewGroup.MarginLayoutParams) last.getLayoutParams();
                lp.rightMargin = 0;
                last.setLayoutParams(lp);
            }
        }
        RecyclerView rv = new RecyclerView(this);
        rv.setLayoutManager(new LinearLayoutManager(this,
                LinearLayoutManager.HORIZONTAL, false));
        Ui.tune(rv);
        rv.setRecycledViewPool(Ui.sharedRowPool());
        rv.setClipToPadding(false);
        rv.setPadding(Ui.dp(this, GUTTER), 0, Ui.dp(this, 32), 0);
        rv.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @NonNull @Override
            public RecyclerView.ViewHolder onCreateViewHolder(
                    @NonNull ViewGroup parent, int vt) {
                FrameLayout f = new FrameLayout(TmdbDetailActivity.this);
                f.setLayoutParams(new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerView.ViewHolder(f) {};
            }
            @Override
            public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int p) {
                FrameLayout f = (FrameLayout) holder.itemView;
                f.removeAllViews();
                View card = cards.get(p);
                // 卡图延迟加载：上百张卡预建时不全量发 Glide 请求，
                // 绑到屏上（RecyclerView 预取范围）才真加载。
                loadDeferredImages(card);
                if (card.getParent() != null)
                    ((ViewGroup) card.getParent()).removeView(card);
                f.addView(card);
            }
            @Override public int getItemCount() { return cards.size(); }
        });
        return rv;
    }

    /** 延迟图标记：url + 目标像素宽高，绑卡时 loadDeferredImages 消费。 */
    private void deferImage(ImageView img, String url, int wPx, int hPx) {
        if (url == null || url.isEmpty()) return;
        img.setTag(new Object[]{url, wPx, hPx});
    }

    private void loadDeferredImages(View v) {
        if (v instanceof ImageView && v.getTag() instanceof Object[]) {
            Object[] t = (Object[]) v.getTag();
            v.setTag(null);
            Ui.loadDirectImage(this, (ImageView) v, (String) t[0],
                    (Integer) t[1], (Integer) t[2], null);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++)
                loadDeferredImages(g.getChildAt(i));
        }
    }

    private LinearLayout cardRoot(int wDp, int gapDp, int rowIdx, int pos) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setElevation(0);
        RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                Ui.dp(this, wDp), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = Ui.dp(this, gapDp);
        card.setLayoutParams(lp);
        card.setTag(new int[]{rowIdx, pos, KIND_CARD});
        return card;
    }

    private FrameLayout imageBox(int wDp, int hDp, String url, float radiusDp) {
        FrameLayout box = new FrameLayout(this);
        box.setDuplicateParentStateEnabled(true);
        // 容器统一真裁：后加的徽标/遮罩/底栏也一起裁，不露方角
        clipRound(box, radiusDp);
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setBackground(roundBg(Color.argb(15, 255, 255, 255), 0,
                Ui.cornerDp(radiusDp)));
        box.addView(img, new FrameLayout.LayoutParams(
                Ui.dp(this, wDp), Ui.dp(this, hDp)));
        deferImage(img, url, Ui.dp(this, wDp), Ui.dp(this, hDp));
        View ring = new View(this);
        ring.setBackground(cardFrame(radiusDp));
        ring.setDuplicateParentStateEnabled(true);
        box.addView(ring, new FrameLayout.LayoutParams(
                Ui.dp(this, wDp), Ui.dp(this, hDp)));
        return box;
    }

    // ---- 分集 ----
    private void bindEpisodes(LinearLayout root, int rowIdx) {
        if (style2) { bindEpisodes2(root, rowIdx); return; }
        shelfTitle(root, "分集");
        if (seasons.size() > 1) {
            List<View> chips = new ArrayList<>();
            for (int i = 0; i < seasons.size(); i++) {
                Season s = seasons.get(i);
                boolean selected = s.number == selectedSeason;
                Button chip = new Button(this);
                chip.setText(s.name.isEmpty() ? "第 " + s.number + " 季" : s.name);
                chip.setAllCaps(false);
                chip.setTextSize(Ui.sp(this, 13));
                chip.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                chip.setGravity(Gravity.CENTER);
                chip.setIncludeFontPadding(false);
                chip.setPadding(Ui.dp(this, 16), Ui.dp(this, 8),
                        Ui.dp(this, 16), Ui.dp(this, 8));
                chip.setMinWidth(0); chip.setMinHeight(0);
                chip.setMinimumWidth(0); chip.setMinimumHeight(0);
                chip.setStateListAnimator(null);
                chip.setElevation(0);
                chip.setTextColor(new android.content.res.ColorStateList(
                        new int[][]{{android.R.attr.state_focused}, {}},
                        new int[]{Color.rgb(7, 8, 10),
                                selected ? Color.rgb(7, 8, 10) : Color.WHITE}));
                StateListDrawable bg = new StateListDrawable();
                GradientDrawable f = roundBg(Ui.focusColor(), Ui.focusColor(), 18);
                f.setStroke(Ui.dp(this, 2), Ui.focusColor());
                bg.addState(new int[]{android.R.attr.state_focused}, f);
                bg.addState(new int[]{}, roundBg(selected ? Color.WHITE
                        : Color.argb(26, 255, 255, 255), 0, 18));
                chip.setBackground(bg);
                chip.setTag(new int[]{rowIdx, i, KIND_CHIP});
                final int number = s.number;
                chip.setOnClickListener(v -> {
                    if (number != selectedSeason) loadSeason(number, false);
                });
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.rightMargin = Ui.dp(this, 8);
                chip.setLayoutParams(lp);
                chips.add(chip);
            }
            LinearLayout.LayoutParams clp = wrapLp(0);
            clp.bottomMargin = Ui.dp(this, 16);
            root.addView(horizontalRow(chips), clp);
        }
        List<Episode> eps = seasonEpisodes.get(selectedSeason);
        if (eps == null || eps.isEmpty()) {
            TextView tv = oneLine(seasonLoading ? "分集加载中…" : "暂无分集资料",
                    13, Color.argb(166, 255, 255, 255), false);
            LinearLayout.LayoutParams lp = wrapLp(0);
            lp.leftMargin = Ui.dp(this, GUTTER);
            root.addView(tv, lp);
            return;
        }
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < eps.size(); i++) {
            Episode ep = eps.get(i);
            LinearLayout card = cardRoot(288, 18, rowIdx, i);
            FrameLayout box = imageBox(288, 162, ep.still, 12);
            TextView badge = oneLine("第 " + ep.number + " 集", 11, Color.WHITE, true);
            badge.setBackground(roundBg(Color.argb(128, 0, 0, 0), 0, 6));
            badge.setPadding(Ui.dp(this, 7), Ui.dp(this, 3),
                    Ui.dp(this, 7), Ui.dp(this, 3));
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.gravity = Gravity.TOP | Gravity.START;
            blp.leftMargin = Ui.dp(this, 8);
            blp.topMargin = Ui.dp(this, 8);
            box.addView(badge, blp);
            if (ep.runtime > 0) {
                TextView rt = oneLine(minutesText(ep.runtime), 11,
                        Color.argb(230, 255, 255, 255), true);
                FrameLayout.LayoutParams rlp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.gravity = Gravity.BOTTOM | Gravity.END;
                rlp.rightMargin = Ui.dp(this, 10);
                rlp.bottomMargin = Ui.dp(this, 8);
                box.addView(rt, rlp);
            }
            card.addView(box);
            card.addView(oneLine(ep.name.isEmpty()
                    ? "第 " + ep.number + " 集" : ep.name, 14, Color.WHITE, true),
                    wrapLp(10));
            // 空简介占位恒两行、不塞假文案，同排分集卡等高
            TextView ov = Ui.text(this, ep.overview, 12,
                    Color.argb(140, 255, 255, 255));
            ov.setMaxLines(2);
            ov.setMinLines(2);
            ov.setEllipsize(TextUtils.TruncateAt.END);
            ov.setLineSpacing(0, 17f / 12f);
            ov.setIncludeFontPadding(false);
            card.addView(ov, wrapLp(4));
            final int epSeason = selectedSeason;
            final int epNumber = ep.number;
            card.setOnClickListener(v -> openSearch(epSeason, epNumber));
            cards.add(card);
        }
        root.addView(horizontalRow(cards));
    }

    /** 样式二分集照 A Style2SeasonEpisodes：季标题 20sp、范围胶囊、卡 288×162 间距 24。 */
    private void bindEpisodes2(LinearLayout root, int rowIdx) {
        List<Episode> eps = seasonEpisodes.get(selectedSeason);
        int chipPos = 0;
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        String seasonLabel = selectedSeason == 0 ? "特别篇"
                : "第" + selectedSeason + "季";
        if (seasons.size() > 1) {
            Button seasonBtn = new Button(this);
            seasonBtn.setText(seasonLabel + "  ⌄");
            seasonBtn.setAllCaps(false);
            seasonBtn.setTextSize(Ui.sp(this, 20));
            seasonBtn.setTypeface(Typeface.create("sans-serif-medium",
                    Typeface.NORMAL));
            seasonBtn.setGravity(Gravity.CENTER_VERTICAL);
            seasonBtn.setIncludeFontPadding(false);
            seasonBtn.setPadding(Ui.dp(this, 8), 0, Ui.dp(this, 8), 0);
            seasonBtn.setMinWidth(0); seasonBtn.setMinHeight(0);
            seasonBtn.setMinimumWidth(0); seasonBtn.setMinimumHeight(0);
            seasonBtn.setStateListAnimator(null);
            seasonBtn.setElevation(0);
            seasonBtn.setTextColor(s2CapsuleText());
            StateListDrawable bg = new StateListDrawable();
            bg.addState(new int[]{android.R.attr.state_focused},
                    roundBg(Ui.focusColor(), Ui.focusColor(), 14));
            bg.addState(new int[]{}, roundBg(Color.TRANSPARENT, 0, 14));
            seasonBtn.setBackground(bg);
            seasonBtn.setTag(new int[]{rowIdx, chipPos++, KIND_CHIP});
            seasonBtn.setOnClickListener(v -> openSeasonPicker());
            head.addView(seasonBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 36)));
        } else {
            head.addView(oneLine(seasonLabel, 20, Color.WHITE, true));
        }
        LinearLayout.LayoutParams headLp = wrapLp(12);
        headLp.leftMargin = Ui.dp(this, GUTTER);
        headLp.rightMargin = Ui.dp(this, GUTTER);
        root.addView(head, headLp);
        if (eps != null && eps.size() > 10) {
            List<View> ranges = new ArrayList<>();
            for (int start = 0; start < eps.size(); start += 10) {
                int end = Math.min(start + 9, eps.size() - 1);
                int first = eps.get(start).number, last = eps.get(end).number;
                Button range = new Button(this);
                range.setText(first == last ? String.valueOf(first)
                        : first + "-" + last);
                range.setAllCaps(false);
                range.setTextSize(Ui.sp(this, 14));
                range.setGravity(Gravity.CENTER);
                range.setIncludeFontPadding(false);
                range.setPadding(Ui.dp(this, 12), Ui.dp(this, 4),
                        Ui.dp(this, 12), Ui.dp(this, 4));
                range.setMinWidth(0); range.setMinHeight(0);
                range.setMinimumWidth(0); range.setMinimumHeight(0);
                range.setStateListAnimator(null);
                range.setElevation(0);
                range.setTextColor(s2CapsuleText());
                StateListDrawable bg = new StateListDrawable();
                bg.addState(new int[]{android.R.attr.state_focused},
                        roundBg(Ui.focusColor(), Ui.focusColor(), 999));
                bg.addState(new int[]{}, roundBg(
                        Color.argb(18, 255, 255, 255), 0, 999));
                range.setBackground(bg);
                range.setTag(new int[]{rowIdx, chipPos++, KIND_CHIP});
                final int target = start;
                range.setOnClickListener(v -> focusTag(
                        new int[]{rowIdx, target, KIND_CARD}, true));
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 28));
                lp.rightMargin = Ui.dp(this, 8);
                range.setLayoutParams(lp);
                ranges.add(range);
            }
            LinearLayout.LayoutParams rlp = wrapLp(12);
            root.addView(s2Row(ranges), rlp);
        }
        if (eps == null || eps.isEmpty()) {
            TextView tv = oneLine(seasonLoading ? "分集加载中…"
                    : "暂无本季分集信息", 12,
                    Color.argb(153, 255, 255, 255), false);
            LinearLayout.LayoutParams lp = wrapLp(20);
            lp.leftMargin = Ui.dp(this, GUTTER);
            lp.bottomMargin = Ui.dp(this, 20);
            root.addView(tv, lp);
            return;
        }
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < eps.size(); i++) {
            Episode ep = eps.get(i);
            LinearLayout card = cardRoot(288, 24, rowIdx, i);
            FrameLayout box = imageBox(288, 162,
                    ep.still.isEmpty() ? backdrop : ep.still, 10);
            View shade = new View(this);
            shade.setBackground(new GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{Color.TRANSPARENT, Color.TRANSPARENT,
                            Color.argb(163, 0, 0, 0)}));
            box.addView(shade, new FrameLayout.LayoutParams(
                    Ui.dp(this, 288), Ui.dp(this, 162)));
            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            info.addView(oneLine(String.format(Locale.US, "S%02dE%02d",
                    selectedSeason, ep.number), 10, Color.WHITE, true));
            LinearLayout bottom = new LinearLayout(this);
            bottom.setOrientation(LinearLayout.HORIZONTAL);
            bottom.addView(oneLine(ep.runtime > 0 ? ep.runtime + "分钟" : " ",
                    9, Color.WHITE, false), new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            bottom.addView(oneLine(ep.airDate.isEmpty() ? " " : ep.airDate,
                    9, Color.WHITE, false));
            info.addView(bottom);
            FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            ilp.gravity = Gravity.BOTTOM;
            ilp.leftMargin = Ui.dp(this, 10);
            ilp.rightMargin = Ui.dp(this, 10);
            ilp.bottomMargin = Ui.dp(this, 8);
            box.addView(info, ilp);
            card.addView(box);
            card.addView(oneLine(ep.name.isEmpty()
                    ? "第" + ep.number + "集" : ep.name, 13.5f,
                    Color.WHITE, true), wrapLp(7));
            TextView ov = Ui.text(this, ep.overview, 10.5f,
                    Color.argb(148, 255, 255, 255));
            ov.setMaxLines(2);
            ov.setMinLines(2);
            ov.setEllipsize(TextUtils.TruncateAt.END);
            ov.setLineSpacing(0, 13f / 10.5f);
            ov.setIncludeFontPadding(false);
            card.addView(ov, wrapLp(2));
            final int epSeason = selectedSeason;
            final int epNumber = ep.number;
            card.setOnClickListener(v -> openSearch(epSeason, epNumber));
            cards.add(card);
        }
        LinearLayout.LayoutParams lp = wrapLp(8);
        lp.topMargin = Ui.dp(this, 15);
        lp.bottomMargin = Ui.dp(this, 2);
        root.addView(s2Row(cards), lp);
    }

    private void openSeasonPicker() {
        captureOverlayReturn();
        overlay.removeAllViews();
        overlay.setBackgroundColor(Color.argb(242, 16, 21, 26));
        overlay.setVisibility(View.VISIBLE);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        col.setPadding(Ui.dp(this, 440), Ui.dp(this, 60),
                Ui.dp(this, 440), Ui.dp(this, 60));
        TextView heading = oneLine("选择季", 18, Color.WHITE, true);
        heading.setGravity(Gravity.CENTER);
        col.addView(heading, wrapLp(0));
        Button firstFocus = null;
        for (Season s : seasons) {
            Button item = Ui.capsule(this,
                    (s.number == 0 ? "特别篇" : "第 " + s.number + " 季")
                            + (s.episodeCount > 0
                            ? "  ·  " + s.episodeCount + " 集" : "")
                            + (s.number == selectedSeason ? "  ●" : ""));
            final int number = s.number;
            item.setOnClickListener(v -> {
                closeOverlay();
                if (number != selectedSeason) loadSeason(number, false);
            });
            LinearLayout.LayoutParams lp = wrapLp(10);
            lp.height = Ui.dp(this, 44);
            col.addView(item, lp);
            if (s.number == selectedSeason) firstFocus = item;
        }
        overlay.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        if (firstFocus != null) {
            Button f = firstFocus;
            f.post(f::requestFocus);
        }
    }

    // ---- 演员 / 主创 ----
    private void bindPeople(LinearLayout root, int rowIdx, String heading,
                            List<Person> people) {
        shelfTitle(root, heading);
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < people.size(); i++) {
            Person p = people.get(i);
            LinearLayout card = cardRoot(92, 22, rowIdx, i);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            FrameLayout avatarBox = new FrameLayout(this);
            avatarBox.setDuplicateParentStateEnabled(true);
            // 圆头像真裁圆（999=胶囊口径不随方正/圆润档变），框同为圆框
            clipRound(avatarBox, 999);
            ImageView avatar = new ImageView(this);
            avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
            avatar.setBackground(circleBg(Color.rgb(38, 50, 56), 0));
            avatarBox.addView(avatar, new FrameLayout.LayoutParams(
                    Ui.dp(this, 84), Ui.dp(this, 84)));
            if (!p.avatar.isEmpty())
                deferImage(avatar, p.avatar, Ui.dp(this, 84), Ui.dp(this, 84));
            else {
                TextView initial = Ui.text(this,
                        p.name.isEmpty() ? "?" : p.name.substring(0, 1), 26,
                        Color.argb(179, 255, 255, 255));
                initial.setGravity(Gravity.CENTER);
                avatarBox.addView(initial, new FrameLayout.LayoutParams(
                        Ui.dp(this, 84), Ui.dp(this, 84)));
            }
            View ring = new View(this);
            ring.setBackground(cardFrame(999));
            ring.setDuplicateParentStateEnabled(true);
            avatarBox.addView(ring, new FrameLayout.LayoutParams(
                    Ui.dp(this, 84), Ui.dp(this, 84)));
            card.addView(avatarBox, new LinearLayout.LayoutParams(
                    Ui.dp(this, 84), Ui.dp(this, 84)));
            TextView name = oneLine(p.name.isEmpty() ? " " : p.name, 13, Color.WHITE, true);
            name.setGravity(Gravity.CENTER);
            card.addView(name, wrapLp(9));
            TextView role = oneLine(p.role.isEmpty() ? " " : p.role, 11.5f,
                    Color.argb(128, 255, 255, 255), false);
            role.setGravity(Gravity.CENTER);
            card.addView(role, wrapLp(2));
            card.setOnClickListener(v -> openPerson(p));
            cards.add(card);
        }
        root.addView(horizontalRow(cards));
    }

    // ---- 全部季 ----
    private void bindSeasons(LinearLayout root, int rowIdx) {
        shelfTitle(root, "全部季");
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < seasons.size(); i++) {
            Season s = seasons.get(i);
            LinearLayout card = cardRoot(128, 16, rowIdx, i);
            card.addView(imageBox(128, 192, s.poster, 10));
            card.addView(oneLine(s.name.isEmpty()
                    ? "第 " + s.number + " 季" : s.name, 13, Color.WHITE, true),
                    wrapLp(8));
            // 集数空占位同排等高
            card.addView(oneLine(s.episodeCount > 0
                    ? s.episodeCount + " 集" : " ", 11.5f,
                    Color.argb(128, 255, 255, 255), false), wrapLp(2));
            card.setOnClickListener(v -> loadSeason(s.number, true));
            cards.add(card);
        }
        root.addView(horizontalRow(cards));
    }

    // ---- 剧照 ----
    private void bindStills(LinearLayout root, int rowIdx) {
        shelfTitle(root, "剧照");
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < stills.size(); i++) {
            LinearLayout card = cardRoot(320, 14, rowIdx, i);
            card.addView(imageBox(320, 180, stills.get(i), 12));
            final int index = i;
            card.setOnClickListener(v -> openStill(index));
            cards.add(card);
        }
        root.addView(horizontalRow(cards));
    }

    // ---- 猜你喜欢 / 相似推荐 ----
    private void bindWorks(LinearLayout root, int rowIdx, String heading,
                           List<Work> works) {
        shelfTitle(root, heading);
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < works.size(); i++) {
            Work w = works.get(i);
            LinearLayout card = cardRoot(136, 16, rowIdx, i);
            card.addView(imageBox(136, 204, w.poster, 10));
            card.addView(oneLine(w.title.isEmpty() ? " " : w.title, 13, Color.WHITE, true), wrapLp(8));
            // 年份空占位同排等高
            card.addView(oneLine(w.year.isEmpty() ? " " : w.year, 11.5f,
                    Color.argb(128, 255, 255, 255), false), wrapLp(2));
            card.setOnClickListener(v -> openWork(w));
            cards.add(card);
        }
        root.addView(horizontalRow(cards));
    }

    private void openWork(Work w) {
        Intent in = new Intent(this, TmdbDetailActivity.class);
        in.putExtra("tmdbId", w.id);
        in.putExtra("isMovie", w.movie);
        in.putExtra("title", w.title);
        in.putExtra("year", w.year);
        in.putExtra("poster", w.poster);
        in.putExtra("backdrop", w.backdrop);
        in.putExtra("desc", w.overview);
        in.putExtra("rating", w.vote);
        startActivity(in);
    }

    // ---- 关于 ----
    private void bindAbout(LinearLayout root) {
        shelfTitle(root, "关于");
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        if (!tagline.isEmpty()) {
            TextView tg = Ui.text(this, tagline, 15, Color.WHITE);
            tg.setTypeface(Typeface.DEFAULT_BOLD);
            tg.setIncludeFontPadding(false);
            left.addView(tg);
        }
        if (!overview.isEmpty()) {
            TextView ov = Ui.text(this, overview, 14,
                    Color.argb(184, 255, 255, 255));
            ov.setLineSpacing(0, 23f / 14f);
            ov.setIncludeFontPadding(false);
            left.addView(ov, wrapLp(tagline.isEmpty() ? 0 : 8));
        } else if (!seedSub.isEmpty()) {
            left.addView(Ui.text(this, seedSub, 14,
                    Color.argb(184, 255, 255, 255)));
        }
        row.addView(left, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        List<String[]> facts = new ArrayList<>();
        List<String> directors = new ArrayList<>(), writers = new ArrayList<>();
        for (Person p : crew) {
            if ("导演".equals(p.role) && directors.size() < 3
                    && !directors.contains(p.name)) directors.add(p.name);
            if ("编剧".equals(p.role) && writers.size() < 3
                    && !writers.contains(p.name)) writers.add(p.name);
        }
        if (!directors.isEmpty()) facts.add(new String[]{"导演", String.join(" / ", directors)});
        if (!writers.isEmpty()) facts.add(new String[]{"编剧", String.join(" / ", writers)});
        if (!genres.isEmpty()) facts.add(new String[]{"类型", String.join(" / ", genres)});
        if (!date.isEmpty()) facts.add(new String[]{isMovie ? "上映" : "首播", date});
        else if (!year.isEmpty()) facts.add(new String[]{isMovie ? "上映" : "首播", year});
        if (!isMovie && (numSeasons > 0 || numEpisodes > 0)) {
            List<String> scale = new ArrayList<>();
            if (numSeasons > 0) scale.add(numSeasons + " 季");
            if (numEpisodes > 0) scale.add(numEpisodes + " 集");
            facts.add(new String[]{"规模", String.join(" · ", scale)});
        }
        if (!companies.isEmpty())
            facts.add(new String[]{"出品", String.join(" / ", companies)});
        if (!keywords.isEmpty())
            facts.add(new String[]{"关键词", String.join(" / ", keywords)});
        if (!imdbId.isEmpty()) facts.add(new String[]{"IMDb 编号", imdbId});
        if (!facts.isEmpty()) {
            LinearLayout right = new LinearLayout(this);
            right.setOrientation(LinearLayout.VERTICAL);
            for (String[] fact : facts) {
                LinearLayout line = new LinearLayout(this);
                line.setOrientation(LinearLayout.HORIZONTAL);
                line.setPadding(0, Ui.dp(this, 7), 0, Ui.dp(this, 7));
                line.addView(oneLine(fact[0], 13,
                        Color.argb(115, 255, 255, 255), false),
                        new LinearLayout.LayoutParams(Ui.dp(this, 76),
                                ViewGroup.LayoutParams.WRAP_CONTENT));
                TextView value = Ui.text(this, fact[1], 13,
                        Color.argb(224, 255, 255, 255));
                value.setLineSpacing(0, 19f / 13f);
                value.setIncludeFontPadding(false);
                line.addView(value, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                right.addView(line);
            }
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f);
            rlp.leftMargin = Ui.dp(this, 48);
            row.addView(right, rlp);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = Ui.dp(this, GUTTER);
        lp.rightMargin = Ui.dp(this, 40);
        lp.bottomMargin = Ui.dp(this, 56);
        root.addView(row, lp);
    }

    // ---------------------------------------------------------------- 收藏（照 A VodCollect）
    /** 带站源进页照 A 用站源收藏；推荐进页无站源，用 tmdb 伪源存进同一收藏表，收藏页点开回本页。 */
    private boolean hasVodRef() {
        return !vodSourceKey.isEmpty() && !vodId.isEmpty();
    }

    private String favSourceKey() { return hasVodRef() ? vodSourceKey : "tmdb"; }

    private String favVodId() {
        return hasVodRef() ? vodId
                : (isMovie ? "movie:" : "tv:") + tmdbId;
    }

    private void loadFavoriteState() {
        if (!hasVodRef() && tmdbId <= 0) return;
        final String sk = favSourceKey(), vid = favVodId();
        io.execute(() -> {
            boolean saved = false;
            try {
                saved = AppDataManager.get().getVodCollectDao()
                        .getVodCollect(sk, vid) != null;
            } catch (Throwable ignored) {}
            final boolean result = saved;
            main.post(() -> {
                if (isFinishing()) return;
                favoriteSaved = result;
                favoriteLoaded = true;
                syncFavBtn();
            });
        });
    }

    private void syncFavBtn() {
        if (favBtn == null) return;
        favBtn.setText(style2 ? (favoriteSaved ? "★" : "☆")
                : (favoriteSaved ? "★ 已收藏" : "☆ 收藏"));
        favBtn.setContentDescription(favoriteSaved ? "取消收藏" : "收藏");
    }

    private void toggleFavorite() {
        if (!hasVodRef() && tmdbId <= 0) {
            Toast.makeText(this, "还没匹配到 TMDB，匹配后才能收藏",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        final boolean target = !favoriteSaved;
        VodInfo info = new VodInfo();
        info.id = favVodId();
        info.sourceKey = favSourceKey();
        info.name = hasVodRef() && !vodName.isEmpty() ? vodName : title;
        info.pic = hasVodRef() && !vodPic.isEmpty() ? vodPic : poster;
        final String sk = favSourceKey();
        io.execute(() -> {
            boolean ok = true;
            try { RoomDataManger.setVodCollect(sk, info, target); }
            catch (Throwable e) { ok = false; }
            final boolean done = ok;
            main.post(() -> {
                if (isFinishing()) return;
                if (done) {
                    favoriteSaved = target;
                    favoriteLoaded = true;
                    syncFavBtn();
                    Toast.makeText(this, target ? "已收藏" : "已取消收藏",
                            Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "收藏状态更新失败，请重试",
                            Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    // ---------------------------------------------------------------- 编辑匹配（照 A TmdbEditMatchSheet）
    private String editType = "multi";
    private EditText editQuery;
    private LinearLayout editResults;
    private TextView editStatus;
    private final List<Button> editChips = new ArrayList<>();

    private String matchSaveKey() {
        if (hasVodRef()) return vodSourceKey + ":" + vodId;
        return "recommend:" + (!doubanId.isEmpty() ? doubanId : seedTitle);
    }

    /** 进页先查编辑匹配记忆（照 A savedMatch），命中直达不重搜。 */
    private boolean applySavedMatch() {
        try {
            String raw = Prefs.str("tmdb_saved_matches", "");
            if (raw.isEmpty()) return false;
            JSONObject hit = new JSONObject(raw).optJSONObject(matchSaveKey());
            if (hit == null || hit.optInt("tmdbId", 0) <= 0) return false;
            tmdbId = hit.optInt("tmdbId", 0);
            isMovie = hit.optBoolean("isMovie", isMovie);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    private void openEditMatch() {
        if (!HeroArt.active()) {
            Toast.makeText(this, "未填 TMDB Token，填入后才能编辑匹配",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        captureOverlayReturn();
        overlay.removeAllViews();
        overlay.setBackgroundColor(pageColor);
        overlay.setVisibility(View.VISIBLE);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Ui.dp(this, GUTTER), Ui.dp(this, 32),
                Ui.dp(this, GUTTER), Ui.dp(this, 24));
        col.addView(oneLine("编辑匹配", 18, Color.WHITE, true));
        // 搜索行：输入框 + 搜索钮（照 A TextField + 类型 chips）
        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        editQuery = new EditText(this);
        editQuery.setText(title.isEmpty() ? seedTitle : title);
        editQuery.setHint("输入影视名称搜索...");
        editQuery.setSingleLine(true);
        editQuery.setTextSize(Ui.sp(this, 15));
        editQuery.setTextColor(Color.WHITE);
        editQuery.setHintTextColor(Color.argb(140, 255, 255, 255));
        editQuery.setBackground(roundBg(Color.argb(33, 255, 255, 255), 0, 12));
        editQuery.setPadding(Ui.dp(this, 16), Ui.dp(this, 10),
                Ui.dp(this, 16), Ui.dp(this, 10));
        editQuery.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        editQuery.setOnEditorActionListener((v, actionId, event) -> {
            searchEditMatch();
            return true;
        });
        searchRow.addView(editQuery, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button searchBtn = Ui.capsule(this, "搜索");
        searchBtn.setOnClickListener(v -> searchEditMatch());
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 44));
        sbLp.leftMargin = Ui.dp(this, 12);
        searchRow.addView(searchBtn, sbLp);
        col.addView(searchRow, wrapLp(14));
        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        editChips.clear();
        String[][] types = {{"multi", "综合"}, {"movie", "电影"}, {"tv", "电视剧"}};
        for (String[] t : types) {
            Button chip = Ui.capsule(this, t[1]);
            chip.setTag(t[0]);
            chip.setOnClickListener(v -> {
                editType = t[0];
                syncEditChips();
                searchEditMatch();
            });
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 38));
            if (!editChips.isEmpty()) clp.leftMargin = Ui.dp(this, 8);
            chipRow.addView(chip, clp);
            editChips.add(chip);
        }
        syncEditChips();
        col.addView(chipRow, wrapLp(12));
        editStatus = oneLine("正在搜索…", 13,
                Color.argb(160, 255, 255, 255), false);
        col.addView(editStatus, wrapLp(12));
        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        editResults = new LinearLayout(this);
        editResults.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(editResults, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollLp.topMargin = Ui.dp(this, 10);
        col.addView(scroll, scrollLp);
        overlay.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        searchEditMatch();
    }

    private void syncEditChips() {
        String[][] types = {{"multi", "综合"}, {"movie", "电影"}, {"tv", "电视剧"}};
        for (int i = 0; i < editChips.size() && i < types.length; i++)
            editChips.get(i).setText(
                    (types[i][0].equals(editType) ? "● " : "") + types[i][1]);
    }

    private void searchEditMatch() {
        if (editQuery == null) return;
        final String q = editQuery.getText().toString().trim();
        final String type = editType;
        if (q.isEmpty()) {
            if (editStatus != null) editStatus.setText("输入名称再搜索");
            return;
        }
        if (editStatus != null) editStatus.setText("正在搜索…");
        final int gen = generation;
        io.execute(() -> {
            List<JSONObject> found = new ArrayList<>();
            String error = "";
            try {
                String path = "/search/" + type + "?query="
                        + URLEncoder.encode(q, "UTF-8");
                JSONArray arr = new JSONObject(tmdbGet(path))
                        .optJSONArray("results");
                if (arr != null) for (int i = 0; i < arr.length()
                        && found.size() < 20; i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null || o.optInt("id", 0) <= 0) continue;
                    if ("multi".equals(type)) {
                        String mt = o.optString("media_type", "");
                        if (!"movie".equals(mt) && !"tv".equals(mt)) continue;
                    }
                    found.add(o);
                }
            } catch (Throwable e) {
                error = e.getClass().getSimpleName();
            }
            final String err = error;
            main.post(() -> {
                if (gen != generation || isFinishing()
                        || overlay.getVisibility() != View.VISIBLE
                        || editResults == null) return;
                buildEditResults(found, type, err);
            });
        });
    }

    private void buildEditResults(List<JSONObject> found, String type, String err) {
        editResults.removeAllViews();
        if (!err.isEmpty()) {
            editStatus.setText("搜索失败：" + err);
            return;
        }
        if (found.isEmpty()) {
            editStatus.setText("没有结果");
            return;
        }
        editStatus.setText("选一部保存匹配，当前页换成它");
        View first = null;
        for (JSONObject o : found) {
            boolean movie = "movie".equals(type)
                    || "movie".equals(o.optString("media_type", ""));
            String name = o.optString("title", o.optString("name", ""));
            String dateStr = o.optString("release_date",
                    o.optString("first_air_date", ""));
            String y = dateStr.length() >= 4 ? dateStr.substring(0, 4) : "";
            double v = o.optDouble("vote_average", 0);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(Ui.dp(this, 12), Ui.dp(this, 10),
                    Ui.dp(this, 12), Ui.dp(this, 10));
            row.setFocusable(true);
            row.setFocusableInTouchMode(true);
            StateListDrawable bg = new StateListDrawable();
            bg.addState(new int[]{android.R.attr.state_focused},
                    roundBg(Color.argb(56, 255, 255, 255), Ui.focusColor(), 12));
            bg.addState(new int[]{},
                    roundBg(Color.argb(20, 255, 255, 255), 0, 12));
            row.setBackground(bg);
            ImageView posterIv = new ImageView(this);
            posterIv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            clipRound(posterIv, 8);
            posterIv.setBackground(roundBg(Ui.PANEL, 0, Ui.cornerDp(8)));
            Ui.loadDirectImage(this, posterIv, HeroArt.img(o.optString("poster_path", ""), "w185"), Ui.dp(this, 50), Ui.dp(this, 75), null);
            row.addView(posterIv, new LinearLayout.LayoutParams(
                    Ui.dp(this, 50), Ui.dp(this, 75)));
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(oneLine(name, 15, Color.WHITE, true));
            List<String> metaParts = new ArrayList<>();
            metaParts.add(movie ? "电影" : "剧集");
            if (!y.isEmpty()) metaParts.add(y);
            if (v > 0) metaParts.add("★ "
                    + String.format(Locale.US, "%.1f", v));
            if (o.optInt("id", 0) == tmdbId && movie == isMovie)
                metaParts.add("当前匹配");
            texts.addView(oneLine(String.join("  ·  ", metaParts), 12.5f,
                    Color.argb(170, 255, 255, 255), false), wrapLp(6));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tlp.leftMargin = Ui.dp(this, 16);
            row.addView(texts, tlp);
            row.addView(oneLine("›", 20, Color.argb(160, 255, 255, 255), false));
            row.setOnClickListener(view -> selectEditMatch(o, movie));
            row.setOnFocusChangeListener((view, focused) -> {
                if (focused) view.post(() ->
                        view.requestRectangleOnScreen(
                                new android.graphics.Rect(0, 0,
                                        view.getWidth(), view.getHeight()), false));
            });
            LinearLayout.LayoutParams rlp = wrapLp(editResults.getChildCount() == 0 ? 0 : 10);
            editResults.addView(row, rlp);
            if (first == null) first = row;
        }
        if (first != null && getCurrentFocus() != editQuery) {
            View target = first;
            target.post(target::requestFocus);
        }
    }

    private void selectEditMatch(JSONObject o, boolean movie) {
        int id = o.optInt("id", 0);
        if (id <= 0) return;
        String name = o.optString("title", o.optString("name", ""));
        String dateStr = o.optString("release_date",
                o.optString("first_air_date", ""));
        // 存匹配记忆（照 A TmdbStore.saveMatch 同键同格式）
        try {
            String raw = Prefs.str("tmdb_saved_matches", "");
            JSONObject map = raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
            JSONObject hit = new JSONObject()
                    .put("tmdbId", id).put("isMovie", movie)
                    .put("title", name)
                    .put("posterPath", o.optString("poster_path", ""))
                    .put("savedAt", System.currentTimeMillis());
            map.put(matchSaveKey(), hit);
            Hawk.put("tmdb_saved_matches", map.toString());
        } catch (Throwable ignored) {}
        Toast.makeText(this, "已保存匹配：" + name, Toast.LENGTH_SHORT).show();
        // 照 A：替换当前详情页
        Intent in = new Intent(this, TmdbDetailActivity.class);
        in.putExtra("tmdbId", id);
        in.putExtra("isMovie", movie);
        in.putExtra("title", name);
        in.putExtra("year", dateStr.length() >= 4 ? dateStr.substring(0, 4) : "");
        in.putExtra("poster", HeroArt.img(o.optString("poster_path", ""), "w780"));
        in.putExtra("backdrop", HeroArt.img(o.optString("backdrop_path", ""), "w1280"));
        in.putExtra("desc", o.optString("overview", ""));
        in.putExtra("rating", o.optDouble("vote_average", 0));
        in.putExtra("doubanId", doubanId);
        in.putExtra("sourceKey", vodSourceKey);
        in.putExtra("vodId", vodId);
        in.putExtra("vodName", vodName);
        in.putExtra("vodPic", vodPic);
        startActivity(in);
        finish();
    }

    // ---------------------------------------------------------------- 搜索播放
    /** 搜索播放走全站搜索：全部可搜索站源搜片名，不限定绑定源。 */
    private void openSearch(int season, int episodeNumber) {
        // 豆瓣荐片入口（推荐页/首页豆瓣荐片分类）：条目不是可播站源，
        // 带引用直达详情只会加载失败为空，必须全站搜索片名。
        if (doubanRecommend || !doubanId.isEmpty()
                || Ui.isDoubanRecommend(vodSourceKey, "")) {
            String word = title;
            if (word == null || word.trim().isEmpty()) word = seedTitle;
            if (word == null || word.trim().isEmpty()) word = vodName;
            if (word == null || word.trim().isEmpty()) word = keywordTitle;
            Intent search = new Intent(this, SearchActivity.class);
            search.putExtra("keyword", word == null ? "" : word.trim());
            search.putExtra("allSources", true);
            startActivity(search);
            return;
        }
        // 带站源进页（样式二/内联入口）：播放直达该站源详情播，不绕搜索。
        // 分集卡点击必须带季+集号（旧版假选集：点哪集都从续播/第一集播）；
        // DetailActivity 按季/集号在源集名里定位真集，定位不到才退顺序号。
        if (hasVodRef()) {
            Intent detail = new Intent(this, DetailActivity.class);
            detail.putExtra("sourceKey", vodSourceKey);
            detail.putExtra("vodId", vodId);
            detail.putExtra("name", vodName.isEmpty() ? title : vodName);
            detail.putExtra("pic", vodPic);
            Intent in = getIntent();
            if (episodeNumber > 0) {
                detail.putExtra("episodeSeason", season);
                detail.putExtra("episodeNumber", episodeNumber);
            } else {
                if (in.hasExtra("episodeIndex"))
                    detail.putExtra("episodeIndex", in.getIntExtra("episodeIndex", -1));
                if (in.hasExtra("resumePos"))
                    detail.putExtra("resumePos", in.getLongExtra("resumePos", 0));
            }
            if (in.hasExtra("playFlag"))
                detail.putExtra("playFlag", in.getStringExtra("playFlag"));
            startActivity(detail);
            return;
        }
        Intent search = new Intent(this, SearchActivity.class);
        String word = title;
        if (word == null || word.trim().isEmpty()) word = seedTitle;
        if (word == null || word.trim().isEmpty()) word = vodName;
        if (word == null || word.trim().isEmpty()) word = keywordTitle;
        search.putExtra("keyword", word == null ? "" : word.trim());
        // 全站搜索：不传限定源，搜索页搜全部可搜索站源
        search.putExtra("allSources", true);
        startActivity(search);
    }

    // ---------------------------------------------------------------- 覆盖层：人物 / 剧照
    private void openPerson(Person p) {
        if (p.id <= 0 || !HeroArt.active()) {
            Toast.makeText(this, "暂无演职详情", Toast.LENGTH_SHORT).show();
            return;
        }
        captureOverlayReturn();
        overlay.removeAllViews();
        overlay.setVisibility(View.VISIBLE);
        TextView loading = Ui.text(this, "加载中…", 15, Ui.MUTED);
        loading.setGravity(Gravity.CENTER);
        overlay.addView(loading, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        final int gen = generation;
        io.execute(() -> {
            try {
                JSONObject d = new JSONObject(tmdbGet("/person/" + p.id
                        + "?append_to_response=combined_credits"));
                main.post(() -> {
                    if (gen != generation || isFinishing()
                            || overlay.getVisibility() != View.VISIBLE) return;
                    buildPersonOverlay(p, d);
                });
            } catch (Throwable e) {
                main.post(() -> {
                    if (gen != generation || isFinishing()) return;
                    closeOverlay();
                    Toast.makeText(this, "演职详情加载失败",
                            Toast.LENGTH_SHORT).show();
                });
            }
        });
    }

    private void buildPersonOverlay(Person seed, JSONObject d) {
        overlay.removeAllViews();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Ui.dp(this, GUTTER), Ui.dp(this, 36),
                Ui.dp(this, 40), Ui.dp(this, 36));
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        FrameLayout avatarBox = new FrameLayout(this);
        clipRound(avatarBox, 16);
        ImageView avatar = new ImageView(this);
        avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
        avatar.setBackground(roundBg(Ui.PANEL, 0, Ui.cornerDp(16)));
        avatarBox.addView(avatar, new FrameLayout.LayoutParams(
                Ui.dp(this, 160), Ui.dp(this, 200)));
        String profile = HeroArt.img(d.optString("profile_path", ""), "w342");
        Ui.loadDirectImage(this, avatar, profile.isEmpty() ? seed.avatar : profile, Ui.dp(this, 160), Ui.dp(this, 200), null);
        head.addView(avatarBox, new LinearLayout.LayoutParams(
                Ui.dp(this, 160), Ui.dp(this, 200)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        String name = d.optString("name", seed.name);
        TextView nameTv = Ui.text(this, name, 30, Color.WHITE);
        nameTv.setTypeface(Typeface.DEFAULT_BOLD);
        nameTv.setIncludeFontPadding(false);
        texts.addView(nameTv);
        List<String> metaParts = new ArrayList<>();
        String dept = d.optString("known_for_department", "");
        if ("Acting".equals(dept)) metaParts.add("演员");
        else if ("Directing".equals(dept)) metaParts.add("导演");
        else if ("Writing".equals(dept)) metaParts.add("编剧");
        else if (!dept.isEmpty()) metaParts.add(dept);
        String birthday = d.optString("birthday", "");
        if (!birthday.isEmpty() && !"null".equals(birthday))
            metaParts.add("生日 " + birthday);
        String place = d.optString("place_of_birth", "");
        if (!place.isEmpty() && !"null".equals(place)) metaParts.add(place);
        if (!metaParts.isEmpty())
            texts.addView(oneLine(String.join("  ·  ", metaParts), 13.5f,
                    Color.argb(179, 255, 255, 255), false), wrapLp(10));
        String bio = d.optString("biography", "").trim();
        if (!bio.isEmpty()) {
            TextView bioTv = Ui.text(this, bio, 14,
                    Color.argb(204, 255, 255, 255));
            bioTv.setMaxLines(7);
            bioTv.setEllipsize(TextUtils.TruncateAt.END);
            bioTv.setLineSpacing(0, 22f / 14f);
            bioTv.setIncludeFontPadding(false);
            texts.addView(bioTv, wrapLp(14));
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = Ui.dp(this, 28);
        head.addView(texts, tlp);
        col.addView(head);

        List<Work> works = new ArrayList<>();
        JSONObject combined = d.optJSONObject("combined_credits");
        JSONArray castArr = combined == null ? null : combined.optJSONArray("cast");
        if (castArr != null) {
            List<JSONObject> sorted = new ArrayList<>();
            for (int i = 0; i < castArr.length(); i++) {
                JSONObject o = castArr.optJSONObject(i);
                if (o != null) sorted.add(o);
            }
            sorted.sort((a, b) -> Double.compare(
                    b.optDouble("popularity", 0), a.optDouble("popularity", 0)));
            Set<Integer> seen = new HashSet<>();
            for (JSONObject o : sorted) {
                if (works.size() >= 20 || !seen.add(o.optInt("id", 0))) continue;
                Work w = new Work();
                w.id = o.optInt("id", 0);
                w.movie = "movie".equals(o.optString("media_type", ""));
                w.title = o.optString("title", o.optString("name", ""));
                if (w.id <= 0 || w.title.isEmpty()) continue;
                w.poster = HeroArt.img(o.optString("poster_path", ""), "w342");
                w.backdrop = HeroArt.img(o.optString("backdrop_path", ""), "w780");
                String dateStr = o.optString("release_date",
                        o.optString("first_air_date", ""));
                w.year = dateStr.length() >= 4 ? dateStr.substring(0, 4) : "";
                w.overview = o.optString("overview", "").trim();
                w.vote = o.optDouble("vote_average", 0);
                works.add(w);
            }
        }
        if (!works.isEmpty()) {
            TextView heading = oneLine("代表作品", 18, Color.WHITE, true);
            col.addView(heading, wrapLp(28));
            List<View> cards = new ArrayList<>();
            for (int i = 0; i < works.size(); i++) {
                Work w = works.get(i);
                LinearLayout card = cardRoot(128, 16, -1, i);
                card.addView(imageBox(128, 192, w.poster, 10));
                card.addView(oneLine(w.title, 13, Color.WHITE, true), wrapLp(8));
                if (!w.year.isEmpty())
                    card.addView(oneLine(w.year, 11.5f,
                            Color.argb(128, 255, 255, 255), false), wrapLp(2));
                card.setOnClickListener(v -> openWork(w));
                cards.add(card);
            }
            RecyclerView rv = horizontalRow(cards);
            rv.setPadding(0, 0, 0, 0);
            col.addView(rv, wrapLp(14));
            if (!cards.isEmpty()) cards.get(0).post(() -> cards.get(0).requestFocus());
        }
        overlay.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void openStill(int index) {
        captureOverlayReturn();
        stillIndex = index;
        showStill();
    }

    private void showStill() {
        if (stillIndex < 0 || stillIndex >= stills.size()) return;
        overlay.removeAllViews();
        overlay.setVisibility(View.VISIBLE);
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.FIT_CENTER);
        Ui.loadDirectImage(this, img, stills.get(stillIndex), Ui.dp(this, 960), Ui.dp(this, 540), null);
        overlay.addView(img, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        TextView caption = oneLine("剧照 " + (stillIndex + 1) + " / " + stills.size()
                + " · 左右键切换，返回键关闭", 13, Color.WHITE, false);
        caption.setBackground(roundBg(Color.argb(160, 0, 0, 0), 0, 10));
        caption.setPadding(Ui.dp(this, 14), Ui.dp(this, 7),
                Ui.dp(this, 14), Ui.dp(this, 7));
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        clp.bottomMargin = Ui.dp(this, 28);
        overlay.addView(caption, clp);
    }

    /** 打开覆盖层时连分区类型一起记：覆盖期间行增减（评分/季加载回来）
     *  旧行号就指错行，关闭时按类型找回，不按旧 tag 硬恢复。 */
    private void captureOverlayReturn() {
        overlayReturnTag = currentTag();
        overlayReturnType = overlayReturnTag != null
                && overlayReturnTag[0] >= 0 && overlayReturnTag[0] < rows.size()
                ? rows.get(overlayReturnTag[0]).type : -1;
    }

    private void closeOverlay() {
        overlay.setVisibility(View.GONE);
        overlay.removeAllViews();
        overlay.setBackgroundColor(pageColor);
        stillIndex = -1;
        lightboxTab = -1;
        if (overlayReturnTag != null) {
            int[] tag = overlayReturnTag;
            int type = overlayReturnType;
            overlayReturnTag = null;
            overlayReturnType = -1;
            list.post(() -> {
                int[] target = tag;
                if (type >= 0) {
                    target = null;
                    for (int i = 0; i < rows.size(); i++) {
                        if (rows.get(i).type == type) {
                            int pos = tag[1];
                            if (type == ROW_HERO && tag.length > 3) {
                                int mapped = heroPosForId(tag[3]);
                                pos = mapped >= 0 ? mapped : heroPlayPosition();
                            } else {
                                int max = Math.max(0, rows.get(i).count - 1);
                                pos = Math.max(0, Math.min(pos, max));
                            }
                            target = new int[]{i, pos,
                                    tag.length > 2 ? tag[2] : KIND_CARD,
                                    tag.length > 3 ? tag[3] : -1};
                            break;
                        }
                    }
                    if (target == null) {
                        target = new int[]{0, heroPlayPosition(), KIND_HERO, HERO_PLAY};
                    }
                }
                focusTag(target, true);
            });
        }
    }

    // ---------------------------------------------------------------- 焦点
    private void focusEpisodes() {
        for (int i = 0; i < rows.size(); i++)
            if (rows.get(i).type == ROW_EPISODES) {
                focusTag(new int[]{i, 0, KIND_CARD}, true);
                return;
            }
    }

    private void focusTag(int[] tag, boolean scroll) {
        if (tag[0] < 0 || tag[0] >= rows.size()) return;
        if (scroll) list.scrollToPosition(tag[0]);
        list.post(() -> {
            RecyclerView.ViewHolder h = list.findViewHolderForAdapterPosition(tag[0]);
            if (h == null) {
                list.postDelayed(() -> {
                    RecyclerView.ViewHolder h2 =
                            list.findViewHolderForAdapterPosition(tag[0]);
                    if (h2 != null) requestTagFocus(h2.itemView, tag);
                }, 60);
                return;
            }
            requestTagFocus(h.itemView, tag);
        });
    }

    private void requestTagFocus(View root, int[] tag) {
        int kind = tag.length > 2 ? tag[2] : KIND_CARD;
        // hero 按稳定标识落焦（全部标识，不只播放钮）：logo/简介数据回来
        // 序号会移位，按旧序号精确找会落到别人身上，找不到兜底第一个
        // 可聚焦就是 Logo——焦点跳 Logo 即此。标识不存在退「搜索播放」。
        if (kind == KIND_HERO || tag[0] == 0) {
            int pos = tag[1];
            if (tag.length > 3 && tag[3] >= 0) {
                int mapped = heroPosForId(tag[3]);
                pos = mapped >= 0 ? mapped : heroPlayPosition();
            }
            View hero = findTag(root, pos, KIND_HERO);
            if (hero == null && hero2PlayBtn != null) hero = hero2PlayBtn;
            if (hero == null) hero = findTag(root, heroPlayPosition(), KIND_HERO);
            if (hero != null) {
                if (hero != getCurrentFocus()) hero.requestFocus();
                return;
            }
        }
        View exact = findTag(root, tag[1], kind);
        if (exact != null) {
            if (exact != getCurrentFocus()) exact.requestFocus();
            return;
        }
        // 横向目标卡还没绑定（屏外）：先把横向列表滚到该卡再落焦。
        // 旧版找不到就兜底任意首个可聚焦，横向一滑就跳回首卡。
        List<RecyclerView> hRows = new ArrayList<>();
        collectRecyclerViews(root, hRows);
        boolean scrolled = false;
        for (RecyclerView rv : hRows) {
            if (rv.getAdapter() != null && tag[1] < rv.getAdapter().getItemCount()) {
                rv.scrollToPosition(tag[1]);
                scrolled = true;
            }
        }
        if (scrolled) {
            root.postDelayed(() -> {
                View v = findTag(root, tag[1], kind);
                if (v == null) v = findNearestTag(root, tag[1], kind);
                if (v != null && v != getCurrentFocus()) v.requestFocus();
            }, 60);
            return;
        }
        View near = findNearestTag(root, tag[1], kind);
        if (near != null && near != getCurrentFocus()) near.requestFocus();
    }

    private void collectRecyclerViews(View root, List<RecyclerView> out) {
        if (root instanceof RecyclerView) out.add((RecyclerView) root);
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectRecyclerViews(g.getChildAt(i), out);
            }
        }
    }

    /** 同 kind 中序号最接近目标的卡（不跨 kind 乱落、不退首卡）。 */
    private View findNearestTag(View root, int pos, int kind) {
        View[] best = new View[1];
        int[] bestDiff = new int[]{Integer.MAX_VALUE};
        findNearestTag(root, pos, kind, best, bestDiff);
        return best[0];
    }

    private void findNearestTag(View root, int pos, int kind,
                                View[] best, int[] bestDiff) {
        if (root.getTag() instanceof int[] && root.isFocusable()) {
            int[] t = (int[]) root.getTag();
            if (t.length > 2 && t[2] == kind) {
                int diff = Math.abs(t[1] - pos);
                if (diff < bestDiff[0]) { bestDiff[0] = diff; best[0] = root; }
            }
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                findNearestTag(g.getChildAt(i), pos, kind, best, bestDiff);
            }
        }
    }

    /** pos<0 时找第一个可聚焦卡；kind<0 不限类型。 */
    private View findTag(View root, int pos, int kind) {
        if (root.getTag() instanceof int[] && root.isFocusable()) {
            int[] t = (int[]) root.getTag();
            if ((pos < 0 || t[1] == pos)
                    && (kind < 0 || (t.length > 2 && t[2] == kind)))
                return root;
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = findTag(g.getChildAt(i), pos, kind);
                if (found != null) return found;
            }
        }
        return null;
    }

    private int nextFocusableRow(int from, int dir) {
        for (int i = from + dir; i >= 0 && i < rows.size(); i += dir) {
            Row r = rows.get(i);
            if (r.type == ROW_ABOUT || r.type == ROW_GUIDE
                    || r.type == ROW_GENRES || r.type == ROW_STUDIO) continue;
            if (r.type == ROW_NOTICE && r.count == 0) continue;
            if (r.type == ROW_EPISODES && chipCount(r) > 0) return i;
            if (r.type == ROW_GALLERY) return i;
            if (r.count > 0) return i;
        }
        return -1;
    }

    private int chipCount(Row row) {
        if (row.type == ROW_GALLERY) return 3;
        if (row.type == ROW_EPISODES && style2) {
            List<Episode> eps = seasonEpisodes.get(selectedSeason);
            int ranges = eps != null && eps.size() > 10
                    ? (eps.size() + 9) / 10 : 0;
            return (seasons.size() > 1 ? 1 : 0) + ranges;
        }
        return seasons.size();
    }

    private boolean isInOverlay(View v) {
        View cur = v;
        while (cur != null) {
            if (cur == overlay) return true;
            android.view.ViewParent parent = cur.getParent();
            cur = parent instanceof View ? (View) parent : null;
        }
        return false;
    }

    private void trapOverlayFocus(int code) {
        View cur = getCurrentFocus();
        if (cur == null || !isInOverlay(cur)) {
            View first = firstFocusable(overlay);
            if (first != null) first.requestFocus();
            return;
        }
        int dir = code == KeyEvent.KEYCODE_DPAD_UP ? View.FOCUS_UP
                : code == KeyEvent.KEYCODE_DPAD_DOWN ? View.FOCUS_DOWN
                : code == KeyEvent.KEYCODE_DPAD_LEFT ? View.FOCUS_LEFT
                : View.FOCUS_RIGHT;
        View next = android.view.FocusFinder.getInstance()
                .findNextFocus(overlay, cur, dir);
        if (next != null && next != cur) next.requestFocus();
        // 找不到就停在原地，不逃逸
    }

    private View firstFocusable(View root) {
        if (root != overlay && root.isFocusable()
                && root.getVisibility() == View.VISIBLE) return root;
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View child = g.getChildAt(i);
                if (child.getVisibility() != View.VISIBLE) continue;
                View found = firstFocusable(child);
                if (found != null) return found;
            }
        }
        return null;
    }

    private void collectTagged(View root, int kind, List<View> out) {
        if (root.getTag() instanceof int[] && root.isFocusable()
                && root.getVisibility() == View.VISIBLE) {
            int[] t = (int[]) root.getTag();
            if (t.length > 2 && t[2] == kind) out.add(root);
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++)
                collectTagged(g.getChildAt(i), kind, out);
        }
    }

    private static int centerXOnScreen(View v) {
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return loc[0] + v.getWidth() / 2;
    }

    /** 上下换行按当前焦点中心 x 找目标行最近的卡（不按序号硬对位：
     *  卡宽不同/横滚偏移时序号对位会斜跳）。目标行还没绑定就退序号落焦。 */
    private void focusRowByCenterX(View cur, int targetRow, int kind,
                                   int fallbackPos) {
        final int cx = cur == null ? -1 : centerXOnScreen(cur);
        list.scrollToPosition(targetRow);
        list.post(() -> {
            RecyclerView.ViewHolder h =
                    list.findViewHolderForAdapterPosition(targetRow);
            if (h != null && cx >= 0) {
                List<View> cands = new ArrayList<>();
                collectTagged(h.itemView, kind, cands);
                View best = null;
                int bestDiff = Integer.MAX_VALUE;
                for (View c : cands) {
                    if (c.getWidth() <= 0) continue;
                    int diff = Math.abs(centerXOnScreen(c) - cx);
                    if (diff < bestDiff) { bestDiff = diff; best = c; }
                }
                if (best != null) {
                    if (best != getCurrentFocus()) best.requestFocus();
                    return;
                }
            }
            focusTag(new int[]{targetRow, fallbackPos, kind}, true);
        });
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        noteUserKey(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            userNavigated = true; // 36：任意按键后不再自动抢回播放钮
            if (overlay.getVisibility() == View.VISIBLE) {
                if (code == KeyEvent.KEYCODE_BACK) { closeOverlay(); return true; }
                if (lightboxTab >= 0) {
                    List<String> items = lightboxTab == 1 ? galleryPosters
                            : lightboxTab == 2 ? galleryLogos : galleryBackdrops;
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT && !items.isEmpty()) {
                        lightboxIndex = (lightboxIndex - 1 + items.size())
                                % items.size();
                        showGalleryLightbox(); return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_RIGHT && !items.isEmpty()) {
                        lightboxIndex = (lightboxIndex + 1) % items.size();
                        showGalleryLightbox(); return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_UP
                            || code == KeyEvent.KEYCODE_DPAD_DOWN) return true;
                    return super.dispatchKeyEvent(event);
                }
                if (stillIndex >= 0) {
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT && stillIndex > 0) {
                        stillIndex--; showStill(); return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_RIGHT
                            && stillIndex < stills.size() - 1) {
                        stillIndex++; showStill(); return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT
                            || code == KeyEvent.KEYCODE_DPAD_RIGHT) return true;
                }
                // 覆盖层焦点陷阱：方向键只在覆盖层内移动，绝不逃到
                // 底下列表（人物/选季/编辑匹配旧版上下键直接穿透）。
                if (code == KeyEvent.KEYCODE_DPAD_UP
                        || code == KeyEvent.KEYCODE_DPAD_DOWN
                        || code == KeyEvent.KEYCODE_DPAD_LEFT
                        || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    trapOverlayFocus(code);
                    return true;
                }
                // 确认键只作用于覆盖层内焦点，底下卡片不许被误触发
                if (code == KeyEvent.KEYCODE_DPAD_CENTER
                        || code == KeyEvent.KEYCODE_ENTER
                        || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    View f = getCurrentFocus();
                    if (f == null || !isInOverlay(f)) {
                        trapOverlayFocus(KeyEvent.KEYCODE_DPAD_DOWN);
                        return true;
                    }
                }
                return super.dispatchKeyEvent(event);
            }
            View cur = getCurrentFocus();
            if (cur == backBtn) {
                if (code == KeyEvent.KEYCODE_DPAD_DOWN
                        || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    focusTag(new int[]{0, heroPlayPos, KIND_HERO}, true);
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            if (cur != null && cur.getTag() instanceof int[]) {
                int[] t = (int[]) cur.getTag();
                int rowIdx = t[0], pos = t[1];
                int kind = t.length > 2 ? t[2] : KIND_CARD;
                if (rowIdx < 0 || rowIdx >= rows.size())
                    return super.dispatchKeyEvent(event);
                Row row = rows.get(rowIdx);
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_UP: {
                        if (kind == KIND_HERO && row.type == ROW_HERO
                                && pos > heroPlayPosition()) {
                            // 操作行上键回简介/Logo（没有则回顶栏）
                            int up = heroPlayPosition() - 1;
                            if (up >= 0) focusTag(new int[]{0, up, KIND_HERO}, true);
                            else backBtn.requestFocus();
                            return true;
                        }
                        if (kind == KIND_CARD && row.type == ROW_GALLERY) {
                            focusTag(new int[]{rowIdx, galleryTab, KIND_CHIP}, true);
                            return true;
                        }
                        if (kind == KIND_CARD && row.type == ROW_EPISODES
                                && chipCount(row) > 0) {
                            int chipPos = 0;
                            if (!style2) {
                                for (int i = 0; i < seasons.size(); i++)
                                    if (seasons.get(i).number == selectedSeason)
                                        chipPos = i;
                            } else if (seasons.size() > 1) {
                                chipPos = 0;
                            }
                            focusTag(new int[]{rowIdx, chipPos, KIND_CHIP}, true);
                            return true;
                        }
                        if (rowIdx == 0) { backBtn.requestFocus(); return true; }
                        int prev = nextFocusableRow(rowIdx, -1);
                        if (prev >= 0) {
                            boolean prevHero = rows.get(prev).type == ROW_HERO;
                            int p = prevHero ? heroPlayPosition()
                                    : Math.min(pos, Math.max(0, rows.get(prev).count - 1));
                            if (prevHero) {
                                focusTag(new int[]{prev, p, KIND_HERO}, true);
                            } else {
                                focusRowByCenterX(cur, prev, KIND_CARD, p);
                            }
                        }
                        return true;
                    }
                    case KeyEvent.KEYCODE_DPAD_DOWN: {
                        if (kind == KIND_HERO && row.type == ROW_HERO
                                && pos < heroPlayPosition()) {
                            // Logo/简介下键先到「搜索播放」，不跳过它进选集
                            focusTag(new int[]{0, heroPlayPosition(), KIND_HERO}, true);
                            return true;
                        }
                        if (kind == KIND_CHIP) {
                            // 芯片下键落该段首卡：样式二范围芯片每段10集，
                            // 季钮/相册签/经典季签落首卡。
                            int first = 0;
                            if (style2 && row.type == ROW_EPISODES) {
                                int seg = pos - (seasons.size() > 1 ? 1 : 0);
                                List<Episode> eps =
                                        seasonEpisodes.get(selectedSeason);
                                if (seg > 0 && eps != null && !eps.isEmpty())
                                    first = Math.min(seg * 10, eps.size() - 1);
                            }
                            focusTag(new int[]{rowIdx, first, KIND_CARD}, true);
                            return true;
                        }
                        int next = nextFocusableRow(rowIdx, 1);
                        if (next >= 0) {
                            Row nr = rows.get(next);
                            if (nr.count == 0 && chipCount(nr) > 0) {
                                focusTag(new int[]{next, 0, KIND_CHIP}, true);
                            } else {
                                int p = Math.min(pos,
                                        Math.max(0, nr.count - 1));
                                focusRowByCenterX(cur, next, KIND_CARD, p);
                            }
                        }
                        return true;
                    }
                    case KeyEvent.KEYCODE_DPAD_LEFT: {
                        if (pos > 0) focusTag(new int[]{rowIdx, pos - 1, kind}, false);
                        return true;
                    }
                    case KeyEvent.KEYCODE_DPAD_RIGHT: {
                        int count = kind == KIND_CHIP ? chipCount(row) : row.count;
                        if (pos < count - 1)
                            focusTag(new int[]{rowIdx, pos + 1, kind}, false);
                        return true;
                    }
                    default:
                        break;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable e) { return 0; }
    }
}
