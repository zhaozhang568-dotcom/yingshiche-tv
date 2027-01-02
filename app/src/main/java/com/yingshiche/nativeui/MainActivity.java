package com.yingshiche.nativeui;

import android.content.Intent;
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
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.AbsSortXml;
import com.github.tvbox.osc.bean.AbsXml;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.MovieSort;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.util.ApiLinkCrypto;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.HistoryHelper;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.List;

/**
 * 原生首页：左上 logo + 顶部导航 + 分类行（站源在「精选」前边同行）+ 海报墙。
 * 焦点规则：开机落“首页”；数据加载不抢焦；进详情返回回原海报；列表两端连按不丢焦。
 */
public class MainActivity extends TvActivity {
    private static final int COLUMNS = 6;
    private final Handler main = new Handler(Looper.getMainLooper());
    // 首页根状态连按两次返回才退出：记第一次返回时刻，2 秒内第二次才 finish。
    private long lastHomeBackAt = 0L;
    private Button homeBtn;
    private final java.util.List<Button> navBtns = new ArrayList<>();
    private Button sourceBtn;
    private FrameLayout apiLogoBtn;
    private ImageView apiLogoImg;
    private TextView apiLogoFallback;
    private int logoGeneration = 0;
    private String cachedLogoUrl = "";
    private android.graphics.drawable.Drawable cachedLogoDrawable;
    private FrameLayout apiPanel;
    private RecyclerView apiList;
    private List<String[]> pickerApis = new ArrayList<>();
    private TextView status;
    private RecyclerView categoryList;
    private RecyclerView posterGrid;
    private CategoryAdapter categoryAdapter;
    private PosterAdapter posterAdapter;

    private SourceViewModel sortVm;
    private SourceViewModel listVm;
    // 观察者存字段供销毁摘除：方法引用每次新对象，旧版 observeForever
    // 后永不摘，关页后旧结果还回调（21 同类）
    private final androidx.lifecycle.Observer<com.github.tvbox.osc.bean.AbsSortXml>
            sortObserver = this::onSortResult;
    private final androidx.lifecycle.Observer<com.github.tvbox.osc.bean.AbsXml>
            listObserver = this::onListResult;
    private int crashDialogRetries = 0;
    private int updateCheckRetries = 0;
    // getSort/getList 必须后台派发：type4 分支在调用线程同步等
    // getFixUrl（future.get 20 秒），主线程直调就是冻屏 20 秒。
    // sort/list 各一条单线程保同类请求顺序、互不堵（并行拉分类+列表）。
    private final java.util.concurrent.ExecutorService sortDispatch =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "sort-dispatch"); t.setDaemon(true); return t;
            });
    private final java.util.concurrent.ExecutorService listDispatch =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "list-dispatch"); t.setDaemon(true); return t;
            });
    // 当前首页展示的接口地址：接口管理/设置里改了接口回来，onResume
    // 比对发现变化就切换刷新（旧版只在分类为空时才重载，回来还是旧接口）。
    private String shownApiUrl = "";
    // 横幅内容签名：没变不整横幅重刷（onResume/applyHomeLayout 高频调用）
    private String bannerSignature = "";
    private String heroBatchSignature = "";
    // 海报预取去重（有界）：同一批图不反复 preload
    private final java.util.Set<String> prefetchedPics =
            new java.util.LinkedHashSet<>();
    // 落盘快照异步解析代次：新一轮切换/真实数据到达后旧解析结果作废
    private int homeCacheGen = 0;
    private String sourceKey = "";
    private List<MovieSort.SortData> categories = new ArrayList<>();
    private int categoryIndex = -1;
    private int page = 1;
    private int pageCount = 1;
    private boolean loadingList = false;
    private boolean configLoading = false;
    private String loadingApiUrl = "";
    private int configGeneration = 0;
    // 强制刷新回调（照手机端）：打开/登录后 3 秒首刷，内部成功信号
    // （接口初始化 success）到才提示「接口已刷新」并停重试；无信号马上
    // 二刷，还是没有等 2 秒三刷就停。首次+重试+手动每分钟最多 3 次
    // （接口 5 秒内连刷 5 次才封号，此闸门远在其内），计数落盘，
    // 重启软件也不能绕过；手动强制刷新取消待执行的自动重试。
    private static volatile boolean coldStartForceRefreshDone = false;
    private Runnable coldStartForceRefreshTask;
    private Runnable forceRefreshRetryTask;
    private int listGeneration = 0;
    private String lastSortSourceKey = "";
    private int pendingListGen = 0;
    private int pendingListPage = 1;
    private boolean pendingListReplace = true;
    private String pendingListTitle = "";
    // 列表请求身份：发出时记接口/站源/分类，结果回来逐项核对，
    // 旧结果不许串进新分类/新站源/新接口（VM 令牌门控之外的第二道校验）
    private String pendingListApi = "";
    private String pendingListSourceKey = "";
    private String pendingListCategoryId = "";
    private String pendingSortApi = "";
    private String pendingSortSourceKey = "";
    // 接口切换回滚：先落盘新地址再加载，失败切回原接口（不留坏地址重启还错）
    private String pendingApiSwitchFrom = "";
    private String pendingApiSwitchTo = "";
    // 分类筛选栏：当前分类 filters 平铺胶囊，无筛选时整行 GONE 零占位。
    // 照原版 A：分类行右端有筛选开关（CategoryBar FilterAlt 图标），
    // 开关状态按站源存 t4ProShowFilters_<key>；C 版此前漏了开关，
    // 筛选行一出现就关不掉，首页看着多出一行分类。默认收起，
    // 点「筛选」才展开，展开/收起都记住（下次进同站源照旧）。
    private RecyclerView filterList;
    private Button filterToggleBtn;
    private FilterAdapter filterAdapter;
    private final List<FilterChip> filterChips = new ArrayList<>();

    private static class FilterChip {
        String groupKey, groupName, label, value;
    }
    // 快照分类已铺上时与 homeContent 并行拉首分类列表（仅 HTTP 型站源），
    // 不串行等两轮网络；并行拉的分类 id 记下，分类变了就重拉。
    private boolean snapshotCategories = false;
    // 屏幕上分类/海报属于哪个站源、哪个分类：联网失败或空返回时
    // 照上游 2.0.0 保留已显示内容，不清屏、不冲快照（首页秒开失效根子）。
    private String shownContentSourceKey = "";
    private String postersCategoryId = "";
    // 启动那轮接口/分类没拉成：回首页或点首页自动补拉，不用手动刷新
    private boolean homeRefreshPending = false;
    // 冷启动计时（缓存三指标「首页出现」）：进程内只记一次，照 A HomeViewModel
    private static boolean startupRecorded = false;
    private static long startupInstantMs = -1;
    private String parallelListCategoryId = null;
    // 每接口首页快照：切回去先秒显上次分类+海报，后台再刷新，不空屏等
    private static class HomeSnapshot {
        String sourceKey, sourceName;
        List<MovieSort.SortData> cats;
        List<Movie.Video> videos;
        // 海报所属分类：恢复时分类选中必须与海报同属一个分类，
        // 旧版恒选首分类、在别的分类存的海报就和分类错位。
        String catId = "";
        int catIndex = 0;
    }
    private final java.util.Map<String, HomeSnapshot> homeSnapshots =
            new java.util.LinkedHashMap<>();
    // 各分类第一页快照（照上游 HomeSnapshotStore feeds）：按接口+站源+分类
    // 区分，点别的分类先铺快照秒出、后台拉最新替换；失败/空不许清。
    // 数量封顶：最多 16 个分类（32 位轻量档 8 个），每份最多 48 条
    // （轻量档 24 条），落盘在首页快照 JSON 的 feeds 里，30 天过期清理。
    private final java.util.Map<String, List<Movie.Video>> categorySnapshots =
            new java.util.LinkedHashMap<String, List<Movie.Video>>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, List<Movie.Video>> eldest) {
                    return size() > (Ui.lite32() ? 8 : 16);
                }
            };
    private static String categorySnapshotKey(String api, String srcKey, String catId) {
        return api + "|" + srcKey + "|" + catId;
    }
    private int lastPosterPos = -1;
    private String lastPosterKey = "";
    private boolean firstFocusDone = false;
    private FrameLayout rootFrame;
    private FrameLayout sourcePanel;
    private RecyclerView sourceList;
    private List<SourceBean> pickerSources = new ArrayList<>();
    private Button lastNavBtn;
    private Button recommendBtn;
    private LinearLayout homeClock;
    private TextView clockTime;
    private TextView clockDate;
    private final Runnable clockTick = new Runnable() {
        @Override public void run() {
            try { updateClock(); } catch (Throwable ignored) {}
            if (!resumed) return;
            long now = System.currentTimeMillis();
            // 天气还没取到时 5 秒一刷，取到立刻显示，不等下一分钟；
            // 有天气后对齐到下一分钟整点再刷，不每秒跑、不整页重绘。
            if (YscWeather.needsRefresh()) {
                main.postDelayed(this, 5000);
            } else {
                main.postDelayed(this, 60000 - (now % 60000) + 50);
            }
        }
    };
    private Button folderBackBtn;
    // 文件夹下钻（照 A HomeViewModel.openFolder/closeFolder）：首页内整层压栈换列表，
    // 不弹新界面；返回还原进入前列表不重拉，分类行出返回箭头。
    private static class FolderLevel {
        List<Movie.Video> items; int page, pageCount, categoryIndex, heroIndex, focusPos;
        String folderId, folderSourceKey, folderTitle, focusKey;
    }
    private final java.util.ArrayDeque<FolderLevel> folderStack = new java.util.ArrayDeque<>();
    private String folderId = null, folderSourceKey = "", folderTitle = "";
    private FrameLayout recommendSlot;
    // 首页布局档位（themeConfig.homeLayout，照原版 A）：列数/横幅/横竖卡真切换
    private int homeLayout = Ui.HOME_POSTER_WALL;
    private int columns = COLUMNS;
    private LinearLayout bannerRow;
    private LinearLayout bannerOverlay;
    private FrameLayout contentFrame;
    private FrameLayout bannerView;
    private ImageView bannerImg;
    private ImageView bannerPosterFit;
    private View bannerDim;
    private ImageView bannerLogo;
    private TextView bannerEyebrow;
    private View bannerEyebrowBar;
    private TextView bannerTitle;
    private TextView bannerRating;
    private TextView bannerMeta;
    private TextView bannerIntro;
    private LinearLayout bannerTexts;
    private LinearLayout sideCol;
    private final FrameLayout[] sideCards = new FrameLayout[3];
    private final ImageView[] sideImgs = new ImageView[3];
    private final ImageView[] sideLogos = new ImageView[3];
    private final TextView[] sideTitles = new TextView[3];
    private final TextView[] sideRatings = new TextView[3];
    private final TextView[] sideMetas = new TextView[3];
    private TextView sectionTitle;
    private String bannerItemKey = "";
    // 刮削图加载失败记 3 分钟：期间直接用源封面，不反复打死图留蓝块
    private final java.util.Map<String, Long> heroImgBad = new java.util.HashMap<>();
    private boolean bannerPicLandscape = false;
    private int heroIndex = 0;
    private int categoryReturnPos = -1; // 分类行↓离开时记下，横幅/海报↑回原分类
    private int bannerReturnPosterPos = 0; // 海报↑进横幅记列，横幅↓回原海报
    private boolean resumed = false;
    private final Runnable heroRotate = new Runnable() {
        @Override public void run() {
            if (!resumed) return; // onResume 会重新排
            // 横幅滚出屏外（覆盖层已上移走）/面板或免责门盖着时不轮播：
            // 旧版只看 VISIBLE，海报墙深处每 12 秒还整横幅刷图。
            // 条件不满足也续排，横幅回来后轮播不死。
            try {
                if (bannerOnScreen() && !bannerView.hasFocus() && !sideHasFocus()
                        && posterAdapter.getItemCount() > 1) {
                    heroIndex = (heroIndex + 1) % heroPoolSize();
                    updateBanner();
                }
            } catch (Throwable ignored) {}
            main.postDelayed(this, 12000);
        }
    };

    private boolean anyPanelVisible() {
        return (sourcePanel != null && sourcePanel.getVisibility() == View.VISIBLE)
                || (apiPanel != null && apiPanel.getVisibility() == View.VISIBLE)
                || (managePanel != null && managePanel.getVisibility() == View.VISIBLE)
                || (disclaimerPanel != null
                    && disclaimerPanel.getVisibility() == View.VISIBLE);
    }

    /** 面板行落焦重试验真（20）：旧版只 post 一次，目标行未挂载
     *  焦点就留在面板后面的按钮上、方向键被面板吞掉像死机。
     *  每 50ms 重找至多 12 次；面板关了/退页/焦点已进面板就停，
     *  绝不异步退页后还抢焦（18）。 */
    private void focusPanelRow(RecyclerView list, int pos, View panel) {
        focusPanelRowAttempt(list, pos, panel, 0);
    }

    private void focusPanelRowAttempt(RecyclerView list, int pos,
                                      View panel, int attempt) {
        if (list == null || panel == null || !resumed || isFinishing()
                || isDestroyed() || panel.getVisibility() != View.VISIBLE)
            return;
        View cur = getCurrentFocus();
        if (cur != null && cur != list && isDescendant(panel, cur)) return;
        RecyclerView.ViewHolder vh =
                list.findViewHolderForAdapterPosition(pos);
        if (vh != null) {
            vh.itemView.requestFocus();
            if (vh.itemView.isFocused()) return;
        }
        if (attempt >= 12) return;
        list.scrollToPosition(pos);
        list.postDelayed(() -> focusPanelRowAttempt(list, pos, panel,
                attempt + 1), 50);
    }

    /** 面板高钳到可用高（48/51）：520dp 写死在字体放大/矮屏上
     *  上下裁切，列表本身可滚、钳高不丢项。 */
    private int panelHeightDp() {
        float density = getResources().getDisplayMetrics().density;
        int screenDp = density > 0 ? (int) (Ui.realMetrics(this).heightPixels
                / density) : 720;
        return Math.max(280, Math.min(520, screenDp - 64));
    }

    /** 横幅真在屏上：可见、没被滚走、没被面板/欢迎信门盖住。 */
    private boolean bannerOnScreen() {
        if (!bannerVisible() || bannerOverlay == null) return false;
        if (disclaimerPanel != null
                && disclaimerPanel.getVisibility() == View.VISIBLE) return false;
        if ((sourcePanel != null && sourcePanel.getVisibility() == View.VISIBLE)
                || (apiPanel != null && apiPanel.getVisibility() == View.VISIBLE)
                || (managePanel != null
                    && managePanel.getVisibility() == View.VISIBLE)) return false;
        // 覆盖层上移量接近自身高 = 已滚出屏外
        return bannerOverlay.getTranslationY() > -bannerOverlayHeightPx() / 2f;
    }
    // 站源长按管理面板（置顶/上移/下移/删除）
    private FrameLayout managePanel;
    private TextView manageTitle;
    private Button managePinBtn, manageUpBtn, manageDownBtn, manageDeleteBtn, manageCancelBtn;
    private SourceBean manageBean;
    private boolean manageDeleteArmed = false;
    // 欢迎信门（首次启动，键照原版 A disclaimerAcceptedVersion，版本 2）
    private FrameLayout disclaimerPanel;
    private Button disclaimerAcceptBtn;
    private Button disclaimerDeclineBtn;
    private android.widget.ScrollView disclaimerScroll;
    private boolean startupRecommendDone = false;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        buildUi();
        homeBtn.requestFocus();
        firstFocusDone = true;
        YscLogin.migrateApiUrl();
        shownApiUrl = Hawk.get(HawkConfig.API_URL, "");
        restorePendingApiSwitch(shownApiUrl);
        showHomeCache();
        if (!disclaimerAccepted()) showDisclaimerGate();
        else if (!YscLogin.isLoggedIn()) showLoginGate();
        else { maybeStartupRecommend(); scheduleUpdateCheck(); AnonStats.schedule(this); }
        // 强制刷新不在 onCreate 判定：免责声明只首次安装弹、后续不弹，
        // 统一等真正进入首页（onResume 过免责/登录门后）才排 3 秒首刷。
        // 首帧先画骨架，接口加载延后到首帧后，不挡画面出现。
        // 免责声明（欢迎信）未确认前不加载/不刷新接口；首次确认后
        // 进入首页、后续不弹直接进入首页，都在进首页时判定首刷。
        if (disclaimerAccepted()) rootFrame.post(this::reloadConfig);
        rootFrame.postDelayed(this::showLastCrashIfAny,
                Ui.lite32() ? 4000 : 1500);
    }

    /** 上次崩溃日志弹窗：崩过一次下次进首页直接弹原因前几行，
     *  拍照发回就能定点，不用去设置里翻日志。同一份只弹一次。 */
    private void showLastCrashIfAny() {
        try {
            if (isFinishing() || isDestroyed()) return;
            // 18/31：用户已进详情/设置或面板开着时不弹窗抢焦，
            // 延后重试（至多 6 次），且没真弹出来不标记已看
            if (!resumed || anyPanelVisible()) {
                if (crashDialogRetries++ < 6 && rootFrame != null)
                    rootFrame.postDelayed(this::showLastCrashIfAny, 3000);
                return;
            }
            java.io.File dir = new java.io.File(
                    getExternalFilesDir(null), "diagnostics");
            java.io.File[] logs = dir.listFiles(
                    (d, n) -> n.startsWith("crash_"));
            if (logs == null || logs.length == 0) return;
            java.util.Arrays.sort(logs, (a, b) ->
                    Long.compare(b.lastModified(), a.lastModified()));
            java.io.File latest = logs[0];
            long seen = 0;
            try {
                Object v = Hawk.get("native_last_crash_shown", null);
                if (v instanceof Number) seen = ((Number) v).longValue();
            } catch (Throwable ignored) {}
            if (latest.lastModified() <= seen) return;
            Hawk.put("native_last_crash_shown", latest.lastModified());
            // 头部正好 8 行（时间/版本/包名/设备/系统/ABI/内存/线程），
            // 分隔线第 9 行、异常类与堆栈第 10 行起。旧代码只读前 8 行，
            // 弹窗永远只有头部没有堆栈。改为头部全留 + 异常行 +
            // 本应用相关堆栈帧（无相关帧时取堆栈前段），一屏能拍全。
            java.util.List<String> lines = new java.util.ArrayList<>();
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.FileReader(latest))) {
                String line;
                while ((line = br.readLine()) != null && lines.size() < 300) {
                    lines.add(line);
                }
            }
            StringBuilder sb = new StringBuilder();
            int sep = -1;
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).startsWith("----")) { sep = i; break; }
            }
            if (sep < 0) {
                for (int i = 0; i < Math.min(lines.size(), 22); i++)
                    sb.append(lines.get(i)).append('\n');
            } else {
                for (int i = 0; i <= sep; i++)
                    sb.append(lines.get(i)).append('\n');
                java.util.List<String> stack = lines.subList(sep + 1, lines.size());
                java.util.List<String> picked = new java.util.ArrayList<>();
                for (String line : stack) {
                    String t = line.trim();
                    if (picked.isEmpty()
                            || t.startsWith("Caused by:")
                            || t.startsWith("Suppressed:")
                            || (t.startsWith("at ")
                                && (t.contains("com.yingshiche.")
                                    || t.contains("com.github.tvbox.")
                                    || t.contains("com.undcover."))))
                        picked.add(line);
                    if (picked.size() >= 14) break;
                }
                if (picked.size() <= 1) {
                    picked.clear();
                    for (int i = 0; i < Math.min(stack.size(), 14); i++)
                        picked.add(stack.get(i));
                }
                for (String line : picked) sb.append(line).append('\n');
                if (stack.size() > picked.size())
                    sb.append("…完整堆栈见设置-日志与诊断");
            }
            if (sb.length() == 0) return;
            new android.app.AlertDialog.Builder(this)
                    .setTitle("上次崩溃原因（拍照发回）")
                    .setMessage(sb.toString())
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        // 接口管理/设置里改了接口地址回来：首页还展示旧接口就切过去刷新。
        // 旧版只在分类为空时重载，改完接口回来分类海报还是旧的（假刷新）。
        String currentApi = Hawk.get(HawkConfig.API_URL, "");
        // 设置里标记的强制刷新回首页就消费：接口管理入口进设置不走
        // startActivityForResult，只靠 onActivityResult 会把标记晾着，
        // 回来分类不空也不重载，强制刷新等于没生效。经导航进设置时
        // onActivityResult 先于 onResume 已消费并清标记，这里不会重复。
        boolean forcePending = Prefs.bool("ysc_force_refresh_pending", false);
        if (!disclaimerAccepted()) {
            // 免责声明未确认：不消费强制刷新标记、不补加载，等确认后再刷
        } else if (forcePending) {
            Hawk.put("ysc_force_refresh_pending", false);
            rootFrame.post(() -> reloadConfig(true));
        } else if (!currentApi.equals(shownApiUrl)) {
            // 旧 Node 还在加载也不能吞切换：switchApiUi 会作废旧任务。
            switchApiUi(shownApiUrl, currentApi);
        } else if (homeRefreshPending && !configLoading) {
            rootFrame.post(this::reloadConfig);
        } else if (categories.isEmpty() && posterAdapter != null
                && posterAdapter.getItemCount() == 0 && !configLoading) {
            // 回首页时分类海报还是空的就补加载（首启被欢迎信门/启动时序挡住时不空屏）。
            rootFrame.post(this::reloadConfig);
        }
        applyHomeLayout(false);
        updateRecommendNav();
        main.removeCallbacks(clockTick);
        main.post(clockTick);
        main.removeCallbacks(heroRotate);
        // 32 位轻量档关横幅自动轮播（动画关），手动换分类照常
        if (!Ui.lite32()) main.postDelayed(heroRotate, 12000);
        // 接口 logo 动图回前台续播（后台可能被系统停掉）。
        startLogoAnimation(apiLogoImg == null ? null : apiLogoImg.getDrawable());
        // 从详情/接口页回来：按站源+编号找原海报（列表在后台被分类加载
        // 换掉时下标会指到别的片），找不到才回导航。
        boolean loginJustReturned = false;
        if (loginGateLaunched && YscLogin.isLoggedIn()) {
            loginJustReturned = true;
            // 登录框/扫码登录完成回来：切到影视车接口强制刷新首页
            loginGateLaunched = false;
            apiVerifyNoticeDone = false; // 登录后进主页提示一轮验证（同账号已验证过不重复）
            shownApiUrl = Hawk.get(HawkConfig.API_URL, "");
            // 登录完成回首页后等 3 秒再强制刷新（照手机端回调节奏），
            // 无内部成功信号马上二刷、等 2 秒三刷后停；排队判定在
            // 下方真正进入首页处统一做，不在登录返回瞬间先排。
            maybeStartupRecommend(); scheduleUpdateCheck(); AnonStats.schedule(this);
        }
        // 登录检测：回前台统一检测（启动、欢迎信同意后、退出登录回首页），
        // 未登录直接弹登录框，不许绕过进首页使用。
        if (disclaimerAccepted() && !YscLogin.isLoggedIn()
                && !loginGateLaunched) {
            showLoginGate();
            return;
        }
        if (disclaimerPanel != null
                && disclaimerPanel.getVisibility() == View.VISIBLE) {
            // 欢迎信焦点陷阱：回前台也只落同意钮，不落下层海报/导航
            disclaimerAcceptBtn.post(disclaimerAcceptBtn::requestFocus);
            return;
        }
        // 真正进入首页才判定自动强制刷新：首次安装免责声明确认后
        // 进首页、后续不弹直接进首页、登录完成回首页，都从这里起算
        // 3 秒；冷启动只排一次（loginJustReturned 时登录换接口重排），
        // 从详情/设置返回首页时已刷过或已在排队都不会重复排。
        scheduleAutoForceRefresh(loginJustReturned);
        // 31：站源/接口/管理面板开着回前台，绝不把焦点拉回旧海报
        // 串到面板底下；焦点丢了就落回最上层面板
        if (anyPanelVisible()) {
            View curFocus = getCurrentFocus();
            boolean inPanel = curFocus != null
                    && ((managePanel != null
                            && isDescendant(managePanel, curFocus))
                        || (sourcePanel != null
                            && isDescendant(sourcePanel, curFocus))
                        || (apiPanel != null
                            && isDescendant(apiPanel, curFocus)));
            if (!inPanel) {
                if (managePanel != null
                        && managePanel.getVisibility() == View.VISIBLE) {
                    View first = managePinBtn != null
                            && managePinBtn.getVisibility() == View.VISIBLE
                            ? managePinBtn : manageCancelBtn;
                    if (first != null) first.post(first::requestFocus);
                } else if (sourcePanel != null
                        && sourcePanel.getVisibility() == View.VISIBLE) {
                    focusPanelRow(sourceList, 0, sourcePanel);
                } else if (apiPanel != null
                        && apiPanel.getVisibility() == View.VISIBLE) {
                    focusPanelRow(apiList, 0, apiPanel);
                }
            }
            return;
        }
        int backPos = -1;
        if (!lastPosterKey.isEmpty()) {
            for (int i = 0; i < posterAdapter.getItemCount(); i++) {
                Movie.Video v = posterAdapter.item(i);
                String key = (TextUtils.isEmpty(v.sourceKey) ? sourceKey : v.sourceKey)
                        + "|" + v.id;
                if (key.equals(lastPosterKey)) { backPos = i; break; }
            }
        } else if (lastPosterPos >= 0 && posterAdapter.getItemCount() > lastPosterPos) {
            backPos = lastPosterPos;
        }
        if (backPos >= 0) {
            int pos = backPos;
            // 回前台系统可能先把焦点恢复到「首页」导航，post 落焦
            // 前闪一帧。焦点已在首页/丢失时同步停靠到海报墙，
            // 下一帧直接落原海报；焦点本就在海报上不动它。
            View cur = getCurrentFocus();
            if (cur == null || cur == homeBtn) Ui.parkGridFocus(posterGrid);
            final long keyAtResume = keySeq;
            posterGrid.post(() -> {
                // 30：这帧用户已按键移焦就不延迟抢回旧海报，并解除停靠
                if (keySeq != keyAtResume || anyPanelVisible()) {
                    Ui.releaseGridPark(posterGrid);
                    return;
                }
                focusPoster(pos);
            });
        } else if (lastNavBtn != null && lastNavBtn != homeBtn) {
            Button target = lastNavBtn;
            lastNavBtn = null;
            // 同步落回原导航项，不 post 免得先在「首页」闪一帧
            target.requestFocus();
        }
    }

    @Override
    protected void onDestroy() {
        if (sortVm != null) {
            try { sortVm.sortResult.removeObserver(sortObserver); }
            catch (Throwable ignored) {}
        }
        if (listVm != null) {
            try { listVm.listResult.removeObserver(listObserver); }
            catch (Throwable ignored) {}
        }
        if (posterGrid != null) Ui.releaseGridPark(posterGrid); // 23
        cancelForceRefreshTasks();
        // 用户退出后进程常驻电视内存，再打开算新一次打开：3 秒强制刷新重新生效
        if (isFinishing()) coldStartForceRefreshDone = false;
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(clockTick);
        main.removeCallbacks(heroRotate);
        super.onPause();
    }

    private boolean disclaimerAccepted() {
        Integer v = Hawk.get("disclaimerAcceptedVersion", 0);
        return v != null && v >= 2;
    }

    private boolean loginGateLaunched = false;
    // 进入主页验证接口提示：每个接口只验证一次、只提示一轮
    // （正在验证/验证成功），成功落盘记住，之后每次启动不再
    // 重复验证提示；换接口/换账号才再提示一轮，失败走原有
    // 状态提示。接口本身照常加载和强制刷新，不受影响。
    private boolean apiVerifyNoticeDone = false;

    /** 登录门：未登录先弹登录框（账号/密码/imei，可扫码登录）。 */
    private void showLoginGate() {
        loginGateLaunched = true;
        startActivity(new Intent(this, YscLoginActivity.class));
    }

    /** 启动时显示推荐页（recommendCalendarEnabled + recommendStartupTab，照原版 A）。 */
    private void maybeStartupRecommend() {
        if (startupRecommendDone) return;
        startupRecommendDone = true;
        if (Prefs.bool("recommendCalendarEnabled", false)
                && Prefs.bool("recommendStartupTab", false)) {
            // 32 位轻量档启动推荐页延后，先让首页站稳
            rootFrame.postDelayed(() -> {
                if (!isFinishing() && !isDestroyed())
                    startActivity(new Intent(this, RecommendActivity.class));
            }, Ui.lite32() ? 4000 : 0);
        }
    }

    /** 启动查更新（自愿）：延后几秒不抢首帧/首页焦点；有新版才弹窗，
     *  可关闭/稍后，不点更新绝不下载。同一进程只查一次。 */
    private boolean updateCheckScheduled = false;
    private void scheduleUpdateCheck() {
        if (updateCheckScheduled) return;
        updateCheckScheduled = true;
        rootFrame.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            // 31：面板/欢迎信门开着或不在前台不叠弹窗，延后重试至多 3 次
            if (!resumed || anyPanelVisible()) {
                if (updateCheckRetries++ < 3)
                    rootFrame.postDelayed(this::scheduleUpdateCheckRetry,
                            15000);
                return;
            }
            AppUpdater.check(this, false);
        }, 15000); // 启动优化：查更新延后 15 秒不抢首帧（32/64 同）
    }

    private void scheduleUpdateCheckRetry() {
        if (isFinishing() || isDestroyed()) return;
        if (!resumed || anyPanelVisible()) {
            if (updateCheckRetries++ < 3)
                rootFrame.postDelayed(this::scheduleUpdateCheckRetry, 15000);
            return;
        }
        AppUpdater.check(this, false);
    }

    private void updateClock() {
        // 首页时钟开关（设置-主题与外观，mobile_home_clock 默认开）
        if (homeClock != null) {
            int vis = Prefs.bool("mobile_home_clock", true)
                    ? View.VISIBLE : View.GONE;
            if (homeClock.getVisibility() != vis) homeClock.setVisibility(vis);
        }
        if (clockTime == null || clockDate == null) return;
        java.util.Date now = new java.util.Date();
        clockTime.setText(new java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(now));
        String yscWeather = YscWeather.text();
        clockDate.setText(new java.text.SimpleDateFormat("M月d日 EEEE", java.util.Locale.CHINA).format(now)
                + (yscWeather.isEmpty() ? "" : " " + yscWeather));
    }

    private void updateRecommendNav() {
        int vis = Prefs.bool("recommendCalendarEnabled", false)
                ? View.VISIBLE : View.GONE;
        if (recommendBtn != null) recommendBtn.setVisibility(vis);
        if (recommendSlot != null) recommendSlot.setVisibility(vis);
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        // 顶对齐写死：真机出现头部掉到屏幕中间、分类海报挤出屏外，
        // 根布局不许靠默认 gravity/隐式尺寸，头部以下逐行显式高度。
        root.setGravity(Gravity.TOP | Gravity.START);
        root.setBackgroundColor(Ui.BG);
        int pad = Ui.dp(this, Ui.EDGE_DP);
        root.setPadding(pad, Ui.dp(this, 10), pad, Ui.dp(this, 14));

        // 头部：左字标 120dp + 18dp 间距，导航胶囊紧挨靠左（间隔 10dp），
        // 不再等宽槽位散开到整行（真机照片导航没挨着即此），与字标一线。
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        LinearLayout.LayoutParams wordmarkLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 120), Ui.dp(this, 40));
        wordmarkLp.gravity = Gravity.CENTER_VERTICAL;
        header.addView(Ui.wordmark(this), wordmarkLp);

        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setGravity(Gravity.CENTER_VERTICAL);
        String[] names = {"首页", "直播", "短剧", "搜索", "收藏", "历史", "推荐", "设置"};
        for (String name : names) {
            Button b = Ui.capsule(this, name);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 36));
            lp.leftMargin = Ui.dp(this, navBtns.isEmpty() ? 0 : 10);
            lp.gravity = Gravity.CENTER_VERTICAL;
            nav.addView(b, lp);
            navBtns.add(b);
            if (name.equals("首页")) homeBtn = b;
            if (name.equals("推荐")) recommendBtn = b;
            b.setOnClickListener(v -> onNav(name));
        }
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 36));
        navLp.leftMargin = Ui.dp(this, 18);
        navLp.gravity = Gravity.CENTER_VERTICAL;
        header.addView(nav, navLp);

        // 右上时钟（Koh 定）：装进与导航同款胶囊——同 Ui.capsuleBg
        // （半透明深底+细白边+全圆角）、同 36dp 高、同左右 16dp 内边距，
        // 与导航一线右对齐；24 小时时间 16sp 粗体 + 月日星期 13sp 灰，
        // 字号贴导航 14sp。纯静态不可聚焦，不抢焦点。
        View spacer = new View(this);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        LinearLayout clock = new LinearLayout(this);
        homeClock = clock;
        clock.setOrientation(LinearLayout.HORIZONTAL);
        clock.setGravity(Gravity.CENTER);
        clock.setFocusable(false);
        clock.setBackground(Ui.capsuleBg(this));
        clock.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 16), 0);
        clockTime = Ui.text(this, "", 16, Ui.TEXT);
        clockTime.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        clockTime.setIncludeFontPadding(false);
        clockTime.setFocusable(false);
        clockTime.setSingleLine(true);
        clockDate = Ui.text(this, "", 13, Ui.MUTED);
        clockDate.setIncludeFontPadding(false);
        clockDate.setFocusable(false);
        clockDate.setSingleLine(true);
        LinearLayout.LayoutParams dateLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dateLp.leftMargin = Ui.dp(this, 8);
        dateLp.gravity = Gravity.CENTER_VERTICAL;
        clock.addView(clockTime, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        clock.addView(clockDate, dateLp);
        LinearLayout.LayoutParams clockLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 36));
        clockLp.leftMargin = Ui.dp(this, 12);
        clockLp.gravity = Gravity.CENTER_VERTICAL;
        header.addView(clock, clockLp);
        updateClock();

        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 48)));
        updateRecommendNav();
        homeBtn.setId(View.generateViewId());

        // 分类行：站源在「精选」前边，与分类胶囊同一行（正好在 logo 下方区域）。
        LinearLayout categoryRow = new LinearLayout(this);
        categoryRow.setOrientation(LinearLayout.HORIZONTAL);
        categoryRow.setGravity(Gravity.CENTER_VERTICAL);
        // 接口 logo 入口（照现版 A TvSourceCluster）：38dp 圆角方块在站源胶囊前，
        // 确认切换接口，长按刷新接口。无 logo 时显「接」字兜底。
        apiLogoBtn = new FrameLayout(this);
        apiLogoBtn.setFocusable(true);
        apiLogoBtn.setClickable(true);
        apiLogoBtn.setContentDescription("切换接口，长按刷新");
        android.graphics.drawable.StateListDrawable logoBg =
                new android.graphics.drawable.StateListDrawable();
        android.graphics.drawable.GradientDrawable logoFocus = Ui.focusDrawable();
        logoFocus.setColor(Ui.PANEL);
        logoFocus.setCornerRadius(Ui.dp(this, 10));
        logoFocus.setStroke(Ui.dp(this, 2), Ui.focusColor());
        android.graphics.drawable.GradientDrawable logoNormal =
                new android.graphics.drawable.GradientDrawable();
        logoNormal.setColor(Ui.PANEL);
        logoNormal.setCornerRadius(Ui.dp(this, 10));
        logoBg.addState(new int[]{android.R.attr.state_focused}, logoFocus);
        logoBg.addState(new int[]{}, logoNormal);
        apiLogoBtn.setBackground(logoBg);
        apiLogoBtn.setClipToOutline(true);
        apiLogoBtn.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), Ui.dp(MainActivity.this, 10));
            }
        });
        apiLogoImg = new ImageView(this);
        apiLogoImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
        apiLogoImg.setVisibility(View.GONE);
        apiLogoBtn.addView(apiLogoImg, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        apiLogoFallback = Ui.text(this, "接", 16, Ui.TEXT);
        apiLogoFallback.setGravity(Gravity.CENTER);
        apiLogoFallback.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        apiLogoBtn.addView(apiLogoFallback, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        apiLogoBtn.setOnClickListener(v -> showApiPicker());
        apiLogoBtn.setOnLongClickListener(v -> {
            Toast.makeText(this, "正在刷新接口…", Toast.LENGTH_SHORT).show();
            reloadConfig(true);
            return true;
        });
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                Ui.dp(this, 38), Ui.dp(this, 38));
        alp.rightMargin = Ui.dp(this, 8);
        categoryRow.addView(apiLogoBtn, alp);

        sourceBtn = Ui.capsule(this, "未加载");
        sourceBtn.setId(View.generateViewId());
        sourceBtn.setSingleLine(true);
        sourceBtn.setEllipsize(TextUtils.TruncateAt.END);
        sourceBtn.setMaxWidth(Ui.dp(this, 240));
        sourceBtn.setOnClickListener(v -> showSourcePicker());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 38));
        slp.rightMargin = Ui.dp(this, 10);
        categoryRow.addView(sourceBtn, slp);

        folderBackBtn = Ui.capsule(this, "‹");
        folderBackBtn.setContentDescription("返回上一级");
        folderBackBtn.setVisibility(View.GONE);
        folderBackBtn.setOnClickListener(v -> closeFolder());
        LinearLayout.LayoutParams fblp = new LinearLayout.LayoutParams(
                Ui.dp(this, 44), Ui.dp(this, 38));
        fblp.rightMargin = Ui.dp(this, 10);
        categoryRow.addView(folderBackBtn, fblp);

        categoryList = new RecyclerView(this);
        categoryList.setLayoutManager(new LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false));
        Ui.tune(categoryList);
        categoryAdapter = new CategoryAdapter();
        categoryList.setAdapter(categoryAdapter);
        // 分类胶囊与站源胶囊同高同线（38dp）：列表高写死 38、胶囊条目高 38，
        // 不再 wrap 高度顶对齐导致「片单精选」与「热门电影」上下错位
        categoryRow.addView(categoryList, new LinearLayout.LayoutParams(
                0, Ui.dp(this, 38), 1f));
        // 筛选开关：照原版 A 在分类行右端，当前分类有筛选才出现。
        filterToggleBtn = Ui.capsule(this, "筛选");
        filterToggleBtn.setContentDescription("显示筛选");
        filterToggleBtn.setVisibility(View.GONE);
        filterToggleBtn.setOnClickListener(v -> toggleFilters());
        LinearLayout.LayoutParams ftlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 38));
        ftlp.leftMargin = Ui.dp(this, 10);
        categoryRow.addView(filterToggleBtn, ftlp);
        LinearLayout.LayoutParams crlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 42));
        crlp.topMargin = Ui.dp(this, 6);
        root.addView(categoryRow, crlp);

        // 分类筛选栏（当前分类有 filters 才出现）：横向胶囊行，
        // 焦点链 分类行↓筛选栏↓横幅/海报墙；无筛选 GONE 不占高不改原布局。
        filterList = new RecyclerView(this);
        filterList.setLayoutManager(new LinearLayoutManager(
                this, LinearLayoutManager.HORIZONTAL, false));
        Ui.tune(filterList);
        filterAdapter = new FilterAdapter();
        filterList.setAdapter(filterAdapter);
        filterList.setVisibility(View.GONE);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 38));
        flp.topMargin = Ui.dp(this, 6);
        root.addView(filterList, flp);

        // 状态提示做覆盖层（见 contentFrame 组装处）：已到底/失败提示
        // 出现消失都不占布局高，不顶整页上下跳。
        status = Ui.text(this, "", 15, Ui.TEXT);
        status.setVisibility(View.GONE);
        status.setGravity(Gravity.CENTER);
        status.setPadding(Ui.dp(this, 18), Ui.dp(this, 7),
                Ui.dp(this, 18), Ui.dp(this, 7));
        status.setBackground(Ui.capsuleBg(this));
        status.setFocusable(false);
        status.setOnClickListener(v -> showApiPicker());

        // 大海报行做覆盖层压在海报墙顶部，海报墙 paddingTop 让出其高度；
        // 下翻时覆盖层随滚动量上移（translationY，不改布局不重测），
        // 大海报跟着滚上去，不再钉在原地（真机下翻大海报上不去即旧版
        // 横幅与海报墙上下两个独立区域、只有海报墙在滚）。
        contentFrame = new FrameLayout(this);
        buildBanner();
        posterGrid = new RecyclerView(this);
        homeLayout = Ui.homeLayout();
        columns = columnsForLayout(homeLayout);
        GridLayoutManager gridLm = new GridLayoutManager(this, columns);
        gridLm.setInitialPrefetchItemCount(Ui.lite32() ? columns / 2 : columns);
        posterGrid.setLayoutManager(gridLm);
        Ui.tune(posterGrid);
        posterGrid.setHasFixedSize(true);
        posterGrid.setItemViewCacheSize(Ui.lite32() ? columns : columns * 2);
        posterGrid.setClipToPadding(false);
        posterAdapter = new PosterAdapter();
        posterGrid.setAdapter(posterAdapter);
        posterGrid.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrolled(@NonNull RecyclerView rv, int dx, int dy) {
                syncBannerOverlay();
                if (dy <= 0 || loadingList || page >= pageCount) return;
                GridLayoutManager lm = (GridLayoutManager) rv.getLayoutManager();
                if (lm != null && lm.findLastVisibleItemPosition() >= posterAdapter.getItemCount() - columns * 2) {
                    loadPage(page + 1, false);
                }
            }
        });
        // 卡外边距 6dp 与根边距叠加会让海报图右缘比横幅多缩 6dp：
        // 网格左右各外扩 6dp，海报图边缘与横幅边缘同线。
        FrameLayout.LayoutParams gridLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        gridLp.leftMargin = -Ui.dp(this, Ui.CARD_MARGIN_DP);
        gridLp.rightMargin = -Ui.dp(this, Ui.CARD_MARGIN_DP);
        contentFrame.addView(posterGrid, gridLp);
        contentFrame.addView(bannerOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams statusLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statusLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        statusLp.bottomMargin = Ui.dp(this, 10);
        contentFrame.addView(status, statusLp);
        LinearLayout.LayoutParams cflp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        cflp.topMargin = Ui.dp(this, 6);
        root.addView(contentFrame, cflp);
        rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(Ui.BG);
        FrameLayout.LayoutParams rootLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        rootLp.gravity = Gravity.TOP | Gravity.START;
        rootFrame.addView(root, rootLp);
        // 首次启动优化（32/64 同）：站源/接口/管理三个隐藏面板延后
        // 到第一次打开才建，欢迎信面板已同意过就不建（首次没同意照常
        // 建）；冷启动少建四棵隐藏视图树。
        if (!disclaimerAccepted()) buildDisclaimerPanel();
        setContentView(rootFrame);
        applyHomeLayout(true);
    }

    /** 站源右键落点：分类行当前项（精选），没有分类回首页导航。 */
    private void focusFirstCategory() {
        int pos = categoryIndex >= 0 && categoryIndex < categories.size() ? categoryIndex : 0;
        focusCategoryPos(pos);
    }

    /** 落分类胶囊：未挂载先滚再重试几帧；实在落不上停原地，
     *  绝不甩「首页」导航闪一帧（旧版失败回 homeBtn）。 */
    private void focusCategoryPos(int pos) {
        if (categories.isEmpty()) { sourceBtn.requestFocus(); return; }
        final int target = Math.min(Math.max(pos, 0), categories.size() - 1);
        RecyclerView.ViewHolder vh =
                categoryList.findViewHolderForAdapterPosition(target);
        if (vh != null && vh.itemView.requestFocus()) return;
        categoryList.scrollToPosition(target);
        retryCategoryFocus(target, 0);
    }

    private void retryCategoryFocus(int target, int attempt) {
        categoryList.post(() -> {
            RecyclerView.ViewHolder vh =
                    categoryList.findViewHolderForAdapterPosition(target);
            if (vh != null && vh.itemView.requestFocus()) return;
            if (attempt < 5) retryCategoryFocus(target, attempt + 1);
            // 重试耗尽停原地：焦点还在来处，不甩首页/站源
        });
    }

    /** 按横坐标回分类：取中心离来处中心最近的已挂载胶囊；
     *  没有已挂载胶囊才退回记住的原分类/当前分类。 */
    private void focusCategoryNearestX(View from) {
        if (from != null && from.getWidth() > 0 && !categories.isEmpty()) {
            int[] loc = new int[2];
            from.getLocationOnScreen(loc);
            int centerX = loc[0] + from.getWidth() / 2;
            int best = -1, bestDist = Integer.MAX_VALUE;
            for (int i = 0; i < categoryList.getChildCount(); i++) {
                View child = categoryList.getChildAt(i);
                int pos = categoryList.getChildAdapterPosition(child);
                if (pos < 0 || child.getWidth() <= 0) continue;
                int[] cl = new int[2];
                child.getLocationOnScreen(cl);
                int dist = Math.abs(cl[0] + child.getWidth() / 2 - centerX);
                if (dist < bestDist) { bestDist = dist; best = pos; }
            }
            if (best >= 0) { focusCategoryPos(best); return; }
        }
        focusCategoryPos(categoryReturnPos >= 0 ? categoryReturnPos
                : Math.max(0, categoryIndex));
    }

    private void onNav(String name) {
        for (Button b : navBtns) if (b.getText().toString().equals(name)) lastNavBtn = b;
        if (!name.equals("首页")) { lastPosterPos = -1; lastPosterKey = ""; } // 从导航页回来焦点回原导航项
        switch (name) {
            case "首页":
                if (categories.isEmpty() || homeRefreshPending) reloadConfig();
                break;
            case "直播":
                startActivity(new Intent(this, LiveActivity.class));
                break;
            case "短剧":
                startActivity(new Intent(this, ShortDramaActivity.class));
                break;
            case "搜索":
                startActivity(new Intent(this, SearchActivity.class));
                break;
            case "收藏":
                startActivity(new Intent(this, LibraryActivity.class).putExtra("mode", "collect"));
                break;
            case "历史":
                startActivity(new Intent(this, LibraryActivity.class).putExtra("mode", "history"));
                break;
            case "推荐":
                startActivity(new Intent(this, RecommendActivity.class));
                break;
            case "设置":
                startActivityForResult(new Intent(this, SettingsActivity.class), 7);
                break;
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == 7 && res == RESULT_OK) {
            lastPosterPos = -1;
            lastPosterKey = "";
            lastNavBtn = null;
            String currentApi = Hawk.get(HawkConfig.API_URL, "");
            boolean force = Prefs.bool("ysc_force_refresh_pending", false);
            if (force) Hawk.put("ysc_force_refresh_pending", false);
            if (!currentApi.equals(shownApiUrl)) switchApiUi(shownApiUrl, currentApi);
            else reloadConfig(force);
            homeBtn.requestFocus();
        }
    }


    // ------------------------------------------------------------ 首页布局档位
    // 照原版 A QiyiguoHome 数值：横幅高=容器高×0.52 钳 180–260dp（腾讯 0.56/200–280，
    // Emby 0.58/210–300）；横幅:右侧卡权重 1.9:1（Emby 1.85:1）间距 16dp；
    // 轮播池前 5（Emby 4）、12s 轮播，右侧两卡取池后条目不随轮播换；
    // 有横图铺满裁切，只有竖海报时 96px 小图模糊底+右侧完整竖海报（Fit 不裁）；
    // 左下眉标+标题 logo 艺术字（无 logo 衬线大字）+评分/元信息+简介，
    // 素材走 HeroArt TMDB 刮削（无字横图/logo/评分/年份/类型/时长）。
    private static int columnsForLayout(int layout) {
        return layout == Ui.HOME_TENCENT || layout == Ui.HOME_EMBY ? 5 : 6;
    }

    private boolean wideCards() {
        return homeLayout == Ui.HOME_TENCENT || homeLayout == Ui.HOME_EMBY;
    }

    /** 星河共影/设置中心类站源（照 A utilitySource）：不要横幅、不用刮削，原版海报墙。 */
    private boolean utilitySource() {
        String name = sourceBtn == null ? "" : sourceBtn.getText().toString();
        if (name.contains("星河") || name.contains("共影") || name.contains("设置中心"))
            return true;
        boolean hasSetting = false, hasMine = false;
        for (MovieSort.SortData c : categories) {
            String n = c.name == null ? "" : c.name;
            if (n.contains("站点设置") || n.contains("设置中心")) hasSetting = true;
            if (n.contains("我的关注") || n.contains("观看历史")) hasMine = true;
        }
        return hasSetting && hasMine;
    }

    /** 横幅候选下标：前 20 条里跳过文件夹/action/工具条目取真片，
     *  凯速类接口首页混排分类条目时不再整横幅被挡、刮削无从下手。 */
    private java.util.List<Integer> heroIndices() {
        java.util.List<Integer> out = new ArrayList<>();
        int n = Math.min(20, posterAdapter.getItemCount());
        for (int i = 0; i < n && out.size() < 8; i++) {
            Movie.Video v = posterAdapter.item(i);
            if (v == null || TextUtils.isEmpty(v.name) || TextUtils.isEmpty(v.id))
                continue;
            String sk = TextUtils.isEmpty(v.sourceKey) ? sourceKey : v.sourceKey;
            if (Ui.isFolder(v) || Ui.isActionItem(v, sk)) continue;
            out.add(i);
        }
        return out;
    }

    private boolean bannerAllowed() {
        if (homeLayout == Ui.HOME_POSTER_WALL || posterAdapter.getItemCount() == 0)
            return false;
        if (utilitySource()) return false;
        return !heroIndices().isEmpty();
    }

    private boolean bannerVisible() {
        return bannerRow != null && bannerRow.getVisibility() == View.VISIBLE;
    }

    private int heroPoolSize() {
        int count = heroIndices().size();
        if (count < 7) return Math.max(1, Math.min(count, 5));
        int pool = homeLayout == Ui.HOME_EMBY ? 4 : 5;
        return Math.max(1, Math.min(pool, count));
    }

    /** 右侧卡条目下标（照 A：池后取，条目少时从第 2 条取）。 */
    private int[] sideIndices() {
        java.util.List<Integer> hero = heroIndices();
        if (homeLayout == Ui.HOME_TENCENT || hero.size() <= 1) return new int[0];
        int want = homeLayout == Ui.HOME_EMBY ? 3 : 2;
        int start = hero.size() >= 7 ? heroPoolSize() : 1;
        int n = Math.min(want, hero.size() - start);
        if (n <= 0) return new int[0];
        int[] idx = new int[n];
        for (int i = 0; i < n; i++) idx[i] = hero.get(start + i);
        return idx;
    }

    private int sideVisibleCount() {
        if (!bannerVisible() || sideCol == null
                || sideCol.getVisibility() != View.VISIBLE) return 0;
        int n = 0;
        for (FrameLayout c : sideCards)
            if (c != null && c.getVisibility() == View.VISIBLE) n++;
        return n;
    }

    private int sideIndexOf(View v) {
        if (v == null) return -1;
        for (int i = 0; i < sideCards.length; i++)
            if (sideCards[i] == v) return i;
        return -1;
    }

    private boolean sideHasFocus() {
        return sideIndexOf(getCurrentFocus()) >= 0;
    }

    private int bannerHeightDp() {
        // 容器高≈720-18-48-14-46-8-24=562dp（根边距/头部/分类行/状态行）
        int container = 562;
        if (homeLayout == Ui.HOME_TENCENT)
            return Math.max(200, Math.min(280, Math.round(container * 0.56f)));
        if (homeLayout == Ui.HOME_EMBY)
            return Math.max(210, Math.min(300, Math.round(container * 0.58f)));
        return Math.max(180, Math.min(260, Math.round(container * 0.52f)));
    }

    private void clipRound(View v, float radiusDp) {
        v.setClipToOutline(true);
        v.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(View view, android.graphics.Outline o) {
                o.setRoundRect(0, 0, view.getWidth(), view.getHeight(),
                        Ui.dp(MainActivity.this, radiusDp));
            }
        });
    }

    private android.graphics.drawable.GradientDrawable grad(
            android.graphics.drawable.GradientDrawable.Orientation o, int... colors) {
        return new android.graphics.drawable.GradientDrawable(o, colors);
    }

    private void buildBanner() {
        bannerOverlay = new LinearLayout(this);
        bannerOverlay.setOrientation(LinearLayout.VERTICAL);
        bannerOverlay.setBackgroundColor(Ui.BG);
        bannerOverlay.setVisibility(View.GONE);
        bannerRow = new LinearLayout(this);
        bannerRow.setOrientation(LinearLayout.HORIZONTAL);
        bannerRow.setVisibility(View.GONE);

        bannerView = new FrameLayout(this);
        bannerView.setFocusable(true);
        bannerView.setFocusableInTouchMode(true);
        bannerView.setElevation(0);
        bannerView.setBackgroundColor(Ui.PANEL);
        bannerView.setContentDescription("推荐横幅，确认打开");
        clipRound(bannerView, 16);
        bannerImg = new ImageView(this);
        bannerImg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        bannerImg.setBackgroundColor(Ui.PANEL);
        bannerView.addView(bannerImg, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        bannerDim = new View(this);
        bannerDim.setBackgroundColor(android.graphics.Color.argb(140, 11, 14, 19));
        bannerView.addView(bannerDim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 左下安全区压暗：横向左暗右透 + 纵向下暗上透（照 A 两层渐变）
        View gradH = new View(this);
        gradH.setBackground(grad(android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                0xCC0B0E13, 0x660B0E13, 0x000B0E13));
        bannerView.addView(gradH, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        View gradV = new View(this);
        gradV.setBackground(grad(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                0x000B0E13, 0x000B0E13, 0x990B0E13));
        bannerView.addView(gradV, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 无横图时右侧完整竖海报：高=横幅-36dp，宽按 2:3，右距 36dp，圆角 12
        bannerPosterFit = new ImageView(this);
        bannerPosterFit.setScaleType(ImageView.ScaleType.FIT_CENTER);
        bannerPosterFit.setBackgroundColor(Ui.PANEL);
        clipRound(bannerPosterFit, 12);
        int fitH = bannerHeightDp() - 36;
        FrameLayout.LayoutParams fitLp = new FrameLayout.LayoutParams(
                Ui.dp(this, fitH * 2f / 3f), Ui.dp(this, fitH));
        fitLp.gravity = Gravity.CENTER_VERTICAL | Gravity.END;
        fitLp.rightMargin = Ui.dp(this, 36);
        bannerView.addView(bannerPosterFit, fitLp);

        bannerTexts = new LinearLayout(this);
        bannerTexts.setOrientation(LinearLayout.VERTICAL);
        bannerTexts.setPadding(Ui.dp(this, 36), 0, Ui.dp(this, 24), Ui.dp(this, 26));
        LinearLayout eyebrowRow = new LinearLayout(this);
        eyebrowRow.setOrientation(LinearLayout.HORIZONTAL);
        eyebrowRow.setGravity(Gravity.CENTER_VERTICAL);
        bannerEyebrowBar = new View(this);
        bannerEyebrowBar.setBackgroundColor(Ui.PINK);
        eyebrowRow.addView(bannerEyebrowBar, new LinearLayout.LayoutParams(
                Ui.dp(this, 3), Ui.dp(this, 15)));
        bannerEyebrow = Ui.text(this, "今日推荐", 14, Ui.PINK);
        bannerEyebrow.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        bannerEyebrow.setLetterSpacing(0.28f);
        LinearLayout.LayoutParams ebLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ebLp.leftMargin = Ui.dp(this, 9);
        eyebrowRow.addView(bannerEyebrow, ebLp);
        bannerTexts.addView(eyebrowRow);
        bannerLogo = new ImageView(this);
        bannerLogo.setScaleType(ImageView.ScaleType.FIT_START);
        bannerLogo.setVisibility(View.GONE);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 62));
        logoLp.topMargin = Ui.dp(this, 8);
        bannerTexts.addView(bannerLogo, logoLp);
        bannerTitle = Ui.text(this, "", 39, Ui.TEXT);
        bannerTitle.setTypeface(android.graphics.Typeface.create(
                android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD));
        bannerTitle.setLetterSpacing(0.04f);
        bannerTitle.setMaxLines(2);
        bannerTitle.setGravity(Gravity.CENTER_VERTICAL);
        bannerTitle.setEllipsize(TextUtils.TruncateAt.END);
        bannerTitle.setShadowLayer(Ui.dp(this, 6), 0, Ui.dp(this, 1),
                android.graphics.Color.argb(153, 0, 0, 0));
        // logo 与标题字同占 62dp 高槽位：换片/logo 出图/失败退字都不跳高
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 62));
        titleLp.topMargin = Ui.dp(this, 8);
        bannerTexts.addView(bannerTitle, titleLp);
        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        bannerRating = Ui.text(this, "", 16, Ui.focusColor());
        bannerRating.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        bannerRating.setSingleLine(true);
        metaRow.addView(bannerRating);
        bannerMeta = Ui.text(this, "", 14, 0xE0FFFFFF);
        bannerMeta.setSingleLine(true);
        bannerMeta.setEllipsize(TextUtils.TruncateAt.END);
        metaRow.addView(bannerMeta, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = Ui.dp(this, 9);
        bannerTexts.addView(metaRow, metaLp);
        bannerIntro = Ui.text(this, "", 13.5f, 0xD9FFFFFF);
        bannerIntro.setTypeface(android.graphics.Typeface.SERIF);
        bannerIntro.setMaxLines(2);
        bannerIntro.setEllipsize(TextUtils.TruncateAt.END);
        bannerIntro.setLineSpacing(0, 1.4f);
        LinearLayout.LayoutParams introLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        introLp.topMargin = Ui.dp(this, 7);
        bannerTexts.addView(bannerIntro, introLp);
        FrameLayout.LayoutParams textsLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 480), ViewGroup.LayoutParams.WRAP_CONTENT);
        textsLp.gravity = Gravity.BOTTOM | Gravity.START;
        bannerView.addView(bannerTexts, textsLp);
        View ring = new View(this);
        ring.setBackground(Ui.posterFrame(this));
        ring.setDuplicateParentStateEnabled(true);
        bannerView.addView(ring, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        bannerView.setOnClickListener(v -> {
            if (posterAdapter.getItemCount() == 0) return;
            java.util.List<Integer> hi = heroIndices();
            if (hi.isEmpty()) return;
            int pos = hi.get(Math.min(heroIndex, hi.size() - 1));
            openPosterItem(posterAdapter.item(pos), pos, bannerView);
        });
        bannerView.setOnLongClickListener(v -> {
            if (posterAdapter.getItemCount() == 0) return false;
            java.util.List<Integer> hi = heroIndices();
            if (hi.isEmpty()) return false;
            Movie.Video item = posterAdapter.item(
                    hi.get(Math.min(heroIndex, hi.size() - 1)));
            if (Ui.isFolder(item) || TextUtils.isEmpty(item.name)) return false;
            Intent it = new Intent(this, SearchActivity.class);
            it.putExtra("keyword", item.name);
            startActivity(it);
            return true;
        });
        bannerRow.addView(bannerView, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1.9f));

        sideCol = new LinearLayout(this);
        sideCol.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < 3; i++) {
            FrameLayout card = buildSideCard(i);
            sideCards[i] = card;
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            if (i > 0) clp.topMargin = Ui.dp(this, 16);
            sideCol.addView(card, clp);
        }
        LinearLayout.LayoutParams sideLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        sideLp.leftMargin = Ui.dp(this, 16);
        bannerRow.addView(sideCol, sideLp);

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, bannerHeightDp()));
        rowLp.topMargin = Ui.dp(this, 10);
        bannerOverlay.addView(bannerRow, rowLp);

        sectionTitle = Ui.text(this, "热播推荐", 17, Ui.TEXT);
        sectionTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        sectionTitle.setVisibility(View.GONE);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = Ui.dp(this, 14);
        stLp.leftMargin = Ui.dp(this, 2);
        bannerOverlay.addView(sectionTitle, stLp);
    }

    private FrameLayout buildSideCard(int i) {
        FrameLayout card = new FrameLayout(this);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setElevation(0);
        card.setBackgroundColor(Ui.PANEL);
        clipRound(card, 14);
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        img.setBackgroundColor(Ui.PANEL);
        card.addView(img, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        View g = new View(this);
        g.setBackground(grad(android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                0x000B0E13, 0x000B0E13, 0xD90B0E13));
        card.addView(g, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 14), Ui.dp(this, 12));
        ImageView logo = new ImageView(this);
        logo.setScaleType(ImageView.ScaleType.FIT_START);
        logo.setVisibility(View.GONE);
        texts.addView(logo, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 40)));
        TextView title = Ui.text(this, "", 21, Ui.TEXT);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setTypeface(android.graphics.Typeface.create(
                android.graphics.Typeface.SERIF, android.graphics.Typeface.BOLD));
        title.setLetterSpacing(0.05f);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setShadowLayer(Ui.dp(this, 4), 0, Ui.dp(this, 1),
                android.graphics.Color.argb(153, 0, 0, 0));
        // logo 与标题字同占 40dp 高槽位，互换不跳高
        texts.addView(title, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 40)));
        LinearLayout metaRow = new LinearLayout(this);
        metaRow.setOrientation(LinearLayout.HORIZONTAL);
        metaRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView rating = Ui.text(this, "", 14, Ui.focusColor());
        rating.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        rating.setSingleLine(true);
        metaRow.addView(rating);
        TextView meta = Ui.text(this, "", 12.5f, 0xE0FFFFFF);
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        metaRow.addView(meta, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = Ui.dp(this, 4);
        texts.addView(metaRow, metaLp);
        FrameLayout.LayoutParams textsLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        textsLp.gravity = Gravity.BOTTOM | Gravity.START;
        card.addView(texts, textsLp);
        View ring = new View(this);
        ring.setBackground(Ui.posterFrame(this));
        ring.setDuplicateParentStateEnabled(true);
        card.addView(ring, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        sideImgs[i] = img;
        sideLogos[i] = logo;
        sideTitles[i] = title;
        sideRatings[i] = rating;
        sideMetas[i] = meta;
        card.setOnClickListener(v -> {
            int[] idx = sideIndices();
            if (i < idx.length) openPosterItem(posterAdapter.item(idx[i]), idx[i], card);
        });
        card.setOnLongClickListener(v -> {
            int[] idx = sideIndices();
            if (i >= idx.length) return false;
            Movie.Video item = posterAdapter.item(idx[i]);
            if (Ui.isFolder(item) || TextUtils.isEmpty(item.name)) return false;
            Intent it = new Intent(this, SearchActivity.class);
            it.putExtra("keyword", item.name);
            startActivity(it);
            return true;
        });
        return card;
    }

    private String stripHtml(String s) {
        return s == null ? "" : Ui.stripTags(s).trim();
    }

    private String joinMeta(String... parts) {
        List<String> out = new ArrayList<>();
        for (String p : parts) if (p != null && !p.trim().isEmpty()) out.add(p.trim());
        return TextUtils.join(" · ", out);
    }

    private void loadImg(ImageView iv, String raw, int wPx, int hPx) {
        loadImg(iv, raw, wPx, hPx, false);
    }

    private void loadImg(ImageView iv, String raw, int wPx, int hPx,
                         boolean fit) {
        // 同图去重：横幅 12 秒轮播/onResume 重填时图没变不重发 Glide。
        // 失败回调里退源图也走这里：页面已销毁/视图为空绝不崩
        // （真机崩溃栈：Glide onLoadFailed→本页 lambda 里崩）。
        try {
            if (iv == null || isFinishing() || isDestroyed()) return;
            if (fit) Ui.loadImageFit(this, iv, raw, wPx, hPx, 0);
            else Ui.loadPoster(this, iv, raw, wPx, hPx);
        } catch (Throwable ignored) {}
    }

    /**
     * 横幅/右小卡图：刮削图优先，加载失败退源封面，绝不留深蓝占位块。
     * 旧版选了刮削横图就只打这一张（Glide/catvod 客户端打 TMDB 图床
     * 本就易全灭），失败后占位 PANEL 深蓝块常挂，源封面明明有图也不用
     * ——真机右小卡蓝屏块即此。TMDB 图改直连优先（与 API 同一条路，
     * 照 Ui.loadDirectImage 口径），直连+代理+Glide 全灭才退源封面；
     * 失败地址记 3 分钟，轮播重填直接走源封面，过期自动重试刮削图。
     */
    private void loadHeroImg(ImageView iv, String primary, String fallbackPic,
                             int wPx, int hPx) {
        loadHeroImg(iv, primary, fallbackPic, wPx, hPx, false);
    }

    private void loadHeroImg(ImageView iv, String primary, String fallbackPic,
                             int wPx, int hPx, boolean fit) {
        try { loadHeroImgInner(iv, primary, fallbackPic, wPx, hPx, fit); }
        catch (Throwable ignored) {}
    }

    private void loadHeroImgInner(ImageView iv, String primary,
                                  String fallbackPic, int wPx, int hPx,
                                  boolean fit) {
        String fb = fallbackPic == null ? "" : fallbackPic;
        if (primary == null || primary.isEmpty() || primary.equals(fb)) {
            loadImg(iv, fb, wPx, hPx, fit);
            return;
        }
        Long badAt = heroImgBad.get(primary);
        if (badAt != null && System.currentTimeMillis() - badAt < 180_000L) {
            if (!fb.isEmpty()) { loadImg(iv, fb, wPx, hPx, fit); return; }
        }
        if (primary.contains("/t/p/")) {
            // 字是本地数据立刻画、刮削图要等下载：图没在内存里时先垫
            // 源封面（海报墙同图多半已缓存），刮削图到了再换，不留
            // 深蓝块干等。垫底走裸 Glide 不带失败回调，避免失败链
            // 反过来抢直连标记；直连成功会取消垫底请求防后到覆盖。
            if (!fb.isEmpty() && !Ui.hasDirectCached(primary, wPx, hPx)) {
                Object fbModel = Ui.picModel(fb);
                if (fbModel != null) {
                    com.bumptech.glide.RequestBuilder<
                            android.graphics.drawable.Drawable> pad =
                            Glide.with(this).load(fbModel)
                            .override(Ui.imgDim(Math.max(1, wPx)), Ui.imgDim(Math.max(1, hPx)))
                            .dontAnimate();
                    pad = fit ? pad.fitCenter() : pad.centerCrop();
                    pad.placeholder(new android.graphics.drawable
                                    .ColorDrawable(fit
                                            ? android.graphics.Color.TRANSPARENT
                                            : Ui.PANEL))
                            .into(iv);
                }
            }
            Ui.loadDirectImage(this, iv, primary, wPx, hPx, () -> {
                try {
                    heroImgBad.put(primary, System.currentTimeMillis());
                    if (!fb.isEmpty() && !isFinishing() && !isDestroyed())
                        loadImg(iv, fb, wPx, hPx, fit);
                } catch (Throwable ignored) {}
            });
        } else {
            loadImg(iv, primary, wPx, hPx, fit);
        }
    }

    /** logo 加载失败退回文字标题，不留空标题区。 */
    private void loadLogoOrTitle(ImageView logoIv, TextView titleIv,
                                 String logo, int wPx, int hPx) {
        try { loadLogoOrTitleInner(logoIv, titleIv, logo, wPx, hPx); }
        catch (Throwable ignored) {}
    }

    private void loadLogoOrTitleInner(ImageView logoIv, TextView titleIv,
                                      String logo, int wPx, int hPx) {
        // 换片先清旧 logo 并藏起，只显新标题字（同高槽位不跳）：
        // 旧版旧 logo 还挂着压在新标题上方，logo 出图才换。
        try { Glide.with(this).clear(logoIv); } catch (Throwable ignored) {}
        logoIv.setImageDrawable(null);
        logoIv.setVisibility(View.GONE);
        titleIv.setVisibility(View.VISIBLE);
        Ui.loadDirectImage(this, logoIv, logo, wPx, hPx, () -> {
            if (isFinishing() || isDestroyed()) return;
            logoIv.setVisibility(View.GONE);
            titleIv.setVisibility(View.VISIBLE);
        }, () -> {
            if (isFinishing() || isDestroyed()) return;
            logoIv.setVisibility(View.VISIBLE);
            titleIv.setVisibility(View.GONE);
        });
    }


    /** 覆盖层高 = 10 + 横幅高 + 14 + 分区标题行高；海报墙 paddingTop 同步让位。 */
    private int bannerOverlayHeightPx() {
        if (!bannerVisible()) return 0;
        return Ui.dp(this, 10 + bannerHeightDp() + 14 + 26);
    }

    private void syncBannerPadding() {
        if (posterGrid == null) return;
        int top = bannerOverlayHeightPx();
        if (posterGrid.getPaddingTop() != top) {
            posterGrid.setPadding(posterGrid.getPaddingLeft(), top,
                    posterGrid.getPaddingRight(), posterGrid.getPaddingBottom());
        }
        syncBannerOverlay();
    }

    /** 下翻海报：大海报覆盖层按海报墙实际滚动量上移，滚过头就完全离开；
     *  只改 translationY，不触发布局/重绘整页，保流畅。 */
    private void syncBannerOverlay() {
        if (bannerOverlay == null || posterGrid == null) return;
        if (!bannerVisible()) { bannerOverlay.setTranslationY(0); return; }
        GridLayoutManager lm = (GridLayoutManager) posterGrid.getLayoutManager();
        if (lm == null) return;
        int first = lm.findFirstVisibleItemPosition();
        if (first < 0) { bannerOverlay.setTranslationY(0); return; }
        View child = lm.findViewByPosition(first);
        if (child == null) return;
        RecyclerView.LayoutParams lp =
                (RecyclerView.LayoutParams) child.getLayoutParams();
        int rowH = child.getHeight() + lp.topMargin + lp.bottomMargin;
        int scroll = (first / Math.max(1, columns)) * rowH
                + posterGrid.getPaddingTop() + lp.topMargin - child.getTop();
        int h = bannerOverlayHeightPx();
        bannerOverlay.setTranslationY(-Math.max(0, Math.min(h, scroll)));
    }

    /** 回到顶部并让大海报完整回来（上键回横幅/分类时）。 */
    private void scrollGridTop() {
        if (posterGrid != null) posterGrid.scrollToPosition(0);
        if (bannerOverlay != null) bannerOverlay.setTranslationY(0);
    }

    private void updateBanner() {
        // 横幅刷新隔离：数据回调刷横幅异常只放弃这一帧，不崩首页
        try { updateBannerInner(); } catch (Throwable ignored) {}
    }

    private void updateBannerInner() {
        if (bannerRow == null) return;
        if (!bannerAllowed()) {
            // 隐藏前救焦点：焦点在横幅/右卡上先落海报/分类，
            // 不让系统把焦点甩回「首页」闪一帧。
            View curFocus = getCurrentFocus();
            if (curFocus == bannerView || sideIndexOf(curFocus) >= 0) {
                if (posterAdapter.getItemCount() > 0) focusPoster(0);
                else if (!categories.isEmpty()) focusFirstCategory();
                else sourceBtn.requestFocus();
            }
            bannerRow.setVisibility(View.GONE);
            if (bannerOverlay != null) bannerOverlay.setVisibility(View.GONE);
            if (sectionTitle != null) sectionTitle.setVisibility(View.GONE);
            syncBannerPadding();
            return;
        }
        heroIndex = Math.max(0, Math.min(heroIndex, heroPoolSize() - 1));
        // 内容签名没变直接返回：onResume/applyHomeLayout/setItems 高频
        // 调到这里，旧版每次都改布局参数+整横幅重填图（整横幅重刷）。
        // 刮削素材还没到时不跳过，保留 HeroArt.load 重试机会。
        {
            java.util.List<Integer> hi = heroIndices();
            if (!hi.isEmpty()) {
                Movie.Video hv = posterAdapter.item(
                        hi.get(Math.min(heroIndex, hi.size() - 1)));
                HeroArt ha = HeroArt.cached(this, sourceKey, hv);
                StringBuilder sb = new StringBuilder();
                sb.append(homeLayout).append('|').append(sourceKey).append('|')
                        .append(categoryIndex >= 0
                                && categoryIndex < categories.size()
                                ? categories.get(categoryIndex).name : "")
                        .append('|').append(heroIndex).append('|')
                        .append(bannerPicLandscape).append('|')
                        .append(HeroArt.keyOf(sourceKey, hv)).append('|')
                        .append(hv.pic).append('|').append(hv.name).append('|')
                        .append(hv.note).append('|').append(hv.yearText)
                        .append('|').append(hv.type).append('|')
                        .append(hv.area).append('|').append(hv.backdrop)
                        .append('|')
                        .append(ha == null ? "" : ha.backdrop + ha.logo
                                + ha.poster + ha.rating + ha.tagline);
                boolean artPending = ha == null && HeroArt.active();
                for (int idx : sideIndices()) {
                    Movie.Video sv = posterAdapter.item(idx);
                    HeroArt sa = HeroArt.cached(this, sourceKey, sv);
                    if (sa == null && HeroArt.active()) artPending = true;
                    sb.append('|').append(HeroArt.keyOf(sourceKey, sv))
                            .append(sv.pic).append(sv.name).append(sv.note)
                            .append(sv.backdrop)
                            .append(sa == null ? "" : sa.backdrop + sa.logo);
                }
                String sig = sb.toString();
                if (!artPending && sig.equals(bannerSignature)
                        && bannerRow.getVisibility() == View.VISIBLE) return;
                bannerSignature = sig;
            }
        }
        bannerRow.setVisibility(View.VISIBLE);
        if (bannerOverlay != null) bannerOverlay.setVisibility(View.VISIBLE);
        // 行高/权重按档位（照 A）
        LinearLayout.LayoutParams rowLp =
                (LinearLayout.LayoutParams) bannerRow.getLayoutParams();
        rowLp.height = Ui.dp(this, bannerHeightDp());
        bannerRow.setLayoutParams(rowLp);
        LinearLayout.LayoutParams blp =
                (LinearLayout.LayoutParams) bannerView.getLayoutParams();
        blp.weight = homeLayout == Ui.HOME_TENCENT ? 1f
                : homeLayout == Ui.HOME_EMBY ? 1.85f : 1.9f;
        bannerView.setLayoutParams(blp);
        int fitH = bannerHeightDp() - 36;
        FrameLayout.LayoutParams fitLp =
                (FrameLayout.LayoutParams) bannerPosterFit.getLayoutParams();
        fitLp.width = Ui.dp(this, fitH * 2f / 3f);
        fitLp.height = Ui.dp(this, fitH);
        bannerPosterFit.setLayoutParams(fitLp);
        // 文字区宽：横幅宽的 60%（腾讯 52%，无横图 56%），按 1280 画布算
        float contentW = 1280f - Ui.EDGE_DP * 2;
        float bannerW = homeLayout == Ui.HOME_TENCENT || sideIndices().length == 0
                ? contentW : (contentW - 16f) * blp.weight / (blp.weight + 1f);
        FrameLayout.LayoutParams textsLp =
                (FrameLayout.LayoutParams) bannerTexts.getLayoutParams();
        textsLp.width = Ui.dp(this, bannerW
                * (homeLayout == Ui.HOME_TENCENT ? 0.52f : 0.60f));
        bannerTexts.setLayoutParams(textsLp);
        // 眉标按档位
        // 眉标颜色口径统一跟焦点框（粉框=粉/白框=白），不按档位绿/橙/粉各一份
        bannerEyebrow.setText(homeLayout == Ui.HOME_EMBY
                ? "EMBY · 今日放映" : "今日推荐");
        bannerEyebrow.setTextColor(Ui.focusColor());
        bannerEyebrowBar.setBackgroundColor(Ui.focusColor());
        if (sectionTitle != null) {
            sectionTitle.setVisibility(View.VISIBLE);
            String t = categoryIndex >= 0 && categoryIndex < categories.size()
                    ? categories.get(categoryIndex).name : "";
            sectionTitle.setText(TextUtils.isEmpty(t) ? "热播推荐" : t);
        }

        syncBannerPadding();
        java.util.List<Integer> heroIdx = heroIndices();
        Movie.Video v = posterAdapter.item(heroIdx.get(
                Math.min(heroIndex, heroIdx.size() - 1)));
        String key = HeroArt.keyOf(sourceKey, v);
        if (!key.equals(bannerItemKey)) {
            bannerItemKey = key;
            bannerPicLandscape = false;
        }
        HeroArt art = HeroArt.cached(this, sourceKey, v);
        fillBanner(v, art);
        int[] sides = sideIndices();
        // 右卡隐藏前救焦点：焦点在将隐藏的右卡上先落横幅/剩余右卡
        int focusedSide = sideIndexOf(getCurrentFocus());
        if (focusedSide >= sides.length) {
            if (sides.length > 0) sideCards[sides.length - 1].requestFocus();
            else bannerView.requestFocus();
        }
        sideCol.setVisibility(sides.length == 0 ? View.GONE : View.VISIBLE);
        for (int i = 0; i < sideCards.length; i++) {
            if (i < sides.length) {
                sideCards[i].setVisibility(View.VISIBLE);
                Movie.Video sv = posterAdapter.item(sides[i]);
                fillSide(i, sv, HeroArt.cached(this, sourceKey, sv));
            } else {
                sideCards[i].setVisibility(View.GONE);
            }
        }
        // 刮削：横幅池 + 右侧卡（照 A，只查这些，下方海报行不跑网络）
        List<Movie.Video> heroItems = new ArrayList<>();
        // 当前张排第一刮（旧版从池头刮，轮播到中间时当前张反而排
        // 后面等），再按轮播顺序往后，右侧卡最后。
        int pool = Math.min(heroPoolSize(), heroIdx.size());
        for (int n = 0; n < pool; n++)
            heroItems.add(posterAdapter.item(
                    heroIdx.get((heroIndex + n) % pool)));
        for (int idx : sides) heroItems.add(posterAdapter.item(idx));
        // 已刮到的下一张横图/logo 先预取进内存+落盘，12 秒轮播
        // 轮到它时图字一起出，不再字先出图慢慢来。
        for (int n = 1; n < (Ui.lite32() ? Math.min(pool, 2) : pool); n++) {
            HeroArt na = HeroArt.cached(this, sourceKey, heroItems.get(n));
            if (na != null) {
                if (!na.backdrop.isEmpty())
                    Ui.prefetchDirectImage(this, na.backdrop, bwPrefetch(), bhPrefetch());
                if (!na.logo.isEmpty())
                    Ui.prefetchDirectImage(this, na.logo, 720, 200);
            }
        }
        HeroArt.Callback heroCallback = (k, a) -> {
            // 流畅：刮削逐部回来只刷对应那张卡，不整行重载图片
            if (isFinishing() || isDestroyed() || !bannerVisible()) return;
            if (k.equals(bannerItemKey)) {
                java.util.List<Integer> hi = heroIndices();
                if (!hi.isEmpty()) fillBanner(posterAdapter.item(
                        hi.get(Math.min(heroIndex, hi.size() - 1))), a);
                return;
            }
            // 池里非当前张刮到了先预取图，轮播轮到秒出（右侧卡
            // 尺寸不同不预取，免得同图占两份内存）
            java.util.List<Integer> poolIdx = heroIndices();
            for (int n = 0; n < Math.min(heroPoolSize(), poolIdx.size()); n++) {
                if (Ui.lite32() && n != (heroIndex + 1) % Math.max(1, poolIdx.size()))
                    continue; // 轻量档回调只预取下一张，不整池白解码
                if (k.equals(HeroArt.keyOf(sourceKey,
                        posterAdapter.item(poolIdx.get(n))))) {
                    Ui.prefetchDirectImage(this, a.backdrop,
                            bwPrefetch(), bhPrefetch());
                    Ui.prefetchDirectImage(this, a.logo, 720, 200);
                    break;
                }
            }
            int[] idx = sideIndices();
            for (int i = 0; i < idx.length; i++) {
                if (k.equals(HeroArt.keyOf(sourceKey, posterAdapter.item(idx[i])))) {
                    fillSide(i, posterAdapter.item(idx[i]), a);
                    return;
                }
            }
        };
        // 首批海报优先：当前横幅立即刮，其余横幅/右侧卡延后分批，
        // 不与分类列表和海报图片抢带宽；同批只排一次延后任务。
        HeroArt.load(this, sourceKey,
                heroItems.subList(0, 1), heroCallback);
        if (heroItems.size() > 1) {
            String sig = sourceKey + "|" + HeroArt.keyOf(sourceKey, heroItems.get(0))
                    + "|" + heroItems.size();
            if (!sig.equals(heroBatchSignature)) {
                heroBatchSignature = sig;
                java.util.List<Movie.Video> rest =
                        new ArrayList<>(heroItems.subList(1, heroItems.size()));
                String batchSource = sourceKey;
                main.postDelayed(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (!batchSource.equals(sourceKey)) return;
                    HeroArt.load(this, batchSource, rest, heroCallback);
                }, Ui.lite32() ? 6000 : 4000);
            }
        }
    }

    private int bwPrefetch() {
        float contentW = 1280f - Ui.EDGE_DP * 2;
        float weight = homeLayout == Ui.HOME_TENCENT ? 1f
                : homeLayout == Ui.HOME_EMBY ? 1.85f : 1.9f;
        float bannerWDp = homeLayout == Ui.HOME_TENCENT
                || sideIndices().length == 0
                ? contentW : (contentW - 16f) * weight / (weight + 1f);
        return Math.min(1600, Ui.dp(this, bannerWDp));
    }

    private int bhPrefetch() {
        return Math.min(1600, Ui.dp(this, bannerHeightDp()));
    }

    private void fillBanner(Movie.Video v, HeroArt art) {
        String name = v.name == null ? "" : v.name;
        String backdrop = art != null && !art.backdrop.isEmpty() ? art.backdrop
                : (v.backdrop == null ? "" : v.backdrop);
        boolean fullBleed = !backdrop.isEmpty() || bannerPicLandscape;
        int densityPx = Math.max(1, Ui.dp(this, 1));
        float contentW = 1280f - Ui.EDGE_DP * 2;
        float weight = homeLayout == Ui.HOME_TENCENT ? 1f
                : homeLayout == Ui.HOME_EMBY ? 1.85f : 1.9f;
        float bannerWDp = homeLayout == Ui.HOME_TENCENT || sideIndices().length == 0
                ? contentW : (contentW - 16f) * weight / (weight + 1f);
        int bw = Math.min(1600, Ui.dp(this, bannerWDp));
        int bh = Math.min(1600, Ui.dp(this, bannerHeightDp()));
        if (fullBleed) {
            bannerDim.setVisibility(View.GONE);
            bannerPosterFit.setVisibility(View.GONE);
            loadHeroImg(bannerImg, !backdrop.isEmpty() ? backdrop : v.pic,
                    (v.pic != null && !v.pic.equals(backdrop)) ? v.pic
                            : (art != null ? art.poster : ""), bw, bh);
        } else {
            // 只有竖海报：刮到的竖海报优先（照 A hero=backdrop 空退 poster），
            // 96px 小图拉满作柔底 + 压暗，右侧完整竖海报 Fit 不裁
            String poster = art != null && !art.poster.isEmpty() ? art.poster : v.pic;
            bannerDim.setVisibility(View.VISIBLE);
            bannerPosterFit.setVisibility(View.VISIBLE);
            loadHeroImg(bannerImg, poster, v.pic, 96 * densityPx, 96 * densityPx);
            Object model = Ui.picModel(poster);
            String fitKey = "fit|" + poster;
            if (model == null) {
                // 刮削竖海报为空/无效退源图，不留蓝块
                bannerPosterFit.setTag(null);
                if (!TextUtils.isEmpty(v.pic) && !v.pic.equals(poster)) {
                    int fh = bannerHeightDp() - 36;
                    Ui.loadImageFit(this, bannerPosterFit, v.pic,
                            Ui.dp(this, fh * 2f / 3f), Ui.dp(this, fh));
                } else {
                    Glide.with(this).clear(bannerPosterFit);
                    bannerPosterFit.setImageDrawable(null);
                }
            } else if (fitKey.equals(bannerPosterFit.getTag())
                    && bannerPosterFit.getDrawable() != null) {
                // 同图已出图不重发 Glide（轮播/onResume 重填时）
            } else {
                bannerPosterFit.setTag(fitKey);
                int fitH = bannerHeightDp() - 36;
                Glide.with(this).load(model)
                        .override(Ui.imgDim(Ui.dp(this, fitH * 2f / 3f)), Ui.imgDim(Ui.dp(this, fitH)))
                        .placeholder(new android.graphics.drawable.ColorDrawable(Ui.PANEL))
                        .error(new android.graphics.drawable.ColorDrawable(
                                android.graphics.Color.TRANSPARENT))
                        .dontAnimate().fitCenter()
                        .listener(new com.bumptech.glide.request.RequestListener<
                                android.graphics.drawable.Drawable>() {
                            @Override public boolean onLoadFailed(
                                    com.bumptech.glide.load.engine.GlideException e,
                                    Object m,
                                    com.bumptech.glide.request.target.Target<
                                            android.graphics.drawable.Drawable> t,
                                    boolean first) {
                                if (fitKey.equals(bannerPosterFit.getTag())) {
                                    bannerPosterFit.setTag(null);
                                    // 竖海报失败退源图，不留 PANEL 蓝块
                                    if (!TextUtils.isEmpty(v.pic)
                                            && !v.pic.equals(poster)
                                            && !isFinishing() && !isDestroyed()) {
                                        int fh = bannerHeightDp() - 36;
                                        bannerPosterFit.post(() ->
                                                Ui.loadImageFit(MainActivity.this,
                                                        bannerPosterFit, v.pic,
                                                        Ui.dp(MainActivity.this,
                                                                fh * 2f / 3f),
                                                        Ui.dp(MainActivity.this, fh)));
                                    }
                                }
                                return false;
                            }
                            @Override public boolean onResourceReady(
                                    android.graphics.drawable.Drawable d, Object m,
                                    com.bumptech.glide.request.target.Target<
                                            android.graphics.drawable.Drawable> t,
                                    com.bumptech.glide.load.DataSource ds, boolean first) {
                                // pic 本身是横图（>=1.2）就铺满，不走竖海报排版
                                if (d.getIntrinsicWidth() > 0 && d.getIntrinsicHeight() > 0
                                        && (float) d.getIntrinsicWidth()
                                                / d.getIntrinsicHeight() >= 1.2f
                                        && !bannerPicLandscape) {
                                    bannerPicLandscape = true;
                                    bannerSignature = "";
                                    bannerPosterFit.post(MainActivity.this::updateBanner);
                                }
                                return false;
                            }
                        })
                        .into(bannerPosterFit);
            }
        }
        // 标题：刮到官方 logo 艺术字就用 logo，没有退回衬线大字（照 A 字号档）
        String logo = art == null ? "" : art.logo;
        if (!logo.isEmpty()) {
            // 先藏旧 logo 只显标题字，logo 出图再换（同高槽位）
            bannerLogo.setVisibility(View.GONE);
            bannerTitle.setText(name);
            bannerTitle.setTextSize(Ui.sp(this, name.length() > 22 ? 27
                    : name.length() > 13 ? 32 : 39));
            bannerTitle.setVisibility(View.VISIBLE);
            loadLogoOrTitle(bannerLogo, bannerTitle, logo, 720, 200);
        } else {
            try { Glide.with(this).clear(bannerLogo); } catch (Throwable ignored) {}
            bannerLogo.setImageDrawable(null);
            bannerLogo.setVisibility(View.GONE);
            bannerTitle.setVisibility(View.VISIBLE);
            bannerTitle.setText(name);
            float size = name.length() > 22 ? 27 : name.length() > 13 ? 32 : 39;
            bannerTitle.setTextSize(Ui.sp(this, size));
            bannerTitle.setLineSpacing(0, 1.18f);
        }
        String rating = art != null && !art.rating.isEmpty() ? "★ " + art.rating
                : stripHtml(v.note);
        bannerRating.setTextColor(Ui.focusColor());
        bannerRating.setText(rating);
        bannerRating.setVisibility(rating.isEmpty() ? View.GONE : View.VISIBLE);
        String meta = joinMeta(
                art != null && !art.year.isEmpty() ? art.year
                        : (!TextUtils.isEmpty(v.yearText) ? v.yearText
                                : (v.year > 0 ? String.valueOf(v.year) : "")),
                art != null && !art.genres.isEmpty() ? art.genres : v.type,
                art != null && !art.runtime.isEmpty() ? art.runtime : v.area);
        bannerMeta.setText(rating.isEmpty() || meta.isEmpty() ? meta : "  ·  " + meta);
        bannerMeta.setVisibility(meta.isEmpty() ? View.GONE : View.VISIBLE);
        String intro = art != null && !art.tagline.isEmpty() ? art.tagline
                : (art != null ? art.overview : "");
        bannerIntro.setText(intro);
        bannerIntro.setVisibility(intro.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void fillSide(int i, Movie.Video v, HeroArt art) {
        String backdrop = art != null && !art.backdrop.isEmpty() ? art.backdrop
                : (v.backdrop == null ? "" : v.backdrop);
        String poster = art != null && !art.poster.isEmpty() ? art.poster : v.pic;
        // 右卡就铺满：有横图用横图，没有用海报，整卡 CENTER_CROP，
        // 不柔底、不前景小图，卡尺寸/比例/焦点/文字不动。
        String primary = !backdrop.isEmpty() ? backdrop : poster;
        String fallback = v.pic != null && !v.pic.equals(primary) ? v.pic
                : (art != null && !art.poster.equals(primary) ? art.poster : "");
        int sideCount = Math.max(1, sideIndices().length);
        int cardH = (bannerHeightDp() - 16 * (sideCount - 1)) / sideCount;
        float contentW = 1280f - Ui.EDGE_DP * 2;
        float weight = homeLayout == Ui.HOME_EMBY ? 1.85f : 1.9f;
        float cardWDp = (contentW - 16f) / (weight + 1f);
        loadHeroImg(sideImgs[i], primary, fallback,
                Math.min(1280, Ui.dp(this, cardWDp)),
                Math.min(1280, Ui.dp(this, cardH)));
        String name = v.name == null ? "" : v.name;
        String logo = art == null ? "" : art.logo;
        if (!logo.isEmpty()) {
            sideLogos[i].setVisibility(View.GONE);
            sideTitles[i].setText(name);
            sideTitles[i].setTextSize(Ui.sp(this, name.length() > 18 ? 16
                    : name.length() > 11 ? 18 : 21));
            sideTitles[i].setVisibility(View.VISIBLE);
            loadLogoOrTitle(sideLogos[i], sideTitles[i], logo, 480, 160);
        } else {
            try { Glide.with(this).clear(sideLogos[i]); } catch (Throwable ignored) {}
            sideLogos[i].setImageDrawable(null);
            sideLogos[i].setVisibility(View.GONE);
            sideTitles[i].setVisibility(View.VISIBLE);
            sideTitles[i].setText(name);
            sideTitles[i].setTextSize(Ui.sp(this,
                    name.length() > 18 ? 16 : name.length() > 11 ? 18 : 21));
            sideTitles[i].setLineSpacing(0, 1.18f);
        }
        String rating = art != null && !art.rating.isEmpty() ? "★ " + art.rating
                : stripHtml(v.note);
        sideRatings[i].setTextColor(Ui.focusColor());
        sideRatings[i].setText(rating);
        sideRatings[i].setVisibility(rating.isEmpty() ? View.GONE : View.VISIBLE);
        String meta = joinMeta(
                art != null && !art.year.isEmpty() ? art.year
                        : (!TextUtils.isEmpty(v.yearText) ? v.yearText
                                : (v.year > 0 ? String.valueOf(v.year) : "")),
                art != null && !art.genres.isEmpty() ? art.genres : v.type,
                art != null && !art.runtime.isEmpty() ? art.runtime : v.area);
        sideMetas[i].setText(rating.isEmpty() || meta.isEmpty() ? meta : "  ·  " + meta);
        sideMetas[i].setVisibility(meta.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** 档位真切换：列数、横竖卡比例、横幅有无一起换；设置页改完回来 onResume 生效。 */
    private void applyHomeLayout(boolean force) {
        int layout = Ui.homeLayout();
        if (!force && layout == homeLayout) { updateBanner(); return; }
        homeLayout = layout;
        columns = columnsForLayout(layout);
        if (posterGrid != null) {
            GridLayoutManager lm2 = new GridLayoutManager(this, columns);
            lm2.setInitialPrefetchItemCount(Ui.lite32() ? columns / 2 : columns);
            posterGrid.setLayoutManager(lm2);
            posterGrid.setItemViewCacheSize(Ui.lite32() ? columns : columns * 2);
            posterGrid.getRecycledViewPool().clear();
            if (posterAdapter != null) {
                posterGrid.setAdapter(posterAdapter);
                posterAdapter.notifyDataSetChanged();
            }
        }
        heroIndex = 0;
        bannerItemKey = "";
        bannerSignature = "";
        updateBanner();
    }

    /** 海报/横幅共用打开：文件夹下钻、action 条目执行、普通条目进详情。 */
    private void openPosterItem(Movie.Video v, int pos, View focusView) {
        lastPosterPos = pos;
        lastPosterKey = (TextUtils.isEmpty(v.sourceKey) ? sourceKey : v.sourceKey)
                + "|" + v.id;
        String sk = TextUtils.isEmpty(v.sourceKey) ? sourceKey : v.sourceKey;
        // action 先于 folder：tag 混写（folder,action）的开关条目别被当文件夹下钻
        if (Ui.isActionItem(v, sk)) {
            Ui.handleAction(this, v, sk, this::loadCurrentCategory, focusView);
            return;
        }
        String catName = categoryIndex >= 0 && categoryIndex < categories.size()
                ? categories.get(categoryIndex).name : "";
        if (folderTitle != null && !folderTitle.isEmpty()
                && Ui.isDoubanRecommend(sk, folderTitle)) catName = folderTitle;
        // 豆瓣荐片条目带 folder 标签：必须先于文件夹下钻判定，否则点片
        // 被当文件夹拉下一层、返回为空只剩「加载失败」，根本不进搜索。
        if (Ui.isDoubanRecommendItem(v, sk, catName)) {
            // 绑定豆瓣点片直接全站搜索，不先进详情
            startActivity(Ui.doubanSearchIntent(this, v.name));
            return;
        }
        if (Ui.isFolder(v)) {
            openFolder(v, pos);
            return;
        }
        startActivity(Ui.detailIntent(this, sk, v.id, v.name, v.pic, catName));
    }

    /** 点文件夹条目：整层压栈，首页内按条目站源+id 拉下一层（照 A，不弹新界面）。 */
    private void openFolder(Movie.Video v, int pos) {
        if (TextUtils.isEmpty(v.id) || v.id.equals(folderId)) return;
        FolderLevel level = new FolderLevel();
        level.items = posterAdapter.snapshotItems();
        level.page = page; level.pageCount = pageCount;
        level.categoryIndex = categoryIndex; level.heroIndex = heroIndex;
        level.folderId = folderId; level.folderSourceKey = folderSourceKey;
        level.folderTitle = folderTitle;
        level.focusPos = pos; level.focusKey = lastPosterKey;
        folderStack.addLast(level);
        // 进文件夹落首格：先记 0，列表回来停靠落焦直接落首格，
        // 不先落回文件夹条目位置再跳首格。返回时 closeFolder 按
        // level.focusPos 还原，不受影响。
        lastPosterPos = 0;
        lastPosterKey = "";
        folderId = v.id;
        folderSourceKey = TextUtils.isEmpty(v.sourceKey) ? sourceKey : v.sourceKey;
        folderTitle = TextUtils.isEmpty(v.name) ? "分类" : v.name;
        heroIndex = 0;
        bannerItemKey = "";
        updateFolderBackBtn();
        updateFilterBar(); // 文件夹内隐藏筛选栏
        ensureVms();
        listVm.cancelList(sourceKey);
        listGeneration++;
        loadingList = false;
        page = 1; pageCount = 1;
        loadPage(1, true);
    }

    /** 文件夹返回上一层：还原进入前列表/页码/焦点，不重新请求（照 A）。 */
    private void closeFolder() {
        FolderLevel level = folderStack.pollLast();
        if (level == null) return;
        ensureVms();
        if (!folderSourceKey.isEmpty()) listVm.cancelList(folderSourceKey);
        listGeneration++;
        loadingList = false;
        folderId = level.folderId;
        folderSourceKey = level.folderSourceKey;
        folderTitle = level.folderTitle;
        categoryIndex = level.categoryIndex;
        page = level.page; pageCount = level.pageCount;
        heroIndex = level.heroIndex;
        bannerItemKey = "";
        // 焦点在「返回上一层」钮上时它马上被隐藏，焦点会先甩到
        // 「首页」闪一下；先停靠海报墙，落回原海报时自动恢复。
        if (getCurrentFocus() == folderBackBtn) Ui.parkGridFocus(posterGrid);
        categoryAdapter.notifyDataSetChanged();
        posterAdapter.setItems(level.items);
        setStatus("");
        updateFolderBackBtn();
        updateFilterBar();
        lastPosterPos = level.focusPos;
        lastPosterKey = level.focusKey == null ? "" : level.focusKey;
        if (level.focusPos >= 0 && posterAdapter.getItemCount() > 0)
            posterGrid.post(() -> focusPoster(
                    Math.min(level.focusPos, posterAdapter.getItemCount() - 1)));
    }

    private void updateFolderBackBtn() {
        if (folderBackBtn != null)
            folderBackBtn.setVisibility(folderStack.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void clearFolder() {
        folderStack.clear();
        folderId = null; folderSourceKey = ""; folderTitle = "";
        updateFolderBackBtn();
    }

    // ------------------------------------------------------------ 欢迎信门（首次启动）
    private void buildDisclaimerPanel() {
        disclaimerPanel = new FrameLayout(this);
        disclaimerPanel.setBackgroundColor(Ui.BG);
        disclaimerPanel.setVisibility(View.GONE);
        // 焦点/触摸陷阱：面板吃掉触摸，不许点穿到下层首页
        disclaimerPanel.setClickable(true);
        disclaimerPanel.setFocusable(true);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = Ui.dp(this, Ui.EDGE_DP);
        panel.setPadding(pad, Ui.dp(this, 24), pad, Ui.dp(this, 20));
        TextView title = Ui.text(this, "欢迎来到影视车 🎉", 28, Ui.TEXT);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        panel.addView(title);
        TextView lead = Ui.text(this, "收到一封影视车来信。第一次打开影视车，送你一封小信——这封信只会出现一次，别急着关，花一分钟把它看完。", 16, Ui.MUTED);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = Ui.dp(this, 8);
        panel.addView(lead, llp);
        String[][] clauses = {
                {"自己人", "欢迎第一次打开影视车。能在这里遇见你，说明咱们都是自己人。看完点「同意并继续」，就不会再弹出来打扰你了。"},
                {"电视版", "影视车是基于 Koreplay 二次开发的原生媒体播放器，电视版把观影做得简单板正：影视、短剧、直播都在顶栏，搜索有键盘、热搜和语音，详情左播右简介、底下选集，遥控方向键一路走得通。"},
                {"先登录", "第一次用先登录：填账号、密码和 imei（5 位数字），影视车接口会自动生成并设为当前使用；也可以点「扫码登录」，用手机影视车扫一扫同步账号密码，再在电视上填 imei。"},
                {"上手提示", "接口、站源、弹幕地址都填你自己的，填好之后播放页会自动匹配。播放卡顿先换线路、换站源或换播放内核，多数问题这样就能解决；设置里每一项都写了说明，慢慢逛，不着急。"},
                {"提醒一句", "本应用不提供影视内容或影视源，只是一个播放器壳子。请合法使用内容，谨慎添加第三方接口与扩展，不要把自己的账号、密码、Key 随便发给别人，保护好账号和隐私。"},
                {"郑重提示", "本软件仅供内部使用，禁止外传，不要泛滥传播；发现有人外传，直接踢群，没得商量。内置免费 Key 且用且珍惜，大家共用、很稳定，正常用足够了，别频繁刷、别折腾坏了，折腾坏了大家都没得用。"},
        };
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        for (String[] c : clauses) {
            TextView head = Ui.text(this, c[0], 16, Ui.TEXT);
            head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.topMargin = Ui.dp(this, 14);
            body.addView(head, hlp);
            TextView text = Ui.text(this, c[1], 14, Ui.MUTED);
            text.setLineSpacing(0, 1.25f);
            body.addView(text);
        }
        TextView footer = Ui.text(this, "最后，愿你在这里看得顺心：好剧不卡顿，追剧不剧透。祝观影愉快 ✨ —— 尘醉流年 · 影视车", 14, Ui.TEXT);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = Ui.dp(this, 16);
        body.addView(footer, flp);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        disclaimerScroll = scroll;
        scroll.setFocusable(false);
        scroll.addView(body);
        LinearLayout.LayoutParams slp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        slp2.topMargin = Ui.dp(this, 6);
        panel.addView(scroll, slp2);
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);
        disclaimerDeclineBtn = Ui.capsule(this, "不同意并退出");
        disclaimerDeclineBtn.setOnClickListener(v -> finish());
        btnRow.addView(disclaimerDeclineBtn, new LinearLayout.LayoutParams(
                Ui.dp(this, 220), Ui.dp(this, 48)));
        disclaimerAcceptBtn = Ui.capsule(this, "同意并继续");
        disclaimerAcceptBtn.setTextColor(Ui.capsuleTextColor(Ui.PINK));
        disclaimerAcceptBtn.setOnClickListener(v -> {
            Hawk.put("disclaimerAcceptedVersion", 2);
            disclaimerPanel.setVisibility(View.GONE);
            if (!YscLogin.isLoggedIn()) {
                showLoginGate();
                return;
            }
            homeBtn.requestFocus();
            if (categories.isEmpty()) reloadConfig();
            scheduleAutoForceRefresh(false);
            maybeStartupRecommend();
            scheduleUpdateCheck();
            AnonStats.schedule(this);
        });
        LinearLayout.LayoutParams alp2 = new LinearLayout.LayoutParams(
                Ui.dp(this, 260), Ui.dp(this, 48));
        alp2.leftMargin = Ui.dp(this, 16);
        btnRow.addView(disclaimerAcceptBtn, alp2);
        LinearLayout.LayoutParams brlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brlp.topMargin = Ui.dp(this, 16);
        panel.addView(btnRow, brlp);
        disclaimerPanel.addView(panel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rootFrame.addView(disclaimerPanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void showDisclaimerGate() {
        if (disclaimerPanel == null) buildDisclaimerPanel();
        disclaimerPanel.setVisibility(View.VISIBLE);
        disclaimerPanel.bringToFront();
        disclaimerAcceptBtn.post(disclaimerAcceptBtn::requestFocus);
    }

    // 首页缓存快照：冷启动先铺上次的分类+海报，接口加载回来再刷新，不空屏等。
    private static String homeCacheKey(String api) {
        return "native_home_cache_" + Integer.toHexString(api == null ? 0 : api.hashCode());
    }

    private void showHomeCache() {
        showHomeCacheFor(Hawk.get(HawkConfig.API_URL, ""));
    }

    // 启动视频期间预解析首页快照：主页进来直接消费，不再现解析 JSON。
    private static class ParsedHomeCache {
        String api, sourceKey, name, catId;
        int catIndex;
        List<MovieSort.SortData> cats;
        List<Movie.Video> videos;
        java.util.Map<String, List<Movie.Video>> feeds;
    }
    private static final Object HOME_PREHEAT_LOCK = new Object();
    private static String preheatHomeApi = "";
    private static boolean preheatHomeRunning = false;
    private static ParsedHomeCache preheatedHome = null;

    /** 启动页低优先级调用：后台预解析当前接口首页快照，只做一次。 */
    static void preheatHomeCache() {
        String api = Hawk.get(HawkConfig.API_URL, "");
        if (TextUtils.isEmpty(api)
                || !Prefs.bool("kp_cache_home_instant", true)) return;
        synchronized (HOME_PREHEAT_LOCK) {
            if (api.equals(preheatHomeApi)
                    && (preheatHomeRunning || preheatedHome != null)) return;
            preheatHomeApi = api;
            preheatHomeRunning = true;
            preheatedHome = null;
        }
        Thread t = new Thread(() -> {
            ParsedHomeCache parsed = null;
            try { parsed = parseHomeCache(api); } catch (Throwable ignored) {}
            synchronized (HOME_PREHEAT_LOCK) {
                if (api.equals(preheatHomeApi)) {
                    preheatedHome = parsed;
                    preheatHomeRunning = false;
                    HOME_PREHEAT_LOCK.notifyAll();
                }
            }
        }, "home-cache-preheat");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static ParsedHomeCache parseHomeCache(String api) throws Exception {
        String json = Hawk.get(homeCacheKey(api), "");
        if (TextUtils.isEmpty(json)) json = Hawk.get("native_home_cache", "");
        if (TextUtils.isEmpty(json)) return null;
        org.json.JSONObject o = new org.json.JSONObject(json);
        if (!api.equals(o.optString("api"))) return null;
        String snapSourceKey = o.optString("sourceKey");
        String snapName = o.optString("sourceName");
        String snapCatId = o.optString("catId");
        int snapCatIndex = o.optInt("catIndex", 0);
        List<MovieSort.SortData> snapCats = new ArrayList<>();
        org.json.JSONArray cats = o.optJSONArray("cats");
        if (cats != null) {
            for (int i = 0; i < cats.length(); i++) {
                org.json.JSONObject c = cats.optJSONObject(i);
                if (c == null) continue;
                MovieSort.SortData sd = new MovieSort.SortData(
                        c.optString("id"), c.optString("name"));
                org.json.JSONArray fs = c.optJSONArray("filters");
                if (fs != null) for (int j = 0; j < fs.length(); j++) {
                    org.json.JSONObject fo = fs.optJSONObject(j);
                    if (fo == null) continue;
                    MovieSort.SortFilter f = new MovieSort.SortFilter();
                    f.key = fo.optString("key");
                    f.name = fo.optString("name");
                    f.values = new java.util.LinkedHashMap<>();
                    org.json.JSONArray vs = fo.optJSONArray("values");
                    if (vs != null) for (int k = 0; k < vs.length(); k++) {
                        org.json.JSONArray pair = vs.optJSONArray(k);
                        if (pair != null && pair.length() >= 2)
                            f.values.put(pair.optString(0), pair.optString(1));
                    }
                    if (!f.key.isEmpty() && !f.values.isEmpty())
                        sd.filters.add(f);
                }
                org.json.JSONObject sel = c.optJSONObject("filterSelect");
                if (sel != null) {
                    java.util.Iterator<String> keys = sel.keys();
                    while (keys.hasNext()) {
                        String k = keys.next();
                        sd.filterSelect.put(k, sel.optString(k));
                    }
                }
                snapCats.add(sd);
            }
        }
        List<Movie.Video> snapVideos = new ArrayList<>();
        // 旧版快照没记海报所属分类，分类与海报可能错位：
        // 只信分类、海报丢弃等并行列表拉回，不再错位展示。
        if (!snapCatId.isEmpty()) {
            org.json.JSONArray vids = o.optJSONArray("videos");
            if (vids != null) {
                for (int i = 0; i < vids.length(); i++) {
                    org.json.JSONObject v = vids.optJSONObject(i);
                    if (v == null) continue;
                    Movie.Video video = new Movie.Video();
                    video.id = v.optString("id");
                    video.name = v.optString("name");
                    video.pic = v.optString("pic");
                    video.note = v.optString("note");
                    video.sourceKey = v.optString("sourceKey");
                    video.tag = v.optString("tag");
                    video.action = v.optString("action");
                    snapVideos.add(video);
                }
            }
        }
        // 各分类第一页快照一并读回内存（过期/串源的不收）
        java.util.Map<String, List<Movie.Video>> snapFeeds =
                new java.util.LinkedHashMap<>();
        org.json.JSONObject feedsObj = o.optJSONObject("feeds");
        if (feedsObj != null && !snapSourceKey.isEmpty()) {
            long nowMs = System.currentTimeMillis();
            java.util.Iterator<String> feedKeys = feedsObj.keys();
            while (feedKeys.hasNext()) {
                String feedCatId = feedKeys.next();
                org.json.JSONObject feed = feedsObj.optJSONObject(feedCatId);
                if (feed == null) continue;
                long at = feed.optLong("at", 0);
                if (at > 0 && nowMs - at > 30L * 24 * 3600 * 1000)
                    continue;
                List<Movie.Video> feedVideos = new ArrayList<>();
                org.json.JSONArray fv = feed.optJSONArray("videos");
                if (fv != null) for (int i = 0; i < fv.length(); i++) {
                    org.json.JSONObject v = fv.optJSONObject(i);
                    if (v == null) continue;
                    Movie.Video video = new Movie.Video();
                    video.id = v.optString("id");
                    video.name = v.optString("name");
                    video.pic = v.optString("pic");
                    video.note = v.optString("note");
                    video.sourceKey = v.optString("sourceKey");
                    video.tag = v.optString("tag");
                    video.action = v.optString("action");
                    video.year = v.optInt("year");
                    video.type = v.optString("type");
                    video.area = v.optString("area");
                    video.yearText = v.optString("yearText");
                    video.style = v.optString("style");
                    feedVideos.add(video);
                }
                if (!feedVideos.isEmpty())
                    snapFeeds.put(categorySnapshotKey(api,
                            snapSourceKey, feedCatId), feedVideos);
            }
        }
        if (snapCats.isEmpty() && snapVideos.isEmpty()) return null;
        ParsedHomeCache parsed = new ParsedHomeCache();
        parsed.api = api;
        parsed.sourceKey = snapSourceKey;
        parsed.name = snapName;
        parsed.cats = snapCats;
        parsed.videos = snapVideos;
        parsed.feeds = snapFeeds;
        parsed.catId = snapCatId;
        parsed.catIndex = snapCatIndex;
        return parsed;
    }

    /**
     * 落盘快照异步解析后提交：分类带筛选定义时 JSON 不小，旧版在
     * 主线程整段解析（冷启动首帧/切接口都卡一下）。解析在后台，
     * 提交前核代次+接口：真实数据已到/又切了接口就丢弃旧快照。
     * 启动视频期间已预解析的直接消费，不重复解析。
     */
    private void showHomeCacheFor(String api) {
        if (TextUtils.isEmpty(api)
                || !Prefs.bool("kp_cache_home_instant", true)) return;
        final int gen = homeCacheGen;
        new Thread(() -> {
            try {
                ParsedHomeCache parsed = null;
                synchronized (HOME_PREHEAT_LOCK) {
                    long deadline = System.currentTimeMillis() + 10_000;
                    while (preheatHomeRunning && api.equals(preheatHomeApi)
                            && System.currentTimeMillis() < deadline) {
                        try { HOME_PREHEAT_LOCK.wait(500); }
                        catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if (preheatedHome != null && api.equals(preheatedHome.api)) {
                        parsed = preheatedHome;
                        preheatedHome = null;
                        preheatHomeApi = "";
                    }
                }
                if (parsed == null) parsed = parseHomeCache(api);
                if (parsed == null) return;
                final ParsedHomeCache done = parsed;
                main.post(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (gen != homeCacheGen) return;
                    if (!api.equals(Hawk.get(HawkConfig.API_URL, ""))) return;
                    categorySnapshots.putAll(done.feeds);
                    commitHomeSnapshot(done.sourceKey, done.name, done.cats,
                            done.videos, done.catId, done.catIndex);
                });
            } catch (Throwable ignored) {}
        }, "home-cache-parse").start();
    }

    /** 快照一次性提交并重置分页/横幅/焦点记忆，不与上一接口状态混合。 */
    private void commitHomeSnapshot(String snapSourceKey, String snapName,
                                    List<MovieSort.SortData> snapCats,
                                    List<Movie.Video> snapVideos,
                                    String snapCatId, int snapCatIndex) {
        if (!startupRecorded && startupInstantMs < 0)
            startupInstantMs = android.os.SystemClock.elapsedRealtime()
                    - android.os.Process.getStartElapsedRealtime();
        clearFolder();
        sourceKey = snapSourceKey == null ? "" : snapSourceKey;
        if (!TextUtils.isEmpty(snapName)) sourceBtn.setText(snapName);
        categories = new ArrayList<>(snapCats);
        // 分类选中与海报同属一个分类：先按 id 找，找不到按下标钳制。
        // 旧版恒选首分类，在别的分类存下的海报与选中分类错位。
        categoryIndex = categories.isEmpty() ? -1 : 0;
        if (snapCatId != null && !snapCatId.isEmpty()) {
            for (int i = 0; i < categories.size(); i++) {
                if (snapCatId.equals(categories.get(i).id)) {
                    categoryIndex = i;
                    break;
                }
            }
        } else if (snapCatIndex > 0 && snapCatIndex < categories.size()) {
            categoryIndex = snapCatIndex;
        }
        bannerSignature = "";
        if (posterGrid != null) posterGrid.scrollToPosition(0);
        categoryAdapter.notifyDataSetChanged();
        posterAdapter.setItems(new ArrayList<>(snapVideos));
        page = 1;
        pageCount = 1;
        heroIndex = 0;
        bannerItemKey = "";
        lastPosterPos = -1;
        lastPosterKey = "";
        parallelListCategoryId = null;
        loadingList = false;
        setStatus("");
        snapshotCategories = !categories.isEmpty();
        shownContentSourceKey = sourceKey;
        postersCategoryId = snapCatId == null ? "" : snapCatId;
        updateFilterBar();
    }

    /** 联网失败/空返回保留已显示的同站源内容（上游 keepSnapshot）：
     *  快照或真实内容还在屏上就不清分类海报，只提示未更新；
     *  内容属于别的站源（刚切源）不保留，免得串源。 */
    private boolean keepShownHomeContent() {
        if (categories.isEmpty() && posterAdapter.getItemCount() == 0) return false;
        if (!shownContentSourceKey.isEmpty()
                && !shownContentSourceKey.equals(sourceKey)) return false;
        homeRefreshPending = true;
        setStatus("首页暂未更新，已保留上次的内容");
        return true;
    }

    private void stashHomeSnapshot(String api) {
        // 文件夹内的海报不属于任何首页分类，存了恢复必然错位，不存。
        if (TextUtils.isEmpty(api) || categories.isEmpty() || folderId != null
                || categoryIndex < 0 || categoryIndex >= categories.size()
                || posterAdapter.getItemCount() == 0) return;
        HomeSnapshot snap = new HomeSnapshot();
        snap.sourceKey = sourceKey;
        snap.sourceName = sourceBtn.getText().toString();
        snap.cats = new ArrayList<>(categories);
        snap.videos = posterAdapter.snapshotItems();
        snap.catId = categories.get(categoryIndex).id;
        snap.catIndex = categoryIndex;
        homeSnapshots.put(api, snap);
        if (homeSnapshots.size() > 8) {
            java.util.Iterator<String> it = homeSnapshots.keySet().iterator();
            if (it.hasNext()) { it.next(); it.remove(); }
        }
    }

    private boolean applyHomeSnapshot(String api) {
        if (!Prefs.bool("kp_cache_home_instant", true)) return false;
        HomeSnapshot snap = homeSnapshots.get(api);
        if (snap == null) return false;
        commitHomeSnapshot(snap.sourceKey, snap.sourceName, snap.cats,
                snap.videos, snap.catId, snap.catIndex);
        return true;
    }

    /** 快照条目字段（海报/标题/备注评分/年份/类型/地区等渲染要用的）。 */
    private static org.json.JSONObject videoSnapshotJson(Movie.Video v)
            throws Exception {
        return new org.json.JSONObject()
                .put("id", v.id).put("name", v.name).put("pic", v.pic)
                .put("note", v.note).put("sourceKey", v.sourceKey)
                .put("tag", v.tag).put("action", v.action)
                .put("year", v.year).put("type", v.type).put("area", v.area)
                .put("yearText", v.yearText).put("style", v.style);
    }

    private void saveHomeCache(List<Movie.Video> videos, String catId) {
        if (categories.isEmpty() || videos == null || videos.isEmpty()
                || TextUtils.isEmpty(catId)) return;
        if (!startupRecorded) {
            startupRecorded = true;
            CacheStats.recordHomeStartup(startupInstantMs,
                    android.os.SystemClock.elapsedRealtime()
                            - android.os.Process.getStartElapsedRealtime());
        }
        int catIdx = -1;
        for (int i = 0; i < categories.size(); i++)
            if (catId.equals(categories.get(i).id)) { catIdx = i; break; }
        if (catIdx < 0) return;
        final int snapCatIndex = catIdx;
        // 序列化+Hawk 写盘挪后台：结果刚到就主线程写盘，焦点移动会顿一下
        final String api = Hawk.get(HawkConfig.API_URL, "");
        final String sk = sourceKey;
        final String name = sourceBtn.getText().toString();
        final List<MovieSort.SortData> catsCopy = new ArrayList<>(categories);
        final int feedCap = Ui.lite32() ? 24 : 48;
        final List<Movie.Video> vidsCopy =
                new ArrayList<>(videos.subList(0, Math.min(videos.size(), feedCap)));
        // 各分类快照只存默认筛选的第一页：带筛选选择的结果不覆盖默认份，
        // 点分类秒铺的才不会是上次筛选后的样子。空数据不许覆盖（入口已挡）。
        boolean defaultFilter = categories.get(catIdx).filterSelect == null
                || categories.get(catIdx).filterSelect.isEmpty();
        if (defaultFilter && !sourceKey.isEmpty()) {
            categorySnapshots.put(categorySnapshotKey(
                    Hawk.get(HawkConfig.API_URL, ""), sourceKey, catId),
                    new ArrayList<>(vidsCopy));
        }
        final boolean saveFeed = defaultFilter;
        new Thread(() -> {
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("api", api);
                o.put("sourceKey", sk);
                o.put("sourceName", name);
                o.put("catId", catId);
                o.put("catIndex", snapCatIndex);
                org.json.JSONArray cats = new org.json.JSONArray();
                for (MovieSort.SortData c : catsCopy) {
                    org.json.JSONObject co = new org.json.JSONObject()
                            .put("id", c.id).put("name", c.name);
                    // 筛选定义+已选值一并落盘，快照秒显时筛选栏不闪现/不丢选择
                    if (c.filters != null && !c.filters.isEmpty()) {
                        org.json.JSONArray fs = new org.json.JSONArray();
                        for (MovieSort.SortFilter f : c.filters) {
                            if (f == null || f.key == null || f.values == null) continue;
                            org.json.JSONArray vs = new org.json.JSONArray();
                            for (java.util.Map.Entry<String, String> e
                                    : f.values.entrySet()) {
                                vs.put(new org.json.JSONArray()
                                        .put(e.getKey()).put(e.getValue()));
                            }
                            fs.put(new org.json.JSONObject().put("key", f.key)
                                    .put("name", f.name == null ? "" : f.name)
                                    .put("values", vs));
                        }
                        co.put("filters", fs);
                    }
                    if (c.filterSelect != null && !c.filterSelect.isEmpty()) {
                        org.json.JSONObject sel = new org.json.JSONObject();
                        for (java.util.Map.Entry<String, String> e
                                : c.filterSelect.entrySet()) {
                            sel.put(e.getKey(), e.getValue());
                        }
                        co.put("filterSelect", sel);
                    }
                    cats.put(co);
                }
                o.put("cats", cats);
                org.json.JSONArray vids = new org.json.JSONArray();
                for (Movie.Video v : vidsCopy) {
                    vids.put(videoSnapshotJson(v));
                }
                o.put("videos", vids);
                // 各分类第一页合并落盘：读旧 feeds 保留别的分类，只更新本分类；
                // 过期（30 天）清理、份数封顶（16/轻量 8，留最近更新的）。
                org.json.JSONObject feeds = new org.json.JSONObject();
                try {
                    String oldJson = Hawk.get(homeCacheKey(api), "");
                    if (!oldJson.isEmpty()) {
                        org.json.JSONObject old = new org.json.JSONObject(oldJson);
                        // 旧快照属于别的站源时 feeds 不带过来，不串源
                        if (sk.equals(old.optString("sourceKey"))) {
                            org.json.JSONObject oldFeeds =
                                    old.optJSONObject("feeds");
                            if (oldFeeds != null) feeds = oldFeeds;
                        }
                    }
                } catch (Throwable ignored) {}
                if (saveFeed) {
                    feeds.put(catId, new org.json.JSONObject()
                            .put("at", System.currentTimeMillis())
                            .put("videos", vids));
                }
                long nowMs = System.currentTimeMillis();
                java.util.List<String> feedIds = new ArrayList<>();
                java.util.Iterator<String> fk = feeds.keys();
                while (fk.hasNext()) feedIds.add(fk.next());
                final org.json.JSONObject feedsRef = feeds;
                feedIds.sort((a, b) -> Long.compare(
                        feedsRef.optJSONObject(b) == null ? 0
                                : feedsRef.optJSONObject(b).optLong("at", 0),
                        feedsRef.optJSONObject(a) == null ? 0
                                : feedsRef.optJSONObject(a).optLong("at", 0)));
                int feedMax = Ui.lite32() ? 8 : 16;
                for (int i = 0; i < feedIds.size(); i++) {
                    org.json.JSONObject f = feeds.optJSONObject(feedIds.get(i));
                    long at = f == null ? 0 : f.optLong("at", 0);
                    if (i >= feedMax
                            || (at > 0 && nowMs - at > 30L * 24 * 3600 * 1000))
                        feeds.remove(feedIds.get(i));
                }
                o.put("feeds", feeds);
                String snapJson = o.toString();
                Hawk.put(homeCacheKey(api), snapJson);
                Hawk.put("native_home_cache", snapJson);
                // 真落盘到存储页统计的目录：旧版只存 Hawk，存储页
                // 首页快照恒 0B 0 项，看着像没存过。文件与 Hawk 同内容，
                // 读取仍走 Hawk，文件供统计/清理，清理后下次保存重建。
                try {
                    java.io.File dir = new java.io.File(getFilesDir(),
                            "home_snapshot");
                    if (!dir.exists()) dir.mkdirs();
                    java.io.File tmp = new java.io.File(dir,
                            homeCacheKey(api) + ".json.tmp");
                    try (java.io.FileOutputStream fos =
                                 new java.io.FileOutputStream(tmp)) {
                        fos.write(snapJson.getBytes(
                                java.nio.charset.StandardCharsets.UTF_8));
                    }
                    java.io.File dst = new java.io.File(dir,
                            homeCacheKey(api) + ".json");
                    if (!tmp.renameTo(dst)) {
                        try (java.io.FileOutputStream fos =
                                     new java.io.FileOutputStream(dst)) {
                            fos.write(snapJson.getBytes(
                                    java.nio.charset.StandardCharsets.UTF_8));
                        }
                        tmp.delete();
                    }
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
        }, "save-home-cache").start();
    }

    private void setStatus(String s) {
        String text = s == null ? "" : s;
        boolean opensPicker = text.contains("Node.js")
                || text.contains("接口加载失败");
        if (opensPicker && !text.contains("点状态可切接口")) {
            text = text + "（点状态可切接口）";
        }
        status.setText(text);
        status.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        status.setFocusable(opensPicker);
        status.setClickable(opensPicker);
        status.setContentDescription(opensPicker ? "切换接口" : null);
    }

    /** 重启后恢复落盘的待验证切换；目标已不是当前接口就清掉陈旧记录。 */
    private void restorePendingApiSwitch(String currentApi) {
        String pendingTo = ApiConfig.pendingApiTo();
        String pendingFrom = ApiConfig.pendingApiFrom();
        if (!pendingTo.isEmpty() && pendingTo.equals(currentApi)
                && !pendingFrom.isEmpty() && !pendingFrom.equals(currentApi)) {
            pendingApiSwitchFrom = pendingFrom;
            pendingApiSwitchTo = pendingTo;
        } else if (!pendingTo.isEmpty() && !pendingTo.equals(currentApi)) {
            ApiConfig.clearPendingApiSwitch();
        }
    }

    private void reloadConfig() { reloadConfig(false); }

    /**
     * forceRefresh=true 是用户明确刷新（长按接口/分类）：绕过配置缓存
     * 与 jar 缓存真联网拉，并清 sort/list/extend 运行时缓存。
     * 旧版刷新也走 loadConfig(true)，缓存文件在就永远吃旧配置，
     * 接口更新了刷多少次都不变（假刷新）。联网失败 ApiConfig 仍
     * 回退缓存，不会刷一次空屏。普通加载/切换保持缓存优先保速度。
     */
    private void reloadConfig(boolean forceRefresh) {
        reloadConfig(forceRefresh, 0, false);
    }

    /** 进入首页后 3 秒自动首刷；login=true 时即使本进程已刷过也排
     *  （登录换了接口必须刷），已在排队就不重复排、不重置计时。
     *  判定点是进入首页，不是免责声明弹窗本身：免责声明只首次
     *  安装弹、后续不弹，首次确认后进首页与后续直接进首页同路。 */
    private void scheduleAutoForceRefresh(boolean login) {
        // 未真正进入首页（未 resumed、免责门还盖着、未登录）绝不排队
        if (!resumed || !disclaimerAccepted() || !YscLogin.isLoggedIn()) return;
        if (disclaimerPanel != null
                && disclaimerPanel.getVisibility() == View.VISIBLE) return;
        if (!login && coldStartForceRefreshDone) return;
        if (coldStartForceRefreshTask != null) return;
        if (TextUtils.isEmpty(Hawk.get(HawkConfig.API_URL, ""))) return;
        coldStartForceRefreshTask = () -> {
            coldStartForceRefreshTask = null;
            if (isFinishing() || isDestroyed() || !disclaimerAccepted()
                    || !YscLogin.isLoggedIn()) return;
            reloadConfig(true, 0, true);
        };
        main.postDelayed(coldStartForceRefreshTask, 3000);
    }

    private void cancelForceRefreshRetry() {
        if (forceRefreshRetryTask != null) {
            main.removeCallbacks(forceRefreshRetryTask);
            forceRefreshRetryTask = null;
        }
    }

    private void cancelForceRefreshTasks() {
        cancelForceRefreshRetry();
        if (coldStartForceRefreshTask != null) {
            main.removeCallbacks(coldStartForceRefreshTask);
            coldStartForceRefreshTask = null;
        }
    }

    /** 占一个强制刷新名额：1 分钟内首次+重试+手动总共不超过 3 次，
     *  时间戳落盘，重启也不能绕过。不设最小间隔，首次无成功信号
     *  才能马上刷第二次。超限返回 false，调用方不得再打接口。 */
    private static synchronized boolean claimForceRefreshSlot() {
        long now = System.currentTimeMillis();
        String raw = Hawk.get("force_refresh_attempts_ms", "");
        java.util.List<Long> attempts = new ArrayList<>();
        if (raw != null) {
            for (String part : raw.split(",")) {
                try {
                    long at = Long.parseLong(part.trim());
                    if (now - at < 60_000L) attempts.add(at);
                } catch (Throwable ignored) {}
            }
        }
        if (attempts.size() >= 3) return false;
        attempts.add(now);
        StringBuilder sb = new StringBuilder();
        for (long at : attempts) {
            if (sb.length() > 0) sb.append(',');
            sb.append(at);
        }
        Hawk.put("force_refresh_attempts_ms", sb.toString());
        return true;
    }

    /** 自动首刷无内部成功信号才重试：马上第二次，还是没有等 2 秒
     *  第三次就停止（autoAttempt 0/1/2 共最多 3 次）。 */
    private void scheduleForceRefreshRetry(int autoAttempt) {
        if (autoAttempt >= 2) return;
        cancelForceRefreshRetry();
        forceRefreshRetryTask = () -> {
            forceRefreshRetryTask = null;
            if (isFinishing() || isDestroyed() || !disclaimerAccepted()
                    || !YscLogin.isLoggedIn()) return;
            reloadConfig(true, autoAttempt + 1, true);
        };
        main.postDelayed(forceRefreshRetryTask,
                autoAttempt == 0 ? 0L : 2_000L);
    }

    private void reloadConfig(boolean forceRefresh, int autoAttempt,
                              boolean isAutoForce) {
        String requestedApi = Hawk.get(HawkConfig.API_URL, "");
        if (forceRefresh) {
            // 兜底门：免责声明未确认时任何强制刷新都不执行、
            // 不占防封名额，确认后再由同意/登录流程排首刷
            if (!disclaimerAccepted()) return;
            coldStartForceRefreshDone = true;
            if (coldStartForceRefreshTask != null) {
                main.removeCallbacks(coldStartForceRefreshTask);
                coldStartForceRefreshTask = null;
            }
            // 手动强制刷新取消待执行的自动重试，且同样计入防封总次数
            if (!isAutoForce) cancelForceRefreshRetry();
            if (!TextUtils.isEmpty(requestedApi)
                    && !claimForceRefreshSlot()) {
                cancelForceRefreshRetry();
                Toast.makeText(this, "刷新太频繁，已为你拦下，请稍后再试",
                        Toast.LENGTH_SHORT).show();
                return;
            }
        }
        // onCreate 与 onResume 先后排队同接口加载只跑一轮，第二次不取消
        // 第一轮重拉；切到别的接口或真刷新不受此限。
        if (!forceRefresh && configLoading
                && requestedApi.equals(loadingApiUrl)) return;
        if (forceRefresh) ApiConfig.get().clearPreheat();
        // 旧版 configLoading 时直接 return：加载中切换接口被吞掉，
        // 还把海报清了空屏等；失败时 configLoading 还不复位，后面全吞。
        // 现在每次切换都新开一代，旧回调按代次丢弃，旧请求在 ApiConfig 取消。
        final int gen = ++configGeneration;
        if (forceRefresh) homeCacheGen++; // 真刷新作废在飞的快照解析
        String apiUrl = Hawk.get(HawkConfig.API_URL, "");
        shownApiUrl = apiUrl;
        if (forceRefresh) {
            com.github.tvbox.osc.viewmodel.SourceViewModel.clearRuntimeCache();
            homeSnapshots.remove(apiUrl);
            prefetchedPics.clear();
        }
        restorePendingApiSwitch(apiUrl);
        // 不是切换目标的加载（刷新/设置回来）不参与回滚
        if (!pendingApiSwitchTo.isEmpty() && !pendingApiSwitchTo.equals(apiUrl)) {
            pendingApiSwitchFrom = "";
            pendingApiSwitchTo = "";
        }
        if (TextUtils.isEmpty(apiUrl)) {
            configLoading = false;
            loadingApiUrl = "";
            setStatus("还没填接口。按遥控器右键到「设置」，填接口地址后回来。");
            sourceBtn.setText("未加载");
            // 只填了直播源、没填点播接口也要预加载直播：旧版预加载只挂
            // 点播接口就绪后（onConfigReady），这种填法永不预热，
            // 首次进直播现拉配置+订阅。preload 自带去重/失败重试。
            main.postDelayed(LiveLoader::preload, Ui.lite32() ? 10000 : 800);
            return;
        }
        configLoading = true;
        loadingApiUrl = apiUrl;
        // 只验证一次：这个接口以前验证成功过，启动加载不再显
        // 「正在验证接口」；Node 等启动提示仍可接管状态行
        if (YscLogin.isVerifiedOnce(apiUrl)) apiVerifyNoticeDone = true;
        setStatus(apiVerifyNoticeDone ? "" : "正在验证接口…");
        ApiConfig.LoadConfigCallback configCallback =
                new ApiConfig.LoadConfigCallback() {
                @Override public void success() {
                    if (gen != configGeneration) return;
                    if (forceRefresh) {
                        // 内部成功信号：接口初始化返回成功才提示，
                        // 并停掉待执行的自动重试（不靠捕捉提示文字判断）
                        main.post(() -> {
                            if (gen != configGeneration) return;
                            cancelForceRefreshRetry();
                            Toast.makeText(MainActivity.this, "接口已刷新",
                                    Toast.LENGTH_SHORT).show();
                        });
                    }
                    String spider = ApiConfig.get().getSpider();
                    if (TextUtils.isEmpty(spider)) {
                        main.post(() -> onConfigReady(gen));
                        return;
                    }
                    // 首页站源不用主 jar（直连/JS/Python/自带 jar）就不等 jar
                    // 下载加载，先出分类海报，jar 后台并行加载。
                    SourceBean home = ApiConfig.get().getHomeSourceBean();
                    boolean needsJar = home == null || TextUtils.isEmpty(home.getKey())
                            || needsMainJar(home);
                    ApiConfig.LoadConfigCallback jarCallback =
                            new ApiConfig.LoadConfigCallback() {
                        @Override public void success() {
                            if (needsJar) main.post(() -> onConfigReady(gen));
                        }
                        @Override public void error(String msg) {
                            if (needsJar) main.post(() -> onConfigReady(gen));
                        }
                        @Override public void notice(String msg) {}
                    };
                    // 启动视频期间已预热 JAR 就消费，不重复下载加载。
                    if (forceRefresh || !ApiConfig.get()
                            .consumePreheatJar(spider, jarCallback)) {
                        ApiConfig.get().loadJar(!forceRefresh, spider, jarCallback);
                    }
                    if (!needsJar) main.post(() -> onConfigReady(gen));
                }
                @Override public void error(String msg) {
                    main.post(() -> {
                        if (gen != configGeneration) return;
                        configLoading = false;
                        loadingApiUrl = "";
                        if ("接口已切换".equals(msg)) return;
                        if (rollbackApiSwitch(apiUrl)) return;
                        // 无内部成功信号：自动首刷马上二刷、等 2 秒
                        // 三刷后停；手动刷新失败不自动重试
                        // Node 首启本身已给足预算，失败不再自动二刷三刷
                        // 把死猫源反复排队；手动强刷仍可重试。
                        if (forceRefresh && isAutoForce
                                && !ApiConfig.isNodeConfigUrl(apiUrl))
                            scheduleForceRefreshRetry(autoAttempt);
                        if (keepShownHomeContent()) return;
                        setStatus("接口加载失败：" + msg + "（去设置检查地址）");
                    });
                }
                @Override public void notice(String msg) {
                    main.post(() -> {
                        if (gen == configGeneration) setStatus(msg);
                    });
                }
                };
        // 启动视频期间预热的配置直接消费；没有预热才现加载。
        if (forceRefresh || !ApiConfig.get().consumePreheat(apiUrl, configCallback)) {
            new Thread(() -> ApiConfig.get().loadConfig(
                    !forceRefresh, configCallback, MainActivity.this),
                    "load-config").start();
        }
    }

    /** 切换失败回滚：新地址已先落盘，不回滚重启还会加载坏接口。
     *  切回原接口并恢复其快照重新加载，只回滚一次不循环。 */
    private boolean rollbackApiSwitch(String failedApi) {
        if (!failedApi.equals(pendingApiSwitchTo)
                || pendingApiSwitchFrom.isEmpty()
                || pendingApiSwitchFrom.equals(failedApi)) return false;
        String back = pendingApiSwitchFrom;
        pendingApiSwitchFrom = "";
        pendingApiSwitchTo = "";
        ApiConfig.clearPendingApiSwitch();
        if (ApiConfig.isNodeConfigUrl(failedApi)) ApiConfig.invalidateNode(failedApi);
        Hawk.put(HawkConfig.API_URL, back);
        shownApiUrl = back;
        homeCacheGen++;
        Toast.makeText(this, "新接口加载失败，已切回原接口",
                Toast.LENGTH_SHORT).show();
        if (!applyHomeSnapshot(back)) {
            clearHomeUi();
            showHomeCacheFor(back);
        }
        reloadConfig();
        return true;
    }

    private boolean needsMainJar(SourceBean bean) {
        if (bean == null || bean.getType() != 3) return false;
        String api = bean.getApi() == null ? "" : bean.getApi();
        if (api.contains(".js") || api.contains(".py")) return false;
        return TextUtils.isEmpty(bean.getJar());
    }

    private void onConfigReady(int gen) {
        if (gen != configGeneration) return;
        configLoading = false;
        loadingApiUrl = "";
        setStatus("");
        applySourcePrefs();
        SourceBean home = ApiConfig.get().getHomeSourceBean();
        if (home == null || TextUtils.isEmpty(home.getKey())) {
            List<SourceBean> list = ApiConfig.get().getSourceBeanList();
            if (list == null || list.isEmpty()) {
                // 配置能解析但没站源同样算切换失败，回滚原接口
                if (rollbackApiSwitch(Hawk.get(HawkConfig.API_URL, ""))) return;
                if (keepShownHomeContent()) return;
                setStatus("接口里没有站源，检查接口地址。");
                return;
            }
            home = list.get(0);
            ApiConfig.get().setSourceBean(home);
        }
        pendingApiSwitchFrom = "";
        pendingApiSwitchTo = "";
        String goodApi = Hawk.get(HawkConfig.API_URL, "");
        // Node 缓存铺站也会走到这里，真成功由 ApiConfig 再记好接口。
        if (!ApiConfig.isNodeConfigUrl(goodApi)) ApiConfig.markApiGood(goodApi);
        sourceKey = home.getKey();
        clearFolder();
        sourceBtn.setText(home.getName());
        updateApiLogo();
        String verifiedApi = Hawk.get(HawkConfig.API_URL, "");
        boolean alreadyVerified = YscLogin.isVerifiedOnce(verifiedApi);
        // 首页接口真加载出站源算验证成功，落盘记住：之后每次启动
        // 和进设置都不再重复验证这个接口
        YscLogin.markVerifiedOnce(verifiedApi);
        if (!apiVerifyNoticeDone && !alreadyVerified)
            Toast.makeText(this, "接口验证成功", Toast.LENGTH_SHORT).show();
        apiVerifyNoticeDone = true;
        loadSort();
        // 首页首批内容优先：其他接口预取延后分批、低并发错开，
        // 不与分类/海报/横幅抢带宽；切接口/真刷新后旧批次作废。
        try {
            String current = Hawk.get(HawkConfig.API_URL, "");
            ArrayList<String> lines = Hawk.get(HawkConfig.API_LINE_LIST,
                    new ArrayList<String>());
            if (lines != null) {
                java.util.List<String> urls = new ArrayList<>();
                for (String line : lines) {
                    String url = HistoryHelper.getApiLineUrl(line);
                    if (!TextUtils.isEmpty(url) && !url.equals(current)
                            && !urls.contains(url)) urls.add(url);
                    if (urls.size() >= (Ui.lite32() ? 1 : 3)) break;
                }
                for (int i = 0; i < urls.size(); i++) {
                    final String url = urls.get(i);
                    main.postDelayed(() -> {
                        if (gen != configGeneration || isFinishing()
                                || isDestroyed()) return;
                        if (!current.equals(Hawk.get(HawkConfig.API_URL, "")))
                            return;
                        ApiConfig.get().prefetchConfig(url);
                    }, (Ui.lite32() ? 12000 : 6000) + i * 1500L);
                }
            }
        } catch (Throwable ignored) {}
        // 直播预加载同样延后到首页稳定后，首次进直播仍不用现拉。
        main.postDelayed(LiveLoader::preload, Ui.lite32() ? 15000 : 8000);
    }

    // ViewModel 与观察者只建一次：旧版每次切换新建 VM 加 observeForever，
    // 观察者越积越多，切回同站源时一堆旧观察者同时刷列表，越切越迟钝；
    // 取消旧请求也取消不到旧 VM 身上。
    private void ensureVms() {
        if (sortVm == null) {
            sortVm = new SourceViewModel();
            sortVm.sortResult.observeForever(sortObserver);
        }
        if (listVm == null) {
            listVm = new SourceViewModel();
            listVm.listResult.observeForever(listObserver);
        }
    }

    private void onSortResult(AbsSortXml data) {
            if (data == null) return;
            // 身份校验：站源+接口都须与发出请求时一致，同名站源跨接口不串
            if (!pendingSortSourceKey.equals(data.sourceKey)
                    || !sourceKey.equals(data.sourceKey)) return;
            if (!pendingSortApi.isEmpty()
                    && !pendingSortApi.equals(Hawk.get(HawkConfig.API_URL, ""))) return;
            // 用户已在快照分类上选了别的分类：刷新回来保留他的选择，
            // 不重置回首分类、不重拉首分类列表抢掉正在看的。
            String prevCatId = null;
            if (folderId == null && categoryIndex > 0
                    && categoryIndex < categories.size()) {
                prevCatId = categories.get(categoryIndex).id;
            }
            List<MovieSort.SortData> nextCats = new ArrayList<>();
            if (data.classes != null && data.classes.sortList != null) nextCats.addAll(data.classes.sortList);
            if (nextCats.isEmpty()) {
                // 失败/空对象 {} 不许清掉已铺快照或已显示分类（上游同修），
                // 也不覆盖落盘快照；没内容可留才报失败等手动重试。
                if (keepShownHomeContent()) return;
                categories = new ArrayList<>();
                categoryAdapter.notifyDataSetChanged();
                categoryIndex = -1;
                updateFilterBar();
                setStatus(data.requestFailed ? "分类加载失败，按首页重试" : "这个站源没有分类");
                return;
            }
            categories = nextCats;
            homeRefreshPending = false;
            shownContentSourceKey = sourceKey;
            homeCacheGen++; // 真实数据已到，快照解析作废
            if (prevCatId != null) {
                for (int i = 0; i < categories.size(); i++) {
                    if (prevCatId.equals(categories.get(i).id)) {
                        categoryIndex = i;
                        categoryAdapter.notifyDataSetChanged();
                        updateFilterBar();
                        boolean parallelStarted = prevCatId.equals(parallelListCategoryId);
                        parallelListCategoryId = null;
                        snapshotCategories = false;
                        // 爬虫型没并行拉过：补拉当前分类，不让快照海报
                        // 永久停在旧数据（旧版直接 return 不刷新）。
                        if (!parallelStarted) loadCurrentCategory();
                        return;
                    }
                }
            }
            categoryIndex = 0;
            categoryAdapter.notifyDataSetChanged();
            updateFilterBar();
            // 首页推荐先铺上，分类列表随后替换。与快照海报同批时不重设，
            // 免得海报墙+横幅整批重绑一遍（双倍渲染）。
            List<Movie.Video> home = data.videoList != null ? data.videoList
                    : (data.list != null ? data.list.videoList : null);
            if (home != null && !home.isEmpty()) {
                if (!samePosters(home)) posterAdapter.setItems(home);
                postersCategoryId = categories.get(0).id;
                setStatus("");
                saveHomeCache(home, categories.get(0).id);
            }
            if (parallelListCategoryId != null) {
                String startedId = parallelListCategoryId;
                parallelListCategoryId = null;
                snapshotCategories = false;
                if (startedId.equals(categories.get(0).id)) {
                    // 首分类已与 homeContent 并行在拉/已到，不重复拉一轮。
                    return;
                }
                // 分类变了：作废并行那轮，按新首分类重拉。
                listGeneration++;
                loadingList = false;
                ensureVms();
                listVm.cancelList(sourceKey);
            }
            loadCurrentCategory();
    }

    /** 与当前海报墙同批（同序同身份）：刷新/并行回来不整批重绑。 */
    private boolean samePosters(List<Movie.Video> list) {
        if (list == null || list.size() != posterAdapter.getItemCount())
            return false;
        for (int i = 0; i < list.size(); i++) {
            Movie.Video a = list.get(i), b = posterAdapter.item(i);
            if (a == null || b == null) return false;
            String ka = (TextUtils.isEmpty(a.sourceKey) ? sourceKey : a.sourceKey)
                    + "|" + a.id;
            String kb = (TextUtils.isEmpty(b.sourceKey) ? sourceKey : b.sourceKey)
                    + "|" + b.id;
            if (!ka.equals(kb)) return false;
            // 同 id 状态会变（盘搜开关 已关闭→已开启）：名字/备注/图变了必须重绑，
            // 只比身份会把新状态吞掉，点完开关看着没动。
            if (!eq(a.name, b.name) || !eq(a.note, b.note)
                    || !eq(a.pic, b.pic) || !eq(a.tag, b.tag)
                    || !eq(a.action, b.action)) return false;
        }
        return true;
    }

    private static boolean eq(String x, String y) {
        return x == null ? y == null : x.equals(y);
    }

    private void loadSort() {
        setStatus(""); // 后台加载不提示（Koh）
        ensureVms();
        pendingSortApi = Hawk.get(HawkConfig.API_URL, "");
        pendingSortSourceKey = sourceKey;
        if (!lastSortSourceKey.isEmpty() && !lastSortSourceKey.equals(sourceKey)) {
            sortVm.cancelHomeRequests(lastSortSourceKey);
            listVm.cancelList(lastSortSourceKey);
        }
        lastSortSourceKey = sourceKey;
        // 快照分类已铺上且是 HTTP 型站源（type 0/1/4）：首分类列表与
        // homeContent 并行拉，省一轮串行网络等待。爬虫型不并行，
        // 同一爬虫实例并发 home/category 可能串状态。
        parallelListCategoryId = null;
        if (snapshotCategories && folderId == null && !categories.isEmpty()
                && categoryIndex >= 0 && categoryIndex < categories.size()) {
            SourceBean home = ApiConfig.get().getHomeSourceBean();
            int type = home == null ? -1 : home.getType();
            if (type == 0 || type == 1 || type == 4) {
                // 并行拉快照海报所属分类（不只首分类），与选中分类对齐
                parallelListCategoryId = categories.get(categoryIndex).id;
                loadCurrentCategory();
            }
        }
        // 后台派发：type4 在调用线程同步等 getFixUrl 最长 20 秒，
        // 主线程直调冻屏。排队期间已被新一轮取代就跳过，不复活旧请求。
        final String sortKey = sourceKey;
        final String sortApi = pendingSortApi;
        sortDispatch.execute(() -> {
            if (!sortKey.equals(pendingSortSourceKey)
                    || !sortApi.equals(pendingSortApi)) return;
            sortVm.getSort(sortKey);
        });
    }

    // ------------------------------------------------------------ 分类筛选栏
    private boolean filterVisible() {
        return filterList != null && filterList.getVisibility() == View.VISIBLE
                && !filterChips.isEmpty();
    }

    /** 筛选行展开状态：按站源存（键名照原版 A），默认收起。 */
    private boolean showFilters() {
        return !sourceKey.isEmpty()
                && Prefs.bool("t4ProShowFilters_" + sourceKey, false);
    }

    private void toggleFilters() {
        if (sourceKey.isEmpty() || filterChips.isEmpty()) return;
        Hawk.put("t4ProShowFilters_" + sourceKey, !showFilters());
        updateFilterBar();
        // 焦点留在开关上不跳走；展开后按↓进筛选行，收起后按↓去横幅/海报
        if (filterToggleBtn != null
                && filterToggleBtn.getVisibility() == View.VISIBLE)
            filterToggleBtn.requestFocus();
    }

    /** 按当前分类 filters 重建筛选胶囊；无筛选/文件夹内整行隐藏，
     *  有筛选但开关收起时只留分类行右端「筛选」钮，不多占一行。 */
    private void updateFilterBar() {
        if (filterList == null) return;
        filterChips.clear();
        MovieSort.SortData cur = folderId == null && categoryIndex >= 0
                && categoryIndex < categories.size()
                ? categories.get(categoryIndex) : null;
        if (cur != null && cur.filters != null) {
            int groups = 0;
            for (MovieSort.SortFilter f : cur.filters)
                if (f != null && f.key != null && f.values != null
                        && !f.values.isEmpty()) groups++;
            for (MovieSort.SortFilter f : cur.filters) {
                if (f == null || f.key == null || f.values == null
                        || f.values.isEmpty()) continue;
                boolean hasEmpty = f.values.containsValue("");
                if (!hasEmpty) {
                    FilterChip all = new FilterChip();
                    all.groupKey = f.key;
                    all.groupName = f.name == null ? "" : f.name;
                    all.label = groups > 1 && !all.groupName.isEmpty()
                            ? all.groupName + "·全部" : "全部";
                    all.value = "";
                    filterChips.add(all);
                }
                for (java.util.Map.Entry<String, String> e : f.values.entrySet()) {
                    FilterChip chip = new FilterChip();
                    chip.groupKey = f.key;
                    chip.groupName = f.name == null ? "" : f.name;
                    String label = e.getKey() == null || e.getKey().isEmpty()
                            ? "全部" : e.getKey();
                    chip.label = groups > 1 && !chip.groupName.isEmpty()
                            ? chip.groupName + "·" + label : label;
                    chip.value = e.getValue() == null ? "" : e.getValue();
                    filterChips.add(chip);
                }
            }
        }
        filterAdapter.notifyDataSetChanged();
        boolean has = !filterChips.isEmpty();
        boolean showRow = has && showFilters();
        // 筛选行/钮隐藏前救焦点，不甩首页
        View curFocus = getCurrentFocus();
        if (!showRow && curFocus != null && isDescendant(filterList, curFocus)) {
            if (has && filterToggleBtn != null) filterToggleBtn.requestFocus();
            else focusFirstCategory();
        } else if (!has && curFocus == filterToggleBtn) {
            focusFirstCategory();
        }
        filterList.setVisibility(showRow ? View.VISIBLE : View.GONE);
        if (filterToggleBtn != null) {
            filterToggleBtn.setVisibility(has ? View.VISIBLE : View.GONE);
            // 筛选钮颜色口径统一跟焦点框
            filterToggleBtn.setTextColor(Ui.capsuleTextColor(
                    showFilters() ? Ui.focusColor() : Ui.MUTED));
            filterToggleBtn.setContentDescription(
                    showFilters() ? "隐藏筛选" : "显示筛选");
        }
    }

    private boolean chipSelected(FilterChip chip) {
        if (categoryIndex < 0 || categoryIndex >= categories.size()) return false;
        MovieSort.SortData cur = categories.get(categoryIndex);
        String sel = cur.filterSelect == null ? null
                : cur.filterSelect.get(chip.groupKey);
        if (chip.value.isEmpty()) return sel == null || sel.isEmpty();
        return chip.value.equals(sel);
    }

    private void pickFilter(FilterChip chip) {
        if (configLoading || folderId != null) return;
        if (categoryIndex < 0 || categoryIndex >= categories.size()) return;
        MovieSort.SortData cur = categories.get(categoryIndex);
        if (cur.filterSelect == null) cur.filterSelect = new java.util.HashMap<>();
        if (chip.value.isEmpty()) cur.filterSelect.remove(chip.groupKey);
        else cur.filterSelect.put(chip.groupKey, chip.value);
        // 只重绑同组胶囊变色，焦点留在当前胶囊不被整行重建毁掉
        for (int i = 0; i < filterChips.size(); i++) {
            if (filterChips.get(i).groupKey.equals(chip.groupKey))
                filterAdapter.notifyItemChanged(i);
        }
        ensureVms();
        listVm.cancelList(sourceKey);
        listGeneration++;
        loadingList = false;
        page = 1;
        pageCount = 1;
        loadCurrentCategory();
    }

    private void focusFirstFilter() {
        if (!filterVisible()) return;
        int target = 0;
        for (int i = 0; i < filterChips.size(); i++) {
            if (chipSelected(filterChips.get(i))) { target = i; break; }
        }
        focusFilterAt(target);
    }

    private void focusFilterAt(int pos) {
        if (pos < 0 || pos >= filterChips.size()) return;
        RecyclerView.ViewHolder vh = filterList.findViewHolderForAdapterPosition(pos);
        if (vh != null && vh.itemView.requestFocus()) return;
        filterList.scrollToPosition(pos);
        retryFilterFocus(pos, 0);
    }

    private void retryFilterFocus(int pos, int attempt) {
        filterList.post(() -> {
            RecyclerView.ViewHolder vh =
                    filterList.findViewHolderForAdapterPosition(pos);
            if (vh != null && vh.itemView.requestFocus()) return;
            if (attempt < 5) retryFilterFocus(pos, attempt + 1);
            // 落不上停原地，不甩分类/首页
        });
    }

    /** 分类行下方落点：有筛选栏先落筛选栏，否则横幅/海报墙（原行为）。 */
    private void focusBelowCategoryRow() {
        categoryReturnPos = Math.max(0, categoryIndex);
        bannerReturnPosterPos = 0;
        if (filterVisible()) { focusFirstFilter(); return; }
        if (bannerVisible()) focusBanner();
        else if (posterAdapter.getItemCount() > 0) focusPoster(0);
    }

    private class FilterAdapter extends RecyclerView.Adapter<FilterAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            Button btn;
            Holder(Button b) { super(b); btn = b; }
        }
        @NonNull @Override public Holder onCreateViewHolder(
                @NonNull ViewGroup parent, int vt) {
            Button b = Ui.capsule(MainActivity.this, "");
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(MainActivity.this, 38));
            lp.rightMargin = Ui.dp(MainActivity.this, 10);
            b.setLayoutParams(lp);
            return new Holder(b);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            FilterChip chip = filterChips.get(pos);
            h.btn.setText(chip.label);
            h.btn.setContentDescription(chip.groupName.isEmpty()
                    ? chip.label : chip.groupName + " " + chip.label);
            h.btn.setTextColor(Ui.capsuleTextColor(
                    chipSelected(chip) ? Ui.focusColor() : Ui.MUTED));
            RecyclerView.LayoutParams lp =
                    (RecyclerView.LayoutParams) h.btn.getLayoutParams();
            lp.rightMargin = Ui.dp(MainActivity.this,
                    pos == filterChips.size() - 1 ? 0 : 10);
            h.btn.setLayoutParams(lp);
            h.btn.setOnClickListener(v -> {
                int p = h.getBindingAdapterPosition();
                if (p >= 0 && p < filterChips.size()) pickFilter(filterChips.get(p));
            });
        }
        @Override public int getItemCount() { return filterChips.size(); }
    }

    private void loadCurrentCategory() {
        if (folderId != null) { page = 1; pageCount = 1; loadPage(1, true); return; }
        if (categoryIndex < 0 || categoryIndex >= categories.size()) return;
        page = 1; pageCount = 1;
        loadPage(1, true);
    }

    private void loadPage(int targetPage, boolean replace) {
        boolean inFolder = folderId != null;
        if (!inFolder && (categoryIndex < 0 || categoryIndex >= categories.size())) return;
        if (loadingList && !replace) return;
        ensureVms();
        if (loadingList) {
            // 换分类/刷新顶掉在飞的旧请求，不排队等它回来串屏
            listVm.cancelList(inFolder ? folderSourceKey : sourceKey);
        }
        loadingList = true;
        final int gen = ++listGeneration;
        final MovieSort.SortData sort = inFolder ? null : categories.get(categoryIndex);
        pendingListGen = gen;
        pendingListPage = targetPage;
        pendingListReplace = replace;
        pendingListTitle = inFolder ? folderTitle : sort.name;
        pendingListApi = Hawk.get(HawkConfig.API_URL, "");
        pendingListSourceKey = inFolder ? folderSourceKey : sourceKey;
        pendingListCategoryId = inFolder ? folderId : sort.id;
        if (replace) setStatus(""); // 后台加载不提示（Koh）
        // 后台派发同 loadSort：type4 同步等 getFixUrl 不许堵主线程。
        // 排队期间代次已变（换分类/切接口/取消）直接跳过。
        final String fSourceKey = folderSourceKey, fId = folderId;
        listDispatch.execute(() -> {
            if (gen != listGeneration) return;
            if (inFolder) listVm.getList(fSourceKey, fId, targetPage, null);
            else listVm.getList(sort, targetPage);
        });
    }

    private void onListResult(AbsXml data) {
        {
            final int gen = pendingListGen;
            final int targetPage = pendingListPage;
            final boolean replace = pendingListReplace;
            final String title = pendingListTitle;
            if (gen != listGeneration) return;
            // 身份校验：接口/站源/当前分类（或文件夹）任一已变，旧结果丢弃，
            // 且不碰 loadingList（它属于更新的那轮请求）。
            if (!pendingListApi.equals(Hawk.get(HawkConfig.API_URL, ""))) return;
            if (data != null && data.sourceKey != null && !data.sourceKey.isEmpty()
                    && !pendingListSourceKey.equals(data.sourceKey)) return;
            String currentCatId = folderId != null ? folderId
                    : (categoryIndex >= 0 && categoryIndex < categories.size()
                    ? categories.get(categoryIndex).id : null);
            if (pendingListCategoryId == null
                    || !pendingListCategoryId.equals(currentCatId)) return;
            loadingList = false;
            if (data == null || data.movie == null || data.movie.videoList == null
                    || (replace && targetPage == 1 && data.movie.videoList.isEmpty())) {
                // 失败/空返回保留同分类已显示海报，不清墙、不冲快照；
                // 换到别的分类的空结果照常报空，不拿旧分类海报冒充。
                if (replace && folderId == null
                        && pendingListCategoryId.equals(postersCategoryId)
                        && posterAdapter.getItemCount() > 0
                        && keepShownHomeContent()) return;
                if (replace && folderId != null && title != null
                        && title.trim().length() >= 2
                        && !title.contains("分类") && !title.contains("开关")
                        && !title.contains("设置") && !title.contains("筛选")
                        && !title.contains("全部")) {
                    // 文件夹下钻为空兜底：荐片类伪条目识别再漏也不停在
                    // 「加载失败」，直接全站搜索片名；先退回上一层，
                    // 搜索返回还停在原列表。真分类空结果同理搜分类名。
                    String kw = title.trim();
                    closeFolder();
                    Intent search = new Intent(this, SearchActivity.class);
                    search.putExtra("keyword", kw);
                    search.putExtra("allSources", true);
                    startActivity(search);
                    return;
                }
                if (replace) setStatus("「" + title + "」加载失败或为空，返回换一个试试");
                return;
            }
            page = Math.max(1, data.movie.page);
            // 有些源 pagecount 报 0/1 却还有下一页：先按还有一页探，
            // 探到空页在下面停住，不让尾部半屏空白干等。
            pageCount = data.movie.pagecount > page ? data.movie.pagecount
                    : (data.movie.videoList.isEmpty() ? page : page + 1);
            if (replace) {
                homeCacheGen++; // 真实列表已到，迟到的快照解析不许覆盖
                if (!samePosters(data.movie.videoList))
                    posterAdapter.setItems(data.movie.videoList);
                if (folderId == null) postersCategoryId = pendingListCategoryId;
                if (targetPage == 1 && folderId == null)
                    saveHomeCache(data.movie.videoList, pendingListCategoryId);
                if (replace && folderId != null && posterAdapter.getItemCount() > 0)
                    posterGrid.post(() -> focusPoster(0));
            }
            else if (data.movie.videoList.isEmpty()) pageCount = page;
            else {
                // 有些源不认页码、每页都回同一批：全是已有条目就停，别越翻越重复
                java.util.Set<String> have = new java.util.HashSet<>();
                for (int i = 0; i < posterAdapter.getItemCount(); i++) {
                    Movie.Video v = posterAdapter.item(i);
                    have.add((v.sourceKey == null ? "" : v.sourceKey) + "|" + v.id);
                }
                java.util.List<Movie.Video> fresh = new ArrayList<>();
                for (Movie.Video v : data.movie.videoList) {
                    if (have.add((v.sourceKey == null ? "" : v.sourceKey) + "|" + v.id)) {
                        fresh.add(v);
                    }
                }
                if (fresh.isEmpty()) pageCount = page;
                else posterAdapter.appendItems(fresh);
            }
            setStatus(page >= pageCount && posterAdapter.getItemCount() > 0
                    ? "已到底，共 " + posterAdapter.getItemCount() + " 部" : "");
            prefetchImages(posterAdapter.getItemCount());
        }
    }

    /**
     * 下一屏海报有界预取：从当前可见末尾之后取两行、去重、总量有界。
     * 旧版按列表总数取最后两行——首屏预取的是已绑定/远在尾部的图
     * （错对象），且每页结果都重复 preload 无上限。
     */
    private void prefetchImages(int from) {
        if (!resumed || posterGrid == null) return;
        int count = posterAdapter.getItemCount();
        if (count == 0) return;
        int start;
        GridLayoutManager lm = (GridLayoutManager) posterGrid.getLayoutManager();
        int lastVisible = lm == null ? -1 : lm.findLastVisibleItemPosition();
        if (lastVisible >= 0) start = lastVisible + 1;
        else start = Math.min(from, columns * 2);
        // 预取只取下一行；32 位轻量档再减半行
        int end = Math.min(count,
                start + (Ui.lite32() ? Math.max(1, columns / 2) : columns));
        int w = posterWidth(), h = posterHeight();
        for (int i = start; i < end; i++) {
            String pic = posterAdapter.item(i).pic;
            if (TextUtils.isEmpty(pic)) continue;
            String key = pic + "|" + w + "x" + h;
            if (!prefetchedPics.add(key)) continue;
            if (prefetchedPics.size() > 240) {
                java.util.Iterator<String> it = prefetchedPics.iterator();
                it.next(); it.remove();
            }
            Object model = Ui.picModel(pic);
            if (model != null) Glide.with(this).load(model)
                    .override(Ui.imgDim(w), Ui.imgDim(h))
                    .format(com.bumptech.glide.load.DecodeFormat.PREFER_RGB_565)
                    .preload();
        }
    }

    private int posterWidth() {
        int screen = Ui.realMetrics(this).widthPixels;
        // 网格左右外扩 CARD_MARGIN 后宽 = 屏宽 - 2*EDGE + 2*CARD_MARGIN
        return (screen - Ui.dp(this, Ui.EDGE_DP * 2 - Ui.CARD_MARGIN_DP * 2)) / columns
                - Ui.dp(this, Ui.CARD_MARGIN_DP * 2);
    }
    private int posterHeight() {
        return wideCards() ? (int) (posterWidth() * 9f / 16f)
                : (int) (posterWidth() * 1.42f);
    }

    private void focusBanner() {
        scrollGridTop();
        bannerView.requestFocus();
        if (bannerOverlay != null) bannerOverlay.post(this::syncBannerOverlay);
    }

    private void focusPoster(int pos) {
        Ui.focusGridItem(posterGrid, pos);
    }

    // ------------------------------------------------------------ 站源长按管理
    // 置顶/上移/下移/删除真接通并持久化：
    // - 自定义站源聚合接口（clan://localhost/Koreplay/peekpro_sources/sources.json，
    //   照原版 A LocalScriptSourceStore）：改 Hawk koreplay_local_script_sources 记录
    //   并重建 sources.json，删除同时删托管脚本文件；
    // - 普通接口：顺序/删除按接口地址作用域存 Hawk（native_source_order_<md5> /
    //   native_source_hidden_<md5>），接口重载后在 onConfigReady 重新应用，
    //   删除即从站源列表移除且重启不回来（删的是本机列表，不动接口本身）。
    private static final String CUSTOM_AGGREGATE_API =
            "clan://localhost/Koreplay/peekpro_sources/sources.json";
    private static final String CUSTOM_RECORDS_KEY = "koreplay_local_script_sources";

    private String sourceOrderKey() {
        return "native_source_order_" + Prefs.md5(Hawk.get(HawkConfig.API_URL, ""));
    }

    private String sourceHiddenKey() {
        return "native_source_hidden_" + Prefs.md5(Hawk.get(HawkConfig.API_URL, ""));
    }

    private boolean isCustomAggregate() {
        return CUSTOM_AGGREGATE_API.equals(Hawk.get(HawkConfig.API_URL, "").trim())
                && customRecords().length()>0;
    }

    private org.json.JSONArray customRecords() {
        try {
            String raw = Hawk.get(CUSTOM_RECORDS_KEY, "[]");
            return raw == null ? new org.json.JSONArray() : new org.json.JSONArray(raw);
        } catch (Throwable e) { return new org.json.JSONArray(); }
    }

    /** 接口就绪后应用本机站源顺序与删除记录（普通接口）。 */
    private void applySourcePrefs() {
        if (isCustomAggregate()) return;
        try {
            ArrayList<String> hidden = Hawk.get(sourceHiddenKey(), new ArrayList<String>());
            if (hidden != null) {
                for (String key : hidden) ApiConfig.get().removeSource(key);
            }
            ArrayList<String> order = Hawk.get(sourceOrderKey(), new ArrayList<String>());
            if (order != null && !order.isEmpty()) ApiConfig.get().reorderSources(order);
        } catch (Throwable ignored) {}
    }

    private void persistSourceOrder(List<SourceBean> ordered) {
        ArrayList<String> keys = new ArrayList<>();
        for (SourceBean b : ordered) if (b.getKey() != null) keys.add(b.getKey());
        if (isCustomAggregate()) {
            syncCustomRecords(keys, null);
        } else {
            Hawk.put(sourceOrderKey(), keys);
        }
        ApiConfig.get().reorderSources(keys);
    }

    /** 自定义站源记录同步：按 keys 重排（deletedKey 非空则删该条），重建 sources.json。 */
    private void syncCustomRecords(List<String> orderedKeys, String deletedKey) {
        new Thread(() -> {
            try {
                org.json.JSONArray records = customRecords();
                java.util.Map<String, org.json.JSONObject> byKey = new java.util.LinkedHashMap<>();
                org.json.JSONObject deleted = null;
                for (int i = 0; i < records.length(); i++) {
                    org.json.JSONObject r = records.optJSONObject(i);
                    if (r == null) continue;
                    if (deletedKey != null && deletedKey.equals(r.optString("key"))) deleted = r;
                    else byKey.put(r.optString("key"), r);
                }
                org.json.JSONArray next = new org.json.JSONArray();
                java.util.Set<String> seen = new java.util.HashSet<>();
                if (orderedKeys != null) {
                    for (String k : orderedKeys) {
                        org.json.JSONObject r = byKey.get(k);
                        if (r != null && seen.add(k)) next.put(r);
                    }
                }
                for (java.util.Map.Entry<String, org.json.JSONObject> e : byKey.entrySet()) {
                    if (seen.add(e.getKey())) next.put(e.getValue());
                }
                Hawk.put(CUSTOM_RECORDS_KEY, next.toString());
                java.io.File dir = new java.io.File(
                        android.os.Environment.getExternalStorageDirectory(),
                        "Koreplay/peekpro_sources");
                if (deleted != null) deleteManagedScript(deleted, next, dir);
                if (next.length() == 0) {
                    new java.io.File(dir, "sources.json").delete();
                } else {
                    rebuildCustomCatalog(next, dir);
                }
            } catch (Throwable ignored) {}
        }, "custom-source-sync").start();
    }

    private void deleteManagedScript(org.json.JSONObject deleted, org.json.JSONArray remaining,
                                     java.io.File dir) {
        try {
            String path = deleted.optString("path", "");
            if (path.isEmpty()) return;
            java.io.File file = new java.io.File(path);
            String canonical = file.getCanonicalPath();
            String root = dir.getCanonicalPath();
            if (!canonical.startsWith(root + java.io.File.separator)) return;
            for (int i = 0; i < remaining.length(); i++) {
                org.json.JSONObject r = remaining.optJSONObject(i);
                if (r != null && canonical.equals(
                        new java.io.File(r.optString("path", "")).getCanonicalPath())) return;
            }
            file.delete();
        } catch (Throwable ignored) {}
    }

    /** 重建 sources.json，字段照原版 A LocalScriptSourceStore.rebuildAggregate。 */
    private void rebuildCustomCatalog(org.json.JSONArray records, java.io.File dir)
            throws Exception {
        org.json.JSONArray sites = new org.json.JSONArray();
        String storageRoot = android.os.Environment.getExternalStorageDirectory()
                .getCanonicalPath();
        for (int i = 0; i < records.length(); i++) {
            org.json.JSONObject r = records.optJSONObject(i);
            if (r == null) continue;
            org.json.JSONObject site = new org.json.JSONObject();
            site.put("key", r.optString("key"));
            site.put("name", r.optString("name"));
            site.put("type", r.has("siteType") && !r.isNull("siteType")
                    ? r.optInt("siteType", 3) : 3);
            String api = r.optString("apiUrl", "");
            if (api.isEmpty()) {
                String path = new java.io.File(r.optString("path", "")).getCanonicalPath();
                api = path.startsWith(storageRoot + "/")
                        ? "clan://localhost/" + android.net.Uri.encode(
                                path.substring(storageRoot.length() + 1), "/")
                        : r.optString("path", "");
            }
            site.put("api", api);
            putFlexible(site, "ext", r.optString("ext", ""));
            putFlexible(site, "header", r.optString("header", ""));
            site.put("searchable", 1);
            site.put("quickSearch", 1);
            site.put("changeable", 1);
            sites.put(site);
        }
        org.json.JSONObject root = new org.json.JSONObject();
        root.put("sites", sites);
        dir.mkdirs();
        java.io.File out = new java.io.File(dir, "sources.json");
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
            fos.write(root.toString().getBytes("UTF-8"));
        }
    }

    private void putFlexible(org.json.JSONObject site, String key, String raw) {
        if (raw == null || raw.trim().isEmpty()) return;
        try {
            site.put(key, new org.json.JSONObject(raw.trim()));
        } catch (Throwable e1) {
            try { site.put(key, new org.json.JSONArray(raw.trim())); }
            catch (Throwable e2) {
                try { site.put(key, raw.trim()); } catch (Throwable ignored) {}
            }
        }
    }

    private void buildManagePanel() {
        managePanel = new FrameLayout(this);
        managePanel.setBackgroundColor(android.graphics.Color.argb(190, 0, 0, 0));
        managePanel.setVisibility(View.GONE);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        manageTitle = Ui.text(this, "", 20, Ui.TEXT);
        manageTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        manageTitle.setSingleLine(true);
        manageTitle.setEllipsize(TextUtils.TruncateAt.END);
        panel.addView(manageTitle);
        managePinBtn = manageButton(panel, "置顶到首位", v -> moveManagedSource(0, true));
        manageUpBtn = manageButton(panel, "上移一位", v -> moveManagedSource(-1, false));
        manageDownBtn = manageButton(panel, "下移一位", v -> moveManagedSource(1, false));
        manageDeleteBtn = manageButton(panel, "删除该站源", v -> deleteManagedSource());
        manageCancelBtn = manageButton(panel, "取消", v -> hideManagePanel(true));
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                Ui.dp(this, 300), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        managePanel.addView(panel, plp);
        rootFrame.addView(managePanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private Button manageButton(LinearLayout panel, String text,
                                View.OnClickListener listener) {
        Button b = Ui.capsule(this, text);
        b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 46));
        lp.topMargin = Ui.dp(this, 10);
        panel.addView(b, lp);
        return b;
    }

    private void showManagePanel(SourceBean bean) {
        if (!resumed || isFinishing() || isDestroyed()) return; // 18
        if (apiPanel != null) apiPanel.setVisibility(View.GONE); // 31 面板互斥
        if (managePanel == null) buildManagePanel();
        manageBean = bean;
        manageDeleteArmed = false;
        manageDeleteBtn.setText("删除该站源");
        manageTitle.setText(bean.getName() == null ? bean.getKey() : bean.getName());
        int idx = pickerSources.indexOf(bean);
        managePinBtn.setVisibility(idx > 0 ? View.VISIBLE : View.GONE);
        manageUpBtn.setVisibility(idx > 0 ? View.VISIBLE : View.GONE);
        manageDownBtn.setVisibility(idx >= 0 && idx < pickerSources.size() - 1
                ? View.VISIBLE : View.GONE);
        managePanel.setVisibility(View.VISIBLE);
        managePanel.bringToFront();
        View first = managePinBtn.getVisibility() == View.VISIBLE ? managePinBtn
                : manageDownBtn.getVisibility() == View.VISIBLE ? manageDownBtn
                : manageDeleteBtn;
        first.postDelayed(() -> {
            if (!resumed || managePanel.getVisibility() != View.VISIBLE)
                return;
            View cur = getCurrentFocus();
            if (cur != null && isDescendant(managePanel, cur)) return;
            first.requestFocus();
        }, 50);
    }

    private void hideManagePanel(boolean backToPicker) {
        if (managePanel != null) managePanel.setVisibility(View.GONE);
        manageBean = null;
        if (backToPicker && sourcePanel != null
                && sourcePanel.getVisibility() == View.VISIBLE) {
            int target = 0;
            for (int i = 0; i < pickerSources.size(); i++) {
                if (pickerSources.get(i).getKey() != null
                        && pickerSources.get(i).getKey().equals(sourceKey)) target = i;
            }
            focusPanelRow(sourceList, target, sourcePanel); // 20 重试验真
        }
    }

    /** delta=-1 上移 / +1 下移 / toTop 置顶；排序即时生效并持久化，面板不关可连移。 */
    private void moveManagedSource(int delta, boolean toTop) {
        if (manageBean == null) return;
        List<SourceBean> ordered = new ArrayList<>(ApiConfig.get().getSourceBeanList());
        int idx = -1;
        for (int i = 0; i < ordered.size(); i++) {
            if (ordered.get(i).getKey() != null
                    && ordered.get(i).getKey().equals(manageBean.getKey())) idx = i;
        }
        if (idx < 0) return;
        SourceBean bean = ordered.remove(idx);
        int target = toTop ? 0 : Math.max(0, Math.min(ordered.size(), idx + delta));
        ordered.add(target, bean);
        persistSourceOrder(ordered);
        pickerSources = new ArrayList<>(ApiConfig.get().getSourceBeanList());
        sourceList.getAdapter().notifyDataSetChanged();
        Toast.makeText(this, toTop ? "已置顶「" + bean.getName() + "」"
                : "已" + (delta < 0 ? "上移" : "下移") + "「" + bean.getName() + "」",
                Toast.LENGTH_SHORT).show();
        showManagePanel(bean);
    }

    private void deleteManagedSource() {
        if (manageBean == null) return;
        if (!manageDeleteArmed) {
            manageDeleteArmed = true;
            manageDeleteBtn.setText("再按一次确认删除");
            return;
        }
        SourceBean bean = manageBean;
        List<SourceBean> current = ApiConfig.get().getSourceBeanList();
        if (current.size() <= 1) {
            Toast.makeText(this, "至少留一个站源，不能删最后一个", Toast.LENGTH_SHORT).show();
            hideManagePanel(true);
            return;
        }
        int idx = pickerSources.indexOf(bean);
        boolean wasCurrent = bean.getKey() != null && bean.getKey().equals(sourceKey);
        SourceBean fallback = null;
        for (int i = idx + 1; i < pickerSources.size() && fallback == null; i++) {
            fallback = pickerSources.get(i);
        }
        for (int i = idx - 1; i >= 0 && fallback == null; i--) {
            fallback = pickerSources.get(i);
        }
        if (isCustomAggregate()) {
            List<String> keys = new ArrayList<>();
            for (SourceBean b : current) {
                if (!b.getKey().equals(bean.getKey())) keys.add(b.getKey());
            }
            syncCustomRecords(keys, bean.getKey());
        } else {
            ArrayList<String> hidden = Hawk.get(sourceHiddenKey(), new ArrayList<String>());
            if (hidden == null) hidden = new ArrayList<>();
            if (!hidden.contains(bean.getKey())) hidden.add(bean.getKey());
            Hawk.put(sourceHiddenKey(), hidden);
        }
        ApiConfig.get().removeSource(bean.getKey());
        pickerSources = new ArrayList<>(ApiConfig.get().getSourceBeanList());
        sourceList.getAdapter().notifyDataSetChanged();
        managePanel.setVisibility(View.GONE);
        manageBean = null;
        Toast.makeText(this, "已删除「" + bean.getName() + "」", Toast.LENGTH_SHORT).show();
        if (wasCurrent && fallback != null) {
            // 删掉当前源自动切相邻源（照原版 A）
            if (sourcePanel != null) sourcePanel.setVisibility(View.GONE);
            pickSource(fallback);
        } else {
            int target = Math.max(0, Math.min(idx, pickerSources.size() - 1));
            focusPanelRow(sourceList, target, sourcePanel);
        }
    }

    /** 站源选择：无框，标题+胶囊行悬浮在压暗背景上（Koh 选定收窄版，
     *  胶囊宽 228dp 为原 380dp 六成），当前站源 ● 标记，焦点白底深字，
     *  上下滚动，长名截断不撑宽，返回回站源胶囊。不用系统默认弹窗。 */
    private void buildSourcePanel() {
        sourcePanel = new FrameLayout(this);
        sourcePanel.setBackgroundColor(android.graphics.Color.argb(170, 0, 0, 0));
        sourcePanel.setVisibility(View.GONE);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        TextView title = Ui.text(this, "选择站源（长按置顶/排序/删除）", 18, Ui.TEXT);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        panel.addView(title);
        sourceList = new RecyclerView(this);
        sourceList.setLayoutManager(new LinearLayoutManager(this));
        Ui.tune(sourceList);
        sourceList.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
                Button b = Ui.capsule(MainActivity.this, "");
                b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                b.setSingleLine(true);
                b.setEllipsize(TextUtils.TruncateAt.END);
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = Ui.dp(MainActivity.this, 8);
                b.setLayoutParams(lp);
                return new RecyclerView.ViewHolder(b) {};
            }
            @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder h, int pos) {
                SourceBean bean = pickerSources.get(pos);
                Button b = (Button) h.itemView;
                boolean current = bean.getKey() != null && bean.getKey().equals(sourceKey);
                b.setText((current ? "● " : "") + bean.getName());
                b.setOnClickListener(v -> pickSource(bean));
                b.setOnLongClickListener(v -> { showManagePanel(bean); return true; });
            }
            @Override public int getItemCount() { return pickerSources.size(); }
        });
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        llp.topMargin = Ui.dp(this, 10);
        panel.addView(sourceList, llp);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                Ui.dp(this, 228), Ui.dp(this, panelHeightDp()));
        plp.gravity = Gravity.CENTER;
        sourcePanel.addView(panel, plp);
        rootFrame.addView(sourcePanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void showSourcePicker() {
        if (!resumed || isFinishing() || isDestroyed()) return; // 18
        // 31：面板互斥，不与接口/管理面板叠
        if (apiPanel != null) apiPanel.setVisibility(View.GONE);
        if (managePanel != null) managePanel.setVisibility(View.GONE);
        List<SourceBean> list = ApiConfig.get().getSourceBeanList();
        if (list == null || list.isEmpty()) {
            Toast.makeText(this, "还没加载接口，先去设置填地址", Toast.LENGTH_SHORT).show();
            return;
        }
        if (sourcePanel == null) buildSourcePanel();
        pickerSources = new ArrayList<>(list);
        sourceList.getAdapter().notifyDataSetChanged();
        sourcePanel.setVisibility(View.VISIBLE);
        int checked = 0;
        for (int i = 0; i < pickerSources.size(); i++) {
            if (pickerSources.get(i).getKey() != null && pickerSources.get(i).getKey().equals(sourceKey)) checked = i;
        }
        focusPanelRow(sourceList, checked, sourcePanel); // 20 重试验真
    }

    private void hideSourcePicker() {
        if (sourcePanel != null) sourcePanel.setVisibility(View.GONE);
        sourceBtn.requestFocus();
    }

    private void pickSource(SourceBean bean) {
        if (sourcePanel != null) sourcePanel.setVisibility(View.GONE);
        ensureVms();
        if (!sourceKey.isEmpty() && !sourceKey.equals(bean.getKey())) {
            sortVm.cancelHomeRequests(sourceKey);
            listVm.cancelList(sourceKey);
        }
        listGeneration++;
        loadingList = false;
        setStatus(""); // 切站源清旧状态提示（已到底/失败不串到新站源）
        ApiConfig.get().setSourceBean(bean);
        sourceKey = bean.getKey();
        sourceBtn.setText(bean.getName());
        lastPosterPos = -1;
        lastPosterKey = "";
        posterAdapter.setItems(new ArrayList<>());
        if (filterList != null) filterList.setVisibility(View.GONE);
        if (filterToggleBtn != null) filterToggleBtn.setVisibility(View.GONE);
        loadSort();
        sourceBtn.requestFocus();
    }

    /**
     * 接口 logo：配置顶层 logo 字段（ApiConfig.logo，core parseJson 读取，
     * 与现版 A 同字段）。接口自带的是动图（现版 A CategoryBar.TvSourceCluster
     * 用 Coil + AnimatedImageDecoder 按 120px 解码播放，MobileApp 注册解码器），
     * 原生版等效：Android 9+ 走系统 ImageDecoder（GIF/动图 WebP/APNG 出
     * AnimatedImageDrawable 播放），按 ~120px 采样解码不吃原图内存；
     * 低版本或系统解码失败回 Glide（GIF/动图 WebP 同样能动）。
     *
     * 之前不出图的根因：apiLogoImg 初始 GONE、Glide 又没给 override 尺寸，
     * Glide 的 ViewTarget 取不到 GONE 视图的尺寸就一直等布局，请求根本没发，
     * 而让它变 VISIBLE 的回调永远等不到——死锁，只剩「接」字兜底。
     * 现在加载前先 VISIBLE（兜底字在下层垫着），Glide 路径也补 override。
     */
    private void updateApiLogo() {
        final int gen = ++logoGeneration;
        String raw = ApiConfig.get().logo;
        if (TextUtils.isEmpty(raw) || TextUtils.isEmpty(raw.trim())) {
            showLogoFallback();
            return;
        }
        String resolved = resolveLogoUrl(raw.trim(),
                Hawk.get(HawkConfig.API_URL, ""));
        Object model = Ui.picModel(resolved);
        if (model == null) {
            showLogoFallback();
            return;
        }
        if (resolved.equals(cachedLogoUrl) && cachedLogoDrawable != null) {
            showLogoDrawable(cachedLogoDrawable);
            return;
        }
        // 先露出来再加载，绝不让 Glide 对着 GONE 视图等尺寸。
        apiLogoImg.setVisibility(View.VISIBLE);
        apiLogoFallback.setVisibility(View.VISIBLE);
        String fetchUrl = null;
        java.util.Map<String, String> fetchHeaders = null;
        if (model instanceof com.bumptech.glide.load.model.GlideUrl) {
            com.bumptech.glide.load.model.GlideUrl gu =
                    (com.bumptech.glide.load.model.GlideUrl) model;
            fetchUrl = gu.toStringUrl();
            fetchHeaders = gu.getHeaders();
        } else if (model instanceof String) {
            fetchUrl = (String) model;
        }
        if (android.os.Build.VERSION.SDK_INT >= 28 && fetchUrl != null
                && (fetchUrl.startsWith("http://") || fetchUrl.startsWith("https://"))) {
            final String url = fetchUrl;
            final java.util.Map<String, String> headers = fetchHeaders;
            new Thread(() -> {
                android.graphics.drawable.Drawable d = decodeLogoWithImageDecoder(url, headers);
                main.post(() -> {
                    if (gen != logoGeneration || isFinishing()) return;
                    if (d != null) {
                        cachedLogoUrl = resolved;
                        cachedLogoDrawable = d;
                        showLogoDrawable(d);
                    } else {
                        loadLogoWithGlide(model, resolved, gen);
                    }
                });
            }, "api-logo").start();
        } else {
            loadLogoWithGlide(model, resolved, gen);
        }
    }

    private void showLogoFallback() {
        apiLogoImg.setImageDrawable(null);
        apiLogoImg.setVisibility(View.GONE);
        apiLogoFallback.setVisibility(View.VISIBLE);
    }

    private void showLogoDrawable(android.graphics.drawable.Drawable d) {
        apiLogoImg.setImageDrawable(d);
        apiLogoImg.setVisibility(View.VISIBLE);
        apiLogoFallback.setVisibility(View.GONE);
        startLogoAnimation(d);
    }

    private static void startLogoAnimation(android.graphics.drawable.Drawable d) {
        if (Ui.lite32()) {
            // 轻量档动图 logo 静止首帧：Glide 可见时会自动播，必须显式停
            if (d instanceof android.graphics.drawable.Animatable)
                ((android.graphics.drawable.Animatable) d).stop();
            return;
        }
        if (d instanceof android.graphics.drawable.Animatable) {
            android.graphics.drawable.Animatable a =
                    (android.graphics.drawable.Animatable) d;
            if (!a.isRunning()) a.start();
        }
    }

    /** Glide 路径：必须给 override 尺寸（同现版 A 的 120px），不给就等 GONE 视图尺寸死锁。 */
    private void loadLogoWithGlide(Object model, String resolved, int gen) {
        apiLogoImg.setVisibility(View.VISIBLE);
        Glide.with(this).load(model)
                .override(120, 120)
                .fitCenter()
                .listener(new com.bumptech.glide.request.RequestListener<android.graphics.drawable.Drawable>() {
                    @Override public boolean onLoadFailed(com.bumptech.glide.load.engine.GlideException e,
                            Object m, com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable> t,
                            boolean first) {
                        if (gen == logoGeneration) showLogoFallback();
                        return false;
                    }
                    @Override public boolean onResourceReady(android.graphics.drawable.Drawable r, Object m,
                            com.bumptech.glide.request.target.Target<android.graphics.drawable.Drawable> t,
                            com.bumptech.glide.load.DataSource ds, boolean first) {
                        if (gen == logoGeneration) {
                            cachedLogoUrl = resolved;
                            cachedLogoDrawable = r;
                            apiLogoFallback.setVisibility(View.GONE);
                            apiLogoImg.setVisibility(View.VISIBLE);
                            startLogoAnimation(r);
                        }
                        return false;
                    }
                })
                .into(apiLogoImg);
    }

    /**
     * 系统 ImageDecoder 解 logo（Android 9+，同现版 A Coil 的 AnimatedImageDecoder）：
     * 带 picModel 拆出的防盗链请求头拉字节，采样到长边 ~120-240px 解码，
     * 动图出 AnimatedImageDrawable。失败返回 null 交 Glide 兜底（如 SVG 两边都解不了）。
     */
    private android.graphics.drawable.Drawable decodeLogoWithImageDecoder(
            String url, java.util.Map<String, String> headers) {
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setInstanceFollowRedirects(true);
            if (headers != null) {
                for (java.util.Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            if (conn.getResponseCode() / 100 != 2) return null;
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            try (java.io.InputStream in = conn.getInputStream()) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > 8 * 1024 * 1024) return null;
                }
            }
            byte[] bytes = out.toByteArray();
            if (bytes.length == 0) return null;
            android.graphics.ImageDecoder.Source source =
                    android.graphics.ImageDecoder.createSource(
                            java.nio.ByteBuffer.wrap(bytes));
            return android.graphics.ImageDecoder.decodeDrawable(source,
                    (decoder, info, src) -> {
                        int longest = Math.max(info.getSize().getWidth(),
                                info.getSize().getHeight());
                        int sample = 1;
                        while (longest / (sample * 2) >= 120) sample *= 2;
                        if (sample > 1) decoder.setTargetSampleSize(sample);
                    });
        } catch (Throwable e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * logo 地址补全：@Headers= 等后缀原样保留，只补地址本体。
     * ./ ../ core 已在解析配置时改写成绝对地址；这里补裸相对名、//协议相对、
     * clan:// 本地配置地址（照 core clanToAddress 的换算）。
     */
    static String resolveLogoUrl(String raw, String apiUrl) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.startsWith("data:")) return s;
        int at = s.indexOf('@');
        String base = at >= 0 ? s.substring(0, at) : s;
        String suffix = at >= 0 ? s.substring(at) : "";
        if (base.startsWith("http://") || base.startsWith("https://")) return s;
        if (base.startsWith("clan://localhost/")) {
            try {
                String addr = com.github.tvbox.osc.server.ControlManager.get()
                        .getAddress(true);
                return addr + "file/" + base.substring("clan://localhost/".length()) + suffix;
            } catch (Throwable ignored) {
                return s;
            }
        }
        if (base.startsWith("clan://")) {
            String link = base.substring("clan://".length());
            int slash = link.indexOf('/');
            if (slash > 0) {
                return "http://" + link.substring(0, slash) + "/file/"
                        + link.substring(slash + 1) + suffix;
            }
            return s;
        }
        if (apiUrl == null || apiUrl.trim().isEmpty()) return s;
        try {
            java.net.URI resolved = new java.net.URI(apiUrl.trim()).resolve(base);
            String scheme = resolved.getScheme();
            if ("http".equals(scheme) || "https".equals(scheme)) {
                return resolved.toString() + suffix;
            }
        } catch (Throwable ignored) {}
        return s;
    }

    /** 切换接口面板：无框收窄胶囊，与站源选择统一。列表照现版 A：
     *  Hawk api_line_list（名字+制表符+地址，core HistoryHelper 解析），
     *  当前接口 ● 标记，末项「接口管理」去设置添加。 */
    private void buildApiPanel() {
        apiPanel = new FrameLayout(this);
        apiPanel.setBackgroundColor(android.graphics.Color.argb(170, 0, 0, 0));
        apiPanel.setVisibility(View.GONE);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        TextView title = Ui.text(this, "切换接口", 20, Ui.TEXT);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        panel.addView(title);
        apiList = new RecyclerView(this);
        apiList.setLayoutManager(new LinearLayoutManager(this));
        Ui.tune(apiList);
        apiList.setAdapter(new RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            @NonNull @Override public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
                Button b = Ui.capsule(MainActivity.this, "");
                b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                b.setSingleLine(true);
                b.setEllipsize(TextUtils.TruncateAt.END);
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = Ui.dp(MainActivity.this, 8);
                b.setLayoutParams(lp);
                return new RecyclerView.ViewHolder(b) {};
            }
            @Override public void onBindViewHolder(@NonNull RecyclerView.ViewHolder h, int pos) {
                String[] item = pickerApis.get(pos);
                Button b = (Button) h.itemView;
                b.setTextColor(Ui.capsuleTextColor(Ui.TEXT));
                b.setBackground(Ui.capsuleBg(MainActivity.this));
                b.setText(item[0]);
                b.setOnClickListener(v -> pickApi(item));
            }
            @Override public int getItemCount() { return pickerApis.size(); }
        });
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        llp.topMargin = Ui.dp(this, 10);
        panel.addView(apiList, llp);
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
                Ui.dp(this, 228), Ui.dp(this, panelHeightDp()));
        plp.gravity = Gravity.CENTER;
        apiPanel.addView(panel, plp);
        rootFrame.addView(apiPanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void showApiPicker() {
        if (!resumed || isFinishing() || isDestroyed()) return; // 18
        // 31：面板互斥
        if (sourcePanel != null) sourcePanel.setVisibility(View.GONE);
        if (managePanel != null) managePanel.setVisibility(View.GONE);
        if (apiPanel == null) buildApiPanel();
        String current = Hawk.get(HawkConfig.API_URL, "");
        pickerApis = new ArrayList<>();
        ArrayList<String> lines = Hawk.get(HawkConfig.API_LINE_LIST, new ArrayList<String>());
        if (lines != null) {
            for (String line : lines) {
                String url = HistoryHelper.getApiLineUrl(line);
                if (TextUtils.isEmpty(url)) continue;
                String name = HistoryHelper.getApiLineName(line);
                if (TextUtils.isEmpty(name) || name.equals(url)) name = apiNameFromHistory(url);
                if (TextUtils.isEmpty(name) || name.equals(url)) name = hostOf(url);
                pickerApis.add(new String[]{(url.equals(current) ? "● " : "") + name, url});
            }
        }
        boolean curListed = false;
        for (String[] it : pickerApis) if (it[1].equals(current)) curListed = true;
        if (!curListed && !TextUtils.isEmpty(current)) {
            // 当前接口不在列表：显自定义名（历史里找回），没有才显域名
            String name = apiNameFromHistory(current);
            if (TextUtils.isEmpty(name) || name.equals(current)) name = hostOf(current);
            pickerApis.add(0, new String[]{"● " + name, current});
        }
        pickerApis.add(new String[]{"接口管理（添加接口）", ""});
        // 打开切换面板就后台预取其他接口配置进缓存，点下去直接命中本地，
        // 不等配置网络往返（只补缺失缓存，异步不挡面板）。
        // 31：预取封顶（轻量档 4 条、64 位 8 条），旧版全部接口
        // 一起预取，接口多时打开面板就打爆带宽/线程。
        int prefetchCap = Ui.lite32() ? 4 : 8;
        int prefetched = 0;
        for (String[] it : pickerApis) {
            if (prefetched >= prefetchCap) break;
            if (!it[1].isEmpty() && !it[1].equals(current)) {
                ApiConfig.get().prefetchConfig(it[1]);
                prefetched++;
            }
        }
        apiList.getAdapter().notifyDataSetChanged();
        apiPanel.setVisibility(View.VISIBLE);
        int target = 0;
        for (int i = 0; i < pickerApis.size(); i++) {
            if (pickerApis.get(i)[1].equals(current)) { target = i; break; }
        }
        focusPanelRow(apiList, target, apiPanel); // 20 重试验真
    }

    private String apiNameFromHistory(String url) {
        try {
            ArrayList<String> hist = Hawk.get(HawkConfig.API_HISTORY, new ArrayList<String>());
            if (hist != null) for (String line : hist)
                if (url.equals(HistoryHelper.getApiLineUrl(line)))
                    return HistoryHelper.getApiLineName(line);
        } catch (Throwable ignored) {}
        return "";
    }

    private String hostOf(String url) {
        // 含账号密码的接口地址不许原样上屏，兜底名也打码
        if (ApiLinkCrypto.isSensitive(url)) return "影视车";
        try {
            String host = android.net.Uri.parse(url).getHost();
            return TextUtils.isEmpty(host) ? url : host;
        } catch (Throwable e) {
            return ApiLinkCrypto.maskForDisplay(url);
        }
    }

    private void hideApiPicker() {
        if (apiPanel != null) apiPanel.setVisibility(View.GONE);
        apiLogoBtn.requestFocus();
    }

    private void pickApi(String[] item) {
        if (apiPanel != null) apiPanel.setVisibility(View.GONE);
        if (TextUtils.isEmpty(item[1])) {
            // 接口管理：去设置填/加接口。回来 onResume 比对接口地址，
            // 变了就 switchApiUi 刷新，不再回来还是旧接口。
            lastNavBtn = homeBtn;
            startActivity(new Intent(this, SettingsActivity.class));
            return;
        }
        String current = Hawk.get(HawkConfig.API_URL, "");
        apiLogoBtn.requestFocus();
        if (item[1].equals(current)) return;
        switchApiUi(current, item[1]);
    }

    /** 切接口统一入口（面板选/接口管理回来/设置回来共用）：
     *  存旧接口快照、取消在飞请求、秒显目标快照、后台重载；
     *  加载失败按 pendingApiSwitch 回滚到原接口。 */
    private void switchApiUi(String from, String to) {
        if (to == null || to.equals(from)) return;
        cancelForceRefreshRetry(); // 旧接口的自动重试不许串到新接口上
        setStatus(""); // 切接口先清旧状态提示，秒显快照也不带旧「已到底」
        homeCacheGen++; // 旧接口在飞的快照解析作废
        if (!TextUtils.isEmpty(from)) stashHomeSnapshot(from);
        // 记回滚目标：连续切换时保留最初那个成功接口，不回滚到半路的坏接口
        if (!TextUtils.isEmpty(from)
                && !(from.equals(pendingApiSwitchTo)
                    && !pendingApiSwitchFrom.isEmpty())) {
            pendingApiSwitchFrom = from;
        }
        pendingApiSwitchTo = to;
        // 取消旧接口还在飞的首页请求，不让它占着爬虫队列堵新接口
        ensureVms();
        if (!sourceKey.isEmpty()) {
            sortVm.cancelHomeRequests(sourceKey);
            listVm.cancelList(sourceKey);
        }
        listGeneration++;
        loadingList = false;
        ApiConfig.noteApiSwitch(from, to);
        if (ApiConfig.isNodeConfigUrl(from)) ApiConfig.invalidateNode(from);
        Hawk.put(HawkConfig.API_URL, to);
        shownApiUrl = to;
        Toast.makeText(this, "已切换接口，正在加载…", Toast.LENGTH_SHORT).show();
        // 先秒显目标接口上次的分类+海报（内存快照同步/落盘快照异步），
        // 后台再刷新；都没有才清屏，不许切一次空屏等一次。
        if (!applyHomeSnapshot(to)) {
            clearHomeUi();
            showHomeCacheFor(to);
        }
        reloadConfig();
    }

    private void clearHomeUi() {
        setStatus("");
        posterAdapter.setItems(new ArrayList<>());
        categories = new ArrayList<>();
        categoryIndex = -1;
        categoryAdapter.notifyDataSetChanged();
        snapshotCategories = false;
        shownContentSourceKey = "";
        postersCategoryId = "";
        page = 1;
        pageCount = 1;
        heroIndex = 0;
        bannerItemKey = "";
        bannerSignature = "";
        updateFilterBar();
    }

    /** 无框选择面板方向键：上下在列表内移（两端停），左右吞掉不逃到下层。 */
    private boolean handlePickerKeys(RecyclerView list, int count, int code,
                                     View cur, KeyEvent event) {
        if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
            return true;
        }
        if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
            int pos = -1;
            View v = cur;
            while (v != null && v.getParent() != list) {
                android.view.ViewParent parent = v.getParent();
                v = parent instanceof View ? (View) parent : null;
            }
            if (v != null) pos = list.getChildAdapterPosition(v);
            if (pos >= 0) {
                int target = code == KeyEvent.KEYCODE_DPAD_UP ? pos - 1 : pos + 1;
                if (target >= 0 && target < count) Ui.focusGridItem(list, target);
            }
            return true; // 焦点不在列表里也吞掉，绝不落到下层导航
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        noteUserKey(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            // 按了别的键就取消待退出状态，避免隔着操作误凑成两次返回。
            if (code != KeyEvent.KEYCODE_BACK) lastHomeBackAt = 0L;
            View cur = getCurrentFocus();
            // 欢迎信焦点陷阱：只能在同意/不同意之间移动或确认，
            // 方向键不许逃到下层导航/海报，返回键不生效（照原版 A）。
            // 旧版除返回外全放行，焦点能走进下层首页操作。
            if (disclaimerPanel != null && disclaimerPanel.getVisibility() == View.VISIBLE) {
                if (code == KeyEvent.KEYCODE_VOLUME_UP
                        || code == KeyEvent.KEYCODE_VOLUME_DOWN
                        || code == KeyEvent.KEYCODE_VOLUME_MUTE) {
                    return super.dispatchKeyEvent(event);
                }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT
                        || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (cur == disclaimerAcceptBtn)
                        disclaimerDeclineBtn.requestFocus();
                    else disclaimerAcceptBtn.requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_CENTER
                        || code == KeyEvent.KEYCODE_ENTER
                        || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                    if (cur == disclaimerAcceptBtn
                            || cur == disclaimerDeclineBtn) {
                        return super.dispatchKeyEvent(event);
                    }
                    disclaimerAcceptBtn.requestFocus();
                    return true;
                }
                // 上/下滚欢迎信（焦点仍在两钮上），返回/其余键全吞
                if ((code == KeyEvent.KEYCODE_DPAD_DOWN
                        || code == KeyEvent.KEYCODE_DPAD_UP)
                        && disclaimerScroll != null) {
                    disclaimerScroll.smoothScrollBy(0, Ui.dp(this,
                            code == KeyEvent.KEYCODE_DPAD_DOWN ? 160 : -160));
                }
                if (cur != disclaimerAcceptBtn && cur != disclaimerDeclineBtn)
                    disclaimerAcceptBtn.requestFocus();
                return true;
            }
            if (managePanel != null && managePanel.getVisibility() == View.VISIBLE) {
                if (code == KeyEvent.KEYCODE_BACK) { hideManagePanel(true); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
            // 面板开着时焦点封顶在面板内：第一项上键/最后一项下键停原地，
            // 左右不许跑到下层首页；只有返回关面板、确认选中关面板。
            if (sourcePanel != null && sourcePanel.getVisibility() == View.VISIBLE) {
                if (code == KeyEvent.KEYCODE_BACK) { hideSourcePicker(); return true; }
                return handlePickerKeys(sourceList, pickerSources.size(), code, cur, event);
            }
            if (apiPanel != null && apiPanel.getVisibility() == View.VISIBLE) {
                if (code == KeyEvent.KEYCODE_BACK) { hideApiPicker(); return true; }
                return handlePickerKeys(apiList, pickerApis.size(), code, cur, event);
            }
            // 焦点链：首页下→站源；站源右→精选、左停、上→首页、下→海报墙；
            // 精选左→站源；分类行上→导航、下→海报墙。
            if (cur == homeBtn && code == KeyEvent.KEYCODE_DPAD_DOWN) {
                sourceBtn.requestFocus();
                return true;
            }
            if (cur == bannerView) {
                // 照 A：整块一个焦点，左右不切横幅（轮播自动），右键去右侧卡
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) return true;
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (sideVisibleCount() > 0) sideCards[0].requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    if (filterVisible()) focusFirstFilter();
                    else focusCategoryPos(categoryReturnPos >= 0
                            ? categoryReturnPos : Math.max(0, categoryIndex));
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (posterAdapter.getItemCount() > 0)
                        focusPoster(Math.min(bannerReturnPosterPos,
                                posterAdapter.getItemCount() - 1));
                    return true;
                }
            }
            int sideIdx = sideIndexOf(cur);
            if (sideIdx >= 0) {
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) { focusBanner(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) return true;
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    if (sideIdx == 0) {
                        if (filterVisible()) focusFirstFilter();
                        else focusCategoryNearestX(cur);
                    } else sideCards[sideIdx - 1].requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (sideIdx < sideVisibleCount() - 1) sideCards[sideIdx + 1].requestFocus();
                    else if (posterAdapter.getItemCount() > 0)
                        focusPoster(Math.min(columns - 1, posterAdapter.getItemCount() - 1));
                    return true;
                }
            }
            if (cur == apiLogoBtn) {
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) { sourceBtn.requestFocus(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) return true;
                if (code == KeyEvent.KEYCODE_DPAD_UP) { homeBtn.requestFocus(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    focusBelowCategoryRow();
                    return true;
                }
            }
            if (cur == folderBackBtn) {
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) { sourceBtn.requestFocus(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) { focusFirstCategory(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_UP) { homeBtn.requestFocus(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    focusBelowCategoryRow();
                    return true;
                }
            }
            if (cur == sourceBtn) {
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (!folderStack.isEmpty()) folderBackBtn.requestFocus();
                    else focusFirstCategory();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) { apiLogoBtn.requestFocus(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_UP) { homeBtn.requestFocus(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    focusBelowCategoryRow();
                    return true;
                }
            }
            if (cur == filterToggleBtn) {
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) { focusFirstCategory(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) return true;
                if (code == KeyEvent.KEYCODE_DPAD_UP) { homeBtn.requestFocus(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    focusBelowCategoryRow();
                    return true;
                }
            }
            if (cur == posterGrid && (code == KeyEvent.KEYCODE_DPAD_UP
                    || code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                // 落焦失败焦点停在列表本身：自救落到记忆/首个可见海报。
                // 旧版直接吞键，方向键永久死掉。
                if (posterAdapter.getItemCount() > 0) {
                    int target = lastPosterPos >= 0
                            && lastPosterPos < posterAdapter.getItemCount()
                            ? lastPosterPos : 0;
                    GridLayoutManager lm =
                            (GridLayoutManager) posterGrid.getLayoutManager();
                    int first = lm == null ? -1
                            : lm.findFirstVisibleItemPosition();
                    if (lastPosterPos < 0 && first >= 0) target = first;
                    focusPoster(target);
                } else {
                    homeBtn.requestFocus();
                }
                return true;
            }
            if (cur != null && isDescendant(posterGrid, cur)) {
                // 海报墙内部严格同列/同行移动，不走系统几何找焦点。
                View child = childOf(posterGrid, cur);
                int pos = child == null ? -1 : posterGrid.getChildAdapterPosition(child);
                if (pos < 0 && posterAdapter.getItemCount() > 0
                        && (code == KeyEvent.KEYCODE_DPAD_UP
                            || code == KeyEvent.KEYCODE_DPAD_DOWN
                            || code == KeyEvent.KEYCODE_DPAD_LEFT
                            || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    focusPoster(0);
                    return true;
                }
                final View posterChild = child;
                if (Ui.moveGridFocus(posterGrid, columns, posterAdapter.getItemCount(), pos, code,
                        () -> {
                            bannerReturnPosterPos = Math.max(0, pos);
                            if (bannerVisible()) focusBanner();
                            else if (filterVisible()) focusFirstFilter();
                            else focusCategoryNearestX(posterChild);
                        }, null, this::loadNextPage)) return true;
            }
            if (cur != null && isDescendant(categoryList, cur)) {
                int pos = -1;
                View v = cur;
                while (v != null && v.getParent() != categoryList) {
                    android.view.ViewParent p = v.getParent();
                    v = p instanceof View ? (View) p : null;
                }
                if (v != null) pos = categoryList.getChildAdapterPosition(v);
                if (code == KeyEvent.KEYCODE_DPAD_LEFT && pos == 0) {
                    if (!folderStack.isEmpty()) folderBackBtn.requestFocus();
                    else sourceBtn.requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT
                        && pos >= categories.size() - 1
                        && filterToggleBtn != null
                        && filterToggleBtn.getVisibility() == View.VISIBLE) {
                    filterToggleBtn.requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_UP) { homeBtn.requestFocus(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (pos >= 0) categoryReturnPos = pos;
                    if (filterVisible()) focusFirstFilter();
                    else if (bannerVisible()) { bannerReturnPosterPos = 0; focusBanner(); }
                    else if (posterAdapter.getItemCount() > 0) {
                        // 分类序号不能直接当海报位置：抖音是第 7 个分类（序号 6），
                        // 6 列海报墙里位置 6 已是第二行，按↓会跳过第一行。
                        // 按胶囊实际横坐标落第一行同列（抖音胶囊在舞蹈列上方）。
                        focusPoster(firstRowColumnFor(v != null ? v : cur, pos));
                    }
                    return true;
                }
            }
            // 筛选栏：上回当前分类，下去横幅/海报墙，左端回站源，左右行内移
            if (cur != null && filterList != null
                    && isDescendant(filterList, cur)) {
                int pos = -1;
                View v = cur;
                while (v != null && v.getParent() != filterList) {
                    android.view.ViewParent parent = v.getParent();
                    v = parent instanceof View ? (View) parent : null;
                }
                if (v != null) pos = filterList.getChildAdapterPosition(v);
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    focusCategoryNearestX(cur);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (bannerVisible()) { bannerReturnPosterPos = 0; focusBanner(); }
                    else if (posterAdapter.getItemCount() > 0) focusPoster(0);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT && pos == 0) {
                    sourceBtn.requestFocus();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT && pos > 0) {
                    focusFilterAt(pos - 1);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT
                        && pos >= 0 && pos < filterChips.size() - 1) {
                    focusFilterAt(pos + 1);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (filterToggleBtn != null
                            && filterToggleBtn.getVisibility() == View.VISIBLE)
                        filterToggleBtn.requestFocus();
                    return true;
                }
            }
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (sourcePanel != null && sourcePanel.getVisibility() == View.VISIBLE) {
                hideSourcePicker();
                return true;
            }
            if (apiPanel != null && apiPanel.getVisibility() == View.VISIBLE) {
                hideApiPicker();
                return true;
            }
            if (!folderStack.isEmpty()) {
                lastHomeBackAt = 0L;
                closeFolder();
                return true;
            }
            View f = getCurrentFocus();
            // 导航其余项（直播/短剧/搜索/收藏/历史/设置）按返回回「首页」，不直接退应用。
            if (f != null && f != homeBtn && navBtns.contains(f)) {
                lastHomeBackAt = 0L;
                homeBtn.requestFocus();
                return true;
            }
            if (f == sourceBtn || f == apiLogoBtn || f == filterToggleBtn
                    || f == bannerView || sideIndexOf(f) >= 0) {
                lastHomeBackAt = 0L;
                homeBtn.requestFocus();
                return true;
            }
            if (f == posterGrid
                    || (f != null && f != homeBtn && isDescendant(posterGrid, f))) {
                lastHomeBackAt = 0L;
                homeBtn.requestFocus();
                return true;
            }
            if (f != null && isDescendant(categoryList, f)) {
                lastHomeBackAt = 0L;
                homeBtn.requestFocus();
                return true;
            }
            if (f != null && filterList != null && isDescendant(filterList, f)) {
                lastHomeBackAt = 0L;
                homeBtn.requestFocus();
                return true;
            }
            // 已在首页根状态（焦点在「首页」或无其它可返回层级）：
            // 第一次返回只提示，2 秒内再按一次才退出软件；长按连发不计数。
            if (event.getRepeatCount() > 0) return true;
            long now = android.os.SystemClock.elapsedRealtime();
            if (lastHomeBackAt != 0L && now - lastHomeBackAt <= 2000L) {
                lastHomeBackAt = 0L;
                finish();
            } else {
                lastHomeBackAt = now;
                Toast.makeText(this, "再按一次退出", Toast.LENGTH_SHORT).show();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private View childOf(View parent, View child) {
        View v = child;
        while (v != null && v.getParent() != parent) {
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        return v;
    }

    /**
     * 分类胶囊按↓落海报第一行同列：以胶囊中心横坐标对第一行各卡中心取最近列。
     * 第一行未挂载（海报墙已滚下去）时按网格宽度等分估列；坐标拿不到才退回序号取模。
     * 返回值恒在第一行内（0..min(columns,count)-1），绝不落到第二行。
     */
    private int firstRowColumnFor(View from, int fallbackPos) {
        int count = posterAdapter.getItemCount();
        int firstRow = Math.min(Math.max(columns, 1), count);
        if (firstRow <= 0) return 0;
        if (from == null || from.getWidth() <= 0 || posterGrid.getWidth() <= 0) {
            return Math.min(Math.max(fallbackPos, 0) % Math.max(columns, 1), firstRow - 1);
        }
        int[] fromLoc = new int[2];
        from.getLocationOnScreen(fromLoc);
        int centerX = fromLoc[0] + from.getWidth() / 2;
        int best = -1;
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < firstRow; i++) {
            RecyclerView.ViewHolder vh = posterGrid.findViewHolderForAdapterPosition(i);
            if (vh == null || vh.itemView.getWidth() <= 0) continue;
            int[] loc = new int[2];
            vh.itemView.getLocationOnScreen(loc);
            int dist = Math.abs(loc[0] + vh.itemView.getWidth() / 2 - centerX);
            if (dist < bestDist) { bestDist = dist; best = i; }
        }
        if (best >= 0) return best;
        int[] gridLoc = new int[2];
        posterGrid.getLocationOnScreen(gridLoc);
        int col = (centerX - gridLoc[0]) * Math.max(columns, 1) / posterGrid.getWidth();
        return Math.min(Math.max(col, 0), firstRow - 1);
    }

    private void loadNextPage() {
        if (!loadingList && page < pageCount) loadPage(page + 1, false);
    }

    private boolean isDescendant(View parent, View child) {
        // DecorView 的父级是 ViewRootImpl（不是 View），强转会 ClassCastException 闪退：
        // 导航右键切「直播」时焦点不在分类行里，判断一路爬到顶就崩。必须判类型再爬。
        View v = child;
        while (v != null) {
            if (v == parent) return true;
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        return false;
    }

    private class CategoryAdapter extends RecyclerView.Adapter<CategoryAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            Button btn;
            Holder(Button b) { super(b); btn = b; }
        }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            Button b = Ui.capsule(MainActivity.this, "");
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(MainActivity.this, 38));
            lp.rightMargin = Ui.dp(MainActivity.this, 10);
            b.setLayoutParams(lp);
            return new Holder(b);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            MovieSort.SortData s = categories.get(pos);
            h.btn.setText(s.name == null ? "" : s.name);
            // 当前分类粉字（状态列表，聚焦恒深字）；焦点滑过只移焦点不加载，
            // 确认才切换加载（Koh：综合热榜那排滑过每一项都会加载）。
            h.btn.setTextColor(Ui.capsuleTextColor(pos == categoryIndex ? Ui.PINK : Ui.TEXT));
            // 分类行右端对齐统一边距：末项不带右间距，滚到底时胶囊右缘 = EDGE_DP 线
            RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams) h.btn.getLayoutParams();
            lp.rightMargin = Ui.dp(MainActivity.this, pos == categories.size() - 1 ? 0 : 10);
            h.btn.setLayoutParams(lp);
            h.btn.setOnClickListener(v -> {
                int p = h.getBindingAdapterPosition();
                if (p >= 0) selectCategory(p);
            });
            // 长按分类（照原版 A）：当前分类长按刷新整个接口，非当前长按直接切过去
            h.btn.setOnLongClickListener(v -> {
                int p = h.getBindingAdapterPosition();
                if (p < 0) return false;
                if (p == categoryIndex) {
                    Toast.makeText(MainActivity.this, "正在刷新接口…", Toast.LENGTH_SHORT).show();
                    reloadConfig(true);
                } else {
                    selectCategory(p);
                }
                return true;
            });
        }
        @Override public int getItemCount() { return categories.size(); }
        private void selectCategory(int pos) {
            if (pos < 0 || pos >= categories.size()) return;
            if (pos == categoryIndex && folderId == null) return;
            clearFolder();
            ensureVms();
            listVm.cancelList(sourceKey);
            listGeneration++;
            loadingList = false;
            int oldPos = categoryIndex;
            categoryIndex = pos;
            if (oldPos >= 0) notifyItemChanged(oldPos);
            notifyItemChanged(pos);
            updateFilterBar();
            // 各分类快照秒出：先铺该分类上次第一页，后台拉最新替换；
            // 拉失败/空返回时 onListResult 保留已铺快照不清墙。
            // 带筛选选择的分类不铺默认快照（样子对不上）。
            MovieSort.SortData target = categories.get(pos);
            boolean defaultFilter = target.filterSelect == null
                    || target.filterSelect.isEmpty();
            if (defaultFilter
                    && Prefs.bool("kp_cache_home_instant", true)) {
                List<Movie.Video> snap = categorySnapshots.get(
                        categorySnapshotKey(Hawk.get(HawkConfig.API_URL, ""),
                                sourceKey, target.id));
                if (snap != null && !snap.isEmpty()
                        && !target.id.equals(postersCategoryId)) {
                    posterAdapter.setItems(new ArrayList<>(snap));
                    postersCategoryId = target.id;
                    shownContentSourceKey = sourceKey;
                    page = 1;
                    pageCount = 1;
                    heroIndex = 0;
                    bannerItemKey = "";
                    if (posterGrid != null) posterGrid.scrollToPosition(0);
                }
            }
            loadCurrentCategory();
        }
    }

    private class PosterAdapter extends RecyclerView.Adapter<PosterAdapter.Holder> {
        private final List<Movie.Video> items = new ArrayList<>();
        void setItems(List<Movie.Video> list) {
            // 焦点在海报墙里时整表替换（确认进文件夹/返回上一层）：
            // 焦点格被回收，系统先甩焦点到「首页」导航闪一下才回海报。
            // 换表前先停靠到海报墙本身，换完落回原位/首格，不闪首页。
            View cur = getCurrentFocus();
            boolean park = cur != null && cur != posterGrid
                    && isDescendant(posterGrid, cur);
            if (park) Ui.parkGridFocus(posterGrid);
            items.clear();
            if (list != null) items.addAll(list);
            notifyDataSetChanged();
            updateBanner();
            if (park) posterGrid.post(() -> {
                // 期间焦点已被用户/其他落焦带走就不抢；还停靠着才落回。
                // 23：放弃时必须解除停靠封锁，旧版直接 return 残留
                // FOCUS_BLOCK_DESCENDANTS，海报墙再也进不去。
                if (getCurrentFocus() != posterGrid) {
                    Ui.releaseGridPark(posterGrid);
                    return;
                }
                int count = getItemCount();
                if (count > 0) focusPoster(lastPosterPos >= 0
                        ? Math.min(lastPosterPos, count - 1) : 0);
                else {
                    Ui.releaseGridPark(posterGrid);
                    sourceBtn.requestFocus();
                }
            });
        }
        void appendItems(List<Movie.Video> list) {
            int start = items.size();
            items.addAll(list);
            notifyItemRangeInserted(start, list.size());
        }
        Movie.Video item(int i) { return items.get(i); }
        List<Movie.Video> snapshotItems() { return new ArrayList<>(items); }

        class Holder extends RecyclerView.ViewHolder {
            ImageView img; TextView title; TextView note;
            Holder(View root, ImageView i, TextView t, TextView n) {
                super(root); img = i; title = t; note = n;
            }
        }

        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup parent, int vt) {
            LinearLayout card = new LinearLayout(MainActivity.this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setFocusable(true);
            card.setFocusableInTouchMode(true);
            card.setElevation(0);
            int m = Ui.dp(MainActivity.this, 6);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(m, m, m, m);
            card.setLayoutParams(lp);
            FrameLayout frame = new FrameLayout(MainActivity.this);
            // 海报图方角不戳圆角框：整框按焦点框外圆角裁切
            clipRound(frame, Ui.cornerDp(10));
            // 焦点在卡片上，ring 是 frame 的子View：frame 必须先复制卡片状态，
            // ring 再复制 frame 的，焦点框才画得出来（只给 ring 开复制时
            // 它复制的是没焦点的 frame，白框永远不显示，真机找不到焦点）。
            frame.setDuplicateParentStateEnabled(true);
            ImageView img = new ImageView(MainActivity.this);
            img.setScaleType(ImageView.ScaleType.CENTER_CROP);
            img.setBackgroundColor(Ui.PANEL);
            frame.addView(img, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, posterHeight()));
            View ring = new View(MainActivity.this);
            ring.setBackground(Ui.posterFrame(MainActivity.this));
            ring.setDuplicateParentStateEnabled(true);
            frame.addView(ring, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, posterHeight()));
            card.addView(frame);
            TextView title = Ui.text(MainActivity.this, "", 14, Ui.TEXT);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(title);
            TextView note = Ui.text(MainActivity.this, "", 12, Ui.MUTED);
            note.setSingleLine(true);
            note.setEllipsize(TextUtils.TruncateAt.END);
            card.addView(note);
            return new Holder(card, img, title, note);
        }

        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            Movie.Video v = items.get(pos);
            // 布局档位切换后已挂载卡片也要换图高（竖卡 1.42 / 横卡 16:9）
            int ph = posterHeight();
            if (h.img.getLayoutParams().height != ph) {
                h.img.getLayoutParams().height = ph;
                View ring = ((FrameLayout) h.img.getParent()).getChildAt(1);
                ring.getLayoutParams().height = ph;
                h.img.requestLayout();
            }
            h.title.setText(v.name == null ? "" : v.name);
            h.note.setText(stripHtml(v.note)); // 备注剥 HTML 标签不显源码
            // 同图重绑跳过加载（Ui.loadPoster 内含 picModel 防盗链头处理）
            Ui.loadPoster(MainActivity.this, h.img, v.pic, posterWidth(), posterHeight());
            // 单击直达详情；长按封面拿片名进搜索搜各站源（照现版长按快搜）。
            // 长按走系统长按触发（遥控确认键长按/触摸长按），与单击、滚动不冲突，
            // 返回主页 onResume 按 lastPosterKey 回原海报。
            // 事件时按绑定位置重取条目：列表替换后捕获的旧 pos/v 会串位
            h.itemView.setOnClickListener(view -> {
                int p = h.getBindingAdapterPosition();
                if (p >= 0 && p < items.size())
                    openPosterItem(items.get(p), p, h.itemView);
            });
            h.itemView.setOnLongClickListener(view -> {
                int p = h.getBindingAdapterPosition();
                if (p < 0 || p >= items.size()) {
                    p = -1;
                    String boundKey = (TextUtils.isEmpty(v.sourceKey)
                            ? sourceKey : v.sourceKey) + "|" + v.id;
                    for (int i = 0; i < items.size(); i++) {
                        Movie.Video cur = items.get(i);
                        String k = (TextUtils.isEmpty(cur.sourceKey)
                                ? sourceKey : cur.sourceKey) + "|" + cur.id;
                        if (k.equals(boundKey)) { p = i; break; }
                    }
                    if (p < 0) return false;
                }
                Movie.Video cur = items.get(p);
                if (Ui.isFolder(cur) || TextUtils.isEmpty(cur.name)) return false;
                lastPosterPos = p;
                lastPosterKey = (TextUtils.isEmpty(cur.sourceKey)
                        ? sourceKey : cur.sourceKey) + "|" + cur.id;
                Intent it = new Intent(MainActivity.this, SearchActivity.class);
                it.putExtra("keyword", cur.name);
                startActivity(it);
                return true;
            });
            h.itemView.setOnFocusChangeListener((view, focused) -> {
                if (focused) {
                    int p = h.getBindingAdapterPosition();
                    if (p >= 0) lastPosterPos = p;
                }
            });
        }
        @Override public int getItemCount() { return items.size(); }
    }
}
