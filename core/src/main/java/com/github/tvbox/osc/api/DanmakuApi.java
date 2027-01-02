package com.github.tvbox.osc.api;

import com.github.tvbox.osc.util.BoundedBody;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import androidx.annotation.NonNull;
import androidx.collection.ArrayMap;

import com.github.catvod.net.OkHttp;
import com.github.tvbox.osc.bean.DanmuSearchResult;
import com.github.tvbox.osc.util.DanmuHelper;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.catvod.crawler.js.Trans;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.Response;

public class DanmakuApi {
    private static final String TAG = DanmakuApi.class.getSimpleName();
    private static final long BUILTIN_TIMEOUT = TimeUnit.SECONDS.toMillis(20);
    private static final int BUILTIN_MAX_RETRY = 2;
    private static final int EPISODE_QUERY_NUMBER = 0;
    private static final int EPISODE_QUERY_EMPTY = 1;
    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static final AtomicInteger searchSeq = new AtomicInteger();

    public interface SearchCallback {
        void onFound(String url);

        /** LogVar 接口匹配到的实际剧名/集名，壳层 toast 用；旧实现可以只覆写 onFound(url)。 */
        default void onFound(String url, String animeTitle, String episodeTitle) {
            onFound(url);
        }

        default void onNotFound() {
        }

        /** 失败原因说清（没找到剧/没这一集/弹幕为空/服务连不上），壳层直接 toast。 */
        default void onNotFound(String reason) {
            onNotFound();
        }
    }

    public interface SearchListCallback {
        void onSuccess(List<DanmuSearchResult> results);

        void onError(String message);
    }

    public interface SearchResultCallback {
        void onSuccess(String danmu);

        void onError(String message);
    }

    /** LogVar、壳子地址、接口自带任一有即可开启；总开关由调用方
     *  （手动开/自动路径）判定，这里不再叠加，免得误报未配置。 */
    public static boolean canSearch() {
        return !candidateApiUrls().isEmpty();
    }

    public static boolean hasCustomApi() {
        return canSearch();
    }

    /** 壳子专用地址是否已填：LogVar 排第一，壳子、接口自带依次兜底；
     *  设置里壳子/LogVar 都不填时，候选只剩接口自带，照样能开。 */
    public static boolean hasShellApi() {
        String shell = Hawk.get("danmaku_shell_base", "");
        return shell != null && !shell.trim().isEmpty();
    }

    public static String getDisplayApiUrl() {
        return getApiUrl();
    }

    public static void setCustomApi(String api) {
        Hawk.put(HawkConfig.DANMU_API, api);
    }

    public static void search(String name, String episode, SearchCallback callback) {
        java.util.List<String> candidates = candidateApiUrls();
        if (candidates.isEmpty() || callback == null) {
            if (callback != null) callback.onNotFound();
            return;
        }
        searchCandidate(name, episode, callback, candidates, 0);
    }

    private static void searchCandidate(String name, String episode,
                                        SearchCallback callback,
                                        java.util.List<String> candidates, int index) {
        if (index >= candidates.size()) {
            callback.onNotFound();
            return;
        }
        searchOne(candidates.get(index), name, episode, new SearchCallback() {
            @Override public void onFound(String url) { callback.onFound(url); }
            @Override public void onFound(String url, String a, String e) {
                callback.onFound(url, a, e);
            }
            @Override public void onNotFound() {
                searchCandidate(name, episode, callback, candidates, index + 1);
            }
            @Override public void onNotFound(String reason) {
                if (index + 1 < candidates.size())
                    searchCandidate(name, episode, callback, candidates, index + 1);
                else callback.onNotFound(reason);
            }
        });
    }

    private static void searchOne(String apiUrl, String name, String episode,
                                  SearchCallback callback) {
//        LOG.i("echo-danmaku search apiUrl: " + apiUrl);
        if (TextUtils.isEmpty(apiUrl) || callback == null) return;
        try {
            OkHttp.cancel(TAG);
            int seq = searchSeq.incrementAndGet();
//            LOG.i("echo-danmaku search title: " + safeLog(name) + ", episode: " + safeLog(episode));
            if (!hasPlaceholder(apiUrl) && !isDanmakuSearchApi(apiUrl)) {
                if (isShellApiUrl(apiUrl)) {
                    searchShellLikeLogvar(apiUrl, cleanTitle(name), cleanEpisode(episode, name), callback, seq);
                } else {
                    searchBuiltin(apiUrl, cleanTitle(name), cleanEpisode(episode, name), callback, 0, seq);
                }
                return;
            }
            newCall(apiUrl, name, episode).enqueue(new Callback() {
                @Override
                public void onFailure(@NonNull Call call, @NonNull IOException e) {
                    if (!isCurrentSearch(seq)) return;
                    LOG.e("echo-danmaku search error: " + e.getMessage());
                    notifyNotFound(callback, seq);
                }

                @Override
                public void onResponse(@NonNull Call call, @NonNull Response response) {
                    if (!isCurrentSearch(seq)) return;
                    try {
                        String body = response.body() == null ? "" : BoundedBody.string(response.body());
                        String url = parseUrl(body);
                        if (!TextUtils.isEmpty(url) && isCurrentSearch(seq)) {
                            handler.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (isCurrentSearch(seq)) callback.onFound(url);
                                }
                            });
                        } else {
                            notifyNotFound(callback, seq);
                        }
                    } catch (Throwable th) {
                        LOG.e("echo-danmaku search parse error: " + th.getMessage());
                        notifyNotFound(callback, seq);
                    }
                }
            });
        } catch (Throwable th) {
            LOG.e("echo-danmaku search start error: " + th.getMessage());
            notifyNotFound(callback, searchSeq.get());
        }
    }

    public static void searchList(String name, String episode, SearchListCallback callback) {
        if (callback == null) return;
        OkHttp.cancel(TAG);
        int seq = searchSeq.incrementAndGet();
        // 手动列表与自动搜索同序：LogVar > 壳子专用 > 接口自带，逐个兜底，
        // 不许只试第一个就报空（设置不填时第一个就是接口自带）。
        searchListCandidate(candidateApiUrls(), 0, name, episode, callback, seq);
    }

    private static void searchListCandidate(java.util.List<String> candidates, int index,
                                            String name, String episode,
                                            SearchListCallback callback, int seq) {
        if (!isCurrentSearch(seq)) return;
        if (index >= candidates.size()) {
            notifySearchListError(callback, seq, "弹幕搜索接口为空");
            return;
        }
        String apiUrl = candidates.get(index);
        if (!hasPlaceholder(apiUrl) && !isDanmakuSearchApi(apiUrl)) {
            searchBuiltinList(apiUrl, cleanTitle(name), new SearchListCallback() {
                @Override public void onSuccess(List<DanmuSearchResult> results) {
                    if (results != null && !results.isEmpty())
                        notifySearchListSuccess(callback, seq, results);
                    else searchListCandidate(candidates, index + 1, name, episode, callback, seq);
                }
                @Override public void onError(String message) {
                    if (index + 1 < candidates.size())
                        searchListCandidate(candidates, index + 1, name, episode, callback, seq);
                    else notifySearchListError(callback, seq, message);
                }
            }, seq);
            return;
        }
        try {
            newCall(apiUrl, name, episode).enqueue(new Callback() {
                @Override
                public void onFailure(@NonNull Call call, @NonNull IOException e) {
                    if (!isCurrentSearch(seq)) return;
                    if (index + 1 < candidates.size())
                        searchListCandidate(candidates, index + 1, name, episode, callback, seq);
                    else notifySearchListError(callback, seq, getErrorMessage(e));
                }

                @Override
                public void onResponse(@NonNull Call call, @NonNull Response response) {
                    try {
                        if (!isCurrentSearch(seq)) return;
                        if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
                        String body = response.body() == null ? "" : BoundedBody.string(response.body());
                        List<DanmuSearchResult> results = parseSearchList(body);
                        if (results != null && !results.isEmpty())
                            notifySearchListSuccess(callback, seq, results);
                        else searchListCandidate(candidates, index + 1, name, episode, callback, seq);
                    } catch (Throwable th) {
                        if (index + 1 < candidates.size())
                            searchListCandidate(candidates, index + 1, name, episode, callback, seq);
                        else notifySearchListError(callback, seq, getErrorMessage(th));
                    } finally {
                        response.close();
                    }
                }
            });
        } catch (Throwable th) {
            if (index + 1 < candidates.size())
                searchListCandidate(candidates, index + 1, name, episode, callback, seq);
            else notifySearchListError(callback, seq, getErrorMessage(th));
        }
    }

    public static void loadSearchResult(DanmuSearchResult result, SearchResultCallback callback) {
        if (callback == null) return;
        OkHttp.cancel(TAG);
        int seq = searchSeq.incrementAndGet();
        if (result == null || TextUtils.isEmpty(result.getUrl())) {
            notifySearchResultError(callback, seq, "弹幕地址为空");
            return;
        }
        if (!result.isBuiltIn()) {
            notifySearchResultSuccess(callback, seq, result.getUrl());
            return;
        }
        OkHttp.newCall(OkHttp.client(BUILTIN_TIMEOUT), result.getUrl(), TAG).enqueue(new Callback() {
            @Override
            public void onFailure(@NonNull Call call, @NonNull IOException e) {
                notifySearchResultError(callback, seq, getErrorMessage(e));
            }

            @Override
            public void onResponse(@NonNull Call call, @NonNull Response response) {
                try {
                    if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
                    String body = response.body() == null ? "" : BoundedBody.string(response.body());
                    String danmu = commentJsonToXml(body);
                    if (TextUtils.isEmpty(danmu)) throw new IOException("未获取到弹幕内容");
                    notifySearchResultSuccess(callback, seq, danmu);
                } catch (Throwable th) {
                    notifySearchResultError(callback, seq, getErrorMessage(th));
                } finally {
                    response.close();
                }
            }
        });
    }

    public static void cancel() {
        searchSeq.incrementAndGet();
        OkHttp.cancel(TAG);
    }

    /** 用户自定义的 LogVar 型弹幕服务根地址；占位符/搜索型接口返回空 */
    public static String getCustomDanmakuBaseUrl() {
        String url = getApiUrl();
        if (TextUtils.isEmpty(url) || hasPlaceholder(url) || isDanmakuSearchApi(url)) return "";
        return normalizeBaseUrl(url);
    }

    /** 同步 GET，返回响应体；失败抛 IOException，由调用方在 IO 线程处理 */
    public static String httpGetString(String url) throws IOException {
        Call call = OkHttp.newCall(OkHttp.client(BUILTIN_TIMEOUT), url, TAG);
        Response response = call.execute();
        try {
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
            return response.body() == null ? "" : BoundedBody.string(response.body());
        } finally {
            response.close();
        }
    }

    private static boolean isShellApiUrl(String apiUrl) {
        String shell = Hawk.get("danmaku_shell_base", "");
        return shell != null && !shell.trim().isEmpty()
                && normalizeBaseUrl(shell.trim()).equals(normalizeBaseUrl(apiUrl));
    }

    /** 壳子弹幕框与 LogVar 同逻辑：先 search/anime -> bangumi 选集 -> comment，
     *  没结果再回落 search/episodes。自建服务 search/episodes 聚合慢，
     *  只走那条容易误判未搜到；放 LogVar 秒加载就是这条路。 */
    private static void searchShellLikeLogvar(String apiUrl, String name, String episode,
                                              SearchCallback callback, int seq) {
        SearchCallback fallback = new SearchCallback() {
            @Override public void onFound(String url) { callback.onFound(url); }
            @Override public void onFound(String url, String a, String e) { callback.onFound(url, a, e); }
            @Override public void onNotFound() {
                if (isCurrentSearch(seq)) searchBuiltin(apiUrl, name, episode, callback, 0, seq);
            }
            @Override public void onNotFound(String reason) { onNotFound(); }
        };
        searchBuiltinAnime(normalizeBaseUrl(apiUrl), Trans.t2s(name == null ? "" : name),
                Trans.t2s(episode == null ? "" : episode), fallback, seq, true);
    }

    private static void searchBuiltinList(String apiUrl, String name, SearchListCallback callback, int seq) {
        String baseUrl = normalizeBaseUrl(apiUrl);
        String searchUrl = baseUrl + "/api/v2/search/episodes?anime=" + encode(Trans.t2s(name == null ? "" : name));
        OkHttp.newCall(OkHttp.client(BUILTIN_TIMEOUT), searchUrl, TAG).enqueue(new Callback() {
            @Override
            public void onFailure(@NonNull Call call, @NonNull IOException e) {
                notifySearchListError(callback, seq, getErrorMessage(e));
            }

            @Override
            public void onResponse(@NonNull Call call, @NonNull Response response) {
                try {
                    if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
                    String body = response.body() == null ? "" : BoundedBody.string(response.body());
                    notifySearchListSuccess(callback, seq, parseBuiltinSearchList(body, baseUrl));
                } catch (Throwable th) {
                    notifySearchListError(callback, seq, getErrorMessage(th));
                } finally {
                    response.close();
                }
            }
        });
    }

    private static void searchBuiltin(String apiUrl, String name, String episode, SearchCallback callback, int retry, int seq) {
        searchBuiltin(apiUrl, name, episode, callback, retry, seq, EPISODE_QUERY_NUMBER);
    }

    private static void searchBuiltin(String apiUrl, String name, String episode, SearchCallback callback, int retry, int seq, int queryMode) {
        final String baseUrl = normalizeBaseUrl(apiUrl);
        final String simpleName = Trans.t2s(name == null ? "" : name);
        final String simpleEpisode = Trans.t2s(episode == null ? "" : episode);
        final String episodeQuery = getEpisodeQuery(simpleEpisode, queryMode);
        final String searchUrl = baseUrl + "/api/v2/search/episodes?anime=" + encode(simpleName)
                + (TextUtils.isEmpty(episodeQuery) ? "" : "&episode=" + encode(episodeQuery));
//        LOG.i("echo-danmaku builtin search episodes: " + searchUrl + ", retry=" + retry + ", mode=" + queryMode);
        OkHttp.newCall(OkHttp.client(BUILTIN_TIMEOUT), searchUrl, TAG).enqueue(new Callback() {
            @Override
            public void onFailure(@NonNull Call call, @NonNull IOException e) {
                if (!isCurrentSearch(seq)) return;
                if (retry < BUILTIN_MAX_RETRY) {
                    LOG.e("echo-danmaku builtin search error: " + e.getMessage() + ", retry later");
                    handler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (isCurrentSearch(seq)) searchBuiltin(apiUrl, name, episode, callback, retry + 1, seq, queryMode);
                        }
                    }, 1500L * (retry + 1));
                } else {
                    LOG.e("echo-danmaku builtin search error: " + e.getMessage());
                    searchBuiltinAnime(baseUrl, simpleName, simpleEpisode, callback, seq, true);
                }
            }

            @Override
            public void onResponse(@NonNull Call call, @NonNull Response response) {
                if (!isCurrentSearch(seq)) return;
                try {
                    String body = response.body() == null ? "" : BoundedBody.string(response.body());
                    java.util.List<EpisodeMatch> candidates = findEpisodeCandidates(body, simpleEpisode);
                    if (!candidates.isEmpty()) {
                        loadBuiltinComment(baseUrl, simpleName, simpleEpisode, candidates, 0, callback, seq);
                        return;
                    }
                    if (isSearchEpisodesMovieResult(body)) {
                        LOG.i("echo-danmaku builtin movie result not matched, skip anime fallback");
                        notifyNotFound(callback, seq);
                        return;
                    }
                    if (tryNextEpisodeQuery(apiUrl, name, episode, callback, seq, queryMode)) return;
                    LOG.i("echo-danmaku builtin episode not matched, title: " + safeLog(simpleName) + ", episode: " + safeLog(simpleEpisode));
                    searchBuiltinAnime(baseUrl, simpleName, simpleEpisode, callback, seq, true);
                } catch (Throwable th) {
                    LOG.e("echo-danmaku builtin episode parse error: " + th.getMessage());
                    if (tryNextEpisodeQuery(apiUrl, name, episode, callback, seq, queryMode)) return;
                    searchBuiltinAnime(baseUrl, simpleName, simpleEpisode, callback, seq, true);
                }
            }
        });
    }

    private static boolean tryNextEpisodeQuery(String apiUrl, String name, String episode, SearchCallback callback, int seq, int queryMode) {
        int nextMode = getNextEpisodeQueryMode(Trans.t2s(episode == null ? "" : episode), queryMode);
        if (nextMode < 0) return false;
//        LOG.i("echo-danmaku builtin retry episodes query mode: " + queryMode + " -> " + nextMode);
        searchBuiltin(apiUrl, name, episode, callback, 0, seq, nextMode);
        return true;
    }

    private static void searchBuiltinAnime(String baseUrl, String name, String episode, SearchCallback callback, int seq, boolean notifyOnEmpty) {
        final String searchUrl = baseUrl + "/api/v2/search/anime?keyword=" + encode(name);
        LOG.i("echo-danmaku builtin search anime: " + searchUrl);
        OkHttp.newCall(OkHttp.client(BUILTIN_TIMEOUT), searchUrl, TAG).enqueue(new Callback() {
            @Override
            public void onFailure(@NonNull Call call, @NonNull IOException e) {
                if (!isCurrentSearch(seq)) return;
                LOG.e("echo-danmaku builtin anime error: " + e.getMessage());
                if (notifyOnEmpty) notifyNotFound(callback, seq);
            }

            @Override
            public void onResponse(@NonNull Call call, @NonNull Response response) {
                if (!isCurrentSearch(seq)) return;
                try {
                    String body = response.body() == null ? "" : BoundedBody.string(response.body());
                    String animeId = findAnimeId(body, name);
                    if (TextUtils.isEmpty(animeId)) {
                        if (notifyOnEmpty) notifyNotFound(callback, seq, "弹幕服务没找到《" + name + "》");
                        return;
                    }
                    loadBuiltinBangumi(baseUrl, animeId, name, episode, callback, seq);
                } catch (Throwable th) {
                    LOG.e("echo-danmaku builtin anime parse error: " + th.getMessage());
                    if (notifyOnEmpty) notifyNotFound(callback, seq);
                }
            }
        });
    }

    private static void loadBuiltinBangumi(String baseUrl, String animeId, String title, String episode, SearchCallback callback, int seq) {
        final String bangumiUrl = baseUrl + "/api/v2/bangumi/" + animeId;
//        LOG.i("echo-danmaku builtin bangumi: " + bangumiUrl);
        OkHttp.newCall(OkHttp.client(BUILTIN_TIMEOUT), bangumiUrl, TAG).enqueue(new Callback() {
            @Override
            public void onFailure(@NonNull Call call, @NonNull IOException e) {
                if (!isCurrentSearch(seq)) return;
                LOG.e("echo-danmaku builtin bangumi error: " + e.getMessage());
                notifyNotFound(callback, seq);
            }

            @Override
            public void onResponse(@NonNull Call call, @NonNull Response response) {
                if (!isCurrentSearch(seq)) return;
                try {
                    String body = response.body() == null ? "" : BoundedBody.string(response.body());
                    EpisodeMatch episodeMatch = findEpisode(body, episode);
                    if (episodeMatch != null && !TextUtils.isEmpty(episodeMatch.id)) {
                        loadBuiltinComment(baseUrl, title, episode, java.util.Collections.singletonList(episodeMatch), 0, callback, seq);
                    } else {
                        notifyNotFound(callback, seq, "找到《" + title + "》但没这一集的弹幕");
                    }
                } catch (Throwable th) {
                    LOG.e("echo-danmaku builtin bangumi parse error: " + th.getMessage());
                    notifyNotFound(callback, seq);
                }
            }
        });
    }

    private static void loadBuiltinComment(String baseUrl, String title, String episode, java.util.List<EpisodeMatch> candidates, int index, SearchCallback callback, int seq) {
        EpisodeMatch episodeMatch = candidates.get(index);
        final String commentUrl = baseUrl + "/api/v2/comment/" + episodeMatch.id + "?format=xml";
        LOG.i("echo-danmaku builtin load title: " + safeLog(title)
                + ", request episode: " + safeLog(episode)
                + ", matched episode: " + safeLog(episodeMatch.title)
                + ", matched number: " + episodeMatch.number
                + ", episodeId: " + episodeMatch.id);
        LOG.i("echo-danmaku builtin comment: " + commentUrl);
        OkHttp.newCall(OkHttp.client(BUILTIN_TIMEOUT), commentUrl, TAG).enqueue(new Callback() {
            @Override
            public void onFailure(@NonNull Call call, @NonNull IOException e) {
                if (!isCurrentSearch(seq)) return;
                LOG.e("echo-danmaku builtin comment error: " + e.getMessage());
                if (index + 1 < candidates.size())
                    loadBuiltinComment(baseUrl, title, episode, candidates, index + 1, callback, seq);
                else notifyNotFound(callback, seq, "弹幕服务连不上");
            }

            @Override
            public void onResponse(@NonNull Call call, @NonNull Response response) {
                if (!isCurrentSearch(seq)) return;
                try {
                    String body = response.body() == null ? "" : BoundedBody.string(response.body());
                    final String xml = body != null && body.contains("<d") ? body : commentJsonToXml(body);
                    if (!isCurrentSearch(seq)) return;
                    if (TextUtils.isEmpty(xml)) {
                        // 这一源弹幕为空，换下一源再试，都空才报原因
                        if (index + 1 < candidates.size())
                            loadBuiltinComment(baseUrl, title, episode, candidates, index + 1, callback, seq);
                        else notifyNotFound(callback, seq,
                                "找到《" + title + "》这一集，但弹幕是空的，服务没返回内容");
                        return;
                    }
                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isCurrentSearch(seq)) callback.onFound(xml, title, episodeMatch.title);
                        }
                    });
                } catch (Throwable th) {
                    LOG.e("echo-danmaku builtin comment parse error: " + th.getMessage());
                    if (index + 1 < candidates.size())
                        loadBuiltinComment(baseUrl, title, episode, candidates, index + 1, callback, seq);
                    else notifyNotFound(callback, seq, "弹幕服务返回看不懂");
                }
            }
        });
    }

    private static void notifyNotFound(SearchCallback callback, int seq) {
        notifyNotFound(callback, seq, "没找到弹幕");
    }

    private static void notifyNotFound(SearchCallback callback, int seq, String reason) {
        if (callback == null || !isCurrentSearch(seq)) return;
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (isCurrentSearch(seq)) callback.onNotFound(reason);
            }
        });
    }

    private static boolean isCurrentSearch(int seq) {
        return seq == searchSeq.get();
    }

    private static Call newCall(String apiUrl, String name, String episode) {
        episode = Trans.t2s(cleanEpisode(episode, name));
        name = Trans.t2s(cleanTitle(name));
        if (hasPlaceholder(apiUrl)) {
            return OkHttp.newCall(apiUrl.replace("{name}", name).replace("{episode}", episode), TAG);
        }
        ArrayMap<String, String> params = new ArrayMap<>();
        params.put("name", name);
        params.put("episode", episode);
        return OkHttp.newCall(apiUrl, OkHttp.toBody(params), TAG);
    }

    /** 弹幕降级链候选：LogVar 全部地址 > 壳子地址 > 接口自带，去重保序。
     *  LogVar 通道秒加载排第一；任一来源有地址即可开启；
     *  只填域名没写协议的按本机 http / 外网 https 补齐。 */
    private static java.util.List<String> candidateApiUrls() {
        java.util.List<String> out = new ArrayList<>();
        // DANMU_API 是 LogVar 列表第一个的同步键，排第一
        addCandidate(out, Hawk.get(HawkConfig.DANMU_API, ""));
        try {
            String raw = Hawk.get("mobile_logvar_sources", "");
            if (!TextUtils.isEmpty(raw)) {
                JSONArray sources = new JSONArray(raw);
                for (int i = 0; i < sources.length(); i++) {
                    JSONObject item = sources.optJSONObject(i);
                    if (item != null) addCandidate(out, item.optString("url", ""));
                }
            }
        } catch (Throwable ignored) {}
        addCandidate(out, Hawk.get("danmaku_shell_base", ""));
        try {
            addCandidate(out, ApiConfig.get().getDanmaku());
        } catch (Throwable ignored) {}
        return out;
    }

    private static void addCandidate(java.util.List<String> out, String raw) {
        if (raw == null) return;
        String url = raw.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (url.isEmpty()) return;
        if (!url.contains("://")) {
            boolean local = url.startsWith("127.") || url.startsWith("localhost")
                    || url.startsWith("192.168.") || url.startsWith("10.")
                    || url.matches("172\\.(1[6-9]|2\\d|3[01])\\..*");
            url = (local ? "http://" : "https://") + url;
        }
        if (!out.contains(url)) out.add(url);
    }

    private static String getApiUrl() {
        java.util.List<String> candidates = candidateApiUrls();
        return candidates.isEmpty() ? "" : candidates.get(0);
    }

    private static String getApiUrlLegacy() {
        String custom = Hawk.get(HawkConfig.DANMU_API, "");
        if (!TextUtils.isEmpty(custom) && !TextUtils.isEmpty(custom.trim()))
            return custom.trim();
        String config = ApiConfig.get().getDanmaku().trim();
        if (!TextUtils.isEmpty(config)) return config;
        // 设置里 LogVar 列表（mobile_logvar_sources）存了源但 danmu_api 未同步时，
        // 不能误报未配置：取列表第一个可用地址。
        try {
            String raw = Hawk.get("mobile_logvar_sources", "");
            if (!TextUtils.isEmpty(raw)) {
                JSONArray sources = new JSONArray(raw);
                for (int i = 0; i < sources.length(); i++) {
                    JSONObject item = sources.optJSONObject(i);
                    String url = item == null ? "" : item.optString("url", "").trim();
                    if (!TextUtils.isEmpty(url)) return url;
                }
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static boolean hasPlaceholder(String apiUrl) {
        return !TextUtils.isEmpty(apiUrl) && (apiUrl.contains("{name}") || apiUrl.contains("{episode}"));
    }

    private static boolean isDanmakuSearchApi(String apiUrl) {
        String url = apiUrl == null ? "" : apiUrl.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url.endsWith("/danmaku");
    }

    private static String normalizeBaseUrl(String apiUrl) {
        String url = apiUrl == null ? "" : apiUrl.trim();
        if (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (url.endsWith("/87654321")) url = url.substring(0, url.length() - "/87654321".length());
        return url;
    }

    private static String encode(String text) {
        try {
            return URLEncoder.encode(text == null ? "" : text, "UTF-8");
        } catch (Throwable th) {
            return text == null ? "" : text;
        }
    }

    private static String getEpisodeQuery(String episode, int queryMode) {
        if (queryMode == EPISODE_QUERY_EMPTY) return "";
        int number = extractNumber(episode);
        return number > 0 ? String.valueOf(number) : "";
    }

    private static int getNextEpisodeQueryMode(String episode, int queryMode) {
        if (queryMode == EPISODE_QUERY_NUMBER && !TextUtils.isEmpty(getEpisodeQuery(episode, EPISODE_QUERY_NUMBER))) {
            return EPISODE_QUERY_EMPTY;
        }
        return -1;
    }

    private static String findAnimeId(String body, String name) throws Exception {
        JSONObject object = new JSONObject(body);
        JSONArray array = object.optJSONArray("animes");
        if (array == null) array = object.optJSONArray("anime");
        if (array == null) array = object.optJSONArray("data");
        if (array == null || array.length() <= 0) return "";
        JSONObject best = null;
        int bestScore = -1;
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            int score = titleScore(name, firstString(item, "animeTitle", "title", "name"));
            if (score > bestScore) { bestScore = score; best = item; }
        }
        if (best == null) return "";
        String id = best.optString("animeId", "");
        if (TextUtils.isEmpty(id)) id = best.optString("id", "");
        return id;
    }

    /** 标题归一后打分：完全一致最高，互为包含次之，避免拿搜索第一个结果乱配。 */
    private static int titleScore(String wanted, String candidate) {
        String a = normalizeTitle(wanted);
        String b = normalizeTitle(candidate);
        if (a.isEmpty() || b.isEmpty()) return 0;
        if (a.equals(b)) return 100;
        if (b.startsWith(a) || a.startsWith(b)) return 80;
        if (b.contains(a) || a.contains(b)) return 60;
        int common = 0;
        for (int i = 0; i < a.length(); i++) if (b.indexOf(a.charAt(i)) >= 0) common++;
        return common * 40 / Math.max(a.length(), 1);
    }

    private static String normalizeTitle(String text) {
        if (text == null) return "";
        return text.replaceAll("【[^】]*】", "")
                .replaceAll("\\[[^\\]]*\\]", "")
                .replaceAll("[\\s·・:：\\-—_《》<>\"'“”‘’()（）]", "")
                .toLowerCase();
    }

    private static EpisodeMatch findEpisode(String body, String episode) throws Exception {
        return findEpisode(body, episode, true);
    }

    private static EpisodeMatch findEpisode(String body, String episode, boolean allowMovieFallback) throws Exception {
        JSONObject object = new JSONObject(body);
        EpisodeList episodeList = findEpisodeList(object);
        JSONArray episodes = episodeList == null ? null : episodeList.episodes;
        if (episodes == null || episodes.length() <= 0) return null;
        int targetNumber = extractNumber(episode);
        EpisodeMatch first = null;
        EpisodeMatch firstMandarin = null;
        for (int i = 0; i < episodes.length(); i++) {
            JSONObject item = episodes.optJSONObject(i);
            if (item == null) continue;
            String id = firstString(item, "episodeId", "id");
            if (TextUtils.isEmpty(id)) continue;
            String title = firstString(item, "episodeTitle", "title", "name");
            int number = parseEpisodeNumber(firstString(item, "episodeNumber", "number", "sort"));
            EpisodeMatch match = new EpisodeMatch(id, title, number);
            if (first == null) first = match;
            if (firstMandarin == null && isMandarinTitle(title)) firstMandarin = match;
            if (!TextUtils.isEmpty(episode) && !TextUtils.isEmpty(title) && title.contains(episode)) {
                return match;
            }
            if (targetNumber > 0 && number == targetNumber) return match;
            if (targetNumber > 0 && extractNumber(title) == targetNumber) return match;
        }
        if (TextUtils.isEmpty(episode)) return first;
        if (allowMovieFallback && episodeList.isMovie) return firstMandarin == null ? first : firstMandarin;
        return null;
    }

    private static EpisodeMatch findEpisodeFromSearchEpisodes(String body, String episode) throws Exception {
        EpisodeMatch match = findEpisode(body, episode, false);
        if (match != null) return match;
        EpisodeMatch movieFallback = findMovieFallback(new JSONObject(body), episode);
        if (movieFallback != null) {
            LOG.i("echo-danmaku episodes movie fallback episode: " + safeLog(movieFallback.title) + ", episodeId: " + movieFallback.id);
        }
        return movieFallback;
    }

    private static JSONArray findEpisodes(JSONObject object) {
        EpisodeList episodeList = findEpisodeList(object);
        return episodeList == null ? null : episodeList.episodes;
    }

    private static EpisodeList findEpisodeList(JSONObject object) {
        JSONArray array = object.optJSONArray("episodes");
        if (array != null) return new EpisodeList(array, isMovieType(object));
        JSONObject bangumi = object.optJSONObject("bangumi");
        if (bangumi != null) {
            array = bangumi.optJSONArray("episodes");
            if (array != null) return new EpisodeList(array, isMovieType(bangumi));
        }
        JSONArray animes = object.optJSONArray("animes");
        if (animes == null) animes = object.optJSONArray("anime");
        if (animes == null) animes = object.optJSONArray("data");
        if (animes != null) {
            for (int i = 0; i < animes.length(); i++) {
                JSONObject item = animes.optJSONObject(i);
                if (item == null) continue;
                array = item.optJSONArray("episodes");
                if (array != null && array.length() > 0) return new EpisodeList(array, isMovieType(item));
            }
        }
        return null;
    }

    private static boolean isMovieType(JSONObject object) {
        if (object == null) return false;
        if (isMovieTypeText(object.optString("type", ""))) return true;
        if (isMovieTypeText(object.optString("typeDescription", ""))) return true;
        JSONObject bangumi = object.optJSONObject("bangumi");
        if (bangumi != null && isMovieTypeText(bangumi.optString("type", ""))) return true;
        JSONArray animes = object.optJSONArray("animes");
        if (animes == null) animes = object.optJSONArray("anime");
        if (animes == null) animes = object.optJSONArray("data");
        if (animes == null) return false;
        for (int i = 0; i < animes.length(); i++) {
            JSONObject item = animes.optJSONObject(i);
            if (item != null && isMovieTypeText(item.optString("type", ""))) return true;
        }
        return false;
    }

    private static boolean isMovieTypeText(String type) {
        return "\u7535\u5f71".equals(type);
    }

    private static boolean isMandarinTitle(String title) {
        return !TextUtils.isEmpty(title) && (title.contains("\u56fd\u8bed") || title.contains("\u666e\u901a\u8bdd"));
    }

    private static boolean isCantoneseTitle(String title) {
        return !TextUtils.isEmpty(title) && title.contains("\u7ca4\u8bed");
    }

    private static boolean prefersCantonese(String episode) {
        return isCantoneseTitle(episode);
    }

    private static boolean isPreferredLanguageTitle(String title, boolean preferCantonese) {
        return preferCantonese ? isCantoneseTitle(title) : isMandarinTitle(title);
    }

    private static boolean isSearchEpisodesMovieResult(String body) {
        try {
            JSONObject object = new JSONObject(body);
            JSONArray animes = object.optJSONArray("animes");
            if (animes == null) animes = object.optJSONArray("anime");
            if (animes == null) animes = object.optJSONArray("data");
            if (animes == null) return false;
            for (int i = 0; i < animes.length(); i++) {
                JSONObject anime = animes.optJSONObject(i);
                if (anime != null && isMovieType(anime) && anime.optJSONArray("episodes") != null) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static EpisodeMatch findMovieFallback(JSONObject object, String episode) {
        JSONArray animes = object.optJSONArray("animes");
        if (animes == null) animes = object.optJSONArray("anime");
        if (animes == null) animes = object.optJSONArray("data");
        if (animes == null) return null;
        boolean preferCantonese = prefersCantonese(episode);
        EpisodeMatch firstMovie = null;
        for (int i = 0; i < animes.length(); i++) {
            JSONObject anime = animes.optJSONObject(i);
            if (anime == null || !isMovieType(anime)) continue;
            JSONArray episodes = anime.optJSONArray("episodes");
            if (episodes == null) continue;
            for (int j = 0; j < episodes.length(); j++) {
                JSONObject item = episodes.optJSONObject(j);
                if (item == null) continue;
                String id = firstString(item, "episodeId", "id");
                if (TextUtils.isEmpty(id)) continue;
                String title = firstString(item, "episodeTitle", "title", "name");
                EpisodeMatch match = new EpisodeMatch(id, title, parseEpisodeNumber(firstString(item, "episodeNumber", "number", "sort")));
                if (firstMovie == null) firstMovie = match;
                if (isPreferredLanguageTitle(title, preferCantonese)) return match;
            }
        }
        return firstMovie;
    }

    private static int parseEpisodeNumber(String value) {
        try {
            if (TextUtils.isEmpty(value)) return -1;
            return (int) Float.parseFloat(value);
        } catch (Throwable th) {
            return extractNumber(value);
        }
    }

    /** 集号提取：第N集 > SxxExx > EPn > 纯数字；文件名里的年份/清晰度数字不算。 */
    private static int extractNumber(String text) {
        if (TextUtils.isEmpty(text)) return -1;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("第\\s*(\\d{1,4})\\s*[集话期]").matcher(text);
        if (m.find()) return parseIntSafe(m.group(1));
        m = java.util.regex.Pattern.compile("(?i)S\\d{1,2}E(\\d{1,4})").matcher(text);
        if (m.find()) return parseIntSafe(m.group(1));
        m = java.util.regex.Pattern.compile("(?i)EP\\s*(\\d{1,4})").matcher(text);
        if (m.find()) return parseIntSafe(m.group(1));
        String t = text.trim();
        if (t.matches("\\d{1,4}")) return parseIntSafe(t);
        // 标题里第一个独立数字（避开 2024 年份和 2160p 这类）
        m = java.util.regex.Pattern.compile("(\\d{1,3})").matcher(t);
        while (m.find()) {
            int n = parseIntSafe(m.group(1));
            if (n > 0 && n < 1000) return n;
        }
        return -1;
    }

    private static int parseIntSafe(String v) {
        try { return Integer.parseInt(v); } catch (Throwable th) { return -1; }
    }

    /** 剧名清洗：文件名垃圾全剥掉，只留剧名再搜。
     *  例「九重紫·[1.28GB] S01E01.2024.2160p.WEB-DL.H265.DDP2.0.mkv·3840×1608」->「九重紫」。 */
    static String cleanTitle(String name) {
        if (TextUtils.isEmpty(name)) return "";
        String v = name.trim();
        int dot = v.indexOf('·');
        if (dot > 0) v = v.substring(0, dot).trim();
        v = v.replaceAll("(?i)\\.(mkv|mp4|avi|mov|ts|flv|wmv|m4v|webm)$", "");
        v = v.replaceAll("\\[[^\\]]*\\]", " ").replaceAll("【[^】]*】", " ");
        v = v.replaceAll("(?i)S\\d{1,2}E\\d{1,4}.*$", " ");
        v = v.replaceAll("(?i)\\b(2160p|1080p|720p|480p|4K|8K|WEB[- ]?DL|BluRay|H\\.?26[45]|x26[45]|HEVC|AVC|DDP\\d(\\.\\d)?|AAC|DTS|HDR10?\\+?|DV|REMUX)\\b.*$", " ");
        v = v.replaceAll("第\\s*\\d{1,4}\\s*[集话期].*$", " ");
        v = v.replaceAll("[._\\-]+", " ").replaceAll("\\s+", " ").trim();
        v = v.replaceAll("\\(\\d{4}\\)$", "").trim();
        // 尾部孤立年份去掉
        v = v.replaceAll("\\s+(19|20)\\d{2}$", "").trim();
        return v;
    }

    /** 集名清洗：集名本身是文件名时，从集名/剧名里提集号，拼成「第N集」再匹配。 */
    static String cleanEpisode(String episode, String name) {
        int n = extractNumber(episode);
        if (n <= 0) n = extractNumber(name);
        if (n > 0) return "第" + n + "集";
        return episode == null ? "" : episode.trim();
    }

    /** 所有源里匹配这一集的候选（按源顺序），空弹幕时逐个换源试。 */
    private static java.util.List<EpisodeMatch> findEpisodeCandidates(String body, String episode) throws Exception {
        java.util.List<EpisodeMatch> out = new ArrayList<>();
        JSONObject object = new JSONObject(body);
        java.util.List<JSONArray> lists = new ArrayList<>();
        JSONArray direct = object.optJSONArray("episodes");
        if (direct != null) lists.add(direct);
        JSONArray animes = object.optJSONArray("animes");
        if (animes == null) animes = object.optJSONArray("anime");
        if (animes == null) animes = object.optJSONArray("data");
        if (animes != null) {
            for (int i = 0; i < animes.length(); i++) {
                JSONObject item = animes.optJSONObject(i);
                if (item == null) continue;
                JSONArray eps = item.optJSONArray("episodes");
                if (eps != null && eps.length() > 0) lists.add(eps);
            }
        }
        int target = extractNumber(episode);
        for (JSONArray episodes : lists) {
            for (int i = 0; i < episodes.length(); i++) {
                JSONObject item = episodes.optJSONObject(i);
                if (item == null) continue;
                String id = firstString(item, "episodeId", "id");
                if (TextUtils.isEmpty(id)) continue;
                String title = firstString(item, "episodeTitle", "title", "name");
                int number = parseEpisodeNumber(firstString(item, "episodeNumber", "number", "sort"));
                boolean hit = target > 0 && (number == target || extractNumber(title) == target);
                if (!hit && target <= 0 && !TextUtils.isEmpty(episode) && title.contains(episode)) hit = true;
                if (hit) { out.add(new EpisodeMatch(id, title, number)); break; }
            }
        }
        if (out.isEmpty()) {
            EpisodeMatch movie = findMovieFallback(object, episode);
            if (movie != null) out.add(movie);
        }
        return out;
    }

    private static String commentJsonToXml(String body) throws Exception {
        JSONObject object = new JSONObject(body);
        JSONArray comments = object.optJSONArray("comments");
        if (comments == null) comments = object.optJSONArray("data");
        if (comments == null || comments.length() <= 0) return "";
        StringBuilder builder = new StringBuilder();
        builder.append("<i>");
        for (int i = 0; i < comments.length(); i++) {
            JSONObject item = comments.optJSONObject(i);
            if (item == null) continue;
            String param = item.optString("p", "");
            String text = item.optString("m", "");
            if (TextUtils.isEmpty(text)) text = item.optString("text", "");
            if (TextUtils.isEmpty(param) || TextUtils.isEmpty(text)) continue;
            builder.append("<d p=\"").append(escapeXml(normalizeDanmakuParam(param))).append("\">")
                    .append(escapeXml(text)).append("</d>");
        }
        builder.append("</i>");
        String xml = builder.toString();
        LOG.i("echo-danmaku builtin xml length: " + xml.length());
        return xml;
    }

    private static String normalizeDanmakuParam(String param) {
        String[] values = param.split(",");
        if (values.length < 4) return param;
        String time = values[0];
        String type = values[1];
        String size = values[2];
        String color = values[3];
        if (isColorValue(size)) {
            color = size;
            size = "25";
        } else if (!isColorValue(color)) {
            color = "16777215";
        }
        return time + "," + type + "," + size + "," + normalizeColor(color);
    }

    private static boolean isColorValue(String value) {
        try {
            if (TextUtils.isEmpty(value)) return false;
            String text = value.trim();
            if (text.startsWith("#")) return true;
            if (text.startsWith("0x") || text.startsWith("0X")) return true;
            long color = Long.parseLong(text);
            return color >= 0 && color <= 0x00ffffffL;
        } catch (Throwable th) {
            return false;
        }
    }

    private static String normalizeColor(String color) {
        if (TextUtils.isEmpty(color)) return "16777215";
        String text = color.trim();
        try {
            if (text.startsWith("#")) return String.valueOf(Long.parseLong(text.substring(1), 16));
            if (text.startsWith("0x") || text.startsWith("0X")) return String.valueOf(Long.parseLong(text.substring(2), 16));
        } catch (Throwable ignored) {
        }
        return text;
    }

    private static String firstString(JSONObject object, String... keys) {
        for (String key : keys) {
            String value = object.optString(key, "");
            if (!TextUtils.isEmpty(value)) return value;
        }
        return "";
    }

    private static String safeLog(String text) {
        return TextUtils.isEmpty(text) ? "" : text;
    }

    private static List<DanmuSearchResult> parseSearchList(String body) throws Exception {
        List<DanmuSearchResult> results = new ArrayList<>();
        if (TextUtils.isEmpty(body)) return results;
        String text = body.trim();
        if (text.startsWith("[")) {
            appendSearchResults(results, new JSONArray(text));
            return results;
        }
        if (!text.startsWith("{")) return results;
        JSONObject object = new JSONObject(text);
        JSONArray items = object.optJSONArray("data");
        if (items == null) items = object.optJSONArray("list");
        if (items == null) items = object.optJSONArray("results");
        if (items != null) {
            appendSearchResults(results, items);
            return results;
        }
        String url = object.optString("url", "").trim();
        if (!TextUtils.isEmpty(url)) {
            results.add(new DanmuSearchResult(firstString(object, "name", "title"), url, false));
        }
        return results;
    }

    private static void appendSearchResults(List<DanmuSearchResult> results, JSONArray items) {
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String url = item.optString("url", "").trim();
            if (TextUtils.isEmpty(url)) continue;
            String name = firstString(item, "name", "title", "episode", "vod_name");
            results.add(new DanmuSearchResult(name, url, false));
        }
    }

    private static List<DanmuSearchResult> parseBuiltinSearchList(String body, String baseUrl) throws Exception {
        List<DanmuSearchResult> results = new ArrayList<>();
        JSONObject object = new JSONObject(body);
        appendBuiltinResults(results, baseUrl, object, "");
        JSONObject bangumi = object.optJSONObject("bangumi");
        if (bangumi != null) appendBuiltinResults(results, baseUrl, bangumi, firstString(bangumi, "animeTitle", "title", "name"));
        appendBuiltinAnimeResults(results, baseUrl, object.optJSONArray("animes"));
        appendBuiltinAnimeResults(results, baseUrl, object.optJSONArray("anime"));
        appendBuiltinAnimeResults(results, baseUrl, object.optJSONArray("data"));
        return results;
    }

    private static void appendBuiltinAnimeResults(List<DanmuSearchResult> results, String baseUrl, JSONArray animes) {
        if (animes == null) return;
        for (int i = 0; i < animes.length(); i++) {
            JSONObject anime = animes.optJSONObject(i);
            if (anime == null) continue;
            appendBuiltinResults(results, baseUrl, anime, firstString(anime, "animeTitle", "title", "name"));
            JSONObject bangumi = anime.optJSONObject("bangumi");
            if (bangumi != null) {
                appendBuiltinResults(results, baseUrl, bangumi, firstString(anime, "animeTitle", "title", "name"));
            }
        }
    }

    private static void appendBuiltinResults(List<DanmuSearchResult> results, String baseUrl, JSONObject object, String animeName) {
        JSONArray episodes = object.optJSONArray("episodes");
        if (episodes == null) return;
        for (int i = 0; i < episodes.length(); i++) {
            JSONObject episode = episodes.optJSONObject(i);
            if (episode == null) continue;
            String id = firstString(episode, "episodeId", "id");
            if (TextUtils.isEmpty(id)) continue;
            String episodeName = firstString(episode, "episodeTitle", "title", "name");
            String name = TextUtils.isEmpty(animeName) ? episodeName : animeName + " " + episodeName;
            if (TextUtils.isEmpty(name)) name = id;
            String url = baseUrl + "/api/v2/comment/" + id + "?format=json";
            results.add(new DanmuSearchResult(name, url, true));
        }
    }

    private static void notifySearchListSuccess(SearchListCallback callback, int seq, List<DanmuSearchResult> results) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (isCurrentSearch(seq)) callback.onSuccess(results);
            }
        });
    }

    private static void notifySearchListError(SearchListCallback callback, int seq, String message) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (isCurrentSearch(seq)) callback.onError(message);
            }
        });
    }

    private static void notifySearchResultSuccess(SearchResultCallback callback, int seq, String danmu) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (isCurrentSearch(seq)) callback.onSuccess(danmu);
            }
        });
    }

    private static void notifySearchResultError(SearchResultCallback callback, int seq, String message) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (isCurrentSearch(seq)) callback.onError(message);
            }
        });
    }

    private static String getErrorMessage(Throwable th) {
        String message = th == null ? "" : th.getMessage();
        return TextUtils.isEmpty(message) ? "弹幕搜索失败" : message;
    }

    private static class EpisodeList {
        final JSONArray episodes;
        final boolean isMovie;

        EpisodeList(JSONArray episodes, boolean isMovie) {
            this.episodes = episodes;
            this.isMovie = isMovie;
        }
    }

    private static class EpisodeMatch {
        final String id;
        final String title;
        final int number;

        EpisodeMatch(String id, String title, int number) {
            this.id = id;
            this.title = title;
            this.number = number;
        }
    }

    private static String escapeXml(String text) {
        if (TextUtils.isEmpty(text)) return "";
        return text.replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("'", "&apos;")
                .replace(">", "&gt;")
                .replace("<", "&lt;");
    }

    private static String parseUrl(String body) throws Exception {
        if (TextUtils.isEmpty(body)) return "";
        String text = body.trim();
        if (text.startsWith("[")) {
            JSONArray array = new JSONArray(text);
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.optJSONObject(i);
                if (object == null) continue;
                String url = object.optString("url", "").trim();
                if (!TextUtils.isEmpty(url)) return url;
            }
        } else if (text.startsWith("{")) {
            return new JSONObject(text).optString("url", "").trim();
        } else if (text.startsWith("http") || text.startsWith("file")) {
            return text;
        }
        return "";
    }
}
