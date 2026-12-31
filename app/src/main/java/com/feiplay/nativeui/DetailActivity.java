package com.feiplay.nativeui;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.net.TrafficStats;
import android.os.StatFs;
import android.net.Uri;
import android.os.Bundle;
import android.util.TypedValue;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.lifecycle.Observer;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.Tracks;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.api.DanmakuApi;
import com.github.tvbox.osc.bean.Danmu;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.cache.RoomDataManger;
import com.github.tvbox.osc.data.AppDataManager;
import com.github.tvbox.osc.util.DanmuHelper;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;
import xyz.doikki.videoplayer.exo.MobileDecodeTrackSelector;
import xyz.doikki.videoplayer.exo.NextEpisodeMediaCache;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 详情+播放：播放器常驻，小屏/全屏只改容器尺寸不重建。
 * 全屏控件照现版 TvFullscreenChrome 复刻（原生 View 版）：
 * 顶部左片名·集名、右网速/时间纯文字；底部无整条底框，进度悬浮，
 * 12 个半透明胶囊（暂停/刷新/上一集/下一集/选集/音轨/字幕/弹幕/倍速/
 * 跳过片头/跳过片尾/设置），左右首尾循环，上下停原钮（片头片尾上下 ±1 秒），
 * 唤出落暂停钮，5 秒自动隐藏，设置直进更多设置，退出全屏走返回键。
 * 焦点：选集图标格式焦点框常在，正在播粉色，焦点白框，两者不打架。
 */
public class DetailActivity extends TvActivity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private String sourceKey, vodId, vodName, vodPic;
    private int detailConfigRetry = 0;
    private String appliedPoster = "", appliedBackdrop = "";
    private boolean dramaMode = false;
    private ImageView dramaCover;
    private TextView dramaPeopleTv, dramaEpSummaryTv;
    private Button dramaWatchBtn, dramaEpBtn;
    private Button collectBtn;
    private boolean collected = false;
    private int resumeEpisode = -1, resumeLine = -1;
    // TMDB 分集卡带过来的季+集号（-1 = 没带，走续播集）
    private int wantSeason = -1, wantEpisode = -1;
    // lines() 伪线路过滤缓存：同一 infoList 对象且条数没变不重复全扫
    private List<Movie.Video.UrlBean.UrlInfo> strippedLines;
    private int strippedLinesSize = -1;
    private int tickCount = 0;
    private int bottomProgressModeCache = -1;
    private long watermarkPrefsAt = 0;
    private boolean watermarkEnabledCache = false;
    // 面板行钮复用池：开面板不全量重建几十颗胶囊
    private final List<Button> panelBtnPool = new ArrayList<>();
    private String resumeFlag;
    private TextView titleTv, metaTv, descTv, statusTv, peopleTv;
    private boolean descExpanded = false;
    // 原版详情：左下海报信息、右页签/信息卡/合集
    private ImageView posterIv;
    private TextView leftTitleTv, playingLineTv, remarkTv, sourceCapsuleTv, tmdbTv, epHeaderTv, lineLabelTv;
    private Button continueBtn, viewBtn, sortBtn, epLocateBtn, followBtn, descBtn;
    private android.widget.HorizontalScrollView epRangeScroll;
    private LinearLayout epRangeRow;
    private int epRangePage = 0;
    private String epRangeSig = "";
    private TabIconView danmakuTabBtn, starIconBtn; // 页签行右端二图标（弹幕开关/收藏）；弹幕搜索入口全局删（Koh 2026-12-27）
    private final View[] tabBtns = new View[6];
    private final TextView[] tabLabels = new TextView[6];
    private final View[] tabBars = new View[6];
    private LinearLayout introPane, altPane;
    private LinearLayout mdbRowHost; // MDBList 多平台评分行容器（信息卡内，TMDB 行下）
    private TextView altTitleTv, altEmptyTv;
    private RecyclerView altGrid;
    private AltAdapter altAdapter;
    private final List<String[]> altItems = new ArrayList<>(); // {标题, 图片, 动作, 副题, 正文, 元信息}
    private int tabIndex = 0;
    private int plotSeason = 0; // 剧情签当前季（0=未选，照原版默认第1季）
    private int reviewFeed = 0; // 剧评签：0剧评（长评） 1短评，照原版默认剧评
    private String expandedAltKey = ""; // 剧情分集/剧评展开行（原版点开看全文）
    // 选集三档照 A EpisodeDisplayMode：0短集名网格 1源集名单列 2TMDB分集富卡
    private int epMode = 0;
    // 详情布局可切（Koh 2026-12-27 选方案二再优化·上下影院，先试不行退回）：
    // true=上下影院（上左播放/上右信息/下选集卡横排），false=上一个经典版。
    // 同一 Activity 同一套数据/播放/选集逻辑，只换容器排布，不重新接通。
    private boolean cinemaLayout = false, cinemaEpGrid = false;
    private Button layoutBtn, danmakuBtn;
    private LinearLayout cinemaActionRow;
    private LinearLayout cinemaCastRow;
    private LinearLayoutManager epLinearManager;
    private int cinemaPlayerW = 0;
    private boolean epReverse = false;
    private String tmdbBackdrop = "", tmdbPoster = "";
    private final List<String[]> tmdbRecommend = new ArrayList<>();
    // TMDB 真数据（匹配校验后才填，防串片）：id/类型/简介/演职/分集/Logo
    private int tmdbId = 0;
    private boolean tmdbMovie = false, tmdbMatched = false, tmdbFetchStarted = false;
    // 片段匹配直达身份：详情页已匹配到的编号/类型/IMDb/各季集数直接带进播放页
    // （照 Kore 播放请求带 tmdbId），不再靠播放页按片名重刮+评分门槛，
    // 重刮失败也不把已知的编号弄丢。正式刮削回来后以正式数据为准。
    private int segSeedTmdbId = 0;
    private boolean segSeedMovie = false;
    private String segSeedImdbId = "";
    private final java.util.TreeMap<Integer, Integer> tmdbSeasonCounts =
            new java.util.TreeMap<>();
    // 首帧种子：已刮素材（HeroArt 落盘缓存）先上屏，TMDB 正式回来只换同位内容，
    // 不再先显未刮削版、刮完整页跳一遍。种子只管图/评分行，不冒充已匹配。
    private boolean tmdbSeeded = false;
    private String tmdbOverview = "", tmdbGenres = "", tmdbLogoUrl = "", tmdbImdbId = "";
    private String tmdbTitle = "", tmdbYear = ""; private double tmdbVote = 0; private boolean doubanFetchStarted = false;
    private String tmdbFailReason = "";
    private final List<String[]> tmdbCast = new ArrayList<>(); // {名, 角色/职位, 头像}
    private final List<String[]> tmdbCrew = new ArrayList<>();
    private final List<String[]> tmdbBackdrops = new ArrayList<>(); // {标题, 图}
    // 季 -> 分集 {集号, 集名, 简介, 缩略图, 播出日, 时长分, 评分}
    private final java.util.TreeMap<Integer, List<String[]>> tmdbSeasons = new java.util.TreeMap<>();
    // 剧情照原版：季简介/季聚合演职（aggregate_credits）/电影时长
    private final java.util.TreeMap<Integer, String> tmdbSeasonOverview = new java.util.TreeMap<>();
    private final java.util.TreeMap<Integer, List<String[]>> tmdbSeasonCast = new java.util.TreeMap<>();
    private int tmdbRuntime = 0;
    private final List<String[]> tmdbReviews = new ArrayList<>(); // {作者, 评分, 正文, 日期}
    private final List<String[]> doubanReviews = new ArrayList<>(); // 豆瓣短评+长评
    private boolean doubanReviewsStarted = false, doubanReviewsDone = false;
    private ImageView style2BackdropIv, logoIv, titleLogoIv, watermarkIv;
    private LinearLayout leftTexts; // 左下文本列（简介展开按其高度算可放行数）
    private String appliedLogoUrl = "";
    private LinearLayout segmentRow;
    private Button segmentBtn, segmentCancelBtn;
    private android.graphics.drawable.ClipDrawable segmentFill;
    private GradientDrawable segmentFillShape;
    // 画质（playerContent 成对数组）与外挂字幕（解析结果 subtitle* 字段）
    private final List<String[]> qualityOptions = new ArrayList<>(); // {画质名, url}
    private final List<Map<String, String>> qualityOptionHeaders = new ArrayList<>(); // 与 qualityOptions 同序，每档自己的请求头
    private int qualityIndex = 0;
    // 画质记忆（照上游带画质名走）：手动选的画质名记住，换集/预载/换源/
    // 重解析按名匹配同档，找不到回第一档；旧版每集下标清零回第一档。
    private String preferredQualityName = "";
    // 共用解析的独立取消令牌：换集/退页只取消自己这一轮，不串别的请求
    private PlayResolve.Token playResolveToken;
    private PlayResolve.Token preloadResolveToken;
    // 自动换源续播（照上游 2.0.0，Koh 定开关默认开）：起播/缓冲超时或报错恢复
    // 不了时去别的站源搜同一部、按集号对上同一集、带位置+画质接着播。
    private boolean autoSwitching = false;
    private int autoSwitchGen = 0;
    /** 退后台时挂起的自动换源：后台绝不搜源起播，回前台再接着换。 */
    private String pendingAutoSwitchReason;
    private long backgroundSince = 0;
    private long lastWatchdogAt = 0;
    private long startupSince = 0;      // 本集起播请求发出时刻（解析也算等待）
    private boolean awaitingStart = false; // 还没出画（解析/起播缓冲中）
    private long bufferingSince = 0;    // 播放中进入缓冲的时刻，0=没在缓冲
    private int errorStage = 0;         // 出错恢复阶梯：0自恢复 1重解析 2换源
    private boolean keepErrorStage = false; // 内部重解析/换源起播不重置阶梯
    private long playingStableSince = 0;
    private Runnable errorRecoverRunnable;
    // 失败过的站源/线路记账（10 分钟内不再重复试，防换源循环）
    private final java.util.Map<String, Long> failedSourceAt = new HashMap<>();
    private final java.util.Map<String, Long> failedLineAt = new HashMap<>();
    private final List<String[]> externalSubs = new ArrayList<>(); // {标签, url}
    private String currentPlayUrl = "";
    private Map<String, String> currentPlayHeaders = null;
    // 播放失败诊断（失败提示里显示）：解析赢家线路 + EXO 错误码/HTTP 状态，
    // 旧版错误码被恢复阶梯吞掉，真机只剩一句「播放失败」没法定位。
    private String lastResolveDiag = "";
    private String lastErrorDiag = "";
    // 智能片头片尾段落 {kind, startMs, endMs, auto}（照 A SegmentRepository/SegmentRules）
    private final List<Object[]> smartSegments = new ArrayList<>();
    private String segmentLoadedKey = "";
    private int segmentLoadedEp = -1, segmentLoadedLine = -1, segmentLoadedTmdbId = 0;
    private long segmentLoadedDuration = 0;
    private boolean segmentFetching = false, segmentLoaded = false;
    private int segmentFetchGen = 0;
    private long segmentRetryAt = 0;
    private String segmentStateText = "";
    private String segmentNotifiedKey = "";
    private Object[] segmentActive = null;
    private Object[] segmentDismissed = null;
    private final java.util.Set<String> segmentSuppressed = new java.util.HashSet<>();
    private long segmentCountdownMs = 0, segmentCountdownLastAt = 0;
    private long segmentManualSeekAt = -1;
    // 照 A SegmentRepository 缓存：有片段 7 天 / 无片段与 404 一天，429 按 Retry-After 冷却
    private static final java.util.Map<String, Object[]> SEGMENT_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Long> SEGMENT_COOLDOWN =
            new java.util.concurrent.ConcurrentHashMap<>();
    private long centerDownAt = 0;
    private boolean boostActive = false;
    private RecyclerView lineList, episodeGrid;
    private GridLayoutManager epLayoutManager; // 合集常驻布局管理器，切换只改 span 不换实例
    private LineAdapter lineAdapter;
    private EpisodeAdapter episodeAdapter;
    private FrameLayout playerFrame;
    // 显示播放背景（mobile_player_bg，照 A PosterLayer）：未起播/准备期封面垫底，
    // 起播（STATE_READY）后藏起；关开关只剩纯黑底。
    private ImageView playerBgIv;
    private View playerBgDim;
    private boolean playerBgStarted = false;
    private String appliedPlayerBg = "";
    private View surface; // SurfaceView 或 TextureView（play_render 真消费）
    private int videoW = 0, videoH = 0;
    private DanmakuView danmaku;
    private TextView subtitleTv;
    private TextView seamlessTip; // 右下角「无缝衔接成功」提示（不抢焦点，4 秒自动消失）
    private final Runnable hideSeamlessTip = () -> {
        if (seamlessTip == null) return;
        if (Ui.lite32()) { seamlessTip.setVisibility(View.GONE); return; }
        seamlessTip.animate().cancel();
        seamlessTip.animate().alpha(0f).setDuration(300)
                .withEndAction(() -> {
                    if (seamlessTip != null) seamlessTip.setVisibility(View.GONE);
                }).start();
    };
    private SeekHud seekHud;
    private long pendingSeekTarget = -1;
    private long skipCheckScheduledFor = -1;
    private final Runnable skipCheck = this::runSkipCheck;
    private void runSkipCheck() {
        skipCheckScheduledFor = -1;
        if (player != null && resumed && !destroyed)
            autoSkip(player.getCurrentPosition(), player.getDuration());
    }
    private final Runnable commitSeekRunnable = this::commitPendingSeek;
    private final Runnable hideSeekHudRunnable = () -> {
        if (seekHud != null) seekHud.setVisibility(View.GONE);
    };
    // 全屏控件层（常驻保活，隐藏时 GONE 不绘制不占焦点）
    private FrameLayout chrome;
    private TextView chromeTitle, chromeStatus, elapsedTv, remainTv;
    private ProgressView progressView;
    private ProgressView miniProgress;
    private final Button[] dock = new Button[12];
    private ScrollView panelScroll;
    private LinearLayout panel;
    // 全屏选集网格面板（分段+4列网格，深色半透、底挨进度条、面板拉长，照预览定版）
    private LinearLayout epPanel;
    private LinearLayout epSegRow;
    private android.widget.HorizontalScrollView epSegScroll;
    private LinearLayout epGridBox;
    private TextView epPanelCount;
    private final List<Button> epSegBtns = new ArrayList<>();
    private final List<View> epCellViews = new ArrayList<>();
    private int epSegIndex = 0;
    private int epLastCol = 0;
    private static final int EP_SEG_SIZE = 20;
    private static final int EP_COLS = 4;
    private ExoPlayer player;
    private final Runnable segmentTick = () -> {
        if (player != null)
            updateSegmentCapsule(player.getCurrentPosition(), player.getDuration());
    };
    private DefaultTrackSelector trackSelector;

    private Movie.Video detail;
    private int lineIndex = 0;
    private int episodeIndex = -1;
    private boolean fullscreen = false;
    private boolean controlsVisible = false;
    private View panelOpener;
    private Runnable panelReturn;
    // 更多设置数值行左右直调：行号 -> (方向 -1/+1) -> 新行文案（原地刷新，不重建面板丢焦）
    private java.util.Map<Integer, java.util.function.IntFunction<String>> panelAdjusters;
    // 本集播放结果自带弹幕地址（源自带 danmaku/danmu），优先于弹幕服务搜索
    private String episodeDanmakuUrl = "";
    // WS 实时弹幕（星河共影等源自带 ws:// 地址）：连接在 loadDanmakuUrl 分流起
    private WsDanmakuService wsDanmaku;
    private boolean wsDanmakuQuiet = true;
    private long resumePos = 0;
    private int resumeForEpisode = -1;
    private int playGeneration = 0;
    // 无缝衔接预加载（照 A 版三级：L1 预解析地址 / L2 提前入队缓冲 / L3 播放列表接力）
    private int preloadIdx = -1;          // 已预载的目标集下标
    private int preloadForIdx = -1;       // 预载是为哪一集准备的（换集即失效）
    private String preloadUrl = null;
    private String preloadDanmakuUrl = "";
    private Map<String, String> preloadHeaders = null;
    private boolean preloadResolving = false;
    private int preloadResolvingIdx = -1; // 在飞预解析的目标集（手动点中合并等同一次，照 Kore）
    // 手动点中在飞预解析时的等待者：true=解析成功消费预载地址，false=失败走正常解析
    private java.util.function.Consumer<Boolean> preloadResolveWaiter;
    private boolean preloadQueued = false; // 已 addMediaSource 入队
    private String preloadKey = null;     // 磁盘预缓存稳定键（照 A stableCacheKey）
    private int precacheStartedFor = -1;  // 已启动磁盘预缓存的目标集
    private volatile long precacheBytes = 0;
    private int preloadGeneration = 0;
    // 预载失败退避：同一集最多试 4 次，间隔 2/4/8/16 秒，不许 500ms 刷解析
    private int preloadFailForIdx = -1;
    private int preloadQueueFailedFor = -1; // 入队抛错的集，本集不再反复试入队
    private int preloadFailCount = 0;
    private long preloadRetryAt = 0;
    private long preloadResolveStartedAt = 0;
    private long preloadExpiresAt = 0;   // 照 A PlayUrlExpiry：预载地址过期时刻，过期重解析
    private int preloadRefreshForIdx = -1;
    private int preloadRefreshCount = 0; // 照 A 同一集过期刷新最多 2 次
    private volatile boolean precacheFailed = false;
    private volatile boolean precacheDone = false; // 预缓存真下完（片头后整段落盘）
    // 无缝接力交接：预载集的画质/外挂字幕随接力一起换，不串上一集的
    private final List<String[]> preloadQualities = new ArrayList<>();
    private final List<Map<String, String>> preloadQualityHeaders = new ArrayList<>();
    private final List<String[]> preloadSubs = new ArrayList<>();
    private int preloadQualityIndex = 0;
    private int seamlessAdoptedIdx = -1; // 刚无缝接力的集（起播即出错时重解析恢复一次）
    private String lastPreloadHitSummary = ""; // 照 A 本集起播诊断（播放信息）
    private int seamlessRecoveredIdx = -1;
    // 生命周期：销毁守卫 + observeForever 解绑清单 + 后台暂停/回前台续播
    private volatile boolean destroyed = false;
    private boolean resumed = false;
    private boolean wasPlayingBeforePause = false;
    // 累计观看采样（照 A PlaybackWatchTimer：墙钟、只算真在播的时段）
    private long watchLastSampleAt = 0;
    private boolean watchWasPlaying = false;
    private String watchApiCache = null;
    private final Runnable watchTick = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            try {
                long now = System.currentTimeMillis();
                boolean playing = player != null && player.isPlaying()
                        && episodeIndex >= 0;
                if (watchWasPlaying && watchLastSampleAt > 0) {
                    long delta = now - watchLastSampleAt;
                    // 睡眠/进程冻结的大间隔不算观看，单拍封顶 2 秒。
                    // 接口只读一次缓存：以前每 500ms 读 Hawk 解密，
                    // Hawk 存储一坏就每拍抛异常带崩详情页（真机栈）。
                    if (delta > 0) {
                        if (watchApiCache == null)
                            watchApiCache = RoomDataManger.currentHistoryApi();
                        WatchTime.add(DetailActivity.this, watchApiCache,
                                Math.min(delta, 2000L));
                    }
                }
                watchLastSampleAt = now;
                watchWasPlaying = playing;
            } catch (Throwable ignored) {
                // 计时采样失败不许带崩播放，下一拍继续
            }
            // 没在播就降拍：暂停时 500ms 空转采样纯浪费（32 位更明显），
            // 播起来 onIsPlayingChanged 立刻唤醒，不漏计。
            boolean playingNow = player != null && player.isPlaying();
            main.postDelayed(this, playingNow ? 500
                    : Ui.lite32() ? 5000 : 1000);
        }
    };
    private final List<Runnable> observerCleanups = new ArrayList<>();
    private View fullscreenReturnFocus;
    private int pendingAutoEpisode = -1; // 自动播放关时待手动起播的集
    private Runnable pendingSubtitleCue;
    private String playErrorText = ""; // 全屏控件栏常驻错误提示，起播成功清掉
    private long playStartedAt = 0;
    private boolean danmakuUserOff = false;
    // 弹幕加载中状态+代次：加载中再按关=取消，回来不许自己亮；
    // 代次防取消后旧搜索/旧拉取回调盖掉新一轮。
    private boolean danmakuLoading = false;
    private boolean danmakuReloadPending = false;
    private int danmakuLoadGen = 0;
    // 弹幕开关：本集搜过一次就记住结果，开/关只显隐不重复搜；换集换线路才重搜
    private String danmakuSearchedKey = "";
    private String danmakuFailReason = "";
    /** 弹幕拉取共用小池：旧版每次 new 线程、换集旧拉取还在跑，
     *  连换几集就攒几条线程同时拉。池封顶 2，排队中的旧任务可取消，
     *  跑着的靠代次作废结果。 */
    private static final java.util.concurrent.ExecutorService DANMAKU_POOL =
            java.util.concurrent.Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "danmaku-load");
                t.setDaemon(true);
                return t;
            });
    private java.util.concurrent.Future<?> danmakuLoadFuture;
    // 跳过片头/片尾（秒，按剧名存，各集共用，逻辑照现版 PlayerSession）
    private int skipIntro = 0, skipOutro = 0;
    private boolean introApplied = false, outroStopped = false;
    private String skipLoadedFor = null;
    // 自己学片头片尾（方案一）：模式 0关 1提示后跳 2直接跳（默认直接跳，
    // 与旧手动设好就自动跳一致）；学会时记总时长，换源时长差太多只提示。
    private int skipBaselineDurSec = 0;
    private int learnedPromptKind = 0; // 1片头 2片尾
    private long seekLearnFromPos = -1;
    private boolean subtitleOn = true;
    private int audioTrackCount = 0;
    private float speed = 1f;
    private long lastRxBytes = -1, lastRxTime = 0;
    private String netSpeedText = "";
    private final Runnable hideControls = () -> setControlsVisible(false);
    private int sleepMinutes = 0;
    private LinearLayout chromeBottom;
    private FrameLayout.LayoutParams chromeBottomLp;
    private LinearLayout chromeTimeRow, chromeDockRow;
    private long subtitleDelayMs = 0;
    private final Runnable sleepPause = () -> {
        sleepMinutes = 0;
        if (player != null) player.pause();
        Toast.makeText(this, "定时关闭：已暂停", Toast.LENGTH_SHORT).show();
    };
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            boolean lite = Ui.lite32();
            // 后台不跑 tick：不自动跳集/不起播下一集，回前台 onResume 再续。
            // 32 位轻量档后台不续排（onPause 本就摘 tick、onResume 重挂），
            // 不留 1 秒空转；64 位照旧续排等回前台。
            if (!resumed) {
                if (!lite) main.postDelayed(this, 1000);
                return;
            }
            if (player != null) {
                long pos = player.getCurrentPosition();
                long dur = player.getDuration();
                danmaku.setPosition(pos, player.isPlaying(), speed);
                checkPlayWatchdog();
                autoSkip(pos, dur);
                if (fullscreen && controlsVisible) updateChrome(pos, dur);
                updateMiniProgress(pos, dur);
                // 预载窗口/智能片段拉取/水印都是秒级事，1 秒一拍足够；
                // 旧版全家桶挤在 500ms tick 里每拍读一串 Prefs/Hawk。
                // 片段胶囊倒计时有自己的 100ms segmentTick，不受影响。
                // 32 位 tick 本身降到 1 秒一拍（见下），这一组变 2 秒
                // 一拍（窗口都是几十秒级，够用）；用户暂停时整组跳过
                // 不空转（缓冲中 playWhenReady=true 不算暂停，照跑）。
                boolean userPaused = lite && !player.isPlaying()
                        && !player.getPlayWhenReady();
                boolean evenTick = (++tickCount & 1) == 0;
                // 临近片尾（55 秒内）预载每拍都查：32 位 tick 1 秒、
                // 隔拍就是 2 秒，L3 入队/25 秒死线窗口容易被隔过去。
                boolean nearEnd = dur > 0 && dur - pos <= 55_000;
                if (!userPaused && (evenTick || nearEnd))
                    maybePreloadNext(pos, dur);
                if (!userPaused && evenTick) {
                    syncSmartSegments(pos, dur);
                    updateWatermark();
                }
            }
            // 32 位轻量档 1000ms 一拍（64 位 500ms 不变）；用户暂停时
            // 32 位真降到 5 秒一拍（旧版暂停仍 1 秒空转），播起来
            // onIsPlayingChanged 立刻唤醒 tick，不等这 5 秒。
            boolean pausedLite = lite && player != null
                    && !player.isPlaying() && !player.getPlayWhenReady();
            main.postDelayed(this, pausedLite ? 5000 : lite ? 1000 : 500);
        }
    };

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        // 进详情不闪：关转场动画，窗口底色与页面底色一致
        overridePendingTransition(0, 0);
        getWindow().setBackgroundDrawable(
                new android.graphics.drawable.ColorDrawable(Ui.BG));
        sourceKey = getIntent().getStringExtra("sourceKey");
        vodId = getIntent().getStringExtra("vodId");
        // 工具名数据入口清：种子名是站源工具条目（摸鱼弹幕搜索）直接丢，
        // 不进 vodName，后面标题/历史/搜索全链都拿不到它。
        vodName = cleanDisplayName(getIntent().getStringExtra("name"));
        vodPic = getIntent().getStringExtra("pic");
        // 诊断面包屑：进详情/起播前落，进程死在这一步下次启动能查到；
        // 正常回首页时 MainActivity 清掉。
        com.github.tvbox.osc.util.DiagnosticLogger.writeBreadcrumb(
                "详情/起播", sourceKey, vodName);
        resumeEpisode = getIntent().getIntExtra("episodeIndex", -1);
        wantSeason = getIntent().getIntExtra("episodeSeason", -1);
        wantEpisode = getIntent().getIntExtra("episodeNumber", -1);
        resumeLine = getIntent().getIntExtra("lineIndex", -1);
        // 切布局重建保留弹幕开关（Koh：关着切完自动打开）：关着还关
        danmakuUserOff = getIntent().getBooleanExtra("danmakuUserOff", false)
                || !DanmuHelper.isOpen();
        resumeFlag = getIntent().getStringExtra("playFlag");
        if (resumeFlag != null
                && Movie.Video.UrlBean.UrlInfo.isToolFlag(resumeFlag))
            resumeFlag = null; // 工具伪线路不作续播线路
        resumePos = Hawk.get("mobile_resume_progress", true) ? getIntent().getLongExtra("resumePos", 0) : 0;
        resumeForEpisode = resumeEpisode;
        dramaMode = getIntent().getBooleanExtra("drama", false);
        segSeedTmdbId = getIntent().getIntExtra("tmdbId", 0);
        segSeedMovie = getIntent().getBooleanExtra("tmdbIsMovie", false);
        String seedImdb = getIntent().getStringExtra("tmdbImdbId");
        if (seedImdb != null) segSeedImdbId = seedImdb;
        parseSeasonCounts(getIntent().getStringExtra("tmdbSeasonCounts"));
        // 记忆播放倍速真消费：关时每次进详情从 1.0 起（照 A），开时读上次倍速
        speed = Prefs.bool("mobile_remember_speed", true)
                ? Hawk.get(HawkConfig.PLAY_SPEED, 1f) : 1f;
        // 照 A savedEpisodeMode：存量键优先，无存量旧键 detailEpisodeGrid
        // 默认 true→短集名网格，false→TMDB 富卡；全新默认网格，不是富卡。
        String savedMode = Hawk.get("detailEpisodeDisplayMode", null);
        if ("SOURCE".equals(savedMode)) epMode = 1;
        else if ("TMDB".equals(savedMode)) epMode = 2;
        else if ("SHORT".equals(savedMode)) epMode = 0;
        else epMode = Hawk.get("detailEpisodeGrid", true) ? 0 : 2;
        cinemaLayout = !dramaMode && Prefs.bool("detail_layout_cinema", true);
        cinemaEpGrid = Prefs.bool("detail_cinema_ep_grid", false);
        loadSkip();
        // 预告片功能已删（Koh 定，64/32 都删）：旧自动播开关缓存清掉，
        // 每片的「上次看的预告」键在 TMDB 匹配到 IMDb 号时清（见刮削回调）。
        try { Hawk.delete("tmdbTrailerAutoplayEnabled"); }
        catch (Throwable ignored) {}
        buildUi();
        // 进页数据慢（Koh：等约2秒才刷出来）：详情请求先发、与播放器
        // 初始化并行，种子片名/海报首帧已显，不等播放器建完才要数据。
        loadDetail();
        initPlayer();
        resumed = true;
        main.post(tick);
        main.post(watchTick);
    }

    /** 弹幕提示真消费（mobile_danmaku_toast）：关时弹幕相关 Toast 全静音。 */
    private void danmakuToast(String text) {
        if (!Prefs.bool("mobile_danmaku_toast", true)) return;
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------ 详情页布局（照原版 A）
    // 左上小窗、左下海报+片名+正在播放+备注；右页签/信息卡/播放行/播放源/合集卡片选集。
    // 胶囊左右对齐：右栏统一内边距 EDGE=0，操作行/播放源/合集头/选集卡左右缘同线。
    private GradientDrawable cardBg(int fill, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(Ui.dp(this, 14));
        if (stroke != 0) g.setStroke(Ui.dp(this, 1), stroke);
        return g;
    }

    private void buildUi() {
        if (dramaMode) { buildDramaUi(); return; }
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);
        // 样式二（tmdbInlinePlaybackStyle2Enabled）：TMDB 背景图全幅沉浸垫底，
        // 关时 GONE 不绘制；图没匹配到也不显示，不拿封面冒充。
        style2BackdropIv = new ImageView(this);
        style2BackdropIv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        style2BackdropIv.setVisibility(View.GONE);
        root.addView(style2BackdropIv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        View style2Dim = new View(this);
        style2Dim.setBackgroundColor(Color.argb(178, 8, 10, 14));
        style2Dim.setVisibility(View.GONE);
        style2Dim.setTag("style2dim");
        root.addView(style2Dim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.HORIZONTAL);
        int pad = 0;
        content.setPadding(0, 0, Ui.dp(this, 20), 0);

        // 左栏照 A 原版 TV：小窗宽 min(可用宽48%, 614dp) 下限320dp，16:9；右栏占余下52%
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        View playerSlot = new View(this);
        playerSlot.setId(View.generateViewId());
        // 占位高度由 post 后按宽算，先给估算高避免左下跳动
        int screenW0 = Ui.realMetrics(this).widthPixels;
        int screenH0 = Ui.realMetrics(this).heightPixels;
        int leftW0 = Math.max(Ui.dp(this, 320),
                Math.min(screenW0 * 48 / 100, Ui.dp(this, 614)));
        left.addView(playerSlot, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, leftW0 * 9 / 16));
        // 左下照 A 原版：海报高填满小窗下剩余高，宽=高*2/3（右侧信息区至少留212dp），
        // 内边距左16右12上14下16；片名/线路/备注/状态在海报右侧排，不留大空。
        LinearLayout leftInfo = new LinearLayout(this);
        leftInfo.setOrientation(LinearLayout.HORIZONTAL);
        leftInfo.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 12), Ui.dp(this, 16));
        LinearLayout.LayoutParams liLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        int remainH = screenH0 - leftW0 * 9 / 16 - Ui.dp(this, 14) - Ui.dp(this, 16);
        int posterW = Math.min(remainH * 2 / 3,
                Math.max(Ui.dp(this, 96), leftW0 - Ui.dp(this, 16) - Ui.dp(this, 12) - Ui.dp(this, 212)));
        int posterH = posterW * 3 / 2;
        posterIv = new ImageView(this);
        posterIv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        posterIv.setBackgroundColor(Ui.PANEL);
        leftInfo.addView(posterIv, new LinearLayout.LayoutParams(posterW, posterH));
        if (!TextUtils.isEmpty(vodPic)) {
            appliedPoster = vodPic;
            Object m = Ui.picModel(vodPic);
            if (m != null) com.bumptech.glide.Glide.with(this).load(m)
                    .override(Ui.imgDim(posterW), Ui.imgDim(posterH)).dontAnimate().centerCrop().into(posterIv);
        }
        leftTexts = new LinearLayout(this);
        leftTexts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams ltLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        ltLp.leftMargin = Ui.dp(this, 16);
        logoIv = new ImageView(this);
        logoIv.setAdjustViewBounds(true);
        logoIv.setScaleType(ImageView.ScaleType.FIT_START);
        logoIv.setVisibility(View.GONE);
        leftTexts.addView(logoIv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 44)));
        leftTitleTv = Ui.text(this, cleanDisplayName(vodName), 19, Ui.TEXT);
        leftTitleTv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        leftTitleTv.setMaxLines(2);
        leftTitleTv.setEllipsize(TextUtils.TruncateAt.END);
        leftTexts.addView(leftTitleTv);
        playingLineTv = Ui.text(this, "正在加载…", 14, Ui.PINK);
        LinearLayout.LayoutParams plLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plLp.topMargin = Ui.dp(this, 10);
        leftTexts.addView(playingLineTv, plLp);
        remarkTv = Ui.text(this, "", 13, Ui.MUTED);
        remarkTv.setMaxLines(3);
        remarkTv.setEllipsize(TextUtils.TruncateAt.END);
        remarkTv.setVisibility(View.GONE); // 空备注不占高，详情回来有备注才显示
        LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rmLp.topMargin = Ui.dp(this, 10);
        leftTexts.addView(remarkTv, rmLp);
        // 简介挪左下（照预览）：「正在播放」下方、片段跳过提示上方；
        // 右上信息卡只留标题/站源/评分/主演，卡变矮合集多露。
        descTv = Ui.text(this, "正在加载详情…", 13.5f, Ui.text2Color());
        descTv.setMaxLines(7);
        descTv.setEllipsize(TextUtils.TruncateAt.END);
        descTv.setGravity(Gravity.TOP);
        descTv.setFocusable(false);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        descLp.topMargin = Ui.dp(this, 10);
        leftTexts.addView(descTv, descLp);
        statusTv = Ui.text(this, "", 13, Ui.MUTED);
        statusTv.setMaxLines(3);
        statusTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams st2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        st2Lp.topMargin = Ui.dp(this, 6);
        leftTexts.addView(statusTv, st2Lp);
        leftInfo.addView(leftTexts, ltLp);
        if (!cinemaLayout) leftTexts.post(this::applyDescLines);
        left.addView(leftInfo, liLp);
        content.addView(left, new LinearLayout.LayoutParams(leftW0,
                ViewGroup.LayoutParams.MATCH_PARENT));

        // 右栏余下约52%（照 A：右内边距20，内容左12）
        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(Ui.dp(this, 12), 0, 0, 0);
        // 页签行照原版经典 DetailTabRow 清理：文字页签+下划线（13sp/间距18/
        // 下划线18x2/行高44），不混现代版胶囊签与胶囊图标底。
        // 页签照原版：简介/剧情/追更/剧评/推荐/快搜（无「剧照」签，剧照并入剧情）。
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setGravity(Gravity.TOP);
        // 经典版左缘统一基线：右栏内边距 12 已是基线，页签行不再叠一层
        // 12，页签容器左缘与信息卡/操作行/线路/合集头/选集格同线。
        tabRow.setPadding(0, 0, Ui.dp(this, 4), 0);
        String[] tabs = {"简介", "剧情", "追更", "剧评", "推荐", "快搜"};
        for (int i = 0; i < tabs.length; i++) {
            final int idx = i;
            LinearLayout tab = new LinearLayout(this);
            tab.setOrientation(LinearLayout.VERTICAL);
            tab.setGravity(Gravity.CENTER_HORIZONTAL);
            tab.setFocusable(true);
            tab.setFocusableInTouchMode(true);
            tab.setPadding(Ui.dp(this, 10), Ui.dp(this, 2), Ui.dp(this, 10), 0);
            TextView label = Ui.text(this, tabs[i], 13, Ui.MUTED);
            label.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            label.setSingleLine(true);
            label.setGravity(Gravity.CENTER);
            tab.addView(label, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 36)));
            View bar = new View(this);
            bar.setBackgroundColor(Ui.PINK);
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 18), Ui.dp(this, 2));
            barLp.bottomMargin = Ui.dp(this, 4);
            tab.addView(bar, barLp);
            tab.setOnClickListener(v -> selectTab(idx, true));
            tab.setOnFocusChangeListener((v, has) -> {
                // 全屏中焦点误落页签：不切页签，把焦点送回播放窗/胶囊，
                // 免得 selectTab 在全屏底下换页甚至缩窗。
                if (has && fullscreen) {
                    if (controlsVisible && dock[0] != null) dock[0].requestFocus();
                    else if (playerFrame != null) playerFrame.requestFocus();
                    syncTabLabels();
                    return;
                }
                // 焦点白药丸深字（照原版），落焦即切页签
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(has ? Ui.focusColor() : Color.TRANSPARENT);
                bg.setCornerRadius(Ui.dp(this, 999));
                tab.setBackground(bg);
                if (has) selectTab(idx, false);
                else syncTabLabels();
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 44));
            if (i > 0) blp.leftMargin = Ui.dp(this, 18);
            tabRow.addView(tab, blp);
            tabBtns[i] = tab;
            tabLabels[i] = label;
            tabBars[i] = bar;
        }
        View tabSpacer = new View(this);
        tabRow.addView(tabSpacer, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // 右端二图标：弹幕开关/收藏星（弹幕搜索图标全局删，Koh 2026-12-27），
        // 无胶囊底，图标 22dp，中心对齐页签文字行（36dp）。
        LinearLayout iconRow = new LinearLayout(this);
        iconRow.setOrientation(LinearLayout.HORIZONTAL);
        iconRow.setGravity(Gravity.CENTER_VERTICAL);
        danmakuTabBtn = new TabIconView(this, 1);
        danmakuTabBtn.setContentDescription("弹幕开关");
        danmakuTabBtn.setOnClickListener(v -> toggleDanmaku());
        iconRow.addView(danmakuTabBtn, new LinearLayout.LayoutParams(
                Ui.dp(this, 40), Ui.dp(this, 36)));
        starIconBtn = new TabIconView(this, 2);
        starIconBtn.setContentDescription("收藏");
        starIconBtn.setOnClickListener(v -> toggleCollect());
        iconRow.addView(starIconBtn, new LinearLayout.LayoutParams(
                Ui.dp(this, 40), Ui.dp(this, 36)));
        // 上下影院删右上图标（Koh 2026-12-27）：弹幕/收藏操作行已有；
        // 经典版保留弹幕开关/收藏星。
        if (cinemaLayout) iconRow.setVisibility(View.GONE);
        tabRow.addView(iconRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 36)));
        syncTabIcons();
        syncTabLabels();
        info.addView(tabRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 44)));

        // 简介页签内容
        introPane = new LinearLayout(this);
        introPane.setOrientation(LinearLayout.VERTICAL);
        // 信息卡
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(cardBg(Ui.PANEL, Color.argb(70, 255, 255, 255)));
        int cardPad = Ui.dp(this, 20); // 胶囊左右对齐统一20dp
        card.setPadding(cardPad, Ui.dp(this, 12), cardPad, Ui.dp(this, 12));
        // 右上艺术字：与左下同一份 tmdbLogoUrl，刮到显图藏纯文本，没刮到退回普通字。
        // 宽 MATCH_PARENT 高 44dp + FIT_START：宽图等比缩进卡内左对齐，不撑爆卡。
        titleLogoIv = new ImageView(this);
        titleLogoIv.setAdjustViewBounds(true);
        titleLogoIv.setScaleType(ImageView.ScaleType.FIT_START);
        titleLogoIv.setFocusable(false);
        titleLogoIv.setVisibility(View.GONE);
        card.addView(titleLogoIv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 44)));
        titleTv = Ui.text(this, cleanDisplayName(vodName), 20 * Ui.detailTitleScale(), Ui.TEXT);
        titleTv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(titleTv);
        LinearLayout srcRow = new LinearLayout(this);
        srcRow.setOrientation(LinearLayout.HORIZONTAL);
        srcRow.setGravity(Gravity.CENTER_VERTICAL);
        sourceCapsuleTv = Ui.text(this, cleanDisplayName(sourceName()), 12, Color.WHITE);
        sourceCapsuleTv.setBackground(cardBg(Ui.chipColor(), 0));
        sourceCapsuleTv.setPadding(Ui.dp(this, 10), Ui.dp(this, 3), Ui.dp(this, 10), Ui.dp(this, 3));
        srcRow.addView(sourceCapsuleTv);
        metaTv = Ui.text(this, "", 13, Ui.MUTED);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        metaLp.leftMargin = Ui.dp(this, 10);
        srcRow.addView(metaTv, metaLp);
        LinearLayout.LayoutParams srcLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srcLp.topMargin = Ui.dp(this, 8);
        card.addView(srcRow, srcLp);
        tmdbTv = Ui.text(this, "", 13, Ui.MUTED);
        // 预留一行高：刮削评分行回来只填字不撑卡，合集不被顶下去跳一截
        tmdbTv.setSingleLine(true);
        tmdbTv.setEllipsize(TextUtils.TruncateAt.END);
        tmdbTv.setMinHeight(Ui.dp(this, 20));
        LinearLayout.LayoutParams tmLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tmLp.topMargin = Ui.dp(this, 6);
        card.addView(tmdbTv, tmLp);
        // MDBList 评分行（照 A 详情 MdbRatingsRow：padding top 8dp，非聚焦纯展示）
        mdbRowHost = new LinearLayout(this);
        mdbRowHost.setOrientation(LinearLayout.VERTICAL);
        mdbRowHost.setVisibility(View.GONE);
        LinearLayout.LayoutParams mdbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mdbLp.topMargin = Ui.dp(this, 8);
        card.addView(mdbRowHost, mdbLp);
        peopleTv = Ui.text(this, "", 13, Ui.MUTED);
        peopleTv.setMaxLines(2);
        // 首帧占满两行高：演职晚到只填字，不把操作行/选集顶下去跳一截；
        // 没演职时空占位（INVISIBLE 口径在填数据处保持，不折高）。
        peopleTv.setMinLines(2);
        peopleTv.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(peopleTv, tmLp);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = Ui.dp(this, 10);
        introPane.addView(card, cardLp);
        seedTmdbArt();
        fetchTmdbMeta();

        // 操作行：继续播放 / 收藏 / 简介（左右缘与信息卡、播放源同线）
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        continueBtn = Ui.capsule(this, "▶ 继续播放");
        continueBtn.setOnClickListener(v -> {
            if (episodeIndex < 0 && !episodes().isEmpty())
                playEpisode(pendingAutoEpisode >= 0 ? pendingAutoEpisode : 0);
            setFullscreen(true);
        });
        actionRow.addView(continueBtn);
        collectBtn = Ui.capsule(this, "收藏");
        LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ablp.leftMargin = Ui.dp(this, 10);
        actionRow.addView(collectBtn, ablp);
        collectBtn.setOnClickListener(v -> toggleCollect());
        descBtn = Ui.capsule(this, "简介");
        // 简介两版都不要（Koh 2026-12-27 经典版点名删简介/摸鱼）：
        // 根本不进操作行。经典只剩播放中/收藏/上下影院，影院四颗。
        descBtn.setVisibility(View.GONE);
        descBtn.setFocusable(false);
        descBtn.setOnClickListener(v -> {
            descExpanded = !descExpanded;
            applyDescLines();
            descBtn.setText(descExpanded ? "收起简介" : "简介");
        });
        // 操作行定高：选集滚动/焦点变化不许带动它上下抖（Koh 真机）
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 44));
        actLp.topMargin = Ui.dp(this, 10);
        introPane.addView(actionRow, actLp);
        refreshCollectState();

        lineLabelTv = Ui.text(this, "播放源", 15, Ui.TEXT);
        TextView lineLabel = lineLabelTv;
        lineLabel.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams llLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        llLp.topMargin = Ui.dp(this, 12);
        introPane.addView(lineLabel, llLp);
        lineList = new LineListView(this);
        lineList.setLayoutManager(new LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false));
        Ui.tune(lineList);
        lineAdapter = new LineAdapter();
        lineList.setAdapter(lineAdapter);
        introPane.addView(lineList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // 合集头照 A 经典 EpisodeHeader：「合集」14 +「正在播放：源原名」12
        // + 布局/定位/排序三钮（旧版第三钮是假下载，A 是定位当前集）。
        LinearLayout epHead = new LinearLayout(this);
        epHead.setOrientation(LinearLayout.HORIZONTAL);
        epHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView epLabel = Ui.text(this, "合集", 14, Ui.TEXT);
        epHead.addView(epLabel);
        epHeaderTv = Ui.text(this, "请选择集数", 12, Ui.MUTED);
        epHeaderTv.setSingleLine(true);
        epHeaderTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams ehLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        ehLp.leftMargin = Ui.dp(this, 8);
        epHead.addView(epHeaderTv, ehLp);
        viewBtn = Ui.capsule(this, epModeIcon());
        viewBtn.setContentDescription("切换选集模式");
        viewBtn.setOnClickListener(v -> toggleEpView());
        epHead.addView(viewBtn);
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sbLp.leftMargin = Ui.dp(this, 6);
        epLocateBtn = Ui.capsule(this, "◎");
        epLocateBtn.setContentDescription("定位当前集");
        epLocateBtn.setOnClickListener(v -> {
            // 定位钮：只滚列表到当前集，不移焦点
            if (episodeIndex >= 0) scrollEpisodeIntoView(episodeIndex);
        });
        epHead.addView(epLocateBtn, sbLp);
        sortBtn = Ui.capsule(this, "↓");
        sortBtn.setContentDescription("切换倒序");
        sortBtn.setOnClickListener(v -> {
            epReverse = !epReverse;
            sortBtn.setText(cinemaLayout ? (epReverse ? "排序 ↑" : "排序 ↓")
                    : epReverse ? "↑" : "↓");
            sortBtn.setContentDescription(epReverse ? "切换为正序" : "切换为倒序");
            episodeAdapter.notifyDataSetChanged();
            refreshEpRangeBar();
        });
        epHead.addView(sortBtn, sbLp);
        LinearLayout.LayoutParams epHeadLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        epHeadLp.topMargin = Ui.dp(this, 10);
        introPane.addView(epHead, epHeadLp);

        // 分段条照 A：>50集才有，每50集一页胶囊，点段跳到该段首集
        epRangeScroll = new android.widget.HorizontalScrollView(this);
        epRangeScroll.setHorizontalScrollBarEnabled(false);
        epRangeRow = new LinearLayout(this);
        epRangeRow.setOrientation(LinearLayout.HORIZONTAL);
        epRangeScroll.addView(epRangeRow);
        epRangeScroll.setVisibility(View.GONE);
        LinearLayout.LayoutParams rangeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rangeLp.topMargin = Ui.dp(this, 4);
        rangeLp.bottomMargin = Ui.dp(this, 6);
        introPane.addView(epRangeScroll, rangeLp);

        episodeGrid = new RecyclerView(this);
        epLayoutManager = new GridLayoutManager(this, epSpanCount());
        episodeGrid.setLayoutManager(epLayoutManager);
        Ui.tune(episodeGrid);
        // 选集滚动不带动操作行抖（Koh：六七集往上翻那一排一抖一抖）：
        // 网格定尺寸、关条目动画与嵌套滚动，滚动只滚网格本身。
        episodeGrid.setHasFixedSize(true);
        episodeGrid.setItemAnimator(null);
        episodeGrid.setNestedScrollingEnabled(false);
        episodeGrid.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 20));
        episodeGrid.setClipToPadding(false);
        episodeAdapter = new EpisodeAdapter();
        episodeGrid.setAdapter(episodeAdapter);
        LinearLayout.LayoutParams egLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        introPane.addView(episodeGrid, egLp);
        info.addView(introPane, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 其他页签内容（剧照/追更/剧评/推荐/快搜共用区）
        altPane = new LinearLayout(this);
        altPane.setOrientation(LinearLayout.VERTICAL);
        altPane.setVisibility(View.GONE);
        altTitleTv = Ui.text(this, "", 17, Ui.TEXT);
        altTitleTv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams atLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        atLp.topMargin = Ui.dp(this, 12);
        altPane.addView(altTitleTv, atLp);
        altEmptyTv = Ui.text(this, "", 14, Ui.MUTED);
        altPane.addView(altEmptyTv, atLp);
        followBtn = Ui.capsule(this, "加入追更");
        followBtn.setVisibility(View.GONE);
        followBtn.setOnClickListener(v -> toggleCollect());
        LinearLayout.LayoutParams fbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fbLp.topMargin = Ui.dp(this, 10);
        altPane.addView(followBtn, fbLp);
        altGrid = new RecyclerView(this);
        altGrid.setLayoutManager(new GridLayoutManager(this, 4));
        Ui.tune(altGrid);
        altAdapter = new AltAdapter();
        altGrid.setAdapter(altAdapter);
        LinearLayout.LayoutParams agLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        agLp.topMargin = Ui.dp(this, 10);
        altPane.addView(altGrid, agLp);
        info.addView(altPane, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 布局切换钮：两个版式都在操作行，试了不行当场退回，不用去设置里找
        layoutBtn = Ui.capsule(this, cinemaLayout ? "经典版" : "剧场版");
        layoutBtn.setContentDescription("切换详情布局");
        layoutBtn.setOnClickListener(v -> switchDetailLayout());
        danmakuBtn = Ui.capsule(this, "弹幕");
        danmakuBtn.setOnClickListener(v -> toggleDanmaku());
        if (!cinemaLayout) {
            actionRow.addView(layoutBtn, ablp);
            // 经典操作行绘制前强制三颗（播放中/收藏/上下影院），
            // 简介/摸鱼画出来之前摘掉，不闪现。
            actionRow.getViewTreeObserver().addOnPreDrawListener(() -> {
                if (!destroyed && !cinemaLayout) {
                    Button[] keep = {continueBtn, collectBtn, layoutBtn};
                    boolean dirty = actionRow.getChildCount() != 3;
                    if (!dirty) for (int i = 0; i < 3; i++)
                        if (actionRow.getChildAt(i) != keep[i]) { dirty = true; break; }
                    if (dirty) {
                        for (int i = actionRow.getChildCount() - 1; i >= 0; i--) {
                            View c = actionRow.getChildAt(i);
                            if (c != continueBtn && c != collectBtn && c != layoutBtn)
                                actionRow.removeViewAt(i);
                        }
                        layoutBtn.setText("剧场版");
                    }
                }
                return true;
            });
            content.addView(info, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        } else {
            // 上下影院（方案二再优化）：页签整行在上；上左大播放窗、上右信息；
            // 下整块选集面板（选集·共N集+播放源胶囊+网格/定位/排序+剧照卡横排）。
            // 控件全是经典版同一批，只重新排容器：左下海报列不再上屏，
            // 简介/状态/正在播放挪到右栏与播放窗上，标题只出现一次。
            content.removeAllViews();
            info.removeAllViews();
            introPane.removeAllViews();
            leftTexts.removeView(descTv);
            leftTexts.removeView(statusTv);
            leftTexts.removeView(playingLineTv);
            content.setOrientation(LinearLayout.VERTICAL);
            content.setPadding(Ui.dp(this, 28), Ui.dp(this, 12),
                    Ui.dp(this, 28), Ui.dp(this, 14));
            tabRow.setPadding(0, 0, 0, 0);
            content.addView(tabRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 44)));
            int availW = screenW0 - Ui.dp(this, 56);
            cinemaPlayerW = Math.min(Ui.dp(this, 730),
                    Math.max(Ui.dp(this, 420), (availW - Ui.dp(this, 34)) * 59 / 100));
            int maxPlayerH = screenH0 - Ui.dp(this, 44 + 12 + 14 + 14 + 196);
            if (cinemaPlayerW * 9 / 16 > maxPlayerH)
                cinemaPlayerW = Math.max(Ui.dp(this, 420), maxPlayerH * 16 / 9);
            LinearLayout topRow = new LinearLayout(this);
            topRow.setOrientation(LinearLayout.HORIZONTAL);
            topRow.setGravity(Gravity.TOP);
            left.removeView(playerSlot);
            topRow.addView(playerSlot, new LinearLayout.LayoutParams(
                    cinemaPlayerW, cinemaPlayerW * 9 / 16));
            LinearLayout infoCol = new LinearLayout(this);
            infoCol.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams icLp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            icLp.leftMargin = Ui.dp(this, 34);
            card.setBackground(null);
            card.setPadding(0, Ui.dp(this, 2), 0, 0);
            titleTv.setTextSize(Ui.sp(this, 32 * Ui.detailTitleScale()));
            titleLogoIv.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 54)));
            sourceCapsuleTv.setVisibility(View.GONE);
            metaTv.setTextSize(Ui.sp(this, 14));
            LinearLayout.LayoutParams metaCinemaLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            metaCinemaLp.leftMargin = 0;
            metaTv.setLayoutParams(metaCinemaLp);
            descTv.setMaxLines(2);
            descTv.setTextSize(Ui.sp(this, 15));
            LinearLayout.LayoutParams descCinemaLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            descCinemaLp.topMargin = Ui.dp(this, 12);
            int peopleIdx = card.indexOfChild(peopleTv);
            card.addView(descTv, peopleIdx, descCinemaLp);
            cinemaCastRow = new LinearLayout(this);
            cinemaCastRow.setOrientation(LinearLayout.HORIZONTAL);
            cinemaCastRow.setGravity(Gravity.CENTER_VERTICAL);
            cinemaCastRow.setVisibility(View.GONE);
            LinearLayout.LayoutParams castLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            castLp.topMargin = Ui.dp(this, 12);
            card.addView(cinemaCastRow, peopleIdx + 1, castLp);
            peopleTv.setMaxLines(1);
            // 占位高与主演头像行总高（32+上距12，扣本行上距6）对齐：
            // 头像行出来换掉本行时卡高不变，操作行不先挤后折。
            peopleTv.setMinHeight(Ui.dp(this, 38));
            peopleTv.setTextSize(Ui.sp(this, 14));
            infoCol.addView(card, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            // 上下影院操作行只留播放中/收藏/弹幕/经典版四颗，整行重建：
            // Koh 真机那颗长钮「摸鱼弹幕搜索」不要了（2026-12-27 两次点名），
            // 不靠 removeView 猜哪颗，行里只加这四颗，经典版不再被挤竖排。
            descBtn.setVisibility(View.GONE);
            descBtn.setFocusable(false);
            // 文案写死：站源伪线路名（摸鱼弹幕搜索）不许借任何钮上屏
            danmakuBtn.setText("弹幕 " + (danmakuWantedOn() ? "开" : "关"));
            layoutBtn.setText("经典版");
            actionRow.removeAllViews();
            actionRow.addView(continueBtn);
            actionRow.addView(collectBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT) {{ leftMargin = Ui.dp(DetailActivity.this, 10); }});
            actionRow.addView(danmakuBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT) {{ leftMargin = Ui.dp(DetailActivity.this, 10); }});
            actionRow.addView(layoutBtn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT) {{ leftMargin = Ui.dp(DetailActivity.this, 10); }});
            // 胶囊单行不换行、收窄内边距，整行塞进右栏不溢出不遮挡
            // 每颗保底宽：经典版不许再被挤成竖条（真机照片即此）
            collectBtn.setMinWidth(Ui.dp(this, 64));
            danmakuBtn.setMinWidth(Ui.dp(this, 64));
            layoutBtn.setMinWidth(Ui.dp(this, 80));
            for (Button b : new Button[]{continueBtn, collectBtn,
                    danmakuBtn, layoutBtn}) {
                b.setSingleLine(true);
                b.setEllipsize(TextUtils.TruncateAt.END);
                b.setPadding(Ui.dp(this, 13), Ui.dp(this, 7),
                        Ui.dp(this, 13), Ui.dp(this, 7));
            }
            LinearLayout.LayoutParams actCinemaLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            actCinemaLp.topMargin = Ui.dp(this, 16);
            cinemaActionRow = actionRow;
            infoCol.addView(actionRow, actCinemaLp);
            enforceCinemaActionRow();
            // 首帧前拦截（Koh 2026-12-27：一进界面先显示摸鱼、之后才没）：
            // 每帧绘制前同步强制四颗，多出的钮在画出来之前就摘掉，不闪现；
            // 不再靠延时清理。只查操作行孩子，轻量不拖流畅。
            actionRow.getViewTreeObserver().addOnPreDrawListener(() -> {
                if (!destroyed && cinemaLayout && cinemaActionRow != null) {
                    boolean dirty = cinemaActionRow.getChildCount() != 4;
                    if (!dirty) {
                        Button[] keep = {continueBtn, collectBtn, danmakuBtn, layoutBtn};
                        for (int i = 0; i < 4; i++)
                            if (cinemaActionRow.getChildAt(i) != keep[i]) { dirty = true; break; }
                    }
                    if (dirty) enforceCinemaActionRow();
                }
                return true;
            });
            // 剧场版长错误两行看全（旧版单行省略号，长原因看不全）
            statusTv.setMaxLines(3);
            statusTv.setEllipsize(TextUtils.TruncateAt.END);
            LinearLayout.LayoutParams statusCinemaLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            statusCinemaLp.topMargin = Ui.dp(this, 8);
            infoCol.addView(statusTv, statusCinemaLp);
            topRow.addView(infoCol, icLp);
            introPane.addView(topRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout bottomPanel = new LinearLayout(this);
            bottomPanel.setOrientation(LinearLayout.VERTICAL);
            bottomPanel.setBackground(cardBg(Ui.PANEL, Color.argb(70, 255, 255, 255)));
            bottomPanel.setPadding(Ui.dp(this, 16), Ui.dp(this, 10),
                    Ui.dp(this, 16), Ui.dp(this, 12));
            TextView epTitle = (TextView) epHead.getChildAt(0);
            epTitle.setText("选集");
            epTitle.setTextSize(Ui.sp(this, 16));
            epTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            epHeaderTv.setText("· 共0集");
            epHeaderTv.setTextSize(Ui.sp(this, 14));
            epHeaderTv.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            ((LinearLayout.LayoutParams) epHeaderTv.getLayoutParams()).leftMargin = Ui.dp(this, 6);
            LinearLayout.LayoutParams lineCinemaLp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lineCinemaLp.leftMargin = Ui.dp(this, 18);
            lineCinemaLp.rightMargin = Ui.dp(this, 10);
            // 播放源行只占中间剩余宽并裁剪：源多时在行内横滚，
            // 不许伸到网格/定位/排序底下被遮挡（真机源胶囊被网格压住）
            lineList.setMinimumWidth(0);
            lineList.setClipChildren(true);
            lineList.setClipToPadding(true);
            // 不开右缘淡出：半露胶囊会被淡成半白边看着像显示不全；
            // 焦点落到半露源时整颗滚进来（ensureLineVisible）。
            epHead.addView(lineList, 2, lineCinemaLp);
            viewBtn.setText(cinemaEpGrid ? "卡片" : "网格");
            epLocateBtn.setText("定位");
            sortBtn.setText(epReverse ? "排序 ↑" : "排序 ↓");
            // 右边三钮收进独立容器整组占宽，源行剩余宽算得准、不重叠；
            // 每钮独立 LayoutParams，不共用一份
            LinearLayout epTools = new LinearLayout(this);
            epTools.setOrientation(LinearLayout.HORIZONTAL);
            epTools.setGravity(Gravity.CENTER_VERTICAL);
            for (Button b : new Button[]{viewBtn, epLocateBtn, sortBtn}) {
                epHead.removeView(b);
                b.setSingleLine(true);
                LinearLayout.LayoutParams toolLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                if (epTools.getChildCount() > 0)
                    toolLp.leftMargin = Ui.dp(this, 6);
                epTools.addView(b, toolLp);
            }
            epHead.addView(epTools, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            bottomPanel.addView(epHead, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams rangeCinemaLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rangeCinemaLp.topMargin = Ui.dp(this, 4);
            bottomPanel.addView(epRangeScroll, rangeCinemaLp);
            episodeGrid.setPadding(0, Ui.dp(this, 8), 0, Ui.dp(this, 4));
            bottomPanel.addView(episodeGrid, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 146)));
            applyCinemaEpLayout();
            LinearLayout.LayoutParams bottomLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            bottomLp.topMargin = Ui.dp(this, 14);
            introPane.addView(bottomPanel, bottomLp);
            content.addView(introPane, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            content.addView(altPane, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }
        root.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 播放器容器常驻覆盖层
        playerFrame = new FrameLayout(this);
        playerFrame.setBackgroundColor(Color.BLACK); // 播放器底纯黑，黑边不带主题色
        playerFrame.setFocusable(true);
        playerFrame.setFocusableInTouchMode(true);
        playerFrame.setForeground(Ui.posterFrame(this));
        surface = makeRenderView();
        playerFrame.addView(surface, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        addPlayerBgLayer();
        danmaku = new DanmakuView(this);
        playerFrame.addView(danmaku, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        subtitleTv = Ui.text(this, "", 20, Color.WHITE);
        subtitleTv.setGravity(Gravity.CENTER);
        subtitleTv.setShadowLayer(Ui.dp(this, 3), 1f, 1f, Color.BLACK);
        FrameLayout.LayoutParams subLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        subLp.setMargins(Ui.dp(this, 60), 0, Ui.dp(this, 60), Ui.dp(this, 96));
        playerFrame.addView(subtitleTv, subLp);
        seekHud = new SeekHud(this);
        seekHud.setVisibility(View.GONE);
        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hudLp.gravity = Gravity.CENTER;
        playerFrame.addView(seekHud, hudLp);
        buildChrome();
        addPlayerOverlays();
        int slotW = cinemaLayout ? cinemaPlayerW : leftW0;
        FrameLayout.LayoutParams initLp = new FrameLayout.LayoutParams(slotW, slotW * 9 / 16);
        initLp.leftMargin = cinemaLayout ? Ui.dp(this, 28) : 0;
        initLp.topMargin = cinemaLayout ? Ui.dp(this, 56) : 0;
        if (cinemaLayout) {
            // 播放窗底部「播放中 · 第N集」（方案二），全屏时藏起不挡控件
            playingLineTv.setTextColor(Color.WHITE);
            playingLineTv.setTextSize(Ui.sp(this, 14));
            GradientDrawable playingBg = new GradientDrawable();
            playingBg.setColor(Color.argb(140, 0, 0, 0));
            playingBg.setCornerRadius(Ui.dp(this, 999));
            playingLineTv.setBackground(playingBg);
            playingLineTv.setPadding(Ui.dp(this, 12), Ui.dp(this, 5),
                    Ui.dp(this, 12), Ui.dp(this, 5));
            FrameLayout.LayoutParams playingLp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            playingLp.gravity = Gravity.BOTTOM | Gravity.START;
            playingLp.setMargins(Ui.dp(this, 14), 0, 0, Ui.dp(this, 16));
            playerFrame.addView(playingLineTv, playingLp);
        }
        root.addView(playerFrame, initLp);
        setContentView(root);
        continueBtn.post(() -> continueBtn.requestFocus());
        playerSlot.post(() -> placePlayerSmall(playerSlot));
        playerFrame.setOnClickListener(v -> {
            if (!fullscreen) setFullscreen(true);
            else setControlsVisible(!controlsVisible);
        });
    }

    /** 切详情布局：存键后带当前集/线路/进度重建本页，退回经典版同路。 */
    private void switchDetailLayout() {
        if (dramaMode) return;
        Hawk.put("detail_layout_cinema", !cinemaLayout);
        android.content.Intent it = getIntent();
        if (episodeIndex >= 0) it.putExtra("episodeIndex", episodeIndex);
        it.putExtra("lineIndex", lineIndex);
        if (player != null) it.putExtra("resumePos", player.getCurrentPosition());
        if (!TextUtils.isEmpty(vodName)) it.putExtra("name", vodName);
        it.putExtra("danmakuUserOff", danmakuUserOff
                || (danmaku != null && !danmaku.isEnabled2() && danmaku.hasData()));
        Toast.makeText(this, cinemaLayout ? "已切回经典版" : "已切剧场版",
                Toast.LENGTH_SHORT).show();
        recreate();
    }

    /** 上下影院选集形态：剧照卡横排（默认）/短集名网格（点「网格」），只换列表排法。 */
    private void applyCinemaEpLayout() {
        if (!cinemaLayout || episodeGrid == null) return;
        if (cinemaEpGrid) {
            int w = episodeGrid.getWidth() > 0 ? episodeGrid.getWidth()
                    : Ui.realMetrics(this).widthPixels * 92 / 100;
            int cols = Math.max(4, (w + Ui.dp(this, 10)) / Ui.dp(this, 142));
            if (epLayoutManager == null) epLayoutManager = new GridLayoutManager(this, cols);
            else epLayoutManager.setSpanCount(cols);
            if (episodeGrid.getLayoutManager() != epLayoutManager)
                episodeGrid.setLayoutManager(epLayoutManager);
            episodeGrid.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        } else {
            if (epLinearManager == null)
                epLinearManager = new LinearLayoutManager(this,
                        LinearLayoutManager.HORIZONTAL, false);
            if (episodeGrid.getLayoutManager() != epLinearManager)
                episodeGrid.setLayoutManager(epLinearManager);
            episodeGrid.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 146)));
        }
    }

    /** 上下影院主演行：真头像圆图+名字（TMDB profile_path，c[2]），
     *  图没到/没图时首字圆占位兜底；源主演无图走首字圆。 */
    private void refreshCinemaCast() {
        if (!cinemaLayout || cinemaCastRow == null) return;
        List<String[]> cast = new ArrayList<>(); // {名, 头像图}
        for (String[] c : tmdbCast) {
            if (cast.size() >= 4) break;
            if (!TextUtils.isEmpty(c[0]))
                cast.add(new String[]{c[0].trim(),
                        c.length > 2 ? c[2] : ""});
        }
        if (cast.isEmpty() && detail != null && !TextUtils.isEmpty(detail.actor)) {
            for (String n : detail.actor.split("[、/，,\\s]+")) {
                if (cast.size() >= 4) break;
                String v = n.trim();
                if (!v.isEmpty() && v.length() <= 12)
                    cast.add(new String[]{v, ""});
            }
        }
        cinemaCastRow.removeAllViews();
        if (cast.isEmpty()) {
            cinemaCastRow.setVisibility(View.GONE);
            return;
        }
        int[] colors = {0xFFE88CA0, 0xFF7FB2E5, 0xFFB79CE0, 0xFF7FD1B9};
        int avPx = Ui.dp(this, 32);
        for (int i = 0; i < cast.size(); i++) {
            String name = cast.get(i)[0];
            String avatarUrl = cast.get(i)[1];
            FrameLayout avatarBox = new FrameLayout(this);
            TextView initial = Ui.text(this, name.substring(0, 1), 13, Color.WHITE);
            initial.setGravity(Gravity.CENTER);
            initial.setIncludeFontPadding(false);
            GradientDrawable avBg = new GradientDrawable();
            avBg.setShape(GradientDrawable.OVAL);
            avBg.setColor(colors[i % colors.length]);
            initial.setBackground(avBg);
            avatarBox.addView(initial, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            if (!TextUtils.isEmpty(avatarUrl)) {
                ImageView avatar = new ImageView(this);
                avatar.setScaleType(ImageView.ScaleType.CENTER_CROP);
                GradientDrawable clipBg = new GradientDrawable();
                clipBg.setShape(GradientDrawable.OVAL);
                clipBg.setColor(colors[i % colors.length]);
                avatar.setBackground(clipBg);
                avatar.setClipToOutline(true);
                avatar.setOutlineProvider(
                        android.view.ViewOutlineProvider.BACKGROUND);
                avatarBox.addView(avatar, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                // TMDB 图走直连链（与头图/logo 同路），失败留首字圆
                Ui.loadDirectImage(this, avatar, avatarUrl, avPx, avPx, null);
            }
            LinearLayout.LayoutParams avLp = new LinearLayout.LayoutParams(
                    avPx, avPx);
            if (i > 0) avLp.leftMargin = Ui.dp(this, 18);
            cinemaCastRow.addView(avatarBox, avLp);
            TextView nameTv = Ui.text(this, name, 14, Ui.MUTED);
            nameTv.setSingleLine(true);
            LinearLayout.LayoutParams nmLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            nmLp.leftMargin = Ui.dp(this, 8);
            cinemaCastRow.addView(nameTv, nmLp);
        }
        cinemaCastRow.setVisibility(View.VISIBLE);
        if (peopleTv != null) peopleTv.setVisibility(View.GONE);
    }

    /**
     * 简介行数：默认 7 行省略；展开按左下文本列实测剩余高算能放几行
     * （上限 12），容器不溢出、片段跳过提示不被挤掉。展开时备注暂藏
     * 腾高，收起恢复（备注内容不丢）。
     */
    private void applyDescLines() {
        if (descTv == null) return;
        if (cinemaLayout) { descTv.setMaxLines(2); return; }
        if (remarkTv != null)
            remarkTv.setVisibility(!descExpanded
                    && !TextUtils.isEmpty(remarkTv.getText())
                    ? View.VISIBLE : View.GONE);
        int cap = descExpanded ? 12 : 7;
        int lines = cap;
        if (leftTexts != null && leftTexts.getHeight() > 0) {
            int used = 0;
            for (int i = 0; i < leftTexts.getChildCount(); i++) {
                View c = leftTexts.getChildAt(i);
                if (c == descTv || c.getVisibility() == View.GONE) continue;
                // 状态行按两行预留：错误文案变两行时简介不把状态挤出
                used += c == statusTv
                        ? Math.max(c.getHeight(), statusTv.getLineHeight() * 2)
                        : c.getHeight();
                ViewGroup.LayoutParams lp = c.getLayoutParams();
                if (lp instanceof ViewGroup.MarginLayoutParams)
                    used += ((ViewGroup.MarginLayoutParams) lp).topMargin
                            + ((ViewGroup.MarginLayoutParams) lp).bottomMargin;
            }
            ViewGroup.LayoutParams dlp = descTv.getLayoutParams();
            if (dlp instanceof ViewGroup.MarginLayoutParams)
                used += ((ViewGroup.MarginLayoutParams) dlp).topMargin;
            int lh = Math.max(1, descTv.getLineHeight());
            int fit = (leftTexts.getHeight() - used) / lh;
            // 默认 7 行也按实测剩余高收：小屏/备注+Logo 都在时
            // 旧版简介 7 行把底部状态行挤出左栏看不见。
            lines = Math.max(2, Math.min(cap, fit));
        }
        descTv.setMaxLines(lines);
    }

    /** 本集演员照原版 guest_stars 前6：名（饰 角色）顿号连。 */
    private static String guestStarsText(JSONObject ep) {
        org.json.JSONArray gs = ep.optJSONArray("guest_stars");
        if (gs == null || gs.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(gs.length(), 6); i++) {
            JSONObject o = gs.optJSONObject(i);
            if (o == null || o.optString("name", "").isEmpty()) continue;
            if (sb.length() > 0) sb.append("、");
            sb.append(o.optString("name", ""));
            if (!o.optString("character", "").isEmpty())
                sb.append("（饰 ").append(o.optString("character", "")).append("）");
        }
        return sb.toString();
    }

    /** 站源工具条目名（如「摸鱼弹幕搜索」）不是片名，标题位不显示。 */
    private static String cleanDisplayName(String n) {
        if (n == null) return "";
        String v = n.trim();
        return (v.contains("摸鱼") || v.contains("弹幕搜索")) ? "" : v;
    }

    private String sourceName() {
        try {
            for (com.github.tvbox.osc.bean.SourceBean b :
                    com.github.tvbox.osc.api.ApiConfig.get().getSourceBeanList()) {
                if (b.getKey() != null && b.getKey().equals(sourceKey)) return b.getName();
            }
        } catch (Throwable ignored) {}
        return sourceKey == null ? "" : sourceKey;
    }

    private void openQuickSearch() {
        android.content.Intent it = new android.content.Intent(this, SearchActivity.class);
        it.putExtra("keyword", vodName == null ? "" : vodName);
        startActivity(it);
    }

    // 选集三档循环照 A：短集名网格 -> 源集名单列 -> TMDB分集富卡 -> 短集名；
    // 无 TMDB 文本（任一集 overview/真集名）跳过 TMDB 档，存量 TMDB 显示为源集名。
    // 切换即持久化（同 A 键 detailEpisodeDisplayMode），全局生效。
    private boolean hasTmdbEpText() {
        if (!tmdbMatched || tmdbMovie) return false;
        for (List<String[]> list : tmdbSeasons.values())
            for (String[] e : list)
                if (!e[2].isEmpty() || isRealEpName(e[1])) return true;
        return false;
    }

    /** TMDB 占位集名（Episode 6/第6集等）不是真集名，照 A subtitle() 清洗。 */
    private static boolean isRealEpName(String n) {
        if (n == null) return false;
        String v = n.trim();
        if (v.isEmpty()) return false;
        return !v.matches("(?i)episode\\s*\\d+") && !v.matches("第\\s*\\d+\\s*集");
    }

    private int effectiveEpMode() {
        return epMode == 2 && !hasTmdbEpText() ? 1 : epMode;
    }

    private String epModeIcon() {
        // 照 A 图标语义：短集名=网格、源集名=列表行、TMDB=电视
        return epMode == 0 ? "▦" : epMode == 1 ? "☰" : "▣";
    }

    /** 列数照 A：短集名 Adaptive(132dp)，其余单列；短剧固定6列。 */
    private int epSpanCount() {
        if (dramaMode) return 6;
        if (cinemaLayout) {
            if (!cinemaEpGrid) return 1;
            int w = episodeGrid != null && episodeGrid.getWidth() > 0
                    ? episodeGrid.getWidth()
                    : Ui.realMetrics(this).widthPixels * 92 / 100;
            int cell = Ui.dp(this, 132), gap = Ui.dp(this, 10);
            return Math.max(4, (w + gap) / (cell + gap));
        }
        if (effectiveEpMode() != 0) return 1;
        int w = episodeGrid != null && episodeGrid.getWidth() > 0
                ? episodeGrid.getWidth()
                : Ui.realMetrics(this).widthPixels * 52 / 100;
        int cell = Ui.dp(this, 132), gap = Ui.dp(this, 10);
        return Math.max(1, (w + gap) / (cell + gap));
    }

    private void applyEpSpan() {
        if (episodeGrid == null || dramaMode) return;
        if (cinemaLayout) { applyCinemaEpLayout(); return; }
        int cols = epSpanCount();
        if (epLayoutManager == null) {
            epLayoutManager = new GridLayoutManager(this, cols);
            episodeGrid.setLayoutManager(epLayoutManager);
        } else if (epLayoutManager.getSpanCount() != cols) {
            epLayoutManager.setSpanCount(cols);
        }
    }

    /** 选集整表重绑（换档/viewType 变）：保滚动位置、保格内光标，
     *  不 setAdapter(null) 拆表——拆表会丢焦且与布局/点击撞上时 RecyclerView
     *  报不一致闪退。重绑后光标回原集，钮上焦点不动。 */
    private void rebindEpisodesPreserving() {
        if (episodeGrid == null || episodeAdapter == null) return;
        View f = getCurrentFocus();
        int focusPos = f != null ? focusedAdapterPos(episodeGrid, f) : -1;
        final int focusReal = focusPos >= 0 && focusPos < episodes().size()
                ? realPos(focusPos) : -1;
        final RecyclerView.LayoutManager curLm = episodeGrid.getLayoutManager();
        final android.os.Parcelable state = curLm != null
                ? curLm.onSaveInstanceState() : null;
        applyEpSpan();
        episodeGrid.getRecycledViewPool().clear();
        episodeAdapter.notifyDataSetChanged();
        episodeGrid.post(() -> {
            if (destroyed || isFinishing() || episodeGrid == null) return;
            RecyclerView.LayoutManager lm = episodeGrid.getLayoutManager();
            if (state != null && lm != null)
                lm.onRestoreInstanceState(state);
            if (focusReal >= 0 && focusReal < episodes().size())
                focusEpisode(focusReal);
        });
    }

    private void toggleEpView() {
        if (dramaMode || episodeGrid == null || episodeAdapter == null) return;
        if (cinemaLayout) {
            cinemaEpGrid = !cinemaEpGrid;
            Hawk.put("detail_cinema_ep_grid", cinemaEpGrid);
            if (viewBtn != null) viewBtn.setText(cinemaEpGrid ? "卡片" : "网格");
            rebindEpisodesPreserving();
            Toast.makeText(this, cinemaEpGrid ? "选集网格" : "选集卡片",
                    Toast.LENGTH_SHORT).show();
            View f = getCurrentFocus();
            if ((f == null || focusedAdapterPos(episodeGrid, f) < 0) && viewBtn != null)
                viewBtn.requestFocus();
            return;
        }
        // A next(hasTmdb)：SHORT->SOURCE->(有TMDB?TMDB:SHORT)->SHORT
        epMode = epMode == 0 ? 1 : epMode == 1 ? (hasTmdbEpText() ? 2 : 0) : 0;
        Hawk.put("detailEpisodeDisplayMode",
                epMode == 0 ? "SHORT" : epMode == 1 ? "SOURCE" : "TMDB");
        rebindEpisodesPreserving();
        if (viewBtn != null) viewBtn.setText(epModeIcon());
        String[] names = {"短集名", "源集名", "TMDB 分集资料"};
        Toast.makeText(this, names[epMode], Toast.LENGTH_SHORT).show();
        // 切模式焦点留原地：格里光标由 rebind 保回原集，钮上就留钮
        View f = getCurrentFocus();
        boolean focusInGrid = f != null && focusedAdapterPos(episodeGrid, f) >= 0;
        if (!focusInGrid && viewBtn != null) {
            viewBtn.requestFocus();
            episodeGrid.post(() -> { if (viewBtn != null) viewBtn.requestFocus(); });
        }
    }

    /** 分段条照 A：>50集每50一页，标签随倒序翻（如 34-1），点段跳段首。 */
    private void refreshEpRangeBar() {
        if (epRangeScroll == null || dramaMode) return;
        int count = episodes().size();
        if (count <= 50) {
            epRangeScroll.setVisibility(View.GONE);
            epRangeSig = "";
            return;
        }
        epRangeScroll.setVisibility(View.VISIBLE);
        int curPos = episodeIndex >= 0 ? dispPos(episodeIndex) : 0;
        int page = Math.max(0, curPos) / 50;
        String sig = count + "|" + epReverse + "|" + page + "|" + lineIndex;
        if (sig.equals(epRangeSig) && epRangeRow.getChildCount() > 0) return;
        epRangeSig = sig;
        epRangePage = page;
        epRangeRow.removeAllViews();
        int pages = (count + 49) / 50;
        for (int i = 0; i < pages; i++) {
            final int pg = i;
            int firstPos = i * 50, lastPos = Math.min(count - 1, firstPos + 49);
            // 分段标签用真集号（源名解析，含 720/1080），解析不出才退序号；
            // 倒序时首尾随显示序翻（如 1080-1031）。
            int firstReal = realPos(firstPos), lastReal = realPos(lastPos);
            int firstNum = parseEpisodeNum(episodes().get(firstReal).name);
            if (firstNum <= 0) firstNum = firstReal + 1;
            int lastNum = parseEpisodeNum(episodes().get(lastReal).name);
            if (lastNum <= 0) lastNum = lastReal + 1;
            Button chip = Ui.capsule(this,
                    firstNum == lastNum ? String.valueOf(firstNum) : firstNum + "-" + lastNum);
            chip.setTextSize(Ui.sp(this, 12));
            if (i == epRangePage)
                chip.setTextColor(Ui.capsuleTextColor(Ui.PINK));
            chip.setOnClickListener(v -> {
                epRangePage = pg;
                // 照 A jumpTo(页*50)：只滚不移焦点，焦点留胶囊；选中色就地刷
                if (episodeGrid != null)
                    episodeGrid.scrollToPosition(pg * 50);
                for (int j = 0; j < epRangeRow.getChildCount(); j++) {
                    View c = epRangeRow.getChildAt(j);
                    if (c instanceof Button)
                        ((Button) c).setTextColor(Ui.capsuleTextColor(
                                j == pg ? Ui.PINK : Ui.TEXT));
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 30));
            if (i > 0) lp.leftMargin = Ui.dp(this, 8);
            epRangeRow.addView(chip, lp);
        }
    }

    private int dispPos(int real) {
        return epReverse ? episodes().size() - 1 - real : real;
    }
    private int realPos(int disp) {
        return epReverse ? episodes().size() - 1 - disp : disp;
    }

    private static String trimRating(String r) {
        return r.endsWith(".0") ? r.substring(0, r.length() - 2) : r;
    }

    private static String shortDate(String d) {
        return d.length() > 10 ? d.substring(0, 10) : d;
    }

    private void selectTab(int idx, boolean click) {
        if (dramaMode) return;
        tabIndex = idx;
        syncTabLabels();
        boolean intro = idx == 0;
        introPane.setVisibility(intro ? View.VISIBLE : View.GONE);
        altPane.setVisibility(intro ? View.GONE : View.VISIBLE);
        if (cinemaLayout && playerFrame != null && !fullscreen) {
            // 上下影院其他页签整宽显示，播放窗先藏（声音不断），回简介原位恢复。
            // 全屏中不藏不缩：焦点误落页签时 selectTab 会把全屏窗缩回小窗。
            playerFrame.setVisibility(intro ? View.VISIBLE : View.GONE);
            if (intro && slotRef != null)
                playerFrame.post(() -> placePlayerSmall(slotRef));
        }
        if (intro) return;
        altItems.clear();
        followBtn.setVisibility(View.GONE);
        // 剧情/剧评照原版单列列表（分集卡/剧评行），推荐等仍四列海报格
        if (altGrid.getLayoutManager() instanceof GridLayoutManager)
            ((GridLayoutManager) altGrid.getLayoutManager())
                    .setSpanCount(idx == 1 || idx == 3 ? 1 : 4);
        String[] names = {"简介", "剧情", "追更", "剧评", "推荐", "快搜"};
        altTitleTv.setText(names[idx]);
        switch (idx) {
            case 1: { // 剧情照原版 TmdbPlotTab：电影=简介+信息+演员阵容+幕后团队；
                // 剧=季选择+主演阵容+分集剧情（点集展开简介）。原版无匹配不出此签，
                // C 版页签固定六个，未匹配明说暂无，不拿演职/剧照格冒充。
                if (!tmdbMatched) {
                    altEmptyTv.setText("暂无剧情（" + tmdbReason() + "）");
                    break;
                }
                StringBuilder infoLine = new StringBuilder();
                if (!tmdbYear.isEmpty()) infoLine.append(tmdbYear);
                if (tmdbVote > 0) infoLine.append(infoLine.length() == 0 ? "" : " · ")
                        .append("★").append(String.format(Locale.ROOT, "%.1f", tmdbVote));
                if (tmdbMovie && tmdbRuntime > 0) infoLine.append(infoLine.length() == 0 ? "" : " · ")
                        .append(tmdbRuntime / 60 > 0
                                ? (tmdbRuntime / 60) + "小时" + (tmdbRuntime % 60) + "分钟"
                                : tmdbRuntime + "分钟");
                if (!tmdbGenres.isEmpty()) infoLine.append(infoLine.length() == 0 ? "" : " · ")
                        .append(tmdbGenres);
                altEmptyTv.setText((tmdbOverview.isEmpty() ? "暂无剧情简介" : tmdbOverview)
                        + (infoLine.length() == 0 ? "" : "\n" + infoLine));
                if (!tmdbMovie && !tmdbSeasons.isEmpty()) {
                    if (!tmdbSeasons.containsKey(plotSeason))
                        plotSeason = tmdbSeasons.containsKey(1) ? 1 : tmdbSeasons.firstKey();
                    for (Integer s : tmdbSeasons.keySet())
                        altItems.add(new String[]{(s == plotSeason ? "● " : "") + "第 " + s + " 季",
                                "", "season:" + s, "共 " + tmdbSeasons.get(s).size() + " 集"});
                }
                // 剧照原版：季简介在主演阵容前（顶部文本位）；主演用本季聚合演职
                if (!tmdbMovie) {
                    String so = tmdbSeasonOverview.get(plotSeason);
                    if (so != null && !so.isEmpty()) altEmptyTv.setText(so);
                }
                List<String[]> plotCast = !tmdbMovie
                        && tmdbSeasonCast.containsKey(plotSeason)
                        && !tmdbSeasonCast.get(plotSeason).isEmpty()
                        ? tmdbSeasonCast.get(plotSeason) : tmdbCast;
                if (!plotCast.isEmpty()) {
                    altItems.add(new String[]{tmdbMovie ? "演员阵容" : "主演阵容", "", "header", ""});
                    for (int i = 0; i < Math.min(plotCast.size(), 10); i++) {
                        String[] c = plotCast.get(i);
                        altItems.add(new String[]{c[0], c[2], "cast:" + c[0],
                                c[1].isEmpty() ? "演员" : "饰 " + c[1]});
                    }
                }
                if (tmdbMovie && !tmdbCrew.isEmpty()) {
                    altItems.add(new String[]{"幕后团队", "", "header", ""});
                    for (String[] c : tmdbCrew)
                        altItems.add(new String[]{c[0], c[2], "cast:" + c[0], c[1]});
                }
                if (!tmdbMovie && tmdbSeasons.containsKey(plotSeason)) {
                    List<String[]> eps = tmdbSeasons.get(plotSeason);
                    altItems.add(new String[]{"分集剧情 · 共 " + eps.size() + " 集", "", "header", ""});
                    for (String[] e : eps) {
                        String meta = "EP" + e[0]
                                + (e.length > 6 && !"0.0".equals(e[6]) ? "  ★" + e[6] : "")
                                + (e.length > 5 && !e[5].isEmpty() && !"0".equals(e[5])
                                        ? "  " + e[5] + "分钟" : "")
                                + (e.length > 4 && !e[4].isEmpty() ? "  " + e[4] : "");
                        altItems.add(new String[]{
                                e[1].isEmpty() ? "第" + e[0] + "集" : e[1],
                                e.length > 3 ? e[3] : "",
                                "plotep:" + plotSeason + ":" + e[0],
                                meta,
                                (e.length > 2 && !e[2].isEmpty() ? e[2] : "暂无剧情简介")
                                        + (e.length > 7 && !e[7].isEmpty()
                                                ? "\n\n本集演员：" + e[7] : "")});
                    }
                }
                break;
            }
            case 2: // 追更：本机收藏/历史真数据
                followBtn.setVisibility(View.VISIBLE);
                followBtn.setText(collected ? "● 已追更（点按取消）" : "加入追更");
                altEmptyTv.setText("共 " + episodes().size() + " 集 · 已看到第 "
                        + (episodeIndex + 1) + " 集\n追更即收藏本机，更新在收藏页看；Trakt 同步未接通。");
                break;
            case 3: { // 剧评照原版 DoubanReviewTab：剧评/短评双页签分开，
                // 默认剧评（长评），行=头像+作者+看过★+日期+标题/摘要，点开全文；
                // 不再短评长评混排、不串演职卡和剧情简介。TMDB 剧评附在剧评页后。
                fetchDoubanReviews();
                int longCount = 0, shortCount = 0;
                for (String[] r : doubanReviews)
                    if (r[0].endsWith("（长评）")) longCount++; else shortCount++;
                altItems.add(new String[]{(reviewFeed == 0 ? "● " : "") + "剧评",
                        "", "feed:0", longCount + " 篇"
                                + (tmdbReviews.isEmpty() ? "" : " · TMDB " + tmdbReviews.size() + " 篇")});
                altItems.add(new String[]{(reviewFeed == 1 ? "● " : "") + "短评",
                        "", "feed:1", shortCount + " 条"});
                if (reviewFeed == 1) {
                    for (int i = 0; i < doubanReviews.size(); i++) {
                        String[] r = doubanReviews.get(i);
                        if (r[0].endsWith("（长评）")) continue;
                        altItems.add(new String[]{r[0], r.length > 4 ? r[4] : "",
                                "dreview:" + i,
                                (r[1].isEmpty() ? "" : "看过 ★" + trimRating(r[1]) + "  ")
                                        + shortDate(r.length > 3 ? r[3] : ""),
                                r[2]});
                    }
                } else {
                    for (int i = 0; i < doubanReviews.size(); i++) {
                        String[] r = doubanReviews.get(i);
                        if (!r[0].endsWith("（长评）")) continue;
                        altItems.add(new String[]{
                                r[0].substring(0, r[0].length() - 4),
                                r.length > 4 ? r[4] : "", "dreview:" + i,
                                (r[1].isEmpty() ? "" : "看过 ★" + trimRating(r[1]) + "  ")
                                        + shortDate(r.length > 3 ? r[3] : ""),
                                r[2]});
                    }
                    for (int i = 0; i < tmdbReviews.size(); i++) {
                        String[] r = tmdbReviews.get(i);
                        altItems.add(new String[]{"TMDB · " + r[0], "", "review:" + i,
                                (r[1].isEmpty() ? "" : "★" + trimRating(r[1]) + "  ")
                                        + shortDate(r.length > 3 ? r[3] : ""),
                                r[2]});
                    }
                }
                altEmptyTv.setText(!doubanReviewsDone
                        ? "正在加载豆瓣剧评…"
                        : altItems.size() <= 2
                        ? (reviewFeed == 1 ? "暂无短评" : "暂无剧评")
                                + "（豆瓣未匹配或无内容"
                                + (reviewFeed == 0 && tmdbMatched ? "，TMDB 也无剧评"
                                        : reviewFeed == 0 ? "；" + tmdbReason() : "") + "）"
                        : "点按看全文，再点收起");
                break;
            }
            case 4: // 推荐：TMDB recommendations 真数据
                for (String[] r : tmdbRecommend)
                    altItems.add(new String[]{r[0], r[1], "search:" + r[0], r.length > 2 ? r[2] : ""});
                altEmptyTv.setText(altItems.isEmpty()
                        ? "暂无推荐（" + tmdbReason() + "）" : "TMDB 推荐，点按快搜片名");
                break;
            case 5:
                altEmptyTv.setText("拿片名搜各站源");
                if (click) openQuickSearch();
                break;
        }
        altAdapter.notifyDataSetChanged();
    }

    private class AltAdapter extends RecyclerView.Adapter<AltAdapter.Holder> {
        // 0海报格（推荐） 1分区标题 2单列行（剧情分集/演职/剧评/季/双页签）
        @Override public int getItemViewType(int pos) {
            String a = altItems.get(pos).length > 2 ? altItems.get(pos)[2] : "";
            if (a.equals("header")) return 1;
            if (a.startsWith("plotep:") || a.startsWith("cast:") || a.startsWith("season:")
                    || a.startsWith("feed:") || a.startsWith("dreview:")
                    || a.startsWith("review:")) return 2;
            return 0;
        }
        class Holder extends RecyclerView.ViewHolder {
            LinearLayout box; ImageView iv; TextView tv, sub, body;
            Holder(LinearLayout b, ImageView i, TextView t, TextView st, TextView bd) {
                super(b); box = b; iv = i; tv = t; sub = st; body = bd;
            }
        }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup p, int vt) {
            if (vt == 1) {
                LinearLayout box = new LinearLayout(DetailActivity.this);
                box.setFocusable(false);
                TextView tv = Ui.text(DetailActivity.this, "", 14, Ui.TEXT);
                tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                box.addView(tv);
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = Ui.dp(DetailActivity.this, 16);
                lp.bottomMargin = Ui.dp(DetailActivity.this, 8);
                box.setLayoutParams(lp);
                return new Holder(box, null, tv, null, null);
            }
            if (vt == 2) {
                // 单列行照原版：左图（分集剧照120x68/头像）+ 右标题/元信息/正文，
                // 获焦半透明白底细白边（无阴影），正文默认收起或3行摘要。
                LinearLayout box = new LinearLayout(DetailActivity.this);
                box.setOrientation(LinearLayout.HORIZONTAL);
                box.setFocusable(true);
                int pad = Ui.dp(DetailActivity.this, 10);
                box.setPadding(pad, pad, pad, pad);
                android.graphics.drawable.StateListDrawable bg =
                        new android.graphics.drawable.StateListDrawable();
                GradientDrawable focused = Ui.focusDrawable();
                focused.setColor(Color.argb(82, Color.red(Ui.focusColor()),
                        Color.green(Ui.focusColor()), Color.blue(Ui.focusColor())));
                focused.setCornerRadius(Ui.dp(DetailActivity.this, 10));
                focused.setStroke(Math.max(1, Ui.dp(DetailActivity.this, 1.5f)), Ui.focusColor());
                GradientDrawable normal = new GradientDrawable();
                normal.setColor(Color.argb(77, Color.red(Ui.PANEL),
                        Color.green(Ui.PANEL), Color.blue(Ui.PANEL)));
                normal.setCornerRadius(Ui.dp(DetailActivity.this, 10));
                bg.addState(new int[]{android.R.attr.state_focused}, focused);
                bg.addState(new int[]{}, normal);
                box.setBackground(bg);
                ImageView iv = new ImageView(DetailActivity.this);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iv.setBackgroundColor(Ui.PANEL);
                box.addView(iv, new LinearLayout.LayoutParams(
                        Ui.dp(DetailActivity.this, 120), Ui.dp(DetailActivity.this, 68)));
                LinearLayout texts = new LinearLayout(DetailActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams txLp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                txLp.leftMargin = Ui.dp(DetailActivity.this, 10);
                TextView tv = Ui.text(DetailActivity.this, "", 14, Ui.TEXT);
                tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                tv.setMaxLines(2);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                texts.addView(tv);
                TextView sub = Ui.text(DetailActivity.this, "", 12, Ui.MUTED);
                sub.setSingleLine(true);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                texts.addView(sub);
                TextView body = Ui.text(DetailActivity.this, "", 13, Ui.MUTED);
                body.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams bdLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                bdLp.topMargin = Ui.dp(DetailActivity.this, 6);
                texts.addView(body, bdLp);
                box.addView(texts, txLp);
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.bottomMargin = Ui.dp(DetailActivity.this, 10);
                box.setLayoutParams(lp);
                return new Holder(box, iv, tv, sub, body);
            }
            LinearLayout box = new LinearLayout(DetailActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setFocusable(true);
            ImageView iv = new ImageView(DetailActivity.this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackgroundColor(Ui.PANEL);
            // 焦点框只圈图不圈字：框挂图片前景，状态跟随整卡焦点
            iv.setDuplicateParentStateEnabled(true);
            iv.setForeground(Ui.posterFrame(DetailActivity.this));
            box.addView(iv, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(DetailActivity.this, 110)));
            TextView tv = Ui.text(DetailActivity.this, "", 13, Ui.TEXT);
            tv.setSingleLine(true);
            tv.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(tv);
            TextView sub = Ui.text(DetailActivity.this, "", 12, Ui.MUTED);
            sub.setMaxLines(2);
            // 副题空占位：恒占两行高，同排卡等高不塌
            sub.setMinLines(2);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(sub);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            // 左缘与标题同基线（左距0）、列间10、末列右距在绑格时清零
            lp.setMargins(0, Ui.dp(DetailActivity.this, 5),
                    Ui.dp(DetailActivity.this, 10), Ui.dp(DetailActivity.this, 5));
            box.setLayoutParams(lp);
            return new Holder(box, iv, tv, sub, null);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            String[] it = altItems.get(pos);
            String action = it.length > 2 ? it[2] : "";
            h.tv.setText(it[0]);
            if (h.sub != null) {
                boolean hasSub = it.length > 3 && !it[3].isEmpty();
                h.sub.setText(hasSub ? it[3] : "");
                // 海报格副题空也占位等高；单列行空副题照旧收起不留空行
                h.sub.setVisibility(hasSub || getItemViewType(pos) == 0
                        ? View.VISIBLE : View.GONE);
            }
            if (getItemViewType(pos) == 0
                    && h.box.getLayoutParams() instanceof RecyclerView.LayoutParams) {
                RecyclerView.LayoutParams lp =
                        (RecyclerView.LayoutParams) h.box.getLayoutParams();
                int right = pos % 4 == 3 ? 0 : Ui.dp(DetailActivity.this, 10);
                if (lp.rightMargin != right) {
                    lp.rightMargin = right;
                    h.box.setLayoutParams(lp);
                }
            }
            if (h.iv != null) {
                boolean avatar = action.startsWith("cast:") || action.startsWith("dreview:")
                        || action.startsWith("review:");
                boolean noImg = action.startsWith("season:") || action.startsWith("feed:");
                h.iv.setVisibility(noImg ? View.GONE : View.VISIBLE);
                if (!noImg) {
                    LinearLayout.LayoutParams ivLp = (LinearLayout.LayoutParams) h.iv.getLayoutParams();
                    if (getItemViewType(pos) == 2) {
                        ivLp.width = Ui.dp(DetailActivity.this, avatar ? 44 : 120);
                        ivLp.height = Ui.dp(DetailActivity.this, avatar ? 44 : 68);
                        h.iv.setLayoutParams(ivLp);
                    }
                    Ui.loadPoster(DetailActivity.this, h.iv, it[1],
                            Ui.dp(DetailActivity.this, avatar ? 88 : 220),
                            Ui.dp(DetailActivity.this, avatar ? 88 : 110), 0);
                }
            }
            if (h.body != null) {
                String bodyText = it.length > 4 ? it[4] : "";
                boolean expanded = action.equals(expandedAltKey);
                if (bodyText.isEmpty()) {
                    h.body.setVisibility(View.GONE);
                } else if (action.startsWith("plotep:")) {
                    // 原版分集卡收起只显集名/元信息，点开才显剧情简介
                    h.body.setVisibility(expanded ? View.VISIBLE : View.GONE);
                    h.body.setMaxLines(Integer.MAX_VALUE);
                    h.body.setText(bodyText);
                } else {
                    h.body.setVisibility(View.VISIBLE);
                    h.body.setMaxLines(expanded ? Integer.MAX_VALUE : 3);
                    h.body.setText(bodyText);
                }
            }
            h.box.setOnClickListener(v -> {
                int p = h.getBindingAdapterPosition();
                if (p < 0 || p >= altItems.size()) return;
                String a = altItems.get(p).length > 2 ? altItems.get(p)[2] : "";
                if (a.startsWith("season:")) {
                    plotSeason = parseIntSafe(a.substring(7), plotSeason);
                    expandedAltKey = "";
                    selectTab(1, false);
                } else if (a.startsWith("feed:")) {
                    reviewFeed = parseIntSafe(a.substring(5), 0);
                    expandedAltKey = "";
                    selectTab(3, false);
                } else if (a.startsWith("plotep:") || a.startsWith("dreview:")
                        || a.startsWith("review:")) {
                    expandedAltKey = a.equals(expandedAltKey) ? "" : a;
                    notifyItemChanged(p);
                } else if (a.startsWith("cast:") || a.startsWith("search:")) {
                    android.content.Intent intent = new android.content.Intent(
                            DetailActivity.this, SearchActivity.class);
                    intent.putExtra("keyword", a.substring(a.indexOf(':') + 1));
                    startActivity(intent);
                } else if (a.startsWith("ep:")) {
                    int srcIdx = parseIntSafe(a.substring(3), -1);
                    if (srcIdx >= 0 && srcIdx < episodes().size()) {
                        selectTab(0, false);
                        playEpisode(srcIdx);
                        setFullscreen(true);
                    } else {
                        Toast.makeText(DetailActivity.this,
                                "这一集在当前线路对不上集号，不假播，换线路或在合集里选",
                                Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }
        @Override public int getItemCount() { return altItems.size(); }
    }


    // ------------------------------------------------------------ 短剧播放（照现版横屏推荐流搬）
    // 左舞台竖屏保比例居中（纯黑底，不垫模糊封面保流畅），右 380dp 信息面板：
    // 封面+标题+标签+简介+主演导演+选集格+收藏/选集+看全集。进页自动播第 1 集。
    private void buildDramaUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.HORIZONTAL);

        View playerSlot = new View(this);
        playerSlot.setId(View.generateViewId());
        content.addView(playerSlot, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        LinearLayout panelCol = new LinearLayout(this);
        panelCol.setOrientation(LinearLayout.VERTICAL);
        panelCol.setBackgroundColor(Ui.PANEL);
        panelCol.setPadding(Ui.dp(this, 24), Ui.dp(this, 20), Ui.dp(this, 24), Ui.dp(this, 20));

        ScrollView scroll = new ScrollView(this);
        scroll.setFocusable(false);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        dramaCover = new ImageView(this);
        dramaCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        dramaCover.setBackgroundColor(Ui.PANEL);
        headRow.addView(dramaCover, new LinearLayout.LayoutParams(Ui.dp(this, 84), Ui.dp(this, 117)));
        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleTv = Ui.text(this, cleanDisplayName(vodName), 18 * Ui.detailTitleScale(), Color.WHITE);
        titleTv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        titleTv.setMaxLines(3);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleCol.addView(titleTv);
        metaTv = Ui.text(this, "", 12.5f, Color.argb(153, 255, 255, 255));
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = Ui.dp(this, 8);
        titleCol.addView(metaTv, metaLp);
        LinearLayout.LayoutParams tcLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tcLp.leftMargin = Ui.dp(this, 14);
        headRow.addView(titleCol, tcLp);
        info.addView(headRow);
        descTv = Ui.text(this, "正在加载详情…", 13.5f, Color.argb(184, 255, 255, 255));
        descTv.setMaxLines(6);
        descTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        descLp.topMargin = Ui.dp(this, 18);
        info.addView(descTv, descLp);
        dramaPeopleTv = Ui.text(this, "", 12.5f, Color.argb(128, 255, 255, 255));
        LinearLayout.LayoutParams peopleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        peopleLp.topMargin = Ui.dp(this, 8);
        info.addView(dramaPeopleTv, peopleLp);

        LinearLayout epHead = new LinearLayout(this);
        epHead.setOrientation(LinearLayout.HORIZONTAL);
        epHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView epLabel = Ui.text(this, "选集", 15, Color.WHITE);
        epLabel.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        epHead.addView(epLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        dramaEpSummaryTv = Ui.text(this, "", 12.5f, Color.argb(140, 255, 255, 255));
        epHead.addView(dramaEpSummaryTv);
        LinearLayout.LayoutParams epHeadLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        epHeadLp.topMargin = Ui.dp(this, 22);
        info.addView(epHead, epHeadLp);

        episodeGrid = new RecyclerView(this);
        episodeGrid.setLayoutManager(new GridLayoutManager(this, 6));
        Ui.tune(episodeGrid);
        episodeAdapter = new EpisodeAdapter();
        episodeGrid.setAdapter(episodeAdapter);
        LinearLayout.LayoutParams epLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 140));
        epLp.topMargin = Ui.dp(this, 10);
        info.addView(episodeGrid, epLp);
        scroll.addView(info);
        panelCol.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // 线路列表真挂右栏（旧版只建不挂，短剧没法换线）：选集下、操作行上
        TextView lineLabel = Ui.text(this, "线路", 15, Color.WHITE);
        lineLabel.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams lineLabelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lineLabelLp.topMargin = Ui.dp(this, 14);
        panelCol.addView(lineLabel, lineLabelLp);
        lineList = new LineListView(this);
        lineList.setLayoutManager(new LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false));
        Ui.tune(lineList);
        lineAdapter = new LineAdapter();
        lineList.setAdapter(lineAdapter);
        LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lineLp.topMargin = Ui.dp(this, 4);
        panelCol.addView(lineList, lineLp);

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        collectBtn = Ui.capsule(this, "收藏");
        collectBtn.setOnClickListener(v -> toggleCollect());
        refreshCollectState();
        actionRow.addView(collectBtn, new LinearLayout.LayoutParams(0, Ui.dp(this, 44), 1f));
        Button epBtn = Ui.capsule(this, "选集");
        dramaEpBtn = epBtn;
        epBtn.setOnClickListener(v -> { setFullscreen(true); showEpisodesPanel(); });
        LinearLayout.LayoutParams epBtnLp = new LinearLayout.LayoutParams(0, Ui.dp(this, 44), 1f);
        epBtnLp.leftMargin = Ui.dp(this, 10);
        actionRow.addView(epBtn, epBtnLp);
        LinearLayout.LayoutParams actionLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actionLp.topMargin = Ui.dp(this, 16);
        panelCol.addView(actionRow, actionLp);

        dramaWatchBtn = new Button(this);
        dramaWatchBtn.setText("▶ 看全集");
        dramaWatchBtn.setAllCaps(false);
        dramaWatchBtn.setTextSize(Ui.sp(this, 15));
        dramaWatchBtn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        dramaWatchBtn.setTextColor(Ui.capsuleTextColor(Color.WHITE));
        android.graphics.drawable.StateListDrawable watchBg =
                new android.graphics.drawable.StateListDrawable();
        GradientDrawable watchFocus = Ui.focusGradient(
                new int[]{Color.parseColor("#FF7A45"), Color.parseColor("#FF3B4E")});
        watchFocus.setCornerRadius(Ui.dp(this, 12));
        watchFocus.setStroke(Ui.dp(this, 2), Ui.focusColor());
        GradientDrawable watchNormal = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{Color.parseColor("#FF7A45"), Color.parseColor("#FF3B4E")});
        watchNormal.setCornerRadius(Ui.dp(this, 12));
        watchBg.addState(new int[]{android.R.attr.state_focused}, watchFocus);
        watchBg.addState(new int[]{}, watchNormal);
        dramaWatchBtn.setBackground(watchBg);
        dramaWatchBtn.setStateListAnimator(null);
        dramaWatchBtn.setElevation(0);
        dramaWatchBtn.setOnClickListener(v -> {
            if (episodeIndex < 0 && !episodes().isEmpty())
                playEpisode(pendingAutoEpisode >= 0 ? pendingAutoEpisode : 0);
            setFullscreen(true);
        });
        LinearLayout.LayoutParams watchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 48));
        watchLp.topMargin = Ui.dp(this, 10);
        panelCol.addView(dramaWatchBtn, watchLp);

        content.addView(panelCol, new LinearLayout.LayoutParams(Ui.dp(this, 380),
                ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        statusTv = Ui.text(this, "", 14, Ui.MUTED);
        FrameLayout.LayoutParams stlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.gravity = Gravity.BOTTOM | Gravity.START;
        stlp.setMargins(Ui.dp(this, 28), 0, 0, Ui.dp(this, 10));
        root.addView(statusTv, stlp);

        playerFrame = new FrameLayout(this);
        playerFrame.setBackgroundColor(Color.BLACK); // 播放器底纯黑，黑边不带主题色
        playerFrame.setFocusable(true);
        playerFrame.setFocusableInTouchMode(true);
        surface = makeRenderView();
        playerFrame.addView(surface, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        addPlayerBgLayer();
        danmaku = new DanmakuView(this);
        playerFrame.addView(danmaku, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        subtitleTv = Ui.text(this, "", 20, Color.WHITE);
        subtitleTv.setGravity(Gravity.CENTER);
        subtitleTv.setShadowLayer(Ui.dp(this, 3), 1f, 1f, Color.BLACK);
        FrameLayout.LayoutParams subLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        subLp.setMargins(Ui.dp(this, 60), 0, Ui.dp(this, 60), Ui.dp(this, 96));
        playerFrame.addView(subtitleTv, subLp);
        seekHud = new SeekHud(this);
        seekHud.setVisibility(View.GONE);
        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hudLp.gravity = Gravity.CENTER;
        playerFrame.addView(seekHud, hudLp);
        buildChrome();
        addPlayerOverlays();
        // 短剧左舞台进页即占左栏全高（右 380 面板外），不先铺满盖住面板
        int screenW = Ui.realMetrics(this).widthPixels;
        int screenH = Ui.realMetrics(this).heightPixels;
        root.addView(playerFrame, new FrameLayout.LayoutParams(
                Math.max(1, screenW - Ui.dp(this, 380)), screenH));
        setContentView(root);
        playerSlot.post(() -> placePlayerSmall(playerSlot));
        playerFrame.setOnClickListener(v -> {
            if (!fullscreen) setFullscreen(true);
            else setControlsVisible(!controlsVisible);
        });
        if (!TextUtils.isEmpty(vodPic)) {
            Object model = Ui.picModel(vodPic);
            if (model != null) com.bumptech.glide.Glide.with(this).load(model)
                    .override(Ui.dp(this, 84), Ui.dp(this, 117)).dontAnimate()
                    .centerCrop().into(dramaCover);
        }
    }

    /** 封面垫底层：盖渲染层、弹幕/控件在其上；图裁切铺满 + 黑渐变压暗（照 A 0.25→0.45）。 */
    private void addPlayerBgLayer() {
        playerBgIv = new ImageView(this);
        playerBgIv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        playerBgIv.setBackgroundColor(Color.BLACK);
        playerBgIv.setFocusable(false);
        playerFrame.addView(playerBgIv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        playerBgDim = new View(this);
        playerBgDim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.argb(64, 0, 0, 0), Color.argb(115, 0, 0, 0)}));
        playerBgDim.setFocusable(false);
        playerFrame.addView(playerBgDim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        refreshPlayerBg();
    }

    private void refreshPlayerBg() {
        if (playerBgIv == null) return;
        boolean on = Prefs.bool("mobile_player_bg", true) && !playerBgStarted;
        playerBgIv.setVisibility(on ? View.VISIBLE : View.GONE);
        if (playerBgDim != null) playerBgDim.setVisibility(on ? View.VISIBLE : View.GONE);
        if (!on) return;
        String pic = !TextUtils.isEmpty(tmdbBackdrop) ? tmdbBackdrop
                : detail != null && !TextUtils.isEmpty(detail.pic) ? detail.pic
                : !TextUtils.isEmpty(vodPic) ? vodPic : tmdbPoster;
        if (TextUtils.isEmpty(pic) || pic.equals(appliedPlayerBg)) return;
        appliedPlayerBg = pic;
        // TMDB 横图走直连（Glide 打图床真机全灭，垫底背景出不来）
        if (pic.contains("/t/p/")) {
            Ui.loadDirectImage(this, playerBgIv, pic, 1280, 720, null);
        } else {
            Object m = Ui.picModel(pic);
            if (m != null) com.bumptech.glide.Glide.with(this).load(m)
                    .override(Ui.imgDim(1280), Ui.imgDim(720))
                    .format(com.bumptech.glide.load.DecodeFormat.PREFER_RGB_565)
                    .dontAnimate().centerCrop().into(playerBgIv);
        }
    }

    private View slotRef;
    private void placePlayerSmall(View slot) {
        slotRef = slot;
        // 全屏中绝不缩窗：页签落焦/资料刷新等路径误调到这里会把全屏缩回小窗，
        // 看着像自动退全屏。退全屏时 fullscreen 已先置 false，不受影响。
        if (fullscreen) return;
        int[] loc = new int[2];
        slot.getLocationOnScreen(loc);
        int[] rootLoc = new int[2];
        ((View) playerFrame.getParent()).getLocationOnScreen(rootLoc);
        int w = slot.getWidth();
        int h = dramaMode ? slot.getHeight() : w * 9 / 16;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.leftMargin = loc[0] - rootLoc[0];
        lp.topMargin = loc[1] - rootLoc[1];
        playerFrame.setLayoutParams(lp);
    }

    // ------------------------------------------------------------ 全屏控件（照现版复刻）
    private void buildChrome() {
        chrome = new FrameLayout(this);
        chrome.setVisibility(View.GONE);

        // 上下渐变压暗，中段通透（现版同款）
        View shade = new View(this);
        shade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.argb(97, 0, 0, 0), Color.TRANSPARENT,
                        Color.TRANSPARENT, Color.argb(77, 0, 0, 0)}));
        chrome.addView(shade, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶部：左片名·集名，右网速/时间，纯文字无框
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        chromeTitle = Ui.text(this, "", 16, Color.WHITE);
        chromeTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        chromeTitle.setShadowLayer(Ui.dp(this, 3), 0f, 1f, Color.argb(115, 0, 0, 0));
        chromeTitle.setSingleLine(true);
        chromeTitle.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(chromeTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        chromeStatus = Ui.text(this, "", 13, Color.WHITE);
        chromeStatus.setShadowLayer(Ui.dp(this, 3), 0f, 1f, Color.argb(115, 0, 0, 0));
        // 长错误限宽两行看全，不把左标题挤没、也不溢出屏外
        chromeStatus.setMaxLines(2);
        chromeStatus.setEllipsize(TextUtils.TruncateAt.END);
        chromeStatus.setGravity(Gravity.END);
        chromeStatus.setMaxWidth(Ui.realMetrics(this).widthPixels * 45 / 100);
        top.addView(chromeStatus);
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        topLp.gravity = Gravity.TOP;
        topLp.setMargins(Ui.dp(this, 44), Ui.dp(this, 22), Ui.dp(this, 44), 0);
        chrome.addView(top, topLp);

        // 底部：进度悬浮 + 12 胶囊，无整条底框
        LinearLayout bottom = new LinearLayout(this);
        chromeBottom = bottom;
        bottom.setOrientation(LinearLayout.VERTICAL);
        LinearLayout timeRow = new LinearLayout(this);
        chromeTimeRow = timeRow;
        timeRow.setOrientation(LinearLayout.HORIZONTAL);
        elapsedTv = Ui.text(this, "00:00", 14, Color.parseColor("#F2F5F9"));
        elapsedTv.setShadowLayer(Ui.dp(this, 3), 0f, 1f, Color.argb(115, 0, 0, 0));
        timeRow.addView(elapsedTv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        remainTv = Ui.text(this, "--:--", 14, Color.parseColor("#B8C0CC"));
        remainTv.setShadowLayer(Ui.dp(this, 3), 0f, 1f, Color.argb(115, 0, 0, 0));
        timeRow.addView(remainTv);
        bottom.addView(timeRow);
        progressView = new ProgressView(this);
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 14));
        pvLp.topMargin = Ui.dp(this, 2);
        bottom.addView(progressView, pvLp);

        LinearLayout dockRow = new LinearLayout(this);
        chromeDockRow = dockRow;
        dockRow.setOrientation(LinearLayout.HORIZONTAL);
        dockRow.setGravity(Gravity.CENTER_VERTICAL);
        // 顺序与权重照现版 TvFullscreenChrome：按字数分配，标签完整不截断
        float[] weights = {1f, 1f, 1.15f, 1.15f, 1f, 1.15f, 1f, 1.1f, 1.1f, 1.25f, 1.25f, 1f};
        for (int i = 0; i < 12; i++) {
            final int idx = i;
            Button b = Ui.capsule(this, "");
            b.setSingleLine(true);
            b.setPadding(Ui.dp(this, 4), Ui.dp(this, 6), Ui.dp(this, 4), Ui.dp(this, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, Ui.dp(this, 40), weights[i]);
            if (i > 0) lp.leftMargin = Ui.dp(this, 6);
            dockRow.addView(b, lp);
            dock[i] = b;
            b.setOnClickListener(v -> onDock(idx));
            if (i == 9) b.setOnLongClickListener(v -> { clearSkipIntro(); return true; });
            if (i == 10) b.setOnLongClickListener(v -> { clearSkipOutro(); return true; });
        }
        LinearLayout.LayoutParams dockLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dockLp.topMargin = Ui.dp(this, 6);
        bottom.addView(dockRow, dockLp);

        FrameLayout.LayoutParams botLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        chromeBottomLp = botLp;
        botLp.gravity = Gravity.BOTTOM;
        botLp.setMargins(Ui.dp(this, 44), 0, Ui.dp(this, 44), Ui.dp(this, 24));
        chrome.addView(bottom, botLp);

        // 面板：悬浮胶囊行，无标题，右下 dock 上方（设置面板位置照现版）
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panelScroll = new ScrollView(this);
        panelScroll.setFocusable(false);
        panelScroll.addView(panel);
        panelScroll.setVisibility(View.GONE);
        panelScroll.setVerticalScrollBarEnabled(false);
        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 308), ViewGroup.LayoutParams.WRAP_CONTENT);
        panelLp.gravity = Gravity.BOTTOM | Gravity.END;
        panelLp.setMargins(0, 0, Ui.dp(this, 44), Ui.dp(this, 150));
        chrome.addView(panelScroll, panelLp);
        buildEpisodePanel(chrome);

        playerFrame.addView(chrome, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 常驻迷你进度条（照原版 PlayerMiniProgress）：控件隐藏时底部一条，
        // 控件出现时藏起只留栏内进度+时间，不重复两条。
        miniProgress = new ProgressView(this);
        miniProgress.mini = true;
        miniProgress.setVisibility(View.GONE);
        FrameLayout.LayoutParams miniLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 6));
        miniLp.gravity = Gravity.BOTTOM;
        miniLp.setMargins(Ui.dp(this, 12), 0, Ui.dp(this, 12), 0);
        playerFrame.addView(miniProgress, miniLp);
        applyControlStyle();
        applySubtitleStyle();
        syncDock();
    }

    /** 进度条：轨道/缓冲/已播 + 片头片尾标记，绘制期读状态不重建控件。 */
    private class ProgressView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        long pos, dur, buffered;
        boolean mini = false;
        ProgressView(Context c) { super(c); }
        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), cy = getHeight() / 2f;
            float r = Ui.dp(getContext(), 1.5f);
            // 细白色进度条：轨道白半透、缓冲白、已播纯白
            paint.setColor(mini ? Color.argb(90, 255, 255, 255) : Color.argb(70, 255, 255, 255));
            canvas.drawRoundRect(0, cy - r, w, cy + r, r, r, paint);
            if (dur > 0) {
                paint.setColor(Color.argb(130, 255, 255, 255));
                canvas.drawRoundRect(0, cy - r, w * Math.min(1f, (float) buffered / dur), cy + r, r, r, paint);
                paint.setColor(Color.WHITE);
                float px = w * Math.min(1f, (float) pos / dur);
                canvas.drawRoundRect(0, cy - r, px, cy + r, r, r, paint);
                if (!mini) canvas.drawCircle(px, cy, Ui.dp(getContext(), 4), paint);
                if (mini) return;
                paint.setColor(Ui.PINK);
                if (skipIntro > 0) {
                    float x = w * Math.min(1f, skipIntro * 1000f / dur);
                    canvas.drawRect(x - Ui.dp(getContext(), 1), cy - Ui.dp(getContext(), 7), x + Ui.dp(getContext(), 1), cy + Ui.dp(getContext(), 7), paint);
                }
                if (skipOutro > 0) {
                    float x = w * Math.max(0f, 1f - skipOutro * 1000f / dur);
                    canvas.drawRect(x - Ui.dp(getContext(), 1), cy - Ui.dp(getContext(), 7), x + Ui.dp(getContext(), 1), cy + Ui.dp(getContext(), 7), paint);
                }
                // 智能片段区间标记（照 A drawSegments 配色）
                for (Object[] seg : smartSegments) {
                    paint.setColor(segmentTint((String) seg[0]));
                    float sx = w * Math.min(1f, (Long) seg[1] / (float) dur);
                    float ex = w * Math.min(1f, (Long) seg[2] / (float) dur);
                    canvas.drawRoundRect(sx, cy - Ui.dp(getContext(), 2), ex,
                            cy + Ui.dp(getContext(), 2), Ui.dp(getContext(), 2),
                            Ui.dp(getContext(), 2), paint);
                    paint.setColor(Color.WHITE);
                    canvas.drawCircle(sx, cy, Ui.dp(getContext(), 1) + 1, paint);
                }
            }
        }
    }

    /** 页签文字/下划线状态：选中白字+下划线，未选灰字（照原版经典）。 */
    private void syncTabLabels() {
        for (int i = 0; i < tabLabels.length; i++) {
            if (tabLabels[i] == null) continue;
            boolean focused = tabBtns[i] != null && tabBtns[i].isFocused();
            tabLabels[i].setTextColor(focused ? Color.parseColor("#141433")
                    : i == tabIndex ? Ui.TEXT : Ui.MUTED);
            if (tabBars[i] != null)
                tabBars[i].setVisibility(i == tabIndex ? View.VISIBLE : View.INVISIBLE);
        }
    }

    /** 页签行右端图标状态：弹幕开点亮、已收藏实心星（照原版）。 */
    /** 弹幕就是开关（Koh 定）：开/关看用户意图，不看数据到没到；
     *  后台搜/加载不弹窗不弹胶囊提示，数据到了开关开着才显。 */
    private boolean danmakuWantedOn() {
        return danmaku != null && (danmaku.isEnabled2()
                || (!danmakuUserOff && DanmuHelper.isOpen()));
    }

    private void syncTabIcons() {
        if (danmakuTabBtn != null) {
            danmakuTabBtn.on = danmakuWantedOn();
            danmakuTabBtn.invalidate();
        }
        if (starIconBtn != null) {
            starIconBtn.on = collected;
            starIconBtn.invalidate();
        }
    }

    /** 页签行右端真图标（Canvas 自绘，弹幕/星）：焦点白药丸。 */
    private class TabIconView extends View {
        final int kind; // 1 弹幕开关 2 收藏（0 弹幕搜索已全局删）
        boolean on = false;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        TabIconView(Context c, int kind) {
            super(c);
            this.kind = kind;
            setFocusable(true);
            setFocusableInTouchMode(true);
        }
        @Override protected void onFocusChanged(boolean gain, int dir,
                                                android.graphics.Rect prev) {
            super.onFocusChanged(gain, dir, prev);
            invalidate();
        }
        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            float u = Ui.dp(getContext(), 1);
            if (isFocused()) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Ui.focusColor());
                canvas.drawRoundRect(cx - 18 * u, cy - 18 * u, cx + 18 * u, cy + 18 * u,
                        18 * u, 18 * u, paint);
            }
            int tint = isFocused() ? Color.parseColor("#141433")
                    : on ? Ui.PINK : Ui.TEXT;
            paint.setColor(tint);
            paint.setStrokeWidth(1.8f * u);
            paint.setStrokeCap(Paint.Cap.ROUND);
            if (kind == 1) { // 弹幕：气泡 + 横线，关时斜杠
                paint.setStyle(Paint.Style.STROKE);
                android.graphics.RectF r = new android.graphics.RectF(
                        cx - 10 * u, cy - 7 * u, cx + 10 * u, cy + 6 * u);
                canvas.drawRoundRect(r, 3 * u, 3 * u, paint);
                canvas.drawLine(cx - 6 * u, cy - 2.5f * u, cx + 6 * u, cy - 2.5f * u, paint);
                canvas.drawLine(cx - 6 * u, cy + 1.5f * u, cx + 2 * u, cy + 1.5f * u, paint);
                if (!on) canvas.drawLine(cx - 10 * u, cy + 9 * u, cx + 10 * u, cy - 10 * u, paint);
            } else { // 星：收藏实心，未收藏描边
                android.graphics.Path star = new android.graphics.Path();
                for (int i = 0; i < 10; i++) {
                    double ang = -Math.PI / 2 + i * Math.PI / 5;
                    float rad = (i % 2 == 0 ? 10f : 4.2f) * u;
                    float x = cx + (float) (rad * Math.cos(ang));
                    float y = cy + (float) (rad * Math.sin(ang));
                    if (i == 0) star.moveTo(x, y); else star.lineTo(x, y);
                }
                star.close();
                paint.setStyle(on ? Paint.Style.FILL : Paint.Style.STROKE);
                canvas.drawPath(star, paint);
            }
        }
    }

    private void syncDock() {
        syncTabIcons();
        if (danmakuBtn != null)
            danmakuBtn.setText("弹幕 " + (danmakuWantedOn() ? "开" : "关"));
        boolean playing = player != null && player.isPlaying();
        String[] labels = {
                playing ? "暂停" : "播放",
                "刷新",
                "上一集",
                "下一集",
                "选集",
                "音轨 " + audioTrackCount + "条",
                "字幕 " + (subtitleOn ? "开" : "关"),
                "弹幕 " + (danmakuWantedOn() ? "开" : "关"),
                "倍速 " + speedLabel(speed),
                skipIntro > 0 ? "片头 " + fmt(skipIntro * 1000L) : "片头",
                skipOutro > 0 ? "片尾 " + fmt(skipOutro * 1000L) : "片尾",
                "设置",
        };
        for (int i = 0; i < 12; i++) {
            if (dock[i] == null) continue;
            dock[i].setText(labels[i]);
            dock[i].setTextSize(Ui.sp(DetailActivity.this, labels[i].length() > 5 ? 13 : 15));
            // 字号档调大时胶囊高跟着字走，不裁字脚（定高 40 只作下限）
            ViewGroup.LayoutParams dockLp = dock[i].getLayoutParams();
            if (dockLp != null) {
                int needH = Math.max(Ui.dp(this, 40),
                        (int) Math.ceil(dock[i].getTextSize() * 1.6f)
                                + Ui.dp(this, 12));
                if (dockLp.height != needH) {
                    dockLp.height = needH;
                    dock[i].setLayoutParams(dockLp);
                }
            }
            boolean dim = (i == 2 && episodeIndex <= 0)
                    || (i == 3 && episodeIndex >= episodes().size() - 1)
                    || (i == 6 && !subtitleOn)
                    || (i == 7 && !danmakuWantedOn());
            // 置灰走颜色状态列表（聚焦恒深字），不许 setTextColor(int) 覆盖状态列表。
            dock[i].setTextColor(Ui.capsuleTextColor(
                    dim ? Color.argb(140, 255, 255, 255) : Color.WHITE));
            dock[i].setOnFocusChangeListener((v, f) -> {
                if (f) pokeControls();
            });
        }
        syncPlayingLabels();
        syncChromeTitle();
    }

    /** 屏显标题左上：片名 · 集名 · 分辨率（真视频尺寸，尺寸变即更新）。 */
    private void syncChromeTitle() {
        if (chromeTitle == null) return;
        String ep = episodeName();
        String name = cleanDisplayName(vodName);
        StringBuilder sb = new StringBuilder(name);
        if (!TextUtils.isEmpty(ep)) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(ep);
        }
        if (videoW > 0 && videoH > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(videoW).append("×").append(videoH);
        }
        chromeTitle.setText(sb.toString());
    }

    private String speedLabel(float s) {
        if (s == Math.round(s)) return String.format(Locale.ROOT, "%.1f×", s);
        String t = String.format(Locale.ROOT, "%.2f", s);
        while (t.endsWith("0")) t = t.substring(0, t.length() - 1);
        return t + "×";
    }

    private void updateChrome(long pos, long dur) {
        elapsedTv.setText(fmt(pos));
        remainTv.setText(dur > 0
                ? "-" + fmt(Math.max(0, dur - pos)) + " / " + fmt(dur) : "--:--");
        progressView.pos = pos;
        progressView.dur = dur;
        progressView.buffered = player.getBufferedPosition();
        progressView.invalidate();
        long now = System.currentTimeMillis();
        long rx = TrafficStats.getUidRxBytes(Process.myUid());
        if (rx != TrafficStats.UNSUPPORTED && lastRxBytes >= 0 && now > lastRxTime) {
            double kbps = (rx - lastRxBytes) * 1000.0 / (now - lastRxTime) / 1024.0;
            netSpeedText = kbps >= 1024
                    ? String.format(Locale.ROOT, "%.1f MB/s", kbps / 1024)
                    : String.format(Locale.ROOT, "%.0f KB/s", Math.max(0, kbps));
        }
        if (rx != TrafficStats.UNSUPPORTED) { lastRxBytes = rx; lastRxTime = now; }
        String clock = clockFmt.format(new Date(now));
        StringBuilder st = new StringBuilder();
        if (!playErrorText.isEmpty()) st.append(playErrorText);
        if (!netSpeedText.isEmpty()) {
            if (st.length() > 0) st.append("  ");
            st.append(netSpeedText);
        }
        if (st.length() > 0) st.append("  ");
        st.append(clock);
        chromeStatus.setText(st.toString());
        chromeStatus.setVisibility(st.length() > 0 ? View.VISIBLE : View.GONE);
    }

    private void onDock(int idx) {
        if (player == null) return;
        pokeControls();
        switch (idx) {
            case 0:
                if (player.isPlaying()) player.pause(); else player.play();
                syncDock();
                break;
            case 1:
                if (episodeIndex < 0) {
                    Toast.makeText(this, "先选一集再刷新", Toast.LENGTH_SHORT).show();
                    break;
                }
                resumePos = player.getCurrentPosition();
                resumeForEpisode = episodeIndex;
                playEpisode(episodeIndex, true);
                break;
            case 2: playEpisode(episodeIndex - 1); break;
            case 3: maybeLearnOutro(); playEpisode(episodeIndex + 1); break;
            case 4: showEpisodesPanel(); break;
            case 5: showAudioTracks(dock[5], null); break;
            case 6: showSubtitles(dock[6], null); break;
            case 7: showDanmakuCapsules(); break; // 点开只浮开关+重载两颗胶囊（Koh 定版预览）
            case 8: showSpeed(dock[8], null); break;
            case 9: {
                // 已设且还在片头区：点按直接跳到片头后；否则截取当前位置
                if (skipIntro > 0 && player.getCurrentPosition() < skipIntro * 1000L) {
                    player.seekTo(skipIntro * 1000L);
                    introApplied = true;
                } else captureSkipIntro();
                break;
            }
            case 10: {
                // Koh 定：点「片尾」直接跳下一集，不再要求已进片尾区、也不用点两次。
                // 没设过先截取当前位置存成片尾（供以后自动跳），截取成功随即跳；
                // 已设过不再重截覆盖（改位置长按清除后重设）。
                boolean hasNext = episodeIndex >= 0
                        && episodeIndex < episodes().size() - 1;
                if (skipOutro > 0) {
                    if (hasNext) playEpisode(episodeIndex + 1);
                    else Toast.makeText(this, "已经是最后一集", Toast.LENGTH_SHORT).show();
                } else {
                    captureSkipOutro(hasNext);
                    if (hasNext && skipOutro > 0) playEpisode(episodeIndex + 1);
                }
                break;
            }
            case 11: showMoreSettings(null, -1); break; // 设置直进更多设置，无三行小窗
        }
    }

    /** 底栏弹幕点开：只浮两颗同款胶囊（弹幕开关/重载弹幕），无面板框，
     *  左边对齐、浮在弹幕钮上方进度条之上（照定版预览）。 */
    private void showDanmakuCapsules() {
        List<String> labels = java.util.Arrays.asList(
                "弹幕开关  " + (danmakuWantedOn() ? "开" : "关"), "重载弹幕");
        showPanel(dock[7], labels, -1, idx -> {
            if (idx == 0) toggleDanmaku(); else reloadDanmaku();
            syncDock();
        });
        int h = dock[7].getHeight() > 0 ? dock[7].getHeight() : Ui.dp(this, 40);
        for (int i = 0; i < panel.getChildCount(); i++) {
            Button b = (Button) panel.getChildAt(i);
            b.setGravity(Gravity.CENTER);
            b.setSingleLine(true);
            b.setTextSize(Ui.sp(this, 15));
            b.setPadding(Ui.dp(this, 18), Ui.dp(this, 6),
                    Ui.dp(this, 18), Ui.dp(this, 6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, h);
            lp.gravity = Gravity.START; // 两颗左边对齐
            if (i > 0) lp.topMargin = Ui.dp(this, 8);
            b.setLayoutParams(lp);
        }
        View parent = (View) panelScroll.getParent();
        int[] dockLoc = new int[2], parentLoc = new int[2], progLoc = new int[2];
        dock[7].getLocationOnScreen(dockLoc);
        parent.getLocationOnScreen(parentLoc);
        progressView.getLocationOnScreen(progLoc);
        // ScrollView 双 WRAP 会量成 0 宽（真机胶囊没出来），定宽高
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Ui.dp(this, 210), h * 2 + Ui.dp(this, 8),
                Gravity.BOTTOM | Gravity.START);
        lp.setMargins(Math.max(0, dockLoc[0] - parentLoc[0]), 0, 0,
                Math.max(0, parent.getHeight() - (progLoc[1] - parentLoc[1]))
                        + Ui.dp(this, 6));
        panelScroll.setLayoutParams(lp);
        panelScroll.setVisibility(View.VISIBLE);
        panelScroll.bringToFront();
        if (panel.getChildCount() > 0) panel.getChildAt(0).requestFocus();
    }

    // ------------------------------------------------------------ 面板（悬浮胶囊，无标题）
    private void showPanel(View opener, List<String> labels, int selected,
                           java.util.function.IntConsumer onPick) {
        showPanel(opener, labels, selected, onPick, null);
    }

    private void showPanel(View opener, List<String> labels, int selected,
                           java.util.function.IntConsumer onPick, Runnable backTo) {
        showPanel(opener, labels, selected, onPick, backTo, -1);
    }

    private void showPanel(View opener, List<String> labels, int selected,
                           java.util.function.IntConsumer onPick, Runnable backTo, int focusRow) {
        showPanel(opener, labels, selected, onPick, backTo, focusRow, null);
    }

    private void showPanel(View opener, List<String> labels, int selected,
                           java.util.function.IntConsumer onPick, Runnable backTo, int focusRow,
                           java.util.Map<Integer, java.util.function.IntFunction<String>> adjusters) {
        if (labels.isEmpty()) return;
        if (epPanel != null) epPanel.setVisibility(View.GONE);
        panelOpener = opener;
        panelReturn = backTo;
        panelAdjusters = adjusters;
        // 行钮复用池：面板每次打开全量重建几十颗胶囊（更多设置）是慢点，
        // 复用旧钮只刷文案/背景/监听；多余的摘下留池里下次用。
        for (int i = 0; i < labels.size(); i++) {
            final int idx = i;
            Button b;
            if (i < panelBtnPool.size()) {
                b = panelBtnPool.get(i);
                b.setText((i == selected ? "● " : "") + labels.get(i));
                b.setTag(null);
                b.setBackground(Ui.capsuleBg(this));
                b.setTextColor(Ui.capsuleTextColor(Ui.TEXT));
                b.setVisibility(View.VISIBLE);
                b.setFocusable(true);
            } else {
                b = Ui.capsule(this, (i == selected ? "● " : "") + labels.get(i));
                panelBtnPool.add(b);
            }
            if (adjusters != null && adjusters.containsKey(i))
                applyPanelFill(b, labels.get(i), false);
            b.setGravity(Gravity.CENTER_VERTICAL);
            b.setPadding(Ui.dp(this, 18), Ui.dp(this, 8), Ui.dp(this, 18), Ui.dp(this, 8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 48));
            if (i > 0) lp.topMargin = Ui.dp(this, 8);
            if (b.getParent() != panel) {
                if (b.getParent() instanceof ViewGroup)
                    ((ViewGroup) b.getParent()).removeView(b);
                panel.addView(b, lp);
            } else {
                b.setLayoutParams(lp);
            }
            b.setOnClickListener(v -> {
                closePanel();
                onPick.accept(idx);
            });
        }
        for (int i = panel.getChildCount() - 1; i >= labels.size(); i--)
            panel.removeViewAt(i);
        // 面板高度封顶，选集多时内部滚动，焦点行自动滚入
        int maxH = Ui.dp(this, 48) * Math.min(labels.size(), 7)
                + Ui.dp(this, 8) * Math.max(0, Math.min(labels.size(), 7) - 1);
        panelScroll.setLayoutParams(new FrameLayout.LayoutParams(
                Ui.dp(this, 308), maxH, Gravity.BOTTOM | Gravity.END) {{
            setMargins(0, 0, Ui.dp(DetailActivity.this, 44), Ui.dp(DetailActivity.this, 150));
        }});
        panelScroll.setVisibility(View.VISIBLE);
        main.removeCallbacks(hideControls); // 面板开着不自动隐藏
        int want = focusRow >= 0 ? focusRow : selected;
        int focusIdx = want >= 0 && want < panel.getChildCount() ? want : 0;
        if (panel.getChildCount() > 0) {
            View target = panel.getChildAt(focusIdx);
            target.requestFocus();
            panelScroll.post(() -> panelScroll.scrollTo(0,
                    Math.max(0, target.getTop() - Ui.dp(this, 56))));
        }
    }

    /** 数值行填充比例：百分比按百分之百，其余按各自量程。 */
    private float panelFillFraction(String label) {
        if (label == null) return 0f;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(-?\\d+(?:\\.\\d+)?)").matcher(label);
        float v = 0f;
        boolean found = false;
        while (m.find()) { v = Float.parseFloat(m.group(1)); found = true; }
        if (!found) return 0f;
        float f;
        if (label.contains("%")) f = v / 100f;
        else if (label.contains("字幕字号")) f = (v - 16) / 32f;
        else if (label.contains("定时关闭")) f = v / 60f;
        else if (label.contains("倍速")) f = (v - 0.5f) / 2.5f;
        else if (label.contains("行数")) f = v / 6f;
        else if (label.contains("字号")) f = (v - 0.6f) / 1.2f;
        else if (label.contains("速度")) f = (v - 0.5f) / 2.5f;
        else if (label.contains("描边")) f = v / 8f;
        else f = 0f;
        return Math.max(0f, Math.min(1f, f));
    }

    /** 数值行填充条：底胶囊上叠青色填充，左右调时 140ms 动画到新比例。 */
    private void applyPanelFill(Button b, String label, boolean animate) {
        int target = Math.round(panelFillFraction(label) * 10000);
        Object tag = b.getTag();
        android.graphics.drawable.ClipDrawable clip;
        if (tag instanceof android.graphics.drawable.ClipDrawable) {
            clip = (android.graphics.drawable.ClipDrawable) tag;
        } else {
            GradientDrawable fill = new GradientDrawable();
            fill.setColor(Color.argb(110, 53, 196, 220));
            fill.setCornerRadius(Ui.dp(this, 999));
            clip = new android.graphics.drawable.ClipDrawable(
                    fill, Gravity.START,
                    android.graphics.drawable.ClipDrawable.HORIZONTAL);
            android.graphics.drawable.LayerDrawable layers =
                    new android.graphics.drawable.LayerDrawable(
                            new android.graphics.drawable.Drawable[]{
                                    b.getBackground(), clip});
            b.setBackground(layers);
            b.setTag(clip);
            clip.setLevel(target);
            return;
        }
        int from = clip.getLevel();
        if (!animate || Ui.lite32() || from == target) {
            clip.setLevel(target); return;
        }
        android.animation.ValueAnimator anim =
                android.animation.ValueAnimator.ofInt(from, target);
        anim.setDuration(140);
        anim.addUpdateListener(a ->
                clip.setLevel((Integer) a.getAnimatedValue()));
        anim.start();
    }

    private boolean epPanelVisible() {
        return epPanel != null && epPanel.getVisibility() == View.VISIBLE;
    }

    private boolean panelVisible() {
        return (panelScroll != null && panelScroll.getVisibility() == View.VISIBLE)
                || epPanelVisible();
    }

    private void closePanel() {
        panelScroll.setVisibility(View.GONE);
        if (epPanel != null) epPanel.setVisibility(View.GONE);
        panelReturn = null;
        panelAdjusters = null;
        if (panelOpener != null) panelOpener.requestFocus();
        pokeControls();
    }

    // ------------------------------------------------------------ 更多设置（照原版全搬）
    // 分组：播放 / 弹幕 / 音视频 / 信息。
    private String onOff(boolean on) { return on ? "开" : "关"; }

    /** 控件样式真消费：经典=底部整条深底+内缩进度；影院=无底框悬浮胶囊
     *  + 全宽进度条（时间/胶囊行仍内缩对齐）。中央不放控件，电视只用底栏。 */
    private void applyControlStyle() {
        if (chromeBottom == null) return;
        boolean cinema = Prefs.integer("mobile_player_style", 0) == 1;
        if (cinema) chromeBottom.setBackground(null);
        else {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(140, 10, 14, 20));
            bg.setCornerRadius(Ui.dp(this, 16));
            chromeBottom.setBackground(bg);
        }
        int pad = cinema ? 0 : Ui.dp(this, 14);
        chromeBottom.setPadding(pad, cinema ? 0 : Ui.dp(this, 10), pad,
                cinema ? 0 : Ui.dp(this, 10));
        if (chromeBottomLp != null) {
            int side = cinema ? 0 : Ui.dp(this, 44);
            chromeBottomLp.setMargins(side, 0, side, Ui.dp(this, 24));
            chromeBottom.setLayoutParams(chromeBottomLp);
        }
        int rowPad = cinema ? Ui.dp(this, 44) : 0;
        if (chromeTimeRow != null)
            chromeTimeRow.setPadding(rowPad, 0, rowPad, 0);
        if (chromeDockRow != null)
            chromeDockRow.setPadding(rowPad, 0, rowPad, 0);
    }

    private void applySubtitleStyle() {
        if (subtitleTv == null) return;
        int size = Math.max(12, Math.min(72, Prefs.integer("mobile_sub_text_size", 24)));
        subtitleTv.setTextSize(Ui.sp(this, size));
        subtitleTv.setTextColor(Color.WHITE);
        subtitleTv.setShadowLayer(Ui.dp(this, 3), 1f, 1f, Color.BLACK);
        int offset = Math.max(0, Math.min(60,
                Prefs.integer("mobile_sub_offset_percent", 0)));
        ViewGroup.LayoutParams raw = subtitleTv.getLayoutParams();
        if (raw instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
            int fh = playerFrame == null ? 0 : playerFrame.getHeight();
            lp.bottomMargin = Ui.dp(this, 96) + (fh > 0 ? fh * offset / 100 : 0);
            subtitleTv.setLayoutParams(lp);
        }
    }

    private void showMoreSettings(Runnable backTo, int focusRow) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        java.util.function.BiConsumer<String, Runnable> add = (label, act) -> {
            labels.add(label);
            actions.add(act);
        };
        // 返回本面板并落回刚点的那一行（从哪进回哪）
        java.util.function.IntFunction<Runnable> backRow =
                row -> () -> showMoreSettings(backTo, row);

        // —— 播放 ——
        int r0 = labels.size();
        add.accept("定时关闭  " + (sleepMinutes > 0 ? sleepMinutes + " 分钟" : "未开启"),
                () -> showSleepTimer(backRow.apply(r0)));
        loadSkip();
        add.accept("跳过片头片尾  " + (skipIntro > 0 || skipOutro > 0
                        ? skipIntro + "s / " + skipOutro + "s" : "未设置"),
                () -> showSkipPage(backRow.apply(r0 + 1)));
        add.accept("长按倍速  " + speedLabel(longPressSpeed()),
                () -> showLongPressSpeed(backRow.apply(r0 + 2)));
        add.accept("控件样式  " + (Prefs.integer("mobile_player_style", 0) == 1
                        ? "影院" : "经典"),
                () -> showControlStyle(backRow.apply(r0 + 3)));
        add.accept("倍速选择  " + speedLabel(speed),
                () -> showSpeed(dock[11], backRow.apply(r0 + 4)));
        add.accept("画质选择  " + qualityLabel(),
                () -> showQuality(backRow.apply(r0 + 5)));
        add.accept("画面比例  " + scaleName(scaleMode()),
                () -> showScale(backRow.apply(r0 + 6)));

        // —— 弹幕 ——
        int d0 = labels.size();
        add.accept("弹幕  " + onOff(danmakuWantedOn()), () -> {
            toggleDanmaku();
            showMoreSettings(backTo, d0);
        });
        // 重载弹幕已挪到底栏弹幕点开的浮胶囊里（Koh 定版预览），设置组不再放
        add.accept("弹幕设置", () -> showDanmakuSettings(backRow.apply(d0 + 1)));

        // —— 屏显只留迷你进度条 ——
        int o0 = labels.size();
        add.accept("迷你进度条  " + bottomProgressLabel(bottomProgressMode()),
                () -> showBottomProgress(backRow.apply(o0)));

        // —— 音视频 ——
        int a0 = labels.size();
        add.accept("播放与解码", () -> showDecodeMenu(backRow.apply(a0)));
        add.accept("音轨  " + audioTrackCount + " 条",
                () -> showAudioTracks(dock[11], backRow.apply(a0 + 1)));
        add.accept("字幕  " + (subtitleOn ? "已开启" : "关闭")
                        + (externalSubs.isEmpty() ? "" : " · 外挂" + externalSubs.size() + "条"),
                () -> showSubtitles(dock[11], backRow.apply(a0 + 2)));
        add.accept("字幕设置  字号、时间轴",
                () -> showSubtitleSettings(backRow.apply(a0 + 3)));

        // —— 信息 ——
        int i0 = labels.size();
        add.accept("重载视频", () -> {
            if (episodeIndex >= 0) playEpisode(episodeIndex, true);
            else Toast.makeText(this, "还没开始播放", Toast.LENGTH_SHORT).show();
        });

        // 数值行左右直接调（确认键仍开子面板/循环，左右不进子面板）
        java.util.Map<Integer, java.util.function.IntFunction<String>> adj =
                new java.util.HashMap<>();
        adj.put(r0, dir -> { // 定时关闭 0/15/30/45/60
            int[] mins = {0, 15, 30, 45, 60};
            int at = 0;
            for (int i = 0; i < mins.length; i++) if (mins[i] == sleepMinutes) at = i;
            at = Math.max(0, Math.min(mins.length - 1, at + dir));
            main.removeCallbacks(sleepPause);
            sleepMinutes = mins[at];
            if (sleepMinutes > 0) main.postDelayed(sleepPause, sleepMinutes * 60_000L);
            return "定时关闭  " + (sleepMinutes > 0 ? sleepMinutes + " 分钟" : "未开启");
        });
        adj.put(r0 + 2, dir -> { // 长按倍速 2/3/4
            float[] vals = {2f, 3f, 4f};
            int at = 1;
            for (int i = 0; i < vals.length; i++) if (vals[i] == longPressSpeed()) at = i;
            at = Math.max(0, Math.min(vals.length - 1, at + dir));
            Hawk.put("mobile_long_press_speed", vals[at]);
            return "长按倍速  " + speedLabel(vals[at]);
        });
        adj.put(r0 + 4, dir -> { // 倍速
            float[] speeds = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f};
            int at = 2;
            for (int i = 0; i < speeds.length; i++) if (speeds[i] == speed) at = i;
            at = Math.max(0, Math.min(speeds.length - 1, at + dir));
            speed = speeds[at];
            Hawk.put(HawkConfig.PLAY_SPEED, speed);
            if (player != null) player.setPlaybackSpeed(speed);
            syncDock();
            return "倍速选择  " + speedLabel(speed);
        });
        showPanel(dock[11], labels, -1, idx -> actions.get(idx).run(), backTo, focusRow, adj);
    }

    private void showSkipPage(Runnable backTo) {
        int[] vals = {0, 15, 30, 60, 90};
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        for (int v : vals) {
            labels.add("片头 " + (v == 0 ? "无" : v + "s") + (skipIntro == v ? "  ●" : ""));
            actions.add(() -> { setSkip(v, skipOutro); showSkipPage(backTo); });
        }
        int cur = player == null ? 0 : (int) (player.getCurrentPosition() / 1000);
        labels.add("片头 当前 " + cur + "s");
        actions.add(() -> { setSkip(cur, skipOutro); showSkipPage(backTo); });
        for (int v : vals) {
            labels.add("片尾 " + (v == 0 ? "无" : v + "s") + (skipOutro == v ? "  ●" : ""));
            actions.add(() -> {
                // 照 A 设置页保存：只 setSkip，outroStopped 按当前位置判，
                // 本次播放进片尾区照样自动跳（旧版强制 true，本集永不跳）
                setSkip(skipIntro, v);
                showSkipPage(backTo);
            });
        }
        showPanel(dock[11], labels, -1, idx -> actions.get(idx).run(), backTo);
    }

    private void showControlStyle(Runnable backTo) {
        List<String> labels = new ArrayList<>();
        labels.add("经典");
        labels.add("影院");
        int sel = Prefs.integer("mobile_player_style", 0) == 1 ? 1 : 0;
        showPanel(dock[11], labels, sel, idx -> {
            Hawk.put("mobile_player_style", idx);
            applyControlStyle();
            Toast.makeText(this, "控件样式：" + labels.get(idx) + "，即时生效",
                    Toast.LENGTH_SHORT).show();
        }, backTo);
    }

    private void showDecodeMenu(Runnable backTo) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        labels.add("渲染方式  " + (renderMode() == 0 ? "TextureView" : "SurfaceView"));
        actions.add(() -> showRender(() -> showDecodeMenu(backTo)));
        labels.add("视频解码  " + decodeName(videoDecodeMode()));
        actions.add(() -> showDecode(true, () -> showDecodeMenu(backTo)));
        labels.add("音频解码  " + decodeName(audioDecodeMode()));
        actions.add(() -> showDecode(false, () -> showDecodeMenu(backTo)));
        labels.add("Dolby Vision  " + (dvMode() == 2 ? "兼容输出" : "自动检测"));
        actions.add(() -> showDv(() -> showDecodeMenu(backTo)));
        showPanel(dock[11], labels, -1, idx -> actions.get(idx).run(), backTo);
    }

    private void showDanmakuSettings(Runnable backTo) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        java.util.function.BiConsumer<String, Runnable> add = (label, act) -> {
            labels.add(label);
            actions.add(act);
        };
        add.accept("行数  " + DanmuHelper.getMaxLine(), () -> {
            int next = DanmuHelper.getMaxLine() >= 5 ? 2 : DanmuHelper.getMaxLine() + 1;
            DanmuHelper.setMaxLine(next);
            if (danmaku != null) danmaku.refreshParams();
            showDanmakuSettings(backTo);
        });
        add.accept("字号  " + String.format(Locale.ROOT, "%.1f", DanmuHelper.getSizeScale()),
                () -> {
                    float[] steps = {0.6f, 0.8f, 1f, 1.2f, 1.5f, 1.8f};
                    float next = steps[0];
                    for (float v : steps) if (v > DanmuHelper.getSizeScale() + 0.01f) { next = v; break; }
                    DanmuHelper.setSizeScale(next);
                    if (danmaku != null) danmaku.refreshParams();
                    showDanmakuSettings(backTo);
                });
        add.accept("速度  " + String.format(Locale.ROOT, "%.1f", DanmuHelper.getSpeed()),
                () -> {
                    float next = DanmuHelper.getSpeed() >= 3f ? 0.5f
                            : DanmuHelper.getSpeed() + 0.5f;
                    DanmuHelper.setSpeed(next);
                    if (danmaku != null) danmaku.refreshParams();
                    showDanmakuSettings(backTo);
                });
        add.accept("不透明度  " + Math.round(DanmuHelper.getAlpha() * 100) + "%", () -> {
            float next = DanmuHelper.getAlpha() >= 1f ? 0.3f
                    : Math.min(1f, DanmuHelper.getAlpha() + 0.1f);
            DanmuHelper.setAlpha(next);
            if (danmaku != null) danmaku.refreshParams();
            showDanmakuSettings(backTo);
        });
        add.accept("描边宽度  " + DanmuHelper.getStroke(), () -> {
            DanmuHelper.setStroke(DanmuHelper.getStroke() >= 8 ? 0
                    : DanmuHelper.getStroke() + 1);
            if (danmaku != null) danmaku.refreshParams();
            showDanmakuSettings(backTo);
        });
        add.accept("随机彩色  " + onOff(DanmuHelper.useRandomColor()), () -> {
            DanmuHelper.setRandomColor(!DanmuHelper.useRandomColor());
            if (danmaku != null) danmaku.refreshParams();
            showDanmakuSettings(backTo);
        });
        add.accept("渐变彩色  " + onOff(DanmuHelper.useGradientColor()), () -> {
            DanmuHelper.setGradientColor(!DanmuHelper.useGradientColor());
            if (danmaku != null) danmaku.refreshParams();
            showDanmakuSettings(backTo);
        });
        add.accept("粗体  " + onOff(DanmuHelper.isBold()), () -> {
            DanmuHelper.setBold(!DanmuHelper.isBold());
            if (danmaku != null) danmaku.refreshParams();
            showDanmakuSettings(backTo);
        });
        add.accept("外观细调（字体/配色）在设置·弹幕外观", () ->
                Toast.makeText(this, "字体、配色在 设置 → 弹幕外观 里改",
                        Toast.LENGTH_LONG).show());
        java.util.Map<Integer, java.util.function.IntFunction<String>> adj =
                new java.util.HashMap<>();
        adj.put(0, dir -> {
            int next = Math.max(2, Math.min(5, DanmuHelper.getMaxLine() + dir));
            DanmuHelper.setMaxLine(next);
            if (danmaku != null) danmaku.refreshParams();
            return "行数  " + next;
        });
        adj.put(1, dir -> {
            float[] steps = {0.6f, 0.8f, 1f, 1.2f, 1.5f, 1.8f};
            int at = 1;
            for (int i = 0; i < steps.length; i++)
                if (Math.abs(steps[i] - DanmuHelper.getSizeScale()) < 0.01f) at = i;
            at = Math.max(0, Math.min(steps.length - 1, at + dir));
            DanmuHelper.setSizeScale(steps[at]);
            if (danmaku != null) danmaku.refreshParams();
            return "字号  " + String.format(Locale.ROOT, "%.1f", steps[at]);
        });
        adj.put(2, dir -> {
            float next = Math.max(0.5f, Math.min(3f, DanmuHelper.getSpeed() + dir * 0.5f));
            DanmuHelper.setSpeed(next);
            if (danmaku != null) danmaku.refreshParams();
            return "速度  " + String.format(Locale.ROOT, "%.1f", next);
        });
        adj.put(3, dir -> {
            float next = Math.max(0.3f, Math.min(1f, DanmuHelper.getAlpha() + dir * 0.1f));
            DanmuHelper.setAlpha(next);
            if (danmaku != null) danmaku.refreshParams();
            return "不透明度  " + Math.round(next * 100) + "%";
        });
        adj.put(4, dir -> {
            int next = Math.max(0, Math.min(8, DanmuHelper.getStroke() + dir));
            DanmuHelper.setStroke(next);
            if (danmaku != null) danmaku.refreshParams();
            return "描边宽度  " + next;
        });
        showPanel(dock[11], labels, -1, idx -> actions.get(idx).run(), backTo, -1, adj);
    }

    private void showSubtitleSettings(Runnable backTo) {
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        java.util.function.BiConsumer<String, Runnable> add = (label, act) -> {
            labels.add(label);
            actions.add(act);
        };
        int size = Math.max(12, Math.min(72, Prefs.integer("mobile_sub_text_size", 24)));
        add.accept("字幕字号  " + size, () -> {
            int next = size >= 48 ? 16 : size + 4;
            Hawk.put("mobile_sub_text_size", next);
            applySubtitleStyle();
            showSubtitleSettings(backTo);
        });
        int offset = Math.max(0, Math.min(60,
                Prefs.integer("mobile_sub_offset_percent", 0)));
        add.accept("字幕上移  " + offset + "%", () -> {
            Hawk.put("mobile_sub_offset_percent", offset >= 60 ? 0 : offset + 10);
            applySubtitleStyle();
            showSubtitleSettings(backTo);
        });
        // 只提供真能生效的延后（提前需内核改时间轴，做不到就不摆假选项）
        if (subtitleDelayMs < 0) subtitleDelayMs = 0;
        long[] shifts = {500, 1000};
        for (long sh : shifts) {
            add.accept("字幕延后 +" + (sh / 1000f) + "s（当前 "
                    + (subtitleDelayMs / 1000f) + "s）", () -> {
                subtitleDelayMs = Math.min(10_000L, subtitleDelayMs + sh);
                Toast.makeText(this, "字幕延后 " + subtitleDelayMs + "ms",
                        Toast.LENGTH_SHORT).show();
                showSubtitleSettings(backTo);
            });
        }
        add.accept("字幕延后归零（当前 " + (subtitleDelayMs / 1000f) + "s）", () -> {
            subtitleDelayMs = 0;
            cancelPendingSubtitle();
            Toast.makeText(this, "字幕延后已归零", Toast.LENGTH_SHORT).show();
            showSubtitleSettings(backTo);
        });
        java.util.Map<Integer, java.util.function.IntFunction<String>> adj =
                new java.util.HashMap<>();
        adj.put(0, dir -> {
            int cur = Math.max(12, Math.min(72,
                    Prefs.integer("mobile_sub_text_size", 24)));
            int next = Math.max(16, Math.min(48, cur + dir * 4));
            Hawk.put("mobile_sub_text_size", next);
            applySubtitleStyle();
            return "字幕字号  " + next;
        });
        adj.put(1, dir -> {
            int cur = Math.max(0, Math.min(60,
                    Prefs.integer("mobile_sub_offset_percent", 0)));
            int next = Math.max(0, Math.min(60, cur + dir * 10));
            Hawk.put("mobile_sub_offset_percent", next);
            applySubtitleStyle();
            return "字幕上移  " + next + "%";
        });
        showPanel(dock[11], labels, -1, idx -> actions.get(idx).run(), backTo, -1, adj);
    }

    private String qualityLabel() {
        if (qualityOptions.size() > 1)
            return qualityOptions.get(Math.min(qualityIndex, qualityOptions.size() - 1))[0]
                    + "（" + qualityOptions.size() + "档）";
        int v = 0;
        if (player != null) for (Tracks.Group g : player.getCurrentTracks().getGroups())
            if (g.getType() == C.TRACK_TYPE_VIDEO) v += g.length;
        return v > 1 ? "自动（" + v + "档视轨）" : "单档";
    }

    /** 画质真切：成对数组多档直接换址续播；HLS 多视轨走 Media3 轨道覆盖；线路在详情页播放源切。 */
    private void showQuality(Runnable backTo) {
        if (qualityOptions.size() > 1) {
            List<String> labels = new ArrayList<>();
            for (String[] q : qualityOptions) labels.add(q[0]);
            showPanel(dock[11], labels, qualityIndex, idx -> {
                if (idx == qualityIndex) return;
                qualityIndex = idx;
                preferredQualityName = qualityOptions.get(idx)[0];
                startupSince = System.currentTimeMillis();
                resumePos = player == null ? 0 : player.getCurrentPosition();
                resumeForEpisode = episodeIndex;
                Movie.Video.UrlBean.UrlInfo.InfoBean ep =
                        episodeIndex >= 0 && episodeIndex < episodes().size()
                                ? episodes().get(episodeIndex) : null;
                if (ep != null) startPlayback(qualityOptions.get(idx)[1],
                        idx < qualityOptionHeaders.size()
                                && qualityOptionHeaders.get(idx) != null
                                && !qualityOptionHeaders.get(idx).isEmpty()
                                ? qualityOptionHeaders.get(idx) : currentPlayHeaders, ep);
                Toast.makeText(this, "画质：" + qualityOptions.get(idx)[0],
                        Toast.LENGTH_SHORT).show();
            }, backTo);
            return;
        }
        List<String> labels = new ArrayList<>();
        List<Integer> trackIdx = new ArrayList<>();
        List<Tracks.Group> groups = trackGroups(C.TRACK_TYPE_VIDEO, trackIdx, labels);
        if (groups.size() <= 1) {
            Toast.makeText(this, "当前片源只有一档画质；多线路在详情页「播放源」切换",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        List<String> rows = new ArrayList<>();
        rows.add("自动（跟随网络）");
        for (int i = 0; i < groups.size(); i++) {
            androidx.media3.common.Format f = groups.get(i).getTrackFormat(trackIdx.get(i));
            StringBuilder sb = new StringBuilder();
            if (f.height > 0) sb.append(f.height).append("p");
            if (f.width > 0) sb.append(" ").append(f.width).append("×").append(f.height);
            if (f.bitrate > 0) sb.append(" ").append(f.bitrate / 1000).append("kbps");
            rows.add(sb.length() == 0 ? labels.get(i) : sb.toString());
        }
        int sel = 0;
        for (int i = 0; i < groups.size(); i++)
            if (groups.get(i).isTrackSelected(trackIdx.get(i))) sel = i + 1;
        showPanel(dock[11], rows, sel, idx -> {
            DefaultTrackSelector.Parameters.Builder b = trackSelector.buildUponParameters();
            if (idx == 0) b.clearOverridesOfType(C.TRACK_TYPE_VIDEO);
            else b.setOverrideForType(new TrackSelectionOverride(
                    groups.get(idx - 1).getMediaTrackGroup(), trackIdx.get(idx - 1)));
            trackSelector.setParameters(b);
            Toast.makeText(this, "画质：" + rows.get(idx), Toast.LENGTH_SHORT).show();
        }, backTo);
    }

    private float longPressSpeed() {
        Float v = Hawk.get("mobile_long_press_speed", 3f);
        return v == null ? 3f : Math.max(1.25f, Math.min(4f, v));
    }

    private void showLongPressSpeed(Runnable backTo) {
        float[] vals = {2f, 3f, 4f};
        List<String> labels = new ArrayList<>();
        int sel = -1;
        for (int i = 0; i < vals.length; i++) {
            labels.add(speedLabel(vals[i]));
            if (vals[i] == longPressSpeed()) sel = i;
        }
        showPanel(dock[11], labels, sel, idx -> {
            Hawk.put("mobile_long_press_speed", vals[idx]);
            Toast.makeText(this, "长按倍速 " + speedLabel(vals[idx])
                    + "：全屏藏栏时长按确认键加速，松开恢复", Toast.LENGTH_SHORT).show();
        }, backTo);
    }

    private int scaleMode() {
        Integer v = Hawk.get(HawkConfig.PLAY_SCALE, 0);
        return v == null ? 0 : Math.max(0, Math.min(5, v));
    }

    private String scaleName(int m) {
        return new String[]{"默认", "16:9", "4:3", "填充", "原始", "裁剪"}[m];
    }

    private void showScale(Runnable backTo) {
        List<String> labels = new ArrayList<>();
        for (int i = 0; i <= 5; i++) labels.add(scaleName(i));
        showPanel(dock[11], labels, scaleMode(), idx -> {
            Hawk.put(HawkConfig.PLAY_SCALE, idx);
            applySurfaceAspect();
            Toast.makeText(this, "画面比例：" + scaleName(idx), Toast.LENGTH_SHORT).show();
        }, backTo);
    }

    private int bottomProgressMode() {
        if (bottomProgressModeCache < 0) {
            Integer v = Hawk.get("mobile_btm_progress", 0);
            bottomProgressModeCache = v == null ? 0 : Math.max(0, Math.min(2, v));
        }
        return bottomProgressModeCache;
    }

    private String bottomProgressLabel(int m) {
        return m == 1 ? "仅全屏时隐藏" : m == 2 ? "总是隐藏" : "总是显示";
    }

    private void showBottomProgress(Runnable backTo) {
        List<String> labels = new ArrayList<>();
        for (int i = 0; i <= 2; i++) labels.add(bottomProgressLabel(i));
        showPanel(dock[11], labels, bottomProgressMode(), idx -> {
            Hawk.put("mobile_btm_progress", idx);
            bottomProgressModeCache = idx;
            if (player != null) updateMiniProgress(
                    player.getCurrentPosition(), player.getDuration());
            Toast.makeText(this, "迷你进度条：" + bottomProgressLabel(idx),
                    Toast.LENGTH_SHORT).show();
        }, backTo);
    }

    /** 三档真读（照 A showPlayerMiniProgress）：0 总是显示 1 仅全屏时隐藏 2 总是隐藏。 */
    private void updateMiniProgress(long pos, long dur) {
        if (miniProgress == null) return;
        int mode = bottomProgressMode();
        boolean show = !controlsVisible && dur > 0
                && (mode == 0 || (mode == 1 && !fullscreen));
        miniProgress.pos = pos;
        miniProgress.dur = dur;
        miniProgress.buffered = player == null ? 0 : player.getBufferedPosition();
        miniProgress.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) miniProgress.invalidate();
    }

    private int renderMode() {
        Integer v = Hawk.get(HawkConfig.PLAY_RENDER, 1);
        return v != null && v == 0 ? 0 : 1;
    }

    private View makeRenderView() {
        return renderMode() == 0 ? new TextureView(this) : new SurfaceView(this);
    }

    private void bindRenderView() {
        if (player == null || surface == null) return;
        if (surface instanceof TextureView) player.setVideoTextureView((TextureView) surface);
        else if (surface instanceof SurfaceView) player.setVideoSurfaceView((SurfaceView) surface);
    }

    private void showRender(Runnable backTo) {
        List<String> labels = new ArrayList<>();
        labels.add("TextureView");
        labels.add("SurfaceView");
        showPanel(dock[11], labels, renderMode(), idx -> {
            Hawk.put(HawkConfig.PLAY_RENDER, idx);
            // 现场换渲染视图不重建播放器：新视图插回原位，旧视图摘掉
            View old = surface;
            View fresh = makeRenderView();
            int at = playerFrame.indexOfChild(old);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) old.getLayoutParams();
            playerFrame.removeView(old);
            surface = fresh;
            playerFrame.addView(fresh, Math.max(0, at), lp);
            bindRenderView();
            applySurfaceAspect();
            Toast.makeText(this, "渲染方式：" + labels.get(idx), Toast.LENGTH_SHORT).show();
        }, backTo);
    }

    private int videoDecodeMode() {
        Integer v = Hawk.get("mobile_exo_video_decode", 0);
        return v == null ? 0 : Math.max(0, Math.min(2, v));
    }

    private int audioDecodeMode() {
        Integer v = Hawk.get("mobile_exo_audio_decode",
                Prefs.bool(HawkConfig.EXO_FFMPEG_AUDIO, false) ? 2 : 0);
        return v == null ? 0 : Math.max(0, Math.min(2, v));
    }

    private String decodeName(int m) {
        return m == 1 ? "系统解码" : m == 2 ? "FFmpeg 软解" : "自动";
    }

    private void showDecode(boolean video, Runnable backTo) {
        List<String> labels = new ArrayList<>();
        for (int i = 0; i <= 2; i++) labels.add(decodeName(i));
        showPanel(dock[11], labels, video ? videoDecodeMode() : audioDecodeMode(), idx -> {
            Hawk.put(video ? "mobile_exo_video_decode" : "mobile_exo_audio_decode", idx);
            if (!video) Hawk.put(HawkConfig.EXO_FFMPEG_AUDIO, idx == 2);
            if (trackSelector instanceof MobileDecodeTrackSelector)
                ((MobileDecodeTrackSelector) trackSelector)
                        .setDecodeModes(audioDecodeMode(), videoDecodeMode());
            Toast.makeText(this, (video ? "视频" : "音频") + "解码：" + decodeName(idx),
                    Toast.LENGTH_SHORT).show();
        }, backTo);
    }

    private int dvMode() {
        Integer v = Hawk.get("mobile_exo_dv_output", 0);
        return v != null && v == 2 ? 2 : 0;
    }

    private void showDv(Runnable backTo) {
        List<String> labels = new ArrayList<>();
        labels.add("自动检测");
        labels.add("兼容输出");
        showPanel(dock[11], labels, dvMode() == 2 ? 1 : 0, idx -> {
            Hawk.put("mobile_exo_dv_output", idx == 1 ? 2 : 0);
            Toast.makeText(this, "Dolby Vision：" + labels.get(idx)
                    + "，下次进入详情页生效（渲染器建播放器时定）",
                    Toast.LENGTH_LONG).show();
        }, backTo);
    }

    private void showSleepTimer(Runnable backTo) {
        int[] mins = {0, 15, 30, 45, 60};
        List<String> labels = new ArrayList<>();
        labels.add("取消");
        for (int i = 1; i < mins.length; i++) labels.add(mins[i] + " 分钟");
        int sel = 0;
        for (int i = 0; i < mins.length; i++) if (mins[i] == sleepMinutes) sel = i;
        showPanel(dock[11], labels, sel, idx -> {
            main.removeCallbacks(sleepPause);
            sleepMinutes = mins[idx];
            if (mins[idx] > 0) {
                main.postDelayed(sleepPause, mins[idx] * 60_000L);
                Toast.makeText(this, mins[idx] + " 分钟后暂停", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "定时关闭已取消", Toast.LENGTH_SHORT).show();
            }
        }, backTo);
    }

    // ------------------------------------------------ 全屏选集网格面板
    // 照预览定版：右侧深色半透面板（约62%不透明深蓝黑，画面 faint 透出），
    // 面板拉长（格子加高），下边挨着进度条（进度条本身不动），
    // 顶部「选集 / 共N集」+ 分段胶囊（每段20集，当前段强调色），下面4列网格，
    // 每格只显集数+大小（长文件名不进格），当前集圆点定位，打开落当前集。
    private void buildEpisodePanel(FrameLayout chrome) {
        epPanel = new LinearLayout(this);
        epPanel.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(158, 10, 14, 20)); // 深色半透约62%，底下画面 faint 透出
        bg.setCornerRadius(Ui.dp(this, 18));
        bg.setStroke(Ui.dp(this, 1), Color.argb(110, 255, 255, 255));
        epPanel.setBackground(bg);
        epPanel.setPadding(Ui.dp(this, 19), Ui.dp(this, 16),
                Ui.dp(this, 19), Ui.dp(this, 14));
        epPanel.setVisibility(View.GONE);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = Ui.text(this, "选集", 17, Color.WHITE);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        head.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        epPanelCount = Ui.text(this, "", 13, Color.argb(200, 255, 255, 255));
        head.addView(epPanelCount);
        epPanel.addView(head);

        epSegRow = new LinearLayout(this);
        epSegRow.setOrientation(LinearLayout.HORIZONTAL);
        epSegScroll = new android.widget.HorizontalScrollView(this);
        epSegScroll.setHorizontalScrollBarEnabled(false);
        epSegScroll.setFocusable(false);
        epSegScroll.addView(epSegRow);
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 36));
        segLp.topMargin = Ui.dp(this, 8);
        epPanel.addView(epSegScroll, segLp);

        epGridBox = new LinearLayout(this);
        epGridBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gridLp.topMargin = Ui.dp(this, 16);
        epPanel.addView(epGridBox, gridLp);

        TextView hint = Ui.text(this, "上键到分段 · 左右换段 · 返回回「选集」",
                12, Color.argb(190, 255, 255, 255));
        hint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = Ui.dp(this, 10);
        epPanel.addView(hint, hintLp);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Ui.dp(this, 444), ViewGroup.LayoutParams.WRAP_CONTENT);
        // 下边挨着进度条：底部栏底边距24+胶囊40+间距6+进度条14=84，
        // 面板底再留6dp贴在进度条上方；进度条本身不改。
        lp.gravity = Gravity.BOTTOM | Gravity.END;
        lp.setMargins(0, 0, Ui.dp(this, 32), Ui.dp(this, 90));
        chrome.addView(epPanel, lp);
    }

    private void showEpisodesPanel() {
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = episodes();
        if (eps.isEmpty()) {
            Toast.makeText(this, "还没有选集数据", Toast.LENGTH_SHORT).show();
            return;
        }
        if (epPanel == null) return;
        panelScroll.setVisibility(View.GONE);
        panelReturn = null;
        panelAdjusters = null;
        panelOpener = dock[4];
        int cur = episodeIndex >= 0 && episodeIndex < eps.size() ? episodeIndex : 0;
        epSegIndex = cur / EP_SEG_SIZE;
        epLastCol = (cur % EP_SEG_SIZE) % EP_COLS;
        epPanelCount.setText("共" + eps.size() + "集");
        buildEpSegments(eps.size());
        buildEpCells(eps);
        epPanel.setVisibility(View.VISIBLE);
        main.removeCallbacks(hideControls); // 面板开着不自动隐藏
        int pos = cur - epSegIndex * EP_SEG_SIZE;
        if (pos >= 0 && pos < epCellViews.size())
            epCellViews.get(pos).requestFocus(); // 打开定位当前集
    }

    private void buildEpSegments(int total) {
        epSegRow.removeAllViews();
        epSegBtns.clear();
        int segs = (total + EP_SEG_SIZE - 1) / EP_SEG_SIZE;
        epSegScroll.setVisibility(segs > 1 ? View.VISIBLE : View.GONE);
        for (int i = 0; i < segs; i++) {
            final int seg = i;
            // 分段标签用真集号，解析不出退序号
            int fromIdx = i * EP_SEG_SIZE;
            int toIdx = Math.min(total, (i + 1) * EP_SEG_SIZE) - 1;
            int from = fromIdx < episodes().size()
                    ? parseEpisodeNum(episodes().get(fromIdx).name) : -1;
            if (from <= 0) from = fromIdx + 1;
            int to = toIdx >= 0 && toIdx < episodes().size()
                    ? parseEpisodeNum(episodes().get(toIdx).name) : -1;
            if (to <= 0) to = toIdx + 1;
            Button b = new Button(this);
            b.setText(from + "–" + to);
            b.setAllCaps(false);
            b.setTextSize(Ui.sp(this, 13));
            b.setGravity(Gravity.CENTER);
            b.setIncludeFontPadding(false);
            b.setMinWidth(0); b.setMinHeight(0);
            b.setMinimumWidth(0); b.setMinimumHeight(0);
            b.setPadding(0, 0, 0, 0);
            b.setStateListAnimator(null);
            b.setElevation(0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 58), Ui.dp(this, 36));
            if (i > 0) lp.leftMargin = Ui.dp(this, 6);
            epSegRow.addView(b, lp);
            epSegBtns.add(b);
            b.setOnClickListener(v -> {
                switchEpSegment(seg);
                focusEpCell(episodeIndex / EP_SEG_SIZE == seg
                        ? episodeIndex - seg * EP_SEG_SIZE : 0);
            });
            b.setOnFocusChangeListener((v, has) -> refreshEpSegStyles());
        }
        refreshEpSegStyles();
    }

    private void refreshEpSegStyles() {
        for (int i = 0; i < epSegBtns.size(); i++) {
            Button b = epSegBtns.get(i);
            boolean focused = b.isFocused();
            boolean selected = i == epSegIndex;
            GradientDrawable d = new GradientDrawable();
            d.setCornerRadius(Ui.dp(this, 999));
            if (focused) {
                d.setColor(Ui.focusColor());
                b.setTextColor(Color.BLACK);
            } else if (selected) {
                d.setColor(Ui.PINK);
                b.setTextColor(Color.WHITE);
            } else {
                d.setColor(Color.argb(205, Color.red(Ui.PANEL),
                        Color.green(Ui.PANEL), Color.blue(Ui.PANEL)));
                d.setStroke(Ui.dp(this, 1), Color.argb(90, 255, 255, 255));
                b.setTextColor(Color.WHITE);
            }
            b.setBackground(d);
        }
    }

    private void switchEpSegment(int seg) {
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = episodes();
        int segs = (eps.size() + EP_SEG_SIZE - 1) / EP_SEG_SIZE;
        if (seg < 0 || seg >= segs || seg == epSegIndex && !epCellViews.isEmpty()) {
            if (seg == epSegIndex) refreshEpSegStyles();
            return;
        }
        epSegIndex = seg;
        buildEpCells(eps);
        refreshEpSegStyles();
    }

    private void buildEpCells(List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps) {
        epGridBox.removeAllViews();
        epCellViews.clear();
        int from = epSegIndex * EP_SEG_SIZE;
        int count = Math.min(EP_SEG_SIZE, eps.size() - from);
        int rows = Math.min(EP_SEG_SIZE / EP_COLS,
                (Math.min(EP_SEG_SIZE, eps.size()) + EP_COLS - 1) / EP_COLS);
        for (int r = 0; r < rows; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 67));
            if (r > 0) rowLp.topMargin = Ui.dp(this, 13);
            epGridBox.addView(row, rowLp);
            for (int c = 0; c < EP_COLS; c++) {
                int pos = r * EP_COLS + c;
                LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) cellLp.leftMargin = Ui.dp(this, 12);
                if (pos >= count) { // 不满行留空位保网格对齐，不放假格
                    row.addView(new View(this), cellLp);
                    continue;
                }
                int real = from + pos;
                View cell = makeEpCell(eps.get(real), real);
                row.addView(cell, cellLp);
                epCellViews.add(cell);
            }
        }
    }

    private View makeEpCell(Movie.Video.UrlBean.UrlInfo.InfoBean ep, int real) {
        boolean current = real == episodeIndex;
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER);
        cell.setFocusable(true);
        cell.setClickable(true);
        cell.setStateListAnimator(null);
        cell.setElevation(0);
        String name = ep == null ? null : ep.name;
        TextView t1 = Ui.text(this, (current ? "● " : "") + epCellTitle(name, real),
                15, Color.WHITE);
        t1.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        t1.setGravity(Gravity.CENTER);
        t1.setSingleLine(true);
        String sub = epCellSub(name);
        TextView t2 = Ui.text(this, sub, 12, Ui.MUTED);
        t2.setGravity(Gravity.CENTER);
        t2.setSingleLine(true);
        cell.addView(t1);
        if (!sub.isEmpty()) cell.addView(t2);
        Runnable style = () -> {
            boolean focused = cell.isFocused();
            GradientDrawable d = new GradientDrawable();
            d.setCornerRadius(Ui.dp(this, 10));
            if (focused) {
                d.setColor(Ui.focusColor());
                t1.setTextColor(Color.BLACK);
                t2.setTextColor(Ui.faintColor());
            } else {
                d.setColor(Color.argb(205, Color.red(Ui.PANEL),
                        Color.green(Ui.PANEL), Color.blue(Ui.PANEL)));
                d.setStroke(Ui.dp(this, current ? 2 : 1),
                        current ? Ui.PINK : Color.argb(90, 255, 255, 255));
                t1.setTextColor(current ? Ui.PINK : Color.WHITE);
                t2.setTextColor(Ui.MUTED);
            }
            cell.setBackground(d);
        };
        style.run();
        cell.setOnFocusChangeListener((v, has) -> style.run());
        cell.setOnClickListener(v -> {
            closePanel();
            playEpisode(real);
        });
        return cell;
    }

    private static final java.util.regex.Pattern EP_SIZE_PAT =
            java.util.regex.Pattern.compile(
                    "(?i)([0-9]+(?:\\.[0-9]+)?)\\s*(GB|MB|KB)\\b");
    private static final java.util.regex.Pattern EP_QUALITY_PAT =
            java.util.regex.Pattern.compile("(?i)(2160p|1080p|720p|480p|4K)");

    /** 格标题只显集数：统一走 EpisodeNumbers（自定义规则+预制，
     *  720/1080 真集号不被当分辨率排除），其余按顺序号，长文件名不进格。 */
    private String epCellTitle(String name, int real) {
        if (name != null) {
            int n = parseEpisodeNum(name);
            if (n > 0) return "第" + n + "集";
            String t = name.trim();
            // 短集名（如「上集」「花絮」）原样显，长文件名绝不进格
            if (t.length() <= 6 && !t.contains(".") && !t.contains("["))
                return t;
        }
        return "第" + (real + 1) + "集";
    }

    /** 格副行只显大小（654MB / 1.23GB），没大小显画质档，都没有就空。 */
    private String epCellSub(String name) {
        if (name == null) return "";
        java.util.regex.Matcher m = EP_SIZE_PAT.matcher(name);
        if (m.find()) {
            float v = parseFloatSafe(m.group(1), -1f);
            String unit = m.group(2).toUpperCase(Locale.ROOT);
            if (v > 0) {
                if ("GB".equals(unit))
                    return String.format(Locale.ROOT, "%.2fGB", v);
                return Math.round(v) + unit;
            }
        }
        java.util.regex.Matcher q = EP_QUALITY_PAT.matcher(name);
        if (q.find()) return q.group(1).toLowerCase(Locale.ROOT).replace("4k", "4K");
        return "";
    }

    private float parseFloatSafe(String s, float fallback) {
        try { return Float.parseFloat(s); } catch (Throwable e) { return fallback; }
    }

    private void focusEpCell(int pos) {
        if (epCellViews.isEmpty()) return;
        int p = Math.max(0, Math.min(pos, epCellViews.size() - 1));
        epLastCol = p % EP_COLS;
        epCellViews.get(p).requestFocus();
    }

    private void focusEpSegmentBtn() {
        if (epSegBtns.isEmpty()) return;
        int i = Math.max(0, Math.min(epSegIndex, epSegBtns.size() - 1));
        Button b = epSegBtns.get(i);
        b.requestFocus();
        epSegScroll.post(() -> epSegScroll.smoothScrollTo(
                Math.max(0, b.getLeft() - Ui.dp(this, 14)), 0));
    }

    /** 选集网格四向：格内严格同列/同行，行首左/行尾右跨段换段，
     *  首行上到分段行，分段行左右换段、下回网格，边缘停住不逃面板。 */
    private boolean onEpPanelKey(int code) {
        View f = getCurrentFocus();
        int segPos = epSegBtns.indexOf(f);
        if (segPos >= 0) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT && segPos > 0) {
                switchEpSegment(segPos - 1);
                epSegBtns.get(segPos - 1).requestFocus();
                scrollEpSegIntoView(segPos - 1);
            } else if (code == KeyEvent.KEYCODE_DPAD_RIGHT
                    && segPos < epSegBtns.size() - 1) {
                switchEpSegment(segPos + 1);
                epSegBtns.get(segPos + 1).requestFocus();
                scrollEpSegIntoView(segPos + 1);
            } else if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                focusEpCell(Math.min(epLastCol, epCellViews.size() - 1));
            }
            return true; // 上/边缘停原地
        }
        int pos = epCellViews.indexOf(f);
        if (pos < 0) { // 焦点不在面板内先收回当前集，不逃下层
            int cur = episodeIndex - epSegIndex * EP_SEG_SIZE;
            focusEpCell(cur >= 0 && cur < epCellViews.size() ? cur : 0);
            return true;
        }
        int col = pos % EP_COLS, row = pos / EP_COLS;
        int n = epCellViews.size();
        int lastRow = (n - 1) / EP_COLS;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (col > 0) focusEpCell(pos - 1);
                else if (epSegIndex > 0) { // 行首左跨到上一段同行尾列
                    switchEpSegment(epSegIndex - 1);
                    focusEpCell(Math.min(row * EP_COLS + EP_COLS - 1,
                            epCellViews.size() - 1));
                }
                break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (col < EP_COLS - 1 && pos + 1 < n) focusEpCell(pos + 1);
                else if (col == EP_COLS - 1
                        && epSegIndex < epSegBtns.size() - 1) { // 行尾右跨下一段同行首列
                    switchEpSegment(epSegIndex + 1);
                    focusEpCell(Math.min(row * EP_COLS, epCellViews.size() - 1));
                }
                break;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (row > 0) focusEpCell(pos - EP_COLS);
                else if (epSegBtns.size() > 1) { epLastCol = col; focusEpSegmentBtn(); }
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (pos + EP_COLS < n) focusEpCell(pos + EP_COLS);
                else if (row < lastRow) focusEpCell(n - 1); // 不满行落最近格
                break;
            default:
                return false;
        }
        return true;
    }

    private void scrollEpSegIntoView(int i) {
        if (i < 0 || i >= epSegBtns.size()) return;
        Button b = epSegBtns.get(i);
        epSegScroll.post(() -> epSegScroll.smoothScrollTo(
                Math.max(0, b.getLeft() - Ui.dp(this, 14)), 0));
    }

    private void showSpeed(View opener, Runnable backTo) {
        // Koh：全屏倍速不要竖列菜单，改单胶囊数值行——左右键调档，
        // 填充动画显示档位（照现有数值行 applyPanelFill，倍速量程
        // 0.5–3.0 已在 panelFillFraction 里），调完即时生效。
        float[] speeds = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f};
        List<String> labels = new ArrayList<>();
        labels.add("倍速  " + speedLabel(speed));
        java.util.Map<Integer, java.util.function.IntFunction<String>> adj =
                new java.util.HashMap<>();
        adj.put(0, dir -> {
            int at = 2;
            for (int i = 0; i < speeds.length; i++) if (speeds[i] == speed) at = i;
            at = Math.max(0, Math.min(speeds.length - 1, at + dir));
            speed = speeds[at];
            Hawk.put(HawkConfig.PLAY_SPEED, speed);
            if (player != null) player.setPlaybackSpeed(speed);
            syncDock();
            return "倍速  " + speedLabel(speed);
        });
        // 确认键只关面板（档位已在左右调时生效），返回回倍速钮/上一级
        showPanel(opener, labels, -1, idx -> {}, backTo, 0, adj);
    }

    private List<Tracks.Group> trackGroups(int type, List<Integer> idxOut, List<String> labels) {
        List<Tracks.Group> groups = new ArrayList<>();
        for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
            if (g.getType() != type) continue;
            for (int i = 0; i < g.length; i++) {
                androidx.media3.common.Format f = g.getTrackFormat(i);
                if (type == C.TRACK_TYPE_AUDIO) {
                    labels.add(audioTrackLabel(f));
                } else {
                    String lang = f.language;
                    String label = f.label;
                    labels.add(label != null ? label
                            : (lang != null ? lang : "轨道" + (labels.size() + 1)));
                }
                groups.add(g);
                idxOut.add(i);
            }
        }
        return groups;
    }

    /** 音轨菜单显语言+编码（如未标语言·AAC）：片源没标语言时
     *  language 是 und，不能原样甩给用户；编码从 codecs/sampleMimeType 认。 */
    private static String audioTrackLabel(androidx.media3.common.Format f) {
        String name = f.label == null ? "" : f.label.trim();
        if (name.isEmpty() || name.equalsIgnoreCase("und")) name = languageName(f.language);
        String codec = audioCodecName(f);
        return codec.isEmpty() ? name : name + "·" + codec;
    }

    private static String languageName(String lang) {
        if (lang == null) return "未标语言";
        String l = lang.trim().toLowerCase(java.util.Locale.ROOT);
        if (l.isEmpty() || l.equals("und") || l.equals("unknown")) return "未标语言";
        String base = l.split("[-_]")[0];
        switch (base) {
            case "zh": case "chi": case "zho": case "cmn": return "中文";
            case "yue": return "粤语";
            case "en": case "eng": return "英语";
            case "ja": case "jpn": return "日语";
            case "ko": case "kor": return "韩语";
            case "fr": case "fra": case "fre": return "法语";
            case "de": case "deu": case "ger": return "德语";
            case "es": case "spa": return "西班牙语";
            case "ru": case "rus": return "俄语";
            case "it": case "ita": return "意大利语";
            case "pt": case "por": return "葡萄牙语";
            case "hi": case "hin": return "印地语";
            case "th": case "tha": return "泰语";
            case "vi": case "vie": return "越南语";
            case "ar": case "ara": return "阿拉伯语";
            default: return lang.trim();
        }
    }

    private static String audioCodecName(androidx.media3.common.Format f) {
        String c = f.codecs == null ? "" : f.codecs.trim().toLowerCase(java.util.Locale.ROOT);
        String m = f.sampleMimeType == null ? ""
                : f.sampleMimeType.trim().toLowerCase(java.util.Locale.ROOT);
        if (c.startsWith("mp4a") || c.equals("aac") || m.contains("mp4a-latm")
                || m.equals("audio/aac")) return "AAC";
        if (c.startsWith("ec-3") || c.equals("eac3") || m.contains("eac3")) return "EAC3";
        if (c.startsWith("ac-3") || c.equals("ac3") || m.contains("ac3")) return "AC3";
        if (c.startsWith("dts") || m.contains("dts")) return "DTS";
        if (c.contains("truehd") || m.contains("true-hd")) return "TrueHD";
        if (c.startsWith("opus") || m.contains("opus")) return "Opus";
        if (c.startsWith("flac") || m.contains("flac")) return "FLAC";
        if (c.startsWith("alac") || m.contains("alac")) return "ALAC";
        if (c.startsWith("vorbis") || m.contains("vorbis")) return "Vorbis";
        if (c.startsWith("mp3") || c.startsWith(".mp3") || m.equals("audio/mpeg")) return "MP3";
        if (m.startsWith("audio/")) {
            String sub = m.substring("audio/".length());
            int dot = sub.lastIndexOf('.');
            if (dot >= 0) sub = sub.substring(dot + 1);
            if (!sub.isEmpty()) return sub.toUpperCase(java.util.Locale.ROOT);
        }
        return c.isEmpty() ? "" : c.split("\\.")[0].toUpperCase(java.util.Locale.ROOT);
    }

    private void showAudioTracks(View opener, Runnable backTo) {
        List<String> labels = new ArrayList<>();
        List<Integer> trackIdx = new ArrayList<>();
        List<Tracks.Group> groups = trackGroups(C.TRACK_TYPE_AUDIO, trackIdx, labels);
        if (labels.isEmpty()) {
            Toast.makeText(this, "当前片源没有可选音轨", Toast.LENGTH_SHORT).show();
            return;
        }
        int sel = -1;
        for (int i = 0; i < groups.size(); i++) {
            if (groups.get(i).isTrackSelected(trackIdx.get(i))) sel = i;
        }
        showPanel(opener, labels, sel, idx -> {
            trackSelector.setParameters(trackSelector.buildUponParameters()
                    .setOverrideForType(new TrackSelectionOverride(
                            groups.get(idx).getMediaTrackGroup(), trackIdx.get(idx))));
            Toast.makeText(this, "音轨：" + labels.get(idx), Toast.LENGTH_SHORT).show();
        }, backTo);
    }

    private void showSubtitles(View opener, Runnable backTo) {
        List<String> trackLabels = new ArrayList<>();
        List<Integer> trackIdx = new ArrayList<>();
        List<Tracks.Group> groups = trackGroups(C.TRACK_TYPE_TEXT, trackIdx, trackLabels);
        List<String> labels = new ArrayList<>();
        labels.add("关闭字幕");
        labels.addAll(trackLabels);
        if (trackLabels.isEmpty() && externalSubs.isEmpty())
            labels.add("没有内挂/外挂字幕（源没给字幕地址）");
        int sel = subtitleOn ? -1 : 0;
        for (int i = 0; i < groups.size(); i++) {
            if (subtitleOn && groups.get(i).isTrackSelected(trackIdx.get(i))) sel = i + 1;
        }
        showPanel(opener, labels, sel, idx -> {
            if (idx == 0) {
                setSubtitleOn(false);
            } else if (idx - 1 < groups.size()) {
                setSubtitleOn(true);
                trackSelector.setParameters(trackSelector.buildUponParameters()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .setOverrideForType(new TrackSelectionOverride(
                                groups.get(idx - 1).getMediaTrackGroup(), trackIdx.get(idx - 1))));
            }
            syncDock();
        }, backTo);
    }

    private void cancelPendingSubtitle() {
        if (pendingSubtitleCue != null) {
            main.removeCallbacks(pendingSubtitleCue);
            pendingSubtitleCue = null;
        }
    }

    private void setSubtitleOn(boolean on) {
        subtitleOn = on;
        if (!on) cancelPendingSubtitle();
        trackSelector.setParameters(trackSelector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !on));
        if (!on) subtitleTv.setText("");
        subtitleTv.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    private String tmdbReason() {
        if (!Prefs.bool("tmdbIntegrationEnabled", true)) return "TMDB 功能已关闭";
        if (Prefs.str("tmdbAccessToken", "").isEmpty()) return "设置里还没填 TMDB Token";
        if (!tmdbSourceMatchEnabled()) return "该站源已关闭 TMDB 匹配";
        if (!tmdbFailReason.isEmpty()) return tmdbFailReason;
        return "正在匹配 TMDB…";
    }

    /** 站源匹配开关（照 A t4_tmdb_match_config，默认启用）。 */
    private boolean tmdbSourceMatchEnabled() {
        return Ui.tmdbSourceMatchEnabled(sourceKey);
    }

    private boolean tmdbInlineActive() {
        return Prefs.bool("tmdbIntegrationEnabled", true)
        && Prefs.bool("tmdbDisableDetailJump", false);
    }

    private boolean tmdbStyle2() {
        return Prefs.bool("tmdbIntegrationEnabled", true)
        && Prefs.bool("tmdbInlinePlaybackStyle2Enabled", false);
    }

    private static int parseIntSafe(String s, int def) {
        try { return Integer.parseInt(s.trim());} catch (Throwable e) { return def;}
    }

    private String httpGet(String url, String token) throws Exception {
        java.net.HttpURLConnection conn =
        (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "FeiPlay/1.0");
        if (token!= null &&!token.isEmpty())
        conn.setRequestProperty("Authorization", "Bearer " + token);
        if (conn.getResponseCode()!= 200)
        throw new java.io.IOException("HTTP " + conn.getResponseCode());
        java.io.BufferedReader br = new java.io.BufferedReader(
        new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine())!= null) sb.append(line);
        br.close();
        return sb.toString();
    }

    private String tmdbApiBase() {
        String proxy = Prefs.str("tmdbApiProxy", "");
        return proxy.isEmpty()? "https://api.themoviedb.org": proxy.replaceAll("/+$", "");
    }

    private String tmdbImg(String path, String size) {
        if (path == null || path.isEmpty()) return "";
        if (Ui.lite32()) {
            if ("w1280".equals(size)) size = "w780";
            else if ("w780".equals(size)) size = "w500";
            else if ("w500".equals(size)) size = "w342";
        }
        String base = Prefs.str("tmdbImageProxy", "");
        if (base.isEmpty()) base = "https://image.tmdb.org/t/p";
        base = base.replaceAll("/+$", "");
        // 代理填到 /t/p/w780 这类带尺寸时不重复拼尺寸
        if (base.matches(".*/(w\\d+|original)$")) return base + path;
        return base + "/" + size + path;
    }

    /** 标题清洗（照 A TmdbMatcher.preprocessTitle 精简）：去年份/画质/季集后缀，防串片第一步。 */
    private String cleanTmdbTitle(String title) {
        String t = title == null? "": title;
        t = t.replaceAll("[\\(（\\[【]\\d{4}[\\)）\\]】]", " ");
        t = t.replaceAll("(?i)[\\[\\(（【]?\\s*(4K|1080p|720p|2160p|HDR|蓝光|超清|高清|标清|HD|BD|DVD|WEB-?DL|BluRay|中字|中英|双语|国语|粤语)\\s*[\\]\\)）】]?", " ");
        t = t.replaceAll("[\\[\\(（【]?\\s*(第?\\d+[-~至到]\\d+集?|全\\d+集?|共\\d+集?|更新至?\\d+集?|完结|连载中?)\\s*[\\]\\)）】]?", " ");
        t = t.replaceAll("[\\[\\(（【]?\\s*(第?[一二三四五六七八九十\\d]+季)\\s*[\\]\\)）】]?", " ");
        t = t.replaceAll("(?i)\\s*s\\d+(e\\d*)?\\s*$", " ");
        t = t.replaceAll("[\\[\\]（）()]+", " ").replaceAll("\\s+", " ").trim();
        return t.isEmpty()? (title == null? "": title.trim()): t;
    }

    private String normalizeTitle(String s) {
        return s == null? "": s.toLowerCase(Locale.ROOT)
        .replaceAll("[\\s\\-_\\.·:：，,。！!？?、；;]+", "").trim();
    }

    /**
    * TMDB 真消费：等详情回来（有年份/类型/集数）再匹配，标题+年份+类型三重校验防串片；
    * 命中后拉详情（简介/演职/剧照/Logo/推荐/分集），刮削补空字段，
    * 自动刮削开时写匹配记忆 tmdb_saved_matches（照 A 同键同格式）。
    */
    /** 首帧种子：上次刮到的艺术字/横图/评分行直接上屏（HeroArt 落盘缓存），
     *  进页就是刮削后的样子，正式数据回来同位替换，不再整页跳变。
     *  没刮过的新片无种子，靠 tmdbTv 预留行高 + 选集不整表重绑压住跳动。 */
    private void seedTmdbArt() {
        if (dramaMode || !Prefs.bool("tmdbIntegrationEnabled", true)
                || !tmdbSourceMatchEnabled()) return;
        try {
            HeroArt.init(this);
            HeroArt art = HeroArt.cachedByKey(this, sourceKey, vodId);
            if (art == null) return;
            if (segSeedTmdbId <= 0 && art.tmdbId > 0) {
                segSeedTmdbId = art.tmdbId;
                segSeedMovie = art.isMovie;
            }
            if (!TextUtils.isEmpty(art.logo)) tmdbLogoUrl = art.logo;
            if (!TextUtils.isEmpty(art.backdrop)) tmdbBackdrop = art.backdrop;
            if (!TextUtils.isEmpty(art.poster)) tmdbPoster = art.poster;
            if (tmdbLogoUrl.isEmpty() && tmdbBackdrop.isEmpty()
                    && TextUtils.isEmpty(art.rating)) return;
            tmdbSeeded = true;
            if (tmdbTv != null && !TextUtils.isEmpty(art.rating)) {
                StringBuilder sb = new StringBuilder("TMDB 评分：").append(art.rating);
                if (!TextUtils.isEmpty(art.year)) sb.append(" · ").append(art.year);
                if (!TextUtils.isEmpty(art.genres)) sb.append(" · ").append(art.genres);
                tmdbTv.setText(sb.toString());
            }
            applyStyle2();
        } catch (Throwable ignored) {}
    }

    /** 星河共影等直播/工具源：房名是游戏/主播名，TMDB/豆瓣按名刮削
     *  必然串片（王者荣耀刮成剧、评分演职全错），整类不刮。 */
    private boolean utilityLiveSource() {
        try {
            com.github.tvbox.osc.bean.SourceBean bean =
                    com.github.tvbox.osc.api.ApiConfig.get().getSource(sourceKey);
            String n = bean == null || bean.getName() == null ? "" : bean.getName();
            if (n.contains("星河") || n.contains("共影") || n.contains("设置中心"))
                return true;
        } catch (Throwable ignored) {}
        String t = detail == null || detail.type == null ? "" : detail.type;
        return t.contains("直播");
    }

    private void fetchTmdbMeta() {
        if (tmdbFetchStarted || dramaMode) return;
        if (utilityLiveSource()) return;
        // 刮削与详情并行（种子片名先查，不等详情回来才开始，省进页等待）
        if (vodName == null || vodName.isEmpty()) return;
        if (!Prefs.bool("tmdbIntegrationEnabled", true)
                || Prefs.str("tmdbAccessToken", "").isEmpty() || !tmdbSourceMatchEnabled()) {
            if (Prefs.str("tmdbAccessToken", "").isEmpty()
                    && Prefs.bool("tmdbIntegrationEnabled", true))
                tmdbFailReason = "未填 TMDB 令牌";
            if (!tmdbSourceMatchEnabled() && Prefs.bool("tmdbIntegrationEnabled", true)
                    && !Prefs.str("tmdbAccessToken", "").isEmpty() && tmdbTv != null)
                tmdbTv.setText("TMDB：该站源已关闭匹配");
            fetchDoubanOnly();
            return;
        }
        String token = Prefs.str("tmdbAccessToken", "");
        tmdbFetchStarted = true;
        final String title = vodName;
        final int detailYear = detail == null ? 0 : detail.year;
        final String detailType = detail == null || detail.type == null ? "" : detail.type;
        final int epCount = episodes().size();
        new Thread(() -> {
            try {
                String base = tmdbApiBase();
                // 已刮削记忆优先（照 A savedMatch），仍校验类型不冲突
                int savedId = 0;
                boolean savedMovie = false;
                try {
                    String raw = Prefs.str("tmdb_saved_matches", "");
                    if (!raw.isEmpty() && sourceKey!= null && vodId!= null) {
                        JSONObject hit = new JSONObject(raw)
                        .optJSONObject(sourceKey + ":" + vodId);
                        if (hit!= null) {
                            savedId = hit.optInt("tmdbId", 0);
                            savedMovie = hit.optBoolean("isMovie", false);
                        }
                    }
                } catch (Throwable ignored) {}
                Boolean preferMovie = null;
                if (epCount > 1 || detailType.contains("剧") || detailType.contains("动漫")
                || detailType.contains("综艺") || detailType.contains("动画"))
                preferMovie = Boolean.FALSE;
                else if (detailType.contains("电影") || epCount == 1)
                preferMovie = Boolean.TRUE;
                JSONObject best = null;
                boolean bestMovie = false;
                double bestScore = -1;
                if (segSeedTmdbId > 0) {
                    // 详情页带进来的编号是已匹配结果，不再重搜打分（照 Kore 直传）
                    best = new JSONObject().put("id", segSeedTmdbId);
                    bestMovie = segSeedMovie;
                    bestScore = 999;
                } else if (savedId > 0 && (preferMovie == null || preferMovie == savedMovie)) {
                    best = new JSONObject().put("id", savedId);
                    bestMovie = savedMovie;
                    bestScore = 999;
                } else {
                    String clean = cleanTmdbTitle(title);
                    String url = base + "/3/search/multi?language=zh-CN&query="
                    + java.net.URLEncoder.encode(clean, "UTF-8");
                    org.json.JSONArray results = new JSONObject(httpGet(url, token))
                    .optJSONArray("results");
                    if (results!= null) for (int i = 0; i < results.length(); i++) {
                        JSONObject o = results.optJSONObject(i);
                        if (o == null) continue;
                        String mt = o.optString("media_type", "");
                        if (!"movie".equals(mt) &&!"tv".equals(mt)) continue;
                        boolean isMovie = "movie".equals(mt);
                        String name = o.optString("title", o.optString("name", ""));
                        String orig = o.optString("original_title",
                        o.optString("original_name", ""));
                        String date = o.optString("release_date",
                        o.optString("first_air_date", ""));
                        int year = date.length() >= 4? parseIntSafe(date.substring(0, 4), 0): 0;
                        double score = matchScore(clean, name, orig, detailYear, year,
                        o.optDouble("vote_average", 0), o.optInt("vote_count", 0),
                        isMovie, preferMovie);
                        // 防串片硬校验：年份差>1 且标题不完全一致直接弃；
                        // 类型与源集数/分类冲突且标题不完全一致也弃。
                        boolean exact = normalizeTitle(clean).equals(normalizeTitle(name))
                        || (!orig.isEmpty()
                        && normalizeTitle(clean).equals(normalizeTitle(orig)));
                        if (detailYear > 0 && year > 0 && Math.abs(detailYear - year) > 1 &&!exact)
                        continue;
                        if (preferMovie!= null && preferMovie!= isMovie &&!exact) continue;
                        if (score > bestScore) {
                            bestScore = score;
                            best = o;
                            bestMovie = isMovie;
                        }
                    }
                }
                if (best == null || bestScore < 30) {
                    tmdbFailReason = "TMDB 未匹配到同名同年份作品，不拿近似片冒充";
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        if (tmdbTv!= null) tmdbTv.setText("TMDB 未匹配");
                        // 失败提示：全局静默跳过或该站源关了匹配失败提示都不弹（照 A TmdbNavigator）
                        if (!Prefs.bool("tmdbSilentSkipEnabled", false)
                                && Ui.tmdbSourceMatchPromptEnabled(sourceKey))
                        Toast.makeText(this, tmdbFailReason, Toast.LENGTH_SHORT).show();
                        if (tabIndex == 1 || tabIndex == 3 || tabIndex == 4)
                        selectTab(tabIndex, false);
                        fetchDoubanOnly();
                    });
                    return;
                }
                int id = best.optInt("id", 0);
                String mt = bestMovie? "movie": "tv";
                HeroArt.init(this);
                JSONObject d = new JSONObject(HeroArt.tmdbGetCachedFull("/" + mt + "/" + id
                + "?language=zh-CN&append_to_response=credits,images,external_ids,recommendations,reviews"
                + "&include_image_language=zh,en,null"));
                // 二次校验：详情标题/年份与源对不上就整单放弃，防搜索层串片
                String dName = d.optString("title", d.optString("name", ""));
                String dDate = d.optString("release_date", d.optString("first_air_date", ""));
                int dYear = dDate.length() >= 4? parseIntSafe(dDate.substring(0, 4), 0): 0;
                if (bestScore < 900 && detailYear > 0 && dYear > 0
                && Math.abs(detailYear - dYear) > 1
                &&!normalizeTitle(cleanTmdbTitle(title)).equals(normalizeTitle(dName))) {
                    tmdbFailReason = "TMDB 候选年份对不上（源 " + detailYear + " / TMDB "
                    + dYear + "），已放弃防串片";
                    runOnUiThread(() -> {
                        if (tmdbTv!= null) tmdbTv.setText("TMDB 未匹配（年份校验未过）");
                        if (tabIndex == 3) selectTab(3, false);
                        fetchDoubanOnly();
                    });
                    return;
                }
                parseTmdbDetail(d, id, bestMovie, token, base);
            } catch (Throwable e) {
                tmdbFailReason = "TMDB 请求失败：" + e.getClass().getSimpleName();
                runOnUiThread(() -> {
                    if (tmdbTv!= null) tmdbTv.setText("TMDB 加载失败");
                    if (tabIndex == 1 || tabIndex == 3 || tabIndex == 4)
                    selectTab(tabIndex, false);
                    fetchDoubanOnly();
                });
            }
        }, "tmdb-meta").start();
    }

    private double matchScore(String query, String name, String orig, int qYear, int rYear,
    double vote, int voteCount, boolean isMovie, Boolean preferMovie) {
        String nq = normalizeTitle(query), nt = normalizeTitle(name), no = normalizeTitle(orig);
        double score;
        if (nq.equals(nt)) score = 50;
        else if (!no.isEmpty() && nq.equals(no)) score = 48;
        else if (!nt.isEmpty() && (nt.contains(nq) || nq.contains(nt)))
        score = 30 + 15.0 * Math.min(nq.length(), nt.length())
        / Math.max(1, Math.max(nq.length(), nt.length()));
        else {
            java.util.Set<Character> a = new java.util.HashSet<>(), b = new java.util.HashSet<>();
            for (char c: nq.toCharArray()) a.add(c);
            for (char c: nt.toCharArray()) b.add(c);
            java.util.Set<Character> inter = new java.util.HashSet<>(a);
            inter.retainAll(b);
            java.util.Set<Character> union = new java.util.HashSet<>(a);
            union.addAll(b);
            score = union.isEmpty()? 0: 40.0 * inter.size() / union.size();
        }
        if (qYear > 0 && rYear > 0) {
            int diff = Math.abs(qYear - rYear);
            score += diff == 0? 20: diff == 1? 15: diff == 2? 10: 0;
        }
        if (vote > 0) score += vote / 10 * 5;
        score += voteCount > 1000? 10: voteCount > 100? 6: voteCount > 10? 3: 0;
        if (preferMovie!= null && preferMovie == isMovie) score += 15;
        return score;
    }

    private void parseTmdbDetail(JSONObject d, int id, boolean isMovie,
    String token, String base) throws Exception {
        double vote = d.optDouble("vote_average", 0);
        String date = d.optString("release_date", d.optString("first_air_date", ""));
        String year = date.length() >= 4? date.substring(0, 4): "";
        String overview = d.optString("overview", "");
        StringBuilder genres = new StringBuilder();
        org.json.JSONArray gs = d.optJSONArray("genres");
        if (gs!= null) for (int i = 0; i < gs.length(); i++) {
            String g = gs.optJSONObject(i) == null? "": gs.optJSONObject(i).optString("name", "");
            if (!g.isEmpty()) genres.append(genres.length() == 0? "": " · ").append(g);
        }
        int runtime = d.optInt("runtime", 0);
        String backdrop = tmdbImg(d.optString("backdrop_path", ""), "w1280");
        String poster = tmdbImg(d.optString("poster_path", ""), "w780");
        List<String[]> cast = new ArrayList<>(), crew = new ArrayList<>();
        JSONObject credits = d.optJSONObject("credits");
        if (credits!= null) {
            org.json.JSONArray ca = credits.optJSONArray("cast");
            if (ca!= null) for (int i = 0; i < Math.min(ca.length(), 24); i++) {
                JSONObject o = ca.optJSONObject(i);
                if (o == null || o.optString("name", "").isEmpty()) continue;
                cast.add(new String[]{o.optString("name", ""), o.optString("character", ""),
                    tmdbImg(o.optString("profile_path", ""), "w185")});
            }
            org.json.JSONArray cr = credits.optJSONArray("crew");
            if (cr!= null) for (int i = 0; i < cr.length() && crew.size() < 12; i++) {
                JSONObject o = cr.optJSONObject(i);
                if (o == null) continue;
                String job = o.optString("job", "");
                if (!job.equals("Director") &&!job.equals("Writer")
                &&!job.equals("Screenplay") &&!job.equals("Creator")
                &&!job.equals("Executive Producer")) continue;
                crew.add(new String[]{o.optString("name", ""),
                    job.equals("Director")? "导演": job.equals("Creator")? "主创": "编剧",
                    tmdbImg(o.optString("profile_path", ""), "w185")});
            }
        }
        List<String[]> backdrops = new ArrayList<>();
        String logo = "";
        JSONObject images = d.optJSONObject("images");
        if (images!= null) {
            org.json.JSONArray bd = images.optJSONArray("backdrops");
            if (bd!= null) for (int i = 0; i < Math.min(bd.length(), 12); i++) {
                JSONObject o = bd.optJSONObject(i);
                if (o!= null &&!o.optString("file_path", "").isEmpty())
                backdrops.add(new String[]{"剧照 " + (backdrops.size() + 1),
                    tmdbImg(o.optString("file_path", ""), "w780")});
            }
            org.json.JSONArray lg = images.optJSONArray("logos");
            int bestRank = 99;
            if (lg!= null) for (int i = 0; i < lg.length(); i++) {
                JSONObject o = lg.optJSONObject(i);
                if (o == null || o.optString("file_path", "").isEmpty()) continue;
                String lang = o.isNull("iso_639_1")? "": o.optString("iso_639_1", "");
                int rank = lang.equals("zh")? 0: lang.equals("en")? 1: 2;
                if (rank < bestRank) {
                    bestRank = rank;
                    logo = tmdbImg(o.optString("file_path", ""), "w500");
                }
            }
        }
        List<String[]> recommend = new ArrayList<>();
        JSONObject rec = d.optJSONObject("recommendations");
        if (rec!= null) {
            org.json.JSONArray rr = rec.optJSONArray("results");
            if (rr!= null) for (int i = 0; i < Math.min(rr.length(), 20); i++) {
                JSONObject o = rr.optJSONObject(i);
                if (o == null) continue;
                String nm = o.optString("title", o.optString("name", ""));
                String rd = o.optString("release_date", o.optString("first_air_date", ""));
                if (!nm.isEmpty()) recommend.add(new String[]{nm,
                    tmdbImg(o.optString("poster_path", ""), "w500"),
                    rd.length() >= 4? rd.substring(0, 4): ""});
            }
        }
        List<String[]> reviews = new ArrayList<>();
        JSONObject rev = d.optJSONObject("reviews");
        org.json.JSONArray rvs = rev == null ? null : rev.optJSONArray("results");
        if (rvs != null) for (int i = 0; i < Math.min(rvs.length(), 20); i++) {
            JSONObject o = rvs.optJSONObject(i);
            if (o == null || o.optString("content", "").isEmpty()) continue;
            JSONObject ad = o.optJSONObject("author_details");
            double rating = ad == null ? 0 : ad.optDouble("rating", 0);
            String created = o.optString("created_at", "");
            reviews.add(new String[]{o.optString("author", "TMDB 用户"),
                    rating > 0 ? String.format(Locale.ROOT, "%.0f", rating) : "",
                    o.optString("content", ""),
                    created.length() >= 10 ? created.substring(0, 10) : ""});
        }
        if (reviews.isEmpty()) {
            // 中文剧评常为空，补拉不限语言的原评（多为英文，明说是 TMDB 剧评）
            try {
                JSONObject rv = new JSONObject(HeroArt.tmdbGetCachedFull("/"
                        + (isMovie ? "movie" : "tv") + "/" + id + "/reviews"));
                org.json.JSONArray arr = rv.optJSONArray("results");
                if (arr != null) for (int i = 0; i < Math.min(arr.length(), 20); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null || o.optString("content", "").isEmpty()) continue;
                    JSONObject ad = o.optJSONObject("author_details");
                    double rating = ad == null ? 0 : ad.optDouble("rating", 0);
                    String created = o.optString("created_at", "");
                    reviews.add(new String[]{o.optString("author", "TMDB 用户"),
                            rating > 0 ? String.format(Locale.ROOT, "%.0f", rating) : "",
                            o.optString("content", ""),
                            created.length() >= 10 ? created.substring(0, 10) : ""});
                }
            } catch (Throwable ignored) {}
        }
        String imdb = "";
        JSONObject ext = d.optJSONObject("external_ids");
        if (ext!= null) imdb = ext.optString("imdb_id", "");
        // 分集真数据：逐季拉 season 详情（上限 12 季，防超长剧刷爆请求）
        java.util.TreeMap<Integer, List<String[]>> seasons = new java.util.TreeMap<>();
        java.util.TreeMap<Integer, String> seasonOverview = new java.util.TreeMap<>();
        java.util.TreeMap<Integer, List<String[]>> seasonCast = new java.util.TreeMap<>();
        java.util.TreeMap<Integer, Integer> seasonCounts = new java.util.TreeMap<>();
        if (!isMovie) {
            org.json.JSONArray ss = d.optJSONArray("seasons");
            if (ss != null) for (int i = 0; i < ss.length(); i++) {
                JSONObject o = ss.optJSONObject(i);
                if (o != null && o.optInt("season_number", 0) > 0
                        && o.optInt("episode_count", 0) > 0)
                    seasonCounts.put(o.optInt("season_number", 0),
                            o.optInt("episode_count", 0));
            }
            List<Integer> seasonNums = new ArrayList<>();
            if (ss!= null) for (int i = 0; i < ss.length(); i++) {
                JSONObject o = ss.optJSONObject(i);
                if (o!= null && o.optInt("season_number", 0) > 0
                && o.optInt("episode_count", 0) > 0)
                seasonNums.add(o.optInt("season_number", 0));
            }
            for (int n: seasonNums.subList(0, Math.min(seasonNums.size(), 12))) {
                try {
                    JSONObject sd = new JSONObject(HeroArt.tmdbGetCachedFull("/tv/" + id
                    + "/season/" + n + "?language=zh-CN"));
                    if (!sd.optString("overview", "").isEmpty())
                        seasonOverview.put(n, sd.optString("overview", ""));
                    // 本季聚合演职照原版 aggregate_credits（角色取 roles[0]）
                    try {
                        JSONObject ac = new JSONObject(HeroArt.tmdbGetCachedFull(
                                "/tv/" + id + "/season/" + n
                                        + "/aggregate_credits?language=zh-CN"));
                        org.json.JSONArray aca = ac.optJSONArray("cast");
                        List<String[]> sc = new ArrayList<>();
                        if (aca != null) for (int i = 0; i < Math.min(aca.length(), 24); i++) {
                            JSONObject o = aca.optJSONObject(i);
                            if (o == null || o.optString("name", "").isEmpty()) continue;
                            String role = "";
                            org.json.JSONArray roles = o.optJSONArray("roles");
                            if (roles != null && roles.length() > 0
                                    && roles.optJSONObject(0) != null)
                                role = roles.optJSONObject(0).optString("character", "");
                            sc.add(new String[]{o.optString("name", ""), role,
                                    tmdbImg(o.optString("profile_path", ""), "w185")});
                        }
                        if (!sc.isEmpty()) seasonCast.put(n, sc);
                    } catch (Throwable ignored) {}
                    org.json.JSONArray eps = sd.optJSONArray("episodes");
                    List<String[]> list = new ArrayList<>();
                    if (eps!= null) for (int i = 0; i < eps.length(); i++) {
                        JSONObject o = eps.optJSONObject(i);
                        if (o == null) continue;
                        list.add(new String[]{
                            String.valueOf(o.optInt("episode_number", i + 1)),
                            o.optString("name", ""),
                            o.optString("overview", ""),
                            tmdbImg(o.optString("still_path", ""), "w500"),
                            o.optString("air_date", ""),
                            o.isNull("runtime")? "": String.valueOf(o.optInt("runtime", 0)),
                            String.format(Locale.ROOT, "%.1f", o.optDouble("vote_average", 0)),
                            guestStarsText(o)});
                    }
                    // zh-CN 分集简介常为空（如九重紫），补拉 zh-TW 填空缺的集名/简介/剧照
                    boolean needFill = false;
                    for (String[] e : list) if (e[2].isEmpty() || e[3].isEmpty()) { needFill = true; break; }
                    if (needFill && !list.isEmpty()) {
                        try {
                            JSONObject td = new JSONObject(HeroArt.tmdbGetCachedFull("/tv/" + id
                            + "/season/" + n + "?language=zh-TW"));
                            org.json.JSONArray teps = td.optJSONArray("episodes");
                            if (teps != null) for (int i = 0; i < teps.length(); i++) {
                                JSONObject o = teps.optJSONObject(i);
                                if (o == null) continue;
                                int num = o.optInt("episode_number", i + 1);
                                for (String[] e : list) {
                                    if (parseIntSafe(e[0], -1) != num) continue;
                                    if (e[1].isEmpty()) e[1] = o.optString("name", "");
                                    if (e[2].isEmpty()) e[2] = o.optString("overview", "");
                                    if (e[3].isEmpty()) e[3] = tmdbImg(o.optString("still_path", ""), "w500");
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (!list.isEmpty()) seasons.put(n, list);
                } catch (Throwable ignored) {}
            }
        }
        final String fOverview = overview, fGenres = genres.toString(), fLogo = logo;
        final String fBackdrop = backdrop, fPoster = poster, fYear = year, fImdb = imdb;
        final String fTmdbTitle = d.optString("title", d.optString("name", "")); final double fVote = vote;
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            tmdbId = id;
            tmdbMovie = isMovie;
            tmdbTitle = fTmdbTitle; tmdbYear = fYear; tmdbVote = fVote;
            tmdbMatched = true;
            tmdbOverview = fOverview;
            tmdbGenres = fGenres;
            // 空字段不冲种子图：首帧已上屏的艺术字/横图不许刮完反而消失跳回去
            if (!fLogo.isEmpty()) tmdbLogoUrl = fLogo;
            tmdbImdbId = fImdb;
            // 预告功能已删：这片旧的「上次预告」缓存键顺手清掉
            if (!fImdb.isEmpty()) {
                try { Hawk.delete("tmdbLastWatchedTrailer/" + fImdb); }
                catch (Throwable ignored) {}
            }
            if (!fBackdrop.isEmpty()) tmdbBackdrop = fBackdrop;
            if (!fPoster.isEmpty()) tmdbPoster = fPoster;
            tmdbCast.clear(); tmdbCast.addAll(cast);
            tmdbCrew.clear(); tmdbCrew.addAll(crew);
            tmdbBackdrops.clear(); tmdbBackdrops.addAll(backdrops);
            tmdbRecommend.clear(); tmdbRecommend.addAll(recommend);
            tmdbReviews.clear(); tmdbReviews.addAll(reviews);
            tmdbSeasons.clear(); tmdbSeasons.putAll(seasons);
            if (!seasonCounts.isEmpty()) {
                tmdbSeasonCounts.clear();
                tmdbSeasonCounts.putAll(seasonCounts);
            }
            tmdbSeasonOverview.clear(); tmdbSeasonOverview.putAll(seasonOverview);
            tmdbSeasonCast.clear(); tmdbSeasonCast.putAll(seasonCast);
            tmdbRuntime = runtime;
            tmdbEpCache.clear(); // 分集数据换新，旧对齐缓存失效，下方全刷换刮图
            if (tmdbTv!= null) tmdbTv.setText("TMDB 评分："
            + String.format(Locale.ROOT, "%.1f", vote)
            + (fYear.isEmpty()? "": " · " + fYear)
            + (fGenres.isEmpty()? "": " · " + fGenres));
            applyTmdbScrapeFill();
            refreshCinemaCast();
            fetchMdbRatings(id, isMovie);
            applyStyle2();
            refreshPlayerBg(); // 横图刮到后垫底图换横图
            loadWatermarkLogo();
            if (episodeAdapter!= null && episodeAdapter.getItemCount() > 0
                    && (effectiveEpMode() == 2
                            || (cinemaLayout && !cinemaEpGrid))) {
                // 只有 TMDB 富卡档需要整表重绑（源集名兜底切富卡，viewType 变了）；
                // 短集名/源集名档标签不随刮削变，整表重绑只会让网格闪/跳/丢焦，
                // 还可能与用户正点的那一下撞上闪退。重绑保滚动保光标，不自动滚。
                rebindEpisodesPreserving();
            }
            if (tabIndex == 1 || tabIndex == 3 || tabIndex == 4) selectTab(tabIndex, false);
            // TMDB 晚于起播匹配到时补拉片段数据（旧版只在 STATE_READY 拉一次，
            // 匹配没回来就永远没数据，这正是片段胶囊不出现的根源）
            if (player != null && episodeIndex >= 0)
                fetchSmartSegments(player.getDuration());
        });
        // 自动刮削：写匹配记忆（照 A 格式），下次直达不重搜
        if (Prefs.bool("tmdbAutoScrapeEnabled", false) && sourceKey!= null && vodId!= null) {
            try {
                String raw = Prefs.str("tmdb_saved_matches", "");
                JSONObject map = raw.isEmpty()? new JSONObject(): new JSONObject(raw);
                JSONObject hit = new JSONObject()
                .put("tmdbId", id).put("isMovie", isMovie)
                .put("title", d.optString("title", d.optString("name", "")))
                .put("posterPath", d.optString("poster_path", ""))
                .put("savedAt", System.currentTimeMillis());
                map.put(sourceKey + ":" + vodId, hit);
                Hawk.put("tmdb_saved_matches", map.toString());
            } catch (Throwable ignored) {}
        }
    }

    /** 豆瓣剧评：进剧评页签才拉（不挡起播），片名/年份/类型同豆瓣评分口径。 */
    private void fetchDoubanReviews() {
        if (doubanReviewsStarted || utilityLiveSource()) return;
        if (detail == null || vodName == null || cleanDisplayName(vodName).isEmpty()) {
            doubanReviewsDone = true;
            return;
        }
        doubanReviewsStarted = true;
        String type = detail.type == null ? "" : detail.type;
        boolean isMovie = !(episodes().size() > 1 || type.contains("剧")
                || type.contains("动漫") || type.contains("综艺") || type.contains("动画"));
        String year = detail.year > 0 ? String.valueOf(detail.year) : "";
        String title = cleanDisplayName(vodName);
        new Thread(() -> {
            java.util.List<String[]> got =
                    DoubanRatings.reviewsByTitle(title, year, isMovie);
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                doubanReviews.clear();
                doubanReviews.addAll(got);
                doubanReviewsDone = true;
                if (tabIndex == 3) selectTab(3, false);
            });
        }, "douban-reviews").start();
    }

    /** TMDB 没匹配/没填 Token 时，豆瓣评分用详情片名/年份走同一本地引擎检索。 */
    private void fetchDoubanOnly() {
        if (doubanFetchStarted || utilityLiveSource()
                || detail == null || vodName == null || vodName.isEmpty()) return;
        doubanFetchStarted = true;
        String type = detail.type == null ? "" : detail.type;
        boolean isMovie = !(episodes().size() > 1 || type.contains("剧") || type.contains("动漫")
                || type.contains("综艺") || type.contains("动画"));
        String year = detail.year > 0 ? String.valueOf(detail.year) : "";
        fetchRatings(0, isMovie, vodName, year, 0);
    }

    /**
     * 多平台评分（照 A 详情消费端）：豆瓣（本地引擎，合并首位）+ MDBList 六源。
     * 豆瓣不依赖 Key；MDBList 填了 tmdbMdbListApiKey 才拉。暖缓存先显，
     * 后台拉新回来再刷；都没评分整行不出现，不占位不弹提示。
     */
    private void fetchMdbRatings(int id, boolean isMovie) {
        fetchRatings(id, isMovie, tmdbTitle, tmdbYear, tmdbVote);
    }

    private void fetchRatings(int id, boolean isMovie, String title, String year, double vote) {
        if (mdbRowHost == null) return;
        String apiKey = Prefs.str("tmdbMdbListApiKey", "");
        boolean hasKey = apiKey != null && !apiKey.trim().isEmpty() && id > 0;
        org.json.JSONObject warmDb = DoubanRatings.cachedItem(this, id, isMovie, title, year);
        org.json.JSONArray warmMdb = hasKey ? MdbRatings.cachedDetail(this, id, isMovie, apiKey) : null;
        org.json.JSONArray warm = DoubanRatings.merge(warmMdb, warmDb, vote);
        if (warm.length() > 0) showMdbRatings(warm);
        final String fTitle = title;
        new Thread(() -> {
            org.json.JSONObject db = DoubanRatings.loadItem(this, id, isMovie, title, year);
            org.json.JSONArray mdb = hasKey ? MdbRatings.loadDetail(this, id, isMovie, apiKey)
                    : new org.json.JSONArray();
            org.json.JSONArray merged = DoubanRatings.merge(mdb, db, vote);
            if (merged.length() == 0) return;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (id > 0 && (tmdbId != id || tmdbMovie != isMovie)) return; // 防串片
                if (id <= 0 && !fTitle.equals(vodName)) return;
                showMdbRatings(merged);
            });
        }, "ratings").start();
    }

    private void showMdbRatings(org.json.JSONArray ratings) {
        if (mdbRowHost == null || ratings == null || ratings.length() == 0) return;
        View rowView = MdbRatings.buildRow(this, ratings);
        // 票数缺失占位基线齐：没票数的格补一行同字号空占位，
        // 同排各格等高、分数行顶基线对齐，不再高低错位。
        int cellCount = 0, totalW = 0, cellH = 0;
        if (rowView instanceof ViewGroup
                && ((ViewGroup) rowView).getChildCount() > 0
                && ((ViewGroup) rowView).getChildAt(0) instanceof ViewGroup) {
            ViewGroup firstRow = (ViewGroup) ((ViewGroup) rowView).getChildAt(0);
            for (int i = 0; i < firstRow.getChildCount(); i++) {
                View cell = firstRow.getChildAt(i);
                if (cell instanceof ViewGroup
                        && ((ViewGroup) cell).getChildCount() == 1) {
                    TextView ph = Ui.text(this, " ", 10, Ui.MUTED);
                    ph.setSingleLine(true);
                    ((ViewGroup) cell).addView(ph);
                }
                cell.measure(View.MeasureSpec.UNSPECIFIED,
                        View.MeasureSpec.UNSPECIFIED);
                cellCount++;
                totalW += cell.getMeasuredWidth()
                        + (i > 0 ? Ui.dp(this, 10) : 0);
                cellH = Math.max(cellH, cell.getMeasuredHeight());
            }
        }
        // 首帧不先挤后折顶选集：挂上屏之前先按可用宽判折行，
        // 容器一次定到最终高（单行/两行），buildRow 的 post 折行
        // 只在容器内重排，不再把选集顶下去。可用宽没布局时按
        // 经典/影院版式公式估（与 buildUi 同口径）。
        int avail = mdbRowHost.getWidth();
        if (avail <= 0) {
            int screenW = Ui.realMetrics(this).widthPixels;
            if (cinemaLayout) {
                avail = screenW - Ui.dp(this, 56 + 34) - cinemaPlayerW;
            } else {
                int leftW = Math.max(Ui.dp(this, 320),
                        Math.min(screenW * 48 / 100, Ui.dp(this, 614)));
                avail = screenW - leftW - Ui.dp(this, 72);
            }
        }
        boolean fold = cellCount > 1 && avail > 0 && totalW > avail;
        LinearLayout.LayoutParams hostLp = (LinearLayout.LayoutParams)
                mdbRowHost.getLayoutParams();
        if (hostLp != null && cellH > 0) {
            hostLp.height = fold ? cellH * 2 + Ui.dp(this, 6) : cellH;
            mdbRowHost.setLayoutParams(hostLp);
        }
        mdbRowHost.removeAllViews();
        mdbRowHost.addView(rowView,
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
        mdbRowHost.setVisibility(View.VISIBLE);
        // 影院版评分行出来不折掉 TMDB 行占位高，卡高不跳
        if (cinemaLayout && tmdbTv != null)
            tmdbTv.setVisibility(View.INVISIBLE);
    }

    /** 刮削补空：源没给的海报/简介/演职才用 TMDB 填，源有的一律不覆盖。 */
    private void applyTmdbScrapeFill() {
        if (detail == null) return;
        if (TextUtils.isEmpty(detail.des) &&!tmdbOverview.isEmpty() && descTv!= null)
        descTv.setText(tmdbOverview);
        if (TextUtils.isEmpty(detail.pic) && TextUtils.isEmpty(vodPic)
        &&!tmdbPoster.isEmpty() && posterIv!= null) {
            Ui.loadDirectImage(this, posterIv, tmdbPoster,
                    Ui.dp(this, 460), Ui.dp(this, 690), null);
        }
        if (peopleTv!= null && TextUtils.isEmpty(detail.actor) &&!tmdbCast.isEmpty()) {
            StringBuilder sb = new StringBuilder("主演 ");
            for (int i = 0; i < Math.min(tmdbCast.size(), 6); i++)
            sb.append(i == 0? "": " / ").append(tmdbCast.get(i)[0]);
            peopleTv.setText(sb.toString());
            peopleTv.setVisibility(View.VISIBLE);
        }
    }

    /** 样式二真消费：背景图全幅沉浸 + Logo 替片名；关或没图就恢复原样。 */
    private void applyStyle2() {
        boolean on = tmdbStyle2() && (tmdbMatched || tmdbSeeded) &&!tmdbBackdrop.isEmpty();
        if (style2BackdropIv!= null) {
            style2BackdropIv.setVisibility(on? View.VISIBLE: View.GONE);
            View dim = style2BackdropIv.getParent() instanceof ViewGroup
            ? ((ViewGroup) style2BackdropIv.getParent()).findViewWithTag("style2dim")
            : null;
            if (dim!= null) dim.setVisibility(on? View.VISIBLE: View.GONE);
            if (on && !tmdbBackdrop.equals(appliedBackdrop)) {
                appliedBackdrop = tmdbBackdrop;
                Ui.loadDirectImage(this, style2BackdropIv, tmdbBackdrop,
                        1280, 720, null);
            }
        }
        // 艺术字左右一致：刮到 Logo 就显（不再要求样式二开关），
        // 没刮到退回普通字；全幅背景图仍只归样式二（上面 on 不动）。
        // 短剧不走这里（fetchTmdbMeta 对 dramaMode 提前返回，且
        // titleLogoIv/logoIv 在短剧为 null，下面的 titleTv 切换以
        // titleLogoIv 非空为门槛，不会误藏短剧标题）。
        boolean showLogo = (tmdbMatched || tmdbSeeded) &&!tmdbLogoUrl.isEmpty();
        if (logoIv!= null) {
            logoIv.setVisibility(showLogo? View.VISIBLE: View.GONE);
            if (leftTitleTv!= null)
            leftTitleTv.setVisibility(showLogo? View.GONE: View.VISIBLE);
        }
        if (titleLogoIv!= null) {
            titleLogoIv.setVisibility(showLogo? View.VISIBLE: View.GONE);
            if (titleTv!= null)
            titleTv.setVisibility(showLogo? View.GONE: View.VISIBLE);
        }
        if (showLogo && !tmdbLogoUrl.equals(appliedLogoUrl)) {
            appliedLogoUrl = tmdbLogoUrl;
            if (logoIv!= null) Ui.loadDirectImage(this, logoIv,
                    tmdbLogoUrl, 720, 200, null);
            if (titleLogoIv!= null) Ui.loadDirectImage(this, titleLogoIv,
                    tmdbLogoUrl, 720, 200, null);
        }
    }

    // ------------------------------------------------------------ TMDB 分集对齐（照 A 坐标逻辑精简）
    // 正则预编译：选集卡绑格每格调 parseSeasonNum/parseEpisodeNum，
    // 旧写法每格现编译 3-4 次 Pattern。
    private static final java.util.regex.Pattern SEASON_PAT = java.util.regex.Pattern
            .compile("第\\s*([0-9]+)\\s*季|(?i)\\bS([0-9]{1,2})(?:E[0-9]{1,4}\\b|\\b)|(?i)Season\\s*([0-9]+)");
    // 集号解析照 A EpisodeNumber：显式标记优先（S01E06/第6集/Ep6），
    // 方括号段（[557.12MB] 这类大小/站名）与分辨率/年份/编码先摘掉，
    // 裸数字最后兜底。旧写法一条正则左most匹配，[557.12MB] 的 557
    // 抢在 S01E06 前被当集号，网格满屏第557/872集、TMDB 对齐全错位。
    private static final java.util.regex.Pattern EPISODE_EXPLICIT_PAT = java.util.regex.Pattern
            .compile("(?i)S[0-9]{1,3}\\s*E\\s*([0-9]{1,4})|第\\s*([0-9]{1,4})\\s*[集话回期]|(?<![A-Za-z])(?:EP|E)\\s*([0-9]{1,4})(?![0-9])");
    private static final java.util.regex.Pattern EP_NOISE_PAT = java.util.regex.Pattern
            .compile("\\[[^\\]]*]|【[^】]*】|\\([^)]*\\)|（[^）]*）"
                    + "|(?i)[0-9]+(?:\\.[0-9]+)?\\s*(?:GB|MB|KB|TB|G|M)\\b"
                    + "|(?i)[0-9]{3,4}\\s*[pPiI](?![0-9A-Za-z])|[0-9]{1,2}\\s*[Kk](?![0-9A-Za-z])"
                    + "|(?i)[HX]\\.?(?:264|265)|\\b(?:19|20)[0-9]{2}\\b"
                    + "|第\\s*[0-9]{1,3}\\s*季|(?i)\\bS[0-9]{1,3}\\b");
    private static final java.util.regex.Pattern EP_BARE_PAT = java.util.regex.Pattern
            .compile("(?<![0-9.])([0-9]{1,4})(?![0-9.])");
    private static final java.util.regex.Pattern EXTRA_PAT = java.util.regex.Pattern
            .compile("花絮|预告|特辑|特别篇|[上下]篇|[上下]集?$|trailer|extras",
                    java.util.regex.Pattern.CASE_INSENSITIVE);
    private final java.util.Map<String, String[]> tmdbEpCache = new java.util.HashMap<>();

    private int parseSeasonNum(String text) {
        if (text == null) return -1;
        java.util.regex.Matcher m = SEASON_PAT.matcher(text);
        if (!m.find()) return -1;
        for (int i = 1; i <= 3; i++)
        if (m.group(i)!= null) return parseIntSafe(m.group(i), -1);
        return -1;
    }

    private int parseEpisodeNum(String text) {
        // 集号匹配规则真消费：自定义规则（设置页）→预制 8 条→清洗兜底，
        // 统一走 EpisodeNumbers（照 A EpisodeNumber），不再各写一套正则。
        return EpisodeNumbers.parse(text);
    }

    /** 源第 idx 集对应的 TMDB 分集 {季,集号,集名,简介,缩略图,...}，对不上返回 null 不假填。 */
    private String[] tmdbEpisodeFor(int idx) {
        if (!tmdbMatched || tmdbMovie || tmdbSeasons.isEmpty()) return null;
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps0 = episodes();
        if (idx < 0 || idx >= eps0.size()) return null;
        String cacheKey = tmdbId + "|" + lineIndex + "|" + tmdbSeasons.size()
                + "|" + eps0.get(idx).name;
        if (tmdbEpCache.containsKey(cacheKey)) return tmdbEpCache.get(cacheKey);
        String[] meta = tmdbEpisodeForUncached(idx);
        if (tmdbEpCache.size() > 512) tmdbEpCache.clear();
        tmdbEpCache.put(cacheKey, meta);
        return meta;
    }

    private String[] tmdbEpisodeForUncached(int idx) {
        if (!tmdbMatched || tmdbMovie || tmdbSeasons.isEmpty()) return null;
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = episodes();
        if (idx < 0 || idx >= eps.size()) return null;
        int season = parseSeasonNum(eps.get(idx).name);
        if (season < 0 && lineIndex >= 0 && lineIndex < lines().size())
        season = parseSeasonNum(lines().get(lineIndex).flag);
        if (season < 0) season = parseSeasonNum(vodName);
        int number = parseEpisodeNum(eps.get(idx).name);
        if (season < 0) {
            if (tmdbSeasons.size() == 1) {
                season = tmdbSeasons.firstKey();
            } else {
                // 多季合集：总集数与各季之和相等且集号连续时按全局序对齐
                int total = 0;
                for (List<String[]> l: tmdbSeasons.values()) total += l.size();
                if (total == eps.size()) {
                    int remain = number > 0? number - 1: idx;
                    for (Map.Entry<Integer, List<String[]>> e: tmdbSeasons.entrySet()) {
                        if (remain < e.getValue().size())
                        return withSeason(e.getKey(), e.getValue().get(remain));
                        remain -= e.getValue().size();
                    }
                    return null;
                }
                // 集数恰等于某一季时对齐该季（唯一才算）
                int hitSeason = -1, hits = 0;
                for (Map.Entry<Integer, List<String[]>> e: tmdbSeasons.entrySet())
                if (e.getValue().size() == eps.size()) { hitSeason = e.getKey(); hits++;}
                if (hits!= 1) return null;
                season = hitSeason;
            }
        }
        List<String[]> list = tmdbSeasons.get(season);
        if (list == null) return null;
        int want = number > 0? number: idx + 1;
        for (String[] ep: list)
        if (parseIntSafe(ep[0], -1) == want) return withSeason(season, ep);
        return null;
    }

    private String[] withSeason(int season, String[] ep) {
        String[] out = new String[ep.length + 1];
        out[0] = String.valueOf(season);
        System.arraycopy(ep, 0, out, 1, ep.length);
        return out;
    }

    private int sourceIndexFor(int season, int number) {
        int found = -1;
        for (int i = 0; i < episodes().size(); i++) {
            String[] m = tmdbEpisodeFor(i);
            if (m!= null && parseIntSafe(m[0], -1) == season
            && parseIntSafe(m[1], -1) == number) {
                if (found >= 0) return -1; // 两集对同一 TMDB 集，歧义不播
                found = i;
            }
        }
        return found;
    }

    // ------------------------------------------------------------ 水印叠加
    private void addPlayerOverlays() {
        watermarkIv = new ImageView(this);
        watermarkIv.setAdjustViewBounds(true);
        watermarkIv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        watermarkIv.setVisibility(View.GONE);
        FrameLayout.LayoutParams wlp = new FrameLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 46));
        wlp.gravity = Gravity.BOTTOM | Gravity.START;
        wlp.setMargins(Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 20), Ui.dp(this, 28));
        playerFrame.addView(watermarkIv, wlp);
        // 第 13 颗片段跳过胶囊（照 A segmentAction）：进度条上方右对齐，
        // 控件隐藏时落右下角；有当前片段才显示，带取消钮与倒计时填充。
        segmentRow = new LinearLayout(this);
        segmentRow.setOrientation(LinearLayout.HORIZONTAL);
        segmentRow.setGravity(Gravity.CENTER_VERTICAL);
        segmentRow.setVisibility(View.GONE);
        segmentBtn = Ui.capsule(this, "");
        segmentBtn.setSingleLine(true);
        segmentBtn.setTextSize(Ui.sp(this, 13));
        segmentBtn.setPadding(Ui.dp(this, 12), Ui.dp(this, 6), Ui.dp(this, 12), Ui.dp(this, 6));
        segmentFillShape = new GradientDrawable();
        segmentFillShape.setColor(Color.argb(92, 255, 171, 72));
        segmentFillShape.setCornerRadius(Ui.dp(this, 999));
        segmentFill = new android.graphics.drawable.ClipDrawable(segmentFillShape,
                Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL);
        segmentFill.setLevel(0);
        segmentBtn.setBackground(new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{Ui.capsuleBg(this), segmentFill}));
        segmentBtn.setOnClickListener(v -> onSegmentCapsuleClick());
        segmentBtn.setOnFocusChangeListener((v, f) -> { if (f) pokeControls(); });
        segmentRow.addView(segmentBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 36)));
        segmentCancelBtn = Ui.capsule(this, "✕");
        segmentCancelBtn.setTextSize(Ui.sp(this, 13));
        segmentCancelBtn.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6));
        segmentCancelBtn.setContentDescription("取消跳过");
        segmentCancelBtn.setOnClickListener(v -> {
            if (dismissLearnedPrompt()) return;
            if (segmentActive != null) dismissSegment(segmentActive);
        });
        segmentCancelBtn.setOnFocusChangeListener((v, f) -> { if (f) pokeControls(); });
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 36));
        cancelLp.leftMargin = Ui.dp(this, 6);
        segmentRow.addView(segmentCancelBtn, cancelLp);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.gravity = Gravity.BOTTOM | Gravity.END;
        slp.setMargins(0, 0, Ui.dp(this, 16), Ui.dp(this, 16));
        playerFrame.addView(segmentRow, slp);
        // 无缝衔接成功提示：右下角半透胶囊，纯展示不拿焦点不吃点击
        seamlessTip = Ui.text(this, "✓ 无缝衔接成功", 13, Color.WHITE);
        seamlessTip.setSingleLine(true);
        seamlessTip.setFocusable(false);
        seamlessTip.setFocusableInTouchMode(false);
        seamlessTip.setClickable(false);
        seamlessTip.setPadding(Ui.dp(this, 14), Ui.dp(this, 7),
                Ui.dp(this, 14), Ui.dp(this, 7));
        GradientDrawable tipBg = new GradientDrawable();
        tipBg.setColor(Color.argb(150, 10, 14, 20));
        tipBg.setStroke(Ui.dp(this, 1), Color.argb(90, 255, 255, 255));
        tipBg.setCornerRadius(Ui.dp(this, 999));
        seamlessTip.setBackground(tipBg);
        seamlessTip.setAlpha(0f);
        seamlessTip.setVisibility(View.GONE);
        FrameLayout.LayoutParams tipLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tipLp.gravity = Gravity.BOTTOM | Gravity.END;
        tipLp.setMargins(0, 0, Ui.dp(this, 16), Ui.dp(this, 16));
        playerFrame.addView(seamlessTip, tipLp);
        loadWatermarkLogo();
    }

    /** 无缝真切到下一集时右下角提示 4 秒：不抢焦点、不唤控件栏。
     *  位置照片段胶囊规则避让：控件在时抬到进度条上方，片段胶囊在时再抬一格。 */
    private void showSeamlessTip() {
        if (seamlessTip == null || destroyed) return;
        FrameLayout.LayoutParams lp =
                (FrameLayout.LayoutParams) seamlessTip.getLayoutParams();
        int bottom = fullscreen && controlsVisible ? 150 : 16;
        if (segmentRow != null && segmentRow.getVisibility() == View.VISIBLE)
            bottom += 48;
        lp.gravity = Gravity.BOTTOM | Gravity.END;
        lp.setMargins(0, 0, Ui.dp(this, fullscreen && controlsVisible ? 44 : 16),
                Ui.dp(this, bottom));
        seamlessTip.setLayoutParams(lp);
        main.removeCallbacks(hideSeamlessTip);
        seamlessTip.animate().cancel();
        seamlessTip.setVisibility(View.VISIBLE);
        seamlessTip.bringToFront();
        if (Ui.lite32()) seamlessTip.setAlpha(1f);
        else seamlessTip.animate().alpha(1f).setDuration(200).start();
        main.postDelayed(hideSeamlessTip, 4000);
    }

    private void loadWatermarkLogo() {
        if (watermarkIv == null || tmdbLogoUrl.isEmpty()) return;
        Ui.loadDirectImage(this, watermarkIv, tmdbLogoUrl, 480, 160, null);
        updateWatermark();
    }

    /** 水印真消费：全屏藏栏时按位置/大小/深浅叠 Logo，没 Logo 不显示。 */
    private void updateWatermark() {
        if (watermarkIv == null) return;
        long nowMs = System.currentTimeMillis();
        if (nowMs - watermarkPrefsAt > 5000) {
            watermarkPrefsAt = nowMs;
            watermarkEnabledCache = Prefs.bool("tmdbIntegrationEnabled", true)
                    && Prefs.bool("tmdbPlayerWatermark", false);
        }
        boolean show = fullscreen &&!controlsVisible
        && watermarkEnabledCache
        && tmdbMatched &&!tmdbLogoUrl.isEmpty();
        watermarkIv.setVisibility(show? View.VISIBLE: View.GONE);
        if (!show) return;
        Integer cornerV = Hawk.get("tmdbPlayerWatermarkCorner", 0);
        int corner = cornerV == null? 0: Math.max(0, Math.min(3, cornerV));
        Integer sizeV = Hawk.get("tmdbPlayerWatermarkSize", 46);
        int size = sizeV == null? 46: Math.max(16, Math.min(120, sizeV));
        Integer alphaV = Hawk.get("tmdbPlayerWatermarkAlpha", 55);
        int alpha = alphaV == null? 55: Math.max(5, Math.min(100, alphaV));
        String wmKey = corner + ":" + size + ":" + alpha;
        if (wmKey.equals(watermarkIv.getTag())) return;
        watermarkIv.setTag(wmKey);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) watermarkIv.getLayoutParams();
        lp.height = Ui.dp(this, size);
        lp.gravity = (corner == 1 || corner == 3? Gravity.TOP: Gravity.BOTTOM)
        | (corner >= 2? Gravity.END: Gravity.START);
        lp.setMargins(Ui.dp(this, 20), Ui.dp(this, 24), Ui.dp(this, 20), Ui.dp(this, 28));
        watermarkIv.setLayoutParams(lp);
        watermarkIv.setAlpha(alpha / 100f);
    }

    // ------------------------------------------------------------ 智能片头片尾
    /**
     * 片段跳过整套照 A（SegmentRepository + SegmentRules + SegmentControls +
     * PlayerSession.syncSegments/handleSegment）：
     * 数据源双源并行——主源 theintrodb（TMDB id + 季/集 + 时长），
     * 副源 introdb（IMDb id + 季/集，电影 is_movie=true）；双源一致（起止差
     * ≤2 秒）才 auto 自动倒计时，不一致只给手动胶囊；片头自动限剧集
     * 5–180 秒；credits 尾随彩蛋拆 bonus、贴尾拆 next（下一集）。
     * 开关照 A 同键：tmdbIntegrationEnabled（默认开）+
     * tmdbSegmentMatchEnabled（默认关）+ t4_tmdb_match_config 逐站源（默认开）。
     */
    private static class SegmentRetry extends Exception {}

    private void resetSmartSegments() {
        segmentFetchGen++;
        smartSegments.clear();
        segmentLoadedKey = "";
        segmentLoadedEp = -1;
        segmentLoadedLine = -1;
        segmentLoadedTmdbId = 0;
        segmentLoadedDuration = 0;
        segmentFetching = false;
        segmentLoaded = false;
        segmentRetryAt = 0;
        segmentStateText = "";
        segmentActive = null;
        segmentDismissed = null;
        segmentSuppressed.clear();
        segmentCountdownMs = 0;
        segmentCountdownLastAt = 0;
        segmentManualSeekAt = -1;
        main.removeCallbacks(segmentTick);
        hideSegmentRow();
    }

    private void hideSegmentRow() {
        if (segmentRow == null) return;
        View f = getCurrentFocus();
        boolean hadFocus = f == segmentBtn || f == segmentCancelBtn;
        segmentRow.setVisibility(View.GONE);
        if (hadFocus) {
            if (fullscreen && controlsVisible && dock[0] != null) dock[0].requestFocus();
            else if (playerFrame != null) playerFrame.requestFocus();
        }
    }

    /** 没数据/没开启也要明说（每集每因只说一次，不刷屏盖正在播放）。 */
    private void notifySegmentState(String key, String text) {
        segmentStateText = text;
        if (key.equals(segmentNotifiedKey)) return;
        segmentNotifiedKey = key;
        if (statusTv != null) statusTv.setText(text);
    }

    private void syncSmartSegments(long pos, long dur) {
        if (!dramaMode && episodeIndex >= 0 && dur > 0)
            fetchSmartSegments(dur);
        updateSegmentCapsule(pos, dur);
    }

    private void fetchSmartSegments(long durationMs) {
        if (dramaMode || episodeIndex < 0 || durationMs <= 0) return;
        String epKey = episodeIndex + ":" + lineIndex;
        if (!Prefs.bool("tmdbIntegrationEnabled", true)) {
            notifySegmentState(epKey + ":off", "片段跳过：TMDB 功能已关闭");
            return;
        }
        if (!Prefs.bool("tmdbSegmentMatchEnabled", false)) {
            notifySegmentState(epKey + ":disabled",
                    "片段跳过未开启：设置里开「智能匹配片头片尾」");
            return;
        }
        if (!tmdbSourceMatchEnabled()) {
            notifySegmentState(epKey + ":source", "片段跳过：该站源已关闭 TMDB 匹配");
            return;
        }
        // 身份：正式刮削优先，详情页直传的编号兜底——刮削没回来/重刮失败
        // 也不静默放弃，编号在就能查片段库（片段库本身不需要 TMDB 令牌）。
        final int segTmdbId = tmdbMatched && tmdbId > 0 ? tmdbId : segSeedTmdbId;
        final boolean segMovie = tmdbMatched && tmdbId > 0 ? tmdbMovie : segSeedMovie;
        if (segTmdbId <= 0) {
            String why = !tmdbFailReason.isEmpty() ? tmdbFailReason
                    : tmdbFetchStarted ? "正在匹配 TMDB 编号" : "还没匹配到 TMDB 编号";
            notifySegmentState(epKey + ":noid:" + why,
                    "片段跳过：" + why + "，匹配上后自动查");
            return; // tick 会重试，匹配回来立刻接着查
        }
        if (segmentLoaded && segmentLoadedEp == episodeIndex
                && segmentLoadedLine == lineIndex && segmentLoadedTmdbId == segTmdbId
                && Math.abs(segmentLoadedDuration - durationMs) <= 2000) return;
        if (segmentFetching) return;
        if (System.currentTimeMillis() < segmentRetryAt) return;
        String epName = episodeName();
        if (epName != null && EXTRA_PAT.matcher(epName).find()) {
            markSegmentLoaded(durationMs, segTmdbId);
            notifySegmentState(epKey + ":extra", "本集是花絮/预告类，不做片段跳过");
            return;
        }
        int season = -1, number = -1;
        if (!segMovie) {
            java.util.TreeMap<Integer, Integer> counts = seasonCounts();
            if (counts.isEmpty()) {
                // 各季集数还没回来：明说并定时重试，不标已加载装死
                segmentRetryAt = System.currentTimeMillis() + 15000;
                notifySegmentState(epKey + ":counts",
                        "片段跳过：各季集数还没拿到，15 秒后重试");
                return;
            }
            int[] coord = koreEpisodeCoordinate(counts, segTmdbId);
            if (coord == null) {
                // 集数齐了还对不上：明说原因，稍后重试（换线/数据更新后可能对上），
                // 不再一标已加载就永远放弃。
                segmentRetryAt = System.currentTimeMillis() + 60000;
                notifySegmentState(epKey + ":coord",
                        "片段跳过：本集季/集号与 TMDB 对不上，稍后重试，不假跳");
                return;
            }
            season = coord[0];
            number = coord[1];
        }
        final int fSeason = season, fNumber = number, fEp = episodeIndex;
        final int fLine = lineIndex, fTmdbId = segTmdbId;
        final boolean fMovie = segMovie;
        final String fImdb = tmdbImdbId != null && !tmdbImdbId.isEmpty()
                ? tmdbImdbId : segSeedImdbId;
        final long fDur = durationMs;
        final long fResumeAt = resumeForEpisode == episodeIndex ? resumePos : 0;
        final int gen = ++segmentFetchGen;
        segmentFetching = true;
        new Thread(() -> {
            String suffix = fMovie ? "" : "&season=" + fSeason + "&episode=" + fNumber;
            JSONObject[] bodies = new JSONObject[2];
            boolean[] failed = new boolean[2];
            Thread primary = new Thread(() -> {
                try {
                    bodies[0] = validSegmentBody(segmentQuery(
                            "https://api.theintrodb.org/v4/media?tmdb_id=" + fTmdbId
                                    + suffix + "&duration_ms=" + fDur),
                            fMovie, fSeason, fNumber);
                } catch (Throwable e) { failed[0] = true; }
            }, "segment-primary");
            Thread secondary = new Thread(() -> {
                try {
                    if (fImdb != null && fImdb.matches("tt[0-9]+")) {
                        String params = fMovie ? "&is_movie=true" : suffix;
                        JSONObject body = validSegmentBody(segmentQuery(
                                "https://api.introdb.app/segments?imdb_id=" + fImdb + params),
                                fMovie, fSeason, fNumber);
                        bodies[1] = body != null
                                && fImdb.equals(body.optString("imdb_id", "")) ? body : null;
                    }
                } catch (Throwable e) { failed[1] = true; }
            }, "segment-secondary");
            primary.start();
            secondary.start();
            try { primary.join(); secondary.join(); } catch (InterruptedException ignored) {}
            List<Object[]> segs = segmentRules(bodies[0], bodies[1], fDur, fMovie);
            boolean retryable = segs.isEmpty() && (failed[0] || failed[1]);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || gen != segmentFetchGen
                        || episodeIndex != fEp || lineIndex != fLine) return;
                segmentFetching = false;
                if (retryable) {
                    segmentLoaded = false;
                    segmentRetryAt = System.currentTimeMillis() + 15000;
                    notifySegmentState(fEp + ":" + fLine + ":retry",
                            "片段数据拉取失败，15 秒后重试");
                    return;
                }
                smartSegments.clear();
                smartSegments.addAll(segs);
                segmentLoadedKey = fTmdbId + ":" + fSeason + ":" + fNumber;
                segmentLoadedEp = fEp;
                segmentLoadedLine = fLine;
                segmentLoadedTmdbId = fTmdbId;
                segmentLoadedDuration = fDur;
                segmentLoaded = true;
                segmentActive = null;
                segmentDismissed = null;
                segmentCountdownMs = 0;
                // 照 A：续播点已深入片段 / 手动 seek 落进片段，不自动倒计时
                for (Object[] seg : segs) {
                    long st = (Long) seg[1], en = (Long) seg[2];
                    if ((fResumeAt > st + 2500 && fResumeAt < en)
                            || (segmentManualSeekAt >= st && segmentManualSeekAt < en))
                        segmentSuppressed.add(segmentId(seg));
                }
                if (segs.isEmpty()) {
                    notifySegmentState(fEp + ":" + fLine + ":none",
                            "本集暂无片段跳过数据（theintrodb/introdb 无记录）");
                } else {
                    StringBuilder sb = new StringBuilder("已识别片段跳过：");
                    for (int i = 0; i < segs.size(); i++) {
                        Object[] seg = segs.get(i);
                        if (i > 0) sb.append(" · ");
                        sb.append(segmentLabel((String) seg[0])).append(" ")
                                .append(fmt((Long) seg[1])).append("–")
                                .append(fmt((Long) seg[2]));
                    }
                    notifySegmentState(fEp + ":" + fLine + ":ok", sb.toString());
                }
                if (player != null)
                    updateSegmentCapsule(player.getCurrentPosition(), player.getDuration());
            });
        }, "smart-segments").start();
    }

    private void markSegmentLoaded(long durationMs, int segTmdbId) {
        smartSegments.clear();
        segmentLoadedEp = episodeIndex;
        segmentLoadedLine = lineIndex;
        segmentLoadedTmdbId = segTmdbId;
        segmentLoadedDuration = durationMs;
        segmentLoaded = true;
    }


    /** 解析详情页带进来的各季集数 "1:40,2:20"。 */
    private void parseSeasonCounts(String raw) {
        if (raw == null || raw.isEmpty()) return;
        for (String part : raw.split(",")) {
            String[] kv = part.split(":");
            if (kv.length != 2) continue;
            int season = parseIntSafe(kv[0].trim(), -1);
            int count = parseIntSafe(kv[1].trim(), -1);
            if (season > 0 && count > 0) tmdbSeasonCounts.put(season, count);
        }
    }

    /** 各季集数：正式刮削的季表优先，其次详情页直传，最后已拉分集列表长度。 */
    private java.util.TreeMap<Integer, Integer> seasonCounts() {
        if (!tmdbSeasonCounts.isEmpty()) return tmdbSeasonCounts;
        java.util.TreeMap<Integer, Integer> out = new java.util.TreeMap<>();
        for (Map.Entry<Integer, List<String[]>> e : tmdbSeasons.entrySet())
            if (e.getKey() > 0 && !e.getValue().isEmpty())
                out.put(e.getKey(), e.getValue().size());
        return out;
    }

    /**
     * 季/集号照 Kore sourceEpisodeCoordinates（allowPositionFallback=false）：
     * 只用各季集数算坐标，不要求把每季分集列表全拉下来。
     * 集名带季号用集名季，线路名/片名季次之；单季、集数唯一对上某季、
     * 用户选过的季可推断；多季合集总集数对上且集号连续按全局序拆。
     * 集号解析不出不拿顺序号冒充（Kore 片段链同口径），对不上返回 null。
     * 还要唯一：两集对同一坐标视为歧义放弃（照 Kore fetch 校验）。
     */
    private int[] koreEpisodeCoordinate(java.util.TreeMap<Integer, Integer> counts,
                                        int segTmdbId) {
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = episodes();
        if (episodeIndex < 0 || episodeIndex >= eps.size() || counts.isEmpty())
            return null;
        int lineSeason = lineIndex >= 0 && lineIndex < lines().size()
                ? parseSeasonNum(lines().get(lineIndex).flag) : -1;
        if (lineSeason <= 0) lineSeason = parseSeasonNum(vodName);
        int total = 0;
        for (int c : counts.values()) total += c;
        boolean completeSeries = counts.size() > 1 && total == eps.size();
        List<Integer> exact = new ArrayList<>();
        for (Map.Entry<Integer, Integer> e : counts.entrySet())
            if (e.getValue() == eps.size()) exact.add(e.getKey());
        int preferred = -1;
        try {
            String raw = Prefs.str("tmdbDetailSelectedSeasons", "");
            if (!raw.isEmpty())
                preferred = new JSONObject(raw).optInt(String.valueOf(segTmdbId), -1);
        } catch (Throwable ignored) {}
        int inferred = -1;
        if (counts.size() == 1) inferred = counts.firstKey();
        else if (exact.size() == 1) inferred = exact.get(0);
        else if (!completeSeries && preferred > 0
                && (exact.isEmpty() ? counts.containsKey(preferred)
                        : exact.contains(preferred)))
            inferred = preferred;
        // 多季合集全局序坐标表
        List<int[]> ordered = new ArrayList<>();
        if (completeSeries)
            for (Map.Entry<Integer, Integer> e : counts.entrySet())
                for (int n = 1; n <= e.getValue(); n++)
                    ordered.add(new int[]{e.getKey(), n});
        int[] numbers = new int[eps.size()];
        java.util.Set<Integer> numberSet = new java.util.HashSet<>();
        for (int i = 0; i < eps.size(); i++) {
            numbers[i] = parseEpisodeNum(eps.get(i).name);
            if (numbers[i] > 0) numberSet.add(numbers[i]);
        }
        boolean continuous = completeSeries && numberSet.size() == ordered.size();
        if (continuous)
            for (int n = 1; n <= ordered.size(); n++)
                if (!numberSet.contains(n)) { continuous = false; break; }
        int[][] coords = new int[eps.size()][];
        for (int i = 0; i < eps.size(); i++) {
            int season = parseSeasonNum(eps.get(i).name);
            if (season <= 0) season = lineSeason;
            if (season <= 0) season = inferred;
            if (season > 0) {
                if (numbers[i] > 0) coords[i] = new int[]{season, numbers[i]};
            } else if (continuous && numbers[i] > 0 && numbers[i] <= ordered.size()) {
                coords[i] = ordered.get(numbers[i] - 1);
            }
        }
        int[] mine = coords[episodeIndex];
        if (mine == null) return null;
        Integer count = counts.get(mine[0]);
        if (count == null || mine[1] < 1 || mine[1] > count) return null;
        int same = 0;
        for (int[] c : coords)
            if (c != null && c[0] == mine[0] && c[1] == mine[1]) same++;
        return same == 1 ? mine : null;
    }

    /** 照 A valid()：类型/季/集对不上整单弃，防串集。 */
    private JSONObject validSegmentBody(JSONObject body, boolean movie,
                                        int season, int number) {
        if (body == null) return null;
        String type = body.optString("type",
                body.optString("media_type", movie ? "movie" : "tv"));
        if (!type.equals(movie ? "movie" : "tv")) return null;
        if (!movie && (body.optInt("season") != season
                || body.optInt("episode") != number)) return null;
        return body;
    }

    /** 照 A SegmentRepository.query：缓存/404/429 冷却/5xx 重试语义。 */
    private JSONObject segmentQuery(String url) throws SegmentRetry {
        long now = System.currentTimeMillis();
        Object[] hit = SEGMENT_CACHE.get(url);
        if (hit != null && (Long) hit[1] > now) return (JSONObject) hit[0];
        String host = url.substring(0, url.indexOf('?'));
        Long cooldown = SEGMENT_COOLDOWN.get(host);
        if (cooldown != null && now < cooldown) return null;
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "FeiPlay/1.0");
            int code = conn.getResponseCode();
            if (code == 200) {
                java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                JSONObject body = new JSONObject(sb.toString());
                boolean has = false;
                for (String k : new String[]{"intro", "recap", "outro", "credits",
                        "preview", "post_credits"})
                    if (!body.isNull(k)) { has = true; break; }
                SEGMENT_CACHE.put(url, new Object[]{body,
                        now + (has ? 604800000L : 86400000L)});
                return body;
            }
            if (code == 404) {
                SEGMENT_CACHE.put(url, new Object[]{null, now + 86400000L});
                return null;
            }
            if (code == 429) {
                long retryAfter = 60;
                try {
                    retryAfter = Long.parseLong(conn.getHeaderField("Retry-After"));
                } catch (Throwable ignored) {}
                SEGMENT_COOLDOWN.put(host,
                        now + Math.max(1, Math.min(86400, retryAfter)) * 1000);
                throw new SegmentRetry();
            }
            if (code >= 500 && code <= 599) throw new SegmentRetry();
            return null;
        } catch (SegmentRetry e) {
            throw e;
        } catch (Throwable e) {
            throw new SegmentRetry();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** 照 A segmentRules：双源一致才 auto，片头时长 5-180 秒（剧）才自动。 */
    private List<Object[]> segmentRules(JSONObject first, JSONObject second,
                                        long duration, boolean movie) {
        List<Object[]> result = new ArrayList<>();
        String[] kinds = {"intro", "recap", "preview", "credits"};
        long bonus = second == null || second.optJSONObject("post_credits") == null ? -1
                : second.optJSONObject("post_credits").optLong("start_ms", -1);
        for (String kind : kinds) {
            List<long[]> primary = new ArrayList<>();
            org.json.JSONArray arr = first == null ? null : first.optJSONArray(kind);
            if (arr != null) for (int i = 0; i < arr.length(); i++) {
                long[] seg = readSegment(arr.optJSONObject(i), kind, duration);
                if (seg != null) primary.add(seg);
            }
            String otherKey = kind.equals("credits") ? "outro" : kind;
            long[] other = second == null ? null
                    : readSegment(second.optJSONObject(otherKey), kind, duration);
            List<long[]> matches = new ArrayList<>();
            if (other != null) for (long[] p : primary)
                if (p[0] < other[1] && other[0] < p[1]) matches.add(p);
            if (other != null && !primary.isEmpty() && matches.isEmpty()) continue;
            List<long[]> parts = primary.isEmpty()
                    ? (other == null ? new ArrayList<>()
                            : java.util.Collections.singletonList(other))
                    : primary;
            for (long[] part : parts) {
                boolean paired = other != null && matches.size() == 1
                        && matches.get(0) == part;
                long start = paired ? Math.max(part[0], other[0]) : part[0];
                long end = paired ? Math.min(part[1], other[1]) : part[1];
                boolean consistent = primary.isEmpty() || other == null
                        || (paired && Math.abs(part[0] - other[0]) <= 2000
                                && Math.abs(part[1] - other[1]) <= 2000);
                boolean auto = consistent
                        && (second == null || !second.optBoolean("no_" + otherKey, false))
                        && (!kind.equals("intro") || (!movie && end - start >= 5000
                                && end - start <= 180000));
                if (!kind.equals("credits")) {
                    result.add(new Object[]{kind, start, end, auto});
                } else if (bonus > start && bonus < duration) {
                    result.add(new Object[]{"bonus", start, Math.min(end, bonus), auto});
                } else if (end < duration - 2000) {
                    result.add(new Object[]{"credits", start, end, auto});
                } else if (!movie && bonus < 0) {
                    result.add(new Object[]{"next", start, end, auto});
                } else if (movie) {
                    result.add(new Object[]{"credits", start, end, false});
                }
            }
        }
        List<String> priority = java.util.Arrays.asList(
                "recap", "intro", "preview", "credits", "bonus", "next");
        result.sort((a, b) -> {
            int c = Long.compare((Long) a[1], (Long) b[1]);
            return c != 0 ? c : Integer.compare(
                    priority.indexOf((String) a[0]), priority.indexOf((String) b[0]));
        });
        // distinct（照 A）
        List<Object[]> distinct = new ArrayList<>();
        for (Object[] seg : result) {
            boolean dup = false;
            for (Object[] d : distinct)
                if (segmentId(d).equals(segmentId(seg))
                        && d[3].equals(seg[3])) { dup = true; break; }
            if (!dup) distinct.add(seg);
        }
        return distinct;
    }

    private long[] readSegment(JSONObject o, String kind, long duration) {
        if (o == null) return null;
        long start = o.optLong("start_ms", -1);
        long end = kind.equals("credits") && o.isNull("end_ms")
                ? duration : o.optLong("end_ms", -1);
        if (start < 0 || end <= start || end > duration || start >= duration) return null;
        return new long[]{start, end};
    }

    private String segmentId(Object[] seg) {
        return seg[0] + ":" + seg[1] + ":" + seg[2];
    }

    private String segmentLabel(String kind) {
        switch (kind) {
            case "intro": return "片头";
            case "recap": return "回顾";
            case "preview": return "预告";
            default: return "片尾";
        }
    }

    private int segmentTint(String kind) {
        switch (kind) {
            case "recap": return Color.parseColor("#58ADFF");
            case "intro": return Color.parseColor("#FFAB48");
            case "preview": return Color.parseColor("#50D997");
            default: return Color.parseColor("#BC91FF");
        }
    }

    /** 照 A visibleSegments：手动跳过片头/片尾已设时，智能同类不再出现。 */
    private boolean segmentKindVisible(String kind) {
        if (kind.equals("intro")) return skipIntro == 0;
        if (kind.equals("next") || kind.equals("credits") || kind.equals("bonus"))
            return skipOutro == 0;
        return true;
    }

    private Object[] findActiveSegment(long pos) {
        boolean hasNext = episodeIndex < episodes().size() - 1;
        for (Object[] seg : smartSegments) {
            if (!segmentKindVisible((String) seg[0])) continue;
            if (seg == segmentDismissed) continue;
            if (pos >= (Long) seg[1] && pos < (Long) seg[2]
                    && (!seg[0].equals("next") || hasNext)) return seg;
        }
        return null;
    }

    private boolean canCountDown(Object[] seg) {
        return (Boolean) seg[3] && !segmentSuppressed.contains(segmentId(seg))
                && (!seg[0].equals("next") || Hawk.get("mobile_auto_next", true));
    }

    private void dismissSegment(Object[] seg) {
        segmentSuppressed.add(segmentId(seg));
        segmentDismissed = seg;
        if (segmentActive == seg) segmentActive = null;
        segmentCountdownMs = 0;
        segmentCountdownLastAt = 0;
        if (player != null)
            updateSegmentCapsule(player.getCurrentPosition(), player.getDuration());
    }

    /** 照 A handleSegment：next 续下一集，其余 seek 到片段尾。 */
    private void handleSegment(Object[] seg, boolean automatic) {
        if (player == null || seg == null) return;
        long pos = player.getCurrentPosition();
        long end = (Long) seg[2];
        if (!segmentKindVisible((String) seg[0]) || seg == segmentDismissed
                || pos < (Long) seg[1] || pos >= end || player.getDuration() <= 0) return;
        if (automatic && (!canCountDown(seg) || !player.isPlaying()
                || end - pos < 500)) return;
        dismissSegment(seg);
        if (seg[0].equals("next")) {
            smartSegments.remove(seg);
            playEpisode(episodeIndex + 1);
        } else {
            player.seekTo(end);
            updateSegmentCapsule(end, player.getDuration());
        }
    }

    private void onSegmentCapsuleClick() {
        pokeControls();
        if (handleLearnedCapsuleClick()) return;
        if (segmentActive != null) {
            handleSegment(segmentActive, false);
        }
    }

    private boolean cancelSegmentPrompt() {
        if (segmentActive == null) return false;
        dismissSegment(segmentActive);
        return true;
    }

    /**
     * 第 13 颗胶囊显隐/倒计时（照 A rememberSegmentAction）：当前在片段内
     * 才显示；auto 且未抑制时 5 秒倒计时填充，暂停/面板开着冻结；
     * 取消钮点按本段不再自动。
     */
    private void updateSegmentCapsule(long pos, long dur) {
        if (segmentRow == null) return;
        if (learnedPromptKind > 0) {
            if (!dramaMode && episodeIndex >= 0) { showLearnedCapsule(); return; }
        }
        // 自动倒计时不绑全屏：小窗播放也要自动跳，胶囊只在全屏显示。
        // 旧逻辑非全屏直接 return，详情小窗里智能片头片尾永远不触发。
        if (dramaMode || episodeIndex < 0 || dur <= 0) {
            segmentActive = null;
            main.removeCallbacks(segmentTick);
            hideSegmentRow();
            return;
        }
        if (fullscreen && panelVisible()) { // 面板开着胶囊让位、倒计时冻结
            segmentCountdownLastAt = 0;
            main.removeCallbacks(segmentTick);
            hideSegmentRow();
            return;
        }
        long now = System.currentTimeMillis();
        if (segmentDismissed != null
                && (pos < (Long) segmentDismissed[1] || pos >= (Long) segmentDismissed[2]))
            segmentDismissed = null;
        Object[] active = findActiveSegment(pos);
        if (active != segmentActive) {
            segmentActive = active;
            segmentCountdownMs = 0;
            segmentCountdownLastAt = 0;
        }
        if (active == null) {
            main.removeCallbacks(segmentTick);
            hideSegmentRow();
            return;
        }
        boolean countdown = active != null && canCountDown(active);
        boolean running = countdown && !panelVisible()
                && player != null && player.isPlaying();
        if (running) {
            if (segmentCountdownLastAt > 0)
                segmentCountdownMs += Math.min(150, now - segmentCountdownLastAt);
            segmentCountdownLastAt = now;
            if (segmentCountdownMs >= 5000) {
                Object[] seg = active;
                segmentCountdownMs = 0;
                segmentCountdownLastAt = 0;
                handleSegment(seg, true);
                return;
            }
        } else {
            segmentCountdownLastAt = 0;
        }
        String text;
        int tint;
        {
            String kind = (String) active[0];
            text = kind.equals("next") ? "⏭ 下一集"
                    : "⏭ 跳过" + segmentLabel(kind);
            if (countdown) {
                long remain = Math.max(1, (5000 - segmentCountdownMs + 999) / 1000);
                text += " · " + remain + "秒";
            }
            tint = segmentTint(kind);
            segmentCancelBtn.setVisibility(View.VISIBLE);
            segmentCancelBtn.setContentDescription("取消跳过" + segmentLabel(kind));
        }
        segmentBtn.setText(text);
        segmentBtn.setTextColor(Ui.capsuleTextColor(Color.WHITE));
        if (segmentFillShape != null)
            segmentFillShape.setColor(Color.argb(92,
                    Color.red(tint), Color.green(tint), Color.blue(tint)));
        if (segmentFill != null)
            segmentFill.setLevel(countdown
                    ? (int) Math.min(10000, segmentCountdownMs * 2) : 0);
        // 位置照 A：控件在时进度条上方右对齐，藏栏时右下角
        String layoutKey = controlsVisible ? "chrome" : "idle";
        if (!layoutKey.equals(segmentRow.getTag())) {
            segmentRow.setTag(layoutKey);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)
                    segmentRow.getLayoutParams();
            lp.gravity = Gravity.BOTTOM | Gravity.END;
            if (controlsVisible) lp.setMargins(0, 0, Ui.dp(this, 44), Ui.dp(this, 150));
            else lp.setMargins(0, 0, Ui.dp(this, 16), Ui.dp(this, 16));
            segmentRow.setLayoutParams(lp);
        }
        segmentRow.setVisibility(fullscreen ? View.VISIBLE : View.GONE);
        if (fullscreen) segmentRow.bringToFront();
        main.removeCallbacks(segmentTick);
        main.postDelayed(segmentTick, 100);
    }


    /** 快进/快退提示（照原版 A CinemaHud）：中央胶囊「前进 X 秒 目标/总时长」+进度条，
     *  单按即时 seek；长按 repeat 只累积目标刷提示，松键或停顿 150ms 一次 seek；
     *  步进随连按加速 step*(1+repeat/4)；提示停 900ms 消失。控件隐藏/显示都走这里。 */
    private void seekBy(int direction, int repeat) {
        if (player == null) return;
        long stepMs = seekStepMs() * (1 + repeat / 4);
        long duration = player.getDuration();
        long base = pendingSeekTarget >= 0 ? pendingSeekTarget : player.getCurrentPosition();
        if (pendingSeekTarget < 0) seekLearnFromPos = player.getCurrentPosition();
        long target = base + direction * stepMs;
        segmentManualSeekAt = target;
        for (Object[] seg : smartSegments)
            if (target >= (Long) seg[1] && target < (Long) seg[2])
                segmentSuppressed.add(segmentId(seg));
        if (target < 0) target = 0;
        if (duration > 0 && target > duration) target = duration;
        if (repeat == 0 && pendingSeekTarget < 0) {
            player.seekTo(target);
            if (direction > 0) maybeLearnIntro(seekLearnFromPos, target);
            seekLearnFromPos = -1;
        } else {
            pendingSeekTarget = target;
            main.removeCallbacks(commitSeekRunnable);
            main.postDelayed(commitSeekRunnable, 150);
        }
        if (seekHud != null) {
            seekHud.show(direction > 0, stepMs / 1000, target, duration);
            seekHud.setVisibility(View.VISIBLE);
            seekHud.bringToFront();
        }
        main.removeCallbacks(hideSeekHudRunnable);
        main.postDelayed(hideSeekHudRunnable, 900);
    }

    private void commitPendingSeek() {
        if (pendingSeekTarget >= 0 && player != null) {
            long target = pendingSeekTarget;
            player.seekTo(target);
            if (seekLearnFromPos >= 0 && target > seekLearnFromPos)
                maybeLearnIntro(seekLearnFromPos, target);
        }
        pendingSeekTarget = -1;
        seekLearnFromPos = -1;
    }

    /** 中央快进提示胶囊：半透明黑底细白边（无模糊无阴影），图标字+秒数+目标时间+进度条。 */
    private static class SeekHud extends View {
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private String label = "";
        private float progress = -1f;

        SeekHud(android.content.Context c) { super(c); }

        void show(boolean forward, long seconds, long target, long duration) {
            label = (forward ? "▶▶ 前进 " : "◀◀ 后退 ") + seconds + " 秒  "
                    + fmtStatic(target) + " / " + (duration > 0 ? fmtStatic(duration) : "--:--");
            progress = duration > 0 ? (float) target / duration : -1f;
            requestLayout();
            invalidate();
        }

        private static String fmtStatic(long ms) {
            long s = Math.max(0, ms / 1000);
            if (s >= 3600) return String.format(Locale.ROOT, "%d:%02d:%02d",
                    s / 3600, (s % 3600) / 60, s % 60);
            return String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60);
        }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            paint.setTextSize(Ui.dp(getContext(), Ui.sp(getContext(), 15)));
            int w = (int) paint.measureText(label) + Ui.dp(getContext(), 110 + 36);
            setMeasuredDimension(w, Math.max(Ui.dp(getContext(), 44),
                    (int) Math.ceil(paint.getTextSize() * 1.9f)));
        }

        @Override protected void onDraw(android.graphics.Canvas canvas) {
            int w = getWidth(), h = getHeight();
            paint.setStyle(android.graphics.Paint.Style.FILL);
            paint.setColor(Color.argb(150, 0, 0, 0));
            canvas.drawRoundRect(0, 0, w, h, h / 2f, h / 2f, paint);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(Ui.dp(getContext(), 1));
            paint.setColor(Color.argb(70, 255, 255, 255));
            canvas.drawRoundRect(0, 0, w, h, h / 2f, h / 2f, paint);
            paint.setStyle(android.graphics.Paint.Style.FILL);
            float x = Ui.dp(getContext(), 18);
            if (progress >= 0) {
                float bw = Ui.dp(getContext(), 110), bh = Ui.dp(getContext(), 5);
                float by = h / 2f - bh / 2f;
                paint.setColor(Color.argb(60, 255, 255, 255));
                canvas.drawRoundRect(x, by, x + bw, by + bh, bh / 2f, bh / 2f, paint);
                paint.setColor(Color.WHITE);
                canvas.drawRoundRect(x, by, x + bw * Math.max(0f, Math.min(1f, progress)),
                        by + bh, bh / 2f, bh / 2f, paint);
                x += bw + Ui.dp(getContext(), 12);
            }
            paint.setColor(Color.WHITE);
            paint.setTextSize(Ui.dp(getContext(), Ui.sp(getContext(), 15)));
            android.graphics.Paint.FontMetrics fm = paint.getFontMetrics();
            canvas.drawText(label, x, h / 2f - (fm.ascent + fm.descent) / 2f, paint);
        }
    }

    /** 快进/快退秒数（设置-播放设置 mobile_seek_step 真消费）。 */
    private long seekStepMs() {
        Integer s = Hawk.get("mobile_seek_step", 10);
        return (s == null ? 10 : Math.max(5, Math.min(60, s))) * 1000L;
    }

    private void cancelDanmakuLoad() {
        if (danmakuLoadFuture != null) {
            danmakuLoadFuture.cancel(false);
            danmakuLoadFuture = null;
        }
    }

    /** 关弹幕即停后台数据：搜索/拉取在飞的都取消，回来也不缓存不点亮。 */
    private void cancelDanmakuBackground() {
        danmakuLoadGen++;
        cancelDanmakuLoad();
        DanmakuApi.cancel();
        danmakuLoading = false;
        danmakuReloadPending = false;
        danmakuSearchedKey = "";
        danmakuFailReason = "";
    }

    private void finishDanmakuReload(String msg) {
        if (!danmakuReloadPending) return;
        danmakuReloadPending = false;
        if (!destroyed && !isFinishing())
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    /** 重新加载弹幕（单独按钮）：开着才清本集缓存真重搜/真重拉一次；
     *  关着后台不走数据，直接提示不发起。开始和结果都给提示，
     *  不许点了没反应分不清真假。 */
    private void reloadDanmaku() {
        if (!danmakuWantedOn()) {
            Toast.makeText(this, "弹幕关着，不重载", Toast.LENGTH_SHORT).show();
            return;
        }
        danmakuReloadPending = true;
        Toast.makeText(this, "正在重载弹幕…", Toast.LENGTH_SHORT).show();
        danmakuLoadGen++;
        cancelDanmakuLoad();
        danmakuLoading = false;
        danmakuSearchedKey = "";
        danmakuFailReason = "";
        if (wsDanmaku != null) wsDanmaku.close();
        danmaku.setLiveActive(false);
        danmaku.setData(null);
        danmaku.setEnabled2(false);
        toggleDanmaku(true);
        // 同步就返回且没在加载 = 没真发起（没配服务），当场说清
        if (danmakuReloadPending && !danmakuLoading && !danmaku.hasData()) {
            finishDanmakuReload("没配弹幕服务，重载不了");
        }
        syncDock();
    }

    private void toggleDanmaku() { toggleDanmaku(false); }

    private void toggleDanmaku(boolean quiet) {
        // 自动路径（进集预搜/重载）关着直接不走数据：不搜、不拉、不连 WS
        if (quiet && !danmakuWantedOn()) return;
        if (danmakuLoading && !danmaku.isEnabled2() && !quiet) {
            boolean turnOn = danmakuUserOff || !DanmuHelper.isOpen();
            danmakuUserOff = !turnOn;
            DanmuHelper.setOpen(turnOn);
            if (!turnOn) {
                cancelDanmakuBackground();
                if (wsDanmaku != null) wsDanmaku.close();
                danmaku.setLiveActive(false);
                danmaku.setEnabled2(false);
            }
            syncDock();
            return;
        }
        if (danmaku.isEnabled2() && !quiet) {
            // 关只藏：已搜到的数据留着，再开直接显不重搜（WS 除外须重连）
            // 手动关掉必须落全局开关：只记本页 danmakuUserOff 的话，退出重进/
            // 换房重连时 DANMU_OPEN 还是开，WS 一连上就自己打开（Koh 真机报）。
            // 手动开写 setOpen(true)，手动关对称写 setOpen(false)。
            if (!quiet) {
                danmakuUserOff = true;
                DanmuHelper.setOpen(false);
            }
            cancelDanmakuBackground();
            if (wsDanmaku != null) wsDanmaku.close();
            danmaku.setLiveActive(false);
            danmaku.setEnabled2(false);
            syncDock();
            return;
        }
        // 自动路径（quiet）只在开着时后台预搜备好；关着上面已直接返回，
        // 后台不走数据，手动点开才现搜。
        if (!quiet) {
            danmakuUserOff = false;
            // 手动开弹幕即视为打开总开关，别因 danmu_open 关着误报未配置
            DanmuHelper.setOpen(true);
        }
        // WS 弹幕关过又开：旧条目还在但连接已断，必须重连不能只亮层
        boolean wsNeedsReconnect = WsDanmakuService.normalizeWsUrl(episodeDanmakuUrl) != null
                && (wsDanmaku == null || !wsDanmaku.isConnected());
        if (danmaku.hasData() && !wsNeedsReconnect) {
            if (danmakuWantedOn()) danmaku.setEnabled2(true);
            syncDock();
            return;
        }
        // 本集自带弹幕（播放结果 danmaku/danmu）优先直载，不依赖弹幕服务配置
        if (!TextUtils.isEmpty(episodeDanmakuUrl)) {
            loadDanmakuUrl(episodeDanmakuUrl, quiet);
            return;
        }
        // 本集没自带弹幕走搜索：上一集的 WS 连接先断，不串台
        if (wsDanmaku != null) wsDanmaku.close();
        danmaku.setLiveActive(false);
        if (!DanmakuApi.canSearch()) return;
        String ep = episodeName();
        String searchKey = lineIndex + ":" + episodeIndex + ":" + ep;
        if (searchKey.equals(danmakuSearchedKey) && !danmakuFailReason.isEmpty()) {
            syncDock(); // 本集搜过没找到：开关照翻，不重搜不弹提示
            return;
        }
        danmakuSearchedKey = searchKey;
        danmakuFailReason = "";
        final int epAtSearch = episodeIndex;
        final int lineAtSearch = lineIndex;
        final int gen = ++danmakuLoadGen;
        danmakuLoading = true; // 后台搜，不弹重新加载窗/胶囊提示
        // 集号走设置里的集号匹配规则（自定义+预制8条，含 S01E01 文件名），
        // 集名认不出再从片名文件名里认，认出拼「第N集」给弹幕搜索
        int epNo = EpisodeNumbers.parse(ep);
        if (epNo <= 0) epNo = EpisodeNumbers.parse(vodName);
        String epForDanmaku = epNo > 0 ? "第" + epNo + "集" : ep;
        DanmakuApi.search(vodName, epForDanmaku, new DanmakuApi.SearchCallback() {
            @Override public void onFound(String url) {
                // 换集/换线路/已关弹幕，旧回调作废，不再拉数据
                if (gen != danmakuLoadGen || !danmakuWantedOn()) return;
                if (episodeIndex == epAtSearch && lineIndex == lineAtSearch)
                    loadDanmakuUrl(url, quiet);
                else danmakuLoading = false;
            }
            @Override public void onNotFound() { onNotFound("没找到弹幕"); }
            @Override public void onNotFound(String reason) {
                if (gen != danmakuLoadGen) return;
                danmakuLoading = false;
                danmakuFailReason = reason == null || reason.isEmpty() ? "没找到弹幕" : reason;
                finishDanmakuReload("重载完成：" + danmakuFailReason);
                syncDock();
            }
        });
    }

    /** 直载弹幕地址/内联 XML（本集自带源、内置搜索回的 XML 都走这里）。 */
    private void loadDanmakuUrl(String url, boolean quiet) {
        if (!danmakuWantedOn()) return; // 关着不拉数据、不连 WS
        final int epAtSearch = episodeIndex;
        final int lineAtSearch = lineIndex;
        // WS 实时弹幕（星河共影等源自带 ws://）：连上持续收，逐条推入弹幕层，
        // 不走 http 拉取（旧版拿 ws 地址当 http 拉必失败，弹幕永远出不来）
        if (WsDanmakuService.normalizeWsUrl(url) != null) {
            // 关着就不连：连接动作本身不许把开关打开（旧版无条件 connect+
            // setEnabled2(true)，自动路径漏进来就会自己亮）
            if (!danmakuWantedOn()) {
                if (wsDanmaku != null) wsDanmaku.close();
                danmaku.setLiveActive(false);
                danmaku.setEnabled2(false);
                syncDock();
                return;
            }
            if (wsDanmaku == null) {
                wsDanmaku = new WsDanmakuService(new WsDanmakuService.Listener() {
                    @Override public void onDanmaku(String content, int mode, int colorRgb) {
                        if (destroyed || danmakuUserOff || !danmaku.isEnabled2()) return;
                        danmaku.addLiveDanmaku(content, mode, colorRgb);
                    }
                    @Override public void onState(String msg) {
                        if (!destroyed && !wsDanmakuQuiet)
                            Toast.makeText(DetailActivity.this, msg, Toast.LENGTH_SHORT).show();
                    }
                });
            }
            wsDanmakuQuiet = true; // 开弹幕不弹连接提示
            danmakuLoading = false;
            danmaku.setData(null);
            wsDanmaku.connect(url);
            danmaku.setLiveActive(true);
            danmaku.setEnabled2(true);
            finishDanmakuReload("弹幕已重载，正在重新连接");
            syncDock();
            return;
        }
        if (wsDanmaku != null) wsDanmaku.close();
        danmaku.setLiveActive(false);
        final int gen = ++danmakuLoadGen;
        cancelDanmakuLoad();
        danmakuLoading = true; // 后台加载，不弹提示
        danmakuLoadFuture = DANMAKU_POOL.submit(() -> {
            try {
                if (gen != danmakuLoadGen) return; // 排队时已换集，不拉了
                String text = url.trim();
                String xml = text.startsWith("<") ? text : DanmakuApi.httpGetString(text);
                if (gen != danmakuLoadGen) return;
                Danmu data = Danmu.fromXml(xml);
                main.post(() -> {
                    if (gen != danmakuLoadGen) return; // 已取消，回来不亮
                    danmakuLoading = false;
                    if (destroyed || isFinishing() || episodeIndex != epAtSearch
                            || lineIndex != lineAtSearch) return;
                    danmaku.setData(data); // 缓存住，再开直接显
                    if (danmaku.hasData() && danmakuWantedOn()) danmaku.setEnabled2(true);
                    int count = data == null || data.getData() == null
                            ? 0 : data.getData().size();
                    finishDanmakuReload(count > 0
                            ? "弹幕已重载：" + count + "条"
                            : "重载完成：弹幕是空的");
                    syncDock();
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (gen != danmakuLoadGen) return;
                    danmakuLoading = false;
                    finishDanmakuReload("弹幕重载失败");
                });
            }
        });
    }

    private String episodeName() {
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = episodes();
        if (episodeIndex >= 0 && episodeIndex < eps.size()) return eps.get(episodeIndex).name;
        return "";
    }

    // ------------------------------------------------------------ 跳过片头/片尾（照现版）
    private SharedPreferences skipPrefs() {
        return getSharedPreferences("feiplay_skip", MODE_PRIVATE);
    }

    private String skipKey() {
        String name = vodName == null ? "" : vodName.split(" · ")[0].trim();
        return name.isEmpty() ? String.valueOf(vodId) : name;
    }

    private void loadSkip() {
        String key = skipKey();
        if (key.equals(skipLoadedFor)) return;
        skipLoadedFor = key;
        skipIntro = skipPrefs().getInt("intro_" + key, 0);
        skipOutro = skipPrefs().getInt("outro_" + key, 0);
        skipBaselineDurSec = skipPrefs().getInt("dur_" + key, 0);
        if (skipIntro == 0 && skipOutro == 0) {
            // 照 A 键名兜底：备份恢复/原版存的 mobile_skip_* 也认
            Integer hi = Hawk.get("mobile_skip_intro_" + key, 0);
            Integer ho = Hawk.get("mobile_skip_outro_" + key, 0);
            skipIntro = hi == null ? 0 : hi;
            skipOutro = ho == null ? 0 : ho;
        }
    }

    private void setSkip(int intro, int outro) {
        skipIntro = Math.max(0, Math.min(600, intro));
        skipOutro = Math.max(0, Math.min(600, outro));
        skipPrefs().edit()
                .putInt("intro_" + skipKey(), skipIntro)
                .putInt("outro_" + skipKey(), skipOutro)
                .apply();
        Hawk.put("mobile_skip_intro_" + skipKey(), skipIntro);
        Hawk.put("mobile_skip_outro_" + skipKey(), skipOutro);
        introApplied = false;
        long dur = player == null ? 0 : player.getDuration();
        long pos = player == null ? 0 : player.getCurrentPosition();
        outroStopped = skipOutro > 0 && dur > 0 && pos >= dur - skipOutro * 1000L;
        syncDock();
    }

    private long opEdLimitMs(long dur) {
        if (dur < 15 * 60_000L) return 3 * 60_000L;
        if (dur < 30 * 60_000L) return 6 * 60_000L;
        return 10 * 60_000L;
    }

    private int learnedSkipMode(boolean intro) {
        Integer v = Hawk.get(intro ? "learn_skip_intro_mode"
                : "learn_skip_outro_mode", 2);
        return v == null ? 2 : Math.max(0, Math.min(2, v));
    }

    private boolean skipDurationMismatch(long durMs) {
        if (skipBaselineDurSec <= 0 || durMs <= 0) return false;
        long diff = Math.abs(durMs / 1000 - skipBaselineDurSec);
        return diff > Math.max(180L, skipBaselineDurSec * 15L / 100L);
    }

    private void recordSkipBaseline(long durMs) {
        if (durMs <= 0) return;
        skipBaselineDurSec = (int) (durMs / 1000);
        skipPrefs().edit().putInt("dur_" + skipKey(), skipBaselineDurSec).apply();
    }

    /** 自己学片头：没设过时，用户从开头附近一次快进落到片头区内，就记落点。 */
    private void maybeLearnIntro(long fromPos, long targetPos) {
        if (skipIntro > 0 || player == null || episodeIndex < 0) return;
        long dur = player.getDuration();
        if (dur <= 0 || fromPos < 0 || fromPos > 120_000L) return;
        if (targetPos - fromPos < 20_000L || targetPos > opEdLimitMs(dur)) return;
        int seconds = Math.max(1, (int) ((targetPos + 500) / 1000));
        recordSkipBaseline(dur);
        setSkip(seconds, skipOutro);
        introApplied = true; // 本集已手动跳过，不再自动跳一次
        Toast.makeText(this, "已记住片头 " + fmt(seconds * 1000L)
                + "，下一集自动跳过", Toast.LENGTH_LONG).show();
    }

    /** 自己学片尾：没设过时，用户在片尾区手动切下一集，就记还剩多久。 */
    private void maybeLearnOutro() {
        if (skipOutro > 0 || player == null || episodeIndex < 0) return;
        long pos = player.getCurrentPosition(), dur = player.getDuration();
        if (dur <= 0 || pos <= 0) return;
        long remain = dur - pos;
        if (remain <= 0 || remain > opEdLimitMs(dur)) return;
        int seconds = Math.max(1, (int) ((remain + 500) / 1000));
        recordSkipBaseline(dur);
        setSkip(skipIntro, seconds);
        outroStopped = true;
        Toast.makeText(this, "已记住片尾 " + fmt(seconds * 1000L)
                + "，以后到点自动跳", Toast.LENGTH_LONG).show();
    }

    private void showLearnedCapsule() {
        if (segmentRow == null || segmentBtn == null) return;
        if (learnedPromptKind == 0) return;
        segmentBtn.setText(learnedPromptKind == 1 ? "⏭ 跳过片头" : "⏭ 跳过片尾 · 下一集");
        segmentBtn.setTextColor(Ui.capsuleTextColor(Color.WHITE));
        if (segmentFill != null) segmentFill.setLevel(0);
        if (segmentCancelBtn != null)
            segmentCancelBtn.setVisibility(View.VISIBLE);
        String layoutKey = controlsVisible ? "chrome" : "idle";
        segmentRow.setTag(layoutKey);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)
                segmentRow.getLayoutParams();
        lp.gravity = Gravity.BOTTOM | Gravity.END;
        if (controlsVisible) lp.setMargins(0, 0, Ui.dp(this, 44), Ui.dp(this, 150));
        else lp.setMargins(0, 0, Ui.dp(this, 16), Ui.dp(this, 16));
        segmentRow.setLayoutParams(lp);
        segmentRow.setVisibility(fullscreen ? View.VISIBLE : View.GONE);
        if (fullscreen) segmentRow.bringToFront();
        main.removeCallbacks(segmentTick);
        main.postDelayed(segmentTick, 250);
    }

    private boolean handleLearnedCapsuleClick() {
        if (learnedPromptKind == 1 && player != null) {
            learnedPromptKind = 0;
            introApplied = true;
            player.seekTo(skipIntro * 1000L);
            hideSegmentRow();
            return true;
        }
        if (learnedPromptKind == 2) {
            learnedPromptKind = 0;
            outroStopped = true;
            hideSegmentRow();
            int next = episodeIndex < episodes().size() - 1 ? episodeIndex + 1 : -1;
            if (next >= 0 && Hawk.get("mobile_auto_next", true)) playEpisode(next);
            else if (player != null) player.pause();
            return true;
        }
        return false;
    }

    private boolean dismissLearnedPrompt() {
        if (learnedPromptKind == 0) return false;
        if (learnedPromptKind == 1) introApplied = true;
        else outroStopped = true;
        learnedPromptKind = 0;
        hideSegmentRow();
        return true;
    }

    private void captureSkipIntro() {
        long pos = Math.max(0, player.getCurrentPosition());
        long dur = Math.max(0, player.getDuration());
        if (pos <= 0 || dur <= 0) {
            Toast.makeText(this, "还没开始播放，截取不到当前位置", Toast.LENGTH_SHORT).show();
            return;
        }
        long limit = opEdLimitMs(dur);
        if (pos > limit) {
            Toast.makeText(this, "片头只能在前 " + (limit / 60_000L) + " 分钟内设置，当前 "
                    + fmt(pos), Toast.LENGTH_SHORT).show();
            return;
        }
        int seconds = Math.max(1, (int) ((pos + 500) / 1000));
        recordSkipBaseline(dur);
        setSkip(seconds, skipOutro);
        Toast.makeText(this, "已设置跳过片头 " + fmt(seconds * 1000L)
                        + (learnedSkipMode(true) == 2 ? "，下一集自动跳过"
                                : learnedSkipMode(true) == 1 ? "，下一集会提示跳过"
                                : "，自动跳片头已关"),
                Toast.LENGTH_SHORT).show();
    }

    private void captureSkipOutro(boolean jumpAfter) {
        long pos = Math.max(0, player.getCurrentPosition());
        long dur = Math.max(0, player.getDuration());
        if (pos <= 0 || dur <= pos) {
            Toast.makeText(this, "还没开始播放，截取不到当前位置", Toast.LENGTH_SHORT).show();
            return;
        }
        long remain = dur - pos;
        long limit = opEdLimitMs(dur);
        if (remain > limit) {
            Toast.makeText(this, "片尾只能在最后 " + (limit / 60_000L) + " 分钟内设置，当前还剩 "
                    + fmt(remain), Toast.LENGTH_SHORT).show();
            return;
        }
        int seconds = Math.max(1, (int) ((remain + 500) / 1000));
        recordSkipBaseline(dur);
        setSkip(skipIntro, seconds);
        outroStopped = true; // 防截取后、跳集前 tick 的自动跳重复触发
        Toast.makeText(this, "已设置跳过片尾 " + fmt(seconds * 1000L)
                + (jumpAfter ? "，直接下一集"
                        : learnedSkipMode(false) == 2 ? "，以后到点自动跳"
                                : learnedSkipMode(false) == 1 ? "，以后到点会提示"
                                : "，自动跳片尾已关"),
                Toast.LENGTH_SHORT).show();
    }

    private void adjustSkipIntro(int delta) {
        int next = Math.max(0, Math.min(600, skipIntro + delta));
        if (next == skipIntro) return;
        setSkip(next, skipOutro);
        Toast.makeText(this, next > 0 ? "跳过片头 " + fmt(next * 1000L) : "已清除跳过片头",
                Toast.LENGTH_SHORT).show();
    }

    private void adjustSkipOutro(int delta) {
        int next = Math.max(0, Math.min(600, skipOutro + delta));
        if (next == skipOutro) return;
        setSkip(skipIntro, next);
        if (next > 0) outroStopped = true;
        Toast.makeText(this, next > 0 ? "跳过片尾 " + fmt(next * 1000L) : "已清除跳过片尾",
                Toast.LENGTH_SHORT).show();
    }

    private void clearSkipIntro() {
        if (skipIntro <= 0) return;
        setSkip(0, skipOutro);
        Toast.makeText(this, "已清除跳过片头", Toast.LENGTH_SHORT).show();
    }

    private void clearSkipOutro() {
        if (skipOutro <= 0) return;
        setSkip(skipIntro, 0);
        Toast.makeText(this, "已清除跳过片尾", Toast.LENGTH_SHORT).show();
    }

    /** 到点自动跳：片头起播后跳过去（已播过不回跳）；片尾进区间续下一集，无下一集暂停。 */
    private void autoSkip(long pos, long dur) {
        // 照 A PlayerSession.syncProgress：手动设的片头/片尾到点自动跳，
        // 不被智能匹配开关总闸关掉（智能片段的拉取/套用另有开关把门）。
        // 旧版总闸默认关，片尾不瞬切无缝队列、字幕表播完才换集。
        // 暂停/后台绝不自动跳：片尾区暂停时旧逻辑会自己起播下一集
        if (episodeIndex < 0 || !resumed || destroyed
                || player == null || !player.isPlaying()) return;
        // 片头不依赖总时长：HLS 时长未定（dur<=0）时旧逻辑整段跳过，
        // 等时长回来位置已过片头就再也不跳——自动片头不好使即此。
        if (!introApplied && skipIntro > 0 && player != null
                && player.getPlaybackState() == Player.STATE_READY) {
            if (pos >= skipIntro * 1000L + 500) {
                introApplied = true;
                if (learnedPromptKind == 1) { learnedPromptKind = 0; hideSegmentRow(); }
            } else if (pos > 300) {
                int mode = learnedSkipMode(true);
                if (mode == 0) {
                    introApplied = true;
                } else if (mode == 1 || skipDurationMismatch(dur)) {
                    if (learnedPromptKind != 1) {
                        learnedPromptKind = 1;
                        if (skipDurationMismatch(dur))
                            Toast.makeText(this, "这集时长和记住的不一样，先不自动跳片头",
                                    Toast.LENGTH_LONG).show();
                    }
                    showLearnedCapsule();
                } else {
                    introApplied = true;
                    player.seekTo(skipIntro * 1000L);
                }
            }
        }
        if (dur > 0 && skipOutro > 0 && !outroStopped
                && pos >= dur - skipOutro * 1000L) {
            int mode = learnedSkipMode(false);
            if (mode == 0) { outroStopped = true; return; }
            if (mode == 1 || skipDurationMismatch(dur)) {
                if (learnedPromptKind != 2) {
                    learnedPromptKind = 2;
                    if (skipDurationMismatch(dur))
                        Toast.makeText(this, "这集时长和记住的不一样，先不自动跳片尾",
                                Toast.LENGTH_LONG).show();
                }
                showLearnedCapsule();
                return;
            }
            outroStopped = true;
            boolean autoNext = Hawk.get("mobile_auto_next", true);
            int next = episodeIndex < episodes().size() - 1 ? episodeIndex + 1 : -1;
            if (autoNext && next >= 0) {
                playEpisode(next);
            } else {
                player.pause();
                Toast.makeText(this, "已到片尾", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        // 照 A：设了片头没设片尾且下一集已无缝入队时，临近尾帧直接瞬切到
        // 下一集片头后，不闪片头帧。32 位 tick 1 秒一拍，窗口放宽到
        // 1600ms 保命中（64 位 750ms 照旧），下面还有精确定时兜底。
        long seamlessWindow = Ui.lite32() ? 1600 : 750;
        if (dur > 2000 && skipOutro == 0 && skipIntro > 0 && !outroStopped
                && learnedSkipMode(false) == 2
                && preloadQueued && preloadIdx >= 0 && preloadIdx != episodeIndex
                && pos >= dur - seamlessWindow && Hawk.get("mobile_auto_next", true)) {
            outroStopped = true;
            playEpisode(preloadIdx);
            return;
        }
        // 片尾/无缝触发点精确定时：tick 一拍间隔内位置可能直接跳过
        // 触发窗口（32 位 1 秒×倍速），临近 3 秒时按剩余时长排一次
        // 到点检查，不靠下一拍碰运气。
        if (dur > 0 && !outroStopped) {
            long trigger = -1;
            if (skipOutro > 0) trigger = dur - skipOutro * 1000L;
            else if (skipIntro > 0 && preloadQueued && preloadIdx >= 0
                    && preloadIdx != episodeIndex)
                trigger = dur - seamlessWindow;
            if (trigger > pos && trigger - pos <= 3000L * Math.max(1f, speed)
                    && skipCheckScheduledFor != trigger) {
                skipCheckScheduledFor = trigger;
                main.removeCallbacks(skipCheck);
                main.postDelayed(skipCheck,
                        Math.max(30, (long) ((trigger - pos) / Math.max(0.25f, speed))));
            }
        }
    }

    // ------------------------------------------------------------ 播放器与数据
    /** 播放恢复后清错误：错误文案/状态行/全屏顶栏旧错误一并清，
     *  不许播起来了顶栏还挂着旧错误。状态行只清自己写的那句错误，
     *  不覆盖解析中/正在播放等新状态。 */
    private void clearPlayError() {
        if (playErrorText.isEmpty()) return;
        String old = playErrorText;
        playErrorText = "";
        if (statusTv != null && old.equals(String.valueOf(statusTv.getText())))
            statusTv.setText(episodeIndex >= 0
                    ? "正在播放：" + episodeName() : "");
        if (chromeStatus != null && player != null && fullscreen
                && controlsVisible)
            updateChrome(player.getCurrentPosition(), player.getDuration());
        else if (chromeStatus != null
                && old.equals(String.valueOf(chromeStatus.getText()))) {
            chromeStatus.setText("");
            chromeStatus.setVisibility(View.GONE);
        }
    }

    private void initPlayer() {
        // 解码真消费：MobileDecodeTrackSelector 按 mobile_exo_*_decode 选系统/FFmpeg 渲染器
        MobileDecodeTrackSelector decodeSelector = new MobileDecodeTrackSelector(this);
        decodeSelector.setDecodeModes(audioDecodeMode(), videoDecodeMode());
        trackSelector = decodeSelector;
        // 与 player 模块 ExoMediaPlayer 同款：扩展渲染器兜底（ffmpeg 音频等）+
        // 解码回退 + Dolby Vision 输出策略（mobile_exo_dv_output：0 自动 2 兼容）
        DefaultRenderersFactory renderers = new DefaultRenderersFactory(this)
                .setEnableDecoderFallback(true)
                .setDolbyVisionOutputPolicy(dvMode())
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
        player = new ExoPlayer.Builder(this, renderers)
                .setTrackSelector(trackSelector)
                .setLoadControl(Ui.playerLoadControl())
                .build();
        // 与其他应用互斥真消费（mobile_audio_focus）：开时 ExoPlayer 管音频焦点，
        // 其他应用出声/来电自动暂停或压低；关时不抢焦点。
        player.setAudioAttributes(new androidx.media3.common.AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                Prefs.bool("mobile_audio_focus", true));
        bindRenderView();
        player.addListener(new Player.Listener() {
            @Override public void onIsPlayingChanged(boolean isPlaying) {
                if (isPlaying) clearPlayError(); // 真播起来即恢复，旧错误清掉
                if (isPlaying && resumed && !destroyed) {
                    // 暂停降拍后播起来立刻恢复 tick/观看采样节奏
                    main.removeCallbacks(tick);
                    main.post(tick);
                    main.removeCallbacks(watchTick);
                    main.post(watchTick);
                }
                syncDock();
                syncPlayingLabels(); // 续播/播放中文案随播放状态切
            }
            @Override public void onVideoSizeChanged(@NonNull androidx.media3.common.VideoSize size) {
                // 竖屏短剧保比例居中（两侧黑边），不拉伸铺满
                videoW = size.width; videoH = size.height;
                applySurfaceAspect();
                syncChromeTitle();
            }
            @Override public void onPlayerError(@NonNull androidx.media3.common.PlaybackException e) {
                if (destroyed) return;
                lastErrorDiag = describePlayerError(e);
                // 无缝队列出错恢复（照 A ExoMediaPlayer.onPlayerError）：
                // 队列里下一集预读报错不能把正在播的本集一起判死。
                if (preloadQueued && preloadIdx >= 0 && preloadIdx != episodeIndex
                        && player != null) {
                    int failedIdx = preloadIdx;
                    long pos = Math.max(0, player.getCurrentPosition());
                    long dur = player.getDuration();
                    boolean nearEnd = dur > 0 && pos >= dur - 2000;
                    notePreloadFailure(failedIdx);
                    cancelPreload();
                    if (nearEnd && seamlessRecoveredIdx != failedIdx) {
                        // 已到尾：新鲜重解析下一集起播，不用坏掉的预载地址
                        seamlessRecoveredIdx = failedIdx;
                        playEpisode(failedIdx);
                        return;
                    }
                    if (!nearEnd) {
                        // 本集没播完：摘队列保活本集，退避后重新预载
                        player.seekTo(pos);
                        player.prepare();
                        player.play();
                        return;
                    }
                }
                // 刚无缝接力过来起播即出错（签名过期等）：同集重解析恢复一次
                if (seamlessAdoptedIdx == episodeIndex && episodeIndex >= 0
                        && seamlessRecoveredIdx != episodeIndex && player != null
                        && player.getCurrentPosition() <= 3000) {
                    seamlessRecoveredIdx = episodeIndex;
                    seamlessAdoptedIdx = -1;
                    playEpisode(episodeIndex, true);
                    return;
                }
                // 出错恢复阶梯（照上游）：先等播放器自己恢复一小会儿，
                // 不行同源同线路重新解析一次，再不行按自动换源开关换源；
                // 开关关才弹错提示手动。防无限重试：每阶只走一次，
                // 稳定播放 10 秒后阶梯重置（checkPlayWatchdog）。
                if (episodeIndex >= 0) {
                    handlePlayError();
                    return;
                }
                String msg = "播放出错，可按刷新或换线路" + diagSuffix();
                playErrorText = msg;
                statusTv.setText(msg);
                // 全屏时 statusTv 在底下看不见：弹提示并唤出控件栏，错误不许静默黑屏
                Toast.makeText(DetailActivity.this, msg, Toast.LENGTH_LONG).show();
                if (fullscreen) {
                    setControlsVisible(true);
                    if (chromeStatus != null) {
                        chromeStatus.setText(msg);
                        chromeStatus.setVisibility(View.VISIBLE);
                    }
                }
            }
            @Override public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_READY) clearPlayError();
                if (state == Player.STATE_READY && !playerBgStarted) {
                    playerBgStarted = true;
                    refreshPlayerBg();
                }
                if (state == Player.STATE_READY)
                    fetchSmartSegments(player.getDuration());
                if (state == Player.STATE_READY) {
                    awaitingStart = false;
                    bufferingSince = 0;
                }
                if (state == Player.STATE_READY && resumePos > 0) {
                    // 续播落点主路径已随起播请求带起始位置（startPlayback），
                    // 这里只作兜底：位置贴尾/超尾时钳回留余量处，
                    // 已落在目标附近（±2 秒）不动，不闪、不二次跳。
                    // 直播流不 seek：历史位置 seek 进去会重开连接/卡死。
                    if (episodeIndex == resumeForEpisode
                            && !player.isCurrentMediaItemLive()
                            && Math.abs(player.getCurrentPosition() - resumePos) > 2000) {
                        // 续播钳制近片尾留余量：位置贴尾/超尾不直接
                        // seek 到结尾触发跳下一集，至少留 10 秒
                        // （设了片尾跳过再多留片尾段+5 秒），余量
                        // 不超过片长一半，短片不被钳回开头。
                        long dur = player.getDuration();
                        long target = resumePos;
                        if (dur > 0) {
                            long margin = Math.max(10_000L,
                                    skipOutro > 0 ? skipOutro * 1000L + 5_000L : 0);
                            margin = Math.min(margin, dur / 2);
                            target = Math.min(target, Math.max(0, dur - margin));
                        }
                        player.seekTo(target);
                    }
                    resumePos = 0;
                    resumeForEpisode = -1;
                }
                if (state == Player.STATE_ENDED && episodeIndex >= 0) {
                    if (Hawk.get("mobile_auto_next", true)) {
                        if (episodeIndex < episodes().size() - 1) playEpisode(episodeIndex + 1);
                        else statusTv.setText("播放结束");
                    } else statusTv.setText("播放结束");
                }
            }
            @Override public void onMediaItemTransition(MediaItem item, int reason) {
                // L3 无缝接力：播放列表自动切到预载的下一集（或跳片尾手动 seek 过去）
                if (preloadQueued && preloadIdx >= 0 && preloadIdx != episodeIndex
                        && (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                        || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)) {
                    int prev = episodeIndex;
                    episodeIndex = preloadIdx;
                    seamlessAdoptedIdx = episodeIndex;
                    awaitingStart = false;
                    bufferingSince = 0;
                    // seek 接力已落片头后，不再二次跳；自然接力从 0 起照常跳片头
                    introApplied = skipIntro > 0
                            && reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK;
                    outroStopped = false;
                    playStartedAt = System.currentTimeMillis();
                    playErrorText = "";
                    cancelPendingSubtitle();
                    // 状态交接：地址/请求头/画质/外挂字幕/本集源弹幕全换成预载集的，
                    // 不许还挂着上一集的（画质面板、地址复制、弹幕都会串）
                    currentPlayUrl = preloadUrl == null ? "" : preloadUrl;
                    currentPlayHeaders = preloadHeaders;
                    qualityOptions.clear();
                    qualityOptions.addAll(preloadQualities);
                    qualityOptionHeaders.clear();
                    qualityOptionHeaders.addAll(preloadQualityHeaders);
                    qualityIndex = preloadQualityIndex;
                    if (qualityIndex >= 0 && qualityIndex < qualityOptions.size())
                        preferredQualityName = qualityOptions.get(qualityIndex)[0];
                    externalSubs.clear();
                    externalSubs.addAll(preloadSubs);
                    episodeDanmakuUrl = preloadDanmakuUrl;
                    lastPreloadHitSummary = precacheBytes > 0
                            ? String.format(java.util.Locale.US, "无缝衔播 · 预缓 %.1f MB", precacheBytes / (1024.0 * 1024.0))
                            : "无缝衔播";
                    clearPreloadState();
                    showSeamlessTip();
                    if (prev >= 0 && prev < episodes().size())
                        episodeAdapter.notifyItemChanged(dramaMode ? prev : dispPos(prev));
                    if (episodeIndex < episodes().size())
                        episodeAdapter.notifyItemChanged(dramaMode ? episodeIndex : dispPos(episodeIndex));
                    scrollEpisodeIntoView(episodeIndex); // 无缝接力后合集跟上当前集
                    syncPlayingLabels();
                    statusTv.setText("正在播放：" + episodeName());
                    danmaku.setData(null);
                    danmaku.setEnabled2(false);
                    toggleDanmaku(true); // 后台预搜一次备好，点开只是开关直接显
                    subtitleTv.setText("");
                    resetSmartSegments();
                    saveHistory();
                    syncDock();
                    // 照 A：摘掉已播完的旧集，连续接力队列长度恒定不越积越长
                    try {
                        int cur = player.getCurrentMediaItemIndex();
                        if (cur > 0) player.removeMediaItems(0, cur);
                    } catch (Throwable ignored) {}
                }
            }
            @Override public void onTracksChanged(@NonNull Tracks tracks) {
                int count = 0;
                for (Tracks.Group g : tracks.getGroups()) {
                    if (g.getType() == C.TRACK_TYPE_AUDIO) count += g.length;
                }
                audioTrackCount = count;
                syncDock();
            }
            @Override public void onCues(@NonNull CueGroup cueGroup) {
                if (!subtitleOn) return;
                StringBuilder sb = new StringBuilder();
                for (Cue cue : cueGroup.cues) {
                    if (cue.text != null) {
                        if (sb.length() > 0) sb.append('\n');
                        sb.append(cue.text);
                    }
                }
                String cueText = sb.toString();
                // 新字幕到先取消上一条待显示的延后字幕，免得旧句盖新句/关字幕后还冒出来
                cancelPendingSubtitle();
                if (cueText.isEmpty()) { subtitleTv.setText(""); return; }
                if (subtitleDelayMs > 0) {
                    pendingSubtitleCue = () -> {
                        pendingSubtitleCue = null;
                        if (subtitleOn && !destroyed) subtitleTv.setText(cueText);
                    };
                    main.postDelayed(pendingSubtitleCue, subtitleDelayMs);
                } else subtitleTv.setText(cueText);
            }
        });
    }


    // ------------------------------------------------------------ 收藏/历史（真实读写 Room）
    private VodInfo buildVodInfo() {
        VodInfo info = new VodInfo();
        info.id = vodId;
        info.name = vodName;
        info.pic = detail != null && !TextUtils.isEmpty(detail.pic) ? detail.pic : vodPic;
        info.note = detail != null ? detail.note : "";
        info.sourceKey = sourceKey;
        info.playFlag = lineIndex >= 0 && lineIndex < lines().size() ? lines().get(lineIndex).flag : "";
        info.playIndex = Math.max(episodeIndex, 0);
        info.watchedEpisodeIndex = episodeIndex;
        info.watchedEpisodeName = episodeName();
        info.watchedEpisodeCount = episodes().size();
        if (player != null) {
            info.playPosition = Math.max(player.getCurrentPosition(), 0);
            long dur = player.getDuration();
            info.totalDuration = dur > 0 ? dur : 0;
        }
        return info;
    }

    private void saveHistory() {
        if (TextUtils.isEmpty(sourceKey) || TextUtils.isEmpty(vodId) || episodeIndex < 0) return;
        // 片名还没回来就别写：空名记录会被历史页过滤掉，等于把原记录覆盖没了
        if (TextUtils.isEmpty(vodName)
                && (detail == null || TextUtils.isEmpty(detail.name))) return;
        VodInfo info = buildVodInfo();
        if (TextUtils.isEmpty(info.name) && detail != null) info.name = detail.name;
        new Thread(() -> {
            try {
                // 起播位置 0 不覆盖上次进度：真播起来位置>0 才写新
                // 位置；位置还是 0（刚起播/无缝接力/退页太快）保留旧
                // 记录的集+位置整套，不把进度清零也不串到新集上。
                if (info.playPosition <= 0) {
                    VodInfo old = RoomDataManger.getVodInfo(sourceKey, vodId);
                    if (old != null && old.playPosition > 0) {
                        info.playPosition = old.playPosition;
                        if (info.totalDuration <= 0)
                            info.totalDuration = old.totalDuration;
                        info.playIndex = old.playIndex;
                        info.watchedEpisodeIndex = old.watchedEpisodeIndex;
                        info.watchedEpisodeName = old.watchedEpisodeName;
                        if (TextUtils.isEmpty(info.playFlag))
                            info.playFlag = old.playFlag;
                    }
                }
                RoomDataManger.insertVodRecord(sourceKey, info);
            } catch (Throwable ignored) {}
        }, "save-history").start();
    }

    private void refreshCollectState() {
        new Thread(() -> {
            boolean saved = false;
            try {
                saved = AppDataManager.get().getVodCollectDao()
                        .getVodCollect(sourceKey, vodId) != null;
            } catch (Throwable ignored) {}
            boolean result = saved;
            main.post(() -> {
                collected = result;
                collectBtn.setText(collected ? "● 已收藏" : "收藏");
                syncTabIcons();
                if (followBtn != null && tabIndex == 2)
                    followBtn.setText(collected ? "● 已追更（点按取消）" : "加入追更");
            });
        }, "collect-state").start();
    }

    private void toggleCollect() {
        collected = !collected;
        collectBtn.setText(collected ? "● 已收藏" : "收藏");
        syncTabIcons();
        if (followBtn != null && tabIndex == 2)
            followBtn.setText(collected ? "● 已追更（点按取消）" : "加入追更");
        VodInfo info = buildVodInfo();
        boolean saved = collected;
        new Thread(() -> {
            try {
                RoomDataManger.setVodCollect(sourceKey, info, saved);
            } catch (Throwable e) {
                // 落库失败把界面状态回滚：旧版吞掉后显示已收藏、
                // 实际没存，下次进来收藏没了还以为丢数据。
                main.post(() -> {
                    if (destroyed) return;
                    collected = !saved;
                    collectBtn.setText(collected ? "● 已收藏" : "收藏");
                    syncTabIcons();
                    Toast.makeText(DetailActivity.this,
                            "收藏保存失败，请重试", Toast.LENGTH_SHORT).show();
                });
            }
        }, "collect-toggle").start();
        Toast.makeText(this, saved ? "已收藏" : "已取消收藏", Toast.LENGTH_SHORT).show();
    }

    private void loadDetail() {
        // 冷启动直进历史点播：接口配置还没加载完站源不存在，
        // 等配置就绪再拉详情，不直接报加载失败（最多等约15秒）。
        if (sourceKey != null && !sourceKey.isEmpty()
                && ApiConfig.get().getSource(sourceKey) == null
                && detailConfigRetry < 30) {
            detailConfigRetry++;
            if (descTv != null) descTv.setText("接口加载中，稍等一下…");
            main.postDelayed(() -> { if (!destroyed && !isFinishing()) loadDetail(); }, 500);
            return;
        }
        SourceViewModel vm = new SourceViewModel();
        Observer<com.github.tvbox.osc.bean.AbsXml> observer = data -> {
            if (destroyed || isFinishing()) return;
            if (data == null || data.movie == null || data.movie.videoList == null
                    || data.movie.videoList.isEmpty()) {
                descTv.setText("详情加载失败，返回换个站源试试。");
                tmdbFailReason = "源详情没加载出来，没法校验匹配";
                if (playingLineTv != null) playingLineTv.setText("加载失败");
                return;
            }
            detail = data.movie.videoList.get(0);
            // 工具名数据入口清：详情名是工具条目就不进 vodName/标题/历史
            if (!TextUtils.isEmpty(cleanDisplayName(detail.name))) {
                vodName = cleanDisplayName(detail.name);
                detail.name = vodName;
                titleTv.setText(cleanDisplayName(detail.name));
                if (leftTitleTv != null) leftTitleTv.setText(cleanDisplayName(detail.name));
                loadSkip();
            }
            if (!dramaMode) {
                if (remarkTv != null) {
                    remarkTv.setText(TextUtils.isEmpty(detail.note) ? "" : "备注 " + detail.note);
                    remarkTv.setVisibility(!descExpanded && !TextUtils.isEmpty(detail.note)
                            ? View.VISIBLE : View.GONE);
                }
                if (posterIv != null) {
                    String pic = TextUtils.isEmpty(detail.pic) ? vodPic : detail.pic;
                    // 同图不重载：搜索带入的海报已在首帧显示，重载会闪卡
                    if (!TextUtils.isEmpty(pic) && !pic.equals(appliedPoster)) {
                        appliedPoster = pic;
                        Object pm = Ui.picModel(pic);
                        if (pm != null) com.bumptech.glide.Glide.with(DetailActivity.this).load(pm)
                                .override(Ui.imgDim(Ui.dp(DetailActivity.this, 460)), Ui.imgDim(Ui.dp(DetailActivity.this, 690)))
                                .dontAnimate().centerCrop().into(posterIv);
                    }
                }
            }
            StringBuilder meta = new StringBuilder();
            if (detail.year > 0) meta.append(detail.year).append("  ");
            if (!TextUtils.isEmpty(detail.area)) meta.append(detail.area).append("  ");
            if (!TextUtils.isEmpty(detail.type)) meta.append(detail.type).append("  ");
            if (!TextUtils.isEmpty(detail.lang)) meta.append(detail.lang).append("  ");
            metaTv.setText(meta.toString());
            if (peopleTv != null) {
                StringBuilder people = new StringBuilder();
                if (!TextUtils.isEmpty(detail.actor)) people.append("主演  ").append(detail.actor);
                if (!TextUtils.isEmpty(detail.director)) {
                    if (people.length() > 0) people.append("\n");
                    people.append("导演  ").append(detail.director);
                }
                peopleTv.setText(people.toString());
                // 空演职留占位高（同排/卡高基线齐），不折卡顶选集；
                // 影院版主演行出来时由 refreshCinemaCast 换掉本行。
                if (!(cinemaLayout && cinemaCastRow != null
                        && cinemaCastRow.getVisibility() == View.VISIBLE))
                    peopleTv.setVisibility(people.length() > 0
                            ? View.VISIBLE : View.INVISIBLE);
            }
            descTv.setText(TextUtils.isEmpty(detail.des) ? "暂无简介" : detail.des);
            if (!cinemaLayout && leftTexts != null)
                leftTexts.post(this::applyDescLines);
            if (dramaMode) {
                StringBuilder people = new StringBuilder();
                if (!TextUtils.isEmpty(detail.actor)) people.append("主演  ").append(detail.actor);
                if (!TextUtils.isEmpty(detail.director)) {
                    if (people.length() > 0) people.append("\n");
                    people.append("导演  ").append(detail.director);
                }
                dramaPeopleTv.setText(people.toString());
                Object model = Ui.picModel(TextUtils.isEmpty(detail.pic) ? vodPic : detail.pic);
                if (model != null) com.bumptech.glide.Glide.with(DetailActivity.this).load(model)
                        .override(Ui.dp(DetailActivity.this, 84), Ui.dp(DetailActivity.this, 117))
                        .dontAnimate().centerCrop().into(dramaCover);
            }
            // 站源伪线路「摸鱼弹幕搜索」不是播放源，Koh 全局删（2026-12-27）：
            // 整条摘掉，不进播放源行也不占操作行；只剩它一条也摘，不上屏。
            if (detail.urlBean != null && detail.urlBean.infoList != null) {
                detail.urlBean.infoList.removeIf(l -> l != null
                        && Movie.Video.UrlBean.UrlInfo.isToolFlag(l.flag));
            }
            lineIndex = resumeLine >= 0 && resumeLine < lines().size() ? resumeLine : 0;
            if (resumeLine < 0 && !TextUtils.isEmpty(resumeFlag)) {
                for (int i = 0; i < lines().size(); i++) {
                    if (resumeFlag.equals(lines().get(i).flag)) { lineIndex = i; break; }
                }
            }
            refreshCinemaCast();
            // 数据回来同步强制四颗（绘制前拦截兜底晚到注入，不延时闪现）
            enforceCinemaActionRow();
            if (!cinemaLayout && getWindow() != null)
                stripToolNameViews(getWindow().getDecorView());
            lineAdapter.notifyDataSetChanged();
            applyEpSpan(); // 宽度已定，短集名列数按 Adaptive(132dp) 定版
            episodeAdapter.notifyDataSetChanged();
            refreshEpRangeBar();
            if (cinemaLayout) syncPlayingLabels();
            syncDock();
            refreshPlayerBg(); // 源封面到齐补垫底图
            fetchTmdbMeta(); // 详情到齐才匹配（年份/类型/集数校验）
            if (!episodes().isEmpty()) {
                // TMDB 分集卡点选优先于续播：按季+集号定位源集
                int ep = wantEpisode > 0 ? resolveWantEpisode()
                        : resumeEpisode >= 0 && resumeEpisode < episodes().size() ? resumeEpisode : 0;
                if (wantEpisode > 0) resumeForEpisode = ep;
                if (dramaMode && dramaEpSummaryTv != null) {
                    dramaEpSummaryTv.setText("全部 " + episodes().size() + " 集 ›");
                    dramaWatchBtn.setText("▶ 看全集 · 共" + episodes().size() + "集");
                }
                // 数据回来定焦「播放中」按钮：初始落点（含被小窗抢走时）回按钮，
                // 用户已先移到别处就不抢。
                View cur = getCurrentFocus();
                if (!dramaMode && continueBtn != null && (cur == null
                        || cur == collectBtn || cur == continueBtn || cur == playerFrame))
                    continueBtn.post(() -> continueBtn.requestFocus());
                // 自动播放开关（mobile_auto_play）真消费：关时不自动起播，
                // 焦点落播放钮/短剧当前集，用户确认才播；开时照旧小窗起播。
                if (Prefs.bool("mobile_auto_play", true)) {
                    playEpisode(ep);
                } else {
                    pendingAutoEpisode = ep;
                    scrollEpisodeIntoView(ep); // 没自动播也先定位到续播集
                    statusTv.setText("自动播放已关，点播放开始");
                    if (dramaMode) focusEpisode(ep);
                    else if (continueBtn != null)
                        continueBtn.post(() -> continueBtn.requestFocus());
                    syncDock();
                }
                // 短剧初始落焦右栏当前集（旧版无落焦，四向无从进右栏）；
                // 用户已先移到别处就不抢。
                if (dramaMode) {
                    View cur2 = getCurrentFocus();
                    if (cur2 == null || cur2 == playerFrame) focusEpisode(ep);
                }
            }
        };
        vm.detailResult.observeForever(observer);
        observerCleanups.add(() -> vm.detailResult.removeObserver(observer));
        vm.getDetail(sourceKey, vodId);
    }

    /** TMDB 季+集号 -> 源集下标：先认季号对得上的，再认季号不明的同集号，
     *  都没有退顺序号（集号-1，钳在范围内），不假装定位成功。 */
    private int resolveWantEpisode() {
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = episodes();
        int unknownSeasonHit = -1;
        for (int i = 0; i < eps.size(); i++) {
            if (parseEpisodeNum(eps.get(i).name) != wantEpisode) continue;
            int season = parseSeasonNum(eps.get(i).name);
            if (season < 0 && lineIndex >= 0 && lineIndex < lines().size())
                season = parseSeasonNum(lines().get(lineIndex).flag);
            if (season < 0) season = parseSeasonNum(vodName);
            if (wantSeason <= 0 || season == wantSeason) return i;
            if (season < 0 && unknownSeasonHit < 0) unknownSeasonHit = i;
        }
        if (unknownSeasonHit >= 0) return unknownSeasonHit;
        return Math.max(0, Math.min(eps.size() - 1, wantEpisode - 1));
    }

    private List<Movie.Video.UrlBean.UrlInfo> lines() {
        if (detail == null || detail.urlBean == null || detail.urlBean.infoList == null)
            return new ArrayList<>();
        // 伪线路过滤下沉到唯一取数口：不管详情从哪条路回来（回调/缓存/恢复），
        // 「摸鱼弹幕搜索」这类站源工具条目都不进播放源行、不占操作行，
        // 只剩它一条也摘（Koh 全局删，2026-12-27）。
        List<Movie.Video.UrlBean.UrlInfo> ls = detail.urlBean.infoList;
        // episodes()/lines() 每绑一格调一次：同一列表条数没变就别重复
        // 全扫+正则判工具名（选集全量扫线路的慢点）；条数变了（push 合并
        // 追加线路）重新扫一遍。
        if (ls != strippedLines || ls.size() != strippedLinesSize) {
            ls.removeIf(l -> l != null
                    && Movie.Video.UrlBean.UrlInfo.isToolFlag(l.flag));
            // 工具名数据入口清：线路里混的工具条目集（摸鱼弹幕搜索）
            // 在取数口摘掉，不进选集/历史/弹幕搜索。
            for (Movie.Video.UrlBean.UrlInfo l : ls) {
                if (l != null && l.beanList != null)
                    l.beanList.removeIf(ep -> ep != null
                            && cleanDisplayName(ep.name).isEmpty()
                            && ep.name != null && !ep.name.trim().isEmpty());
            }
            strippedLines = ls;
            strippedLinesSize = ls.size();
        }
        return ls;
    }

    private List<Movie.Video.UrlBean.UrlInfo.InfoBean> episodes() {
        List<Movie.Video.UrlBean.UrlInfo> ls = lines();
        if (lineIndex < 0 || lineIndex >= ls.size()) return new ArrayList<>();
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = ls.get(lineIndex).beanList;
        return eps == null ? new ArrayList<>() : eps;
    }

    private void focusEpisode(int pos) {
        if (pos < 0 || pos >= episodes().size()) return;
        Ui.focusGridItem(episodeGrid, dramaMode ? pos : dispPos(pos));
    }

    /** 旧版定位：post 一次滚到该集。进页续播/换集/定位钮走这里；
     *  不延帧重试、不滚后复查、不在倒序/切模式/资料到齐时自动滚，
     *  免得跟用户手动移的光标较劲。 */
    private void scrollEpisodeIntoView(int real) {
        if (episodeGrid == null || real < 0 || real >= episodes().size()) return;
        final int pos = dramaMode ? real : dispPos(real);
        episodeGrid.post(() -> {
            if (!destroyed && !isFinishing() && episodeGrid != null)
                episodeGrid.scrollToPosition(pos);
        });
    }

    /** 上下影院操作行强制四颗（Koh 2026-12-27 真机五颗钮、经典版空胶囊）：
     *  本仓代码只建播放中/收藏/弹幕/经典版四颗，站源工具名「摸鱼弹幕搜索」
     *  却仍出现在操作行——插入路径不在本仓（dex 全扫无整串、无第五颗生成
     *  代码），只能运行时兜底：行里非四颗的孩子一律摘掉，全树带工具名的
     *  控件一律摘掉，弹幕/经典版文案与字色每次写死，经典版不许空胶囊。 */
    private void enforceCinemaActionRow() {
        if (!cinemaLayout || cinemaActionRow == null) return;
        Button[] keep = {continueBtn, collectBtn, danmakuBtn, layoutBtn};
        for (int i = cinemaActionRow.getChildCount() - 1; i >= 0; i--) {
            View c = cinemaActionRow.getChildAt(i);
            boolean ok = false;
            for (Button b : keep) if (c == b) { ok = true; break; }
            if (!ok) cinemaActionRow.removeViewAt(i);
        }
        // 顺序写死：播放中/收藏/弹幕/经典版，缺哪颗补回哪颗
        for (int i = 0; i < keep.length; i++) {
            Button b = keep[i];
            if (b == null) continue;
            if (b.getParent() != cinemaActionRow) {
                if (b.getParent() instanceof ViewGroup)
                    ((ViewGroup) b.getParent()).removeView(b);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) lp.leftMargin = Ui.dp(this, 10);
                cinemaActionRow.addView(b, Math.min(i, cinemaActionRow.getChildCount()), lp);
            } else if (cinemaActionRow.indexOfChild(b) != i) {
                cinemaActionRow.removeView(b);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) lp.leftMargin = Ui.dp(this, 10);
                cinemaActionRow.addView(b, Math.min(i, cinemaActionRow.getChildCount()), lp);
            }
            b.setVisibility(View.VISIBLE);
            b.setFocusable(true);
            b.setSingleLine(true);
            b.setEllipsize(null);
            b.setTextColor(Ui.capsuleTextColor(Ui.TEXT));
        }
        if (danmakuBtn != null) {
            danmakuBtn.setText("弹幕 " + (danmakuWantedOn() ? "开" : "关"));
            danmakuBtn.setMinWidth(Ui.dp(this, 64));
        }
        if (layoutBtn != null) {
            layoutBtn.setText("经典版");
            layoutBtn.setMinWidth(Ui.dp(this, 88));
        }
        if (collectBtn != null) collectBtn.setMinWidth(Ui.dp(this, 64));
        if (descBtn != null) {
            descBtn.setVisibility(View.GONE);
            descBtn.setFocusable(false);
        }
        // 全树兜底：任何带站源工具名的控件都不许上屏（源行绑格已防，
        // 这里防操作行那颗来路不明的钮）
        View root = getWindow() != null ? getWindow().getDecorView() : null;
        if (root != null) stripToolNameViews(root);
    }

    private void stripToolNameViews(View v) {
        // 选集/线路/页签内容网格不扫：集名/线路名已在 lines() 源头摘过，
        // 全树递归进几百个格子是纯浪费；神秘工具钮只可能在操作行一带。
        if (v instanceof RecyclerView) return;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = g.getChildCount() - 1; i >= 0; i--) {
                View c = g.getChildAt(i);
                if (c instanceof Button) {
                    CharSequence t = ((Button) c).getText();
                    if (t != null && Movie.Video.UrlBean.UrlInfo.isToolFlag(t.toString())
                            && c != continueBtn && c != collectBtn
                            && c != danmakuBtn && c != layoutBtn) {
                        g.removeViewAt(i);
                        continue;
                    }
                }
                stripToolNameViews(c);
            }
        }
    }

    private void syncPlayingLabels() {
        if (dramaMode) return;
        String flag = lineIndex >= 0 && lineIndex < lines().size() ? lines().get(lineIndex).flag : "";
        String lineName = TextUtils.isEmpty(flag) ? "线路" + (lineIndex + 1) : flag;
        if (playingLineTv != null) playingLineTv.setText(cinemaLayout
                ? "▶ " + (player != null && player.isPlaying() ? "播放中" : "已暂停")
                        + (episodeIndex >= 0 ? " · 第" + (episodeIndex + 1) + "集" : "")
                : "正在播放 " + lineName
                        + (episodeIndex >= 0 ? " · 第" + (episodeIndex + 1) + "集" : ""));
        if (lineLabelTv != null) lineLabelTv.setText("播放源 · 当前 " + lineName);
        // 合集头照 A：正在播放：当前集源原名（线路已在播放源行标清）
        if (epHeaderTv != null) {
            String epName = episodeIndex >= 0 && episodeIndex < episodes().size()
                    ? episodes().get(episodeIndex).name : null;
            epHeaderTv.setText(cinemaLayout ? "· 共" + episodes().size() + "集"
                    : TextUtils.isEmpty(epName)
                            ? "请选择集数" : "正在播放：" + epName);
        }
        refreshEpRangeBar();
        if (cinemaLayout) enforceCinemaActionRow();
        if (continueBtn != null) {
            boolean playing = player != null && player.isPlaying();
            continueBtn.setText(cinemaLayout
                    ? playing
                            ? "▶ 播放中" + (episodeIndex >= 0
                                    ? " · 第" + (episodeIndex + 1) + "集" : "")
                            : "▶ 续播" + (episodeIndex >= 0
                                    ? "第" + (episodeIndex + 1) + "集" : "")
                    : playing
                            ? "▶ 播放中" + (episodeIndex >= 0 ? " · 第" + (episodeIndex + 1) + "集" : "")
                            : "▶ 继续播放" + (episodeIndex >= 0 ? " · 第" + (episodeIndex + 1) + "集" : ""));
        }
    }

    /** 选集首行上键：有分段条落当前段胶囊，没有回合集头布局钮。 */
    private void focusEpHeadOrRange() {
        if (!focusEpRangeChip() && viewBtn != null) viewBtn.requestFocus();
    }

    private boolean focusEpRangeChip() {
        if (epRangeScroll == null || epRangeScroll.getVisibility() != View.VISIBLE
                || epRangeRow == null || epRangeRow.getChildCount() == 0) return false;
        int idx = Math.max(0, Math.min(epRangePage, epRangeRow.getChildCount() - 1));
        epRangeRow.getChildAt(idx).requestFocus();
        return true;
    }

    private int lineFocusGen = 0;

    /** 源行横滚落焦：已挂载直接落并整颗滚进可视区；未挂载平滑横滚到该源
     *  再落焦（旧写法 scrollToPosition 整行跳到左端、落不上焦点丢给列表）。
     *  连按右键靠代次取消旧重试，不叠加滚动。 */
    private void focusLine(int pos) {
        if (pos < 0 || pos >= lines().size() || lineList == null) return;
        final int gen = ++lineFocusGen;
        RecyclerView.ViewHolder vh = lineList.findViewHolderForAdapterPosition(pos);
        if (vh != null) {
            vh.itemView.requestFocus();
            ensureLineVisible(vh.itemView);
            return;
        }
        final int oldDesc = lineList.getDescendantFocusability();
        lineList.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        lineList.setFocusable(true);
        lineList.setFocusableInTouchMode(false);
        lineList.requestFocus();
        lineList.smoothScrollToPosition(pos);
        final int[] tries = {0};
        final Runnable[] retry = new Runnable[1];
        retry[0] = () -> {
            if (gen != lineFocusGen || destroyed || lineList == null) return;
            RecyclerView.ViewHolder v2 = lineList.findViewHolderForAdapterPosition(pos);
            if (v2 != null) {
                lineList.setDescendantFocusability(oldDesc);
                v2.itemView.requestFocus();
                ensureLineVisible(v2.itemView);
            } else if (++tries[0] < 16) {
                lineList.postDelayed(retry[0], 50);
            } else {
                lineList.setDescendantFocusability(oldDesc);
                lineList.scrollToPosition(pos);
                lineList.post(() -> {
                    if (gen != lineFocusGen || lineList == null) return;
                    RecyclerView.ViewHolder v3 =
                            lineList.findViewHolderForAdapterPosition(pos);
                    if (v3 != null) {
                        v3.itemView.requestFocus();
                        ensureLineVisible(v3.itemView);
                    }
                });
            }
        };
        lineList.postDelayed(retry[0], 50);
    }

    /** 焦点源胶囊整颗进可视区：右端被切就横滚补齐（带 8dp 余量），
     *  左端同理；先停旧滚动防连按叠加算错位。 */
    private void ensureLineVisible(View v) {
        if (v == null || lineList == null) return;
        v.post(() -> {
            if (lineList == null || !v.isFocused()) return;
            android.graphics.Rect r = new android.graphics.Rect();
            v.getDrawingRect(r);
            lineList.offsetDescendantRectToMyCoords(v, r);
            int margin = Ui.dp(this, 8);
            int dx = 0;
            if (r.right > lineList.getWidth() - lineList.getPaddingRight() - margin)
                dx = r.right - (lineList.getWidth() - lineList.getPaddingRight() - margin);
            else if (r.left < lineList.getPaddingLeft() + margin)
                dx = r.left - (lineList.getPaddingLeft() + margin);
            if (dx != 0) {
                lineList.stopScroll();
                lineList.smoothScrollBy(dx, 0);
            }
        });
    }

    private void playEpisode(int idx) { playEpisode(idx, false); }

    private void playEpisode(int idx, boolean refresh) {
        danmakuReloadPending = false; // 换集后旧重载结果提示作废，不串集
        // 用户手动换集/刷新：取消正在进行的自动换源，不抢用户操作；
        // 内部重解析/换源起播走 keepErrorStage 标记，不误取消自己。
        if (!keepErrorStage) {
            cancelAutoSwitch();
            errorStage = 0;
            // 手动换集/刷新：失败记账清零（照上游 resetFallback），
            // 自动换线路/换源的内部起播带 keepErrorStage，不清账防循环。
            failedSourceAt.clear();
            failedLineAt.clear();
        }
        keepErrorStage = false;
        // 换集先取消上一集在飞的解析（独立令牌，只摘自己这一轮）
        if (playResolveToken != null) playResolveToken.cancel();
        playResolveToken = new PlayResolve.Token();
        // 起播看门狗武装：从发出起播请求算起（含解析等待）
        startupSince = System.currentTimeMillis();
        awaitingStart = true;
        bufferingSince = 0;
        List<Movie.Video.UrlBean.UrlInfo.InfoBean> eps = episodes();
        if (idx < 0 || idx >= eps.size()) {
            awaitingStart = false;
            if (!refresh) Toast.makeText(this, idx < 0 ? "已经是第一集" : "已经是最后一集",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        // 换集失败回滚快照：解析没成不许把集号/画质/字幕/弹幕留在新集上
        final int prevIndex = episodeIndex;
        final List<String[]> prevQualities = new ArrayList<>(qualityOptions);
        final List<Map<String, String>> prevQualityHeaders = new ArrayList<>(qualityOptionHeaders);
        final int prevQualityIndex = qualityIndex;
        final List<String[]> prevSubs = new ArrayList<>(externalSubs);
        final String prevDanmakuUrl = episodeDanmakuUrl;
        resetSmartSegments();
        // 已无缝入队且正要播这一集：直接接力过去，不拆队列不重解析
        // （状态交接在 onMediaItemTransition 里统一做）
        if (!refresh && preloadQueued && idx == preloadIdx && !preloadExpired() && player != null
                && player.getMediaItemCount() > player.getCurrentMediaItemIndex() + 1) {
            // 照 A seekToQueuedNext(skipIntro)：直接落下一集片头后，不闪片头帧
            boolean directIntro = skipIntro > 0 && learnedSkipMode(true) == 2;
            introApplied = directIntro;
            outroStopped = false;
            awaitingStart = false; // 预载已直接落片头后，不等起播看门狗
            player.seekTo(player.getCurrentMediaItemIndex() + 1,
                    directIntro ? skipIntro * 1000L : 0L);
            if (resumed) player.play();
            else {
                player.pause();
                wasPlayingBeforePause = true;
            }
            return;
        }
        // 队列标志与真实队列对不上（换画质/挂字幕冲掉队列）时清标志走正常解析，
        // 旧版 seekToNextMediaItem 无操作，下一集按钮和片尾跳集一起失灵
        if (preloadQueued && player != null
                && player.getMediaItemCount() <= player.getCurrentMediaItemIndex() + 1) {
            preloadQueued = false;
        }
        // 预载了地址但没入队（无缝关/不兼容）：用预解析地址直接起播，省解析等待
        String preUrl = (!refresh && idx == preloadIdx && !preloadExpired()) ? preloadUrl : null;
        Map<String, String> preHeaders = preUrl != null ? preloadHeaders : null;
        String preKey = preUrl != null ? preloadKey : null;
        if (preUrl != null) {
            episodeDanmakuUrl = preloadDanmakuUrl;
            qualityOptions.clear();
            qualityOptions.addAll(preloadQualities);
            qualityOptionHeaders.clear();
            qualityOptionHeaders.addAll(preloadQualityHeaders);
            qualityIndex = preloadQualityIndex;
            externalSubs.clear();
            externalSubs.addAll(preloadSubs);
        } else {
            episodeDanmakuUrl = "";
            qualityOptions.clear();
            qualityOptionHeaders.clear();
            qualityIndex = 0;
            externalSubs.clear();
        }
        // 画质记忆不随换集清零：preferredQualityName 留着，
        // 解析回来按名选档（PlayResolve）。
        lastPreloadHitSummary = preUrl != null
                ? (precacheBytes > 0 ? String.format(java.util.Locale.US, "预缓存命中 %.1f MB", precacheBytes / (1024.0 * 1024.0)) : "地址预加载命中")
                : "";
        // 手动点中正在预解析的下一集：照 Kore 合并等同一次解析，
        // 不作废重发（旧任务占同源队列，重发等于等两遍）。
        boolean mergePreload = !refresh && preUrl == null && preloadResolving
                && preloadResolvingIdx == idx;
        if (!mergePreload) cancelPreload();
        episodeIndex = idx;
        pendingAutoEpisode = -1;
        introApplied = false;
        outroStopped = false;
        learnedPromptKind = 0;
        // 只刷旧/新两格：notifyDataSetChanged 会把选集格里正聚焦的按钮拆掉丢焦。
        if (prevIndex >= 0 && prevIndex < eps.size() && prevIndex != idx)
            episodeAdapter.notifyItemChanged(dramaMode ? prevIndex : dispPos(prevIndex));
        episodeAdapter.notifyItemChanged(dramaMode ? idx : dispPos(idx));
        scrollEpisodeIntoView(idx); // 合集跟当前集走，进页续播/换集都定位
        syncPlayingLabels();
        Movie.Video.UrlBean.UrlInfo.InfoBean ep = eps.get(idx);
        String flag = lines().get(lineIndex).flag;
        statusTv.setText("正在解析「" + ep.name + "」…");
        syncDock();
        Runnable rollback = () -> {
            if (prevIndex < 0 || prevIndex == idx || prevIndex >= eps.size()) return;
            episodeIndex = prevIndex;
            qualityOptions.clear();
            qualityOptions.addAll(prevQualities);
            qualityOptionHeaders.clear();
            qualityOptionHeaders.addAll(prevQualityHeaders);
            qualityIndex = prevQualityIndex;
            externalSubs.clear();
            externalSubs.addAll(prevSubs);
            episodeDanmakuUrl = prevDanmakuUrl;
            episodeAdapter.notifyItemChanged(dramaMode ? idx : dispPos(idx));
            episodeAdapter.notifyItemChanged(dramaMode ? prevIndex : dispPos(prevIndex));
            syncPlayingLabels();
            syncDock();
        };
        if (mergePreload) {
            final int generation = ++playGeneration;
            preloadResolveWaiter = ok -> {
                if (generation != playGeneration || destroyed || isFinishing()
                        || player == null) return;
                if (!ok || preloadIdx != idx || TextUtils.isEmpty(preloadUrl)
                        || preloadExpired()) {
                    // 合并的这次失败/过期：回滚后走正常解析，不卡死在等待
                    rollback.run();
                    playEpisode(idx);
                    return;
                }
                episodeDanmakuUrl = preloadDanmakuUrl;
                qualityOptions.clear();
                qualityOptions.addAll(preloadQualities);
                qualityOptionHeaders.clear();
                qualityOptionHeaders.addAll(preloadQualityHeaders);
                qualityIndex = preloadQualityIndex;
                externalSubs.clear();
                externalSubs.addAll(preloadSubs);
                lastPreloadHitSummary = precacheBytes > 0
                        ? String.format(java.util.Locale.US, "预缓存命中 %.1f MB",
                                precacheBytes / (1024.0 * 1024.0))
                        : "地址预加载命中";
                String url = preloadUrl;
                Map<String, String> headers = preloadHeaders;
                String key = preloadKey;
                startPlayback(url, headers, ep, key);
            };
            return;
        }
        // 每次新建 SourceViewModel，core 内部的序号防不住跨集过期结果，
        // 这里自己记代次：连点两集时旧集解析晚回来不许盖掉新集。
        if (preUrl != null) {
            ++playGeneration;
            // 起始位置（续播/跳片头）随起播请求带上，不再起播后 seek 闪开头
            startPlayback(preUrl, preHeaders, ep, preKey);
            return;
        }
        final int generation = ++playGeneration;
        final PlayResolve.Token token = playResolveToken;
        SourceViewModel vm = new SourceViewModel();
        // 一次性观察者：结果回来立刻自摘，不往解绑清单里只增不减
        Observer<JSONObject>[] observerRef = new Observer[1];
        Runnable[] cleanupRef = new Runnable[1];
        Observer<JSONObject> observer = result -> {
            if (cleanupRef[0] != null) {
                observerCleanups.remove(cleanupRef[0]);
                cleanupRef[0].run();
                cleanupRef[0] = null;
            }
            if (generation != playGeneration || destroyed || isFinishing()
                    || player == null || token.cancelled()) return;
            if (result == null) {
                lastResolveDiag = "解析无返回 flag=" + flag;
                // 解析失败：自动换源开着就去别的站源找同一集接着播，
                // 没开/找不到才回滚提示手动（startAutoSwitch 内处理）
                if (autoSwitchEnabled() && !autoSwitching) {
                    startAutoSwitch("解析失败");
                    return;
                }
                rollback.run();
                statusTv.setText("解析失败，换线路或按刷新重试");
                return;
            }
            // 共用解析入口（与短剧/预载同一套）：请求头合并、画质按记忆名
            // 选档、网页 JSON 解析->嗅探->直连兜底，独立令牌可取消。
            PlayResolve.resolve(this, main, token, sourceKey, result,
                    preferredQualityName, true,
                    stage -> {
                        if (generation != playGeneration) return;
                        if ("json".equals(stage))
                            statusTv.setText("正在网页解析「" + ep.name + "」…");
                        else if ("sniff".equals(stage))
                            statusTv.setText("正在网页嗅探「" + ep.name + "」…");
                        else if ("direct".equals(stage))
                            statusTv.setText("解析没返回，试着直连播放…");
                    },
                    (resolved, error, webPage) -> {
                        if (generation != playGeneration || destroyed
                                || player == null || token.cancelled()) return;
                        if (resolved == null || TextUtils.isEmpty(resolved.url)) {
                            lastResolveDiag = TextUtils.isEmpty(error)
                                    ? (webPage ? "网页嗅探没找到" : "没拿到播放地址")
                                            + " flag=" + flag
                                    : error;
                            if (autoSwitchEnabled() && !autoSwitching) {
                                startAutoSwitch(webPage ? "网页嗅探没找到" : "没拿到播放地址");
                                return;
                            }
                            rollback.run();
                            String msg = TextUtils.isEmpty(error)
                                    ? "没拿到播放地址，换线路试试" : error;
                            statusTv.setText(msg);
                            if (webPage)
                                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                            return;
                        }
                        qualityOptions.clear();
                        qualityOptionHeaders.clear();
                        for (PlayResolve.Quality q : resolved.qualities) {
                            qualityOptions.add(new String[]{q.name, q.url});
                            qualityOptionHeaders.add(q.headers);
                        }
                        qualityIndex = resolved.qualityIndex;
                        if (!qualityOptions.isEmpty())
                            preferredQualityName =
                                    qualityOptions.get(qualityIndex)[0];
                        externalSubs.clear();
                        externalSubs.addAll(resolved.subs);
                        episodeDanmakuUrl = resolved.danmakuUrl;
                        lastResolveDiag = resolved.diag;
                        startPlayback(resolved.url, resolved.headers, ep);
                    });
        };
        observerRef[0] = observer;
        vm.playResult.observeForever(observer);
        cleanupRef[0] = () -> vm.playResult.removeObserver(observerRef[0]);
        observerCleanups.add(cleanupRef[0]);
        try {
            vm.getPlay(sourceKey, flag, vodId + "|" + flag + "|" + idx, ep.url, "");
        } catch (Throwable e) {
            lastResolveDiag = "解析请求失败 flag=" + flag;
            // 请求发不出去不能挂着等看门狗 45 秒：直接按解析失败走
            if (cleanupRef[0] != null) {
                observerCleanups.remove(cleanupRef[0]);
                cleanupRef[0].run();
                cleanupRef[0] = null;
            }
            if (autoSwitchEnabled() && !autoSwitching) startAutoSwitch("解析失败");
            else {
                rollback.run();
                statusTv.setText("解析失败，换线路或按刷新重试");
            }
        }
    }

    /** 起播一集（直链+请求头），普通解析与预载消费共用。 */
    private void startPlayback(String url, Map<String, String> headers,
                               Movie.Video.UrlBean.UrlInfo.InfoBean ep) {
        startPlayback(url, headers, ep, null);
    }

    private void startPlayback(String url, Map<String, String> headers,
                               Movie.Video.UrlBean.UrlInfo.InfoBean ep, String cacheKey) {
        // setMediaSource 会冲掉无缝队列：预载状态一并作废，之后重新预载入队
        // （换画质直调 startPlayback 时旧版队列标志残留，接力永久失灵）
        cancelPreload();
        playerBgStarted = false;
        refreshPlayerBg();
        clearPlayError(); // 换集/刷新起播：顶栏旧错误同步清，不等 tick
        playErrorText = "";
        cancelPendingSubtitle();
        currentPlayUrl = url;
        currentPlayHeaders = headers;
        // 续播落点（照上游）：起始位置随起播请求一起给，不等准备好再 seek
        // 闪开头。优先级：本集续播位置 > 跳片头落点；位置 0 不覆盖进度
        // （saveHistory 旧口径不变）。已知时长时先钳到片尾余量内，
        // 不知时长由 READY 兜底检查钳（只作兜底不作主路径）。
        long startPos = 0;
        if (resumePos > 0 && resumeForEpisode == episodeIndex) {
            startPos = resumePos;
        } else if (skipIntro > 0 && learnedSkipMode(true) == 2) {
            // 直接跳才起播落片头后；提示/关从头播，autoSkip 再出提示胶囊。
            startPos = skipIntro * 1000L;
            introApplied = true;
        }
        long knownDur = player.getDuration();
        if (startPos > 0 && knownDur > 0) {
            long margin = Math.max(10_000L,
                    skipOutro > 0 ? skipOutro * 1000L + 5_000L : 0);
            margin = Math.min(margin, knownDur / 2);
            startPos = Math.min(startPos, Math.max(0, knownDur - margin));
        }
        awaitingStart = true;
        if (startupSince == 0) startupSince = System.currentTimeMillis();
        // 有磁盘预缓存分片时走只读缓存消费（helper 内 hasCachedData 判定），无则直连
        androidx.media3.exoplayer.source.MediaSource source = cacheKey != null
                ? ExoMediaSourceHelper.getInstance(this)
                        .getPreloadedMediaSource(url, headers, cacheKey, null, null)
                : mediaSource(url, headers);
        if (startPos > 0) player.setMediaSource(source, startPos);
        else player.setMediaSource(source);
        player.prepare();
        player.setPlaybackSpeed(speed);
        // 解析在后台回来不许自己播：备好暂停，回前台 onResume 续播
        if (resumed) player.play();
        else {
            player.pause();
            wasPlayingBeforePause = true;
        }
        playStartedAt = System.currentTimeMillis();
        statusTv.setText("正在播放：" + ep.name);
        saveHistory();
        danmaku.setData(null);
        danmaku.setEnabled2(false);
        toggleDanmaku(true); // 后台预搜一次备好，点开只是开关直接显
        subtitleTv.setText("");
        syncDock();
    }

    private androidx.media3.exoplayer.source.MediaSource mediaSource(
            String url, Map<String, String> headers) {
        // 无外挂字幕走现版同款 OkHttp 数据源（连接15s/读30s/重试）：
        // 系统 HTTP 默认 8s 超时是自动播放黑屏主因，慢 CDN 首片没到就判死。
        if (externalSubs.isEmpty()) {
            Map<String, String> req = new HashMap<>();
            boolean ua = false;
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() == null || e.getValue() == null) continue;
                req.put(e.getKey(), e.getValue());
                if (e.getKey().equalsIgnoreCase("User-Agent")) ua = true;
            }
            if (!ua) req.put("User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
            return ExoMediaSourceHelper.getInstance(this).getMediaSource(url, req);
        }
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15000)
                .setReadTimeoutMs(30000);
        boolean hasUa = false;
        if (headers != null) for (String k : headers.keySet())
            if (k.equalsIgnoreCase("User-Agent")) hasUa = true;
        if (!hasUa) http.setUserAgent(
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                        + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
        if (headers != null && !headers.isEmpty()) http.setDefaultRequestProperties(headers);
        MediaItem.Builder item = new MediaItem.Builder().setUri(Uri.parse(url));
        // 外挂字幕真挂载：源给的 srt/vtt/ass/ttml 以 SubtitleConfiguration 侧载，
        // 字幕面板里与内挂轨一起选。
        if (!externalSubs.isEmpty()) {
            List<MediaItem.SubtitleConfiguration> subs = new ArrayList<>();
            for (String[] sub : externalSubs) {
                String mime = subtitleMime(sub[1]);
                if (mime == null) continue;
                subs.add(new MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub[1]))
                        .setMimeType(mime)
                        .setLabel("外挂 · " + sub[0])
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build());
            }
            if (!subs.isEmpty()) item.setSubtitleConfigurations(subs);
        }
        return new DefaultMediaSourceFactory(http).createMediaSource(item.build());
    }

    private String subtitleMime(String url) {
        String u = url.toLowerCase(Locale.ROOT);
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        if (u.endsWith(".srt")) return MimeTypes.APPLICATION_SUBRIP;
        if (u.endsWith(".vtt")) return MimeTypes.TEXT_VTT;
        if (u.endsWith(".ass") || u.endsWith(".ssa")) return MimeTypes.TEXT_SSA;
        if (u.endsWith(".ttml") || u.endsWith(".xml")) return MimeTypes.APPLICATION_TTML;
        return null;
    }

    private void clearPreloadState() {
        preloadIdx = -1;
        preloadForIdx = -1;
        preloadUrl = null;
        preloadHeaders = null;
        preloadResolving = false;
        preloadResolvingIdx = -1;
        preloadResolveWaiter = null;
        preloadQueued = false;
        preloadKey = null;
        preloadQualities.clear();
        preloadQualityHeaders.clear();
        preloadSubs.clear();
        preloadQualityIndex = 0;
        preloadQueueFailedFor = -1;
        precacheStartedFor = -1;
        precacheBytes = 0;
        preloadExpiresAt = 0;
        precacheFailed = false;
        precacheDone = false;
    }

    /** 在飞预解析出结果：通知手动合并等待者（先摘再调，防重入串话）。 */
    private void finishPreloadResolveWaiter(boolean ok) {
        java.util.function.Consumer<Boolean> waiter = preloadResolveWaiter;
        preloadResolveWaiter = null;
        if (waiter != null) waiter.accept(ok);
    }

    /** 换集/换线/退页取消预载：摘掉已入队的下一集，过期解析结果作废。 */
    private void cancelPreload() {
        preloadGeneration++;
        if (preloadResolveToken != null) preloadResolveToken.cancel();
        try { NextEpisodeMediaCache.get(this).stopPrecache(); } catch (Throwable ignored) {}
        if (preloadQueued && player != null) {
            try {
                // 只摘当前集之后的队列项，绝不摘正在播的这一集
                int cur = player.getCurrentMediaItemIndex();
                int count = player.getMediaItemCount();
                if (count > cur + 1) player.removeMediaItems(cur + 1, count);
            } catch (Throwable ignored) {}
        }
        clearPreloadState();
    }

    /**
     * 无缝衔接预加载（照 A 版 NextEpisodePreloadPolicy 窗口）：
     * L1 长剧剩余<=180s（仅预加载90s）/短剧进度>=60% 静默预解析下一集地址；
     * L2 预缓存开时剩余<=90s 磁盘预缓下一集开头（档位/网络照 A）；
     * L3 无缝开+自动下一集时剩余<=45s 入队，播完播放列表自动接力不黑屏。
     * 只在播放中、至少看5秒（临近结尾1秒）后触发，不抢当前播放。
     */
    private void maybePreloadNext(long pos, long dur) {
        // 手动合并等待在飞预解析：集号已切到目标集，别按「预载失效」
        // 把这次解析取消；卡超 45 秒按失败通知等待者走正常解析。
        if (preloadResolveWaiter != null) {
            if (preloadResolving && preloadResolveStartedAt > 0
                    && System.currentTimeMillis() - preloadResolveStartedAt > 45_000) {
                int failedIdx = preloadResolvingIdx;
                preloadGeneration++;
                if (preloadResolveToken != null) preloadResolveToken.cancel();
                preloadResolving = false;
                preloadResolvingIdx = -1;
                if (failedIdx >= 0) notePreloadFailure(failedIdx);
                finishPreloadResolveWaiter(false);
            }
            return;
        }
        if (player == null || episodeIndex < 0 || dur <= 0
                || !player.isPlaying()) return;
        if (!Prefs.bool("mobile_next_preload", true)) {
            if (preloadIdx >= 0 || preloadQueued) cancelPreload();
            return;
        }
        int next = episodeIndex + 1;
        if (next >= episodes().size()) return;
        if (preloadForIdx >= 0 && preloadForIdx != episodeIndex) cancelPreload();
        // 照 A：预载地址过期（暂停太久/签名短效）摘队列重解析，最多刷新 2 次；
        // 自适应流旧缓存随签名作废，普通直链保留已预缓开头。
        if (preloadIdx == next && preloadExpiresAt > 0
                && System.currentTimeMillis() >= preloadExpiresAt) {
            if (preloadRefreshForIdx != next) {
                preloadRefreshForIdx = next; preloadRefreshCount = 0;
            }
            preloadRefreshCount++;
            String oldKey = preloadKey;
            boolean adaptive = preloadUrl != null && isAdaptiveStream(preloadUrl);
            cancelPreload();
            if (adaptive && oldKey != null) {
                try { NextEpisodeMediaCache.get(this).evict(oldKey); }
                catch (Throwable ignored) {}
            }
            if (preloadRefreshCount > 2) { notePreloadFailure(next); return; }
        }
        long outroMs = skipOutro > 0 ? skipOutro * 1000L : 0;
        long effectiveEnd = dur > outroMs ? dur - outroMs : dur;
        long remaining = Math.max(0, effectiveEnd - pos);
        float sp = Math.max(1f, Math.min(4f, speed));
        long wallRemaining = (long) (remaining / sp);
        long watched = playStartedAt > 0 ? System.currentTimeMillis() - playStartedAt : 0;
        if (watched < (wallRemaining <= 60_000 ? 1_000 : 5_000)) return;
        boolean precache = Prefs.bool("mobile_next_precache", true);
        boolean seamless = precache && Prefs.bool("mobile_next_seamless", true)
                && Prefs.bool("mobile_auto_next", true);
        // 照 A：无缝条件中途关掉（关无缝/预缓存/自动下一集）立刻摘已入队
        // 的下一集，只摘队列保留预解析地址；旧版队列留着播完照样接力。
        if (preloadQueued && !seamless) {
            try {
                int cur = player.getCurrentMediaItemIndex();
                int count = player.getMediaItemCount();
                if (count > cur + 1) player.removeMediaItems(cur + 1, count);
            } catch (Throwable ignored) {}
            preloadQueued = false;
        }
        // 队列标志与真实队列对不上就清掉，下面重新入队
        if (preloadQueued && player.getMediaItemCount()
                <= player.getCurrentMediaItemIndex() + 1) preloadQueued = false;
        boolean isLong = effectiveEnd >= 600_000;
        boolean l1 = isLong ? wallRemaining <= (precache ? 180_000 : 90_000)
                : (pos * 100 >= effectiveEnd * 60 || wallRemaining <= 60_000);
        if (!l1) return;
        // 解析卡住超 20 秒视为失败走退避，不许 resolving 标志把预载永久堵死
        if (preloadResolving && preloadResolveStartedAt > 0
                && System.currentTimeMillis() - preloadResolveStartedAt > 45_000) {
            preloadResolving = false;
            preloadResolvingIdx = -1;
            preloadGeneration++;
            notePreloadFailure(next);
        }
        boolean preloadBackoff = preloadFailForIdx == next
                && (preloadFailCount >= 4
                || System.currentTimeMillis() < preloadRetryAt);
        if (preloadIdx != next && !preloadResolving && !preloadBackoff)
            resolvePreload(next);
        // L2 磁盘预缓存（照 A 数据：长剧剩余<=90s/短剧进度>=75%或<=45s，
        // 当前集前方缓冲>=15s 才拉、低存储500MB跳过、
        // 档位轻量15s/16MB 标准30s/32MB 充裕60s/64MB）。
        // 预缓存单独开（无缝关）也真落盘，下一集起播走只读缓存消费。
        boolean l2Window = isLong ? wallRemaining <= 90_000
                : (pos * 100 >= effectiveEnd * 75 || wallRemaining <= 45_000);
        long bufferedAhead = Math.max(0, player.getBufferedPosition() - pos);
        boolean bufferHealthy = bufferedAhead >= 15_000
                || (remaining <= 18_000 && bufferedAhead >= Math.max(0, remaining - 3_000));
        boolean precacheEligible = preloadUrl != null && precacheEligible(preloadUrl);
        if (precache && l2Window && bufferHealthy && preloadIdx == next && precacheEligible
                && precacheStartedFor != next && canStartPrecacheNow()
                && !(seamless && wallRemaining <= 25_000)) {
            startDiskPrecache(next);
        }
        // L3 入队照 Kore 最新版：剩余<=45s 入队（短剧有效时长<90s 进度>=55%），
        // 预缓存下够1MB就入队并停预缓存；没够逼近25s死线也强制入队兜底。
        // 入队前停 L2 写入保留已落盘分片，源走 helper 只读缓存消费。
        boolean l2Ready = !precache || !precacheEligible || precacheFailed
                || precacheDone || precacheBytes >= 1024L * 1024
                || wallRemaining <= 25_000 || !canStartPrecacheNow();
        boolean l3Window = effectiveEnd >= 90_000 ? wallRemaining <= 45_000
                : (pos * 100 >= effectiveEnd * 55 || wallRemaining <= 45_000);
        if (seamless && !preloadQueued && preloadIdx == next && preloadUrl != null
                && preloadQueueFailedFor != next
                && l3Window && seamlessEligible(preloadUrl) && l2Ready) {
            try {
                NextEpisodeMediaCache.get(this).stopPrecache();
                player.addMediaSource(ExoMediaSourceHelper.getInstance(this)
                        .getPreloadedMediaSource(preloadUrl, preloadHeaders, preloadKey, null, null));
                preloadQueued = true;
            } catch (Throwable e) {
                // 入队抛错记账停试：旧版吞掉后每拍重试入队抛错，
                // 还可能把队列弄成半入队状态；切集时走预解析地址直起。
                preloadQueueFailedFor = next;
                preloadQueued = false;
            }
        }
    }

    /** 照 A isPrecacheEligible：仅 http(s) 非本地代理、非 ISO。 */
    private boolean precacheEligible(String url) {
        if (TextUtils.isEmpty(url) || isWebPage(url)) return false;
        String u = url.toLowerCase(Locale.ROOT);
        if (!u.startsWith("http://") && !u.startsWith("https://")) return false;
        String host = Uri.parse(url).getHost();
        if (host == null || host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1")
                || host.equals("::1") || host.equals("0.0.0.0")) return false;
        String path = u.contains("?") ? u.substring(0, u.indexOf('?')) : u;
        return !path.endsWith(".iso");
    }

    /** 预缓存门槛：可用空间>=500MB（电视无移动流量，不限网络）。 */
    private boolean canStartPrecacheNow() {
        try {
            return new StatFs(getCacheDir().getAbsolutePath()).getAvailableBytes()
                    >= 500L * 1024 * 1024;
        } catch (Throwable e) { return false; }
    }

    /** 照 A stableCacheKey：next-preload: + sha256(source\0flag\0episodeUrl\0quality)。 */
    private String stableCacheKey(String flag, String episodeUrl) {
        try {
            String raw = sourceKey + "\u0000" + flag + "\u0000" + episodeUrl + "\u0000";
            byte[] hash = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder("next-preload:");
            for (byte b : hash) sb.append(String.format(Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Exception e) { return null; }
    }

    private void startDiskPrecache(int next) {
        Integer lv = Hawk.get("mobile_next_precache_level", 1);
        int level = Math.max(0, Math.min(2, lv == null ? 1 : lv));
        if (Ui.lite32()) level = 0; // 轻量档预缓存强制轻量档 15秒/16MB
        long durationMs = level == 0 ? 15_000L : level == 2 ? 60_000L : 30_000L;
        long maxBytes = (level == 0 ? 16L : level == 2 ? 64L : 32L) * 1024 * 1024;
        if (preloadKey == null) return;
        long existing = 0;
        try { existing = NextEpisodeMediaCache.get(this).cachedBytesFor(preloadKey); }
        catch (Throwable ignored) {}
        precacheStartedFor = next;
        precacheFailed = false;
        precacheDone = false;
        precacheBytes = existing; // 已落盘的算进1MB门槛
        if (existing >= maxBytes / 2) { precacheBytes = existing; precacheDone = true; return; }
        final int generation = preloadGeneration;
        try {
            NextEpisodeMediaCache.get(this).startPrecache(preloadKey, preloadUrl, preloadHeaders,
                    skipIntro > 0 ? skipIntro * 1000L : 0L, durationMs, maxBytes,
                    new NextEpisodeMediaCache.PrecacheCallback() {
                        @Override public void onProgress(String key, long bytes) {
                            if (generation == preloadGeneration) {
                                precacheBytes = bytes;
                                if (bytes >= maxBytes) precacheDone = true;
                            }
                        }
                        @Override public void onCompleted(String key, long bytes) {
                            if (generation == preloadGeneration) {
                                precacheBytes = bytes;
                                precacheDone = true;
                            }
                        }
                        @Override public void onFailed(String key, String reason) {
                            if (generation == preloadGeneration) precacheFailed = true;
                        }
                    });
        } catch (Throwable ignored) {}
    }

    private boolean preloadExpired() {
        return preloadExpiresAt > 0 && System.currentTimeMillis() >= preloadExpiresAt;
    }

    /** 照 A PlayUrlExpiry：默认 5 分钟，签名过期参数更早则收紧（留 15 秒余量）。 */
    private long preloadExpiryMs(String url) {
        long now = System.currentTimeMillis();
        long expiry = now + 5 * 60_000L;
        try {
            Uri uri = Uri.parse(url);
            java.util.Set<String> names = uri.getQueryParameterNames();
            for (String name : names) {
                String ln = name.toLowerCase(Locale.ROOT);
                if (!(ln.equals("expire") || ln.equals("expires") || ln.equals("expiry")
                        || ln.equals("exp") || ln.equals("x-expires")
                        || ln.equals("x-oss-expires") || ln.equals("e")
                        || ln.equals("t") || ln.equals("wstime")
                        || ln.equals("auth_key"))) continue;
                String v = uri.getQueryParameter(name);
                if (v == null) continue;
                if (ln.equals("auth_key")) v = v.split("-")[0];
                long ts = -1;
                try {
                    long num = Long.parseLong(v.trim());
                    if (num >= 1_000_000_000_000L) ts = num;
                    else if (num >= 1_000_000_000L) ts = num * 1000L;
                } catch (NumberFormatException e) {
                    if ((ln.equals("t") || ln.equals("wstime")) && v.trim().length() == 8) {
                        try {
                            long hex = Long.parseLong(v.trim(), 16);
                            if (hex >= 1_000_000_000L) ts = hex * 1000L;
                        } catch (NumberFormatException ignored) {}
                    }
                }
                if (ts > now && ts < now + 30L * 24 * 3600 * 1000)
                    expiry = Math.min(expiry, Math.max(now, ts - 15_000L));
            }
        } catch (Throwable ignored) {}
        return expiry;
    }

    /** 照 A isAdaptiveStream：HLS/DASH 子切片签名强绑定。 */
    private boolean isAdaptiveStream(String url) {
        String u = url.toLowerCase(Locale.ROOT);
        String path = u.contains("?") ? u.substring(0, u.indexOf('?')) : u;
        if (path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".mov")
                || path.endsWith(".flv") || path.endsWith(".webm")
                || path.endsWith(".avi")) return false;
        return u.contains(".m3u8") || u.contains("type=hls") || u.contains("format=hls")
                || u.contains(".mpd") || u.contains("type=mpd")
                || u.contains("type=dash") || u.contains("format=mpd")
                || u.contains("format=dash");
    }

    private boolean seamlessEligible(String url) {
        if (TextUtils.isEmpty(url) || isWebPage(url)) return false;
        String u = url.toLowerCase(Locale.ROOT);
        return !u.startsWith("rtmp://") && !u.startsWith("rtsp://")
                && !(u.contains("?") ? u.substring(0, u.indexOf('?')) : u).endsWith(".iso");
    }

    /** 预载失败退避记账：同集 2/4/8/16 秒递增、最多 4 次，之后本集不再预载。 */
    private void notePreloadFailure(int next) {
        if (preloadFailForIdx != next) { preloadFailForIdx = next; preloadFailCount = 0; }
        preloadFailCount++;
        long delay = Math.min(16_000L, 2_000L << Math.min(3, preloadFailCount - 1));
        preloadRetryAt = System.currentTimeMillis() + delay;
    }

    private void resolvePreload(int next) {
        preloadResolving = true;
        preloadResolvingIdx = next;
        preloadResolveStartedAt = System.currentTimeMillis();
        preloadForIdx = episodeIndex;
        final int generation = ++preloadGeneration;
        final int forIdx = episodeIndex;
        Movie.Video.UrlBean.UrlInfo.InfoBean ep = episodes().get(next);
        String flag = lines().get(lineIndex).flag;
        if (preloadResolveToken != null) preloadResolveToken.cancel();
        final PlayResolve.Token token = new PlayResolve.Token();
        preloadResolveToken = token;
        SourceViewModel vm = new SourceViewModel();
        Observer<JSONObject>[] observerRef = new Observer[1];
        Runnable[] cleanupRef = new Runnable[1];
        Observer<JSONObject> observer = result -> {
            if (cleanupRef[0] != null) {
                observerCleanups.remove(cleanupRef[0]);
                cleanupRef[0].run();
                cleanupRef[0] = null;
            }
            if (generation != preloadGeneration || destroyed || isFinishing()
                    || player == null || token.cancelled()) return;
            // 手动合并等待时集号已切到目标集，结果照收不丢（照 Kore 合并）
            if (episodeIndex != forIdx && preloadResolveWaiter == null) {
                preloadResolving = false; preloadResolvingIdx = -1; return;
            }
            if (result == null) {
                preloadResolving = false; preloadResolvingIdx = -1;
                notePreloadFailure(next);
                finishPreloadResolveWaiter(false);
                return;
            }
            // 共用解析入口（与点播/短剧同一套）：画质按记忆名选档入队，
            // 网页地址 JSON 解析->后台嗅探（不弹验证窗）->直连兜底。
            PlayResolve.resolve(this, main, token, sourceKey, result,
                    preferredQualityName, false, null,
                    (resolved, error, webPage) -> {
                        if (generation != preloadGeneration || destroyed
                                || (episodeIndex != forIdx
                                        && preloadResolveWaiter == null)
                                || token.cancelled())
                            return;
                        preloadResolving = false;
                        preloadResolvingIdx = -1;
                        if (resolved == null || TextUtils.isEmpty(resolved.url)) {
                            notePreloadFailure(next);
                            finishPreloadResolveWaiter(false);
                            return;
                        }
                        preloadQualities.clear();
                        preloadQualityHeaders.clear();
                        for (PlayResolve.Quality q : resolved.qualities) {
                            preloadQualities.add(new String[]{q.name, q.url});
                            preloadQualityHeaders.add(q.headers);
                        }
                        preloadQualityIndex = resolved.qualityIndex;
                        preloadSubs.clear();
                        preloadSubs.addAll(resolved.subs);
                        preloadIdx = next;
                        preloadUrl = resolved.url;
                        preloadDanmakuUrl = resolved.danmakuUrl;
                        preloadHeaders = resolved.headers;
                        preloadKey = stableCacheKey(flag, ep.url);
                        preloadExpiresAt = preloadExpiryMs(preloadUrl);
                        preloadFailCount = 0;
                        finishPreloadResolveWaiter(true);
                    });
        };
        observerRef[0] = observer;
        vm.playResult.observeForever(observer);
        cleanupRef[0] = () -> vm.playResult.removeObserver(observerRef[0]);
        observerCleanups.add(cleanupRef[0]);
        try {
            vm.getPlay(sourceKey, flag, vodId + "|" + flag + "|" + next, ep.url, "");
        } catch (Throwable e) {
            if (cleanupRef[0] != null) {
                observerCleanups.remove(cleanupRef[0]);
                cleanupRef[0].run();
                cleanupRef[0] = null;
            }
            preloadResolving = false;
            preloadResolvingIdx = -1;
            notePreloadFailure(next);
            finishPreloadResolveWaiter(false);
        }
    }

    private boolean isWebPage(String url) {
        return PlayResolve.isWebPage(url);
    }

    // ------------------------------------------------------------ 自动换源续播/出错恢复
    // 照上游 2.0.0（开关 Koh 定默认开）：等待默认 45 秒（15–120 秒或仅报错时换）。
    // 起播等满等待秒数还没出画、播放中缓冲等满等待的 2/3（45 秒档即
    // 30 秒）还没好、或出错恢复阶梯走完，就去别的站源搜同一部、按集号
    // 对上同一集、带已播位置和画质接着播。只换可换源（changeable）的
    // 站源，失败过的站源/线路 10 分钟内不再重复试，找不到提示手动选。
    // 用户手动换集/刷新/退出时取消，不抢操作；换源后预载队列作废重建
    // （cancelPreload + playEpisode 正常起播，后续预载按新源重新入队）。

    private boolean autoSwitchEnabled() {
        // 与上游同键：mobile_auto_fallback，Koh 定默认开
        return Prefs.bool("mobile_auto_fallback", true);
    }

    /** 等待档位与上游同键同值（mobile_fallback_wait 存档位名）：
     *  默认档起播 45 秒/缓冲 30 秒，其余档起播缓冲同秒数，仅报错档不计时。
     *  返回 {起播秒, 缓冲秒}，0 = 不计时触发。 */
    private int[] autoSwitchWaitSec() {
        String wait = Prefs.str("mobile_fallback_wait", "DEFAULT");
        switch (wait) {
            case "SECONDS_15": return new int[]{15, 15};
            case "SECONDS_30": return new int[]{30, 30};
            case "SECONDS_45": return new int[]{45, 45};
            case "SECONDS_60": return new int[]{60, 60};
            case "SECONDS_90": return new int[]{90, 90};
            case "SECONDS_120": return new int[]{120, 120};
            case "ERROR_ONLY": return new int[]{0, 0};
            default: return new int[]{45, 30};
        }
    }

    private void cancelAutoSwitch() {
        autoSwitchGen++;
        autoSwitching = false;
        pendingAutoSwitchReason = null; // 手动操作取消挂起的换源
        if (errorRecoverRunnable != null) {
            main.removeCallbacks(errorRecoverRunnable);
            errorRecoverRunnable = null;
        }
    }

    private boolean recentlyFailed(java.util.Map<String, Long> map, String key) {
        // 照上游：本轮播放内失败过的站源/线路不再重复试，
        // 用户手动换集/刷新时清账（playEpisode），不设过期回头试。
        return map.containsKey(key);
    }

    private void markFailed(String srcKey, String flag) {
        long now = System.currentTimeMillis();
        if (srcKey != null && !srcKey.isEmpty()) failedSourceAt.put(srcKey, now);
        String lineSrc = srcKey == null ? sourceKey : srcKey;
        if (lineSrc != null && flag != null)
            failedLineAt.put(lineSrc + "|" + flag, now);
    }

    /** 起播/缓冲看门狗（500ms tick 驱动）：暂停时计时暂停，不误触发。 */
    private void checkPlayWatchdog() {
        if (destroyed || episodeIndex < 0 || player == null
                || autoSwitching) return;
        long now = System.currentTimeMillis();
        if (player.isPlaying()) {
            bufferingSince = 0;
            if (playingStableSince == 0) playingStableSince = now;
            else if (now - playingStableSince > 10_000) errorStage = 0;
        } else {
            playingStableSince = 0;
        }
        if (!autoSwitchEnabled()) return;
        int[] waitSec = autoSwitchWaitSec();
        if (waitSec[0] <= 0) return; // 仅报错时换：超时不触发
        long watchdogDelta = lastWatchdogAt > 0
                ? Math.max(0, now - lastWatchdogAt) : 0;
        lastWatchdogAt = now;
        if (!player.getPlayWhenReady()) {
            // 用户暂停：等待计时跟着暂停，恢复后接着算，不一恢复就换源。
            // 冻结量按两次看门狗的真实间隔（暂停降拍后一拍 5 秒，
            // 按固定 1 秒冻会漏 4 秒进等待计时、一恢复就误换源）。
            if (startupSince > 0) startupSince += watchdogDelta;
            if (bufferingSince > 0) bufferingSince += watchdogDelta;
            return;
        }
        if (awaitingStart && startupSince > 0
                && now - startupSince > waitSec[0] * 1000L) {
            startAutoSwitch("起播等太久");
            return;
        }
        if (!awaitingStart
                && player.getPlaybackState() == Player.STATE_BUFFERING) {
            if (bufferingSince == 0) bufferingSince = now;
            if (now - bufferingSince > waitSec[1] * 1000L)
                startAutoSwitch("缓冲卡住");
        } else if (player.getPlaybackState() == Player.STATE_READY) {
            bufferingSince = 0;
        }
    }

    /** EXO 错误诊断：错误码+名+HTTP 状态（本地代理/jar 回 404/500 一眼可见）。 */
    private String describePlayerError(
            androidx.media3.common.PlaybackException e) {
        StringBuilder sb = new StringBuilder("EXO错误=");
        try { sb.append(e.errorCode).append("/").append(e.getErrorCodeName()); }
        catch (Throwable ignored) { sb.append("?"); }
        Throwable cause = e.getCause();
        int depth = 0;
        while (cause != null && depth++ < 5) {
            if (cause instanceof androidx.media3.datasource
                    .HttpDataSource.InvalidResponseCodeException) {
                sb.append(",HTTP=").append(((androidx.media3.datasource
                        .HttpDataSource.InvalidResponseCodeException) cause)
                        .responseCode);
                break;
            }
            cause = cause.getCause();
        }
        return sb.toString();
    }

    /** 失败提示诊断后缀：错误码 | 解析线路 | 地址类型（不含签名参数值）。 */
    private String diagSuffix() {
        StringBuilder sb = new StringBuilder();
        if (!lastErrorDiag.isEmpty()) sb.append(lastErrorDiag);
        if (!lastResolveDiag.isEmpty()) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(lastResolveDiag);
        }
        if (!currentPlayUrl.isEmpty()) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(PlayResolve.describeUrl(currentPlayUrl, currentPlayHeaders));
        }
        String proxyDiag = ApiConfig.get().proxyDiag();
        if (!proxyDiag.isEmpty()) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(proxyDiag);
        }
        return " [诊断 " + (sb.length() == 0 ? "未起播/无解析赢家" : sb) + "]";
    }

    private void showPlayError(String msg) {
        if ((msg.contains("播放失败") || msg.contains("播放不顺")
                || msg.contains("播放出错")) && !msg.contains("[诊断"))
            msg = msg + diagSuffix();
        playErrorText = msg;
        if (statusTv != null) statusTv.setText(msg);
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        if (fullscreen) {
            setControlsVisible(true);
            if (chromeStatus != null) {
                chromeStatus.setText(msg);
                chromeStatus.setVisibility(View.VISIBLE);
            }
        }
    }

    /** 出错恢复阶梯：等一小会儿自恢复 -> 同源同线路重解析一次 -> 换源。 */
    private void handlePlayError() {
        final int epIdx = episodeIndex;
        long pos = player == null ? 0 : Math.max(0, player.getCurrentPosition());
        if (pos <= 0 && resumeForEpisode == epIdx) pos = resumePos;
        final long resumeAt = pos;
        if (errorStage == 0) {
            errorStage = 1;
            String msg = "播放出错，正在恢复…" + diagSuffix();
            playErrorText = msg;
            if (statusTv != null) statusTv.setText(msg);
            if (errorRecoverRunnable != null)
                main.removeCallbacks(errorRecoverRunnable);
            errorRecoverRunnable = () -> {
                errorRecoverRunnable = null;
                if (destroyed || autoSwitching || episodeIndex != epIdx
                        || player == null || !player.getPlayWhenReady()) return;
                // 等待期间播放器已自己恢复（错误清了/在播）就不折腾
                if (player.getPlayerError() == null
                        && (player.isPlaying()
                        || player.getPlaybackState() == Player.STATE_READY))
                    return;
                resumePos = resumeAt;
                resumeForEpisode = epIdx;
                awaitingStart = true;
                startupSince = System.currentTimeMillis();
                try {
                    player.seekTo(resumeAt);
                    player.prepare();
                    player.play();
                } catch (Throwable e) {
                    // 自恢复动作本身抛错：立刻走下一阶重解析，
                    // 旧版吞掉后只能等看门狗 45 秒才换源。
                    if (!destroyed && episodeIndex == epIdx) handlePlayError();
                }
            };
            main.postDelayed(errorRecoverRunnable, 1500); // 照上游等 1.5 秒自恢复
            return;
        }
        if (errorStage == 1) {
            errorStage = 2;
            String msg = "播放出错，正在重新解析…" + diagSuffix();
            playErrorText = msg;
            if (statusTv != null) statusTv.setText(msg);
            resumePos = resumeAt;
            resumeForEpisode = epIdx;
            keepErrorStage = true;
            playEpisode(epIdx, true);
            return;
        }
        if (autoSwitchEnabled() && !autoSwitching) {
            startAutoSwitch("播放出错");
        } else {
            showPlayError("播放出错，可按刷新或换线路");
        }
    }

    private void startAutoSwitch(String reason) {
        if (autoSwitching || destroyed || episodeIndex < 0)
            return;
        if (lastResolveDiag.isEmpty() && lastErrorDiag.isEmpty()
                && currentPlayUrl.isEmpty())
            lastResolveDiag = "自动换源原因=" + reason;
        if (!resumed) {
            // 退后台绝不自动换源起播（旧版搜索回调回来直接 playEpisode，
            // 人不在电视前它自己播起来）；挂起，回前台再换。
            pendingAutoSwitchReason = reason;
            return;
        }
        pendingAutoSwitchReason = null;
        if (!autoSwitchEnabled()) {
            showPlayError("播放不顺，可按刷新或换线路");
            return;
        }
        // 照上游：当前站源不可换源（changeable=0）不自动换，提示手动
        try {
            com.github.tvbox.osc.bean.SourceBean cur =
                    ApiConfig.get().getSource(sourceKey);
            if (cur != null && !cur.isChangeable()) {
                showPlayError("播放不顺，可按刷新或换线路");
                return;
            }
        } catch (Throwable ignored) {}
        String title = vodName == null ? "" : vodName.trim();
        if (title.isEmpty() || episodeIndex >= episodes().size()) {
            showPlayError("播放失败，未找到匹配的剧集，请手动选择");
            return;
        }
        String epName = episodes().get(episodeIndex).name;
        long pos = player == null ? 0 : Math.max(0, player.getCurrentPosition());
        if (pos <= 0 && resumeForEpisode == episodeIndex) pos = resumePos;
        int year = detail == null ? 0 : detail.year;
        // 当前线路记失败：这一轮不再回头试它，防循环
        String curFlag = lineIndex >= 0 && lineIndex < lines().size()
                ? lines().get(lineIndex).flag : "";
        markFailed(null, curFlag);
        // 先切换同站源其他线路（照上游）：集号+季号严格对上且唯一才切
        List<Movie.Video.UrlBean.UrlInfo> ls = lines();
        for (int li = 0; li < ls.size(); li++) {
            if (li == lineIndex) continue;
            Movie.Video.UrlBean.UrlInfo line = ls.get(li);
            if (line == null || line.beanList == null || line.beanList.isEmpty())
                continue;
            if (recentlyFailed(failedLineAt, sourceKey + "|" + line.flag))
                continue;
            int match = findEpisodeInLine(line, epName, title,
                    episodes().size());
            if (match < 0) continue;
            cancelPreload();
            if (playResolveToken != null) playResolveToken.cancel();
            lineIndex = li;
            lineAdapter.notifyDataSetChanged();
            episodeAdapter.notifyDataSetChanged();
            refreshEpRangeBar();
            resumePos = pos;
            resumeForEpisode = match;
            keepErrorStage = true;
            String msg = "播放失败，切换线路 " + line.flag + diagSuffix();
            playErrorText = "";
            if (statusTv != null) statusTv.setText(msg);
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
            playEpisode(match, true);
            return;
        }
        // 同站源线路都试过：当前站源记失败，跨站源并行搜同名影片
        markFailed(sourceKey, curFlag);
        autoSwitching = true;
        final int gen = ++autoSwitchGen;
        cancelPreload();
        if (playResolveToken != null) playResolveToken.cancel();
        playGeneration++;
        awaitingStart = false;
        bufferingSince = 0;
        String msg = "播放失败，正在向其他站源查询同名影片…" + diagSuffix();
        playErrorText = msg;
        if (statusTv != null) statusTv.setText(msg);
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        List<com.github.tvbox.osc.bean.SourceBean> candidates = new ArrayList<>();
        try {
            List<com.github.tvbox.osc.bean.SourceBean> all =
                    ApiConfig.get().getSourceBeanList();
            if (all != null) for (com.github.tvbox.osc.bean.SourceBean b : all) {
                if (b == null || TextUtils.isEmpty(b.getKey())) continue;
                if (b.getHide() == 1) continue;
                if (!b.isSearchable() || !b.isChangeable()) continue;
                if (recentlyFailed(failedSourceAt, b.getKey())) continue;
                candidates.add(b);
            }
        } catch (Throwable ignored) {}
        // 照上游：最多 10 个站源并行、整轮 20 秒、单个搜索/详情各等 6 秒，
        // 第一个对上同集的胜出，其余作废。32 位并行降到 3 个、
        // 整轮放宽到 40 秒：搜索线程封顶后新搜要排队等，
        // 还按 10 并行+20 秒判死，排队的还没开跑就全超时了。
        final long resumeAt = pos;
        final int[] state = {0, 0}; // {已启动下标, 在飞数}
        final boolean[] finished = {false};
        Runnable finishNone = () -> {
            if (finished[0] || gen != autoSwitchGen || destroyed) return;
            finished[0] = true;
            autoSwitchGen++; // 在飞候选全部作废，晚到的命中不许再落地
            autoSwitching = false;
            showPlayError("播放失败，未找到匹配的剧集，请手动选择");
        };
        main.postDelayed(finishNone, Ui.lite32() ? 40_000 : 20_000);
        Runnable[] launch = new Runnable[1];
        launch[0] = () -> {
            while (!finished[0] && gen == autoSwitchGen && !destroyed
                    && state[1] < (Ui.lite32() ? 3 : 10)
                    && state[0] < candidates.size()) {
                com.github.tvbox.osc.bean.SourceBean bean =
                        candidates.get(state[0]++);
                state[1]++;
                tryAutoSwitchCandidate(gen, bean, title, epName, resumeAt, year,
                        () -> {
                            state[1]--;
                            if (finished[0] || gen != autoSwitchGen) return;
                            if (state[0] >= candidates.size() && state[1] <= 0)
                                finishNone.run();
                            else launch[0].run();
                        },
                        () -> finished[0] = true);
            }
            if (!finished[0] && candidates.isEmpty()) finishNone.run();
        };
        launch[0].run();
    }

    /** 单个站源：搜同名（同名+年份校验防串片）-> 拉详情 -> 严格对集。
     *  观察者用完自摘：旧版每个候选往 observerCleanups 里塞两条，
     *  只增不减、退页才解绑，换几次源就攒几十个观察者挂在
     *  已废弃的 ViewModel 上。命中/落空/超时都立刻摘干净。 */
    private void tryAutoSwitchCandidate(int gen,
            com.github.tvbox.osc.bean.SourceBean bean, String title,
            String epName, long pos, int year, Runnable onMiss,
            Runnable onHit) {
        String key = bean.getKey();
        boolean[] done = {false};
        Runnable[] cleanups = new Runnable[2];
        Runnable[] missRef = new Runnable[1];
        Runnable removeObservers = () -> {
            for (int i = 0; i < cleanups.length; i++) {
                if (cleanups[i] == null) continue;
                observerCleanups.remove(cleanups[i]);
                try { cleanups[i].run(); } catch (Throwable ignored) {}
                cleanups[i] = null;
            }
        };
        Runnable miss = () -> {
            if (done[0]) return;
            done[0] = true;
            if (missRef[0] != null) main.removeCallbacks(missRef[0]);
            removeObservers.run();
            if (gen == autoSwitchGen && !destroyed) onMiss.run();
        };
        missRef[0] = miss;
        // 32 位搜索排队等线程：单个候选放宽到 20 秒（64 位 12 秒照旧）
        main.postDelayed(miss, Ui.lite32() ? 20_000 : 12_000);
        SourceViewModel vm = new SourceViewModel();
        vm.setResolvePushDetails(false);
        Observer<com.github.tvbox.osc.bean.AbsXml> observer = data -> {
            if (done[0] || gen != autoSwitchGen || destroyed) return;
            Movie.Video hit = null;
            if (data != null && data.movie != null && data.movie.videoList != null) {
                for (Movie.Video v : data.movie.videoList) {
                    if (v == null || TextUtils.isEmpty(v.id)) continue;
                    if ("folder".equals(v.tag)) continue;
                    if (!title.equals(v.name == null ? "" : v.name.trim()))
                        continue;
                    if (year > 0 && v.year > 0 && v.year != year) continue;
                    hit = v;
                    break;
                }
            }
            if (hit == null) { miss.run(); return; }
            final Movie.Video found = hit;
            SourceViewModel detailVm = new SourceViewModel();
            detailVm.setResolvePushDetails(false);
            Observer<com.github.tvbox.osc.bean.AbsXml> detailObserver = detailData -> {
                if (done[0] || gen != autoSwitchGen || destroyed) return;
                Movie.Video newDetail = null;
                if (detailData != null && detailData.movie != null
                        && detailData.movie.videoList != null
                        && !detailData.movie.videoList.isEmpty())
                    newDetail = detailData.movie.videoList.get(0);
                if (newDetail == null
                        || !title.equals(newDetail.name == null
                                ? "" : newDetail.name.trim())
                        || (year > 0 && newDetail.year > 0
                                && newDetail.year != year)
                        || (!TextUtils.isEmpty(newDetail.sourceKey)
                                && !key.equals(newDetail.sourceKey))) {
                    miss.run();
                    return;
                }
                int[] lineEp = findLineEpisode(key, newDetail, epName, title);
                if (lineEp == null) { miss.run(); return; }
                done[0] = true;
                if (missRef[0] != null) main.removeCallbacks(missRef[0]);
                removeObservers.run();
                onHit.run();
                // 代次推进：其余在飞候选晚到命中也不许二次落地盖掉这家
                int adoptGen = ++autoSwitchGen;
                adoptAutoSwitchSource(adoptGen, bean, found, newDetail,
                        lineEp[0], lineEp[1], pos);
            };
            detailVm.detailResult.observeForever(detailObserver);
            cleanups[1] = () -> detailVm.detailResult.removeObserver(detailObserver);
            observerCleanups.add(cleanups[1]);
            try {
                detailVm.getDetail(key, found.id, true);
            } catch (Throwable e) {
                miss.run();
            }
        };
        vm.detailFallbackSearchResult.observeForever(observer);
        cleanups[0] = () -> vm.detailFallbackSearchResult.removeObserver(observer);
        observerCleanups.add(cleanups[0]);
        try {
            vm.getDetailFallbackSearch(key, title, "autoFallback");
        } catch (Throwable e) {
            miss.run();
        }
    }

    /** 严格对集（照上游 FallbackEpisode）：集号+季号都对上且唯一才算，
     *  缺集/重复集号/季度不明确返回 -1 让用户手动选，不用下标硬凑。
     *  集号解析不出时只认集名原文相同且单集对单集。 */
    private int findEpisodeInLine(Movie.Video.UrlBean.UrlInfo line,
                                  String epName, String title, int curCount) {
        String label = epName == null ? "" : epName.trim();
        int number = parseEpisodeNum(label);
        int titleSeason = parseSeasonNum(title);
        int season = parseSeasonNum(label);
        if (season < 0) season = titleSeason;
        int found = -1;
        for (int i = 0; i < line.beanList.size(); i++) {
            String cand = line.beanList.get(i).name == null
                    ? "" : line.beanList.get(i).name.trim();
            int otherSeason = parseSeasonNum(cand);
            if (otherSeason < 0) otherSeason = titleSeason;
            if ((season < 0 ? 1 : season) != (otherSeason < 0 ? 1 : otherSeason))
                continue;
            boolean match = number > 0
                    ? parseEpisodeNum(cand) == number
                    : cand.equals(label)
                            && (curCount == 1) == (line.beanList.size() == 1);
            if (!match) continue;
            if (found >= 0) return -1; // 重复集号不明确，不硬选
            found = i;
        }
        return found;
    }

    /** 在新站源详情里找同一集：逐线路严格对集，失败过的线路跳过。 */
    private int[] findLineEpisode(String srcKey, Movie.Video newDetail,
                                  String epName, String title) {
        if (newDetail.urlBean == null || newDetail.urlBean.infoList == null)
            return null;
        List<Movie.Video.UrlBean.UrlInfo> ls = newDetail.urlBean.infoList;
        ls.removeIf(l -> l != null
                && Movie.Video.UrlBean.UrlInfo.isToolFlag(l.flag));
        int curCount = episodes().size();
        for (int li = 0; li < ls.size(); li++) {
            Movie.Video.UrlBean.UrlInfo line = ls.get(li);
            if (line == null || line.beanList == null || line.beanList.isEmpty())
                continue;
            if (recentlyFailed(failedLineAt, srcKey + "|" + line.flag)) continue;
            int match = findEpisodeInLine(line, epName, title, curCount);
            if (match >= 0) return new int[]{li, match};
        }
        return null;
    }

    /** 换源落地：整套状态换成新站源（线路/选集/源名），带位置+画质续播。 */
    private void adoptAutoSwitchSource(int gen,
            com.github.tvbox.osc.bean.SourceBean bean, Movie.Video found,
            Movie.Video newDetail, int newLine, int newEp, long pos) {
        if (gen != autoSwitchGen || destroyed) return;
        autoSwitching = false;
        if (!resumed) {
            // 搜索在后台跑完也不许起播：挂起，回前台重新换源
            pendingAutoSwitchReason = "播放失败";
            return;
        }
        sourceKey = bean.getKey();
        vodId = found.id;
        detail = newDetail;
        if (!TextUtils.isEmpty(cleanDisplayName(detail.name)))
            detail.name = vodName; // 同一部，标题保持用户看的那份不跳字
        strippedLines = null;
        strippedLinesSize = -1;
        lineIndex = newLine;
        episodeIndex = -1;
        if (sourceCapsuleTv != null)
            sourceCapsuleTv.setText(cleanDisplayName(sourceName()));
        lineAdapter.notifyDataSetChanged();
        episodeAdapter.notifyDataSetChanged();
        refreshEpRangeBar();
        resumePos = pos;
        resumeForEpisode = newEp;
        keepErrorStage = true; // 新源再出错继续换下一个，不从头走阶梯
        String msg = "已自动换到「" + bean.getName() + "」接着播";
        playErrorText = "";
        if (statusTv != null) statusTv.setText(msg);
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
        playEpisode(newEp, true);
    }

    // ------------------------------------------------------------ 全屏/控件显隐/按键
    /** 画面比例真消费（play_scale，照 A MeasureHelper）：0默认保比例 1=16:9 2=4:3 3填充 4原始 5裁剪。 */
    private void applySurfaceAspect() {
        if (videoW <= 0 || videoH <= 0 || playerFrame == null) return;
        playerFrame.post(() -> {
            int fw = playerFrame.getWidth(), fh = playerFrame.getHeight();
            if (fw <= 0 || fh <= 0) return;
            int w = fw, h = fh;
            switch (scaleMode()) {
                case 1:
                    if (h > w * 9 / 16) h = w * 9 / 16; else w = h * 16 / 9;
                    break;
                case 2:
                    if (h > w * 3 / 4) h = w * 3 / 4; else w = h * 4 / 3;
                    break;
                case 3:
                    break; // 填充：拉满容器
                case 4:
                    w = videoW; h = videoH;
                    break;
                case 5: {
                    float scale = Math.max((float) fw / videoW, (float) fh / videoH);
                    w = Math.round(videoW * scale);
                    h = Math.round(videoH * scale);
                    break;
                }
                default: {
                    float scale = Math.min((float) fw / videoW, (float) fh / videoH);
                    w = Math.round(videoW * scale);
                    h = Math.round(videoH * scale);
                    break;
                }
            }
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    Math.max(1, w), Math.max(1, h));
            lp.gravity = Gravity.CENTER;
            surface.setLayoutParams(lp);
        });
    }

    private void setFullscreen(boolean full) {
        if (fullscreen == full) { if (full) setControlsVisible(true); return; }
        fullscreen = full;
        playerFrame.setForeground(full ? null : Ui.posterFrame(this));
        if (cinemaLayout && playingLineTv != null)
            playingLineTv.setVisibility(full ? View.GONE : View.VISIBLE);
        danmaku.setFrozen(true);
        if (full) {
            // 记进入点：退全屏焦点回这里，不恒落小窗
            View cur = getCurrentFocus();
            if (cur != null && cur != playerFrame && dockIndexOf(cur) < 0)
                fullscreenReturnFocus = cur;
            playerFrame.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            setControlsVisible(true);
            dock[0].requestFocus();
        } else {
            panelScroll.setVisibility(View.GONE);
            // 选集面板也要摘：旧版只藏 panelScroll，epPanel 还 VISIBLE
            // 躲在 chrome 里，再进全屏方向键被它劫持（dock 动不了）
            if (epPanel != null) epPanel.setVisibility(View.GONE);
            panelAdjusters = null;
            panelReturn = null;
            if (slotRef != null) placePlayerSmall(slotRef);
            setControlsVisible(false);
            // 退全屏焦点落小窗（定版规则），不回进入点；
            // 藏 chrome 会让系统在布局帧里几何找焦点，布局后再定一次压住，
            // 播放窗尺寸/位置也布局后再对一次槽位，防退回时错位。
            fullscreenReturnFocus = null;
            if (dramaMode || tabIndex == 0)
                playerFrame.setVisibility(View.VISIBLE);
            playerFrame.requestFocus();
            playerFrame.post(() -> {
                if (fullscreen) return;
                if (slotRef != null) placePlayerSmall(slotRef);
                if (playerFrame.isShown()) playerFrame.requestFocus();
            });
        }
        applySurfaceAspect();
        main.postDelayed(() -> danmaku.setFrozen(false), 80);
    }

    private void setControlsVisible(boolean visible) {
        // 全屏藏栏前先把焦点交给播放窗：焦点若还留在胶囊上，chrome 一 GONE
        // 焦点就丢，系统几何找焦点会甩到详情页签（简介），页签落焦切页签
        // 又缩播放窗，看着就是全屏自动退回小屏。自动藏栏（5 秒）走的就是这里。
        boolean hidingInFullscreen = !visible && fullscreen;
        if (hidingInFullscreen && playerFrame != null) playerFrame.requestFocus();
        controlsVisible = visible && fullscreen;
        chrome.setVisibility(controlsVisible ? View.VISIBLE : View.GONE);
        if (hidingInFullscreen && playerFrame != null) {
            playerFrame.post(() -> {
                if (fullscreen && !controlsVisible && playerFrame.isShown())
                    playerFrame.requestFocus();
            });
        }
        if (player != null) updateMiniProgress(
                player.getCurrentPosition(), player.getDuration());
        updateWatermark();
        main.removeCallbacks(hideControls);
        if (!controlsVisible) {
            panelScroll.setVisibility(View.GONE);
            if (epPanel != null) epPanel.setVisibility(View.GONE);
        }
        if (controlsVisible && !panelVisible()) {
            main.postDelayed(hideControls, 5000);
            syncDock();
            if (player != null) updateChrome(player.getCurrentPosition(), player.getDuration());
        }
        if (segmentRow != null) segmentRow.setTag(null);
        if (player != null)
            updateSegmentCapsule(player.getCurrentPosition(), player.getDuration());
    }

    private void pokeControls() {
        if (fullscreen && controlsVisible && !panelVisible()) {
            main.removeCallbacks(hideControls);
            main.postDelayed(hideControls, 5000);
        }
    }

    private int dockIndexOf(View f) {
        for (int i = 0; i < 12; i++) if (dock[i] == f) return i;
        return -1;
    }

    /** 剧情/剧评单列里从 from 沿 dir 找下一个可聚焦行，跳过分区标题行
     *  （header 不可聚焦，±1 落它身上落焦失败、上下键像卡住）。没有返回 -1。 */
    private int nextAltFocusable(int from, int dir) {
        for (int p = from + dir; p >= 0 && p < altItems.size(); p += dir) {
            String a = altItems.get(p).length > 2 ? altItems.get(p)[2] : "";
            if (!"header".equals(a)) return p;
        }
        return -1;
    }

    /** 页签行下键落点：简介页签落播放中，其他页签落追更钮/内容首格。 */
    private void focusBelowTabs() {
        if (tabIndex == 0) {
            if (continueBtn != null) continueBtn.requestFocus();
        } else if (followBtn != null && followBtn.getVisibility() == View.VISIBLE) {
            followBtn.requestFocus();
        } else if (altAdapter != null && altAdapter.getItemCount() > 0) {
            // 首行可能是分区标题（电影剧情首行「演员阵容」），落首个可聚焦行
            int first = nextAltFocusable(-1, 1);
            if (first >= 0) Ui.focusGridItem(altGrid, first);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // 长按确认键倍速（mobile_long_press_speed）：全屏藏栏时按住加速，松开恢复；
        // 短按仍是唤出控件（松开时判定），不抢面板/胶囊里的确认键。
        if (!dramaMode && fullscreen && !controlsVisible && !panelVisible()
                && (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_CENTER
                || event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) centerDownAt = System.currentTimeMillis();
                if (!boostActive && centerDownAt > 0
                        && System.currentTimeMillis() - centerDownAt >= 450
                        && player != null && player.isPlaying()) {
                    boostActive = true;
                    player.setPlaybackSpeed(longPressSpeed());
                    Toast.makeText(this, speedLabel(longPressSpeed()) + " 快进中",
                            Toast.LENGTH_SHORT).show();
                }
                return true;
            }
            if (event.getAction() == KeyEvent.ACTION_UP) {
                centerDownAt = 0;
                if (boostActive) {
                    boostActive = false;
                    if (player != null) player.setPlaybackSpeed(speed);
                    return true;
                }
                setControlsVisible(true);
                dock[0].requestFocus();
                return true;
            }
        }
        if (event.getAction() == KeyEvent.ACTION_UP
                && (event.getKeyCode() == KeyEvent.KEYCODE_DPAD_LEFT
                || event.getKeyCode() == KeyEvent.KEYCODE_DPAD_RIGHT)
                && pendingSeekTarget >= 0) {
            main.removeCallbacks(commitSeekRunnable);
            commitPendingSeek();
            return true;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_BACK) {
                if (fullscreen && dismissLearnedPrompt()) return true;
                if (fullscreen && cancelSegmentPrompt()) return true; // 智能跳过倒计时先取消
                if (panelVisible()) {
                    // 子面板返回回上一级面板（从哪进回哪），一级面板才收回胶囊。
                    if (panelReturn != null) { Runnable back = panelReturn; back.run(); }
                    else closePanel();
                    return true;
                }
                // 返回分层（照原版蜂蜜）：面板先关 → 底部栏在先藏栏 → 栏没了才退小屏
                if (fullscreen && controlsVisible) {
                    setControlsVisible(false);
                    playerFrame.requestFocus();
                    playerFrame.post(() -> {
                        if (fullscreen && !controlsVisible) playerFrame.requestFocus();
                    });
                    return true;
                }
                if (fullscreen) { setFullscreen(false); return true; }
                return super.dispatchKeyEvent(event);
            }
            if (dramaMode && code == KeyEvent.KEYCODE_MENU && !panelVisible()) {
                if (!fullscreen) setFullscreen(true);
                setControlsVisible(true);
                showEpisodesPanel();
                return true;
            }
            if (dramaMode && fullscreen && !panelVisible() && !controlsVisible) {
                // 照现版：上下换集、确认暂停/播放、左右快进退 10 秒
                if (code == KeyEvent.KEYCODE_DPAD_UP) { playEpisode(episodeIndex - 1); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) { maybeLearnOutro(); playEpisode(episodeIndex + 1); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                    if (player != null) { if (player.isPlaying()) player.pause(); else player.play(); }
                    return true;
                }
            }
            if (fullscreen) {
                if (epPanelVisible()
                        && (code == KeyEvent.KEYCODE_DPAD_LEFT
                        || code == KeyEvent.KEYCODE_DPAD_RIGHT
                        || code == KeyEvent.KEYCODE_DPAD_UP
                        || code == KeyEvent.KEYCODE_DPAD_DOWN)) {
                    return onEpPanelKey(code);
                }
                if (panelVisible()) {
                    // 面板内：上下移行（两端停），左右停原行
                    View f = getCurrentFocus();
                    int idx = f == null ? -1 : panel.indexOfChild(f);
                    if (idx >= 0) {
                        if (code == KeyEvent.KEYCODE_DPAD_DOWN
                                && idx < panel.getChildCount() - 1) {
                            View next = panel.getChildAt(idx + 1);
                            next.requestFocus();
                            panelScroll.post(() -> panelScroll.scrollTo(0,
                                    Math.max(0, next.getTop() - Ui.dp(this, 56))));
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_UP && idx > 0) {
                            View prev = panel.getChildAt(idx - 1);
                            prev.requestFocus();
                            panelScroll.post(() -> panelScroll.scrollTo(0,
                                    Math.max(0, prev.getTop() - Ui.dp(this, 56))));
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_LEFT
                                || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            // 数值行左右直接调，原地刷文案，焦点留原行
                            if (panelAdjusters != null && panelAdjusters.containsKey(idx)) {
                                String label = panelAdjusters.get(idx).apply(
                                        code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                                if (label != null && f instanceof Button) {
                                    ((Button) f).setText(label);
                                    applyPanelFill((Button) f, label, true);
                                }
                            }
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_UP
                                || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                            return true;
                        }
                    } else if (code == KeyEvent.KEYCODE_DPAD_LEFT
                            || code == KeyEvent.KEYCODE_DPAD_RIGHT
                            || code == KeyEvent.KEYCODE_DPAD_UP
                            || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                        return true; // 面板开着焦点不在面板里，方向键也不逃到下层
                    }
                } else if (!controlsVisible) {
                    if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                            || code == KeyEvent.KEYCODE_DPAD_UP
                            || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                        // 上下也唤出控件：不拦的话焦点会跑到全屏底下盖着的详情控件上。
                        setControlsVisible(true);
                        dock[0].requestFocus();
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                        seekBy(-1, event.getRepeatCount());
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        seekBy(1, event.getRepeatCount());
                        return true;
                    }
                } else {
                    View focusNow = getCurrentFocus();
                    if (focusNow == segmentBtn || focusNow == segmentCancelBtn) {
                        pokeControls();
                        if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                            dock[0].requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_RIGHT
                                && focusNow == segmentBtn
                                && segmentCancelBtn.getVisibility() == View.VISIBLE) {
                            segmentCancelBtn.requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_LEFT
                                && focusNow == segmentCancelBtn) {
                            segmentBtn.requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_UP
                                || code == KeyEvent.KEYCODE_DPAD_LEFT
                                || code == KeyEvent.KEYCODE_DPAD_RIGHT) return true;
                    }
                    int di = dockIndexOf(getCurrentFocus());
                    if (di >= 0) {
                        pokeControls();
                        // 底栏左右两端停住不循环：首钮左键/末钮右键停原地
                        if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                            if (di > 0) dock[di - 1].requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            if (di < 11) dock[di + 1].requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_UP
                                && di != 9 && di != 10
                                && segmentRow != null
                                && segmentRow.getVisibility() == View.VISIBLE) {
                            segmentBtn.requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_UP
                                || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                            int delta = code == KeyEvent.KEYCODE_DPAD_UP ? 1 : -1;
                            if (di == 9) adjustSkipIntro(delta);
                            else if (di == 10) adjustSkipOutro(delta);
                            return true; // 上下停原钮
                        }
                    }
                }
            } else {
                // 详情全页四向通：小窗右→页签、下→播放中；页签↔图标↔操作行
                // ↔线路↔合集头↔选集上下贯通，左右行内走、左端回小窗，
                // 只在真边缘停（不交系统几何乱找）。
                View f = getCurrentFocus();
                if (f == playerFrame) {
                    if (dramaMode && code == KeyEvent.KEYCODE_DPAD_UP) {
                        playEpisode(episodeIndex - 1);
                        return true;
                    }
                    if (dramaMode && code == KeyEvent.KEYCODE_DPAD_DOWN) {
                        playEpisode(episodeIndex + 1);
                        return true;
                    }
                    if (dramaMode && (code == KeyEvent.KEYCODE_DPAD_CENTER
                            || code == KeyEvent.KEYCODE_ENTER)) {
                        if (player != null) { if (player.isPlaying()) player.pause(); else player.play(); }
                        return true;
                    }
                    if (dramaMode && code == KeyEvent.KEYCODE_DPAD_LEFT) {
                        seekBy(-1, event.getRepeatCount());
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        // 短剧右键进右栏当前集（旧版快进，右栏四向回不去）
                        if (dramaMode) focusEpisode(Math.max(0, episodeIndex));
                        else if (cinemaLayout && continueBtn != null) continueBtn.requestFocus();
                        else if (tabBtns[tabIndex] != null) tabBtns[tabIndex].requestFocus();
                        return true;
                    }
                    if (cinemaLayout && code == KeyEvent.KEYCODE_DPAD_UP) {
                        if (tabBtns[tabIndex] != null) tabBtns[tabIndex].requestFocus();
                        return true;
                    }
                    if (!dramaMode && code == KeyEvent.KEYCODE_DPAD_DOWN) {
                        if (cinemaLayout) focusEpisode(Math.max(0, episodeIndex));
                        else focusBelowTabs();
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT
                            || code == KeyEvent.KEYCODE_DPAD_UP
                            || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                        return true;
                    }
                } else if (f != null) {
                    int epPos = focusedAdapterPos(episodeGrid, f);
                    if (epPos >= 0 && cinemaLayout && !cinemaEpGrid) {
                        // 上下影院卡横排：左右走卡，上回当前播放源，下停边缘
                        if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                            if (epPos > 0) Ui.focusGridItem(episodeGrid, epPos - 1);
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            if (epPos < episodes().size() - 1)
                                Ui.focusGridItem(episodeGrid, epPos + 1);
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_UP) {
                            if (!lines().isEmpty()) focusLine(lineIndex);
                            else if (viewBtn != null) viewBtn.requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_DOWN) return true;
                    }
                    if (epPos >= 0) {
                        // 选集格严格同列/同行移动，不交系统几何找焦点；
                        // 第一列左键去小窗，第一行上键回当前线路（短剧停原地）。
                        int cols = epSpanCount();
                        if (Ui.moveGridFocus(episodeGrid, cols, episodes().size(), epPos, code,
                                dramaMode ? () -> { if (!lines().isEmpty()) focusLine(lineIndex); }
                                        : () -> focusEpHeadOrRange(),
                                // 剧场边缘死键统一停原地（与卡片横排左端一致），
                                // 不跳播放窗；经典版第一列左键回小窗照旧。
                                cinemaLayout ? null
                                        : () -> playerFrame.requestFocus(),
                                dramaMode ? () -> {
                                    // nearEnd 临近尾部也会触发，只认已在最后一行按下键
                                    if (code == KeyEvent.KEYCODE_DPAD_DOWN
                                            && epPos / cols >= (episodes().size() - 1) / cols
                                            && collectBtn != null) collectBtn.requestFocus();
                                } : null)) return true;
                    }
                    int linePos = focusedAdapterPos(lineList, f);
                    if (linePos >= 0 && dramaMode) {
                        if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                            if (linePos == 0) playerFrame.requestFocus();
                            else focusLine(linePos - 1);
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            if (linePos < lines().size() - 1) focusLine(linePos + 1);
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_UP) {
                            focusEpisode(Math.max(0, episodeIndex));
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                            if (collectBtn != null) collectBtn.requestFocus();
                            return true;
                        }
                    }
                    if (linePos >= 0 && !dramaMode) {
                        if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                            if (linePos == 0) {
                                if (!cinemaLayout) playerFrame.requestFocus();
                            } else focusLine(linePos - 1);
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            if (linePos < lines().size() - 1) focusLine(linePos + 1);
                            else if (cinemaLayout && viewBtn != null) viewBtn.requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_UP) {
                            continueBtn.requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                            if (cinemaLayout) focusEpisode(Math.max(0, episodeIndex));
                            else if (viewBtn != null) viewBtn.requestFocus();
                            else focusEpisode(Math.max(0, episodeIndex));
                            return true;
                        }
                    }
                    if (dramaMode && (f == collectBtn || f == dramaEpBtn
                            || f == dramaWatchBtn)) {
                        if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                            if (f == dramaEpBtn) collectBtn.requestFocus();
                            else playerFrame.requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            if (f == collectBtn && dramaEpBtn != null)
                                dramaEpBtn.requestFocus();
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_UP) {
                            if (f == dramaWatchBtn) collectBtn.requestFocus();
                            else if (!lines().isEmpty()) focusLine(lineIndex);
                            else focusEpisode(Math.max(0, episodeIndex));
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                            if (f != dramaWatchBtn && dramaWatchBtn != null)
                                dramaWatchBtn.requestFocus();
                            return true;
                        }
                    }
                    if (!dramaMode) {
                        // 操作行左右行内走、左端回小窗、上回页签、下进线路。
                        // 链里只放真在行上的钮：上下影院简介已移除，
                        // 旧链含已摘掉的简介钮，右键落到脱离界面的钮上
                        // 焦点就卡在收藏过不去（真机右边只能到收藏即此）。
                        View[] actionBtns = cinemaLayout
                                ? new View[]{continueBtn, collectBtn,
                                        danmakuBtn, layoutBtn}
                                : new View[]{continueBtn, collectBtn, layoutBtn};
                        for (int i = 0; i < actionBtns.length; i++) {
                            if (f == actionBtns[i] && actionBtns[i] != null) {
                                if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                                    if (i == 0) playerFrame.requestFocus();
                                    else if (actionBtns[i - 1] != null)
                                        actionBtns[i - 1].requestFocus();
                                    return true;
                                }
                                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                                    if (i < actionBtns.length - 1
                                            && actionBtns[i + 1] != null)
                                        actionBtns[i + 1].requestFocus();
                                    return true;
                                }
                                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                                    if (tabBtns[tabIndex] != null)
                                        tabBtns[tabIndex].requestFocus();
                                    return true;
                                }
                                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                                    if (!lines().isEmpty()) focusLine(lineIndex);
                                    else if (viewBtn != null) viewBtn.requestFocus();
                                    else focusEpisode(Math.max(0, episodeIndex));
                                    return true;
                                }
                            }
                        }
                        // 合集头三钮照 A 序：布局/定位/排序；左右三钮间走、
                        // 左端回当前线路、上线路、下分段条（>50集）或当前集
                        if (f == viewBtn || f == epLocateBtn || f == sortBtn) {
                            if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                                if (f == epLocateBtn) viewBtn.requestFocus();
                                else if (f == sortBtn) epLocateBtn.requestFocus();
                                else if (cinemaLayout && !lines().isEmpty())
                                    focusLine(lines().size() - 1);
                                else if (!lines().isEmpty()) focusLine(lineIndex);
                                else playerFrame.requestFocus();
                                return true;
                            }
                            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                                if (f == viewBtn) epLocateBtn.requestFocus();
                                else if (f == epLocateBtn) sortBtn.requestFocus();
                                return true;
                            }
                            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                                if (cinemaLayout && continueBtn != null)
                                    continueBtn.requestFocus();
                                else if (!lines().isEmpty()) focusLine(lineIndex);
                                else playerFrame.requestFocus();
                                return true;
                            }
                            if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                                if (!focusEpRangeChip())
                                    focusEpisode(Math.max(0, episodeIndex));
                                return true;
                            }
                        }
                        // 分段胶囊：左右段间走、上回合集头、下进当前集
                        if (epRangeRow != null && f.getParent() == epRangeRow) {
                            int idx = epRangeRow.indexOfChild(f);
                            if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                                if (idx > 0) epRangeRow.getChildAt(idx - 1).requestFocus();
                                return true;
                            }
                            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                                if (idx < epRangeRow.getChildCount() - 1)
                                    epRangeRow.getChildAt(idx + 1).requestFocus();
                                return true;
                            }
                            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                                if (viewBtn != null) viewBtn.requestFocus();
                                return true;
                            }
                            if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                                focusEpisode(Math.max(0, episodeIndex));
                                return true;
                            }
                        }
                        // 页签行：左右页签间走（落焦切页签），左端回小窗、
                        // 右端进三图标，下进内容，上停边缘
                        for (int i = 0; i < tabBtns.length; i++) {
                            if (f == tabBtns[i]) {
                                if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                                    if (i == 0) {
                                        if (!cinemaLayout) playerFrame.requestFocus();
                                    } else tabBtns[i - 1].requestFocus();
                                    return true;
                                }
                                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                                    if (i < tabBtns.length - 1)
                                        tabBtns[i + 1].requestFocus();
                                    else if (!cinemaLayout
                                            && danmakuTabBtn != null)
                                        danmakuTabBtn.requestFocus();
                                    return true;
                                }
                                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                                    focusBelowTabs();
                                    return true;
                                }
                                if (code == KeyEvent.KEYCODE_DPAD_UP) return true;
                            }
                        }
                        // 页签右端二图标：左右图标间走、左端回末页签、下进内容
                        View[] iconBtns = {danmakuTabBtn, starIconBtn};
                        for (int i = 0; i < iconBtns.length; i++) {
                            if (f == iconBtns[i] && iconBtns[i] != null) {
                                if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                                    if (i == 0) tabBtns[tabBtns.length - 1].requestFocus();
                                    else if (iconBtns[i - 1] != null)
                                        iconBtns[i - 1].requestFocus();
                                    return true;
                                }
                                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                                    if (i < iconBtns.length - 1
                                            && iconBtns[i + 1] != null)
                                        iconBtns[i + 1].requestFocus();
                                    return true;
                                }
                                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                                    if (tabIndex == 0 && cinemaLayout
                                            && layoutBtn != null)
                                        layoutBtn.requestFocus();
                                    // 下键落它等于死键：落页签下方内容
                                    else focusBelowTabs();
                                    return true;
                                }
                                if (code == KeyEvent.KEYCODE_DPAD_UP) return true;
                            }
                        }
                        // 追更钮（其他页签）：上回页签、下进内容、左回小窗
                        if (f == followBtn && followBtn != null) {
                            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                                if (tabBtns[tabIndex] != null)
                                    tabBtns[tabIndex].requestFocus();
                                return true;
                            }
                            if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                                int first = nextAltFocusable(-1, 1);
                                if (first >= 0) Ui.focusGridItem(altGrid, first);
                                return true;
                            }
                            if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                                // 剧场左边缘停原地，与其他边缘死键统一
                                if (!cinemaLayout) playerFrame.requestFocus();
                                return true;
                            }
                            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) return true;
                        }
                        int altPos = altGrid == null ? -1 : focusedAdapterPos(altGrid, f);
                        // 剧情(1)/剧评(3) 单列上下键先跳过分区标题行再落焦，
                        // 不走 moveGridFocus 的 ±1（落不可聚焦标题行会卡住）；
                        // 上方再无可聚焦行回追更钮/页签，下方没有停原地。
                        if (altPos >= 0 && (tabIndex == 1 || tabIndex == 3)
                                && (code == KeyEvent.KEYCODE_DPAD_UP
                                || code == KeyEvent.KEYCODE_DPAD_DOWN)) {
                            int target = nextAltFocusable(altPos,
                                    code == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1);
                            if (target >= 0) Ui.focusGridItem(altGrid, target);
                            else if (code == KeyEvent.KEYCODE_DPAD_UP) {
                                if (followBtn != null
                                        && followBtn.getVisibility() == View.VISIBLE)
                                    followBtn.requestFocus();
                                else if (tabBtns[tabIndex] != null)
                                    tabBtns[tabIndex].requestFocus();
                            }
                            return true;
                        }
                        // 剧情(1)/剧评(3) 是单列列表（selectTab 设 span=1），
                        // 移焦列数必须跟上，写死 4 列上下键跳错行
                        int altCols = tabIndex == 1 || tabIndex == 3 ? 1 : 4;
                        if (altPos >= 0 && Ui.moveGridFocus(altGrid, altCols,
                                altAdapter.getItemCount(), altPos, code,
                                () -> {
                                    if (followBtn != null
                                            && followBtn.getVisibility() == View.VISIBLE)
                                        followBtn.requestFocus();
                                    else if (tabBtns[tabIndex] != null)
                                        tabBtns[tabIndex].requestFocus();
                                },
                                // 剧场左边缘停原地统一口径；经典回小窗
                                cinemaLayout ? null
                                        : () -> playerFrame.requestFocus(),
                                null)) return true;
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    /** 焦点视图在某个 RecyclerView 里的 adapter 位置，不在里面返回 -1。 */
    private int focusedAdapterPos(RecyclerView rv, View focused) {
        // 同 MainActivity.isDescendant：爬到 DecorView 后父级是 ViewRootImpl 不是 View，
        // 强转会闪退（焦点不在选集/线路里按左键就会走到）。判类型再爬。
        View v = focused;
        while (v != null && v.getParent() != rv) {
            android.view.ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        if (v == null) return -1;
        return rv.getChildAdapterPosition(v);
    }

    private String fmt(long ms) {
        long s = Math.max(0, ms / 1000);
        if (s >= 3600) {
            return String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
        }
        return String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60);
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        backgroundSince = System.currentTimeMillis();
        main.removeCallbacks(tick);
        main.removeCallbacks(watchTick);
        watchWasPlaying = false;
        watchLastSampleAt = 0;
        main.removeCallbacks(segmentTick);
        // 自动换源在飞就取消并挂起：后台搜源/起播一律不许，
        // 回前台接着换（旧版退后台它自己换源播起来）。
        boolean hadAutoSwitch = autoSwitching || errorRecoverRunnable != null;
        cancelAutoSwitch();
        if (hadAutoSwitch) pendingAutoSwitchReason = "播放失败";
        saveHistory();
        // 退后台暂停，记下是否在播，回前台续播。
        wasPlayingBeforePause = player != null && player.isPlaying();
        if (wasPlayingBeforePause) player.pause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        // 后台时长不算起播/缓冲等待：计时整体后移，
        // 免得回前台看门狗立刻判超时换源。
        if (backgroundSince > 0) {
            long away = System.currentTimeMillis() - backgroundSince;
            if (away > 0) {
                if (startupSince > 0) startupSince += away;
                if (bufferingSince > 0) bufferingSince += away;
            }
            backgroundSince = 0;
        }
        lastWatchdogAt = 0;
        main.removeCallbacks(tick);
        main.post(tick);
        main.removeCallbacks(watchTick);
        main.post(watchTick);
        // 回前台续播：只续退后台前正在播的，用户自己暂停的不许擅自起播
        if (wasPlayingBeforePause && player != null && episodeIndex >= 0
                && !player.isPlaying()) player.play();
        wasPlayingBeforePause = false;
        // 挂起的自动换源回前台接着换；已经播起来了就作废不打扰
        if (pendingAutoSwitchReason != null) {
            String reason = pendingAutoSwitchReason;
            pendingAutoSwitchReason = null;
            if (player == null || !player.isPlaying())
                main.postDelayed(() -> {
                    if (resumed && !destroyed && !autoSwitching
                            && (player == null || !player.isPlaying()))
                        startAutoSwitch(reason);
                }, 300);
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        cancelAutoSwitch();
        if (playResolveToken != null) playResolveToken.cancel();
        WebSniffer.cancelActive();
        try { WatchTime.flush(watchApiCache != null ? watchApiCache
                : RoomDataManger.currentHistoryApi()); } catch (Throwable ignored) {}
        cancelDanmakuLoad();
        if (wsDanmaku != null) { wsDanmaku.close(); wsDanmaku = null; }
        resumed = false;
        cancelPendingSubtitle();
        // observeForever 全解绑：退页后数据回来不许再碰已销毁的界面
        for (Runnable r : observerCleanups) {
            try { r.run(); } catch (Throwable ignored) {}
        }
        observerCleanups.clear();
        cancelPreload();
        try { NextEpisodeMediaCache.get(this).evictAllUnused(); } catch (Throwable ignored) {}
        main.removeCallbacksAndMessages(null);
        if (player != null) { player.release(); player = null; }
        super.onDestroy();
    }

    /** 播放源横滚行：半颗胶囊不露（Koh 2026-12-27「要么完整要么不露」）。
     *  绘制时把左右两端只露半边的胶囊整颗裁掉，留空白；焦点横滚整颗进来
     *  后自然完整显示。不改布局宽，网格/定位/排序位置不跳。 */
    private class LineListView extends RecyclerView {
        LineListView(Context c) { super(c); }
        @Override protected void dispatchDraw(Canvas canvas) {
            int clipLeft = getPaddingLeft();
            int clipRight = getWidth() - getPaddingRight();
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                int left = child.getLeft();
                int right = child.getRight();
                if (left < clipLeft && right > clipLeft && right < clipRight) {
                    // 左端半颗：裁到它右缘之后，整颗不露
                    clipLeft = Math.max(clipLeft, right + Ui.dp(getContext(), 8));
                } else if (right > clipRight && left > clipLeft && left < clipRight) {
                    // 右端半颗：裁到它左缘之前，整颗不露（半白边即此）
                    clipRight = Math.min(clipRight, left - Ui.dp(getContext(), 2));
                }
            }
            if (clipLeft > getPaddingLeft() || clipRight < getWidth() - getPaddingRight()) {
                int save = canvas.save();
                canvas.clipRect(clipLeft, 0, Math.max(clipLeft, clipRight), getHeight());
                super.dispatchDraw(canvas);
                canvas.restoreToCount(save);
            } else {
                super.dispatchDraw(canvas);
            }
        }
    }

    private class LineAdapter extends RecyclerView.Adapter<LineAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            Button btn; Holder(Button b) { super(b); btn = b; }
        }
        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup p, int vt) {
            Button b = Ui.capsule(DetailActivity.this, "");
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.rightMargin = Ui.dp(DetailActivity.this, 8);
            lp.topMargin = Ui.dp(DetailActivity.this, 6);
            b.setLayoutParams(lp);
            return new Holder(b);
        }
        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            if (pos < 0 || pos >= lines().size()) return;
            Movie.Video.UrlBean.UrlInfo line = lines().get(pos);
            h.btn.setSingleLine(true);
            h.btn.setEllipsize(TextUtils.TruncateAt.END);
            if (cinemaLayout) h.btn.setMaxWidth(Ui.dp(DetailActivity.this, 176));
            // 最后一道：工具伪线路名永不上屏（数据层已摘，这里防漏网）
            String flagText = Movie.Video.UrlBean.UrlInfo.isToolFlag(line.flag)
                    ? "" : (line.flag == null ? "线路" + (pos + 1) : line.flag);
            // 末颗线路右距清零，右缘与栏边距同线不叠加
            RecyclerView.LayoutParams lineLp =
                    (RecyclerView.LayoutParams) h.btn.getLayoutParams();
            int lineRight = pos == lines().size() - 1
                    ? 0 : Ui.dp(DetailActivity.this, 8);
            if (lineLp != null && lineLp.rightMargin != lineRight) {
                lineLp.rightMargin = lineRight;
                h.btn.setLayoutParams(lineLp);
            }
            h.btn.setText((pos == lineIndex ? "● " : "") + flagText);
            // 当前播放源粉字标清（聚焦恒深字走状态列表）
            h.btn.setTextColor(Ui.capsuleTextColor(pos == lineIndex ? Ui.PINK : Ui.TEXT));
            // 焦点落到只露半边的源胶囊时整颗滚进来，不留半白边
            h.btn.setOnFocusChangeListener((v, has) -> {
                if (has) ensureLineVisible(v);
            });
            h.btn.setOnClickListener(v -> {
                int p = h.getBindingAdapterPosition();
                if (p < 0 || p >= lines().size() || p == lineIndex) return;
                lineIndex = p;
                notifyDataSetChanged();
                episodeAdapter.notifyDataSetChanged();
                refreshEpRangeBar(); // 集数随线路变，分段条重算
                if (tabIndex == 3) selectTab(3, false); // 分集对齐随线路重算
                if (episodes().isEmpty()) {
                    episodeIndex = -1;
                    focusLine(p);
                    syncDock();
                    return;
                }
                // 已在播：换线路保持同一集并从当前进度续播，不把集号清掉
                // （清掉后上下集/自动跳过/历史全断）；还没播只落选集不自动播。
                int ep = episodeIndex >= 0
                        ? Math.min(episodeIndex, episodes().size() - 1) : 0;
                // 短剧换线焦点留在线路行（从哪进回哪），普通详情落选集
                if (dramaMode) focusLine(p); else focusEpisode(ep);
                if (episodeIndex >= 0 && player != null) {
                    resumePos = player.getCurrentPosition();
                    resumeForEpisode = ep;
                    playEpisode(ep, true);
                }
                syncDock();
            });
        }
        @Override public int getItemCount() { return lines().size(); }
    }

    /** 选集卡底（照 A ModernEpisodeCard：圆角12，描边只选中态有）。 */
    private GradientDrawable epCardBg(int fill, int stroke) {
        return epCardBg(fill, stroke, 1.2f);
    }

    private GradientDrawable epCardBg(int fill, int stroke, float strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(Ui.dp(this, 10));
        if (stroke != 0) g.setStroke(Math.max(1, Ui.dp(this, strokeDp)), stroke);
        return g;
    }

    /** 普通选集格底（照 A 经典 EpisodeCell：圆角8）。 */
    private GradientDrawable epCellBg(int fill) {
        GradientDrawable g = fill == Ui.focusColor()
                ? Ui.focusDrawable() : new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(Ui.dp(this, 8));
        return g;
    }

    /** 选集卡三态：聚焦玻璃胶囊（半透明白底+细白边+右侧粉播放钮，
     *  Koh 2026-12-27 选定方案三；只半透明底不做实时模糊，不拖流畅）、
     *  选中强调色字、未选白字/次级灰字。 */
    private void applyEpCardStyle(EpisodeAdapter.Holder h, boolean focused) {
        if (h.card == null) return;
        if (h.cinemaCard) {
            // 上下影院卡：焦点双色描边只包剧照+粉播放钮，正在播集名粉字
            if (h.thumbBox != null) h.thumbBox.setForeground(focused ? h.bgFocused
                    : h.playingState ? h.bgPlaying : h.bgNormal);
            h.nameTv.setTextColor(h.playingState ? Ui.PINK : Ui.TEXT);
            // 浮层播放钮恒占位（INVISIBLE），获焦不挤标题
            if (h.playBtn != null) h.playBtn.setVisibility(
                    focused ? View.VISIBLE : View.INVISIBLE);
            return;
        }
        h.card.setBackground(focused ? h.bgFocused
                : h.playingState ? h.bgPlaying : h.bgNormal);
        h.nameTv.setTextColor(focused ? Color.WHITE
                : h.playingState ? Ui.PINK : Ui.TEXT);
        h.descEpTv.setTextColor(focused ? Color.argb(215, 224, 231, 242) : Ui.MUTED);
        // 富卡播放钮恒占位（INVISIBLE 不 GONE）：获焦出现不挤标题/简介宽
        if (h.playBtn != null) h.playBtn.setVisibility(
                focused ? View.VISIBLE : View.INVISIBLE);
    }

    /** 富卡统一高：图 54+上下内边距 12=66 作下限，字号档调大时
     *  按标题行+简介两行真实行高算，简介不被卡底裁掉。 */
    private int richEpCardHeightPx() {
        float titlePx = Ui.dp(this, Ui.sp(this, 13));
        float descPx = Ui.dp(this, Ui.sp(this, 11));
        int textH = (int) Math.ceil(titlePx * 1.3f) + Ui.dp(this, 2)
                + (int) Math.ceil(descPx * 1.4f) * 2;
        return Math.max(Ui.dp(this, 66), textH + Ui.dp(this, 12));
    }

    /** 普通选集格统一高：1-12 集 72、其余 54；TMDB 富卡档里
     *  无 meta 的普通格与富卡同高（旧版富卡 66/普通 54 混排高低不齐）；
     *  字号档调大时不裁字。 */
    private int epCellHeightPx() {
        int base = effectiveEpMode() == 2 && !dramaMode ? richEpCardHeightPx()
                : Ui.dp(this, episodes().size() >= 1 && episodes().size() <= 12
                        && !dramaMode ? 72 : 54);
        float textPx = Ui.dp(this, Ui.sp(this, dramaMode ? 13 : 15));
        return Math.max(base, (int) Math.ceil(textPx * 1.6f) + Ui.dp(this, 8));
    }

    private class EpisodeAdapter extends RecyclerView.Adapter<EpisodeAdapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            Button btn; LinearLayout card; ImageView thumb; TextView nameTv, descEpTv, playingBadge, playBtn;
            FrameLayout thumbBox;
            android.graphics.drawable.Drawable bgPlaying, bgNormal, bgFocused;
            boolean playingState, cinemaCard;
            Holder(View v) { super(v); }
        }

        // 照 A：TMDB 档且该集有 meta 才富卡，其余普通格；短剧恒普通格
        @Override public int getItemViewType(int pos) {
            if (cinemaLayout && !cinemaEpGrid) return 2;
            if (dramaMode || effectiveEpMode() != 2) return 0;
            if (pos < 0 || pos >= episodes().size()) return 0;
            return tmdbEpisodeFor(realPos(pos)) != null ? 1 : 0;
        }

        @NonNull @Override public Holder onCreateViewHolder(@NonNull ViewGroup p, int vt) {
            if (vt == 2) {
                // 上下影院选集卡：16:9 剧照 + 卡下「第N集 集名」，不塞剧情段落
                LinearLayout card = new LinearLayout(DetailActivity.this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setFocusable(true);
                FrameLayout thumbBox = new FrameLayout(DetailActivity.this);
                thumbBox.setClipToOutline(true);
                thumbBox.setOutlineProvider(new android.view.ViewOutlineProvider() {
                    @Override public void getOutline(View v, android.graphics.Outline o) {
                        o.setRoundRect(0, 0, v.getWidth(), v.getHeight(),
                                Ui.dp(DetailActivity.this, 10));
                    }
                });
                ImageView thumb = new ImageView(DetailActivity.this);
                thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                thumb.setBackgroundColor(Ui.cardColor());
                thumbBox.addView(thumb, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                TextView playBtn = Ui.text(DetailActivity.this, "▶", 16, Color.WHITE);
                playBtn.setGravity(Gravity.CENTER);
                playBtn.setIncludeFontPadding(false);
                GradientDrawable playBg = new GradientDrawable();
                playBg.setShape(GradientDrawable.OVAL);
                playBg.setColor(Ui.PINK);
                playBtn.setBackground(playBg);
                playBtn.setVisibility(View.INVISIBLE); // 恒占位，获焦不挤文案
                FrameLayout.LayoutParams playLp = new FrameLayout.LayoutParams(
                        Ui.dp(DetailActivity.this, 44), Ui.dp(DetailActivity.this, 44));
                playLp.gravity = Gravity.CENTER;
                thumbBox.addView(playBtn, playLp);
                card.addView(thumbBox, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(DetailActivity.this, 104)));
                TextView nameTv = Ui.text(DetailActivity.this, "", 13, Ui.TEXT);
                nameTv.setSingleLine(true);
                nameTv.setIncludeFontPadding(false);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                nameLp.topMargin = Ui.dp(DetailActivity.this, 8);
                card.addView(nameTv, nameLp);
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                        Ui.dp(DetailActivity.this, 184), ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.rightMargin = Ui.dp(DetailActivity.this, 14);
                card.setLayoutParams(lp);
                Holder h = new Holder(card);
                h.card = card; h.thumb = thumb; h.thumbBox = thumbBox;
                h.nameTv = nameTv; h.playBtn = playBtn; h.cinemaCard = true;
                h.bgNormal = epCardBg(Color.TRANSPARENT, Color.argb(60, 255, 255, 255), 1f);
                h.bgPlaying = epCardBg(Color.TRANSPARENT, Ui.PINK, 1.5f);
                h.bgFocused = Ui.posterFrameFocused(DetailActivity.this, 10);
                card.setOnFocusChangeListener((v, has) -> applyEpCardStyle(h, has));
                return h;
            }
            if (vt == 1) {
                // 富卡照 A 经典 InlineRichEpisodeCell：高66（内边距6+图54）、
                // 圆角10、图96×54圆角6、图文距10、标题13、简介11/15最多2行；
                // 获焦玻璃胶囊（方案三）：半透明白底+细白边+右侧粉播放钮；
                // 小图不套海报三层粗框（Koh 2026-12-27 真机指出怪圈）。
                LinearLayout card = new LinearLayout(DetailActivity.this);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setFocusable(true);
                int pad6 = Ui.dp(DetailActivity.this, 6);
                card.setPadding(pad6, pad6, pad6, pad6);
                FrameLayout thumbBox = new FrameLayout(DetailActivity.this);
                thumbBox.setClipToOutline(true);
                thumbBox.setOutlineProvider(new android.view.ViewOutlineProvider() {
                    @Override public void getOutline(View v, android.graphics.Outline o) {
                        o.setRoundRect(0, 0, v.getWidth(), v.getHeight(),
                                Ui.dp(DetailActivity.this, 6));
                    }
                });
                ImageView thumb = new ImageView(DetailActivity.this);
                thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
                thumb.setBackgroundColor(Ui.cardColor());
                thumbBox.addView(thumb, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                card.addView(thumbBox, new LinearLayout.LayoutParams(
                        Ui.dp(DetailActivity.this, 96), Ui.dp(DetailActivity.this, 54)));
                LinearLayout texts = new LinearLayout(DetailActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams txLp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                txLp.leftMargin = Ui.dp(DetailActivity.this, 10);
                TextView nameTv = Ui.text(DetailActivity.this, "", 13, Ui.TEXT);
                nameTv.setSingleLine(true);
                nameTv.setIncludeFontPadding(false);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                // 行高随真实字号走：定死 15dp 时字号档调大简介字脚被裁
                nameTv.setLineHeight((int) Math.ceil(nameTv.getTextSize() * 1.3f));
                texts.addView(nameTv);
                TextView descEpTv = Ui.text(DetailActivity.this, "", 11, Ui.MUTED);
                descEpTv.setMaxLines(2);
                descEpTv.setMinLines(2);
                descEpTv.setIncludeFontPadding(false);
                descEpTv.setLineHeight((int) Math.ceil(descEpTv.getTextSize() * 1.4f));
                descEpTv.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                descLp.topMargin = Ui.dp(DetailActivity.this, 2);
                texts.addView(descEpTv, descLp);
                card.addView(texts, txLp);
                // 玻璃胶囊右侧粉播放钮：只获焦时显，不可聚焦不抢焦点
                TextView playBtn = Ui.text(DetailActivity.this, "▶", 13, Color.WHITE);
                playBtn.setGravity(Gravity.CENTER);
                playBtn.setIncludeFontPadding(false);
                GradientDrawable playBg = new GradientDrawable();
                playBg.setShape(GradientDrawable.OVAL);
                playBg.setColor(Ui.PINK);
                playBtn.setBackground(playBg);
                playBtn.setVisibility(View.INVISIBLE); // 恒占位，获焦不挤文案
                LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(
                        Ui.dp(DetailActivity.this, 34), Ui.dp(DetailActivity.this, 34));
                playLp.leftMargin = Ui.dp(DetailActivity.this, 10);
                playLp.rightMargin = Ui.dp(DetailActivity.this, 6);
                card.addView(playBtn, playLp);
                RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, richEpCardHeightPx());
                lp.bottomMargin = Ui.dp(DetailActivity.this, 10); // A TV 纵向间距10
                card.setLayoutParams(lp);
                Holder h = new Holder(card);
                h.card = card; h.thumb = thumb; h.nameTv = nameTv; h.descEpTv = descEpTv;
                h.playBtn = playBtn;
                // 未选 surfaceContainerHighest 45% 透明、选中 primaryContainer
                // 实心+1.2dp强调边框、聚焦玻璃胶囊半透明白+1.5dp细白边。
                h.bgNormal = epCardBg(Color.argb(115, Color.red(Ui.PANEL),
                        Color.green(Ui.PANEL), Color.blue(Ui.PANEL)), 0);
                h.bgPlaying = epCardBg(Ui.heroColor(), Ui.PINK);
                h.bgFocused = epCardBg(Color.argb(82, Color.red(Ui.focusColor()),
                        Color.green(Ui.focusColor()), Color.blue(Ui.focusColor())),
                        Ui.focusColor(), 1.5f);
                card.setBackground(h.bgNormal);
                card.setOnFocusChangeListener((v, has) -> applyEpCardStyle(h, has));
                return h;
            }
            // 普通格照 A 经典 EpisodeCell：高54（1-12集72）、圆角8、字15居中、
            // 未选实心 SurfaceHigh、选中强调色字、获焦整格白底深字。
            Button b = new Button(DetailActivity.this);
            b.setAllCaps(false);
            b.setSingleLine(true);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setGravity(Gravity.CENTER);
            b.setIncludeFontPadding(false);
            b.setTextSize(Ui.sp(DetailActivity.this, dramaMode ? 13 : 15));
            b.setStateListAnimator(null);
            b.setElevation(0);
            b.setMinWidth(0); b.setMinHeight(0);
            b.setMinimumWidth(0); b.setMinimumHeight(0);
            android.graphics.drawable.StateListDrawable bg =
                    new android.graphics.drawable.StateListDrawable();
            bg.addState(new int[]{android.R.attr.state_focused},
                    epCellBg(Ui.focusColor()));
            bg.addState(new int[]{}, epCellBg(Ui.cardColor()));
            b.setBackground(bg);
            b.setTextColor(Ui.capsuleTextColor(Ui.TEXT));
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, epCellHeightPx());
            // A 横/纵间距10：右距+下距（末列右距与右栏边距叠加，属可接受偏差）
            lp.rightMargin = dramaMode ? Ui.dp(DetailActivity.this, 4)
                    : effectiveEpMode() == 0 ? Ui.dp(DetailActivity.this, 10) : 0;
            lp.bottomMargin = Ui.dp(DetailActivity.this, dramaMode ? 4 : 10);
            if (dramaMode) lp.leftMargin = Ui.dp(DetailActivity.this, 4);
            b.setLayoutParams(lp);
            Holder h = new Holder(b);
            h.btn = b;
            return h;
        }

        @Override public void onBindViewHolder(@NonNull Holder h, int pos) {
            int real = dramaMode ? pos : realPos(pos);
            // 换线/刮削重绑瞬间旧位置可能已越界，跳过这一格不许闪退
            if (real < 0 || real >= episodes().size()) return;
            if (h.card == null && h.btn == null) return;
            Movie.Video.UrlBean.UrlInfo.InfoBean ep = episodes().get(real);
            boolean playing = real == episodeIndex;
            // 格高每次绑定按当前集数/模式校正：holder 是回收复用的，
            // 旧版高度只在创建时定，换线集数变了新旧格高混排。
            View itemRoot = h.cinemaCard || h.card != null ? h.card : h.btn;
            if (!h.cinemaCard && itemRoot != null
                    && itemRoot.getLayoutParams()
                    instanceof RecyclerView.LayoutParams) {
                RecyclerView.LayoutParams hLp = (RecyclerView.LayoutParams)
                        itemRoot.getLayoutParams();
                int wantH = h.card != null ? richEpCardHeightPx()
                        : epCellHeightPx();
                if (hLp.height != wantH) {
                    hLp.height = wantH;
                    itemRoot.setLayoutParams(hLp);
                }
            }
            // 末列/末卡右距清零：右缘只留栏边距，不再叠一层格距
            if (itemRoot != null && itemRoot.getLayoutParams()
                    instanceof RecyclerView.LayoutParams) {
                RecyclerView.LayoutParams lp = (RecyclerView.LayoutParams)
                        itemRoot.getLayoutParams();
                int right;
                if (h.cinemaCard) {
                    right = pos == episodes().size() - 1
                            ? 0 : Ui.dp(DetailActivity.this, 14);
                } else if (h.card != null) {
                    right = 0;
                } else if (dramaMode) {
                    right = pos % 6 == 5 ? 0 : Ui.dp(DetailActivity.this, 4);
                } else {
                    int cols = Math.max(1, epSpanCount());
                    right = effectiveEpMode() != 0 || pos % cols == cols - 1
                            ? 0 : Ui.dp(DetailActivity.this, 10);
                }
                if (lp.rightMargin != right) {
                    lp.rightMargin = right;
                    itemRoot.setLayoutParams(lp);
                }
            }
            if (h.cinemaCard) {
                String[] meta = tmdbEpisodeFor(real);
                int num = meta != null ? parseIntSafe(meta[1], real + 1)
                        : parseEpisodeNum(ep.name) > 0 ? parseEpisodeNum(ep.name) : real + 1;
                String title = "第" + num + "集";
                if (meta != null && isRealEpName(meta[2])) title += "  " + meta[2].trim();
                h.nameTv.setText(title);
                h.nameTv.setTypeface(playing
                        ? android.graphics.Typeface.DEFAULT_BOLD
                        : android.graphics.Typeface.DEFAULT);
                h.playingState = playing;
                applyEpCardStyle(h, h.card.isFocused());
                String thumbUrl = meta != null && !TextUtils.isEmpty(meta[4]) ? meta[4] : "";
                if (TextUtils.isEmpty(thumbUrl)) {
                    if (!tmdbBackdrop.isEmpty()) thumbUrl = tmdbBackdrop;
                    else if (!tmdbBackdrops.isEmpty())
                        thumbUrl = tmdbBackdrops.get(Math.abs(real) % tmdbBackdrops.size())[1];
                    else if (!tmdbPoster.isEmpty()) thumbUrl = tmdbPoster;
                    else if (!TextUtils.isEmpty(vodPic)) thumbUrl = vodPic;
                    else if (detail != null && !TextUtils.isEmpty(detail.pic)) thumbUrl = detail.pic;
                }
                Ui.loadPoster(DetailActivity.this, h.thumb, thumbUrl,
                        Ui.dp(DetailActivity.this, 184), Ui.dp(DetailActivity.this, 104), 0);
                h.card.setOnClickListener(v -> {
                    int p = h.getBindingAdapterPosition();
                    if (p >= 0) playEpisode(realPos(p));
                });
                h.card.setOnLongClickListener(v -> {
                    Toast.makeText(DetailActivity.this,
                            TextUtils.isEmpty(ep.name) ? "第" + (real + 1) + "集" : ep.name,
                            Toast.LENGTH_LONG).show();
                    return true;
                });
                return;
            }
            if (h.card != null) {
                // 富卡文案照 A 详情：标题「第X集 · TMDB集名」，源文件名不进卡；
                // 简介只 TMDB overview，空则整行消失不撑高。
                String[] meta = tmdbEpisodeFor(real);
                int num = meta != null ? parseIntSafe(meta[1], real + 1) : real + 1;
                String title = "第" + num + "集";
                if (meta != null && isRealEpName(meta[2])) title += " · " + meta[2].trim();
                h.nameTv.setText(title);
                h.nameTv.setTypeface(playing
                        ? android.graphics.Typeface.DEFAULT_BOLD
                        : android.graphics.Typeface.DEFAULT);
                String desc = meta != null ? meta[3] : "";
                h.descEpTv.setText(desc);
                // 空简介占位不塞假文案，标题基线不上下跳
                h.descEpTv.setVisibility(desc.isEmpty()
                        ? View.INVISIBLE : View.VISIBLE);
                h.playingState = playing;
                applyEpCardStyle(h, h.card.isFocused());
                // 图：TMDB still 优先；still 空时保留此前 Koh 要的横图兜底
                // （九重紫只有第1集有 still，全空块他明确不要），再退海报。
                String thumbUrl = meta != null && !TextUtils.isEmpty(meta[4]) ? meta[4] : "";
                if (TextUtils.isEmpty(thumbUrl)) {
                    if (!tmdbBackdrop.isEmpty()) thumbUrl = tmdbBackdrop;
                    else if (!tmdbBackdrops.isEmpty())
                        thumbUrl = tmdbBackdrops.get(Math.abs(real) % tmdbBackdrops.size())[1];
                    else if (!tmdbPoster.isEmpty()) thumbUrl = tmdbPoster;
                    else if (!TextUtils.isEmpty(vodPic)) thumbUrl = vodPic;
                    else if (detail != null && !TextUtils.isEmpty(detail.pic)) thumbUrl = detail.pic;
                }
                Ui.loadPoster(DetailActivity.this, h.thumb, thumbUrl,
                        Ui.dp(DetailActivity.this, 96), Ui.dp(DetailActivity.this, 54), 0);
                h.card.setOnClickListener(v -> {
                    int p = h.getBindingAdapterPosition();
                    if (p >= 0) playEpisode(realPos(p));
                });
                return;
            }
            // 普通格标签照 A episodeLabel：短集名「第N集」（N从源名解析）、
            // 源集名原样、TMDB无meta「第N集 · 集名」；选中加圆点标记。
            String label;
            if (dramaMode) {
                label = String.valueOf(real + 1);
            } else if (effectiveEpMode() == 1) {
                label = TextUtils.isEmpty(ep.name) ? "第" + (real + 1) + "集" : ep.name;
            } else if (effectiveEpMode() == 2) {
                String[] meta = tmdbEpisodeFor(real);
                int num = meta != null ? parseIntSafe(meta[1], real + 1)
                        : parseEpisodeNum(ep.name) > 0 ? parseEpisodeNum(ep.name) : real + 1;
                label = "第" + num + "集"
                        + (meta != null && isRealEpName(meta[2]) ? " · " + meta[2].trim() : "");
            } else {
                int num = parseEpisodeNum(ep.name);
                label = "第" + (num > 0 ? num : real + 1) + "集";
            }
            h.btn.setText(playing && !dramaMode ? "● " + label : label);
            h.btn.setTypeface(playing
                    ? android.graphics.Typeface.DEFAULT_BOLD
                    : android.graphics.Typeface.DEFAULT);
            h.btn.setTextColor(Ui.capsuleTextColor(playing ? Ui.PINK : Ui.TEXT));
            h.btn.setOnClickListener(v -> {
                int p = h.getBindingAdapterPosition();
                if (p >= 0) playEpisode(dramaMode ? p : realPos(p));
            });
            // A 普通格长按看完整集名
            h.btn.setOnLongClickListener(v -> {
                Toast.makeText(DetailActivity.this,
                        TextUtils.isEmpty(ep.name) ? "第" + (real + 1) + "集" : ep.name,
                        Toast.LENGTH_LONG).show();
                return true;
            });
        }
        @Override public int getItemCount() { return episodes().size(); }
    }
}
