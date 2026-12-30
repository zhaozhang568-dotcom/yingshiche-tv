package com.github.tvbox.osc.viewmodel;

import com.github.tvbox.osc.util.BoundedBody;

import android.text.TextUtils;

import android.util.Base64;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

import com.github.catvod.net.OkHttp;
import com.github.catvod.crawler.Spider;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.bean.AbsJson;
import com.github.tvbox.osc.bean.AbsSortJson;
import com.github.tvbox.osc.bean.AbsSortXml;
import com.github.tvbox.osc.bean.AbsXml;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.MovieSort;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.player.thirdparty.RemoteTVBox;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.MD5;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.Response;
import com.lzy.okgo.request.GetRequest;
import com.orhanobut.hawk.Hawk;
import com.thoughtworks.xstream.XStream;
import com.thoughtworks.xstream.io.xml.DomDriver;

import org.greenrobot.eventbus.EventBus;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;


import java.io.IOException;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Call;

/**
 * @author pj567
 * @date :2020/12/18
 * @description:
 */
public class SourceViewModel extends ViewModel {
    private static final String PUSH_AGENT = "push_agent";
    private static final String PUSH_FALLBACK = "push_fallback";
    private static final String PUSH_HEADERS_MARKER = "@Headers=";
    private static final String PUSH_DIRECT_FLAG = "直连";
    private static final String PUSH_SNIFF_FLAG = "嗅探";

    public MutableLiveData<AbsSortXml> sortResult;
    public MutableLiveData<AbsXml> listResult;
    public MutableLiveData<AbsXml> searchResult;
    public MutableLiveData<AbsXml> quickSearchResult;
    public MutableLiveData<AbsXml> detailFallbackSearchResult;
    public MutableLiveData<AbsXml> detailResult;
    public MutableLiveData<JSONObject> actionResult;
    public MutableLiveData<JSONObject> playResult;
    public Gson gson;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger playRequestSeq = new AtomicInteger();
    private boolean resolvePushDetails = true;

    /** 移动端在选中 push:// 集时跳转详情，避免混合线路被整体改成推送源。 */
    public void setResolvePushDetails(boolean resolve) {
        resolvePushDetails = resolve;
    }

    public SourceViewModel() {
        sortResult = new MutableLiveData<>();
        listResult = new MutableLiveData<>();
        searchResult = new MutableLiveData<>();
        quickSearchResult = new MutableLiveData<>();
        detailFallbackSearchResult = new MutableLiveData<>();
        detailResult = new MutableLiveData<>();
        actionResult = new MutableLiveData<>();
        playResult = new MutableLiveData<>();
        gson=new Gson();
    }

    private static String sourceName(SourceBean sourceBean) {
        return sourceBean == null ? "null" : sourceBean.getName();
    }

    private static void trace(String flow, SourceBean sourceBean, String phase, String detail) {
        LOG.trace(flow, sourceBean == null ? null : sourceBean.getKey(), sourceName(sourceBean), phase, detail);
    }

    private static String safe(String value) {
        return value == null ? "null" : value;
    }

    private static String summarizeSort(AbsSortXml data) {
        if (data == null) return "result=null";
        StringBuilder out = new StringBuilder();
        int classCount = data.classes == null || data.classes.sortList == null ? 0 : data.classes.sortList.size();
        int listCount = data.list == null || data.list.videoList == null ? 0 : data.list.videoList.size();
        int homeCount = data.videoList == null ? 0 : data.videoList.size();
        out.append("classes=").append(classCount).append(" list=").append(listCount).append(" home=").append(homeCount);
        if (data.classes != null && data.classes.sortList != null) {
            for (MovieSort.SortData item : data.classes.sortList) {
                out.append(" | class{id=").append(safe(item.id)).append(",name=").append(safe(item.name))
                        .append(",style=").append(safe(item.style)).append(",flag=").append(safe(item.flag)).append("}");
            }
        }
        appendVideoSummary(out, data.videoList != null ? data.videoList : (data.list == null ? null : data.list.videoList));
        return out.toString();
    }

    private static String summarizeXml(AbsXml data) {
        if (data == null) return "result=null";
        int count = data.movie == null || data.movie.videoList == null ? 0 : data.movie.videoList.size();
        StringBuilder out = new StringBuilder("videos=").append(count).append(" msg=").append(safe(data.msg));
        appendVideoSummary(out, data.movie == null ? null : data.movie.videoList);
        return out.toString();
    }

    private static void appendVideoSummary(StringBuilder out, List<Movie.Video> videos) {
        if (videos == null) return;
        int limit = Math.min(videos.size(), 30);
        for (int i = 0; i < limit; i++) {
            Movie.Video item = videos.get(i);
            if (item == null) continue;
            out.append(" | vod{id=").append(safe(item.id)).append(",name=").append(safe(item.name))
                    .append(",remarks=").append(safe(item.note)).append(",state=").append(safe(item.state))
                    .append(",tag=").append(safe(item.tag)).append(",yearText=").append(safe(item.yearText)).append(",year=").append(item.year)
                    .append(",style=").append(safe(item.style)).append("}");
        }
        if (videos.size() > limit) out.append(" | ...").append(videos.size() - limit).append(" more");
    }

    // 爬虫按源分队：每源一条队同源串行（爬虫实例有状态不串），不同源并发，
    // 全局最多 4 个爬虫任务同时跑防电视吃不消；播放优先插队，详情次之，
    // 列表/推荐靠后。Python 源有全局 currentPyKey + Chaquopy 解释器，
    // 所有 .py 源共用一条全局队串行；JS 每源独立上下文+单线程执行器，
    // jar 每源独立实例，可按源并发。搜索走独立池，不进这里。
    private static final int SPIDER_PRIORITY_PLAY = 0;
    private static final int SPIDER_PRIORITY_DETAIL = 1;
    private static final int SPIDER_PRIORITY_LIST = 2;
    private static final int SPIDER_MAX_CONCURRENT =
            android.os.Process.is64Bit() ? 4 : 2; // 32 位轻量档爬虫并发减半
    private static final SpiderDispatcher spiderDispatcher = new SpiderDispatcher();

    private static Future<?> submitSpider(SourceBean bean, int priority, Runnable task) {
        return spiderDispatcher.submit(bean, priority, task);
    }

    /** 外部直调爬虫（动作源）也进按源分队，不与同源详情/播放并发串状态。 */
    public static Future<?> submitSpiderTask(SourceBean bean, Runnable task) {
        return submitSpider(bean, SPIDER_PRIORITY_DETAIL, task);
    }

    private static final class SpiderDispatcher {
        private static final class LaneTask implements Comparable<LaneTask> {
            final int priority;
            final long seq;
            final FutureTask<Void> future;
            LaneTask(int priority, long seq, Runnable task) {
                this.priority = priority;
                this.seq = seq;
                this.future = new FutureTask<>(task, null);
            }
            @Override public int compareTo(LaneTask other) {
                int byPriority = Integer.compare(priority, other.priority);
                return byPriority != 0 ? byPriority : Long.compare(seq, other.seq);
            }
        }
        private static final class Lane {
            final PriorityQueue<LaneTask> queue = new PriorityQueue<>();
            boolean running;
        }
        private final Map<String, Lane> lanes = new HashMap<>();
        private final AtomicLong seqGen = new AtomicLong();
        private final ExecutorService workers = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "spider-lane");
            t.setDaemon(true);
            return t;
        });
        private int runningCount;

        Future<?> submit(SourceBean bean, int priority, Runnable task) {
            String laneKey;
            if (bean == null || TextUtils.isEmpty(bean.getKey())) laneKey = "__misc__";
            else if (bean.getApi() != null && bean.getApi().contains(".py")) laneKey = "__python__";
            else laneKey = bean.getKey();
            LaneTask laneTask = new LaneTask(priority, seqGen.incrementAndGet(), task);
            synchronized (this) {
                Lane lane = lanes.computeIfAbsent(laneKey, k -> new Lane());
                // 队列封顶：单源排队 16、全站排队 128。超了丢最旧的低优先级
                // 排队任务（快速切分类攒的旧请求），不让队列无限涨。
                int totalQueued = 0;
                for (Lane l : lanes.values()) totalQueued += l.queue.size();
                while (lane.queue.size() >= 16 || totalQueued >= 128) {
                    LaneTask victim = null;
                    Lane victimLane = null;
                    for (Lane l : lanes.values()) {
                        for (LaneTask queued : l.queue) {
                            if (queued.future.isCancelled()) continue;
                            if (victim == null || queued.compareTo(victim) > 0) {
                                victim = queued;
                                victimLane = l;
                            }
                        }
                    }
                    if (victim == null || victim.compareTo(laneTask) < 0) {
                        laneTask.future.cancel(false);
                        return laneTask.future;
                    }
                    victimLane.queue.remove(victim);
                    victim.future.cancel(false);
                    totalQueued--;
                }
                lane.queue.offer(laneTask);
                scheduleLocked();
            }
            return laneTask.future;
        }

        // 全局限并发内挑各空闲队队首中优先级最高者开跑（播放跨源也插队）。
        private void scheduleLocked() {
            while (runningCount < SPIDER_MAX_CONCURRENT) {
                Lane bestLane = null;
                LaneTask best = null;
                // 清掉所有已取消的队首，空队从表里删，不攒僵尸 lane
                lanes.values().removeIf(lane -> {
                    while (!lane.queue.isEmpty() && lane.queue.peek().future.isCancelled()) {
                        lane.queue.poll();
                    }
                    return !lane.running && lane.queue.isEmpty();
                });
                for (Lane lane : lanes.values()) {
                    if (lane.running) continue;
                    LaneTask head = lane.queue.peek();
                    if (head != null && (best == null || head.compareTo(best) < 0)) {
                        best = head;
                        bestLane = lane;
                    }
                }
                if (best == null) return;
                bestLane.queue.poll();
                bestLane.running = true;
                runningCount++;
                final Lane lane = bestLane;
                final LaneTask toRun = best;
                workers.execute(() -> {
                    try {
                        if (!toRun.future.isCancelled()) toRun.future.run();
                    } finally {
                        synchronized (SpiderDispatcher.this) {
                            lane.running = false;
                            runningCount--;
                            scheduleLocked();
                        }
                    }
                });
            }
        }
    }
    // HTTP 准备（type4 extend 等待）+ 回调解析共用：等待占线程，留 4 条防解析排队。
    private static final ExecutorService httpPrepareThreadPool = boundedPool(
            android.os.Process.is64Bit() ? 4 : 2, "http-prepare");
    // extend 拉取专用缓存池：旧版提交到爬虫单线程池再 future.get，
    // 既堵主线程最长 20 秒，又排在爬虫任务后面串行等。
    private static final ExecutorService extendFetchThreadPool = boundedPool(
            android.os.Process.is64Bit() ? 4 : 2, "extend-fetch");

    /** 有界队列线程池：排队封顶 64，满了提交线程自己跑（背压不丢回调）。 */
    private static ExecutorService boundedPool(int threads, String name) {
        return new java.util.concurrent.ThreadPoolExecutor(threads, threads, 0,
                java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(64), r -> {
                    Thread t = new Thread(r, name);
                    t.setDaemon(true);
                    return t;
                }, new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
    }
    private final Map<String, Future<?>> sortTasks = new ConcurrentHashMap<>();
    private final Map<String, Future<?>> listTasks = new ConcurrentHashMap<>();
    // 请求身份令牌：每次 getSort/getList 领新令牌，只有持当前令牌的结果
    // 才许发布。旧请求即使取消不掉（爬虫阻塞/HTTP 已回），回来也被丢弃，
    // 不串新分类/新站源。cancel 同样作废当前令牌。
    private final AtomicInteger sortSeq = new AtomicInteger();
    private final AtomicInteger listSeq = new AtomicInteger();
    private volatile int currentSortToken = 0;
    private volatile int currentListToken = 0;

    private int nextSortToken() {
        int t = sortSeq.incrementAndGet();
        currentSortToken = t;
        return t;
    }

    private int nextListToken() {
        int t = listSeq.incrementAndGet();
        currentListToken = t;
        return t;
    }

    private boolean isStaleList(MutableLiveData<AbsXml> result, String searchToken) {
        return result == listResult
                && !("list:" + currentListToken).equals(searchToken);
    }

    private void postListNull(int token) {
        if (token == currentListToken) listResult.postValue(null);
    }

    /** Cancel an in-flight homepage request when the user leaves loading or switches sites. */
    public void cancelSort(String sourceKey) {
        currentSortToken = sortSeq.incrementAndGet(); // 作废在飞结果
        if (TextUtils.isEmpty(sourceKey)) return;
        OkGo.getInstance().cancelTag(sourceKey + "_sort");
        Future<?> task = sortTasks.remove(sourceKey);
        if (task != null) task.cancel(true);
    }

    public void cancelHomeRequests(String sourceKey) {
        cancelSort(sourceKey);
        cancelList(sourceKey);
    }

    /** Category changes must not cancel the homepage that is refreshing behind its snapshot. */
    public void cancelList(String sourceKey) {
        currentListToken = listSeq.incrementAndGet(); // 作废在飞结果
        if (TextUtils.isEmpty(sourceKey)) return;
        OkGo.getInstance().cancelTag(sourceKey + "_list");
        OkGo.getInstance().cancelTag(sourceKey + "_folder");
        Future<?> task = listTasks.remove(sourceKey);
        if (task != null) task.cancel(true);
    }

    //homeContent缓存：键含接口地址+站源定义，切接口同名站源不串缓存；
    // 切回来命中直接出分类，不再等 homeContent 网络往返。最多留 12 份。
    // 值 = {AbsSortXml, 写入时刻}；访问全程 synchronized(sortCache)（旧版
    // LinkedHashMap 无同步，多线程读写可坏结构/死循环），5 分钟 TTL 与
    // listCache 一致，过期重拉不长期吃旧分类。
    private static final long SORT_CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final Map<String, Object[]> sortCache = new LinkedHashMap<String, Object[]>(12, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Object[]> eldest) {
            return size() > 12;
        }
    };

    private static String sortCacheKey(String sourceKey, SourceBean bean) {
        String apiUrl = Hawk.get(HawkConfig.API_URL, "");
        if (bean == null) return apiUrl + "|" + sourceKey;
        return apiUrl + "|" + sourceKey + "|" + bean.getType() + "|" + bean.getApi()
                + "|" + bean.getExt() + "|" + bean.getJar();
    }

    private void cacheSort(String sourceKey, int token, AbsSortXml sortXml) {
        if (token != currentSortToken) return; // 旧请求不覆盖新缓存
        if (sortXml == null || sortXml.requestFailed || sortXml.recommendFailed) return;
        attachSortSource(sourceKey, sortXml);
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1 && !hasHomeRecVideos(sortXml)) {
            return;
        }
        if (!shouldBypassSortCache(sourceKey, sourceBean) && !hasActionSort(sortXml)) {
            synchronized (sortCache) {
                sortCache.put(sortCacheKey(sourceKey, sourceBean),
                        new Object[]{sortXml, System.currentTimeMillis()});
            }
        }
    }

    public static void clearSortCache(String sourceKey) {
        synchronized (sortCache) {
            sortCache.keySet().removeIf(k -> k.contains("|" + sourceKey + "|")
                    || k.endsWith("|" + sourceKey));
        }
        synchronized (listCache) {
            listCache.keySet().removeIf(k -> k.contains("|" + sourceKey + "|"));
        }
    }

    public static void clearRuntimeCache() {
        synchronized (sortCache) { sortCache.clear(); }
        synchronized (listCache) { listCache.clear(); }
        extendCache.clear();
    }

    // categoryContent 原始响应缓存：切换接口切回来时分类海报直接出，
    // 不再等 homeContent 之后又一轮 categoryContent 网络往返。
    // 键含接口地址+站源定义+分类+页码+筛选，5 分钟过期，最多 24 份。
    private static final long LIST_CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final Map<String, Object[]> listCache =
            new LinkedHashMap<String, Object[]>(24, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Object[]> eldest) {
                    return size() > 24;
                }
            };

    private static String listCacheKey(SourceBean bean, MovieSort.SortData sortData, int page) {
        String apiUrl = Hawk.get(HawkConfig.API_URL, "");
        String filters = sortData.filterSelect == null ? ""
                : new JSONObject(sortData.filterSelect).toString();
        return apiUrl + "|" + bean.getKey() + "|" + bean.getType() + "|" + bean.getApi()
                + "|" + bean.getExt() + "|" + bean.getJar()
                + "|" + sortData.id + "|" + page + "|" + filters;
    }

    private static String cachedList(String key) {
        synchronized (listCache) {
            Object[] hit = listCache.get(key);
            if (hit == null) return null;
            if (System.currentTimeMillis() - (Long) hit[1] > LIST_CACHE_TTL_MS) {
                listCache.remove(key);
                return null;
            }
            return (String) hit[0];
        }
    }

    private static void cacheList(String key, String raw) {
        if (key == null || TextUtils.isEmpty(raw)) return;
        synchronized (listCache) {
            listCache.put(key, new Object[]{raw, System.currentTimeMillis()});
        }
    }

    private static AbsSortXml attachSortSource(String sourceKey, AbsSortXml sortXml) {
        if (sortXml != null) {
            sortXml.sourceKey = sourceKey;
        }
        return sortXml;
    }

    private void postSortResult(String sourceKey, int token, AbsSortXml sortXml) {
        if (token != currentSortToken) return; // 旧站源/旧一轮结果丢弃
        if (sortXml == null) {
            sortXml = new AbsSortXml();
            // Keep the source-bearing result expected by observers, without
            // disguising a failed request as a successful empty home response.
            sortXml.requestFailed = true;
        }
        sortResult.postValue(attachSortSource(sourceKey, sortXml));
    }

    private static boolean hasActionSort(AbsSortXml sortXml) {
        if (sortXml == null) return false;
        if (hasActionVideo(sortXml.videoList)) return true;
        return sortXml.list != null && hasActionVideo(sortXml.list.videoList);
    }

    private static boolean hasHomeRecVideos(AbsSortXml sortXml) {
        return sortXml != null && sortXml.videoList != null && !sortXml.videoList.isEmpty();
    }

    private static boolean hasActionVideo(List<Movie.Video> videos) {
        if (videos == null) return false;
        for (Movie.Video video : videos) {
            if (video != null && video.action != null) return true;
        }
        return false;
    }

    private static boolean shouldBypassSortCache(String sourceKey, SourceBean sourceBean) {
        return isFirstSource(sourceKey) && isDoubanSource(sourceBean);
    }

    private static boolean isFirstSource(String sourceKey) {
        List<SourceBean> sources = ApiConfig.get().getSourceBeanList();
        return !sources.isEmpty() && sources.get(0) != null && sourceKey.equals(sources.get(0).getKey());
    }

    private static boolean isDoubanSource(SourceBean sourceBean) {
        if (sourceBean == null) return false;
        return containsDouban(sourceBean.getKey())
                || containsDouban(sourceBean.getName())
                || containsDouban(sourceBean.getApi())
                || containsDouban(sourceBean.getExt());
    }

    private static boolean containsDouban(String value) {
        if (TextUtils.isEmpty(value)) return false;
        String lower = value.toLowerCase();
        return lower.contains("douban") || value.contains("\u8c46\u74e3");
    }


    // homeContent
    public void getSort(final String sourceKey) {
        final long startedAt = System.currentTimeMillis();
        LOG.trace("sort", sourceKey, null, "开始", "method=homeContent sourceKey=" + sourceKey);
        if (sourceKey == null) {
            LOG.trace("sort", null, null, "结束", "reason=sourceKey-null elapsedMs=" + (System.currentTimeMillis() - startedAt));
            postSortResult(null, nextSortToken(), null);
            return;
        }

        cancelSort(sourceKey);
        final int sortToken = nextSortToken();

        // 优先检查缓存
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null) {
            LOG.i("echo--getSort-source-null--" + sourceKey);
            postSortResult(sourceKey, sortToken, null);
            trace("sort", null, "结束", "reason=source-null elapsedMs=" + (System.currentTimeMillis() - startedAt));
            return;
        }
        trace("sort", sourceBean, "开始", "type=" + sourceBean.getType() + " api=" + safe(sourceBean.getApi()));
        if(sourceBean.getName().length()<=3 && sourceBean.getName().endsWith("搜")){
            postSortResult(sourceKey, sortToken, null);
            return;
        }

        if (!shouldBypassSortCache(sourceKey, sourceBean)) {
            AbsSortXml cached = null;
            synchronized (sortCache) {
                String cacheKey = sortCacheKey(sourceKey, sourceBean);
                Object[] hit = sortCache.get(cacheKey);
                if (hit != null) {
                    if (System.currentTimeMillis() - (Long) hit[1] > SORT_CACHE_TTL_MS) {
                        sortCache.remove(cacheKey);
                    } else {
                        cached = (AbsSortXml) hit[0];
                    }
                }
            }
            if (cached != null) {
                int homeRec = Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC);
                boolean shouldUseCache = (homeRec != 1) || (cached.videoList != null && !cached.videoList.isEmpty());
                if (shouldUseCache) {
                    attachSortSource(sourceKey, cached);
                    postSortResult(sourceKey, sortToken, cached);
                    trace("sort", sourceBean, "缓存", summarizeSort(cached) + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                    return;
                }
            }
        }

        final int type = sourceBean.getType();
        if (usesSpider(sourceBean)) {
            Runnable waitResponse = new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() throws Exception {
                            Spider sp = ApiConfig.get().getCSP(sourceBean);
                            String json = sp.homeContent(true);
                            trace("sort", sourceBean, "原始返回 homeContent", json);
                            return json;
                        }
                    });
                    String sortJson = null;
                    try {
                        sortJson = future.get(30, TimeUnit.SECONDS);
                        // 快速返回空多半是 Worker 刚启动/刚重启的竞态
                        // （分类加载失败真机反馈）：自动重试一次，
                        // 慢超时不重试，免得干等翻倍。
                        if ((sortJson == null || sortJson.trim().isEmpty()
                                || "{}".equals(sortJson.trim()))
                                && System.currentTimeMillis() - startedAt < 10_000
                                && !Thread.currentThread().isInterrupted()) {
                            LOG.i("echo--getSort-retry--" + sourceBean.getKey());
                            Future<String> retry = executor.submit(new Callable<String>() {
                                @Override
                                public String call() throws Exception {
                                    Spider sp = ApiConfig.get().getCSP(sourceBean);
                                    return sp.homeContent(true);
                                }
                            });
                            String again = retry.get(30, TimeUnit.SECONDS);
                            if (again != null && !again.trim().isEmpty()
                                    && !"{}".equals(again.trim())) sortJson = again;
                        }
                    } catch (TimeoutException e) {
                        LOG.i("echo--getSort-timeout--" + sourceBean.getKey());
                        e.printStackTrace();
                        future.cancel(true);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause();
                        LOG.i("echo--getSort-error--" + sourceBean.getKey() + "--" + e.getClass().getSimpleName() + "--" + (cause != null ? cause.getClass().getSimpleName() + ":" + cause.getMessage() : e.getMessage()));
                        e.printStackTrace();
                    } finally {
                        if (Thread.currentThread().isInterrupted()) {
                            // The owner canceled this request; do not publish a stale empty result.
                        } else if (sortJson != null) {
                            final AbsSortXml sortXml = sortJson(sortResult, sortJson);
                            trace("sort", sourceBean, "解析结果", summarizeSort(sortXml) + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            attachSortSource(sourceKey, sortXml);
                            if (sortXml != null && Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1) {
                                AbsXml absXml = json(null, sortJson, sourceBean.getKey());
                                if (absXml != null && absXml.movie != null && absXml.movie.videoList != null && absXml.movie.videoList.size() > 0) {
                                    sortXml.videoList = absXml.movie.videoList;
                                    postSortResult(sourceKey, sortToken, sortXml);
                                    cacheSort(sourceKey, sortToken, sortXml);
                                } else {
                                    getHomeRecList(sourceBean, null, new HomeRecCallback() {
                                        @Override
                                        public void done(List<Movie.Video> videos) {
                                            sortXml.recommendFailed = videos == null;
                                            sortXml.videoList = videos;
                                            postSortResult(sourceKey, sortToken, sortXml);
                                            cacheSort(sourceKey, sortToken, sortXml);
                                        }
                                    });
                                }
                            } else {
                                postSortResult(sourceKey, sortToken, sortXml);
                                cacheSort(sourceKey, sortToken, sortXml);
                            }
                        } else {
                            trace("sort", sourceBean, "结束", "result=null elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            postSortResult(sourceKey, sortToken, null);
                        }
                        try {
                            executor.shutdownNow();
                        } catch (Throwable th) {
                            th.printStackTrace();
                        }
                    }
                }
            };
            Future<?> task = submitSpider(sourceBean, SPIDER_PRIORITY_LIST, waitResponse);
            sortTasks.put(sourceKey, task);
        } else if (type == 0 || type == 1) {
            OkGo.<String>get(sourceBean.getApi())
                    .tag(sourceBean.getKey() + "_sort")
                    .execute(new AbsCallback<String>() {
                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return BoundedBody.string(response.body());
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                            final String body = response.body();
                            httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                        }

                        private void onSuccessOffMain(String body) {
                            AbsSortXml sortXml = null;
                            if (type == 0) {
                                String xml = body;
                                trace("sort", sourceBean, "原始返回 homeContent", xml);
                                sortXml = sortXml(sortResult, xml);
                            } else if (type == 1) {
                                String json = body;
                                trace("sort", sourceBean, "原始返回 homeContent", json);
                                sortXml = sortJson(sortResult, json);
                            }
                            trace("sort", sourceBean, "解析结果", summarizeSort(sortXml) + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            attachSortSource(sourceKey, sortXml);
                            if (sortXml != null && Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1 && sortXml.list != null && sortXml.list.videoList != null && sortXml.list.videoList.size() > 0) {
                                ArrayList<String> ids = new ArrayList<>();
                                for (Movie.Video vod : sortXml.list.videoList) {
                                    ids.add(vod.id);
                                }
                                final AbsSortXml finalSortXml = sortXml;
                                getHomeRecList(sourceBean, ids, new HomeRecCallback() {
                                    @Override
                                    public void done(List<Movie.Video> videos) {
                                        finalSortXml.recommendFailed = videos == null;
                                        finalSortXml.videoList = videos;
                                        postSortResult(sourceKey, sortToken, finalSortXml);
                                        cacheSort(sourceKey, sortToken, finalSortXml);
                                    }
                                });
                            } else {
                                postSortResult(sourceKey, sortToken, sortXml);
                                cacheSort(sourceKey, sortToken, sortXml);
                            }
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            trace("sort", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            postSortResult(sourceKey, sortToken, null);
                        }
                    });
        }else if (type == 4) {
            // type4 extend 拉取最长等 20 秒：整分支移后台，主线程不堵；
            // 任务登记 sortTasks，切站源 cancelSort 能取消等待。
            Future<?> sortTask = httpPrepareThreadPool.submit(() -> {
                String extend=sourceBean.getExt();
                extend=getFixUrl(extend);
                if (Thread.currentThread().isInterrupted()) return;
                if(URLEncoder.encode(extend).length()<1000){
                    GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                            .tag(sourceBean.getKey() + "_sort")
                            .params("filter", "true");
                    // 当 extend 不为空且非空字符串时添加参数
                    if (extend != null && !extend.isEmpty()) {
                        request.params("extend", extend);
                    }
                    request.execute(new AbsCallback<String>() {
                                @Override
                                public String convertResponse(okhttp3.Response response) throws Throwable {
                                    if (response.body() != null) {
                                        return BoundedBody.string(response.body());
                                    } else {
                                        throw new IllegalStateException("网络请求错误");
                                    }
                                }

                                @Override
                                public void onSuccess(Response<String> response) {
                                    // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                                    final String body = response.body();
                                    httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                                }

                                private void onSuccessOffMain(String body) {
                                    String sortJson  = body;
                                    trace("sort", sourceBean, "原始返回 homeContent", sortJson);
                                    if (sortJson != null) {
                                        final AbsSortXml sortXml = sortJson(sortResult, sortJson);
                                        trace("sort", sourceBean, "解析结果", summarizeSort(sortXml) + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                                        attachSortSource(sourceKey, sortXml);
                                        if (sortXml != null && Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1) {
                                            AbsXml absXml = json(null, sortJson, sourceBean.getKey());
                                            if (absXml != null && absXml.movie != null && absXml.movie.videoList != null && absXml.movie.videoList.size() > 0) {
                                                sortXml.videoList = absXml.movie.videoList;
                                            }
                                        }
                                        // Type 4 has no separate homeVideoContent endpoint here.
                                        // An empty recommendation list in its home response is valid.
                                        postSortResult(sourceKey, sortToken, sortXml);
                                        cacheSort(sourceKey, sortToken, sortXml);
                                    } else {
                                        postSortResult(sourceKey, sortToken, null);
                                    }
                                }

                                @Override
                                public void onError(Response<String> response) {
                                    super.onError(response);
                                    trace("sort", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                                    postSortResult(sourceKey, sortToken, null);
                                }
                            });
                }else {
                    try {
                        Map<String, String> params = new HashMap<>();
                        params.put("filter","true");
                        if (extend != null && !extend.isEmpty()) {
                            params.put("extend",extend);
                        }
                        RemoteTVBox.post(sourceBean.getApi(), params, new okhttp3.Callback() {
                            @Override
                            public void onFailure(@NonNull Call call, IOException e) {
                                postSortResult(sourceKey, sortToken, null);
                            }

                            @Override
                            public void onResponse(@NonNull Call call, @NonNull okhttp3.Response response) throws IOException {
                                assert response.body() != null;
                                String sortJson = BoundedBody.string(response.body());
                                final AbsSortXml sortXml = sortJson(sortResult, sortJson);
                                attachSortSource(sourceKey, sortXml);
                                if (sortXml != null && Hawk.get(HawkConfig.HOME_REC, HawkConfig.DEFAULT_HOME_REC) == 1) {
                                    AbsXml absXml = json(null, sortJson, sourceBean.getKey());
                                    if (absXml != null && absXml.movie != null && absXml.movie.videoList != null && absXml.movie.videoList.size() > 0) {
                                        sortXml.videoList = absXml.movie.videoList;
                                    }
                                }
                                postSortResult(sourceKey, sortToken, sortXml);
                                cacheSort(sourceKey, sortToken, sortXml);
                            }
                        });
                    } catch (Exception ignored) {
                        postSortResult(sourceKey, sortToken, null);
                    }
                }
            });
            sortTasks.put(sourceKey, sortTask);
        } else {
            postSortResult(sourceKey, sortToken, null);
        }
    }
    // categoryContent
    public void getList(MovieSort.SortData sortData, int page) {
        final long startedAt = System.currentTimeMillis();
        if (sortData == null) {
            LOG.i("echo-getList-sortData-null");
            postListNull(nextListToken());
            return;
        }
        SourceBean homeSourceBean = ApiConfig.get().getHomeSourceBean();
        if (homeSourceBean != null) {
            cancelList(homeSourceBean.getKey());
        }
        final int listToken = nextListToken();
        final String listTag = "list:" + listToken;
        if (homeSourceBean == null) { postListNull(listToken); return; }
        trace("list", homeSourceBean, "开始", "method=categoryContent id=" + safe(sortData.id) + " page=" + page + " filters=" + sortData.filterSelect);
        int type = homeSourceBean.getType();
        final String listKey = listCacheKey(homeSourceBean, sortData, page);
        String cachedRaw = cachedList(listKey);
        if (cachedRaw != null) {
            // 切回已用接口：分类海报直接用缓存响应解析，不等网络往返；
            // 解析移后台（大列表 JSON 不堵主线程），旧令牌结果由 isStaleList 丢弃。
            httpPrepareThreadPool.execute(() -> {
                if (type == 0 && !usesSpider(homeSourceBean)) {
                    xml(listResult, cachedRaw, homeSourceBean.getKey(), listTag);
                } else {
                    json(listResult, cachedRaw, homeSourceBean.getKey(), listTag);
                }
                trace("list", homeSourceBean, "缓存", "elapsedMs="
                        + (System.currentTimeMillis() - startedAt));
            });
            return;
        }
        if (usesSpider(homeSourceBean)) {
            Future<?> task = submitSpider(homeSourceBean, SPIDER_PRIORITY_LIST, new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() throws Exception {
                            Spider sp = ApiConfig.get().getCSP(homeSourceBean);
                            return sp.categoryContent(sortData.id, page + "", true, sortData.filterSelect);
                        }
                    });
                    String json = null;
                    try {
                        json = future.get(homeSourceBean.getPlayTimeoutSeconds(), TimeUnit.SECONDS);
//                        LOG.i("echo-categoryContent:"+json);
                    } catch (TimeoutException e) {
                        LOG.i("echo--getList-timeout--" + homeSourceBean.getKey());
                        e.printStackTrace();
                        future.cancel(true);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause();
                        LOG.i("echo--getList-error--" + homeSourceBean.getKey() + "--" + e.getClass().getSimpleName() + "--" + (cause != null ? cause.getClass().getSimpleName() + ":" + cause.getMessage() : e.getMessage()));
                        e.printStackTrace();
                    } finally {
                        executor.shutdownNow();
                        if (Thread.currentThread().isInterrupted()) {
                            // The homepage request was canceled; do not publish a stale empty result.
                        } else if (json != null) {
                            trace("list", homeSourceBean, "原始返回 categoryContent", json);
                            cacheList(listKey, json);
                            json(listResult, json, homeSourceBean.getKey(), listTag);
                            trace("list", homeSourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        } else {
                            postListNull(listToken);
                        }
                    }
                }
            });
            listTasks.put(homeSourceBean.getKey(), task);
        } else if (type == 0 || type == 1) {
            OkGo.<String>get(homeSourceBean.getApi())
                    .tag(homeSourceBean.getKey() + "_list")
                    .params("ac", type == 0 ? "videolist" : "detail")
                    .params("t", sortData.id)
                    .params("pg", page)
                    .params(sortData.filterSelect)
                    .params("f", (sortData.filterSelect == null || sortData.filterSelect.size() <= 0) ? "" : new JSONObject(sortData.filterSelect).toString())
                    .execute(new AbsCallback<String>() {

                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return BoundedBody.string(response.body());
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                            final String body = response.body();
                            httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                        }

                        private void onSuccessOffMain(String body) {
                            if (type == 0) {
                                String xml = body;
                                trace("list", homeSourceBean, "原始返回 categoryContent", xml);
                                cacheList(listKey, xml);
                                xml(listResult, xml, homeSourceBean.getKey(), listTag);
                            } else {
                                String json = body;
                                trace("list", homeSourceBean, "原始返回 categoryContent", json);
                                cacheList(listKey, json);
                                json(listResult, json, homeSourceBean.getKey(), listTag);
                            }
                            trace("list", homeSourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            trace("list", homeSourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            postListNull(listToken);
                        }
                    });
        }else if (type == 4) {
            Future<?> listTask = httpPrepareThreadPool.submit(() -> {
                String ext= "";
                String extend=homeSourceBean.getExt();
                extend=getFixUrl(extend);
                if (Thread.currentThread().isInterrupted()) return;
                if (sortData.filterSelect != null && sortData.filterSelect.size() > 0) {
                    try {
                        String selectExt = new JSONObject(sortData.filterSelect).toString();
                        ext = Base64.encodeToString(selectExt.getBytes("UTF-8"), Base64.DEFAULT |  Base64.NO_WRAP);
                    } catch (UnsupportedEncodingException e) {
                        e.printStackTrace();
                    }
                }else {
                    ext = Base64.encodeToString("{}".getBytes(), Base64.DEFAULT |  Base64.NO_WRAP);
                }

                GetRequest<String> request = OkGo.<String>get(homeSourceBean.getApi())
                        .tag(homeSourceBean.getKey() + "_list")
                        .params("ac", "detail")
                        .params("filter", "true")
                        .params("t", sortData.id)
                        .params("pg", page)
                        .params("ext", ext);
                // 当 extend 不为空且非空字符串时添加参数
                if (extend != null && !extend.isEmpty()) {
                    request.params("extend", extend);
                }
                request.execute(new AbsCallback<String>() {
                            @Override
                            public String convertResponse(okhttp3.Response response) throws Throwable {
                                try {
                                    if (response.body() != null) {
                                        return BoundedBody.string(response.body());
                                    } else {
                                        throw new IllegalStateException("网络请求错误，response body 为 null");
                                    }
                                } catch (Exception e) {
                                    LOG.i("echo-list: convertResponse error"+ e.getMessage());
                                    throw e;  // 重新抛出异常
                                }
                            }

                            @Override
                            public void onSuccess(Response<String> response) {
                                // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                                final String body = response.body();
                                httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                            }

                            private void onSuccessOffMain(String body) {
                                String json = body;
                                trace("list", homeSourceBean, "原始返回 categoryContent", json);
                                cacheList(listKey, json);
                                json(listResult, json, homeSourceBean.getKey(), listTag);
                                trace("list", homeSourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            }

                            @Override
                            public void onError(Response<String> response) {
                                super.onError(response);
                                trace("list", homeSourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                                postListNull(listToken);
                            }
                        });

            });
            listTasks.put(homeSourceBean.getKey(), listTask);
        } else {
            postListNull(listToken);
        }
    }

    /** Loads a folder/category for a specific source (used by inline search folders). */
    public void getList(String sourceKey, String id) {
        getList(sourceKey, id, 1, null);
    }

    /** Loads a category page of one source with extend filters (vod_content category links). */
    public void getList(String sourceKey, String id, int page, Map<String, String> filters) {
        final long startedAt = System.currentTimeMillis();
        final SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null || TextUtils.isEmpty(id)) {
            postListNull(nextListToken());
            return;
        }
        cancelList(sourceKey); // 同 VM 新请求顶掉旧分类/旧页
        final int listToken = nextListToken();
        final String listTag = "list:" + listToken;
        final int pg = Math.max(page, 1);
        final HashMap<String, String> extendParams = filters == null ? new HashMap<>() : new HashMap<>(filters);
        final int type = sourceBean.getType();
        trace("list", sourceBean, "开始", "method=categoryContent id=" + id + " page=" + pg + " filters=" + extendParams);
        if (usesSpider(sourceBean)) {
            submitSpider(sourceBean, SPIDER_PRIORITY_LIST, new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() throws Exception {
                            Spider sp = ApiConfig.get().getCSP(sourceBean);
                            return sp.categoryContent(id, String.valueOf(pg), true, extendParams);
                        }
                    });
                    String json = null;
                    try {
                        json = future.get(sourceBean.getPlayTimeoutSeconds(), TimeUnit.SECONDS);
                    } catch (Throwable ignored) {
                        future.cancel(true);
                    } finally {
                        executor.shutdown();
                        if (json != null) {
                            trace("list", sourceBean, "原始返回 categoryContent", json);
                            json(listResult, json, sourceBean.getKey(), listTag);
                            trace("list", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        } else {
                            postListNull(listToken);
                        }
                    }
                }
            });
        } else if (type == 0 || type == 1) {
            GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                    .tag(sourceBean.getKey() + "_folder")
                    .params("ac", type == 0 ? "videolist" : "detail")
                    .params("t", id)
                    .params("pg", pg)
                    .params(extendParams);
            if (!extendParams.isEmpty()) {
                request.params("f", new JSONObject(extendParams).toString());
            }
            request.execute(new AbsCallback<String>() {
                @Override
                public String convertResponse(okhttp3.Response response) throws Throwable {
                    if (response.body() != null) return BoundedBody.string(response.body());
                    throw new IllegalStateException("网络请求错误");
                }

                @Override
                public void onSuccess(Response<String> response) {
                    // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                    final String body = response.body();
                    httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                }

                private void onSuccessOffMain(String body) {
                    trace("list", sourceBean, "原始返回 categoryContent", body);
                    if (type == 0) xml(listResult, body, sourceBean.getKey(), listTag);
                    else json(listResult, body, sourceBean.getKey(), listTag);
                    trace("list", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                }

                @Override
                public void onError(Response<String> response) {
                    super.onError(response);
                    trace("list", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                    postListNull(listToken);
                }
            });
        } else if (type == 4) {
            Future<?> folderTask = httpPrepareThreadPool.submit(() -> {
                String extend = getFixUrl(sourceBean.getExt());
                if (Thread.currentThread().isInterrupted()) return;
                String ext;
                try {
                    ext = Base64.encodeToString(
                            new JSONObject(extendParams).toString().getBytes("UTF-8"),
                            Base64.DEFAULT | Base64.NO_WRAP);
                } catch (UnsupportedEncodingException e) {
                    ext = Base64.encodeToString("{}".getBytes(), Base64.DEFAULT | Base64.NO_WRAP);
                }
                GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                        .tag(sourceBean.getKey() + "_folder")
                        .params("ac", "detail")
                        .params("filter", "true")
                        .params("t", id)
                        .params("pg", pg)
                        .params("ext", ext);
                if (!TextUtils.isEmpty(extend)) request.params("extend", extend);
                request.execute(new AbsCallback<String>() {
                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        if (response.body() != null) return BoundedBody.string(response.body());
                        throw new IllegalStateException("网络请求错误");
                    }

                    @Override
                    public void onSuccess(Response<String> response) {
                        // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                        final String body = response.body();
                        httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                    }

                    private void onSuccessOffMain(String body) {
                        trace("list", sourceBean, "原始返回 categoryContent", body);
                        json(listResult, body, sourceBean.getKey(), listTag);
                        trace("list", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                    }

                    @Override
                    public void onError(Response<String> response) {
                        super.onError(response);
                        trace("list", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        postListNull(listToken);
                    }
                });
            });
            listTasks.put(sourceBean.getKey(), folderTask);
        } else {
            postListNull(listToken);
        }
    }

    interface HomeRecCallback {
        void done(List<Movie.Video> videos);
    }
//    homeVideoContent
    void getHomeRecList(SourceBean sourceBean, ArrayList<String> ids, HomeRecCallback callback) {
        int type = sourceBean.getType();
        if (usesSpider(sourceBean)) {
            Runnable waitResponse = new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() throws Exception {
                            Spider sp = ApiConfig.get().getCSP(sourceBean);
                            String json = sp.homeVideoContent();
                            trace("home-rec", sourceBean, "原始返回 homeVideoContent", json);
                            return json;
                        }
                    });
                    String sortJson = null;
                    try {
                        sortJson = future.get(20, TimeUnit.SECONDS);
                    } catch (TimeoutException e) {
                        e.printStackTrace();
                        future.cancel(true);
                    } catch (InterruptedException | ExecutionException e) {
                        e.printStackTrace();
                    } finally {
                        if (sortJson != null) {
                            AbsXml absXml = json(null, sortJson, sourceBean.getKey());
                            trace("home-rec", sourceBean, "解析结果", summarizeXml(absXml));
                            if (absXml != null && absXml.movie != null && absXml.movie.videoList != null) {
                                callback.done(absXml.movie.videoList);
                            } else {
                                callback.done(null);
                            }
                        } else {
                            callback.done(null);
                        }
                        try {
                            executor.shutdown();
                        } catch (Throwable th) {
                            th.printStackTrace();
                        }
                    }
                }
            };
            submitSpider(sourceBean, SPIDER_PRIORITY_LIST, waitResponse);
        } else if (type == 0 || type == 1) {
            OkGo.<String>get(sourceBean.getApi())
                    .tag("detail")
                    .params("ac", sourceBean.getType() == 0 ? "videolist" : "detail")
                    .params("ids", TextUtils.join(",", ids))
                    .execute(new AbsCallback<String>() {

                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return BoundedBody.string(response.body());
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                            final String body = response.body();
                            httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                        }

                        private void onSuccessOffMain(String body) {
                            AbsXml absXml;
                            if (sourceBean.getType() == 0) {
                                String xml = body;
                                trace("home-rec", sourceBean, "原始返回 homeVideoContent", xml);
                                absXml = xml(null, xml, sourceBean.getKey());
                            } else {
                                String json = body;
                                trace("home-rec", sourceBean, "原始返回 homeVideoContent", json);
                                absXml = json(null, json, sourceBean.getKey());
                            }
                            trace("home-rec", sourceBean, "解析结果", summarizeXml(absXml));
                            if (absXml != null && absXml.movie != null && absXml.movie.videoList != null) {
                                callback.done(absXml.movie.videoList);
                            } else {
                                callback.done(null);
                            }
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            callback.done(null);
                        }
                    });
        } else {
            callback.done(null);
        }
    }
    // detailContent
    public void getDetail(String sourceKey, String urlid) {
        getDetail(sourceKey, urlid, false);
    }

    public void getDetail(String sourceKey, String urlid, boolean fallback) {
        final long startedAt = System.currentTimeMillis();
        LOG.trace("detail", sourceKey, null, "开始", "method=detailContent id=" + safe(urlid) + " fallback=" + fallback);
        if (TextUtils.isEmpty(urlid)) {
            postDetailError(sourceKey, "推送或详情地址为空");
            return;
        }
        if (urlid.startsWith("push://")) {
            try {
                urlid = decodePushUrl(urlid);
            } catch (Exception e) {
                postDetailError(sourceKey, "推送地址编码无效");
                return;
            }
            SourceBean requested = ApiConfig.get().getSource(sourceKey);
            if (isCastPushUrl(urlid)) sourceKey = PUSH_FALLBACK;
            else if (!PUSH_FALLBACK.equals(sourceKey) && (requested == null || !requested.isPush())) {
                sourceKey = ApiConfig.get().getPushSourceBean().getKey();
            }
        } else if (PUSH_AGENT.equals(sourceKey) && isCastPushUrl(urlid)) {
            sourceKey = PUSH_FALLBACK;
        }
        String id = urlid;

        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null || TextUtils.isEmpty(id)) {
            postDetailError(sourceKey, sourceBean == null ? "推送站点已失效，请检查接口配置后重试" : "推送地址为空");
            return;
        }
        if (isPushFallback(sourceKey, sourceBean)) {
            trace("detail", sourceBean, "结束", "push-fallback elapsedMs=" + (System.currentTimeMillis() - startedAt));
            AbsXml data = createPushDetail(urlid, PUSH_FALLBACK);
            data.sourceKey = sourceKey;
            detailResult.postValue(data);
            return;
        }
        trace("detail", sourceBean, "开始", "type=" + sourceBean.getType() + " id=" + safe(id));
        int type = sourceBean.getType();
        if (usesSpider(sourceBean)) {
            submitSpider(sourceBean, SPIDER_PRIORITY_DETAIL, new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() {
                            Spider sp = ApiConfig.get().getCSP(sourceBean);
                            List<String> ids = new ArrayList<>();
                            ids.add(id);
                            try {
                                trace("detail", sourceBean, "请求 detailContent", "ids=" + id);
                                return sp.detailContent(ids);
                            } catch (Exception e) {
                                LOG.i("echo--getDetail--error: " + e.getMessage());
                                return "";
                            }
                        }
                    });

                    String json = null;
                    try {
                        // 移动端详情等待 30 秒，预留自动回退和回传时间。
                        int timeoutSeconds = fallback ? 6 : (!resolvePushDetails && sourceBean.isPush() ? 25 : 30);
                        json = future.get(timeoutSeconds, TimeUnit.SECONDS);
                        trace("detail", sourceBean, "原始返回 detailContent", json);
                    } catch (TimeoutException e) {
                        LOG.i("echo--getDetail--timeout");
                        future.cancel(true);
                    } catch (Exception e) {
                        LOG.i("echo--getDetail--error: " + e.getMessage());
                    } finally {
                        postDetailResponse(json, sourceBean, id, false);
                        executor.shutdown();
                    }
                }
            });
        } else if (type == 0 || type == 1|| type == 4) {
            httpPrepareThreadPool.execute(() -> {
                String extend=sourceBean.getExt();
                extend=fallback ? getFixUrl(extend, 6) : getFixUrl(extend);

                GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                        .tag("detail")
                        .params("ac", type == 0 ? "videolist" : "detail")
                        .params("ids", id);
                // 当 extend 不为空且非空字符串时添加参数
                if (extend != null && !extend.isEmpty()) {
                    request.params("extend", extend);
                }
                request.execute(new AbsCallback<String>() {

                            @Override
                            public String convertResponse(okhttp3.Response response) throws Throwable {
                                if (response.body() != null) {
                                    return BoundedBody.string(response.body());
                                } else {
                                    throw new IllegalStateException("网络请求错误");
                                }
                            }

                            @Override
                            public void onSuccess(Response<String> response) {
                                // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                                final String body = response.body();
                                httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                            }

                            private void onSuccessOffMain(String body) {
                                if (type == 0) {
                                    String xml = body;
                                    trace("detail", sourceBean, "原始返回 detailContent", xml);
                                    postDetailResponse(xml, sourceBean, id, true);
                                } else {
                                    String json = body;
                                    trace("detail", sourceBean, "原始返回 detailContent", json);
                                    postDetailResponse(json, sourceBean, id, false);
                                }
                                trace("detail", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            }

                            @Override
                            public void onError(Response<String> response) {
                                super.onError(response);
                                trace("detail", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                                postDetailResponse("", sourceBean, id, false);
                            }
                        });
            });
        } else {
            AbsXml data = new AbsXml();
            data.sourceKey = sourceKey;
            detailResult.postValue(data);
        }
    }

    private void postDetailError(String sourceKey, String message) {
        AbsXml data = new AbsXml();
        data.sourceKey = sourceKey;
        data.msg = message;
        detailResult.postValue(data);
    }

    private void postDetailResponse(String text, SourceBean source, String id, boolean xmlFormat) {
        AbsXml data = xmlFormat ? xml(null, text, source.getKey()) : json(null, text, source.getKey());
        if (!hasPlayableDetail(data) && source.isPush() && containsHttpPushUrl(id)) {
            data = createPushDetail(id, PUSH_FALLBACK);
            // 用外层 key 过滤过期回包，实际播放源由 Video.sourceKey 携带。
            data.sourceKey = source.getKey();
        }
        if (data == null) {
            data = new AbsXml();
            data.sourceKey = source.getKey();
        }
        if (source.isPush() && data.movie != null && data.movie.videoList != null && !data.movie.videoList.isEmpty()) {
            data.movie.videoList.get(0).id = id;
        }
        AbsXml resolved = data;
        submitSpider(source, SPIDER_PRIORITY_DETAIL, () -> postDetailClean(resolvePushDetails ? checkPush(resolved) : resolved, 0));
    }

    private String decodePushUrl(String value) throws Exception {
        String payload = value.substring(7);
        if (payload.startsWith("b64:")) {
            String encoded = payload.substring(4).replace('-', '+').replace('_', '/');
            return new String(Base64.decode(encoded, Base64.DEFAULT | Base64.NO_WRAP), "UTF-8");
        }
        // 未转义的 URL 中 '+' 和 '%2F' 都可能参与签名，不应再按表单解码。
        if (payload.matches("^[a-zA-Z][a-zA-Z0-9+.-]*:.*")) return payload;
        return URLDecoder.decode(payload, "UTF-8");
    }

    private boolean isDirectPushVideo(String url) {
        return isHttpPushUrl(url) && DefaultConfig.isVideoFormat(url);
    }

    private boolean isHttpPushUrl(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
    }

    private boolean containsHttpPushUrl(String text) {
        return text != null && java.util.regex.Pattern.compile("(?i)https?://[^\\s<>\"，。；！]+")
                .matcher(text).find();
    }

    private boolean hasPlayableDetail(AbsXml data) {
        if (data == null || data.movie == null || data.movie.videoList == null || data.movie.videoList.isEmpty()) return false;
        Movie.Video video = data.movie.videoList.get(0);
        if (video == null || video.urlBean == null || video.urlBean.infoList == null) return false;
        for (Movie.Video.UrlBean.UrlInfo route : video.urlBean.infoList) {
            if (route == null || route.beanList == null) continue;
            for (Movie.Video.UrlBean.UrlInfo.InfoBean episode : route.beanList) {
                if (episode != null && !TextUtils.isEmpty(episode.url)) return true;
            }
        }
        return false;
    }

    public void action(String sourceKey, String action) {
        LOG.trace("action", sourceKey, null, "开始", "action=" + safe(action));
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null || action == null) {
            actionResult.postValue(null);
            return;
        }
        if (usesSpider(sourceBean)) {
            submitSpider(sourceBean, SPIDER_PRIORITY_DETAIL, new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
                        Thread thread = new Thread(r, "spider-action");
                        thread.setDaemon(true);
                        return thread;
                    });
                    try {
                        // action 也加超时：卡死不占同源 lane 到天荒地老
                        Future<String> future = executor.submit(() -> {
                            Spider sp = ApiConfig.get().getCSP(sourceBean);
                            return sp.action(action);
                        });
                        String json;
                        try {
                            json = future.get(30, TimeUnit.SECONDS);
                        } catch (Throwable th) {
                            future.cancel(true);
                            throw th;
                        }
                        trace("action", sourceBean, "原始返回 action", json);
                        actionResult.postValue(TextUtils.isEmpty(json) ? null : new JSONObject(json));
                    } catch (Throwable th) {
                        trace("action", sourceBean, "异常", th.getClass().getSimpleName() + ":" + safe(th.getMessage()));
                        th.printStackTrace();
                        actionResult.postValue(null);
                    } finally {
                        executor.shutdownNow();
                    }
                }
            });
        } else {
            actionResult.postValue(null);
        }
    }

    // searchContent
    public void getSearch(String sourceKey, String wd) {
        getSearch(sourceKey, wd, "");
    }

    public void getSearch(String sourceKey, String wd, String searchToken) {
        getSearch(sourceKey, wd, searchToken, searchResult, "search");
    }

    public void getDetailFallbackSearch(String sourceKey, String wd, String searchToken) {
        getSearch(sourceKey, wd, searchToken, detailFallbackSearchResult, "detail_fallback_search");
    }

    private void getSearch(String sourceKey, String wd, String searchToken, MutableLiveData<AbsXml> result, String requestTag) {
        final long startedAt = System.currentTimeMillis();
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null) {
            postEmptySearchResult(result, sourceKey, searchToken);
            return;
        }
        int type = sourceBean.getType();
        trace("search", sourceBean, "开始", "method=searchContent wd=" + safe(wd) + " quick=false requestTag=" + requestTag);
        if (usesSpider(sourceBean)) {
            try {
                Spider sp = ApiConfig.get().getCSP(sourceBean);
                String search = sp.searchContent(wd, false);
                trace("search", sourceBean, "原始返回 searchContent", search);
                if(!TextUtils.isEmpty(search)){
                    json(result, search, sourceBean.getKey(), searchToken);
                } else {
                    json(result, "", sourceBean.getKey(), searchToken);
                }
            } catch (Throwable th) {
                th.printStackTrace();
                json(result, "", sourceBean.getKey(), searchToken);
            }
        } else if (type == 0 || type == 1) {
            OkGo.<String>get(sourceBean.getApi())
                    .params("wd", wd)
                    .params(type == 1 ? "ac" : null, type == 1 ? "detail" : null)
                    .tag(requestTag)
                    .execute(new AbsCallback<String>() {
                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return BoundedBody.string(response.body());
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                            final String body = response.body();
                            httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                        }

                        private void onSuccessOffMain(String body) {
                            if (type == 0) {
                                String xml = body;
                                trace("search", sourceBean, "原始返回 searchContent", xml);
                                xml(result, xml, sourceBean.getKey(), searchToken);
                            } else {
                                String json = body;
                                trace("search", sourceBean, "原始返回 searchContent", json);
                                json(result, json, sourceBean.getKey(), searchToken);
                            }
                            trace("search", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            trace("search", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            postEmptySearchResult(result, sourceBean.getKey(), searchToken);
                        }
                    });
        }else if (type == 4) {
            final String searchWd = wd;
            httpPrepareThreadPool.execute(new Runnable() {
                @Override
                public void run() {
            String extend=sourceBean.getExt();
            extend=getFixUrlDirect(extend);
            GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                    .tag(requestTag)
                    .params("wd", searchWd)
                    .params("ac" ,"detail")
                    .params("quick" ,"false");
            // 当 extend 不为空且非空字符串时添加参数
            if (extend != null && !extend.isEmpty()) {
                request.params("extend", extend);
            }
            request.execute(new AbsCallback<String>() {
                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        if (response.body() != null) {
                            return BoundedBody.string(response.body());
                        } else {
                            LOG.i("echo-t4 search-网络请求错误");
                            throw new IllegalStateException("网络请求错误");
                        }
                    }

                    @Override
                    public void onSuccess(Response<String> response) {
                        // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                        final String body = response.body();
                        httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                    }

                    private void onSuccessOffMain(String body) {
                            String json = body;
                            trace("search", sourceBean, "原始返回 searchContent", json);
                            json(result, json, sourceBean.getKey(), searchToken);
                            trace("search", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                    }

                    @Override
                    public void onError(Response<String> response) {
                        LOG.i("echo-t4 search-onError");
                        trace("search", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        super.onError(response);
                        postEmptySearchResult(result, sourceBean.getKey(), searchToken);
                    }
                });
                }
            });
        } else {
            postEmptySearchResult(result, sourceBean.getKey(), searchToken);
        }
    }
    // searchContent
    public void getQuickSearch(String sourceKey, String wd) {
        getQuickSearch(sourceKey, wd, "");
    }

    public void getQuickSearch(String sourceKey, String wd, String searchToken) {
        final long startedAt = System.currentTimeMillis();
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        if (sourceBean == null) {
            postEmptySearchResult(quickSearchResult, sourceKey, searchToken);
            return;
        }
        int type = sourceBean.getType();
        trace("quick-search", sourceBean, "开始", "method=searchContent wd=" + safe(wd) + " quick=true");
        if (usesSpider(sourceBean)) {
            try {
                Spider sp = ApiConfig.get().getCSP(sourceBean);
                String search = sp.searchContent(wd, true);
                trace("quick-search", sourceBean, "原始返回 searchContent", search);
                json(quickSearchResult, search, sourceBean.getKey(), searchToken);
            } catch (Throwable th) {
                th.printStackTrace();
                postEmptySearchResult(quickSearchResult, sourceBean.getKey(), searchToken);
            }
        } else if (type == 0 || type == 1) {
            OkGo.<String>get(sourceBean.getApi())
                    .params("wd", wd)
                    .params(type == 1 ? "ac" : null, type == 1 ? "detail" : null)
                    .tag("quick_search")
                    .execute(new AbsCallback<String>() {
                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return BoundedBody.string(response.body());
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                            final String body = response.body();
                            httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                        }

                        private void onSuccessOffMain(String body) {
                            if (type == 0) {
                                String xml = body;
                                trace("quick-search", sourceBean, "原始返回 searchContent", xml);
                                xml(quickSearchResult, xml, sourceBean.getKey(), searchToken);
                            } else {
                                String json = body;
                                trace("quick-search", sourceBean, "原始返回 searchContent", json);
                                json(quickSearchResult, json, sourceBean.getKey(), searchToken);
                            }
                            trace("quick-search", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            trace("quick-search", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            postEmptySearchResult(quickSearchResult, sourceBean.getKey(), searchToken);
                        }
                    });
        }else if (type == 4) {
            final String searchWd = wd;
            httpPrepareThreadPool.execute(new Runnable() {
                @Override
                public void run() {
            String extend=sourceBean.getExt();
            extend=getFixUrlDirect(extend);

            GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                    .tag("search")
                    .params("wd", searchWd)
                    .params("ac" ,"detail")
                    .params("quick" ,"true");
            // 当 extend 不为空且非空字符串时添加参数
            if (extend != null && !extend.isEmpty()) {
                request.params("extend", extend);
            }
            request.execute(new AbsCallback<String>() {
                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        if (response.body() != null) {
                            return BoundedBody.string(response.body());
                        } else {
                            throw new IllegalStateException("网络请求错误");
                        }
                    }

                    @Override
                    public void onSuccess(Response<String> response) {
                        // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                        final String body = response.body();
                        httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                    }

                    private void onSuccessOffMain(String body) {
                        String json = body;
                        trace("quick-search", sourceBean, "原始返回 searchContent", json);
                        json(quickSearchResult, json, sourceBean.getKey(), searchToken);
                        trace("quick-search", sourceBean, "解析完成", "elapsedMs=" + (System.currentTimeMillis() - startedAt));
                    }

                    @Override
                    public void onError(Response<String> response) {
                        super.onError(response);
                        trace("quick-search", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        postEmptySearchResult(quickSearchResult, sourceBean.getKey(), searchToken);
                    }
                });
                }
            });
        } else {
            postEmptySearchResult(quickSearchResult, sourceBean.getKey(), searchToken);
        }
    }
    // playerContent
    public void getPlay(String sourceKey, String playFlag, String progressKey, String url, String subtitleKey) {
        final long startedAt = System.currentTimeMillis();
        final int requestSeq = playRequestSeq.incrementAndGet();
        if (!resolvePushDetails && url != null && url.startsWith("push://")) {
            try {
                JSONObject redirect = new JSONObject();
                redirect.put("url", url);
                redirect.put("parse", 0);
                redirect.put("flag", playFlag);
                postPlayResult(requestSeq, redirect);
            } catch (JSONException e) {
                postPlayResult(requestSeq, null);
            }
            return;
        }
        SourceBean sourceBean = ApiConfig.get().getSource(sourceKey);
        LOG.trace("play", sourceKey, null, "开始", "method=playerContent flag=" + safe(playFlag) + " url=" + safe(url) + " seq=" + requestSeq);
        boolean pushFallback = isPushFallback(sourceKey, sourceBean);
        PushUrl pushUrl = pushFallback ? parsePushUrl(url) : createPushUrl(url);
        String requestUrl = pushUrl.url;
        if (pushFallback) {
            trace("play", sourceBean, "结束", "push-fallback elapsedMs=" + (System.currentTimeMillis() - startedAt));
            postPlayResult(requestSeq, createPushPlayResult(url, pushUrl, progressKey, subtitleKey, playFlag));
            return;
        }
        if (sourceBean == null) {
            postPlayResult(requestSeq, null);
            return;
        }
        JSONObject pushFallbackResult = sourceBean.isPush() && isDirectPushVideo(requestUrl)
                ? createDirectPlayResult(url, pushUrl, progressKey, subtitleKey, playFlag) : null;
        int type = sourceBean.getType();
        if (usesSpider(sourceBean)) {
            submitSpider(sourceBean, SPIDER_PRIORITY_PLAY, new Runnable() {
                @Override
                public void run() {
                    ExecutorService executor = Executors.newSingleThreadExecutor();
                    Future<String> future = executor.submit(new Callable<String>() {
                        @Override
                        public String call() throws Exception {
                            Spider sp = ApiConfig.get().getCSP(sourceBean);
                            if (TextUtils.isEmpty(requestUrl)) return "";
                            try {
                                trace("play", sourceBean, "请求 playerContent", "flag=" + playFlag + " url=" + requestUrl);
                                return sp.playerContent(playFlag, requestUrl, ApiConfig.get().getVipParseFlags());
                            } catch (Exception e) {
                                LOG.i("echo--getPlay--error: " + e.getMessage());
                                return "";
                            }
                        }
                    });

                    try {
                        String json = future.get(sourceBean.getPlayTimeoutSeconds(), TimeUnit.SECONDS);
                        trace("play", sourceBean, "原始返回 playerContent", json);
                        // 处理返回的 JSON
                        if (!TextUtils.isEmpty(json)) {
                            JSONObject result = normalizePlayerResult(new JSONObject(json));
                            result.put("key", url);
                            mergePushHeaders(result, pushUrl);
                            result.put("proKey", progressKey);
                            result.put("subtKey", subtitleKey);
                            if (TextUtils.isEmpty(result.optString("flag", "").trim()))
                                result.put("flag", playFlag);
                            if (TextUtils.isEmpty(result.optString("url", "")) && shouldDirectPlay(sourceBean, requestUrl)) {
                                postPlayResult(requestSeq, createDirectPlayResult(url, pushUrl, progressKey, subtitleKey, playFlag));
                            } else {
                                postPlayResult(requestSeq, result);
                            }
                            trace("play", sourceBean, "解析结果", "json=" + result.toString() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        } else {
                            postPlayResult(requestSeq, pushFallbackResult);
                        }
                    } catch (TimeoutException e) {
                        // 如果超时了，处理超时逻辑
                        LOG.i("echo--getPlay--timeout");
                        future.cancel(true);
                        postPlayResult(requestSeq, pushFallbackResult);
                    } catch (Exception e) {
                        // 捕获其他异常
                        LOG.i("echo--getPlay--error: " + e.getMessage());
                            trace("play", sourceBean, "异常", e.getClass().getSimpleName() + ":" + safe(e.getMessage()) + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                        postPlayResult(requestSeq, pushFallbackResult);
                    } finally {
                        executor.shutdown();
                    }
                }
            });
        } else if (type == 0 || type == 1) {
            JSONObject result = new JSONObject();
            try {
                result.put("key", url);
                String playUrl = sourceBean.getPlayerUrl().trim();
                if (DefaultConfig.isVideoFormat(requestUrl) && playUrl.isEmpty()) {
                    result.put("parse", 0);
                    result.put("url", requestUrl);
                } else {
                    result.put("parse", 1);
                    result.put("url", requestUrl);
                }
                mergePushHeaders(result, pushUrl);
                result.put("proKey", progressKey);
                result.put("subtKey", subtitleKey);
                result.put("playUrl", playUrl);
                result.put("flag", playFlag);
                postPlayResult(requestSeq, result);
            } catch (Throwable th) {
                th.printStackTrace();
                postPlayResult(requestSeq, pushFallbackResult);
            }
        } else if (type == 4) {
            httpPrepareThreadPool.execute(() -> {
                String extend=sourceBean.getExt();
                extend=getFixUrl(extend);

                GetRequest<String> request = OkGo.<String>get(sourceBean.getApi())
                        .tag("play")
                        .params("play", requestUrl)
                        .params("flag" ,playFlag);
                // 当 extend 不为空且非空字符串时添加参数
                if (extend != null && !extend.isEmpty()) {
                    request.params("extend", extend);
                }
                request.execute(new AbsCallback<String>() {
                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() != null) {
                                return BoundedBody.string(response.body());
                            } else {
                                throw new IllegalStateException("网络请求错误");
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            // OkGo 回调在主线程：大 JSON/XML 解析移后台，结果 postValue 回主线程
                            final String body = response.body();
                            httpPrepareThreadPool.execute(() -> onSuccessOffMain(body));
                        }

                        private void onSuccessOffMain(String body) {
                            String json = body;
                            trace("play", sourceBean, "原始返回 playerContent", json);
                            try {
                                JSONObject result = normalizePlayerResult(new JSONObject(json));
                                result.put("key", url);
                                mergePushHeaders(result, pushUrl);
                                result.put("proKey", progressKey);
                                result.put("subtKey", subtitleKey);
                                if (TextUtils.isEmpty(result.optString("flag", "").trim()))
                                    result.put("flag", playFlag);
                                postPlayResult(requestSeq, result);
                                trace("play", sourceBean, "解析结果", result.toString() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            } catch (Throwable th) {
                                th.printStackTrace();
                                postPlayResult(requestSeq, pushFallbackResult);
                            }
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            trace("play", sourceBean, "异常", "http=" + response.code() + " elapsedMs=" + (System.currentTimeMillis() - startedAt));
                            postPlayResult(requestSeq, pushFallbackResult);
                        }
                    });
            });
        }else {
            postPlayResult(requestSeq, pushFallbackResult);
        }
    }

    public void cancelPlayRequest() {
        playRequestSeq.incrementAndGet();
    }

    private boolean shouldDirectPlay(SourceBean sourceBean, String requestUrl) {
        return sourceBean != null
                && !TextUtils.isEmpty(requestUrl)
                && (requestUrl.startsWith("http://") || requestUrl.startsWith("https://"));
    }

    private JSONObject createDirectPlayResult(String rawUrl, PushUrl pushUrl, String progressKey, String subtitleKey, String playFlag) {
        try {
            JSONObject result = new JSONObject();
            result.put("key", rawUrl);
            result.put("proKey", progressKey);
            result.put("subtKey", subtitleKey);
            result.put("flag", playFlag);
            result.put("parse", 0);
            result.put("jx", 0);
            result.put("url", pushUrl.url);
            mergePushHeaders(result, pushUrl);
            LOG.i("echo--getPlay--direct:" + pushUrl.url);
            return result;
        } catch (Throwable th) {
            th.printStackTrace();
            return null;
        }
    }

    private JSONObject normalizePlayerResult(JSONObject result) {
        if (result == null) return null;
        try {
            String playUrl = result.optString("playUrl", "");
            String url = result.optString("url", "");
            if (TextUtils.isEmpty(url)) return result;
            if (url.startsWith("[") && url.endsWith("]")) {
                JSONArray array = new JSONArray(url);
                for (int i = 0; i < array.length(); i++) {
                    Object item = array.get(i);
                    if (item instanceof String) {
                        String str = (String) item;
                        if (str.startsWith("proxy://")) {
                            str = DefaultConfig.checkReplaceProxy(str);
                            array.put(i, str);
                        } else if (str.startsWith("video://")) {
                            str = str.substring(8);
                            array.put(i, str);
                        }
                    }
                }
                result.put("url", array.toString());
                result.put("parse", 0);
                return result;
            }
            if (url.startsWith("video://")) {
                url = url.substring(8);
                result.put("url", url);
                result.put("parse", 1);
            } else if (url.startsWith("proxy://")) {
                url = DefaultConfig.checkReplaceProxy(url);
                result.put("url", url);
                result.put("parse", 0);
            } else if (playUrl.length() == 0
                    && DefaultConfig.isVideoFormat(url)
                    && !result.has("parse")
                    && !result.has("jx")) {
                result.put("parse", 0);
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
        return result;
    }

    /** type 3 是爬虫源，走 Spider 协议调用。 */
    private static boolean usesSpider(SourceBean sourceBean) {
        return sourceBean != null && sourceBean.getType() == 3;
    }

    private boolean isPushFallback(String sourceKey, SourceBean sourceBean) {
        return PUSH_FALLBACK.equals(sourceKey) || (sourceBean != null && PUSH_AGENT.equals(sourceBean.getKey()) && sourceBean.getType() == -1);
    }

    private boolean isCastPushUrl(String url) {
        return !TextUtils.isEmpty(url) && url.contains(PUSH_HEADERS_MARKER);
    }

    private AbsXml createPushDetail(String url, String sourceKey) {
        AbsXml data = new AbsXml();
        data.sourceKey = sourceKey;
        Movie movie = new Movie();
        movie.videoList = new ArrayList<>();
        Movie.Video video = new Movie.Video();
        video.id = url;
        video.name = "推送播放";
        video.type = "推送";
        video.sourceKey = sourceKey;
        video.urlBean = new Movie.Video.UrlBean();
        video.urlBean.infoList = new ArrayList<>();
        Movie.Video.UrlBean.UrlInfo urlInfo = new Movie.Video.UrlBean.UrlInfo();
        urlInfo.flag = PUSH_DIRECT_FLAG;
        urlInfo.beanList = new ArrayList<>();
        for (String line : url.split("\\r?\\n")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            String name = "播放 " + (urlInfo.beanList.size() + 1);
            String address = line;
            int separator = line.indexOf('$');
            // URL 本身可以包含 '$'；只有标题位于协议之前时才作为分隔符。
            if (separator > 0 && !line.matches("(?i)^[a-z][a-z0-9+.-]*://.*")
                    && line.substring(separator + 1).trim().matches("(?i)^[a-z][a-z0-9+.-]*://.*")) {
                name = line.substring(0, separator).trim();
                address = line.substring(separator + 1).trim();
            }
            // 普通分享文本的文案可出现在 URL 前后；只裁掉空白/标点，保留签名的 +、%、$ 和头标记。
            java.util.regex.Matcher link = java.util.regex.Pattern.compile("(?i)https?://[^\\s<>\"，。；！]+")
                    .matcher(address);
            if (link.find()) {
                address = link.group();
            } else if (!address.matches("(?i)^(rtsp|rtmp|file|content)://.*")) {
                continue;
            }
            urlInfo.beanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean(name, address));
        }
        if (urlInfo.beanList.isEmpty()) {
            data.msg = "未识别可播放地址，请检查链接或分享内容";
            data.movie = movie;
            return data;
        }
        StringBuilder urls = new StringBuilder();
        for (Movie.Video.UrlBean.UrlInfo.InfoBean item : urlInfo.beanList) {
            if (urls.length() > 0) urls.append('#');
            urls.append(item.name).append('$').append(item.url);
        }
        urlInfo.urls = urls.toString();
        if (!urlInfo.beanList.get(0).name.startsWith("播放 ")) video.name = urlInfo.beanList.get(0).name;
        Movie.Video.UrlBean.UrlInfo sniffInfo = new Movie.Video.UrlBean.UrlInfo();
        sniffInfo.flag = PUSH_SNIFF_FLAG;
        sniffInfo.urls = urlInfo.urls;
        sniffInfo.beanList = new ArrayList<>();
        for (Movie.Video.UrlBean.UrlInfo.InfoBean item : urlInfo.beanList) {
            sniffInfo.beanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean(item.name, item.url));
        }
        // 默认依地址选路；两条线路保留同一原始地址，用户可随时手动切换。
        if (shouldSniffPushUrl(urlInfo.beanList.get(0).url)) {
            video.urlBean.infoList.add(sniffInfo);
            video.urlBean.infoList.add(urlInfo);
        } else {
            video.urlBean.infoList.add(urlInfo);
            video.urlBean.infoList.add(sniffInfo);
        }
        movie.videoList.add(video);
        data.movie = movie;
        return data;
    }

    private JSONObject createPushPlayResult(String rawUrl, PushUrl pushUrl, String progressKey, String subtitleKey, String playFlag) {
        try {
            JSONObject result = new JSONObject();
            result.put("key", rawUrl);
            result.put("proKey", progressKey);
            result.put("subtKey", subtitleKey);
            result.put("flag", playFlag);
            boolean sniff = PUSH_SNIFF_FLAG.equals(playFlag)
                    || (!PUSH_DIRECT_FLAG.equals(playFlag) && shouldSniffPushUrl(rawUrl));
            result.put("parse", sniff ? 1 : 0);
            result.put("url", pushUrl.url);
            mergePushHeaders(result, pushUrl);
            return result;
        } catch (Throwable th) {
            th.printStackTrace();
            return null;
        }
    }

    private boolean shouldSniffPushUrl(String rawUrl) {
        PushUrl parsed = parsePushUrl(rawUrl);
        return isHttpPushUrl(parsed.url) && !DefaultConfig.isVideoFormat(parsed.url) && !isCastPushUrl(rawUrl);
    }

    private void mergePushHeaders(JSONObject result, PushUrl pushUrl) {
        if (result == null || pushUrl == null || pushUrl.headers.isEmpty()) return;
        try {
            JSONObject header = result.optJSONObject("header");
            if (header == null) header = result.optJSONObject("headers");
            if (header == null) header = new JSONObject();
            for (String key : pushUrl.headers.keySet()) {
                header.put(key, pushUrl.headers.get(key));
            }
            result.put("header", header);
        } catch (Throwable ignored) {
        }
    }

    private PushUrl createPushUrl(String rawUrl) {
        PushUrl pushUrl = new PushUrl();
        pushUrl.url = rawUrl == null ? "" : rawUrl;
        return pushUrl;
    }

    private PushUrl parsePushUrl(String rawUrl) {
        PushUrl pushUrl = createPushUrl(rawUrl);
        parseMarkedHeaders(pushUrl);
        return pushUrl;
    }

    private boolean parseMarkedHeaders(PushUrl pushUrl) {
        String marker = PUSH_HEADERS_MARKER;
        int start = pushUrl.url.indexOf(marker);
        if (start < 0) return false;
        int valueStart = start + marker.length();
        int end = pushUrl.url.indexOf('@', valueStart);
        if (end < 0) return false;
        try {
            String text = URLDecoder.decode(pushUrl.url.substring(valueStart, end), "UTF-8");
            JSONObject json = new JSONObject(text);
            Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                String value = json.optString(key, "");
                if (!TextUtils.isEmpty(key)) pushUrl.headers.put(key, value);
            }
            pushUrl.url = pushUrl.url.substring(0, start) + pushUrl.url.substring(end + 1);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static class PushUrl {
        String url = "";
        HashMap<String, String> headers = new HashMap<>();
    }

    private void postPlayResult(int requestSeq, JSONObject result) {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (requestSeq != playRequestSeq.get()) {
                    LOG.i("echo--getPlay--ignore stale result");
                    return;
                }
                playResult.setValue(result);
            }
        });
    }

    private static final ConcurrentHashMap<String, String> extendCache = new ConcurrentHashMap<>();

    private String getFixUrl(final String extend) {
        return getFixUrl(extend, 20);
    }

    private String getFixUrl(final String extend, final long timeoutSeconds) {
        if (TextUtils.isEmpty(extend)) return "";
        if(!extend.startsWith("http"))return extend;
        final String key = MD5.string2MD5(extend);
        if (extendCache.containsKey(key)) {
            LOG.i("echo-getFixUrl Cache");
            return extendCache.get(key);
        }
        Future<String> future = extendFetchThreadPool.submit(new Callable<String>() {
            @Override
            public String call() {
                String result = extend;
                if (extend.startsWith("http://127.0.0.1")) {
                    String path = extend.replaceAll("^http.+/file/", FileUtils.getRootPath() + "/");
                    path = path.replaceAll("localhost/", "/");
                    result = FileUtils.readFileToString(path, "UTF-8");
                    result = tryMinifyJson(result);
                    if (extendCache.size() > 256) extendCache.clear();
                    extendCache.putIfAbsent(key, result);
                } else if (extend.startsWith("http")) {
                    result = OkHttp.string(extend, null);
                    if (!result.isEmpty()) {
                        result = tryMinifyJson(result);
                        if(result.length()>2500)result = extend;
                        if (extendCache.size() > 256) extendCache.clear();
                    extendCache.putIfAbsent(key, result);
                    }
                }
                return result;
            }
        });

        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            te.printStackTrace();
            future.cancel(true);
            return extend;
        } catch (InterruptedException ie) {
            // 切站源取消等待：恢复中断标志，调用方据此放弃发旧请求
            Thread.currentThread().interrupt();
            future.cancel(true);
            return extend;
        } catch (Exception e) {
            e.printStackTrace();
            return extend;
        }
    }

    private String tryMinifyJson(String raw) {
        try {
            raw = raw.trim();
            JsonElement jsonElement = JsonParser.parseString(raw);
            return gson.toJson(jsonElement);
        } catch (Exception e) {
            return raw;
        }
    }

    private MovieSort.SortFilter getSortFilter(JsonObject obj) {
        String key = obj.get("key").getAsString();
        String name = obj.get("name").getAsString();
        JsonArray kv = obj.getAsJsonArray("value");
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        for (JsonElement ele : kv) {
            JsonObject ele_obj = ele.getAsJsonObject();
            String values_key=ele_obj.has("n")?ele_obj.get("n").getAsString():"";
            String values_value=ele_obj.has("v")?ele_obj.get("v").getAsString():"";
            values.put(values_key, values_value);
        }
        MovieSort.SortFilter filter = new MovieSort.SortFilter();
        filter.key = key;
        filter.name = name;
        filter.values = values;
        return filter;
    }

    private AbsSortXml sortJson(MutableLiveData<AbsSortXml> result, String json) {
        try {
            if (TextUtils.isEmpty(json)) {
                return new AbsSortJson().toAbsSortXml();
            }
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            AbsSortJson sortJson = gson.fromJson(obj, new TypeToken<AbsSortJson>() {
            }.getType());
            AbsSortXml data = sortJson.toAbsSortXml();
            try {
                if (obj.has("filters")) {
                    LinkedHashMap<String, ArrayList<MovieSort.SortFilter>> sortFilters = new LinkedHashMap<>();
                    JsonObject filters = obj.getAsJsonObject("filters");
                    for (String key : filters.keySet()) {
                        ArrayList<MovieSort.SortFilter> sortFilter = new ArrayList<>();
                        JsonElement one = filters.get(key);
                        if (one.isJsonObject()) {
                            sortFilter.add(getSortFilter(one.getAsJsonObject()));
                        } else {
                            for (JsonElement ele : one.getAsJsonArray()) {
                                sortFilter.add(getSortFilter(ele.getAsJsonObject()));
                            }
                        }
                        sortFilters.put(key, sortFilter);
                    }
                    if (data.classes != null && data.classes.sortList != null) {
                        for (MovieSort.SortData sort : data.classes.sortList) {
                            if (sortFilters.containsKey(sort.id) && sortFilters.get(sort.id) != null) {
                                sort.filters = sortFilters.get(sort.id);
                            }
                        }
                    }
                }
            } catch (Throwable th) {

            }
            return data;
        } catch (Exception e) {
            return null;
        }
    }

    private AbsSortXml sortXml(MutableLiveData<AbsSortXml> result, String xml) {
        try {
            XStream xstream = new XStream(new DomDriver());//创建Xstram对象
            xstream.autodetectAnnotations(true);
            xstream.processAnnotations(AbsSortXml.class);
            xstream.ignoreUnknownElements();
            AbsSortXml data = (AbsSortXml) xstream.fromXML(xml);
            for (MovieSort.SortData sort : data.classes.sortList) {
                if (sort.filters == null) {
                    sort.filters = new ArrayList<>();
                }
            }
            return data;
        } catch (Exception e) {
            return null;
        }
    }

    private void absXml(AbsXml data, String sourceKey) {
        absXml(data, sourceKey, "");
    }

    private void absXml(AbsXml data, String sourceKey, String searchToken) {
        data.sourceKey = sourceKey;
        data.searchToken = searchToken;
        if (data.movie != null && data.movie.videoList != null) {
            for (Movie.Video video : data.movie.videoList) {
                if (video.urlBean != null && video.urlBean.infoList != null) {
                    for (Movie.Video.UrlBean.UrlInfo urlInfo : video.urlBean.infoList) {
                        String[] str = null;
                        if (urlInfo.urls.contains("#")) {
                            str = urlInfo.urls.split("#");
                        } else {
                            str = new String[]{urlInfo.urls};
                        }
                        List<Movie.Video.UrlBean.UrlInfo.InfoBean> infoBeanList = new ArrayList<>();
//                        for (String s : str) {
//                            if (s.contains("$")) {
//                                String[] ss = s.split("\\$");
//                                if (ss.length >= 2) {
//                                    infoBeanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean(ss[0], ss[1]));
//                                }
//                                //infoBeanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean(s.substring(0, s.indexOf("$")), s.substring(s.indexOf("$") + 1)));
//                            }
//                        }
                        for (String s : str) {
                            String[] ss = s.split("\\$", 2);
                            if (ss.length > 0) {
                                if (ss.length >= 2) {
                                    infoBeanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean(ss[0], ss[1]));
                                } else {
                                    infoBeanList.add(new Movie.Video.UrlBean.UrlInfo.InfoBean((infoBeanList.size() + 1) + "", ss[0]));
                                }
                            }
                        }
                        urlInfo.beanList = infoBeanList;
                    }
                }
                video.sourceKey = sourceKey;
            }
        }
    }

    private AbsXml checkPush(AbsXml data) {
        if (data.movie == null || data.movie.videoList == null || data.movie.videoList.isEmpty()) return data;
        Movie.Video video = data.movie.videoList.get(0);
        if (video == null || video.urlBean == null || video.urlBean.infoList == null) return data;
        for (int i = 0; i < video.urlBean.infoList.size(); i++) {
            Movie.Video.UrlBean.UrlInfo route = video.urlBean.infoList.get(i);
            if (route == null || route.beanList == null) continue;
            for (Movie.Video.UrlBean.UrlInfo.InfoBean episode : route.beanList) {
                if (episode.url == null || !episode.url.startsWith("push://")) continue;
                ExecutorService executor = Executors.newSingleThreadExecutor();
                Future<AbsXml> request = executor.submit(() -> resolvePushDetail(decodePushUrl(episode.url), data.sourceKey));
                try {
                    AbsXml resolved = request.get(15, TimeUnit.SECONDS);
                    Movie.Video pushed = resolved == null || resolved.movie == null || resolved.movie.videoList == null
                            || resolved.movie.videoList.isEmpty() ? null : resolved.movie.videoList.get(0);
                    if (pushed != null && pushed.urlBean != null && pushed.urlBean.infoList != null
                            && !pushed.urlBean.infoList.isEmpty()) {
                        if (route.beanList.size() == 1) video.urlBean.infoList.remove(i);
                        else route.beanList.remove(episode);
                        video.urlBean.infoList.addAll(pushed.urlBean.infoList);
                        video.sourceKey = pushed.sourceKey;
                        video.id = decodePushUrl(episode.url);
                        return data;
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return data;
                } catch (Exception e) {
                    LOG.i("echo--push-detail--error: " + e.getMessage());
                } finally {
                    request.cancel(true);
                    executor.shutdownNow();
                }
                episode.name = "解析失败 >>> " + episode.name;
            }
        }
        return data;
    }

    private AbsXml resolvePushDetail(String url, String sourceKey) throws Exception {
        if (TextUtils.isEmpty(url)) return null;
        SourceBean source = ApiConfig.get().getSource(sourceKey);
        if (source == null || !source.isPush()) source = ApiConfig.get().getPushSourceBean();
        if (isCastPushUrl(url) || isPushFallback(source.getKey(), source)) {
            return createPushDetail(url, PUSH_FALLBACK);
        }
        AbsXml data = null;
        try {
        if (usesSpider(source)) {
            List<String> ids = new ArrayList<>();
            ids.add(url);
            data = json(null, ApiConfig.get().getCSP(source).detailContent(ids), source.getKey());
        } else if (source.getType() == 0 || source.getType() == 1 || source.getType() == 4) {
            GetRequest<String> request = OkGo.<String>get(source.getApi())
                    .params("ac", source.getType() == 0 ? "videolist" : "detail")
                    .params("ids", url);
            if (!TextUtils.isEmpty(source.getExt())) request.params("extend", getFixUrlDirect(source.getExt()));
            try (okhttp3.Response response = request.execute()) {
                String body = response.body() == null ? "" : BoundedBody.string(response.body());
                data = source.getType() == 0 ? xml(null, body, source.getKey()) : json(null, body, source.getKey());
            }
        }
        } catch (Exception e) {
            if (!containsHttpPushUrl(url)) throw e;
        }
        if (!hasPlayableDetail(data) && containsHttpPushUrl(url)) return createPushDetail(url, PUSH_FALLBACK);
        return data;
    }
    public void postDetailClean(AbsXml data, int index) {
        // 详情回帖前摘工具伪线路（摸鱼弹幕搜索），
        // XML/push 合并哪条路进来都不许上屏（Koh 全局删）。
        if (data != null && data.movie != null && data.movie.videoList != null) {
            for (Movie.Video v : data.movie.videoList) {
                if (v != null && v.urlBean != null && v.urlBean.infoList != null) {
                    v.urlBean.infoList.removeIf(l -> l != null
                            && Movie.Video.UrlBean.UrlInfo.isToolFlag(l.flag));
                }
            }
        }
        if (index == 0) {
            detailResult.postValue(data);
        }
    }

    private AbsXml xml(MutableLiveData<AbsXml> result, String xml, String sourceKey) {
        return xml(result, xml, sourceKey, "");
    }

    private AbsXml xml(MutableLiveData<AbsXml> result, String xml, String sourceKey, String searchToken) {
        try {
            XStream xstream = new XStream(new DomDriver());//创建Xstram对象
            xstream.autodetectAnnotations(true);
            xstream.processAnnotations(AbsXml.class);
            xstream.ignoreUnknownElements();
            if (xml.contains("<year></year>")) {
                xml = xml.replace("<year></year>", "<year>0</year>");
            }
            if (xml.contains("<state></state>")) {
                xml = xml.replace("<state></state>", "<state>0</state>");
            }
            AbsXml data = (AbsXml) xstream.fromXML(xml);
            absXml(data, sourceKey, searchToken);
            trace("parse", ApiConfig.get().getSource(sourceKey), "XML解析结果", summarizeXml(data));
            if (searchResult == result) {
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_SEARCH_RESULT, data));
            } else if (quickSearchResult == result) {
                postSearchResult(result, data);
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH_RESULT, data));
            } else if (result != null) {
                if (result == detailResult) {
                	data = checkPush(data);
                    postDetailClean(data,0);
                }else if (!isStaleList(result, searchToken)) {
                    postSearchResult(result, data);
                }
            }
            return data;
        } catch (Exception e) {
            LOG.trace("parse", sourceKey, null, "XML解析异常", e.getClass().getSimpleName() + ":" + safe(e.getMessage()));
            if (searchResult == result || quickSearchResult == result || detailFallbackSearchResult == result) {
                postEmptySearchResult(result, sourceKey, searchToken);
            } else if (result != null) {
                if (result == detailResult) {
                    AbsXml data = new AbsXml();
                    data.sourceKey = sourceKey;
                    result.postValue(data);
                } else if (!isStaleList(result, searchToken)) {
                    result.postValue(null);
                }
            }
            return null;
        }
    }

    private AbsXml json(MutableLiveData<AbsXml> result, String json, String sourceKey) {
        return json(result, json, sourceKey, "");
    }

    private AbsXml json(MutableLiveData<AbsXml> result, String json, String sourceKey, String searchToken) {
        try {
            AbsJson absJson = gson.fromJson(json, new TypeToken<AbsJson>() {
            }.getType());
            AbsXml data = absJson.toAbsXml();
            absXml(data, sourceKey, searchToken);
            trace("parse", ApiConfig.get().getSource(sourceKey), "JSON解析结果", summarizeXml(data));
            if (searchResult == result) {
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_SEARCH_RESULT, data));
            } else if (quickSearchResult == result) {
                postSearchResult(result, data);
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH_RESULT, data));
            } else if (result != null) {
                if (result == detailResult) {
                	data = checkPush(data);
                    postDetailClean(data,0);
                }else if (!isStaleList(result, searchToken)) {
                    postSearchResult(result, data);
                }
            }
            return data;
        } catch (Exception e) {
            LOG.trace("parse", sourceKey, null, "JSON解析异常", e.getClass().getSimpleName() + ":" + safe(e.getMessage()));
            if (searchResult == result || quickSearchResult == result || detailFallbackSearchResult == result) {
                postEmptySearchResult(result, sourceKey, searchToken);
            } else if (result != null) {
                if (result == detailResult) {
                    AbsXml data = new AbsXml();
                    data.sourceKey = sourceKey;
                    result.postValue(data);
                } else if (!isStaleList(result, searchToken)) {
                    result.postValue(null);
                }
            }
            return null;
        }
    }

    private String getFixUrlDirect(final String extend) {
        if (TextUtils.isEmpty(extend)) return "";
        if (!extend.startsWith("http")) return extend;
        final String key = MD5.string2MD5(extend);
        if (extendCache.containsKey(key)) {
            return extendCache.get(key);
        }
        String result = extend;
        try {
            if (extend.startsWith("http://127.0.0.1")) {
                String path = extend.replaceAll("^http.+/file/", FileUtils.getRootPath() + "/");
                path = path.replaceAll("localhost/", "/");
                result = FileUtils.readFileToString(path, "UTF-8");
                result = tryMinifyJson(result);
                extendCache.putIfAbsent(key, result);
            } else {
                result = OkHttp.string(extend, null);
                if (!TextUtils.isEmpty(result)) {
                    result = tryMinifyJson(result);
                    if (result.length() > 2500) result = extend;
                    if (extendCache.size() > 256) extendCache.clear();
                    extendCache.putIfAbsent(key, result);
                }
            }
        } catch (Throwable th) {
            th.printStackTrace();
            return extend;
        }
        return result;
    }

    private void postEmptySearchResult(MutableLiveData<AbsXml> result, String sourceKey) {
        postEmptySearchResult(result, sourceKey, "");
    }

    private void postEmptySearchResult(MutableLiveData<AbsXml> result, String sourceKey, String searchToken) {
        AbsXml data = new AbsXml();
        data.sourceKey = sourceKey;
        data.searchToken = searchToken;
        if (searchResult == result) {
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_SEARCH_RESULT, data));
        } else if (quickSearchResult == result) {
            postSearchResult(result, data);
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH_RESULT, data));
        } else if (result != null) {
            postSearchResult(result, data);
        }
    }

    private void postSearchResult(final MutableLiveData<AbsXml> result, final AbsXml data) {
        if (result == detailFallbackSearchResult) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    result.setValue(data);
                }
            });
        } else {
            result.postValue(data);
        }
    }

    @Override
    protected void onCleared() {
        super.onCleared();
    }
}
