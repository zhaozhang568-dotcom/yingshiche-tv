package com.yingshiche.nativeui;

import android.content.Intent;
import android.graphics.Color;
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
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.lifecycle.Observer;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.AbsXml;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.HistoryHelper;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 原生搜索，照现版 A 的 TV 搜索页补齐：
 * 左 396dp 拼音首字母键盘（7 列 6 行，删除/清空/空格/搜索，输入小写字母）；
 * 输入联想（爱奇艺+腾讯公开接口，停手 300ms 防抖，旧请求不盖新建议）；
 * 无词时右栏是搜索历史 + 热搜（电影/剧集/综艺/少儿 × 榜单A/B/C，点热搜直接搜）；
 * 搜索多站源并发（6 个起步、3 秒让位、15 秒单源超时，先返回先显示），
 * 结果左来源栏（全部聚合第一位 + 各站源名/结果数）右海报墙，卡片带站源名，
 * 点结果进该站源详情；指定搜索源面板（全选/全不选/逐源开关/只搜默认源，
 * Hawk 键与现版同名 mobile_search_blocked_sources / mobile_search_only_default）。
 * 焦点全原生 View：开机落键盘 A；键盘最右列右键进联想/来源栏/热搜，
 * 来源栏左键回键盘原键、右键进海报，海报第一列左键回来源当前行；
 * 从详情回来回原海报。无模糊无阴影无大动画，列表刷新只刷变化行。
 */
public class SearchActivity extends TvActivity {
    private static final String ALL_SOURCE = "__all__";
    private static final String BLOCKED_KEY = "mobile_search_blocked_sources";
    private static final String ONLY_DEFAULT_KEY = "mobile_search_only_default";
    private static final int RESULT_COLS = 4;
    private static final int HOT_COLS = 4;
    // 32 位轻量档搜索并发降档：首批 6 源、让位 2.5 秒（64 位不变）
    private static final int BATCH = Ui.lite32() ? 6 : 12;
    private static final long ADVANCE_MS = Ui.lite32() ? 2500 : 1200;
    // 爬虫总量封顶：取消后阻塞中的爬虫不清退，旧池退役+新池开跑
    // 会让并发爬虫堆到两三个池的量（14：64 位旧版无封顶，反复
    // 取消重搜僵尸线程无限堆）。全局信号量封真正在跑爬虫的总数：
    // 32 位 10（单池上限 8，取消重搜至少还能新起 2 个）；64 位
    // 池上限+6（SDK35 池 24→总量 30，僵尸占满旧池新搜仍能起
    // 一批，僵尸退一个补一个）。等名额的任务被取消/作废就放弃。
    // 静态量跨搜索页实例也封得住。预热 30 源不走提交路径，不动。
    private static final Semaphore SEARCH_PERMITS =
            new Semaphore(Ui.lite32() ? 10
                    : Math.max(android.os.Build.VERSION.SDK_INT >= 35 ? 24
                            : android.os.Build.VERSION.SDK_INT >= 30 ? 18 : 12,
                            12 + 6) + 6);
    private static final long SITE_TIMEOUT_MS = 20000;
    private static final long SITE_HARD_MS = 60000;
    private static final String DESKTOP_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36";

    // 键盘照现版 TvKeyboard：7 列，末行空格/搜索各占 2 列。action: 0 输入 1 删除 2 清空 4 空格 5 搜索
    private static class Key {
        final String label; final int span; final int action; final boolean primary;
        Key(String l, int s, int a, boolean p) { label = l; span = s; action = a; primary = p; }
    }
    private static final Key[][] KEY_ROWS = buildKeys();
    private static Key[][] buildKeys() {
        List<Key[]> rows = new ArrayList<>();
        String[] lines = {"ABCDEFG", "HIJKLMN", "OPQRSTU", "VWXYZ", "1234567"};
        for (int i = 0; i < lines.length; i++) {
            List<Key> row = new ArrayList<>();
            for (char c : lines[i].toCharArray()) row.add(new Key(String.valueOf(c), 1, 0, false));
            if (i == 3) { row.add(new Key("删除", 1, 1, false)); row.add(new Key("清空", 1, 2, false)); }
            rows.add(row.toArray(new Key[0]));
        }
        rows.add(new Key[]{new Key("8", 1, 0, false), new Key("9", 1, 0, false),
                new Key("0", 1, 0, false), new Key("空格", 2, 4, false),
                new Key("搜索", 2, 5, true)});
        return rows.toArray(new Key[0][]);
    }

    private static class ResultItem {
        final Movie.Video video; final String sourceKey; final String sourceName;
        ResultItem(Movie.Video v, String k, String n) { video = v; sourceKey = k; sourceName = n; }
    }
    private static class Tab {
        final String key; final String name; int count; boolean loading;
        Tab(String k, String n) { key = k; name = n; }
    }
    private static class HotItem {
        String title = "", cover = "", pv = "", comment = "", upinfo = "";
    }
    private static class HotGroup {
        final String key, label; final List<HotItem> items;
        HotGroup(String k, String l, List<HotItem> i) { key = k; label = l; items = i; }
    }
    private class SearchTask {
        final String key, name, word; final int gen;
        SourceViewModel vm; Observer<AbsXml> observer;
        // volatile：32 位等信号量的池线程要及时看见主线程的作废标记
        volatile boolean done;
        volatile long execStartMs = 0; // 真正开始跑爬虫的时刻，硬截止从这里算
        long submitMs = 0;
        SearchTask(String k, String n, String w, int g) { key = k; name = n; word = w; gen = g; }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final StringBuilder input = new StringBuilder();
    private String keyword = "";
    private Button lastKeyBtn;
    private View lastFocusView; // 焦点被刷新回收丢了时按方向键恢复到这里
    private int userKeySeq; // 用户按键序号（每次 ACTION_DOWN +1）
    // 开搜落「全部」的武装快照：落焦前序号变了=用户已按键，不抢已移走的焦点；
    // 接口加载完自动重搜沿用首次快照（carry），不重置成重搜时刻。
    private int searchFocusArmSeq = -1;
    private View searchFocusArmView;
    private boolean carrySearchFocusArm;
    private final List<List<Button>> keyBtns = new ArrayList<>();
    private Button filterBtn;
    private final List<Button> topBtns = new ArrayList<>();
    private Button viewBtn;
    private TextView scopeTv;
    private int resultViewMode = 0; // 0 网格 1 列表（Hawk mobile_search_view_mode，照现版）
    private int trendingViewMode = 0; // 0 网格 1 列表 2 紧凑 3 仅标题（照现版）

    private TextView inputTv;
    private TextView statusTv;
    private LinearLayout trendingView;
    private LinearLayout resultsView;
    private FrameLayout suggestOverlay;
    private RecyclerView suggestList;
    private SuggestAdapter suggestAdapter;
    private final List<String> suggestions = new ArrayList<>();
    private boolean suggestLoading = false;
    private volatile int suggestGen = 0; // 联想后台线程读它判过期
    // 在飞联想 HTTP 调用登记表：新键/隐藏/退出真取消，不再每键堆 3 线程
    private final List<okhttp3.Call> suggestCalls =
            Collections.synchronizedList(new ArrayList<>());
    private Runnable suggestRunnable;

    private LinearLayout historyBlock;
    private RecyclerView historyList;
    private HistoryAdapter historyAdapter;
    private List<String> history = new ArrayList<>();
    private final List<Button> hotCatBtns = new ArrayList<>();
    private LinearLayout hotGroupRow;
    private TextView hotCountTv;
    private TextView hotStatusTv;
    private RecyclerView hotGrid;
    private HotAdapter hotAdapter;
    private int hotCat = 1;
    private String hotGroupKey = "";
    private List<HotGroup> hotGroups = new ArrayList<>();
    private final Map<Integer, List<HotGroup>> hotCache = new HashMap<>();
    private final Map<Integer, Long> hotCacheAt = new HashMap<>();
    private volatile int hotGen = 0; // 热搜后台线程读它判过期
    // 在飞热搜请求登记：超时/切分类/离开页面真取消，不后台空跑
    private final List<okhttp3.Call> hotCalls =
            Collections.synchronizedList(new ArrayList<>());
    private final List<HttpURLConnection> hotConns =
            Collections.synchronizedList(new ArrayList<>());

    private RecyclerView railList;
    private RailAdapter railAdapter;
    private RecyclerView resultGrid;
    private PosterAdapter posterAdapter;
    private TextView emptyTv;
    private final List<Tab> tabs = new ArrayList<>();
    private String selectedTabKey = ALL_SOURCE;
    private final Map<String, List<ResultItem>> resultsBySource = new LinkedHashMap<>();
    private final Map<String, Integer> resultOrder = new HashMap<>();
    private int orderCounter = 0;
    private List<ResultItem> aggregated = new ArrayList<>();
    private boolean searching = false;
    private volatile int searchGen = 0; // 池线程判旧代次，见 SearchTask.done
    private final Set<String> pendingKeys = Collections.synchronizedSet(new HashSet<>());
    private final ArrayDeque<SearchTask> waiting = new ArrayDeque<>();
    private final Set<String> startedKeys = new HashSet<>();
    private final Set<String> releasedKeys = new HashSet<>();
    private final Set<SearchTask> runningTasks = Collections.synchronizedSet(new HashSet<>());
    private ThreadPoolExecutor searchExecutor;
    private ScheduledExecutorService searchScheduler;
    // 已退役的搜索池（僵尸线程还在里面跑）：退役封顶，防反复新搜堆线程
    private final List<ThreadPoolExecutor> retiredSearchExecutors = new ArrayList<>();
    private int lastPosterPos = -1;
    private String lastPosterKey = "";
    // 样式二预取：焦点停留 350ms 才后台拉整套详情，快速滑过不触发
    private Runnable prefetchRunnable;
    private boolean resumedOnce = false;
    // 限定单源（追剧推荐绑定站源 / action __self_search__ 的 skey，照原版 A
    // restrictSourceKey）：Intent extra sourceKey 非空时只搜该源，无视屏蔽/只搜默认。
    private String restrictSourceKey = "";
    private String restrictSourceName = "";
    // 全站搜索（豆瓣荐片详情「搜索播放」进来）：搜全部可搜索站源，
    // 不受绑定源/只搜默认/屏蔽名单影响。
    private boolean allSourcesSearch = false;
    // 离开暂停/回来续搜（照原版 A pauseSearch/resumeSearch）：pendingKeys 保留未搜完的源
    private boolean searchPaused = false;
    private final Map<String, String> searchNames = new HashMap<>();

    private boolean warmScheduled = false;
    private String warmFingerprint = "";
    // 64：已预热接口指纹登记（进程内，封顶 4 个淘汰最旧）——同接口
    // 只预热一轮，不反复调 core 预热堆爬虫缓存；切走再切回且已被
    // 淘汰的才允许再预热。32 位不走这套，行为不变。
    private static final java.util.LinkedHashMap<String, Boolean> WARMED_IFACES =
            new java.util.LinkedHashMap<String, Boolean>(8, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, Boolean> e) {
                    return size() > 4;
                }
            };

    /** 当前接口指纹：首页站源 + 站源数 + 站源 key 散列。 */
    private String ifaceFingerprint() {
        try {
            SourceBean home = ApiConfig.get().getHomeSourceBean();
            StringBuilder sb = new StringBuilder();
            sb.append(home == null ? "" : home.getKey()).append('|');
            List<SourceBean> list = ApiConfig.get().getSourceBeanList();
            sb.append(list == null ? 0 : list.size()).append('|');
            int hash = 0;
            if (list != null) for (SourceBean b : list)
                if (b != null && b.getKey() != null)
                    hash = hash * 31 + b.getKey().hashCode();
            return sb.append(hash).toString();
        } catch (Throwable e) {
            return "";
        }
    }

    private final Runnable warmRunnable = () -> {
        warmScheduled = false;
        // 预热 30 源与搜索抢同一把 loader 锁（JsLoader synchronized）：
        // 搜索进行中绝不预热，首次搜索先按搜索顺序自己冷启动。
        if (searching || isFinishing() || isDestroyed()) return;
        if (!Ui.lite32()) {
            // 64：排队期间切了接口，旧预热作废不跑（不给旧接口
            // 爬虫占缓存/抢锁），按新接口空闲时重新排一轮。
            String now = ifaceFingerprint();
            if (!now.isEmpty() && !now.equals(warmFingerprint)) {
                scheduleWarm(6_000);
                return;
            }
            synchronized (WARMED_IFACES) {
                if (WARMED_IFACES.containsKey(now)) return; // 同接口已预热
                WARMED_IFACES.put(now, Boolean.TRUE);
            }
        }
        try { ApiConfig.get().warmSearchSpiders(); } catch (Throwable ignored) {}
    };
    private int railPendingPos = -1;
    private final Runnable railSelectRunnable = () -> {
        int pos = railPendingPos;
        railPendingPos = -1;
        if (pos >= 0 && pos < tabs.size()
                && !tabs.get(pos).key.equals(selectedTabKey)) selectTab(pos);
    };

    private FrameLayout filterOverlay;
    private RecyclerView filterList;
    private FilterAdapter filterAdapter;
    private Button filterAllBtn, filterNoneBtn, filterOnlyBtn;
    private List<SourceBean> filterSources = new ArrayList<>();

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        buildUi();
        // 预热延后到空闲时：进页立刻预热 30 源会抢 loader 锁，
        // 首次搜索排在预热后面只出几个源。带词直搜更不预热。
        scheduleWarm(12_000);
        refreshHistory();
        updateInput();
        showTrending();
        loadTrending(false);
        if (getIntent() != null) {
            restrictSourceKey = getIntent().getStringExtra("sourceKey");
            if (TextUtils.isEmpty(restrictSourceKey)) {
                restrictSourceKey = getIntent().getStringExtra("restrictSourceKey");
            }
            if (restrictSourceKey == null) restrictSourceKey = "";
            restrictSourceName = getIntent().getStringExtra("sourceName");
            if (restrictSourceName == null) restrictSourceName = "";
            allSourcesSearch = getIntent().getBooleanExtra("allSources", false);
            refreshScope();
        }
        String preset = getIntent() == null ? null : getIntent().getStringExtra("keyword");
        if (!TextUtils.isEmpty(preset)) {
            // 主页长按封面进来：带片名直接搜全部站源
            input.setLength(0);
            input.append(preset.trim());
            updateInput();
            doSearch(preset.trim());
        }
        if (TextUtils.isEmpty(preset) && !keyBtns.isEmpty() && !keyBtns.get(0).isEmpty()) {
            lastKeyBtn = keyBtns.get(0).get(0);
            lastKeyBtn.requestFocus();
        }
    }

    private void scheduleWarm(long delayMs) {
        if (warmScheduled) return;
        warmScheduled = true;
        warmFingerprint = Ui.lite32() ? "" : ifaceFingerprint();
        main.postDelayed(warmRunnable, delayMs);
    }

    private void cancelWarm() {
        warmScheduled = false;
        main.removeCallbacks(warmRunnable);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!resumedOnce) { resumedOnce = true; return; }
        resumeSearch();
        // 从详情回来回原海报（按站源+编号找，找不到退原下标）
        if (lastPosterPos >= 0 && posterAdapter.getItemCount() > 0
                && resultsView.getVisibility() == View.VISIBLE) {
            int pos = lastPosterPos;
            if (!lastPosterKey.isEmpty()) {
                for (int i = 0; i < posterAdapter.items.size(); i++) {
                    ResultItem it = posterAdapter.items.get(i);
                    if ((it.sourceKey + "|" + it.video.id).equals(lastPosterKey)) { pos = i; break; }
                }
            }
            final int target = Math.min(pos, posterAdapter.getItemCount() - 1);
            final int keyAtResume = userKeySeq;
            resultGrid.post(() -> {
                // 30：回前台这帧用户已按键移焦就不延迟抢回旧海报
                if (userKeySeq != keyAtResume) return;
                View cur = getCurrentFocus();
                if (cur != null && cur.isShown() && cur.isFocusable()
                        && cur != resultGrid) return;
                Ui.focusGridItem(resultGrid, target);
            });
        }
        // 离开时取消了在飞热搜：回来热搜区还空着就重新拉，不停在「加载中」
        if (trendingView != null
                && trendingView.getVisibility() == View.VISIBLE
                && hotGroups.isEmpty()) loadTrending(false);
    }

    @Override
    protected void onPause() {
        // 离开搜索页（进详情等）暂停未搜完的源，回来续搜；真退出走 onDestroy 全取消
        if (!isFinishing()) pauseSearch();
        // 33：联想/热搜离开就取消在飞请求，不后台空跑（回来重新拉）
        hideSuggest();
        hotGen++;
        cancelHotCalls();
        super.onPause();
    }

    /** 暂停：停运行时与网络，保留 pendingKeys/已出结果，迟到回包按 gen 丢弃。 */
    private void pauseSearch() {
        if (searchPaused || !searching || pendingKeys.isEmpty()) return;
        searchPaused = true;
        searching = false;
        stopSearchRuntime(false, false);
        if (!tabs.isEmpty()) {
            tabs.get(0).loading = false;
            refreshRailRow(0);
        }
        statusTv.setText("搜索已暂停，回来继续搜「" + keyword + "」（还剩 "
                + pendingKeys.size() + " 个站源）。");
    }

    /** 回来续搜：未搜完的源重新排队，已出结果保留不重搜。 */
    private void resumeSearch() {
        if (!searchPaused) return;
        searchPaused = false;
        List<String> keys = new ArrayList<>(pendingKeys);
        if (keys.isEmpty() || TextUtils.isEmpty(keyword)) {
            searching = false;
            updateResultStatus();
            return;
        }
        final int gen = ++searchGen;
        synchronized (waiting) {
            waiting.clear();
            for (String key : keys) {
                String name = searchNames.containsKey(key) ? searchNames.get(key) : key;
                waiting.add(new SearchTask(key, name, keyword, gen));
            }
        }
        startedKeys.clear();
        releasedKeys.clear();
        searching = true;
        if (!tabs.isEmpty()) {
            tabs.get(0).loading = true;
            refreshRailRow(0);
        }
        statusTv.setText("继续搜索「" + keyword + "」：还剩 " + keys.size() + " 个站源…");
        ensureSearchRuntime();
        for (int i = 0; i < BATCH; i++) {
            if (!startNextTask(gen)) break;
        }
    }

    @Override
    protected void onDestroy() {
        cancelWarm();
        main.removeCallbacks(railSelectRunnable);
        stopSearchRuntime(true, true);
        suggestGen++;
        cancelSuggestCalls();
        hotGen++;
        cancelHotCalls();
        super.onDestroy();
    }

    // ------------------------------------------------------------ 界面
    private void buildUi() {
        resultViewMode = Hawk.get("mobile_search_view_mode", 0);
        trendingViewMode = Hawk.get("mobile_trending_view_mode", 0);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        int pad = Ui.dp(this, Ui.EDGE_DP);
        root.setPadding(pad, Ui.dp(this, 10), pad, Ui.dp(this, 14));

        // 顶栏照现版：返回 | 输入框 | 改词 | 指定搜索源 | 搜索 | 视图切换
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        Button backBtn = Ui.capsule(this, "返回");
        backBtn.setOnClickListener(v -> finish());
        topBar.addView(backBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 40)));
        topBtns.add(backBtn);
        inputTv = Ui.text(this, "", 17, Ui.TEXT);
        inputTv.setSingleLine(true);
        inputTv.setEllipsize(TextUtils.TruncateAt.START);
        inputTv.setGravity(Gravity.CENTER_VERTICAL);
        inputTv.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 14), 0);
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(0,
                Ui.dp(this, 42), 1f);
        inputLp.leftMargin = Ui.dp(this, 12);
        topBar.addView(inputTv, inputLp);
        Button editBtn = Ui.capsule(this, "改词");
        editBtn.setOnClickListener(v -> backToKeyboard());
        LinearLayout.LayoutParams editLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 40));
        editLp.leftMargin = Ui.dp(this, 8);
        topBar.addView(editBtn, editLp);
        topBtns.add(editBtn);
        filterBtn = Ui.capsule(this, "指定搜索源");
        filterBtn.setOnClickListener(v -> openFilter());
        LinearLayout.LayoutParams filterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 40));
        filterLp.leftMargin = Ui.dp(this, 8);
        topBar.addView(filterBtn, filterLp);
        topBtns.add(filterBtn);
        Button voiceBtn = Ui.capsule(this, "语音搜索");
        voiceBtn.setOnClickListener(v -> startVoiceSearch());
        LinearLayout.LayoutParams voiceLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 40));
        voiceLp.leftMargin = Ui.dp(this, 8);
        topBar.addView(voiceBtn, voiceLp);
        topBtns.add(voiceBtn);
        Button searchBtn = Ui.capsule(this, "搜索");
        searchBtn.setTextColor(Ui.capsuleTextColor(Ui.PINK));
        searchBtn.setOnClickListener(v -> doSearch(input.toString().trim()));
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 40));
        searchLp.leftMargin = Ui.dp(this, 8);
        topBar.addView(searchBtn, searchLp);
        topBtns.add(searchBtn);
        viewBtn = Ui.capsule(this, resultViewMode == 0 ? "列表视图" : "网格视图");
        viewBtn.setOnClickListener(v -> toggleResultViewMode());
        LinearLayout.LayoutParams viewLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 40));
        viewLp.leftMargin = Ui.dp(this, 8);
        topBar.addView(viewBtn, viewLp);
        topBtns.add(viewBtn);
        root.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 50)));

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);

        // 左：拼音键盘面板 396dp（照现版）
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setBackground(panelBg());
        left.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8));
        for (int r = 0; r < KEY_ROWS.length; r++) {
            LinearLayout rowView = new LinearLayout(this);
            rowView.setOrientation(LinearLayout.HORIZONTAL);
            List<Button> rowBtns = new ArrayList<>();
            for (int c = 0; c < KEY_ROWS[r].length; c++) {
                Key k = KEY_ROWS[r][c];
                Button b = Ui.capsule(this, k.label);
                b.setBackground(Ui.keyBg(this, k.primary));
                b.setTextSize(Ui.sp(this, k.label.length() > 1 ? 15 : 18));
                b.setPadding(0, 0, 0, 0);
                // 键高照原版上限 48dp（原 72dp 把键拉成竖长椭圆）
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, Ui.dp(this, 48), k.span);
                if (c > 0) lp.leftMargin = Ui.dp(this, 6);
                rowView.addView(b, lp);
                rowBtns.add(b);
                b.setOnClickListener(v -> onKey(k));
                b.setOnFocusChangeListener((v, focused) -> {
                    if (focused) lastKeyBtn = b;
                });
            }
            keyBtns.add(rowBtns);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.topMargin = Ui.dp(this, r == 0 ? 0 : 6);
            left.addView(rowView, rowLp);
        }
        scopeTv = Ui.text(this, "", 13, Ui.MUTED);
        LinearLayout.LayoutParams scopeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scopeLp.topMargin = Ui.dp(this, 14);
        left.addView(scopeTv, scopeLp);
        TextView hint = Ui.text(this, "键盘最右列右键进来源栏/热搜 · 来源栏左键回键盘、右键进海报", 12, Ui.MUTED);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = Ui.dp(this, 6);
        left.addView(hint, hintLp);
        body.addView(left, new LinearLayout.LayoutParams(Ui.dp(this, 396),
                ViewGroup.LayoutParams.MATCH_PARENT));

        // 右：状态 + 热搜/结果 + 联想浮层 + 指定搜索源浮层
        FrameLayout rightWrap = new FrameLayout(this);
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setBackground(panelBg());
        right.setPadding(Ui.dp(this, 16), Ui.dp(this, 12), Ui.dp(this, 16), Ui.dp(this, 12));
        statusTv = Ui.text(this, "输入片名首字母，右侧出联想；按「搜索」搜全部站源。", 14, Ui.MUTED);
        statusTv.setSingleLine(true);
        statusTv.setEllipsize(TextUtils.TruncateAt.END);
        right.addView(statusTv);
        FrameLayout content = new FrameLayout(this);
        LinearLayout.LayoutParams contentLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        contentLp.topMargin = Ui.dp(this, 8);
        right.addView(content, contentLp);

        trendingView = buildTrending();
        content.addView(trendingView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        resultsView = buildResults();
        resultsView.setVisibility(View.GONE);
        content.addView(resultsView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        suggestOverlay = buildSuggest();
        suggestOverlay.setVisibility(View.GONE);
        FrameLayout.LayoutParams sugLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sugLp.topMargin = Ui.dp(this, 34);
        rightWrap.addView(right, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rightWrap.addView(suggestOverlay, sugLp);

        filterOverlay = buildFilter();
        filterOverlay.setVisibility(View.GONE);
        rightWrap.addView(filterOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        rightLp.leftMargin = Ui.dp(this, 14);
        body.addView(rightWrap, rightLp);
        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        bodyLp.topMargin = Ui.dp(this, 8);
        root.addView(body, bodyLp);
        setContentView(root);
        refreshScope();
    }

    private void refreshScope() {
        if (scopeTv == null) return;
        if (allSourcesSearch) {
            scopeTv.setText("全站搜索：全部站源");
            return;
        }
        if (!TextUtils.isEmpty(restrictSourceKey)) {
            String name = restrictSourceName;
            if (TextUtils.isEmpty(name)) {
                try {
                    SourceBean bean = ApiConfig.get().getSource(restrictSourceKey);
                    if (bean != null && !TextUtils.isEmpty(bean.getName())) name = bean.getName();
                } catch (Throwable ignored) {}
            }
            scopeTv.setText("当前只搜索：" + (TextUtils.isEmpty(name) ? restrictSourceKey : name));
            return;
        }
        boolean only = Hawk.get(ONLY_DEFAULT_KEY, false);
        if (only) {
            SourceBean home = ApiConfig.get().getHomeSourceBean();
            String name = home == null || TextUtils.isEmpty(home.getName())
                    ? "默认源" : home.getName();
            scopeTv.setText("当前只搜索：" + name);
        } else {
            int blocked = blockedSources().size();
            scopeTv.setText(blocked > 0
                    ? "搜索全部站源（已屏蔽 " + blocked + " 个，指定搜索源里改）"
                    : "搜索全部站源");
        }
    }

    private void toggleResultViewMode() {
        resultViewMode = resultViewMode == 0 ? 1 : 0;
        Hawk.put("mobile_search_view_mode", resultViewMode);
        viewBtn.setText(resultViewMode == 0 ? "列表视图" : "网格视图");
        applyResultLayout();
        posterAdapter.notifyDataSetChanged();
    }

    private int resultCols() { return resultViewMode == 0 ? RESULT_COLS : 1; }

    private void applyResultLayout() {
        if (resultGrid == null) return;
        resultGrid.setLayoutManager(resultViewMode == 0
                ? new GridLayoutManager(this, RESULT_COLS)
                : new LinearLayoutManager(this));
    }

    private GradientDrawable panelBg() {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Ui.cardColor());
        d.setCornerRadius(Ui.dp(this, 18));
        d.setStroke(Ui.dp(this, 1), Ui.lineColor());
        return d;
    }

    private LinearLayout buildTrending() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        historyBlock = new LinearLayout(this);
        historyBlock.setOrientation(LinearLayout.VERTICAL);
        LinearLayout histHead = new LinearLayout(this);
        histHead.setOrientation(LinearLayout.HORIZONTAL);
        histHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView histTitle = Ui.text(this, "搜索历史", 16, Ui.TEXT);
        histTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        histHead.addView(histTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button clearHist = Ui.capsule(this, "清空");
        clearHist.setTextSize(Ui.sp(this, 13));
        clearHist.setOnClickListener(v -> {
            HistoryHelper.clearSearchHistory();
            refreshHistory();
            if (lastKeyBtn != null) lastKeyBtn.requestFocus();
        });
        histHead.addView(clearHist, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 34)));
        historyBlock.addView(histHead);
        historyList = new RecyclerView(this);
        historyList.setLayoutManager(new LinearLayoutManager(this,
                LinearLayoutManager.HORIZONTAL, false));
        Ui.tune(historyList);
        historyAdapter = new HistoryAdapter();
        historyList.setAdapter(historyAdapter);
        LinearLayout.LayoutParams histLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        histLp.topMargin = Ui.dp(this, 6);
        historyBlock.addView(historyList, histLp);
        col.addView(historyBlock);

        LinearLayout hotHead = new LinearLayout(this);
        hotHead.setOrientation(LinearLayout.HORIZONTAL);
        hotHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView hotTitle = Ui.text(this, "热搜", 18, Ui.TEXT);
        hotTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        hotHead.addView(hotTitle);
        String[] cats = {"电影", "剧集", "综艺", "少儿"};
        for (int i = 0; i < cats.length; i++) {
            final int cat = i + 1;
            Button b = Ui.capsule(this, cats[i]);
            b.setTextSize(Ui.sp(this, 14));
            b.setOnClickListener(v -> selectHotCat(cat));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 36));
            lp.leftMargin = Ui.dp(this, 10);
            hotHead.addView(b, lp);
            hotCatBtns.add(b);
        }
        Button hotViewBtn = Ui.capsule(this, trendingViewLabel());
        hotViewBtn.setTextSize(Ui.sp(this, 13));
        hotViewBtn.setOnClickListener(v -> {
            trendingViewMode = (trendingViewMode + 1) % 4;
            Hawk.put("mobile_trending_view_mode", trendingViewMode);
            hotViewBtn.setText(trendingViewLabel());
            applyHotLayout();
            hotAdapter.notifyDataSetChanged();
        });
        LinearLayout.LayoutParams hotViewLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 36));
        hotViewLp.leftMargin = Ui.dp(this, 10);
        hotHead.addView(hotViewBtn, hotViewLp);
        hotCountTv = Ui.text(this, "", 13, Ui.MUTED);
        LinearLayout.LayoutParams countLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        countLp.leftMargin = Ui.dp(this, 12);
        hotHead.addView(hotCountTv, countLp);
        LinearLayout.LayoutParams hotHeadLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hotHeadLp.topMargin = Ui.dp(this, 14);
        col.addView(hotHead, hotHeadLp);

        hotGroupRow = new LinearLayout(this);
        hotGroupRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams groupLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        groupLp.topMargin = Ui.dp(this, 8);
        col.addView(hotGroupRow, groupLp);

        FrameLayout hotArea = new FrameLayout(this);
        hotGrid = new RecyclerView(this);
        hotGrid.setLayoutManager(trendingViewMode == 0
                ? new GridLayoutManager(this, HOT_COLS) : new LinearLayoutManager(this));
        Ui.tune(hotGrid);
        hotGrid.setHasFixedSize(true);
        hotAdapter = new HotAdapter();
        hotGrid.setAdapter(hotAdapter);
        hotArea.addView(hotGrid, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        hotStatusTv = Ui.text(this, "热搜加载中…", 15, Ui.MUTED);
        hotStatusTv.setGravity(Gravity.CENTER);
        hotArea.addView(hotStatusTv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams areaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        areaLp.topMargin = Ui.dp(this, 8);
        col.addView(hotArea, areaLp);
        return col;
    }

    private LinearLayout buildResults() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout railCol = new LinearLayout(this);
        railCol.setOrientation(LinearLayout.VERTICAL);
        TextView railTitle = Ui.text(this, "站源", 14, Ui.TEXT);
        railTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        railCol.addView(railTitle);
        railList = new RecyclerView(this);
        railList.setLayoutManager(new LinearLayoutManager(this));
        Ui.tune(railList);
        railAdapter = new RailAdapter();
        railList.setAdapter(railAdapter);
        LinearLayout.LayoutParams railLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        railLp.topMargin = Ui.dp(this, 6);
        railCol.addView(railList, railLp);
        row.addView(railCol, new LinearLayout.LayoutParams(Ui.dp(this, 176),
                ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout area = new FrameLayout(this);
        resultGrid = new RecyclerView(this);
        resultGrid.setLayoutManager(resultViewMode == 0
                ? new GridLayoutManager(this, RESULT_COLS) : new LinearLayoutManager(this));
        Ui.tune(resultGrid);
        resultGrid.setHasFixedSize(true);
        posterAdapter = new PosterAdapter();
        resultGrid.setAdapter(posterAdapter);
        area.addView(resultGrid, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        emptyTv = Ui.text(this, "", 15, Ui.MUTED);
        emptyTv.setGravity(Gravity.CENTER);
        area.addView(emptyTv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams areaLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        areaLp.leftMargin = Ui.dp(this, 12);
        row.addView(area, areaLp);
        return row;
    }

    private FrameLayout buildSuggest() {
        FrameLayout wrap = new FrameLayout(this);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.heroColor());
        bg.setCornerRadius(Ui.dp(this, 14));
        bg.setStroke(Ui.dp(this, 1), Ui.lineColor());
        panel.setBackground(bg);
        panel.setPadding(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8));
        TextView head = Ui.text(this, "联想", 13, Ui.MUTED);
        panel.addView(head);
        suggestList = new RecyclerView(this);
        suggestList.setLayoutManager(new LinearLayoutManager(this));
        Ui.tune(suggestList);
        suggestAdapter = new SuggestAdapter();
        suggestList.setAdapter(suggestAdapter);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 360));
        lp.topMargin = Ui.dp(this, 4);
        panel.addView(suggestList, lp);
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 420), ViewGroup.LayoutParams.WRAP_CONTENT);
        panelLp.leftMargin = Ui.dp(this, 16);
        wrap.addView(panel, panelLp);
        return wrap;
    }

    private FrameLayout buildFilter() {
        FrameLayout wrap = new FrameLayout(this);
        wrap.setBackgroundColor(Color.argb(190, 0, 0, 0));
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(panelBg());
        panel.setPadding(Ui.dp(this, 18), Ui.dp(this, 14), Ui.dp(this, 18), Ui.dp(this, 14));
        TextView title = Ui.text(this, "指定搜索源", 18, Ui.TEXT);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        panel.addView(title);
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        filterAllBtn = Ui.capsule(this, "全选");
        filterAllBtn.setOnClickListener(v -> setAllBlocked(false));
        filterNoneBtn = Ui.capsule(this, "全不选");
        filterNoneBtn.setOnClickListener(v -> setAllBlocked(true));
        filterOnlyBtn = Ui.capsule(this, "");
        filterOnlyBtn.setOnClickListener(v -> {
            boolean cur = Hawk.get(ONLY_DEFAULT_KEY, false);
            Hawk.put(ONLY_DEFAULT_KEY, !cur);
            refreshFilterOnly();
        });
        btnRow.addView(filterAllBtn, new LinearLayout.LayoutParams(0, Ui.dp(this, 40), 1f));
        LinearLayout.LayoutParams noneLp = new LinearLayout.LayoutParams(0, Ui.dp(this, 40), 1f);
        noneLp.leftMargin = Ui.dp(this, 10);
        btnRow.addView(filterNoneBtn, noneLp);
        LinearLayout.LayoutParams onlyLp = new LinearLayout.LayoutParams(0, Ui.dp(this, 40), 1.4f);
        onlyLp.leftMargin = Ui.dp(this, 10);
        btnRow.addView(filterOnlyBtn, onlyLp);
        LinearLayout.LayoutParams btnRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnRowLp.topMargin = Ui.dp(this, 12);
        panel.addView(btnRow, btnRowLp);
        filterList = new RecyclerView(this);
        filterList.setLayoutManager(new LinearLayoutManager(this));
        Ui.tune(filterList);
        filterAdapter = new FilterAdapter();
        filterList.setAdapter(filterAdapter);
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        listLp.topMargin = Ui.dp(this, 10);
        panel.addView(filterList, listLp);
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 520), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        panelLp.topMargin = Ui.dp(this, 20);
        panelLp.bottomMargin = Ui.dp(this, 20);
        wrap.addView(panel, panelLp);
        return wrap;
    }

    // ------------------------------------------------------------ 输入与联想
    private void updateInput() {
        if (input.length() == 0) {
            inputTv.setText("搜索视频…（片名首字母）");
            inputTv.setTextColor(Ui.MUTED);
        } else {
            inputTv.setText(input.toString());
            inputTv.setTextColor(Ui.TEXT);
        }
    }

    private void onKey(Key k) {
        switch (k.action) {
            case 0:
                input.append(k.label.toLowerCase());
                updateInput();
                scheduleSuggest();
                break;
            case 1:
                if (input.length() > 0) input.deleteCharAt(input.length() - 1);
                updateInput();
                scheduleSuggest();
                break;
            case 2:
                clearInput();
                break;
            case 4:
                if (input.length() > 0 && input.charAt(input.length() - 1) != ' ') {
                    input.append(' ');
                    updateInput();
                    scheduleSuggest();
                }
                break;
            case 5:
                doSearch(input.toString().trim());
                break;
        }
    }

    private void clearInput() {
        input.setLength(0);
        keyword = "";
        updateInput();
        hideSuggest();
        cancelSearchRuntime();
        searchPaused = false;
        searching = false;
        showTrending();
        statusTv.setText("输入片名首字母，右侧出联想；按「搜索」搜全部站源。");
    }

    private void cancelSuggestCalls() {
        List<okhttp3.Call> copy;
        synchronized (suggestCalls) {
            copy = new ArrayList<>(suggestCalls);
            suggestCalls.clear();
        }
        for (okhttp3.Call c : copy) {
            try { c.cancel(); } catch (Throwable ignored) {}
        }
    }

    private void scheduleSuggest() {
        cancelSuggestCalls(); // 新键立刻取消上一轮在飞联想，不等防抖到点
        String text = input.toString().trim();
        if (suggestRunnable != null) main.removeCallbacks(suggestRunnable);
        if (text.isEmpty()) {
            hideSuggest();
            return;
        }
        final int gen = ++suggestGen;
        suggestRunnable = () -> fetchSuggest(text, gen);
        main.postDelayed(suggestRunnable, 300);
    }

    private void hideSuggest() {
        suggestGen++;
        cancelSuggestCalls();
        if (suggestRunnable != null) main.removeCallbacks(suggestRunnable);
        suggestions.clear();
        suggestLoading = false;
        suggestAdapter.notifyDataSetChanged();
        suggestOverlay.setVisibility(View.GONE);
    }

    /** 联想照现版：爱奇艺 + 腾讯视频两个公开接口并发，合并去重取 15。 */
    private void fetchSuggest(String word, int gen) {
        cancelSuggestCalls();
        suggestLoading = true;
        suggestOverlay.setVisibility(View.VISIBLE);
        suggestAdapter.notifyDataSetChanged();
        new Thread(() -> {
            LinkedHashSet<String> merged = new LinkedHashSet<>();
            Thread t1 = new Thread(() -> {
                List<String> r = fetchIqiyiSuggest(word, gen);
                if (gen != suggestGen) return; // 过期结果不写回
                synchronized (merged) { merged.addAll(r); }
            });
            Thread t2 = new Thread(() -> {
                List<String> r = fetchTencentSuggest(word, gen);
                if (gen != suggestGen) return;
                synchronized (merged) { merged.addAll(r); }
            });
            t1.start(); t2.start();
            // 总截止 6 秒（旧版两 join 各 6 秒串行等，最长拖 12 秒）
            long deadline = System.currentTimeMillis() + 6000;
            try {
                t1.join(6000);
                long left = deadline - System.currentTimeMillis();
                if (left > 0) t2.join(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // 33：超时还没回来的子线程真取消其在飞 Call，不让它
            // 后台继续跑、回来再往 merged 里塞（旧版超时后 merged
            // 被后台改、new ArrayList(merged) 还没加锁可能抛/串集）。
            if (t1.isAlive() || t2.isAlive()) cancelSuggestCalls();
            List<String> out;
            synchronized (merged) { out = new ArrayList<>(merged); }
            if (out.size() > 15) out = out.subList(0, 15);
            final List<String> result = out;
            main.post(() -> {
                if (gen != suggestGen) return; // 旧请求不盖新建议
                if (!word.equals(input.toString().trim())) return;
                suggestLoading = false;
                suggestions.clear();
                suggestions.addAll(result);
                suggestAdapter.notifyDataSetChanged();
                suggestOverlay.setVisibility(
                        suggestions.isEmpty() ? View.GONE : View.VISIBLE);
            });
        }, "search-suggest").start();
    }

    private List<String> fetchIqiyiSuggest(String word, int gen) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject json = httpGetJson(
                    "https://suggest.video.iqiyi.com/?if=mobile&key=" + urlEncode(word),
                    null, DESKTOP_UA, suggestCalls, gen);
            if (json == null || !"A00000".equals(json.optString("code"))) return out;
            JSONArray data = json.optJSONArray("data");
            if (data == null) return out;
            for (int i = 0; i < data.length(); i++) {
                String name = data.optJSONObject(i) == null ? ""
                        : data.optJSONObject(i).optString("name");
                if (!name.isEmpty()) out.add(name);
            }
        } catch (Exception ignored) {}
        return out;
    }

    private List<String> fetchTencentSuggest(String word, int gen) {
        List<String> out = new ArrayList<>();
        try {
            JSONObject json = httpGetJson(
                    "https://tv.aiseet.atianqi.com/i-tvbin/qtv_video/search/get_search_smart_box"
                            + "?format=json&page_num=0&page_size=20&key=" + urlEncode(word),
                    null, DESKTOP_UA, suggestCalls, gen);
            if (json == null) return out;
            JSONObject result = json.optJSONObject("result");
            if (result == null || result.optInt("ret", -1) != 0) return out;
            JSONArray vec = json.optJSONObject("data") == null ? null
                    : json.optJSONObject("data").optJSONObject("search_data") == null ? null
                    : json.optJSONObject("data").optJSONObject("search_data")
                            .optJSONArray("vecGroupData");
            if (vec == null || vec.length() == 0) return out;
            JSONArray group = vec.optJSONObject(0) == null ? null
                    : vec.optJSONObject(0).optJSONArray("group_data");
            if (group == null) return out;
            for (int i = 0; i < group.length(); i++) {
                JSONObject cell = group.optJSONObject(i) == null ? null
                        : group.optJSONObject(i).optJSONObject("cell_info");
                String title = cell == null ? "" : cell.optString("title")
                        .replaceAll("</?hl>", "");
                if (!title.isEmpty()) out.add(title);
            }
        } catch (Exception ignored) {}
        return out;
    }

    // ------------------------------------------------------------ 历史与热搜
    private void refreshHistory() {
        ArrayList<String> saved = Hawk.get(HawkConfig.SEARCH_HISTORY, new ArrayList<String>());
        history = saved == null ? new ArrayList<>() : new ArrayList<>(saved);
        historyAdapter.notifyDataSetChanged();
        historyBlock.setVisibility(history.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void showTrending() {
        trendingView.setVisibility(View.VISIBLE);
        resultsView.setVisibility(View.GONE);
    }

    private String trendingViewLabel() {
        switch (trendingViewMode) {
            case 1: return "列表";
            case 2: return "紧凑";
            case 3: return "仅标题";
            default: return "网格";
        }
    }

    private int hotCols() { return trendingViewMode == 0 ? HOT_COLS : 1; }

    private void applyHotLayout() {
        if (hotGrid == null) return;
        hotGrid.setLayoutManager(trendingViewMode == 0
                ? new GridLayoutManager(this, HOT_COLS) : new LinearLayoutManager(this));
    }

    private void selectHotCat(int cat) {
        if (hotCat == cat && !hotGroups.isEmpty()) return;
        hotCat = cat;
        loadTrending(false);
    }

    private void refreshHotCatBtns() {
        for (int i = 0; i < hotCatBtns.size(); i++) {
            hotCatBtns.get(i).setTextColor(Ui.capsuleTextColor(
                    hotCat == i + 1 ? Ui.PINK : Ui.TEXT));
        }
    }

    private void cancelHotCalls() {
        List<okhttp3.Call> calls;
        synchronized (hotCalls) {
            calls = new ArrayList<>(hotCalls);
            hotCalls.clear();
        }
        for (okhttp3.Call c : calls) {
            try { c.cancel(); } catch (Throwable ignored) {}
        }
        List<HttpURLConnection> conns;
        synchronized (hotConns) {
            conns = new ArrayList<>(hotConns);
            hotConns.clear();
        }
        for (HttpURLConnection c : conns) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private void loadTrending(boolean force) {
        refreshHotCatBtns();
        final int cat = hotCat;
        final int gen = ++hotGen;
        cancelHotCalls(); // 切分类/刷新：上一轮在飞热搜真取消
        List<HotGroup> cached = force ? null : hotCache.get(cat);
        Long cachedAt = hotCacheAt.get(cat);
        // 33：热榜缓存 30 分钟过期，旧版无时间戳、旧榜能用一整天
        if (cached != null && !cached.isEmpty() && cachedAt != null
                && System.currentTimeMillis() - cachedAt < 30 * 60 * 1000L) {
            applyTrending(cached);
            return;
        }
        hotStatusTv.setText("热搜加载中…");
        hotStatusTv.setVisibility(View.VISIBLE);
        new Thread(() -> {
            List<HotGroup> groups = fetchTrending(cat, gen);
            main.post(() -> {
                if (gen != hotGen || cat != hotCat) return;
                if (!groups.isEmpty()) {
                    hotCache.put(cat, groups);
                    hotCacheAt.put(cat, System.currentTimeMillis());
                }
                applyTrending(groups);
            });
        }, "search-trending").start();
    }

    private void applyTrending(List<HotGroup> groups) {
        hotGroups = groups == null ? new ArrayList<>() : groups;
        boolean keep = false;
        for (HotGroup g : hotGroups) if (g.key.equals(hotGroupKey)) keep = true;
        if (!keep) hotGroupKey = hotGroups.isEmpty() ? "" : hotGroups.get(0).key;
        hotGroupRow.removeAllViews();
        for (HotGroup g : hotGroups) {
            Button b = Ui.capsule(this, g.label);
            b.setTextSize(Ui.sp(this, 13));
            b.setTextColor(Ui.capsuleTextColor(
                    g.key.equals(hotGroupKey) ? Ui.PINK : Ui.TEXT));
            b.setOnClickListener(v -> {
                hotGroupKey = g.key;
                applyTrending(hotGroups);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 34));
            if (hotGroupRow.getChildCount() > 0) lp.leftMargin = Ui.dp(this, 8);
            hotGroupRow.addView(b, lp);
        }
        List<HotItem> items = currentHotItems();
        hotAdapter.setItems(items);
        hotCountTv.setText(items.isEmpty() ? "" : items.size() + " 项");
        if (items.isEmpty()) {
            hotStatusTv.setText("热搜加载失败，检查网络后切个分类重试");
            hotStatusTv.setVisibility(View.VISIBLE);
        } else {
            hotStatusTv.setVisibility(View.GONE);
        }
    }

    private List<HotItem> currentHotItems() {
        for (HotGroup g : hotGroups) if (g.key.equals(hotGroupKey)) return g.items;
        return hotGroups.isEmpty() ? new ArrayList<>() : hotGroups.get(0).items;
    }

    /** 热榜照现版三源：komect/豆瓣/夸克 → 榜单A/B/C，每榜取 60。
     *  三源并发拉（旧版串行，每源连接+读各 5 秒超时，最坏拖 ~30 秒
     *  才出榜）；结果仍按 A/B/C 顺序组装，总截止 12 秒。 */
    private List<HotGroup> fetchTrending(int cat, int gen) {
        @SuppressWarnings("unchecked")
        List<HotItem>[] parts = new List[3];
        Thread[] ts = new Thread[3];
        // 33：子线程写回前校验代次，超时/切分类后的迟到结果不进集；
        // parts 读写同锁，旧版无同步、超时后后台还在写 parts[]。
        ts[0] = new Thread(() -> {
            List<HotItem> r = fetchKomect(cat);
            if (gen == hotGen) synchronized (parts) { parts[0] = r; }
        }, "hot-komect");
        ts[1] = new Thread(() -> {
            List<HotItem> r = fetchDouban(cat);
            if (gen == hotGen) synchronized (parts) { parts[1] = r; }
        }, "hot-douban");
        ts[2] = new Thread(() -> {
            List<HotItem> r = fetchQuark(cat);
            if (gen == hotGen) synchronized (parts) { parts[2] = r; }
        }, "hot-quark");
        for (Thread t : ts) t.start();
        long deadline = System.currentTimeMillis() + 12000;
        for (Thread t : ts) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) break;
            try { t.join(left); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        boolean anyAlive = false;
        for (Thread t : ts) if (t.isAlive()) anyAlive = true;
        if (anyAlive || gen != hotGen) cancelHotCalls(); // 超时真取消在飞请求
        List<HotGroup> out = new ArrayList<>();
        String[] keys = {"alpha", "beta", "gamma"};
        String[] labels = {"榜单A", "榜单B", "榜单C"};
        synchronized (parts) {
            for (int i = 0; i < 3; i++) {
                if (parts[i] != null && !parts[i].isEmpty()) {
                    out.add(new HotGroup(keys[i], labels[i], cap60(parts[i])));
                }
            }
        }
        return out;
    }

    private List<HotItem> cap60(List<HotItem> list) {
        return list.size() > 60 ? new ArrayList<>(list.subList(0, 60)) : list;
    }

    private String catLabel(int cat) {
        switch (cat) {
            case 1: return "电影";
            case 2: return "剧集";
            case 3: return "综艺";
            case 4: return "少儿";
            default: return "";
        }
    }

    private List<HotItem> fetchKomect(int cat) {
        List<HotItem> out = new ArrayList<>();
        String type;
        switch (cat) {
            case 1: type = "电影"; break;
            case 2: type = "电视剧"; break;
            case 3: type = "综艺"; break;
            case 4: type = "少儿"; break;
            default: return out;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("openId", "111");
            body.put("provCode", "42");
            body.put("licensedParty", "未来电视");
            body.put("deviceType", "502090");
            body.put("contentTypeIndexs", new JSONArray().put(new JSONObject()
                    .put("contentType", type).put("pageNum", 1).put("pageSize", 20)));
            Map<String, String> headers = new HashMap<>();
            headers.put("auth", "3637df52d98ce8815fe47bbe49fe6459");
            headers.put("Origin", "https://msi.nsoap.komect.com");
            headers.put("Referer", "https://msi.nsoap.komect.com/minitvH5/index.html");
            headers.put("channelId", "H5");
            JSONObject json = httpPostJson(
                    "https://msi.nsoap.komect.com/msi/cbiz/dp/contentInfo/homePage/list",
                    body.toString(), headers, hotConns);
            if (json == null || json.optInt("recode", 0) != 1) return out;
            JSONArray items = json.optJSONObject("data") == null ? null
                    : json.optJSONObject("data").optJSONArray("items");
            if (items == null || items.length() == 0) return out;
            JSONArray list = items.optJSONObject(0) == null ? null
                    : items.optJSONObject(0).optJSONArray("contentInfoList");
            if (list == null) return out;
            for (int i = 0; i < list.length(); i++) {
                JSONObject raw = list.optJSONObject(i);
                if (raw == null) continue;
                String title = raw.optString("dpContentName");
                if (title.isEmpty()) continue;
                HotItem item = new HotItem();
                item.title = title;
                item.cover = raw.optString("dpContentPicUrl");
                item.pv = formatStat("播放", raw.optDouble("dpPlayCount", 0));
                item.comment = raw.optString("dpContentShortDesc");
                item.upinfo = catLabel(cat) + "热榜";
                out.add(item);
            }
        } catch (Exception ignored) {}
        return out;
    }

    private List<HotItem> fetchDouban(int cat) {
        List<HotItem> out = new ArrayList<>();
        String type;
        switch (cat) {
            case 1: type = "movie_showing"; break;
            case 2: type = "tv_hot"; break;
            case 3: type = "tv_variety_show"; break;
            default: return out;
        }
        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("Referer", "https://movie.douban.com");
            JSONObject json = httpGetJson(
                    "https://m.douban.com/rexxar/api/v2/subject_collection/" + type
                            + "/items?start=0&count=20", headers, DESKTOP_UA,
                    hotCalls, -1);
            if (json == null) return out;
            JSONArray items = json.optJSONArray("subject_collection_items");
            if (items == null) return out;
            for (int i = 0; i < items.length(); i++) {
                JSONObject raw = items.optJSONObject(i);
                if (raw == null) continue;
                String title = raw.optString("title");
                if (title.isEmpty()) continue;
                HotItem item = new HotItem();
                item.title = title;
                JSONObject cover = raw.optJSONObject("cover");
                JSONObject pic = raw.optJSONObject("pic");
                item.cover = cover == null ? "" : cover.optString("url");
                if (item.cover.isEmpty() && pic != null) item.cover = pic.optString("large");
                if (item.cover.isEmpty() && pic != null) item.cover = pic.optString("normal");
                JSONObject rating = raw.optJSONObject("rating");
                double value = rating == null ? 0 : rating.optDouble("value", 0);
                double count = rating == null ? 0 : rating.optDouble("count", 0);
                item.pv = value > 0 ? "豆瓣 " + trimZeros(value) : formatStat("热度", count);
                item.comment = raw.optString("card_subtitle");
                item.upinfo = catLabel(cat) + "热榜";
                out.add(item);
            }
        } catch (Exception ignored) {}
        return out;
    }

    private List<HotItem> fetchQuark(int cat) {
        List<HotItem> out = new ArrayList<>();
        String channel;
        switch (cat) {
            case 1: channel = "电影"; break;
            case 2: channel = "电视剧"; break;
            case 3: channel = "综艺"; break;
            default: return out;
        }
        try {
            String query = "method=yingshi_list.getData&q=default&hit=20"
                    + "&fi_channel=" + urlEncode(channel)
                    + "&vendor=100002&belong=other&start=1"
                    + "&fi_rank_type=" + urlEncode("最新")
                    + "&fi_cate=" + urlEncode("全部")
                    + "&fi_area=" + urlEncode("全部")
                    + "&fi_year=" + urlEncode("全部")
                    + "&second_tag=true&_=" + System.currentTimeMillis();
            JSONObject json = httpGetJson("https://quark.sm.cn/api/rest?" + query,
                    null, null, hotCalls, -1);
            if (json == null) return out;
            JSONArray items = json.optJSONArray("item");
            if (items == null) return out;
            for (int i = 0; i < items.length(); i++) {
                JSONObject raw = items.optJSONObject(i);
                if (raw == null) continue;
                String title = raw.optString("title");
                if (title.isEmpty()) continue;
                HotItem item = new HotItem();
                item.title = title;
                item.cover = raw.optString("src");
                item.pv = formatStat("热度", raw.optDouble("hot_score", 0));
                item.comment = raw.optString("episode_count");
                item.upinfo = catLabel(cat) + "热榜";
                out.add(item);
            }
        } catch (Exception ignored) {}
        return out;
    }

    private String formatStat(String prefix, double value) {
        if (value <= 0) return "";
        String text;
        if (value >= 1e8) text = trimZeros(value / 1e8) + "亿";
        else if (value >= 1e4) text = trimZeros(value / 1e4) + "万";
        else text = trimZeros(value);
        return prefix + " " + text;
    }

    private String trimZeros(double value) {
        double rounded = Math.round(value * 10) / 10.0;
        return rounded == (long) rounded ? String.valueOf((long) rounded)
                : String.valueOf(rounded);
    }

    // ------------------------------------------------------------ 多站源搜索
    private Set<String> blockedCache;

    private Set<String> blockedSources() {
        // 过滤行绑格每格都调：缓存集合，切换时同步更新缓存再落盘，
        // 不再每格 Hawk.get 反序列化 + new HashSet。
        if (blockedCache == null) {
            ArrayList<String> saved = Hawk.get(BLOCKED_KEY, new ArrayList<String>());
            blockedCache = saved == null ? new HashSet<>() : new HashSet<>(saved);
        }
        return blockedCache;
    }

    private List<SourceBean> searchableSources() {
        List<SourceBean> out = new ArrayList<>();
        try {
            for (SourceBean bean : ApiConfig.get().getSourceBeanList()) {
                if (bean.getHide() != 1 && bean.isSearchable()) out.add(bean);
            }
        } catch (Throwable ignored) {}
        return out;
    }


    private static final int REQ_VOICE_SEARCH = 7301;

    /** 语音搜索：调系统语音识别（中文），说片名自动搜索；电视没装识别提示键盘/扫码。 */
    private void startVoiceSearch() {
        try {
            android.content.Intent intent = new android.content.Intent(
                    android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
            intent.putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "说片名");
            startActivityForResult(intent, REQ_VOICE_SEARCH);
        } catch (Throwable t) {
            android.widget.Toast.makeText(this,
                    "这台电视没装语音识别，用字母键盘或手机扫码输入",
                    android.widget.Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int req, int res, android.content.Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_VOICE_SEARCH || res != RESULT_OK || data == null) return;
        java.util.ArrayList<String> results = data.getStringArrayListExtra(
                android.speech.RecognizerIntent.EXTRA_RESULTS);
        if (results != null && !results.isEmpty() && !results.get(0).trim().isEmpty()) {
            doSearch(results.get(0).trim());
        }
    }

    private void doSearch(String wordRaw) {
        boolean carryArm = carrySearchFocusArm;
        carrySearchFocusArm = false;
        String word = wordRaw == null ? "" : wordRaw.trim();
        if (word.isEmpty()) {
            statusTv.setText("先输入片名首字母或关键词，再按「搜索」。");
            return;
        }
        // 落「全部」前先武装快照（须在隐藏联想/热搜前记原焦点）：
        // 触发搜索的那次按键已在 dispatchKeyEvent 里计数，不算开搜后按键。
        final int armSeq;
        final View armView;
        if (carryArm) {
            armSeq = searchFocusArmSeq;
            armView = searchFocusArmView;
        } else {
            armSeq = userKeySeq;
            armView = getCurrentFocus();
            searchFocusArmSeq = armSeq;
            searchFocusArmView = armView;
        }
        hideSuggest();
        cancelWarm();
        main.removeCallbacks(railSelectRunnable);
        railPendingPos = -1;
        HistoryHelper.setSearchHistory(word);
        refreshHistory();
        keyword = word;
        input.setLength(0);
        input.append(word);
        updateInput();

        List<SourceBean> beans = searchableSources();
        boolean onlyDefault = Hawk.get(ONLY_DEFAULT_KEY, false);
        SourceBean home = ApiConfig.get().getHomeSourceBean();
        String homeKey = home == null ? "" : home.getKey();
        List<SourceBean> toSearch = new ArrayList<>();
        if (allSourcesSearch) {
            // 全站：全部可搜索站源都搜，首页源优先、HTTP 类先于爬虫源
            toSearch.addAll(beans);
            Collections.sort(toSearch, (a, b) -> {
                int homeCmp = Boolean.compare(
                        b.getKey() != null && b.getKey().equals(homeKey),
                        a.getKey() != null && a.getKey().equals(homeKey));
                if (homeCmp != 0) return homeCmp;
                return Boolean.compare(a.getType() == 3, b.getType() == 3);
            });
        } else if (!TextUtils.isEmpty(restrictSourceKey)) {
            for (SourceBean b : beans) {
                if (restrictSourceKey.equals(b.getKey())) toSearch.add(b);
            }
        } else if (onlyDefault) {
            for (SourceBean b : beans) if (b.getKey() != null && b.getKey().equals(homeKey)) toSearch.add(b);
        } else {
            Set<String> blocked = blockedSources();
            for (SourceBean b : beans) if (!blocked.contains(b.getKey())) toSearch.add(b);
            // 首页选中的源优先（照现版）；其余先 HTTP 类源、后 type=3 爬虫源：
            // 爬虫冷启动串行抢 loader 锁，排前面会堵住本可秒回的源，
            // 首次搜索只出几个源即此。组内保持配置顺序（稳定排序）。
            Collections.sort(toSearch, (a, b) -> {
                int homeCmp = Boolean.compare(
                        b.getKey() != null && b.getKey().equals(homeKey),
                        a.getKey() != null && a.getKey().equals(homeKey));
                if (homeCmp != 0) return homeCmp;
                return Boolean.compare(a.getType() == 3, b.getType() == 3);
            });
        }

        cancelSearchRuntime();
        searchPaused = false;
        searchNames.clear();
        final int gen = ++searchGen;
        tabs.clear();
        Tab all = new Tab(ALL_SOURCE, "全部");
        all.loading = true;
        tabs.add(all);
        selectedTabKey = ALL_SOURCE;
        resultsBySource.clear();
        resultOrder.clear();
        orderCounter = 0;
        aggregated = new ArrayList<>();
        lastPosterPos = -1;
        lastPosterKey = "";
        trendingView.setVisibility(View.GONE);
        resultsView.setVisibility(View.VISIBLE);
        railAdapter.notifyDataSetChanged();
        // 出结果焦点落「全部」：开搜即定来源栏第一项，不等全部搜完，
        // 也不让隐藏联想/键盘后系统把焦点丢给顶栏「返回」。
        // 但开搜后用户已按键、或焦点已从原处移走（原焦点还显示着，
        // 不是被隐藏联想/热搜挤走的系统落点），就不抢已移走的焦点。
        railList.post(() -> {
            if (gen != searchGen || resultsView.getVisibility() != View.VISIBLE) return;
            View now = getCurrentFocus();
            // 焦点已为空（被重置回收）时落「全部」是恢复，不算抢
            if (now != null && userKeySeq != armSeq) return;
            if (now != null && armView != null && now != armView
                    && armView.isShown() && armView.isAttachedToWindow()) return;
            // 守卫贯穿落焦重试全程：重试期间按键移走焦点立刻放弃，不抢回
            Ui.focusGridItemGuarded(railList, 0,
                    () -> gen == searchGen && userKeySeq == armSeq);
        });
        posterAdapter.setItems(aggregated);
        emptyTv.setText("正在搜索「" + word + "」…");
        emptyTv.setVisibility(View.VISIBLE);

        if (beans.isEmpty()) {
            // 冷启动直进搜索时接口可能还没加载完：先加载，回来自动重搜一次
            searching = true;
            statusTv.setText("正在加载接口站源，加载完自动搜索「" + word + "」…");
            emptyTv.setText("正在加载接口站源…");
            new Thread(() -> ApiConfig.get().loadConfig(true, new ApiConfig.LoadConfigCallback() {
                @Override public void success() {
                    // 自动重搜沿用首次开搜的落焦快照：加载期间用户已按键/
                    // 移走焦点，重搜落「全部」时同样不抢。
                    main.post(() -> {
                        if (!isFinishing()) {
                            carrySearchFocusArm = true;
                            doSearch(word);
                        }
                    });
                }
                @Override public void error(String msg) {
                    main.post(() -> {
                        searching = false;
                        statusTv.setText("接口加载失败，回首页检查接口地址后再搜。");
                        emptyTv.setText("接口加载失败");
                    });
                }
                @Override public void notice(String msg) {}
            }, SearchActivity.this), "search-load-config").start();
            return;
        }
        if (toSearch.isEmpty()) {
            searching = false;
            all.loading = false;
            refreshRailRow(0);
            statusTv.setText(allSourcesSearch
                    ? "没有可搜索的站源，回首页检查接口后再搜。"
                    : !TextUtils.isEmpty(restrictSourceKey)
                    ? "限定站源不可搜索或已不存在，回首页换个站源试试。"
                    : onlyDefault
                    ? "只搜默认源已开，但首页站源不可搜索，去「指定搜索源」关掉试试。"
                    : "可搜索站源全被屏蔽了，去「指定搜索源」全选。");
            emptyTv.setText("没有可搜索的站源");
            return;
        }
        searching = true;
        statusTv.setText((allSourcesSearch ? "全站搜索「" : "正在搜索「")
                + word + "」：共 " + toSearch.size()
                + " 个站源，先返回先显示，键盘右键进来源栏。");
        synchronized (waiting) {
            waiting.clear();
            for (SourceBean b : toSearch) {
                String name = TextUtils.isEmpty(b.getName()) ? b.getKey() : b.getName();
                waiting.add(new SearchTask(b.getKey(), name, word, gen));
                pendingKeys.add(b.getKey());
                searchNames.put(b.getKey(), name);
            }
        }
        startedKeys.clear();
        releasedKeys.clear();
        ensureSearchRuntime();
        for (int i = 0; i < BATCH; i++) {
            if (!startNextTask(gen)) break;
        }
    }

    private int searchPoolMax() {
        if (Ui.lite32()) return BATCH + 2; // 轻量档池上限 8
        int bySdk = android.os.Build.VERSION.SDK_INT >= 35 ? 24
                : android.os.Build.VERSION.SDK_INT >= 30 ? 18 : 12;
        // 至少 BATCH+6：旧 SDK 上限 12=BATCH，慢源占满后 1.2 秒让位
        // 永远启动不了下一个，只能等慢源跑完/60 秒硬截止。
        return Math.max(bySdk, BATCH + 6);
    }

    private void ensureSearchRuntime() {
        if (searchExecutor == null || searchExecutor.isShutdown()) {
            int max = searchPoolMax();
            // 32 位空闲线程 5 秒清退（64 位 30 秒不变），取消后
            // 没活的池线程不常驻占栈。
            searchExecutor = new ThreadPoolExecutor(0, max,
                    Ui.lite32() ? 5 : 30, TimeUnit.SECONDS,
                    new SynchronousQueue<>(), r -> {
                        Thread t = new Thread(r, "native-search");
                        t.setDaemon(true);
                        return t;
                    });
        }
        if (searchScheduler == null || searchScheduler.isShutdown()) {
            searchScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "native-search-timer");
                t.setDaemon(true);
                return t;
            });
        }
    }

    private void cancelSearchRuntime() { stopSearchRuntime(true, false); }

    private void stopSearchRuntime(boolean clearPending, boolean shutdownPool) {
        searchGen++;
        synchronized (waiting) { waiting.clear(); }
        if (clearPending) pendingKeys.clear();
        startedKeys.clear();
        releasedKeys.clear();
        for (SearchTask t : new ArrayList<>(runningTasks)) detachTask(t);
        runningTasks.clear();
        // 僵尸占池：阻塞中的爬虫调用不响应中断，取消后仍占着池线程，
        // 新搜索只能排队等它。退役旧池让新搜索用新池立刻开跑，僵尸
        // 在退役池里自生自灭（结果按 gen 丢弃）；退役池活跃线程封顶
        // 一个池的量，超了就不再退役、沿用现池排队，防反复新搜
        // 无限堆线程抢 loader 锁。真退出页面全部 shutdown。
        if (shutdownPool) {
            if (searchScheduler != null) { searchScheduler.shutdownNow(); searchScheduler = null; }
            if (searchExecutor != null) { searchExecutor.shutdownNow(); searchExecutor = null; }
            for (ThreadPoolExecutor ex : retiredSearchExecutors) ex.shutdownNow();
            retiredSearchExecutors.clear();
        } else if (searchExecutor != null && searchExecutor.getActiveCount() > 0) {
            int retiredActive = 0;
            java.util.Iterator<ThreadPoolExecutor> it = retiredSearchExecutors.iterator();
            while (it.hasNext()) {
                ThreadPoolExecutor ex = it.next();
                if (ex.getActiveCount() == 0) it.remove();
                else retiredActive += ex.getActiveCount();
            }
            // 退役门槛：退役僵尸已有一定量就不再退役开新池，沿用
            // 现池等僵尸退（总量另有信号量封顶）；32 位 4 个、
            // 64 位半个池量（旧版一个池量，退役+现池可堆到两倍）。
            if (retiredActive < (Ui.lite32() ? 4 : searchPoolMax() / 2)) {
                retiredSearchExecutors.add(searchExecutor);
                searchExecutor.shutdownNow();
                searchExecutor = null; // ensureSearchRuntime 建新池
            }
        }
        // 13：绝不在这里全局 cancelTag/stopSearch——详情换源与搜索
        // 共用同一 tag、stopSearch 遍历全部爬虫，搜索取消/暂停会把
        // 详情正在换的源一起掐死。本页靠 gen 作废+观察者摘除+任务
        // done 丢弃迟到结果；阻塞中的爬虫在退役池里自生自灭，
        // 总量由信号量封顶（14），不再误伤别页。
    }

    private void detachTask(SearchTask task) {
        task.done = true;
        if (task.vm != null && task.observer != null) {
            try { task.vm.detailFallbackSearchResult.removeObserver(task.observer); }
            catch (Throwable ignored) {}
        }
    }

    private boolean startNextTask(int gen) {
        if (gen != searchGen) return false;
        SearchTask task = null;
        synchronized (waiting) {
            while (!waiting.isEmpty()) {
                SearchTask t = waiting.poll();
                if (t.gen != gen || !pendingKeys.contains(t.key)) continue;
                if (!startedKeys.add(t.key)) continue;
                task = t;
                break;
            }
        }
        if (task == null) return false;
        if (!submitTask(task)) {
            startedKeys.remove(task.key);
            synchronized (waiting) { waiting.addFirst(task); }
            return false;
        }
        return true;
    }

    private boolean submitTask(final SearchTask task) {
        if (!pendingKeys.contains(task.key) || task.gen != searchGen) return false;
        if (runningTasks.size() >= searchPoolMax()) return false;
        runningTasks.add(task);
        // 观察者在主线程注册（LiveData 要求），爬虫调用放搜索线程池：
        // core 的 spider 搜索是同步阻塞的，绝不能在主线程跑。
        task.vm = new SourceViewModel();
        task.observer = data -> onTaskResult(task, data);
        task.vm.detailFallbackSearchResult.observeForever(task.observer);
        ensureSearchRuntime();
        try {
            searchExecutor.execute(() -> {
                boolean permit = false;
                try {
                    {
                        // 等总量名额：1 秒一查，取消/作废/换代就放弃
                        // 不跑旧词；池 shutdownNow 中断也直接退。
                        while (!SEARCH_PERMITS.tryAcquire(
                                1, TimeUnit.SECONDS)) {
                            if (task.done || task.gen != searchGen) return;
                        }
                        permit = true;
                        if (task.done || task.gen != searchGen) return;
                    }
                    task.execStartMs = System.currentTimeMillis();
                    task.vm.getDetailFallbackSearch(task.key, task.word,
                            String.valueOf(task.gen));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    // 等名额时被取消中断：本轮已作废，不发布空结果
                } catch (Throwable ignored) {
                    main.post(() -> onTaskResult(task, null));
                } finally {
                    if (permit) SEARCH_PERMITS.release();
                    // 僵尸/迟到任务真正结束时补位：池满被拒排队的源靠这里续上
                    main.post(() -> {
                        if (searching && !waiting.isEmpty()) startNextTask(searchGen);
                    });
                }
            });
        } catch (Throwable e) {
            runningTasks.remove(task);
            detachTask(task);
            // detach 把 done 置 true，任务却要回等待队列重试：不复位的话
            // 重试成功后结果被 onTaskResult 当迟到丢弃、硬截止也不判，
            // 该源永久挂在 pending 里「还在搜」。
            task.done = false;
            // 池被僵尸占满被拒：1 秒后重试，不让排队源永久没人启动
            if (searchScheduler != null && !searchScheduler.isShutdown()) {
                try {
                    searchScheduler.schedule(() -> main.post(() -> {
                        if (searching) startNextTask(searchGen);
                    }), 1000, TimeUnit.MILLISECONDS);
                } catch (Throwable ignored) {}
            }
            return false;
        }
        // 3 秒让位：源还在跑，先把窗口让给下一个
        searchScheduler.schedule(() -> main.post(() -> {
            if (task.gen == searchGen && pendingKeys.contains(task.key)
                    && releasedKeys.add(task.key)) {
                startNextTask(task.gen);
            }
        }), ADVANCE_MS, TimeUnit.MILLISECONDS);
        // 单源超时只让位补下一个，不作废回包：首次搜索 py 爬虫要
        // 下载+导入冷启动，15 秒作废会把排队冷启动的源全丢掉，
        // 只剩先跑完的几个源（再点一次热了才全）。迟到结果照常
        // 发布，60 秒硬截止才作废。
        searchScheduler.schedule(() -> main.post(() -> {
            if (task.gen == searchGen && !task.done
                    && releasedKeys.add(task.key)) {
                startNextTask(task.gen);
            }
        }), SITE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        scheduleHardDeadline(task, SITE_HARD_MS);
        return true;
    }

    /**
     * 硬截止从任务真正开始执行算，不从提交算：提交后排队等 loader 锁
     * 的冷启动源旧版 60 秒到点直接判空、迟到结果丢弃，首次只剩先跑的
     * 几个源。未开始/开始未满 60 秒就顺延复查，总封顶 4 分钟防真僵尸
     * 永久挂着「还在搜」。
     */
    private void scheduleHardDeadline(SearchTask task, long delayMs) {
        if (searchScheduler == null || searchScheduler.isShutdown()) return;
        if (task.submitMs == 0) task.submitMs = System.currentTimeMillis();
        try {
            searchScheduler.schedule(() -> main.post(() -> {
                if (task.gen != searchGen || task.done) return;
                long now = System.currentTimeMillis();
                long started = task.execStartMs;
                boolean ranFull = started > 0 && now - started >= SITE_HARD_MS;
                boolean totalCap = now - task.submitMs >= 240_000;
                if (!ranFull && !totalCap) {
                    long next = started == 0 ? 5_000
                            : Math.max(1_000, SITE_HARD_MS - (now - started));
                    scheduleHardDeadline(task, next);
                    return;
                }
                if (markFinished(task)) {
                    publishResult(task, new ArrayList<>());
                    startNextTask(task.gen);
                    finishIfDone(task.gen);
                }
            }), delayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {}
    }

    private boolean markFinished(SearchTask task) {
        if (task.done) return false;
        task.done = true;
        runningTasks.remove(task);
        if (task.vm != null && task.observer != null) {
            try { task.vm.detailFallbackSearchResult.removeObserver(task.observer); }
            catch (Throwable ignored) {}
        }
        return pendingKeys.remove(task.key);
    }

    private void onTaskResult(SearchTask task, AbsXml data) {
        if (task.gen != searchGen || task.done) return; // 迟到回包丢弃
        List<ResultItem> items = new ArrayList<>();
        if (data != null && data.movie != null && data.movie.videoList != null) {
            Set<String> seen = new HashSet<>();
            for (Movie.Video v : data.movie.videoList) {
                if (v == null || TextUtils.isEmpty(v.id) || !seen.add(v.id)) continue;
                items.add(new ResultItem(v, task.key, task.name));
            }
        }
        if (!markFinished(task)) return;
        publishResult(task, items);
        startNextTask(task.gen);
        finishIfDone(task.gen);
    }

    private void publishResult(SearchTask task, List<ResultItem> items) {
        resultOrder.put(task.key, orderCounter++);
        resultsBySource.put(task.key, items);
        if (!items.isEmpty()) {
            boolean exists = false;
            for (Tab t : tabs) if (t.key.equals(task.key)) exists = true;
            if (!exists) {
                Tab tab = new Tab(task.key, task.name);
                tab.count = items.size();
                tabs.add(tab);
                railAdapter.notifyItemInserted(tabs.size() - 1);
            }
        }
        // 全部聚合按返回先后追加（publish 本就是返回序，不再每源全量重排重建）
        aggregated.addAll(items);
        Tab all = tabs.get(0);
        all.count = aggregated.size();
        all.loading = searching && !pendingKeys.isEmpty();
        // 结果到达绝不抢焦回「全部」：用户在键盘/顶栏/来源栏/海报哪儿就留哪儿。
        // 「全部」行原地更新计数不重绑，焦点在该行也不会被重绑踢走。
        refreshRailRow(0);
        if (ALL_SOURCE.equals(selectedTabKey)) {
            // 新站源结果按返回先后追加在聚合末尾，只插入新行不整表刷，焦点不丢
            posterAdapter.appendItems(items);
        } else if (task.key.equals(selectedTabKey)) {
            posterAdapter.setItems(items);
        }
        updateResultStatus();
    }

    private void finishIfDone(int gen) {
        if (gen != searchGen || !pendingKeys.isEmpty()) return;
        searching = false;
        if (!tabs.isEmpty()) {
            tabs.get(0).loading = false;
            refreshRailRow(0);
        }
        // 13：搜完同样不全局取消（会误伤详情换源），迟到回包按 gen 丢弃
        updateResultStatus();
        // 搜完不抢焦、不擅自切回「全部」：焦点与当前来源保持用户所在处。
        // 空闲后再预热剩余源，为下一次搜索备着（搜索中不抢锁）。
        scheduleWarm(6_000);
    }

    /** 来源行原地刷新（已挂载直接改文字/底色，不重绑丢焦；未挂载才 notify）。 */
    private void refreshRailRow(int index) {
        if (index < 0 || index >= tabs.size()) return;
        RecyclerView.ViewHolder h = railList == null ? null
                : railList.findViewHolderForAdapterPosition(index);
        if (h instanceof RailAdapter.Holder) {
            railAdapter.bindRow((RailAdapter.Holder) h, index);
        } else {
            railAdapter.notifyItemChanged(index);
        }
    }

    private void updateResultStatus() {
        int doneSources = 0;
        for (List<ResultItem> l : resultsBySource.values()) if (!l.isEmpty()) doneSources++;
        if (searching) {
            statusTv.setText("正在搜索「" + keyword + "」：已出 " + aggregated.size()
                    + " 条（" + doneSources + " 个站源有结果），还在搜…");
        } else {
            statusTv.setText(aggregated.isEmpty()
                    ? "没搜到「" + keyword + "」，换个关键词或去「指定搜索源」看看。"
                    : "「" + keyword + "」共 " + aggregated.size() + " 条，"
                            + doneSources + " 个站源有结果，左栏切换站源。");
        }
        if (posterAdapter.getItemCount() == 0) {
            emptyTv.setText(searching ? "正在搜索「" + keyword + "」…"
                    : "未找到相关视频");
            emptyTv.setVisibility(View.VISIBLE);
        } else {
            emptyTv.setVisibility(View.GONE);
        }
    }

    private void selectTab(int index) {
        if (index < 0 || index >= tabs.size()) return;
        String oldKey = selectedTabKey;
        selectedTabKey = tabs.get(index).key;
        for (int i = 0; i < tabs.size(); i++) {
            if (tabs.get(i).key.equals(oldKey) || i == index) refreshRailRow(i);
        }
        List<ResultItem> items = ALL_SOURCE.equals(selectedTabKey)
                ? aggregated
                : resultsBySource.containsKey(selectedTabKey)
                        ? resultsBySource.get(selectedTabKey) : new ArrayList<>();
        posterAdapter.setItems(items);
        lastPosterPos = -1;
        lastPosterKey = "";
        updateResultStatus();
    }

    private int selectedTabIndex() {
        for (int i = 0; i < tabs.size(); i++) {
            if (tabs.get(i).key.equals(selectedTabKey)) return i;
        }
        return 0;
    }

    private void openResult(ResultItem item, int pos) {
        Movie.Video v = item.video;
        if (Ui.isFolder(v)) {
            lastPosterPos = pos;
            lastPosterKey = item.sourceKey + "|" + v.id;
            Intent fit = new Intent(this, FolderActivity.class);
            fit.putExtra("sourceKey", item.sourceKey);
            fit.putExtra("vodId", v.id);
            fit.putExtra("name", v.name);
            startActivity(fit);
            return;
        }
        if (Ui.isActionItem(v, item.sourceKey)) {
            lastPosterPos = pos;
            lastPosterKey = item.sourceKey + "|" + v.id;
            Ui.handleAction(this, v, item.sourceKey,
                    () -> { if (!TextUtils.isEmpty(keyword)) doSearch(keyword); }, resultGrid);
            return;
        }
        lastPosterPos = pos;
        lastPosterKey = item.sourceKey + "|" + v.id;
        // 没停留够就点：预取与进页加载共用同一请求单飞，不重复拉
        TmdbPrefetch.warm(this, item.sourceKey, v);
        android.content.Intent detail =
                Ui.detailIntent(this, item.sourceKey, v.id, v.name, v.pic);
        detail.putExtra("keyword", keyword == null ? "" : keyword);
        // 种子带年份/简介：首帧就有资料，不等详情回来才补
        detail.putExtra("year", v.year > 0 ? String.valueOf(v.year)
                : v.yearText == null ? "" : v.yearText);
        detail.putExtra("desc", v.des == null ? "" : Ui.stripTags(v.des));
        startActivity(detail);
    }

    // ------------------------------------------------------------ 指定搜索源
    private void openFilter() {
        filterSources = new ArrayList<>();
        try {
            for (SourceBean bean : ApiConfig.get().getSourceBeanList()) {
                if (bean.getHide() != 1) filterSources.add(bean);
            }
        } catch (Throwable ignored) {}
        refreshFilterOnly();
        filterAdapter.notifyDataSetChanged();
        filterOverlay.setVisibility(View.VISIBLE);
        filterAllBtn.requestFocus();
    }

    private void closeFilter() {
        filterOverlay.setVisibility(View.GONE);
        refreshScope();
        filterBtn.requestFocus();
    }

    private void refreshFilterOnly() {
        boolean only = Hawk.get(ONLY_DEFAULT_KEY, false);
        SourceBean home = ApiConfig.get().getHomeSourceBean();
        String homeName = home == null || TextUtils.isEmpty(home.getName())
                ? "默认源" : home.getName();
        filterOnlyBtn.setText(only ? "只搜默认源：开（" + homeName + "）" : "只搜默认源：关");
        filterOnlyBtn.setTextColor(Ui.capsuleTextColor(only ? Ui.PINK : Ui.TEXT));
    }

    private void setAllBlocked(boolean blocked) {
        List<String> keys = new ArrayList<>();
        if (blocked) {
            try {
                for (SourceBean bean : ApiConfig.get().getSourceBeanList()) {
                    if (bean.getHide() != 1) keys.add(bean.getKey());
                }
            } catch (Throwable ignored) {}
        }
        Hawk.put(BLOCKED_KEY, new ArrayList<>(keys));
        // 缓存必须同步更新：旧版只写 Hawk 不更新 blockedCache，
        // 列表重绑与下一次搜索读的都是旧缓存，全选/全不选等于假接通。
        blockedCache = new HashSet<>(keys);
        filterAdapter.notifyDataSetChanged();
        refreshScope();
    }

    // ------------------------------------------------------------ 焦点链
    private int focusedAdapterPos(RecyclerView rv, View focused) {
        View v = focused;
        while (v != null && v.getParent() != rv) {
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        if (v == null) return -1;
        return rv.getChildAdapterPosition(v);
    }

    private int[] keyPos(View f) {
        for (int r = 0; r < keyBtns.size(); r++) {
            int c = keyBtns.get(r).indexOf(f);
            if (c >= 0) return new int[]{r, c};
        }
        return null;
    }

    private int colStart(int row, int idx) {
        int acc = 0;
        for (int i = 0; i < idx; i++) acc += KEY_ROWS[row][i].span;
        return acc;
    }

    private Button keyAtCol(int row, int col) {
        int acc = 0;
        for (int i = 0; i < KEY_ROWS[row].length; i++) {
            if (col < acc + KEY_ROWS[row][i].span) return keyBtns.get(row).get(i);
            acc += KEY_ROWS[row][i].span;
        }
        return keyBtns.get(row).get(keyBtns.get(row).size() - 1);
    }

    /** 控件在屏幕上的纵向中心，同高左右互跳按这个对齐。 */
    private int centerY(View v) {
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return loc[1] + v.getHeight() / 2;
    }

    private int centerX(View v) {
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return loc[0] + v.getWidth() / 2;
    }

    /** 顶栏下键/键盘首行上键：按横向中心对位，不乱落。 */
    private void focusTopSameX(View from) {
        Button best = null; int bestDiff = Integer.MAX_VALUE;
        for (Button b : topBtns) {
            int diff = Math.abs(centerX(b) - centerX(from));
            if (diff < bestDiff) { bestDiff = diff; best = b; }
        }
        if (best != null) best.requestFocus();
    }

    private void focusKeySameX(View from) {
        if (keyBtns.isEmpty()) return;
        Button best = null; int bestDiff = Integer.MAX_VALUE;
        for (Button b : keyBtns.get(0)) {
            int diff = Math.abs(centerX(b) - centerX(from));
            if (diff < bestDiff) { bestDiff = diff; best = b; }
        }
        if (best != null) best.requestFocus(); else backToKeyboard();
    }

    private int topY(View v) {
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return loc[1];
    }

    /** from 的纵向中心到 child 纵向范围的间隙：中心落在范围内为 0（真同高）。 */
    private int spanGapY(View from, View child) {
        int y = centerY(from), top = topY(child), bottom = top + child.getHeight();
        return y < top ? top - y : y > bottom ? y - bottom : 0;
    }

    /** RecyclerView 里与 from 同高的可见项位置，没有返回 -1。
     *  纵距优先；同高并列（历史整行/海报整行纵距相等）再比横向距离，
     *  落横向最近的，不再永远落第一个可见项（子项顺序还不保证是下标序）。 */
    private int sameHeightPos(RecyclerView rv, View from) {
        if (rv == null || from == null) return -1;
        int y = centerY(from), x = centerX(from);
        int best = -1, bestDiff = Integer.MAX_VALUE, bestXDiff = Integer.MAX_VALUE;
        for (int i = 0; i < rv.getChildCount(); i++) {
            View child = rv.getChildAt(i);
            int pos = rv.getChildAdapterPosition(child);
            if (pos < 0) continue;
            int diff = Math.abs(centerY(child) - y);
            int xDiff = Math.abs(centerX(child) - x);
            if (diff < bestDiff || (diff == bestDiff && xDiff < bestXDiff)) {
                bestDiff = diff; bestXDiff = xDiff; best = pos;
            }
        }
        return best;
    }

    /** 海报墙落点：先按行顶归行（同行同顶，不拿单卡中心比，
     *  卡高不一时中心会把同行卡比出先后），选纵向离 from 最近的行
     *  （from 中心落行内间隙为 0），同行再比横向距离落最近一张。 */
    private int posterRowPos(RecyclerView rv, View from) {
        if (rv == null || from == null) return -1;
        int y = centerY(from), x = centerX(from);
        // 行顶 -> 行底（同行取最大底）
        Map<Integer, Integer> rowBottom = new LinkedHashMap<>();
        for (int i = 0; i < rv.getChildCount(); i++) {
            View child = rv.getChildAt(i);
            if (rv.getChildAdapterPosition(child) < 0) continue;
            int top = topY(child), bottom = top + child.getHeight();
            Integer old = rowBottom.get(top);
            if (old == null || bottom > old) rowBottom.put(top, bottom);
        }
        int bestTop = 0, bestGap = Integer.MAX_VALUE, bestCenterDiff = Integer.MAX_VALUE;
        boolean found = false;
        for (Map.Entry<Integer, Integer> row : rowBottom.entrySet()) {
            int top = row.getKey(), bottom = row.getValue();
            int gap = y < top ? top - y : y > bottom ? y - bottom : 0;
            int centerDiff = Math.abs((top + bottom) / 2 - y);
            if (!found || gap < bestGap
                    || (gap == bestGap && centerDiff < bestCenterDiff)) {
                found = true; bestTop = top; bestGap = gap; bestCenterDiff = centerDiff;
            }
        }
        if (!found) return -1;
        int best = -1, bestXDiff = Integer.MAX_VALUE;
        for (int i = 0; i < rv.getChildCount(); i++) {
            View child = rv.getChildAt(i);
            int pos = rv.getChildAdapterPosition(child);
            if (pos < 0 || topY(child) != bestTop) continue;
            int xDiff = Math.abs(centerX(child) - x);
            if (xDiff < bestXDiff || (xDiff == bestXDiff && (best < 0 || pos < best))) {
                bestXDiff = xDiff; best = pos;
            }
        }
        return best;
    }

    private View childAtPos(RecyclerView rv, int pos) {
        RecyclerView.ViewHolder vh = rv.findViewHolderForAdapterPosition(pos);
        return vh == null ? null : vh.itemView;
    }

    /** 来源栏左键回键盘：落与当前站源同高的最右键
     *  （如木偶同高「清空」、泡沫同高「7」、歇会同高「搜索」）。 */
    private void backToKeyboardSameHeight(View from) {
        if (from == null || keyBtns.isEmpty()) { backToKeyboard(); return; }
        int y = centerY(from);
        Button best = null;
        int bestDiff = Integer.MAX_VALUE;
        for (List<Button> row : keyBtns) {
            if (row.isEmpty()) continue;
            Button edge = row.get(row.size() - 1);
            int diff = Math.abs(centerY(edge) - y);
            if (diff < bestDiff) { bestDiff = diff; best = edge; }
        }
        if (best != null) best.requestFocus();
        else backToKeyboard();
    }

    /** 键盘最右列右键：进来源栏落与当前键同高的站源；
     *  热搜页进历史/热搜落同高最近的一边。 */
    private void exitKeyboardRight(View from) {
        if (suggestOverlay.getVisibility() == View.VISIBLE && !suggestions.isEmpty()) {
            int same = sameHeightPos(suggestList, from);
            Ui.focusGridItem(suggestList, same >= 0 ? same : 0);
        } else if (resultsView.getVisibility() == View.VISIBLE && !tabs.isEmpty()) {
            int target = selectedTabIndex();
            int same = sameHeightPos(railList, from);
            if (same >= 0) target = same;
            Ui.focusGridItem(railList, target);
        } else if (!history.isEmpty() || hotAdapter.getItemCount() > 0) {
            // 历史/热搜右键落同高最近：两边各找同高候选（热搜网格按行顶归行），
            // 再比纵向间隙（中心落候选范围内为 0），近者胜；间隙并列比横向距离。
            // 旧版只要有历史就永远进历史，下排键右键也跳回顶部历史行。
            int histPos = history.isEmpty() ? -1 : sameHeightPos(historyList, from);
            int hotPos = hotAdapter.getItemCount() == 0 ? -1
                    : hotCols() > 1 ? posterRowPos(hotGrid, from)
                    : sameHeightPos(hotGrid, from);
            boolean toHot;
            if (histPos < 0 && hotPos < 0) {
                toHot = history.isEmpty(); // 两边都无可见项，保持旧落点
            } else if (histPos < 0) {
                toHot = true;
            } else if (hotPos < 0) {
                toHot = false;
            } else {
                View histChild = childAtPos(historyList, histPos);
                View hotChild = childAtPos(hotGrid, hotPos);
                int histGap = histChild == null ? Integer.MAX_VALUE
                        : spanGapY(from, histChild);
                int hotGap = hotChild == null ? Integer.MAX_VALUE
                        : spanGapY(from, hotChild);
                if (hotGap != histGap) {
                    toHot = hotGap < histGap;
                } else {
                    int x = centerX(from);
                    int histX = histChild == null ? Integer.MAX_VALUE
                            : Math.abs(centerX(histChild) - x);
                    int hotX = hotChild == null ? Integer.MAX_VALUE
                            : Math.abs(centerX(hotChild) - x);
                    toHot = hotX < histX;
                }
            }
            if (toHot) Ui.focusGridItem(hotGrid, hotPos >= 0 ? hotPos : 0);
            else Ui.focusGridItem(historyList, histPos >= 0 ? histPos : 0);
        } else if (!hotCatBtns.isEmpty()) {
            hotCatBtns.get(Math.min(hotCat - 1, hotCatBtns.size() - 1)).requestFocus();
        }
    }

    private void backToKeyboard() {
        if (lastKeyBtn != null) lastKeyBtn.requestFocus();
        else if (!keyBtns.isEmpty()) keyBtns.get(0).get(0).requestFocus();
    }

    /** 焦点丢失恢复：上次焦点还显示着就回它；否则按当前面板落点
     *  （筛选面板→全选，结果页→原海报，其余→键盘原键）。 */
    private void restoreLostFocus() {
        if (lastFocusView != null && lastFocusView.isShown()
                && lastFocusView.isAttachedToWindow()
                && lastFocusView.requestFocus()) {
            return;
        }
        if (filterOverlay != null
                && filterOverlay.getVisibility() == View.VISIBLE
                && filterAllBtn != null) {
            filterAllBtn.requestFocus();
        } else if (resultsView != null
                && resultsView.getVisibility() == View.VISIBLE
                && lastPosterPos >= 0 && posterAdapter != null
                && posterAdapter.getItemCount() > 0) {
            Ui.focusGridItem(resultGrid,
                    Math.min(lastPosterPos, posterAdapter.getItemCount() - 1));
        } else {
            backToKeyboard();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            userKeySeq++;
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_BACK) {
                if (filterOverlay.getVisibility() == View.VISIBLE) {
                    closeFilter();
                    return true;
                }
                View f = getCurrentFocus();
                if (suggestOverlay.getVisibility() == View.VISIBLE
                        && f != null && focusedAdapterPos(suggestList, f) >= 0) {
                    hideSuggest();
                    backToKeyboard();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            View f = getCurrentFocus();
            if (f == null) {
                // 焦点被列表刷新回收丢了：方向/确认键先恢复焦点，
                // 旧版直接交系统，焦点不回来、遥控器按什么都没反应。
                if (code == KeyEvent.KEYCODE_DPAD_UP
                        || code == KeyEvent.KEYCODE_DPAD_DOWN
                        || code == KeyEvent.KEYCODE_DPAD_LEFT
                        || code == KeyEvent.KEYCODE_DPAD_RIGHT
                        || code == KeyEvent.KEYCODE_DPAD_CENTER
                        || code == KeyEvent.KEYCODE_ENTER
                        || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    restoreLostFocus();
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            lastFocusView = f;

            if (filterOverlay.getVisibility() == View.VISIBLE) {
                return handleFilterKeys(event, code, f);
            }

            int[] kp = keyPos(f);
            if (kp != null) {
                int row = kp[0], col = kp[1];
                int colPos = colStart(row, col);
                boolean rightEdge = colPos + KEY_ROWS[row][col].span >= 7;
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        if (col > 0) keyBtns.get(row).get(col - 1).requestFocus();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        if (rightEdge) exitKeyboardRight(f);
                        else keyBtns.get(row).get(col + 1).requestFocus();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                        if (row == 0) focusTopSameX(f);
                        else keyAtCol(row - 1, colPos).requestFocus();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        if (row < keyBtns.size() - 1) keyAtCol(row + 1, colPos).requestFocus();
                        return true;
                }
                return super.dispatchKeyEvent(event);
            }
            int topIdx = topBtns.indexOf(f);
            if (topIdx >= 0) {
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        if (topIdx > 0) topBtns.get(topIdx - 1).requestFocus();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        if (topIdx < topBtns.size() - 1) {
                            topBtns.get(topIdx + 1).requestFocus();
                        }
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        focusKeySameX(f);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                        return true;
                }
                return super.dispatchKeyEvent(event);
            }
            int suggestPos = focusedAdapterPos(suggestList, f);
            if (suggestPos >= 0) {
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        backToKeyboardSameHeight(f);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                        if (suggestPos > 0) Ui.focusGridItem(suggestList, suggestPos - 1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        if (suggestPos < suggestions.size() - 1) {
                            Ui.focusGridItem(suggestList, suggestPos + 1);
                        }
                        return true;
                }
                return super.dispatchKeyEvent(event);
            }
            int railPos = focusedAdapterPos(railList, f);
            if (railPos >= 0 && resultsView.getVisibility() == View.VISIBLE) {
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        backToKeyboardSameHeight(f);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        // 滑过切换的防抖未到点就右进海报：先把当前来源切过去，
                        // 海报墙与来源栏不脱节；落点与来源同高（照既定规则）。
                        main.removeCallbacks(railSelectRunnable);
                        railPendingPos = -1;
                        if (railPos >= 0 && railPos < tabs.size()
                                && !tabs.get(railPos).key.equals(selectedTabKey)) {
                            selectTab(railPos);
                        }
                        if (posterAdapter.getItemCount() > 0) {
                            // 海报网格按行顶归行找最近行、同行比横距；
                            // 列表视图单列仍按同高中心。
                            int same = resultCols() > 1
                                    ? posterRowPos(resultGrid, f)
                                    : sameHeightPos(resultGrid, f);
                            Ui.focusGridItem(resultGrid, same >= 0 ? same : 0);
                        }
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                        if (railPos > 0) Ui.focusGridItem(railList, railPos - 1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        if (railPos < tabs.size() - 1) Ui.focusGridItem(railList, railPos + 1);
                        return true;
                }
                return super.dispatchKeyEvent(event);
            }
            int posterPos = focusedAdapterPos(resultGrid, f);
            if (posterPos >= 0 && resultsView.getVisibility() == View.VISIBLE) {
                if (Ui.moveGridFocus(resultGrid, resultCols(), posterAdapter.getItemCount(),
                        posterPos, code, null,
                        () -> {
                            int same = sameHeightPos(railList, f);
                            Ui.focusGridItem(railList,
                                    same >= 0 ? same : selectedTabIndex());
                        }, null)) {
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            int histPos = focusedAdapterPos(historyList, f);
            if (histPos >= 0) {
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        if (histPos == 0) backToKeyboardSameHeight(f);
                        else Ui.focusGridItem(historyList, histPos - 1);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        if (histPos < historyAdapter.getItemCount() - 1) {
                            Ui.focusGridItem(historyList, histPos + 1);
                        }
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        if (!hotCatBtns.isEmpty()) {
                            hotCatBtns.get(Math.min(hotCat - 1, hotCatBtns.size() - 1))
                                    .requestFocus();
                        }
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                        return true;
                }
                return super.dispatchKeyEvent(event);
            }
            int catIdx = hotCatBtns.indexOf(f);
            if (catIdx >= 0) {
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        if (catIdx == 0) backToKeyboardSameHeight(f);
                        else hotCatBtns.get(catIdx - 1).requestFocus();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        if (catIdx < hotCatBtns.size() - 1) {
                            hotCatBtns.get(catIdx + 1).requestFocus();
                        } else if (hotGroupRow.getChildCount() > 0) {
                            hotGroupRow.getChildAt(0).requestFocus();
                        }
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                        if (!history.isEmpty()) Ui.focusGridItem(historyList, 0);
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        if (hotGroupRow.getChildCount() > 0) {
                            hotGroupRow.getChildAt(0).requestFocus();
                        } else if (hotAdapter.getItemCount() > 0) {
                            Ui.focusGridItem(hotGrid, 0);
                        }
                        return true;
                }
                return super.dispatchKeyEvent(event);
            }
            int groupIdx = -1;
            for (int i = 0; i < hotGroupRow.getChildCount(); i++) {
                if (hotGroupRow.getChildAt(i) == f) groupIdx = i;
            }
            if (groupIdx >= 0) {
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_LEFT:
                        if (groupIdx == 0) backToKeyboardSameHeight(f);
                        else hotGroupRow.getChildAt(groupIdx - 1).requestFocus();
                        return true;
                    case KeyEvent.KEYCODE_DPAD_RIGHT:
                        if (groupIdx < hotGroupRow.getChildCount() - 1) {
                            hotGroupRow.getChildAt(groupIdx + 1).requestFocus();
                        }
                        return true;
                    case KeyEvent.KEYCODE_DPAD_UP:
                        if (!hotCatBtns.isEmpty()) {
                            hotCatBtns.get(Math.min(hotCat - 1, hotCatBtns.size() - 1))
                                    .requestFocus();
                        }
                        return true;
                    case KeyEvent.KEYCODE_DPAD_DOWN:
                        if (hotAdapter.getItemCount() > 0) Ui.focusGridItem(hotGrid, 0);
                        return true;
                }
                return super.dispatchKeyEvent(event);
            }
            int hotPos = focusedAdapterPos(hotGrid, f);
            if (hotPos >= 0) {
                if (Ui.moveGridFocus(hotGrid, hotCols(), hotAdapter.getItemCount(), hotPos, code,
                        () -> {
                            if (hotGroupRow.getChildCount() > 0) {
                                hotGroupRow.getChildAt(0).requestFocus();
                            } else if (!hotCatBtns.isEmpty()) {
                                hotCatBtns.get(0).requestFocus();
                            }
                        },
                        () -> backToKeyboardSameHeight(f), null)) {
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private boolean handleFilterKeys(KeyEvent event, int code, View f) {
        if (f == filterAllBtn || f == filterNoneBtn || f == filterOnlyBtn) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    if (f == filterNoneBtn) filterAllBtn.requestFocus();
                    else if (f == filterOnlyBtn) filterNoneBtn.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    if (f == filterAllBtn) filterNoneBtn.requestFocus();
                    else if (f == filterNoneBtn) filterOnlyBtn.requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (filterAdapter.getItemCount() > 0) Ui.focusGridItem(filterList, 0);
                    return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    return true;
            }
            return super.dispatchKeyEvent(event);
        }
        int pos = focusedAdapterPos(filterList, f);
        if (pos >= 0) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                    if (pos == 0) filterAllBtn.requestFocus();
                    else Ui.focusGridItem(filterList, pos - 1);
                    return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (pos < filterAdapter.getItemCount() - 1) {
                        Ui.focusGridItem(filterList, pos + 1);
                    }
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    return true;
            }
        }
        if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
            return true; // 面板开着时方向键不逃到下面
        }
        return super.dispatchKeyEvent(event);
    }

    // ------------------------------------------------------------ 适配器
    private class SuggestAdapter extends RecyclerView.Adapter<SuggestAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            Button btn;
            Holder(Button b) { super(b); btn = b; }
        }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            Button b = Ui.capsule(SearchActivity.this, "");
            b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(SearchActivity.this, 44));
            lp.bottomMargin = Ui.dp(SearchActivity.this, 4);
            b.setLayoutParams(lp);
            return new Holder(b);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            if (suggestions.isEmpty()) {
                h.btn.setText(suggestLoading ? "联想中…" : "");
                h.btn.setOnClickListener(null);
                return;
            }
            String word = suggestions.get(pos);
            h.btn.setText("搜  " + word);
            h.btn.setOnClickListener(v -> doSearch(word));
        }
        @Override public int getItemCount() {
            return suggestions.isEmpty() ? (suggestLoading ? 1 : 0) : suggestions.size();
        }
    }

    private class HistoryAdapter extends RecyclerView.Adapter<HistoryAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            Button btn;
            Holder(Button b) { super(b); btn = b; }
        }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            Button b = Ui.capsule(SearchActivity.this, "");
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setMaxWidth(Ui.dp(SearchActivity.this, 200));
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(SearchActivity.this, 38));
            lp.rightMargin = Ui.dp(SearchActivity.this, 8);
            b.setLayoutParams(lp);
            return new Holder(b);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            String word = history.get(pos);
            RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) h.btn.getLayoutParams();
            lp.rightMargin = Ui.dp(SearchActivity.this, pos == history.size() - 1 ? 0 : 8);
            h.btn.setLayoutParams(lp);
            h.btn.setText(word);
            h.btn.setOnClickListener(v -> doSearch(word));
            h.btn.setOnLongClickListener(v -> {
                ArrayList<String> list = new ArrayList<>(history);
                list.remove(word);
                Hawk.put(HawkConfig.SEARCH_HISTORY, list);
                refreshHistory();
                Toast.makeText(SearchActivity.this, "已删除「" + word + "」",
                        Toast.LENGTH_SHORT).show();
                if (!history.isEmpty()) Ui.focusGridItem(historyList, 0);
                else backToKeyboard();
                return true;
            });
        }
        @Override public int getItemCount() { return history.size(); }
    }

    private class HotAdapter extends RecyclerView.Adapter<HotAdapter.Holder> {
        private final List<HotItem> items = new ArrayList<>();
        void setItems(List<HotItem> list) {
            items.clear();
            if (list != null) items.addAll(list);
            notifyDataSetChanged();
        }
        class Holder extends RecyclerView.ViewHolder {
            ImageView img; TextView title; TextView note;
            Holder(View root, ImageView i, TextView t, TextView n) {
                super(root); img = i; title = t; note = n;
            }
        }
        @Override public int getItemViewType(int pos) { return trendingViewMode; }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            if (vt == 1) return new Holder(makeListCard(84, 112), lastImg, lastTitle, lastNote);
            if (vt == 2) return new Holder(makeListCard(48, 64), lastImg, lastTitle, lastNote);
            if (vt == 3) return new Holder(makeTitleCard(), lastImg, lastTitle, lastNote);
            return new Holder(makePosterCard(196), lastImg, lastTitle, lastNote);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            HotItem item = items.get(pos);
            h.title.setText(item.title);
            String note = TextUtils.isEmpty(item.pv) ? item.comment
                    : TextUtils.isEmpty(item.comment) ? item.pv
                    : item.pv + " · " + item.comment;
            h.note.setText(TextUtils.isEmpty(note) ? " " : note);
            loadPoster(h.img, item.cover, 150, 196);
            h.itemView.setOnClickListener(v -> doSearch(item.title));
        }
        @Override public int getItemCount() { return items.size(); }
    }

    private class RailAdapter extends RecyclerView.Adapter<RailAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            LinearLayout row; View bar; TextView name; TextView count;
            android.graphics.drawable.Drawable bgSelected, bgNormal;
            Holder(LinearLayout r, View b, TextView n, TextView c) {
                super(r); row = r; bar = b; name = n; count = c;
                bgSelected = railBg(true);
                bgNormal = railBg(false);
            }
        }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            LinearLayout row = new LinearLayout(SearchActivity.this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setFocusable(true);
            row.setFocusableInTouchMode(true);
            row.setElevation(0);
            row.setBackground(railBg());
            // 来源行定高：计数没到/为空时行高也不变，结果陆续回来
            // 整栏不上下跳（旧版 WRAP_CONTENT+计数 GONE，计数一出
            // 行就长高、下面所有来源行被顶下去）。
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(SearchActivity.this, 68));
            lp.bottomMargin = Ui.dp(SearchActivity.this, 4);
            row.setLayoutParams(lp);
            View bar = new View(SearchActivity.this);
            bar.setBackgroundColor(Color.TRANSPARENT);
            row.addView(bar, new LinearLayout.LayoutParams(Ui.dp(SearchActivity.this, 3),
                    ViewGroup.LayoutParams.MATCH_PARENT));
            LinearLayout texts = new LinearLayout(SearchActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setDuplicateParentStateEnabled(true);
            texts.setGravity(Gravity.CENTER_VERTICAL);
            texts.setPadding(Ui.dp(SearchActivity.this, 11), Ui.dp(SearchActivity.this, 6),
                    Ui.dp(SearchActivity.this, 8), Ui.dp(SearchActivity.this, 6));
            TextView name = Ui.text(SearchActivity.this, "", 15, Ui.TEXT);
            name.setDuplicateParentStateEnabled(true);
            name.setTextColor(Ui.capsuleTextColor(Ui.TEXT));
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(name);
            TextView count = Ui.text(SearchActivity.this, "", 12, Ui.MUTED);
            count.setDuplicateParentStateEnabled(true);
            count.setTextColor(Ui.capsuleTextColor(Ui.MUTED));
            count.setSingleLine(true);
            texts.addView(count);
            row.addView(texts, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            return new Holder(row, bar, name, count);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            bindRow(h, pos);
        }
        void bindRow(Holder h, int pos) {
            Tab tab = tabs.get(pos);
            boolean selected = tab.key.equals(selectedTabKey);
            h.name.setText(tab.name);
            h.name.setTypeface(selected || ALL_SOURCE.equals(tab.key)
                    ? android.graphics.Typeface.DEFAULT_BOLD
                    : android.graphics.Typeface.DEFAULT);
            // 计数占位常驻：没计数时留一个空格占住第二行，
            // 不 GONE，行高/文字位置不随计数到达跳动。
            h.count.setText(tab.loading ? "搜索中…"
                    : tab.count > 0 ? tab.count + " 个结果" : " ");
            h.count.setVisibility(View.VISIBLE);
            h.bar.setBackgroundColor(selected ? Color.WHITE : Color.TRANSPARENT);
            h.row.setBackground(selected ? h.bgSelected : h.bgNormal);
            h.itemView.setOnClickListener(v -> {
                int p = h.getBindingAdapterPosition();
                if (p >= 0) selectTab(p);
            });
            // 来源栏滑过即切换（140ms 防抖防快速滑过连刷海报墙），不用确认键
            h.itemView.setOnFocusChangeListener((v, focused) -> {
                if (!focused) return;
                int p = h.getBindingAdapterPosition();
                if (p < 0 || p >= tabs.size()) return;
                if (tabs.get(p).key.equals(selectedTabKey)) return;
                railPendingPos = p;
                main.removeCallbacks(railSelectRunnable);
                main.postDelayed(railSelectRunnable, 140);
            });
        }
        @Override public int getItemCount() { return tabs.size(); }
    }

    private android.graphics.drawable.StateListDrawable railBg() { return railBg(false); }

    private android.graphics.drawable.StateListDrawable railBg(boolean selected) {
        android.graphics.drawable.StateListDrawable s =
                new android.graphics.drawable.StateListDrawable();
        GradientDrawable focused = Ui.focusDrawable();
        focused.setColor(Ui.focusColor());
        focused.setCornerRadius(Ui.dp(this, 10));
        s.addState(new int[]{android.R.attr.state_focused}, focused);
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(selected ? Color.argb(36, 255, 255, 255) : Color.TRANSPARENT);
        normal.setCornerRadius(Ui.dp(this, 10));
        s.addState(new int[]{}, normal);
        return s;
    }

    private class PosterAdapter extends RecyclerView.Adapter<PosterAdapter.Holder> {
        final List<ResultItem> items = new ArrayList<>();
        void setItems(List<ResultItem> list) {
            items.clear();
            if (list != null) items.addAll(list);
            notifyDataSetChanged();
        }
        void appendItems(List<ResultItem> list) {
            if (list == null || list.isEmpty()) return;
            int start = items.size();
            items.addAll(list);
            notifyItemRangeInserted(start, list.size());
        }
        class Holder extends RecyclerView.ViewHolder {
            ImageView img; TextView title; TextView note;
            Holder(View root, ImageView i, TextView t, TextView n) {
                super(root); img = i; title = t; note = n;
            }
        }
        @Override public int getItemViewType(int pos) { return resultViewMode; }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            if (vt == 1) return new Holder(makeListCard(84, 112), lastImg, lastTitle, lastNote);
            return new Holder(makePosterCard(196), lastImg, lastTitle, lastNote);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            ResultItem item = items.get(pos);
            Movie.Video v = item.video;
            h.title.setText(v.name == null ? "" : v.name);
            String note = v.note == null ? "" : Ui.stripTags(v.note);
            String year = v.year > 0 ? String.valueOf(v.year)
                    : TextUtils.isEmpty(v.yearText) ? "" : v.yearText;
            StringBuilder sb = new StringBuilder(item.sourceName);
            if (!year.isEmpty()) sb.append(" · ").append(year);
            if (!note.isEmpty()) sb.append(" · ").append(note);
            h.note.setText(sb.length() == 0 ? " " : sb.toString());
            loadPoster(h.img, v.pic, 150, 196);
            h.itemView.setOnClickListener(view -> {
                int p = h.getBindingAdapterPosition();
                if (p >= 0 && p < items.size()) openResult(items.get(p), p);
            });
            h.itemView.setOnFocusChangeListener((view, focused) -> {
                if (!focused) return;
                int p = h.getBindingAdapterPosition();
                if (p >= 0 && p < items.size()) {
                    lastPosterPos = p;
                    lastPosterKey = items.get(p).sourceKey + "|" + items.get(p).video.id;
                    // 焦点停留预取样式二整套资料，点进去直接加载完
                    ResultItem focusedItem = items.get(p);
                    if (prefetchRunnable != null)
                        main.removeCallbacks(prefetchRunnable);
                    prefetchRunnable = () ->
                            TmdbPrefetch.warm(SearchActivity.this,
                                    focusedItem.sourceKey, focusedItem.video);
                    main.postDelayed(prefetchRunnable, Ui.lite32() ? 800 : 350);
                }
            });
        }
        @Override public int getItemCount() { return items.size(); }
    }

    private class FilterAdapter extends RecyclerView.Adapter<FilterAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            Button btn;
            Holder(Button b) { super(b); btn = b; }
        }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            Button b = Ui.capsule(SearchActivity.this, "");
            b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(SearchActivity.this, 46));
            lp.bottomMargin = Ui.dp(SearchActivity.this, 5);
            b.setLayoutParams(lp);
            return new Holder(b);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            SourceBean bean = filterSources.get(pos);
            boolean blocked = blockedSources().contains(bean.getKey());
            String name = TextUtils.isEmpty(bean.getName()) ? bean.getKey() : bean.getName();
            h.btn.setText((blocked ? "○ 不搜  " : "● 搜  ") + name
                    + (bean.isSearchable() ? "" : "（不可搜索）"));
            h.btn.setTextColor(Ui.capsuleTextColor(blocked ? Ui.MUTED : Ui.TEXT));
            h.btn.setOnClickListener(v -> {
                Set<String> set = blockedSources();
                if (!set.remove(bean.getKey())) set.add(bean.getKey());
                Hawk.put(BLOCKED_KEY, new ArrayList<>(set));
                notifyItemChanged(pos);
            });
        }
        @Override public int getItemCount() { return filterSources.size(); }
    }

    // 海报卡共用（图+标题+备注，白框只圈图）；makePosterCard 把子控件暂存下面三字段
    private ImageView lastImg;
    private TextView lastTitle;
    private TextView lastNote;

    private LinearLayout makePosterCard(int imgHeightDp) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setElevation(0);
        int m = Ui.dp(this, 6);
        RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(m, m, m, m);
        card.setLayoutParams(lp);
        FrameLayout frame = new FrameLayout(this);
        frame.setDuplicateParentStateEnabled(true);
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setBackgroundColor(Ui.PANEL);
        int imgH = Ui.dp(this, imgHeightDp);
        frame.addView(img, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, imgH));
        View ring = new View(this);
        ring.setBackground(Ui.posterFrame(this));
        ring.setDuplicateParentStateEnabled(true);
        frame.addView(ring, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, imgH));
        card.addView(frame);
        // 标题离图、备注离标题都留间距，不贴图不贴行
        TextView title = Ui.text(this, "", 14, Ui.TEXT);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = Ui.dp(this, 8);
        card.addView(title, titleLp);
        TextView note = Ui.text(this, "", 12, Ui.MUTED);
        note.setSingleLine(true);
        note.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteLp.topMargin = Ui.dp(this, 3);
        card.addView(note, noteLp);
        lastImg = img;
        lastTitle = title;
        lastNote = note;
        return card;
    }

    /** 列表行卡（结果列表/热搜列表/紧凑）：左图右标题备注，白框只圈图。 */
    private LinearLayout makeListCard(int imgWDp, int imgHDp) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setElevation(0);
        int m = Ui.dp(this, 6);
        RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(m, m, m, m);
        card.setLayoutParams(lp);
        FrameLayout frame = new FrameLayout(this);
        frame.setDuplicateParentStateEnabled(true);
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setBackgroundColor(Ui.PANEL);
        frame.addView(img, new FrameLayout.LayoutParams(
                Ui.dp(this, imgWDp), Ui.dp(this, imgHDp)));
        View ring = new View(this);
        ring.setBackground(Ui.posterFrame(this));
        ring.setDuplicateParentStateEnabled(true);
        frame.addView(ring, new FrameLayout.LayoutParams(
                Ui.dp(this, imgWDp), Ui.dp(this, imgHDp)));
        card.addView(frame);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        // 列表文字右边留距：标题/备注不贴卡片右边缘被裁
        texts.setPadding(Ui.dp(this, 14), 0, Ui.dp(this, 12), 0);
        TextView title = Ui.text(this, "", 16, Ui.TEXT);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(title);
        TextView note = Ui.text(this, "", 13, Ui.MUTED);
        note.setSingleLine(true);
        note.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteLp.topMargin = Ui.dp(this, 4);
        texts.addView(note, noteLp);
        card.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        lastImg = img;
        lastTitle = title;
        lastNote = note;
        return card;
    }

    /** 热搜仅标题行：胶囊行，焦点白底深字。 */
    private LinearLayout makeTitleCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setElevation(0);
        card.setBackground(Ui.capsuleBg(this));
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 16), Ui.dp(this, 10));
        int m = Ui.dp(this, 6);
        RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(m, m, m, m);
        card.setLayoutParams(lp);
        card.setDuplicateParentStateEnabled(true);
        ImageView img = new ImageView(this);
        img.setVisibility(View.GONE);
        card.addView(img, new LinearLayout.LayoutParams(0, 0));
        TextView title = Ui.text(this, "", 15, Ui.TEXT);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setDuplicateParentStateEnabled(true);
        title.setTextColor(Ui.capsuleTextColor(Ui.TEXT));
        card.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView note = Ui.text(this, "", 13, Ui.MUTED);
        note.setSingleLine(true);
        note.setDuplicateParentStateEnabled(true);
        note.setTextColor(Ui.capsuleTextColor(Ui.MUTED));
        card.addView(note);
        lastImg = img;
        lastTitle = title;
        lastNote = note;
        return card;
    }

    private void loadPoster(ImageView img, String pic, int wDp, int hDp) {
        Ui.loadPoster(this, img, pic, Ui.dp(this, wDp), Ui.dp(this, hDp));
    }

    // ------------------------------------------------------------ 轻量 HTTP（联想/热搜，照现版）
    private String urlEncode(String value) {
        try { return URLEncoder.encode(value, "UTF-8"); }
        catch (Exception e) { return value; }
    }

    private JSONObject httpGetJson(String url, Map<String, String> headers, String ua) {
        return httpGetJson(url, headers, ua, null, -1);
    }

    /** callSink 非空时登记在飞 Call 供取消；suggestGenCheck>=0 时
     *  代次已过期（用户又按键）直接放弃，不发请求。 */
    private JSONObject httpGetJson(String url, Map<String, String> headers, String ua,
                                   List<okhttp3.Call> callSink, int suggestGenCheck) {
        okhttp3.Call call = null;
        try {
            if (suggestGenCheck >= 0 && suggestGenCheck != suggestGen) return null;
            okhttp3.OkHttpClient client =
                    com.github.tvbox.osc.util.OkGoHelper.getDefaultClient();
            if (client == null) client = com.github.catvod.net.OkHttp.client();
            if (client == null) return null;
            client = client.newBuilder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build();
            okhttp3.Request.Builder rb = new okhttp3.Request.Builder().url(url)
                    .header("User-Agent",
                            ua == null ? "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36" : ua);
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    rb.header(e.getKey(), e.getValue());
                }
            }
            call = client.newCall(rb.build());
            if (callSink != null) {
                callSink.add(call);
                if (suggestGenCheck >= 0 && suggestGenCheck != suggestGen) {
                    call.cancel();
                    return null;
                }
            }
            try (okhttp3.Response resp = call.execute()) {
                if (resp.code() < 200 || resp.code() > 299 || resp.body() == null) return null;
                return new JSONObject(resp.body().string());
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (callSink != null && call != null) callSink.remove(call);
        }
    }

    private JSONObject httpPostJson(String url, String body,
                                    Map<String, String> headers,
                                    List<HttpURLConnection> connSink) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            if (connSink != null) connSink.add(conn);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36");
            conn.setRequestProperty("Content-Type", "application/json");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            OutputStreamWriter writer = new OutputStreamWriter(conn.getOutputStream());
            writer.write(body);
            writer.close();
            if (conn.getResponseCode() < 200 || conn.getResponseCode() > 299) return null;
            return new JSONObject(readAll(conn));
        } catch (Exception e) {
            return null;
        } finally {
            if (connSink != null && conn != null) connSink.remove(conn);
            if (conn != null) conn.disconnect();
        }
    }

    private String readAll(HttpURLConnection conn) throws Exception {
        java.io.InputStream in = conn.getInputStream();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }
}
