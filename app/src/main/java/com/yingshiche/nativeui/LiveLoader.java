package com.yingshiche.nativeui;

import android.net.Uri;
import android.util.Log;
import android.text.TextUtils;
import android.util.Base64;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.LiveChannelGroup;
import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.OkGoHelper;
import com.github.tvbox.osc.util.live.TxtSubscribe;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.orhanobut.hawk.Hawk;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 直播源加载，照现版 A 的 LiveRepository 逻辑搬到原生层：
 * loadLiveConfig 只登记 lives，core 的 loadLiveApi 只造一个占位分组
 * （组名就是订阅地址、频道为空），必须再把订阅正文拉回来
 * 经 TxtSubscribe 解析、ApiConfig.loadLives 落成分组/频道。
 * 原生版第一版漏了这一步，真机就只剩一个写着 m3u 地址的空胶囊。
 *
 * 全部阻塞调用，放后台线程。
 */
final class LiveLoader {
    private LiveLoader() {}

    private static final String TAG = "LiveLoader";
    // load/switch 共用 ApiConfig 全局分组与直播源序号：串行执行，
    // 连点切源/刷新与切源并发时后者排队等前者完，不再互相踩分组。
    private static final Object LOAD_LOCK = new Object();
    // 最近一次订阅拉取失败原因（LOAD_LOCK 内读写），回填到界面错误文案，
    // 不再异常全吞只剩一句「没有返回频道」无从定位。
    private static String lastFetchError = "";

    static final class Result {
        List<LiveChannelGroup> groups = new ArrayList<>();
        List<String> variantNames = new ArrayList<>();
        int variantIndex = 0;
        String logoTemplate = "";
        // 配置节目单地址照原版 A：接口 lives 自带 epg，手动直播源条目
        // epg 优先覆盖它，作为 configEpg 进 LiveEpgNative.address()；
        // configEpg 空时才读订阅 x-tvg-url（Hawk EPG_URL 整串不拆），
        // 再空落默认 diyp。
        String configEpg = "";
        String error = "";
    }

    /** 首次加载：拉直播配置 → 占位分组则拉订阅正文解析。 */
    static Result load() { return load(false); }

    /** force=true（刷新接口）绕过直播配置缓存与订阅正文缓存真重拉
     *  （照原版 A useCache=!force）；联网失败回旧缓存不刷没。 */
    // 同钥匙加载单飞：首页预加载与进直播页同源同 force 时后者
    // 直接等前者结果，不再排队进 LOAD_LOCK 把整份配置+订阅
    // 再拉一遍（锁内最长等配置回调，排队就是双倍等待）。
    private static final Object INFLIGHT_LOCK = new Object();
    private static String inflightKey = null;
    private static Result inflightResult = null;
    private static boolean inflightDone = false;

    private static String loadKey(boolean force) {
        String live = "", api = "", cur = "", rev = "";
        try {
            live = Hawk.get(HawkConfig.LIVE_API_URL, "");
            api = Hawk.get(HawkConfig.API_URL, "");
            cur = Hawk.get("mobile_live_current", "");
            Object rv = Hawk.get("mobile_live_revision", "");
            rev = rv == null ? "" : String.valueOf(rv);
        } catch (Throwable ignored) {}
        return (force ? "F|" : "N|") + live + "|" + api + "|" + cur + "|" + rev;
    }

    static Result load(boolean force) {
        String key = loadKey(force);
        synchronized (INFLIGHT_LOCK) {
            if (key.equals(inflightKey) && !inflightDone) {
                long deadline = System.currentTimeMillis() + 45_000;
                while (!inflightDone && key.equals(inflightKey)) {
                    long remain = deadline - System.currentTimeMillis();
                    if (remain <= 0) break;
                    try { INFLIGHT_LOCK.wait(remain); }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (inflightDone && key.equals(inflightKey)
                        && inflightResult != null) {
                    return inflightResult;
                }
            }
            inflightKey = key;
            inflightResult = null;
            inflightDone = false;
        }
        Result r;
        try {
            synchronized (LOAD_LOCK) {
                r = new Result();
                String err = loadConfig(force);
                if (err != null) {
                    r.error = err;
                } else {
                    fillFromCurrent(r, force);
                }
            }
        } catch (Throwable th) {
            r = new Result();
            r.error = "直播加载失败，按「刷新接口」重试，或换个直播源。";
        }
        synchronized (INFLIGHT_LOCK) {
            if (key.equals(inflightKey)) {
                inflightResult = r;
                inflightDone = true;
                INFLIGHT_LOCK.notifyAll();
            }
        }
        return r;
    }

    private static volatile String preloadedKey = "";

    /** 首页就绪后空闲预加载：首次进直播直接命中内存/磁盘缓存，
     *  不再进页才开始拉配置+订阅。每个直播地址只预加载一次，
     *  与进页加载共用 LOAD_LOCK 串行，不会互相踩分组。 */
    static void preload() {
        String live = "";
        String api = "";
        try {
            live = Hawk.get(HawkConfig.LIVE_API_URL, "");
            api = Hawk.get(HawkConfig.API_URL, "");
        } catch (Throwable ignored) {}
        final String key = (live == null ? "" : live) + "|" + (api == null ? "" : api);
        if (key.equals("|") || key.equals(preloadedKey)) return;
        preloadedKey = key;
        new Thread(() -> {
            boolean ok = false;
            try {
                Result r = load();
                ok = r != null && TextUtils.isEmpty(r.error)
                        && r.groups != null && !r.groups.isEmpty();
            } catch (Throwable th) {
                Log.w(TAG, "live preload failed", th);
            }
            // 预加载失败（报错/无频道/异常）清掉标记，下次 preload 可重试；
            // 旧版失败也算已预加载，网络抖一下整个进程都不再预热。
            // 只清自己这把钥匙：期间换了直播地址标记已是新钥匙，不误清。
            if (!ok && key.equals(preloadedKey)) preloadedKey = "";
        }, "live-preload").start();
    }

    /** 多直播源切换：选 lives[] 的另一项重新走 loadLiveApi + 拉正文。 */
    static Result switchVariant(int index) {
        synchronized (LOAD_LOCK) {
            return switchVariantLocked(index);
        }
    }

    private static Result switchVariantLocked(int index) {
        Result r = new Result();
        JsonArray list = liveGroupList();
        if (index < 0 || index >= list.size()) { r.error = "这个直播源不存在，换一个看看。"; return r; }
        ApiConfig.setLiveGroupIndex(index);
        try {
            ApiConfig.get().loadLiveApi(list.get(index).getAsJsonObject());
        } catch (Throwable th) {
            Log.e(TAG, "switchVariant failed", th);
            r.error = "直播源切换失败，换一个看看。（" + brief(th) + "）";
            return r;
        }
        fillFromCurrent(r, true);
        if (r.groups.isEmpty() && TextUtils.isEmpty(r.error)) r.error = "这个直播源没有解析出频道，换一个看看。";
        return r;
    }

    private static void fillFromCurrent(Result r, boolean force) {
        JsonObject obj = currentLivesObject();
        initLiveJar(obj);
        r.variantNames = variantNames();
        r.variantIndex = ApiConfig.getLiveGroupIndex();
        if (obj != null) {
            if (obj.has("logo")) {
                try { r.logoTemplate = obj.get("logo").getAsString(); } catch (Throwable ignored) {}
            }
            if (obj.has("epg")) {
                try { r.configEpg = obj.get("epg").getAsString(); } catch (Throwable ignored) {}
            }
        }
        // 手动直播源条目的 epg/logo（设置-直播配置填的）优先于接口 lives 自带：
        // 之前只存了订阅地址、没这两字段，订阅没带 x-tvg-url 时节目单只剩默认源查不到。
        org.json.JSONObject entry = Prefs.currentLiveEntry();
        // 手动条目只在它正是当前直播地址时生效：切到接口自带/
        // 接口 variant 后条目还留着，无条件套用会把手动源的
        // epg/logo/UA 串到接口源上（与 manualLiveUa 同口径）。
        if (entry != null) {
            String live = "";
            try { live = Hawk.get(HawkConfig.LIVE_API_URL, ""); } catch (Throwable ignored) {}
            if (live == null || !live.trim().equals(entry.optString("url").trim())) {
                entry = null;
            }
        }
        String liveUa = "";
        if (entry != null) {
            if (!entry.optString("epg").isEmpty()) r.configEpg = entry.optString("epg");
            if (!entry.optString("logo").isEmpty()) r.logoTemplate = entry.optString("logo");
            // 手动源填的 UA 加载订阅正文时也要带：之前只在播放时带，
            // 探测/保存能过、正式加载被源站按 UA 拦下就是丢在这里。
            liveUa = entry.optString("ua").trim();
        }
        if (liveUa.isEmpty() && obj != null) {
            try {
                if (obj.has("ua")) liveUa = obj.get("ua").getAsString().trim();
                else if (obj.has("header") && obj.get("header").isJsonObject()) {
                    com.google.gson.JsonObject h = obj.getAsJsonObject("header");
                    if (h.has("User-Agent")) liveUa = h.get("User-Agent").getAsString().trim();
                    else if (h.has("user-agent")) liveUa = h.get("user-agent").getAsString().trim();
                }
            } catch (Throwable th) {
                Log.w(TAG, "read lives ua failed", th);
            }
        }
        // 设置自填节目单地址（native_user_epg_url，对应原版手动条目 epg）
        // 由 LiveEpgNative.session 作为 configEpg 传入，不回填这里。
        List<LiveChannelGroup> groups = new ArrayList<>(ApiConfig.get().getChannelGroupList());
        if (isPlaceholder(groups)) {
            groups = loadProxyLives(groups.get(0).getGroupName(), liveUa, force);
            if (groups == null) {
                r.error = "直播源没有返回频道，检查接口或稍后重试。"
                        + (lastFetchError.isEmpty() ? "" : "（" + lastFetchError + "）");
                return;
            }
        }
        // 只留有频道的分组；组名是地址的占位分组绝不进界面。
        for (LiveChannelGroup g : groups) {
            if (g.getLiveChannels() != null && !g.getLiveChannels().isEmpty()
                    && !isUrlName(g.getGroupName())) {
                r.groups.add(g);
            }
        }
        if (r.groups.isEmpty()) r.error = "当前直播源没有解析出频道，换个直播源或检查接口。";
    }

    /** core 占位分组：只有一个分组、没频道、组名是订阅地址。 */
    private static boolean isPlaceholder(List<LiveChannelGroup> groups) {
        if (groups.size() != 1) return false;
        LiveChannelGroup g = groups.get(0);
        boolean empty = g.getLiveChannels() == null || g.getLiveChannels().isEmpty();
        return empty && isUrlName(g.getGroupName());
    }

    private static boolean isUrlName(String name) {
        return name != null && (name.startsWith("http://") || name.startsWith("https://"));
    }

    /** 当前手动直播源条目的 UA（顶层拉取用）：条目地址须与当前直播
     *  地址一致才带，接口自带直播时不把手动 UA 漏给点播配置地址。 */
    private static String manualLiveUa() {
        try {
            org.json.JSONObject entry = Prefs.currentLiveEntry();
            if (entry == null) return "";
            String live = Hawk.get(HawkConfig.LIVE_API_URL, "");
            if (live == null || !live.trim().equals(entry.optString("url").trim())) {
                return "";
            }
            return entry.optString("ua").trim();
        } catch (Throwable th) {
            return "";
        }
    }

    private static String loadConfig(boolean force) {
        final String[] error = new String[1];
        final boolean[] done = new boolean[1];
        final Object lock = new Object();
        // 刷新接口 force 真绕直播配置缓存联网拉（旧版恒 useCache=true，
        // 配置缓存无过期、永不联网，刷新是假刷新）；失败 core 回旧缓存。
        // 顶层手动源带条目 UA，与探测保存同口径。
        ApiConfig.get().loadLiveConfig(!force, manualLiveUa(),
                new ApiConfig.LoadConfigCallback() {
                    @Override public void success() {
                        synchronized (lock) { done[0] = true; lock.notifyAll(); }
                    }
                    @Override public void error(String msg) {
                        synchronized (lock) {
                            done[0] = true;
                            error[0] = "-1".equals(msg) ? "还没填接口。回首页到「设置」填接口地址后再来。"
                                    : "直播加载失败，回首页检查接口地址后重试。（" + msg + "）";
                            lock.notifyAll();
                        }
                    }
                    @Override public void notice(String msg) {}
                });
        synchronized (lock) {
            // 必须等本次回调：旧版只要已有旧分组就不等，直接拿上个源的
            // 分组当新源结果（切源/换接口后频道还是旧的即此）。
            // 等待窗与拉取预算对齐：订阅多路拉取 30 秒封顶，
            // 给 40 秒（含解析）；旧版 65 秒持锁等，切换/进页
            // 全排在锁后。超时明说失败，绝不拿旧分组冒充。
            long deadline = System.currentTimeMillis() + 40_000;
            while (!done[0]) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    Log.e(TAG, "loadLiveConfig timeout");
                    return "直播加载超时，检查网络或接口地址后重试。";
                }
                try { lock.wait(remain); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "直播加载被中断，请重试。";
                }
            }
        }
        return error[0];
    }

    private static JsonArray liveGroupList() {
        try {
            JsonArray list = Hawk.get(HawkConfig.LIVE_GROUP_LIST, new JsonArray());
            return list == null ? new JsonArray() : list;
        } catch (Throwable th) {
            return new JsonArray();
        }
    }

    private static JsonObject currentLivesObject() {
        JsonArray list = liveGroupList();
        int pos = ApiConfig.getLiveGroupIndex();
        if (pos < 0 || pos >= list.size()) return null;
        try { return list.get(pos).getAsJsonObject(); } catch (Throwable th) { return null; }
    }

    private static List<String> variantNames() {
        JsonArray list = liveGroupList();
        List<String> names = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            String name = "";
            try { name = list.get(i).getAsJsonObject().get("name").getAsString(); } catch (Throwable ignored) {}
            names.add(TextUtils.isEmpty(name) ? "直播源" + (i + 1) : name);
        }
        return names;
    }

    /** type=3 时把直播 spider 设为当前（照 A 版 initLiveJar）。 */
    private static void initLiveJar(JsonObject obj) {
        if (obj == null) return;
        String type = "0";
        try { type = obj.get("type").getAsString(); } catch (Throwable ignored) {}
        if (!"3".equals(type)) return;
        String jar = "";
        try {
            if (obj.has("jar")) {
                jar = obj.get("jar").getAsString();
            } else if (obj.has("api")) {
                String api = obj.get("api").getAsString();
                String ext = "";
                if (obj.has("ext")) {
                    if (obj.get("ext").isJsonObject() || obj.get("ext").isJsonArray()) {
                        ext = obj.get("ext").toString();
                    } else {
                        ext = DefaultConfig.safeJsonString(obj, "ext", "");
                    }
                }
                jar = TextUtils.isEmpty(ext) ? api : api + "?extend=" + ext;
            }
        } catch (Throwable ignored) {}
        if (!TextUtils.isEmpty(jar)) {
            try { ApiConfig.get().setLiveJar(jar); } catch (Throwable ignored) {}
        }
    }

    /** 占位地址解出订阅正文，TxtSubscribe 解析成分组/频道。 */
    private static List<LiveChannelGroup> loadProxyLives(String proxyUrl, String ua,
                                                         boolean force) {
        lastFetchError = "";
        // 订阅正文磁盘缓存优先：接口 lives 占位分组每次进直播都要
        // 现拉 m3u（bit.ly 跳 raw 本地实测 3 秒起，电视死路由更久），
        // 这是首次进直播慢的大头。缓存命中立即出频道，后台刷新
        // 只写缓存文件供下次用，不动当前分组；刷新接口/切源 force 真拉。
        // 本地代理/py 爬虫正文含本机端口链接，不缓存，照旧现拉
        boolean cacheable = proxyUrl != null
                && (proxyUrl.startsWith("http://") || proxyUrl.startsWith("https://"))
                && !proxyUrl.contains("127.0.0.1") && !proxyUrl.contains("localhost");
        java.io.File cache = cacheable ? subscriptionCacheFile(proxyUrl, ua) : null;
        String body = null;
        if (!force && cache != null && cache.exists()) {
            body = readTextFile(cache);
            if (!isSubscriptionBody(body)) body = null;
            else refreshSubscriptionCacheAsync(proxyUrl, ua, cache);
        }
        if (body == null) {
            body = liveSourceBody(proxyUrl, ua);
            if (isSubscriptionBody(body)) {
                writeTextFileAtomic(cache, body);
            } else if (cache != null && cache.exists()) {
                // 刷新/切源真拉失败或拉回错误页：回订阅旧缓存，
                // 不把已有频道刷没（缓存文件也不被坏正文覆盖）。
                String cached = readTextFile(cache);
                if (isSubscriptionBody(cached)) body = cached;
            }
        }
        if (TextUtils.isEmpty(body)) return null;
        String headerEpg = headerEpg(body);
        // 无条件写（空也写）：旧版订阅没带 x-tvg-url 时不写，
        // 上一个源的 EPG 地址残留在 Hawk 里被当成本源的先试一轮。
        try { Hawk.put(HawkConfig.EPG_URL, headerEpg); } catch (Throwable ignored) {}
        ApiConfig.get().loadLives(TxtSubscribe.parseToJsonArray(localLinkFix(body)));
        List<LiveChannelGroup> groups = new ArrayList<>(ApiConfig.get().getChannelGroupList());
        return groups.isEmpty() ? null : groups;
    }

    private static java.io.File subscriptionCacheFile(String proxyUrl, String ua) {
        try {
            String key = proxyUrl + "|" + (ua == null ? "" : ua);
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b));
            return new java.io.File(
                    com.github.tvbox.osc.base.App.getInstance().getFilesDir(),
                    "live_sub_" + hex);
        } catch (Throwable th) {
            return null;
        }
    }

    private static final Object CACHE_WRITE_LOCK = new Object();
    private static final java.util.Set<String> REFRESHING =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    private static String readTextFile(java.io.File f) {
        // 41：与并发写 rename 的删旧窗口撞上时文件短暂不存在，
        // 重试一次再判无缓存，不误走全量联网
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (!f.isFile()) {
                    if (attempt == 0) Thread.sleep(30);
                    continue;
                }
                if (f.length() > 32L * 1024 * 1024) return null;
                byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } catch (Throwable th) {
                if (attempt == 1) return null;
            }
        }
        return null;
    }

    private static void writeTextFileAtomic(java.io.File f, String body) {
        if (f == null || body == null) return;
        // 后台刷新与强制加载可并发写同一缓存：旧版共用一个 .tmp
        // 名互相截断、rename 失败还直接覆盖正文件写半截，缓存
        // 就此写坏。现写锁串行 + 唯一 tmp 名，rename 失败只删
        // tmp 保留旧缓存，绝不直写正文件。
        synchronized (CACHE_WRITE_LOCK) {
            java.io.File tmp = new java.io.File(f.getParentFile(),
                    f.getName() + "." + Thread.currentThread().getId()
                            + "." + System.nanoTime() + ".tmp");
            try {
                java.nio.file.Files.write(tmp.toPath(),
                        body.getBytes(StandardCharsets.UTF_8));
                if (!tmp.renameTo(f)) {
                    // 目标已存在时部分文件系统 rename 不覆盖：删旧再改名
                    if (f.exists()) f.delete();
                    if (!tmp.renameTo(f)) tmp.delete();
                }
                trimSubscriptionCache(f);
            } catch (Throwable th) {
                try { tmp.delete(); } catch (Throwable ignored) {}
                Log.w(TAG, "write live subscription cache failed", th);
            }
        }
    }

    /** 41：订阅缓存只增不清理修复——live_sub_* 每换一个源/UA
     *  多一份文件永不删。写后修剪：保留最新 8 份、总量 64MB，
     *  当前文件不删；过期 .tmp（1 小时前）一并清。调用方已持写锁。 */
    private static void trimSubscriptionCache(java.io.File keep) {
        try {
            java.io.File dir = keep.getParentFile();
            if (dir == null) return;
            java.io.File[] files = dir.listFiles(
                    (d, n) -> n.startsWith("live_sub_"));
            if (files == null) return;
            long now = System.currentTimeMillis();
            java.util.List<java.io.File> caches = new java.util.ArrayList<>();
            for (java.io.File f : files) {
                if (f.getName().endsWith(".tmp")) {
                    if (now - f.lastModified() > 3600_000L) f.delete();
                } else {
                    caches.add(f);
                }
            }
            caches.sort((a, b) -> Long.compare(
                    b.lastModified(), a.lastModified()));
            long total = 0;
            int kept = 0;
            for (java.io.File f : caches) {
                total += f.length();
                kept++;
                boolean isKeep = f.getAbsolutePath()
                        .equals(keep.getAbsolutePath());
                if (!isKeep && (kept > 8 || total > 64L * 1024 * 1024))
                    f.delete();
            }
        } catch (Throwable ignored) {}
    }

    /** 缓存命中后的后台刷新：10 分钟内刷过就跳过；只写文件，
     *  不碰 ApiConfig 分组，绝不与当前界面/换台抢状态。 */
    private static void refreshSubscriptionCacheAsync(String proxyUrl, String ua,
                                                      java.io.File cache) {
        if (cache == null) return;
        long age = System.currentTimeMillis() - cache.lastModified();
        if (age >= 0 && age < 10 * 60_000L) return;
        // 同一缓存只允许一个后台刷新在途，连进直播不叠线程抢写
        if (!REFRESHING.add(cache.getAbsolutePath())) return;
        new Thread(() -> {
            try {
                String fresh = liveSourceBody(proxyUrl, ua);
                if (isSubscriptionBody(fresh)) writeTextFileAtomic(cache, fresh);
            } catch (Throwable th) {
                Log.w(TAG, "refresh live subscription cache failed", th);
            } finally {
                REFRESHING.remove(cache.getAbsolutePath());
            }
        }, "live-sub-refresh").start();
    }

    /** m3u 头上的节目单地址：x-tvg-url / url-tvg / tvg-url，整份列表共用。
     *  旧版只扫前 4096 字符且只认双引号：#EXTM3U 行带一长串属性时
     *  x-tvg-url 被挤出 4K 窗口、单引号/无引号写法直接漏掉，订阅
     *  节目单地址整路丢失。现扫前 64K（首行 #EXTM3U 超长则扫完整行，
     *  上限 512K），大小写不敏感，双引号/单引号/无引号都认，
     *  等号两侧可有空格；无引号值以空白为界，逗号双地址原样保留
     *  交 LiveEpgNative 按 ",http" 拆。键优先级 x-tvg-url > url-tvg
     *  > tvg-url（tvg-url 是 x-tvg-url 的子串，前置边界防误匹配）。 */
    private static final java.util.regex.Pattern[] HEADER_EPG_PATTERNS = {
            java.util.regex.Pattern.compile(
                    "(?i)(?<![\\w-])x-tvg-url\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"']+))"),
            java.util.regex.Pattern.compile(
                    "(?i)(?<![\\w-])url-tvg\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"']+))"),
            java.util.regex.Pattern.compile(
                    "(?i)(?<![\\w-])tvg-url\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"']+))"),
    };

    private static String headerEpg(String body) {
        if (TextUtils.isEmpty(body)) return "";
        int scan = Math.min(body.length(), 64 * 1024);
        int firstNl = body.indexOf('\n');
        if (firstNl > scan && body.substring(0, Math.min(firstNl, 512 * 1024))
                .toUpperCase(java.util.Locale.ROOT).contains("#EXTM3U")) {
            scan = Math.min(firstNl, 512 * 1024);
        }
        String head = body.substring(0, scan);
        for (java.util.regex.Pattern pattern : HEADER_EPG_PATTERNS) {
            java.util.regex.Matcher m = pattern.matcher(head);
            if (m.find()) {
                String v = m.group(1) != null ? m.group(1)
                        : m.group(2) != null ? m.group(2) : m.group(3);
                v = v == null ? "" : v.trim();
                while (v.endsWith(",")) v = v.substring(0, v.length() - 1).trim();
                if (!v.isEmpty()) return v;
            }
        }
        return "";
    }

    /** 一条直播源的订阅正文（照 A 版 liveSourceBody）。 */
    private static String liveSourceBody(String proxyUrl, String ua) {
        Uri uri;
        try { uri = Uri.parse(proxyUrl); } catch (Throwable th) { return null; }
        String host = uri.getHost() == null ? "" : uri.getHost();
        if ("127.0.0.1".equals(host) || "localhost".equals(host)) {
            String path = uri.getPath() == null ? "" : uri.getPath();
            if (path.startsWith("/proxy")) {
                // do=live 只是把订阅地址塞进 ext，本机代理没有这个动作，直接解 ext
                if ("live".equals(uri.getQueryParameter("do"))) return extSourceBody(uri, ua);
                return proxyBody(uri);
            }
            // 127.0.0.1:5266/iptv.m3u 这类本地服务地址：直接拉，拉到 m3u/txt 就用；
            // 拉不到或不是订阅正文，再问 py 爬虫要订阅（照 A 版）。
            String body = fetchText(proxyUrl, ua);
            if (isSubscriptionBody(body)) return body;
            String spider = spiderPlaylist();
            return TextUtils.isEmpty(spider) ? body : spider;
        }
        return extSourceBody(uri, ua);
    }

    /** 正文像不像订阅：与竞速胜出校验同一口径（m3u/txt/json 特征，
     *  HTML 错误页不算），见 OkGoHelper.isLiveSubscriptionBody。 */
    static boolean isSubscriptionBody(String body) {
        return OkGoHelper.isLiveSubscriptionBody(body);
    }

    /** ext 参数里的真实直播源地址，py/js 走 spider.liveContent，其余直接拉。 */
    private static String extSourceBody(Uri uri, String ua) {
        String ext = uri.getQueryParameter("ext");
        if (TextUtils.isEmpty(ext)) {
            // 非本地直连地址（占位组名就是远程 m3u/txt）：直接拉它本身。
            String url = uri.toString();
            return isUrlName(url) ? fetchText(url, ua) : null;
        }
        String url = decodeExt(ext);
        String lower = url.trim().toLowerCase();
        if (!lower.startsWith("http://") && !lower.startsWith("https://")
                && !lower.startsWith("rtsp://") && !lower.startsWith("rtmp://")
                && !lower.startsWith("rtp://")) {
            return null;
        }
        if (!url.contains(".py") && !url.contains(".js")) return fetchText(url, ua);
        return withTimeout(ApiConfig.get().getLiveConnectTimeoutSeconds(),
                () -> ApiConfig.get().getLiveCSP(url).liveContent(url));
    }

    /** ext 一般是 base64 的地址，个别配置直接写地址。 */
    private static String decodeExt(String ext) {
        if (ext.startsWith("http")) return ext;
        try {
            return new String(Base64.decode(ext,
                    Base64.DEFAULT | Base64.URL_SAFE | Base64.NO_WRAP), StandardCharsets.UTF_8);
        } catch (Throwable th) {
            Log.w(TAG, "decode ext failed", th);
            return "";
        }
    }

    private static String proxyBody(Uri uri) {
        Map<String, String> params = new LinkedHashMap<>();
        for (String name : uri.getQueryParameterNames()) {
            String v = uri.getQueryParameter(name);
            params.put(name, v == null ? "" : v);
        }
        try { return readProxy(ApiConfig.get().proxyLocal(params)); }
        catch (Throwable th) { Log.e(TAG, "proxy live failed", th); lastFetchError = brief(th); return null; }
    }

    /** 本地端口型直播源：让配置里的 py 爬虫用 type=link 出整份订阅。 */
    private static String spiderPlaylist() {
        for (String key : ApiConfig.get().getPySiteKeys()) {
            Map<String, String> params = new HashMap<>();
            params.put("do", "py");
            params.put("siteKey", key);
            params.put("type", "link");
            String body;
            try { body = readProxy(ApiConfig.get().proxyLocal(params)); }
            catch (Throwable th) { Log.w(TAG, "spider playlist failed " + key, th); continue; }
            if (body != null && body.contains("#EXTM3U")) return body;
        }
        return null;
    }

    /** 爬虫代理返回 [code, mime, body]，只要正文。 */
    private static String readProxy(Object[] result) {
        if (result == null || result.length < 3) return null;
        Object data = result[2];
        String body = null;
        try {
            if (data instanceof InputStream) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                try (InputStream in = (InputStream) data) {
                    while ((n = in.read(buf)) > 0) {
                        if (out.size() + n > 32 * 1024 * 1024) return null;
                        out.write(buf, 0, n);
                    }
                }
                body = out.toString("UTF-8");
            } else if (data instanceof byte[]) {
                body = new String((byte[]) data, StandardCharsets.UTF_8);
            } else if (data instanceof String) {
                body = (String) data;
            }
        } catch (Throwable th) {
            Log.e(TAG, "read proxy body failed", th);
            lastFetchError = brief(th);
        }
        return TextUtils.isEmpty(body) ? null : body;
    }

    static String fetchText(String url) { return fetchText(url, null); }

    static String fetchText(String url, String ua) {
        try {
            return OkGoHelper.fetchLiveText(url,
                    ua == null || ua.trim().isEmpty() ? null : ua.trim());
        } catch (Throwable th) {
            Log.e(TAG, "fetch live text failed: " + url, th);
            lastFetchError = brief(th);
            return null;
        }
    }

    private static String brief(Throwable th) {
        String m = th == null ? "" : th.getMessage();
        if (m == null || m.trim().isEmpty()) {
            m = th == null ? "未知错误" : th.getClass().getSimpleName();
        }
        m = m.trim();
        return m.length() > 120 ? m.substring(0, 120) : m;
    }

    /** 爬虫按默认 9978 拼的本地代理地址换成实际端口。 */
    private static String localLinkFix(String body) {
        String address = "";
        try { address = ControlManager.get().getAddress(true); } catch (Throwable ignored) {}
        if (address == null) address = "";
        address = address.trim();
        while (address.endsWith("/")) address = address.substring(0, address.length() - 1);
        if (address.isEmpty() || "http://127.0.0.1:9978".equals(address)) return body;
        return body.replace("http://127.0.0.1:9978", address);
    }

    private static String withTimeout(int seconds, Callable<String> call) {
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<String> f = exec.submit(call);
            return f.get(Math.max(5, seconds), TimeUnit.SECONDS);
        } catch (Throwable th) {
            Log.e(TAG, "live spider timeout/failed", th);
            lastFetchError = brief(th);
            return null;
        } finally {
            exec.shutdownNow();
        }
    }
}
