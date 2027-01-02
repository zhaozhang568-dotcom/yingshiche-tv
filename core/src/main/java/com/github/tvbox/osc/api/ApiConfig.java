package com.github.tvbox.osc.api;

import com.github.tvbox.osc.util.BoundedBody;

import static com.github.tvbox.osc.util.RegexUtils.getPattern;

import android.app.Activity;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Base64;

import com.github.tvbox.osc.player.MediaUriResolver;
import com.github.catvod.crawler.JarLoader;
import com.github.catvod.crawler.JsLoader;
import com.github.catvod.crawler.pyLoader;
import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.python.IPyLoader;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.bean.LiveChannelGroup;
import com.github.tvbox.osc.bean.IJKCode;
import com.github.tvbox.osc.bean.LiveChannelItem;
import com.github.tvbox.osc.bean.LiveSettingGroup;
import com.github.tvbox.osc.bean.LiveSettingItem;
import com.github.tvbox.osc.bean.ParseBean;
import com.github.tvbox.osc.bean.ProxyRule;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.util.AES;
import com.github.tvbox.osc.util.AdBlocker;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.HistoryHelper;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.LocalConfigSources;
import com.github.tvbox.osc.util.M3u8;
import com.github.tvbox.osc.util.MD5;
import com.github.tvbox.osc.util.OkGoHelper;
import com.github.tvbox.osc.util.Proxy;
import com.github.tvbox.osc.util.VideoParseRuler;
import com.github.tvbox.osc.util.WebSniffRules;
import com.github.tvbox.osc.util.live.TxtSubscribe;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.orhanobut.hawk.Hawk;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * @author pj567
 * @date :2020/12/18
 * @description:
 */
public class ApiConfig {
    private static ApiConfig instance;
    private final LinkedHashMap<String, SourceBean> sourceBeanList;
    private SourceBean mHomeSource;
    private ParseBean mDefaultParse;
    private final List<LiveChannelGroup> liveChannelGroupList;
    private final List<ParseBean> parseBeanList;
    private List<String> vipParseFlags;
    private Map<String,String> myHosts;
    private List<IJKCode> ijkCodes;
    private String spider = null;
    private String currentPyKey = "";
    private String currentLivePyKey = "";
    private String currentPlaySourceKey = "";
    private String loadedLiveConfigUrl = "";
    // 刷新真拉新：调用方（首页/直播长按刷新、设置回来）都传 useCache=true，
    // 旧版同接口永远命中本地缓存，刷新等于没刷。本进程已成功加载过同一
    // 接口后再次 loadConfig 即视为刷新：绕过配置缓存真联网拉（失败回旧
    // 缓存），紧随其后的 loadJar 同 spider 也绕过 jar 缓存真下载。首次
    // 加载/切到没加载过的接口仍走缓存保速度。
    private volatile String loadedConfigUrl = "";
    private volatile boolean configRefreshedFromNetwork = false;
    private volatile String loadedJarSpider = "";
    // 启动视频期间预热当前接口配置与主 JAR：主页进来直接消费结果，
    // 不再二次 loadConfig（同接口二次调用会被当刷新真联网拉）。
    private final Object preheatLock = new Object();
    private String preheatApi = "";
    private int preheatState = 0; // 0 无 1 加载中 2 成功 3 失败
    private String preheatError = "";
    private final java.util.List<LoadConfigCallback> preheatWaiters =
            new ArrayList<>();
    private String preheatJarSpider = "";
    private int preheatJarState = 0;
    private String preheatJarError = "";
    private final java.util.List<LoadConfigCallback> preheatJarWaiters =
            new ArrayList<>();


    // 接口切换防堵：新接口先落盘再加载时，待验证目标与上一好接口
    // 一起落盘。加载中强退/重启后仍能认出这次切换，失败自动回滚，
    // 不会重启后反复加载同一条死猫源。成功出站源后才记为好接口。
    private static String cleanApi(String url) {
        return url == null ? "" : url.trim();
    }

    public static synchronized void noteApiSwitch(String from, String to) {
        from = cleanApi(from);
        to = cleanApi(to);
        if (to.isEmpty()) {
            clearPendingApiSwitch();
            return;
        }
        String lastGood = lastGoodApi();
        String oldFrom = pendingApiFrom();
        String oldTo = pendingApiTo();
        if (to.equals(lastGood) || to.equals(oldFrom)) {
            Hawk.put(HawkConfig.API_LAST_GOOD_URL, to);
            clearPendingApiSwitch();
            return;
        }
        // 连续切换保留最初那个好接口，不回滚到半路的坏接口。
        if (!oldFrom.isEmpty() && from.equals(oldTo) && !oldFrom.equals(to)) {
            from = oldFrom;
        } else if (from.isEmpty() || from.equals(to)) {
            from = lastGood;
        }
        Hawk.put(HawkConfig.API_PENDING_FROM, from);
        Hawk.put(HawkConfig.API_PENDING_TO, to);
    }

    /** 接口集合解析到第一条线路时，待验证目标跟着换成实际线路。 */
    public static synchronized void retargetPendingApiSwitch(String from, String to) {
        from = cleanApi(from);
        to = cleanApi(to);
        if (from.isEmpty() || to.isEmpty() || from.equals(to)) return;
        if (from.equals(pendingApiTo())) Hawk.put(HawkConfig.API_PENDING_TO, to);
        if (from.equals(pendingApiFrom())) Hawk.put(HawkConfig.API_PENDING_FROM, to);
        if (from.equals(lastGoodApi())) Hawk.put(HawkConfig.API_LAST_GOOD_URL, to);
    }

    public static synchronized void markApiGood(String url) {
        url = cleanApi(url);
        if (url.isEmpty()) return;
        Hawk.put(HawkConfig.API_LAST_GOOD_URL, url);
        if (url.equals(pendingApiTo())) clearPendingApiSwitch();
    }

    public static synchronized void clearPendingApiSwitch() {
        Hawk.put(HawkConfig.API_PENDING_FROM, "");
        Hawk.put(HawkConfig.API_PENDING_TO, "");
    }

    public static synchronized String pendingApiFrom() {
        String value = Hawk.get(HawkConfig.API_PENDING_FROM, "");
        return cleanApi(value);
    }

    public static synchronized String pendingApiTo() {
        String value = Hawk.get(HawkConfig.API_PENDING_TO, "");
        return cleanApi(value);
    }

    public static synchronized String lastGoodApi() {
        String value = Hawk.get(HawkConfig.API_LAST_GOOD_URL, "");
        return cleanApi(value);
    }

    // Node 猫源同 URL 加载合并：启动预热、首页加载、3 秒自动强刷
    // 共用同一轮启动，不在 lifecycleMutex 后面排队重复下载/启动。
    private static final long NODE_FAILURE_SHORT_CIRCUIT_MS = 30_000L;
    private final Object nodeLoadLock = new Object();
    private String nodeLoadingUrl = "";
    private boolean nodeCachedSuccess = false;
    private final java.util.List<NodeLoadWaiter> nodeLoadWaiters =
            new ArrayList<>();
    private String nodeFailedUrl = "";
    private long nodeFailedAt = 0L;
    private String nodeFailedMessage = "";

    private static final class NodeLoadWaiter {
        final LoadConfigCallback callback;
        boolean successSent;
        NodeLoadWaiter(LoadConfigCallback callback) { this.callback = callback; }
    }

    private java.util.List<NodeLoadWaiter> drainNodeWaiters(String url) {
        synchronized (nodeLoadLock) {
            if (!url.equals(nodeLoadingUrl)) return new ArrayList<>();
            java.util.List<NodeLoadWaiter> waiters =
                    new ArrayList<>(nodeLoadWaiters);
            nodeLoadWaiters.clear();
            nodeLoadingUrl = "";
            nodeCachedSuccess = false;
            return waiters;
        }
    }

    private void notifyNodeSuccess(String url, boolean cached) {
        java.util.List<NodeLoadWaiter> waiters;
        synchronized (nodeLoadLock) {
            if (!url.equals(nodeLoadingUrl)) return;
            if (cached) nodeCachedSuccess = true;
            waiters = new ArrayList<>(nodeLoadWaiters);
            if (!cached) {
                nodeLoadWaiters.clear();
                nodeLoadingUrl = "";
                nodeCachedSuccess = false;
                if (url.equals(nodeFailedUrl)) {
                    nodeFailedUrl = "";
                    nodeFailedAt = 0L;
                    nodeFailedMessage = "";
                }
            }
        }
        boolean current = url.equals(cleanApi(Hawk.get(HawkConfig.API_URL, "")));
        // 只有真启动成功才记好接口；缓存铺站不算，待验证切换保留。
        if (current && !cached) markApiGood(url);
        for (NodeLoadWaiter waiter : waiters) {
            if (waiter.successSent) continue;
            waiter.successSent = true;
            if (current) waiter.callback.success();
            else waiter.callback.error("接口已切换");
        }
    }

    private void notifyNodeError(String url, String message) {
        java.util.List<NodeLoadWaiter> waiters = drainNodeWaiters(url);
        boolean current = url.equals(cleanApi(Hawk.get(HawkConfig.API_URL, "")));
        if (current && !"接口已切换".equals(message)) {
            synchronized (nodeLoadLock) {
                nodeFailedUrl = url;
                nodeFailedAt = System.currentTimeMillis();
                nodeFailedMessage = message == null ? "Node 接口加载失败" : message;
            }
        }
        for (NodeLoadWaiter waiter : waiters) {
            if (waiter.successSent) {
                // 已先铺上次站点：后台启动失败只提示，不再把首页打回失败。
                waiter.callback.notice("Node 启动失败，已保留上次站点，可点状态切接口");
            } else {
                waiter.callback.error(current ? message : "接口已切换");
            }
        }
    }

    private void notifyNodeNotice(String url, String message) {
        java.util.List<NodeLoadWaiter> waiters;
        synchronized (nodeLoadLock) {
            if (!url.equals(nodeLoadingUrl)) return;
            waiters = new ArrayList<>(nodeLoadWaiters);
        }
        if (!url.equals(cleanApi(Hawk.get(HawkConfig.API_URL, "")))) return;
        for (NodeLoadWaiter waiter : waiters) waiter.callback.notice(message);
    }

    /** 切到别的接口时作废旧 Node 加载，旧结果不许覆盖新接口站源。 */
    private void cancelNodeLoadForSwitch(String nextApi) {
        String oldUrl;
        java.util.List<NodeLoadWaiter> waiters;
        synchronized (nodeLoadLock) {
            oldUrl = nodeLoadingUrl;
            if (oldUrl.isEmpty() || oldUrl.equals(nextApi)) return;
            waiters = new ArrayList<>(nodeLoadWaiters);
            nodeLoadWaiters.clear();
            nodeLoadingUrl = "";
            nodeCachedSuccess = false;
        }
        invalidateNodeBridge(oldUrl);
        for (NodeLoadWaiter waiter : waiters) {
            if (!waiter.successSent) waiter.callback.error("接口已切换");
        }
    }

    public static void invalidateNode(String url) {
        invalidateNodeBridge(url);
    }

    private static void invalidateNodeBridge(String url) {
        if (url == null || url.isEmpty()) return;
        try {
            Class<?> bridge = Class.forName(
                    "com.github.tvbox.osc.mobile.node.YscNodeBridge");
            bridge.getMethod("invalidate", String.class).invoke(null, url);
        } catch (Throwable ignored) {}
    }

    /** 启动页低优先级线程调用：预热当前接口配置，成功后顺带预热主 JAR。 */
    public void preheatCurrentConfig() {
        String apiUrl = Hawk.get(HawkConfig.API_URL, "");
        if (apiUrl == null || apiUrl.isEmpty()) return;
        synchronized (preheatLock) {
            if (apiUrl.equals(preheatApi) && preheatState != 0) return;
            if (apiUrl.equals(loadedConfigUrl)) {
                preheatApi = apiUrl;
                preheatState = 2;
                return;
            }
            preheatApi = apiUrl;
            preheatState = 1;
            preheatError = "";
            preheatWaiters.clear();
        }
        loadConfig(true, new LoadConfigCallback() {
            @Override public void success() {
                java.util.List<LoadConfigCallback> waiters;
                synchronized (preheatLock) {
                    if (!apiUrl.equals(preheatApi)) return;
                    preheatState = 2;
                    waiters = new ArrayList<>(preheatWaiters);
                    preheatWaiters.clear();
                }
                // 先预热 JAR 再通知主页：主页消费配置后消费 JAR 时
                // 多半已在飞/完成，不重复下载加载。
                preheatJar(getSpider());
                for (LoadConfigCallback w : waiters) w.success();
            }
            @Override public void error(String msg) {
                java.util.List<LoadConfigCallback> waiters;
                synchronized (preheatLock) {
                    if (!apiUrl.equals(preheatApi)) return;
                    preheatState = 3;
                    preheatError = msg == null ? "" : msg;
                    waiters = new ArrayList<>(preheatWaiters);
                    preheatWaiters.clear();
                }
                for (LoadConfigCallback w : waiters) w.error(preheatError);
            }
            @Override public void notice(String msg) {}
        }, null);
    }

    private void preheatJar(String spider) {
        if (spider == null || spider.isEmpty()) return;
        synchronized (preheatLock) {
            if (spider.equals(preheatJarSpider) && preheatJarState != 0) return;
            if (spider.equals(loadedJarSpider)) {
                preheatJarSpider = spider;
                preheatJarState = 2;
                return;
            }
            preheatJarSpider = spider;
            preheatJarState = 1;
            preheatJarError = "";
            preheatJarWaiters.clear();
        }
        loadJar(true, spider, new LoadConfigCallback() {
            @Override public void success() {
                java.util.List<LoadConfigCallback> waiters;
                synchronized (preheatLock) {
                    if (!spider.equals(preheatJarSpider)) return;
                    preheatJarState = 2;
                    waiters = new ArrayList<>(preheatJarWaiters);
                    preheatJarWaiters.clear();
                }
                for (LoadConfigCallback w : waiters) w.success();
            }
            @Override public void error(String msg) {
                java.util.List<LoadConfigCallback> waiters;
                synchronized (preheatLock) {
                    if (!spider.equals(preheatJarSpider)) return;
                    preheatJarState = 3;
                    preheatJarError = msg == null ? "" : msg;
                    waiters = new ArrayList<>(preheatJarWaiters);
                    preheatJarWaiters.clear();
                }
                for (LoadConfigCallback w : waiters) w.error(preheatJarError);
            }
            @Override public void notice(String msg) {}
        });
    }

    /** 主页消费预热配置：同接口预热在飞/已完成返回 true，回调必达一次。 */
    public boolean consumePreheat(String apiUrl, LoadConfigCallback callback) {
        int state;
        String error;
        synchronized (preheatLock) {
            if (apiUrl == null || preheatState == 0) return false;
            if (!apiUrl.equals(preheatApi)) {
                // 已切到别的接口：旧预热作废，切回时不许吃旧失败结果。
                preheatApi = "";
                preheatState = 0;
                preheatWaiters.clear();
                return false;
            }
            state = preheatState;
            error = preheatError;
            if (state == 1) {
                preheatWaiters.add(callback);
                return true;
            }
            preheatState = 0;
            preheatApi = "";
        }
        if (state == 2) callback.success();
        else callback.error(error);
        return true;
    }

    /** 主页消费预热 JAR：同 spider 预热在飞/已完成返回 true。 */
    public boolean consumePreheatJar(String spider, LoadConfigCallback callback) {
        if (spider == null || spider.isEmpty()) return false;
        int state;
        String error;
        synchronized (preheatLock) {
            if (preheatJarState == 0) return false;
            if (!spider.equals(preheatJarSpider)) {
                preheatJarSpider = "";
                preheatJarState = 0;
                preheatJarWaiters.clear();
                return false;
            }
            state = preheatJarState;
            error = preheatJarError;
            if (state == 1) {
                preheatJarWaiters.add(callback);
                return true;
            }
            preheatJarState = 0;
            preheatJarSpider = "";
        }
        if (state == 2) callback.success();
        else callback.error(error);
        return true;
    }

    /** 真刷新/切接口时作废预热结果，避免迟到回调串到新一轮。 */
    public void clearPreheat() {
        synchronized (preheatLock) {
            preheatApi = "";
            preheatState = 0;
            preheatWaiters.clear();
            preheatJarSpider = "";
            preheatJarState = 0;
            preheatJarWaiters.clear();
        }
    }
    public String wallpaper = "";
    public String logo = "";
    private String danmaku = "";

    private final SourceBean emptyHome = new SourceBean();

    private JarLoader jarLoader;
    private synchronized JarLoader jarLoader() {
        com.github.tvbox.osc.security.ExecutionGuard.require("java");
        if (jarLoader == null) jarLoader = new JarLoader();
        return jarLoader;
    }
    private JsLoader jsLoader;
    private synchronized JsLoader jsLoader() {
        com.github.tvbox.osc.security.ExecutionGuard.require("quickjs");
        if (jsLoader == null) jsLoader = new JsLoader();
        return jsLoader;
    }
    private IPyLoader pyLoader;
    private synchronized IPyLoader pyLoader() {
        com.github.tvbox.osc.security.ExecutionGuard.require("python");
        if (pyLoader == null) pyLoader = new pyLoader();
        return pyLoader;
    }
    private final Gson gson;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // 单线程保顺序，队列封顶：快速切接口攒的旧任务丢最旧，不无限排队
    private final ExecutorService configLoadExecutor = boundedSingle("config-load");
    private final ExecutorService jarLoadExecutor = boundedSingle("jar-load");
    private final ExecutorService danmuSearchExecutor = boundedSingle("danmu-search");

    private static ExecutorService boundedSingle(String name) {
        return new java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
                java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(8), r -> {
                    Thread thread = new Thread(r, name);
                    thread.setDaemon(true);
                    return thread;
                }, new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
    }
    private final Set<String> warmedSearchSpiderKeys = new HashSet<>();
    // 切换接口迟钝根因之一：旧接口的配置拉取/jar 下载占着单线程队列，
    // 新接口只能排队等它超时。代次号 + 可取消 Call：新切换直接取消旧请求，
    // 旧回调回来也按代次丢弃，绝不覆盖新接口。
    private final AtomicInteger configGeneration = new AtomicInteger();
    private final AtomicInteger jarGeneration = new AtomicInteger();
    private final AtomicReference<okhttp3.Call> configCall = new AtomicReference<>();
    private final AtomicReference<okhttp3.Call> liveConfigCall = new AtomicReference<>();
    private final AtomicReference<okhttp3.Call> jarCall = new AtomicReference<>();
    private final Object configParseLock = new Object();

    private static void cancelCall(AtomicReference<okhttp3.Call> ref) {
        okhttp3.Call call = ref.getAndSet(null);
        if (call != null) {
            try { call.cancel(); } catch (Throwable ignored) {}
        }
    }

    private final String userAgent = "okhttp/3.15";

    private ApiConfig() {
        clearLoader();
        sourceBeanList = new LinkedHashMap<>();
        liveChannelGroupList = new ArrayList<>();
        parseBeanList = new ArrayList<>();
        searchSourceBeanList = new ArrayList<>();
        gson = new Gson();
        Hawk.put(HawkConfig.LIVE_GROUP_LIST,new JsonArray());
        loadDefaultConfig();
    }

    public static ApiConfig get() {
        if (instance == null) {
            synchronized (ApiConfig.class) {
                if (instance == null) {
                    instance = new ApiConfig();
                }
            }
        }
        return instance;
    }

    public static String FindResult(String json, String configKey) {
        String content = json;
        try {
            if (AES.isJson(content)) return content;
            Pattern pattern = getPattern("[A-Za-z0-9]{8}\\*\\*");
            Matcher matcher = pattern.matcher(content);
            if(matcher.find()){
                content=content.substring(content.indexOf(matcher.group()) + 10);
                content = new String(Base64.decode(content, Base64.DEFAULT));
            }
            content = content.trim();
            if (content.startsWith("2423")) {
                content = content.replaceAll("\\s+", "");
                String data = content.substring(content.indexOf("2324") + 4, content.length() - 26);
                content = new String(AES.toBytes(content)).toLowerCase();
                String key = AES.rightPadding(content.substring(content.indexOf("$#") + 2, content.indexOf("#$")), "0", 16);
                String iv = AES.rightPadding(content.substring(content.length() - 13), "0", 16);
                json = AES.CBC(data, key, iv);
            }else if (configKey !=null && !AES.isJson(content)) {
                json = AES.ECB(content, configKey);
            }
            else{
                json = content;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return json;
    }

    private static byte[] getImgJar(String body){
        Pattern pattern = getPattern("[A-Za-z0-9]{8}\\*\\*");
        Matcher matcher = pattern.matcher(body);
        if(matcher.find()){
            body = body.substring(body.indexOf(matcher.group()) + 10);
            return Base64.decode(body, Base64.DEFAULT);
        }
        return "".getBytes();
    }

    private String TempKey = null;
    private String configUrl(String apiUrl){
        TempKey = null;
        String configUrl = "", pk = ";pk;";
        apiUrl=apiUrl.replace("file://", "clan://localhost/");
        if (apiUrl.contains(pk)) {
            String[] a = apiUrl.split(pk);
            TempKey = a[1];
            if (apiUrl.startsWith("clan")){
                configUrl = clanToAddress(a[0]);
            }else if (apiUrl.startsWith("http")){
                configUrl = a[0];
            }else {
                configUrl = "http://" + a[0];
            }
        } else if (apiUrl.startsWith("clan")) {
            configUrl = clanToAddress(apiUrl);
        } else if (!apiUrl.startsWith("http")) {
            configUrl = "http://" + apiUrl;
        } else {
            configUrl = apiUrl;
        }
        return configUrl;
    }
    public void loadConfig(boolean useCache, LoadConfigCallback callback, Activity activity) {
        final int gen = configGeneration.incrementAndGet();
        // 新切换取消旧接口还在飞的配置拉取和 jar 下载，不排队等它超时。
        cancelCall(configCall);
        cancelCall(jarCall);
        String apiUrl = cleanApi(Hawk.get(HawkConfig.API_URL, ""));
        if (apiUrl.isEmpty()) {
            cancelNodeLoadForSwitch("");
            callback.error("-1");
            return;
        }
        // 切走就作废旧 Node；同 URL 强刷只加入同一轮，不重复排队。
        cancelNodeLoadForSwitch(apiUrl);
        if (isNodeConfigUrl(apiUrl)) {
            final Activity act = activity;
            boolean explicitRetry = !useCache;
            boolean cachedAlready = false;
            synchronized (nodeLoadLock) {
                if (apiUrl.equals(nodeLoadingUrl)) {
                    NodeLoadWaiter waiter = new NodeLoadWaiter(callback);
                    nodeLoadWaiters.add(waiter);
                    cachedAlready = nodeCachedSuccess;
                    if (cachedAlready) waiter.successSent = true;
                } else if (!explicitRetry && apiUrl.equals(nodeFailedUrl)
                        && System.currentTimeMillis() - nodeFailedAt
                                < NODE_FAILURE_SHORT_CIRCUIT_MS) {
                    // 刚失败的死猫源短路：预热/首页/自动强刷不再各等一轮，
                    // 直接失败走回滚；手动强刷 useCache=false 仍可重试。
                    callback.error(nodeFailedMessage);
                    return;
                } else {
                    nodeLoadingUrl = apiUrl;
                    nodeCachedSuccess = false;
                    nodeLoadWaiters.clear();
                    nodeLoadWaiters.add(new NodeLoadWaiter(callback));
                }
            }
            if (cachedAlready) {
                callback.success();
                return;
            }
            // 首启要下载源文件并启动 Node 服务，先把提示接出来，
            // 不然首页空白/只显验证中，看着像拉取不到卡死了。
            callback.notice("正在启动 Node.js...（点状态可切接口）");
            synchronized (nodeLoadLock) {
                if (!apiUrl.equals(nodeLoadingUrl)) return;
                // 已有同 URL 加载在飞时上面的 waiter 已加入，不再开线程。
                // 用线程名标记是否本调用负责启动：waiter 数大于 1 且
                // 不是首个加入者时直接返回。首个加入者负责启动。
                if (nodeLoadWaiters.size() > 1
                        && nodeLoadWaiters.get(0).callback != callback) return;
            }
            new Thread(() -> {
                java.util.concurrent.atomic.AtomicBoolean done =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                try {
                    android.content.Context ctx = act != null ? act
                            : com.github.tvbox.osc.base.App.getInstance();
                    Class<?> bridge = Class.forName(
                            "com.github.tvbox.osc.mobile.node.YscNodeBridge");
                    // 先铺上次成功 /config 站点，首页不空白；后台继续
                    // 真启动，失败也保留缓存站点并给切接口入口。
                    try {
                        Object cached = bridge.getMethod("applyCachedBlocking",
                                android.content.Context.class, String.class)
                                .invoke(null, ctx, apiUrl);
                        int count = cached instanceof Number
                                ? ((Number) cached).intValue() : 0;
                        if (count > 0) {
                            notifyNodeNotice(apiUrl,
                                    "已载入上次站点，正在启动 Node.js...（点状态可切接口）");
                            notifyNodeSuccess(apiUrl, true);
                        }
                    } catch (Throwable ignored) {}
                    if (!apiUrl.equals(cleanApi(Hawk.get(HawkConfig.API_URL, "")))) {
                        done.set(true);
                        notifyNodeError(apiUrl, "接口已切换");
                        return;
                    }
                    // 轮询引擎状态步骤（下载进度/已等待时长）转发 notice，
                    // 首页状态行实时更新；切接口后旧任务不再发。
                    final java.lang.reflect.Method stepMethod =
                            bridge.getMethod("currentStep");
                    Thread poller = new Thread(() -> {
                        String last = "";
                        while (!done.get()) {
                            try { Thread.sleep(500); }
                            catch (InterruptedException e) { return; }
                            if (done.get()
                                    || !apiUrl.equals(cleanApi(
                                            Hawk.get(HawkConfig.API_URL, "")))) return;
                            try {
                                Object value = stepMethod.invoke(null);
                                String step = value == null ? "" : value.toString();
                                if (!step.isEmpty() && !step.equals(last)) {
                                    last = step;
                                    notifyNodeNotice(apiUrl, step);
                                }
                            } catch (Throwable ignored) {}
                        }
                    }, "ysc-node-step");
                    poller.setDaemon(true);
                    poller.start();
                    bridge.getMethod("loadBlocking", android.content.Context.class,
                            String.class).invoke(null, ctx, apiUrl);
                    done.set(true);
                    if (!apiUrl.equals(cleanApi(Hawk.get(HawkConfig.API_URL, "")))) {
                        notifyNodeError(apiUrl, "接口已切换");
                    } else {
                        loadedConfigUrl = apiUrl;
                        notifyNodeSuccess(apiUrl, false);
                    }
                } catch (Throwable th) {
                    done.set(true);
                    Throwable cause = th.getCause() != null ? th.getCause() : th;
                    String msg = cause.getMessage();
                    notifyNodeError(apiUrl, "Node 接口加载失败："
                            + (msg == null ? cause.getClass().getSimpleName() : msg));
                }
            }, "ysc-node-load").start();
            return;
        }
        // The script catalog is regenerated at the same URL whenever custom sources change.
        final boolean allowCachedConfig = !LocalConfigSources.SCRIPT_CATALOG_URL.equals(apiUrl)
                && !LocalConfigSources.isManaged(App.getInstance(), apiUrl);
        File cache = new File(App.getInstance().getFilesDir().getAbsolutePath() + "/" + MD5.encode(apiUrl));
        final boolean refreshLoaded = useCache && allowCachedConfig
                && apiUrl.equals(loadedConfigUrl);
        if (useCache && allowCachedConfig && !refreshLoaded && cache.exists()) {
            try {
                String json = readConfigFile(cache);
                synchronized (configParseLock) {
                    if (gen != configGeneration.get()) {
                        callback.error("接口已切换");
                        return;
                    }
                    if (switchApiCollectionIfNeeded(apiUrl, json)) {
                        loadConfig(false, callback, activity);
                        return;
                    }
                    clearApiLinesIfUnmatched(apiUrl);
                    parseJson(apiUrl, json);
                }
                loadedConfigUrl = apiUrl;
                configRefreshedFromNetwork = false;
                callback.success();
                return;
            } catch (Throwable th) {
                th.printStackTrace();
            }
        }
        String configUrl=configUrl(apiUrl);

        final String configKey = TempKey;

        fetchConfigAsync(apiUrl, configUrl, configKey, configCall, new ConfigFetchCallback() {
            @Override
            public void success(String json) {
                if (gen != configGeneration.get()
                        || !apiUrl.equals(Hawk.get(HawkConfig.API_URL, ""))) {
                    callback.error("接口已切换");
                    return;
                }
                try {
                    synchronized (configParseLock) {
                        if (gen != configGeneration.get()) {
                            callback.error("接口已切换");
                            return;
                        }
                        if (switchApiCollectionIfNeeded(apiUrl, json)) {
                            FileUtils.saveCache(cache,json);
                            loadConfig(false, callback, activity);
                            return;
                        }
                        clearApiLinesIfUnmatched(apiUrl);
                        parseJson(apiUrl, json);
                    }
                    FileUtils.saveCache(cache,json);
                    loadedConfigUrl = apiUrl;
                    configRefreshedFromNetwork = true;
                    callback.success();
                } catch (Throwable th) {
                    th.printStackTrace();
                    callback.error("配置解析失败");
                }
            }

            @Override
            public void error(String error) {
                if (gen != configGeneration.get()
                        || !apiUrl.equals(Hawk.get(HawkConfig.API_URL, ""))) {
                    callback.error("接口已切换");
                    return;
                }
                if (allowCachedConfig && cache.exists()) {
                    try {
                        String json = readConfigFile(cache);
                        synchronized (configParseLock) {
                            if (gen != configGeneration.get()) {
                                callback.error("接口已切换");
                                return;
                            }
                            if (switchApiCollectionIfNeeded(apiUrl, json)) {
                                loadConfig(false, callback, activity);
                                return;
                            }
                            clearApiLinesIfUnmatched(apiUrl);
                            parseJson(apiUrl, json);
                        }
                        loadedConfigUrl = apiUrl;
                        configRefreshedFromNetwork = false;
                        callback.success();
                        return;
                    } catch (Throwable th) {
                        th.printStackTrace();
                    }
                }
                callback.error("拉取配置失败\n" + error);
            }
        });
    }

    private final Set<String> prefetchingConfigs =
            java.util.Collections.synchronizedSet(new HashSet<>());

    /**
     * 预取其他接口的配置进缓存：切换接口时 loadConfig(useCache) 直接命中
     * 本地缓存，不再等一次配置网络往返。只补缺失缓存、只走 http、
     * 异步 enqueue 不占 configLoadExecutor 单线程队列，失败静默。
     */
    private static final java.util.regex.Pattern URL_AUTH_PATTERN =
            java.util.regex.Pattern.compile("^(https?)://([^/@]+)@",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    /** 带账号地址（user:pass@host）拉取必须带 Authorization，OkHttp 不会自动带。 */
    private static okhttp3.Request.Builder authRequest(String url) {
        okhttp3.Request.Builder b = new okhttp3.Request.Builder();
        if (url == null) return b;
        java.util.regex.Matcher m = URL_AUTH_PATTERN.matcher(url.trim());
        if (m.find()) {
            try {
                String credentials = java.net.URLDecoder.decode(m.group(2), "UTF-8");
                b.header("Authorization", "Basic " + Base64.encodeToString(
                        credentials.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        Base64.NO_WRAP));
            } catch (Throwable ignored) {}
            return b.url(m.replaceFirst("$1://"));
        }
        return b.url(url);
    }

    public void prefetchConfig(String url) {
        if (url == null) return;
        final String apiUrl = url.trim();
        if (!apiUrl.startsWith("http://") && !apiUrl.startsWith("https://")) return;
        if (apiUrl.contains(";")) return;
        if (LocalConfigSources.isManaged(App.getInstance(), apiUrl)) return;
        final File cache = new File(App.getInstance().getFilesDir().getAbsolutePath()
                + "/" + MD5.encode(apiUrl));
        if (cache.exists() && cache.length() > 0) return;
        if (!prefetchingConfigs.add(apiUrl)) return;
        try {
            okhttp3.OkHttpClient client = OkGoHelper.getDefaultClient();
            if (client == null) client = com.github.catvod.net.OkHttp.client();
            okhttp3.Request request = authRequest(apiUrl).build();
            client.newCall(request).enqueue(new okhttp3.Callback() {
                @Override public void onFailure(okhttp3.Call call, java.io.IOException e) {
                    prefetchingConfigs.remove(apiUrl);
                }
                @Override public void onResponse(okhttp3.Call call, okhttp3.Response response) {
                    try {
                        if (response.isSuccessful() && response.body() != null) {
                            String body = BoundedBody.string(response.body());
                            String result = fixContentPath(apiUrl, FindResult(body, null));
                            // 强校验再落缓存：旧版只验含 "{"，错误页/半截 JSON
                            // 也写进缓存，切换时命中坏缓存反而更慢/失败。
                            // 必须是可解析 JSON 对象，且带非空 sites（普通接口）
                            // 或非空 urls（接口集合），与 parseJson 的要求一致。
                            if (isUsableConfigJson(result)) {
                                FileUtils.saveCache(cache, result);
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        try { response.close(); } catch (Throwable ignored) {}
                        prefetchingConfigs.remove(apiUrl);
                    }
                }
            });
        } catch (Throwable th) {
            prefetchingConfigs.remove(apiUrl);
        }
    }

    /** 预取/缓存配置可用性校验：严格 JSON 对象 + 非空 sites 或 urls。 */
    private boolean isUsableConfigJson(String json) {
        if (json == null) return false;
        String t = json.trim();
        if (t.length() < 2 || t.length() > 8 * 1024 * 1024
                || t.charAt(0) != '{' || t.charAt(t.length() - 1) != '}') return false;
        try {
            JsonObject obj = gson.fromJson(t, JsonObject.class);
            if (obj == null) return false;
            if (obj.has("sites") && obj.get("sites").isJsonArray()
                    && obj.getAsJsonArray("sites").size() > 0) return true;
            return obj.has("urls") && obj.get("urls").isJsonArray()
                    && obj.getAsJsonArray("urls").size() > 0;
        } catch (Throwable e) {
            return false;
        }
    }

    public void loadLiveConfig(boolean useCache, LoadConfigCallback callback) {
        loadLiveConfig(useCache, null, callback);
    }

    /**
     * ua：手动直播源条目填的 UA。顶层地址本身就是手动源时正式加载
     * 必须带上（探测保存带 UA 能过、正式加载不带被源站 403 即此）；
     * 首拉与绕行拉取都带。useCache=false（刷新接口）真联网拉，
     * 拉取/解析失败回旧缓存，不把已有频道刷没。
     */
    public void loadLiveConfig(boolean useCache, String ua, LoadConfigCallback callback) {
        String apiUrl = Hawk.get(HawkConfig.LIVE_API_URL, "");
        if (apiUrl.isEmpty()) {
            apiUrl = Hawk.get(HawkConfig.API_URL, "");
        }
        if (apiUrl.isEmpty()) {
            callback.error("-1");
            return;
        }
        // Node 接口的直播由 Node 配置合并，直播单独加载不拦截
        final String liveApiUrl = apiUrl;
        final boolean managedLocal = com.github.tvbox.osc.util.LocalConfigSources.isManaged(App.getInstance(), liveApiUrl);
        String liveApiConfigUrl = configUrl(liveApiUrl);
        final String liveConfigKey = TempKey;
        File live_cache = new File(App.getInstance().getFilesDir().getAbsolutePath() + "/" + MD5.encode(liveApiUrl));
        LOG.i("echo-load live config "+liveApiUrl);
        if (useCache && !managedLocal && live_cache.exists()) {
            try {
                parseLiveConfigContent(liveApiUrl, live_cache);
                if (hasLiveConfigResult()) {
                    loadedLiveConfigUrl = liveApiUrl;
                    callback.success();
                    return;
                }
            } catch (Throwable th) {
                th.printStackTrace();
            }
        }
        cancelCall(liveConfigCall);
        fetchConfigAsync(liveApiUrl, liveApiConfigUrl, liveConfigKey, liveConfigCall, 8_000, ua, new ConfigFetchCallback() {
            @Override
            public void success(String json) {
                try {
                    parseLiveConfigContent(liveApiUrl, json);
                    if (hasLiveConfigResult()) {
                        loadedLiveConfigUrl = liveApiUrl;
                        FileUtils.saveCache(live_cache, json);
                        callback.success();
                        return;
                    }
                } catch (Throwable th) {
                    th.printStackTrace();
                }
                // 联网拉到了但解析不出频道（错误页/坏配置）：回旧缓存，
                // 刷新失败不许把已有频道刷没，缓存文件也不覆盖。
                if (fallbackLiveCache(liveApiUrl, live_cache, managedLocal)) {
                    callback.success();
                    return;
                }
                callback.error("直播配置解析失败");
            }

            @Override
            public void error(String error) {
                // 默认客户端带当前点播接口的代理规则/自定义 DNS（hosts、DoH），
                // bit.ly 短链跳 raw.githubusercontent 这类地址会被路由到死路
                // （SocketException），原版没加载同一接口时不走这条路。
                // 探测保存时已绕开重试能存，加载这里必须同一招，否则存了也加载失败。
                String body = fetchLiveBypass(liveApiConfigUrl, ua);
                if (body != null) {
                    try {
                        parseLiveConfigContent(liveApiUrl, body);
                        if (hasLiveConfigResult()) {
                            loadedLiveConfigUrl = liveApiUrl;
                            FileUtils.saveCache(live_cache, body);
                            callback.success();
                            return;
                        }
                    } catch (Throwable th) {
                        th.printStackTrace();
                    }
                }
                if (fallbackLiveCache(liveApiUrl, live_cache, managedLocal)) {
                    callback.success();
                    return;
                }
                callback.error("直播配置拉取失败\n" + error);
            }
        });
    }

    /** 联网失败/解析失败回旧直播配置缓存：解析出分组才算回退成功。 */
    private boolean fallbackLiveCache(String liveApiUrl, File liveCache,
                                      boolean managedLocal) {
        if (managedLocal || !liveCache.exists()) return false;
        try {
            parseLiveConfigContent(liveApiUrl, liveCache);
            if (hasLiveConfigResult()) {
                loadedLiveConfigUrl = liveApiUrl;
                return true;
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
        return false;
    }

    /** 直播订阅多路拉取（默认/系统 DNS/DoH/镜像），见 OkGoHelper.fetchLiveText。 */
    private String fetchLiveBypass(String url, String ua) {
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return null;
        try {
            return OkGoHelper.fetchLiveText(url, ua);
        } catch (Throwable th) {
            return null;
        }
    }

    private boolean hasLiveConfigResult() {
        return liveChannelGroupList != null && !liveChannelGroupList.isEmpty();
    }

    public boolean shouldReloadLiveConfig() {
        String apiUrl = Hawk.get(HawkConfig.LIVE_API_URL, "");
        if (apiUrl.isEmpty()) apiUrl = Hawk.get(HawkConfig.API_URL, "");
        return liveChannelGroupList == null || liveChannelGroupList.isEmpty() || !apiUrl.equals(loadedLiveConfigUrl);
    }

    public static String getLiveGroupIndexKey() {
        String liveApiUrl = Hawk.get(HawkConfig.LIVE_API_URL, "");
        if (liveApiUrl == null || liveApiUrl.length() == 0) {
            return HawkConfig.LIVE_GROUP_INDEX;
        }
        return HawkConfig.LIVE_GROUP_INDEX + "_" + liveApiUrl;
    }

    public static int getLiveGroupIndex() {
        return Hawk.get(getLiveGroupIndexKey(), 0);
    }

    public static void setLiveGroupIndex(int index) {
        Hawk.put(getLiveGroupIndexKey(), index);
    }

    private static final int LOAD_JAR_MAX_RETRY = 1;

    public void loadJar(boolean useCache, String spider, LoadConfigCallback callback) {
        int gen = jarGeneration.incrementAndGet();
        cancelCall(jarCall);
        // 配置刚真联网刷新、spider 又与已加载的相同：jar 也真下载新包，
        // 不许拿 md5 相同/本地缓存糊弄刷新（服务端换包没改 md5 时旧版
        // 永远吃旧 jar）。下载失败仍回本地缓存，见下方 complete 回退。
        final boolean forceRefresh = configRefreshedFromNetwork
                && spider != null && spider.equals(loadedJarSpider);
        configRefreshedFromNetwork = false;
        final String spiderKey = spider == null ? "" : spider;
        LoadConfigCallback tracking = new LoadConfigCallback() {
            @Override public void success() {
                loadedJarSpider = spiderKey;
                callback.success();
            }
            @Override public void error(String msg) { callback.error(msg); }
            @Override public void notice(String msg) { callback.notice(msg); }
        };
        loadJar(useCache && !forceRefresh, spider, tracking, 0, gen, forceRefresh);
    }

    private interface JarLoadCallback {
        void complete(boolean success);
    }

    private interface JarDownloadCallback {
        void complete(File file, String error);
    }

    private interface ConfigFetchCallback {
        void success(String body);

        void error(String error);
    }

    private void fetchConfigAsync(final String apiUrl, final String requestUrl, final String configKey,
                                  final AtomicReference<okhttp3.Call> callRef,
                                  final ConfigFetchCallback callback) {
        fetchConfigAsync(apiUrl, requestUrl, configKey, callRef, 0, callback);
    }

    private void fetchConfigAsync(final String apiUrl, final String requestUrl, final String configKey,
                                  final AtomicReference<okhttp3.Call> callRef,
                                  final long callTimeoutMs,
                                  final ConfigFetchCallback callback) {
        fetchConfigAsync(apiUrl, requestUrl, configKey, callRef, callTimeoutMs, null, callback);
    }

    private void fetchConfigAsync(final String apiUrl, final String requestUrl, final String configKey,
                                  final AtomicReference<okhttp3.Call> callRef,
                                  final long callTimeoutMs, final String ua,
                                  final ConfigFetchCallback callback) {
        configLoadExecutor.execute(new Runnable() {
            @Override
            public void run() {
                String result = "";
                String error = "";
                okhttp3.Response response = null;
                okhttp3.Call call = null;
                try {
                    okhttp3.Request.Builder requestBuilder = authRequest(requestUrl)
                            .header("Cache-Control", "no-cache")
                            .header("Pragma", "no-cache");
                    // 手动直播源 UA：顶层正式拉取与探测保存同口径带上，
                    // 不带时按 UA 拦的源站探测能过、正式加载 403。
                    if (ua != null && !ua.trim().isEmpty()) {
                        requestBuilder.header("User-Agent", ua.trim());
                    }
                    okhttp3.Request request = requestBuilder.build();
                    okhttp3.OkHttpClient client = OkGoHelper.getDefaultClient();
                    if (client == null) client = com.github.catvod.net.OkHttp.client();
                    // 直播配置首拉封顶 8 秒：默认客户端 20 秒超时且无总上限，
                    // 死路由时首次进直播先干等几十秒才轮到绕行拉取。
                    if (callTimeoutMs > 0) {
                        client = client.newBuilder()
                                .callTimeout(callTimeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                                .build();
                    }
                    call = client.newCall(request);
                    okhttp3.Call old = callRef.getAndSet(call);
                    if (old != null && old != call) {
                        try { old.cancel(); } catch (Throwable ignored) {}
                    }
                    response = call.execute();
                    if (!response.isSuccessful()) {
                        error = "HTTP " + response.code();
                        if (com.github.tvbox.osc.util.LocalConfigSources.isManaged(App.getInstance(), apiUrl)) {
                            error = "本地配置读取失败，请检查原文件和读取授权（" + error + "）";
                        }
                    } else if (response.body() == null) {
                        error = "empty body";
                    } else {
                        result = FindResult(BoundedBody.string(response.body()), configKey);
                        if (apiUrl.startsWith("clan")) {
                            result = clanContentFix(clanToAddress(apiUrl), result);
                        }
                        result = fixContentPath(apiUrl, result);
                    }
                } catch (Throwable th) {
                    error = th.getMessage();
                    if (TextUtils.isEmpty(error)) error = th.toString();
                } finally {
                    if (response != null) closeQuietly(response.body());
                    if (call != null) callRef.compareAndSet(call, null);
                }
                // 回调就在拉取线程执行：parseJson 大 JSON 解析不许回主线程冻 UI
                // （旧版 post 回主线程解析，切换接口画面卡住就是它）。
                // 各调用方回调里都自己 post 回主线程刷 UI。
                if (TextUtils.isEmpty(error)) {
                    callback.success(result);
                } else {
                    callback.error(error);
                }
            }
        });
    }

    private void loadJarAsync(File file, JarLoadCallback callback) {
        jarLoadExecutor.execute(new Runnable() {
            @Override
            public void run() {
                boolean success = false;
                try {
                    success = file != null && file.exists() && jarLoader().load(file.getAbsolutePath());
                } catch (Throwable th) {
                    LOG.e("echo---jar Loader threw exception: " + th.getMessage());
                }
                final boolean result = success;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        callback.complete(result);
                    }
                });
            }
        });
    }

    private void downloadJarAsync(String url, boolean isJarInImg, File cache, JarDownloadCallback callback) {
        jarLoadExecutor.execute(new Runnable() {
            @Override
            public void run() {
                File result = null;
                String error = "";
                okhttp3.Response response = null;
                InputStream inputStream = null;
                FileOutputStream outputStream = null;
                File temp = new File(cache.getAbsolutePath() + ".tmp");
                okhttp3.Call call = null;
                try {
                    File cacheDir = cache.getParentFile();
                    if (cacheDir != null && !cacheDir.exists()) cacheDir.mkdirs();
                    if (temp.exists()) temp.delete();
                    okhttp3.Request request = authRequest(url)
                            .header("User-Agent", userAgent)
                            .header("Cache-Control", "no-cache")
                            .header("Pragma", "no-cache")
                            .build();
                    okhttp3.OkHttpClient client = OkGoHelper.getDefaultClient();
                    if (client == null) client = com.github.catvod.net.OkHttp.client();
                    call = client.newCall(request);
                    okhttp3.Call old = jarCall.getAndSet(call);
                    if (old != null && old != call) {
                        try { old.cancel(); } catch (Throwable ignored) {}
                    }
                    response = call.execute();
                    if (!response.isSuccessful()) {
                        error = "HTTP " + response.code();
                    } else if (response.body() == null) {
                        error = "empty body";
                    } else if (isJarInImg) {
                        String respData = BoundedBody.string(response.body());
                        LOG.i("echo---jar Response length: " + (respData == null ? 0 : respData.length()));
                        byte[] imgJar = getImgJar(respData);
                        if (imgJar == null || imgJar.length == 0) {
                            error = "empty img jar";
                        } else {
                            outputStream = new FileOutputStream(temp);
                            outputStream.write(imgJar);
                            outputStream.flush();
                            closeQuietly(outputStream);
                            outputStream = null;
                            result = replaceCache(temp, cache);
                        }
                    } else {
                        inputStream = response.body().byteStream();
                        outputStream = new FileOutputStream(temp);
                        byte[] buffer = new byte[16384];
                        int bytesRead;
                        long total = 0;
                        while ((bytesRead = inputStream.read(buffer)) != -1) {
                            total += bytesRead;
                            if (total > 128L * 1024 * 1024) throw new IOException("jar 过大");
                            outputStream.write(buffer, 0, bytesRead);
                        }
                        outputStream.flush();
                        closeQuietly(outputStream);
                        outputStream = null;
                        result = replaceCache(temp, cache);
                    }
                } catch (Throwable th) {
                    error = th.getMessage();
                } finally {
                    closeQuietly(inputStream);
                    closeQuietly(outputStream);
                    if (response != null) closeQuietly(response.body());
                    if (call != null) jarCall.compareAndSet(call, null);
                    if (result == null && temp.exists()) temp.delete();
                }
                final File finalResult = result;
                final String finalError = error;
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        callback.complete(finalResult, finalError);
                    }
                });
            }
        });
    }

    private File replaceCache(File temp, File cache) throws IOException {
        if (cache.exists() && !cache.delete()) {
            LOG.i("echo---delete old jar cache failed:" + cache.getAbsolutePath());
        }
        if (!temp.renameTo(cache)) {
            FileUtils.copyFile(temp, cache);
            temp.delete();
        }
        return cache;
    }

    private void closeQuietly(java.io.Closeable closeable) {
        try {
            if (closeable != null) closeable.close();
        } catch (Throwable ignored) {
        }
    }

    private void loadJar(boolean useCache, String spider, LoadConfigCallback callback, int retryCount, final int gen,
                         boolean forceRefresh) {
        String[] urls = spider.split(";md5;");
        String jarUrl = urls[0];
        final boolean managedLocal = com.github.tvbox.osc.util.LocalConfigSources.isManaged(App.getInstance(), jarUrl);
        String md5 = urls.length > 1 ? urls[1].trim() : "";
        File cache = new File(App.getInstance().getFilesDir().getAbsolutePath() + "/csp/"+MD5.string2MD5(jarUrl)+".jar");

        if (!forceRefresh && !managedLocal && (!md5.isEmpty() || useCache)) {
            if (cache.exists() && (useCache || MD5.getFileMd5(cache).equalsIgnoreCase(md5))) {
                if (cache.exists()) {
                    loadJarAsync(cache, new JarLoadCallback() {
                        @Override
                        public void complete(boolean success) {
                            if (gen != jarGeneration.get()) { callback.error("接口已切换"); return; }
                            if (success) {
                                callback.success();
                            } else {
                                jarLoadWarning(callback, "站源 Jar 加载失败，已继续加载接口");
                            }
                        }
                    });
                    return;
                }
                if (jarLoader().load(cache.getAbsolutePath())) {
                    callback.success();
                } else {
                    jarLoadWarning(callback, "站源 Jar 加载失败，已继续加载接口");
                }
                return;
            }
        } else {
            // 没有 md5 时不再按时间猜缓存：每次都重新拉，换包才能生效；拉失败会退回本地那份
            LOG.i("echo-load jar refresh:" + jarUrl);
        }

        boolean isJarInImg = jarUrl.startsWith("img+");
        jarUrl = jarUrl.replace("img+", "");
        LOG.i("echo-load jar start:"+jarUrl);
        final String requestUrl = jarUrl;
        downloadJarAsync(requestUrl, isJarInImg, cache, new JarDownloadCallback() {
            private boolean retryLoad(String reason) {
                if (retryCount >= LOAD_JAR_MAX_RETRY) return false;
                if (cache.exists() && !cache.delete()) {
                    LOG.i("echo---delete bad jar cache failed:" + cache.getAbsolutePath());
                }
                LOG.i("echo---retry load jar reason:" + reason + " url:" + requestUrl + " retry:" + (retryCount + 1));
                loadJar(false, spider, callback, retryCount+1, gen, forceRefresh);
                return true;
            }

            @Override
            public void complete(File file, String error) {
                if (gen != jarGeneration.get()) { callback.error("接口已切换"); return; }
                if (file != null && file.exists()) {
                    loadJarAsync(file, new JarLoadCallback() {
                        @Override
                        public void complete(boolean success) {
                            if (success) {
                                LOG.i("echo---load-jar-success");
                                callback.success();
                            } else {
                                LOG.e("echo---jar Loader returned false");
                                if (retryLoad("loader_false")) return;
                                jarLoadWarning(callback, "站源 Jar 加载失败，已继续加载接口");
                            }
                        }
                    });
                    return;
                }
                if (!TextUtils.isEmpty(error)) {
                    LOG.i("echo---jar Request failed: " + error);
                }
                if (!managedLocal && cache.exists()) {
                    loadJarAsync(cache, new JarLoadCallback() {
                        @Override
                        public void complete(boolean success) {
                            if (success) {
                                callback.success();
                            } else {
                                if (retryLoad("request_error")) return;
                                jarLoadWarning(callback, "站源 Jar 加载失败，已继续加载接口");
                            }
                        }
                    });
                    return;
                }
                if (retryLoad("request_error")) return;
                jarLoadWarning(callback, "站源 Jar 加载失败，已继续加载接口");
            }
        });
    }

    /** Jar 是可选扩展，失败时提示用户但不能阻断主接口配置加载。 */
    private void jarLoadWarning(LoadConfigCallback callback, String message) {
        LOG.i("echo---jar ignored: " + message);
        callback.notice(message);
        callback.success();
    }

    private void parseJson(String apiUrl, File f) throws Throwable {
        parseJson(apiUrl, readConfigFile(f));
    }

    private String readConfigFile(File f) throws Throwable {
        BufferedReader bReader = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String s = "";
        while ((s = bReader.readLine()) != null) {
            sb.append(s + "\n");
        }
        bReader.close();
        return sb.toString();
    }

    private boolean switchApiCollectionIfNeeded(String apiUrl, String jsonStr) {
        ArrayList<String> apiLines = parseApiCollection(jsonStr);
        if (apiLines.isEmpty()) {
            return false;
        }
        String firstApi = HistoryHelper.getApiLineUrl(apiLines.get(0));
        if (TextUtils.isEmpty(firstApi) || firstApi.equals(apiUrl)) {
            return false;
        }
        ArrayList<String> savedLines = Hawk.get(HawkConfig.API_LINE_LIST, new ArrayList<String>());
        Hawk.put(HawkConfig.API_LINE_LIST, HistoryHelper.mergeApiLines(savedLines, apiLines));
        Hawk.put(HawkConfig.API_LINE_SOURCE, apiUrl);
        retargetPendingApiSwitch(apiUrl, firstApi);
        Hawk.put(HawkConfig.API_URL, firstApi);
        HistoryHelper.setApiHistory(apiUrl);
        String liveApiUrl = Hawk.get(HawkConfig.LIVE_API_URL, "");
        if (TextUtils.isEmpty(liveApiUrl) || liveApiUrl.equals(apiUrl)) {
            Hawk.put(HawkConfig.LIVE_API_URL, firstApi);
            HistoryHelper.setLiveApiHistory(firstApi);
        }
        return true;
    }

    private ArrayList<String> parseApiCollection(String jsonStr) {
        ArrayList<String> apiLines = new ArrayList<>();
        try {
            String json = trimJsonObject(jsonStr);
            if (TextUtils.isEmpty(json)) {
                return apiLines;
            }
            JsonObject infoJson = gson.fromJson(json, JsonObject.class);
            if (infoJson == null || infoJson.has("sites") || !infoJson.has("urls") || !infoJson.get("urls").isJsonArray()) {
                return apiLines;
            }
            JsonArray urls = infoJson.get("urls").getAsJsonArray();
            for (JsonElement element : urls) {
                String name = "";
                String url = "";
                if (element.isJsonObject()) {
                    JsonObject item = element.getAsJsonObject();
                    name = DefaultConfig.safeJsonString(item, "name", "");
                    url = DefaultConfig.safeJsonString(item, "url", "");
                    if (TextUtils.isEmpty(url)) {
                        url = DefaultConfig.safeJsonString(item, "api", "");
                    }
                } else if (element.isJsonPrimitive()) {
                    url = element.getAsString();
                }
                if (!TextUtils.isEmpty(url)) {
                    apiLines.add(HistoryHelper.buildApiLine(name, url));
                }
            }
        } catch (Throwable th) {
            LOG.i("echo-api-lines-parse-error " + th.getMessage());
        }
        return apiLines;
    }

    private String trimJsonObject(String content) {
        if (content == null) {
            return "";
        }
        String trimContent = content.trim();
        int start = trimContent.indexOf("{");
        int end = trimContent.lastIndexOf("}");
        if (start >= 0 && end > start) {
            return trimContent.substring(start, end + 1);
        }
        return trimContent;
    }

    private void resetConfigData() {
        clearSpiderCache();
        currentPlaySourceKey = "";
        logo = "";
        sourceBeanList.clear();
        liveChannelGroupList.clear();
        parseBeanList.clear();
        searchSourceBeanList = new ArrayList<>();
        configLives = null;
        Hawk.put(HawkConfig.LIVE_GROUP_LIST,new JsonArray());
    }

    private void clearApiLinesIfUnmatched(String apiUrl) {
        ArrayList<String> apiLines = Hawk.get(HawkConfig.API_LINE_LIST, new ArrayList<String>());
        if (apiLines.isEmpty()) {
            return;
        }
        for (String apiLine : apiLines) {
            if (apiUrl.equals(HistoryHelper.getApiLineUrl(apiLine))) {
                return;
            }
        }
        HistoryHelper.clearApiLineList();
    }

    private static  String jarCache ="true";
    private void parseJson(String apiUrl, String jsonStr) {
        // 先解析+校验再重置：旧版先 resetConfigData 再解析，坏配置抛异常后
        // 留下新 spider/logo + 空站源的混合状态。校验不过直接抛，旧状态保留，
        // 调用方走 error/回退缓存路径。
        JsonObject infoJson = gson.fromJson(jsonStr, JsonObject.class);
        if (infoJson == null || !infoJson.has("sites")
                || !infoJson.get("sites").isJsonArray()) {
            throw new IllegalStateException("配置缺少 sites");
        }
        resetConfigData();
        WebSniffRules.load(infoJson.has("rules") && infoJson.get("rules").isJsonArray()
                ? infoJson.getAsJsonArray("rules") : null,
                infoJson.has("ads") && infoJson.get("ads").isJsonArray() ? infoJson.getAsJsonArray("ads") : null);
        // spider
        spider = DefaultConfig.safeJsonString(infoJson, "spider", "");
        jarCache = DefaultConfig.safeJsonString(infoJson, "jarCache", "true");
        danmaku = danmakuFromConfig(infoJson);
        // 点播接口自带的直播
        configLives = infoJson.has("lives") && infoJson.get("lives").isJsonArray() ? infoJson.getAsJsonArray("lives") : null;
        // wallpaper
        wallpaper = DefaultConfig.safeJsonString(infoJson, "wallpaper", "");
        // logo
        logo = DefaultConfig.safeJsonString(infoJson, "logo", "");
        // 远端站点源
        SourceBean firstSite = null;
        for (JsonElement opt : infoJson.get("sites").getAsJsonArray()) {
            JsonObject obj = (JsonObject) opt;
            if (!obj.has("key") || !obj.has("type") || !obj.has("api")) {
                LOG.i("echo-skip incomplete site config: " + obj);
                continue;
            }
            SourceBean sb = new SourceBean();
            String siteKey = obj.get("key").getAsString().trim();
            sb.setKey(siteKey);
            sb.setName(obj.has("name")?obj.get("name").getAsString().trim():siteKey);
            sb.setType(obj.get("type").getAsInt());
            sb.setApi(obj.get("api").getAsString().trim());
            sb.setSearchable(DefaultConfig.safeJsonInt(obj, "searchable", 1));
            sb.setQuickSearch(DefaultConfig.safeJsonInt(obj, "quickSearch", 1));
            sb.setPush(DefaultConfig.safeJsonInt(obj, "push", 0));
            sb.setIndexs(DefaultConfig.safeJsonInt(obj, "indexs", 0));
            sb.setChangeable(DefaultConfig.safeJsonInt(obj, "changeable", 1));
            if(siteKey.startsWith("py_")){
                sb.setFilterable(1);
            }else {
                sb.setFilterable(DefaultConfig.safeJsonInt(obj, "filterable", 1));
            }
            sb.setPlayerUrl(DefaultConfig.safeJsonString(obj, "playUrl", ""));
            sb.setExt(DefaultConfig.safeJsonString(obj, "ext", ""));
            sb.setJar(DefaultConfig.safeJsonString(obj, "jar", ""));
            sb.setPlayerType(DefaultConfig.safeJsonInt(obj, "playerType", -1));
            sb.setCategories(DefaultConfig.safeJsonStringList(obj, "categories"));
            sb.setTimeout(DefaultConfig.safeJsonInt(obj, "timeout", 0));
            sb.setClickSelector(DefaultConfig.safeJsonString(obj, "click", ""));
            sb.setStyle(DefaultConfig.safeJsonString(obj, "style", ""));
            sb.setCategory(DefaultConfig.safeJsonString(obj, "category", ""));
            sb.setGenre(DefaultConfig.safeJsonString(obj, "genre", ""));
            sb.setHide(DefaultConfig.safeJsonInt(obj, "hide", 0));
            sb.setHeader(DefaultConfig.safeJsonString(obj, "header", ""));
            if (firstSite == null || (firstSite.getHide() == 1 && sb.getHide() != 1)) firstSite = sb;
            sourceBeanList.put(siteKey, sb);
        }
        if (sourceBeanList != null && sourceBeanList.size() > 0) {
            String home = Hawk.get(HawkConfig.HOME_API, "");
            SourceBean sh = getSource(home);
            if (sh == null) {
                assert firstSite != null;
                setSourceBean(firstSite);
            }
            else
                setSourceBean(sh);
        }
        // 需要使用vip解析的flag
        vipParseFlags = DefaultConfig.safeJsonStringList(infoJson, "flags");
        // 解析地址
        parseBeanList.clear();
        if(infoJson.has("parses")){
            JsonArray parses = infoJson.get("parses").getAsJsonArray();
            for (JsonElement opt : parses) {
                JsonObject obj = (JsonObject) opt;
                ParseBean pb = new ParseBean();
                pb.setName(obj.get("name").getAsString().trim());
                pb.setUrl(obj.get("url").getAsString().trim());
                pb.setClick(DefaultConfig.safeJsonString(obj, "click", ""));
                String ext = obj.has("ext") ? obj.get("ext").getAsJsonObject().toString() : "";
                pb.setExt(ext);
                pb.setType(DefaultConfig.safeJsonInt(obj, "type", 0));
                parseBeanList.add(pb);
            }
            if(!parseBeanList.isEmpty())addSuperParse();
        }
        // 获取默认解析
        if (parseBeanList != null && parseBeanList.size() > 0) {
            String defaultParse = Hawk.get(HawkConfig.DEFAULT_PARSE, "");
            if (!TextUtils.isEmpty(defaultParse))
                for (ParseBean pb : parseBeanList) {
                    if (pb.getName().equals(defaultParse))
                        setDefaultParse(pb);
                }
            if (mDefaultParse == null)
                setDefaultParse(parseBeanList.get(0));
        }

        // 直播源
        String live_api_url=Hawk.get(HawkConfig.LIVE_API_URL,"");
        if(live_api_url.isEmpty() || apiUrl.equals(live_api_url)){
            LOG.i("echo-load-config_live");
            initLiveSettings();
            if(infoJson.has("lives")){
                JsonArray lives_groups=infoJson.get("lives").getAsJsonArray();
                int live_group_index=getLiveGroupIndex();
                if(live_group_index>lives_groups.size()-1)live_group_index=0;
                Hawk.put(HawkConfig.LIVE_GROUP_LIST,lives_groups);
                //加载多源配置
                try {
                    ArrayList<LiveSettingItem> liveSettingItemList = new ArrayList<>();
                    for (int i=0; i< lives_groups.size();i++) {
                        JsonObject jsonObject = lives_groups.get(i).getAsJsonObject();
                        String name = jsonObject.has("name")?jsonObject.get("name").getAsString():"线路"+(i+1);
                        LiveSettingItem liveSettingItem = new LiveSettingItem();
                        liveSettingItem.setItemIndex(i);
                        liveSettingItem.setItemName(name);
                        liveSettingItemList.add(liveSettingItem);
                    }
                    liveSettingGroupList.get(5).setLiveSettingItems(liveSettingItemList);
                } catch (Exception e) {
                    // 捕获任何可能发生的异常
                    e.printStackTrace();
                }

                JsonObject livesOBJ = lives_groups.get(live_group_index).getAsJsonObject();
                loadLiveApi(livesOBJ);
            }
        }

        myHosts = new HashMap<>();
        if (infoJson.has("hosts")) {
            JsonArray hostsArray = infoJson.getAsJsonArray("hosts");
            for (int i = 0; i < hostsArray.size(); i++) {
                String entry = hostsArray.get(i).getAsString();
                String[] parts = entry.split("=", 2); // 只分割一次，防止 value 里有 =
                if (parts.length == 2) {
                    myHosts.put(parts[0], parts[1]);
                }
            }
        }

        loadProxyRules(infoJson);

        //video parse rule for host
        if (infoJson.has("rules")) {
            VideoParseRuler.clearRule();
        }
        if (infoJson.has("rules") && infoJson.get("rules").isJsonArray()) {
            for(JsonElement oneHostRule : infoJson.getAsJsonArray("rules")) {
                if (!oneHostRule.isJsonObject()) continue;
                JsonObject obj = (JsonObject) oneHostRule;
                //嗅探过滤规则
                if (obj.has("host") && obj.get("host").isJsonPrimitive()) {
                    String host = obj.get("host").getAsString();
                    if (obj.has("rule") && obj.get("rule").isJsonArray()) {
                        JsonArray ruleJsonArr = obj.getAsJsonArray("rule");
                        ArrayList<String> rule = new ArrayList<>();
                        for (JsonElement one : ruleJsonArr) {
                            if (!one.isJsonPrimitive()) continue;
                            String oneRule = one.getAsString();
                            rule.add(oneRule);
                        }
                        if (rule.size() > 0) {
                            VideoParseRuler.addHostRule(host, rule);
                        }
                    }
                    if (obj.has("filter") && obj.get("filter").isJsonArray()) {
                        JsonArray filterJsonArr = obj.getAsJsonArray("filter");
                        ArrayList<String> filter = new ArrayList<>();
                        for (JsonElement one : filterJsonArr) {
                            if (!one.isJsonPrimitive()) continue;
                            String oneFilter = one.getAsString();
                            filter.add(oneFilter);
                        }
                        if (filter.size() > 0) {
                            VideoParseRuler.addHostFilter(host, filter);
                        }
                    }
                }
                //广告过滤规则
                if (obj.has("hosts") && obj.get("hosts").isJsonArray()
                        && obj.has("regex") && obj.get("regex").isJsonArray()) {
                    ArrayList<String> rule = new ArrayList<>();
                    ArrayList<String> ads = new ArrayList<>();
                    JsonArray regexArray = obj.getAsJsonArray("regex");
                    for (JsonElement one : regexArray) {
                        if (!one.isJsonPrimitive()) continue;
                        String regex = one.getAsString();
                        if (M3u8.isAd(regex)) ads.add(regex);
                        else rule.add(regex);
                    }
                    JsonArray array = obj.getAsJsonArray("hosts");
                    for (JsonElement one : array) {
                        if (!one.isJsonPrimitive()) continue;
                        String host = one.getAsString();
                        VideoParseRuler.addHostRule(host, rule);
                        VideoParseRuler.addHostRegex(host, ads);
                    }
                }
                //嗅探脚本规则 如 click
                if (obj.has("hosts") && obj.get("hosts").isJsonArray()
                        && obj.has("script") && obj.get("script").isJsonArray()) {
                    ArrayList<String> scripts = new ArrayList<>();
                    JsonArray scriptArray = obj.getAsJsonArray("script");
                    for (JsonElement one : scriptArray) {
                        if (!one.isJsonPrimitive()) continue;
                        String script = one.getAsString();
                        scripts.add(script);
                    }
                    JsonArray array = obj.getAsJsonArray("hosts");
                    for (JsonElement one : array) {
                        if (!one.isJsonPrimitive()) continue;
                        String host = one.getAsString();
                        VideoParseRuler.addHostScript(host, scripts);
                    }
                }
            }
        }

        if (infoJson.has("doh")) {
            String doh_json = infoJson.getAsJsonArray("doh").toString();
            if(!Hawk.get(HawkConfig.DOH_JSON, "").equals(doh_json)){
                Hawk.put(HawkConfig.DOH_URL, 0);
                Hawk.put(HawkConfig.DOH_JSON,doh_json);
            }
        }else {
            Hawk.put(HawkConfig.DOH_JSON,"");
        }
        OkGoHelper.setDnsList();
        LOG.i("echo-api-config-----------load");
        //追加的广告拦截
        if(infoJson.has("ads") && infoJson.get("ads").isJsonArray()){
            for (JsonElement host : infoJson.getAsJsonArray("ads")) {
                if (!host.isJsonPrimitive()) continue;
                if(!AdBlocker.hasHost(host.getAsString())){
                    AdBlocker.addAdHost(host.getAsString());
                }
            }
        }
    }

    private void loadDefaultConfig() {
        String defaultIJKADS="{\"ijk\":[{\"options\":[{\"name\":\"opensles\",\"category\":4,\"value\":\"0\"},{\"name\":\"framedrop\",\"category\":4,\"value\":\"1\"},{\"name\":\"soundtouch\",\"category\":4,\"value\":\"1\"},{\"name\":\"start-on-prepared\",\"category\":4,\"value\":\"1\"},{\"name\":\"fflags\",\"category\":1,\"value\":\"fastseek\"},{\"name\":\"skip_loop_filter\",\"category\":2,\"value\":\"48\"},{\"name\":\"reconnect\",\"category\":1,\"value\":\"1\"},{\"name\":\"enable-accurate-seek\",\"category\":4,\"value\":\"0\"},{\"name\":\"mediacodec\",\"category\":4,\"value\":\"0\"},{\"name\":\"mediacodec-all-videos\",\"category\":4,\"value\":\"0\"},{\"name\":\"mediacodec-auto-rotate\",\"category\":4,\"value\":\"0\"},{\"name\":\"mediacodec-handle-resolution-change\",\"category\":4,\"value\":\"0\"},{\"name\":\"mediacodec-hevc\",\"category\":4,\"value\":\"0\"},{\"name\":\"max-buffer-size\",\"category\":4,\"value\":\"15728640\"}],\"group\":\"软解码\"},{\"options\":[{\"name\":\"opensles\",\"category\":4,\"value\":\"0\"},{\"name\":\"framedrop\",\"category\":4,\"value\":\"1\"},{\"name\":\"soundtouch\",\"category\":4,\"value\":\"1\"},{\"name\":\"start-on-prepared\",\"category\":4,\"value\":\"1\"},{\"name\":\"fflags\",\"category\":1,\"value\":\"fastseek\"},{\"name\":\"skip_loop_filter\",\"category\":2,\"value\":\"48\"},{\"name\":\"reconnect\",\"category\":1,\"value\":\"1\"},{\"name\":\"enable-accurate-seek\",\"category\":4,\"value\":\"0\"},{\"name\":\"mediacodec\",\"category\":4,\"value\":\"1\"},{\"name\":\"mediacodec-all-videos\",\"category\":4,\"value\":\"1\"},{\"name\":\"mediacodec-auto-rotate\",\"category\":4,\"value\":\"1\"},{\"name\":\"mediacodec-handle-resolution-change\",\"category\":4,\"value\":\"1\"},{\"name\":\"mediacodec-hevc\",\"category\":4,\"value\":\"1\"},{\"name\":\"max-buffer-size\",\"category\":4,\"value\":\"15728640\"}],\"group\":\"硬解码\"}],\"ads\":[\"mimg.0c1q0l.cn\",\"www.googletagmanager.com\",\"www.google-analytics.com\",\"mc.usihnbcq.cn\",\"mg.g1mm3d.cn\",\"mscs.svaeuzh.cn\",\"cnzz.hhttm.top\",\"tp.vinuxhome.com\",\"cnzz.mmstat.com\",\"www.baihuillq.com\",\"s23.cnzz.com\",\"z3.cnzz.com\",\"c.cnzz.com\",\"stj.v1vo.top\",\"z12.cnzz.com\",\"img.mosflower.cn\",\"tips.gamevvip.com\",\"ehwe.yhdtns.com\",\"xdn.cqqc3.com\",\"www.jixunkyy.cn\",\"sp.chemacid.cn\",\"hm.baidu.com\",\"s9.cnzz.com\",\"z6.cnzz.com\",\"um.cavuc.com\",\"mav.mavuz.com\",\"wofwk.aoidf3.com\",\"z5.cnzz.com\",\"xc.hubeijieshikj.cn\",\"tj.tianwenhu.com\",\"xg.gars57.cn\",\"k.jinxiuzhilv.com\",\"cdn.bootcss.com\",\"ppl.xunzhuo123.com\",\"xomk.jiangjunmh.top\",\"img.xunzhuo123.com\",\"z1.cnzz.com\",\"s13.cnzz.com\",\"xg.huataisangao.cn\",\"z7.cnzz.com\",\"xg.huataisangao.cn\",\"z2.cnzz.com\",\"s96.cnzz.com\",\"q11.cnzz.com\",\"thy.dacedsfa.cn\",\"xg.whsbpw.cn\",\"s19.cnzz.com\",\"z8.cnzz.com\",\"s4.cnzz.com\",\"f5w.as12df.top\",\"ae01.alicdn.com\",\"www.92424.cn\",\"k.wudejia.com\",\"vivovip.mmszxc.top\",\"qiu.xixiqiu.com\",\"cdnjs.hnfenxun.com\",\"cms.qdwght.com\"]}";
        JsonObject defaultJson=gson.fromJson(defaultIJKADS, JsonObject.class);
        // 广告地址
        if(AdBlocker.isEmpty()){
            //默认广告拦截
            for (JsonElement host : defaultJson.getAsJsonArray("ads")) {
                AdBlocker.addAdHost(host.getAsString());
            }
        }
        // IJK解码配置
        if(ijkCodes==null){
            ijkCodes = new ArrayList<>();
            boolean foundOldSelect = false;
            String ijkCodec = Hawk.get(HawkConfig.IJK_CODEC, "硬解码");
            JsonArray ijkJsonArray = defaultJson.get("ijk").getAsJsonArray();
            for (JsonElement opt : ijkJsonArray) {
                JsonObject obj = (JsonObject) opt;
                String name = obj.get("group").getAsString();
                LinkedHashMap<String, String> baseOpt = new LinkedHashMap<>();
                for (JsonElement cfg : obj.get("options").getAsJsonArray()) {
                    JsonObject cObj = (JsonObject) cfg;
                    String key = cObj.get("category").getAsString() + "|" + cObj.get("name").getAsString();
                    String val = cObj.get("value").getAsString();
                    baseOpt.put(key, val);
                }
                IJKCode codec = new IJKCode();
                codec.setName(name);
                codec.setOption(baseOpt);
                if (name.equals(ijkCodec) || TextUtils.isEmpty(ijkCodec)) {
                    codec.selected(true);
                    ijkCodec = name;
                    foundOldSelect = true;
                } else {
                    codec.selected(false);
                }
                ijkCodes.add(codec);
            }
            if (!foundOldSelect && ijkCodes.size() > 0) {
                ijkCodes.get(0).selected(true);
            }
        }
        LOG.i("echo-default-config-----------load");
    }
    private void parseLiveConfigContent(String apiUrl, File f) throws Throwable {
        BufferedReader bReader = new BufferedReader(new InputStreamReader(new FileInputStream(f), "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String s = "";
        while ((s = bReader.readLine()) != null) {
            sb.append(s + "\n");
        }
        bReader.close();
        parseLiveConfigContent(apiUrl, sb.toString());
    }

    private void parseLiveConfigContent(String apiUrl, String content) {
        String jsonContent = trimJsonObject(content);
        if (!TextUtils.isEmpty(jsonContent)) {
            try {
                JsonObject infoJson = gson.fromJson(jsonContent, JsonObject.class);
                if (infoJson != null && infoJson.has("lives")) {
                    parseLiveJson(apiUrl, jsonContent);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        if (isLiveJsonContent(content)) {
            parseLiveJson(apiUrl, jsonContent);
        } else {
            parseLiveText(apiUrl, content);
        }
    }

    private boolean isLiveJsonContent(String content) {
        if (content == null) return false;
        String text = content.trim();
        if (text.startsWith("\ufeff")) text = text.substring(1).trim();
        return text.startsWith("{");
    }

    private void parseLiveText(String apiUrl, String content) {
        liveChannelGroupList.clear();
        liveSiteMap.clear();
        // txt/m3u 直播源没有 proxy 字段：清掉上一份直播 JSON 的规则，
        // 不残留路由；点播那份不动。
        OkGoHelper.setLiveProxyList(null);
        liveSpider = "";
        currentLiveSpider = "";
        currentLivePyKey = "";
        initLiveSettings();
        Hawk.put(HawkConfig.LIVE_GROUP_LIST, new JsonArray());
        Hawk.put(HawkConfig.EPG_URL, extractLiveTextEpg(content));
        Hawk.put(HawkConfig.LIVE_PLAY_TYPE, Hawk.get(HawkConfig.PLAY_TYPE, 2));
        Hawk.put(HawkConfig.LIVE_WEB_HEADER, null);
        JsonArray livesArray = TxtSubscribe.parseToJsonArray(content);
        loadLives(livesArray);
        LOG.i("echo-live-text-config-----------load:" + apiUrl);
    }

    private String extractLiveTextEpg(String content) {
        if (content == null) return "";
        String text = content.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = text.split("\n");
        for (String line : lines) {
            line = line.trim();
            if (line.startsWith("\ufeff")) line = line.substring(1).trim();
            if (!line.startsWith("#EXTM3U")) continue;
            String epg = extractQuotedAttr(line, "x-tvg-url");
            if (epg.isEmpty()) epg = extractQuotedAttr(line, "tvg-url");
            if (epg.isEmpty()) epg = extractQuotedAttr(line, "url-tvg");
            return epg;
        }
        return "";
    }

    private String extractQuotedAttr(String line, String key) {
        String token = key + "=\"";
        int start = line.indexOf(token);
        if (start < 0) return "";
        start += token.length();
        int end = line.indexOf("\"", start);
        if (end < 0) return "";
        return line.substring(start, end).trim();
    }

    private String liveSpider="";
    /** 点播接口里带的 lives，移动端据此自动登记直播源 */
    private JsonArray configLives;
    /** 直播配置里自带的站点：点播接口是别的配置时，直播的 py 爬虫还得从这里取 */
    private final LinkedHashMap<String, JsonObject> liveSiteMap = new LinkedHashMap<>();

    private void parseLiveJson(String apiUrl, String jsonStr) {
        liveChannelGroupList.clear();
        JsonObject infoJson = gson.fromJson(jsonStr, JsonObject.class);
        // spider
        liveSpider = DefaultConfig.safeJsonString(infoJson, "spider", "");
        parseLiveSites(infoJson);
        // 直播源
        initLiveSettings();
        if(infoJson.has("lives")){
            JsonArray lives_groups=infoJson.get("lives").getAsJsonArray();

            int live_group_index=getLiveGroupIndex();
            if(live_group_index>lives_groups.size()-1)live_group_index=0;
            Hawk.put(HawkConfig.LIVE_GROUP_LIST,lives_groups);
            //加载多源配置
            try {
                ArrayList<LiveSettingItem> liveSettingItemList = new ArrayList<>();
                for (int i=0; i< lives_groups.size();i++) {
                    JsonObject jsonObject = lives_groups.get(i).getAsJsonObject();
                    String name = jsonObject.has("name")?jsonObject.get("name").getAsString():"线路"+(i+1);
                    LiveSettingItem liveSettingItem = new LiveSettingItem();
                    liveSettingItem.setItemIndex(i);
                    liveSettingItem.setItemName(name);
                    liveSettingItemList.add(liveSettingItem);
                }
                liveSettingGroupList.get(5).setLiveSettingItems(liveSettingItemList);
            } catch (Exception e) {
                // 捕获任何可能发生的异常
                e.printStackTrace();
            }

            JsonObject livesOBJ = lives_groups.get(live_group_index).getAsJsonObject();
            loadLiveApi(livesOBJ);
        }

        myHosts = new HashMap<>();
        if (infoJson.has("hosts")) {
            JsonArray hostsArray = infoJson.getAsJsonArray("hosts");
            for (int i = 0; i < hostsArray.size(); i++) {
                String entry = hostsArray.get(i).getAsString();
                String[] parts = entry.split("=", 2); // 只分割一次，防止 value 里有 =
                if (parts.length == 2) {
                    myHosts.put(parts[0], parts[1]);
                }
            }
        }
        // 直播 JSON 自带 proxy 规则也要生效（只换直播那份，不冲点播）
        loadLiveProxyRules(infoJson);
        LOG.i("echo-api-live-config-----------load");
    }

    private void parseLiveSites(JsonObject infoJson) {
        liveSiteMap.clear();
        if (!infoJson.has("sites") || !infoJson.get("sites").isJsonArray()) return;
        for (JsonElement opt : infoJson.getAsJsonArray("sites")) {
            if (!opt.isJsonObject()) continue;
            JsonObject obj = opt.getAsJsonObject();
            if (!obj.has("key") || !obj.has("api")) continue;
            liveSiteMap.put(obj.get("key").getAsString().trim(), obj);
        }
    }

    /** 直播配置里的 py 站点 key（含点播接口里已有的 py 站点），按出现顺序去重 */
    public List<String> getPySiteKeys() {
        LinkedHashSet<String> keys = new LinkedHashSet<>();
        for (SourceBean bean : getSourceBeanList()) {
            String api = bean.getApi();
            if (api != null && api.contains(".py")) keys.add(bean.getKey());
        }
        for (Map.Entry<String, JsonObject> entry : liveSiteMap.entrySet()) {
            String api = DefaultConfig.safeJsonString(entry.getValue(), "api", "");
            if (api.contains(".py")) keys.add(entry.getKey());
        }
        return new ArrayList<>(keys);
    }

    private JsonObject liveSite(String key) {
        if (TextUtils.isEmpty(key)) return null;
        JsonObject obj = liveSiteMap.get(key);
        if (obj != null) return obj;
        // 直播配置的站点 key 有时带前缀，按 api 里的文件名再对一次
        for (Map.Entry<String, JsonObject> entry : liveSiteMap.entrySet()) {
            if (entry.getKey().endsWith(key) || key.endsWith(entry.getKey())) return entry.getValue();
        }
        return null;
    }

    private final List<LiveSettingGroup> liveSettingGroupList = new ArrayList<>();
    private void initLiveSettings() {
        ArrayList<String> groupNames = new ArrayList<>(Arrays.asList("线路选择", "画面比例", "播放解码", "超时换源", "偏好设置", "多源切换", "配置切换"));
        ArrayList<ArrayList<String>> itemsArrayList = new ArrayList<>();
        ArrayList<String> sourceItems = new ArrayList<>();
        ArrayList<String> scaleItems = new ArrayList<>(Arrays.asList("默认", "16:9", "4:3", "填充", "原始", "裁剪"));
        ArrayList<String> playerDecoderItems = new ArrayList<>(Arrays.asList("ijk硬解", "ijk软解", "exo"));
        ArrayList<String> timeoutItems = new ArrayList<>(Arrays.asList("5s", "10s", "15s", "20s", "25s", "30s"));
        ArrayList<String> personalSettingItems = new ArrayList<>(Arrays.asList("显示时间", "显示网速", "换台反转", "跨选分类"));
        ArrayList<String> yumItems = new ArrayList<>();
        ArrayList<String> liveApiHistoryItems = new ArrayList<>();

        itemsArrayList.add(sourceItems);
        itemsArrayList.add(scaleItems);
        itemsArrayList.add(playerDecoderItems);
        itemsArrayList.add(timeoutItems);
        itemsArrayList.add(personalSettingItems);
        itemsArrayList.add(yumItems);
        itemsArrayList.add(liveApiHistoryItems);

        liveSettingGroupList.clear();
        for (int i = 0; i < groupNames.size(); i++) {
            LiveSettingGroup liveSettingGroup = new LiveSettingGroup();
            ArrayList<LiveSettingItem> liveSettingItemList = new ArrayList<>();
            liveSettingGroup.setGroupIndex(i);
            liveSettingGroup.setGroupName(groupNames.get(i));
            for (int j = 0; j < itemsArrayList.get(i).size(); j++) {
                LiveSettingItem liveSettingItem = new LiveSettingItem();
                liveSettingItem.setItemIndex(j);
                liveSettingItem.setItemName(itemsArrayList.get(i).get(j));
                liveSettingItemList.add(liveSettingItem);
            }
            liveSettingGroup.setLiveSettingItems(liveSettingItemList);
            liveSettingGroupList.add(liveSettingGroup);
        }
        refreshLiveApiHistoryItems();
    }

    public List<LiveSettingGroup> getLiveSettingGroupList() {
        return liveSettingGroupList;
    }

    public void refreshLiveApiHistoryItems() {
        if (liveSettingGroupList.size() < 7) return;
        ArrayList<LiveSettingItem> liveSettingItemList = new ArrayList<>();
        ArrayList<String> history = Hawk.get(HawkConfig.LIVE_API_HISTORY, new ArrayList<String>());
        for (int i = 0; i < history.size(); i++) {
            LiveSettingItem liveSettingItem = new LiveSettingItem();
            liveSettingItem.setItemIndex(i);
            liveSettingItem.setItemName(history.get(i));
            liveSettingItemList.add(liveSettingItem);
        }
        liveSettingGroupList.get(6).setLiveSettingItems(liveSettingItemList);
    }

    public void loadLives(JsonArray livesArray) {
        liveChannelGroupList.clear();
        int groupIndex = 0;
        int channelIndex = 0;
        int channelNum = 0;
        for (JsonElement groupElement : livesArray) {
            LiveChannelGroup liveChannelGroup = new LiveChannelGroup();
            liveChannelGroup.setLiveChannels(new ArrayList<LiveChannelItem>());
            liveChannelGroup.setGroupIndex(groupIndex++);
            String groupName = ((JsonObject) groupElement).get("group").getAsString().trim();
            String[] splitGroupName = groupName.split("_", 2);
            liveChannelGroup.setGroupName(splitGroupName[0]);
            if (splitGroupName.length > 1)
                liveChannelGroup.setGroupPassword(splitGroupName[1]);
            else
                liveChannelGroup.setGroupPassword("");
            channelIndex = 0;
            for (JsonElement channelElement : ((JsonObject) groupElement).get("channels").getAsJsonArray()) {
                JsonObject obj = (JsonObject) channelElement;
                LiveChannelItem liveChannelItem = new LiveChannelItem();
                liveChannelItem.setChannelName(obj.get("name").getAsString().trim());
                liveChannelItem.setChannelLogo(DefaultConfig.safeJsonString(obj, "logo", ""));
                liveChannelItem.setChannelEpg(DefaultConfig.safeJsonString(obj, "epg", ""));
                liveChannelItem.setChannelUa(DefaultConfig.safeJsonString(obj, "ua", ""));
                liveChannelItem.setChannelClick(DefaultConfig.safeJsonString(obj, "click", ""));
                liveChannelItem.setChannelFormat(DefaultConfig.safeJsonString(obj, "format", ""));
                liveChannelItem.setChannelOrigin(DefaultConfig.safeJsonString(obj, "origin", ""));
                liveChannelItem.setChannelReferer(DefaultConfig.safeJsonString(obj, "referer", ""));
                liveChannelItem.setChannelTvgId(DefaultConfig.safeJsonString(obj, "tvg-id", ""));
                liveChannelItem.setChannelTvgName(DefaultConfig.safeJsonString(obj, "tvg-name", ""));
                if (obj.has("parse")) {
                    try {
                        liveChannelItem.setChannelParse(obj.get("parse").getAsInt());
                    } catch (Throwable ignored) {
                    }
                }
                if (obj.has("catchup")) {
                    JsonObject catchupObj = new JsonObject();
                    if (obj.get("catchup").isJsonObject()) {
                        catchupObj = obj.getAsJsonObject("catchup");
                    } else {
                        catchupObj.addProperty("type", obj.get("catchup").getAsString());
                        if (obj.has("catchup-source")) catchupObj.addProperty("source", obj.get("catchup-source").getAsString());
                        if (obj.has("catchup-replace")) catchupObj.addProperty("replace", obj.get("catchup-replace").getAsString());
                    }
                    liveChannelItem.setChannelCatchup(catchupObj);
                }
                if (obj.has("header") && obj.get("header").isJsonObject()) {
                    JsonObject headerObj = obj.getAsJsonObject("header");
                    HashMap<String, String> channelHeader = new HashMap<>();
                    for (Map.Entry<String, JsonElement> entry : headerObj.entrySet()) {
                        channelHeader.put(entry.getKey(), entry.getValue().getAsString());
                    }
                    liveChannelItem.setChannelHeader(channelHeader);
                }
                ArrayList<String> urls = DefaultConfig.safeJsonStringList(obj, "urls");
                ArrayList<String> sourceNames = new ArrayList<>();
                ArrayList<String> sourceUrls = new ArrayList<>();
                int sourceIndex = 1;
                for (String url : urls) {
                    String[] splitText = url.split("\\$", 2);
                    sourceUrls.add(splitText[0]);
                    if (splitText.length > 1)
                        sourceNames.add(splitText[1]);
                    else
                        sourceNames.add("源" + Integer.toString(sourceIndex));
                    sourceIndex++;
                }
                liveChannelItem.setChannelSourceNames(sourceNames);
                liveChannelItem.setChannelUrls(sourceUrls);
                if (mergeLiveChannel(liveChannelGroup.getLiveChannels(), liveChannelItem)) {
                    liveChannelItem.setChannelIndex(channelIndex++);
                    liveChannelItem.setChannelNum(++channelNum);
                }
            }
            liveChannelGroupList.add(liveChannelGroup);
        }
    }

    private boolean mergeLiveChannel(ArrayList<LiveChannelItem> channelItems, LiveChannelItem newItem) {
        LiveChannelItem oldItem = findLiveChannel(channelItems, newItem.getChannelName());
        if (oldItem == null) {
            channelItems.add(newItem);
            return true;
        }
        mergeLiveChannelUrls(oldItem, newItem);
        return false;
    }

    private LiveChannelItem findLiveChannel(ArrayList<LiveChannelItem> channelItems, String channelName) {
        for (LiveChannelItem item : channelItems) {
            if (channelName != null && channelName.equals(item.getChannelName())) return item;
        }
        return null;
    }

    private void mergeLiveChannelUrls(LiveChannelItem oldItem, LiveChannelItem newItem) {
        ArrayList<String> oldUrls = oldItem.getChannelUrls();
        ArrayList<String> oldSourceNames = oldItem.getChannelSourceNames();
        if (oldUrls == null) {
            oldUrls = new ArrayList<>();
            oldItem.setChannelUrls(oldUrls);
        }
        if (oldSourceNames == null) {
            oldSourceNames = new ArrayList<>();
            oldItem.setChannelSourceNames(oldSourceNames);
        }
        while (oldSourceNames.size() < oldUrls.size()) {
            oldSourceNames.add("源" + Integer.toString(oldSourceNames.size() + 1));
        }
        ArrayList<String> newUrls = newItem.getChannelUrls();
        ArrayList<String> newSourceNames = newItem.getChannelSourceNames();
        if (newUrls == null) return;
        for (int i = 0; i < newUrls.size(); i++) {
            String url = newUrls.get(i);
            if (oldUrls.contains(url)) continue;
            oldUrls.add(url);
            if (newSourceNames != null && i < newSourceNames.size()) {
                oldSourceNames.add(newSourceNames.get(i));
            } else {
                oldSourceNames.add("源" + Integer.toString(oldSourceNames.size() + 1));
            }
        }
        oldItem.setChannelUrls(oldUrls);
        oldItem.setChannelSourceNames(oldSourceNames);
    }

    public void loadLiveApi(JsonObject livesOBJ) {
        try {
            LOG.i("echo-loadLiveApi");
            liveChannelGroupList.clear();
            currentLiveSpider = "";
            currentLivePyKey = "";
            String lives = livesOBJ.toString();
            int index = lives.indexOf("proxy://");
            String url;
            if (index != -1) {
                int endIndex = lives.lastIndexOf("\"");
                url = lives.substring(index, endIndex);
                url = DefaultConfig.checkReplaceProxy(url);
                String extUrl = Uri.parse(url).getQueryParameter("ext");
                if (extUrl != null && !extUrl.isEmpty()) {
                    String extUrlFix;
                    if(extUrl.startsWith("http") || extUrl.startsWith("clan://")){
                        extUrlFix = extUrl;
                    }else {
                        extUrlFix = new String(Base64.decode(extUrl, Base64.DEFAULT | Base64.URL_SAFE | Base64.NO_WRAP), "UTF-8");
                    }
                    extUrlFix = Base64.encodeToString(extUrlFix.getBytes("UTF-8"), Base64.DEFAULT | Base64.URL_SAFE | Base64.NO_WRAP);
                    url = url.replace(extUrl, extUrlFix);
                }
            } else {
                String api = livesOBJ.has("api") ? livesOBJ.get("api").getAsString().trim() : "";
                String type = livesOBJ.has("type") ? livesOBJ.get("type").getAsString() : (isLiveSpiderApi(api) ? "3" : "0");
                if(type.equals("0") || type.equals("3")){
                    url = livesOBJ.has("url")?livesOBJ.get("url").getAsString():"";
                    if(url.isEmpty())url=api;
                    LOG.i("echo-liveurl"+url);
                    if(!url.startsWith("http://127.0.0.1")){
                        if(url.startsWith("http")){
                            url = Base64.encodeToString(url.getBytes("UTF-8"), Base64.DEFAULT | Base64.URL_SAFE | Base64.NO_WRAP);
                        }
                        url ="http://127.0.0.1:9978/proxy?do=live&type=txt&ext="+url;
                    }
                    if(type.equals("3")){
                        String jarUrl = livesOBJ.has("jar")?livesOBJ.get("jar").getAsString().trim():"";
                        LOG.i("echo-liveApi1"+api);
                        if(api.contains(".py")){
                            LOG.i("echo-pyLoader().getSpider");
                            String ext="";
                            if(livesOBJ.has("ext") && (livesOBJ.get("ext").isJsonObject() || livesOBJ.get("ext").isJsonArray())){
                                ext=livesOBJ.get("ext").toString();
                            }else {
                                ext=DefaultConfig.safeJsonString(livesOBJ, "ext", "");
                            }

                            currentLivePyKey = MD5.string2MD5(api);
                            currentLiveSpider = api;
                            pyLoader().getSpider(currentLivePyKey,api,ext);
                        } else if (api.contains(".js")) {
                            LOG.i("echo-jsLoader().getSpider");
                            String ext="";
                            if(livesOBJ.has("ext") && (livesOBJ.get("ext").isJsonObject() || livesOBJ.get("ext").isJsonArray())){
                                ext=livesOBJ.get("ext").toString();
                            }else {
                                ext=DefaultConfig.safeJsonString(livesOBJ, "ext", "");
                            }
                            currentLiveSpider = api;
                            jsLoader().getSpider(MD5.string2MD5(api), api, ext, jarUrl);
                        }
                        if(!jarUrl.isEmpty() && !isLiveSpiderApi(api)){
                            jarLoader().loadLiveJar(jarUrl);
                            if (TextUtils.isEmpty(currentLiveSpider)) {
                                currentLiveSpider = jarUrl;
                            }
                        }else if(!liveSpider.isEmpty() && !isLiveSpiderApi(api)){
                            jarLoader().loadLiveJar(liveSpider);
                            if (TextUtils.isEmpty(currentLiveSpider)) {
                                currentLiveSpider = liveSpider;
                            }
                        }
                    }
                }else {
                    liveChannelGroupList.clear();
                    return;
                }
            }
            //设置epg
            if(livesOBJ.has("epg")){
                String epg =livesOBJ.get("epg").getAsString();
                Hawk.put(HawkConfig.EPG_URL,epg);
            }else {
                Hawk.put(HawkConfig.EPG_URL,"");
            }
            //直播播放器类型
            if(livesOBJ.has("playerType")){
                String livePlayType =livesOBJ.get("playerType").getAsString();
                Hawk.put(HawkConfig.LIVE_PLAY_TYPE,livePlayType);
            }else {
                Hawk.put(HawkConfig.LIVE_PLAY_TYPE,Hawk.get(HawkConfig.PLAY_TYPE, 2));
            }
            //设置UA
            if(livesOBJ.has("timeout")){
                int timeout = Math.max(5, Math.min(30, livesOBJ.get("timeout").getAsInt()));
                Hawk.put(HawkConfig.LIVE_CONNECT_TIMEOUT, (timeout + 4) / 5 - 1);
            }
            if(livesOBJ.has("header")) {
                JsonObject headerObj = livesOBJ.getAsJsonObject("header");
                HashMap<String, String> liveHeader = new HashMap<>();
                for (Map.Entry<String, JsonElement> entry : headerObj.entrySet()) {
                    liveHeader.put(entry.getKey(), entry.getValue().getAsString());
                }
                Hawk.put(HawkConfig.LIVE_WEB_HEADER, liveHeader);
            } else if(livesOBJ.has("ua")) {
                String ua = livesOBJ.get("ua").getAsString();
                HashMap<String,String> liveHeader = new HashMap<>();
                liveHeader.put("User-Agent", ua);
                Hawk.put(HawkConfig.LIVE_WEB_HEADER, liveHeader);
            }else {
                Hawk.put(HawkConfig.LIVE_WEB_HEADER,null);
            }
            LiveChannelGroup liveChannelGroup = new LiveChannelGroup();
            liveChannelGroup.setGroupName(url);
            liveChannelGroupList.clear();
            liveChannelGroupList.add(liveChannelGroup);
        } catch (Throwable th) {
            th.printStackTrace();
        }
    }

    private String currentLiveSpider;
    public void setLiveJar(String liveJar)
    {
        if(liveJar.contains(".py")){
            currentLivePyKey = MD5.string2MD5(liveJar);
            pyLoader().getSpider(currentLivePyKey, liveJar, "");
            pyLoader().setRecentPyKey(currentLivePyKey);
        }else if(liveJar.contains(".js")){
            jsLoader().getSpider(MD5.string2MD5(liveJar), liveJar, "", "");
        }else {
            String jarUrl=!liveJar.isEmpty()?liveJar:liveSpider;
            jarLoader().setRecentJarKey(MD5.string2MD5(jarUrl));
        }
        currentLiveSpider=liveJar;
    }

    public String getSpider() {
        return spider;
    }

    public String getDanmaku() {
        return danmaku == null ? "" : danmaku;
    }

    /**
     * 接口自带弹幕源读取：各家字段名/形态不一，逐个认。
     * danmaku / danmu / danmakuSearchUrl / danmuSearchUrl / danmakuApi / danmuApi，
     * 值可为字符串、{url|api|searchUrl} 对象、或数组（取第一个可用项）。
     * 只认顶层字符串 danmaku 时，自带源会被误报「未配置」。
     */
    static String danmakuFromConfig(JsonObject infoJson) {
        if (infoJson == null) return "";
        for (String key : new String[]{"danmaku", "danmu", "danmakuSearchUrl",
                "danmuSearchUrl", "danmakuApi", "danmuApi", "danmaku_url",
                "danmu_url", "danmakuSearch", "danmuSearch", "commentApi",
                "comment_api"}) {
            if (!infoJson.has(key)) continue;
            String url = danmakuUrlFrom(infoJson.get(key));
            if (!TextUtils.isEmpty(url)) return url;
        }
        // 有的接口把弹幕源嵌在 config 对象里
        if (infoJson.has("config") && infoJson.get("config").isJsonObject()) {
            return danmakuFromConfig(infoJson.getAsJsonObject("config"));
        }
        return "";
    }

    private static String danmakuUrlFrom(JsonElement el) {
        if (el == null || el.isJsonNull()) return "";
        if (el.isJsonPrimitive()) {
            String s = el.getAsString().trim();
            // safeJsonString 对对象/数组会原样吐 JSON 文本，那不是地址
            return (s.startsWith("{") || s.startsWith("[")) ? "" : s;
        }
        if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            for (String key : new String[]{"url", "api", "searchUrl", "danmaku", "danmu"}) {
                if (obj.has(key)) {
                    String url = danmakuUrlFrom(obj.get(key));
                    if (!TextUtils.isEmpty(url)) return url;
                }
            }
            return "";
        }
        if (el.isJsonArray()) {
            for (JsonElement item : el.getAsJsonArray()) {
                String url = danmakuUrlFrom(item);
                if (!TextUtils.isEmpty(url)) return url;
            }
        }
        return "";
    }

    public Spider getCSP(SourceBean sourceBean) {
        if (nodeSpiderFactory != null && isNodeJsSource(sourceBean)) {
            currentPyKey = "";
            return nodeSpiderFactory.create(sourceBean);
        }
        if (sourceBean.getApi().endsWith(".js") || sourceBean.getApi().contains(".js?")){
            currentPyKey = "";
            return jsLoader().getSpider(sourceBean.getKey(), sourceBean.getApi(), sourceBean.getExt(), sourceBean.getJar());
        }
        else if (sourceBean.getApi().contains(".py")) {
            currentPyKey = sourceBean.getKey();
            pyLoader().setRecentPyKey(currentPyKey);
            return pyLoader().getSpider(sourceBean.getKey(), sourceBean.getApi(), sourceBean.getExt());
        }
        else {
            currentPyKey = "";
            return jarLoader().getSpider(sourceBean.getKey(), sourceBean.getApi(), sourceBean.getExt(), sourceBean.getJar());
        }
    }


    public static boolean isNodeJsSource(SourceBean sourceBean) {
        String api = sourceBean == null ? "" : sourceBean.getApi();
        return api.startsWith("/spider/") && !api.contains("://");
    }

    public interface NodeSpiderFactory {
        Spider create(SourceBean sourceBean);
    }

    private volatile NodeSpiderFactory nodeSpiderFactory;

    public void setNodeSpiderFactory(NodeSpiderFactory factory) {
        this.nodeSpiderFactory = factory;
    }

    /** 应用 Node 服务 /config：video/read/comic/music/pan 五组合并替换站点。 */
    public int applyNodeConfig(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new IllegalArgumentException("node 配置为空");
        }
        com.google.gson.JsonObject root = com.google.gson.JsonParser
                .parseString(json).getAsJsonObject();
        com.google.gson.JsonObject video = root.has("video")
                && root.get("video").isJsonObject()
                ? root.getAsJsonObject("video") : root;
        java.util.LinkedHashMap<String, com.google.gson.JsonElement> merged =
                new java.util.LinkedHashMap<>();
        appendNodeSites(merged, video.get("sites"));
        appendNodeSites(merged, groupSites(root, "read"));
        appendNodeSites(merged, groupSites(root, "comic"));
        appendNodeSites(merged, groupSites(root, "music"));
        appendNodeSites(merged, groupSites(root, "pan"));
        if (merged.isEmpty()) throw new IllegalStateException("接口返回 0 个站点");
        com.google.gson.JsonArray sites = new com.google.gson.JsonArray();
        for (com.google.gson.JsonElement element : merged.values()) sites.add(element);
        com.google.gson.JsonObject normalized = new com.google.gson.JsonObject();
        normalized.add("sites", sites);
        for (String key : new String[]{"parses", "flags", "logo", "spider",
                "wallpaper", "danmaku", "danmu", "danmakuApi", "rules", "ads"}) {
            // Node 配置弹幕等字段可能在 video 分组里，根上没有就取分组的，
            // 别合并时丢掉导致误报接口未配置弹幕
            if (root.has(key)) normalized.add(key, root.get(key));
            else if (video != root && video.has(key)) normalized.add(key, video.get(key));
        }
        synchronized (this) {
            com.github.tvbox.osc.viewmodel.SourceViewModel.clearRuntimeCache();
            String selected = Hawk.get(HawkConfig.HOME_API, "");
            resetConfigData();
            parseJson("node://local", normalized.toString());
            String selectedKey = selected.startsWith("nodejs_")
                    ? selected.substring(7) : selected;
            for (SourceBean source : sourceBeanList.values()) {
                String key = source.getKey();
                if (!selectedKey.isEmpty() && selectedKey.equals(
                        key.startsWith("nodejs_") ? key.substring(7) : key)) {
                    setSourceBean(source);
                    break;
                }
            }
            if (sourceBeanList.isEmpty())
                throw new IllegalStateException("接口站点配置不完整");
            return sourceBeanList.size();
        }
    }

    private static com.google.gson.JsonElement groupSites(
            com.google.gson.JsonObject root, String group) {
        if (!root.has(group) || !root.get(group).isJsonObject()) return null;
        return root.getAsJsonObject(group).get("sites");
    }

    private static void appendNodeSites(
            java.util.LinkedHashMap<String, com.google.gson.JsonElement> target,
            com.google.gson.JsonElement sites) {
        if (sites == null || !sites.isJsonArray()) return;
        for (com.google.gson.JsonElement element : sites.getAsJsonArray()) {
            if (!element.isJsonObject()) continue;
            com.google.gson.JsonObject obj = element.getAsJsonObject();
            String key = obj.has("key") && obj.get("key").isJsonPrimitive()
                    ? obj.get("key").getAsString().trim() : "";
            if (key.isEmpty() || !obj.has("type") || !obj.has("api")) continue;
            if (!obj.get("type").isJsonPrimitive()
                    || !obj.get("api").isJsonPrimitive()) continue;
            target.put(key, obj);
        }
    }

    public void clearNodeSites() {
        synchronized (this) {
            com.github.tvbox.osc.viewmodel.SourceViewModel.clearRuntimeCache();
            sourceBeanList.values().removeIf(ApiConfig::isNodeJsSource);
            if (isNodeJsSource(mHomeSource)) mHomeSource = null;
        }
    }

    public static boolean isNodeConfigUrl(String url) {
        if (url == null) return false;
        String u = url.trim();
        int q = u.indexOf('?');
        if (q >= 0) u = u.substring(0, q);
        return u.endsWith("index.js.md5");
    }

    /** 按给定 key 顺序原地重排站点，并刷新搜索源缓存。 */
    public boolean reorderSources(List<String> orderedKeys) {
        if (orderedKeys == null || orderedKeys.isEmpty()) {
            return false;
        }
        synchronized (this) {
            if (sourceBeanList.size() <= 1) {
                return false;
            }
            LinkedHashMap<String, SourceBean> reordered = new LinkedHashMap<>(sourceBeanList.size());
            for (String key : orderedKeys) {
                SourceBean bean = sourceBeanList.get(key);
                if (bean != null && !reordered.containsKey(key)) {
                    reordered.put(key, bean);
                }
            }
            for (Map.Entry<String, SourceBean> entry : sourceBeanList.entrySet()) {
                if (!reordered.containsKey(entry.getKey())) {
                    reordered.put(entry.getKey(), entry.getValue());
                }
            }
            List<String> before = new ArrayList<>(sourceBeanList.keySet());
            List<String> after = new ArrayList<>(reordered.keySet());
            if (before.equals(after)) {
                return false;
            }
            sourceBeanList.clear();
            sourceBeanList.putAll(reordered);
            searchSourceBeanList = new ArrayList<>();
            return true;
        }
    }

    /** 从当前内存站点列表移除指定 key，并刷新搜索源缓存。 */
    public boolean removeSource(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        synchronized (this) {
            SourceBean removed = sourceBeanList.remove(key);
            if (removed == null) {
                return false;
            }
            searchSourceBeanList = new ArrayList<>();
            if (mHomeSource != null && key.equals(mHomeSource.getKey())) {
                mHomeSource = null;
            }
            return true;
        }
    }

    /** 清空全部站点与当前首页站源（例如删除最后一个自定义站源且无其他接口时）。 */
    public void clearAllSources() {
        synchronized (this) {
            com.github.tvbox.osc.viewmodel.SourceViewModel.clearRuntimeCache();
            sourceBeanList.clear();
            searchSourceBeanList = new ArrayList<>();
            mHomeSource = null;
        }
    }

    public void warmSearchSpiders() {
        final ArrayList<SourceBean> sources = new ArrayList<>(sourceBeanList.values());
        final SourceBean home = getHomeSourceBean();
        final Set<String> sharedSpiderApis = new HashSet<>();
        Set<String> spiderApis = new HashSet<>();
        for (SourceBean source : sources) {
            if (source == null || source.getType() != 3) continue;
            String spiderApiKey = source.getJar() + "|" + source.getApi();
            if (!spiderApis.add(spiderApiKey)) sharedSpiderApis.add(spiderApiKey);
        }
        // 独立线程预热：不占 configLoadExecutor 单线程队列，
        // 否则预热期间直播配置拉取被堵在后面。
        new Thread(new Runnable() {
            @Override
            public void run() {
                LOG.i("echo-warm-spider start");
                int eligibleCount = 0;
                for (SourceBean source : sources) {
                    if (source == null || source.getType() != 3 || !source.isSearchable()) continue;
                    if (home != null && TextUtils.equals(home.getKey(), source.getKey())) continue;
                    // 同类 Spider 可能通过静态状态保存 ext，不能在后台预热时交替初始化。
                    if (sharedSpiderApis.contains(source.getJar() + "|" + source.getApi())) continue;
                    if (eligibleCount >= (android.os.Process.is64Bit() ? 30 : 8)) break;
                    eligibleCount++;
                    String warmKey = source.getKey() + "|" + source.getApi() + "|" + source.getJar() + "|" + source.getExt();
                    synchronized (warmedSearchSpiderKeys) {
                        if (warmedSearchSpiderKeys.contains(warmKey)) continue;
                        warmedSearchSpiderKeys.add(warmKey);
                    }
                    try {
//                        LOG.i("echo-warm-spider load:" + warmKey);
                        getCSP(source);
                    } catch (Throwable th) {
                        LOG.e("echo-warm-search-spider-error " + source.getKey() + ":" + th.getMessage());
                    }
                }
            }
        }, "warm-search-spiders").start();
    }

    public Spider getPyCSP(String url) {
        currentLivePyKey = MD5.string2MD5(url);
        currentLiveSpider = url;
        return pyLoader().getSpider(currentLivePyKey, url, "");
    }

    public Spider getJsCSP(String url) {
        currentLiveSpider = url;
        return jsLoader().getSpider(MD5.string2MD5(url), url, "", "");
    }

    public Spider getLiveCSP(String url) {
        return url.contains(".js") ? getJsCSP(url) : getPyCSP(url);
    }

    public void searchDanmuUi(String name, String episode, boolean longClick) {
        danmuSearchExecutor.execute(() -> {
            try {
                jarLoader().searchDanmuUi(name, episode, longClick);
            } catch (Throwable th) {
                LOG.e("ApiConfig searchDanmuUi error: " + th.getMessage());
                th.printStackTrace();
            }
        });
    }

    public boolean hasDanmuSearchUi() {
        return jarLoader().hasDanmuSearchUi();
    }

    public int getLiveConnectTimeoutSeconds() {
        return (Hawk.get(HawkConfig.LIVE_CONNECT_TIMEOUT, 1) + 1) * 5;
    }

    private boolean isLiveSpiderApi(String api) {
        return api.contains(".py") || api.contains(".js");
    }

    // 诊断版：9978 proxyLocal 最近一次实际分支（分支/type/siteKey有无/jar方法数）
    private static volatile String lastProxyBranchDiag = "9978分支未请求";

    public static String lastProxyBranchDiag() { return lastProxyBranchDiag; }

    private void recordProxyBranch(String branch, SourceBean source, String siteKey) {
        int methods = -1;
        try { methods = jarLoader().proxyMethodCount(); } catch (Throwable ignored) {}
        lastProxyBranchDiag = "9978分支=" + branch
                + " type=" + (source == null ? -1 : source.getType())
                + " siteKey=" + (TextUtils.isEmpty(siteKey) ? "无" : "有")
                + " jar方法数=" + methods;
    }

    public Object[] proxyLocal(Map<String, String> param) {
        SourceBean source = getCurrentProxySource(param);
        // 照手机端对齐 getSpiderApi：非 type3 返回空，
        // api 里含 .py/.js 也不误落 py/js 错门，落 jar Proxy 处理 do=。
        String api = source.getSpiderApi();

        String siteKey = param.get("siteKey");
        String action = param.get("do");

        // 带 siteKey 的 py/js 请求按该站点自己的爬虫处理，直播的 do=py&siteKey=xx 不能落到点播爬虫上
        Object[] byKey = proxyBySiteKey(source, siteKey, param);
        if (byKey != null) { recordProxyBranch("bySiteKey", source, siteKey); return byKey; }

        boolean isJs = "js".equals(action);
        boolean isPy = "py".equals(action);
        boolean isLive = Hawk.get(HawkConfig.PLAYER_IS_LIVE, false);
        boolean isApiJs = api.contains(".js");
        boolean isApiPy = api.contains(".py");

        boolean canUseType3 = !TextUtils.isEmpty(siteKey)
                && source.getType() == 3
                && !isJs
                && !isPy
                && !isLive
                && !isApiJs
                && !isApiPy;

        if (canUseType3) {
            try {
                Spider spider = getCSP(source);

                Object[] result = spider.proxy(param);
                if (result != null) { recordProxyBranch("type3-spider", source, siteKey); return result; }

                result = jarLoader().proxyInvoke(param);
                if (result != null) { recordProxyBranch("type3-jar", source, siteKey); return result; }

                result = proxyDirect(param);
                if (result != null) { recordProxyBranch("type3-direct", source, siteKey); return result; }

                recordProxyBranch("type3-空", source, siteKey);
                return null;
            } catch (Throwable th) {
                LOG.e("echo-proxy siteKey error: " + th.getMessage());
                return null;
            }
        }

        if (isJs) {
            recordProxyBranch("js", source, siteKey);
            return jsLoader().proxyInvoke(param);
        }

        if (isLive) {
            String liveApi = currentLiveSpider != null ? currentLiveSpider : "";

            if (liveApi.contains(".py")) {
                recordProxyBranch("live-py", source, siteKey);
                return pyLoader().proxyInvoke(param, currentLivePyKey);
            }
            if (liveApi.contains(".js")) {
                recordProxyBranch("live-js", source, siteKey);
                return jsLoader().proxyInvoke(param);
            }
            recordProxyBranch("live-jar", source, siteKey);
            return jarLoader().proxyInvoke(param);
        }

        if (isPy) {
            recordProxyBranch("py", source, siteKey);
            return pyLoader().proxyInvoke(param, getCurrentPyKey());
        }

        if (isApiPy) {
            recordProxyBranch("apiPy", source, siteKey);
            return pyLoader().proxyInvoke(param, getCurrentPyKey());
        }

        recordProxyBranch("jar", source, siteKey);
        return jarLoader().proxyInvoke(param);
    }

    private Object[] proxyBySiteKey(SourceBean source, String siteKey, Map<String, String> param) {
        if (TextUtils.isEmpty(siteKey)) return null;
        String api = source != null && siteKey.equals(source.getKey()) && source.getApi() != null ? source.getApi() : "";
        String ext = source != null ? source.getExt() : "";
        String jar = source != null ? source.getJar() : "";
        if (!isLiveSpiderApi(api)) {
            // 点播接口不是这份直播配置时，py/js 爬虫只在直播配置的站点里
            JsonObject live = liveSite(siteKey);
            if (live == null) return null;
            api = DefaultConfig.safeJsonString(live, "api", "");
            ext = DefaultConfig.safeJsonString(live, "ext", "");
            jar = DefaultConfig.safeJsonString(live, "jar", "");
        }
        if (!isLiveSpiderApi(api)) return null;
        try {
            if (api.contains(".py")) {
                pyLoader().setRecentPyKey(siteKey);
                currentLivePyKey = siteKey;
                currentLiveSpider = api;
                pyLoader().getSpider(siteKey, api, ext);
                return pyLoader().proxyInvoke(param, siteKey);
            }
            currentLiveSpider = api;
            jsLoader().getSpider(siteKey, api, ext, jar);
            return jsLoader().proxyInvoke(param);
        } catch (Throwable th) {
            LOG.e("echo-proxy siteKey spider: " + th.getMessage());
        }
        return null;
    }

    private Object[] proxyDirect(Map<String, String> param) {
        try {
            String url = param.get("url");
            if (TextUtils.isEmpty(url)) return null;
            url = URLDecoder.decode(url, "UTF-8");
            if (!url.startsWith("http://") && !url.startsWith("https://")) return null;
            if (!DefaultConfig.isVideoFormat(url)) return null;
            if (url.contains(".m3u8")) {
                param.put("url", url);
                param.put("go", "live");
                param.put("type", "m3u8");
                return Proxy.itv(param);
            }
            return null;
        } catch (Throwable th) {
            LOG.e("echo-proxy direct fallback error: " + th.getMessage());
            return null;
        }
    }

    private SourceBean getCurrentProxySource(Map<String, String> param) {
        String siteKey = param.get("siteKey");
        if (TextUtils.isEmpty(siteKey)) {
            siteKey = currentPlaySourceKey;
            if (!TextUtils.isEmpty(siteKey)) param.put("siteKey", siteKey);
        }
        SourceBean sourceBean = TextUtils.isEmpty(siteKey) ? null : getSource(siteKey);
        return sourceBean == null ? ApiConfig.get().getHomeSourceBean() : sourceBean;
    }

    public void setCurrentPlaySourceKey(String sourceKey) {
        currentPlaySourceKey = sourceKey == null ? "" : sourceKey;
    }

    private String getCurrentPyKey() {
        SourceBean sourceBean = getCurrentProxySource(new HashMap<String, String>());
        if (sourceBean.getApi().contains(".py")) {
            if (!sourceBean.getKey().equals(currentPyKey)) {
                currentPyKey = sourceBean.getKey();
                pyLoader().getSpider(currentPyKey, sourceBean.getApi(), sourceBean.getExt());
                pyLoader().setRecentPyKey(currentPyKey);
            }
            return currentPyKey;
        }
        return currentPyKey;
    }

    public JSONObject jsonExt(String key, LinkedHashMap<String, String> jxs, String url) {
        return jarLoader().jsonExt(key, jxs, url);
    }

    public JSONObject jsonExtMix(String flag, String key, String name, LinkedHashMap<String, HashMap<String, String>> jxs, String url) {
        return jarLoader().jsonExtMix(flag, key, name, jxs, url);
    }

    public interface LoadConfigCallback {
        void success();

        void error(String msg);
        void notice(String msg);
    }

    public interface FastParseCallback {
        void success(boolean parse, String url, Map<String, String> header);

        void fail(int code, String msg);
    }

    public SourceBean getSource(String key) {
        if (!sourceBeanList.containsKey(key)) {
            if ("push_agent".equals(key) || "push_fallback".equals(key)) {
                SourceBean sourceBean = new SourceBean();
                sourceBean.setKey(key);
                sourceBean.setName("push_fallback".equals(key) ? "直接播放 / 网页嗅探" : "推送");
                sourceBean.setType(-1);
                sourceBean.setPlayerType(-1);
                return sourceBean;
            }
            return null;
        }
        return sourceBeanList.get(key);
    }

    /** 保留配置顺序，隐藏站点也可能是接口专门提供的推送解析器。 */
    public List<SourceBean> getPushSourceBeanList() {
        List<SourceBean> sources = new ArrayList<>();
        for (SourceBean source : sourceBeanList.values()) {
            if (source.isPush()) sources.add(source);
        }
        return sources;
    }

    public SourceBean getPushSourceBean() {
        SourceBean legacy = sourceBeanList.get("push_agent");
        if (legacy != null) return legacy;
        List<SourceBean> sources = getPushSourceBeanList();
        return sources.isEmpty() ? getSource("push_agent") : sources.get(0);
    }

    public void setSourceBean(SourceBean sourceBean) {
        this.mHomeSource = sourceBean;
        Hawk.put(HawkConfig.HOME_API, sourceBean.getKey());
        String config = Hawk.get(HawkConfig.API_URL, "");
        if (config != null && !config.isEmpty()) {
            Hawk.put("api_home_" + MD5.string2MD5(config), sourceBean.getKey());
        }
    }

    public void setDefaultParse(ParseBean parseBean) {
        if (this.mDefaultParse != null)
            this.mDefaultParse.setDefault(false);
        this.mDefaultParse = parseBean;
        Hawk.put(HawkConfig.DEFAULT_PARSE, parseBean.getName());
        parseBean.setDefault(true);
    }

    public ParseBean getDefaultParse() {
        return mDefaultParse;
    }

    public List<SourceBean> getSourceBeanList() {
        return copySources();
    }
    public List<SourceBean> getSwitchSourceBeanList() {
        return copySources();
    }

    /**
     * 配置可能正在后台线程解析（冷启动读缓存、Node 接口合并站点），界面线程这时来拷贝
     * 会撞上 ConcurrentModificationException：撞上就重拷，几次都不行先给空表，解析完界面会再取。
     */
    private List<SourceBean> copySources() {
        for (int attempt = 0; attempt < 4; attempt++) {
            try {
                return new ArrayList<>(sourceBeanList.values());
            } catch (java.util.ConcurrentModificationException | ArrayIndexOutOfBoundsException | NullPointerException ignored) {
                Thread.yield();
            }
        }
        return new ArrayList<>();
    }

    private List<SourceBean> searchSourceBeanList;
    public List<SourceBean> getSearchSourceBeanList() {
        if(searchSourceBeanList.isEmpty()){
            LOG.i("echo-第一次getSearchSourceBeanList");
            searchSourceBeanList = new ArrayList<>();
            for (SourceBean bean : sourceBeanList.values()) {
                if (bean.isSearchable()) {
                    searchSourceBeanList.add(bean);
                }
            }
        }
        return searchSourceBeanList;
    }

    public List<ParseBean> getParseBeanList() {
        return parseBeanList;
    }

    public List<String> getVipParseFlags() {
        return vipParseFlags;
    }

    public SourceBean getHomeSourceBean() {
        return mHomeSource == null ? emptyHome : mHomeSource;
    }

    public List<LiveChannelGroup> getChannelGroupList() {
        return liveChannelGroupList;
    }

    /** 当前点播接口自带的 lives，没有返回 null */
    public JsonArray getConfigLives() {
        return configLives;
    }

    public List<IJKCode> getIjkCodes() {
        return ijkCodes;
    }

    public IJKCode getCurrentIJKCode() {
        String codeName = Hawk.get(HawkConfig.IJK_CODEC, "硬解码");
        return getIJKCodec(codeName);
    }

    public IJKCode getIJKCodec(String name) {
        for (IJKCode code : ijkCodes) {
            if (code.getName().equals(name))
                return code;
        }
        return ijkCodes.get(0);
    }

    String clanToAddress(String lanLink) {
        if (lanLink.startsWith("clan://localhost/")) {
            return lanLink.replace("clan://localhost/", ControlManager.get().getAddress(true) + "file/");
        } else {
            String link = lanLink.substring(7);
            int end = link.indexOf('/');
            return "http://" + link.substring(0, end) + "/file/" + link.substring(end + 1);
        }
    }

    String clanContentFix(String lanLink, String content) {
        String fix = lanLink.substring(0, lanLink.indexOf("/file/") + 6);
        return content.replace("clan://localhost/", fix).replace("file://", fix);
    }

    String fixContentPath(String url, String content) {
        if (content.contains("\"./") || content.contains("\"../")) {
            url=url.replace("file://","clan://localhost/");
            if(!url.startsWith("http") && !url.startsWith("clan://")){
                url = "http://" + url;
            }
            if(url.startsWith("clan://"))url=clanToAddress(url);
            content = content.replace("../", MediaUriResolver.resolve(url, "../"));
            content = content.replace("./", MediaUriResolver.resolve(url, "./"));
        }
        return content;
    }

    public Map<String,String> getMyHost() {
        return myHosts;
    }

    private void loadProxyRules(JsonObject infoJson) {
        if (!infoJson.has("proxy")) {
            OkGoHelper.setProxyList(null);
            return;
        }
        try {
            OkGoHelper.setProxyList(ProxyRule.arrayFrom(infoJson.get("proxy")));
        } catch (Throwable th) {
            th.printStackTrace();
            OkGoHelper.setProxyList(null);
        }
    }

    /**
     * 直播 JSON 自带的 proxy：旧版只在点播 parseJson 加载，直播配置
     * 里的规则永远不生效（真机代理规则 0 条）。这里只替换直播那份，
     * 与点播规则合并生效（点播在前不被覆盖，见 OkGoHelper 双表）；
     * 直播配置没带 proxy 就只清直播那份，点播规则保留。
     */
    private void loadLiveProxyRules(JsonObject infoJson) {
        if (infoJson == null || !infoJson.has("proxy")) {
            OkGoHelper.setLiveProxyList(null);
            return;
        }
        try {
            OkGoHelper.setLiveProxyList(ProxyRule.arrayFrom(infoJson.get("proxy")));
        } catch (Throwable th) {
            th.printStackTrace();
            OkGoHelper.setLiveProxyList(null);
        }
    }

    public void clearJarLoader()
    {
        if (jarLoader != null) jarLoader.clear();
    }

    private void addSuperParse()
    {
        ParseBean superPb = new ParseBean();
        superPb.setName("超级解析");
        superPb.setUrl("SuperParse");
        superPb.setExt("");
        superPb.setType(4);
        parseBeanList.add(0, superPb);
    }

    public void clearLoader(){
        if (jarLoader != null) jarLoader.clear();
        if (pyLoader != null) pyLoader.clear();
        if (jsLoader != null) jsLoader.clear();
        synchronized (warmedSearchSpiderKeys) {
            warmedSearchSpiderKeys.clear();
        }
    }

    public void clearSpiderCache() {
        currentPyKey = "";
        currentLivePyKey = "";
        currentLiveSpider = "";
        // 切换接口不许把 dex 加载器和爬虫实例全销毁：切回去又要重载 jar、
        // 重跑 Init、重初始化爬虫，就是切换迟钝。加载器按 jar 内容缓存、
        // 爬虫按 api+ext 缓存（见 JarLoader/JsLoader/pyLoader），
        // 同定义复用、不同 ext 自然新建，不串源。
        synchronized (warmedSearchSpiderKeys) {
            warmedSearchSpiderKeys.clear();
        }
    }
}
