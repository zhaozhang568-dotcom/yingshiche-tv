package com.yingshiche.nativeui;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.cache.RoomDataManger;
import com.github.tvbox.osc.data.AppDataManager;
import com.github.tvbox.osc.util.ApiLinkCrypto;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.player.danmu.DanmuStyle;
import com.github.tvbox.osc.util.DanmuHelper;
import com.github.tvbox.osc.util.DiagnosticLogger;
import com.github.tvbox.osc.util.HistoryHelper;
import com.orhanobut.hawk.Hawk;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 设置页（14 项）：左分组列表（每项带自创图标 SettingsIcons）、
 * 右内容单独圆角描边大框，焦点白底深字、无阴影无模糊。
 * 每项真存真消费，存储键照现版 A 同名。右键/确认进右栏，返回回左栏原项，
 * 面板（表单/确认）内焦点封顶。
 */
public class SettingsActivity extends TvActivity {
    // 定版预览分组（内部名不变，显示名见 displayName）
    private static final String[][] GROUPS = {
            {"源与内容", "接口配置", "直播配置", "短剧源归类", "TMDB 配置"},
            {"播放与外观", "播放设置", "弹幕外观", "主题与外观"},
            {"推荐与同步", "追剧推荐", "追更与剧评", "备份与同步", "扫码同步/推送"},
            {"系统", "存储与缓存", "日志与诊断", "更新日志", "赞助荣誉墙", "关于 Yingshiche"},
    };
    private static String displayName(String name) {
        if ("TMDB 配置".equals(name)) return "TMDB配置";
        if ("关于 Yingshiche".equals(name)) return "关于影视车";
        return name;
    }
    private static final int MODE_LEFT = 0, MODE_RIGHT = 1, MODE_FORM = 2;
    // 设置色板跟全局主题走（Koh：选完主题设置页也要变）：强调=主题强调色，
    // 面板/卡/描边/弱字全从 Ui 主题派生；品牌彩色卡与语义色保留不动。
    // 换主题时本页 recreate，onCreate 先刷新色板再建界面，当场变色。
    private static int ACC = 0xFFFF7896, P_PANEL = 0xFF16171C, P_CARD = 0xFF1A1B21,
            P_HERO = 0xFF1E1F26, P_LINE = 0xFF3A3C46, P_MUTED = 0xFF969AA6, P_FAINT = 0xFF696E7C,
            P_TEXT2 = 0xFFCDD0D8, P_CHIP = 0xFF282A32;
    private static final int P_GREEN = 0xFF4AD28C;
    private static void refreshSettingsPalette() {
        ACC = Ui.PINK;
        P_PANEL = Ui.PANEL;
        P_CARD = Ui.cardColor();
        P_HERO = Ui.heroColor();
        P_LINE = Ui.lineColor();
        P_MUTED = Ui.MUTED;
        P_FAINT = Ui.faintColor();
        P_TEXT2 = Ui.text2Color();
        P_CHIP = Ui.chipColor();
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<View> leftRows = new ArrayList<>();
    private final List<TextView> leftNameTvs = new ArrayList<>();
    private final List<TextView> leftStatusTvs = new ArrayList<>();
    private final List<ImageView> leftIconViews = new ArrayList<>();
    private final List<String> leftNames = new ArrayList<>();
    private ScrollView leftScroll;
    private TextView detailTitle, detailDesc, statusTv;
    private FrameLayout rightArea; // 面板栈：14 项建好后常驻挂载，只切可见性（掉帧修复）
    private LinearLayout transientArea; // 表单/子列表临时页容器（复用，不与面板抢挂载）
    private LinearLayout builtArea; // 当前面板容器（paneArea 是写入目标，可能指向子容器）
    private ScrollView rightScroll;
    private final List<View> rightRows = new ArrayList<>();
    private String builtPane;
    private int currentIndex = 0;
    private int mode = MODE_LEFT;
    private String shortDramaFilter = "";
    private String recommendFilter = "";
    private final List<View> formInputs = new ArrayList<>();
    private final List<View> formButtons = new ArrayList<>();
    // 流畅（掉帧修复）：右栏面板懒建一次后常驻挂在 rightArea 栈里，切换只改
    // 可见性（GONE 面板不参与 measure/layout/draw），不再 removeAllViews+addView
    // 整树重测重排；左栏快速移动合并、停稳才切。数据变更只标 stale，下次进该项
    // 才重建那一项，不连带清掉其余 14 项的缓存。
    private LinearLayout paneArea; // addRow/addText 当前写入的容器（面板或 transientArea）
    private LinearLayout pendingPair; // 两列并排的半行容器（等第二张卡）
    private LinearLayout currentGroup; // 当前分组整块容器（照 A SettingsGroup）
    private String currentSection;
    private View lastDivider;
    private boolean reusePaneOnBack; // 单选/滑条子界面返回时复用缓存面板只更新该行
    private static class PaneCache {
        LinearLayout area; List<View> rows; boolean complete; String desc;
    }
    private final java.util.Map<String, PaneCache> paneCache = new java.util.HashMap<>();
    private final java.util.Set<String> stalePanes = new java.util.HashSet<>();
    // 重活结果缓存（后台算、主线程只填字）：日志统计/备份文件/存储扫描
    private volatile List<File> cachedLogFiles;
    private volatile long cachedLogAt;
    private File cachedBackupFile, cachedLegacyBackupFile;
    private long lastCacheTotal, lastCacheOther;
    private final java.util.Set<String> liveExpanded = new java.util.HashSet<>();
    private String traktDeviceCode = "", traktVerifyUrl = "";
    private long traktCodeExpiresAt;
    private volatile int traktPollGen; // 新登录/断开/销毁时递增，旧轮询自停
    private volatile boolean traktLoggingIn;
    // 接口验证：只验证一次，成功后落盘记住，重启进设置不再验；
    // 设置不锁定，只有服务器有响应却拉不到站源才踢回登录，
    // 离线/超时不踢、也不落盘，下次启动进设置再验一次。
    private static String sessionVerifiedUrl;
    private static volatile boolean verifyChecking;
    private boolean verifyFailedShowing;
    private volatile boolean traktSyncing;
    private LinearLayout shortSections;
    private TextView[] shortStatsTv;
    private EditText shortSearchInput;
    private Runnable pendingPane;
    private List<Row> pendingLogvarRows; // 弹幕页：预览卡建完再插 LogVar 组
    private boolean initialPanePending = false;
    private ScrollView logScroll; // 日志查看的独立滚动区（可聚焦，方向键滚动）
    private static final int REQ_NODE_TREE = 4202;
    private int pendingNodeImportSlot = -1; // 授权文件访问后自动续导入
    private int pendingNodeImportPort = 0;
    private final java.util.Map<Integer, android.content.res.ColorStateList> rowColorCache =
            new java.util.HashMap<>();

    // TMDB 草稿（照 A TmdbConfigScreen：改动只在点「保存配置」时写入，离开/保存后重读）
    private boolean tmdbDraftLoaded;
    private boolean dTmdbIntegration, dTmdbInline, dTmdbStyle2, dTmdbAutoScrape;
    private boolean dTmdbSegments, dTmdbSilent, dTmdbWatermark;
    private int dTmdbWmCorner, dTmdbWmSize, dTmdbWmAlpha;
    private String dTmdbToken = "", dTmdbMdbKey = "", dTmdbApiProxy = "", dTmdbImgProxy = "";
    private boolean dTmdbTokenVisible, dTmdbMdbVisible, tmdbConfirmClear;
    private String tmdbSourceQuery = "";
    private EditText tmdbTokenInput;
    private Button tmdbClearBtn, tmdbConfirmClearBtn;
    private ImageView tmdbPreviewLogo;
    private int tmdbSourceMatchFocusIndex = -1;

    private static final int ROW_CARD = 0, ROW_ADD = 1, ROW_API = 2, ROW_LIVE = 3,
            ROW_VARIANT = 4, ROW_CURRENT = 5, ROW_CLAUSE = 6, ROW_TIMELINE = 7,
            ROW_LINK = 8, ROW_FONT = 9;

    // 左右胶囊统一几何（真机照片实测：左胶囊宽320dp，图标内缩20dp、文字58dp；
    // 右框内缩20dp、标题图标20dp、标题/说明文字58dp，唯右行文字只内缩20dp上下行
    // 还不一致）：内边距20 + 图标槽28 + 间距10 = 文字列58。左胶囊/右框标题按此
    // 从各自边缘量；右行边缘已在框内20dp处，故行内图标槽28+间距10、文字距行
    // 边缘38dp、距框边缘58dp，与标题/说明同一文字列，图标槽中心与标题图标
    // 中心同为距框34dp。右行右内边距20dp，与左胶囊右内边距一致。
    private static final int PAD_DP = 27, ICON_DP = 28, ICON_GAP_DP = 10;
    /** 卡内文字列左缘统一 PAD_DP；存储/备份大按钮统一高 50dp。 */
    private static final int BIG_BTN_DP = 50;
    /** 设置页收敛色：深字（白/粉焦点底上）/危险/成功只此一份，不各处裸写。 */
    private static final int C_DARK = 0xFF101115, C_DARK2 = 0xFF141433;
    private static final int C_DANGER = 0xFFEF4444, C_OK = 0xFF22C55E;
    private static final int ROW_TEXT_INSET_DP = 0; // 定版行标题距卡边27dp（776-736px/1.5），无图标槽

    private static class Row {
        final String title, value;
        final Runnable click, longClick;
        int kind = ROW_CARD;
        String sub;
        boolean badge;
        boolean half; // 两列并排（接口配置：添加接口 | 自定义站源）
        // 细件（照 A SettingsKit）：分组/副标题/彩色图标块/真开关/勾选/徽章
        String section, subtitle, iconChar, badgeText;
        int iconColor;
        Boolean switchOn, checkOn;
        boolean danger, primary, radio;
        String[] choices;
        int choiceIdx;
        java.util.function.IntConsumer choicePick;
        int sliderMin, sliderMax, sliderVal;
        String sliderUnit;
        java.util.function.IntConsumer sliderPick;
        float share = -1f;
        int shareColor;
        Runnable editAction, deleteAction, expandAction;
        boolean expanded, hasVariants;
        String meta, fontKey;
        int clauseNo;
        Row kind(int k) { kind = k; return this; }
        Row sub(String v, boolean b) { sub = v; badge = b; return this; }
        Row sec(String v) { section = v; return this; }
        Row subtitle(String v) { subtitle = v; return this; }
        Row icon(String ch, int color) {
            iconChar = ch;
            // 保留模块品牌色关：设置图标统一主题强调色（模块页品牌色不在本页范围）
            iconColor = Ui.brandColors() ? color : ACC;
            return this;
        }
        Row sw(boolean v) { switchOn = v; return this; }
        Row chk(boolean v) { checkOn = v; return this; }
        Row badgeText(String v) { badgeText = v; return this; }
        Row danger() { danger = true; return this; }
        Row primary() { primary = true; return this; }
        Row choices(String[] opts, int idx, java.util.function.IntConsumer pick) {
            choices = opts; choiceIdx = idx; choicePick = pick; return this;
        }
        Row slider(int min, int max, int val, String unit,
                   java.util.function.IntConsumer pick) {
            sliderMin = min; sliderMax = max; sliderVal = val;
            sliderUnit = unit; sliderPick = pick; return this;
        }
        Row(String t, String v, Runnable c) { title = t; value = v; click = c; longClick = null; }
        Row(String t, String v, Runnable c, Runnable l) { title = t; value = v; click = c; longClick = l; }
    }

    /** 行 View 的 tag：携带 Row 与可就地更新的细件引用（开关/勾选/chip/滑条/值），
     *  左右键调节与子界面返回只改这一行，不重建整栏（掉帧修复）。 */
    private static class RowTag {
        Row row;
        String kind = "";
        TextView valueTv;
        TextView subTv;
        SettingsDetailViews.SwitchView switchView;
        SettingsDetailViews.CheckView checkView;
        SettingsDetailViews.RadioView radioView;
        final List<TextView> chipViews = new ArrayList<>();
        SeekBar seekBar;
        TextView sliderValTv;
        SettingsDetailViews.ShareBarView shareView;
        int chipIdx = -1; // >=0：本 tag 是选项胶囊本身，owner 是整行 tag
        RowTag owner;
        View directView; // 滑杆/开关/勾选等直接拿焦点的控件
        RowTag(Row r) { row = r; }
    }

    private static String tagKind(View v) {
        if (v == null) return "";
        Object t = v.getTag();
        if (t instanceof RowTag) return ((RowTag) t).kind;
        return t instanceof String ? (String) t : "";
    }

    private static RowTag rowTag(View v) {
        Object t = v == null ? null : v.getTag();
        if (!(t instanceof RowTag)) return null;
        RowTag tag = (RowTag) t;
        return tag.owner != null ? tag.owner : tag;
    }

    private static RowTag rawTag(View v) {
        Object t = v == null ? null : v.getTag();
        return t instanceof RowTag ? (RowTag) t : null;
    }

    private static boolean trailerLegacyCleaned;

    /** 预告片功能已删（64/32 都删）：旧开关键与可能的预告缓存目录
     *  打开设置时清一次，不留旧数据占地方。 */
    private void cleanTrailerLegacy() {
        if (trailerLegacyCleaned) return;
        trailerLegacyCleaned = true;
        new Thread(() -> {
            try { Hawk.delete("tmdbTrailerAutoplayEnabled"); }
            catch (Throwable ignored) { /* 键不存在也无妨 */ }
            String[] names = {"trailer", "trailers", "tmdb_trailer", "tmdb_trailers"};
            for (File root : new File[]{getCacheDir(), getExternalCacheDir(), getFilesDir()}) {
                if (root == null) continue;
                for (String n : names) {
                    File d = new File(root, n);
                    if (d.exists()) { deleteContents(d); d.delete(); }
                }
            }
        }, "trailer-legacy-clean").start();
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        cleanTrailerLegacy();
        Prefs.migrateThemeDanmakuKeys();
        Ui.applyTheme();
        refreshSettingsPalette();
        buildUi();
        maybeVerifyOnEnterSettings();
        int startIdx = 0;
        String pane = getIntent() == null ? null : getIntent().getStringExtra("pane");
        if (pane != null) {
            int i = leftNames.indexOf(pane);
            if (i >= 0) startIdx = i;
        }
        // 换主题 recreate 后回原项原焦点，不跳回接口配置
        final int restoreMode = saved == null ? MODE_LEFT
                : saved.getInt("restoreMode", MODE_LEFT);
        final int restoreFocus = saved == null ? -1
                : saved.getInt("restoreFocus", -1);
        if (saved != null && saved.containsKey("restoreIdx")) {
            int i = saved.getInt("restoreIdx", startIdx);
            if (i >= 0 && i < leftNames.size()) startIdx = i;
        }
        final int start = startIdx;
        final String pendingStatus = saved == null ? null
                : saved.getString("pendingStatus");
        currentIndex = start;
        detailTitle.setText(leftNames.get(start));
        initialPanePending = true;
        leftRows.get(start).requestFocus();
        // 首页进设置不卡：壳子先上屏，右栏面板下一帧再建，自动备份也延后
        leftRows.get(start).post(() -> {
            initialPanePending = false;
            if (isFinishing() || isDestroyed()) return;
            selectItem(currentIndex, false);
            if (restoreMode == MODE_RIGHT && !rightRows.isEmpty()) {
                mode = MODE_RIGHT;
                int f = Math.max(0, Math.min(restoreFocus, rightRows.size() - 1));
                rightRows.get(f).requestFocus();
                scrollRightTo(rightRows.get(f));
            }
            if (pendingStatus != null && !pendingStatus.isEmpty())
                setStatus(pendingStatus);
            maybeAutoBackup();
        });
    }

    private enum VerifyResult { Passed, Rejected, Unreachable }

    /**
     * 进设置验证一次（成功后落盘记住，之后每次启动、再进设置
     * 都不再重复验证；换账号或退出重新登录才再验一次）：
     * 只验登录生成的「影视车」接口，当前是本地/自定义接口时不触发。
     * 设置不锁定，验证中、离线、超时都能正常用；只有服务器有响应却
     * 拉不到站源（账号失效）才提示验证失败并踢回登录。
     */
    private void maybeVerifyOnEnterSettings() {
        if (verifyChecking || verifyFailedShowing) return;
        if (!YscLogin.isLoggedIn()) return;
        String url = YscLogin.loginUrl();
        if (url.isEmpty() || !isInternalCurrentApi(url)) return;
        if (url.equals(sessionVerifiedUrl)) return;
        if (YscLogin.isVerifiedOnce(url)) {
            // 以前验证成功过并落盘记住：重启后进设置不再重复验证
            sessionVerifiedUrl = url;
            return;
        }
        verifyChecking = true;
        new Thread(() -> {
            VerifyResult result = verifyInternalApi(url);
            verifyChecking = false;
            if (result == VerifyResult.Rejected) {
                YscLogin.clearVerifiedOnce(url);
                main.post(() -> {
                    if (!isFinishing() && !isDestroyed())
                        showVerifyFailed();
                });
            } else {
                sessionVerifiedUrl = url;
                if (result == VerifyResult.Passed)
                    YscLogin.markVerifiedOnce(url);
                // 离线/超时没验成不落盘：本进程不再重试，下次启动
                // 进设置再验一次，避免失效账号借离线绕过
            }
        }, "settings-verify").start();
    }

    /** 验证失败：只有「重新登录」一钮，返回键不绕过（照手机端不可取消弹窗）。 */
    private void showVerifyFailed() {
        verifyFailedShowing = true;
        showForm(new String[0], null, new String[]{"重新登录"}, r -> {
            verifyFailedShowing = false;
            sessionVerifiedUrl = null;
            try { Hawk.delete("settings_lock_verified_url"); }
            catch (Throwable ignored) {}
            YscLogin.logout();
            // 回首页由登录检测弹登录框，登录完成照常等 3 秒强制刷新
            finish();
        });
        TextView tv = Ui.text(this, "验证失败请重新登录", 16, Ui.TEXT);
        LinearLayout.LayoutParams askLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        askLp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP);
        askLp.bottomMargin = Ui.dp(this, 16);
        transientArea.addView(tv, 0, askLp);
    }

    /**
     * 当前使用接口是不是登录生成的影视车接口（或其 urls 集合展开的接口）。
     * 本地聚合（clan/file）与自定义站源都不算：那些状态下不触发验证。
     */
    private boolean isInternalCurrentApi(String loginUrl) {
        try {
            String current = Hawk.get(HawkConfig.API_URL, "");
            if (current == null) current = "";
            current = ApiLinkCrypto.decryptFromStorage(current.trim());
            if (current.isEmpty()) return true;
            if (current.equals(loginUrl)) return true;
            String lower = current.toLowerCase(Locale.ROOT);
            if (lower.startsWith("clan://") || lower.startsWith("file://"))
                return false;
            ArrayList<String> lines = Hawk.get(HawkConfig.API_LINE_LIST,
                    new ArrayList<String>());
            String currentName = "";
            boolean currentLineFound = false;
            if (lines != null) {
                for (String line : lines) {
                    if (line == null) continue;
                    if (current.equals(HistoryHelper.getApiLineUrl(line))) {
                        currentName = HistoryHelper.getApiLineName(line);
                        currentLineFound = true;
                        break;
                    }
                }
            }
            if ("影视车".equals(currentName)) return true;
            if ("自定义站源".equals(currentName)) return false;
            return HistoryHelper.isApiLineSource(loginUrl) && currentLineFound;
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * 直连拉取登录接口验证账号：绕过 ApiConfig 缓存兜底，响应经 FindResult
     * 解密后能解析出站源（sites）或接口集合（urls）才算通过。服务器有响应
     * 却拉不到站源记 Rejected；离线、超时、DNS 等无响应记 Unreachable。
     * 两次尝试都须服务器有响应才判定 Rejected，避免误踢。
     */
    private VerifyResult verifyInternalApi(String url) {
        int rejected = 0;
        for (int attempt = 0; attempt < 2; attempt++) {
            VerifyResult result;
            try {
                // 干净直连：不吃当前接口的代理/hosts/DoH 污染
                okhttp3.OkHttpClient client = new okhttp3.OkHttpClient.Builder()
                        .proxy(java.net.Proxy.NO_PROXY)
                        .dns(okhttp3.Dns.SYSTEM)
                        .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                        .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                        .followRedirects(true)
                        .followSslRedirects(true)
                        .build();
                okhttp3.Request request = new okhttp3.Request.Builder()
                        .url(url)
                        .header("Cache-Control", "no-cache")
                        .header("User-Agent", "okhttp/3.15")
                        .build();
                try (okhttp3.Response response =
                             client.newCall(request).execute()) {
                    if (!response.isSuccessful()) {
                        result = VerifyResult.Rejected;
                    } else {
                        String body = response.body() == null ? ""
                                : response.body().string();
                        if (body.trim().isEmpty()) {
                            result = VerifyResult.Rejected;
                        } else {
                            String decoded = ApiConfig.FindResult(body, null);
                            String trimmed = decoded == null ? ""
                                    : decoded.trim();
                            String jsonText = trimmed;
                            if (!trimmed.startsWith("{")) {
                                int start = trimmed.indexOf('{');
                                int end = trimmed.lastIndexOf('}');
                                if (start >= 0 && end > start)
                                    jsonText = trimmed.substring(start, end + 1);
                            }
                            try {
                                JSONObject json = new JSONObject(jsonText);
                                JSONArray sites = json.optJSONArray("sites");
                                JSONArray urls = json.optJSONArray("urls");
                                result = (sites != null && sites.length() > 0)
                                        || (urls != null && urls.length() > 0)
                                        ? VerifyResult.Passed
                                        : VerifyResult.Rejected;
                            } catch (Throwable e) {
                                result = VerifyResult.Rejected;
                            }
                        }
                    }
                }
            } catch (Throwable e) {
                result = VerifyResult.Unreachable;
            }
            if (result == VerifyResult.Passed) return VerifyResult.Passed;
            if (result == VerifyResult.Rejected) rejected++;
            if (attempt < 1) {
                try { Thread.sleep(600); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return rejected == 2 ? VerifyResult.Rejected
                : VerifyResult.Unreachable;
    }

    private int recreateFocusOverride = -1;
    private String recreateStatus;

    /** 字体/圆角/主题改完本页全变：recreate 后回原项原焦点，提示只给一次。 */
    private void recreateKeepingPlace(String status) {
        int f = rightRows.indexOf(getCurrentFocus());
        recreateFocusOverride = f >= 0 ? f : returnRowIndex;
        recreateStatus = status;
        mode = MODE_RIGHT;
        recreate();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("restoreIdx", currentIndex);
        out.putInt("restoreMode", mode);
        out.putInt("restoreFocus", recreateFocusOverride >= 0
                ? recreateFocusOverride
                : rightRows.indexOf(getCurrentFocus()));
        if (recreateStatus != null) out.putString("pendingStatus", recreateStatus);
    }

    private void buildUi() {
        // 左右同高同顶同底、边距对称，右不重复大标题；底色跟主题
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        int pad = Ui.dp(this, 37);
        root.setPadding(pad, Ui.dp(this, 22), pad, Ui.dp(this, 35));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(Ui.wordmark(this));
        TextView title = Ui.text(this, "设置", 21, ACC);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = Ui.dp(this, 14);
        head.addView(title, tlp);
        root.addView(head);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.HORIZONTAL);

        // 左面板：全部设置 + 14 项填满带真实状态，选中白胶囊黑字
        LinearLayout leftPanel = new LinearLayout(this);
        leftPanel.setOrientation(LinearLayout.VERTICAL);
        leftPanel.setElevation(0);
        leftPanel.setStateListAnimator(null);
        leftPanel.setBackground(solidBg(P_PANEL, 23, P_LINE));
        leftPanel.setPadding(Ui.dp(this, 24), Ui.dp(this, 14),
                Ui.dp(this, 15), Ui.dp(this, 8));
        LinearLayout leftHead = new LinearLayout(this);
        leftHead.setOrientation(LinearLayout.HORIZONTAL);
        leftHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView all = Ui.text(this, "全部设置", 18, Color.WHITE);
        all.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        leftHead.addView(all, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        int itemCount = 0;
        for (String[] g : GROUPS) itemCount += g.length - 1;
        leftHead.addView(Ui.text(this, itemCount + " 项", 14, P_MUTED));
        leftPanel.addView(leftHead);
        View headLine = new View(this);
        headLine.setBackgroundColor(P_LINE);
        LinearLayout.LayoutParams hlLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 0.7f)));
        hlLp.topMargin = Ui.dp(this, 12);
        leftPanel.addView(headLine, hlLp);

        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        for (String[] group : GROUPS) {
            TextView g = Ui.text(this, group[0], 11.5f, P_FAINT);
            LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            glp.topMargin = Ui.dp(this, leftRows.isEmpty() ? 2 : 4);
            glp.bottomMargin = Ui.dp(this, 1);
            glp.leftMargin = 0;
            left.addView(g, glp);
            for (int i = 1; i < group.length; i++) {
                final int idx = leftRows.size();
                LinearLayout b = new LinearLayout(this);
                b.setOrientation(LinearLayout.HORIZONTAL);
                b.setGravity(Gravity.CENTER_VERTICAL);
                b.setFocusable(true);
                b.setElevation(0);
                b.setStateListAnimator(null);
                b.setPadding(Ui.dp(this, 11), 0, Ui.dp(this, 8), 0);
                ImageView icon = new ImageView(this);
                icon.setImageDrawable(SettingsIcons.icon(this, idx));
                icon.setDuplicateParentStateEnabled(true);
                icon.setScaleType(ImageView.ScaleType.CENTER);
                // 图标框与 drawable 预设边长一致（24），不缩放偏位
                b.addView(icon, new LinearLayout.LayoutParams(
                        Ui.dp(this, 24), Ui.dp(this, 24)));
                TextView nameTv = Ui.text(this, displayName(group[i]), 17, P_TEXT2);
                nameTv.setSingleLine(true);
                nameTv.setIncludeFontPadding(false);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                nlp.leftMargin = Ui.dp(this, 11);
                b.addView(nameTv, nlp);
                TextView statusTv2 = Ui.text(this, "", 13, P_MUTED);
                statusTv2.setSingleLine(true);
                statusTv2.setIncludeFontPadding(false);
                statusTv2.setEllipsize(TextUtils.TruncateAt.END);
                // 状态字封顶宽度，长状态不把项目名挤没
                statusTv2.setMaxWidth(Ui.dp(this, 92));
                b.addView(statusTv2);
                TextView chev = Ui.text(this, "›", 16, P_FAINT);
                chev.setIncludeFontPadding(false);
                LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                chLp.leftMargin = Ui.dp(this, 5);
                b.addView(chev, chLp);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 29));
                lp.topMargin = 0;
                left.addView(b, lp);
                leftRows.add(b);
                leftNames.add(group[i]);
                leftIconViews.add(icon);
                leftNameTvs.add(nameTv);
                leftStatusTvs.add(statusTv2);
                b.setOnClickListener(v -> { selectItem(idx, true); enterRight(); });
                b.setOnFocusChangeListener((v, focused) -> {
                    if (focused && mode == MODE_LEFT) selectItem(idx, false);
                    refreshLeftSelection();
                });
            }
        }
        leftScroll = new ScrollView(this);
        leftScroll.setFocusable(false);
        leftScroll.setVerticalScrollBarEnabled(false);
        leftScroll.setSmoothScrollingEnabled(false);
        leftScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        leftScroll.setFadingEdgeLength(0);
        leftScroll.setClipChildren(true);
        leftScroll.addView(left, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        leftPanel.addView(leftScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        body.addView(leftPanel, new LinearLayout.LayoutParams(
                Ui.dp(this, 389), ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setBackground(solidBg(P_PANEL, 23, P_LINE));
        right.setElevation(0);
        right.setStateListAnimator(null);
        right.setPadding(Ui.dp(this, 32), Ui.dp(this, 25),
                Ui.dp(this, 32), Ui.dp(this, 20));
        right.setClipChildren(true);
        // 右边不重复大标题/说明（左栏已有），字段保留供旧逻辑写值但不占位
        detailTitle = Ui.text(this, "", 22, Ui.TEXT);
        detailTitle.setVisibility(View.GONE);
        right.addView(detailTitle);
        detailDesc = Ui.text(this, "", 13, Ui.MUTED);
        detailDesc.setVisibility(View.GONE);
        right.addView(detailDesc);
        rightArea = new FrameLayout(this);
        rightScroll = new ScrollView(this);
        rightScroll.setFocusable(false);
        rightScroll.setVerticalScrollBarEnabled(false);
        rightScroll.setSmoothScrollingEnabled(false);
        rightScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        rightScroll.setFadingEdgeLength(0);
        rightScroll.setClipChildren(true);
        rightArea.setClipChildren(true);
        transientArea = new LinearLayout(this);
        transientArea.setOrientation(LinearLayout.VERTICAL);
        transientArea.setClipChildren(true);
        transientArea.setVisibility(View.GONE);
        rightArea.addView(transientArea, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        rightScroll.addView(rightArea, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        right.addView(rightScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        statusTv = Ui.text(this, "", 13, ACC);
        statusTv.setPadding(0, Ui.dp(this, 8), 0, 0);
        statusTv.setVisibility(View.GONE);
        right.addView(statusTv);
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        rightLp.leftMargin = Ui.dp(this, 32);
        body.addView(right, rightLp);

        LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        bodyLp.topMargin = Ui.dp(this, 19);
        root.addView(body, bodyLp);
        setContentView(root);
        refreshLeftStatus();
        refreshLeftSelection();
    }

    /** 左栏选中胶囊跟焦点样式走：白框白胶囊、粉框粉胶囊，黑字；
     *  焦点在右栏时选中项仍保持胶囊。未选中图标染主题强调色。 */
    private int lastLeftSelKey = -1;
    private void refreshLeftSelection() {
        int focusIdx = -1;
        for (int i = 0; i < leftRows.size(); i++)
            if (leftRows.get(i).isFocused()) focusIdx = i;
        int key = (currentIndex * 100 + focusIdx + 1) * 31
                + Ui.focusColor() + ACC;
        if (key == lastLeftSelKey) return;
        lastLeftSelKey = key;
        for (int i = 0; i < leftRows.size(); i++) {
            View b = leftRows.get(i);
            boolean sel = i == currentIndex || b.isFocused();
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(sel ? Ui.focusColor() : Color.TRANSPARENT);
            bg.setCornerRadius(Ui.dp(this, Ui.cornerDp(10)));
            b.setBackground(bg);
            if (i < leftNameTvs.size()) {
                leftNameTvs.get(i).setTextColor(sel ? Color.BLACK : P_TEXT2);
                leftNameTvs.get(i).setTypeface(sel
                        ? android.graphics.Typeface.DEFAULT_BOLD
                        : android.graphics.Typeface.DEFAULT);
            }
            if (i < leftStatusTvs.size())
                leftStatusTvs.get(i).setTextColor(sel ? 0xFF33363F : P_MUTED);
            if (i < leftIconViews.size()) {
                leftIconViews.get(i).setImageDrawable(
                        SettingsIcons.iconSelected(this, i, sel));
                // 未选中图标跟主题强调色（乘色保留线条明暗），选中黑线不染
                if (sel) leftIconViews.get(i).clearColorFilter();
                else leftIconViews.get(i).setColorFilter(ACC,
                        android.graphics.PorterDuff.Mode.MULTIPLY);
            }
        }
    }

    /** 左栏状态字全部读真实配置，不写死预览里的示例值。 */
    private void refreshLeftStatus() {
        if (leftStatusTvs.size() < 14) return;
        try {
            String api = Prefs.str(HawkConfig.API_URL, "");
            leftStatusTvs.get(0).setText(api.isEmpty() ? "未连接" : "已连接");
            int liveN = 0;
            try { liveN = liveConfigs().length(); } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
            leftStatusTvs.get(1).setText(liveN > 0 ? "已添加" : "接口自带");
            leftStatusTvs.get(2).setText("自动");
            leftStatusTvs.get(3).setText(
                    Prefs.str("tmdbAccessToken", "").isEmpty() ? "未配置" : "已配置");
            Float sp = Hawk.get(HawkConfig.PLAY_SPEED, 1f);
            leftStatusTvs.get(4).setText(speedLabel(sp == null ? 1f : sp) + " 倍速");
            leftStatusTvs.get(5).setText(
                    Prefs.bool(HawkConfig.DANMU_OPEN, true) ? "已开启" : "已关闭");
            leftStatusTvs.get(6).setText(
                    Prefs.bool("detail_layout_cinema", true) ? "剧场版" : "经典版");
            leftStatusTvs.get(7).setText(
                    Prefs.bool("recommendCalendarEnabled", false) ? "已开启" : "已关闭");
            JSONObject tk = traktTokens();
            boolean conn = tk != null && !tk.optString("access").isEmpty();
            leftStatusTvs.get(8).setText(conn ? "已连接" : "未连接");
            boolean hasBackup = false;
            try { hasBackup = backupFile().exists() || legacyBackupFile().exists(); }
            catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
            leftStatusTvs.get(9).setText(hasBackup ? "已备份" : "未同步");
            leftStatusTvs.get(10).setText(lastCacheTotal > 0 ? fmtSize(lastCacheTotal) : "");
            leftStatusTvs.get(11).setText("");
            leftStatusTvs.get(12).setText("");
            leftStatusTvs.get(13).setText(appVersionName());
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
    }

    private Runnable statusHide;
    /** 提示自消：结果挂 4 秒；进行中（正在…/处理中…）等结果来替换，
     *  最多挂 18 秒兜底收起（结果被丢弃/任务异常时不残留一分钟，
     *  也不许永久挂底部）。切页清掉。 */
    private void setStatus(String s) {
        if (statusHide != null) { main.removeCallbacks(statusHide); statusHide = null; }
        statusTv.setText(s == null ? "" : s);
        boolean show = s != null && !s.isEmpty();
        statusTv.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            boolean busy = s.contains("正在") || s.contains("处理中")
                    || s.endsWith("…") || s.endsWith("...");
            statusHide = () -> {
                statusHide = null;
                statusTv.setText("");
                statusTv.setVisibility(View.GONE);
            };
            main.postDelayed(statusHide, busy ? 18_000 : 4000);
        }
    }
    private void clearStatus() { setStatus(""); }

    /** 异步结果回来时还在不在发起的那一页（左栏选中项为准，左右栏一致）。 */
    private boolean onOriginPane(String pane) {
        return !isFinishing() && !isDestroyed() && pane != null
                && currentIndex >= 0 && currentIndex < leftNames.size()
                && pane.equals(leftNames.get(currentIndex));
    }

    private void statusOnPane(String pane, String msg) {
        if (onOriginPane(pane)) setStatus(msg);
    }

    /** 备份/导入等异步收尾：只在原页才重建+提示；已切走只标原页过期
     *  （下次进原页重建读新数据）+刷左栏状态，不串页、不抢焦点。
     *  fromForm=发起时在表单里，还在表单才退回列表；非表单发起而现在
     *  正在填别的表单时不 yank 表单，只标过期。 */
    private void finishAsync(String pane, String msg, boolean fromForm) {
        if (isFinishing() || isDestroyed()) return;
        if (!onOriginPane(pane)) {
            stalePanes.add(pane);
            refreshLeftStatus();
            return;
        }
        if (fromForm && mode == MODE_FORM) backToRightList();
        else if (!fromForm && mode == MODE_FORM) stalePanes.add(pane);
        else buildRight(pane);
        if (msg != null) setStatus(msg);
        else clearStatus(); // 任务收尾没给结果文案：忙碌提示当场收起
    }
    private void finishAsyncPane(String pane, String msg) {
        finishAsync(pane, msg, false);
    }
    private void finishAsyncForm(String pane, String msg) {
        finishAsync(pane, msg, true);
    }

    /** 手动检查更新：记下发起页，结果回来时已切走就不提示不弹窗，不串页。 */
    private void checkUpdateFromHere() {
        final String origin = currentIndex >= 0 && currentIndex < leftNames.size()
                ? leftNames.get(currentIndex) : null;
        AppUpdater.check(this, true, () -> onOriginPane(origin));
    }

    /** 界面版本号一律读安装包 versionName，不写死，避免与包版本不一致。 */
    private String appVersionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            if (!TextUtils.isEmpty(v)) return v;
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        return "未知";
    }
    private void markChanged() {
        setResult(RESULT_OK);
        refreshLeftStatus();
        // 只标 stale 不清缓存：其余面板 View 树保留，下次进哪项只重建哪项
        stalePanes.addAll(paneCache.keySet());
        tmdbDraftLoaded = false; // TMDB 草稿下次进页重读，不拿旧草稿覆盖新数据
    }

    /** 只影响设置外页面（首页布局/详情标题字号等）：不标任何设置面板 stale，
     *  避免无谓整栏重建；仅回传结果让外层页面刷新。 */
    private void markChangedExternal() {
        setResult(RESULT_OK);
        refreshLeftStatus();
    }

    /** 当前面板已就地更新时调用：其余面板标 stale，当前面板保持缓存不重建。
     *  直接选改完左栏状态当场刷新，不等切页。 */
    private void markChangedKeepCurrent() {
        setResult(RESULT_OK);
        refreshLeftStatus();
        for (String name : paneCache.keySet()) {
            if (!name.equals(builtPane)) stalePanes.add(name);
        }
        stalePanes.remove(builtPane);
    }

    private void cancelPendingPane() {
        if (pendingPane != null) { main.removeCallbacks(pendingPane); pendingPane = null; }
    }

    private void flushPendingPane() {
        if (pendingPane == null) return;
        main.removeCallbacks(pendingPane);
        Runnable r = pendingPane;
        pendingPane = null;
        r.run();
    }

    private boolean showingPane(String name) {
        return name.equals(builtPane) && builtArea != null
                && builtArea.getChildCount() > 0
                && builtArea.getVisibility() == View.VISIBLE
                && transientArea.getVisibility() != View.VISIBLE;
    }

    /** 面板栈可见性切换：只改 visibility，GONE 面板不参与 measure/layout/draw。 */
    private void showOnlyArea(View show) {
        for (int i = 0; i < rightArea.getChildCount(); i++) {
            View child = rightArea.getChildAt(i);
            int vis = child == show ? View.VISIBLE : View.GONE;
            if (child.getVisibility() != vis) child.setVisibility(vis);
        }
    }

    private void selectItem(int idx, boolean keepMode) {
        if (idx != currentIndex) {
            clearStatus(); // 切页清掉上一页的提示
            logvarTestSeq++; // 切走后弹幕地址测试结果作废，不盖新页提示
            logvarTestingUrl = null;
        }
        currentIndex = idx;
        refreshLeftSelection();
        if (initialPanePending) return;
        if (!keepMode) mode = MODE_LEFT;
        String name = leftNames.get(idx);
        if (showingPane(name)) { cancelPendingPane(); return; }
        cancelPendingPane();
        if (builtPane == null) { showPane(name); return; } // 首帧直接建，不等合并
        // 焦点快速上下扫时不逐项切右栏（不整页重绘），停稳 70ms 只切落点那项
        pendingPane = () -> {
            pendingPane = null;
            if (name.equals(leftNames.get(currentIndex))) showPane(name);
        };
        main.postDelayed(pendingPane, 70);
    }

    /** 切右栏面板：缓存命中只切可见性（零重建、零数据重算、零整树重测），
     *  未命中/stale 才新建该一项。 */
    private void showPane(String name) {
        if (showingPane(name) && !stalePanes.contains(name)) return;
        PaneCache c = paneCache.get(name);
        if (c == null || !c.complete || stalePanes.contains(name)
                || c.area.getChildCount() == 0) {
            buildRight(name);
            return;
        }
        builtPane = name;
        builtArea = c.area;
        paneArea = c.area;
        logScroll = null;
        showOnlyArea(c.area);
        rightRows.clear();
        rightRows.addAll(c.rows);
        formInputs.clear();
        formButtons.clear();
        updatePaneHead(name);
        if (c.desc != null && !c.desc.equals(detailDesc.getText().toString()))
            detailDesc.setText(c.desc);
        rightScroll.scrollTo(0, 0);
    }

    /** 表单/子列表/日志等临时页：写 transientArea，缓存面板隐藏保留、返回只切可见性。 */
    private void clearRightTransient() {
        stopQrPush(); // 离开扫码弹窗就停局域网服务
        cancelPendingPane();
        paneArea = transientArea;
        pendingPair = null;
        currentGroup = null;
        currentSection = null;
        lastDivider = null;
        logScroll = null;
        transientArea.removeAllViews();
        showOnlyArea(transientArea);
        rightRows.clear();
        rightScroll.scrollTo(0, 0);
    }

    private void enterRight() {
        flushPendingPane();
        if (rightRows.isEmpty()) return;
        mode = MODE_RIGHT;
        rightRows.get(landingIndex(0)).requestFocus();
        rightScroll.scrollTo(0, 0); // 首行上方还有概览卡，进右栏先露全卡顶
    }

    private void backToLeft() {
        mode = MODE_LEFT;
        cancelPendingPane();
        showPane(leftNames.get(currentIndex)); // 已在面板上则零重建；子列表则挂回缓存
        leftRows.get(currentIndex).requestFocus();
        scrollLeftTo(leftRows.get(currentIndex));
    }

    private static int topInScrollContent(View v, ScrollView scroll) {
        int y = 0;
        View cur = v;
        while (cur != null && cur.getParent() != scroll) {
            y += cur.getTop();
            cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
        }
        return y;
    }

    /** 瞬时最小滚动：行已完整可见就不动，不整页跳、不平滑动画。 */
    private void scrollIntoView(ScrollView scroll, View v) {
        Runnable r = () -> {
            int h = scroll.getHeight();
            if (h <= 0) return;
            int top = topInScrollContent(v, scroll);
            int margin = Ui.dp(this, 12);
            int y = scroll.getScrollY();
            if (top < y + margin) scroll.scrollTo(0, Math.max(0, top - margin));
            else if (top + v.getHeight() > y + h - margin)
                scroll.scrollTo(0, top + v.getHeight() - h + margin);
        };
        if (v.getHeight() > 0 && scroll.getHeight() > 0) r.run();
        else scroll.post(r);
    }

    private void scrollLeftTo(View v) { scrollIntoView(leftScroll, v); }
    private void scrollRightTo(View v) { scrollIntoView(rightScroll, v); }

    /** 标题/图标/字号：图标缓存复用，未变不重设（免多余 layout）。 */
    private void updatePaneHead(String name) {
        // 右边不重复大标题，只记名字供旧逻辑比对
        if (!name.equals(detailTitle.getText().toString())) detailTitle.setText(name);
        refreshLeftSelection();
    }

    /** 新建面板（首次/stale）：建进独立容器常驻挂栈，之后切回只切可见性。
     *  重建时旧容器从栈移除（只动这一项），其余面板原样保留。 */
    private void buildRight(String name) {
        // 重建会删掉正拿焦点的控件（刷新接口/点备份后焦点定格就是这个）：
        // 先记焦点在右栏第几件，建完落回同一件；左栏模式不抢焦。
        final int keepFocus = mode == MODE_RIGHT
                ? rightRows.indexOf(getCurrentFocus()) : -1;
        builtPane = name;
        pendingPair = null;
        currentGroup = null;
        currentSection = null;
        lastDivider = null;
        logScroll = null;
        stalePanes.remove(name);
        PaneCache old = paneCache.get(name);
        if (old != null && old.area.getParent() == rightArea) {
            rightArea.removeView(old.area);
        }
        LinearLayout area = new LinearLayout(this);
        area.setOrientation(LinearLayout.VERTICAL);
        area.setClipChildren(true);
        paneArea = area;
        builtArea = area;
        rightArea.addView(area, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        showOnlyArea(area);
        rightRows.clear();
        formInputs.clear();
        formButtons.clear();
        updatePaneHead(name);
        List<Row> rows = new ArrayList<>();
        try {
        switch (name) {
            case "接口配置": detailDesc.setText("点播接口、线路与站点配置。点行切换接口，右侧钮编辑/删除。"); rows = apiRows(); break;
            case "直播配置": detailDesc.setText("点直播源切换使用，右侧钮展开子配置/编辑。支持 TVBox 直播 JSON（含 lives 子配置）、m3u / txt 订阅和本地文件。"); rows = liveRows(); break;
            case "短剧源归类": detailDesc.setText("名称、key、category 或 genre 含「短剧」时自动归类，其它源可手动加入；短剧页换源只显示自动归类好的源，只对当前接口生效。"); rows = new ArrayList<>(); break;
            case "TMDB 配置": detailDesc.setText("海报、评分与演职员信息。填 API Read Access Token 后详情页显示 TMDB 评分。"); rows = new ArrayList<>(); break;
            case "播放设置": detailDesc.setText("渲染与解码、缓冲与播放行为。开关确认就地切，单选左右选，改完下次起播生效。"); rows = playbackRows(); break;
            case "弹幕外观": detailDesc.setText("配色、字体和描边；正在播放的弹幕下次重绘时生效，播放器弹幕面板里也能改。"); rows = danmakuRows(); break;
            case "主题与外观": detailDesc.setText("四套实心深色主题，零模糊零玻璃，焦点统一白不变。主题点选即时生效，其余左右选，重启保留。"); rows = themeRows(); break;
            case "追剧推荐": detailDesc.setText("豆瓣榜单与更新日历的推荐配置。"); rows = recommendRows(); break;
            case "追更与剧评": detailDesc.setText("Trakt 追更同步与剧评，中转地址留空直连。"); rows = traktRows(); break;
            case "备份与同步": detailDesc.setText("备份只保存在本机或你填写的 WebDAV 目录里，不会上传到其它任何服务器。"); rows = backupRows(); break;
            case "存储与缓存": detailDesc.setText("缓存占用、智能清理与自选清理，真实计算、真实删除。"); rows = cacheRows(); break;
            case "日志与诊断": detailDesc.setText("闪退抓不到现场、爬虫源不生效又查不出来，都能在这里自己排查。所有内容只留在这台设备上。"); rows = new ArrayList<>(); break;
            case "更新日志": detailDesc.setText("当前版本更新内容。"); rows = changelogRows(); break;
            case "扫码同步/推送": detailDesc.setText("手机扫码同步密钥、推送接口/直播/视频、弹幕地址与登录账号。"); rows = yscQrRows(); break;
            case "赞助荣誉墙": detailDesc.setText("感谢赞助的朋友，名单与官网同步。"); rows = yscSponsorRows(); break;
            default: detailDesc.setText("版本与欢迎信。"); rows = aboutRows(); break;
        }
        decorateRows(name, rows);
        // TMDB 照 A 是右栏内整页表单（开关+输入框+预设同页），不走行+弹窗表单
        if ("TMDB 配置".equals(name)) buildTmdbPane();
        else if ("短剧源归类".equals(name)) buildShortDramaPane();
        else if ("日志与诊断".equals(name)) buildLogPane();
        else if ("弹幕外观".equals(name)) { pendingLogvarRows = extractLogvarRows(rows); pvPane(name, rows); buildDanmakuPane(rows); }
        else if ("主题与外观".equals(name)) { pvPane(name, rows); buildThemePane(rows); }
        else if ("追更与剧评".equals(name)) { pvPane(name, rows); buildTraktPane(rows); }
        else if ("备份与同步".equals(name)) { pvPane(name, rows); buildBackupPane(rows); }
        else if ("更新日志".equals(name)) buildChangelogPane(rows);
        else if ("关于 Yingshiche".equals(name)) {
            buildAboutPane(rows);
            paneSectionTitle("欢迎信");
            buildDisclaimerPane(disclaimerRows());
        }
        else {
            if (!"存储与缓存".equals(name)) pvPane(name, rows);
            for (Row row : rows) addRow(row);
            endGroup();
        }
        } catch (Throwable e) {
            // 这一页建失败也不许右边空白卡死：明说失败，焦点还能回左栏切别的页
            if (area.getChildCount() == 0) {
                TextView err = heroText("这一页打开失败，返回左栏换一页再试。", 16, ACC, true);
                area.addView(err);
            }
            setStatus("这一页打开失败：" + (e.getMessage() == null
                    ? e.getClass().getSimpleName() : e.getMessage()));
        }
        if (area.getChildCount() == 0) {
            area.addView(heroText("这一页暂时没有内容。", 16, P_MUTED, false));
        }
        PaneCache c = new PaneCache();
        c.area = area;
        c.rows = new ArrayList<>(rightRows);
        // 存储/日志异步填充：填完前不算完整（填完回调置 complete 并更新 rows）；
        // 其余含 TMDB 建一次常驻复用，数据变更靠 stale 标注重建
        c.complete = !"存储与缓存".equals(name) && !"日志与诊断".equals(name);
        c.desc = detailDesc.getText().toString();
        paneCache.put(name, c);
        rightScroll.scrollTo(0, 0);
        if (keepFocus >= 0 && !rightRows.isEmpty()) {
            int idx = Math.min(keepFocus, rightRows.size() - 1);
            idx = landingIndex(idx);
            rightRows.get(idx).requestFocus();
            if (idx > 0) scrollRightTo(rightRows.get(idx));
        }
    }

    /** 分组收尾：末行不画分隔线（照 A divider=false）。 */
    private void endGroup() {
        if (lastDivider != null) lastDivider.setVisibility(View.GONE);
        lastDivider = null;
        currentGroup = null;
        currentSection = null;
    }

    private int[] palette() { return new int[]{P_CARD, P_CARD, P_LINE, P_MUTED}; } // 主题派生色

    private static int alphaColor(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    /** A 卡底：未聚焦 surfaceHigh + line 描边，聚焦实心白（焦点统一白）。 */
    private android.graphics.drawable.StateListDrawable cardBg(int strokeAlpha, int radiusDp) {
        int[] pal = palette();
        GradientDrawable focused = Ui.focusDrawable();
        focused.setColor(Ui.focusColor());
        focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(radiusDp)));
        focused.setStroke(Ui.dp(this, 1), Ui.focusColor());
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(P_CARD);
        normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(radiusDp)));
        normal.setStroke(Ui.dp(this, 1), P_LINE);
        android.graphics.drawable.StateListDrawable d =
                new android.graphics.drawable.StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, focused);
        d.addState(new int[]{}, normal);
        return d;
    }

    private android.content.res.ColorStateList rowTextColor(int unfocused) {
        android.content.res.ColorStateList c = rowColorCache.get(unfocused);
        if (c == null) {
            c = new android.content.res.ColorStateList(
                    new int[][]{{android.R.attr.state_focused}, {}},
                    new int[]{C_DARK2, unfocused});
            rowColorCache.put(unfocused, c);
        }
        return c;
    }

    private TextView rowText(String text, float sp, int unfocusedColor, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(Ui.sp(this, sp));
        tv.setTextColor(rowTextColor(unfocusedColor));
        tv.setDuplicateParentStateEnabled(true);
        tv.setShadowLayer(0, 0, 0, 0); // 无阴影无模糊
        if (bold) tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        return tv;
    }

    /** 标题前缀拆分：{槽内字, 正文, 额外缩进dp}。全角空格开头是子项层级。 */
    private static String[] splitRowPrefix(String title) {
        String t = title == null ? "" : title;
        int indent = 0;
        while (t.startsWith("　")) { indent += 15; t = t.substring(1); }
        String[] glyphs = {"● ", "＋ ", "+ ", "▸ ", "▾ ", "└ "};
        for (String g : glyphs) {
            if (t.startsWith(g)) return new String[]{g.trim(), t.substring(g.length()),
                    String.valueOf(indent)};
        }
        return new String[]{"", t, String.valueOf(indent)};
    }

    /** 28dp 图标槽：与左胶囊图标/框内标题图标同宽，前缀字居中。 */
    private TextView rowSlot(String glyph, int unfocusedColor) {
        TextView slot = rowText(glyph, 15, unfocusedColor, true);
        slot.setGravity(Gravity.CENTER);
        slot.setSingleLine(true);
        return slot;
    }

    private LinearLayout.LayoutParams slotLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                Ui.dp(this, ICON_DP), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = Ui.dp(this, ICON_GAP_DP);
        return lp;
    }

    /** 分组行底：组容器内透明，聚焦实心白圆角12（照 A SettingsRow focusedFill）。 */
    private android.graphics.drawable.StateListDrawable groupRowBg() {
        GradientDrawable focused = Ui.focusDrawable();
        focused.setColor(Ui.focusColor());
        focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(13)));
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(P_CARD);
        normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(13)));
        normal.setStroke(Ui.dp(this, 1), P_LINE);
        android.graphics.drawable.StateListDrawable d =
                new android.graphics.drawable.StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, focused);
        d.addState(new int[]{}, normal);
        return d;
    }

    /** 主按钮底：强调色实底高48圆角14，聚焦白底（照 A SettingsPrimaryButton）。 */
    private android.graphics.drawable.StateListDrawable primaryBg() {
        GradientDrawable focused = Ui.focusDrawable();
        focused.setColor(Ui.focusColor());
        focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(14)));
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(ACC);
        normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(14)));
        android.graphics.drawable.StateListDrawable d =
                new android.graphics.drawable.StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, focused);
        d.addState(new int[]{}, normal);
        return d;
    }

    /** 分段 chip 底：选中白16%、未选白5%，边框白14%，圆角10（照 A SettingsChip）；
     *  父行聚焦白底时改深色叠层，chip 仍可辨选中态。 */
    private android.graphics.drawable.StateListDrawable chipBg(boolean selected) {
        GradientDrawable focused = Ui.focusDrawable();
        focused.setColor(Ui.focusColor());
        focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
        focused.setStroke(Ui.dp(this, 2), Ui.focusColor());
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(selected ? 0xFFD9DBE4 : P_CHIP);
        normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
        normal.setStroke(Math.max(1, Ui.dp(this, 0.8f)), P_LINE);
        android.graphics.drawable.StateListDrawable d =
                new android.graphics.drawable.StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, focused);
        d.addState(new int[]{}, normal);
        return d;
    }

    /** 小 pill 钮底（接口编辑/删除）：圆角全圆，聚焦白底深字（照 A TvApiSmallButton）。 */
    private android.graphics.drawable.StateListDrawable pillBg() {
        int[] pal = palette();
        GradientDrawable focused = Ui.focusDrawable();
        focused.setColor(Ui.focusColor());
        focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
        focused.setStroke(Ui.dp(this, 1), Ui.focusColor());
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(pal[0]);
        normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
        normal.setStroke(Ui.dp(this, 1), Color.argb(36, 255, 255, 255));
        android.graphics.drawable.StateListDrawable d =
                new android.graphics.drawable.StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, focused);
        d.addState(new int[]{}, normal);
        return d;
    }

    private GradientDrawable solidBg(int color, int radiusDp, int strokeColor) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        // 卡片圆角档位真消费：方正/标准/圆润统一换算（胶囊 999 不受影响）
        bg.setCornerRadius(Ui.dp(this, Ui.cornerDp(radiusDp)));
        if (strokeColor != 0) bg.setStroke(Ui.dp(this, 1), strokeColor);
        return bg;
    }

    /** 彩色图标块：28dp 圆角8 实心色 + 白字（照 A SettingsIconTile 30dp/圆角27%，
     *  C 图标槽28dp 对齐文字列，故取28）。 */
    private TextView iconTile(String ch, int color, int sizeDp) {
        TextView tv = new TextView(this);
        tv.setText(ch == null ? "" : ch);
        tv.setTextSize(Ui.sp(this, sizeDp >= 38 ? 16 : 13));
        tv.setTextColor(Color.WHITE);
        tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setShadowLayer(0, 0, 0, 0);
        tv.setBackground(solidBg(color, Math.round(sizeDp * 0.27f), 0));
        return tv;
    }

    private TextView badgeView(String text, int color) {
        TextView badge = rowText(text, 10, color, true);
        badge.setSingleLine(true);
        badge.setPadding(Ui.dp(this, 7), Ui.dp(this, 2), Ui.dp(this, 7), Ui.dp(this, 2));
        GradientDrawable bf = new GradientDrawable();
        bf.setColor(Color.argb(36, 20, 20, 51));
        bf.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
        GradientDrawable bn = new GradientDrawable();
        bn.setColor(alphaColor(color, 36));
        bn.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
        android.graphics.drawable.StateListDrawable bd =
                new android.graphics.drawable.StateListDrawable();
        bd.addState(new int[]{android.R.attr.state_focused}, bf);
        bd.addState(new int[]{}, bn);
        badge.setBackground(bd);
        return badge;
    }

    /** 开始一个分组整块：小标题13 + 圆角16容器（照 A SettingsGroup/GroupTitle）。 */
    private void beginGroup(String title) {
        if (title == null) { endGroup(); return; }
        if (title.equals(currentSection) && currentGroup != null) return;
        endGroup();
        currentSection = title;
        LinearLayout target = paneArea == null ? transientArea : paneArea;
        TextView t = Ui.text(this, title, 17, Color.WHITE);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.leftMargin = 0;
        tlp.topMargin = Ui.dp(this, target.getChildCount() <= 1 ? 18 : 24);
        tlp.bottomMargin = Ui.dp(this, 12);
        target.addView(t, tlp);
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setClipChildren(true);
        group.setElevation(0);
        group.setStateListAnimator(null);
        group.setBackgroundColor(Color.TRANSPARENT);
        target.addView(group, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        currentGroup = group;
        lastDivider = null;
    }

    /** 组下方灰色说明（照 A SettingsFootnote：12/17，左6上8）。 */
    private void groupFootnote(String text) {
        endGroup();
        TextView tv = Ui.text(this, text, 12, palette()[3]);
        tv.setLineSpacing(0, 1.42f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = 0;
        lp.rightMargin = 0;
        lp.topMargin = Ui.dp(this, 8);
        (paneArea == null ? transientArea : paneArea).addView(tv, lp);
    }

    /** 组内自由块（色池/渐变/字体实样等，照 A SettingsBlock 内边距16/14）。 */
    private void addGroupBlock(View block, boolean padded) {
        LinearLayout target = currentGroup != null ? currentGroup
                : (paneArea == null ? transientArea : paneArea);
        if (padded) {
            LinearLayout wrap = new LinearLayout(this);
            wrap.setOrientation(LinearLayout.VERTICAL);
            wrap.setPadding(Ui.dp(this, 16), Ui.dp(this, 14),
                    Ui.dp(this, 16), Ui.dp(this, 14));
            wrap.addView(block, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            block = wrap;
        }
        target.addView(block, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (currentGroup != null) addDivider();
    }

    /** 行间分隔线：0.5dp、outlineVariant 60%、从文字起点缩进（照 A SettingsDivider）。 */
    private void addDivider() {
        if (currentGroup == null) return;
        View divider = new View(this);
        divider.setBackgroundColor(Color.TRANSPARENT);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 13));
        currentGroup.addView(divider, lp);
        lastDivider = divider;
    }

    private void refreshChips(RowTag tag) {
        if (tag == null || tag.row.choices == null) return;
        for (int i = 0; i < tag.chipViews.size(); i++) {
            TextView chip = tag.chipViews.get(i);
            boolean selected = i == tag.row.choiceIdx;
            chip.setBackground(chipBg(selected));
            chip.setTypeface(selected ? android.graphics.Typeface.DEFAULT_BOLD
                    : android.graphics.Typeface.DEFAULT);
            chip.setTextColor(new android.content.res.ColorStateList(
                    new int[][]{{android.R.attr.state_focused}, {}},
                    new int[]{C_DARK, selected ? C_DARK : P_TEXT2}));
        }
        if (tag.valueTv != null && tag.row.choiceIdx >= 0
                && tag.row.choiceIdx < tag.row.choices.length) {
            tag.valueTv.setText(tag.row.choices[tag.row.choiceIdx]);
        }
    }

    /** 选项胶囊选上直接生效：落到哪颗哪颗生效，不确认、不进一层。 */
    private void applyChoice(RowTag tag, int idx) {
        if (tag == null || tag.row == null || tag.row.choices == null) return;
        if (idx < 0 || idx >= tag.row.choices.length) return;
        if (tag.row.choiceIdx != idx) {
            tag.row.choiceIdx = idx;
            if (tag.row.choicePick != null) tag.row.choicePick.accept(idx);
            markChangedKeepCurrent();
        }
        refreshChips(tag);
    }

    /** 直接控件行注册焦点：胶囊逐颗进焦点序，滑杆/开关控件本身进，整行不拿焦点。 */
    private void registerRight(View card, RowTag tag, List<View> extraFocus) {
        if (!tag.chipViews.isEmpty()) {
            card.setFocusable(false);
            rightRows.addAll(tag.chipViews);
        } else if (tag.directView != null) {
            card.setFocusable(false);
            rightRows.add(tag.directView);
        } else {
            rightRows.add(card);
        }
        rightRows.addAll(extraFocus);
    }

    /** 直接调行（预览滑杆行）焦点底：只描边不整行白底，文字保持浅色。 */
    private android.graphics.drawable.StateListDrawable directRowBg() {
        GradientDrawable focused = Ui.focusDrawable();
        focused.setColor(P_HERO);
        focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(13)));
        focused.setStroke(Ui.dp(this, 2), Ui.focusColor());
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(P_CARD);
        normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(13)));
        normal.setStroke(Ui.dp(this, 1), P_LINE);
        android.graphics.drawable.StateListDrawable d =
                new android.graphics.drawable.StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, focused);
        d.addState(new int[]{}, normal);
        return d;
    }

    private TextView smallPill(String label, boolean danger, Runnable action, String navKind) {
        TextView b = new TextView(this);
        b.setText(label);
        b.setTextSize(Ui.sp(this, 13));
        b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setShadowLayer(0, 0, 0, 0);
        b.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}},
                new int[]{C_DARK2, danger ? C_DANGER : Color.WHITE}));
        b.setBackground(pillBg());
        b.setPadding(Ui.dp(this, 14), Ui.dp(this, 7), Ui.dp(this, 14), Ui.dp(this, 7));
        b.setFocusable(true);
        b.setElevation(0);
        b.setStateListAnimator(null);
        RowTag tag = new RowTag(null);
        tag.kind = navKind;
        b.setTag(tag);
        if (action != null) b.setOnClickListener(v -> action.run());
        return b;
    }

    /**
     * 右栏行：图标槽28+间距10、文字距行边缘38dp（距框58dp，与标题同列），
     * 右内边距20。分组行进整块容器（透明底+分隔线），未分组行独立卡片；
     * 开关/勾选/分段chip/滑条/占比条均为真控件，左右键就地调节只刷本行。
     */
    private void collectRowTexts(View v, java.util.List<TextView> out,
                                 java.util.List<android.content.res.ColorStateList> colors) {
        if (v instanceof TextView && !v.isFocusable()) {
            out.add((TextView) v);
            colors.add(((TextView) v).getTextColors());
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++)
                collectRowTexts(g.getChildAt(i), out, colors);
        }
    }

    private void addRow(Row row) {
        int[] pal = palette();
        if (row.section != null) beginGroup(row.section);
        else if (currentGroup != null && !row.half) endGroup();
        boolean grouped = row.section != null && currentGroup != null;
        String value = row.value == null ? "" : row.value.trim();
        if (value.endsWith("›")) value = value.substring(0, value.length() - 1).trim();
        if (row.switchOn == null && row.click != null
                && ("开".equals(value) || "关".equals(value))) {
            row.switchOn = "开".equals(value);
        }
        String[] parts = splitRowPrefix(row.title);
        String glyph = parts[0], titleText = parts[1];
        int indentDp = Integer.parseInt(parts[2]);
        RowTag tag = new RowTag(row);
        LinearLayout card = new LinearLayout(this);
        card.setFocusable(true);
        card.setElevation(0);
        card.setStateListAnimator(null);
        card.setClipChildren(true);
        card.setTag(tag);
        if (row.primary) card.setBackground(primaryBg());
        else if (grouped) card.setBackground(groupRowBg());
        else if (row.kind == ROW_VARIANT) {
            boolean on = Boolean.TRUE.equals(row.checkOn);
            GradientDrawable focused = Ui.focusDrawable();
            focused.setColor(Ui.focusColor());
            focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(12)));
            GradientDrawable normal = new GradientDrawable();
            normal.setColor(on ? alphaColor(ACC, 36) : Color.argb(13, 255, 255, 255));
            normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(12)));
            if (on) normal.setStroke(Ui.dp(this, 1), alphaColor(ACC, 179));
            android.graphics.drawable.StateListDrawable d =
                    new android.graphics.drawable.StateListDrawable();
            d.addState(new int[]{android.R.attr.state_focused}, focused);
            d.addState(new int[]{}, normal);
            card.setBackground(d);
        } else if (row.kind == ROW_CLAUSE) {
            GradientDrawable focused = Ui.focusDrawable();
            focused.setColor(Ui.focusColor());
            focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(16)));
            GradientDrawable normal = new GradientDrawable();
            normal.setColor(Color.argb(9, 255, 255, 255));
            normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(16)));
            normal.setStroke(Ui.dp(this, 1), alphaColor(pal[2], 89));
            android.graphics.drawable.StateListDrawable d =
                    new android.graphics.drawable.StateListDrawable();
            d.addState(new int[]{android.R.attr.state_focused}, focused);
            d.addState(new int[]{}, normal);
            card.setBackground(d);
        } else if (row.kind == ROW_FONT) {
            boolean on = Boolean.TRUE.equals(row.checkOn);
            GradientDrawable focused = Ui.focusDrawable();
            focused.setColor(Ui.focusColor());
            focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(10)));
            GradientDrawable normal = new GradientDrawable();
            normal.setColor(on ? Color.argb(26, 255, 255, 255) : Color.TRANSPARENT);
            normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(10)));
            android.graphics.drawable.StateListDrawable d =
                    new android.graphics.drawable.StateListDrawable();
            d.addState(new int[]{android.R.attr.state_focused}, focused);
            d.addState(new int[]{}, normal);
            card.setBackground(d);
        } else if (row.kind == ROW_TIMELINE) {
            card.setBackground(groupRowBg());
        } else {
            card.setBackground(cardBg(89, 13));
        }
        if (row.choices != null && row.choicePick != null) {
            // 直接选生效：确认键进下一档直接生效，不跳确认（Koh 03:31）
            card.setOnClickListener(v -> {
                int next = (row.choiceIdx + 1) % row.choices.length;
                row.choiceIdx = next;
                row.choicePick.accept(next);
                refreshChips(tag);
                markChangedKeepCurrent();
            });
        } else if (row.sliderPick != null) {
            card.setOnClickListener(v -> {
                int step = Math.max(1, (row.sliderMax - row.sliderMin) / 20);
                int next = row.sliderVal + step;
                if (next > row.sliderMax) next = row.sliderMin;
                row.sliderVal = next;
                row.sliderPick.accept(next);
                if (tag.seekBar != null) tag.seekBar.setProgress(next - row.sliderMin);
                if (tag.sliderValTv != null) tag.sliderValTv.setText(next + row.sliderUnit);
                markChangedKeepCurrent();
            });
        } else if (row.click != null) card.setOnClickListener(v -> row.click.run());
        if (row.longClick != null) {
            card.setOnLongClickListener(v -> { row.longClick.run(); return true; });
        }
        List<View> extraFocus = new ArrayList<>();

        if (row.kind == ROW_ADD) {
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            card.setMinimumHeight(Ui.dp(this, 52));
            card.setPadding(0, 0, Ui.dp(this, PAD_DP), 0);
            if (row.iconChar != null) {
                card.addView(iconTile(row.iconChar, row.iconColor, ICON_DP), slotLp());
            } else {
                card.addView(rowSlot(glyph.isEmpty() ? "＋" : glyph, Color.WHITE), slotLp());
            }
            TextView title = rowText(titleText, 16, Color.WHITE, true);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setMinWidth(0);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tlp.leftMargin = Ui.dp(this, indentDp);
            card.addView(title, tlp);
            if (!value.isEmpty()) {
                TextView val = rowText(value, 13, pal[3], false);
                val.setSingleLine(true);
                card.addView(val);
                tag.valueTv = val;
            }
        } else if (row.kind == ROW_API || row.kind == ROW_LIVE) {
            boolean live = row.kind == ROW_LIVE;
            int tileSize = live ? 42 : 38;
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            // 接口/直播文字列同左缘：接口 18+38+12 = 直播 14+42+12 = 68
            card.setPadding(Ui.dp(this, live ? 14 : 18), Ui.dp(this, live ? 14 : 10),
                    Ui.dp(this, 8), Ui.dp(this, live ? 14 : 10));
            LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(
                    Ui.dp(this, tileSize), Ui.dp(this, tileSize));
            tileLp.rightMargin = Ui.dp(this, 12);
            card.addView(iconTile(row.iconChar == null ? "链" : row.iconChar,
                    row.iconColor == 0 ? 0xFF3B82F6 : row.iconColor, tileSize), tileLp);
            LinearLayout texts = new LinearLayout(this);
            texts.setDuplicateParentStateEnabled(true);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout nameRow = new LinearLayout(this);
            nameRow.setDuplicateParentStateEnabled(true);
            nameRow.setOrientation(LinearLayout.HORIZONTAL);
            nameRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = rowText(titleText, 15, Color.WHITE, true);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            name.setMinWidth(0);
            nameRow.addView(name, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (row.badge || row.badgeText != null) {
                TextView badge = badgeView(row.badgeText != null ? row.badgeText
                        : (live ? "使用中" : "当前"), ACC);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.leftMargin = Ui.dp(this, 8);
                nameRow.addView(badge, blp);
            }
            texts.addView(nameRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            if (row.meta != null && !row.meta.isEmpty()) {
                TextView meta = rowText(row.meta, 12, pal[3], false);
                meta.setSingleLine(true);
                meta.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                mlp.topMargin = Ui.dp(this, live ? 4 : 3);
                texts.addView(meta, mlp);
            }
            if (row.sub != null && !row.sub.isEmpty()) {
                TextView sub = rowText(row.sub, live ? 11 : 12,
                        alphaColor(pal[3], live ? 179 : 255), false);
                sub.setSingleLine(true);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                sub.setMinWidth(0);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                slp.topMargin = Ui.dp(this, 2);
                texts.addView(sub, slp);
            }
            card.addView(texts, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            String gid = live ? "live" : "api";
            int cols = live ? (row.hasVariants ? 3 : 2) : 3;
            tag.kind = "h:" + gid + ":" + cols + ":0";
            int pos = 1;
            if (live && row.hasVariants) {
                TextView expand = smallPill(row.expanded ? "收起" : "展开", false,
                        row.expandAction, "h:" + gid + ":" + cols + ":" + pos++);
                LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                elp.leftMargin = Ui.dp(this, 6);
                card.addView(expand, elp);
                extraFocus.add(expand);
            }
            if (row.editAction != null) {
                TextView edit = smallPill("编辑", false, row.editAction,
                        "h:" + gid + ":" + cols + ":" + pos++);
                LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                elp.leftMargin = Ui.dp(this, 6);
                card.addView(edit, elp);
                extraFocus.add(edit);
            }
            if (!live && row.deleteAction != null) {
                TextView del = smallPill("删除", true, row.deleteAction,
                        "h:" + gid + ":" + cols + ":" + pos);
                LinearLayout.LayoutParams dlp2 = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                dlp2.leftMargin = Ui.dp(this, 6);
                card.addView(del, dlp2);
                extraFocus.add(del);
            }
        } else if (row.kind == ROW_CURRENT) {
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 14),
                    Ui.dp(this, PAD_DP), Ui.dp(this, 14));
            TextView title = rowText(titleText, 13, Color.WHITE, true);
            card.addView(title);
            if (row.sub != null && !row.sub.isEmpty()) {
                TextView sub = rowText(row.sub, 12.5f, pal[3], false);
                sub.setMaxLines(2);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                slp.topMargin = Ui.dp(this, 4);
                card.addView(sub, slp);
            }
            if (row.meta != null && !row.meta.isEmpty()) {
                TextView meta = rowText(row.meta, 12.5f, pal[3], false);
                meta.setLineSpacing(0, 1.44f);
                LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                mlp.topMargin = Ui.dp(this, 8);
                card.addView(meta, mlp);
            }
        } else if (row.kind == ROW_CLAUSE) {
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.TOP);
            card.setPadding(Ui.dp(this, 14), Ui.dp(this, 14),
                    Ui.dp(this, 16), Ui.dp(this, 14));
            TextView tile = new TextView(this);
            tile.setText(row.iconChar == null ? "盾" : row.iconChar);
            tile.setTextSize(Ui.sp(this, 14));
            tile.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            tile.setGravity(Gravity.CENTER);
            tile.setShadowLayer(0, 0, 0, 0);
            tile.setTextColor(new android.content.res.ColorStateList(
                    new int[][]{{android.R.attr.state_focused}, {}},
                    new int[]{C_DARK2, row.iconColor}));
            tile.setDuplicateParentStateEnabled(true);
            tile.setBackground(solidBg(alphaColor(row.iconColor, 36), 10, 0));
            LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 32), Ui.dp(this, 32));
            tileLp.rightMargin = Ui.dp(this, 12);
            card.addView(tile, tileLp);
            LinearLayout texts = new LinearLayout(this);
            texts.setDuplicateParentStateEnabled(true);
            texts.setOrientation(LinearLayout.VERTICAL);
            LinearLayout head = new LinearLayout(this);
            head.setDuplicateParentStateEnabled(true);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            TextView num = rowText(String.format(Locale.ROOT, "%02d", row.clauseNo),
                    11, row.iconColor, true);
            head.addView(num);
            TextView title = rowText(titleText, 14, Color.WHITE, true);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tlp.leftMargin = Ui.dp(this, 8);
            head.addView(title, tlp);
            texts.addView(head, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView body = rowText(value, 12.5f, pal[3], false);
            body.setLineSpacing(0, 1.52f);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.topMargin = Ui.dp(this, 5);
            texts.addView(body, blp);
            card.addView(texts, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        } else if (row.kind == ROW_TIMELINE) {
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setPadding(Ui.dp(this, 4), Ui.dp(this, 6),
                    Ui.dp(this, 8), Ui.dp(this, 6));
            LinearLayout rail = new LinearLayout(this);
            rail.setOrientation(LinearLayout.VERTICAL);
            rail.setGravity(Gravity.CENTER_HORIZONTAL);
            View dot = new View(this);
            dot.setBackground(solidBg(row.badge ? ACC : alphaColor(ACC, 89),
                    999, 0));
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 10), Ui.dp(this, 10));
            dotLp.topMargin = Ui.dp(this, 12);
            rail.addView(dot, dotLp);
            if (!row.badge) {
                View line = new View(this);
                line.setBackgroundColor(alphaColor(ACC, 46));
                rail.addView(line, new LinearLayout.LayoutParams(
                        Ui.dp(this, 2), Ui.dp(this, 34)));
            }
            LinearLayout.LayoutParams railLp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 14), ViewGroup.LayoutParams.WRAP_CONTENT);
            railLp.rightMargin = Ui.dp(this, 12);
            card.addView(rail, railLp);
            LinearLayout texts = new LinearLayout(this);
            texts.setDuplicateParentStateEnabled(true);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView msg = rowText(titleText, 14, Color.WHITE, false);
            msg.setLineSpacing(0, 1.43f);
            texts.addView(msg, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            if (!value.isEmpty()) {
                TextView hash = rowText("◉ " + value, 11, alphaColor(pal[3], 204), false);
                hash.setTypeface(android.graphics.Typeface.MONOSPACE);
                LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                hlp.topMargin = Ui.dp(this, 4);
                texts.addView(hash, hlp);
            }
            LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            textsLp.bottomMargin = Ui.dp(this, row.badge ? 18 : 6);
            card.addView(texts, textsLp);
        } else if (row.kind == ROW_LINK) {
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(Ui.dp(this, 14), Ui.dp(this, 13),
                    Ui.dp(this, 14), Ui.dp(this, 13));
            LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 32), Ui.dp(this, 32));
            tileLp.rightMargin = Ui.dp(this, 12); // 与条款行文字列同左缘 58
            card.addView(iconTile(row.iconChar == null ? "链" : row.iconChar,
                    row.iconColor, 32), tileLp);
            LinearLayout texts = new LinearLayout(this);
            texts.setDuplicateParentStateEnabled(true);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView title = rowText(titleText, 14.5f, Color.WHITE, true);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(title);
            if (row.subtitle != null && !row.subtitle.isEmpty()) {
                TextView sub = rowText(row.subtitle, 13.5f, P_MUTED, false);
                sub.setSingleLine(true);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                slp.topMargin = Ui.dp(this, 2);
                texts.addView(sub, slp);
            }
            card.addView(texts, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (row.badgeText != null) {
                TextView badge = badgeView(row.badgeText, ACC);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.leftMargin = Ui.dp(this, 8);
                card.addView(badge, blp);
            }
            TextView open = rowText("↗", 17, alphaColor(pal[3], 140), false);
            LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            olp.leftMargin = Ui.dp(this, 8);
            card.addView(open, olp);
        } else if (row.kind == ROW_FONT) {
            boolean on = Boolean.TRUE.equals(row.checkOn);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setPadding(Ui.dp(this, 10), Ui.dp(this, 8),
                    Ui.dp(this, 4), Ui.dp(this, 8));
            LinearLayout texts = new LinearLayout(this);
            texts.setDuplicateParentStateEnabled(true);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView name = rowText(titleText, 12, on ? ACC : pal[3], false);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(name);
            TextView sample = rowText("弹幕字体 Aa 123 前方高能", 16, Color.WHITE, false);
            sample.setSingleLine(true);
            sample.setEllipsize(TextUtils.TruncateAt.END);
            android.graphics.Typeface tf = danmakuTypeface(row.fontKey);
            if (tf != null) sample.setTypeface(tf);
            texts.addView(sample);
            card.addView(texts, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (on) {
                TextView check = rowText("✓", 18, ACC, true);
                card.addView(check);
            } else {
                View spacer = new View(this);
                card.addView(spacer, new LinearLayout.LayoutParams(
                        Ui.dp(this, 10), 1));
            }
        } else if (row.kind == ROW_VARIANT) {
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setMinimumHeight(Ui.dp(this, 48));
            card.setPadding(Ui.dp(this, 12), Ui.dp(this, 12),
                    Ui.dp(this, 12), Ui.dp(this, 12));
            SettingsDetailViews.RadioView radio =
                    new SettingsDetailViews.RadioView(this,
                            Boolean.TRUE.equals(row.checkOn));
            tag.radioView = radio;
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 20), Ui.dp(this, 20));
            rlp.rightMargin = Ui.dp(this, 10);
            card.addView(radio, rlp);
            TextView title = rowText(titleText, 14,
                    Boolean.TRUE.equals(row.checkOn) ? ACC : Color.WHITE,
                    Boolean.TRUE.equals(row.checkOn));
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setMinWidth(0);
            card.addView(title, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (!value.isEmpty()) {
                TextView val = rowText(value, 12, pal[3], false);
                val.setSingleLine(true);
                card.addView(val);
                tag.valueTv = val;
            }
        } else if ((row.title.length() > 30 || value.length() > 30)
                && row.choices == null && row.sliderPick == null && !grouped) {
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 12),
                    Ui.dp(this, PAD_DP), Ui.dp(this, 12));
            TextView title = rowText(glyph.isEmpty() ? titleText : glyph + " " + titleText,
                    15, row.danger ? C_DANGER : Color.WHITE, false);
            title.setLineSpacing(0, 1.25f);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP + indentDp);
            card.addView(title, tlp);
            String bodyText = row.subtitle != null ? row.subtitle : value;
            if (!bodyText.isEmpty()) {
                TextView body = rowText(bodyText, 12.5f, pal[3], false);
                body.setLineSpacing(0, 1.4f);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.topMargin = Ui.dp(this, 4);
                blp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP + indentDp);
                card.addView(body, blp);
            }
        } else {
            boolean block = row.choices != null || row.sliderPick != null || row.share >= 0f;
            card.setOrientation(LinearLayout.VERTICAL);
            // 有前缀字时字槽占左内边距，标题文字列仍与无前缀行同左缘 PAD_DP
            card.setPadding(Ui.dp(this, glyph.isEmpty() ? PAD_DP : 0),
                    Ui.dp(this, block ? 14 : 11),
                    Ui.dp(this, PAD_DP), Ui.dp(this, block ? 14 : 11));
            LinearLayout top = new LinearLayout(this);
            top.setDuplicateParentStateEnabled(true);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            top.setMinimumHeight(Ui.dp(this, row.subtitle != null ? 40 : 34));
            if (!glyph.isEmpty()) {
                TextView slot = rowSlot(glyph, ACC);
                LinearLayout.LayoutParams slp0 = new LinearLayout.LayoutParams(
                        Ui.dp(this, PAD_DP - 8), ViewGroup.LayoutParams.WRAP_CONTENT);
                slp0.rightMargin = Ui.dp(this, 8);
                top.addView(slot, slp0);
            }
            LinearLayout texts = new LinearLayout(this);
            texts.setDuplicateParentStateEnabled(true);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView title = rowText(titleText, 18,
                    row.danger ? C_DANGER
                            : row.primary ? C_DARK : Color.WHITE, true);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            title.setMinWidth(0);
            texts.addView(title, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            if (row.subtitle != null && !row.subtitle.isEmpty()) {
                TextView sub = rowText(row.subtitle, 12, row.primary ? C_DARK : pal[3], false);
                sub.setLineSpacing(0, 1.33f);
                sub.setMaxLines(3);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                slp.topMargin = Ui.dp(this, 2);
                texts.addView(sub, slp);
            }
            LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            textsLp.leftMargin = Ui.dp(this, indentDp);
            top.addView(texts, textsLp);
            if (row.badgeText != null) {
                TextView badge = badgeView(row.badgeText, ACC);
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.leftMargin = Ui.dp(this, 8);
                top.addView(badge, blp);
            }
            if (row.switchOn != null) {
                SettingsDetailViews.SwitchView sw =
                        new SettingsDetailViews.SwitchView(this, row.switchOn);
                tag.switchView = sw;
                if (row.click != null) {
                    sw.setFocusable(true);
                    RowTag swTag = new RowTag(row);
                    swTag.kind = "switchCtl";
                    swTag.owner = tag;
                    sw.setTag(swTag);
                    sw.setOnClickListener(v -> row.click.run());
                    tag.directView = sw;
                }
                LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                        Ui.dp(this, 58), Ui.dp(this, 34));
                swLp.leftMargin = Ui.dp(this, 12);
                top.addView(sw, swLp);
            } else if (row.checkOn != null && row.radio) {
                SettingsDetailViews.RadioView radio =
                        new SettingsDetailViews.RadioView(this, row.checkOn);
                tag.radioView = radio;
                if (row.click != null) {
                    radio.setFocusable(true);
                    RowTag rTag = new RowTag(row);
                    rTag.kind = "checkCtl";
                    rTag.owner = tag;
                    radio.setTag(rTag);
                    radio.setOnClickListener(v -> row.click.run());
                    tag.directView = radio;
                }
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        Ui.dp(this, 30), Ui.dp(this, 30));
                rlp.leftMargin = Ui.dp(this, 12);
                top.addView(radio, rlp);
            } else if (row.checkOn != null) {
                SettingsDetailViews.CheckView check =
                        new SettingsDetailViews.CheckView(this, row.checkOn);
                tag.checkView = check;
                if (row.click != null) {
                    check.setFocusable(true);
                    RowTag cTag = new RowTag(row);
                    cTag.kind = "checkCtl";
                    cTag.owner = tag;
                    check.setTag(cTag);
                    check.setOnClickListener(v -> row.click.run());
                    tag.directView = check;
                }
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                        Ui.dp(this, 30), Ui.dp(this, 30));
                clp.leftMargin = Ui.dp(this, 12);
                top.addView(check, clp);
            } else {
                String shown = value;
                if (row.choices != null && row.choiceIdx >= 0
                        && row.choiceIdx < row.choices.length) {
                    shown = row.choices[row.choiceIdx];
                } else if (row.sliderPick != null) {
                    shown = row.sliderVal + row.sliderUnit;
                }
                if (!shown.isEmpty()) {
                    TextView val = rowText(shown, 15,
                            row.sliderPick != null ? ACC : pal[3],
                            row.sliderPick != null);
                    val.setSingleLine(true);
                    val.setEllipsize(TextUtils.TruncateAt.END);
                    val.setMinWidth(0);
                    val.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
                    LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    vlp.leftMargin = Ui.dp(this, 10);
                    top.addView(val, vlp);
                    tag.valueTv = val;
                }
                if (row.click != null && row.choices == null && row.sliderPick == null) {
                    TextView chevron = rowText("›", 18, alphaColor(pal[3], 115), false);
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    clp.leftMargin = Ui.dp(this, 4);
                    top.addView(chevron, clp);
                }
            }
            card.addView(top, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            if (row.choices != null) {
                int cols = row.choices.length <= 5 ? row.choices.length : 3;
                LinearLayout chipsCol = new LinearLayout(this);
                chipsCol.setDuplicateParentStateEnabled(true);
                chipsCol.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams chipsLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                chipsLp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP + indentDp);
                chipsLp.topMargin = Ui.dp(this, 12);
                card.addView(chipsCol, chipsLp);
                for (int start = 0; start < row.choices.length; start += cols) {
                    LinearLayout chipRow = new LinearLayout(this);
                    chipRow.setDuplicateParentStateEnabled(true);
                    chipRow.setOrientation(LinearLayout.HORIZONTAL);
                    LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    if (start > 0) crLp.topMargin = Ui.dp(this, 10);
                    chipsCol.addView(chipRow, crLp);
                    for (int i = start; i < Math.min(row.choices.length, start + cols); i++) {
                        TextView chip = new TextView(this);
                        chip.setText(row.choices[i]);
                        chip.setTextSize(Ui.sp(this, 15));
                        chip.setGravity(Gravity.CENTER);
                        chip.setSingleLine(true);
                        chip.setEllipsize(TextUtils.TruncateAt.END);
                        chip.setMinWidth(0);
                        chip.setShadowLayer(0, 0, 0, 0);
                        chip.setFocusable(true);
                        chip.setElevation(0);
                        chip.setStateListAnimator(null);
                        RowTag chipTag = new RowTag(row);
                        chipTag.kind = "chip";
                        chipTag.chipIdx = i;
                        chipTag.owner = tag;
                        chip.setTag(chipTag);
                        final int chipI = i;
                        chip.setOnClickListener(v -> { applyChoice(tag, chipI); v.requestFocus(); });
                        chip.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), 0);
                        chip.setMinWidth(Ui.dp(this, 96));
                        chip.setMaxWidth(Ui.dp(this, 300));
                        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 43));
                        if (i > start) chipLp.leftMargin = Ui.dp(this, 11);
                        chipRow.addView(chip, chipLp);
                        tag.chipViews.add(chip);
                    }
                    for (int i = Math.min(row.choices.length, start + cols);
                         i < start + cols; i++) {
                        View spacer = new View(this);
                        LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(
                                0, 1, 1f);
                        chipRow.addView(spacer, spLp);
                    }
                }
                refreshChips(tag);
            }
            if (row.sliderPick != null) {
                SeekBar bar = new SeekBar(this);
                bar.setFocusable(true);
                bar.setElevation(0);
                bar.setStateListAnimator(null);
                bar.setBackground(directRowBg());
                RowTag barTag = new RowTag(row);
                barTag.kind = "sliderCtl";
                barTag.owner = tag;
                bar.setTag(barTag);
                tag.directView = bar;
                bar.setMax(row.sliderMax - row.sliderMin);
                bar.setProgress(Math.max(0, Math.min(row.sliderMax - row.sliderMin,
                        row.sliderVal - row.sliderMin)));
                bar.setProgressTintList(
                        android.content.res.ColorStateList.valueOf(ACC));
                bar.setThumbTintList(
                        android.content.res.ColorStateList.valueOf(Color.WHITE));
                bar.setPadding(Ui.dp(this, 8), Ui.dp(this, 8),
                        Ui.dp(this, 8), Ui.dp(this, 8));
                LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                barLp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP + indentDp);
                barLp.topMargin = Ui.dp(this, 4);
                card.addView(bar, barLp);
                tag.seekBar = bar;
                tag.sliderValTv = tag.valueTv;
            }
            if (row.share >= 0f) {
                SettingsDetailViews.ShareBarView share =
                        new SettingsDetailViews.ShareBarView(this,
                                Math.max(row.share, row.share > 0 ? 0.015f : 0f),
                                row.shareColor == 0 ? ACC : row.shareColor, 6);
                LinearLayout.LayoutParams shareLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 6));
                shareLp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP + indentDp);
                shareLp.topMargin = Ui.dp(this, 10);
                shareLp.bottomMargin = 0; // 占比条贴卡底，不悬空
                card.addView(share, shareLp);
            }
        }
        // 焦点行文字强制深色：duplicateParentState 真机有不刷的时候（白底白字），
        // 焦点变化时整行非聚焦文字直接切色，失焦恢复原状态列表
        {
            java.util.List<TextView> texts = new ArrayList<>();
            java.util.List<android.content.res.ColorStateList> colors = new ArrayList<>();
            collectRowTexts(card, texts, colors);
            if (!texts.isEmpty()) card.setOnFocusChangeListener((v, f) -> {
                for (int i = 0; i < texts.size(); i++) {
                    if (f) texts.get(i).setTextColor(C_DARK2);
                    else if (colors.get(i) != null) texts.get(i).setTextColor(colors.get(i));
                }
            });
        }
        if (row.half) {
            tag.kind = "pairH";
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (pendingPair == null) {
                pendingPair = new LinearLayout(this);
                pendingPair.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                LinearLayout target = paneArea == null ? transientArea : paneArea;
                if (target.getChildCount() > 0) plp.topMargin = Ui.dp(this, 8);
                target.addView(pendingPair, plp);
            } else {
                lp.leftMargin = Ui.dp(this, 8);
            }
            pendingPair.addView(card, lp);
            if (pendingPair.getChildCount() >= 2) pendingPair = null;
            registerRight(card, tag, extraFocus);
            return;
        }
        pendingPair = null;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (grouped) {
            currentGroup.addView(card, lp);
            addDivider();
        } else {
            LinearLayout target = paneArea == null ? transientArea : paneArea;
            if (target.getChildCount() > 0) lp.topMargin = Ui.dp(this, 13);
            target.addView(card, lp);
        }
        registerRight(card, tag, extraFocus);
    }

    private final java.util.Map<String, android.graphics.Typeface> typefaceCache =
            new java.util.HashMap<>();

    /** 弹幕字体实样 typeface：按 key 缓存，文件字体只加载一次（掉帧修复）。 */
    private android.graphics.Typeface danmakuTypeface(String key) {
        String k = key == null ? "" : key;
        if (typefaceCache.containsKey(k)) return typefaceCache.get(k);
        android.graphics.Typeface tf = null;
        try {
            tf = DanmuStyle.loadTypeface(k, false);
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        typefaceCache.put(k, tf);
        return tf;
    }

    private void addText(String text, float sp, int color) {
        TextView tv = Ui.text(this, text, sp, color);
        tv.setSingleLine(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 8);
        lp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP); // 与右行文字同列（距框58dp）
        (paneArea == null ? transientArea : paneArea).addView(tv, lp);
    }

    // ---- 原版式概览卡（非聚焦、静态绘制，零动画零模糊，保流畅）----
    private TextView heroText(String t, float sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(t); tv.setTextSize(Ui.sp(this, sp)); tv.setTextColor(color);
        tv.setShadowLayer(0,0,0,0);
        if (bold) tv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        return tv;
    }
    private TextView heroChip(String t, int color) {
        TextView tv = heroText(t, 12, ACC, true);
        tv.setSingleLine(true); tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(Ui.dp(this,10), Ui.dp(this,4), Ui.dp(this,10), Ui.dp(this,4));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(P_CHIP); bg.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
        bg.setStroke(Math.max(1, Ui.dp(this,0.7f)), P_LINE);
        tv.setBackground(bg);
        return tv;
    }
    private LinearLayout heroCard(int accent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(false); card.setElevation(0); card.setStateListAnimator(null);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(P_HERO);
        bg.setCornerRadius(Ui.dp(this, Ui.cornerDp(17)));
        bg.setStroke(Math.max(1, Ui.dp(this,0.7f)), P_LINE);
        card.setBackground(bg);
        card.setPadding(Ui.dp(this,27), Ui.dp(this,20), Ui.dp(this,27), Ui.dp(this,20));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        (paneArea == null ? transientArea : paneArea).addView(card, lp);
        return card;
    }
    private LinearLayout pvArea() { return paneArea == null ? transientArea : paneArea; }
    private void pvAdd(View v, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (pvArea().getChildCount() > 0) lp.topMargin = Ui.dp(this, topDp);
        pvArea().addView(v, lp);
    }
    /** 弹性空档：左右卡等高时把按钮/占比条/脚字顶到卡底，底边对齐。 */
    private View flexSpacer() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return v;
    }

    /** 存储/备份大按钮统一 50 高不裁字：内边距上下清零、整卡居中、字不带额外行高。 */
    private void fixBigButton(View btn) {
        if (btn == null) return;
        btn.setPadding(Ui.dp(this, PAD_DP), 0, Ui.dp(this, PAD_DP), 0);
        if (btn instanceof LinearLayout) {
            ((LinearLayout) btn).setGravity(Gravity.CENTER_VERTICAL);
        }
        java.util.List<TextView> texts = new ArrayList<>();
        java.util.List<android.content.res.ColorStateList> colors = new ArrayList<>();
        collectRowTexts(btn, texts, colors);
        for (TextView t : texts) {
            t.setIncludeFontPadding(false);
            t.setSingleLine(true);
        }
    }

    private void pvTitle(String title, String right, int rightColor) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = heroText(title, 22, Color.WHITE, true);
        row.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (right != null && !right.isEmpty())
            row.addView(heroText(right, 15, rightColor, true));
        pvAdd(row, 0);
    }
    private LinearLayout pvCard(int bg, int radius) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setFocusable(false); c.setElevation(0); c.setStateListAnimator(null);
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg); d.setCornerRadius(Ui.dp(this, Ui.cornerDp(radius)));
        d.setStroke(Math.max(1, Ui.dp(this, 0.7f)), P_LINE);
        c.setBackground(d);
        c.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 16),
                Ui.dp(this, PAD_DP), Ui.dp(this, 16));
        return c;
    }
    private android.graphics.drawable.StateListDrawable pvBtnBg(boolean primary) {
        GradientDrawable f = Ui.focusDrawable();
        f.setColor(Ui.focusColor());
        f.setCornerRadius(Ui.dp(this, Ui.cornerDp(12)));
        GradientDrawable n = new GradientDrawable();
        n.setColor(primary ? Color.WHITE : P_CHIP);
        n.setCornerRadius(Ui.dp(this, Ui.cornerDp(12)));
        if (!primary) n.setStroke(Math.max(1, Ui.dp(this, 0.7f)), P_LINE);
        android.graphics.drawable.StateListDrawable d =
                new android.graphics.drawable.StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, f);
        d.addState(new int[]{}, n);
        return d;
    }
    private TextView pvBtn(String label, boolean primary, Runnable action, String kind) {
        TextView b = new TextView(this);
        b.setText(label); b.setTextSize(Ui.sp(this, 16));
        b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER); b.setSingleLine(true);
        b.setIncludeFontPadding(false);
        b.setShadowLayer(0, 0, 0, 0);
        b.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_focused}, {}},
                new int[]{C_DARK,
                        primary ? C_DARK : Color.WHITE}));
        b.setBackground(pvBtnBg(primary));
        b.setFocusable(true); b.setElevation(0); b.setStateListAnimator(null);
        RowTag tag = new RowTag(null); tag.kind = kind; b.setTag(tag);
        if (action != null) b.setOnClickListener(v -> action.run());
        rightRows.add(b);
        return b;
    }
    private void pvBtnPair(String l1, Runnable a1, String l2, Runnable a2, String gid) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        TextView b1 = pvBtn(l1, true, a1, "h:" + gid + ":2:0");
        TextView b2 = pvBtn(l2, false, a2, "h:" + gid + ":2:1");
        row.addView(b1, new LinearLayout.LayoutParams(0, Ui.dp(this, BIG_BTN_DP), 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, Ui.dp(this, BIG_BTN_DP), 1f);
        lp.leftMargin = Ui.dp(this, 21);
        row.addView(b2, lp);
        pvAdd(row, 21);
    }
    private void pvNote(String text) {
        TextView t = heroText(text, 15, P_MUTED, false);
        pvAdd(t, 21);
    }
    private Row takeRow(List<Row> rows, String... titles) {
        for (String title : titles)
            for (int i = 0; i < rows.size(); i++)
                if (title.equals(rows.get(i).title.trim())) return rows.remove(i);
        return null;
    }
    private void pvFocusTexts(LinearLayout card) {
        java.util.List<TextView> texts = new ArrayList<>();
        java.util.List<android.content.res.ColorStateList> colors = new ArrayList<>();
        collectRowTexts(card, texts, colors);
        card.setOnFocusChangeListener((v, f) -> {
            for (int i = 0; i < texts.size(); i++) {
                if (f) texts.get(i).setTextColor(C_DARK);
                else if (colors.get(i) != null) texts.get(i).setTextColor(colors.get(i));
            }
        });
    }
    /** 预览滑杆/开关行：绑真实Row，左右键与确认键都直接生效。 */
    private LinearLayout pvControl(Row row, String label, boolean sliderStyle) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(true); card.setElevation(0); card.setStateListAnimator(null);
        card.setBackground(directRowBg());
        card.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 10),
                Ui.dp(this, PAD_DP), Ui.dp(this, 10));
        RowTag tag = new RowTag(row); card.setTag(tag);
        LinearLayout top = new LinearLayout(this);
        top.setDuplicateParentStateEnabled(true);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = rowText(label, 18, Color.WHITE, true);
        t.setSingleLine(true); t.setEllipsize(TextUtils.TruncateAt.END); t.setMinWidth(0);
        top.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (row.switchOn == null && row.click != null
                && ("开".equals(row.value.trim()) || "关".equals(row.value.trim()))) {
            row.switchOn = "开".equals(row.value.trim());
        }
        final TextView valTv;
        if (row.switchOn != null) {
            SettingsDetailViews.SwitchView sw =
                    new SettingsDetailViews.SwitchView(this, row.switchOn);
            tag.switchView = sw;
            if (row.click != null) {
                sw.setFocusable(true);
                RowTag swTag = new RowTag(row);
                swTag.kind = "switchCtl";
                swTag.owner = tag;
                sw.setTag(swTag);
                sw.setOnClickListener(v -> row.click.run());
                tag.directView = sw;
            }
            top.addView(sw, new LinearLayout.LayoutParams(Ui.dp(this, 58), Ui.dp(this, 34)));
            valTv = null;
        } else if (row.choices != null && !sliderStyle) {
            // 非滑杆单选（焦点样式等）：选项胶囊直接拿焦点，落上生效
            valTv = null;
            for (int i = 0; i < row.choices.length; i++) {
                TextView chip = new TextView(this);
                chip.setText(row.choices[i]);
                chip.setTextSize(Ui.sp(this, 15));
                chip.setGravity(Gravity.CENTER);
                chip.setSingleLine(true);
                chip.setShadowLayer(0, 0, 0, 0);
                chip.setFocusable(true);
                chip.setElevation(0);
                chip.setStateListAnimator(null);
                chip.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), 0);
                chip.setMinWidth(Ui.dp(this, 96));
                RowTag chipTag = new RowTag(row);
                chipTag.kind = "chip";
                chipTag.chipIdx = i;
                chipTag.owner = tag;
                chip.setTag(chipTag);
                final int chipI = i;
                chip.setOnClickListener(v -> { applyChoice(tag, chipI); v.requestFocus(); });
                LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(this, 43));
                chipLp.leftMargin = Ui.dp(this, 11);
                top.addView(chip, chipLp);
                tag.chipViews.add(chip);
            }
            refreshChips(tag);
        } else {
            String shown = row.choices != null && row.choiceIdx >= 0
                    && row.choiceIdx < row.choices.length
                    ? row.choices[row.choiceIdx] : row.value.replace(" ›", "");
            valTv = rowText(shown, 16, P_MUTED, false);
            valTv.setSingleLine(true);
            top.addView(valTv);
            tag.valueTv = valTv;
        }
        card.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (sliderStyle && row.switchOn == null) {
            // 粉轨白钮：choices按档位比例，slider按数值比例
            float frac;
            if (row.choices != null && row.choices.length > 1)
                frac = (float) row.choiceIdx / (row.choices.length - 1);
            else if (row.sliderPick != null && row.sliderMax > row.sliderMin)
                frac = (float) (row.sliderVal - row.sliderMin) / (row.sliderMax - row.sliderMin);
            else frac = 0.5f;
            SettingsDetailViews.ShareBarView bar = new SettingsDetailViews.ShareBarView(
                    this, Math.max(0.02f, frac), ACC, 5);
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 5));
            blp.topMargin = Ui.dp(this, 14); blp.bottomMargin = 0;
            card.addView(bar, blp);
            tag.shareView = bar;
        }
        if (row.choices != null && row.choicePick != null) {
            card.setOnClickListener(v -> {
                int next = (row.choiceIdx + 1) % row.choices.length;
                row.choiceIdx = next; row.choicePick.accept(next);
                if (valTv != null) valTv.setText(row.choices[next]);
                if (tag.shareView != null && row.choices.length > 1)
                    tag.shareView.setShare(Math.max(0.02f,
                            (float) next / (row.choices.length - 1)));
                markChangedKeepCurrent();
            });
        } else if (row.click != null) {
            card.setOnClickListener(v -> row.click.run());
        }
        // 焦点只描边/落控件，整行文字保持浅色，不随焦点变深
        java.util.List<TextView> pvTexts = new ArrayList<>();
        java.util.List<android.content.res.ColorStateList> pvColors = new ArrayList<>();
        collectRowTexts(card, pvTexts, pvColors);
        for (int i = 0; i < pvTexts.size(); i++) {
            if (pvColors.get(i) != null) pvTexts.get(i).setTextColor(
                    pvColors.get(i).getColorForState(new int[0], Color.WHITE));
            pvTexts.get(i).setDuplicateParentStateEnabled(false);
        }
        registerRight(card, tag, new ArrayList<>());
        return card;
    }
    private void pvControlIn(LinearLayout parent, Row row, String label,
                             boolean slider, int topDp) {
        if (row == null) return;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, topDp);
        parent.addView(pvControl(row, label, slider), lp);
    }
    private LinearLayout pvActionCard(String title, String sub, String glyph,
                                      Runnable action, String kind) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setFocusable(true); c.setElevation(0); c.setStateListAnimator(null);
        c.setBackground(cardBg(89, 16));
        c.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 18),
                Ui.dp(this, PAD_DP), Ui.dp(this, 16));
        RowTag tag = new RowTag(null); tag.kind = kind; c.setTag(tag);
        LinearLayout top = new LinearLayout(this);
        top.setDuplicateParentStateEnabled(true);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView icon = heroText(glyph, 17, P_TEXT2, true);
        icon.setGravity(Gravity.CENTER);
        GradientDrawable ib = new GradientDrawable();
        ib.setColor(P_CHIP); ib.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
        ib.setStroke(Math.max(1, Ui.dp(this, 0.7f)), 0xFF3E414C);
        icon.setBackground(ib);
        top.addView(icon, new LinearLayout.LayoutParams(Ui.dp(this, 40), Ui.dp(this, 40)));
        TextView s = rowText(sub, 14, P_MUTED, false);
        tag.subTv = s;
        s.setSingleLine(true); s.setEllipsize(TextUtils.TruncateAt.END); s.setMinWidth(0);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.leftMargin = Ui.dp(this, 16);
        top.addView(s, slp);
        top.addView(rowText("›", 22, P_FAINT, false));
        c.addView(top, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView t = rowText(title, 18, Color.WHITE, true);
        t.setSingleLine(true);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = Ui.dp(this, 16);
        c.addView(t, tlp);
        if (action != null) c.setOnClickListener(v -> action.run());
        pvFocusTexts(c);
        rightRows.add(c);
        return c;
    }
    private void pvActionGrid(String gid, String[] titles, String[] subs,
                              String[] glyphs, Runnable[] actions) {
        for (int start = 0; start < 4; start += 2) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int i = start; i < start + 2; i++) {
                LinearLayout c = pvActionCard(titles[i], subs[i], glyphs[i], actions[i],
                        "h:" + gid + ":2:" + (i % 2));
                // 高度跟着字走，不写死：写死 133 时大字下半被裁（真机四卡）；
                // 行内拉满等高，两卡底边对齐
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (i > start) lp.leftMargin = Ui.dp(this, 16);
                row.addView(c, lp);
            }
            pvAdd(row, start == 0 ? 21 : 16);
        }
    }
    // ---- 主题两卡的真实布局缩略样（色块线条，位置比例照 DetailActivity）----
    private View mockBar(int hDp, int color) {
        View v = new View(this);
        v.setBackground(solidBg(color, 3, 0));
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, hDp)));
        return v;
    }
    private LinearLayout mockPills(String[] labels, int hDp) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int j = 0; j < labels.length; j++) {
            TextView p = heroText(labels[j], 8.5f, 0xFFD8DAE2, false);
            p.setGravity(Gravity.CENTER);
            p.setSingleLine(true);
            p.setBackground(solidBg(P_CHIP, 999, 0));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, Ui.dp(this, hDp), 1f);
            if (j > 0) lp.leftMargin = Ui.dp(this, 5);
            row.addView(p, lp);
        }
        return row;
    }
    private TextView mockWin() {
        TextView w = heroText("▶", 15, Color.WHITE, true);
        w.setGravity(Gravity.CENTER);
        w.setBackground(solidBg(P_HERO, 8, 0));
        return w;
    }
    private LinearLayout detailMock(boolean cinema) {
        LinearLayout mock = new LinearLayout(this);
        mock.setBackground(solidBg(P_CARD, 12, 0));
        mock.setPadding(Ui.dp(this, 12), Ui.dp(this, 10),
                Ui.dp(this, 12), Ui.dp(this, 10));
        if (cinema) {
            mock.setOrientation(LinearLayout.VERTICAL);
            mock.addView(mockPills(new String[]{"简介", "剧情", "剧评", "追更"}, 15));
            LinearLayout top = new LinearLayout(this);
            top.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams topLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 74));
            topLp.topMargin = Ui.dp(this, 8);
            mock.addView(top, topLp);
            // 上左大播放窗（真实宽约占 59%）
            top.addView(mockWin(), new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1.45f));
            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            infoLp.leftMargin = Ui.dp(this, 10);
            top.addView(info, infoLp);
            info.addView(heroText("标题", 14, Color.WHITE, true));
            TextView meta = heroText("年份 · 类型 · 评分", 9, P_MUTED, false);
            meta.setSingleLine(true);
            info.addView(meta);
            View d1 = mockBar(5, P_LINE);
            LinearLayout.LayoutParams d1Lp = (LinearLayout.LayoutParams) d1.getLayoutParams();
            d1Lp.topMargin = Ui.dp(this, 6); info.addView(d1, d1Lp);
            View d2 = mockBar(5, P_LINE);
            LinearLayout.LayoutParams d2Lp = (LinearLayout.LayoutParams) d2.getLayoutParams();
            d2Lp.topMargin = Ui.dp(this, 4); d2Lp.rightMargin = Ui.dp(this, 22);
            info.addView(d2, d2Lp);
            LinearLayout acts = mockPills(
                    new String[]{"播放中", "收藏", "弹幕", "经典版"}, 16);
            LinearLayout.LayoutParams actsLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 16));
            actsLp.topMargin = Ui.dp(this, 8);
            info.addView(acts, actsLp);
            // 下整块选集剧照卡排
            LinearLayout eps = new LinearLayout(this);
            eps.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams epsLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 34));
            epsLp.topMargin = Ui.dp(this, 8);
            mock.addView(eps, epsLp);
            for (int j = 0; j < 4; j++) {
                TextView ep = heroText("第" + (j + 1) + "集", 8.5f, 0xFFD8DAE2, false);
                ep.setGravity(Gravity.BOTTOM | Gravity.START);
                ep.setPadding(Ui.dp(this, 5), 0, 0, Ui.dp(this, 3));
                ep.setBackground(solidBg(P_HERO, 6, 0));
                LinearLayout.LayoutParams epLp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (j > 0) epLp.leftMargin = Ui.dp(this, 6);
                eps.addView(ep, epLp);
            }
        } else {
            mock.setOrientation(LinearLayout.HORIZONTAL);
            // 左栏（真实约 48%）：上小窗、下海报+片名
            LinearLayout left = new LinearLayout(this);
            left.setOrientation(LinearLayout.VERTICAL);
            mock.addView(left, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 0.92f));
            left.addView(mockWin(), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 62)));
            LinearLayout leftInfo = new LinearLayout(this);
            leftInfo.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams liLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
            liLp.topMargin = Ui.dp(this, 8);
            left.addView(leftInfo, liLp);
            View poster = new View(this);
            poster.setBackground(solidBg(0xFF5A4632, 5, 0));
            leftInfo.addView(poster, new LinearLayout.LayoutParams(
                    Ui.dp(this, 30), ViewGroup.LayoutParams.MATCH_PARENT));
            LinearLayout lt = new LinearLayout(this);
            lt.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams ltLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            ltLp.leftMargin = Ui.dp(this, 7);
            leftInfo.addView(lt, ltLp);
            lt.addView(heroText("标题", 12, Color.WHITE, true));
            lt.addView(heroText("正在播放", 8.5f, 0xFF35C4DC, false));
            View lb = mockBar(4, P_LINE);
            LinearLayout.LayoutParams lbLp = (LinearLayout.LayoutParams) lb.getLayoutParams();
            lbLp.topMargin = Ui.dp(this, 5); lt.addView(lb, lbLp);
            // 右栏：页签行、信息卡、操作行、选集网格
            LinearLayout right = new LinearLayout(this);
            right.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1.08f);
            rLp.leftMargin = Ui.dp(this, 10);
            mock.addView(right, rLp);
            right.addView(mockPills(new String[]{"简介", "剧情", "剧评"}, 15));
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(solidBg(P_HERO, 8, 0));
            card.setPadding(Ui.dp(this, 8), Ui.dp(this, 6),
                    Ui.dp(this, 8), Ui.dp(this, 6));
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 44));
            cardLp.topMargin = Ui.dp(this, 7);
            right.addView(card, cardLp);
            card.addView(heroText("标题 · 评分", 10.5f, Color.WHITE, true));
            card.addView(heroText("主演 · 简介", 8.5f, P_MUTED, false));
            LinearLayout acts = mockPills(
                    new String[]{"播放中", "收藏", "剧场版"}, 16);
            LinearLayout.LayoutParams actsLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 16));
            actsLp.topMargin = Ui.dp(this, 7);
            right.addView(acts, actsLp);
            for (int r = 0; r < 2; r++) {
                LinearLayout grid = new LinearLayout(this);
                grid.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 19));
                gLp.topMargin = Ui.dp(this, 6);
                right.addView(grid, gLp);
                for (int j = 0; j < 4; j++) {
                    TextView ep = heroText(String.valueOf(r * 4 + j + 1),
                            8.5f, 0xFFD8DAE2, false);
                    ep.setGravity(Gravity.CENTER);
                    ep.setBackground(solidBg(P_CHIP, 5, 0));
                    LinearLayout.LayoutParams epLp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    if (j > 0) epLp.leftMargin = Ui.dp(this, 5);
                    grid.addView(ep, epLp);
                }
            }
        }
        return mock;
    }
    private void pvPane(String name, List<Row> rows) {
        try {
        switch (name) {
            case "接口配置": {
                List<String> lines = apiLines();
                String cur = Prefs.str(HawkConfig.API_URL, "");
                String curName = currentApiName(lines, cur);
                LinearLayout card = pvCard(P_HERO, 19);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setPadding(Ui.dp(this, 32), Ui.dp(this, 20),
                        Ui.dp(this, 32), Ui.dp(this, 20));
                TextView icon = heroText("链", 20, ACC, true);
                icon.setGravity(Gravity.CENTER);
                GradientDrawable ib = new GradientDrawable();
                ib.setColor(Ui.heroColor()); ib.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
                ib.setStroke(Ui.dp(this, 1), ACC);
                icon.setBackground(ib);
                card.addView(icon, new LinearLayout.LayoutParams(
                        Ui.dp(this, 54), Ui.dp(this, 54)));
                LinearLayout texts = new LinearLayout(this);
                texts.setOrientation(LinearLayout.VERTICAL);
                LinearLayout.LayoutParams txLp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                txLp.leftMargin = Ui.dp(this, 28);
                texts.addView(heroText("当前接口", 16, P_MUTED, true));
                TextView big = heroText(cur.isEmpty() ? "未连接"
                        : (!curName.isEmpty()
                                ? ApiLinkCrypto.maskForDisplay(curName) : "已连接"),
                        29, Color.WHITE, true);
                big.setSingleLine(true); big.setEllipsize(TextUtils.TruncateAt.END);
                texts.addView(big);
                // 状态跟测速结果连：没测过不许写正常，测速不通写不通（Koh 真机照片）
                apiHeroSubTv = heroText(apiStateSub(cur), 15, P_MUTED, false);
                texts.addView(apiHeroSubTv);
                card.addView(texts, txLp);
                LinearLayout st = new LinearLayout(this);
                st.setOrientation(LinearLayout.VERTICAL);
                st.setGravity(Gravity.END);
                apiHeroStateTv = heroText(apiStateLabel(cur), 16,
                        apiStateColor(cur), true);
                apiHeroForUrl = cur;
                st.addView(apiHeroStateTv);
                st.addView(heroText("选好直接生效", 14, P_MUTED, false));
                card.addView(st);
                pvAdd(card, 0);
                Row add = takeRow(rows, "＋ 添加接口");
                final TextView[] speedSub = new TextView[1];
                int gridStart = rightRows.size();
                pvActionGrid("apiAct",
                        new String[]{"添加接口", "强制刷新接口", "接口测速", "删除接口"},
                        new String[]{"输入地址添加新的接口", "绕缓存重新加载站源与分类",
                                "测当前接口通不通", "删掉当前接口"},
                        new String[]{"＋", "↻", "速", "删"},
                        new Runnable[]{add == null ? null : add.click,
                                () -> { Hawk.put("ysc_force_refresh_pending", true);
                                        markChanged(); buildRight("接口配置");
                                        setStatus("已标记强制刷新，返回首页立即绕缓存重新加载接口。"); },
                                () -> speedTestCurrentApi(speedSub[0]),
                                this::deleteCurrentApi});
                if (rightRows.size() > gridStart + 2) {
                    RowTag speedTag = rowTag(rightRows.get(gridStart + 2));
                    if (speedTag != null) speedSub[0] = speedTag.subTv;
                }
                LinearLayout note = pvCard(P_CARD, 16);
                note.setPadding(Ui.dp(this, 27), Ui.dp(this, 16),
                        Ui.dp(this, 27), Ui.dp(this, 16));
                note.addView(heroText("●  换接口不用退回首页，选好直接生效",
                        16, P_TEXT2, false));
                pvAdd(note, 21);
                break; }
            case "直播配置": {
                int n = liveConfigs().length();
                String cur = Prefs.str("mobile_live_current", "");
                LinearLayout top = new LinearLayout(this);
                top.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout win = pvCard(P_HERO, 17);
                win.setGravity(Gravity.CENTER);
                win.addView(heroText("▶", 34, Color.WHITE, true));
                TextView wt = heroText(cur.isEmpty() ? "接口自带直播" : "自定义直播源",
                        17, Color.WHITE, true);
                win.addView(wt);
                win.addView(heroText((n + 1) + " 个直播源 · 点下方行切换",
                        13.5f, 0xFFBFE3F2, false));
                top.addView(win, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, 1.35f));
                LinearLayout info = pvCard(P_CARD, 17);
                info.addView(heroText("当前直播源", 15, P_MUTED, true));
                info.addView(heroText(cur.isEmpty() ? "接口自带" : "已添加",
                        24, Color.WHITE, true));
                info.addView(heroText("频道与节目单在直播页加载", 14, P_MUTED, false));
                Row add = takeRow(rows, "＋ 添加直播源");
                info.addView(flexSpacer()); // 按钮贴卡底，与左卡底边齐
                TextView b1 = pvBtn("刷新直播源", true, () -> {
                    markChanged(); buildRight("直播配置");
                    setStatus("直播源已重新加载，返回直播页生效。");
                }, "h:liveAct:1:0");
                LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 50));
                b1Lp.topMargin = Ui.dp(this, 18);
                info.addView(b1, b1Lp);
                TextView b2 = pvBtn("添加直播源", false,
                        add == null ? null : add.click, "h:liveAct:1:0");
                LinearLayout.LayoutParams b2Lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 50));
                b2Lp.topMargin = Ui.dp(this, 13);
                info.addView(b2, b2Lp);
                LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                infoLp.leftMargin = Ui.dp(this, 21);
                top.addView(info, infoLp);
                pvAdd(top, 0);
                pvTitle("节目单", "在直播页看", P_MUTED);
                pvNote("节目单地址在下方改，频道列表在直播页。");
                Row epg = takeRow(rows, "节目单地址（EPG）");
                pvBtnPair("节目单地址", epg == null ? null : epg.click,
                        "删除直播源", () -> setStatus("在下方直播源行右侧编辑/删除。"),
                        "liveBtn");
                break; }
            case "播放设置": {
                pvTitle("播放控制台", "", ACC);
                LinearLayout c1 = pvCard(P_CARD, 17);
                pvControlIn(c1, takeRow(rows, "默认倍速"), "默认倍速", true, 0);
                pvControlIn(c1, takeRow(rows, "缓冲策略"), "缓冲策略", true, 8);
                pvControlIn(c1, takeRow(rows, "预缓存量"), "预缓存量", true, 8);
                pvAdd(c1, 21);
                LinearLayout c2 = pvCard(P_CARD, 17);
                pvControlIn(c2, takeRow(rows, "自动播放下一集"), "自动下一集", false, 0);
                pvControlIn(c2, takeRow(rows, "记忆播放进度"), "记住播放进度", false, 8);
                pvControlIn(c2, takeRow(rows, "自动跳片头片尾"), "自动跳片头片尾", false, 8);
                pvAdd(c2, 21);
                pvNote("改完下次播放直接生效");
                break; }
            case "弹幕外观": {
                LinearLayout stage = pvCard(0xFF0B0B0E, 17);
                // 预览卡缩小（Koh 10:07：太大了）：内边距/示例字/行距都收一截
                stage.setPadding(Ui.dp(this, 20), Ui.dp(this, 10),
                        Ui.dp(this, 20), Ui.dp(this, 10));
                String[] samples = {"前方高能", "名场面来了", "这集太好看了", "哈哈哈哈"};
                int[] cols = {Color.WHITE, Color.WHITE, ACC, 0xFF78B4F5};
                com.github.tvbox.osc.player.danmu.DanmuStyle style =
                        com.github.tvbox.osc.player.danmu.DanmuStyle.current();
                for (int i = 0; i < samples.length; i++) {
                    TextView tv = heroText(samples[i], 14.5f, cols[i], style.bold);
                    if (style.typeface() != null) tv.setTypeface(style.typeface());
                    tv.setGravity(i % 2 == 0 ? Gravity.START : Gravity.END);
                    LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    if (i > 0) slp.topMargin = Ui.dp(this, 3);
                    stage.addView(tv, slp);
                }
                Row on = takeRow(rows, "弹幕默认开关");
                if (on != null) {
                    LinearLayout ctl = pvControl(on, "弹幕效果预览", false);
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    clp.topMargin = Ui.dp(this, 7);
                    stage.addView(ctl, clp);
                }
                pvAdd(stage, 0); // 预览卡最上边，LogVar 紧跟卡下边（Koh 10:05 定）
                if (pendingLogvarRows != null) {
                    for (Row r : pendingLogvarRows) {
                        r.sec("弹幕服务").icon("L", 0xFF3B82F6);
                        addRow(r);
                    }
                    endGroup();
                    pendingLogvarRows = null;
                }
                LinearLayout c = pvCard(P_CARD, 17);
                pvControlIn(c, takeRow(rows, "字号"), "字号", true, 0);
                pvControlIn(c, takeRow(rows, "滚动速度"), "速度", true, 8);
                pvControlIn(c, takeRow(rows, "不透明度"), "不透明度", true, 8);
                pvAdd(c, 21);
                pvNote("关了就一直关，点开才开");
                break; }
            case "主题与外观": {
                boolean cinema = Prefs.bool("detail_layout_cinema", true);
                Row styleRow = takeRow(rows, "详情样式");
                LinearLayout pair = new LinearLayout(this);
                pair.setOrientation(LinearLayout.HORIZONTAL);
                String[] names = {"剧场版", "经典版"};
                String[] subs = {"大窗 + 选集剧照卡", "原来的详情样子"};
                for (int i = 0; i < 2; i++) {
                    final int idx = i;
                    boolean curStyle = (i == 0) == cinema;
                    LinearLayout tile = new LinearLayout(this);
                    tile.setOrientation(LinearLayout.VERTICAL);
                    tile.setFocusable(true); tile.setElevation(0);
                    tile.setStateListAnimator(null);
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(P_CARD); bg.setCornerRadius(Ui.dp(this, Ui.cornerDp(17)));
                    bg.setStroke(Ui.dp(this, curStyle ? 2 : 1),
                            curStyle ? ACC : P_LINE);
                    GradientDrawable fg = Ui.focusDrawable();
                    fg.setColor(0xFF22242E); fg.setCornerRadius(Ui.dp(this, Ui.cornerDp(17)));
                    fg.setStroke(Ui.dp(this, 2), Ui.focusColor());
                    android.graphics.drawable.StateListDrawable sd =
                            new android.graphics.drawable.StateListDrawable();
                    sd.addState(new int[]{android.R.attr.state_focused}, fg);
                    sd.addState(new int[]{}, bg);
                    tile.setBackground(sd);
                    tile.setPadding(Ui.dp(this, 20), Ui.dp(this, 18),
                            Ui.dp(this, 20), Ui.dp(this, 16));
                    RowTag tag = new RowTag(null);
                    tag.kind = "h:detailStyle:2:" + i; tile.setTag(tag);
                    // 卡里画各自真实详情布局的缩小样（Koh 10:07：不要同款假图）：
                    // 剧场版=页签整行在上、上左大窗右标题简介操作行、下整块选集剧照卡；
                    // 经典版=左栏上小窗下海报片名、右栏页签信息卡选集网格。
                    tile.addView(detailMock(i == 0), new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 158)));
                    tile.addView(flexSpacer()); // 脚字贴卡底，两卡底边齐
                    LinearLayout foot = new LinearLayout(this);
                    foot.setDuplicateParentStateEnabled(true);
                    foot.setOrientation(LinearLayout.HORIZONTAL);
                    foot.setGravity(Gravity.CENTER_VERTICAL);
                    LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    fLp.topMargin = Ui.dp(this, 12);
                    // 脚字用固定色不用 rowText：rowText 焦点态是深字（给白底行），
                    // 这卡焦点底是深色，深字压深底看不清（真机剧场版脚字发暗）
                    foot.addView(heroText(names[i], 19, Color.WHITE, true),
                            new LinearLayout.LayoutParams(0,
                                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                    foot.addView(heroText(curStyle ? "使用中" : subs[i], 13,
                            curStyle ? ACC : 0xFFB9BDC9, curStyle));
                    tile.addView(foot, fLp);
                    tile.setOnClickListener(v -> {
                        if (styleRow != null && styleRow.choicePick != null) {
                            styleRow.choiceIdx = idx;
                            styleRow.choicePick.accept(idx);
                        }
                        int keep = rightRows.indexOf(v);
                        buildRight("主题与外观");
                        if (keep >= 0 && keep < rightRows.size()) {
                            rightRows.get(keep).requestFocus();
                            scrollRightTo(rightRows.get(keep));
                        }
                    });
                    rightRows.add(tile);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                    if (i > 0) lp.leftMargin = Ui.dp(this, 16);
                    pair.addView(tile, lp);
                }
                pvAdd(pair, 0);
                LinearLayout c3 = pvCard(P_CARD, 17);
                pvControlIn(c3, takeRow(rows, "播放背景"), "播放背景", false, 0);
                pvControlIn(c3, takeRow(rows, "首页时钟"), "首页时钟", false, 8);
                pvControlIn(c3, takeRow(rows, "焦点样式"), "焦点样式", false, 8);
                pvAdd(c3, 21);
                break; }
            case "追剧推荐": {
                Row enable = takeRow(rows, "启用剧集推荐");
                pvTitle("为你推荐", enable != null && Boolean.TRUE.equals(enable.switchOn)
                        ? "已开启" : "已关闭", ACC);
                String bound = Prefs.str("recommendBoundSourceName", "");
                LinearLayout c = pvCard(P_CARD, 17);
                c.addView(heroText(bound.isEmpty() ? "未绑定站源" : bound,
                        20, Color.WHITE, true));
                c.addView(heroText("豆瓣榜单与更新日历，点条目找源播放",
                        14, P_MUTED, false));
                if (enable != null) {
                    LinearLayout ctl = pvControl(enable, "启用剧集推荐", false);
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    clp.topMargin = Ui.dp(this, 14);
                    c.addView(ctl, clp);
                }
                pvAdd(c, 21);
                pvBtnPair("换一批", () -> setStatus("推荐在首页货架刷新。"),
                        "不感兴趣", () -> setStatus("在首页推荐长按可减少这类。"),
                        "recBtn");
                pvNote("推荐只在本机算，不上传");
                break; }
            case "追更与剧评": {
                JSONObject tk = traktTokens();
                boolean conn = tk != null && !tk.optString("access").isEmpty();
                LinearLayout top = new LinearLayout(this);
                top.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout big = pvCard(P_HERO, 19);
                TextView pill = heroText("今晚更新", 15, C_DARK, true);
                pill.setGravity(Gravity.CENTER);
                pill.setPadding(Ui.dp(this, 18), Ui.dp(this, 7),
                        Ui.dp(this, 18), Ui.dp(this, 7));
                GradientDrawable pb = new GradientDrawable();
                pb.setColor(ACC); pb.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
                pill.setBackground(pb);
                big.addView(pill, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
                big.addView(flexSpacer()); // 大字与按钮贴卡底
                big.addView(heroText(conn ? "追更同步中" : "还没连接",
                        30, Color.WHITE, true));
                big.addView(heroText(conn ? "看到哪一集以 Trakt 为准"
                        : "连接后跨设备同步追更", 16, P_TEXT2, false));
                TextView go = pvBtn(conn ? "接着看" : "连接 Trakt", true,
                        () -> setStatus(conn ? "在首页追更货架接着看。"
                                : "在下方用设备码连接。"), "h:traktGo:1:0");
                LinearLayout.LayoutParams goLp = new LinearLayout.LayoutParams(
                        Ui.dp(this, 205), Ui.dp(this, 50));
                goLp.topMargin = Ui.dp(this, 16);
                big.addView(go, goLp);
                top.addView(big, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, 1.3f));
                LinearLayout queue = new LinearLayout(this);
                queue.setOrientation(LinearLayout.VERTICAL);
                queue.addView(heroText("排着队等你", 20, Color.WHITE, true));
                queue.addView(flexSpacer()); // 队列贴底，与左卡底边齐
                String[][] q = {{"Trakt 连接", conn ? "已连接" : "未连接"},
                        {"待看计数", "连接后同步"}, {"剧评", "详情里看豆瓣短评"},
                        {"追更提醒", "有新集进首页提示"}};
                int[] qc = {0xFF78B4F5, P_GREEN, 0xFFF5BE5A, ACC};
                for (int i = 0; i < q.length; i++) {
                    LinearLayout item = pvCard(P_CARD, 13);
                    item.setOrientation(LinearLayout.HORIZONTAL);
                    item.setGravity(Gravity.CENTER_VERTICAL);
                    item.setPadding(Ui.dp(this, 20), Ui.dp(this, 14),
                            Ui.dp(this, 20), Ui.dp(this, 14));
                    View dot = new View(this);
                    dot.setBackground(solidBg(qc[i], 999, 0));
                    item.addView(dot, new LinearLayout.LayoutParams(
                            Ui.dp(this, 16), Ui.dp(this, 16)));
                    LinearLayout tx = new LinearLayout(this);
                    tx.setOrientation(LinearLayout.VERTICAL);
                    LinearLayout.LayoutParams txLp = new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    txLp.leftMargin = Ui.dp(this, 16);
                    tx.addView(heroText(q[i][0], 17, Color.WHITE, true));
                    tx.addView(heroText(q[i][1], 13, P_MUTED, false));
                    item.addView(tx, txLp);
                    LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    iLp.topMargin = Ui.dp(this, i == 0 ? 14 : 13);
                    queue.addView(item, iLp);
                }
                LinearLayout.LayoutParams qLp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                qLp.leftMargin = Ui.dp(this, 32);
                top.addView(queue, qLp);
                pvAdd(top, 0);
                pvBtnPair("看看剧评", () -> setStatus("在详情页剧评页签看。"),
                        "全部追的剧", () -> setStatus("在首页追更货架看全部。"),
                        "traktBtn");
                break; }
            case "备份与同步": {
                long last = Prefs.longVal("backup_last_local_export_at", 0);
                boolean has = backupFile().exists() || legacyBackupFile().exists();
                LinearLayout top = new LinearLayout(this);
                top.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout left = new LinearLayout(this);
                left.setOrientation(LinearLayout.VERTICAL);
                left.setGravity(Gravity.CENTER_HORIZONTAL);
                left.addView(new VaultDialView(has),
                        new LinearLayout.LayoutParams(Ui.dp(this, 248), Ui.dp(this, 248)));
                left.addView(flexSpacer()); // 状态字贴底，与右列按钮底边齐
                TextView st = heroText(last > 0 ? "已备份 · "
                        + new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)
                                .format(new Date(last))
                        : has ? "有本机备份" : "还没备份", 17, Color.WHITE, true);
                st.setGravity(Gravity.CENTER);
                left.addView(st);
                TextView st2 = heroText(Prefs.bool("webdav_auto_backup_enabled", false)
                        ? "自动备份已开" : "自动备份未开", 14, P_MUTED, false);
                st2.setGravity(Gravity.CENTER);
                left.addView(st2);
                top.addView(left, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, 1.15f));
                LinearLayout right = new LinearLayout(this);
                right.setOrientation(LinearLayout.VERTICAL);
                right.addView(heroText("存好了这些", 20, Color.WHITE, true));
                String[][] items = {{"收藏", "全部收藏"}, {"播放历史", "观看记录"},
                        {"接口与站源", "当前这一套"}, {"全部设置", "播放 · 弹幕 · 外观"}};
                int[] ic = {ACC, 0xFF78B4F5, P_GREEN, 0xFFF5BE5A};
                for (int i = 0; i < items.length; i++) {
                    LinearLayout item = pvCard(P_CARD, 13);
                    item.setOrientation(LinearLayout.HORIZONTAL);
                    item.setGravity(Gravity.CENTER_VERTICAL);
                    item.setPadding(Ui.dp(this, 18), Ui.dp(this, 13),
                            Ui.dp(this, 18), Ui.dp(this, 13));
                    View dot = new View(this);
                    dot.setBackground(solidBg(ic[i], 999, 0));
                    item.addView(dot, new LinearLayout.LayoutParams(
                            Ui.dp(this, 16), Ui.dp(this, 16)));
                    TextView t = heroText(items[i][0], 17, Color.WHITE, true);
                    LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    tLp.leftMargin = Ui.dp(this, 16);
                    item.addView(t, tLp);
                    item.addView(heroText(items[i][1], 14, P_MUTED, false));
                    LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    iLp.topMargin = Ui.dp(this, i == 0 ? 16 : 13);
                    right.addView(item, iLp);
                }
                right.addView(flexSpacer()); // 按钮贴底
                Row backup = null;
                for (Row r : rows) if ("备份到本机文件".equals(cleanTitle(r.title))) backup = r;
                TextView b1 = pvBtn("现在备份一份", true,
                        backup == null ? null : backup.click, "h:backupBtn:1:0");
                LinearLayout.LayoutParams b1Lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 50));
                b1Lp.topMargin = Ui.dp(this, 21);
                right.addView(b1, b1Lp);
                TextView b2 = pvBtn("导出备份", false,
                        backup == null ? null : backup.click, "h:backupBtn:1:0");
                LinearLayout.LayoutParams b2Lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 50));
                b2Lp.topMargin = Ui.dp(this, 16);
                right.addView(b2, b2Lp);
                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                rLp.leftMargin = Ui.dp(this, 32);
                top.addView(right, rLp);
                pvAdd(top, 0);
                break; }
        }
        } catch (Throwable e) {
            setStatus("这一页概览没打开，下面的设置照常可用。");
        }
    }
    /** 表单：输入框 + 按钮行，焦点封顶，返回回右栏列表。 */
    /** Node 项目：照手机端导入关联原目录（不复制），也可手填路径启动；
     *  四个项目各用各的端口，互不影响。 */
    private void showNodeProjectForm(int slot) {
        formBackOverride = null;
        int defPort = YscNodeProject.defaultPort(slot);
        // 项目 1 兼容旧单项目存的路径/端口，其余槽位各存各的。
        String path = Prefs.str("ysc_node_project" + (slot + 1) + "_path",
                slot == 0 ? Prefs.str("ysc_node_project_path", "") : "");
        String port = Prefs.str("ysc_node_project" + (slot + 1) + "_port",
                slot == 0 ? Prefs.str("ysc_node_project_port", String.valueOf(defPort))
                        : String.valueOf(defPort));
        YscNodeProject.Options nodeOpts = YscNodeProject.options(slot);
        String[] nodeOptLabels = {"服务模式", "异常后自动重启", "启动前自动安装依赖",
                "开软件自启", "npm 兼容模式"};
        String[] nodeOptDescs = {"等待项目开始监听；关闭后可运行 build、test 等命令",
                "仅针对异常退出；手动停止不会自动重启",
                "缺少依赖时先运行 npm，装完自动启动",
                "打开应用后自动启动这个项目，适合常驻服务",
                "跳过全部生命周期脚本，包括 postinstall"};
        showForm(new String[]{"Node 项目 " + (slot + 1) + " 目录或入口文件 /storage/emulated/0/…",
                        "端口（四个项目各用各的，默认 " + defPort + "）"},
                new String[]{path, port},
                new String[]{"启动项目", "导入项目", "安装依赖", "停止项目", "日志", "取消"},
                nodeOptLabels, nodeOptDescs,
                new boolean[]{nodeOpts.serviceMode, nodeOpts.autoRestart,
                        nodeOpts.autoInstall, nodeOpts.autoStart,
                        nodeOpts.ignoreScripts},
                (idx, val) -> {
                    YscNodeProject.setOption(slot, idx, val);
                    setStatus("Node 项目 " + (slot + 1) + " " + nodeOptLabels[idx]
                            + (val ? "已开启" : "已关闭")
                            + (idx == 3 ? "，下次打开软件生效。"
                                    : "，下次启动生效。"));
                }, r -> {
                    String p = r.length > 1 ? r[1].trim() : "";
                    int pt;
                    try { pt = Integer.parseInt(r.length > 2 ? r[2].trim() : String.valueOf(defPort)); }
                    catch (Throwable e) { pt = defPort; }
                    if (pt < 1 || pt > 65535) pt = defPort;
                    if ("3".equals(r[0])) {
                        YscNodeProject.stop(slot, msg -> { main.post(() -> {
                            backToRightList(); setStatus(msg);
                        }); return kotlin.Unit.INSTANCE; });
                        return;
                    }
                    if ("4".equals(r[0])) { showNodeProjectLog(slot); return; }
                    if (!"0".equals(r[0]) && !"1".equals(r[0]) && !"2".equals(r[0])) {
                        backToRightList(); return;
                    }
                    // 先存当前填写，授权/选目录回来不丢。
                    Hawk.put("ysc_node_project" + (slot + 1) + "_path", p);
                    Hawk.put("ysc_node_project" + (slot + 1) + "_port", String.valueOf(pt));
                    if (slot == 0) {
                        Hawk.put("ysc_node_project_path", p);
                        Hawk.put("ysc_node_project_port", String.valueOf(pt));
                    }
                    if (!hasStorageAccess()) {
                        // 照手机端：先授权文件访问，Node 才能直读原目录；
                        // 导入授权回来自动续选目录，启动/安装回来再点一次。
                        if ("1".equals(r[0])) {
                            pendingNodeImportSlot = slot;
                            pendingNodeImportPort = pt;
                        }
                        setStatus("先开启文件访问权限，Node 才能直接读取项目目录；"
                                + "开启后返回本页" + ("1".equals(r[0]) ? "自动继续导入。" : "再点一次。"));
                        requestStorageAccess();
                        return;
                    }
                    if ("1".equals(r[0])) { launchNodeImport(slot, pt); return; }
                    backToRightList();
                    if ("2".equals(r[0])) {
                        setStatus("Node 项目 " + (slot + 1) + " 安装依赖中…");
                        YscNodeProject.installDependencies(this, slot, p,
                                msg -> { main.post(() -> setStatus(msg));
                                    return kotlin.Unit.INSTANCE; });
                    } else {
                        setStatus("Node 项目 " + (slot + 1) + " 启动中…");
                        YscNodeProject.start(this, slot, p, pt,
                                msg -> { main.post(() -> setStatus(msg));
                                    return kotlin.Unit.INSTANCE; });
                    }
                });
    }

    /** 导入项目：系统目录选择器优先；盒子没有 DocumentsUI 时用内置
     *  目录浏览器（照手机端兜底），选中只登记原目录不复制。 */
    private void launchNodeImport(int slot, int port) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        boolean resolvable = false;
        try {
            resolvable = !getPackageManager().queryIntentActivities(intent,
                    android.content.pm.PackageManager.MATCH_DEFAULT_ONLY).isEmpty();
        } catch (Throwable ignored) {}
        if (resolvable) {
            pendingNodeImportSlot = slot;
            pendingNodeImportPort = port;
            try {
                startActivityForResult(intent, REQ_NODE_TREE);
                setStatus("选择 Node 项目根目录，导入只登记原目录，不复制文件。");
                return;
            } catch (Throwable ignored) {
                pendingNodeImportSlot = -1;
            }
        }
        String saved = Prefs.str("ysc_node_project" + (slot + 1) + "_path", "");
        File start = saved.isEmpty() ? null : new File(YscNodeProject.normalizePath(saved));
        if (start != null && start.isFile()) start = start.getParentFile();
        if (start == null || !start.isDirectory())
            start = android.os.Environment.getExternalStorageDirectory();
        showNodeDirectoryBrowser(slot, port, start);
    }

    /** 内置目录浏览器：遥控上下选目录，首行选择当前目录，返回回项目表单。 */
    private void showNodeDirectoryBrowser(int slot, int port, File dir) {
        mode = MODE_FORM;
        clearRightTransient();
        reusePaneOnBack = false;
        formInputs.clear();
        formButtons.clear();
        formBackOverride = () -> showNodeProjectForm(slot);
        TextView head = Ui.text(this, "选择 Node 项目 " + (slot + 1) + " 目录", 18, Ui.TEXT);
        head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = Ui.dp(this, 6);
        transientArea.addView(head, hlp);
        TextView cur = Ui.text(this, dir.getAbsolutePath()
                + (new File(dir, "package.json").isFile() ? "（含 package.json）" : ""),
                13, Ui.MUTED);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.bottomMargin = Ui.dp(this, 12);
        transientArea.addView(cur, clp);
        addNodeBrowserButton("选择此目录导入（只登记原目录，不复制）",
                () -> importNodeDirectory(slot, port, dir));
        File parent = dir.getParentFile();
        if (parent != null)
            addNodeBrowserButton(".. 上一级", () -> showNodeDirectoryBrowser(slot, port, parent));
        File[] children = null;
        try { children = dir.listFiles(); } catch (Throwable ignored) {}
        java.util.List<File> dirs = new ArrayList<>();
        if (children != null) {
            for (File f : children)
                if (f.isDirectory() && !f.getName().startsWith(".")) dirs.add(f);
        }
        dirs.sort((a, b) -> a.getName().compareToIgnoreCase(b.getName()));
        for (File child : dirs) {
            String mark = new File(child, "package.json").isFile() ? "  (含 package.json)" : "";
            addNodeBrowserButton(child.getName() + mark,
                    () -> showNodeDirectoryBrowser(slot, port, child));
        }
        if (dirs.isEmpty()) {
            TextView empty = Ui.text(this, children == null
                    ? "读不到这个目录，请确认文件访问权限已开启。"
                    : "此目录下没有子目录，可直接选择此目录导入。", 13, Ui.MUTED);
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            elp.topMargin = Ui.dp(this, 8);
            transientArea.addView(empty, elp);
        }
        addNodeBrowserButton("取消", () -> showNodeProjectForm(slot));
        if (!formButtons.isEmpty()) {
            formButtons.get(0).requestFocus();
            formButtons.get(0).post(() -> formButtons.get(0).requestFocus());
        }
    }

    private void addNodeBrowserButton(String text, Runnable click) {
        Button b = Ui.capsule(this, text);
        b.setTag("choiceV");
        b.setBackground(cardBg(89, 14));
        b.setTextColor(rowTextColor(Color.WHITE));
        b.setTextSize(Ui.sp(this, 15));
        b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        b.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 12),
                Ui.dp(this, PAD_DP), Ui.dp(this, 12));
        b.setMinWidth(0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 8);
        transientArea.addView(b, lp);
        formButtons.add(b);
        b.setOnClickListener(v -> click.run());
        b.setOnFocusChangeListener((v, focused) -> {
            if (focused) scrollRightTo(v);
        });
    }

    /** 登记导入（后台识别 package.json/入口），成功回接口配置列表。 */
    private void importNodeDirectory(int slot, int port, File dir) {
        setStatus("正在识别项目目录…");
        new Thread(() -> {
            try {
                YscNodeProject.ProjectInfo info =
                        YscNodeProject.importProject(slot, dir.getAbsolutePath(), port);
                main.post(() -> {
                    if (isDestroyed()) return;
                    finishAsyncForm("接口配置",
                            "已导入 Node 项目 " + (slot + 1) + "：" + info.name
                                    + "（原目录 " + info.directory + "，启动方式 "
                                    + info.description + "，端口 " + port + "）"
                                    + (info.warning.isEmpty() ? "，点项目行启动。"
                                            : "。" + info.warning + "。"));
                });
            } catch (Throwable e) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    setStatus("导入失败：" + (e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage()));
                    showNodeProjectForm(slot);
                });
            }
        }, "node-import").start();
    }

    /** 项目日志：启动/安装输出与失败原因，上下滚动，返回回项目表单。 */
    private void showNodeProjectLog(int slot) {
        mode = MODE_FORM;
        clearRightTransient();
        reusePaneOnBack = false;
        formInputs.clear();
        formButtons.clear();
        formBackOverride = () -> showNodeProjectForm(slot);
        TextView head = Ui.text(this, "Node 项目 " + (slot + 1) + " 日志", 18, Ui.TEXT);
        head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = Ui.dp(this, 10);
        transientArea.addView(head, hlp);
        String text = YscNodeProject.logText(slot);
        if (text.isEmpty()) text = "暂无日志，启动或安装依赖后这里显示输出与失败原因。";
        TextView tv = Ui.text(this, text, 12.5f, Ui.MUTED);
        tv.setSingleLine(false);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setLineSpacing(0, 1.44f);
        tv.setPadding(Ui.dp(this, 14), Ui.dp(this, 14),
                Ui.dp(this, 14), Ui.dp(this, 14));
        logScroll = new ScrollView(this);
        logScroll.setFocusable(true);
        logScroll.setVerticalScrollBarEnabled(false);
        logScroll.setSmoothScrollingEnabled(false);
        logScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        logScroll.setClipChildren(true);
        logScroll.addView(tv, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int avail = rightScroll.getHeight();
        int logH = avail > 0 ? Math.max(Ui.dp(this, 200), avail - Ui.dp(this, 118))
                : Ui.dp(this, 320);
        transientArea.addView(logScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, logH));
        Button back = Ui.capsule(this, "返回项目");
        back.setBackground(cardBg(128, 14));
        back.setTextColor(rowTextColor(Color.WHITE));
        back.setTextSize(Ui.sp(this, 15));
        back.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
        back.setMinWidth(0);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 46));
        blp.topMargin = Ui.dp(this, 14);
        transientArea.addView(back, blp);
        formButtons.add(back);
        back.setOnClickListener(v -> showNodeProjectForm(slot));
        logScroll.requestFocus();
        logScroll.post(() -> logScroll.scrollTo(0, tv.getHeight()));
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 文件访问授权页返回且已开启：自动续上刚才的项目导入。
        if (pendingNodeImportSlot >= 0 && hasStorageAccess()
                && !isFinishing() && !isDestroyed()) {
            int slot = pendingNodeImportSlot;
            int port = pendingNodeImportPort > 0
                    ? pendingNodeImportPort : YscNodeProject.defaultPort(slot);
            pendingNodeImportSlot = -1;
            main.post(() -> {
                if (!isFinishing() && !isDestroyed()) launchNodeImport(slot, port);
            });
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_NODE_TREE) return;
        int slot = pendingNodeImportSlot;
        int port = pendingNodeImportPort;
        pendingNodeImportSlot = -1;
        if (slot < 0) return;
        if (port <= 0) port = YscNodeProject.defaultPort(slot);
        Uri uri = data == null ? null : data.getData();
        if (resultCode != RESULT_OK || uri == null) {
            setStatus("已取消导入 Node 项目。");
            showNodeProjectForm(slot);
            return;
        }
        try {
            getContentResolver().takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (Throwable ignored) {}
        final int fSlot = slot, fPort = port;
        setStatus("正在解析项目目录…");
        new Thread(() -> {
            try {
                File dir = YscNodeProject.resolveTreeUri(this, uri);
                main.post(() -> {
                    if (!isDestroyed()) importNodeDirectory(fSlot, fPort, dir);
                });
            } catch (Throwable e) {
                main.post(() -> {
                    if (isDestroyed()) return;
                    setStatus("导入失败：" + (e.getMessage() == null
                            ? e.getClass().getSimpleName() : e.getMessage()));
                    showNodeProjectForm(fSlot);
                });
            }
        }, "node-import-uri").start();
    }

    private static String toggleText(String label, String desc, boolean on) {
        return label + "：" + (on ? "已开启" : "已关闭")
                + (desc == null || desc.isEmpty() ? "" : " · " + desc);
    }

    private void showForm(String[] hints, String[] values, String[] buttons,
                          java.util.function.Consumer<String[]> onButton) {
        showForm(hints, values, buttons, null, null, null, null, onButton);
    }

    /** 带开关行的表单（Node 项目运行选项）：开关遥控上下可达、确认切换，
     *  切换即回调保存；焦点链显式串起扫码钮→输入框→开关→按钮行。 */
    private void showForm(String[] hints, String[] values, String[] buttons,
                          String[] toggleLabels, String[] toggleDescs,
                          boolean[] toggleValues,
                          java.util.function.BiConsumer<Integer, Boolean> onToggle,
                          java.util.function.Consumer<String[]> onButton) {
        int fromRow = rightRows.indexOf(getCurrentFocus());
        if (fromRow >= 0) returnRowIndex = fromRow;
        mode = MODE_FORM;
        clearRightTransient();
        reusePaneOnBack = false;
        formInputs.clear();
        formButtons.clear();
        if (hints.length > 0) {
            // 扫码推送：所有添加表单顶部一颗，手机填完自动走第一颗保存钮；
            // 手动填写照旧。焦点链里排在输入框前，上键可达。
            Button qr = Ui.capsule(this, "扫码推送（手机填写）");
            qr.setBackground(cardBg(128, 14));
            qr.setTextColor(rowTextColor(Color.WHITE));
            qr.setTextSize(Ui.sp(this, 15));
            qr.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 10),
                    Ui.dp(this, PAD_DP), Ui.dp(this, 10));
            qr.setOnClickListener(v -> {
                String[] cur = new String[hints.length];
                int k = 0;
                for (View fv : formInputs)
                    if (fv instanceof EditText)
                        cur[k++] = ((EditText) fv).getText().toString();
                showQrPush(qrTitle(hints), hints, cur,
                        pushed -> {
                            showForm(hints, pushed, buttons, onButton);
                            String[] out = new String[pushed.length + 1];
                            out[0] = "0";
                            System.arraycopy(pushed, 0, out, 1, pushed.length);
                            onButton.accept(out);
                        },
                        () -> showForm(hints, cur, buttons, onButton));
            });
            transientArea.addView(qr, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            formInputs.add(qr);
        }
        for (int i = 0; i < hints.length; i++) {
            EditText e = new EditText(this);
            e.setHint(hints[i]);
            e.setTextColor(Ui.TEXT);
            e.setHintTextColor(Ui.MUTED);
            e.setTextSize(Ui.sp(this, 16));
            e.setSingleLine(true);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(palette()[1]);
            bg.setCornerRadius(Ui.dp(this, Ui.cornerDp(12)));
            bg.setStroke(Ui.dp(this, 1), alphaColor(palette()[2], 128));
            e.setBackground(bg);
            e.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 12),
                    Ui.dp(this, PAD_DP), Ui.dp(this, 12)); // 输入文字与卡内文字列同左缘
            if (values != null && i < values.length && values[i] != null) {
                e.setText(values[i]);
                e.setSelection(e.getText().length());
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = Ui.dp(this, 12);
            transientArea.addView(e, lp);
            formInputs.add(e);
        }
        java.util.List<Button> toggleBtns = new ArrayList<>();
        if (toggleLabels != null && toggleLabels.length > 0) {
            TextView optHead = Ui.text(this,
                    "运行选项（遥控上下选，确认切换；常用项默认开启）", 14, Ui.MUTED);
            LinearLayout.LayoutParams ohLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            ohLp.topMargin = Ui.dp(this, 16);
            transientArea.addView(optHead, ohLp);
            boolean[] toggleState = toggleValues == null
                    ? new boolean[toggleLabels.length] : toggleValues.clone();
            for (int i = 0; i < toggleLabels.length; i++) {
                final int ti = i;
                Button tb = Ui.capsule(this, toggleText(toggleLabels[i],
                        toggleDescs != null && i < toggleDescs.length
                                ? toggleDescs[i] : "", toggleState[i]));
                tb.setBackground(cardBg(128, 14));
                tb.setTextColor(rowTextColor(Color.WHITE));
                tb.setTextSize(Ui.sp(this, 14));
                tb.setSingleLine(true);
                tb.setEllipsize(android.text.TextUtils.TruncateAt.END);
                tb.setGravity(android.view.Gravity.CENTER_VERTICAL
                        | android.view.Gravity.START);
                tb.setPadding(Ui.dp(this, PAD_DP), 0, Ui.dp(this, PAD_DP), 0);
                tb.setOnFocusChangeListener((v, focused) -> {
                    if (focused) scrollRightTo(v);
                });
                tb.setOnClickListener(v -> {
                    toggleState[ti] = !toggleState[ti];
                    tb.setText(toggleText(toggleLabels[ti],
                            toggleDescs != null && ti < toggleDescs.length
                                    ? toggleDescs[ti] : "", toggleState[ti]));
                    if (onToggle != null) onToggle.accept(ti, toggleState[ti]);
                });
                LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 44));
                tLp.topMargin = Ui.dp(this, 8);
                transientArea.addView(tb, tLp);
                toggleBtns.add(tb);
            }
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < buttons.length; i++) {
            final int bi = i;
            Button b = Ui.capsule(this, buttons[i]);
            b.setBackground(cardBg(128, 14));
            b.setTextColor(rowTextColor(Color.WHITE));
            b.setTextSize(Ui.sp(this, 15));
            b.setSingleLine(true);
            b.setMaxLines(1);
            b.setEllipsize(null);
            b.setGravity(android.view.Gravity.CENTER);
            b.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
            b.setMinWidth(0);
            b.setMinimumWidth(0);
            b.setMinHeight(0);
            b.setMinimumHeight(0);
            // 权重均分框内宽+固定等高：按钮多（如接口编辑6个）单行不折、不超框
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, Ui.dp(this, 46), 1f);
            if (i > 0) lp.leftMargin = Ui.dp(this, 10);
            row.addView(b, lp);
            formButtons.add(b);
            b.setOnClickListener(v -> {
                java.util.List<String> vl = new ArrayList<>();
                for (View fv : formInputs)
                    if (fv instanceof EditText)
                        vl.add(((EditText) fv).getText().toString().trim());
                String[] vals = vl.toArray(new String[0]);
                String[] out = new String[vals.length + 1];
                out[0] = String.valueOf(bi);
                System.arraycopy(vals, 0, out, 1, vals.length);
                onButton.accept(out);
            });
        }
        row.setClipChildren(true);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = Ui.dp(this, 16);
        transientArea.addView(row, rlp);
        if (!toggleBtns.isEmpty()) {
            // 显式焦点链：扫码钮→输入框→五项开关→按钮行，遥控上下一路可达，
            // 不靠几何猜测（输入框/开关高度不一时几何焦点容易跳过）。
            java.util.List<View> chain = new ArrayList<>(formInputs);
            chain.addAll(toggleBtns);
            for (View v : chain)
                if (v.getId() == View.NO_ID) v.setId(View.generateViewId());
            for (View b : formButtons)
                if (b.getId() == View.NO_ID) b.setId(View.generateViewId());
            for (int i = 0; i < chain.size(); i++) {
                if (i + 1 < chain.size())
                    chain.get(i).setNextFocusDownId(chain.get(i + 1).getId());
                else if (!formButtons.isEmpty())
                    chain.get(i).setNextFocusDownId(formButtons.get(0).getId());
                if (i > 0)
                    chain.get(i).setNextFocusUpId(chain.get(i - 1).getId());
            }
            for (View b : formButtons)
                b.setNextFocusUpId(toggleBtns.get(toggleBtns.size() - 1).getId());
        }
        View firstInput = null;
        for (View fv : formInputs) if (fv instanceof EditText) { firstInput = fv; break; }
        if (firstInput != null) {
            final View fi = firstInput;
            fi.requestFocus();
            fi.post(fi::requestFocus);
        } else if (!formButtons.isEmpty()) formButtons.get(formButtons.size() - 1).requestFocus();
    }

    // ------------------------------------------------------------ 扫码推送
    private QrPushServer qrServer;
    private Runnable qrReturn;

    private static String qrTitle(String[] hints) {
        String all = String.join(" ", hints);
        if (all.contains("接口地址")) return "添加接口";
        if (all.contains("订阅地址")) return "添加直播";
        if (all.contains("EPG")) return "填写节目单地址";
        if (all.contains("LogVar")) return "添加弹幕地址";
        if (all.contains("WebDAV")) return "填写备份地址";
        if (all.contains("站源")) return "添加站源";
        return "扫码填写";
    }

    private void stopQrPush() {
        if (qrServer != null) { qrServer.stop(); qrServer = null; }
        qrReturn = null;
    }

    /** 扫码弹窗（照预览）：左二维码右三步，等待状态，取消/手动填写。
     *  推送到自动回调 onPush（走原保存）；取消/手动/返回走 onReturn 回原处。
     *  关弹窗停服务。 */
    private void showQrPush(String title, String[] hints, String[] values,
                            java.util.function.Consumer<String[]> onPush,
                            Runnable onReturn) {
        stopQrPush();
        mode = MODE_FORM;
        clearRightTransient();
        reusePaneOnBack = false;
        formInputs.clear();
        formButtons.clear();
        qrReturn = onReturn;
        final QrPushServer[] self = new QrPushServer[1];
        QrPushServer server = new QrPushServer(title, hints, values, pushed ->
                runOnUiThread(() -> {
                    // 已取消/过期/被新扫码取代：正在处理的推送不保存
                    if (qrServer != self[0] || isFinishing() || isDestroyed()) return;
                    stopQrPush();
                    String[] merged = pushed.clone();
                    for (int i = 0; i < merged.length; i++) {
                        String orig = values != null && i < values.length
                                ? values[i] : null;
                        if (merged[i] == null) {
                            merged[i] = ""; // 手机勾了清空：真清空，不恢复原值
                        } else if (orig != null
                                && QrPushServer.isSensitive(hints[i], orig)
                                && merged[i].trim().isEmpty()) {
                            merged[i] = orig; // 敏感字段留空不勾：保留原值
                        }
                    }
                    setStatus("已收到手机推送");
                    onPush.accept(merged);
                }), () -> runOnUiThread(() -> {
                    if (qrServer != self[0] || isFinishing() || isDestroyed()) return;
                    Runnable r = qrReturn;
                    stopQrPush();
                    if (r != null) r.run();
                    setStatus("扫码已过期，重新扫码推送");
                }));
        self[0] = server;
        qrServer = server;
        String url = server.start();
        if (url == null) {
            if (qrServer == server) stopQrPush();
            setStatus("没连上局域网，先手动填写");
            onReturn.run();
            return;
        }
        TextView head = Ui.text(this, "扫码" + title, 24, Ui.TEXT);
        head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        transientArea.addView(head);
        TextView sub = Ui.text(this, "手机和电视连同一个 WiFi，扫码就能推送，不用在电视上打字",
                14, Ui.MUTED);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = Ui.dp(this, 6);
        transientArea.addView(sub, subLp);

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.HORIZONTAL);
        mid.setGravity(Gravity.CENTER_VERTICAL);
        ImageView qrImg = new ImageView(this);
        int qrPx = Ui.dp(this, 250);
        try {
            com.google.zxing.common.BitMatrix m =
                    new com.google.zxing.qrcode.QRCodeWriter().encode(url,
                            com.google.zxing.BarcodeFormat.QR_CODE, qrPx, qrPx);
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                    qrPx, qrPx, android.graphics.Bitmap.Config.RGB_565);
            for (int y = 0; y < qrPx; y++)
                for (int x = 0; x < qrPx; x++)
                    bmp.setPixel(x, y, m.get(x, y) ? 0xFF07101E : Color.WHITE);
            qrImg.setImageBitmap(bmp);
        } catch (Throwable e) {
            qrImg.setImageBitmap(null);
        }
        GradientDrawable qrBg = new GradientDrawable();
        qrBg.setColor(Color.WHITE);
        qrBg.setCornerRadius(Ui.dp(this, Ui.cornerDp(18)));
        qrImg.setBackground(qrBg);
        qrImg.setPadding(Ui.dp(this, 14), Ui.dp(this, 14),
                Ui.dp(this, 14), Ui.dp(this, 14));
        mid.addView(qrImg, new LinearLayout.LayoutParams(qrPx, qrPx));

        LinearLayout steps = new LinearLayout(this);
        steps.setOrientation(LinearLayout.VERTICAL);
        String[] stepTexts = {"手机扫左边二维码", "粘贴名称和地址", "点推送，电视自动保存"};
        for (int i = 0; i < stepTexts.length; i++) {
            LinearLayout srow = new LinearLayout(this);
            srow.setOrientation(LinearLayout.HORIZONTAL);
            srow.setGravity(Gravity.CENTER_VERTICAL);
            TextView num = Ui.text(this, String.valueOf(i + 1), 15, 0xFF07101E);
            num.setGravity(Gravity.CENTER);
            GradientDrawable numBg = new GradientDrawable();
            numBg.setShape(GradientDrawable.OVAL);
            numBg.setColor(0xFF8EC9E8);
            num.setBackground(numBg);
            srow.addView(num, new LinearLayout.LayoutParams(
                    Ui.dp(this, 38), Ui.dp(this, 38)));
            TextView st = Ui.text(this, stepTexts[i], 17, Ui.TEXT);
            LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            stLp.leftMargin = Ui.dp(this, 16);
            srow.addView(st, stLp);
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) sLp.topMargin = Ui.dp(this, 26);
            steps.addView(srow, sLp);
        }
        TextView wait = Ui.text(this, "等待手机推送…（两分半钟内有效）", 14, 0xFF8EC9E8);
        GradientDrawable waitBg = new GradientDrawable();
        waitBg.setColor(palette()[1]);
        waitBg.setCornerRadius(Ui.dp(this, Ui.cornerDp(12)));
        waitBg.setStroke(Ui.dp(this, 1), alphaColor(palette()[2], 128));
        wait.setBackground(waitBg);
        wait.setPadding(Ui.dp(this, 18), Ui.dp(this, 12),
                Ui.dp(this, 18), Ui.dp(this, 12));
        LinearLayout.LayoutParams waitLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        waitLp.topMargin = Ui.dp(this, 30);
        steps.addView(wait, waitLp);
        LinearLayout.LayoutParams stepsLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        stepsLp.leftMargin = Ui.dp(this, 44);
        mid.addView(steps, stepsLp);
        LinearLayout.LayoutParams midLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        midLp.topMargin = Ui.dp(this, 22);
        transientArea.addView(mid, midLp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[] btns = {"取消", "手动填写"};
        for (int i = 0; i < btns.length; i++) {
            Button b = Ui.capsule(this, btns[i]);
            b.setBackground(cardBg(128, 14));
            b.setTextColor(rowTextColor(Color.WHITE));
            b.setTextSize(Ui.sp(this, 15));
            b.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 10),
                    Ui.dp(this, PAD_DP), Ui.dp(this, 10));
            b.setOnClickListener(v -> {
                Runnable r = qrReturn;
                stopQrPush();
                if (r != null) r.run();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = Ui.dp(this, 10);
            row.addView(b, lp);
            formButtons.add(b);
        }
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = Ui.dp(this, 22);
        transientArea.addView(row, rlp);
        formButtons.get(0).requestFocus();
        formButtons.get(0).post(() -> formButtons.get(0).requestFocus());
    }

    private void confirm(String ask, String confirmText, Runnable onConfirm) {
        showForm(new String[0], null, new String[]{confirmText, "取消"}, r -> {
            if ("0".equals(r[0])) onConfirm.run();
            else backToRightList();
        });
        TextView tv = Ui.text(this, ask, 16, Ui.TEXT);
        LinearLayout.LayoutParams askLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        askLp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP); // 与右行文字同列（距框58dp）
        askLp.bottomMargin = Ui.dp(this, 16);
        transientArea.addView(tv, 0, askLp);
    }

    private int returnRowIndex = -1;
    private Runnable formBackOverride; // 子列表里打开的表单：返回回子列表，不跳回主列表

    /** 表单/取色/多选页改完数据后重建面板并回原行（模式切回右栏）。 */
    private void rebuildPaneFromForm(String name) {
        mode = MODE_RIGHT;
        int keep = returnRowIndex;
        buildRight(name);
        if (!rightRows.isEmpty()) {
            int idx = keep >= 0 && keep < rightRows.size() ? keep : 0;
            rightRows.get(idx).requestFocus();
            scrollRightTo(rightRows.get(idx));
        }
    }

    private void backToRightList() {
        formBackOverride = null;
        mode = MODE_RIGHT;
        String name = leftNames.get(currentIndex);
        PaneCache c = paneCache.get(name);
        // 单选/滑条子界面返回：复用缓存面板只切可见性，目标行已就地更新，
        // 不整栏重建（掉帧修复）；数据被标 stale（如主题）则照常重建
        if (reusePaneOnBack && c != null && c.complete && !stalePanes.contains(name)) {
            reusePaneOnBack = false;
            builtPane = name;
            builtArea = c.area;
            paneArea = c.area;
            showOnlyArea(c.area);
            rightRows.clear();
            rightRows.addAll(c.rows);
            formInputs.clear();
            formButtons.clear();
            updatePaneHead(name);
            if (c.desc != null) detailDesc.setText(c.desc);
        } else {
            reusePaneOnBack = false;
            buildRight(name);
        }
        if (!rightRows.isEmpty()) {
            int idx = returnRowIndex >= 0 && returnRowIndex < rightRows.size()
                    ? returnRowIndex : 0;
            returnRowIndex = -1;
            rightRows.get(idx).requestFocus();
            scrollRightTo(rightRows.get(idx));
        } else {
            backToLeft();
        }
    }

    /**
     * 单选界面（照 A SettingsChoices 分段单选，落成右栏子界面）：
     * 确认行打开选项列表，当前项 ● 标记、焦点落当前项，选完回原行；
     * 返回不改值回原行。不许点行循环冒充。
     */
    private void showChoice(String title, String[] options, int current,
                            java.util.function.IntConsumer onPick) {
        returnRowIndex = rightRows.indexOf(getCurrentFocus());
        final RowTag originTag = rowTag(getCurrentFocus());
        mode = MODE_FORM;
        clearRightTransient();
        reusePaneOnBack = true;
        formInputs.clear();
        formButtons.clear();
        TextView head = Ui.text(this, title, 18, Ui.TEXT);
        head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP);
        hlp.bottomMargin = Ui.dp(this, 12);
        transientArea.addView(head, hlp);
        for (int i = 0; i < options.length; i++) {
            final int idx = i;
            Button b = Ui.capsule(this, (idx == current ? "● " : "　") + options[i]);
            b.setTag("choiceV");
            b.setBackground(cardBg(89, 14));
            b.setTextColor(rowTextColor(Color.WHITE));
            b.setTextSize(Ui.sp(this, 15));
            b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            b.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 12),
                    Ui.dp(this, PAD_DP), Ui.dp(this, 12));
            b.setMinWidth(0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = Ui.dp(this, 8);
            transientArea.addView(b, lp);
            formButtons.add(b);
            b.setOnClickListener(v -> {
                if (originTag != null && originTag.row != null
                        && originTag.row.choices != null
                        && originTag.row.choices.length == options.length) {
                    originTag.row.choiceIdx = idx;
                    refreshChips(originTag);
                }
                onPick.accept(idx);
            });
        }
        int focus = Math.max(0, Math.min(options.length - 1, current));
        if (!formButtons.isEmpty()) {
            formButtons.get(focus).requestFocus();
            formButtons.get(focus).post(() -> formButtons.get(focus).requestFocus());
        }
    }

    /**
     * 滑杆界面（照 A SettingsSlider/Stepper）：左右键调值、数值实时显示，
     * 保存才写入，取消/返回不改。步长照 A 全程 1/20 量程。
     */
    private void showSliderPanel(String title, int min, int max, int value, String unit,
                                 java.util.function.IntConsumer onSave) {
        returnRowIndex = rightRows.indexOf(getCurrentFocus());
        final RowTag originTag = rowTag(getCurrentFocus());
        mode = MODE_FORM;
        clearRightTransient();
        reusePaneOnBack = true;
        formInputs.clear();
        formButtons.clear();
        TextView head = Ui.text(this, title, 18, Ui.TEXT);
        head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP);
        transientArea.addView(head, hlp);
        TextView val = Ui.text(this, value + unit, 16, ACC);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP);
        vlp.topMargin = Ui.dp(this, 8);
        transientArea.addView(val, vlp);
        SeekBar bar = new SeekBar(this);
        bar.setTag("choiceSlider");
        bar.setMax(max - min);
        bar.setProgress(Math.max(0, Math.min(max - min, value - min)));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                val.setText((min + p) + unit);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = Ui.dp(this, 12);
        blp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP);
        blp.rightMargin = Ui.dp(this, PAD_DP);
        transientArea.addView(bar, blp);
        TextView hint = Ui.text(this, "左右键调节 · 下键到保存", 13, Ui.MUTED);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP);
        hintLp.topMargin = Ui.dp(this, 6);
        transientArea.addView(hint, hintLp);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[] btns = {"保存", "取消"};
        for (int i = 0; i < btns.length; i++) {
            final int bi = i;
            Button b = Ui.capsule(this, btns[i]);
            b.setBackground(cardBg(128, 14));
            b.setTextColor(rowTextColor(Color.WHITE));
            b.setTextSize(Ui.sp(this, 15));
            b.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 10), Ui.dp(this, PAD_DP), Ui.dp(this, 10));
            b.setMinWidth(0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = Ui.dp(this, 10);
            row.addView(b, lp);
            formButtons.add(b);
            b.setOnClickListener(v -> {
                if (bi == 0) {
                    int picked = min + bar.getProgress();
                    if (originTag != null && originTag.row != null
                            && originTag.row.sliderPick != null) {
                        originTag.row.sliderVal = picked;
                        if (originTag.seekBar != null) {
                            originTag.seekBar.setProgress(picked - originTag.row.sliderMin);
                        }
                        if (originTag.sliderValTv != null) {
                            originTag.sliderValTv.setText(picked + originTag.row.sliderUnit);
                        }
                    }
                    onSave.accept(picked);
                } else backToRightList();
            });
        }
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = Ui.dp(this, 16);
        transientArea.addView(row, rlp);
        bar.requestFocus();
        bar.post(bar::requestFocus);
    }

    private String onOff(boolean v) { return v ? "开" : "关"; }

    /** 按 A 行序重排（标题清单），未列出的行保持原相对序排在后面。 */
    private List<Row> reorderRows(List<Row> rows, String... titles) {
        List<Row> out = new ArrayList<>();
        for (String t : titles) {
            for (Row r : rows) if (r.title.equals(t) && !out.contains(r)) out.add(r);
        }
        for (Row r : rows) if (!out.contains(r)) out.add(r);
        return out;
    }

    // ------------------------------------------------------------ 接口配置
    private List<String> apiLines() {
        try {
            ArrayList<String> lines = Hawk.get(HawkConfig.API_LINE_LIST, new ArrayList<String>());
            if (lines == null) return new ArrayList<>();
            // 去重复：同一接口地址只留第一条（与 A 共用 Hawk 列表，导入/同步
            // 可能把同一条写两遍，真机接口行重复就是这类数据；编辑/删除时
            // 回写的也是去重后列表，存量重复顺手清掉）
            List<String> out = new ArrayList<>();
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String line : lines) {
                String url = HistoryHelper.getApiLineUrl(line);
                String key = TextUtils.isEmpty(url) ? line : url;
                if (key != null && seen.add(key)) out.add(line);
            }
            return out;
        } catch (Throwable e) { return new ArrayList<>(); }
    }

    /** 当前接口自定义名：先接口列表，再接口历史（名\t地址），都没有返回空。 */
    private String currentApiName(List<String> lines, String cur) {
        if (cur == null || cur.isEmpty()) return "";
        String lineName = "";
        for (String line : lines)
            if (cur.equals(HistoryHelper.getApiLineUrl(line))) {
                lineName = HistoryHelper.getApiLineName(line);
                break;
            }
        if (lineName.isEmpty()) {
            try {
                ArrayList<String> hist = Hawk.get(HawkConfig.API_HISTORY, new ArrayList<String>());
                if (hist != null) for (String line : hist)
                    if (cur.equals(HistoryHelper.getApiLineUrl(line))) {
                        lineName = HistoryHelper.getApiLineName(line);
                        break;
                    }
            } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        }
        // 登录生成的「影视车」接口是集合地址，加载后当前接口会切到
        // 集合第一条线路，显示名跟着变成线路名/域名。run102 只认
        // 「来源行还在列表且名叫影视车」，存量数据里该行被清掉、
        // 去重或改名时就不生效（真机仍显示域名）。改认来源本身：
        // 来源是含凭证的登录集合地址、当前线路同属登录域名时，
        // 显示恢复成影视车，不改线路本身的名字与地址；手动切到
        // 其他域名接口时不误显。
        String host = "";
        try { host = android.net.Uri.parse(cur).getHost(); }
        catch (Throwable ignored) { /* 解析失败按非登录域名处理 */ }
        boolean loginHost = "vip.115yun.cc".equals(host);
        String source = ApiLinkCrypto.decryptFromStorage(
                Prefs.str(HawkConfig.API_LINE_SOURCE, "").trim());
        if (loginHost && !source.isEmpty() && !source.equals(cur)
                && ApiLinkCrypto.isSensitive(source))
            return "影视车";
        // 存量兜底：来源已被清掉，但仍是登录状态、当前是登录域名，
        // 且行名只是域名/地址占位（自动补行写进去的），同样显示
        // 影视车；用户自己改过的自定义名不覆盖。
        boolean placeholder = lineName.isEmpty() || lineName.equals(cur)
                || lineName.equals(host);
        if (loginHost && placeholder && YscLogin.isLoggedIn())
            return "影视车";
        return lineName;
    }

    private boolean apiSpeedRunning;
    // 接口状态只认测速结果：0 未测速 1 测速中 2 通 3 不通，按接口地址记，
    // 切到别的接口自动回到未测速，不许拿旧结果冒充新接口正常。
    private String apiSpeedUrl = "";
    private int apiSpeedState;
    private String apiSpeedDetail = "";
    private TextView apiHeroStateTv;
    private TextView apiHeroSubTv;
    private String apiHeroForUrl = "";

    private int apiStateFor(String cur) {
        if (cur == null || cur.isEmpty()) return -1;
        // 状态只认测速结果（Koh：401 不通不许显示正常），没测过就未测速。
        if (cur.equals(apiSpeedUrl) && apiSpeedState != 0) return apiSpeedState;
        return 0;
    }
    private String apiStateLabel(String cur) {
        switch (apiStateFor(cur)) {
            case 1: return "● 测速中…";
            case 2: return "● 正常";
            case 3: return "● 不通";
            case 0: return "○ 未测速";
            default: return "○ 未连接";
        }
    }
    private int apiStateColor(String cur) {
        switch (apiStateFor(cur)) {
            case 1: return 0xFFFFBE5A;
            case 2: return P_GREEN;
            case 3: return 0xFFFF6B6B;
            default: return P_MUTED;
        }
    }
    private String apiStateSub(String cur) {
        switch (apiStateFor(cur)) {
            case 1: return "正在测当前接口通不通…";
            case 2: return "测速通 · " + apiSpeedDetail + " · 选好直接生效";
            case 3: return "测速不通 · " + apiSpeedDetail + " · 换接口或检查地址";
            case 0: return "还没测过 · 点接口测速看通不通";
            default: return "添加接口后点行切换";
        }
    }
    /** 测速开始/出结果时就地更新顶卡，不重建面板、不抢焦点。 */
    private void updateApiHeroState() {
        String cur = Prefs.str(HawkConfig.API_URL, "");
        if (!cur.equals(apiHeroForUrl)) return;
        if (apiHeroStateTv != null && apiHeroStateTv.isAttachedToWindow()) {
            apiHeroStateTv.setText(apiStateLabel(cur));
            apiHeroStateTv.setTextColor(apiStateColor(cur));
        }
        if (apiHeroSubTv != null && apiHeroSubTv.isAttachedToWindow())
            apiHeroSubTv.setText(apiStateSub(cur));
    }

    /** 接口测速卡：对当前接口真请求计时（与配置拉取同款客户端/无缓存头），
     *  结果就地写回卡片副字与状态行，不重建面板、不抢焦点。 */
    private void speedTestCurrentApi(TextView subTv) {
        String cur = Prefs.str(HawkConfig.API_URL, "");
        if (cur.isEmpty()) {
            if (subTv != null) subTv.setText("还没接口可测");
            setStatus("还没接口可测，先添加接口。");
            return;
        }
        if (apiSpeedRunning) {
            setStatus("正在测速，等结果出来。");
            return;
        }
        apiSpeedRunning = true;
        apiSpeedUrl = cur;
        apiSpeedState = 1;
        apiSpeedDetail = "";
        updateApiHeroState();
        if (subTv != null) subTv.setText("测速中…");
        setStatus("正在测速当前接口…");
        new Thread(() -> {
            long start = System.currentTimeMillis();
            String cardText;
            String statusText;
            boolean ok = false;
            String detail = "";
            try {
                long bytes;
                if (cur.startsWith("http://") || cur.startsWith("https://")) {
                    // 带账号地址（user:pass@host）测速必须带 Authorization，
                    // OkHttp 不会自动从 URL 里带，裸测必 401（豆儿真机照片）。
                    okhttp3.Request.Builder rb = new okhttp3.Request.Builder()
                            .url(UrlAuth.stripBasicAuth(cur))
                            .header("Cache-Control", "no-cache")
                            .header("Pragma", "no-cache");
                    String auth = UrlAuth.basicAuthHeader(cur);
                    if (auth != null) rb.header("Authorization", auth);
                    okhttp3.Request request = rb.build();
                    // 裸 OkHttp 测速（不走代理规则）
                    okhttp3.OkHttpClient client = new okhttp3.OkHttpClient.Builder()
                            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
                            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                            .callTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                            .followRedirects(true)
                            .build();
                    try (okhttp3.Response response = client.newCall(request).execute()) {
                        long ms = System.currentTimeMillis() - start;
                        if (!response.isSuccessful()) {
                            detail = "HTTP " + response.code() + " · " + ms + "ms";
                            cardText = "不通 · " + detail;
                            statusText = "测速不通：服务器返回 HTTP " + response.code()
                                    + "，用了 " + ms + "ms。";
                        } else {
                            // 只读前面 1MB 验内容，总大小看 Content-Length，
                            // 不把整个接口响应整包读进内存
                            long declared = response.body() == null ? -1
                                    : response.body().contentLength();
                            byte[] body = new byte[0];
                            if (response.body() != null) {
                                java.io.InputStream bin = response.body().byteStream();
                                java.io.ByteArrayOutputStream bout =
                                        new java.io.ByteArrayOutputStream();
                                byte[] buf = new byte[16384];
                                int read;
                                while (bout.size() < 1024 * 1024 && (read = bin.read(buf, 0,
                                        Math.min(buf.length,
                                                1024 * 1024 - bout.size()))) > 0) {
                                    bout.write(buf, 0, read);
                                }
                                body = bout.toByteArray();
                            }
                            bytes = declared > 0 ? declared : body.length;
                            ms = System.currentTimeMillis() - start;
                            String text = new String(body,
                                    java.nio.charset.StandardCharsets.UTF_8).trim();
                            // 验内容不只验状态码：空返回、错误网页都算不通
                            String bad = null;
                            if (bytes == 0 || text.isEmpty()) bad = "返回是空的";
                            else if (UrlAuth.isCatUrl(cur)
                                    && !text.matches("[0-9a-fA-F]{32}.*"))
                                bad = "不支持猫源接口，请换普通接口";
                            else if (text.startsWith("<"))
                                bad = "返回的是网页不是接口";
                            if (bad != null) {
                                detail = bad + " · " + ms + "ms";
                                cardText = "不通 · " + detail;
                                statusText = "测速不通：" + bad + "，用了 " + ms + "ms。";
                            } else {
                                ok = true;
                                detail = ms + "ms";
                                cardText = "通 · " + ms + "ms · " + fmtSize(bytes);
                                statusText = "测速通：当前接口 " + ms + "ms 返回，"
                                        + fmtSize(bytes) + "。";
                            }
                        }
                    }
                } else {
                    File f = localFileFor(cur);
                    if (f == null || !f.isFile()) {
                        throw new java.io.FileNotFoundException("本地接口文件不存在");
                    }
                    byte[] buf = new byte[8192];
                    long total = 0;
                    try (FileInputStream in = new FileInputStream(f)) {
                        int read;
                        while ((read = in.read(buf)) != -1) total += read;
                    }
                    long ms = System.currentTimeMillis() - start;
                    ok = true;
                    detail = ms + "ms";
                    cardText = "通 · " + ms + "ms · " + fmtSize(total);
                    statusText = "测速通：本地接口 " + ms + "ms 读完，"
                            + fmtSize(total) + "。";
                }
            } catch (Throwable e) {
                long ms = System.currentTimeMillis() - start;
                String msg = e.getMessage();
                if (TextUtils.isEmpty(msg)) msg = e.toString();
                detail = ms + "ms";
                cardText = "不通 · " + detail;
                statusText = "测速不通（" + ms + "ms）：" + msg;
            }
            final String card = cardText;
            final String status = statusText;
            final boolean okFinal = ok;
            final String detailFinal = detail;
            main.post(() -> {
                apiSpeedRunning = false;
                if (isDestroyed()) return;
                // 测速期间接口已被切走/删掉：结果作废，不写到新接口头上，
                // 卡片也不许一直挂「测速中…」
                if (!cur.equals(Prefs.str(HawkConfig.API_URL, ""))) {
                    apiSpeedUrl = "";
                    apiSpeedState = 0;
                    apiSpeedDetail = "";
                    if (subTv != null && subTv.isAttachedToWindow())
                        subTv.setText("接口已切换");
                    return;
                }
                apiSpeedUrl = cur;
                apiSpeedState = okFinal ? 2 : 3;
                apiSpeedDetail = detailFinal;
                updateApiHeroState();
                if (subTv != null && subTv.isAttachedToWindow()) subTv.setText(card);
                statusOnPane("接口配置", status);
            });
        }, "api-speed").start();
    }

    /** 设置里切接口统一落盘待验证切换：加载中强退重启也能回滚；
     *  从 Node 猫源切走立即作废旧任务，不让它迟到覆盖新接口。 */
    private void switchApiUrl(String to) {
        String from = Prefs.str(HawkConfig.API_URL, "");
        String next = to == null ? "" : to;
        ApiConfig.noteApiSwitch(from, next);
        if (ApiConfig.isNodeConfigUrl(from) && !from.equals(next)) {
            ApiConfig.invalidateNode(from);
        }
        Hawk.put(HawkConfig.API_URL, next);
    }

    /** 删除接口卡：删当前接口（照行右侧删除原逻辑），确认后真删配置，
     *  自动切到剩余第一个，没有剩余切空状态；焦点回删除卡原位。 */
    private void deleteCurrentApi() {
        String cur = Prefs.str(HawkConfig.API_URL, "");
        if (cur.isEmpty()) {
            setStatus("还没有接口可删，先添加接口。");
            return;
        }
        String name = currentApiName(apiLines(), cur);
        confirm("删除当前接口「" + (TextUtils.isEmpty(name)
                        ? ApiLinkCrypto.maskForDisplay(cur)
                        : ApiLinkCrypto.maskForDisplay(name))
                        + "」？删完自动切到下一个。",
                "确认删除", () -> {
                    List<String> ls = apiLines();
                    ls.removeIf(line -> cur.equals(HistoryHelper.getApiLineUrl(line)));
                    Hawk.put(HawkConfig.API_LINE_LIST, new ArrayList<>(ls));
                    String next = ls.isEmpty() ? ""
                            : HistoryHelper.getApiLineUrl(ls.get(0));
                    switchApiUrl(next);
                    markChanged();
                    rebuildPaneFromForm("接口配置");
                    if (next == null || next.isEmpty()) {
                        setStatus("接口已删除，现在没有接口，点添加接口重新加。");
                    } else {
                        String nextName = HistoryHelper.getApiLineName(ls.get(0));
                        setStatus("接口已删除，已切到「"
                                + (TextUtils.isEmpty(nextName)
                                        ? ApiLinkCrypto.maskForDisplay(next)
                                        : ApiLinkCrypto.maskForDisplay(nextName))
                                + "」，返回首页重新加载。");
                    }
                });
    }

    private List<Row> apiRows() {
        List<Row> rows = new ArrayList<>();
        String cur = Prefs.str(HawkConfig.API_URL, "");
        List<String> lines = apiLines();
        boolean curInLines = false;
        for (String line : lines) {
            if (cur.equals(HistoryHelper.getApiLineUrl(line))) { curInLines = true; break; }
        }
        if (!cur.isEmpty() && !curInLines) {
            // 当前接口不在列表（如旧版只存了地址）：补进列表，自定义名从历史找回，
            // 没有就用域名占位，之后右侧钮编辑可改名；概览计数/名称才对得上
            String name = currentApiName(lines, cur);
            if (name.isEmpty() || name.equals(cur)) {
                String host = android.net.Uri.parse(cur).getHost();
                name = TextUtils.isEmpty(host) ? cur : host;
            }
            lines.add(HistoryHelper.buildApiLine(name, cur));
            Hawk.put(HawkConfig.API_LINE_LIST, new ArrayList<>(lines));
            curInLines = true;
        }
        int total = lines.size();
        detailDesc.setText("共 " + total + " 个接口 · 点行切换 · 右侧钮编辑/删除");
        Row addApi = new Row("＋ 添加接口", "", () ->
                showForm(new String[]{"接口名称（可选）", "接口地址 https://…"},
                        new String[]{"", ""}, new String[]{"保存并使用", "取消"}, r -> {
                            if (!"0".equals(r[0])) { backToRightList(); return; }
                            if (r[2].isEmpty()) { setStatus("地址是空的"); return; }
                            List<String> ls = apiLines();
                            String name = r[1];
                            if (name.isEmpty() || ApiLinkCrypto.isSensitive(name)) {
                                String host = android.net.Uri.parse(r[2]).getHost();
                                name = ApiLinkCrypto.isSensitive(r[2]) ? "影视车"
                                        : TextUtils.isEmpty(host) ? r[2] : host;
                            }
                            ls.add(HistoryHelper.buildApiLine(name, r[2]));
                            Hawk.put(HawkConfig.API_LINE_LIST, new ArrayList<>(ls));
                            Hawk.put(HawkConfig.API_LINE_SOURCE, "");
                            switchApiUrl(r[2]);
                            markChanged();
                            backToRightList();
                            setStatus("接口已添加，返回首页重新加载。");
                        })).kind(ROW_ADD);
        addApi.half = true;
        rows.add(addApi);
        // 添加接口 | 自定义站源 两列并排
        Row custom = new Row("自定义站源", Prefs.customSources().length() + " 个 ›",
                this::showCustomSources);
        custom.half = true;
        rows.add(custom);
        if (lines.isEmpty() && cur.isEmpty()) {
            rows.add(new Row("暂无接口，点上方「添加接口」", "", null));
        }
        if (lines.isEmpty() && !cur.isEmpty()) {
            Row onlyRow = new Row("当前接口", "", null).kind(ROW_API)
                    .sub(ApiLinkCrypto.maskForDisplay(cur), true);
            onlyRow.icon("链", 0xFF3B82F6);
            onlyRow.meta = "普通接口";
            rows.add(onlyRow);
        }
        for (int i = 0; i < lines.size(); i++) {
            final int idx = i;
            String line = lines.get(i);
            String name = HistoryHelper.getApiLineName(line);
            String url = HistoryHelper.getApiLineUrl(line);
            boolean current = url != null && url.equals(cur);
            String shownName = current ? currentApiName(lines, cur) : name;
            Row apiRow = new Row(TextUtils.isEmpty(shownName) ? "未命名接口"
                    : ApiLinkCrypto.maskForDisplay(shownName), "",
                    () -> {
                        switchApiUrl(url);
                        markChanged();
                        buildRight("接口配置");
                        setStatus("已切换接口，返回首页重新加载。");
                    },
                    () -> showForm(new String[]{"接口名称", "接口地址 https://…"},
                            new String[]{ApiLinkCrypto.maskForDisplay(name),
                                    ApiLinkCrypto.maskForDisplay(url)},
                            new String[]{"保存", "上移", "下移", "删除", "取消"}, r -> {
                                List<String> ls = apiLines();
                                if ("0".equals(r[0])) {
                                    if (r[2].isEmpty()) { setStatus("地址是空的"); return; }
                                    // 含凭证地址编辑框里是打码占位，没改就保留原地址
                                    String newUrl = ApiLinkCrypto.MASK.equals(r[2])
                                            ? url : r[2];
                                    String newName = ApiLinkCrypto.MASK.equals(r[1])
                                            ? name : r[1];
                                    ls.set(idx, HistoryHelper.buildApiLine(
                                            newName.isEmpty() ? newUrl : newName, newUrl));
                                    Hawk.put(HawkConfig.API_LINE_LIST, new ArrayList<>(ls));
                                    if (url != null && url.equals(Prefs.str(HawkConfig.API_URL, ""))) {
                                        switchApiUrl(newUrl);
                                        markChanged();
                                    }
                                    backToRightList();
                                    setStatus("接口已更新。");
                                } else if ("1".equals(r[0]) || "2".equals(r[0])) {
                                    int target = "1".equals(r[0]) ? idx - 1 : idx + 1;
                                    if (target < 0 || target >= ls.size()) {
                                        backToRightList();
                                        setStatus("已经到" + ("1".equals(r[0]) ? "顶" : "底") + "了。");
                                        return;
                                    }
                                    java.util.Collections.swap(ls, idx, target);
                                    Hawk.put(HawkConfig.API_LINE_LIST, new ArrayList<>(ls));
                                    backToRightList();
                                    setStatus("接口已" + ("1".equals(r[0]) ? "上移" : "下移") + "。");
                                } else if ("3".equals(r[0])) {
                                    ls.remove(idx);
                                    Hawk.put(HawkConfig.API_LINE_LIST, new ArrayList<>(ls));
                                    if (url != null && url.equals(Prefs.str(HawkConfig.API_URL, ""))) {
                                        String next = ls.isEmpty() ? ""
                                                : HistoryHelper.getApiLineUrl(ls.get(0));
                                        switchApiUrl(next);
                                        markChanged();
                                    }
                                    backToRightList();
                                    setStatus("接口已删除。");
                                } else backToRightList();
                            })).kind(ROW_API)
                    .sub(ApiLinkCrypto.maskForDisplay(url), current);
            boolean nodeApi = url != null && url.contains("index.js");
            boolean aggApi = url != null && (url.endsWith(".js")
                    || url.contains(".js?") || url.contains("catpaw"));
            apiRow.icon(nodeApi ? "节" : aggApi ? "聚" : "链",
                    nodeApi ? C_OK : aggApi ? 0xFF8B5CF6 : 0xFF3B82F6);
            apiRow.meta = nodeApi ? "Node 接口" : aggApi ? "聚合接口" : "普通接口";
            apiRow.editAction = apiRow.longClick;
            apiRow.deleteAction = () -> confirm(
                    "删除接口「" + (TextUtils.isEmpty(name)
                            ? ApiLinkCrypto.maskForDisplay(url)
                            : ApiLinkCrypto.maskForDisplay(name)) + "」？",
                    "确认删除", () -> {
                        List<String> ls = apiLines();
                        if (idx < ls.size()) ls.remove(idx);
                        Hawk.put(HawkConfig.API_LINE_LIST, new ArrayList<>(ls));
                        if (url != null && url.equals(
                                Prefs.str(HawkConfig.API_URL, ""))) {
                            String next = ls.isEmpty() ? ""
                                    : HistoryHelper.getApiLineUrl(ls.get(0));
                            switchApiUrl(next);
                            markChanged();
                        }
                        rebuildPaneFromForm("接口配置");
                        setStatus("接口已删除。");
                    });
            rows.add(apiRow);
        }
        rows.add(new Row("＋ 添加自定义站源", "T0/T1/T4", this::showAddCustomSource));
        for (int slot = 0; slot < YscNodeProject.SLOT_COUNT; slot++) {
            final int nodeSlot = slot;
            String nodePath = Prefs.str("ysc_node_project" + (slot + 1) + "_path",
                    slot == 0 ? Prefs.str("ysc_node_project_path", "") : "");
            String nodeSub = YscNodeProject.statusText(slot)
                    + (nodePath.isEmpty() ? "" : " · " + nodePath) + " ›";
            rows.add(new Row("Node 项目 " + (slot + 1), nodeSub,
                    () -> showNodeProjectForm(nodeSlot)));
        }
        rows.add(new Row("按路径导入 py/js", "输入路径 ›", () ->
                showForm(new String[]{"本地 py/js 文件路径 /storage/emulated/0/…"},
                        new String[]{""}, new String[]{"导入", "取消"}, r -> {
                            if (!"0".equals(r[0])) { backToRightList(); return; }
                            importScriptPath(r[1]);
                        })));
        rows.add(new Row("刷新本地脚本目录", Prefs.scriptDir().getAbsolutePath(), () ->
                new Thread(() -> {
                    int[] res = Prefs.syncScriptDir();
                    main.post(() -> {
                        if (isDestroyed()) return;
                        if (res == null) {
                            statusOnPane("接口配置",
                                    "无法读取本地脚本目录，请到「存储与缓存」开启文件访问权限。");
                        } else {
                            if (res[2] > 0) Prefs.ensureCustomSourceLine();
                            finishAsyncPane("接口配置",
                                    "已同步本地脚本：新增 " + res[0] + " 个，移除 "
                                            + res[1] + " 个，共 " + res[2] + " 个。");
                        }
                    });
                }, "script-sync").start()));
        SourceBean home = ApiConfig.get().getHomeSourceBean();
        rows.add(new Row("首页默认站源",
                home == null || TextUtils.isEmpty(home.getName()) ? "未加载" : home.getName() + " ›",
                this::showHomeSourcePicker));
        if (UrlAuth.isCatUrl(cur)) {
            rows.add(new Row("提示", "不支持猫源接口，请换普通接口", null));
        }
        // 底部当前接口卡（照 A TvApiPane）：标题+名·地址+说明
        String curName = currentApiName(lines, cur);
        Row currentCard = new Row("当前接口", "", null).kind(ROW_CURRENT);
        currentCard.sub = cur.isEmpty() ? "还没选择接口"
                : (TextUtils.isEmpty(curName)
                        ? ApiLinkCrypto.maskForDisplay(cur)
                        : ApiLinkCrypto.maskForDisplay(curName) + " · "
                                + ApiLinkCrypto.maskForDisplay(cur));
        currentCard.meta = "确认切换接口，切换后首页按新接口重新加载；"
                + "右侧钮编辑可改名称与地址，删除当前接口会自动切到下一个。";
        rows.add(currentCard);
        return rows;
    }

    private void showHomeSourcePicker() {
        List<SourceBean> list = ApiConfig.get().getSourceBeanList();
        if (list == null || list.isEmpty()) {
            setStatus("还没加载接口，先回首页加载后再来选。");
            return;
        }
        mode = MODE_RIGHT;
        clearRightTransient();
        rightRows.clear();
        SourceBean home = ApiConfig.get().getHomeSourceBean();
        String homeKey = home == null ? "" : home.getKey();
        int focus = 0;
        int shownHome = 0;
        for (SourceBean bean : list) {
            if (bean == null) continue;
            if (shownHome >= 80) break;
            shownHome++;
            boolean current = bean.getKey().equals(homeKey);
            if (current) focus = rightRows.size();
            Row homeRow = new Row(bean.getName(), "", () -> {
                ApiConfig.get().setSourceBean(bean);
                markChanged();
                backToRightList();
                setStatus("首页站源已切换为「" + bean.getName() + "」，返回首页生效。");
            }).icon("源", 0xFF3B82F6);
            homeRow.radio = true;
            homeRow.checkOn = current;
            addRow(homeRow);
        }
        if (list.size() > shownHome) {
            addRow(new Row("还有 " + (list.size() - shownHome)
                    + " 个站源未显示（防卡顿上限 80）", "", null));
        }
        if (!rightRows.isEmpty()) {
            View t = rightRows.get(Math.min(focus, rightRows.size() - 1));
            t.requestFocus();
            scrollRightTo(t);
        }
    }

    // ------------------------------------------------------------ 直播配置
    private JSONArray liveConfigs() {
        try {
            String json = Hawk.get("mobile_live_configs", "[]");
            return new JSONArray(json == null ? "[]" : json);
        } catch (Throwable e) { return new JSONArray(); }
    }

    private void applyLiveCurrent(JSONObject entry) {
        if (entry == null) {
            Hawk.put("mobile_live_current", "");
            Hawk.put(HawkConfig.LIVE_API_URL, "");
        } else {
            // 条目没 id 时 current 存空串会被当接口自带，补 id 并回写列表
            String id = entry.optString("id");
            if (id.isEmpty()) {
                id = String.valueOf(System.currentTimeMillis());
                try {
                    entry.put("id", id);
                    JSONArray list = liveConfigs();
                    for (int i = 0; i < list.length(); i++) {
                        JSONObject o = list.optJSONObject(i);
                        if (o != null && o.optString("id").isEmpty()
                                && o.optString("url").equals(entry.optString("url"))) {
                            o.put("id", id);
                            break;
                        }
                    }
                    Hawk.put("mobile_live_configs", list.toString());
                } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
            }
            Hawk.put("mobile_live_current", id);
            Hawk.put(HawkConfig.LIVE_API_URL, entry.optString("url"));
            try { HistoryHelper.setLiveApiHistory(entry.optString("url")); } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        }
        // 修订号：同 URL 换条目/改 UA·EPG 时直播页 onResume 也能察觉重载
        Hawk.put("mobile_live_revision", System.currentTimeMillis());
        stalePanes.add("直播配置");
        markChanged();
    }

    private List<Row> liveRows() {
        List<Row> rows = new ArrayList<>();
        String cur = Prefs.str("mobile_live_current", "");
        Row builtin = new Row("接口自带直播", "", () -> {
            applyLiveCurrent(null);
            buildRight("直播配置");
            setStatus("已切换到接口自带直播，返回直播页生效。");
        }, null).kind(ROW_LIVE);
        builtin.icon("直", C_DANGER);
        builtin.meta = "接口自带";
        builtin.badge = cur.isEmpty();
        rows.add(builtin);
        JSONArray arr = liveConfigs();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            final int idx = i;
            String rawName = o.optString("name");
            final String name = TextUtils.isEmpty(rawName) ? o.optString("url") : rawName;
            String id = o.optString("id");
            boolean current = cur.equals(id);
            String format = o.optString("formatHint", "");
            String url = o.optString("url");
            boolean local = url.startsWith("file:") || url.startsWith("content:")
                    || url.startsWith("/");
            JSONArray variants = o.optJSONArray("variants");
            boolean hasVariants = variants != null && variants.length() > 1;
            int variantIdx = hasVariants ? Prefs.integer(
                    HawkConfig.LIVE_GROUP_INDEX + "_" + url, 0) : 0;
            String meta = (local ? "本地文件" : "在线链接")
                    + (format.isEmpty() ? "" : " · " + format)
                    + (hasVariants ? " · " + variants.length() + " 个子配置"
                            + (current && variantIdx < variants.length()
                                    ? " · 当前「" + variants.optString(variantIdx,
                                            "线路" + (variantIdx + 1)) + "」" : "")
                            : "");
            boolean expanded = hasVariants && (liveExpanded.contains(id)
                    || (current && !liveExpanded.contains("!" + id)));
            Row liveRow = new Row(name, "", () -> {
                applyLiveCurrent(o);
                buildRight("直播配置");
                setStatus("已切换到「" + name + "」，返回直播页生效。");
            }, () -> showLiveEdit(idx, o)).kind(ROW_LIVE);
            liveRow.icon(local ? "本" : "直", local ? 0xFFF59E0B : C_DANGER);
            liveRow.meta = meta;
            liveRow.sub = url;
            liveRow.badge = current;
            liveRow.hasVariants = hasVariants;
            liveRow.expanded = expanded;
            liveRow.editAction = () -> showLiveEdit(idx, o);
            liveRow.expandAction = () -> {
                if (expanded) {
                    liveExpanded.remove(id);
                    liveExpanded.add("!" + id);
                } else {
                    liveExpanded.add(id);
                    liveExpanded.remove("!" + id);
                }
                rebuildKeepFocus("直播配置");
            };
            rows.add(liveRow);
            if (hasVariants && expanded) {
                for (int vi = 0; vi < variants.length(); vi++) {
                    final int vIdx = vi;
                    String vName = variants.optString(vi, "线路" + (vi + 1));
                    boolean vOn = current && vi == variantIdx;
                    Row variant = new Row(vName, "子配置 " + (vi + 1)
                            + "/" + variants.length(), () -> {
                        Hawk.put(HawkConfig.LIVE_GROUP_INDEX + "_" + url, vIdx);
                        applyLiveCurrent(o);
                        buildRight("直播配置");
                        setStatus("已切换到「" + name + " · " + vName
                                + "」，返回直播页生效。");
                    }).kind(ROW_VARIANT);
                    variant.checkOn = vOn;
                    rows.add(variant);
                }
            }
        }
        rows.add(new Row("＋ 添加直播源", "", () -> showLiveEdit(-1, null)).kind(ROW_ADD));
        // 用户自填 EPG 存独立键：Hawk EPG_URL 每次加载直播配置都会被
        // 接口 lives 的 epg 覆盖/清空，自填 aptv 地址存那里必丢（节目单空即此）。
        // 审计批 4：表单只回填自填值；没自填时订阅 x-tvg-url 只在行上
        // 提示「自动（订阅）」，不回填进表单，保存也不会把订阅地址
        // 固化成自填、更不回写订阅键（旧版一保存就钉死遮蔽订阅）。
        final String epg = Prefs.str("native_user_epg_url", "");
        String subEpg = Prefs.str(HawkConfig.EPG_URL, "");
        String epgRowValue = !epg.isEmpty() ? epg + " ›"
                : subEpg.isEmpty() ? "自动 ›" : "自动（订阅）›";
        rows.add(new Row("节目单地址（EPG）", epgRowValue, () -> {
            // 点击时现读自填值：面板缓存复用时构建期捕获的旧值会
            // 把表单回填成上次保存前的内容，看着像没保存上。
            String fresh = Prefs.str("native_user_epg_url", "");
            showForm(new String[]{"EPG 地址（留空自动，支持 {name}/{date} 模板或 XMLTV）"},
                    new String[]{fresh}, new String[]{"保存", "取消"}, r -> {
                        if ("0".equals(r[0])) {
                            String saved = r[1] == null ? "" : r[1].trim();
                            Hawk.put("native_user_epg_url", saved);
                            setStatus("节目单地址已保存，返回直播页生效。");
                            // 就地更新缓存面板里 EPG 行的值并复用面板返回：
                            // 整栏重建既慢又丢焦（焦点靠序号找回不可靠）。
                            PaneCache c = paneCache.get("直播配置");
                            if (c != null) {
                                for (View v : c.rows) {
                                    Object t = v.getTag();
                                    if (t instanceof RowTag
                                            && "节目单地址（EPG）".equals(((RowTag) t).row.title)
                                            && ((RowTag) t).valueTv != null) {
                                        String sub = Prefs.str(HawkConfig.EPG_URL, "");
                                        ((RowTag) t).valueTv.setText(!saved.isEmpty()
                                                ? saved + " ›"
                                                : sub.isEmpty() ? "自动 ›" : "自动（订阅）›");
                                    }
                                }
                            }
                            stalePanes.remove("直播配置");
                            reusePaneOnBack = true;
                            markChangedExternal();
                        }
                        backToRightList();
                    });
        }));
        return rows;
    }


    /** 添加/编辑直播源（照原版字段：名称/订阅地址/UA/EPG/台标，保存前探测）。 */
    private void showLiveEdit(int idx, JSONObject existing) {
        String[] values = existing == null
                ? new String[]{"", "", "", "", ""}
                : new String[]{existing.optString("name"), existing.optString("url"),
                        existing.optString("ua"), existing.optString("epg"),
                        existing.optString("logo")};
        showForm(new String[]{"名称（可选）", "订阅地址 https://…/iptv.m3u",
                        "UA（可选，播放请求头）", "EPG 节目单地址（可选，{name}/{date} 模板或 XMLTV）",
                        "台标模板（可选，{name} 占位）"},
                values,
                existing == null ? new String[]{"探测并保存", "取消"}
                        : new String[]{"探测并保存", "使用此源", "删除", "取消"}, r -> {
                    if (existing != null && "1".equals(r[0])) {
                        // 使用此源：先把表单里改过的字段存回条目再切换，
                        // 不许拿旧条目切换（改了地址点使用没变即此）；
                        // 回列表强制重建，当前标记立刻更新不复用缓存面板。
                        try {
                            JSONArray list = liveConfigs();
                            JSONObject o = list.optJSONObject(idx);
                            if (o == null) o = existing;
                            if (!r[2].isEmpty()) {
                                o.put("name", r[1].isEmpty() ? r[2] : r[1]);
                                o.put("url", r[2]);
                                o.put("ua", r[3]);
                                o.put("epg", r[4]);
                                o.put("logo", r[5]);
                                Hawk.put("mobile_live_configs", list.toString());
                            }
                            applyLiveCurrent(o);
                            buildRight("直播配置");
                            setStatus("已切换到「" + o.optString("name")
                                    + "」，返回直播页生效。");
                        } catch (Throwable e) {
                            setStatus("切换失败");
                        }
                        return;
                    }
                    if (existing != null && "2".equals(r[0])) {
                        try {
                            JSONArray list = liveConfigs();
                            JSONObject del = list.optJSONObject(idx);
                            boolean wasCurrent = del != null
                                    && Prefs.str("mobile_live_current", "").equals(del.optString("id"));
                            JSONArray next = new JSONArray();
                            for (int j = 0; j < list.length(); j++) if (j != idx) next.put(list.get(j));
                            Hawk.put("mobile_live_configs", next.toString());
                            if (wasCurrent) applyLiveCurrent(next.length() > 0 ? next.optJSONObject(0) : null);
                        } catch (Throwable e) {
                            backToRightList();
                            setStatus("直播源删除失败，再试一次。");
                            return;
                        }
                        backToRightList();
                        setStatus("直播源已删除。");
                        return;
                    }
                    if (!"0".equals(r[0])) { backToRightList(); return; }
                    if (r[2].isEmpty()) { setStatus("订阅地址是空的"); return; }
                    setStatus("正在探测订阅地址…");
                    String name = r[1], url = r[2], ua = r[3], epg = r[4], logo = r[5];
                    new Thread(() -> {
                        String[] probe = probeLive(url, ua);
                        main.post(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            if (probe[0] != null) {
                                statusOnPane("直播配置", probe[0]);
                                return;
                            }
                            try {
                                JSONArray list = liveConfigs();
                                JSONObject o = existing == null ? new JSONObject() : list.optJSONObject(idx);
                                if (o == null) o = new JSONObject();
                                if (existing == null) o.put("id", String.valueOf(System.currentTimeMillis()));
                                o.put("name", name.isEmpty() ? url : name);
                                o.put("url", url);
                                o.put("ua", ua);
                                o.put("epg", epg);
                                o.put("logo", logo);
                                if (!probe[1].isEmpty() || existing == null
                                        || !url.equals(existing.optString("url"))) {
                                    o.put("formatHint", probe[1]);
                                    o.put("variants", new JSONArray(probe[2]));
                                }
                                if (existing == null) list.put(o);
                                Hawk.put("mobile_live_configs", list.toString());
                                applyLiveCurrent(o);
                            } catch (Throwable e) {
                                statusOnPane("直播配置", "保存失败");
                                return;
                            }
                            finishAsyncForm("直播配置",
                                    "直播源已保存并设为当前，返回直播页生效。");
                        });
                    }, "live-probe").start();
                });
    }

    /** 保存前探测（照原版 A LiveConfigScreen.probe 一字不改链路）：
     *  默认客户端整包读正文识别 JSON/M3U/TXT 与 lives 子配置名；
     *  本地/clan 文件读本地内容，拉取失败不拦截保存（原版注释原意，
     *  交给频道页加载时 core 兜底），服务器明确返回错误/网页才拦截。
     *  返回 {错误文案或null, formatHint, variantsJsonArray}。 */
    private String[] probeLive(String url, String ua) {
        String body = null;
        try {
            if (url.startsWith("http://") || url.startsWith("https://")) {
                // 原版：val client = OkGoHelper.getDefaultClient()
                //         ?: com.github.catvod.net.OkHttp.client()
                // 不 newBuilder 改超时、不流式截断读，body.string() 整包读。
                // 上一版自创 15 秒超时+256K 截断流读与原版不一致，真机仍
                // SocketException 被拦保存，原版同地址却能用。
                // 多路拉取：默认客户端到不了短链/GitHub 时依次换
                // 系统 DNS、DoH、镜像（OkGoHelper.fetchLiveText），
                // 不再只试两条路就放行保存。
                body = com.github.tvbox.osc.util.OkGoHelper.fetchLiveText(url, ua);
            } else {
                File f = localFileFor(url);
                if (f != null && f.isFile()) {
                    byte[] buf = new byte[(int) Math.min(f.length(), 262144)];
                    int read = 0;
                    try (FileInputStream in = new FileInputStream(f)) {
                        int n;
                        while (read < buf.length
                                && (n = in.read(buf, read, buf.length - read)) > 0) {
                            read += n;
                        }
                    }
                    body = new String(buf, 0, read, "UTF-8");
                }
            }
        } catch (Throwable e) {
            // 服务器明确回了 HTTP 错误码才拦截（照原版）；传输层拉不到
            // （SocketException/超时/DNS）不拦截保存，频道页加载时再拉，
            // 与原版 probe 注释原意一致——能用的源不许被一次探测拦死。
            String msg = e.getMessage();
            if (url.startsWith("http") && msg != null && msg.startsWith("HTTP ")) {
                return new String[]{"探测失败：服务器返回 " + msg.substring(5)
                        + "，没保存。", "", "[]"};
            }
            return new String[]{null, "", "[]"};
        }
        if (body == null) return new String[]{null, "", "[]"};
        String text = body.trim().replace("\uFEFF", "").trim();
        if (text.startsWith("{")) {
            JSONArray names = new JSONArray();
            try {
                JSONArray lives = new JSONObject(text).optJSONArray("lives");
                if (lives != null) {
                    for (int i = 0; i < lives.length(); i++) {
                        JSONObject o = lives.optJSONObject(i);
                        names.put(o == null ? "线路" + (i + 1)
                                : o.optString("name", "线路" + (i + 1)));
                    }
                }
            } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
            return new String[]{null, "JSON", names.toString()};
        }
        if (text.startsWith("[")) return new String[]{null, "JSON", "[]"};
        if (text.startsWith("#EXTM3U")) return new String[]{null, "M3U", "[]"};
        if (text.contains("#genre#") || text.contains(",http")
                || text.contains(",rtmp") || text.contains(",rtsp")) {
            return new String[]{null, "TXT", "[]"};
        }
        if (text.startsWith("<")) {
            return new String[]{"探测失败：地址返回的是网页不是订阅，没保存。", "", "[]"};
        }
        return new String[]{null, "", "[]"};
    }

    private File localFileFor(String url) {
        if (url.startsWith("clan://localhost/")) {
            return new File(android.os.Environment.getExternalStorageDirectory(),
                    Uri.decode(url.substring("clan://localhost/".length())));
        }
        if (url.startsWith("file://")) return new File(Uri.parse(url).getPath());
        return new File(url);
    }

    // ------------------------------------------------------------ 短剧源归类
    private boolean autoShort(SourceBean b) {
        String[] parts = {b.getName(), b.getKey(), b.getCategory(), b.getGenre()};
        for (String s : parts) {
            if (s != null && (s.contains("短剧")
                    || s.toLowerCase(Locale.ROOT).contains("shortdrama"))) return true;
        }
        return false;
    }


    /** 分区列表：点分区行折叠/展开，区内点站源归类/设当前（照 A 归类页分区）。 */

    // ------------------------------------------------------------ TMDB 配置
    // 照 A TmdbConfigScreen 全项搬：功能开关 → 站源匹配管理 → Access Token →
    // MDBList API Key → 代理（输入框+推荐预设）→ 清除/保存。整页内嵌在右栏深色
    // 面板里滚动，不再点一项跳一框表单吞整页；改动只在点「保存配置」时写入。
    private void loadTmdbDraft() {
        if (tmdbDraftLoaded) return;
        tmdbDraftLoaded = true;
        dTmdbToken = Prefs.str("tmdbAccessToken", "");
        dTmdbMdbKey = Prefs.str("tmdbMdbListApiKey", "");
        dTmdbApiProxy = Prefs.str("tmdbApiProxy", "");
        dTmdbImgProxy = Prefs.str("tmdbImageProxy", "");
        dTmdbIntegration = Prefs.bool("tmdbIntegrationEnabled", true);
        dTmdbInline = Prefs.bool("tmdbDisableDetailJump", false);
        if (!dTmdbIntegration) dTmdbInline = false; // A：打开集成时自动纠正依赖
        dTmdbStyle2 = Prefs.bool("tmdbInlinePlaybackStyle2Enabled", false);
        dTmdbAutoScrape = Prefs.bool("tmdbAutoScrapeEnabled", false);
        dTmdbSegments = Prefs.bool("tmdbSegmentMatchEnabled", false);
        dTmdbSilent = Prefs.bool("tmdbSilentSkipEnabled", false);
        dTmdbWatermark = Prefs.bool("tmdbPlayerWatermark", false);
        dTmdbWmCorner = Math.max(0, Math.min(3, Prefs.integer("tmdbPlayerWatermarkCorner", 0)));
        dTmdbWmSize = Math.max(16, Math.min(120, Prefs.integer("tmdbPlayerWatermarkSize", 46)));
        dTmdbWmAlpha = Math.max(5, Math.min(100, Prefs.integer("tmdbPlayerWatermarkAlpha", 55)));
        dTmdbTokenVisible = false;
        dTmdbMdbVisible = false;
        tmdbConfirmClear = false;
    }

    private void tmdbGroup(String title, String action, Runnable onAction) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = Ui.text(this, title, 14, ACC);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP);
        row.addView(t, tlp);
        if (action != null) {
            Button b = Ui.capsule(this, action);
            b.setTag("tmdbH");
            b.setBackground(cardBg(128, 999));
            b.setTextColor(rowTextColor(Color.WHITE));
            b.setTextSize(Ui.sp(this, 13));
            b.setPadding(Ui.dp(this, 16), Ui.dp(this, 6), Ui.dp(this, 16), Ui.dp(this, 6));
            b.setOnClickListener(v -> onAction.run());
            row.addView(b);
            rightRows.add(b);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, rightRows.isEmpty() ? 2 : 18);
        paneArea.addView(row, lp);
    }

    private void tmdbSwitch(String title, String subtitle, boolean checked, boolean enabled,
                            int indentDp, Runnable toggle) {
        int[] pal = palette();
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setFocusable(false);
        card.setElevation(0);
        card.setStateListAnimator(null);
        card.setClipChildren(true);
        card.setBackground(directRowBg());
        card.setMinimumHeight(Ui.dp(this, 54));
        card.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 8),
                Ui.dp(this, PAD_DP), Ui.dp(this, 8));
        if (!enabled) card.setAlpha(0.45f);
        LinearLayout texts = new LinearLayout(this);
        texts.setDuplicateParentStateEnabled(true); // 焦点态传到标题/说明，白底恒深字
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = rowText(title, 15, Color.WHITE, false);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = rowText(subtitle, 12, pal[3], false);
            sub.setLineSpacing(0, 1.3f);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slp.topMargin = Ui.dp(this, 2);
            texts.addView(sub, slp);
        }
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = Ui.dp(this, indentDp);
        card.addView(texts, tlp);
        TextView state = rowText(checked ? "开" : "关", 13, pal[3], true);
        state.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                Ui.dp(this, 44), ViewGroup.LayoutParams.WRAP_CONTENT);
        vlp.leftMargin = Ui.dp(this, 10);
        card.addView(state, vlp);
        // 开关本身拿焦点，左右直接开关，不整行白底、不确认进层
        Row swRow = new Row(title, checked ? "开" : "关", () -> {
            if (!enabled) { setStatus("需先启用 TMDB 集成。"); return; }
            toggle.run();
        }).sw(checked);
        RowTag swOwner = new RowTag(swRow);
        SettingsDetailViews.SwitchView sw =
                new SettingsDetailViews.SwitchView(this, checked);
        swOwner.switchView = sw;
        sw.setFocusable(true);
        RowTag swTag = new RowTag(swRow);
        swTag.kind = "switchCtl";
        swTag.owner = swOwner;
        sw.setTag(swTag);
        sw.setOnClickListener(v -> swRow.click.run());
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 58), Ui.dp(this, 34));
        swLp.leftMargin = Ui.dp(this, 10);
        card.addView(sw, swLp);
        card.setOnClickListener(v -> swRow.click.run());
        java.util.List<TextView> tTexts = new ArrayList<>();
        java.util.List<android.content.res.ColorStateList> tColors = new ArrayList<>();
        collectRowTexts(card, tTexts, tColors);
        for (int i = 0; i < tTexts.size(); i++) {
            if (tColors.get(i) != null) tTexts.get(i).setTextColor(
                    tColors.get(i).getColorForState(new int[0], Color.WHITE));
            tTexts.get(i).setDuplicateParentStateEnabled(false);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 8);
        paneArea.addView(card, lp);
        rightRows.add(sw);
    }

    /** 深色输入框 + 右侧小按钮（显示/隐藏、清空），同页内嵌，不跳表单页。 */
    private EditText tmdbInputRow(String hint, String value, boolean password, boolean visible,
                                  boolean singleLine, String sideLabel, Runnable sideAction,
                                  java.util.function.Consumer<String> onChange) {
        int[] pal = palette();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        EditText e = new EditText(this);
        e.setTag("tmdbH");
        e.setHint(hint);
        e.setText(value == null ? "" : value);
        e.setTextColor(Ui.TEXT);
        e.setHintTextColor(Ui.MUTED);
        e.setTextSize(Ui.sp(this, 15));
        e.setSingleLine(singleLine);
        e.setInputType(InputType.TYPE_CLASS_TEXT | (password
                ? (visible ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        : InputType.TYPE_TEXT_VARIATION_PASSWORD)
                : InputType.TYPE_TEXT_VARIATION_URI));
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(pal[1]); // 深色 surfaceHigh，不填亮蓝
        normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(12)));
        normal.setStroke(Ui.dp(this, 1), alphaColor(pal[2], 128));
        GradientDrawable focused = Ui.focusDrawable();
        focused.setColor(pal[1]);
        focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(12)));
        focused.setStroke(Ui.dp(this, 2), Ui.focusColor());
        android.graphics.drawable.StateListDrawable bg =
                new android.graphics.drawable.StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_focused}, focused);
        bg.addState(new int[]{}, normal);
        e.setBackground(bg);
        e.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 12),
                Ui.dp(this, PAD_DP), Ui.dp(this, 12));
        e.setSelection(e.getText().length());
        e.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { onChange.accept(s.toString()); }
        });
        row.addView(e, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        rightRows.add(e);
        if (sideLabel != null) {
            Button b = Ui.capsule(this, sideLabel);
            b.setTag("tmdbH");
            b.setBackground(cardBg(128, 14));
            b.setTextColor(rowTextColor(Color.WHITE));
            b.setTextSize(Ui.sp(this, 13));
            b.setPadding(Ui.dp(this, 14), Ui.dp(this, 10), Ui.dp(this, 14), Ui.dp(this, 10));
            b.setOnClickListener(v -> sideAction.run());
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.leftMargin = Ui.dp(this, 10);
            row.addView(b, blp);
            rightRows.add(b);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 8);
        paneArea.addView(row, lp);
        return e;
    }

    /** 预设/选项整排：点一下填入，当前值命中的高亮（照 A ProxyInput/SettingsChoices）。 */
    private void tmdbChips(String[][] options, String selected,
                           java.util.function.Consumer<String> onSelect) {
        int[] pal = palette();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < options.length; i++) {
            final String val = options[i][1];
            boolean hit = val.equals(selected == null ? "" : selected.trim());
            Button b = Ui.capsule(this, (hit ? "● " : "") + options[i][0]
                    + (val.startsWith("http") ? "\n" + val : ""));
            b.setTag("tmdbH");
            b.setSingleLine(false);
            b.setTextSize(Ui.sp(this, 12));
            b.setGravity(Gravity.CENTER);
            b.setTextColor(rowTextColor(Color.WHITE));
            GradientDrawable focused = Ui.focusDrawable();
            focused.setColor(Ui.focusColor());
            focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(14)));
            focused.setStroke(Ui.dp(this, 1), Ui.focusColor());
            GradientDrawable normal = new GradientDrawable();
            normal.setColor(hit ? alphaColor(ACC, 70) : pal[1]);
            normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(14)));
            normal.setStroke(Ui.dp(this, 1),
                    hit ? ACC : alphaColor(pal[2], 128));
            android.graphics.drawable.StateListDrawable bg =
                    new android.graphics.drawable.StateListDrawable();
            bg.addState(new int[]{android.R.attr.state_focused}, focused);
            bg.addState(new int[]{}, normal);
            b.setBackground(bg);
            b.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 8));
            b.setOnClickListener(v -> onSelect.accept(val));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = Ui.dp(this, 10);
            row.addView(b, lp);
            rightRows.add(b);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 10);
        paneArea.addView(row, lp);
    }

    private void tmdbSlider(String label, String hint, int min, int max, int value,
                            String unit, java.util.function.IntConsumer onChange) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView t = Ui.text(this, label + (hint.isEmpty() ? "" : " · " + hint),
                13, palette()[3]);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP);
        head.addView(t, tlp);
        TextView val = Ui.text(this, value + unit, 13, Ui.TEXT);
        val.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        head.addView(val);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = Ui.dp(this, 12);
        paneArea.addView(head, hlp);
        SeekBar bar = new SeekBar(this);
        bar.setTag("tmdbSlider");
        bar.setMax(max - min);
        bar.setProgress(Math.max(min, Math.min(max, value)) - min);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(ACC));
        bar.setThumbTintList(android.content.res.ColorStateList.valueOf(Color.WHITE));
        bar.setBackground(cardBg(89, 14));
        bar.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 14),
                Ui.dp(this, PAD_DP), Ui.dp(this, 14));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean fromUser) {
                int v = min + p;
                val.setText(v + unit);
                onChange.accept(v);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 6);
        paneArea.addView(bar, lp);
        rightRows.add(bar);
    }

    private String tmdbPreviewLogoUrl() {
        try {
            JSONObject matches = new JSONObject(Prefs.str("tmdb_saved_matches", "{}"));
            JSONObject locks = new JSONObject(Prefs.str("tmdbTitleLogoLocks", "{}"));
            java.util.Iterator<String> keys = matches.keys();
            while (keys.hasNext()) {
                JSONObject m = matches.optJSONObject(keys.next());
                if (m == null) continue;
                String lockKey = (m.optBoolean("isMovie") ? "movie/" : "tv/")
                        + m.optInt("tmdbId");
                String path = locks.optString(lockKey, "");
                if (path.isEmpty()) path = m.optString("logoPath", "");
                if (path.isEmpty()) continue;
                String base = dTmdbImgProxy.trim();
                if (base.isEmpty()) base = "https://image.tmdb.org/t/p";
                return base.replaceAll("/+$", "")
                        + (Ui.lite32() ? "/w300" : "/w500")
                        + (path.startsWith("/") ? path : "/" + path);
            }
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        return "";
    }

    private void updateTmdbPreview() {
        if (tmdbPreviewLogo == null) return;
        int[] gravities = {Gravity.BOTTOM | Gravity.START, Gravity.TOP | Gravity.START,
                Gravity.BOTTOM | Gravity.END, Gravity.TOP | Gravity.END};
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Ui.dp(this, Math.min(dTmdbWmSize, 72)));
        lp.gravity = gravities[Math.max(0, Math.min(3, dTmdbWmCorner))];
        lp.leftMargin = Ui.dp(this, 14);
        lp.rightMargin = Ui.dp(this, 14);
        lp.topMargin = Ui.dp(this, 10);
        lp.bottomMargin = Ui.dp(this, 10);
        tmdbPreviewLogo.setLayoutParams(lp);
        tmdbPreviewLogo.setAlpha(dTmdbWmAlpha / 100f);
    }

    private void buildTmdbPane() {
        loadTmdbDraft();
        tmdbPreviewLogo = null;
        tmdbConfirmClearBtn = null;
        boolean integration = dTmdbIntegration;
        pvTitle("资料一块一块拼齐", dTmdbToken.isEmpty() ? "还没填令牌" : "已拼齐",
                dTmdbToken.isEmpty() ? ACC : P_GREEN);
        LinearLayout tmdbHero = new LinearLayout(this);
        tmdbHero.setOrientation(LinearLayout.VERTICAL);
        pvAdd(tmdbHero, 21);
        // 四块拼图（定版图）：海报剧照/剧情简介/演职名单/评分信息，中间圆标。
        // 高度跟着字走、不写死总高：旧版总高写死 238、下排再扣 16 间距，
        // 下排天生矮 16，大字号时小字下半被裁（真机）。现在每行高度由
        // 内容撑、行内两卡拉满等高，两行结构相同必然等高，字再大卡跟着长。
        FrameLayout puzzle = new FrameLayout(this);
        tmdbHero.addView(puzzle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout puRows = new LinearLayout(this);
        puRows.setOrientation(LinearLayout.VERTICAL);
        puzzle.addView(puRows, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        String[][][] puTiles = {
                {{"海报剧照", "封面 · 横图 · 艺术字  ✓"}, {"剧情简介", "每集讲什么都有  ✓"}},
                {{"演职名单", "谁演的 · 饰演谁  ✓"}, {"评分信息", "年份 · 类型 · 分数  ✓"}}};
        int[][] puCols = {{0xFF403060, 0xFF26425C}, {0xFF583A2A, 0xFF2E4E3E}};
        for (int r = 0; r < 2; r++) {
            LinearLayout puRow = new LinearLayout(this);
            puRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            if (r > 0) rowLp.topMargin = Ui.dp(this, 16);
            puRows.addView(puRow, rowLp);
            for (int c = 0; c < 2; c++) {
                LinearLayout tile = new LinearLayout(this);
                tile.setOrientation(LinearLayout.VERTICAL);
                tile.setGravity(Gravity.CENTER_VERTICAL);
                tile.setMinimumHeight(Ui.dp(this, 118));
                tile.setPadding(Ui.dp(this, 26), Ui.dp(this, 20),
                        Ui.dp(this, 26), Ui.dp(this, 20));
                GradientDrawable tbg = new GradientDrawable();
                tbg.setColor(puCols[r][c]);
                tbg.setCornerRadius(Ui.dp(this, Ui.cornerDp(17)));
                tbg.setStroke(Math.max(1, Ui.dp(this, 0.7f)), P_LINE);
                tile.setBackground(tbg);
                tile.addView(heroText(puTiles[r][c][0], 21, Color.WHITE, true));
                TextView sub = heroText(puTiles[r][c][1], 14.5f, 0xFFD8DAE2, false);
                LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                subLp.topMargin = Ui.dp(this, 8);
                tile.addView(sub, subLp);
                LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (c > 0) tLp.leftMargin = Ui.dp(this, 16);
                puRow.addView(tile, tLp);
            }
        }
        LinearLayout puCenter = new LinearLayout(this);
        puCenter.setOrientation(LinearLayout.VERTICAL);
        puCenter.setGravity(Gravity.CENTER);
        GradientDrawable pcBg = new GradientDrawable();
        pcBg.setShape(GradientDrawable.OVAL);
        pcBg.setColor(P_PANEL);
        pcBg.setStroke(Ui.dp(this, 2), ACC);
        puCenter.setBackground(pcBg);
        TextView pcName = heroText("TMDB", 19, Color.WHITE, true);
        pcName.setGravity(Gravity.CENTER);
        puCenter.addView(pcName);
        TextView pcSub = heroText("资料库", 13, P_MUTED, false);
        pcSub.setGravity(Gravity.CENTER);
        puCenter.addView(pcSub);
        FrameLayout.LayoutParams pcLp = new FrameLayout.LayoutParams(
                Ui.dp(this, 96), Ui.dp(this, 96), Gravity.CENTER);
        puzzle.addView(puCenter, pcLp);

        tmdbGroup("功能", null, null);
        tmdbSwitch("启用 TMDB 集成", "视频详情页显示 TMDB 剧情、演员等信息",
                integration, true, 0, () -> {
                    dTmdbIntegration = !dTmdbIntegration;
                    if (!dTmdbIntegration) dTmdbInline = false;
                    rebuildKeepFocus("TMDB 配置");
                });
        tmdbSwitch("详情页内联播放",
                integration ? "在 TMDB 详情页内预加载视频，当前页面直接播放和选集"
                        : "需先启用 TMDB 集成",
                integration && dTmdbInline, integration, 0, () -> {
                    dTmdbInline = !dTmdbInline;
                    rebuildKeepFocus("TMDB 配置");
                });
        tmdbSwitch("详情页样式二", "切换到沉浸式布局",
                dTmdbStyle2, true, 0, () -> {
                    dTmdbStyle2 = !dTmdbStyle2;
                    rebuildKeepFocus("TMDB 配置");
                });
        tmdbSwitch("自动刮削",
                integration ? "列表加载完后台匹配 TMDB，匹配成功的点开直接进 TMDB 详情页"
                        : "需先启用 TMDB 集成",
                dTmdbAutoScrape, integration, 0, () -> {
                    dTmdbAutoScrape = !dTmdbAutoScrape;
                    rebuildKeepFocus("TMDB 配置");
                });
        tmdbSwitch("智能匹配片头片尾",
                integration ? "向第三方发送影视编号、季集及时长。回顾、片头、片尾倒计时 5 秒后跳过，可点 × 取消"
                        : "需先启用 TMDB 集成",
                dTmdbSegments, integration, 0, () -> {
                    dTmdbSegments = !dTmdbSegments;
                    Hawk.put("tmdbSegmentMatchEnabled", dTmdbSegments);
                    rebuildKeepFocus("TMDB 配置");
                });
        tmdbSwitch("失败静默跳过",
                integration ? "TMDB 匹配失败时不弹窗提示，直接打开视频详情页"
                        : "需先启用 TMDB 集成",
                dTmdbSilent, integration, 0, () -> {
                    dTmdbSilent = !dTmdbSilent;
                    Hawk.put("tmdbSilentSkipEnabled", dTmdbSilent);
                    rebuildKeepFocus("TMDB 配置");
                });
        tmdbSwitch("播放水印",
                integration ? "全屏播放控件隐藏后显示影片 Logo，可调位置、大小和深浅；没有 Logo 的不显示"
                        : "需先启用 TMDB 集成",
                dTmdbWatermark, integration, 0, () -> {
                    dTmdbWatermark = !dTmdbWatermark;
                    rebuildKeepFocus("TMDB 配置");
                });
        if (integration && dTmdbWatermark) {
            addText("效果预览", 13, palette()[3]);
            FrameLayout box = new FrameLayout(this);
            GradientDrawable boxBg = new GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{P_HERO, P_CARD}); // 预览底跟主题
            boxBg.setCornerRadius(Ui.dp(this, Ui.cornerDp(12)));
            box.setBackground(boxBg);
            String logoUrl = tmdbPreviewLogoUrl();
            if (logoUrl.isEmpty()) {
                TextView tv = Ui.text(this, "还没有匹配到带 Logo 的影片，播放时以实际影片为准",
                        12, P_MUTED);
                tv.setGravity(Gravity.CENTER);
                tv.setPadding(Ui.dp(this, 20), 0, Ui.dp(this, 20), 0);
                box.addView(tv, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
            } else {
                ImageView iv = new ImageView(this);
                iv.setAdjustViewBounds(true);
                iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                box.addView(iv);
                tmdbPreviewLogo = iv;
                updateTmdbPreview();
                try {
                    Ui.loadDirectImage(this, iv, logoUrl,
                            Ui.imgDim(Ui.dp(this, 320)),
                            Ui.imgDim(Ui.dp(this, 112)), null);
                } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
            }
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 112));
            blp.topMargin = Ui.dp(this, 6);
            paneArea.addView(box, blp);
            addText("水印位置", 13, palette()[3]);
            tmdbChips(new String[][]{{"左下", "0"}, {"左上", "1"}, {"右下", "2"}, {"右上", "3"}},
                    String.valueOf(dTmdbWmCorner), v -> {
                        dTmdbWmCorner = Integer.parseInt(v);
                        rebuildKeepFocus("TMDB 配置");
                    });
            tmdbSlider("水印大小", "Logo 显示高度", 24, 96, dTmdbWmSize, " dp", v -> {
                dTmdbWmSize = v;
                updateTmdbPreview();
            });
            tmdbSlider("水印深浅", "数值越大越清楚，越小越淡", 10, 100, dTmdbWmAlpha, "%", v -> {
                dTmdbWmAlpha = v;
                updateTmdbPreview();
            });
        }
        int[] matchCount = tmdbMatchCount();
        tmdbSourceMatchFocusIndex = rightRows.size();
        addRow(new Row("站源匹配管理",
                "已启用 " + matchCount[0] + " / " + matchCount[1] + " ›",
                this::showTmdbSourceMatch));

        tmdbGroup("访问令牌（Access Token）", null, null);
        addText("在 TMDB 官网「设置 → API」申请，填 API Read Access Token（以 eyJ 开头）。",
                12.5f, palette()[3]);
        tmdbTokenInput = tmdbInputRow("以 eyJ 开头的长字符串", dTmdbToken, true,
                dTmdbTokenVisible, !dTmdbTokenVisible,
                dTmdbTokenVisible ? "隐藏 Token" : "显示 Token", () -> {
                    dTmdbTokenVisible = !dTmdbTokenVisible;
                    rebuildKeepFocus("TMDB 配置");
                }, s -> dTmdbToken = s);

        tmdbGroup("MDBList 接口密钥（API Key）", null, null);
        addText("选填。样式二详情可显示多个平台的评分和票数，留空或没有匹配时显示原 TMDB 评分。",
                12.5f, palette()[3]);
        tmdbInputRow("输入 MDBList API Key", dTmdbMdbKey, true, dTmdbMdbVisible, true,
                dTmdbMdbVisible ? "隐藏 Key" : "显示 Key", () -> {
                    dTmdbMdbVisible = !dTmdbMdbVisible;
                    rebuildKeepFocus("TMDB 配置");
                }, s -> dTmdbMdbKey = s);

        tmdbGroup("代理", null, null);
        addText("国内网络需设置代理才能访问 TMDB，留空使用官方地址。", 12.5f, palette()[3]);
        addText("接口代理", 13, palette()[3]);
        tmdbInputRow("https://api.tmdb.org", dTmdbApiProxy, false, true, true, "清空", () -> {
            dTmdbApiProxy = "";
            rebuildKeepFocus("TMDB 配置");
        }, s -> dTmdbApiProxy = s);
        tmdbChips(new String[][]{
                        {"官方地址", "https://api.themoviedb.org"},
                        {"Proxy 1", "https://api.tmdb.org"},
                        {"Proxy 2", "https://tmdb.nastool.org"}},
                dTmdbApiProxy, v -> {
                    dTmdbApiProxy = v;
                    rebuildKeepFocus("TMDB 配置");
                });
        addText("图片代理", 13, palette()[3]);
        tmdbInputRow("https://images.tmdb.org/t/p", dTmdbImgProxy, false, true, true, "清空", () -> {
            dTmdbImgProxy = "";
            rebuildKeepFocus("TMDB 配置");
        }, s -> dTmdbImgProxy = s);
        tmdbChips(new String[][]{
                        {"官方地址", "https://image.tmdb.org/t/p"},
                        {"Proxy 1", "https://images.tmdb.org/t/p"},
                        {"Proxy 2", "https://img.nastool.org/t/p"}},
                dTmdbImgProxy, v -> {
                    dTmdbImgProxy = v;
                    rebuildKeepFocus("TMDB 配置");
                });

        addRow(new Row("测试连接", "用当前填写测试 ›", this::testTmdb));

        if (tmdbConfirmClear) {
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setBackground(cardBg(128, 14));
            card.setPadding(Ui.dp(this, ROW_TEXT_INSET_DP), Ui.dp(this, 14),
                    Ui.dp(this, PAD_DP), Ui.dp(this, 14));
            TextView ask = Ui.text(this, "清除配置？", 16, Ui.TEXT);
            ask.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            card.addView(ask);
            TextView body = Ui.text(this,
                    "清空 Access Token、MDBList API Key 和 API / 图片代理。功能开关和站源匹配记录保留。",
                    13, palette()[3]);
            body.setSingleLine(false);
            LinearLayout.LayoutParams bodyLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            bodyLp.topMargin = Ui.dp(this, 6);
            card.addView(body, bodyLp);
            LinearLayout btns = new LinearLayout(this);
            btns.setOrientation(LinearLayout.HORIZONTAL);
            Button clear = Ui.capsule(this, "清除");
            clear.setTag("tmdbH");
            clear.setBackground(cardBg(128, 14));
            clear.setTextColor(rowTextColor(alphaColor(C_DANGER, 200)));
            clear.setTextSize(Ui.sp(this, 15));
            clear.setOnClickListener(v -> clearTmdbConfig());
            btns.addView(clear, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            rightRows.add(clear);
            tmdbConfirmClearBtn = clear;
            Button cancel = Ui.capsule(this, "取消");
            cancel.setTag("tmdbH");
            cancel.setBackground(cardBg(128, 14));
            cancel.setTextColor(rowTextColor(Color.WHITE));
            cancel.setTextSize(Ui.sp(this, 15));
            cancel.setOnClickListener(v -> {
                tmdbConfirmClear = false;
                buildRight("TMDB 配置");
                if (tmdbClearBtn != null) {
                    tmdbClearBtn.requestFocus();
                    scrollRightTo(tmdbClearBtn);
                }
            });
            LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            cancelLp.leftMargin = Ui.dp(this, 10);
            btns.addView(cancel, cancelLp);
            rightRows.add(cancel);
            LinearLayout.LayoutParams btnsLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            btnsLp.topMargin = Ui.dp(this, 12);
            card.addView(btns, btnsLp);
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cardLp.topMargin = Ui.dp(this, 14);
            paneArea.addView(card, cardLp);
        }

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        Button clearBtn = Ui.capsule(this, "清除配置");
        clearBtn.setTag("tmdbH");
        clearBtn.setBackground(cardBg(128, 14));
        clearBtn.setTextColor(rowTextColor(alphaColor(C_DANGER, 200)));
        clearBtn.setTextSize(Ui.sp(this, 15));
        clearBtn.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 12),
                Ui.dp(this, PAD_DP), Ui.dp(this, 12));
        clearBtn.setOnClickListener(v -> {
            tmdbConfirmClear = true;
            buildRight("TMDB 配置");
            if (tmdbConfirmClearBtn != null) {
                tmdbConfirmClearBtn.requestFocus();
                scrollRightTo(tmdbConfirmClearBtn);
            }
        });
        bottom.addView(clearBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        rightRows.add(clearBtn);
        tmdbClearBtn = clearBtn;
        Button saveBtn = Ui.capsule(this, "保存配置");
        saveBtn.setTag("tmdbH");
        saveBtn.setBackground(cardBg(128, 14));
        saveBtn.setTextColor(rowTextColor(Color.WHITE));
        saveBtn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        saveBtn.setTextSize(Ui.sp(this, 15));
        saveBtn.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 12),
                Ui.dp(this, PAD_DP), Ui.dp(this, 12));
        saveBtn.setOnClickListener(v -> saveTmdbConfig());
        LinearLayout.LayoutParams saveLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f);
        saveLp.leftMargin = Ui.dp(this, 12);
        bottom.addView(saveBtn, saveLp);
        rightRows.add(saveBtn);
        LinearLayout.LayoutParams bottomLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bottomLp.topMargin = Ui.dp(this, 18);
        bottomLp.bottomMargin = Ui.dp(this, 8);
        paneArea.addView(bottom, bottomLp);
    }

    private int[] tmdbMatchCount() {
        int enabled = 0, total = 0;
        try {
            List<SourceBean> list = ApiConfig.get().getSourceBeanList();
            JSONObject map;
            try {
                map = new JSONObject(Prefs.str("t4_tmdb_match_config", "{}"));
            } catch (Throwable e) {
                map = new JSONObject();
            }
            if (list != null) {
                total = list.size();
                for (SourceBean b : list) {
                    if (b != null && map.optBoolean(b.getKey(), true)) enabled++;
                }
            }
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        return new int[]{enabled, total};
    }

    private void saveTmdbConfig() {
        // 令牌留空保存 = 清空令牌（扫码勾清空也走这里），不许「请填写」拦住
        String token = dTmdbToken.trim();
        boolean ok = token.isEmpty()
                ? Hawk.delete("tmdbAccessToken")
                : Hawk.put("tmdbAccessToken", token);
        String mdbKey = MdbRatings.sanitizeKey(dTmdbMdbKey);
        ok &= mdbKey.isEmpty() ? Hawk.delete("tmdbMdbListApiKey")
                : Hawk.put("tmdbMdbListApiKey", mdbKey);
        ok &= Hawk.put("tmdbApiProxy", dTmdbApiProxy.trim());
        ok &= Hawk.put("tmdbImageProxy", dTmdbImgProxy.trim());
        ok &= Hawk.put("tmdbIntegrationEnabled", dTmdbIntegration);
        ok &= Hawk.put("tmdbDisableDetailJump", dTmdbIntegration && dTmdbInline);
        ok &= Hawk.put("tmdbInlinePlaybackStyle2Enabled", dTmdbStyle2);
        ok &= Hawk.put("tmdbAutoScrapeEnabled", dTmdbAutoScrape);
        ok &= Hawk.put("tmdbSilentSkipEnabled", dTmdbSilent);
        ok &= Hawk.put("tmdbSegmentMatchEnabled", dTmdbSegments);
        ok &= Hawk.put("tmdbPlayerWatermark", dTmdbWatermark);
        ok &= Hawk.put("tmdbPlayerWatermarkCorner", dTmdbWmCorner);
        ok &= Hawk.put("tmdbPlayerWatermarkSize", dTmdbWmSize);
        ok &= Hawk.put("tmdbPlayerWatermarkAlpha", dTmdbWmAlpha);
        if (!ok) {
            setStatus("保存失败，没存上，再试一次。");
            return;
        }
        if (!mdbKey.isEmpty()) {
            // 保存即实测 MDBList：填了不显示时当场知道是 Key 错还是连不上
            new Thread(() -> {
                org.json.JSONArray r = MdbRatings.loadDetail(this, 1396, false, mdbKey);
                String msg = r.length() > 0 ? "MDBList 已接通，评分可显示"
                        : "MDBList 没拉到：" + (MdbRatings.lastError.isEmpty()
                                ? "无数据" : MdbRatings.lastError);
                runOnUiThread(() -> statusOnPane("TMDB 配置", msg));
            }, "mdb-test").start();
        }
        markChanged();
        backToLeft(); // A 保存后返回设置列表
        setStatus(token.isEmpty() ? "配置已保存，令牌已清空" : "配置已保存");
    }

    private void clearTmdbConfig() {
        // 照 A TmdbStore.clearConfig：只清 Token/MDBList/代理 + 智能匹配，开关与匹配记录保留
        Hawk.put("tmdbSegmentMatchEnabled", false);
        Hawk.delete("tmdbMdbListApiKey");
        Hawk.delete("tmdbAccessToken");
        Hawk.delete("tmdbApiProxy");
        Hawk.delete("tmdbImageProxy");
        dTmdbToken = "";
        dTmdbMdbKey = "";
        dTmdbApiProxy = "";
        dTmdbImgProxy = "";
        dTmdbSegments = false;
        tmdbConfirmClear = false;
        buildRight("TMDB 配置");
        setStatus("配置已清除");
        if (tmdbClearBtn != null) {
            tmdbClearBtn.requestFocus();
            scrollRightTo(tmdbClearBtn);
        }
    }

    private void testTmdb() {
        String token = dTmdbToken.trim();
        if (token.isEmpty()) { setStatus("先填写 Access Token。"); return; }
        setStatus("正在测试 TMDB 连接…");
        String proxy = dTmdbApiProxy.trim();
        new Thread(() -> {
            String msg;
            try {
                String base = proxy.isEmpty() ? "https://api.themoviedb.org"
                        : proxy.replaceAll("/+$", "");
                HttpURLConnection conn = (HttpURLConnection)
                        new URL(base + "/3/configuration").openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);
                conn.setRequestProperty("Authorization", "Bearer " + token);
                int code = conn.getResponseCode();
                conn.disconnect();
                msg = code == 200 ? "TMDB 连接成功，Token 有效。"
                        : "TMDB 返回 " + code + "，检查 Token 或代理。";
            } catch (Throwable e) {
                msg = "TMDB 连接失败：" + e.getClass().getSimpleName();
            }
            String m = msg;
            main.post(() -> statusOnPane("TMDB 配置", m));
        }, "tmdb-test").start();
    }

    // ------------------------------------------------------------ 播放设置 / 弹幕外观 / 主题
    private static final float[] SPEEDS = {0.75f, 1f, 1.25f, 1.5f, 2f};

    private String speedLabel(float s) {
        return String.format(Locale.ROOT, s == Math.round(s) ? "%.1f×" : "%.2f×", s)
                .replace("0×", "×");
    }

    private List<Row> playbackRows() {
        List<Row> rows = new ArrayList<>();
        String kernel = Prefs.str("ysc_player_kernel", "exo");
        int kernelIdx = "ijk".equals(kernel) ? 1 : ("mpv".equals(kernel) ? 2 : 0);
        String[] kernelNames = {"EXO", "IJK", "MPV"};
        rows.add(new Row("播放内核", kernelNames[kernelIdx] + " ›", () ->
                showChoice("播放内核", kernelNames, kernelIdx, pick -> {
                    Hawk.put("ysc_player_kernel", pick == 1 ? "ijk" : (pick == 2 ? "mpv" : "exo"));
                    // 内核行没挂 choices 就地更新：标 stale 强制重建面板，
                    // 否则复用缓存仍显示旧内核（如切了 IJK/MPV 还显示 EXO，与 LUT 同修）
                    stalePanes.add("播放设置");
                    backToRightList();
                    setStatus("播放内核：" + kernelNames[pick]);
                })));
        // LUT 调色（MPV 内核生效，与手机端同风格）：风格 + 强度
        String lutStyle = YscLut.style();
        int lutIdx = 0;
        for (int i = 0; i < YscLut.STYLE_KEYS.length; i++)
            if (YscLut.STYLE_KEYS[i].equals(lutStyle)) lutIdx = i;
        final int curLutIdx = lutIdx;
        rows.add(new Row("LUT 调色", YscLut.label() + " ›", () ->
                showChoice("LUT 调色（MPV 内核）", YscLut.STYLE_NAMES, curLutIdx, pick -> {
                    Hawk.put("ysc_lut_style", YscLut.STYLE_KEYS[pick]);
                    // LUT 行没挂 choices 就地更新、强度行还随开关增减：
                    // 标 stale 强制重建面板，否则复用缓存仍显示旧值（如选了调色还显示关闭）
                    stalePanes.add("播放设置");
                    backToRightList();
                    setStatus("LUT 调色：" + YscLut.STYLE_NAMES[pick] + "，MPV 播放时生效");
                })));
        if (!"off".equals(lutStyle)) {
            float[] lutLevels = {0.25f, 0.5f, 0.75f, 1f};
            String[] lutLevelNames = {"25%", "50%", "75%", "100%"};
            int lutLevelIdx = 3;
            for (int i = 0; i < lutLevels.length; i++)
                if (Math.abs(lutLevels[i] - YscLut.intensity()) < Math.abs(lutLevels[lutLevelIdx] - YscLut.intensity()))
                    lutLevelIdx = i;
            final int curLutLevelIdx = lutLevelIdx;
            rows.add(new Row("LUT 强度", lutLevelNames[lutLevelIdx] + " ›", () ->
                    showChoice("LUT 强度", lutLevelNames, curLutLevelIdx, pick -> {
                        Hawk.put("ysc_lut_intensity", lutLevels[pick]);
                        stalePanes.add("播放设置");
                        backToRightList();
                        setStatus("LUT 强度：" + lutLevelNames[pick]);
                    })));
        }
        Float sp = Hawk.get(HawkConfig.PLAY_SPEED, 1f);
        float speed = sp == null ? 1f : sp;
        int speedIdx = 1;
        for (int i = 0; i < SPEEDS.length; i++)
            if (Math.abs(SPEEDS[i] - speed) < Math.abs(SPEEDS[speedIdx] - speed)) speedIdx = i;
        final int curSpeedIdx = speedIdx;
        String[] speedNames = new String[SPEEDS.length];
        for (int i = 0; i < SPEEDS.length; i++) speedNames[i] = speedLabel(SPEEDS[i]);
        rows.add(new Row("默认倍速", speedLabel(speed) + " ›", () ->
                showChoice("默认倍速", speedNames, curSpeedIdx, pick -> {
                    Hawk.put(HawkConfig.PLAY_SPEED, SPEEDS[pick]);
                    backToRightList();
                    setStatus("默认倍速 " + speedLabel(SPEEDS[pick]));
                })).choices(speedNames, curSpeedIdx, pick -> {
                    Hawk.put(HawkConfig.PLAY_SPEED, SPEEDS[pick]);
                    
                    setStatus("默认倍速 " + speedLabel(SPEEDS[pick]));
                }));
        boolean autoNext = Prefs.bool("mobile_auto_next", true);
        rows.add(new Row("自动播放下一集", onOff(autoNext), () -> {
            Hawk.put("mobile_auto_next", !autoNext);
            rebuildKeepFocus("播放设置");
        }));
        boolean nextPreload = Prefs.bool("mobile_next_preload", true);
        rows.add(new Row("下一集预加载", onOff(nextPreload), () -> {
            Hawk.put("mobile_next_preload", !nextPreload);
            rebuildKeepFocus("播放设置");
            setStatus("下一集预加载" + (!nextPreload ? "已开：快播完提前解析下一集地址" : "已关"));
        }));
        if (nextPreload) {
            boolean nextPrecache = Prefs.bool("mobile_next_precache", true);
            rows.add(new Row("下一集预缓存", onOff(nextPrecache), () -> {
                Hawk.put("mobile_next_precache", !nextPrecache);
                rebuildKeepFocus("播放设置");
                setStatus("下一集预缓存" + (!nextPrecache ? "已开：提前缓冲下一集开头" : "已关"));
            }));
            if (nextPrecache) {
                Integer lv = Hawk.get("mobile_next_precache_level", 1);
                int level = Math.max(0, Math.min(2, lv == null ? 1 : lv));
                String[] levelNames = {"轻量 15秒/16MB", "标准 30秒/32MB", "充裕 60秒/64MB"};
                rows.add(new Row("预缓存量", levelNames[level] + " ›", () ->
                        showChoice("预缓存量", levelNames, level, pick -> {
                            Hawk.put("mobile_next_precache_level", pick);
                            backToRightList();
                            setStatus("预缓存量：" + levelNames[pick]);
                        })).choices(levelNames, level, pick -> {
                            Hawk.put("mobile_next_precache_level", pick);
                            
                            setStatus("预缓存量：" + levelNames[pick]);
                        }));
                boolean nextSeamless = Prefs.bool("mobile_next_seamless", true);
                rows.add(new Row("无缝衔播", onOff(nextSeamless && autoNext), () -> {
                    // 照 A：自动播放下一集关着时无缝行禁用，点了不翻开关
                    if (!autoNext) {
                        setStatus("需先开启「自动播放下一集」；本集最后一帧直连下一集首帧");
                        return;
                    }
                    Hawk.put("mobile_next_seamless", !nextSeamless);
                    rebuildKeepFocus("播放设置");
                    setStatus("无缝衔播" + (!nextSeamless
                            ? "已开：本集最后一帧直接接上下一集首帧，不黑屏不转圈"
                            : "已关"));
                }));
            }
        }
        // 播放失败自动换源（照上游 2.0.0 同键同档位，Koh 定默认开）：
        // 等待默认档起播 45 秒/缓冲 30 秒，其余档起播缓冲同秒数。
        boolean autoSwitch = Prefs.bool("mobile_auto_fallback", true);
        rows.add(new Row("播放失败自动换源", onOff(autoSwitch), () -> {
            Hawk.put("mobile_auto_fallback", !autoSwitch);
            rebuildKeepFocus("播放设置");
            setStatus("播放失败自动换源" + (!autoSwitch
                    ? "已开：先切换线路，再向其他可搜索站源查询同名影片并续播"
                    : "已关"));
        }));
        if (autoSwitch) {
            String[] waitOpts = {"DEFAULT", "SECONDS_15", "SECONDS_30",
                    "SECONDS_45", "SECONDS_60", "SECONDS_90", "SECONDS_120",
                    "ERROR_ONLY"};
            String[] waitNames = {"默认", "15 秒", "30 秒", "45 秒",
                    "60 秒", "90 秒", "120 秒", "仅报错时换源"};
            String waitCur = Prefs.str("mobile_fallback_wait", "DEFAULT");
            int waitIdxTmp = 0;
            for (int i = 0; i < waitOpts.length; i++)
                if (waitOpts[i].equals(waitCur)) waitIdxTmp = i;
            final int waitIdx = waitIdxTmp;
            rows.add(new Row("自动换源等待时间", waitNames[waitIdx] + " ›", () ->
                    showChoice("自动换源等待时间", waitNames, waitIdx, pick -> {
                        Hawk.put("mobile_fallback_wait", waitOpts[pick]);
                        backToRightList();
                        setStatus("自动换源等待时间：" + waitNames[pick]);
                    })).choices(waitNames, waitIdx, pick -> {
                        Hawk.put("mobile_fallback_wait", waitOpts[pick]);
                        setStatus("自动换源等待时间：" + waitNames[pick]);
                    }));
        }
        boolean autoSkipSeg = Prefs.bool("tmdbSegmentMatchEnabled", false);
        rows.add(new Row("自动跳片头片尾", onOff(autoSkipSeg), () -> {
            boolean now = !Prefs.bool("tmdbSegmentMatchEnabled", false);
            Hawk.put("tmdbSegmentMatchEnabled", now);
            rebuildKeepFocus("播放设置");
            setStatus(now ? "自动跳片头片尾已开：智能匹配和手动设的都到点自动跳"
                    : "自动跳片头片尾已关：智能和手动设的都不自动跳");
        }));
        boolean resume = Prefs.bool("mobile_resume_progress", true);
        rows.add(new Row("记忆播放进度", onOff(resume), () -> {
            Hawk.put("mobile_resume_progress", !resume);
            rebuildKeepFocus("播放设置");
        }));
        Integer step = Hawk.get("mobile_seek_step", 10);
        int seek = step == null ? 10 : step;
        int[] seekOpts = {5, 10, 15, 30, 60};
        int seekIdxTmp = 1;
        for (int i = 0; i < seekOpts.length; i++) if (seekOpts[i] == seek) seekIdxTmp = i;
        final int seekIdx = seekIdxTmp;
        rows.add(new Row("快进快退步长", seek + " 秒 ›", () ->
                showChoice("快进快退步长", new String[]{"5 秒", "10 秒", "15 秒", "30 秒", "60 秒"},
                        seekIdx, pick -> {
                            Hawk.put("mobile_seek_step", seekOpts[pick]);
                            backToRightList();
                            setStatus("快进/快退 " + seekOpts[pick] + " 秒");
                        })).choices(new String[]{"5 秒", "10 秒", "15 秒", "30 秒", "60 秒"}, seekIdx, pick -> {
                            Hawk.put("mobile_seek_step", seekOpts[pick]);
                            
                            setStatus("快进/快退 " + seekOpts[pick] + " 秒");
                        }));
        Integer buf = Hawk.get(HawkConfig.EXO_BUFFER_MODE, 0);
        String[] bufNames = {"标准", "快速起播", "流畅优先"};
        int bufIdx = buf == null ? 0 : Math.max(0, Math.min(2, buf));
        rows.add(new Row("缓冲策略", bufNames[bufIdx] + " ›", () ->
                showChoice("缓冲策略", bufNames, bufIdx, pick -> {
                    Hawk.put(HawkConfig.EXO_BUFFER_MODE, pick);
                    backToRightList();
                    setStatus("缓冲策略已保存，下次起播生效。");
                })).choices(bufNames, bufIdx, pick -> {
                    Hawk.put(HawkConfig.EXO_BUFFER_MODE, pick);
                    
                    setStatus("缓冲策略已保存，下次起播生效。");
                }));
        Integer hist = Hawk.get(HawkConfig.HISTORY_NUM, 0);
        int histIdx = hist == null ? 0 : Math.max(0, Math.min(2, hist));
        String[] histNames = {HistoryHelper.getHistoryNumName(0),
                HistoryHelper.getHistoryNumName(1), HistoryHelper.getHistoryNumName(2)};
        rows.add(new Row("历史记录条数", histNames[histIdx] + " ›", () ->
                showChoice("历史记录条数", histNames, histIdx, pick -> {
                    Hawk.put(HawkConfig.HISTORY_NUM, pick);
                    backToRightList();
                })).choices(histNames, histIdx, pick -> {
                    Hawk.put(HawkConfig.HISTORY_NUM, pick);
                    
                }));
        rows.add(new Row("清除观看历史", "", () ->
                confirm("确定清除全部观看历史？删了不能恢复。", "确认清除", () -> clearLibrary(true))));
        rows.add(new Row("清除全部收藏", "", () ->
                confirm("确定清除全部收藏？删了不能恢复。", "确认清除", () -> clearLibrary(false))));
        rows.addAll(playbackExtraRows());
        return reorderRows(rows, "播放器界面", "Exo 渲染方式", "EXO 视频解码",
                "EXO 音频解码", "杜比视界输出", "FFmpeg 音频解码优先", "缓冲策略",
                "默认画面比例",
                "与其他应用互斥", "自动播放", "显示播放背景",
                "自动播放下一集", "下一集预加载", "下一集预缓存",
                "预缓存量", "无缝衔播", "播放失败自动换源", "自动换源等待时间", "自动跳片头片尾", "记忆播放进度", "记忆播放倍速",
                "弹幕提示", "集号匹配规则",
                "默认倍速", "快进快退步长", "长按倍速",
                "历史记录条数", "清除观看历史", "清除全部收藏",
                "恢复默认播放设置");
    }

    private void clearLibrary(boolean history) {
        new Thread(() -> {
            boolean ok = true;
            try {
                if (history) AppDataManager.get().getVodRecordDao()
                        .deleteAll(RoomDataManger.currentHistoryApi());
                else AppDataManager.get().getVodCollectDao().deleteAll();
            } catch (Throwable e) { ok = false; }
            boolean done = ok;
            main.post(() -> finishAsyncForm("播放设置",
                    done ? (history ? "观看历史已清除。" : "收藏已清除。") : "清除失败。"));
        }, "settings-clear").start();
    }

    /** 切换后行数/其它行值会变的开关：必须整栏重建；其余开关就地翻视觉。 */
    private static final java.util.Set<String> STRUCTURAL_TOGGLES =
            new java.util.HashSet<>(java.util.Arrays.asList(
                    "下一集预加载", "下一集预缓存", "自动播放下一集", "无缝衔播",
                    "播放失败自动换源",
                    "启用剧集推荐", "记录详细运行日志",
                    "FFmpeg 音频解码优先", "弹幕默认开关", "保留模块品牌色",
                    "自动备份到 WebDAV"));

    private void rebuildKeepFocus(String name) {
        View cur = getCurrentFocus();
        RowTag tag = rowTag(cur);
        // 纯开关/勾选就地更新本行视觉，不整栏重建（掉帧修复）
        if (tag != null && tag.row != null
                && !STRUCTURAL_TOGGLES.contains(tag.row.title.trim())
                && name.equals(builtPane)
                && (tag.row.switchOn != null || tag.row.checkOn != null)) {
            if (tag.row.switchOn != null) {
                tag.row.switchOn = !tag.row.switchOn;
                if (tag.switchView != null) tag.switchView.setChecked(tag.row.switchOn);
            } else {
                tag.row.checkOn = !tag.row.checkOn;
                if (tag.checkView != null) tag.checkView.setChecked(tag.row.checkOn);
                if (tag.radioView != null) tag.radioView.setChecked(tag.row.checkOn);
            }
            markChangedKeepCurrent();
            return;
        }
        refreshLeftStatus();
        int keep = rightRows.indexOf(cur);
        buildRight(name);
        if (keep >= 0 && keep < rightRows.size()) {
            rightRows.get(keep).requestFocus();
            scrollRightTo(rightRows.get(keep));
        }
    }

    private List<Row> danmakuRows() {
        List<Row> rows = new ArrayList<>();
        boolean on = Prefs.bool(HawkConfig.DANMU_OPEN, true);
        rows.add(new Row("弹幕默认开关", onOff(on), () -> {
            Hawk.put(HawkConfig.DANMU_OPEN, !on);
            rebuildKeepFocus("弹幕外观");
        }));
        Float scale = Hawk.get(HawkConfig.DANMU_SIZE_SCALE, 0.8f);
        float sc = scale == null ? 1f : scale;
        float[] sizeVals = {0.8f, 1f, 1.25f};
        int sizeIdx = sc < 0.9f ? 0 : sc > 1.1f ? 2 : 1;
        rows.add(new Row("字号", new String[]{"小", "中", "大"}[sizeIdx] + " ›", () ->
                showChoice("弹幕字号", new String[]{"小", "中", "大"}, sizeIdx, pick -> {
                    Hawk.put(HawkConfig.DANMU_SIZE_SCALE, sizeVals[pick]);
                    backToRightList();
                })).choices(new String[]{"小", "中", "大"}, sizeIdx, pick -> {
                    Hawk.put(HawkConfig.DANMU_SIZE_SCALE, sizeVals[pick]);
                    
                }));
        Float alpha = Hawk.get(HawkConfig.DANMU_ALPHA, 0.9f);
        float al = alpha == null ? 1f : alpha;
        rows.add(new Row("不透明度", Math.round(al * 100) + "% ›", () ->
                showSliderPanel("弹幕不透明度", 10, 100, Math.round(al * 100), "%", pick -> {
                    Hawk.put(HawkConfig.DANMU_ALPHA, pick / 100f);
                    backToRightList();
                })).slider(10, 100, Math.round(al * 100), "%", pick -> {
                    Hawk.put(HawkConfig.DANMU_ALPHA, pick / 100f);
                    
                }));
        Float speed = Hawk.get(HawkConfig.DANMU_SPEED, 1.5f);
        float dsp = speed == null ? 1f : speed;
        float[] dspVals = {0.75f, 1f, 1.4f};
        int dspIdx = dsp < 0.9f ? 0 : dsp > 1.1f ? 2 : 1;
        rows.add(new Row("滚动速度", new String[]{"慢", "标准", "快"}[dspIdx] + " ›", () ->
                showChoice("弹幕滚动速度", new String[]{"慢", "标准", "快"}, dspIdx, pick -> {
                    Hawk.put(HawkConfig.DANMU_SPEED, dspVals[pick]);
                    backToRightList();
                })).choices(new String[]{"慢", "标准", "快"}, dspIdx, pick -> {
                    Hawk.put(HawkConfig.DANMU_SPEED, dspVals[pick]);
                    
                }));
        Integer lines = Hawk.get(HawkConfig.DANMU_MAX_LINE, 3);
        int ln = lines == null ? 8 : lines;
        int[] lineVals = {4, 8, 14};
        int lineIdx = ln <= 4 ? 0 : ln >= 12 ? 2 : 1;
        rows.add(new Row("显示区域", new String[]{"上半屏", "大半屏", "全屏"}[lineIdx] + " ›", () ->
                showChoice("弹幕显示区域", new String[]{"上半屏", "大半屏", "全屏"}, lineIdx, pick -> {
                    Hawk.put(HawkConfig.DANMU_MAX_LINE, lineVals[pick]);
                    backToRightList();
                })).choices(new String[]{"上半屏", "大半屏", "全屏"}, lineIdx, pick -> {
                    Hawk.put(HawkConfig.DANMU_MAX_LINE, lineVals[pick]);
                    
                }));
        boolean random = Prefs.bool(HawkConfig.DANMU_RANDOM_COLOR, false);
        rows.add(new Row("配色", (random ? "随机色" : "原色") + " ›", () ->
                showChoice("弹幕配色", new String[]{"原色", "随机色"}, random ? 1 : 0, pick -> {
                    DanmuHelper.setRandomColor(pick == 1);
                    backToRightList();
                })).choices(new String[]{"原色", "随机色"}, random ? 1 : 0, pick -> {
                    DanmuHelper.setRandomColor(pick == 1);
                    
                }));
        boolean bold = Prefs.bool(HawkConfig.DANMU_BOLD, false);
        rows.add(new Row("粗体", onOff(bold), () -> {
            DanmuHelper.setBold(!bold);
            rebuildKeepFocus("弹幕外观");
        }));
        String shellBase = Prefs.str("danmaku_shell_base", "");
        rows.add(new Row("壳子弹幕地址",
                shellBase == null || shellBase.trim().isEmpty()
                        ? "未填则用接口自带 ›" : shellBase.trim() + " ›",
                () -> startActivity(new android.content.Intent(this, YscQrActivity.class)
                        .putExtra("mode", "danmaku_shell"))));
        JSONArray logvar = logvarSources();
        rows.add(new Row("LogVar 弹幕地址", "添加地址 ›", () -> showLogvarEdit(-1)));
        if (logvar.length() == 0) {
            rows.add(new Row("尚未添加 LogVar 地址",
                    "不填也能用：LogVar > 壳子 > 接口自带。", null));
        }
        for (int i = 0; i < logvar.length(); i++) {
            final int idx = i;
            JSONObject o = logvar.optJSONObject(i);
            if (o == null) continue;
            rows.add(new Row("　" + o.optString("name", "LogVar 接口"),
                    o.optString("url") + " ›", () -> showLogvarEdit(idx)));
        }
        int stroke = Math.max(0, Math.min(8, Prefs.integer(HawkConfig.DANMU_STROKE, 3)));
        rows.add(new Row("描边宽度", (stroke == 0 ? "无" : String.valueOf(stroke)) + " ›", () ->
                showSliderPanel("弹幕描边宽度（0 为无）", 0, 8, stroke, "", pick -> {
                    DanmuHelper.setStroke(pick);
                    backToRightList();
                })).slider(0, 8, stroke, "", pick -> {
                    DanmuHelper.setStroke(pick);
                    
                }));
        rows.addAll(danmakuExtraRows());
        return rows;
    }


    /** LogVar 地址列表（照 A LogvarSources）：键 mobile_logvar_sources [{id,name,url}]，
     *  旧单地址 danmu_api 尚未保存列表时迁移；保存后第一个同步回 danmu_api 供自动匹配。 */
    private JSONArray logvarSources() {
        String raw = Prefs.str("mobile_logvar_sources", "");
        if (!raw.trim().isEmpty()) {
            try {
                return new JSONArray(raw);
            } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        }
        JSONArray out = new JSONArray();
        String legacy = normalizeLogvarUrl(Prefs.str(HawkConfig.DANMU_API, ""));
        if (legacy != null) {
            try {
                out.put(new JSONObject().put("id", "custom")
                        .put("name", "自定义接口").put("url", legacy));
            } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        }
        return out;
    }

    private String normalizeLogvarUrl(String value) {
        if (value == null) return null;
        String text = value.trim();
        // 只填域名也行：没写协议按 https 补，带不带尾斜杠下面统一去掉
        if (text.startsWith("//")) text = "https:" + text;
        else if (!text.isEmpty() && !text.contains("://")) text = "https://" + text;
        text = text.replaceAll("/+$", "");
        if (text.endsWith("/87654321")) {
            text = text.substring(0, text.length() - "/87654321".length())
                    .replaceAll("/+$", "");
        }
        try {
            java.net.URI uri = new java.net.URI(text);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if ((scheme.equals("http") || scheme.equals("https"))
                    && uri.getHost() != null && !uri.getHost().isEmpty()
                    && uri.getRawQuery() == null && uri.getRawFragment() == null) {
                return text;
            }
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        return null;
    }

    private void saveLogvarSources(JSONArray sources) {
        Hawk.put("mobile_logvar_sources", sources.toString());
        JSONObject first = sources.optJSONObject(0);
        Hawk.put(HawkConfig.DANMU_API, first == null ? "" : first.optString("url", ""));
    }

    private int logvarTestSeq;
    private int logvarTestingSeq;
    private String logvarTestingUrl;

    /** LogVar 保存后自动真测试：照弹幕实际用法拼搜索请求（DanmakuApi 同款
     *  根地址 + /api/v2/search/anime?keyword=），后台请求不卡界面、不抢焦点；
     *  结果走 setStatus，挂 4 秒自己消失。切页/又存新地址时旧结果作废。 */
    private void testLogvarAfterSave(String url) {
        if (url.equals(logvarTestingUrl)) {
            setStatus("已保存，正在测试弹幕地址…");
            return; // 同一个地址正在测，不重复测
        }
        final int seq = ++logvarTestSeq;
        logvarTestingSeq = seq;
        logvarTestingUrl = url;
        setStatus("已保存，正在测试弹幕地址…");
        new Thread(() -> {
            long start = System.currentTimeMillis();
            String msg;
            try {
                String testUrl = url + "/api/v2/search/anime?keyword="
                        + java.net.URLEncoder.encode("九重紫", "UTF-8");
                okhttp3.Request request = new okhttp3.Request.Builder()
                        .url(testUrl)
                        .header("Cache-Control", "no-cache")
                        .header("Pragma", "no-cache")
                        .build();
                okhttp3.OkHttpClient client =
                        com.github.tvbox.osc.util.OkGoHelper.getDefaultClient();
                if (client == null) client = com.github.catvod.net.OkHttp.client();
                client = client.newBuilder()
                        .callTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                        .build();
                try (okhttp3.Response response = client.newCall(request).execute()) {
                    long ms = System.currentTimeMillis() - start;
                    if (!response.isSuccessful()) {
                        msg = "弹幕地址不通：服务器返回错误码 HTTP " + response.code()
                                + "，用了 " + ms + "ms。地址已保存。";
                    } else {
                        String body = response.body() == null ? ""
                                : readCappedText(response.body().byteStream(),
                                        512 * 1024);
                        ms = System.currentTimeMillis() - start;
                        msg = logvarTestResult(body, ms);
                    }
                }
            } catch (Throwable e) {
                long ms = System.currentTimeMillis() - start;
                msg = logvarTestError(e, ms);
            }
            final String result = msg;
            main.post(() -> {
                if (seq == logvarTestingSeq) logvarTestingUrl = null;
                if (seq != logvarTestSeq) return; // 已切走/存了新地址，旧结果作废
                statusOnPane("弹幕外观", result);
            });
        }, "logvar-test").start();
    }

    private String logvarTestResult(String body, long ms) {
        try {
            JSONObject object = new JSONObject(body == null ? "" : body.trim());
            if (object.has("success")) {
                if (object.optBoolean("success")) {
                    return "弹幕地址通：" + ms + "ms 返回，已保存。";
                }
                String err = object.optString("errorMessage", "").trim();
                return "弹幕地址不通：服务返回错误"
                        + (err.isEmpty() ? "" : "（" + err + "）")
                        + "，用了 " + ms + "ms。地址已保存。";
            }
            if (object.optJSONArray("animes") != null
                    || object.optJSONArray("anime") != null
                    || object.optJSONArray("data") != null) {
                return "弹幕地址通：" + ms + "ms 返回，已保存。";
            }
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        return "弹幕地址不通：返回内容不对，不像弹幕服务，用了 " + ms + "ms。地址已保存。";
    }

    private String logvarTestError(Throwable e, long ms) {
        String tail = "，用了 " + ms + "ms。地址已保存。";
        if (e instanceof java.net.SocketTimeoutException
                || (e instanceof java.io.InterruptedIOException
                && String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT).contains("timeout"))) {
            return "弹幕地址不通：测试超时没返回，检查地址和网络" + tail;
        }
        if (e instanceof java.net.UnknownHostException) {
            return "弹幕地址不通：连不上，域名解析不了" + tail;
        }
        if (e instanceof javax.net.ssl.SSLException) {
            return "弹幕地址不通：连不上，证书或加密连接有问题" + tail;
        }
        if (e instanceof java.net.ConnectException) {
            return "弹幕地址不通：连不上服务器" + tail;
        }
        String detail = e.getMessage();
        if (TextUtils.isEmpty(detail)) detail = e.getClass().getSimpleName();
        return "弹幕地址不通：" + detail + tail;
    }

    private void showLogvarEdit(int idx) {
        JSONArray sources = logvarSources();
        JSONObject existing = idx >= 0 ? sources.optJSONObject(idx) : null;
        showForm(new String[]{"名称（选填）",
                        "LogVar 服务根地址 example.com（只填域名也行，保留密钥等路径，不要填完整请求链接）"},
                new String[]{existing == null ? "" : existing.optString("name"),
                        existing == null ? "" : existing.optString("url")},
                existing == null ? new String[]{"保存", "取消"}
                        : new String[]{"保存", "删除", "取消"}, r -> {
                    try {
                        if (existing != null && "1".equals(r[0])) {
                            JSONArray next = new JSONArray();
                            for (int i = 0; i < sources.length(); i++) {
                                if (i != idx) next.put(sources.get(i));
                            }
                            saveLogvarSources(next);
                            logvarTestSeq++; // 删除不测，正在测的旧结果也作废
                            logvarTestingUrl = null;
                            backToRightList();
                            setStatus("LogVar 地址已删除。");
                            return;
                        }
                        if (!"0".equals(r[0])) { backToRightList(); return; }
                        String url = normalizeLogvarUrl(r[2]);
                        if (url == null) {
                            setStatus("请填写有效的服务根地址，如 https://example.com");
                            return;
                        }
                        for (int i = 0; i < sources.length(); i++) {
                            JSONObject o = sources.optJSONObject(i);
                            if (o != null && i != idx && url.equals(o.optString("url"))) {
                                setStatus("该地址已存在");
                                return;
                            }
                        }
                        JSONObject entry = existing == null ? new JSONObject() : existing;
                        if (existing == null) {
                            entry.put("id", java.util.UUID.randomUUID().toString());
                        }
                        entry.put("name", r[1].trim().isEmpty() ? "LogVar 接口" : r[1].trim());
                        entry.put("url", url);
                        if (existing == null) sources.put(entry);
                        saveLogvarSources(sources);
                        backToRightList();
                        testLogvarAfterSave(url);
                    } catch (Throwable e) {
                        setStatus("保存失败：" + e.getMessage());
                    }
                });
    }

    private List<Row> themeRows() {
        List<Row> rows = new ArrayList<>();
        int cur = Ui.themeIndex();
        String[] desc = {"现行 · 冷静蓝灰", "纯黑底 · 琥珀点缀", "深绿底 · 翡翠强调", "酒红底 · 玫瑰强调"};
        for (int i = 0; i < Ui.THEME_NAMES.length; i++) {
            final int idx = i;
            rows.add(new Row(Ui.THEME_NAMES[i], "", () -> {
                if (!putThemeValue("fluentTheme", Prefs.FLUENT_THEMES[idx])
                        || !Hawk.put("native_theme", idx)) {
                    themeSaveFailed();
                    return;
                }
                Ui.applyTheme();
                markChanged();
                recreateKeepingPlace(null);
            }).kind(ROW_API).sub(desc[i], i == cur));
        }
        rows.addAll(themeExtraRows());
        return rows;
    }

    // ------------------------------------------------------------ 追剧推荐 / 追更与剧评
    private List<Row> recommendRows() {
        List<Row> rows = new ArrayList<>();
        boolean enabled = Prefs.bool("recommendCalendarEnabled", false);
        rows.add(new Row("启用剧集推荐", onOff(enabled), () -> {
            Hawk.put("recommendCalendarEnabled", !enabled);
            rebuildKeepFocus("追剧推荐");
            setStatus(!enabled ? "推荐已开启" : "推荐已关闭");
        }));
        if (!enabled) return rows; // 照 A：关闭时只显启用行
        String bound = Prefs.str("recommendBoundSourceName", "");
        rows.add(new Row("绑定站源", bound.isEmpty() ? "未绑定 ›" : bound + " ›", () -> {
            List<SourceBean> list = ApiConfig.get().getSourceBeanList();
            if (list == null || list.isEmpty()) { setStatus("还没加载接口。"); return; }
            mode = MODE_RIGHT;
            clearRightTransient();
            rightRows.clear();
            addRow(new Row("选择绑定站源", "", null));
            addRow(new Row("搜索站源",
                    recommendFilter.isEmpty() ? "按名称筛选 ›"
                            : "「" + recommendFilter + "」›",
                    () -> showForm(new String[]{"站源名称关键词（留空看全部）"},
                            new String[]{recommendFilter},
                            new String[]{"筛选", "清除", "取消"}, r -> {
                                if ("0".equals(r[0])) recommendFilter = r[1];
                                else if ("1".equals(r[0])) recommendFilter = "";
                                backToRightList();
                            })));
            addRow(new Row("解除绑定", "", () -> {
                Hawk.put("recommendBoundSourceKey", "");
                Hawk.put("recommendBoundSourceName", "");
                backToRightList();
                setStatus("已解除绑定。");
            }));
            int shownBind = 0;
            int matchedBind = 0;
            for (SourceBean b : list) {
                if (b == null || TextUtils.isEmpty(b.getName())) continue;
                if (!recommendFilter.isEmpty() && !b.getName().toLowerCase(Locale.ROOT)
                        .contains(recommendFilter.toLowerCase(Locale.ROOT))) continue;
                matchedBind++;
                if (shownBind >= 80) continue;
                shownBind++;
                addRow(new Row(b.getName(), "", () -> {
                    Hawk.put("recommendBoundSourceKey", b.getKey());
                    Hawk.put("recommendBoundSourceName", b.getName());
                    backToRightList();
                    setStatus("已绑定：" + b.getName());
                }).icon("源", 0xFFEC4899));
            }
            if (matchedBind > shownBind) {
                addRow(new Row("还有 " + (matchedBind - shownBind)
                        + " 个，用上方搜索筛选", "", null));
            }
            if (!rightRows.isEmpty()) rightRows.get(0).requestFocus();
        }));
        boolean startup = Prefs.bool("recommendStartupTab", false);
        rows.add(new Row("启动时显示推荐页", onOff(startup), () -> {
            Hawk.put("recommendStartupTab", !startup);
            rebuildKeepFocus("追剧推荐");
        }));
        return rows;
    }

    private List<Row> traktRows() {
        List<Row> rows = new ArrayList<>();
        JSONObject tokens = traktTokens();
        boolean connected = tokens != null && !tokens.optString("access").isEmpty();
        JSONObject user = null;
        try {
            user = new JSONObject(Prefs.str("trakt_user", "{}"));
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        String username = user == null ? "" : user.optString("username", "");
        rows.add(new Row("Trakt",
                connected ? (username.isEmpty() ? "已连接" : "@" + username
                        + (user.optBoolean("vip") ? " · VIP" : "")) : "未连接", null));
        if (!connected) {
            rows.add(new Row("用设备码连接", "在其他设备上输入代码 ›",
                    this::startTraktDeviceLogin));
            rows.add(new Row("说明",
                    "双向同步：Trakt 待看/历史/进度拉到本机，本机收藏/历史推到 Trakt。"
                            + "点连接后在其他设备输入设备码授权；也可以在手机扫码同步密钥里"
                            + "把已连接的 Trakt 同步过来。",
                    null));
        } else {
            long lastSync = Prefs.longVal("trakt_last_sync", 0);
            int watchlist = Prefs.integer("trakt_watchlist_count", -1);
            rows.add(new Row("双向同步",
                    (lastSync > 0 ? "上次同步 " + new SimpleDateFormat("MM-dd HH:mm",
                            Locale.ROOT).format(new Date(lastSync)) : "还没同步过")
                            + (watchlist >= 0 ? " · 待看 " + watchlist + " 部" : "") + " ›",
                    this::syncTraktNow));
            rows.add(new Row("断开连接", "", () ->
                    confirm("断开 Trakt？本机的追更会保留，Trakt 上的数据不受影响。",
                            "断开", this::disconnectTrakt)));
        }
        String proxy = Prefs.str("trakt_api_proxy", "");
        rows.add(new Row("Trakt 中转地址", proxy.isEmpty() ? "直连 ›" : proxy + " ›", () ->
                showForm(new String[]{"HTTPS 中转地址（留空直连）"},
                        new String[]{proxy}, new String[]{"保存", "取消"}, r -> {
                            if ("0".equals(r[0])) {
                                String v = r[1].trim().replaceAll("/+$", "");
                                if (v.isEmpty()) Hawk.delete("trakt_api_proxy");
                                else Hawk.put("trakt_api_proxy", v);
                            }
                            backToRightList();
                        })));
        String clientId = Prefs.str("trakt_client_id", "");
        rows.add(new Row("Trakt 客户端编号",
                clientId.isEmpty() ? "内置 ›" : "已填写 ›", () ->
                showForm(new String[]{"自己注册应用的客户端编号 Client ID（trakt.tv/oauth/applications）"},
                        new String[]{clientId}, new String[]{"保存", "取消"}, r -> {
                            if ("0".equals(r[0])) {
                                if (r[1].trim().isEmpty()) Hawk.delete("trakt_client_id");
                                else Hawk.put("trakt_client_id", r[1].trim());
                            }
                            backToRightList();
                        })));
        rows.add(new Row("说明",
                "双向同步待看/历史/进度；本机收藏推待看、历史推观看记录。"
                        + "中转留空直连；中转会接收账号令牌，仅填写你信任的 HTTPS 地址。",
                null));
        return rows;
    }

    // 与手机端同一 Trakt 应用的公开 Client ID（PKCE，无密钥）；用户填了自己的优先用自己的。
    // 手机扫码只同步自定义编号，默认编号不下发，电视端没内置就会一直未连接/同步 401。
    private static final String TRAKT_DEFAULT_CLIENT_ID =
            "3OWylGMIcUjtlc-Ho8m1T4wUH3ySLcgPT3aLHsIkXn0";
    private String traktClientId() {
        String custom = Prefs.str("trakt_client_id", "").trim();
        return custom.isEmpty() ? TRAKT_DEFAULT_CLIENT_ID : custom;
    }

    private JSONObject traktTokens() {
        try {
            JSONObject o = new JSONObject(Prefs.str("trakt_tokens", "{}"));
            if (o.optString("access").isEmpty()) {
                // 旧版扫码把手机整包 {tokens,user} 存进了 trakt_tokens，读时拆开迁移，
                // 已扫过码的设备不用重扫就能恢复已连接。
                JSONObject nested = o.optJSONObject("tokens");
                if (nested != null && !nested.optString("access").trim().isEmpty()
                        && !nested.optString("refresh").trim().isEmpty()) {
                    JSONObject fixed = new JSONObject()
                            .put("access", nested.optString("access").trim())
                            .put("refresh", nested.optString("refresh").trim())
                            .put("expiresAt", nested.optLong("expiresAt"));
                    Hawk.put("trakt_tokens", fixed.toString());
                    JSONObject user = o.optJSONObject("user");
                    if (user != null && !user.optString("username").trim().isEmpty()
                            && Prefs.str("trakt_user", "").isEmpty()) {
                        Hawk.put("trakt_user", user.toString());
                    }
                    return fixed;
                }
                return null;
            }
            return o;
        } catch (Throwable e) {
            return null;
        }
    }

    private String traktApiBase() {
        String proxy = Prefs.str("trakt_api_proxy", "").trim().replaceAll("/+$", "");
        return proxy.isEmpty() ? "https://api.trakt.tv" : proxy;
    }

    /** Trakt HTTP（照 A TraktHttp 头）：返回 {状态码, 正文}，网络异常状态码 0。 */
    private Object[] traktHttp(String method, String path, JSONObject body, String access) {
        try {
            HttpURLConnection conn = (HttpURLConnection)
                    new URL(traktApiBase() + path).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("trakt-api-key", traktClientId());
            conn.setRequestProperty("trakt-api-version", "2");
            conn.setRequestProperty("User-Agent", "Koreplay/1.0 (Android)");
            if (access != null && !access.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + access);
            }
            if (body != null) {
                conn.setDoOutput(true);
                java.io.OutputStream out = conn.getOutputStream();
                out.write(body.toString().getBytes("UTF-8"));
                out.close();
            }
            int code = conn.getResponseCode();
            java.io.InputStream in = code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream();
            String text = "";
            try {
                if (in != null) text = readCappedText(in, 4 * 1024 * 1024);
            } finally {
                if (in != null) in.close();
                conn.disconnect();
            }
            return new Object[]{code, text};
        } catch (Throwable e) {
            return new Object[]{0, ""};
        }
    }

    /** 流式读文本封顶：超限只取前面部分，不整包进内存（32 位防爆）。 */
    private static String readCappedText(java.io.InputStream in, int cap)
            throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int read;
        while (out.size() < cap && (read = in.read(buf, 0,
                Math.min(buf.length, cap - out.size()))) > 0) {
            out.write(buf, 0, read);
        }
        return out.toString("UTF-8");
    }

    private void saveTraktGrant(JSONObject grant) throws Exception {
        String access = grant.optString("access_token");
        String refresh = grant.optString("refresh_token");
        if (access.isEmpty() || refresh.isEmpty()) {
            throw new Exception("Trakt 未返回完整令牌，请重新连接");
        }
        long expiresAt = System.currentTimeMillis()
                + Math.max(0, grant.optLong("expires_in", 0)) * 1000L;
        Hawk.put("trakt_tokens", new JSONObject()
                .put("access", access).put("refresh", refresh)
                .put("expiresAt", expiresAt).toString());
        Object[] res = traktHttp("GET", "/users/settings", null, access);
        if ((Integer) res[0] == 200) {
            JSONObject settings = new JSONObject((String) res[1]);
            JSONObject account = settings.optJSONObject("user");
            if (account != null) {
                Hawk.put("trakt_user", new JSONObject()
                        .put("username", account.optString("username"))
                        .put("name", account.optString("name"))
                        .put("avatar", account.optJSONObject("images") == null ? ""
                                : account.optJSONObject("images").optJSONObject("avatar") == null
                                        ? "" : account.optJSONObject("images")
                                                .optJSONObject("avatar").optString("full"))
                        .put("vip", account.optBoolean("vip"))
                        .put("watchlistLimit", -1).toString());
            }
        }
    }

    private void startTraktDeviceLogin() {
        String clientId = traktClientId();
        if (traktLoggingIn) {
            setStatus("正在等授权，在其他设备上输入设备码就行，不用重复点。");
            return;
        }
        traktLoggingIn = true;
        final int gen = ++traktPollGen;
        setStatus("正在获取设备码…");
        new Thread(() -> {
            try {
                Object[] res = traktHttp("POST", "/oauth/device/code",
                        new JSONObject().put("client_id", clientId), null);
                int code = (Integer) res[0];
                if (code != 200) throw new Exception("获取设备码失败（" + code + "）");
                JSONObject json = new JSONObject((String) res[1]);
                String deviceCode = json.optString("device_code");
                String userCode = json.optString("user_code");
                String verifyUrl = json.optString("verification_url",
                        "https://trakt.tv/activate");
                long expiresAt = System.currentTimeMillis()
                        + Math.max(60, json.optLong("expires_in", 600)) * 1000L;
                long interval = Math.max(1, json.optLong("interval", 5));
                main.post(() -> {
                    if (isDestroyed()) return;
                    traktDeviceCode = userCode;
                    traktVerifyUrl = verifyUrl;
                    traktCodeExpiresAt = expiresAt;
                    if (onOriginPane("追更与剧评") && mode != MODE_FORM) {
                        buildRight("追更与剧评");
                    } else {
                        stalePanes.add("追更与剧评");
                    }
                    statusOnPane("追更与剧评",
                            "在其他设备打开 " + verifyUrl + " 输入设备码 " + userCode
                                    + "，授权后自动连接…");
                });
                while (System.currentTimeMillis() < expiresAt) {
                    if (gen != traktPollGen) return; // 已断开/新一轮，旧轮询停
                    Thread.sleep(interval * 1000L);
                    if (gen != traktPollGen) return;
                    Object[] poll = traktHttp("POST", "/oauth/device/token",
                            new JSONObject().put("code", deviceCode)
                                    .put("client_id", clientId), null);
                    int pc = (Integer) poll[0];
                    if (pc == 200) {
                        if (gen != traktPollGen) return;
                        saveTraktGrant(new JSONObject((String) poll[1]));
                        traktLoggingIn = false;
                        main.post(() -> {
                            if (isDestroyed()) return;
                            traktDeviceCode = "";
                            traktVerifyUrl = "";
                            traktCodeExpiresAt = 0;
                            finishAsyncPane("追更与剧评", "Trakt 已连接。");
                        });
                        return;
                    }
                    if (pc == 400) continue;
                    if (pc == 429) { interval += 1; continue; }
                    if (pc == 404) throw new Exception("设备码无效，请重新获取");
                    if (pc == 409) throw new Exception("这个设备码已经用过了");
                    if (pc == 410) throw new Exception("设备码过期了，请重新获取");
                    if (pc == 418) throw new Exception("你拒绝了授权");
                    if (pc >= 500 || pc == 0) continue;
                    throw new Exception("连接 Trakt 失败（" + pc + "）");
                }
                throw new Exception("设备码过期了，请重新获取");
            } catch (Throwable e) {
                if (gen == traktPollGen) traktLoggingIn = false;
                if (gen != traktPollGen) return;
                String msg = e.getMessage() == null
                        ? "连接 Trakt 失败" : e.getMessage();
                main.post(() -> {
                    if (isDestroyed()) return;
                    traktDeviceCode = "";
                    traktVerifyUrl = "";
                    traktCodeExpiresAt = 0;
                    finishAsyncPane("追更与剧评", msg);
                });
            }
        }, "trakt-device").start();
    }

    private void syncTraktNow() {
        JSONObject tokens = traktTokens();
        if (tokens == null) { setStatus("还没连接 Trakt。"); return; }
        if (traktSyncing) { setStatus("正在同步 Trakt，等结果出来。"); return; }
        traktSyncing = true;
        setStatus("正在双向同步 Trakt…");
        new Thread(() -> {
            String msg;
            try {
                msg = YscTraktSync.sync();
            } catch (Throwable e) {
                msg = e.getMessage() == null ? "同步失败" : e.getMessage();
            }
            traktSyncing = false;
            String m = msg;
            main.post(() -> finishAsyncPane("追更与剧评", m));
        }, "trakt-sync").start();
    }

    private void disconnectTrakt() {
        traktPollGen++; // 正在轮询的设备码登录立刻作废，不许断开后又连上
        traktLoggingIn = false;
        traktDeviceCode = "";
        traktVerifyUrl = "";
        traktCodeExpiresAt = 0;
        JSONObject tokens = traktTokens();
        Hawk.delete("trakt_tokens");
        Hawk.delete("trakt_user");
        backToRightList();
        setStatus("已断开 Trakt，本机追更保留。");
        if (tokens != null) {
            String access = tokens.optString("access");
            String clientId = traktClientId();
            new Thread(() -> {
                try {
                    traktHttp("POST", "/oauth/revoke", new JSONObject()
                            .put("token", access).put("client_id", clientId), null);
                } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
            }, "trakt-revoke").start();
        }
    }

    // ------------------------------------------------------------ 备份与同步
    // 格式照现版 A LocalBackupManager：.korebackup = zip(manifest.json + snapshot.json + assets/…)，
    // snapshot = {database:{version,identity,tables[cache/vodRecord/vodCollect]}, preferences:{文件:{键:{type,value}}}}，
    // 含收藏(vodCollect)/历史(vodRecord)；恢复先校验 format/version/表结构，不符拒绝不互毁。
    // 旧原生 JSON 备份仍可恢复（兼容），新备份一律 .korebackup 与 A 互通。
    private File backupFile() {
        if (cachedBackupFile == null) {
            File dir = new File(getExternalFilesDir(null), "backup");
            dir.mkdirs();
            cachedBackupFile = new File(dir, "Koreplay.korebackup");
        }
        return cachedBackupFile;
    }

    private File legacyBackupFile() {
        if (cachedLegacyBackupFile == null) {
            File dir = new File(getExternalFilesDir(null), "backup");
            cachedLegacyBackupFile = new File(dir, "Yingshiche备份.json");
            // 旧命名备份自动改名迁移，恢复入口不丢旧文件。
            File oldFile = new File(dir, "FeiPlay备份.json");
            if (!cachedLegacyBackupFile.exists() && oldFile.exists()) {
                if (!oldFile.renameTo(cachedLegacyBackupFile)) {
                    cachedLegacyBackupFile = oldFile;
                }
            }
        }
        return cachedLegacyBackupFile;
    }

    private List<Row> backupRows() {
        List<Row> rows = new ArrayList<>();
        long last = Prefs.longVal("backup_last_local_export_at", 0);
        rows.add(new Row("备份到本机文件",
                last > 0 ? new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new Date(last))
                        + " · .korebackup" : "未备份 · .korebackup",
                () -> runBackupTask(() -> {
                    exportKoreBackup(backupFile());
                    Hawk.put("backup_last_local_export_at", System.currentTimeMillis());
                    return "已备份到 " + backupFile().getAbsolutePath()
                            + "（含收藏/历史，与原版互通）";
                })));
        boolean hasBackup = backupFile().exists() || legacyBackupFile().exists();
        rows.add(new Row("从本机文件恢复", hasBackup ? "有备份文件" : "无备份文件",
                () -> confirm("恢复会覆盖本机配置、收藏与历史，确定？", "确认恢复", () ->
                        runBackupTask(() -> {
                            File f = backupFile().exists() ? backupFile() : legacyBackupFile();
                            if (!f.exists()) throw new Exception("没有备份文件");
                            String msg = restoreAnyBackupFile(f);
                            Hawk.put("backup_last_local_restore_at", System.currentTimeMillis());
                            return msg;
                        }))));
        String dir = Prefs.str("webdav_backup_directory", "");
        rows.add(new Row("WebDAV 配置", dir.isEmpty() ? "未配置 ›" : dir + " ›", () ->
                showForm(new String[]{"WebDAV 目录地址 https://…", "用户名", "密码"},
                        new String[]{dir, Prefs.str("webdav_backup_username", ""),
                                Prefs.str("webdav_backup_password", "")},
                        new String[]{"保存", "取消"}, r -> {
                            if ("0".equals(r[0])) {
                                Hawk.put("webdav_backup_directory", r[1]);
                                Hawk.put("webdav_backup_username", r[2]);
                                Hawk.put("webdav_backup_password", r[3]);
                                setStatus("WebDAV 配置已保存。");
                            }
                            backToRightList();
                        })));
        rows.add(new Row("上传备份到 WebDAV", "", () -> webdav(true)));
        rows.add(new Row("从 WebDAV 下载恢复", "", () ->
                confirm("下载恢复会覆盖本机配置、收藏与历史，确定？", "确认恢复", () -> webdav(false))));
        boolean auto = Prefs.bool("webdav_auto_backup_enabled", false);
        long intervalMin = Prefs.longVal("webdav_auto_backup_interval_minutes", 1440);
        rows.add(new Row("自动备份到 WebDAV", onOff(auto), () -> {
            Hawk.put("webdav_auto_backup_enabled", !auto);
            if (!auto) Hawk.put("webdav_auto_backup_generation",
                    java.util.UUID.randomUUID().toString());
            rebuildKeepFocus("备份与同步");
            setStatus(!auto ? "自动备份已开：到期打开设置时自动上传（原生版无后台服务）"
                    : "自动备份已关");
        }));
        long[] intervalOpts = {360, 1440, 4320, 10080};
        int intervalIdxTmp = 1;
        for (int i = 0; i < intervalOpts.length; i++)
            if (intervalOpts[i] == intervalMin) intervalIdxTmp = i;
        final int intervalIdx = intervalIdxTmp;
        rows.add(new Row("自动备份间隔", intervalLabel(intervalMin) + " ›", () ->
                showChoice("自动备份间隔", new String[]{"6 小时", "1 天", "3 天", "7 天"},
                        intervalIdx, pick -> {
                            Hawk.put("webdav_auto_backup_interval_minutes", intervalOpts[pick]);
                            backToRightList();
                        })).choices(new String[]{"6 小时", "1 天", "3 天", "7 天"}, intervalIdx, pick -> {
                            Hawk.put("webdav_auto_backup_interval_minutes", intervalOpts[pick]);
                            
                        }));
        long autoSuccess = Prefs.longVal("webdav_auto_backup_last_success_at", 0);
        rows.add(new Row("上次自动备份", autoSuccess > 0
                ? new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(new Date(autoSuccess))
                : "从未", null));
        long lastRestore = Prefs.longVal("backup_last_local_restore_at", 0);
        rows.add(new Row("上次本机恢复", lastRestore > 0
                ? new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
                        .format(new Date(lastRestore)) : "从未", null));
        long lastSync = Prefs.longVal("backup_last_webdav_sync_at", 0);
        rows.add(new Row("上次 WebDAV 同步", lastSync > 0
                ? new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
                        .format(new Date(lastSync)) : "从未", null));
        rows.add(new Row("数据安全",
                "备份只保存在本机或你填写的 WebDAV 目录里，不会上传到其它任何服务器；"
                        + ".korebackup 与原版互通，含接口/直播/主题/弹幕/TMDB/收藏/历史。",
                null));
        return rows;
    }

    private String intervalLabel(long minutes) {
        if (minutes < 1440) return (minutes / 60) + " 小时";
        return (minutes / 1440) + " 天";
    }

    private interface BackupJob { String run() throws Exception; }

    private void runBackupTask(BackupJob job) {
        final boolean fromForm = mode == MODE_FORM;
        setStatus("处理中…");
        new Thread(() -> {
            String msg;
            try {
                msg = job.run();
                Ui.applyTheme();
            } catch (Throwable e) {
                msg = "失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
            String m = msg;
            main.post(() -> {
                if (isDestroyed()) return;
                markChanged(); // 只能在主线程改界面状态，后台改会把右边弄空白卡死
                finishAsync("备份与同步", m, fromForm);
            });
        }, "backup-task").start();
    }

    /** 自动备份到期检查（键照 A WebDavAutoBackup；原生版无 JobService，打开设置时触发）。 */
    private void maybeAutoBackup() {
        try {
            if (!Prefs.bool("webdav_auto_backup_enabled", false)) return;
            if (Prefs.str("webdav_backup_directory", "").isEmpty()) return;
            long interval = Math.max(15, Prefs.longVal("webdav_auto_backup_interval_minutes", 1440));
            long last = Math.max(Prefs.longVal("webdav_auto_backup_last_success_at", 0),
                    Prefs.longVal("webdav_auto_backup_last_attempt_at", 0));
            if (System.currentTimeMillis() - last < interval * 60000L) return;
            Hawk.put("webdav_auto_backup_last_attempt_at", System.currentTimeMillis());
            new Thread(() -> {
                File tmp = null;
                try {
                    tmp = exportKoreBackupTemp();
                    webdavUploadFile(tmp);
                    Hawk.put("webdav_auto_backup_last_success_at", System.currentTimeMillis());
                    Hawk.delete("webdav_auto_backup_last_error");
                } catch (Throwable e) {
                    Hawk.put("webdav_auto_backup_last_error",
                            e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                } finally {
                    if (tmp != null) tmp.delete();
                }
            }, "auto-backup").start();
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
    }

    private void webdav(boolean upload) {
        String dir = Prefs.str("webdav_backup_directory", "");
        if (dir.isEmpty()) { setStatus("先配置 WebDAV 目录。"); return; }
        final boolean fromForm = mode == MODE_FORM;
        setStatus(upload ? "正在上传…" : "正在下载…");
        new Thread(() -> {
            String msg;
            boolean restored = false;
            File tmp = null;
            try {
                if (upload) {
                    tmp = exportKoreBackupTemp();
                    webdavUploadFile(tmp);
                    msg = "已上传备份到 WebDAV（Koreplay.korebackup）。";
                } else {
                    tmp = File.createTempFile("restore-", ".korebackup", getCacheDir());
                    webdavDownloadToFile(tmp);
                    msg = restoreAnyBackupFile(tmp);
                    Ui.applyTheme();
                    restored = true;
                }
                Hawk.put("backup_last_webdav_sync_at", System.currentTimeMillis());
            } catch (Throwable e) {
                msg = (upload ? "上传" : "下载") + "失败："
                        + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            } finally {
                if (tmp != null) tmp.delete();
            }
            String m = msg;
            boolean changed = restored;
            main.post(() -> {
                if (isDestroyed()) return;
                if (changed) markChanged(); // 界面状态只能在主线程改
                finishAsync("备份与同步", m, fromForm);
            });
        }, "webdav").start();
    }

    private HttpURLConnection webdavConn(String method) throws Exception {
        String dir = Prefs.str("webdav_backup_directory", "");
        String url = dir.replaceAll("/+$", "") + "/Koreplay.korebackup";
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(30000);
        conn.setRequestMethod(method);
        String auth = android.util.Base64.encodeToString(
                (Prefs.str("webdav_backup_username", "") + ":"
                        + Prefs.str("webdav_backup_password", "")).getBytes("UTF-8"),
                android.util.Base64.NO_WRAP);
        conn.setRequestProperty("Authorization", "Basic " + auth);
        return conn;
    }

    /** 流式上传：备份先落临时文件，PUT 分块发送，整包不进内存。 */
    private void webdavUploadFile(File file) throws Exception {
        HttpURLConnection conn = webdavConn("PUT");
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(file.length());
        try (java.io.OutputStream out = conn.getOutputStream();
             FileInputStream in = new FileInputStream(file)) {
            copyStream(in, out, Long.MAX_VALUE);
        }
        int code = conn.getResponseCode();
        conn.disconnect();
        if (code < 200 || code >= 300) throw new Exception("服务器返回 " + code);
    }

    /** 流式下载到临时文件，封顶 256 MB，整包不进内存。 */
    private void webdavDownloadToFile(File target) throws Exception {
        HttpURLConnection conn = webdavConn("GET");
        int code = conn.getResponseCode();
        if (code != 200) {
            conn.disconnect();
            throw new Exception("服务器返回 " + code);
        }
        if (conn.getContentLengthLong() > 256L * 1024 * 1024) {
            conn.disconnect();
            throw new Exception("备份文件超过 256 MB 上限");
        }
        try (java.io.InputStream in = conn.getInputStream();
             FileOutputStream out = new FileOutputStream(target)) {
            copyStream(in, out, 256L * 1024 * 1024);
        } finally {
            conn.disconnect();
        }
    }

    /** 分块拷贝并封顶，返回字节数；超限抛错（调用方删临时文件）。 */
    private static long copyStream(java.io.InputStream in,
                                   java.io.OutputStream out, long cap)
            throws Exception {
        byte[] buf = new byte[65536];
        long total = 0;
        int read;
        while ((read = in.read(buf)) > 0) {
            total += read;
            if (total > cap) throw new Exception("文件超过大小上限");
            out.write(buf, 0, read);
        }
        return total;
    }

    // ---- .korebackup 导出（照 A：manifest/snapshot/assets，sha256 校验） ----
    private void exportKoreBackup(File target) throws Exception {
        File parent = target.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(parent, target.getName() + ".tmp");
        try {
            exportKoreBackupToFile(tmp);
            if (target.exists() && !target.delete()) {
                throw new Exception("旧备份文件删不掉");
            }
            if (!tmp.renameTo(target)) throw new Exception("备份文件保存失败");
        } finally {
            tmp.delete();
        }
    }

    private File exportKoreBackupTemp() throws Exception {
        File tmp = File.createTempFile("backup-", ".korebackup", getCacheDir());
        try {
            exportKoreBackupToFile(tmp);
            return tmp;
        } catch (Throwable e) {
            tmp.delete();
            throw e instanceof Exception ? (Exception) e : new Exception(e);
        }
    }

    /** 流式导出：快照写临时文件、assets 逐个分块进 zip，
     *  整包和单个大文件都不进内存（32 位共有项）。上限：快照 32 MB、
     *  单个配套文件 64 MB、总计 256 MB。 */
    private void exportKoreBackupToFile(File outFile) throws Exception {
        JSONObject snapshot = new JSONObject()
                .put("database", exportDatabaseJson())
                .put("preferences", encodePreferencesJson());
        File snapshotFile = File.createTempFile("snapshot-", ".json", getCacheDir());
        try {
            try (java.io.Writer w = new java.io.BufferedWriter(
                    new java.io.OutputStreamWriter(
                            new FileOutputStream(snapshotFile), "UTF-8"))) {
                w.write(snapshot.toString());
            }
            if (snapshotFile.length() > 32L * 1024 * 1024) {
                throw new Exception("历史和设置数据超过 32 MB 备份上限");
            }
            // assets：弹幕字体 / 壁纸缓存 / 本地脚本目录（照 A assetRoots）
            java.util.Map<String, File> assets = new java.util.LinkedHashMap<>();
            collectAssetFiles(assets, "fonts", new File(getFilesDir(), "danmaku_fonts"));
            collectAssetFiles(assets, "wallpapers", new File(getFilesDir(), "wallpaper_cache"));
            collectAssetFiles(assets, "sources", Prefs.scriptDir());
            File localConfigs = getExternalFilesDir(null) == null ? null
                    : new File(getExternalFilesDir(null), "local_configs");
            if (localConfigs != null) collectAssetFiles(assets, "local_configs", localConfigs);
            JSONArray manifestFiles = new JSONArray();
            java.util.Map<String, File> staged = new java.util.LinkedHashMap<>();
            long total = snapshotFile.length();
            for (java.util.Map.Entry<String, File> e : assets.entrySet()) {
                long size = e.getValue().length();
                if (size > 64L * 1024 * 1024) continue;
                total += size;
                if (total > 256L * 1024 * 1024) throw new Exception("备份内容超过 256 MB 上限");
                staged.put(e.getKey(), e.getValue());
                manifestFiles.put(new JSONObject().put("path", e.getKey())
                        .put("size", size).put("sha256", sha256File(e.getValue())));
            }
            JSONObject roots = new JSONObject()
                    .put("fonts", new File(getFilesDir(), "danmaku_fonts").getAbsolutePath())
                    .put("wallpapers", new File(getFilesDir(), "wallpaper_cache").getAbsolutePath())
                    .put("sources", Prefs.scriptDir().getAbsolutePath());
            if (localConfigs != null) roots.put("local_configs", localConfigs.getAbsolutePath());
            String versionName = "0";
            try {
                versionName = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Throwable ignored) { /* 版本名读不到写 0 */ }
            JSONObject manifest = new JSONObject()
                    .put("format", "koreplay.mobile.backup").put("version", 1)
                    .put("createdAt", System.currentTimeMillis()).put("appVersion", versionName)
                    .put("roots", roots).put("rootUris", new JSONObject())
                    .put("snapshotSha256", sha256File(snapshotFile))
                    .put("files", manifestFiles);
            try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                    new java.io.BufferedOutputStream(new FileOutputStream(outFile)))) {
                zip.putNextEntry(new java.util.zip.ZipEntry("manifest.json"));
                zip.write(manifest.toString().getBytes("UTF-8"));
                zip.closeEntry();
                zip.putNextEntry(new java.util.zip.ZipEntry("snapshot.json"));
                try (FileInputStream in = new FileInputStream(snapshotFile)) {
                    copyStream(in, zip, Long.MAX_VALUE);
                }
                zip.closeEntry();
                for (java.util.Map.Entry<String, File> e : staged.entrySet()) {
                    zip.putNextEntry(new java.util.zip.ZipEntry("assets/" + e.getKey()));
                    try (FileInputStream in = new FileInputStream(e.getValue())) {
                        copyStream(in, zip, Long.MAX_VALUE);
                    }
                    zip.closeEntry();
                }
            }
        } finally {
            snapshotFile.delete();
        }
    }

    private void collectAssetFiles(java.util.Map<String, File> out, String group, File dir) {
        if (dir == null || !dir.isDirectory()) return;
        java.util.ArrayDeque<Object[]> stack = new java.util.ArrayDeque<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        stack.push(new Object[]{group, dir});
        while (!stack.isEmpty()) {
            Object[] cur = stack.pop();
            String g = (String) cur[0];
            File d = (File) cur[1];
            try {
                if (!seen.add(d.getCanonicalPath())) continue;
            } catch (Throwable ignored) { /* 取不到规范路径按普通目录走 */ }
            File[] kids = d.listFiles();
            if (kids == null) continue;
            for (File k : kids) {
                if (k.isDirectory()) stack.push(new Object[]{g + "/" + k.getName(), k});
                else if (k.isFile()) out.put(g + "/" + k.getName(), k);
            }
        }
    }

    private String sha256File(File file) throws Exception {
        java.security.MessageDigest md =
                java.security.MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[65536];
            int read;
            while ((read = in.read(buf)) > 0) md.update(buf, 0, read);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    // ---- 数据库三表（cache/vodRecord/vodCollect，结构照 A BackupDatabase） ----
    private static final String[] BACKUP_TABLES = {"cache", "vodRecord", "vodCollect"};

    private androidx.sqlite.db.SupportSQLiteDatabase backupDb() {
        return AppDataManager.get().getOpenHelper().getWritableDatabase();
    }

    private JSONObject exportDatabaseJson() throws Exception {
        androidx.sqlite.db.SupportSQLiteDatabase db = backupDb();
        JSONArray tables = new JSONArray();
        for (String name : BACKUP_TABLES) {
            String sql = queryString(db,
                    "SELECT sql FROM sqlite_master WHERE type='table' AND name=?", name);
            if (sql == null) throw new Exception("当前数据库缺少必要的数据表");
            JSONArray columns = tableColumns(db, name);
            JSONArray indexes = new JSONArray();
            android.database.Cursor ic = db.query(
                    "SELECT sql FROM sqlite_master WHERE type='index' AND tbl_name=? AND sql IS NOT NULL ORDER BY name",
                    new Object[]{name});
            while (ic.moveToNext()) indexes.put(ic.getString(0));
            ic.close();
            JSONArray rows = new JSONArray();
            android.database.Cursor c = db.query("SELECT * FROM `" + name + "`");
            while (c.moveToNext()) {
                JSONArray row = new JSONArray();
                for (int i = 0; i < c.getColumnCount(); i++) {
                    switch (c.getType(i)) {
                        case android.database.Cursor.FIELD_TYPE_NULL:
                            row.put(new JSONObject().put("type", "null"));
                            break;
                        case android.database.Cursor.FIELD_TYPE_INTEGER:
                            row.put(new JSONObject().put("type", "integer")
                                    .put("value", String.valueOf(c.getLong(i))));
                            break;
                        case android.database.Cursor.FIELD_TYPE_FLOAT:
                            row.put(new JSONObject().put("type", "real")
                                    .put("value", String.valueOf(c.getDouble(i))));
                            break;
                        case android.database.Cursor.FIELD_TYPE_BLOB:
                            row.put(new JSONObject().put("type", "blob").put("value",
                                    android.util.Base64.encodeToString(c.getBlob(i),
                                            android.util.Base64.NO_WRAP)));
                            break;
                        default:
                            row.put(new JSONObject().put("type", "text").put("value", c.getString(i)));
                    }
                }
                rows.put(row);
            }
            c.close();
            tables.put(new JSONObject().put("name", name).put("sql", sql)
                    .put("columns", columns).put("indexes", indexes).put("rows", rows));
        }
        String identity = queryString(db,
                "SELECT identity_hash FROM room_master_table WHERE id=42", null);
        if (identity == null) throw new Exception("无法确认当前数据库结构");
        return new JSONObject().put("version", db.getVersion())
                .put("identity", identity).put("tables", tables);
    }

    private JSONArray tableColumns(androidx.sqlite.db.SupportSQLiteDatabase db, String name) {
        JSONArray columns = new JSONArray();
        android.database.Cursor c = db.query("PRAGMA table_info(`" + name + "`)");
        while (c.moveToNext()) {
            try {
                columns.put(new JSONObject().put("name", c.getString(1))
                        .put("type", c.getString(2)).put("notNull", c.getInt(3))
                        .put("default", c.isNull(4) ? JSONObject.NULL : c.getString(4))
                        .put("primaryKey", c.getInt(5)));
            } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        }
        c.close();
        return columns;
    }

    private String queryString(androidx.sqlite.db.SupportSQLiteDatabase db, String sql, String arg) {
        android.database.Cursor c = arg == null ? db.query(sql) : db.query(sql, new Object[]{arg});
        String v = c.moveToFirst() ? c.getString(0) : null;
        c.close();
        return v;
    }

    // ---- preferences 编解码（照 A BackupPreferences：{type,value}，float 存 rawBits） ----
    private JSONObject encodePreferencesJson() throws Exception {
        JSONObject root = new JSONObject();
        File prefsDir = new File(getApplicationInfo().dataDir, "shared_prefs");
        java.util.Set<String> names = new java.util.TreeSet<>();
        File[] files = prefsDir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.getName().endsWith(".xml")) {
                    names.add(f.getName().substring(0, f.getName().length() - 4));
                }
            }
        }
        names.add("Hawk2");
        names.add("crypto.KEY_256");
        java.util.Set<String> deviceOnly = new java.util.HashSet<>(Arrays.asList(
                "trakt_tokens", "trakt_pending_auth", "trakt_user", "trakt_api_proxy"));
        for (String name : names) {
            android.content.SharedPreferences sp = getSharedPreferences(name, Context.MODE_PRIVATE);
            JSONObject entries = new JSONObject();
            java.util.Map<String, ?> all = new java.util.TreeMap<>(sp.getAll());
            for (java.util.Map.Entry<String, ?> e : all.entrySet()) {
                if ("Hawk2".equals(name) && deviceOnly.contains(e.getKey())) continue;
                Object v = e.getValue();
                JSONObject item = new JSONObject();
                if (v instanceof String) item.put("type", "string").put("value", v);
                else if (v instanceof Boolean) item.put("type", "boolean").put("value", v);
                else if (v instanceof Integer) item.put("type", "int").put("value", String.valueOf(v));
                else if (v instanceof Long) item.put("type", "long").put("value", String.valueOf(v));
                else if (v instanceof Float) item.put("type", "float")
                        .put("value", String.valueOf(Float.floatToRawIntBits((Float) v)));
                else if (v instanceof java.util.Set) {
                    JSONArray arr = new JSONArray();
                    java.util.List<String> sorted = new ArrayList<>();
                    for (Object o : (java.util.Set<?>) v) if (o instanceof String) sorted.add((String) o);
                    java.util.Collections.sort(sorted);
                    for (String s : sorted) arr.put(s);
                    item.put("type", "set").put("value", arr);
                } else continue;
                entries.put(e.getKey(), item);
            }
            root.put(name, entries);
        }
        return root;
    }

    // ---- 恢复：.korebackup 校验后整表+整偏好替换；旧 JSON 只恢复配置键 ----
    // 流式恢复：zip 逐条解到临时目录，assets 不整包进内存；
    // 清单封顶 4 MB、快照/旧 JSON 封顶 32 MB、解包总计封顶 256 MB。
    private String restoreAnyBackupFile(File file) throws Exception {
        if (file.length() > 256L * 1024 * 1024) {
            throw new Exception("备份文件超过 256 MB 上限");
        }
        byte[] magic = new byte[2];
        int got = 0;
        try (FileInputStream in = new FileInputStream(file)) {
            int n;
            while (got < 2 && (n = in.read(magic, got, 2 - got)) > 0) got += n;
        }
        if (got == 2 && magic[0] == 'P' && magic[1] == 'K') {
            return restoreKoreBackupFile(file);
        }
        if (file.length() > 32L * 1024 * 1024) {
            throw new Exception("旧版备份超过 32 MB 上限");
        }
        try (FileInputStream in = new FileInputStream(file)) {
            return restoreLegacyJson(readCappedText(in, 32 * 1024 * 1024));
        }
    }

    private String restoreKoreBackupFile(File file) throws Exception {
        File tmpDir = new File(getCacheDir(),
                "restore-" + System.currentTimeMillis());
        if (!tmpDir.mkdirs()) throw new Exception("临时目录建不了");
        try {
            java.util.Map<String, File> entries = new java.util.LinkedHashMap<>();
            String rootPath = tmpDir.getCanonicalPath();
            long total = 0;
            try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(
                    new java.io.BufferedInputStream(new FileInputStream(file)))) {
                java.util.zip.ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    if (entries.size() > 4096) throw new Exception("备份文件条目过多");
                    if (entry.isDirectory()) continue;
                    File out = new File(tmpDir, entry.getName());
                    if (!out.getCanonicalPath().startsWith(rootPath + File.separator)) {
                        throw new Exception("备份文件路径不对");
                    }
                    File parent = out.getParentFile();
                    if (parent != null) parent.mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        total += copyStream(zip, fos,
                                256L * 1024 * 1024 - total);
                    }
                    entries.put(entry.getName(), out);
                }
            }
            File manifestFile = entries.get("manifest.json");
            File snapshotFile = entries.get("snapshot.json");
            if (manifestFile == null || snapshotFile == null) {
                throw new Exception("备份缺少清单或快照");
            }
            if (manifestFile.length() > 4L * 1024 * 1024
                    || snapshotFile.length() > 32L * 1024 * 1024) {
                throw new Exception("备份清单或快照超过上限");
            }
            JSONObject manifest;
            try (FileInputStream in = new FileInputStream(manifestFile)) {
                manifest = new JSONObject(readCappedText(in, 4 * 1024 * 1024));
            }
            if (!"koreplay.mobile.backup".equals(manifest.optString("format"))
                    || manifest.optInt("version") != 1) {
                throw new Exception("备份格式或版本不受支持");
            }
            if (!sha256File(snapshotFile).equals(manifest.optString("snapshotSha256"))) {
                throw new Exception("备份快照校验失败，文件可能损坏");
            }
            JSONArray manifestFiles = manifest.optJSONArray("files");
            if (manifestFiles != null) {
                for (int i = 0; i < manifestFiles.length(); i++) {
                    JSONObject f = manifestFiles.optJSONObject(i);
                    if (f == null) continue;
                    File asset = entries.get("assets/" + f.optString("path"));
                    if (asset == null || asset.length() != f.optLong("size")
                            || !sha256File(asset).equals(f.optString("sha256"))) {
                        throw new Exception("备份配套文件校验失败：" + f.optString("path"));
                    }
                }
            }
            String snapshotText;
            try (FileInputStream in = new FileInputStream(snapshotFile)) {
                snapshotText = readCappedText(in, 32 * 1024 * 1024);
            }
        JSONObject snapshot = new JSONObject(snapshotText);
        JSONObject database = snapshot.getJSONObject("database");
        JSONObject preferences = snapshot.getJSONObject("preferences");
        if (!preferences.has("Hawk2") || !preferences.has("crypto.KEY_256")) {
            throw new Exception("备份缺少设置数据或加密密钥");
        }
        // 先全量校验数据库结构与偏好类型，校验不过不触碰本机数据（不互毁）
        java.util.Map<String, List<Object[]>> validatedRows = validateDatabaseJson(database);
        java.util.Map<String, java.util.Map<String, Object>> validatedPrefs =
                decodePreferencesJson(preferences);
        // 校验通过后落盘：数据库三表整表替换 + 偏好整文件替换 + assets 还原
        androidx.sqlite.db.SupportSQLiteDatabase db = backupDb();
        db.beginTransaction();
        try {
            for (String name : BACKUP_TABLES) {
                db.execSQL("DELETE FROM `" + name + "`");
                db.execSQL("DELETE FROM sqlite_sequence WHERE name=?", new Object[]{name});
                List<Object[]> rows = validatedRows.get(name);
                if (rows != null && !rows.isEmpty()) {
                    StringBuilder marks = new StringBuilder();
                    for (int i = 0; i < rows.get(0).length; i++) {
                        if (i > 0) marks.append(",");
                        marks.append("?");
                    }
                    String sql = "INSERT INTO `" + name + "` VALUES (" + marks + ")";
                    for (Object[] row : rows) db.execSQL(sql, row);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        for (java.util.Map.Entry<String, java.util.Map<String, Object>> e : validatedPrefs.entrySet()) {
            android.content.SharedPreferences.Editor editor =
                    getSharedPreferences(e.getKey(), Context.MODE_PRIVATE).edit().clear();
            for (java.util.Map.Entry<String, Object> kv : e.getValue().entrySet()) {
                Object v = kv.getValue();
                if (v instanceof String) editor.putString(kv.getKey(), (String) v);
                else if (v instanceof Boolean) editor.putBoolean(kv.getKey(), (Boolean) v);
                else if (v instanceof Integer) editor.putInt(kv.getKey(), (Integer) v);
                else if (v instanceof Long) editor.putLong(kv.getKey(), (Long) v);
                else if (v instanceof Float) editor.putFloat(kv.getKey(), (Float) v);
                else if (v instanceof java.util.Set) {
                    java.util.Set<String> set = new java.util.HashSet<>();
                    for (Object o : (java.util.Set<?>) v) set.add(String.valueOf(o));
                    editor.putStringSet(kv.getKey(), set);
                }
            }
            if (!editor.commit()) throw new Exception("保存设置失败：" + e.getKey());
        }
        restoreAssets(entries);
        try { Hawk.init(getApplicationContext()).build(); }
        catch (Throwable ignored) { /* Hawk 重建失败下次启动会再建 */ }
        // 恢复进来的旧预告开关键不留（功能已删）
        try { Hawk.delete("tmdbTrailerAutoplayEnabled"); }
        catch (Throwable ignored) { /* 键不存在也无妨 */ }
        Prefs.migrateThemeDanmakuKeys();
        int records = validatedRows.getOrDefault("vodRecord", new ArrayList<>()).size();
        int collects = validatedRows.getOrDefault("vodCollect", new ArrayList<>()).size();
        return "已恢复备份：历史 " + records + " 条 · 收藏 " + collects + " 条 · 配置已还原，返回首页生效。";
        } finally {
            deleteContents(tmpDir);
            tmpDir.delete();
        }
    }

    private java.util.Map<String, List<Object[]>> validateDatabaseJson(JSONObject database) throws Exception {
        androidx.sqlite.db.SupportSQLiteDatabase db = backupDb();
        String identity = queryString(db,
                "SELECT identity_hash FROM room_master_table WHERE id=42", null);
        boolean legacyV1 = db.getVersion() == 2 && database.optInt("version") == 1
                && "d1c2780b5424f0e960fe2364f63c86b8".equals(database.optString("identity"));
        if (!legacyV1 && (database.optInt("version") != db.getVersion()
                || !String.valueOf(identity).equals(database.optString("identity")))) {
            throw new Exception("备份的数据库版本与当前应用不兼容，未恢复");
        }
        JSONArray tables = database.getJSONArray("tables");
        if (tables.length() != BACKUP_TABLES.length) throw new Exception("备份的数据表不完整");
        java.util.Map<String, List<Object[]>> result = new java.util.LinkedHashMap<>();
        for (int ti = 0; ti < BACKUP_TABLES.length; ti++) {
            String name = BACKUP_TABLES[ti];
            JSONObject table = tables.getJSONObject(ti);
            if (!name.equals(table.optString("name"))) throw new Exception("备份的数据表不完整");
            JSONArray columns = tableColumns(db, name);
            int columnCount = columns.length();
            if (legacyV1 && "vodRecord".equals(name)) {
                // v1 历史表少 apiUrl 列，校验时按旧结构比对，落盘时补 null
                if (table.getJSONArray("columns").length() != columnCount - 1) {
                    throw new Exception("备份的数据表结构与当前应用不兼容，未恢复");
                }
            } else {
                String sql = queryString(db,
                        "SELECT sql FROM sqlite_master WHERE type='table' AND name=?", name);
                if (!String.valueOf(sql).equals(table.optString("sql"))
                        || !columns.toString().equals(table.getJSONArray("columns").toString())) {
                    throw new Exception("备份的数据表结构与当前应用不兼容，未恢复");
                }
            }
            int expectedCols = legacyV1 && "vodRecord".equals(name) ? columnCount - 1 : columnCount;
            JSONArray rows = table.getJSONArray("rows");
            List<Object[]> validated = new ArrayList<>();
            for (int ri = 0; ri < rows.length(); ri++) {
                JSONArray row = rows.getJSONArray(ri);
                if (row.length() != expectedCols) throw new Exception("备份记录的字段数量错误");
                Object[] values = new Object[columnCount];
                for (int ci = 0; ci < expectedCols; ci++) {
                    JSONObject cell = row.getJSONObject(ci);
                    switch (cell.optString("type")) {
                        case "null": values[ci] = null; break;
                        case "integer": values[ci] = Long.parseLong(cell.getString("value")); break;
                        case "real": values[ci] = Double.parseDouble(cell.getString("value")); break;
                        case "blob": values[ci] = android.util.Base64.decode(
                                cell.getString("value"), android.util.Base64.NO_WRAP); break;
                        case "text": values[ci] = cell.getString("value"); break;
                        default: throw new Exception("备份含有不支持的数据库类型");
                    }
                }
                validated.add(values);
            }
            result.put(name, validated);
        }
        return result;
    }

    private java.util.Map<String, java.util.Map<String, Object>> decodePreferencesJson(
            JSONObject preferences) throws Exception {
        java.util.Map<String, java.util.Map<String, Object>> result = new java.util.LinkedHashMap<>();
        java.util.Set<String> deviceOnly = new java.util.HashSet<>(Arrays.asList(
                "trakt_tokens", "trakt_pending_auth", "trakt_user", "trakt_api_proxy"));
        java.util.Iterator<String> names = preferences.keys();
        while (names.hasNext()) {
            String name = names.next();
            if (name.isEmpty() || name.contains("/") || name.contains("\\")
                    || name.equals(".") || name.equals("..")) {
                throw new Exception("备份中的偏好设置名称无效");
            }
            JSONObject entries = preferences.getJSONObject(name);
            java.util.Map<String, Object> map = new java.util.LinkedHashMap<>();
            java.util.Iterator<String> keys = entries.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if ("Hawk2".equals(name) && deviceOnly.contains(key)) continue;
                JSONObject item = entries.getJSONObject(key);
                Object value = item.get("value");
                switch (item.optString("type")) {
                    case "string": map.put(key, String.valueOf(value)); break;
                    case "boolean": map.put(key, value instanceof Boolean && (Boolean) value); break;
                    case "int": map.put(key, Integer.parseInt(String.valueOf(value))); break;
                    case "long": map.put(key, Long.parseLong(String.valueOf(value))); break;
                    case "float": map.put(key,
                            Float.intBitsToFloat(Integer.parseInt(String.valueOf(value)))); break;
                    case "set": {
                        JSONArray arr = (JSONArray) value;
                        java.util.Set<String> set = new java.util.HashSet<>();
                        for (int i = 0; i < arr.length(); i++) set.add(arr.getString(i));
                        map.put(key, set);
                        break;
                    }
                    default: throw new Exception("备份含有不支持的设置类型");
                }
            }
            result.put(name, map);
        }
        return result;
    }

    private void restoreAssets(java.util.Map<String, File> entries) {
        for (java.util.Map.Entry<String, File> e : entries.entrySet()) {
            String path = e.getKey();
            if (!path.startsWith("assets/")) continue;
            String rel = path.substring("assets/".length());
            File target = null;
            if (rel.startsWith("fonts/")) {
                target = new File(new File(getFilesDir(), "danmaku_fonts"), rel.substring(6));
            } else if (rel.startsWith("wallpapers/")) {
                target = new File(new File(getFilesDir(), "wallpaper_cache"), rel.substring(11));
            } else if (rel.startsWith("sources/")) {
                target = new File(Prefs.scriptDir(), rel.substring(8));
            } else if (rel.startsWith("local_configs/") && getExternalFilesDir(null) != null) {
                target = new File(new File(getExternalFilesDir(null), "local_configs"),
                        rel.substring(14));
            }
            if (target == null || rel.contains("..")) continue;
            try {
                File parent = target.getParentFile();
                if (parent != null) parent.mkdirs();
                try (FileInputStream in = new FileInputStream(e.getValue());
                     FileOutputStream out = new FileOutputStream(target)) {
                    copyStream(in, out, Long.MAX_VALUE);
                }
            } catch (Throwable ignored) { /* 单个配套文件还原失败不挡配置恢复 */ }
        }
    }

    /** 旧原生 JSON 备份恢复（只恢复配置键，不动收藏历史）。 */
    private String restoreLegacyJson(String json) throws Exception {
        JSONObject data = new JSONObject(json).optJSONObject("data");
        if (data == null) throw new Exception("备份格式不对");
        int n = 0;
        java.util.Iterator<String> keys = data.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object v = data.opt(key);
            if (v instanceof JSONArray) {
                ArrayList<String> list = new ArrayList<>();
                JSONArray arr = (JSONArray) v;
                for (int i = 0; i < arr.length(); i++) list.add(arr.optString(i));
                Hawk.put(key, list);
            } else if (v instanceof Boolean || v instanceof String) {
                Hawk.put(key, v);
            } else if (v instanceof Number) {
                if (HawkConfig.PLAY_SPEED.equals(key) || key.startsWith("danmu_")) {
                    Hawk.put(key, ((Number) v).floatValue());
                } else {
                    Hawk.put(key, ((Number) v).intValue());
                }
            }
            n++;
        }
        Prefs.migrateThemeDanmakuKeys();
        return "已恢复旧版备份 " + n + " 项配置，返回首页生效。";
    }

    // ------------------------------------------------------------ 存储与缓存 / 日志
    private long dirSize(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return f.length();
        long sum = 0;
        java.util.ArrayDeque<File> stack = new java.util.ArrayDeque<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        stack.push(f);
        while (!stack.isEmpty()) {
            File cur = stack.pop();
            if (cur.isDirectory()) {
                try {
                    if (!seen.add(cur.getCanonicalPath())) continue;
                } catch (Throwable ignored) { /* 取不到规范路径按普通目录走 */ }
                File[] kids = cur.listFiles();
                if (kids != null) for (File k : kids) stack.push(k);
            } else {
                sum += cur.length();
            }
        }
        return sum;
    }

    private String fmtSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", bytes / 1024f);
        if (bytes < 1024L * 1024 * 1024)
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1024f / 1024f);
        return String.format(Locale.ROOT, "%.2f GB", bytes / 1024f / 1024f / 1024f);
    }

    private void deleteContents(File f) {
        if (f == null || !f.exists()) return;
        java.util.ArrayDeque<File> stack = new java.util.ArrayDeque<>();
        java.util.List<File> dirs = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        stack.push(f);
        while (!stack.isEmpty()) {
            File cur = stack.pop();
            if (cur.isDirectory()) {
                try {
                    if (!seen.add(cur.getCanonicalPath())) continue;
                } catch (Throwable ignored) { /* 取不到规范路径按普通目录走 */ }
                if (cur != f) dirs.add(cur);
                File[] kids = cur.listFiles();
                if (kids != null) for (File k : kids) stack.push(k);
            } else {
                cur.delete();
            }
        }
        // 深目录先删
        dirs.sort((a, b) -> Integer.compare(
                b.getAbsolutePath().length(), a.getAbsolutePath().length()));
        for (File d : dirs) d.delete();
    }

    // 分类明细照 A CacheCenter：图片/TMDB/首页快照/爬虫包/网络/临时 + 受保护(Node数据/壁纸)
    private static class CacheCat {
        final String name; final List<File> dirs; final boolean protectedCat;
        long bytes; int items;
        CacheCat(String n, List<File> d, boolean p) { name = n; dirs = d; protectedCat = p; }
    }

    private List<CacheCat> cacheCategories() {
        List<CacheCat> cats = new ArrayList<>();
        cats.add(new CacheCat("图片缓存", Arrays.asList(
                new File(getCacheDir(), "image_manager_disk_cache"),
                new File(getCacheDir(), "direct_img"),
                new File(getExternalCacheDir() == null ? getCacheDir() : getExternalCacheDir(),
                        "image_manager_disk_cache")), false));
        cats.add(new CacheCat("TMDB 资料", Arrays.asList(
                new File(getFilesDir(), "tmdb"), new File(getCacheDir(), "tmdb")), false));
        cats.add(new CacheCat("首页快照", Arrays.asList(
                new File(getFilesDir(), "home_snapshot"), new File(getCacheDir(), "home")), false));
        cats.add(new CacheCat("爬虫包缓存（jar/py）", Arrays.asList(
                new File(getFilesDir(), "csp"), new File(getCacheDir(), "jar"),
                new File(getCacheDir(), "py")), false));
        cats.add(new CacheCat("网络缓存", Arrays.asList(
                new File(getCacheDir(), "http"), new File(getCacheDir(), "okhttp"),
                new File(getCacheDir(), "network")), false));
        cats.add(new CacheCat("临时文件", Arrays.asList(
                new File(getCacheDir(), "tmp"), new File(getCacheDir(), "temp"),
                new File(getExternalCacheDir() == null ? getCacheDir() : getExternalCacheDir(),
                        "tmp")), false));
        cats.add(new CacheCat("Node 接口数据（受保护）", Arrays.asList(
                new File(getFilesDir(), "node")), true));
        cats.add(new CacheCat("壁纸（受保护）", Arrays.asList(
                new File(getFilesDir(), "wallpaper_cache")), true));
        return cats;
    }

    private int countFiles(File f) {
        if (f == null || !f.exists()) return 0;
        if (f.isFile()) return 1;
        int n = 0;
        java.util.ArrayDeque<File> stack = new java.util.ArrayDeque<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        stack.push(f);
        while (!stack.isEmpty()) {
            File cur = stack.pop();
            if (cur.isDirectory()) {
                try {
                    if (!seen.add(cur.getCanonicalPath())) continue;
                } catch (Throwable ignored) { /* 取不到规范路径按普通目录走 */ }
                File[] kids = cur.listFiles();
                if (kids != null) for (File k : kids) stack.push(k);
            } else {
                n++;
            }
        }
        return n;
    }

    /** 单遍遍历：同时算字节/文件数/可释放（改前 dirSize+countFiles+reclaimable 三遍）。 */
    private void scanDir(File root, long[] acc, long cutoff) {
        if (root == null || !root.exists()) return;
        java.util.ArrayDeque<File> stack = new java.util.ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            File f = stack.pop();
            if (f.isDirectory()) {
                File[] kids = f.listFiles();
                if (kids != null) for (File k : kids) stack.push(k);
            } else {
                long len = f.length();
                acc[0] += len;
                acc[1] += 1;
                if (cutoff > 0) {
                    String n = f.getName().toLowerCase(Locale.ROOT);
                    boolean residual = n.endsWith(".tmp") || n.endsWith(".part")
                            || n.endsWith(".download") || n.startsWith(".import-");
                    if (residual || f.lastModified() < cutoff) acc[2] += len;
                }
            }
        }
    }

    private String cacheSubtitle(String name) {
        if (name.startsWith("图片")) return "海报、剧照、头像和站源图标";
        if (name.startsWith("TMDB")) return "匹配过的简介、横图、演员和分集";
        if (name.startsWith("首页")) return "冷启动先显示的分类和列表";
        if (name.startsWith("爬虫")) return "jar / py / js 源脚本";
        if (name.startsWith("网络")) return "接口响应和内置网页缓存";
        if (name.startsWith("临时")) return "字幕、主题缩略图、下载与备份残留";
        if (name.startsWith("Node")) return "Node 接口数据，属于你的内容";
        if (name.startsWith("壁纸")) return "你设置的壁纸，属于你的内容";
        return "";
    }

    private List<Row> cacheRows() {
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("正在计算缓存占用…", "后台扫描中", null));
        final LinearLayout area = paneArea;
        new Thread(() -> {
            // 打开存储页先修剪：图片缓存超上限删最旧（直连图+Glide 合并算）；
            // 自动维护到期也先清再统计，数字是清完的真实占用。
            try { trimImageCache(); } catch (Throwable ignored) { /* 修剪失败照常统计 */ }
            if (Prefs.bool("kp_cache_auto_maintain", true)) {
                long lastMaintain = Prefs.longVal("kp_cache_last_maintain", 0);
                if (System.currentTimeMillis() - lastMaintain >= 24L * 3600 * 1000) {
                    try {
                        long freed = smartCleanInternal();
                        Hawk.put("kp_cache_last_maintain", System.currentTimeMillis());
                        if (freed > 0) {
                            Hawk.put("kp_cache_last_clean", System.currentTimeMillis());
                            Hawk.put("kp_cache_last_clean_bytes", freed);
                        }
                    } catch (Throwable ignored) { /* 自动维护失败照常统计 */ }
                }
            }
            long cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000;
            List<CacheCat> cats = cacheCategories();
            long total = 0;
            for (CacheCat cat : cats) {
                long[] acc = new long[3];
                for (File d : cat.dirs) scanDir(d, acc, 0);
                cat.bytes = acc[0];
                cat.items = (int) acc[1];
                total += cat.bytes;
            }
            long[] cacheAcc = new long[3];
            scanDir(getCacheDir(), cacheAcc, cutoff);
            long[] extAcc = new long[3];
            scanDir(getExternalCacheDir(), extAcc, cutoff);
            long other = Math.max(0, cacheAcc[0] + extAcc[0] - total);
            long reclaimable = cacheAcc[2] + extAcc[2];
            long deviceFree = 0, deviceTotal = 0;
            try {
                android.os.StatFs stat =
                        new android.os.StatFs(getFilesDir().getAbsolutePath());
                deviceFree = stat.getAvailableBytes();
                deviceTotal = stat.getTotalBytes();
            } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
            long totalFinal = total + other;
            long freeFinal = deviceFree, devTotalFinal = deviceTotal;
            lastCacheTotal = totalFinal;
            lastCacheOther = other;
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                fillCachePane(area, cats, totalFinal, other,
                        freeFinal, devTotalFinal, reclaimable);
            });
        }, "cache-scan").start();
        return rows;
    }

    private void fillCachePane(LinearLayout area, List<CacheCat> cats, long total,
                               long other, long free, long devTotal,
                               long reclaimable) {
        boolean isCurrent = area == builtArea && "存储与缓存".equals(builtPane)
                && onOriginPane("存储与缓存")
                && transientArea.getVisibility() != View.VISIBLE;
        LinearLayout savedPane = paneArea;
        LinearLayout savedGroup = currentGroup;
        String savedSection = currentSection;
        View savedDivider = lastDivider;
        List<View> savedRows = new ArrayList<>(rightRows);
        area.removeAllViews();
        paneArea = area;
        currentGroup = null;
        currentSection = null;
        lastDivider = null;
        rightRows.clear();
        addStorageOverview(cats, total, other, free, devTotal, reclaimable);
        // 定版四分类卡：真实分类大小，点卡确认清理（受保护只提示）
        LinearLayout catRow = new LinearLayout(this);
        catRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams catRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        catRowLp.topMargin = Ui.dp(this, 21);
        area.addView(catRow, catRowLp);
        int catShown = 0;
        for (CacheCat cat : cats) {
            if (catShown >= 4) break;
            catShown++;
            LinearLayout tile = new LinearLayout(this);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER);
            tile.setPadding(Ui.dp(this, 12), Ui.dp(this, 14),
                    Ui.dp(this, 12), Ui.dp(this, 14));
            tile.setFocusable(true); tile.setElevation(0); tile.setStateListAnimator(null);
            tile.setBackground(cardBg(89, 15));
            RowTag ctag = new RowTag(null);
            ctag.kind = "h:cacheCat:4:" + (catShown - 1); tile.setTag(ctag);
            tile.addView(rowText(cacheShort(cat.name), 17, Color.WHITE, true));
            tile.addView(rowText(fmtSize(cat.bytes), 20, cacheColor(cat.name), true));
            tile.addView(rowText(cat.protectedCat ? "留着" : "清掉", 14,
                    cat.protectedCat ? P_FAINT : P_GREEN, true));
            final CacheCat fc = cat;
            tile.setOnClickListener(v -> {
                if (fc.protectedCat) setStatus(fc.name + "属于你的内容，不会被清理带走。");
                else if ("TMDB 资料".equals(fc.name)) confirmTmdbClean(fc);
                else confirm("清理「" + fc.name + "」" + fmtSize(fc.bytes)
                        + "？下次使用会重新下载。", "确认清理", () -> cleanCategory(fc));
            });
            pvFocusTexts(tile);
            rightRows.add(tile);
            LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (catShown > 1) tileLp.leftMargin = Ui.dp(this, 16);
            catRow.addView(tile, tileLp);
        }
        pvNote("确认键改清或留，勾好再清");
        // 智能清理 / 自选清理双钮（照 A：主钮权重1.3 高50 + 次钮权重1 间距10）
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = Ui.dp(this, 12);
        area.addView(btnRow, btnLp);
        long lastClean = Prefs.longVal("kp_cache_last_clean", 0);
        long lastBytes = Prefs.longVal("kp_cache_last_clean_bytes", 0);
        Row smart = new Row("智能清理", "", () ->
                confirm("智能清理只删 7 天前过期缓存与 .tmp/.part 残留，"
                        + "不动接口数据、壁纸、收藏历史。确定？", "确认清理",
                        this::smartClean)).primary();
        addCacheButton(btnRow, smart, 1.3f, "h:cacheBtn:2:0", false);
        Row select = new Row("自选清理", "", () -> showCacheSelect(cats));
        addCacheButton(btnRow, select, 1f, "h:cacheBtn:2:1", true);
        if (lastClean > 0) {
            TextView last = Ui.text(this, "上次清理释放 " + fmtSize(lastBytes)
                    + " · " + relativeTime(lastClean), 12, palette()[3]);
            last.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams lastLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lastLp.topMargin = Ui.dp(this, 8);
            area.addView(last, lastLp);
        }
        // 三指标卡（照 A MetricTiles：TMDB命中/首页出现/已匹配影片）
        addCacheMetrics();
        // 分类占比行
        for (CacheCat cat : cats) {
            float share = total > 0 ? (float) cat.bytes / total : 0f;
            Row row = new Row(cacheShort(cat.name),
                    fmtSize(cat.bytes) + " · " + Math.round(share * 100) + "%"
                            + (cat.protectedCat ? "" : " ›"),
                    cat.protectedCat
                            ? () -> setStatus(cat.name + "属于你的内容，不会被清理带走。")
                            : "TMDB 资料".equals(cat.name)
                                    ? () -> confirmTmdbClean(cat)
                                    : () -> confirm("清理「" + cat.name + "」"
                                            + fmtSize(cat.bytes)
                                            + "？下次使用会重新下载。", "确认清理",
                                            () -> cleanCategory(cat)))
                    .sec("分类占用")
                    .icon(cacheShort(cat.name).substring(0, 1), cacheColor(cat.name))
                    .subtitle(cacheSubtitle(cat.name) + " · " + cat.items + " 项");
            row.share = share;
            row.shareColor = cacheColor(cat.name);
            if (cat.protectedCat) row.badgeText("受保护");
            addRow(row);
        }
        if (other > 0) {
            float share = total > 0 ? (float) other / total : 0f;
            Row row = new Row("其他缓存",
                    fmtSize(other) + " · " + Math.round(share * 100) + "%", null)
                    .sec("分类占用").icon("其", 0xFF94A3B8)
                    .subtitle("未归类的缓存文件");
            row.share = share;
            row.shareColor = 0xFF94A3B8;
            addRow(row);
        }
        endGroup();
        // 设置组
        boolean storageOk = hasStorageAccess();
        addRow(new Row("文件访问权限", storageOk ? "已开启" : "未开启，点击开启 ›", () -> {
            if (hasStorageAccess()) {
                setStatus("文件访问权限已开启，本地脚本目录/本地文件可直接读写。");
            } else {
                setStatus("正在打开系统授权页，开启后返回本页。");
                requestStorageAccess();
            }
        }).sec("维护设置").icon("权", 0xFF3B82F6)
                .subtitle("本地脚本目录、本地直播文件、备份导出需要"));
        boolean autoMaintain = Prefs.bool("kp_cache_auto_maintain", true);
        addRow(new Row("自动维护", onOff(autoMaintain), () -> {
            Hawk.put("kp_cache_auto_maintain", !autoMaintain);
            buildRight("存储与缓存");
            setStatus(!autoMaintain ? "自动维护已开：打开本页时每天智能清理一次"
                    : "自动维护已关");
        }).sec("维护设置").icon("维", 0xFF14B8A6));
        if (autoMaintain) maybeAutoMaintain();
        boolean homeInstant = Prefs.bool("kp_cache_home_instant", true);
        addRow(new Row("首页秒开", onOff(homeInstant), () -> {
            Hawk.put("kp_cache_home_instant", !homeInstant);
            buildRight("存储与缓存");
            setStatus("首页秒开已" + (!homeInstant ? "打开" : "关闭"));
        }).sec("维护设置").icon("秒", 0xFF8B5CF6)
                .subtitle("冷启动/切接口先铺上次首页快照，后台再刷新"));
        int[] dayOptions = {1, 3, 7, 30};
        int tmdbDays = Prefs.integer("kp_cache_tmdb_days", 7);
        int dayIdxTmp = 2;
        for (int i = 0; i < dayOptions.length; i++)
            if (dayOptions[i] == tmdbDays) dayIdxTmp = i;
        final int dayIdx = dayIdxTmp;
        addRow(new Row("TMDB 资料保鲜期", tmdbDays + " 天 ›", () ->
                showChoice("TMDB 资料保鲜期", new String[]{"1 天", "3 天", "7 天", "30 天"},
                        dayIdx, pick -> {
                            Hawk.put("kp_cache_tmdb_days", dayOptions[pick]);
                            backToRightList();
                            setStatus("TMDB 资料保鲜期：" + dayOptions[pick] + " 天（智能清理/自动维护时按此过期）");
                        })).choices(new String[]{"1 天", "3 天", "7 天", "30 天"}, dayIdx, pick -> {
                            Hawk.put("kp_cache_tmdb_days", dayOptions[pick]);
                            setStatus("TMDB 资料保鲜期：" + dayOptions[pick] + " 天（智能清理/自动维护时按此过期）");
                        }).sec("维护设置").icon("鲜", 0xFF0EA5E9));
        int[] mbOptions = {256, 512, 1024, 2048};
        int imageMb = Prefs.integer("kp_cache_image_mb", 512);
        int mbIdxTmp = 1;
        for (int i = 0; i < mbOptions.length; i++)
            if (mbOptions[i] == imageMb) mbIdxTmp = i;
        final int mbIdx = mbIdxTmp;
        addRow(new Row("图片缓存上限",
                (imageMb >= 1024 ? (imageMb / 1024) + " GB" : imageMb + " MB") + " ›", () ->
                showChoice("图片缓存上限",
                        new String[]{"256 MB", "512 MB", "1 GB", "2 GB"}, mbIdx, pick -> {
                            Hawk.put("kp_cache_image_mb", mbOptions[pick]);
                            backToRightList();
                            setStatus("图片缓存上限：" + (mbOptions[pick] >= 1024
                                    ? (mbOptions[pick] / 1024) + " GB"
                                    : mbOptions[pick] + " MB")
                                    + "（智能清理/自动维护时按此上限删最旧图片缓存）");
                        })).choices(new String[]{"256 MB", "512 MB", "1 GB", "2 GB"}, mbIdx, pick -> {
                            Hawk.put("kp_cache_image_mb", mbOptions[pick]);
                            setStatus("图片缓存上限：" + (mbOptions[pick] >= 1024
                                    ? (mbOptions[pick] / 1024) + " GB"
                                    : mbOptions[pick] + " MB")
                                    + "（智能清理/自动维护时按此上限删最旧图片缓存）");
                        }).sec("维护设置").icon("图", 0xFF14B8A6));
        addRow(new Row("清理图片缓存", "", () -> {
            com.bumptech.glide.Glide.get(this).clearMemory();
            new Thread(() -> {
                com.bumptech.glide.Glide.get(this).clearDiskCache();
                deleteContents(new File(getCacheDir(), "direct_img"));
                main.post(() -> finishAsyncPane("存储与缓存", "图片缓存已清理。"));
            }, "clear-img").start();
        }).sec("维护设置").icon("清", 0xFF64748B));
        addRow(new Row("清理全部缓存", "", () ->
                confirm("清理全部缓存？接口与配置不受影响，下次加载会重新下载。",
                        "确认清理", () ->
                        new Thread(() -> {
                            long[] beforeAcc = new long[3];
                            scanDir(getCacheDir(), beforeAcc, 0);
                            scanDir(getExternalCacheDir(), beforeAcc, 0);
                            deleteContents(getCacheDir());
                            deleteContents(getExternalCacheDir());
                            com.bumptech.glide.Glide.get(this).clearDiskCache();
                            long[] afterAcc = new long[3];
                            scanDir(getCacheDir(), afterAcc, 0);
                            scanDir(getExternalCacheDir(), afterAcc, 0);
                            long freed = Math.max(0, beforeAcc[0] - afterAcc[0]);
                            Hawk.put("kp_cache_last_clean", System.currentTimeMillis());
                            Hawk.put("kp_cache_last_clean_bytes", freed);
                            main.post(() -> finishAsyncForm("存储与缓存",
                                    "已清理，释放约 " + fmtSize(freed)));
                        }, "clear-cache").start()))
                .sec("维护设置").icon("全", C_DANGER).danger());
        addRow(new Row("重新计算", "", () -> buildRight("存储与缓存"))
                .sec("维护设置").icon("算", 0xFF3B82F6));
        endGroup();
        PaneCache cc = paneCache.get("存储与缓存");
        if (cc != null && cc.area == area) {
            cc.rows = new ArrayList<>(rightRows);
            cc.complete = true;
        }
        if (!isCurrent) {
            rightRows.clear();
            rightRows.addAll(savedRows);
        } else if (mode == MODE_RIGHT && !rightRows.isEmpty()
                && getCurrentFocus() != null
                && !rightRows.contains(getCurrentFocus())
                && !leftRows.contains(getCurrentFocus())) {
            rightRows.get(0).requestFocus();
        }
        paneArea = savedPane;
        currentGroup = savedGroup;
        currentSection = savedSection;
        lastDivider = savedDivider;
    }

    private void addCacheButton(LinearLayout btnRow, Row row, float weight,
                                String navKind, boolean second) {
        LinearLayout savedPane = paneArea;
        LinearLayout savedGroup = currentGroup;
        String savedSection = currentSection;
        paneArea = btnRow;
        currentGroup = null;
        currentSection = null;
        int before = btnRow.getChildCount();
        addRow(row);
        View btn = btnRow.getChildAt(before);
        if (btn != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, Ui.dp(this, BIG_BTN_DP), weight);
            if (second) lp.leftMargin = Ui.dp(this, 10);
            btn.setLayoutParams(lp);
            fixBigButton(btn);
            RowTag tag = rowTag(btn);
            if (tag != null) tag.kind = navKind;
        }
        paneArea = savedPane;
        currentGroup = savedGroup;
        currentSection = savedSection;
    }

    /** 三指标卡（照 A MetricTiles）：TMDB 命中率/首页出现耗时/已匹配影片，
     *  数据来自 CacheStats 真计数（TMDB 缓存口 + 冷启动计时）。 */
    private void addCacheMetrics() {
        CacheStats.Totals stats = CacheStats.snapshot();
        long served = stats.hits + stats.stale;
        long denom = served + stats.network;
        int hitPct = denom > 0 ? Math.round(100f * served / denom) : 0;
        long instant = stats.instantMs;
        long live = stats.liveMs;
        int matched = 0;
        try {
            matched = new JSONObject(Prefs.str("tmdb_saved_matches", "{}")).length();
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = Ui.dp(this, 14);
        paneArea.addView(row, rowLp);
        addMetricTile(row, "TMDB 命中", denom > 0 ? hitPct + "%" : "—",
                served > 0 ? "少发 " + served + " 次请求" : "用得越多越省",
                0xFF14B8A6, denom > 0 ? hitPct / 100f : 0f, false);
        String homeValue = instant > 0 ? formatMetricDuration(instant)
                : live > 0 ? formatMetricDuration(live) : "—";
        String homeCaption = instant > 0 && live > 0
                ? "最新内容 " + formatMetricDuration(live)
                : live > 0 ? "上次没有快照" : "冷启动后统计";
        addMetricTile(row, "首页出现", homeValue, homeCaption,
                0xFF8B5CF6, instant > 0
                        ? Math.max(0f, Math.min(1f, 1f - instant / 5000f)) : 0f,
                true);
        addMetricTile(row, "已匹配影片", matched + " 部", "TMDB 匹配记录",
                0xFF0EA5E9, Math.min(1f, matched / 500f), true);
    }

    private static String formatMetricDuration(long ms) {
        return ms < 1000 ? ms + " ms"
                : String.format(Locale.US, "%.1f s", ms / 1000.0);
    }

    private void addMetricTile(LinearLayout row, String title, String value,
                               String caption, int color, float fraction,
                               boolean margin) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setBackground(solidBg(palette()[0], 16, alphaColor(palette()[2], 60)));
        tile.setPadding(Ui.dp(this, 14), Ui.dp(this, 12),
                Ui.dp(this, 14), Ui.dp(this, 12));
        tile.addView(iconTile(title.substring(0, 1), color, 24),
                new LinearLayout.LayoutParams(Ui.dp(this, 24), Ui.dp(this, 24)));
        TextView valueTv = Ui.text(this, value, 22, Ui.TEXT);
        valueTv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams valueLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        valueLp.topMargin = Ui.dp(this, 8);
        tile.addView(valueTv, valueLp);
        tile.addView(Ui.text(this, title, 12, palette()[3]));
        tile.addView(Ui.text(this, caption, 11.5f, palette()[3]));
        tile.addView(flexSpacer()); // 占比条贴卡底，三卡底边齐
        SettingsDetailViews.ShareBarView bar =
                new SettingsDetailViews.ShareBarView(this, fraction, color, 4);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 4));
        barLp.topMargin = Ui.dp(this, 8);
        tile.addView(bar, barLp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        if (margin) lp.leftMargin = Ui.dp(this, 10);
        row.addView(tile, lp);
    }

    /** 自选清理多选页（照 A：默认勾选除爬虫包/首页外可清类，爬虫警告，确认钮带大小）。 */
    private void showCacheSelect(List<CacheCat> cats) {
        returnRowIndex = rightRows.indexOf(getCurrentFocus());
        mode = MODE_FORM;
        clearRightTransient();
        reusePaneOnBack = false;
        formInputs.clear();
        formButtons.clear();
        TextView head = Ui.text(this, "自选清理", 18, Ui.TEXT);
        head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP);
        hlp.bottomMargin = Ui.dp(this, 12);
        transientArea.addView(head, hlp);
        List<CacheCat> selectable = new ArrayList<>();
        for (CacheCat cat : cats) if (!cat.protectedCat) selectable.add(cat);
        boolean[] checked = new boolean[selectable.size()];
        for (int i = 0; i < selectable.size(); i++) {
            String n = selectable.get(i).name;
            checked[i] = !n.startsWith("爬虫") && !n.startsWith("首页");
        }
        TextView warn = Ui.text(this,
                "爬虫包清理后会重新下载，首页随后重新加载。", 12, C_DANGER);
        LinearLayout.LayoutParams warnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        warnLp.leftMargin = Ui.dp(this, ROW_TEXT_INSET_DP);
        warnLp.bottomMargin = Ui.dp(this, 8);
        transientArea.addView(warn, warnLp);
        LinearLayout savedPane = paneArea;
        paneArea = transientArea;
        currentGroup = null;
        currentSection = null;
        List<View> savedRows = new ArrayList<>(rightRows);
        rightRows.clear();
        for (int i = 0; i < selectable.size(); i++) {
            final int idx = i;
            CacheCat cat = selectable.get(i);
            Row row = new Row(cacheShort(cat.name), fmtSize(cat.bytes), () -> {
                checked[idx] = !checked[idx];
                View cur = getCurrentFocus();
                RowTag tag = rowTag(cur);
                if (tag != null) {
                    tag.row.checkOn = checked[idx];
                    if (tag.checkView != null) tag.checkView.setChecked(checked[idx]);
                }
                updateCacheSelectTotal(selectable, checked);
            }).sec("选择要清理的分类")
                    .icon(cacheShort(cat.name).substring(0, 1), cacheColor(cat.name))
                    .subtitle(cacheSubtitle(cat.name));
            row.checkOn = checked[i];
            addRow(row);
        }
        endGroup();
        List<View> selectRows = new ArrayList<>(rightRows);
        for (View v : selectRows) {
            RowTag tag = rowTag(v);
            if (tag != null) tag.kind = "choiceV";
        }
        rightRows.clear();
        rightRows.addAll(savedRows);
        paneArea = savedPane;
        formButtons.addAll(selectRows);
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = {"清理", "取消"};
        for (int i = 0; i < labels.length; i++) {
            final int bi = i;
            Button b = Ui.capsule(this, labels[i]);
            b.setBackground(cardBg(128, 14));
            b.setTextColor(rowTextColor(bi == 0 ? C_DANGER : Color.WHITE));
            b.setTextSize(Ui.sp(this, 15));
            b.setPadding(Ui.dp(this, PAD_DP), Ui.dp(this, 10),
                    Ui.dp(this, PAD_DP), Ui.dp(this, 10));
            b.setMinWidth(0);
            if (bi == 0) b.setTag("cacheSelectConfirm");
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = Ui.dp(this, 10);
            btnRow.addView(b, lp);
            formButtons.add(b);
            b.setOnClickListener(v -> {
                if (bi == 1) {
                    backToRightList();
                    return;
                }
                List<CacheCat> chosen = new ArrayList<>();
                for (int k = 0; k < selectable.size(); k++) {
                    if (checked[k]) chosen.add(selectable.get(k));
                }
                if (chosen.isEmpty()) {
                    setStatus("先勾选要清理的分类。");
                    return;
                }
                new Thread(() -> {
                    long freed = 0;
                    for (CacheCat cat : chosen) {
                        for (File d : cat.dirs) {
                            long[] acc = new long[3];
                            scanDir(d, acc, 0);
                            freed += acc[0];
                            deleteContents(d);
                        }
                    }
                    Hawk.put("kp_cache_last_clean", System.currentTimeMillis());
                    Hawk.put("kp_cache_last_clean_bytes", freed);
                    long freedFinal = freed;
                    main.post(() -> {
                        if (!onOriginPane("存储与缓存")) {
                            stalePanes.add("存储与缓存");
                            refreshLeftStatus();
                            return;
                        }
                        if (mode == MODE_FORM) rebuildPaneFromForm("存储与缓存");
                        else buildRight("存储与缓存");
                        setStatus("已清理 " + chosen.size() + " 类，释放约 "
                                + fmtSize(freedFinal));
                    });
                }, "cache-select-clean").start();
            });
        }
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = Ui.dp(this, 16);
        transientArea.addView(btnRow, btnLp);
        updateCacheSelectTotal(selectable, checked);
        if (!formButtons.isEmpty()) {
            formButtons.get(0).requestFocus();
            formButtons.get(0).post(() -> formButtons.get(0).requestFocus());
        }
    }

    private void updateCacheSelectTotal(List<CacheCat> selectable, boolean[] checked) {
        long total = 0;
        for (int i = 0; i < selectable.size(); i++) {
            if (checked[i]) total += selectable.get(i).bytes;
        }
        for (int i = 0; i < transientArea.getChildCount(); i++) {
            View child = transientArea.getChildAt(i);
            updateCacheSelectButton(child, total);
        }
    }

    private void updateCacheSelectButton(View v, long total) {
        if ("cacheSelectConfirm".equals(v.getTag()) && v instanceof Button) {
            ((Button) v).setText("清理 " + fmtSize(total));
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                updateCacheSelectButton(g.getChildAt(i), total);
            }
        }
    }


    private long reclaimableScan() {
        long cutoff = System.currentTimeMillis() - 7L*24*3600*1000;
        long sum = 0;
        for (File root : Arrays.asList(getCacheDir(), getExternalCacheDir()))
            sum += reclaimableScan(root, cutoff);
        return sum;
    }
    private long reclaimableScan(File f, long cutoff) {
        if (f==null||!f.exists()) return 0;
        long sum=0; File[] kids=f.listFiles(); if(kids==null) return 0;
        for(File k:kids){
            if(k.isDirectory()) sum+=reclaimableScan(k,cutoff);
            else {
                String n=k.getName().toLowerCase(Locale.ROOT);
                boolean residual=n.endsWith(".tmp")||n.endsWith(".part")
                        ||n.endsWith(".download")||n.startsWith(".import-");
                if(residual||k.lastModified()<cutoff) sum+=k.length();
            }
        }
        return sum;
    }
    private int cacheColor(String name){
        if(name.startsWith("图片"))return 0xFF14B8A6;
        if(name.startsWith("TMDB"))return 0xFF0EA5E9;
        if(name.startsWith("首页"))return 0xFF8B5CF6;
        if(name.startsWith("爬虫"))return 0xFFF59E0B;
        if(name.startsWith("网络"))return 0xFF6366F1;
        if(name.startsWith("Node"))return C_OK;
        if(name.startsWith("壁纸"))return 0xFFEC4899;
        return 0xFF94A3B8;
    }
    private String cacheShort(String name){
        if(name.startsWith("图片"))return "图片";
        if(name.startsWith("爬虫"))return "爬虫包";
        if(name.startsWith("网络"))return "网络请求";
        if(name.startsWith("Node"))return "Node 接口数据";
        if(name.startsWith("壁纸"))return "壁纸";
        return name;
    }
    /** 环图：静态 Canvas 分段弧，照 A StorageDonut 136dp/描边13/中心总量。 */
    /** 备份保险箱转盘（定版图，静态绘制零动画）：有备份中心绿勾。 */
    private class VaultDialView extends View {
        private final boolean has;
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        VaultDialView(boolean has) { super(SettingsActivity.this); this.has = has; }
        @Override protected void onDraw(android.graphics.Canvas cv) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Math.min(cx, cy) * 0.92f;
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            paint.setColor(0xFF2E2E3A); paint.setStrokeWidth(r * 0.10f);
            cv.drawCircle(cx, cy, r * 0.88f, paint);
            paint.setColor(0xFF3A3A48); paint.setStrokeWidth(r * 0.045f);
            for (int i = 0; i < 12; i++) {
                double a = Math.toRadians(i * 30);
                cv.drawLine(cx + (float) Math.cos(a) * r * 0.72f,
                        cy + (float) Math.sin(a) * r * 0.72f,
                        cx + (float) Math.cos(a) * r * 0.80f,
                        cy + (float) Math.sin(a) * r * 0.80f, paint);
            }
            paint.setColor(0xFF55555F); paint.setStrokeWidth(r * 0.09f);
            for (int i = 0; i < 3; i++) {
                double a = Math.toRadians(-90 + i * 120);
                cv.drawLine(cx, cy, cx + (float) Math.cos(a) * r * 0.62f,
                        cy + (float) Math.sin(a) * r * 0.62f, paint);
                paint.setStyle(android.graphics.Paint.Style.FILL);
                cv.drawCircle(cx + (float) Math.cos(a) * r * 0.62f,
                        cy + (float) Math.sin(a) * r * 0.62f, r * 0.09f, paint);
                paint.setStyle(android.graphics.Paint.Style.STROKE);
            }
            paint.setStyle(android.graphics.Paint.Style.FILL);
            paint.setColor(0xFF17171F);
            cv.drawCircle(cx, cy, r * 0.30f, paint);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setColor(has ? 0xFF35D6A5 : 0xFF55555F);
            paint.setStrokeWidth(r * 0.07f);
            if (has) {
                android.graphics.Path ck = new android.graphics.Path();
                ck.moveTo(cx - r * 0.16f, cy);
                ck.lineTo(cx - r * 0.04f, cy + r * 0.13f);
                ck.lineTo(cx + r * 0.18f, cy - r * 0.14f);
                cv.drawPath(ck, paint);
            } else {
                cv.drawLine(cx - r * 0.12f, cy, cx + r * 0.12f, cy, paint);
            }
        }
    }

    /** 存储天平（定版图，静态绘制）：左现在总量、右清完剩余，横梁按可释放比例倾斜。 */
    private class BalanceView extends View {
        private final long total, remain;
        private final android.graphics.Paint paint =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint tp =
                new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        BalanceView(long total, long remain) {
            super(SettingsActivity.this); this.total = total; this.remain = remain;
        }
        @Override protected void onDraw(android.graphics.Canvas cv) {
            float w = getWidth(), h = getHeight();
            float cx = w / 2f;
            float beamY = h * 0.30f;
            float half = w * 0.34f;
            float tilt = total > 0
                    ? Math.min(1f, (total - remain) / (float) total) * h * 0.10f : 0;
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setColor(0xFF55555F);
            paint.setStrokeWidth(Ui.dp(SettingsActivity.this, 3));
            cv.drawLine(cx - half, beamY + tilt, cx + half, beamY - tilt, paint);
            cv.drawLine(cx, beamY, cx, h * 0.82f, paint);
            cv.drawLine(cx - w * 0.10f, h * 0.86f, cx + w * 0.10f, h * 0.86f, paint);
            paint.setStyle(android.graphics.Paint.Style.FILL);
            paint.setColor(0xFF8E8E99);
            cv.drawCircle(cx, beamY, Ui.dp(SettingsActivity.this, 5), paint);
            drawPan(cv, cx - half, beamY + tilt, fmtSize(total), "现在", 0xFFFF8A3D);
            drawPan(cv, cx + half, beamY - tilt, fmtSize(remain), "清完剩余", 0xFF35D6A5);
        }
        private void drawPan(android.graphics.Canvas cv, float x, float y,
                             String big, String label, int color) {
            float drop = getHeight() * 0.16f;
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setColor(0xFF55555F);
            paint.setStrokeWidth(Ui.dp(SettingsActivity.this, 1.5f));
            float pw = getWidth() * 0.11f;
            cv.drawLine(x, y, x - pw, y + drop, paint);
            cv.drawLine(x, y, x + pw, y + drop, paint);
            android.graphics.Path pan = new android.graphics.Path();
            pan.moveTo(x - pw, y + drop);
            pan.quadTo(x, y + drop + getHeight() * 0.10f, x + pw, y + drop);
            paint.setColor(color);
            paint.setStrokeWidth(Ui.dp(SettingsActivity.this, 3));
            cv.drawPath(pan, paint);
            tp.setTextAlign(android.graphics.Paint.Align.CENTER);
            tp.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            tp.setTextSize(Ui.sp(SettingsActivity.this, 20));
            tp.setColor(Color.WHITE);
            cv.drawText(big, x, y + drop + getHeight() * 0.24f, tp);
            tp.setTypeface(android.graphics.Typeface.DEFAULT);
            tp.setTextSize(Ui.sp(SettingsActivity.this, 11.5f));
            tp.setColor(0xFF9A9AA6);
            cv.drawText(label, x, y + drop + getHeight() * 0.24f
                    + Ui.dp(SettingsActivity.this, 18), tp);
        }
    }

    private class DonutView extends View {
        private final android.graphics.Paint paint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint tp=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final java.util.List<long[]> segs=new ArrayList<>(); // bytes,color
        final long total; final String center;
        DonutView(java.util.List<CacheCat> cats,long other,long total){
            super(SettingsActivity.this); this.total=Math.max(1,total);
            this.center=fmtSize(total);
            for(CacheCat c:cats) if(c.bytes>0) segs.add(new long[]{c.bytes,cacheColor(c.name)});
            if(other>0) segs.add(new long[]{other,0xFF64748B});
            setFocusable(false);
        }
        @Override protected void onDraw(android.graphics.Canvas cv){
            super.onDraw(cv);
            float stroke=Ui.dp(SettingsActivity.this,13);
            float r=Math.min(getWidth(),getHeight())/2f-stroke/2f-2;
            float cx=getWidth()/2f, cy=getHeight()/2f;
            paint.setStyle(android.graphics.Paint.Style.STROKE); paint.setStrokeWidth(stroke);
            paint.setStrokeCap(android.graphics.Paint.Cap.BUTT);
            paint.setColor(0x33FFFFFF); cv.drawArc(cx-r,cy-r,cx+r,cy+r,0,360,false,paint);
            float start=-90f;
            for(long[] seg:segs){
                float sweep=360f*seg[0]/total;
                float draw=Math.max(0,sweep-(segs.size()>1?2f:0));
                paint.setColor((int)seg[1]);
                if(draw>0) cv.drawArc(cx-r,cy-r,cx+r,cy+r,start,draw,false,paint);
                start+=sweep;
            }
            tp.setColor(0xFFD6EAF8); tp.setTextAlign(android.graphics.Paint.Align.CENTER);
            tp.setTextSize(Ui.sp(SettingsActivity.this,11));
            cv.drawText("缓存占用",cx,cy-Ui.dp(SettingsActivity.this,16),tp);
            tp.setColor(Color.WHITE); tp.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            tp.setTextSize(Ui.sp(SettingsActivity.this,24));
            cv.drawText(center,cx,cy+Ui.dp(SettingsActivity.this,10),tp);
            tp.setTypeface(android.graphics.Typeface.DEFAULT);
            tp.setColor(0xFFD6EAF8); tp.setTextSize(Ui.sp(SettingsActivity.this,11));
            cv.drawText(segs.size()+" 类",cx,cy+Ui.dp(SettingsActivity.this,28),tp);
        }
    }
    private class DeviceBarView extends View {
        private final android.graphics.Paint paint=new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        final float appFrac, usedFrac;
        DeviceBarView(long app,long free,long total){
            super(SettingsActivity.this); setFocusable(false);
            appFrac=total>0?(float)app/total:0;
            usedFrac=total>0?(float)(total-free)/total:0;
        }
        @Override protected void onDraw(android.graphics.Canvas cv){
            super.onDraw(cv);
            float h=getHeight(), w=getWidth(), r=h/2f;
            paint.setColor(0x33FFFFFF);
            cv.drawRoundRect(0,0,w,h,r,r,paint);
            paint.setColor(0xFF94A3B8);
            float usedW=w*Math.min(1,usedFrac);
            if(usedW>0) cv.drawRoundRect(0,0,usedW,h,r,r,paint);
            paint.setColor(0xFF22D3EE);
            float appW=appFrac>0?Math.max(Ui.dp(SettingsActivity.this,3),w*appFrac):0;
            if(appW>0) cv.drawRoundRect(0,0,appW,h,r,r,paint);
        }
    }
    private void addStorageOverview(java.util.List<CacheCat> cats,long total,long other,
            long free,long devTotal,long reclaimable){
        LinearLayout card=heroCard(0xFF0E7490);
        
        BalanceView balance=new BalanceView(total, Math.max(0,total-reclaimable));
        LinearLayout.LayoutParams balLp=new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,Ui.dp(this,260));
        balLp.topMargin=Ui.dp(this,6); card.addView(balance,balLp);
        TextView balNote=heroText(reclaimable>0
                ?"清掉 "+fmtSize(reclaimable)+" · 收藏和历史不动"
                :"没有可释放的过期缓存，收藏和历史不动",17,Color.WHITE,true);
        balNote.setGravity(Gravity.CENTER);
        card.addView(balNote);
        TextView scan=heroText("扫描于 刚刚",11,0xFF9A9AA6,false);
        LinearLayout.LayoutParams scanLp=new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        scanLp.topMargin=Ui.dp(this,10); card.addView(scan,scanLp);
        LinearLayout mid=new LinearLayout(this);
        mid.setOrientation(LinearLayout.HORIZONTAL); mid.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams midLp=new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        midLp.topMargin=Ui.dp(this,14); card.addView(mid,midLp);
        DonutView donut=new DonutView(cats,other,total);
        mid.addView(donut,new LinearLayout.LayoutParams(Ui.dp(this,136),Ui.dp(this,136)));
        LinearLayout legend=new LinearLayout(this);
        legend.setOrientation(LinearLayout.VERTICAL);
        legend.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams legLp=new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT,1f);
        legLp.leftMargin=Ui.dp(this,18); mid.addView(legend,legLp);
        java.util.List<CacheCat> sorted=new ArrayList<>(cats);
        sorted.sort((a,b)->Long.compare(b.bytes,a.bytes));
        int shown=0;
        for(CacheCat c:sorted){
            if(c.bytes<=0||shown>=5) continue; shown++;
            LinearLayout row=new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
            TextView dot=heroText("●",10,cacheColor(c.name),true);
            row.addView(dot);
            TextView nm=heroText(cacheShort(c.name),12.5f,Color.WHITE,false);
            LinearLayout.LayoutParams nlp=new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,1f);
            nlp.leftMargin=Ui.dp(this,8); row.addView(nm,nlp);
            row.addView(heroText(fmtSize(c.bytes),12.5f,0xFFD6EAF8,false));
            LinearLayout.LayoutParams rlp=new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
            if(legend.getChildCount()>0) rlp.topMargin=Ui.dp(this,9);
            legend.addView(row,rlp);
        }
        if(other>0&&shown<6){
            LinearLayout row=new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER_VERTICAL);
            row.addView(heroText("●",10,0xFF64748B,true));
            TextView nm=heroText("其他",12.5f,Color.WHITE,false);
            LinearLayout.LayoutParams nlp=new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT,1f);
            nlp.leftMargin=Ui.dp(this,8); row.addView(nm,nlp);
            row.addView(heroText(fmtSize(other),12.5f,0xFFD6EAF8,false));
            LinearLayout.LayoutParams rlp=new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
            if(legend.getChildCount()>0) rlp.topMargin=Ui.dp(this,9);
            legend.addView(row,rlp);
        }
        if(shown==0) legend.addView(heroText("一点缓存都没有",12.5f,0xFFD6EAF8,false));
        // 设备存储条
        LinearLayout devRow=new LinearLayout(this);
        devRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams devLp=new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        devLp.topMargin=Ui.dp(this,18); card.addView(devRow,devLp);
        TextView devT=heroText("设备存储",12,0xFFD6EAF8,false);
        devRow.addView(devT,new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT,1f));
        devRow.addView(heroText(devTotal>0?"剩余 "+fmtSize(free)+" / "+fmtSize(devTotal):"",
                12,Color.WHITE,false));
        DeviceBarView bar=new DeviceBarView(total,free,devTotal);
        LinearLayout.LayoutParams barLp=new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,Ui.dp(this,8));
        barLp.topMargin=Ui.dp(this,8); card.addView(bar,barLp);
        long otherUsed=devTotal>0?Math.max(0,devTotal-free-total):0;
        String pct=devTotal>0?String.format(Locale.ROOT,"%.1f%%",100f*total/devTotal):"0%";
        TextView foot=heroText("● 本应用缓存 "+pct+"   ● 其他占用 "+fmtSize(otherUsed),
                11,0xFFD6EAF8,false);
        LinearLayout.LayoutParams footLp=new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        footLp.topMargin=Ui.dp(this,8); card.addView(foot,footLp);
        // 可释放提示
        LinearLayout call=new LinearLayout(this);
        call.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cb=new GradientDrawable();
        cb.setColor(0x3322D3EE); cb.setCornerRadius(Ui.dp(this, Ui.cornerDp(14)));
        call.setBackground(cb);
        call.setPadding(Ui.dp(this,14),Ui.dp(this,12),Ui.dp(this,14),Ui.dp(this,12));
        LinearLayout.LayoutParams callLp=new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        callLp.topMargin=Ui.dp(this,16); card.addView(call,callLp);
        call.addView(heroText(reclaimable>0?"可安全释放 "+fmtSize(reclaimable):"没有可释放的过期缓存",
                14,Color.WHITE,true));
        TextView cs=heroText("只删过期资料和残留文件 · 受保护内容不受影响",11,0xFFD6EAF8,false);
        LinearLayout.LayoutParams csLp=new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        csLp.topMargin=Ui.dp(this,3); call.addView(cs,csLp);
    }

    /** 清 TMDB 资料时照 A 给「同时清除匹配记录」选项（已匹配 N 部）。 */
    private void confirmTmdbClean(CacheCat cat) {
        int matched = 0;
        try {
            matched = new JSONObject(Prefs.str("tmdb_saved_matches", "{}")).length();
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        final int matchedFinal = matched;
        showForm(new String[]{}, new String[]{},
                new String[]{"清理", "清理并同时清除匹配记录", "取消"}, r -> {
                    if ("1".equals(r[0])) {
                        Hawk.delete("tmdb_saved_matches");
                        cleanCategory(cat);
                        setStatus("TMDB 资料与 " + matchedFinal + " 部匹配记录已清理。");
                    } else if ("0".equals(r[0])) {
                        cleanCategory(cat);
                    } else {
                        backToRightList();
                    }
                });
        setStatus("清理「TMDB 资料」" + fmtSize(cat.bytes) + "？下次使用会重新下载。"
                + "已匹配 " + matchedFinal + " 部，可同时清除匹配记录。");
    }

    private void cleanCategory(CacheCat cat) {
        final boolean fromForm = mode == MODE_FORM;
        new Thread(() -> {
            long before = 0;
            for (File d : cat.dirs) before += dirSize(d);
            if (cat.name.startsWith("图片")) {
                main.post(() -> com.bumptech.glide.Glide.get(this).clearMemory());
                com.bumptech.glide.Glide.get(this).clearDiskCache();
            }
            for (File d : cat.dirs) deleteContents(d);
            if (cat.name.startsWith("首页")) {
                // 快照在 Hawk 里还有一份，只删文件清不干净、秒开还会读旧的
                try {
                    Hawk.delete("native_home_cache");
                    String api = Hawk.get(
                            com.github.tvbox.osc.util.HawkConfig.API_URL, "");
                    Hawk.delete("native_home_cache_"
                            + Integer.toHexString(api == null ? 0 : api.hashCode()));
                } catch (Throwable ignored) {}
            }
            long after = 0;
            for (File d : cat.dirs) after += dirSize(d);
            long freed = Math.max(0, before - after);
            Hawk.put("kp_cache_last_clean", System.currentTimeMillis());
            Hawk.put("kp_cache_last_clean_bytes", freed);
            main.post(() -> finishAsync("存储与缓存",
                    "「" + cat.name + "」已清理，释放约 " + fmtSize(freed), fromForm));
        }, "clear-cat").start();
    }

    /** 智能清理真删：过期缓存文件（TMDB 资料按「保鲜期」天数，其余 7 天）
     *  + .tmp/.part/.download 残留 + 图片缓存超上限删最旧；受保护目录不碰。 */
    private long smartCleanInternal() {
        long now = System.currentTimeMillis();
        long cutoff = now - 7L * 24 * 3600 * 1000;
        int tmdbDays = Math.max(1, Prefs.integer("kp_cache_tmdb_days", 7));
        long tmdbCutoff = now - tmdbDays * 24L * 3600 * 1000;
        long freed = 0;
        List<File> roots = Arrays.asList(getCacheDir(), getExternalCacheDir());
        for (File root : roots) freed += deleteExpired(root, cutoff, tmdbCutoff);
        freed += trimImageCache();
        return freed;
    }

    /** 图片缓存上限真执行：Glide 磁盘缓存超限时按最后修改时间删最旧文件。 */
    private long trimImageCache() {
        long limit = Math.max(64, Prefs.integer("kp_cache_image_mb", 512)) * 1024L * 1024L;
        List<File> files = new ArrayList<>();
        long[] total = {0};
        for (File root : Arrays.asList(getCacheDir(), getExternalCacheDir())) {
            if (root == null) continue;
            collectFiles(new File(root, "image_manager_disk_cache"), files, total);
            collectFiles(new File(root, "direct_img"), files, total);
        }
        if (total[0] <= limit) return 0;
        files.sort((a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        long freed = 0;
        for (File f : files) {
            if (total[0] - freed <= limit) break;
            long size = f.length();
            if (f.delete()) freed += size;
        }
        return freed;
    }

    private void collectFiles(File f, List<File> out, long[] total) {
        if (f == null || !f.exists()) return;
        java.util.ArrayDeque<File> stack = new java.util.ArrayDeque<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        stack.push(f);
        while (!stack.isEmpty()) {
            File cur = stack.pop();
            if (cur.isDirectory()) {
                try {
                    if (!seen.add(cur.getCanonicalPath())) continue;
                } catch (Throwable ignored) { /* 取不到规范路径按普通目录走 */ }
                File[] kids = cur.listFiles();
                if (kids != null) for (File k : kids) stack.push(k);
            } else {
                out.add(cur);
                total[0] += cur.length();
            }
        }
    }

    private long deleteExpired(File f, long cutoff, long tmdbCutoff) {
        if (f == null || !f.exists()) return 0;
        long freed = 0;
        java.util.ArrayDeque<File> stack = new java.util.ArrayDeque<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        stack.push(f);
        while (!stack.isEmpty()) {
            File k = stack.pop();
            if (k.isDirectory()) {
                try {
                    if (!seen.add(k.getCanonicalPath())) continue;
                } catch (Throwable ignored) { /* 取不到规范路径按普通目录走 */ }
                File[] kids = k.listFiles();
                if (kids != null) for (File kid : kids) stack.push(kid);
            } else {
                String n = k.getName().toLowerCase(Locale.ROOT);
                boolean residual = n.endsWith(".tmp") || n.endsWith(".part")
                        || n.endsWith(".download") || n.startsWith(".import-");
                // TMDB 资料文件按保鲜期过期，其余缓存 7 天
                long limit = k.getAbsolutePath().toLowerCase(Locale.ROOT)
                        .contains("tmdb") ? tmdbCutoff : cutoff;
                if (residual || k.lastModified() < limit) {
                    long size = k.length();
                    if (k.delete()) freed += size;
                }
            }
        }
        return freed;
    }

    private void smartClean() {
        new Thread(() -> {
            long freed = smartCleanInternal();
            Hawk.put("kp_cache_last_clean", System.currentTimeMillis());
            Hawk.put("kp_cache_last_clean_bytes", freed);
            Hawk.put("kp_cache_last_maintain", System.currentTimeMillis());
            main.post(() -> finishAsyncPane("存储与缓存",
                    freed > 0 ? "智能清理完成，释放约 " + fmtSize(freed)
                            : "没有过期内容需要清理。"));
        }, "smart-clean").start();
    }

    private void maybeAutoMaintain() {
        long last = Prefs.longVal("kp_cache_last_maintain", 0);
        if (System.currentTimeMillis() - last < 24L * 3600 * 1000) return;
        new Thread(() -> {
            long freed = smartCleanInternal();
            Hawk.put("kp_cache_last_maintain", System.currentTimeMillis());
            if (freed > 0) {
                Hawk.put("kp_cache_last_clean", System.currentTimeMillis());
                Hawk.put("kp_cache_last_clean_bytes", freed);
            }
        }, "auto-maintain").start();
    }

    private File diagDir() {
        File base = getExternalFilesDir(null);
        return new File(base == null ? getFilesDir() : base, "diagnostics");
    }

    private List<File> allLogFiles() {
        java.util.Map<String, File> map = new java.util.LinkedHashMap<>();
        try {
            for (DiagnosticLogger.LogFile lf : DiagnosticLogger.listLogFiles()) {
                map.put(lf.file.getAbsolutePath(), lf.file);
            }
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        File[] logs = diagDir().listFiles((d, n) -> n.endsWith(".log"));
        if (logs != null) for (File f : logs) map.put(f.getAbsolutePath(), f);
        List<File> list = new ArrayList<>(map.values());
        list.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        return list;
    }


    private void exportLogs() {
        setStatus("正在打包日志…");
        new Thread(() -> {
            File zip = null;
            try {
                zip = DiagnosticLogger.exportZip(this);
            } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
            if (zip == null) {
                try {
                    File dir = new File(getExternalFilesDir(null), "diagnostics");
                    dir.mkdirs();
                    zip = new File(dir, "Yingshiche_logs_"
                            + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT)
                                    .format(new Date()) + ".zip");
                    long logTotal = 0;
                    try (java.util.zip.ZipOutputStream out =
                                 new java.util.zip.ZipOutputStream(
                                         new FileOutputStream(zip))) {
                        for (File f : allLogFiles()) {
                            if (logTotal > 64L * 1024 * 1024) break;
                            out.putNextEntry(new java.util.zip.ZipEntry(f.getName()));
                            try (FileInputStream in = new FileInputStream(f)) {
                                logTotal += copyStream(in, out,
                                        64L * 1024 * 1024 - logTotal);
                            }
                            out.closeEntry();
                        }
                    }
                } catch (Throwable e) {
                    zip = null;
                }
            }
            File result = zip;
            main.post(() -> {
                if (!onOriginPane("日志与诊断")) {
                    stalePanes.add("日志与诊断");
                    return;
                }
                if (result == null) {
                    setStatus("没有可导出的日志。");
                    return;
                }
                setStatus("已导出到 " + result.getAbsolutePath());
            });
        }, "log-export").start();
    }

    /** 日志查看 + 关键词筛选：日志区独立可聚焦滚动（上下翻看全栈），按钮常驻可见。 */
    private void showLogFile(File f, String query) {
        mode = MODE_FORM;
        clearRightTransient();
        formInputs.clear();
        formButtons.clear();
        String text;
        try {
            text = DiagnosticLogger.readPreview(f, 60000);
            if (text == null || text.startsWith("读取失败")) {
                byte[] buf = new byte[(int) Math.min(f.length(), 60000)];
                FileInputStream in = new FileInputStream(f);
                if (f.length() > buf.length) in.skip(f.length() - buf.length);
                int read = in.read(buf);
                in.close();
                text = new String(buf, 0, Math.max(0, read), "UTF-8");
            }
        } catch (Throwable e) {
            text = "读取失败：" + e.getMessage();
        }
        final String logText = text;
        String[] lines = text.split("\n");
        List<String> filtered = new ArrayList<>();
        for (String line : lines) {
            if (line.trim().isEmpty()) continue;
            if (query.isEmpty()
                    || line.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT))) {
                filtered.add(line);
            }
        }
        boolean crash = f.getName().startsWith("crash_");
        LinearLayout detail = new LinearLayout(this);
        detail.setOrientation(LinearLayout.VERTICAL);
        detail.setPadding(Ui.dp(this, 14), Ui.dp(this, 14),
                Ui.dp(this, 14), Ui.dp(this, 14));
        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        headRow.addView(iconTile(crash ? "崩" : "行",
                crash ? C_DANGER : 0xFF6366F1, 44),
                new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        LinearLayout headTexts = new LinearLayout(this);
        headTexts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams htLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        htLp.leftMargin = Ui.dp(this, 12);
        headRow.addView(headTexts, htLp);
        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView head = Ui.text(this, crash ? "崩溃日志" : "运行日志", 18, Ui.TEXT);
        head.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        titleRow.addView(head);
        TextView badge = badgeView(crash ? "CRASH" : "RUNTIME",
                crash ? C_DANGER : 0xFF6366F1);
        LinearLayout.LayoutParams badgeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        badgeLp.leftMargin = Ui.dp(this, 8);
        titleRow.addView(badge, badgeLp);
        headTexts.addView(titleRow);
        headTexts.addView(Ui.text(this, "命中 " + filtered.size() + " / "
                + lines.length + " 行"
                + (query.isEmpty() ? "" : "（关键词「" + query + "」）")
                + " · 上下滚动看全栈，右键到按钮", 12, palette()[3]));
        detail.addView(headRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        String[][] infos = {
                {"文件", f.getName()},
                {"大小", fmtSize(f.length())},
                {"修改时间", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                        Locale.ROOT).format(new Date(f.lastModified()))},
                {"命中行", filtered.size() + " / " + lines.length},
        };
        for (String[] info : infos) {
            LinearLayout infoRow = new LinearLayout(this);
            infoRow.setOrientation(LinearLayout.HORIZONTAL);
            infoRow.setGravity(Gravity.CENTER_VERTICAL);
            infoRow.setPadding(Ui.dp(this, 16), Ui.dp(this, 11),
                    Ui.dp(this, 16), Ui.dp(this, 11));
            TextView label = Ui.text(this, info[0], 13, palette()[3]);
            infoRow.addView(label, new LinearLayout.LayoutParams(
                    Ui.dp(this, 72), ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView value = Ui.text(this, info[1], 13, Ui.TEXT);
            value.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            value.setSingleLine(true);
            value.setEllipsize(TextUtils.TruncateAt.END);
            infoRow.addView(value, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            detail.addView(infoRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        StringBuilder sb = new StringBuilder();
        for (String line : filtered) sb.append(line).append("\n");
        TextView tv = Ui.text(this, sb.length() == 0
                ? "没有命中行，换个关键词试试" : sb.toString(), 12.5f, Ui.MUTED);
        tv.setSingleLine(false);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setLineSpacing(0, 1.44f);
        tv.setShadowLayer(0, 0, 0, 0);
        tv.setPadding(Ui.dp(this, 14), Ui.dp(this, 14),
                Ui.dp(this, 14), Ui.dp(this, 14));
        tv.setBackground(solidBg(palette()[0], 14, alphaColor(palette()[2], 102)));
        tv.setMinHeight(Ui.dp(this, 120));
        LinearLayout.LayoutParams tvCardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        tvCardLp.topMargin = Ui.dp(this, 10);
        detail.addView(tv, tvCardLp);
        // clearRightTransient 已把 logScroll 置空，这里必须新建，
        // 旧代码直接 addView 空指针，点崩溃日志闪退回主页即此。
        logScroll = new ScrollView(this);
        logScroll.setFocusable(true);
        logScroll.setVerticalScrollBarEnabled(false);
        logScroll.setSmoothScrollingEnabled(false);
        logScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        logScroll.setClipChildren(true);
        logScroll.addView(detail, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // 高度占满右栏剩余空间，按钮行留在屏内（原来按钮在长文下方、焦点困在下面翻不上来）
        int avail = rightScroll.getHeight();
        int logH = avail > 0 ? Math.max(Ui.dp(this, 200), avail - Ui.dp(this, 118))
                : Ui.dp(this, 320);
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, logH);
        tvLp.topMargin = Ui.dp(this, 8);
        transientArea.addView(logScroll, tvLp);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String[] labels = {"筛选关键词", "删除这份日志", "返回列表"};
        // 一排等高、单行字不裁：旧版左右内边距 27dp 太宽，
        // 长标签（筛选/删除）被挤成两行、比其他高一截不齐。
        logScroll.setId(View.generateViewId());
        Button[] logBtns = new Button[labels.length];
        for (int i = 0; i < labels.length; i++) {
            final int bi = i;
            Button b = Ui.capsule(this, labels[i]);
            logBtns[i] = b;
            b.setId(View.generateViewId());
            b.setSingleLine(true);
            b.setTextSize(Ui.sp(this, 13.5f));
            b.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
            b.setMinWidth(0);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, Ui.dp(this, 46), 1f);
            if (i > 0) lp.leftMargin = Ui.dp(this, 10);
            row.addView(b, lp);
            formButtons.add(b);
            b.setOnClickListener(v -> {
                if (bi == 0) {
                    showForm(new String[]{"关键词（接口域名/源名称/错误）"},
                            new String[]{query}, new String[]{"筛选", "清除筛选", "取消"}, r -> {
                                if ("0".equals(r[0])) showLogFile(f, r[1]);
                                else if ("1".equals(r[0])) showLogFile(f, "");
                                else showLogFile(f, query);
                            });
                } else if (bi == 1) {
                    confirm("删除这份日志？", "确认删除", () -> {
                        boolean deleted = f.delete();
                        backToRightList();
                        setStatus(deleted ? "日志已删除。" : "删除失败。");
                    });
                } else {
                    backToRightList();
                }
            });
        }
        // 焦点四向：左右同排走、上回日志区、下停原地不乱跳
        for (int i = 0; i < logBtns.length; i++) {
            logBtns[i].setNextFocusLeftId(
                    logBtns[Math.max(0, i - 1)].getId());
            logBtns[i].setNextFocusRightId(
                    logBtns[Math.min(logBtns.length - 1, i + 1)].getId());
            logBtns[i].setNextFocusUpId(logScroll.getId());
            logBtns[i].setNextFocusDownId(logBtns[i].getId());
        }
        row.setClipChildren(true);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = Ui.dp(this, 14);
        transientArea.addView(row, rlp);
        // 焦点先进日志区，停在最新一行（栈尾），上键往上翻看全栈
        logScroll.requestFocus();
        logScroll.post(() -> logScroll.scrollTo(0, tv.getHeight()));
    }

    @Override
    protected void onDestroy() {
        traktPollGen++;
        traktLoggingIn = false;
        stopQrPush();
        cancelPendingPane();
        if (statusHide != null) { main.removeCallbacks(statusHide); statusHide = null; }
        super.onDestroy();
    }

    // ------------------------------------------------------------ 更新日志 / 欢迎信 / 关于

    private List<Row> yscQrRows() {
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("同步密钥", "TMDB / MDBList / Trakt ›",
                () -> startActivity(new android.content.Intent(this, YscQrActivity.class)
                        .putExtra("mode", "keys"))));
        rows.add(new Row("扫码推送", "接口 / 直播 / 视频 ›",
                () -> startActivity(new android.content.Intent(this, YscQrActivity.class)
                        .putExtra("mode", "push"))));
        rows.add(new Row("壳子弹幕地址", "扫码输入 ›",
                () -> startActivity(new android.content.Intent(this, YscQrActivity.class)
                        .putExtra("mode", "danmaku_shell"))));
        rows.add(new Row("LogVar地址", "扫码输入 ›",
                () -> startActivity(new android.content.Intent(this, YscQrActivity.class)
                        .putExtra("mode", "danmaku_logvar"))));
        rows.add(new Row("账号登录", YscLogin.isLoggedIn()
                ? "已登录：" + YscLogin.savedUser() + "，点击退出登录 ›"
                : "未登录，填账号密码 imei ›",
                () -> {
                    if (YscLogin.isLoggedIn()) {
                        confirm("退出登录？账号、密码、imei 与影视车接口将清除，"
                                        + "回首页自动检测并重新登录。",
                                "退出登录", () -> {
                                    YscLogin.logout();
                                    rebuildPaneFromForm("扫码同步/推送");
                                    setStatus("已退出登录，回首页将重新检测登录。");
                                });
                    } else {
                        startActivity(new android.content.Intent(
                                this, YscLoginActivity.class));
                    }
                }));
        rows.add(new Row("登录同步", "账号密码扫码同步，imei 自己填 ›",
                () -> startActivity(new android.content.Intent(this, YscQrActivity.class)
                        .putExtra("mode", "login"))));
        return rows;
    }

    private List<Row> yscSponsorRows() {
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("赞助荣誉墙", "查看名单 ›",
                () -> startActivity(new android.content.Intent(this, YscSponsorsActivity.class))));
        return rows;
    }

    private List<Row> changelogRows() {
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("v" + appVersionName() + " 电视版", "2027-01-02", null));
        // 更新日志清零：旧记录全部删除，从本版开始只写更新、修复、版本提升。
        String[] items = {
                "版本提升：电视版 v1.8.4，32 位与 64 位分包",
                "修复：官源后集画质不再忽高忽低，解析短时间收集多个结果按画质选最高，不再谁先返回用谁；画质档名对不上时按档位等级回退，不再落到低画质档；芒果排除超级解析抢先，4K 官解优先并短时间等最高画质，超级解析只在官解失败时作回退",
                "更新：软件内部命名统一为影视车，日志标签、崩溃堆栈与日志导出文件名同步统一，旧跳过片头片尾设置和旧备份文件自动迁移不丢失",
                "修复：Node 猫源（index.js.md5）首次加载提示正在启动 Node.js 并显示下载进度与已等待时长，不再空白像拉取不到；首启下载源文件给足时间、中途不再被掐死重下，校验文件拉取失败自动重试；猫源加载失败或中途强退不再堵死，重启自动切回上一好接口，同源启动不重复排队，切走旧猫源不再覆盖新接口，有上次站点先铺出来，状态行可点开切接口",
                "修复：接口只验证一次，验证成功后记住，之后每次启动不再提示正在验证接口、进设置也不再重复验证；换账号或退出重新登录才再验证一次，账号失效仍会提示验证失败并回到登录页，离线或超时不会被踢、设置照常能用",
                "更新：节日主题背景与节日启动页同步，14 个节日窗口内整个软件背景自动换对应节日纯背景，平时保持自己设置的原背景原样，内容区压暗保证可读；与节日启动页共用同一开关，关掉恢复原背景，平时启动视频不变；元旦只认 1 月 1 日当天",
                "更新：节日启动页，元旦、小年、除夕、春节、元宵、清明、五一、端午、七夕、中秋、国庆、重阳、冬至、圣诞 14 个节日到时自动显示精致整图启动页（含原 Logo、「影视车」大字、「打造一站式观影体验」、祥云与每节日专属元素、机器人吉祥物和节日徽章，并叠加粒子、烟花、雨雪星点等轻动画），平时保持原启动视频，遥控按任意键跳过；设置主题与外观可开关、逐个预览 14 个节日",
                "修复：历史播放点进来按上次集数和进度续播，不再从头播；点播被判成直播流也照样落续播位置，看到接近片尾还剩几分钟同样续播，起播瞬间不把旧进度清掉",
                "版本提升：电视版 v1.8.3，32 位与 64 位分包",
                "修复：弹幕高峰不再同行重叠，轨道全忙时舍弃多余弹幕；弹幕优先走 LogVar 秒加载，壳子弹幕地址改走同逻辑自动匹配，不再提示未搜到，壳子、接口自带、LogVar 任一有地址即可开启，设置不填默认用接口弹幕、播放开关默认开，壳子弹幕地址可扫码输入",
                "更新：设置主题与外观新增桌面图标样式，九款可选（经典彩环、深海影院、曜石金、樱粉、青瓷绿、落日橙、紫夜星空、奶白极简、中国红），默认保持原图标，切换不丢登录；切换补齐横幅图并自检，旧图标未变时提示重新添加或重启电视",
                "修复：在线更新按 32 位与 64 位分别选包，不串包",
                "修复：强制刷新加内部成功回调，进入首页后 3 秒首刷（免责声明只首次安装弹，首次确认后进首页与后续直接进首页同路），无信号马上二刷、等 2 秒三刷后停，每分钟最多 3 次，手动刷新取消自动重试；设置里强制刷新回首页真生效，长按左上角图标也可刷新接口",
                "修复：播放中不再跳系统屏保，播放页常亮（暂停、缓冲、切集都不进屏保）",
                "修复：上次崩溃弹窗补上异常与堆栈，不再只有时间设备等头部信息，拍照发回能直接定位",
                "版本提升：电视版 v1.8.2，32 位与 64 位分包",
                "版本提升：电视版 v1.8.0",
                "更新：设置主题与外观新增天气城市，手动填城市优先、留空自动定位；顶栏天气定位多源兜底、失败自动重试，天气接口改走备用线路、取到后立即显示在右上角时钟旁",
                "修复：官源线路播放恢复，本地代理地址原样交付不再误换端口；原端口有服务在监听时不误换，只有写死别家本地代理端口、原端口连不上时才换成本壳代理，本地代理地址带上当前站源并探活，探活失败自动换网页嗅探兜底",
                "版本提升：电视版 v1.7.8",
                "更新：解析成功提示解析来自哪个解析器，和手机端一致；解析等待时间拉长，慢解析和网页嗅探给足时间，不再中途换源",
                "修复：播放出错不再自动切换播放器，先自恢复和重新解析，再换线路或换源，切内核后详情不再后台抢地址",
                "更新：扫码推送新增接收文件，手机可推送 APK 安装包和压缩包到电视，安装包自动打开系统安装器，压缩包保存到下载目录",
                "版本提升：电视版 v" + appVersionName() + "，更新日志从本版开始记录",
                "更新：首次打开改为影视车欢迎信",
                "修复：未登录时显示登录框，扫码登录自动填写账号密码",
                "更新：更新日志只记录更新、修复和版本提升，一个功能一条、只保留最新一条，重复反复修改的旧记录删除；左侧影视车标志和版本号固定不动并顶对齐，右侧日志单独滚动",
                "更新：赞助荣誉墙换回原来的样式",
                "更新：去掉听书",
                "更新：Node 项目入口，可导入项目选目录登记原目录启动、安装依赖、看项目日志，最多同时部署四个本地服务各用各的端口；运行选项含服务模式、异常自动重启、启动前自动安装依赖、开软件自启（延后错开不抢首页加载），npm 兼容模式可遥控开关。填写路径和端口能自动识别项目根目录、入口和端口设置，依赖没装全自动安装或提示，执行器与运行时文件随包补齐，端口被占用直接提示不再反复重启",
                "更新：本地脚本目录改到 Yingshiche 文件夹",
                "更新：去掉 TMDB 页重复的扫码推送，扫码统一走扫码同步页",
                "修复：Trakt 连接不上，扫码同步后正确显示已连接并双向同步",
                "更新：账号登录新增退出登录，退出后回首页自动检测并重新登录",
                "修复：短剧换源只显示自动归类好的短剧源，没归类的不显示",
                "修复：接口地址含账号密码时加密保存、界面打码显示",
                "更新：播放内核 EXO、IJK、MPV 手动切换，播放控件里可直接切换，选完正确回显；MPV、IJK 播放中按确认键或点按画面呼出和收起控件，可暂停、快进退，不用返回再进入",
                "更新：启动视频压缩，安装包更小",
                "更新：MPV 内核新增 LUT 调色，电影、鲜艳、暖色、冷色、黑白可选，选完正确回显并显示强度",
                "更新：豆瓣荐片点片改全站搜索，全部站源一起搜，详情不再加载失败为空",
                "更新：首页连按两次返回才退出软件，第一次提示再按一次退出",
                "修复：盘搜开关点不动，点击后正确切换并刷新状态",
                "修复：MPV 有声音画面卡住，硬解改直出、弱机型关高级 GPU 特性、高清片不挂 LUT 保流畅，调色改轻量方式；画面真冻住自动换解码方式，暂停、缓冲、快进时不误判，画面尺寸变化后正确适配全屏，解码方式只记住验证能播的、高清大画面优先硬解直出",
                "版本提升：电视版 v1.7.7",
                "版本提升：电视版 v1.7.6",
                "更新：启动更快，启动视频期间后台预热首页和接口，首页其他接口、直播、天气和横幅素材延后分批加载、首批海报优先，启动清理改一次性后台处理，进主页更快出内容",
        };
        for (String s : items) rows.add(new Row("· " + s, "", null));
        return rows;
    }

    private List<Row> disclaimerRows() {
        // 欢迎信（与首次打开的欢迎信门文案一致）
        List<Row> rows = new ArrayList<>();
        rows.add(new Row("收到一封影视车来信。第一次打开影视车，送你一封小信——这封信只会出现一次，别急着关，花一分钟把它看完。", "", null));
        String[][] clauses = {
                {"自己人", "欢迎第一次打开影视车。能在这里遇见你，说明咱们都是自己人。"},
                {"电视版", "影视车是基于 Koreplay 二次开发的原生媒体播放器，电视版把观影做得简单板正：影视、短剧、直播都在顶栏，搜索有键盘、热搜和语音，详情左播右简介、底下选集，遥控方向键一路走得通。"},
                {"先登录", "第一次用先登录：填账号、密码和 imei（5 位数字），影视车接口会自动生成并设为当前使用；也可以扫码登录，用手机影视车扫一扫同步账号密码，再在电视上填 imei。"},
                {"上手提示", "接口、站源、弹幕地址都填你自己的，填好之后播放页会自动匹配。播放卡顿先换线路、换站源或换播放内核，多数问题这样就能解决；设置里每一项都写了说明，慢慢逛，不着急。"},
                {"提醒一句", "本应用不提供影视内容或影视源，只是一个播放器壳子。请合法使用内容，谨慎添加第三方接口与扩展，不要把自己的账号、密码、Key 随便发给别人，保护好账号和隐私。"},
                {"郑重提示", "本软件仅供内部使用，禁止外传，不要泛滥传播；发现有人外传，直接踢群，没得商量。内置免费 Key 且用且珍惜，大家共用、很稳定，正常用足够了，别频繁刷、别折腾坏了，折腾坏了大家都没得用。"},
        };
        for (String[] c : clauses) rows.add(new Row(c[0], c[1], null));
        rows.add(new Row("同意并继续，祝观影愉快 ✨ —— 尘醉流年 · 影视车", "", null));
        return rows;
    }

    private List<Row> aboutRows() {
        List<Row> rows = new ArrayList<>();
        String version = "未知";
        int code = 0;
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (!TextUtils.isEmpty(info.versionName)) version = info.versionName;
            code = info.versionCode;
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        rows.add(new Row("影视车", "面向电视的媒体播放器", null));
        rows.add(new Row("版本", version + "（" + code + "）", null));
        rows.add(new Row("检查更新", "查 GitHub 最新版，有新版再决定更不更新 ›",
                () -> checkUpdateFromHere()));
        rows.add(new Row("包名", getPackageName(), null));
        rows.add(new Row("开源协议", "AGPL-3.0 · 基于开源项目二次开发，署名见 LICENSE / NOTICE", null));
        rows.add(new Row("版权与来源声明", "NOTICE", null));
        rows.add(new Row("分发须知",
                "保留版权与署名，按协议提供完整对应源码、标注修改并履行同许可义务。"
                        + "修改版提供远程网络交互时，须按协议向用户提供源码。"
                        + "请勿抹去作者署名、违规闭源分发或冒充官方。", null));
        rows.add(new Row("使用提醒",
                "本应用不提供影视内容或影视源。请合法使用内容，谨慎添加第三方接口与扩展，"
                        + "保护账号和隐私。软件按现状提供，欢迎信见本页下方，协议全文见仓库 LICENSE。",
                null));
        rows.add(new Row("第三方服务",
                "追更同步使用 Trakt 的账号与观看记录接口。"
                        + "Koreplay uses Trakt but is not endorsed or certified by Trakt.",
                null));
        rows.add(new Row("© 2026 影视车", "", null));
        return rows;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE_PERMISSION) {
            stalePanes.add("存储与缓存");
            if (onOriginPane("存储与缓存")) {
                if ("存储与缓存".equals(builtPane) && mode != MODE_FORM)
                    buildRight("存储与缓存");
                setStatus(hasStorageAccess() ? "文件访问权限已开启。"
                        : "文件访问权限未开启，本地脚本目录/本地文件可能读不到。");
            }
        }
    }

    private void importScriptPath(String path) {
        if (path == null || path.trim().isEmpty()) { setStatus("路径是空的"); return; }
        setStatus("正在导入…");
        new Thread(() -> {
            boolean ok = Prefs.importScriptFile(new File(path.trim()));
            main.post(() -> {
                if (isDestroyed()) return;
                if (ok) {
                    switchApiUrl(Prefs.ensureCustomSourceLine());
                    markChanged();
                }
                finishAsyncForm("接口配置",
                        ok ? "站源已导入并设为当前接口，返回首页生效。"
                                : "导入失败：文件不存在或不是 .py/.js。");
            });
        }, "import-path").start();
    }

    // ------------------------------------------------------------ 自定义站源列表
    private void showCustomSources() {
        mode = MODE_RIGHT;
        clearRightTransient();
        rightRows.clear();
        JSONArray records = Prefs.customSources();
        if (records.length() == 0) {
            addRow(new Row("暂无已添加的自定义站源", "", null));
        }
        for (int i = 0; i < records.length(); i++) {
            JSONObject r = records.optJSONObject(i);
            if (r == null) continue;
            final int idx = i;
            String type = r.optString("path", "").isEmpty()
                    ? "T" + r.optInt("siteType", 4)
                    : r.optString("type", "").toUpperCase(Locale.ROOT);
            addRow(new Row(r.optString("name"), type + " · " + r.optString("key"), () -> {
                switchApiUrl(Prefs.ensureCustomSourceLine());
                markChanged();
                backToRightList();
                setStatus("已切换到自定义站源接口，返回首页生效。");
            }, () -> showCustomSourceEdit(idx, r)));
        }
        addRow(new Row("＋ 添加自定义站源", "", this::showAddCustomSource));
        if (records.length() > 0) {
            addRow(new Row("清除全部自定义站源", "", () ->
                    confirm("清除全部自定义站源？脚本目录文件保留。", "确认清除", () ->
                            new Thread(() -> {
                                try { Prefs.saveCustomSources(new JSONArray()); }
                                catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
                                main.post(() -> finishAsyncForm("接口配置",
                                        "已清除自定义站源。"));
                            }, "clear-custom").start())));
        }
        addRow(new Row("返回接口配置", "", this::backToRightList));
        if (!rightRows.isEmpty()) rightRows.get(0).requestFocus();
    }

    private void showAddCustomSource() {
        showForm(new String[]{"站源名称", "唯一标识 key（不可重复）",
                        "站源 API https://…", "类型 0/1/4（默认4）",
                        "扩展参数 ext（可选）", "请求头 header（可选 JSON）"},
                new String[]{"", "", "", "4", "", ""},
                new String[]{"添加", "取消"}, r -> {
                    if (!"0".equals(r[0])) { backToRightList(); return; }
                    String name = r[1], key = r[2], api = r[3];
                    if (name.isEmpty() || key.isEmpty() || api.isEmpty()) {
                        setStatus("名称、key、API 都要填。");
                        return;
                    }
                    int parsedSiteType = 4;
                    try { parsedSiteType = Integer.parseInt(r[4]); } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
                    final int siteType = parsedSiteType;
                    new Thread(() -> {
                        String msg;
                        try {
                            JSONArray records = Prefs.customSources();
                            for (int i = 0; i < records.length(); i++) {
                                JSONObject o = records.optJSONObject(i);
                                if (o != null && key.equals(o.optString("key"))) {
                                    throw new Exception("key 与其他站源重复");
                                }
                            }
                            JSONObject rec = new JSONObject();
                            rec.put("id", Prefs.md5("http|" + api + "|" + key).substring(0, 16));
                            rec.put("name", name);
                            rec.put("key", key);
                            rec.put("path", "");
                            rec.put("type", "t4");
                            rec.put("apiUrl", api);
                            rec.put("siteType", siteType);
                            if (!r[5].isEmpty()) rec.put("ext", r[5]);
                            if (!r[6].isEmpty()) rec.put("header", r[6]);
                            records.put(rec);
                            Prefs.saveCustomSources(records);
                            switchApiUrl(Prefs.ensureCustomSourceLine());
                            msg = "已添加自定义站源并设为当前接口，返回首页生效。";
                        } catch (Throwable e) {
                            msg = "添加失败：" + e.getMessage();
                        }
                        String m = msg;
                        main.post(() -> {
                            if (isDestroyed()) return;
                            if (m.startsWith("已添加")) markChanged();
                            finishAsyncForm("接口配置", m);
                        });
                    }, "add-custom").start();
                });
    }

    private void showCustomSourceEdit(int idx, JSONObject r) {
        boolean http = r.optString("path", "").isEmpty();
        showForm(new String[]{"站源名称", "唯一标识 key",
                        http ? "站源 API" : "脚本文件（只读）", "扩展参数 ext（可选）"},
                new String[]{r.optString("name"), r.optString("key"),
                        http ? r.optString("apiUrl") : r.optString("path"),
                        r.optString("ext", "")},
                new String[]{"保存", "上移", "下移", "删除", "取消"}, form -> {
                    String action = form[0];
                    new Thread(() -> {
                        String msg = "";
                        try {
                            JSONArray records = Prefs.customSources();
                            JSONObject rec = records.optJSONObject(idx);
                            if (rec == null) throw new Exception("站源不存在");
                            if ("0".equals(action)) {
                                if (form[1].isEmpty() || form[2].isEmpty()) {
                                    throw new Exception("名称和 key 不能为空");
                                }
                                for (int i = 0; i < records.length(); i++) {
                                    JSONObject o = records.optJSONObject(i);
                                    if (i != idx && o != null
                                            && form[2].equals(o.optString("key"))) {
                                        throw new Exception("key 与其他站源重复");
                                    }
                                }
                                rec.put("name", form[1]);
                                rec.put("key", form[2]);
                                if (http) rec.put("apiUrl", form[3]);
                                if (form[4].isEmpty()) rec.remove("ext");
                                else rec.put("ext", form[4]);
                                Prefs.saveCustomSources(records);
                                msg = "已更新自定义站源。";
                            } else if ("1".equals(action) || "2".equals(action)) {
                                int target = "1".equals(action) ? idx - 1 : idx + 1;
                                if (target < 0 || target >= records.length()) {
                                    msg = "已经到" + ("1".equals(action) ? "顶" : "底") + "了。";
                                } else {
                                    Object tmp = records.get(idx);
                                    records.put(idx, records.get(target));
                                    records.put(target, tmp);
                                    Prefs.saveCustomSources(records);
                                    msg = "站源已" + ("1".equals(action) ? "上移" : "下移") + "。";
                                }
                            } else if ("3".equals(action)) {
                                JSONArray next = new JSONArray();
                                for (int i = 0; i < records.length(); i++) {
                                    if (i != idx) next.put(records.get(i));
                                }
                                Prefs.saveCustomSources(next);
                                msg = "已删除自定义站源。";
                            }
                        } catch (Throwable e) {
                            msg = "失败：" + e.getMessage();
                        }
                        String m = msg;
                        main.post(() -> {
                            if (!onOriginPane("接口配置")) {
                                stalePanes.add("接口配置");
                                refreshLeftStatus();
                                return;
                            }
                            if (mode != MODE_FORM) buildRight("接口配置");
                            else if ("5".equals(action)) backToRightList();
                            else showCustomSources();
                            setStatus(m);
                        });
                    }, "edit-custom").start();
                });
    }

    // ------------------------------------------------------------ TMDB 子项
    /**
     * 站源 TMDB 匹配（照 A TmdbSourceMatchScreen 全项）：搜索 + 批量操作 +
     * 统计 + 逐站源开关 + 匹配失败提示子开关。键 t4_tmdb_match_config /
     * t4_tmdb_match_prompt_config（JSON map，默认开，照 A TmdbStore）。
     */
    private void showTmdbSourceMatch() { showTmdbSourceMatch(-1); }

    private void showTmdbSourceMatch(int focusIndex) {
        List<SourceBean> raw;
        try {
            raw = ApiConfig.get().getSourceBeanList();
        } catch (Throwable e) {
            raw = null;
        }
        final List<SourceBean> list = raw == null ? new ArrayList<>() : raw;
        mode = MODE_RIGHT;
        clearRightTransient();
        rightRows.clear();
        JSONObject map;
        JSONObject promptMap;
        try {
            map = new JSONObject(Prefs.str("t4_tmdb_match_config", "{}"));
        } catch (Throwable e) {
            map = new JSONObject();
        }
        try {
            promptMap = new JSONObject(Prefs.str("t4_tmdb_match_prompt_config", "{}"));
        } catch (Throwable e) {
            promptMap = new JSONObject();
        }
        addText("站源 TMDB 匹配", 16, Ui.TEXT);
        final int[] searchFocus = {-1};
        tmdbInputRow("搜索站源名称", tmdbSourceQuery, false, true, true, "搜索", () -> {
            showTmdbSourceMatch(searchFocus[0]);
        }, s -> tmdbSourceQuery = s);
        searchFocus[0] = rightRows.size() - 1; // 搜索按钮
        if (!tmdbSourceQuery.isEmpty()) {
            addRow(new Row("清空搜索", "", () -> {
                tmdbSourceQuery = "";
                showTmdbSourceMatch(searchFocus[0]);
            }));
        }
        if (list.isEmpty()) {
            addText("暂无站源", 15, Ui.TEXT);
            addText("先在「接口配置」里添加并切换接口", 12.5f, palette()[3]);
        } else {
            tmdbGroup("批量操作", null, null);
            addRow(new Row("全部启用匹配 · 启用全部", "", () ->
                    tmdbSourceBatch(list, false, true, "已全部启用 TMDB 匹配")));
            addRow(new Row("全部启用匹配 · 禁用全部", "", () ->
                    tmdbSourceBatch(list, false, false, "已全部禁用 TMDB 匹配")));
            addRow(new Row("匹配失败提示 · 启用全部", "", () ->
                    tmdbSourceBatch(list, true, true, "已全部启用匹配失败提示")));
            addRow(new Row("匹配失败提示 · 禁用全部", "", () ->
                    tmdbSourceBatch(list, true, false, "已全部禁用匹配失败提示")));
            addRow(new Row("重置所有配置", "", () -> {
                int keep = rightRows.indexOf(getCurrentFocus());
                Hawk.put("t4_tmdb_match_config", "{}");
                Hawk.put("t4_tmdb_match_prompt_config", "{}");
                showTmdbSourceMatch(keep);
                setStatus("已重置所有配置");
            }));
            int enabledCount = 0;
            for (SourceBean b : list) {
                if (b != null && map.optBoolean(b.getKey(), true)) enabledCount++;
            }
            addText("已启用 " + enabledCount + " / " + list.size() + " 个站源",
                    13, palette()[3]);
            String q = tmdbSourceQuery.trim().toLowerCase(Locale.ROOT);
            int shown = 0;
            for (SourceBean b : list) {
                if (b == null || TextUtils.isEmpty(b.getKey())
                        || TextUtils.isEmpty(b.getName())) continue;
                if (!q.isEmpty() && !b.getName().toLowerCase(Locale.ROOT).contains(q)) continue;
                shown++;
                final SourceBean source = b;
                boolean on = map.optBoolean(source.getKey(), true);
                tmdbSwitch(source.getName(),
                        on ? "点击视频时自动匹配 TMDB" : "点击视频时跳过 TMDB 匹配",
                        on, true, 0, () -> {
                            int keep = rightRows.indexOf(getCurrentFocus());
                            tmdbSourcePut("t4_tmdb_match_config", source.getKey(), !on);
                            showTmdbSourceMatch(keep);
                        });
                if (on) {
                    boolean prompt = promptMap.optBoolean(source.getKey(), true);
                    tmdbSwitch("匹配失败提示",
                            "该站源 TMDB 匹配失败时弹窗提示",
                            prompt, true, 16, () -> {
                                int keep = rightRows.indexOf(getCurrentFocus());
                                tmdbSourcePut("t4_tmdb_match_prompt_config",
                                        source.getKey(), !prompt);
                                showTmdbSourceMatch(keep);
                            });
                }
            }
            if (shown == 0) {
                addText("没有匹配的站源", 15, Ui.TEXT);
                addRow(new Row("清空搜索", "", () -> {
                    tmdbSourceQuery = "";
                    showTmdbSourceMatch(searchFocus[0]);
                }));
            }
        }
        addRow(new Row("返回 TMDB 配置", "", () -> {
            mode = MODE_RIGHT;
            buildRight("TMDB 配置");
            int idx = tmdbSourceMatchFocusIndex;
            if (idx >= 0 && idx < rightRows.size()) {
                rightRows.get(idx).requestFocus();
                scrollRightTo(rightRows.get(idx));
            } else if (!rightRows.isEmpty()) {
                rightRows.get(0).requestFocus();
            }
        }));
        if (!rightRows.isEmpty()) {
            int idx = focusIndex >= 0 && focusIndex < rightRows.size() ? focusIndex : 0;
            rightRows.get(idx).requestFocus();
            scrollRightTo(rightRows.get(idx));
        }
    }

    private void tmdbSourcePut(String configKey, String sourceKey, boolean value) {
        try {
            JSONObject next = new JSONObject(Prefs.str(configKey, "{}"));
            next.put(sourceKey, value);
            Hawk.put(configKey, next.toString());
        } catch (Throwable e) {
            setStatus("站源匹配设置没存上，再试一次。");
        }
    }

    private void tmdbSourceBatch(List<SourceBean> list, boolean prompt,
                                 boolean value, String msg) {
        int keep = rightRows.indexOf(getCurrentFocus());
        String configKey = prompt ? "t4_tmdb_match_prompt_config" : "t4_tmdb_match_config";
        try {
            JSONObject next = new JSONObject(Prefs.str(configKey, "{}"));
            for (SourceBean b : list) {
                if (b != null && !TextUtils.isEmpty(b.getKey())) next.put(b.getKey(), value);
            }
            Hawk.put(configKey, next.toString());
        } catch (Throwable e) {
            showTmdbSourceMatch(keep);
            setStatus("站源匹配设置没存上，再试一次。");
            return;
        }
        showTmdbSourceMatch(keep);
        setStatus(msg);
    }

    // ------------------------------------------------------------ 播放子项（避开预加载行）
    private List<Row> playbackExtraRows() {
        List<Row> rows = new ArrayList<>();
        int render = Prefs.integer(HawkConfig.PLAY_RENDER, 1);
        rows.add(new Row("Exo 渲染方式", (render == 1 ? "表面视图" : "纹理视图") + " ›", () ->
                showChoice("Exo 渲染方式", new String[]{"纹理视图（TextureView）", "表面视图（SurfaceView）"},
                        render == 1 ? 1 : 0, pick -> {
                            Hawk.put(HawkConfig.PLAY_RENDER, pick);
                            backToRightList();
                            setStatus("渲染方式下次起播生效。");
                        })).choices(new String[]{"纹理视图（TextureView）", "表面视图（SurfaceView）"}, render == 1 ? 1 : 0, pick -> {
                            Hawk.put(HawkConfig.PLAY_RENDER, pick);
                            
                            setStatus("渲染方式下次起播生效。");
                        }));
        String[] decodeNames = {"自动", "系统", "FFmpeg 软解"};
        int videoDecode = Math.max(0, Math.min(2,
                Prefs.integer("mobile_exo_video_decode", 0)));
        rows.add(new Row("EXO 视频解码", decodeNames[videoDecode] + " ›", () ->
                showChoice("EXO 视频解码", decodeNames, videoDecode, pick -> {
                    Hawk.put("mobile_exo_video_decode", pick);
                    backToRightList();
                    setStatus("视频解码下次起播生效。");
                })).choices(decodeNames, videoDecode, pick -> {
                    Hawk.put("mobile_exo_video_decode", pick);
                    
                    setStatus("视频解码下次起播生效。");
                }));
        boolean ffmpegAudio = Prefs.bool(HawkConfig.EXO_FFMPEG_AUDIO, false);
        int audioDecode = Math.max(0, Math.min(2,
                Prefs.integer("mobile_exo_audio_decode", ffmpegAudio ? 2 : 0)));
        rows.add(new Row("EXO 音频解码", decodeNames[audioDecode] + " ›", () ->
                showChoice("EXO 音频解码", decodeNames, audioDecode, pick -> {
                    Hawk.put("mobile_exo_audio_decode", pick);
                    Hawk.put(HawkConfig.EXO_FFMPEG_AUDIO, pick == 2);
                    backToRightList();
                    setStatus("音频解码下次起播生效。");
                })).choices(decodeNames, audioDecode, pick -> {
                    Hawk.put("mobile_exo_audio_decode", pick);
                    Hawk.put(HawkConfig.EXO_FFMPEG_AUDIO, pick == 2);
                    
                    setStatus("音频解码下次起播生效。");
                }));
        int dv = Prefs.integer("mobile_exo_dv_output", 0);
        rows.add(new Row("杜比视界输出", (dv == 2 ? "兼容输出" : "自动检测") + " ›", () ->
                showChoice("杜比视界输出", new String[]{"自动检测", "兼容输出"},
                        dv == 2 ? 1 : 0, pick -> {
                            Hawk.put("mobile_exo_dv_output", pick == 1 ? 2 : 0);
                            backToRightList();
                            setStatus("杜比视界输出下次起播生效。");
                        })).choices(new String[]{"自动检测", "兼容输出"}, dv == 2 ? 1 : 0, pick -> {
                            Hawk.put("mobile_exo_dv_output", pick == 1 ? 2 : 0);
                            
                            setStatus("杜比视界输出下次起播生效。");
                        }));
        String[] scaleNames = {"默认", "16:9", "4:3", "填充", "原始", "裁剪"};
        int scale = Math.max(0, Math.min(5, Prefs.integer(HawkConfig.PLAY_SCALE, 0)));
        rows.add(new Row("默认画面比例", scaleNames[scale] + " ›", () ->
                showChoice("默认画面比例", scaleNames, scale, pick -> {
                    Hawk.put(HawkConfig.PLAY_SCALE, pick);
                    backToRightList();
                    setStatus("画面比例下次起播生效。");
                })).choices(scaleNames, scale, pick -> {
                    Hawk.put(HawkConfig.PLAY_SCALE, pick);
                    
                    setStatus("画面比例下次起播生效。");
                }));
        addPlaySwitch(rows, "与其他应用互斥", "mobile_audio_focus", true);
        int controlStyle = Prefs.integer("mobile_player_style", 0);
        rows.add(new Row("播放器界面", (controlStyle == 1 ? "影院" : "经典") + " ›", () ->
                showChoice("播放器界面", new String[]{"经典", "影院"},
                        controlStyle == 1 ? 1 : 0, pick -> {
                            Hawk.put("mobile_player_style", pick);
                            backToRightList();
                            setStatus(pick == 0
                                    ? "经典：原有的控件布局，下次打开播放器生效。"
                                    : "影院：无底框悬浮胶囊 + 全宽进度条，下次打开播放器生效。");
                        })).choices(new String[]{"经典", "影院"}, controlStyle == 1 ? 1 : 0, pick -> {
                            Hawk.put("mobile_player_style", pick);
                            
                            setStatus(pick == 0
                                    ? "经典：原有的控件布局，下次打开播放器生效。"
                                    : "影院：无底框悬浮胶囊 + 全宽进度条，下次打开播放器生效。");
                        }));
        boolean ffmpegFirst = Prefs.bool(HawkConfig.EXO_FFMPEG_AUDIO, false);
        rows.add(new Row("FFmpeg 音频解码优先", onOff(ffmpegFirst), () -> {
            Hawk.put(HawkConfig.EXO_FFMPEG_AUDIO, !ffmpegFirst);
            Hawk.put("mobile_exo_audio_decode", !ffmpegFirst ? 2 : 0);
            rebuildKeepFocus("播放设置");
            setStatus("FFmpeg 音频解码优先已" + (!ffmpegFirst ? "打开" : "关闭")
                    + "（AC3 / EAC3 / DTS 等音轨没声音时打开）");
        }));
        addPlaySwitch(rows, "自动播放", "mobile_auto_play", true);
        addPlaySwitch(rows, "显示播放背景", "mobile_player_bg", true);
        addPlaySwitch(rows, "记忆播放倍速", "mobile_remember_speed", true);
        addPlaySwitch(rows, "弹幕提示", "mobile_danmaku_toast", true);
        int ruleCount = 0;
        try {
            JSONArray saved = new JSONArray(Prefs.str("episode_number_rules", "[]"));
            for (int i = 0; i < saved.length(); i++) {
                JSONObject o = saved.optJSONObject(i);
                if (o != null && !o.optString("pattern").trim().isEmpty()) ruleCount++;
            }
        } catch (Throwable ignored) { /* 规则坏了按 0 条显示 */ }
        rows.add(new Row("集号匹配规则",
                "自定义 " + ruleCount + " 条 · 预制 8 条 ›", () -> {
                    returnRowIndex = rightRows.indexOf(getCurrentFocus());
                    showEpisodeRules();
                }));
        rows.add(new Row("恢复默认播放设置", "", () ->
                confirm("渲染方式、解码等选项都会恢复默认。", "恢复", () -> {
                    String[] keys = {HawkConfig.PLAY_SCALE, HawkConfig.EXO_FFMPEG_AUDIO,
                            HawkConfig.EXO_BUFFER_MODE, "mobile_audio_focus",
                            "mobile_auto_play", "mobile_player_bg",
                            "mobile_auto_next", "mobile_next_preload", "mobile_next_precache",
                            "mobile_next_precache_level",
                            "mobile_next_seamless", "mobile_auto_fallback", "mobile_fallback_wait",
                            "mobile_resume_progress",
                            "mobile_remember_speed",
                            "mobile_danmaku_toast", "mobile_seek_step",
                            "mobile_long_press_speed", "mobile_exo_video_decode",
                            "mobile_exo_audio_decode", "mobile_exo_dv_output"};
                    for (String k : keys) Hawk.delete(k);
                    Hawk.put("mobile_player_style", 0);
                    Hawk.put(HawkConfig.PLAY_RENDER, 1);
                    Hawk.put(HawkConfig.PLAY_TYPE, 2);
                    Hawk.put(HawkConfig.IJK_CODEC, "硬解码");
                    backToRightList();
                    setStatus("已恢复默认");
                })));
        float longPress = Prefs.floating("mobile_long_press_speed", 3f);
        float[] lpOpts = {2f, 3f, 4f};
        int lpIdxTmp = 1;
        for (int i = 0; i < lpOpts.length; i++)
            if (Math.abs(lpOpts[i] - longPress) < 0.01f) lpIdxTmp = i;
        final int lpIdx = lpIdxTmp;
        rows.add(new Row("长按倍速", String.format(Locale.ROOT, "%.1f×", longPress) + " ›", () ->
                showChoice("长按倍速", new String[]{"2.0×", "3.0×", "4.0×"}, lpIdx, pick -> {
                    Hawk.put("mobile_long_press_speed", lpOpts[pick]);
                    backToRightList();
                    setStatus("长按倍速 " + String.format(Locale.ROOT, "%.1f×", lpOpts[pick]));
                })).choices(new String[]{"2.0×", "3.0×", "4.0×"}, lpIdx, pick -> {
                    Hawk.put("mobile_long_press_speed", lpOpts[pick]);
                    
                    setStatus("长按倍速 " + String.format(Locale.ROOT, "%.1f×", lpOpts[pick]));
                }));
        return rows;
    }

    private void addPlaySwitch(List<Row> rows, String title, String key, boolean def) {
        boolean on = Prefs.bool(key, def);
        Row row = new Row(title, onOff(on), () -> {
            Hawk.put(key, !on);
            rebuildKeepFocus("播放设置");
            setStatus(title + "已" + (!on ? "打开" : "关闭"));
        });
        rows.add(row);
    }


    /** 集号匹配规则（照 A EpisodeRuleSettingScreen）：自定义在前、预制 8 条、自动兜底说明。
     *  存储键 episode_number_rules 与 A 同格式 [{id,name,pattern,group,ignoreCase}]。 */
    private void showEpisodeRules() {
        formBackOverride = null;
        mode = MODE_RIGHT;
        clearRightTransient();
        rightRows.clear();
        JSONArray rules;
        try {
            rules = new JSONArray(Prefs.str("episode_number_rules", "[]"));
        } catch (Throwable e) {
            rules = new JSONArray();
        }
        final JSONArray custom = rules;
        addRow(new Row("自定义规则", "正则命中取第 1 组当集数 · 添加规则 ›",
                () -> showEpisodeRuleEdit(custom, -1)));
        if (custom.length() == 0) {
            addRow(new Row("还没有自定义规则", "遇到预制规则认不出的集名，在这里加一条。", null));
        }
        for (int i = 0; i < custom.length(); i++) {
            final int idx = i;
            JSONObject o = custom.optJSONObject(i);
            if (o == null) continue;
            addRow(new Row("　" + o.optString("name", "自定义规则"),
                    o.optString("pattern") + " ›",
                    () -> showEpisodeRuleEdit(custom, idx)));
        }
        addRow(new Row("预制规则", "按顺序匹配，数字要在 1–2000 之间", null));
        String[][] presets = {
                {"集数区间", "(?<!\\d)0*(\\d{1,4})\\s*[-~至到]\\s*0*\\d{1,4}(?!\\d)"},
                {"季集 S01E05", "(?<![A-Za-z])S\\d{1,3}[\\s._-]*E(\\d{1,4})(?![0-9])"},
                {"EP07 / Episode 7", "(?<![A-Za-z])(?:EP|EPS|Episode)[\\s._-]?(\\d{1,4})(?![0-9])"},
                {"第十二集（中文数字）", "第\\s*([零一二三四五六七八九十百千两]{1,6})\\s*[集话話期回]"},
                {"第5集 / 第5话", "第\\s*(\\d{1,4})\\s*[集话話期回]"},
                {"05集 / 05话", "(\\d{1,4})\\s*[集话話期回]"},
                {"E05", "(?<![A-Za-z])E(\\d{1,4})(?![0-9])"},
                {"开头编号（01-4K / 05.mp4）", "^\\s*0*(\\d{1,4})(?![\\d.]*\\s*[GMKT]i?B)(?:\\s|[._\\-~]|$)"},
        };
        for (String[] preset : presets) {
            addRow(new Row("　" + preset[0], preset[1], null));
        }
        addRow(new Row("自动兜底",
                "所有规则都没命中时：先整段去掉 [资源大小]、【1080P】、(国粤双语) 这类括号内容，"
                        + "再删掉 4K、1080p、H.264、5.13GB、Mbps、60帧、年份这些数字；"
                        + "然后取开头的编号，开头没有就取最后一个说得通的数字。", null));
        addRow(new Row("返回播放设置", "", this::backToRightList));
        if (!rightRows.isEmpty()) rightRows.get(0).requestFocus();
    }

    private void showEpisodeRuleEdit(JSONArray custom, int idx) {
        JSONObject existing = idx >= 0 ? custom.optJSONObject(idx) : null;
        showForm(new String[]{"名称（选填，例如 网盘大小前缀）",
                        "正则，例如 \\[[^\\]]*]\\s*0*(\\d{1,4})",
                        "拿一段真实集名试试，例如 [1.4 GB]46.mp4"},
                new String[]{existing == null ? "" : existing.optString("name"),
                        existing == null ? "" : existing.optString("pattern"), ""},
                existing == null ? new String[]{"保存", "取消"}
                        : new String[]{"保存", "删除", "取消"}, r -> {
                    try {
                        if (existing != null && "1".equals(r[0])) {
                            JSONArray next = new JSONArray();
                            for (int i = 0; i < custom.length(); i++) {
                                if (i != idx) next.put(custom.get(i));
                            }
                            Hawk.put("episode_number_rules", next.toString());
                            showEpisodeRules();
                            setStatus("规则已删除。");
                            return;
                        }
                        if (!"0".equals(r[0])) { showEpisodeRules(); return; }
                        String pattern = r[2].trim();
                        if (pattern.isEmpty()) { setStatus("正则不能为空"); return; }
                        if (pattern.length() > 300) { setStatus("正则太长"); return; }
                        if (pattern.matches(".*\\([^)]*[+*][^)]*\\)[+*].*")) {
                            setStatus("这条正则容易卡死（嵌套重复），换个简单写法。");
                            return;
                        }
                        java.util.regex.Pattern compiled;
                        try {
                            compiled = java.util.regex.Pattern.compile(pattern,
                                    java.util.regex.Pattern.CASE_INSENSITIVE);
                        } catch (Throwable e) {
                            setStatus("正则写错了：" + e.getMessage());
                            return;
                        }
                        if (compiled.matcher("").groupCount() < 1) {
                            setStatus("正则里要有一组括号 (\\d+) 圈住集号，不然认不出集数。");
                            return;
                        }
                        for (int i = 0; i < custom.length(); i++) {
                            JSONObject o = custom.optJSONObject(i);
                            if (o != null && i != idx
                                    && pattern.equals(o.optString("pattern"))) {
                                setStatus("已经有一条一样的规则了。");
                                return;
                            }
                        }
                        JSONObject entry = existing == null ? new JSONObject() : existing;
                        if (existing == null) {
                            entry.put("id", java.util.UUID.randomUUID().toString());
                        }
                        entry.put("name", r[1].trim().isEmpty() ? "自定义规则" : r[1].trim());
                        entry.put("pattern", pattern);
                        entry.put("group", 1);
                        entry.put("ignoreCase", true);
                        if (existing == null) custom.put(entry);
                        Hawk.put("episode_number_rules", custom.toString());
                        String preview = "";
                        String sample = r[3].trim();
                        if (sample.length() > 200) sample = sample.substring(0, 200);
                        if (!sample.isEmpty()) {
                            java.util.regex.Matcher m = compiled.matcher(sample);
                            if (m.find() && m.group(1) != null
                                    && !m.group(1).trim().isEmpty()) {
                                preview = "，试集名识别为第" + m.group(1).trim() + "集";
                            } else {
                                preview = "，这条规则没识别出试集名的集号";
                            }
                        }
                        showEpisodeRules();
                        setStatus("规则已保存，立即生效" + preview + "。");
                    } catch (Throwable e) {
                        setStatus("保存失败：" + e.getMessage());
                    }
                });
        formBackOverride = this::showEpisodeRules;
    }

    // ------------------------------------------------------------ 弹幕子项
    private static final String[][] DANMAKU_PRESETS = {
            {"柔和", "#FFFFFF,#FFB3C1,#FF9E80,#FFCC80,#FFF59D,#C5E1A5,#80E8C8,#80DEEA,#90CAF9,#B39DDB"},
            {"霓虹", "#FF4D9D,#FF8A3D,#FFE14D,#5CFF8F,#3DE0FF,#8C7BFF,#FF5CF0"},
            {"经典", "#FFFFFF,#70F3FF,#44CEF6,#00E079,#BCE672,#FFF143,#FFA631,#FF4E20,#FF2D51,#FF0097,#B0A4E3"},
            {"莫兰迪", "#E3D5CA,#D5BDAF,#C9ADA7,#B5C99A,#A3C4BC,#9FB4C7,#B8B8D1"},
    };
    private static final String[][] DANMAKU_FONTS = {
            {"", "系统默认"},
            {"system:sans-serif-medium", "无衬线·中粗"},
            {"system:sans-serif-condensed", "窄体"},
            {"system:serif", "衬线"},
            {"system:monospace", "等宽"},
            {"system:casual", "手写"},
    };

    private List<Row> danmakuExtraRows() {
        List<Row> rows = new ArrayList<>();
        int modeKind = DanmuHelper.useGradientColor() ? 2
                : DanmuHelper.useRandomColor() ? 1 : 0;
        String[] modeNames = {"原色", "随机色", "渐变色"};
        rows.add(new Row("配色模式", modeNames[modeKind] + " ›", () ->
                showChoice("弹幕配色模式", modeNames, modeKind, pick -> {
                    DanmuHelper.setRandomColor(pick == 1);
                    DanmuHelper.setGradientColor(pick == 2);
                    backToRightList();
                    setStatus("弹幕配色：" + modeNames[pick] + "，下次播放生效。");
                })).choices(modeNames, modeKind, pick -> {
                    DanmuHelper.setRandomColor(pick == 1);
                    DanmuHelper.setGradientColor(pick == 2);
                    
                    setStatus("弹幕配色：" + modeNames[pick] + "，下次播放生效。");
                }));
        String pool = Prefs.str(HawkConfig.DANMU_COLOR_POOL, "");
        String presetName = "自定义";
        for (String[] preset : DANMAKU_PRESETS) {
            if (preset[1].equalsIgnoreCase(pool)) presetName = preset[0];
        }
        if (pool.isEmpty()) presetName = "柔和（默认）";
        rows.add(new Row("随机色池预设", presetName + " ›", this::showDanmakuPresets));
        boolean keepCustom = DanmuHelper.keepCustomColor();
        rows.add(new Row("保留彩色弹幕", onOff(keepCustom), () -> {
            DanmuHelper.setKeepCustomColor(!keepCustom);
            rebuildKeepFocus("弹幕外观");
        }));
        int direction = DanmuHelper.getGradientDirection();
        rows.add(new Row("渐变方向",
                (direction == DanmuStyle.GRADIENT_VERTICAL ? "竖向" : "横向") + " ›", () ->
                showChoice("渐变方向", new String[]{"横向", "竖向"},
                        direction == DanmuStyle.GRADIENT_VERTICAL ? 1 : 0, pick -> {
                            DanmuHelper.setGradientDirection(pick == 1
                                    ? DanmuStyle.GRADIENT_VERTICAL
                                    : DanmuStyle.GRADIENT_HORIZONTAL);
                            backToRightList();
                        })).choices(new String[]{"横向", "竖向"}, direction == DanmuStyle.GRADIENT_VERTICAL ? 1 : 0, pick -> {
                            DanmuHelper.setGradientDirection(pick == 1
                                    ? DanmuStyle.GRADIENT_VERTICAL
                                    : DanmuStyle.GRADIENT_HORIZONTAL);
                            
                        }));
        String font = DanmuHelper.getFont();
        String fontName = "系统默认";
        for (String[] f : DANMAKU_FONTS) if (f[0].equals(font)) fontName = f[1];
        if (font.startsWith(DanmuStyle.FONT_FILE_PREFIX)) {
            fontName = new File(font.substring(DanmuStyle.FONT_FILE_PREFIX.length())).getName();
        }
        rows.add(new Row("弹幕字体", fontName + " ›", this::showDanmakuFonts));
        int strokeStyle = DanmuHelper.getStrokeStyle();
        rows.add(new Row("描边样式",
                (strokeStyle == DanmuStyle.STROKE_SHADOW ? "阴影" : "描边") + " ›", () ->
                showChoice("描边样式", new String[]{"描边", "阴影"},
                        strokeStyle == DanmuStyle.STROKE_SHADOW ? 1 : 0, pick -> {
                            DanmuHelper.setStrokeStyle(pick == 1
                                    ? DanmuStyle.STROKE_SHADOW : DanmuStyle.STROKE_OUTLINE);
                            backToRightList();
                        })).choices(new String[]{"描边", "阴影"}, strokeStyle == DanmuStyle.STROKE_SHADOW ? 1 : 0, pick -> {
                            DanmuHelper.setStrokeStyle(pick == 1
                                    ? DanmuStyle.STROKE_SHADOW : DanmuStyle.STROKE_OUTLINE);
                            
                        }));
        int margin = DanmuHelper.getMargin();
        rows.add(new Row("弹幕边距", margin + " ›", () ->
                showSliderPanel("弹幕边距", 0, 32, Math.max(0, Math.min(32, margin)), "", pick -> {
                    DanmuHelper.setMargin(pick);
                    backToRightList();
                })).slider(0, 32, Math.max(0, Math.min(32, margin)), "", pick -> {
                    DanmuHelper.setMargin(pick);
                    
                }));
        rows.add(new Row("恢复弹幕默认外观", "", () ->
                confirm("恢复配色/字体/描边默认？字号速度等保留。", "确认恢复", () -> {
                    DanmuHelper.resetStyle();
                    backToRightList();
                    setStatus("弹幕外观已恢复默认。");
                })));
        return rows;
    }

    private void showDanmakuPresets() {
        mode = MODE_RIGHT;
        clearRightTransient();
        rightRows.clear();
        String pool = Prefs.str(HawkConfig.DANMU_COLOR_POOL, "");
        for (String[] preset : DANMAKU_PRESETS) {
            boolean current = preset[1].equalsIgnoreCase(pool)
                    || (pool.isEmpty() && "柔和".equals(preset[0]));
            addRow(new Row((current ? "● " : "") + preset[0],
                    preset[1].split(",").length + " 色", () -> {
                        Hawk.put(HawkConfig.DANMU_COLOR_POOL, preset[1]);
                        DanmuStyle.invalidate();
                        DanmuHelper.setRandomColor(true);
                        backToRightList();
                        setStatus("随机色池已换为「" + preset[0] + "」，下次播放生效。");
                    }));
        }
        addRow(new Row("返回弹幕外观", "", this::backToRightList));
        if (!rightRows.isEmpty()) rightRows.get(0).requestFocus();
    }

    private void showDanmakuFonts() {
        mode = MODE_RIGHT;
        clearRightTransient();
        rightRows.clear();
        String current = DanmuHelper.getFont();
        for (String[] f : DANMAKU_FONTS) {
            addRow(new Row((f[0].equals(current) ? "● " : "") + f[1], "", () -> {
                DanmuHelper.setFont(f[0]);
                backToRightList();
                setStatus("弹幕字体：" + f[1] + "，下次播放生效。");
            }));
        }
        addRow(new Row("返回弹幕外观", "", this::backToRightList));
        if (!rightRows.isEmpty()) rightRows.get(0).requestFocus();
    }

    // ------------------------------------------------------------ 主题子项（themeConfig 互认）
    /**
     * 读主题配置容错：坏一处只丢那一处，不整份丢。JSON 语法坏了就按
     * "键":值 逐项捞回能认的；语法没坏但某字段类型/取值不对，只删该字段，
     * 其余原样保留。dropped[0] 记是否跳过了坏项。
     */
    private JSONObject salvagedThemeConfig(String raw, boolean[] dropped) {
        JSONObject o = new JSONObject();
        if (raw == null || raw.trim().isEmpty()) return o;
        try {
            o = new JSONObject(raw);
        } catch (Throwable e) {
            if (dropped != null) dropped[0] = true;
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "\"([A-Za-z0-9_]+)\"\\s*:\\s*(\"(?:[^\"\\\\]|\\\\.)*\""
                            + "|-?\\d+(?:\\.\\d+)?|true|false)").matcher(raw);
            while (m.find()) {
                String key = m.group(1), val = m.group(2);
                try {
                    if (val.startsWith("\"")) {
                        o.put(key, new org.json.JSONTokener(val).nextValue());
                    } else if ("true".equals(val) || "false".equals(val)) {
                        o.put(key, Boolean.parseBoolean(val));
                    } else if (val.contains(".")) {
                        o.put(key, Double.parseDouble(val));
                    } else {
                        o.put(key, Long.parseLong(val));
                    }
                } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
            }
        }
        // 已知字段逐项验：类型/取值不对只删这一项
        String[][] enums = {
                {"fluentTheme", "DEEP_SEA|GRAPHITE|INK_GREEN|WINE"},
                {"homeLayout", "POSTER_WALL|QIYIGUO_BANNER|TENCENT_HOME|EMBY_CINEMA"},
                {"fontScale", "SMALL|NORMAL|LARGE|XLARGE"},
                {"corner", "SQUARE|STANDARD|ROUND"},
                {"uiStyle", "CLASSIC|MODERN"},
                {"focusStyle", "WHITE|PINK"},
        };
        for (String[] e : enums) {
            if (!o.has(e[0])) continue;
            Object v = o.opt(e[0]);
            if (!(v instanceof String)
                    || !java.util.Arrays.asList(e[1].split("\\|")).contains(v)) {
                o.remove(e[0]);
                if (dropped != null) dropped[0] = true;
            }
        }
        if (o.has("brandColors") && !(o.opt("brandColors") instanceof Boolean)) {
            o.remove("brandColors");
            if (dropped != null) dropped[0] = true;
        }
        if (o.has("detailTitleSizeSp")) {
            Object v = o.opt("detailTitleSizeSp");
            if (!(v instanceof Number)
                    || ((Number) v).intValue() < 12
                    || ((Number) v).intValue() > 36) {
                o.remove("detailTitleSizeSp");
                if (dropped != null) dropped[0] = true;
            }
        }
        if (o.has("accent")) {
            Object v = o.opt("accent");
            if (!(v instanceof String)
                    || !((String) v).matches("#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?")) {
                o.remove("accent");
                if (dropped != null) dropped[0] = true;
            }
        }
        return o;
    }

    private JSONObject currentThemeConfig() {
        return salvagedThemeConfig(Prefs.str("themeConfig", ""), null);
    }

    /**
     * 写 themeConfig 单字段（保留其余字段，坏项只丢坏项；JSON 原生类型，
     * A 解码 bool/int 不吃字符串）。返回是否真存上，失败不许报成功。
     */
    private boolean putThemeValue(String field, Object value) {
        try {
            JSONObject o = currentThemeConfig();
            if (!o.has("accent")) o.put("accent", "#2F45FF");
            if (!o.has("v")) o.put("v", 2);
            if (value == null) o.remove(field);
            else o.put(field, value);
            return Hawk.put("themeConfig", o.toString());
        } catch (Throwable e) {
            return false;
        }
    }

    /** 主题字段保存失败统一提示（只给这一种，不再报成功）。 */
    private boolean themeSaveFailed() {
        setStatus("保存失败，这一改没生效。");
        return false;
    }

    /** 焦点样式选上直接生效：只换框色不整页重建（焦点 drawable 绘制时
     *  读当前色，左栏选中胶囊同步跟色），不闪、焦点不动。 */
    private void applyFocusStyle(int pick) {
        if (!putThemeValue("focusStyle", pick == 1 ? "PINK" : "WHITE")) {
            themeSaveFailed();
            rebuildKeepFocus("主题与外观"); // 失败把胶囊视觉退回真值
            return;
        }
        Ui.applyTheme();
        markChangedKeepCurrent();
        refreshLeftSelection();
        if (getWindow() != null) Ui.invalidateTree(getWindow().getDecorView());
        setStatus("焦点样式：" + (pick == 1 ? "粉框" : "白框") + "，已生效。");
    }

    private List<Row> themeExtraRows() {
        List<Row> rows = new ArrayList<>();
        boolean playerBg = Prefs.bool("mobile_player_bg", true);
        rows.add(new Row("播放背景", onOff(playerBg), () -> {
            boolean now = !Prefs.bool("mobile_player_bg", true);
            if (!Hawk.put("mobile_player_bg", now)) { themeSaveFailed(); return; }
            rebuildKeepFocus("主题与外观");
            setStatus(now ? "播放背景已开：封面垫在播放页底下"
                    : "播放背景已关：播放页纯黑底");
        }));
        boolean homeClock = Prefs.bool("mobile_home_clock", true);
        rows.add(new Row("首页时钟", onOff(homeClock), () -> {
            boolean now = !Prefs.bool("mobile_home_clock", true);
            if (!Hawk.put("mobile_home_clock", now)) { themeSaveFailed(); return; }
            markChangedExternal();
            rebuildKeepFocus("主题与外观");
            setStatus(now ? "首页时钟已开：右上角时间胶囊显示"
                    : "首页时钟已关：右上角时间胶囊隐藏，返回首页生效");
        }));
        String weatherCity = YscWeather.manualCity();
        rows.add(new Row("天气城市", weatherCity.isEmpty() ? "自动定位 ›" : weatherCity + " ›", () ->
                showForm(new String[]{"城市名（留空自动定位）"},
                        new String[]{weatherCity},
                        new String[]{"保存", "清除", "取消"}, r -> {
                            if ("0".equals(r[0])) {
                                YscWeather.setManualCity(r.length > 1 ? r[1] : "");
                                setStatus(r.length > 1 && !r[1].isEmpty()
                                        ? "天气城市：" + r[1] + "，回首页刷新"
                                        : "天气城市已清除，恢复自动定位");
                            } else if ("1".equals(r[0])) {
                                YscWeather.setManualCity("");
                                setStatus("天气城市已清除，恢复自动定位");
                            }
                            backToRightList();
                        })));
        int iconStyle = YscLauncherIcon.current(this);
        rows.add(new Row("桌面图标", YscLauncherIcon.NAMES[iconStyle] + " ›", () ->
                showChoice("桌面图标", YscLauncherIcon.NAMES, iconStyle, pick -> {
                    boolean ok = YscLauncherIcon.apply(this, pick);
                    backToRightList();
                    if (ok) setStatus("桌面图标：" + YscLauncherIcon.NAMES[pick]
                            + "，回桌面稍等刷新；桌面旧图标没变就长按移除再重新添加，或重启电视，登录不丢。");
                    else themeSaveFailed();
                })).choices(YscLauncherIcon.NAMES, iconStyle, pick -> {
                    if (!YscLauncherIcon.apply(this, pick)) {
                        themeSaveFailed();
                        rebuildKeepFocus("主题与外观");
                        return;
                    }
                    setStatus("桌面图标：" + YscLauncherIcon.NAMES[pick]
                            + "，回桌面稍等刷新；桌面旧图标没变就长按移除再重新添加，或重启电视，登录不丢。");
                }));
        rows.get(rows.size() - 1).choiceIdx = iconStyle;
        boolean festivalSplash = YscFestivalSplash.enabled();
        rows.add(new Row("节日启动页与背景", onOff(festivalSplash), () -> {
            boolean now = !YscFestivalSplash.enabled();
            YscFestivalSplash.setEnabled(now);
            refreshFestivalBackground();
            rebuildKeepFocus("主题与外观");
            setStatus(now ? "节日启动页与背景已开：14 个节日到时启动页与全软件背景同步换节日主题，平时保持原背景、启动视频不变"
                    : "节日启动页与背景已关：启动一直播启动视频，背景恢复原主题");
        }));
        rows.add(new Row("预览节日启动页", "14 个节日 ›", () ->
                showChoice("预览节日启动页", YscFestivalSplash.previewNames(), -1, pick -> {
                    backToRightList();
                    startActivity(new android.content.Intent(this, YscSplashActivity.class)
                            .putExtra("festival_preview",
                                    YscFestivalSplash.Kind.values()[pick].name()));
                })));
        boolean focusPink = "PINK".equals(currentThemeConfig().optString("focusStyle", "WHITE"));
        rows.add(new Row("焦点样式", (focusPink ? "粉框" : "白框") + " ›", () ->
                showChoice("焦点样式", new String[]{"白框", "粉框"},
                        focusPink ? 1 : 0, pick -> {
                            applyFocusStyle(pick);
                            backToRightList();
                        })).choices(new String[]{"白框", "粉框"}, focusPink ? 1 : 0,
                        this::applyFocusStyle));
        // 焦点样式行值显当前选项（pv 行右值/下边行共用）
        rows.get(rows.size() - 1).choiceIdx = focusPink ? 1 : 0;
        String layout = currentThemeConfig().optString("homeLayout", "POSTER_WALL");
        int layoutIdx = 0;
        for (int i = 0; i < Prefs.HOME_LAYOUTS.length; i++) {
            if (Prefs.HOME_LAYOUTS[i].equals(layout)) layoutIdx = i;
        }
        final int li = layoutIdx;
        rows.add(new Row("首页布局", Prefs.HOME_LAYOUT_NAMES[li] + " ›", () ->
                showChoice("首页布局", Prefs.HOME_LAYOUT_NAMES, li, pick -> {
                    boolean ok = putThemeValue("homeLayout", Prefs.HOME_LAYOUTS[pick]);
                    if (ok) markChangedExternal();
                    backToRightList();
                    if (ok) setStatus("首页布局：" + Prefs.HOME_LAYOUT_NAMES[pick] + "，返回首页生效。");
                    else themeSaveFailed();
                })).choices(Prefs.HOME_LAYOUT_NAMES, li, pick -> {
                    if (!putThemeValue("homeLayout", Prefs.HOME_LAYOUTS[pick])) {
                        themeSaveFailed();
                        rebuildKeepFocus("主题与外观");
                        return;
                    }
                    markChangedExternal();
                    setStatus("首页布局：" + Prefs.HOME_LAYOUT_NAMES[pick] + "，返回首页生效。");
                }));
        boolean cinemaDetail = Prefs.bool("detail_layout_cinema", true);
        rows.add(new Row("详情样式", (cinemaDetail ? "剧场版" : "经典版") + " ›", () ->
                showChoice("详情样式", new String[]{"剧场版", "经典版"},
                        cinemaDetail ? 0 : 1, pick -> {
                            boolean ok = Hawk.put("detail_layout_cinema", pick == 0);
                            if (ok) markChangedExternal();
                            backToRightList();
                            if (ok) setStatus("详情样式：" + (pick == 0 ? "剧场版" : "经典版")
                                    + "，下次进详情生效；详情页操作行也能直接切。");
                            else themeSaveFailed();
                        })).choices(new String[]{"剧场版", "经典版"}, cinemaDetail ? 0 : 1, pick -> {
                    if (!Hawk.put("detail_layout_cinema", pick == 0)) {
                        themeSaveFailed();
                        rebuildKeepFocus("主题与外观");
                        return;
                    }
                    markChangedExternal();
                    setStatus("详情样式：" + (pick == 0 ? "剧场版" : "经典版")
                            + "，下次进详情生效；详情页操作行也能直接切。");
                }));
        String fontScale = currentThemeConfig().optString("fontScale", "NORMAL");
        int fsIdx = 1;
        for (int i = 0; i < Prefs.FONT_SCALES.length; i++) {
            if (Prefs.FONT_SCALES[i].equals(fontScale)) fsIdx = i;
        }
        final int fi = fsIdx;
        rows.add(new Row("字体大小", Prefs.FONT_SCALE_NAMES[fi] + " ›", () ->
                showChoice("字体大小", Prefs.FONT_SCALE_NAMES, fi, pick -> {
                    if (!putThemeValue("fontScale", Prefs.FONT_SCALES[pick])) {
                        backToRightList();
                        themeSaveFailed();
                        return;
                    }
                    Ui.applyTheme();
                    markChanged();
                    recreateKeepingPlace("字体大小：" + Prefs.FONT_SCALE_NAMES[pick]
                            + "，本页已全变。");
                })).choices(Prefs.FONT_SCALE_NAMES, fi, pick -> {
                    if (!putThemeValue("fontScale", Prefs.FONT_SCALES[pick])) {
                        themeSaveFailed();
                        rebuildKeepFocus("主题与外观");
                        return;
                    }
                    Ui.applyTheme();
                    markChanged();
                    recreateKeepingPlace("字体大小：" + Prefs.FONT_SCALE_NAMES[pick]
                            + "，本页已全变。");
                }));
        String corner = currentThemeConfig().optString("corner", "STANDARD");
        int cIdx = 1;
        for (int i = 0; i < Prefs.CORNERS.length; i++) {
            if (Prefs.CORNERS[i].equals(corner)) cIdx = i;
        }
        final int ci = cIdx;
        rows.add(new Row("卡片圆角", Prefs.CORNER_NAMES[ci] + " ›", () ->
                showChoice("卡片圆角", Prefs.CORNER_NAMES, ci, pick -> {
                    if (!putThemeValue("corner", Prefs.CORNERS[pick])) {
                        backToRightList();
                        themeSaveFailed();
                        return;
                    }
                    Ui.applyTheme();
                    markChanged();
                    recreateKeepingPlace("卡片圆角：" + Prefs.CORNER_NAMES[pick]
                            + "，本页已全变。");
                })).choices(Prefs.CORNER_NAMES, ci, pick -> {
                    if (!putThemeValue("corner", Prefs.CORNERS[pick])) {
                        themeSaveFailed();
                        rebuildKeepFocus("主题与外观");
                        return;
                    }
                    Ui.applyTheme();
                    markChanged();
                    recreateKeepingPlace("卡片圆角：" + Prefs.CORNER_NAMES[pick]
                            + "，本页已全变。");
                }));
        String uiStyle = currentThemeConfig().optString("uiStyle", "CLASSIC");
        rows.add(new Row("界面风格", ("MODERN".equals(uiStyle) ? "现代" : "经典") + " ›", () ->
                showChoice("界面风格", new String[]{"经典", "现代"},
                        "MODERN".equals(uiStyle) ? 1 : 0, pick -> {
                            boolean ok = putThemeValue("uiStyle",
                                    pick == 1 ? "MODERN" : "CLASSIC");
                            if (ok) { Ui.applyTheme(); markChanged(); }
                            backToRightList();
                            if (ok) setStatus("界面风格：" + (pick == 1 ? "现代" : "经典") + "，已保存。");
                            else themeSaveFailed();
                        })).choices(new String[]{"经典", "现代"}, "MODERN".equals(uiStyle) ? 1 : 0, pick -> {
                            if (!putThemeValue("uiStyle",
                                    pick == 1 ? "MODERN" : "CLASSIC")) {
                                themeSaveFailed();
                                rebuildKeepFocus("主题与外观");
                                return;
                            }
                            Ui.applyTheme();
                            markChanged();
                            setStatus("界面风格：" + (pick == 1 ? "现代" : "经典") + "，已保存。");
                        }));
        JSONObject themeCfg = currentThemeConfig();
        int detailTitleSize = themeCfg.optInt("detailTitleSizeSp", 16);
        if (detailTitleSize < 12 || detailTitleSize > 36) detailTitleSize = 16;
        final int dts = detailTitleSize;
        rows.add(new Row("详情页标题字号", dts + " sp ›", () ->
                showSliderPanel("详情页标题字号", 12, 36, dts, " sp", pick -> {
                    boolean ok = putThemeValue("detailTitleSizeSp", pick);
                    if (ok) markChangedExternal();
                    backToRightList();
                    if (ok) setStatus("详情页标题字号已保存，下次进详情页生效。");
                    else themeSaveFailed();
                }), () -> {
            if (!putThemeValue("detailTitleSizeSp", null)) {
                themeSaveFailed();
                return;
            }
            markChangedExternal();
            rebuildKeepFocus("主题与外观");
            setStatus("详情页标题字号已恢复默认。");
        }).slider(12, 36, dts, " sp", pick -> {
                    if (!putThemeValue("detailTitleSizeSp", pick)) {
                        themeSaveFailed();
                        return;
                    }
                    markChangedExternal();
                    setStatus("详情页标题字号已保存，下次进详情页生效。");
                }));
        boolean brandColors = !themeCfg.has("brandColors")
                || themeCfg.optBoolean("brandColors", true);
        rows.add(new Row("保留模块品牌色", onOff(brandColors), () -> {
            if (!putThemeValue("brandColors", !brandColors)) {
                themeSaveFailed();
                return;
            }
            Ui.applyTheme();
            markChanged();
            rebuildKeepFocus("主题与外观");
            setStatus(!brandColors
                    ? "已开启：设置图标与短剧保留各自品牌色。"
                    : "已关闭：设置图标与短剧统一用主题强调色。");
        }));
        return rows;
    }

    // ------------------------------------------------------------ 细件：分组/图标/副标题装饰
    // 数值照 A SettingsKit：组标题13、整块圆角16、分隔线0.5dp outlineVariant60%、
    // 图标块实心彩色（A 30dp，C 图标槽28dp 对齐文字列）、行标题15/副标题12/值13。
    private static String cleanTitle(String title) {
        String t = title == null ? "" : title.trim();
        t = t.replace("　", "").trim();
        for (String g : new String[]{"●", "＋", "+", "▸", "▾", "└", "·"}) {
            if (t.startsWith(g)) t = t.substring(g.length()).trim();
        }
        return t;
    }

    private void decorateRows(String pane, List<Row> rows) {
        for (Row row : rows) {
            String t = cleanTitle(row.title);
            switch (pane) {
                case "接口配置":
                    if (t.equals("添加自定义站源") || t.equals("导入本地 py/js 站源")
                            || t.equals("按路径导入 py/js") || t.equals("刷新本地脚本目录")) {
                        row.sec("自定义站源").icon("源", 0xFF8B5CF6);
                    } else if (t.equals("首页默认站源")) {
                        row.sec("首页").icon("首", 0xFF3B82F6)
                                .subtitle("打开应用先显示这个站源的分类");
                    } else if (t.equals("提示")) {
                        row.danger();
                    }
                    break;
                case "直播配置":
                    if (t.equals("添加直播源") || t.equals("添加本地直播文件")) {
                        row.sec("添加");
                    } else if (t.equals("节目单地址（EPG）")) {
                        row.sec("节目单").icon("单", 0xFF06B6D4)
                                .subtitle("留空自动匹配，支持 {name}/{date} 模板");
                    }
                    break;
                case "播放设置":
                    decoratePlayback(row, t);
                    break;
                case "追剧推荐":
                    if (t.equals("启用剧集推荐")) {
                        row.sec("剧集推荐").icon("荐", 0xFFEC4899)
                                .subtitle("豆瓣榜单与更新日历，点条目找源播放");
                    } else if (t.equals("绑定站源") || t.equals("选择绑定站源")
                            || t.equals("搜索站源") || t.equals("解除绑定")) {
                        row.sec("绑定站源").icon("绑", 0xFF3B82F6);
                    } else if (t.equals("启动时显示推荐页")) {
                        row.sec("显示").icon("显", 0xFF8B5CF6);
                    }
                    break;
                default:
                    break;
            }
        }
    }

    private void decoratePlayback(Row row, String t) {
        switch (t) {
            case "播放器界面":
                row.sec("播放器界面").icon("界", 0xFF6366F1)
                        .subtitle("经典是上下栏，影院是沉浸式控制层");
                break;
            case "Exo 渲染方式":
                row.sec("渲染与解码").icon("渲", C_OK)
                        .subtitle("表面视图功耗更低，纹理视图兼容更好");
                break;
            case "EXO 视频解码":
                row.sec("渲染与解码").icon("视", 0xFF14B8A6)
                        .subtitle("自动优先系统解码，解码错误时尝试 FFmpeg");
                break;
            case "EXO 音频解码":
                row.sec("渲染与解码").icon("音", 0xFF06B6D4);
                break;
            case "杜比视界输出":
                row.sec("渲染与解码").icon("杜", 0xFF8B5CF6);
                break;
            case "FFmpeg 音频解码优先":
                row.sec("渲染与解码").icon("F", 0xFFF59E0B)
                        .subtitle("AC3 / EAC3 / DTS 等音轨没声音时打开");
                break;
            case "缓冲策略":
                row.sec("渲染与解码").icon("缓", 0xFF3B82F6);
                break;
            case "默认画面比例":
                row.sec("渲染与解码").icon("比", 0xFFEC4899);
                break;
            case "与其他应用互斥":
                row.sec("音频").icon("斥", 0xFFEC4899)
                        .subtitle("其他应用开始放声音时自动暂停");
                break;
            case "自动播放":
                row.sec("播放行为").icon("播", 0xFF3B82F6)
                        .subtitle("进详情页直接开播第一集；关闭后停在封面，点一下播放键再播");
                break;
            case "显示播放背景":
                row.sec("播放行为").icon("景", 0xFF06B6D4);
                break;
            case "自动播放下一集":
                row.sec("播放行为").icon("下", C_OK);
                break;
            case "下一集预加载":
                row.sec("播放行为").icon("预", 0xFF14B8A6)
                        .subtitle("本集快播完时提前静默解析下一集播放地址，减少切集等待");
                break;
            case "下一集预缓存":
                row.sec("播放行为").icon("存", 0xFF14B8A6)
                        .subtitle("提前缓冲下一集开头片段实现切集秒开，播完或退页后自动清理");
                break;
            case "预缓存量": {
                Integer lv = Hawk.get("mobile_next_precache_level", 1);
                int level = Math.max(0, Math.min(2, lv == null ? 1 : lv));
                String[] hints = {"预缓开头 15 秒（上限 16 MB），最省空间和带宽",
                        "预缓开头 30 秒（上限 32 MB），平衡秒开与占用",
                        "预缓开头 60 秒（上限 64 MB），弱网和高码率更稳"};
                row.sec("播放行为").icon("量", 0xFF14B8A6).subtitle(hints[level]);
                break; }
            case "无缝衔播":
                row.sec("播放行为").icon("衔", C_OK)
                        .subtitle("本集最后一帧直接接上下一集首帧，不黑屏不转圈；不兼容线路自动回退普通切集");
                break;
            case "播放失败自动换源":
                row.sec("播放行为").icon("换", 0xFF14B8A6)
                        .subtitle("点播失败先切换线路，再向其他可搜索站源查询同名影片并续播");
                break;
            case "自动换源等待时间": {
                String w = Prefs.str("mobile_fallback_wait", "DEFAULT");
                String hint = "DEFAULT".equals(w)
                        ? "首次起播等待 45 秒，播放中缓冲等待 30 秒。明确报错时提前换源。"
                        : "ERROR_ONLY".equals(w)
                        ? "仅在解析失败或播放器报错时换源，持续加载不会触发换源。"
                        : "首次起播和中途缓冲使用相同等待时间。明确报错时提前换源。";
                row.sec("播放行为").icon("等", 0xFF14B8A6).subtitle(hint);
                break; }
            case "自动跳片头片尾":
                row.sec("播放行为").icon("跳", 0xFFEC4899)
                        .subtitle("与 TMDB「智能匹配片头片尾」同一个开关");
                break;
            case "记忆播放进度":
                row.sec("播放行为").icon("忆", 0xFF3B82F6);
                break;
            case "记忆播放倍速":
                row.sec("播放行为").icon("速", 0xFF3B82F6);
                break;
            case "弹幕提示":
                row.sec("播放行为").icon("弹", 0xFFEC4899);
                break;
            case "集号匹配规则":
                row.sec("集号匹配").icon("集", 0xFF6366F1)
                        .subtitle("自定义正则 + 预制规则 + 自动兜底");
                break;
            case "默认倍速":
                row.sec("操作").icon("倍", 0xFFF97316);
                break;
            case "快进快退步长":
                row.sec("操作").icon("步", 0xFFF97316)
                        .subtitle("全屏左右键快进快退步长");
                break;
            case "长按倍速":
                row.sec("操作").icon("按", 0xFFF97316)
                        .subtitle("按住画面临时加速，松手恢复");
                break;
            case "历史记录条数":
                row.sec("历史与收藏").icon("史", 0xFF64748B);
                break;
            case "清除观看历史":
                row.sec("历史与收藏").icon("清", C_DANGER).danger();
                break;
            case "清除全部收藏":
                row.sec("历史与收藏").icon("藏", C_DANGER).danger();
                break;
            case "恢复默认播放设置":
                row.icon("恢", 0xFF64748B);
                break;
            default:
                break;
        }
    }

    // ------------------------------------------------------------ 短剧源归类（内嵌搜索+统计+勾选）
    // 照 A ShortDramaSourceAssignments：搜索框内嵌、统计三格、自动/手动分区、
    // 手动勾选框、自动对勾；搜索只重建分区容器保输入焦点，每区渲染上限防卡。
    private int shortHeadCount = 2;
    private void buildShortDramaPane() {
        pvTitle("哪些源进短剧页", "自动归类中", ACC);
        // 定版卡片墙：前6个真实站源，选中白卡粉勾，点卡加入/取消
        try {
            List<SourceBean> all = ApiConfig.get().getSourceBeanList();
            List<String> manual0 = Prefs.shortDramaManualKeys();
            if (all != null && !all.isEmpty()) {
                int shown = 0;
                for (int start = 0; start < Math.min(6, all.size()); start += 3) {
                    LinearLayout crow = new LinearLayout(this);
                    crow.setOrientation(LinearLayout.HORIZONTAL);
                    for (int i = start; i < Math.min(start + 3, Math.min(6, all.size())); i++) {
                        SourceBean b = all.get(i);
                        boolean on = autoShort(b) || manual0.contains(b.getKey());
                        LinearLayout tile = new LinearLayout(this);
                        tile.setOrientation(LinearLayout.VERTICAL);
                        tile.setFocusable(true); tile.setElevation(0);
                        tile.setStateListAnimator(null);
                        GradientDrawable bg = new GradientDrawable();
                        bg.setColor(on ? Color.WHITE : P_CARD);
                        bg.setCornerRadius(Ui.dp(this, Ui.cornerDp(16)));
                        bg.setStroke(Math.max(1, Ui.dp(this, 0.7f)), P_LINE);
                        GradientDrawable fg = Ui.focusDrawable();
                        fg.setColor(Ui.focusColor());
                        fg.setCornerRadius(Ui.dp(this, Ui.cornerDp(16)));
                        android.graphics.drawable.StateListDrawable sd =
                                new android.graphics.drawable.StateListDrawable();
                        sd.addState(new int[]{android.R.attr.state_focused}, fg);
                        sd.addState(new int[]{}, bg);
                        tile.setBackground(sd);
                        tile.setPadding(Ui.dp(this, 19), Ui.dp(this, 16),
                                Ui.dp(this, 19), Ui.dp(this, 14));
                        RowTag tag = new RowTag(null);
                        tag.kind = "h:shortCard:3:" + (i % 3); tile.setTag(tag);
                        TextView nm = heroText(b.getName(), 19,
                                on ? C_DARK : Color.WHITE, true);
                        nm.setSingleLine(true);
                        nm.setEllipsize(TextUtils.TruncateAt.END);
                        tile.addView(nm);
                        TextView subTv2 = heroText(on ? "已收进短剧页  ✓" : "留在首页  ＋",
                                14, on ? 0xFF5A5E6A : P_MUTED, false);
                        tile.addView(subTv2);
                        // 聚焦底变白/粉时字必须变深，不然白底白字看不见（真机）
                        tile.setOnFocusChangeListener((v, f) -> {
                            nm.setTextColor(f || on ? C_DARK : Color.WHITE);
                            subTv2.setTextColor(f || on ? 0xFF454A57 : P_MUTED);
                        });
                        tile.setOnClickListener(v -> {
                            if (autoShort(b)) {
                                Hawk.put(Prefs.shortDramaScoped("selected"), b.getKey());
                                setStatus("已设为当前短剧源：" + b.getName());
                            } else {
                                List<String> keys = new ArrayList<>(Prefs.shortDramaManualKeys());
                                if (keys.contains(b.getKey())) keys.remove(b.getKey());
                                else {
                                    keys.add(b.getKey());
                                    Hawk.put(Prefs.shortDramaScoped("selected"), b.getKey());
                                }
                                Hawk.put(Prefs.shortDramaScoped("assignments"),
                                        new ArrayList<>(keys));
                                setStatus(keys.contains(b.getKey())
                                        ? "已手动归类：" + b.getName()
                                        : "已取消手动归类：" + b.getName());
                            }
                            markChangedKeepCurrent();
                            int keep = rightRows.indexOf(v);
                            buildRight("短剧源归类");
                            if (keep >= 0 && keep < rightRows.size()) {
                                rightRows.get(keep).requestFocus();
                                scrollRightTo(rightRows.get(keep));
                            }
                        });
                        rightRows.add(tile);
                        LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(0,
                                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                        if (i > start) tileLp.leftMargin = Ui.dp(this, 16);
                        crow.addView(tile, tileLp);
                        shown++;
                    }
                    pvAdd(crow, start == 0 ? 21 : 16);
                }
            }
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srLp.topMargin = Ui.dp(this, 14);
        paneArea.addView(searchRow, srLp);
        TextView searchIcon = iconTile("搜", 0xFFF97316, ICON_DP);
        LinearLayout.LayoutParams siLp = new LinearLayout.LayoutParams(
                Ui.dp(this, ICON_DP), Ui.dp(this, ICON_DP));
        siLp.rightMargin = Ui.dp(this, ICON_GAP_DP);
        searchRow.addView(searchIcon, siLp);
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("搜索站源");
        input.setText(shortDramaFilter);
        input.setTextSize(Ui.sp(this, 14));
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(alphaColor(palette()[3], 179));
        input.setSingleLine(true);
        input.setBackground(solidBg(Color.argb(15, 255, 255, 255), 12, 0));
        input.setPadding(Ui.dp(this, 14), Ui.dp(this, 10),
                Ui.dp(this, 14), Ui.dp(this, 10));
        input.setFocusable(true);
        RowTag inputTag = new RowTag(null);
        inputTag.kind = "h:shortSearch:2:0";
        input.setTag(inputTag);
        searchRow.addView(input, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        shortSearchInput = input;
        TextView clear = smallPill("清空", false, () -> {
            shortDramaFilter = "";
            input.setText("");
            renderShortSections(false);
            input.requestFocus();
        }, "h:shortSearch:2:1");
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clearLp.leftMargin = Ui.dp(this, 8);
        searchRow.addView(clear, clearLp);
        rightRows.add(input);
        rightRows.add(clear);
        final Runnable[] pendingSearch = new Runnable[1];
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                if (pendingSearch[0] != null) main.removeCallbacks(pendingSearch[0]);
                pendingSearch[0] = () -> {
                    String v = s.toString().trim();
                    if (!v.equals(shortDramaFilter)) {
                        shortDramaFilter = v;
                        if (onOriginPane("短剧源归类")) renderShortSections(false);
                        else stalePanes.add("短剧源归类");
                    }
                };
                main.postDelayed(pendingSearch[0], 400);
            }
        });
        shortStatsTv = new TextView[3];
        LinearLayout stats = new LinearLayout(this);
        stats.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams statsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        statsLp.topMargin = Ui.dp(this, 12);
        paneArea.addView(stats, statsLp);
        String[] labels = {"已归类", "自动", "手动"};
        for (int i = 0; i < 3; i++) {
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setBackground(solidBg(palette()[0], 16, alphaColor(palette()[2], 60)));
            cell.setPadding(Ui.dp(this, 14), Ui.dp(this, 12),
                    Ui.dp(this, 14), Ui.dp(this, 12));
            TextView value = Ui.text(this, "0", 24, i == 0 ? ACC : Ui.TEXT);
            value.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            cell.addView(value);
            cell.addView(Ui.text(this, labels[i], 12, palette()[3]));
            shortStatsTv[i] = value;
            LinearLayout.LayoutParams cellLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) cellLp.leftMargin = Ui.dp(this, 10);
            stats.addView(cell, cellLp);
        }
        shortHeadCount = rightRows.size();
        shortSections = new LinearLayout(this);
        shortSections.setOrientation(LinearLayout.VERTICAL);
        paneArea.addView(shortSections, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        renderShortSections(true);
        groupFootnote("名称、key、category 或 genre 含「短剧」时自动归类，"
                + "其它源可手动加入；短剧页换源只显示自动归类好的源，只对当前接口生效。");
    }

    private void renderShortSections(boolean firstBuild) {
        if (shortSections == null) return;
        int keepFocus = rightRows.indexOf(getCurrentFocus());
        // 保留搜索行两个焦点件，其余行随分区重建
        List<View> head = new ArrayList<>();
        for (int i = 0; i < Math.min(shortHeadCount, rightRows.size()); i++)
            head.add(rightRows.get(i));
        LinearLayout savedPane = paneArea;
        LinearLayout savedGroup = currentGroup;
        String savedSection = currentSection;
        View savedDivider = lastDivider;
        shortSections.removeAllViews();
        paneArea = shortSections;
        currentGroup = null;
        currentSection = null;
        lastDivider = null;
        rightRows.clear();
        rightRows.addAll(head);
        List<SourceBean> list = ApiConfig.get().getSourceBeanList();
        if (list == null || list.isEmpty()) {
            addRow(new Row("还没加载接口", "先回首页加载接口再来归类", null));
            endGroup();
        } else {
            List<String> manual = Prefs.shortDramaManualKeys();
            java.util.Set<String> manualSet = new java.util.HashSet<>(manual);
            String selected = Prefs.str(Prefs.shortDramaScoped("selected"), "");
            List<SourceBean> autoList = new ArrayList<>();
            List<SourceBean> manualList = new ArrayList<>();
            List<SourceBean> otherList = new ArrayList<>();
            String filter = shortDramaFilter.toLowerCase(Locale.ROOT);
            for (SourceBean b : list) {
                if (b == null || TextUtils.isEmpty(b.getKey())
                        || TextUtils.isEmpty(b.getName())) continue;
                if (!filter.isEmpty()
                        && !b.getName().toLowerCase(Locale.ROOT).contains(filter)
                        && !b.getKey().toLowerCase(Locale.ROOT).contains(filter)) continue;
                if (autoShort(b)) autoList.add(b);
                else if (manualSet.contains(b.getKey())) manualList.add(b);
                else otherList.add(b);
            }
            if (shortStatsTv != null) {
                shortStatsTv[0].setText(String.valueOf(autoList.size() + manualList.size()));
                shortStatsTv[1].setText(String.valueOf(autoList.size()));
                shortStatsTv[2].setText(String.valueOf(manualList.size()));
            }
            if (autoList.isEmpty() && manualList.isEmpty() && otherList.isEmpty()) {
                addRow(new Row(shortDramaFilter.isEmpty()
                        ? "当前接口暂无可归类的源" : "没有匹配的站源",
                        shortDramaFilter.isEmpty() ? "" : "清空搜索看全部", null));
            }
            addShortDramaSection("自动归类 · " + autoList.size(), autoList,
                    manual, selected, true);
            addShortDramaSection("手动归类 · 已加入 " + manualList.size()
                    + " / " + (manualList.size() + otherList.size()),
                    manualList, manual, selected, false);
            addShortDramaSection("未归类 · " + otherList.size(), otherList,
                    manual, selected, false);
            endGroup();
            addRow(new Row("重置手动归类", "", () ->
                    confirm("确定清除全部手动归类？自动归类不受影响。", "确认清除", () -> {
                        Hawk.delete(Prefs.shortDramaScoped("assignments"));
                        markChanged();
                        backToRightList();
                        setStatus("手动归类已清除。");
                    })).icon("重", 0xFF64748B));
        }
        paneArea = savedPane;
        currentGroup = savedGroup;
        currentSection = savedSection;
        lastDivider = savedDivider;
        PaneCache c = paneCache.get("短剧源归类");
        if (c != null && c.area == savedPane) c.rows = new ArrayList<>(rightRows);
        if (!firstBuild && keepFocus >= shortHeadCount && keepFocus < rightRows.size()
                && getCurrentFocus() != shortSearchInput) {
            rightRows.get(keepFocus).requestFocus();
            scrollRightTo(rightRows.get(keepFocus));
        }
    }

    // 短剧归类分段展开上限：首建每段 30 行（三段共 90 行，原 180 行整建掉帧），
    // 点「展开更多」每段再加 60 行；搜索筛选照常可用。
    private final java.util.Map<String, Integer> shortSectionCap =
            new java.util.HashMap<>();

    private void addShortDramaSection(String title, List<SourceBean> section,
                                      List<String> manual, String selected,
                                      boolean isAuto) {
        if (section.isEmpty()) return;
        String capKey = title.split("·")[0].trim();
        int cap = shortSectionCap.getOrDefault(capKey, 30);
        int shown = Math.min(section.size(), cap);
        for (int i = 0; i < shown; i++) {
            SourceBean b = section.get(i);
            boolean isManual = manual.contains(b.getKey());
            boolean isCurrent = b.getKey().equals(selected);
            String sub = isAuto ? "自动归类 · 由源自身识别，始终保留"
                    : isManual ? "已加入短剧" : "点击加入短剧";
            if (isCurrent) sub += " · 当前短剧源";
            Row row = new Row(b.getName(), "", () -> {
                if (isAuto) {
                    Hawk.put(Prefs.shortDramaScoped("selected"), b.getKey());
                    setStatus("已设为当前短剧源：" + b.getName());
                } else {
                    List<String> keys = new ArrayList<>(Prefs.shortDramaManualKeys());
                    if (keys.contains(b.getKey())) keys.remove(b.getKey());
                    else {
                        keys.add(b.getKey());
                        Hawk.put(Prefs.shortDramaScoped("selected"), b.getKey());
                    }
                    Hawk.put(Prefs.shortDramaScoped("assignments"),
                            new ArrayList<>(keys));
                    setStatus(keys.contains(b.getKey())
                            ? "已手动归类并设为当前短剧源：" + b.getName()
                            : "已取消手动归类：" + b.getName());
                }
                markChangedKeepCurrent();
                renderShortSections(false);
            }).sec(title).subtitle(sub).icon("短", 0xFFF97316);
            if (isAuto) {
                row.radio = true;
                row.checkOn = isCurrent;
            } else {
                row.checkOn = isManual;
            }
            addRow(row);
        }
        if (section.size() > cap) {
            addRow(new Row("展开更多（还有 " + (section.size() - cap)
                    + " 个，也可用上方搜索筛选）", "", () -> {
                shortSectionCap.put(capKey, cap + 60);
                renderShortSections(false);
            }).sec(title));
        }
    }

    // ------------------------------------------------------------ 弹幕外观（色池/渐变/字体实样）
    // 配色三选、保留彩色开关、渐变方向、字体实样行、描边样式。

    /** LogVar 弹幕地址整组先从 rows 摘出，pvPane 建完预览卡后紧跟卡下边插入
     *  （Koh 10:05 定：预览卡最上边、LogVar 在卡下边，不埋回最下边）。
     *  添加地址行 + 尚未添加提示/已添加地址列表整组一起走。 */
    private List<Row> extractLogvarRows(List<Row> rows) {
        List<Row> logvar = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            if ("壳子弹幕地址".equals(rows.get(i).title.trim())) {
                logvar.add(rows.remove(i));
                // 紧跟其后是 LogVar 添加行、尚未添加提示或已添加地址行，整组一起走
                while (i < rows.size()
                        && (rows.get(i).title.startsWith("　")
                        || "LogVar 弹幕地址".equals(rows.get(i).title.trim())
                        || "尚未添加 LogVar 地址".equals(rows.get(i).title.trim()))) {
                    logvar.add(rows.remove(i));
                }
                break;
            }
        }
        return logvar;
    }

    private void buildDanmakuPane(List<Row> rows) {
        java.util.Map<String, Row> byTitle = new java.util.HashMap<>();
        for (Row r : rows) byTitle.put(cleanTitle(r.title), r);
        // 基本
        addDanmakuRow(byTitle, "弹幕默认开关", "基本", "弹", 0xFFEC4899, null);
        addDanmakuRow(byTitle, "字号", "基本", "字", 0xFFEC4899, null);
        addDanmakuRow(byTitle, "不透明度", "基本", "透", 0xFFEC4899, null);
        addDanmakuRow(byTitle, "滚动速度", "基本", "速", 0xFFEC4899, null);
        addDanmakuRow(byTitle, "显示区域", "基本", "区", 0xFFEC4899, null);
        // 配色
        addDanmakuRow(byTitle, "配色模式", "配色", "色", 0xFFEC4899, null);
        addDanmakuRow(byTitle, "保留彩色弹幕", "配色", "彩", 0xFF8B5CF6,
                "只给白色弹幕换色，发送者自己选的颜色保持不变");
        beginGroup("配色");
        addDanmakuRow(byTitle, "渐变方向", "配色", "向", 0xFF8B5CF6, null);
        // 字体
        beginGroup("字体");
        addGroupBlock(danmakuFontBlock(), false);
        addDanmakuRow(byTitle, "粗体", "字体", "粗", 0xFFEC4899,
                "部分字体自带粗细，开启后再加粗一级");
        // 描边与边距
        addDanmakuRow(byTitle, "描边样式", "描边与边距", "描", 0xFF6366F1, null);
        addDanmakuRow(byTitle, "描边宽度", "描边与边距", "宽", 0xFF6366F1, null);
        addDanmakuRow(byTitle, "弹幕边距", "描边与边距", "距", 0xFF6366F1, null);
        groupFootnote("描边粗细在「描边宽度」滑条里调；深色弹幕会自动换成白色描边。");
        // LogVar 整组已插在预览卡下边（extractLogvarRows），这里只剩剩余行
        for (Row r : rows) {
            String t = cleanTitle(r.title);
            if (r.section == null && !byTitle.containsValue(r)) {
                r.sec("弹幕服务").icon("L", 0xFF3B82F6);
                addRow(r);
            } else if (r.section == null && r.title.startsWith("　")) {
                r.sec("弹幕服务").icon("L", 0xFF3B82F6);
                addRow(r);
            }
        }
        addDanmakuRow(byTitle, "恢复弹幕默认外观", null, "恢", 0xFF64748B, null);
        endGroup();
    }

    private void addDanmakuRow(java.util.Map<String, Row> byTitle, String title,
                               String section, String icon, int color, String subtitle) {
        Row r = byTitle.get(title);
        if (r == null) return;
        if (section != null) r.sec(section);
        r.icon(icon, color);
        if (subtitle != null) r.subtitle(subtitle);
        addRow(r);
    }

    private View danmakuFontBlock() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(Ui.dp(this, 8), Ui.dp(this, 6), Ui.dp(this, 8), Ui.dp(this, 6));
        String current = DanmuHelper.getFont();
        for (String[] f : DANMAKU_FONTS) {
            Row row = new Row(f[1], "", () -> {
                DanmuHelper.setFont(f[0]);
                rebuildKeepFocus("弹幕外观");
                setStatus("弹幕字体：" + f[1] + "，下次播放生效。");
            }).kind(ROW_FONT);
            row.fontKey = f[0];
            row.checkOn = f[0].equals(current);
            addFontRow(col, row);
        }
        return col;
    }

    private void addFontRow(LinearLayout col, Row row) {
        LinearLayout savedPane = paneArea;
        LinearLayout savedGroup = currentGroup;
        String savedSection = currentSection;
        paneArea = col;
        currentGroup = null;
        currentSection = null;
        addRow(row);
        paneArea = savedPane;
        currentGroup = savedGroup;
        currentSection = savedSection;
    }

    // ------------------------------------------------------------ 主题与外观（2×2 卡+布局示意）
    // 照 A TvThemePane：主题卡圆角16 padding16、名19粗、当前徽章、desc12.5、
    // 色块30×30圆角8间距8、迷你示意；布局卡同几何、名18粗、示意图照 A 量测。
    private static final int[][] THEME_FULL = {
            {0xFF0E1116, 0xFF171C24, 0xFF1F2631, 0xFFF2F5F9, 0xFFA7B0BE,
                    0xFF4CC9F0, 0xFF06222E, 0xFF2C3542, 0xFF17394A},
            {0xFF0B0B0D, 0xFF161619, 0xFF1F1F23, 0xFFF4F4F5, 0xFFA8A8B0,
                    0xFFF5B63F, 0xFF241A05, 0xFF2E2E34, 0xFF3A2C10},
            {0xFF0A120E, 0xFF12201A, 0xFF1A2D23, 0xFFEDF5F0, 0xFFA3B8AC,
                    0xFF3ED598, 0xFF052E1E, 0xFF264435, 0xFF123B2A},
            {0xFF140D12, 0xFF21141D, 0xFF2D1C28, 0xFFF7EEF3, 0xFFBCA6B4,
                    0xFFF06BA8, 0xFF2E0A1A, 0xFF40293A, 0xFF471A30},
    };

    private void buildThemePane(List<Row> rows) {
        int cur = Ui.themeIndex();
        String[] desc = {"现行 · 冷静蓝灰", "纯黑底 · 琥珀点缀",
                "深绿底 · 翡翠强调", "酒红底 · 玫瑰强调"};
        beginGroup("主题");
        endGroup();
        for (int start = 0; start < 4; start += 2) {
            LinearLayout pair = new LinearLayout(this);
            pair.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams pairLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            if (start > 0) pairLp.topMargin = Ui.dp(this, 14);
            paneArea.addView(pair, pairLp);
            for (int i = start; i < start + 2; i++) {
                final int idx = i;
                View card = themeCard(i, desc[i], i == cur, () -> {
                    if (!putThemeValue("fluentTheme", Prefs.FLUENT_THEMES[idx])
                            || !Hawk.put("native_theme", idx)) {
                        themeSaveFailed();
                        return;
                    }
                    Ui.applyTheme();
                    markChanged();
                    recreateKeepingPlace(null);
                });
                RowTag tag = new RowTag(null);
                tag.kind = "h:themeCard:2:" + (i % 2);
                card.setTag(tag);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (i > start) lp.leftMargin = Ui.dp(this, 14);
                pair.addView(card, lp);
                rightRows.add(card);
            }
        }
        // 首页布局 2×2 示意卡
        String layout = currentThemeConfig().optString("homeLayout", "POSTER_WALL");
        int layoutIdx = 0;
        for (int i = 0; i < Prefs.HOME_LAYOUTS.length; i++) {
            if (Prefs.HOME_LAYOUTS[i].equals(layout)) layoutIdx = i;
        }
        String[] layoutDesc = {"分类行 + 海报墙，现行版式",
                "大横幅慢速轮播 + 右侧推荐 + 海报行",
                "橙色点缀 · 大横幅+右侧轮播图 + 横版卡片行",
                "影院胶片 · 今日放映+放映队列 + 胶片轨道"};
        beginGroup("首页布局");
        endGroup();
        for (int start = 0; start < 4; start += 2) {
            LinearLayout pair = new LinearLayout(this);
            pair.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams pairLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            if (start > 0) pairLp.topMargin = Ui.dp(this, 14);
            paneArea.addView(pair, pairLp);
            for (int i = start; i < start + 2; i++) {
                final int idx = i;
                View card = layoutCard(i, layoutDesc[i], i == layoutIdx, () -> {
                    if (!putThemeValue("homeLayout", Prefs.HOME_LAYOUTS[idx])) {
                        themeSaveFailed();
                        return;
                    }
                    markChanged();
                    buildRight("主题与外观");
                    setStatus("首页布局：" + Prefs.HOME_LAYOUT_NAMES[idx]
                            + "，返回首页生效。");
                });
                RowTag tag = new RowTag(null);
                tag.kind = "h:layoutCard:2:" + (i % 2);
                card.setTag(tag);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                if (i > start) lp.leftMargin = Ui.dp(this, 14);
                pair.addView(card, lp);
                rightRows.add(card);
            }
        }
        // 其余：字体大小/卡片圆角分段、详情标题滑条、品牌色开关
        for (Row r : rows) {
            String t = cleanTitle(r.title);
            if (t.equals("首页布局")) continue;
            if (Ui.THEME_NAMES[0].equals(t) || Ui.THEME_NAMES[1].equals(t)
                    || Ui.THEME_NAMES[2].equals(t) || Ui.THEME_NAMES[3].equals(t)) {
                continue;
            }
            if (t.equals("字体大小") || t.equals("卡片圆角") || t.equals("界面风格")) {
                r.sec("文字与形状").icon("字", 0xFF8B5CF6);
            } else if (t.equals("详情页标题字号")) {
                r.sec("文字与形状").icon("题", 0xFF8B5CF6);
            } else if (t.equals("保留模块品牌色")) {
                r.sec("文字与形状").icon("牌", 0xFFEC4899)
                        .subtitle("短剧、直播等模块保留各自品牌色；关闭后统一用主题强调色");
            }
            addRow(r);
        }
        endGroup();
        groupFootnote("旧主题（浅色/强调色/壁纸取色/染色）不生效，已不在这里放假开关。");
    }

    private View themeCard(int idx, String desc, boolean current, Runnable click) {
        int[] c = THEME_FULL[idx];
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(true);
        card.setElevation(0);
        card.setStateListAnimator(null);
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 16),
                Ui.dp(this, 16), Ui.dp(this, 16));
        GradientDrawable focused = Ui.focusDrawable();
        focused.setColor(c[0]);
        focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(16)));
        focused.setStroke(Ui.dp(this, 2), Ui.focusColor());
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(c[0]);
        normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(16)));
        normal.setStroke(Ui.dp(this, 1), c[7]);
        android.graphics.drawable.StateListDrawable d =
                new android.graphics.drawable.StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, focused);
        d.addState(new int[]{}, normal);
        card.setBackground(d);
        card.setOnClickListener(v -> click.run());
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = heroText(Ui.THEME_NAMES[idx], 19, c[3], true);
        head.addView(name, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (current) {
            TextView badge = heroText("当前", 12, c[6], true);
            badge.setPadding(Ui.dp(this, 10), Ui.dp(this, 3),
                    Ui.dp(this, 10), Ui.dp(this, 3));
            badge.setBackground(solidBg(c[5], 999, 0));
            head.addView(badge);
        }
        card.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView descTv = heroText(desc, 12.5f, c[4], false);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        descLp.topMargin = Ui.dp(this, 4);
        card.addView(descTv, descLp);
        LinearLayout swatches = new LinearLayout(this);
        swatches.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        swLp.topMargin = Ui.dp(this, 12);
        card.addView(swatches, swLp);
        int[] swCols = {c[1], c[2], c[5], c[3]};
        for (int i = 0; i < swCols.length; i++) {
            View sw = new View(this);
            sw.setBackground(solidBg(swCols[i], 8, c[7]));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    Ui.dp(this, 30), Ui.dp(this, 30));
            if (i > 0) lp.leftMargin = Ui.dp(this, 8);
            swatches.addView(sw, lp);
        }
        card.addView(flexSpacer()); // 示意贴卡底，两卡底边齐
        // 迷你示意：导航胶囊 + 焦点卡
        LinearLayout mini = new LinearLayout(this);
        mini.setOrientation(LinearLayout.HORIZONTAL);
        mini.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams miniLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        miniLp.topMargin = Ui.dp(this, 14);
        card.addView(mini, miniLp);
        TextView home = heroText("首页", 12, c[3], true);
        home.setPadding(Ui.dp(this, 12), Ui.dp(this, 5),
                Ui.dp(this, 12), Ui.dp(this, 5));
        home.setBackground(solidBg(c[8], 999, 0));
        mini.addView(home);
        TextView live = heroText("直播", 12, c[4], false);
        LinearLayout.LayoutParams liveLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        liveLp.leftMargin = Ui.dp(this, 10);
        mini.addView(live, liveLp);
        View focusCard = new View(this);
        GradientDrawable fc = Ui.focusDrawable();
        fc.setColor(c[2]);
        fc.setCornerRadius(Ui.dp(this, Ui.cornerDp(8)));
        fc.setStroke(Math.max(1, Ui.dp(this, 2.5f)), Ui.focusColor());
        focusCard.setBackground(fc);
        LinearLayout.LayoutParams fcLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 52), Ui.dp(this, 34));
        fcLp.leftMargin = Ui.dp(this, 14);
        mini.addView(focusCard, fcLp);
        return card;
    }

    private View layoutCard(int idx, String desc, boolean current, Runnable click) {
        int[] pal = palette();
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setFocusable(true);
        card.setElevation(0);
        card.setStateListAnimator(null);
        card.setPadding(Ui.dp(this, 16), Ui.dp(this, 16),
                Ui.dp(this, 16), Ui.dp(this, 16));
        GradientDrawable focused = Ui.focusDrawable();
        focused.setColor(pal[0]);
        focused.setCornerRadius(Ui.dp(this, Ui.cornerDp(16)));
        focused.setStroke(Ui.dp(this, 2), Ui.focusColor());
        GradientDrawable normal = new GradientDrawable();
        normal.setColor(pal[0]);
        normal.setCornerRadius(Ui.dp(this, Ui.cornerDp(16)));
        normal.setStroke(Ui.dp(this, 1), pal[2]);
        android.graphics.drawable.StateListDrawable d =
                new android.graphics.drawable.StateListDrawable();
        d.addState(new int[]{android.R.attr.state_focused}, focused);
        d.addState(new int[]{}, normal);
        card.setBackground(d);
        card.setOnClickListener(v -> click.run());
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = Ui.text(this, Prefs.HOME_LAYOUT_NAMES[idx], 18, Ui.TEXT);
        name.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        head.addView(name, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (current) {
            TextView badge = heroText("当前", 12, 0xFF10141A, true);
            badge.setPadding(Ui.dp(this, 10), Ui.dp(this, 3),
                    Ui.dp(this, 10), Ui.dp(this, 3));
            badge.setBackground(solidBg(Color.WHITE, 999, 0));
            head.addView(badge);
        }
        card.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView descTv = Ui.text(this, desc, 12.5f, pal[3]);
        LinearLayout.LayoutParams descLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        descLp.topMargin = Ui.dp(this, 4);
        card.addView(descTv, descLp);
        card.addView(flexSpacer()); // 示意图贴卡底，两卡底边齐
        SettingsDetailViews.LayoutDiagramView diagram =
                new SettingsDetailViews.LayoutDiagramView(this, idx, pal[1], pal[2]);
        LinearLayout.LayoutParams diaLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 96));
        diaLp.topMargin = Ui.dp(this, 12);
        card.addView(diagram, diaLp);
        return card;
    }

    // ------------------------------------------------------------ Trakt（头像账号头+大设备码）
    // 照 A ZhuijuSettingsScreen：头像46红底首字/环勾、名17粗、副13、未连红胶囊；
    // 设备码34粗等宽字距6、网址+倒计时；TraktRed ED1C24。
    private void buildTraktPane(List<Row> rows) {
        JSONObject tokens = traktTokens();
        boolean connected = tokens != null && !tokens.optString("access").isEmpty();
        JSONObject user = null;
        try {
            user = new JSONObject(Prefs.str("trakt_user", "{}"));
        } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        String username = user == null ? "" : user.optString("username", "");
        String displayName = user == null ? "" : user.optString("name", "");
        String avatar = user == null ? "" : user.optString("avatar", "");
        boolean vip = user != null && user.optBoolean("vip");
        beginGroup("Trakt");
        LinearLayout account = new LinearLayout(this);
        account.setOrientation(LinearLayout.HORIZONTAL);
        account.setGravity(Gravity.CENTER_VERTICAL);
        account.setPadding(Ui.dp(this, 16), Ui.dp(this, 14),
                Ui.dp(this, 16), Ui.dp(this, 14));
        android.widget.FrameLayout avatarBox = new android.widget.FrameLayout(this);
        String initial = !displayName.isEmpty() ? displayName.substring(0, 1)
                : !username.isEmpty() ? username.substring(0, 1).toUpperCase(Locale.ROOT)
                : "";
        SettingsDetailViews.AvatarBaseView base =
                new SettingsDetailViews.AvatarBaseView(this, initial);
        avatarBox.addView(base, new android.widget.FrameLayout.LayoutParams(
                Ui.dp(this, 46), Ui.dp(this, 46)));
        if (connected && !avatar.isEmpty()) {
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            avatarBox.addView(iv, new android.widget.FrameLayout.LayoutParams(
                    Ui.dp(this, 46), Ui.dp(this, 46)));
            try {
                int avatarPx = Ui.imgDim(Ui.dp(this, 46)); // 32 位降解码尺寸
                com.bumptech.glide.Glide.with(this).load(avatar)
                        .override(avatarPx, avatarPx)
                        .circleCrop().into(iv);
            } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        }
        account.addView(avatarBox, new LinearLayout.LayoutParams(
                Ui.dp(this, 46), Ui.dp(this, 46)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams textsLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        textsLp.leftMargin = Ui.dp(this, 14);
        account.addView(texts, textsLp);
        String title = connected
                ? (!displayName.isEmpty() ? displayName
                        : !username.isEmpty() ? username : "Trakt 已连接")
                : "未连接 Trakt";
        TextView nameTv = Ui.text(this, title, 17, Ui.TEXT);
        nameTv.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        texts.addView(nameTv);
        String sub = connected
                ? (username.isEmpty() ? "已连接" : "@" + username + (vip ? " · VIP" : ""))
                : !traktDeviceCode.isEmpty() ? "等待授权"
                : "设备码授权，跨设备同步追更";
        texts.addView(Ui.text(this, sub, 13, palette()[3]));
        if (!connected) {
            TextView connect = new TextView(this);
            connect.setText("连接");
            connect.setTextSize(Ui.sp(this, 14));
            connect.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            connect.setTextColor(new android.content.res.ColorStateList(
                    new int[][]{{android.R.attr.state_focused}, {}},
                    new int[]{C_DARK2, Color.WHITE}));
            connect.setGravity(Gravity.CENTER);
            connect.setFocusable(true);
            connect.setElevation(0);
            connect.setStateListAnimator(null);
            connect.setPadding(Ui.dp(this, 20), Ui.dp(this, 8),
                    Ui.dp(this, 20), Ui.dp(this, 8));
            GradientDrawable cf = Ui.focusDrawable();
            cf.setColor(Ui.focusColor());
            cf.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
            GradientDrawable cn = new GradientDrawable();
            cn.setColor(0xFFED1C24);
            cn.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
            android.graphics.drawable.StateListDrawable cd =
                    new android.graphics.drawable.StateListDrawable();
            cd.addState(new int[]{android.R.attr.state_focused}, cf);
            cd.addState(new int[]{}, cn);
            connect.setBackground(cd);
            connect.setTag(new RowTag(null));
            connect.setOnClickListener(v -> startTraktDeviceLogin());
            account.addView(connect, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            rightRows.add(connect);
        }
        addGroupBlock(account, false);
        if (!connected && !traktDeviceCode.isEmpty()) {
            LinearLayout codeBlock = new LinearLayout(this);
            codeBlock.setOrientation(LinearLayout.VERTICAL);
            codeBlock.setGravity(Gravity.CENTER_HORIZONTAL);
            TextView code = Ui.text(this, traktDeviceCode, 34, Ui.TEXT);
            code.setTypeface(android.graphics.Typeface.MONOSPACE);
            code.setTypeface(android.graphics.Typeface.create(
                    android.graphics.Typeface.MONOSPACE,
                    android.graphics.Typeface.BOLD));
            code.setLetterSpacing(0.18f);
            code.setGravity(Gravity.CENTER);
            codeBlock.addView(code, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            long remain = Math.max(0, traktCodeExpiresAt - System.currentTimeMillis());
            String remainText = String.format(Locale.ROOT, "%d:%02d 后过期",
                    remain / 60000, (remain / 1000) % 60);
            TextView url = Ui.text(this,
                    (traktVerifyUrl.isEmpty() ? "trakt.tv/activate" : traktVerifyUrl)
                            + " · " + remainText, 12.5f, palette()[3]);
            url.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams urlLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            urlLp.topMargin = Ui.dp(this, 8);
            codeBlock.addView(url, urlLp);
            addGroupBlock(codeBlock, true);
        }
        for (Row r : rows) {
            String t = cleanTitle(r.title);
            if (t.equals("Trakt")) continue;
            if (t.equals("用设备码连接")) {
                r.sec("Trakt").icon("码", 0xFF6366F1)
                        .subtitle("在其他设备上输入代码");
            } else if (t.equals("双向同步")) {
                r.sec("Trakt").icon("同", C_OK);
            } else if (t.equals("断开连接")) {
                r.sec("Trakt").icon("断", C_DANGER).danger();
            } else if (t.equals("Trakt 中转地址")) {
                r.sec("网络").icon("转", 0xFF64748B)
                        .subtitle("留空直连 Trakt");
            } else if (t.equals("Trakt 客户端编号")) {
                r.sec("网络").icon("钥", 0xFF64748B)
                        .subtitle("留空用内置编号，也可以填自己注册应用的 Client ID");
            } else if (t.equals("说明")) {
                continue;
            }
            addRow(r);
        }
        endGroup();
        groupFootnote(connected
                ? "追更和看到哪一集以 Trakt 为准，所有设备保持一致。"
                : "追更和看到哪一集以 Trakt 为准，所有设备保持一致。"
                        + "也可以用手机扫码同步密钥把 Trakt 同步过来。");
    }

    // ------------------------------------------------------------ 备份与同步（状态点+主按钮）
    // 照 A BackupSyncScreen：数据安全卡图标块44、状态行点8、主按钮高48圆角14。
    private void buildBackupPane(List<Row> rows) {
        boolean hasLocal = backupFile().exists() || legacyBackupFile().exists();
        String webdavDir = Prefs.str("webdav_backup_directory", "");
        long lastSync = Prefs.longVal("backup_last_webdav_sync_at", 0);
        long lastLocal = Prefs.longVal("backup_last_local_export_at", 0);
        boolean healthy = hasLocal;
        beginGroup("数据安全");
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(Ui.dp(this, 20), Ui.dp(this, 20),
                Ui.dp(this, 20), Ui.dp(this, 20));
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(iconTile("盾", healthy ? C_OK : 0xFFF59E0B, 44),
                new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        LinearLayout headTexts = new LinearLayout(this);
        headTexts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams htLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        htLp.leftMargin = Ui.dp(this, 14);
        head.addView(headTexts, htLp);
        TextView headTitle = Ui.text(this,
                healthy ? "数据已有备份" : "还没有本地备份", 16, Ui.TEXT);
        headTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        headTexts.addView(headTitle);
        headTexts.addView(Ui.text(this, healthy
                ? "本机已有备份，可随时恢复" : "建议先备份一次，换机/重装不丢收藏历史",
                12, palette()[3]));
        card.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(backupStatusRow("本机备份", hasLocal,
                hasLocal ? (lastLocal > 0 ? relativeTime(lastLocal) : "已有备份文件")
                        : "暂无",
                hasLocal ? C_OK : alphaColor(palette()[3], 102)));
        int webdavColor = webdavDir.isEmpty() ? alphaColor(palette()[3], 102)
                : lastSync > 0 ? C_OK : 0xFFF59E0B;
        card.addView(backupStatusRow("WebDAV", !webdavDir.isEmpty(),
                webdavDir.isEmpty() ? "未配置"
                        : lastSync > 0 ? "已同步 · " + relativeTime(lastSync)
                        : "已连接未同步",
                webdavColor));
        Row backupRow = null, uploadRow = null;
        for (Row r : rows) {
            if (cleanTitle(r.title).equals("备份到本机文件")) backupRow = r;
            if (cleanTitle(r.title).equals("上传备份到 WebDAV")) uploadRow = r;
        }
        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnLp.topMargin = Ui.dp(this, 18);
        card.addView(btnRow, btnLp);
        if (backupRow != null) {
            Row main = new Row(webdavDir.isEmpty() ? "立即备份到本机" : "本机备份",
                    "", backupRow.click).primary();
            addBackupButton(btnRow, main, webdavDir.isEmpty() ? 1f : 1f,
                    webdavDir.isEmpty() ? "" : "h:backupMain:2:0", false);
        }
        if (!webdavDir.isEmpty() && uploadRow != null) {
            Row cloud = new Row("云端同步", "", uploadRow.click).primary();
            addBackupButton(btnRow, cloud, 1f, "h:backupMain:2:1", true);
        }
        addGroupBlock(card, false);
        for (Row r : rows) {
            String t = cleanTitle(r.title);
            if (t.equals("备份到本机文件")) {
                r.sec("操作").icon("备", 0xFF3B82F6);
            } else if (t.equals("从本机文件恢复") || t.equals("选择备份文件恢复")) {
                r.sec("操作").icon("恢", C_OK);
            } else if (t.equals("WebDAV 配置")) {
                r.sec("操作").icon("云", 0xFF6366F1)
                        .badgeText(webdavDir.isEmpty() ? "未配置" : "已连接");
            } else if (t.equals("上传备份到 WebDAV")
                    || t.equals("从 WebDAV 下载恢复")) {
                r.sec("操作").icon("云", 0xFF6366F1);
            } else if (t.equals("自动备份到 WebDAV") || t.equals("自动备份间隔")) {
                r.sec("自动备份").icon("自", 0xFF14B8A6);
            } else if (t.startsWith("上次")) {
                r.sec("记录").icon("记", 0xFF64748B);
            } else if (t.equals("数据安全")) {
                continue;
            }
            addRow(r);
        }
        endGroup();
        groupFootnote("备份只保存在本机或你填写的 WebDAV 目录里，不会上传到其它任何服务器；"
                + ".korebackup 与原版互通，含接口/直播/主题/弹幕/TMDB/收藏/历史。");
    }

    private View backupStatusRow(String label, boolean on, String value, int dotColor) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 12);
        row.setLayoutParams(lp);
        row.addView(iconTile(on ? "✓" : "·", on ? C_OK : 0xFF64748B, 18),
                new LinearLayout.LayoutParams(Ui.dp(this, 18), Ui.dp(this, 18)));
        TextView labelTv = Ui.text(this, label, 13, Ui.TEXT);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        labelLp.leftMargin = Ui.dp(this, 10);
        row.addView(labelTv, labelLp);
        SettingsDetailViews.DotView dot =
                new SettingsDetailViews.DotView(this, dotColor, 8);
        row.addView(dot, new LinearLayout.LayoutParams(
                Ui.dp(this, 8), Ui.dp(this, 8)));
        TextView valueTv = Ui.text(this, value, 12, palette()[3]);
        LinearLayout.LayoutParams valueLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        valueLp.leftMargin = Ui.dp(this, 6);
        row.addView(valueTv, valueLp);
        return row;
    }

    private void addBackupButton(LinearLayout btnRow, Row row, float weight,
                                 String navKind, boolean second) {
        LinearLayout savedPane = paneArea;
        LinearLayout savedGroup = currentGroup;
        String savedSection = currentSection;
        paneArea = btnRow;
        currentGroup = null;
        currentSection = null;
        int before = btnRow.getChildCount();
        addRow(row);
        View btn = btnRow.getChildAt(before);
        if (btn != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, Ui.dp(this, BIG_BTN_DP), weight);
            if (second) lp.leftMargin = Ui.dp(this, 10);
            btn.setLayoutParams(lp);
            fixBigButton(btn);
            RowTag tag = rowTag(btn);
            if (tag != null && navKind != null && !navKind.isEmpty()) tag.kind = navKind;
        }
        paneArea = savedPane;
        currentGroup = savedGroup;
        currentSection = savedSection;
    }

    private String relativeTime(long at) {
        long diff = System.currentTimeMillis() - at;
        if (diff < 60_000) return "刚刚";
        if (diff < 3600_000) return (diff / 60_000) + " 分钟前";
        if (diff < 86400_000) return (diff / 3600_000) + " 小时前";
        return (diff / 86400_000) + " 天前";
    }

    /** 分节标题（关于页内欢迎信分节）。 */
    private void paneSectionTitle(String title) {
        TextView t = Ui.text(this, title, 22, Color.WHITE);
        t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Ui.dp(this, 28);
        lp.bottomMargin = Ui.dp(this, 12);
        paneArea.addView(t, lp);
    }

    // ------------------------------------------------------------ 更新日志（时间线）
    // 照 A ChangelogScreen：日期胶囊 primary14% + 条数、点10、竖线2、文14/20、
    // hash 等宽11。数据用现有 changelogRows 内容重组，不编造新版本。
    private void buildChangelogPane(List<Row> rows) {
        // 定版票据：内容只按原有 changelogRows 数据渲染，不加新版本条目
        String date = "";
        String verTitle = "v" + appVersionName() + " 电视版";
        List<String> items = new ArrayList<>();
        for (Row r : rows) {
            String t = r.title.trim();
            if (t.startsWith("v") && t.contains("电视版")) {
                verTitle = t; date = r.value;
            } else if (t.startsWith("· ")) {
                items.add(t.substring(2).trim());
            }
        }
        LinearLayout ticket = new LinearLayout(this);
        ticket.setOrientation(LinearLayout.HORIZONTAL);
        ticket.setElevation(0);
        ticket.setStateListAnimator(null);
        GradientDrawable tbg = new GradientDrawable();
        tbg.setColor(0xFFEEECE6);
        tbg.setCornerRadius(Ui.dp(this, Ui.cornerDp(19)));
        ticket.setBackground(tbg);
        ticket.setPadding(Ui.dp(this, 28), Ui.dp(this, 22),
                Ui.dp(this, 28), Ui.dp(this, 22));
        // 左票根
        LinearLayout stub = new LinearLayout(this);
        stub.setOrientation(LinearLayout.VERTICAL);
        // 票根顶对齐：条目很多时整卡很高，垂直居中会把 logo/版本号
        // 沉到卡片中段、首屏看不见（真机反馈左半边空白）。
        stub.setGravity(Gravity.TOP);
        stub.setPadding(0, Ui.dp(this, 6), 0, 0);
        // 左票根放影视车艺术字：字标是深底配色，垫深色圆角底保证
        // 在浅色票面上看得清，与顶栏/关于页同一字标。
        LinearLayout stubLogo = new LinearLayout(this);
        stubLogo.setGravity(Gravity.CENTER);
        GradientDrawable logoBg = new GradientDrawable();
        logoBg.setColor(0xFF0B1E33);
        logoBg.setCornerRadius(Ui.dp(this, Ui.cornerDp(14)));
        stubLogo.setBackground(logoBg);
        stubLogo.setPadding(Ui.dp(this, 10), Ui.dp(this, 6),
                Ui.dp(this, 10), Ui.dp(this, 6));
        stubLogo.addView(Ui.wordmark(this, 1.25f));
        stub.addView(stubLogo, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        // 左票根：版本号大字一行，下边「当前版本」小字；
        // 电视版+日期并到小字行，不挤大字行
        String verShort = verTitle.replace(" 电视版", "").trim();
        TextView stubVer = heroText(verShort, 36, 0xFF1C1D22, true);
        LinearLayout.LayoutParams svLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        svLp.topMargin = Ui.dp(this, 8); stub.addView(stubVer, svLp);
        stub.addView(heroText("当前版本 · 电视版"
                + (date.isEmpty() ? "" : " · " + date), 12, 0xFF8A8171, false));
        TextView stubCur = heroText("已是最新版", 16, Color.WHITE, true);
        stubCur.setPadding(Ui.dp(this, 10), Ui.dp(this, 3),
                Ui.dp(this, 10), Ui.dp(this, 3));
        GradientDrawable curBg = new GradientDrawable();
        curBg.setColor(0xFF1C1D22); curBg.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
        stubCur.setBackground(curBg);
        LinearLayout.LayoutParams curLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        curLp.topMargin = Ui.dp(this, 10); stub.addView(stubCur, curLp);
        ticket.addView(stub, new LinearLayout.LayoutParams(
                Ui.dp(this, 232), ViewGroup.LayoutParams.MATCH_PARENT));
        // 打孔线
        TextView holes = heroText("●\n●\n●\n●\n●\n●\n●\n●\n●\n●", 9, 0xFF1C1D22, false);
        holes.setLineSpacing(0, 2.1f);
        holes.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        LinearLayout.LayoutParams holesLp = new LinearLayout.LayoutParams(
                Ui.dp(this, 24), ViewGroup.LayoutParams.MATCH_PARENT);
        holesLp.leftMargin = Ui.dp(this, 14);
        holesLp.rightMargin = Ui.dp(this, 14);
        ticket.addView(holes, holesLp);
        // 右条目：独立滚动区。整卡定高（右栏高减底部按钮行），
        // 左票根 logo/版本号固定不动，只有右侧日志滚动（真机定案）。
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setGravity(Gravity.TOP);
        // 条目为清零后的本版记录，字号行距收
        // 到整卡一屏装下（旧版 19 号+24 间距，卡高过右栏下边
        // 被剪、按钮贴底）。黑圆白勾+条间分隔线照定版。
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                View div = new View(this);
                div.setBackgroundColor(0xFFD8D2C4);
                LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, Ui.dp(this, 0.8f)));
                divLp.topMargin = Ui.dp(this, 11);
                divLp.bottomMargin = Ui.dp(this, 11);
                divLp.leftMargin = Ui.dp(this, 30);
                list.addView(div, divLp);
            }
            LinearLayout ir = new LinearLayout(this);
            ir.setOrientation(LinearLayout.HORIZONTAL);
            TextView check = heroText("✓", 11, Color.WHITE, true);
            check.setGravity(Gravity.CENTER);
            GradientDrawable checkBg = new GradientDrawable();
            checkBg.setColor(0xFF1C1D22);
            checkBg.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
            check.setBackground(checkBg);
            ir.addView(check, new LinearLayout.LayoutParams(
                    Ui.dp(this, 20), Ui.dp(this, 20)));
            TextView it = heroText(items.get(i), 15, 0xFF26272C, true);
            it.setLineSpacing(0, 1.3f);
            LinearLayout.LayoutParams itLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            itLp.leftMargin = Ui.dp(this, 10); ir.addView(it, itLp);
            list.addView(ir, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        ScrollView listScroll = new ScrollView(this);
        listScroll.setFocusable(true);
        listScroll.setVerticalScrollBarEnabled(false);
        listScroll.setSmoothScrollingEnabled(false);
        listScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        listScroll.setClipChildren(true);
        listScroll.addView(list, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        ticket.addView(listScroll, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        int availH = rightScroll.getHeight();
        int ticketH = availH > 0
                ? Math.max(Ui.dp(this, 240), availH - Ui.dp(this, BIG_BTN_DP + 29))
                : Ui.dp(this, 420);
        paneArea.addView(ticket, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ticketH));
        pvBtnPair("检查更新", () -> checkUpdateFromHere(),
                "有新版提醒我", () -> checkUpdateFromHere(), "updBtn");
    }

    // ------------------------------------------------------------ 欢迎信（信件卡）
    // 照 A DisclaimerViews：卡圆角16、图标盒32色14%底、编号11+标题14、正文12.5/19、
    // 页脚注卡 accent8%底。文案与 disclaimerRows 一致。
    private void buildDisclaimerPane(List<Row> rows) {
        // 定版：使用前看清三件事，工具/接口/数据三横排卡，条文在下全保留
        TextView dTitle = Ui.text(this, "欢迎来到影视车 🎉", 24, Color.WHITE);
        dTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams dtLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dtLp.bottomMargin = Ui.dp(this, 12);
        paneArea.addView(dTitle, dtLp);
        LinearLayout three = new LinearLayout(this);
        three.setOrientation(LinearLayout.HORIZONTAL);
        paneArea.addView(three, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        String[][] cards = {
                {"影视", "短剧直播\n顶栏直达"},
                {"搜索", "键盘热搜\n语音搜索"},
                {"扫码", "手机同步\n不用打字"},
        };
        for (int i = 0; i < cards.length; i++) {
            LinearLayout tile = new LinearLayout(this);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER);
            tile.setBackground(solidBg(P_CARD, 19, i == 1 ? ACC : P_LINE));
            tile.setPadding(Ui.dp(this, 20), Ui.dp(this, 20),
                    Ui.dp(this, 20), Ui.dp(this, 20));
            TextView cdIcon = heroText(new String[]{"影","搜","码"}[i], 22, ACC, true);
            cdIcon.setGravity(Gravity.CENTER);
            GradientDrawable cdBg = new GradientDrawable();
            cdBg.setColor(P_CHIP); cdBg.setCornerRadius(Ui.dp(this, Ui.cornerDp(999)));
            cdIcon.setBackground(cdBg);
            LinearLayout.LayoutParams cdIconLp = new LinearLayout.LayoutParams(Ui.dp(this,56), Ui.dp(this,56));
            cdIconLp.gravity = Gravity.CENTER_HORIZONTAL;
            tile.addView(cdIcon, cdIconLp);
            TextView cdTitle = heroText(cards[i][0], 23, Color.WHITE, true);
            cdTitle.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams cdTitleLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            cdTitleLp.topMargin = Ui.dp(this, 16);
            tile.addView(cdTitle, cdTitleLp);
            TextView cd = heroText(cards[i][1], 16, P_MUTED, false);
            cd.setGravity(Gravity.CENTER);
            cd.setLineSpacing(0, 1.4f);
            LinearLayout.LayoutParams cdLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            cdLp.topMargin = Ui.dp(this, 12); tile.addView(cd, cdLp);
            LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (i > 0) tileLp.leftMargin = Ui.dp(this, 16);
            three.addView(tile, tileLp);
        }
        String[] icons = {"禁", "源", "责", "锁", "盾", "协", "信"};
        int[] colors = {0xFF64748B, 0xFF3B82F6, 0xFFF97316, 0xFF8B5CF6,
                0xFF14B8A6, 0xFFEC4899, 0xFFA16207};
        int clauseNo = 0;
        for (Row r : rows) {
            if (r.value == null || r.value.isEmpty()) {
                if (r.title.startsWith("同意并继续")) {
                    LinearLayout foot = new LinearLayout(this);
                    foot.setOrientation(LinearLayout.HORIZONTAL);
                    foot.setGravity(Gravity.CENTER_VERTICAL);
                    foot.setPadding(Ui.dp(this, 14), Ui.dp(this, 12),
                            Ui.dp(this, 14), Ui.dp(this, 12));
                    foot.setBackground(solidBg(alphaColor(ACC, 20), 14, 0));
                    foot.addView(iconTile("✓", ACC, 18),
                            new LinearLayout.LayoutParams(
                                    Ui.dp(this, 18), Ui.dp(this, 18)));
                    TextView tv = Ui.text(this, r.title, 12.5f, Ui.TEXT);
                    tv.setLineSpacing(0, 1.44f);
                    LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    tvLp.leftMargin = Ui.dp(this, 10);
                    foot.addView(tv, tvLp);
                    LinearLayout.LayoutParams footLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    footLp.topMargin = Ui.dp(this, 12);
                    paneArea.addView(foot, footLp);
                } else {
                    TextView lead = Ui.text(this, r.title, 14, Ui.TEXT);
                    lead.setLineSpacing(0, 1.57f);
                    LinearLayout.LayoutParams leadLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
                    leadLp.leftMargin = Ui.dp(this, 6);
                    leadLp.topMargin = Ui.dp(this, 12);
                    leadLp.bottomMargin = Ui.dp(this, 2);
                    paneArea.addView(lead, leadLp);
                }
                continue;
            }
            clauseNo++;
            Row row = new Row(r.title, r.value, null).kind(ROW_CLAUSE);
            row.clauseNo = clauseNo;
            int idx = Math.min(clauseNo - 1, icons.length - 1);
            row.icon(icons[idx], colors[idx]);
            addRow(row);
        }
        endGroup();
    }

    // ------------------------------------------------------------ 关于（链接组卡+协议卡）
    // 照 A AboutDialog：链接组圆角18、图标块32、分隔线、协议卡+AGPL徽章+双chip、
    // 三条 hint、© 居中。
    private void buildAboutPane(List<Row> rows) {
        // 定版：大号首页同款字标英雄卡，版本胶囊读真实版本
        LinearLayout aboutHero = heroCard(0xFF0E7490);
        aboutHero.setGravity(Gravity.CENTER_HORIZONTAL);
        aboutHero.setPadding(Ui.dp(this, 27), Ui.dp(this, 30),
                Ui.dp(this, 27), Ui.dp(this, 26));
        // 大字标按比例真画，不缩放小图：缩放会溢出被剪、压住下边版本字（真机）
        View wm = Ui.wordmark(this, 2.4f);
        LinearLayout.LayoutParams wmLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        wmLp.gravity = Gravity.CENTER_HORIZONTAL;
        aboutHero.addView(wm, wmLp);
        TextView aboutSub = heroText("电视原生版 · " + appVersionName(), 16, P_MUTED, false);
        aboutSub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams asLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        asLp.topMargin = Ui.dp(this, 6); aboutHero.addView(aboutSub, asLp);
        LinearLayout aboutChips = new LinearLayout(this);
        aboutChips.setOrientation(LinearLayout.HORIZONTAL);
        aboutChips.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams acLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        acLp.topMargin = Ui.dp(this, 12); aboutHero.addView(aboutChips, acLp);
        aboutChips.addView(heroChip("● 已是最新版", P_GREEN));
        TextView agpl = heroChip("AGPL-3.0 开源", P_GREEN);
        LinearLayout.LayoutParams agplLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        agplLp.leftMargin = Ui.dp(this, 8); aboutChips.addView(agpl, agplLp);
        java.util.Map<String, Row> byTitle = new java.util.HashMap<>();
        for (Row r : rows) byTitle.put(cleanTitle(r.title), r);
        Row version = byTitle.get("版本");
        Row pkg = byTitle.get("包名");
        if (version != null) {
            addRow(new Row("版本", version.value, null)
                    .sec("版本信息").icon("版", 0xFF3B82F6));
        }
        Row checkUpdate = byTitle.get("检查更新");
        if (checkUpdate != null) {
            addRow(new Row("检查更新", "有新版再决定更不更新", checkUpdate.click)
                    .sec("版本信息").icon("新", C_OK));
        }
        if (pkg != null) {
            addRow(new Row("包名", pkg.value, null)
                    .sec("版本信息").icon("包", 0xFF64748B));
        }
        // 匿名统计开关（默认开）：只报版本号/32·64位/设备型号，
        // 不报看什么、账号、接口；关了不报。点按/左右键同其他开关行。
        addRow(new Row("匿名统计", onOff(AnonStats.isEnabled(this)), () -> {
            boolean now = !AnonStats.isEnabled(this);
            AnonStats.setEnabled(this, now);
            rebuildKeepFocus("关于 Yingshiche");
            setStatus(now ? "匿名统计已开：只报版本号、32/64 位和设备型号"
                    : "匿名统计已关：不再上报");
        }).sec("版本信息").icon("匿", 0xFF64748B)
                .subtitle("只报版本号、32/64 位和设备型号，不报看什么、账号和接口"));
        String[][] links = {};
        for (String[] link : links) {
            Row src = byTitle.get(link[0]);
            if (src == null) continue;
            Row row = new Row(link[0], "", src.click).kind(ROW_LINK);
            row.sec("链接");
            row.subtitle(link[1]);
            row.icon(link[2], (int) Long.parseLong(link[3].substring(2), 16)
                    | 0xFF000000);
            addRow(row);
        }
        endGroup();
        // 协议卡
        LinearLayout proto = new LinearLayout(this);
        proto.setOrientation(LinearLayout.VERTICAL);
        proto.setPadding(Ui.dp(this, 16), Ui.dp(this, 16),
                Ui.dp(this, 16), Ui.dp(this, 16));
        proto.setBackground(solidBg(Color.argb(9, 255, 255, 255), 18,
                alphaColor(palette()[2], 115)));
        LinearLayout protoHead = new LinearLayout(this);
        protoHead.setOrientation(LinearLayout.HORIZONTAL);
        protoHead.setGravity(Gravity.CENTER_VERTICAL);
        TextView protoTitle = Ui.text(this, "开源协议", 14.5f, Ui.TEXT);
        protoTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        protoHead.addView(protoTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        protoHead.addView(badgeView("AGPL-3.0", C_OK));
        proto.addView(protoHead, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView protoBody = Ui.text(this,
                "基于开源项目二次开发，AGPL-3.0 开源，"
                        + "署名与协议全文见仓库 LICENSE / NOTICE。", 12.5f, palette()[3]);
        protoBody.setLineSpacing(0, 1.44f);
        LinearLayout.LayoutParams protoBodyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        protoBodyLp.topMargin = Ui.dp(this, 8);
        proto.addView(protoBody, protoBodyLp);
        LinearLayout.LayoutParams protoLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        protoLp.topMargin = Ui.dp(this, 14);
        paneArea.addView(proto, protoLp);
        for (String t : new String[]{"分发须知", "使用提醒", "第三方服务"}) {
            Row src = byTitle.get(t);
            if (src == null) continue;
            addRow(new Row(t, src.value, null).sec("说明")
                    .icon(t.substring(0, 1), 0xFF64748B));
        }
        endGroup();
        TextView copyright = Ui.text(this, "© 2026 影视车\n内容来自你自己填写的接口", 14,
                alphaColor(palette()[3], 179));
        copyright.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams copyLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        copyLp.topMargin = Ui.dp(this, 16);
        copyLp.bottomMargin = Ui.dp(this, 8);
        paneArea.addView(copyright, copyLp);
    }

    // ------------------------------------------------------------ 日志与诊断（状态条+分组，异步统计）
    // 照 A LogSettingScreen：状态条圆角16 tint10%底、图标块38、分组崩溃/运行/导出。
    // 统计移后台线程，面板先占位、算完填入并置 complete（掉帧修复）。
    private void buildLogPane() {
        addRow(new Row("正在统计日志…", "", null));
        final LinearLayout area = paneArea;
        new Thread(() -> {
            List<File> logs = allLogFiles();
            cachedLogFiles = logs;
            cachedLogAt = System.currentTimeMillis();
            main.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                fillLogPane(area, logs);
            });
        }, "log-scan").start();
    }

    private void fillLogPane(LinearLayout area, List<File> logs) {
        boolean isCurrent = area == builtArea && "日志与诊断".equals(builtPane)
                && onOriginPane("日志与诊断")
                && transientArea.getVisibility() != View.VISIBLE;
        LinearLayout savedPane = paneArea;
        LinearLayout savedGroup = currentGroup;
        String savedSection = currentSection;
        View savedDivider = lastDivider;
        List<View> savedRows = new ArrayList<>(rightRows);
        area.removeAllViews();
        paneArea = area;
        currentGroup = null;
        currentSection = null;
        lastDivider = null;
        rightRows.clear();
        long total = 0;
        int crashCount = 0;
        for (File f : logs) {
            total += f.length();
            if (f.getName().startsWith("crash_")) crashCount++;
        }
        // 健康仪表四卡（定版图）：接口/直播/弹幕/崩溃，状态读真实配置与日志
        TextView healthTitle = Ui.text(this, "最近记录", 19, Color.WHITE);
        healthTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams htLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        htLp.topMargin = Ui.dp(this, 2);
        htLp.bottomMargin = Ui.dp(this, 10);
        area.addView(healthTitle, htLp);
        LinearLayout healthRow = new LinearLayout(this);
        healthRow.setOrientation(LinearLayout.HORIZONTAL);
        area.addView(healthRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        boolean apiOk = !Prefs.str(HawkConfig.API_URL, "").isEmpty();
        int liveN = 0;
        try { liveN = liveConfigs().length(); } catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
        boolean danmuOn = Prefs.bool(HawkConfig.DANMU_OPEN, true);
        String[][] health = {
                {"接口", apiOk ? "已连接" : "未连接"},
                {"直播", liveN > 0 ? "已添加" : "接口自带"},
                {"弹幕", danmuOn ? "已开启" : "已关闭"},
                {"崩溃", crashCount > 0 ? crashCount + " 次" : "无记录"},
        };
        boolean[] healthOk = {apiOk, true, danmuOn, crashCount == 0};
        for (int i = 0; i < health.length; i++) {
            LinearLayout tile = new LinearLayout(this);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setPadding(Ui.dp(this,18), Ui.dp(this,16), Ui.dp(this,18), Ui.dp(this,16));
            tile.setBackground(solidBg(P_CARD, 16, P_LINE));
            tile.addView(heroText((healthOk[i] ? "● " : "● ") + health[i][0], 15,
                    healthOk[i] ? P_GREEN : 0xFFFFBE5A, false));
            TextView hn = heroText(health[i][1], 24, Color.WHITE, true);
            LinearLayout.LayoutParams hnLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hnLp.topMargin = Ui.dp(this, 4); tile.addView(hn, hnLp);
            tile.addView(heroText(new String[]{"站源加载","频道与节目单","连接状态","崩溃记录"}[i], 13, P_MUTED, false));
            LinearLayout.LayoutParams tileLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
            if (i > 0) tileLp.leftMargin = Ui.dp(this, 16);
            healthRow.addView(tile, tileLp);
        }
        TextView logSum = Ui.text(this,
                logs.size() + " 份日志 · " + fmtSize(total) + "，只保存在这台设备上",
                12, palette()[3]);
        LinearLayout.LayoutParams logSumLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        logSumLp.topMargin = Ui.dp(this, 10);
        logSumLp.bottomMargin = Ui.dp(this, 4);
        area.addView(logSum, logSumLp);
        pvBtnPair("导出日志", this::exportLogs,
                "重新诊断", () -> buildRight("日志与诊断"), "logBtn");
        pvNote("日志里没账号密码，可以直接发出来排查");
        // 崩溃日志组
        boolean anyCrash = false;
        for (File f : logs) {
            if (!f.getName().startsWith("crash_")) continue;
            anyCrash = true;
            addRow(logFileRow(f, "崩溃日志"));
        }
        if (!anyCrash) {
            addRow(new Row("最近没有崩溃记录", "", null)
                    .sec("崩溃日志").icon("盾", C_OK)
                    .subtitle("应用意外退出时自动生成，最多保留最近 20 份"));
        }
        endGroup();
        groupFootnote("应用意外退出时自动生成崩溃日志，最多保留最近 20 份，自动清理 14 天前。");
        // 运行日志组
        boolean verbose = Prefs.bool(HawkConfig.DIAGNOSTIC_LOG_VERBOSE, false);
        addRow(new Row("记录详细运行日志", onOff(verbose), () -> {
            DiagnosticLogger.setVerboseEnabled(!verbose);
            cachedLogFiles = null;
            rebuildKeepFocus("日志与诊断");
        }).sec("运行日志").icon("行", 0xFF6366F1)
                .subtitle("排查爬虫源 / 接口问题时打开"));
        boolean anyRuntime = false;
        for (File f : logs) {
            if (f.getName().startsWith("crash_")) continue;
            anyRuntime = true;
            addRow(logFileRow(f, "运行日志"));
        }
        if (!anyRuntime) {
            addRow(new Row("暂无运行日志", "", null)
                    .sec("运行日志").icon("行", 0xFF64748B));
        }
        // 导出组
        if (!logs.isEmpty()) {
            Row export = new Row("导出全部日志（" + fmtSize(total) + "）", "",
                    this::exportLogs).primary();
            export.sec("导出与清空");
            addRow(export);
            addRow(new Row("清空全部日志", "", () ->
                    confirm("确定清空全部崩溃与运行日志？", "确认清空", () -> {
                        new Thread(() -> {
                            for (File f : allLogFiles()) f.delete();
                            try { DiagnosticLogger.clearAll(); }
                            catch (Throwable ignored) { /* 失败走默认值/跳过，不挡当前操作 */ }
                            cachedLogFiles = null;
                            main.post(() -> {
                                if (!onOriginPane("日志与诊断")) {
                                    stalePanes.add("日志与诊断");
                                    refreshLeftStatus();
                                    return;
                                }
                                if (mode == MODE_FORM) rebuildPaneFromForm("日志与诊断");
                                else buildRight("日志与诊断");
                                setStatus("日志已清空。");
                            });
                        }, "log-clear").start();
                    })).sec("导出与清空").icon("清", C_DANGER).danger());
        }
        endGroup();
        groupFootnote("所有日志只保存在这台设备上，不会自动上传。");
        PaneCache c = paneCache.get("日志与诊断");
        if (c != null && c.area == area) {
            c.rows = new ArrayList<>(rightRows);
            c.complete = true;
        }
        if (isCurrent) {
            // rightRows 已是本面板行，焦点保持在左栏或原行
            View focus = getCurrentFocus();
            if (focus == null || !rightRows.contains(focus)
                    && !leftRows.contains(focus)) {
                if (!rightRows.isEmpty()) rightRows.get(0).requestFocus();
            }
        } else {
            rightRows.clear();
            rightRows.addAll(savedRows);
        }
        paneArea = savedPane;
        currentGroup = savedGroup;
        currentSection = savedSection;
        lastDivider = savedDivider;
    }

    private Row logFileRow(File f, String section) {
        boolean crash = f.getName().startsWith("crash_");
        String when = new SimpleDateFormat("MM-dd HH:mm", Locale.ROOT)
                .format(new Date(f.lastModified()));
        Row row = new Row(crash ? "崩溃于 " + when : "运行日志",
                fmtSize(f.length()) + " ›", () -> showLogFile(f, ""))
                .sec(section)
                .icon(crash ? "崩" : "行", crash ? C_DANGER : 0xFF6366F1)
                .subtitle(f.getName() + " · 最近写入 " + when);
        return row;
    }


    /** 落点解析：目标是选项胶囊行时落当前选中那颗，不落第一颗。 */
    private int landingIndex(int i) {
        if (i < 0 || i >= rightRows.size()) return i;
        RowTag raw = rawTag(rightRows.get(i));
        if (raw != null && raw.chipIdx >= 0 && raw.owner != null
                && raw.owner.row != null && raw.owner.row.choiceIdx >= 0
                && raw.owner.row.choiceIdx < raw.owner.chipViews.size()) {
            int idx = rightRows.indexOf(
                    raw.owner.chipViews.get(raw.owner.row.choiceIdx));
            if (idx >= 0) return idx;
        }
        return i;
    }

    private void focusRight(int i) {
        i = landingIndex(i);
        if (i < 0 || i >= rightRows.size()) return;
        rightRows.get(i).requestFocus();
        if (i == 0) rightScroll.scrollTo(0, 0); // 首行上方概览卡露全，不切顶
        else scrollRightTo(rightRows.get(i));
    }

    private boolean sameHGroup(View v, String gid) {
        String k = tagKind(v);
        return k != null && k.startsWith("h:" + gid + ":");
    }

    /** 上行落点：横向组落主区（pos0），并排排落左列。 */
    private int hGroupStart(int i) {
        if (i <= 0) return Math.max(0, i);
        String k = tagKind(rightRows.get(i));
        if (k != null && k.startsWith("h:")) {
            String[] parts = k.split(":");
            if (parts.length == 4) return i - Integer.parseInt(parts[3]);
        }
        if ("pairH".equals(k) && "pairH".equals(tagKind(rightRows.get(i - 1)))) return i - 1;
        return i;
    }

    // ------------------------------------------------------------ 焦点与按键（封顶）
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event);
        int code = event.getKeyCode();
        View cur = getCurrentFocus();
        boolean dir = code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
                || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN;

        if (code == KeyEvent.KEYCODE_BACK) {
            if (verifyFailedShowing) return true; // 验证失败只能重新登录
            if (qrServer != null) {
                Runnable r = qrReturn;
                stopQrPush();
                if (r != null) r.run(); else backToRightList();
                return true;
            }
            if (mode == MODE_FORM) {
                Runnable back = formBackOverride;
                formBackOverride = null;
                if (back != null) back.run(); else backToRightList();
                return true;
            }
            if (mode == MODE_RIGHT) { backToLeft(); return true; }
            return super.dispatchKeyEvent(event);
        }

        if (mode == MODE_LEFT) {
            int i = leftRows.indexOf(cur);
            if (i < 0 && dir) { // 焦点丢了：落回当前左项，不吞键卡死
                leftRows.get(currentIndex).requestFocus();
                scrollLeftTo(leftRows.get(currentIndex));
                return true;
            }
            if (i >= 0) {
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    if (i > 0) { leftRows.get(i - 1).requestFocus(); scrollLeftTo(leftRows.get(i - 1)); }
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (i < leftRows.size() - 1) { leftRows.get(i + 1).requestFocus(); scrollLeftTo(leftRows.get(i + 1)); }
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) { enterRight(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) return true;
            }
            if (dir) return true;
            return super.dispatchKeyEvent(event);
        }

        if (mode == MODE_RIGHT) {
            int i = rightRows.indexOf(cur);
            if (i < 0 && dir) { // 焦点丢了（重建删了控件）：左键回左栏，其余落右栏首件
                if (code == KeyEvent.KEYCODE_DPAD_LEFT || rightRows.isEmpty()) backToLeft();
                else focusRight(0);
                return true;
            }
            if (i >= 0) {
                RowTag tag = rowTag(cur);
                Row row = tag == null ? null : tag.row;
                String kind = tagKind(cur);
                String[] h = kind != null && kind.startsWith("h:")
                        ? kind.split(":") : null;
                // 选项胶囊本身拿焦点：左右移到哪颗哪颗生效，最左再左回左栏，
                // 上下跳相邻行（落对方选中胶囊/控件），不整行焦点、不确认进层
                RowTag raw = rawTag(cur);
                if (raw != null && raw.chipIdx >= 0 && raw.owner != null && dir) {
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT
                            || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        int next = raw.chipIdx
                                + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                        if (next < 0) { backToLeft(); return true; }
                        if (next < raw.owner.chipViews.size()) {
                            View chip = raw.owner.chipViews.get(next);
                            chip.requestFocus();
                            scrollRightTo(chip);
                            applyChoice(raw.owner, next);
                        }
                        return true;
                    }
                    int step = code == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1;
                    int j = i + step;
                    while (j >= 0 && j < rightRows.size()) {
                        RowTag jr = rawTag(rightRows.get(j));
                        if (jr == null || jr.owner != raw.owner) break;
                        j += step;
                    }
                    if (j >= 0 && j < rightRows.size()) {
                        focusRight(step < 0 ? hGroupStart(j) : j);
                    } else if (step < 0) {
                        rightScroll.scrollTo(0, 0);
                    }
                    return true;
                }
                // 预览滑杆式单选行：左右选档就地生效，首档左键回左栏
                if (row != null && row.choices != null
                        && (code == KeyEvent.KEYCODE_DPAD_LEFT
                                || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    int next = row.choiceIdx
                            + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                    if (next < 0) { backToLeft(); return true; }
                    if (next < row.choices.length) {
                        row.choiceIdx = next;
                        if (row.choicePick != null) row.choicePick.accept(next);
                        refreshChips(tag);
                        if (tag.valueTv != null) tag.valueTv.setText(row.choices[next]);
                        if (tag.shareView != null && row.choices.length > 1)
                            tag.shareView.setShare(Math.max(0.02f,
                                    (float) next / (row.choices.length - 1)));
                        markChangedKeepCurrent();
                    }
                    return true;
                }
                // 页内滑条：左右调值步长量程1/20（照 A SettingsSlider），
                // 最小值左键回左栏；就地写数据只刷本行
                if (row != null && row.sliderPick != null
                        && (code == KeyEvent.KEYCODE_DPAD_LEFT
                                || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    int step = Math.max(1, (row.sliderMax - row.sliderMin) / 20);
                    int next = row.sliderVal
                            + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? step : -step);
                    if (next < row.sliderMin) { backToLeft(); return true; }
                    next = Math.min(row.sliderMax, next);
                    if (next != row.sliderVal) {
                        row.sliderVal = next;
                        row.sliderPick.accept(next);
                        if (tag.seekBar != null) tag.seekBar.setProgress(next - row.sliderMin);
                        if (tag.sliderValTv != null) {
                            tag.sliderValTv.setText(next + row.sliderUnit);
                        }
                        markChangedKeepCurrent();
                    }
                    return true;
                }
                // 真开关：左关右开（照 A SwitchLine），已关再左回左栏
                if (row != null && row.switchOn != null && row.click != null
                        && (code == KeyEvent.KEYCODE_DPAD_LEFT
                                || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    boolean want = code == KeyEvent.KEYCODE_DPAD_RIGHT;
                    if (want == row.switchOn) {
                        if (!want) backToLeft();
                        return true;
                    }
                    row.click.run();
                    return true;
                }
                // 真勾选：左取消右勾上（照开关左关右开），已取消再左回左栏；
                // 单选（radio）不走这里，左右不误取消
                if (row != null && row.checkOn != null && !row.radio
                        && row.click != null
                        && (code == KeyEvent.KEYCODE_DPAD_LEFT
                                || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    boolean want = code == KeyEvent.KEYCODE_DPAD_RIGHT;
                    if (want == row.checkOn) {
                        if (!want) backToLeft();
                        return true;
                    }
                    row.click.run();
                    return true;
                }
                // 横向焦点组（接口编辑/删除、主题卡、色池等）：左右组内走，
                // 上下按列数跳行，离开组落相邻行主区
                if (h != null && h.length == 4) {
                    String gid = h[1];
                    int cols = Integer.parseInt(h[2]);
                    int pos = Integer.parseInt(h[3]);
                    if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        if (pos < cols - 1 && i + 1 < rightRows.size()
                                && sameHGroup(rightRows.get(i + 1), gid)) {
                            focusRight(i + 1);
                        }
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                        if (pos > 0) focusRight(i - 1);
                        else backToLeft();
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                        int target = i + cols;
                        if (target < rightRows.size()
                                && sameHGroup(rightRows.get(target), gid)) {
                            focusRight(target);
                        } else {
                            int j = i + 1;
                            while (j < rightRows.size()
                                    && sameHGroup(rightRows.get(j), gid)) j++;
                            if (j < rightRows.size()) focusRight(j);
                        }
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_UP) {
                        int target = i - cols;
                        if (target >= 0 && sameHGroup(rightRows.get(target), gid)) {
                            focusRight(target);
                        } else {
                            int j = i - 1;
                            while (j >= 0 && sameHGroup(rightRows.get(j), gid)) j--;
                            if (j >= 0) focusRight(hGroupStart(j));
                        }
                        return true;
                    }
                }
                // 两列并排（添加接口|自定义站源）：左右互通，下键跳过整排，
                // 上键回左列；左列左键回左栏，右列右键停
                if ("pairH".equals(kind)) {
                    boolean first = i == 0 || !"pairH".equals(tagKind(rightRows.get(i - 1)));
                    if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                        if (first && i + 1 < rightRows.size()) focusRight(i + 1);
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                        if (!first) focusRight(i - 1);
                        else backToLeft();
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                        int next = first ? i + 2 : i + 1;
                        if (next < rightRows.size()) focusRight(next);
                        return true;
                    }
                    if (code == KeyEvent.KEYCODE_DPAD_UP) {
                        int prev = i - (first ? 1 : 2);
                        if (prev >= 0) focusRight(hGroupStart(prev));
                        else rightScroll.scrollTo(0, 0); // 已在首排：上键回最上露全概览卡
                        return true;
                    }
                }
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    if (i > 0) focusRight(hGroupStart(i - 1));
                    else rightScroll.scrollTo(0, 0);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (i < rightRows.size() - 1) focusRight(i + 1);
                    return true;
                }
                // TMDB 内嵌表单横排件（预设/输入框/按钮）：左右在件间走，不直接退左栏；
                // 滑杆左右调值。返回键仍回左栏。
                if ("tmdbSlider".equals(kind)
                        && (code == KeyEvent.KEYCODE_DPAD_LEFT
                                || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    SeekBar bar = (SeekBar) cur;
                    int step = Math.max(1, bar.getMax() / 24);
                    bar.setProgress(bar.getProgress()
                            + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? step : -step));
                    return true;
                }
                if ("tmdbH".equals(kind)
                        && (code == KeyEvent.KEYCODE_DPAD_LEFT
                                || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    // 输入框左右先移光标到头/尾，再按一次才跳到相邻件
                    if (cur instanceof EditText) {
                        EditText et = (EditText) cur;
                        int len = et.getText() == null ? 0 : et.getText().length();
                        if (code == KeyEvent.KEYCODE_DPAD_LEFT
                                && et.getSelectionStart() > 0) {
                            et.setSelection(0);
                            return true;
                        }
                        if (code == KeyEvent.KEYCODE_DPAD_RIGHT
                                && et.getSelectionEnd() < len) {
                            et.setSelection(len);
                            return true;
                        }
                    }
                    int next = i + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : -1);
                    if (next >= 0 && next < rightRows.size()) focusRight(next);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) { backToLeft(); return true; }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) return true;
            }
            if (dir) return true;
            return super.dispatchKeyEvent(event);
        }

        // 日志区：上下瞬时滚动看全栈，右键去按钮行，翻页键整页翻
        if (logScroll != null && cur == logScroll && logScroll.getParent() != null) {
            int step = Ui.dp(this, 160);
            int page = Math.max(step, logScroll.getHeight() * 85 / 100);
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_UP:
                    logScroll.scrollBy(0, -step); return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (!logScroll.canScrollVertically(1) && !formButtons.isEmpty())
                        formButtons.get(0).requestFocus(); // 已到底再下键去按钮
                    else logScroll.scrollBy(0, step);
                    return true;
                case KeyEvent.KEYCODE_PAGE_UP:
                    logScroll.scrollBy(0, -page); return true;
                case KeyEvent.KEYCODE_PAGE_DOWN:
                    logScroll.scrollBy(0, page); return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                    if (!formButtons.isEmpty()) formButtons.get(0).requestFocus();
                    return true;
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    return true;
                default:
                    return super.dispatchKeyEvent(event);
            }
        }

        // 取色器：SV 面板方向键调饱和度/明度（步长0.04照A），确认键下一项；
        // 色相条左右调色相（步长6°），上下在表单件间走
        if (cur instanceof SettingsDetailViews.SvView) {
            SettingsDetailViews.SvView sv = (SettingsDetailViews.SvView) cur;
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    sv.setHsv(sv.hue, sv.sat - 0.04f, sv.value); return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    sv.setHsv(sv.hue, sv.sat + 0.04f, sv.value); return true;
                case KeyEvent.KEYCODE_DPAD_UP:
                    sv.setHsv(sv.hue, sv.sat, sv.value + 0.04f); return true;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    sv.setHsv(sv.hue, sv.sat, sv.value - 0.04f); return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                    int idx = formInputs.indexOf(cur);
                    if (idx >= 0 && idx < formInputs.size() - 1) {
                        formInputs.get(idx + 1).requestFocus();
                    } else if (!formButtons.isEmpty()) formButtons.get(0).requestFocus();
                    return true;
                default:
                    return super.dispatchKeyEvent(event);
            }
        }
        if (cur instanceof SettingsDetailViews.HueView) {
            SettingsDetailViews.HueView hue = (SettingsDetailViews.HueView) cur;
            if (code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                float next = hue.hue
                        + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? 6f : -6f);
                hue.setHue((next % 360f + 360f) % 360f);
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_DOWN
                    || code == KeyEvent.KEYCODE_DPAD_CENTER
                    || code == KeyEvent.KEYCODE_ENTER) {
                int idx = formInputs.indexOf(cur);
                if (idx >= 0 && idx < formInputs.size() - 1) {
                    formInputs.get(idx + 1).requestFocus();
                } else if (!formButtons.isEmpty()) formButtons.get(0).requestFocus();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                int idx = formInputs.indexOf(cur);
                if (idx > 0) formInputs.get(idx - 1).requestFocus();
                else if (idx < 0 && !formInputs.isEmpty())
                    formInputs.get(formInputs.size() - 1).requestFocus();
                return true;
            }
            if (dir) return true;
            return super.dispatchKeyEvent(event);
        }

        // MODE_FORM 焦点丢了（控件被重建删掉/焦点落在隐藏面板上）：
        // 方向键先把焦点找回表单第一件，不吞键卡死。
        if (mode == MODE_FORM && dir
                && !formInputs.contains(cur) && !formButtons.contains(cur)
                && !"choiceV".equals(tagKind(cur))
                && !"choiceSlider".equals(tagKind(cur))
                && cur != logScroll) {
            if (!formInputs.isEmpty()) formInputs.get(0).requestFocus();
            else if (!formButtons.isEmpty()) formButtons.get(0).requestFocus();
            else backToRightList();
            return true;
        }
        // MODE_FORM：输入框上下走、按钮左右走，方向键不逃出面板
        int ii = formInputs.indexOf(cur);
        if (ii >= 0) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                // 表单左右不逃左栏：输入框里只移光标，到头也停在本框；
                // 扫码钮等非输入件左右吞掉
                if (cur instanceof EditText) {
                    EditText et = (EditText) cur;
                    int len = et.getText() == null ? 0 : et.getText().length();
                    int selS = et.getSelectionStart(), selE = et.getSelectionEnd();
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                        if (selS != selE) et.setSelection(Math.max(0, selS));
                        else if (selS > 0) et.setSelection(selS - 1);
                    } else {
                        if (selS != selE) et.setSelection(Math.min(len, selE));
                        else if (selE < len) et.setSelection(selE + 1);
                    }
                }
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (ii < formInputs.size() - 1) formInputs.get(ii + 1).requestFocus();
                else if (!formButtons.isEmpty()) formButtons.get(0).requestFocus();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                if (ii > 0) formInputs.get(ii - 1).requestFocus();
                return true;
            }
            return super.dispatchKeyEvent(event);
        }
        // 选择子界面：上下在选项间走，两端停，左右吞掉不逃出；
        // 勾选行（自选清理）左右改勾选：左取消、右勾上
        if (cur != null && "choiceV".equals(tagKind(cur))) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT
                    || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                RowTag ct = rowTag(cur);
                if (ct != null && ct.row != null && ct.row.checkOn != null
                        && !ct.row.radio && ct.row.click != null) {
                    boolean want = code == KeyEvent.KEYCODE_DPAD_RIGHT;
                    if (want != ct.row.checkOn) ct.row.click.run();
                }
                return true;
            }
            int bi = formButtons.indexOf(cur);
            if (code == KeyEvent.KEYCODE_DPAD_DOWN && bi >= 0
                    && bi < formButtons.size() - 1) formButtons.get(bi + 1).requestFocus();
            else if (code == KeyEvent.KEYCODE_DPAD_UP && bi > 0)
                formButtons.get(bi - 1).requestFocus();
            if (dir) return true;
            return super.dispatchKeyEvent(event);
        }
        // 滑杆界面：左右调值（步长量程 1/20 照 A），下键去保存
        if (cur instanceof SeekBar && "choiceSlider".equals(tagKind(cur))) {
            SeekBar bar = (SeekBar) cur;
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                int step = Math.max(1, bar.getMax() / 20);
                bar.setProgress(bar.getProgress()
                        + (code == KeyEvent.KEYCODE_DPAD_RIGHT ? step : -step));
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_DOWN && !formButtons.isEmpty()) {
                formButtons.get(0).requestFocus();
                return true;
            }
            if (dir) return true;
            return super.dispatchKeyEvent(event);
        }
        int bi = formButtons.indexOf(cur);
        if (bi >= 0) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                if (bi > 0) formButtons.get(bi - 1).requestFocus();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (bi < formButtons.size() - 1) formButtons.get(bi + 1).requestFocus();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_UP) {
                if (bi > 0 && "choiceV".equals(tagKind(formButtons.get(bi - 1))))
                    formButtons.get(bi - 1).requestFocus();
                else if (logScroll != null && logScroll.getParent() != null) logScroll.requestFocus();
                else if (!formInputs.isEmpty()) formInputs.get(formInputs.size() - 1).requestFocus();
                else for (int k = 0; k < transientArea.getChildCount(); k++) {
                    View child = transientArea.getChildAt(k);
                    if (child instanceof SeekBar) { child.requestFocus(); break; }
                }
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_DOWN) return true;
        }
        if (dir) return true;
        return super.dispatchKeyEvent(event);
    }
}

