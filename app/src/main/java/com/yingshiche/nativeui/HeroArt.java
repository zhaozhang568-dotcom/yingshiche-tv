package com.yingshiche.nativeui;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.github.tvbox.osc.bean.Movie;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;

/**
 * 首页大横幅 TMDB 刮削素材，照原版 A RfwTmdbArtStore：
 * 门槛只看集成开 + 已配置 Token（自动刮削开关管详情页，不卡横幅，
 * 否则奇异果大海报永远刮不到）；只查横幅池 + 右侧卡；
 * 无字横图优先、中文标题 logo 优先、评分/年份/类型/时长/标语/简介；
 * 素材落盘缓存，冷启动第一帧先用旧的，过期后台刷新。
 */
final class HeroArt {
    String backdrop = "", poster = "", logo = "", tagline = "", overview = "";
    String genres = "", year = "", rating = "", runtime = "";
    int tmdbId = 0;
    boolean isMovie = true;

    interface Callback { void onArt(String key, HeroArt art); }

    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final int MAX_ENTRIES = 400;
    // 32 位轻量档刮削并发 4->2（64 位不变）
    private static final ExecutorService IO =
            Executors.newFixedThreadPool(Ui.lite32() ? 2 : 4);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Map<String, long[]> STAMPS = new LinkedHashMap<>();
    private static final Map<String, HeroArt> CACHE = new LinkedHashMap<>(64, 0.75f, true);
    private static final Set<String> IN_FLIGHT = new HashSet<>();
    private static final Map<String, Long> ATTEMPTS = new HashMap<>();
    private static boolean loaded = false;
    private static boolean loadQueued = false;
    private static boolean trailerPurgeQueued = false;
    // tmdb_saved_matches 是整表读-改-写：多线程刮削并发写会互相覆盖丢条目，
    // 读改写必须同一把锁串行（详情页同键写入不在本文件，仍可能与那边竞态）。
    private static final Object SAVED_LOCK = new Object();
    // 落盘串行+合并：多部同时刮到只写一轮，写期间又有新条目再补一轮。
    private static final Object SAVE_LOCK = new Object();
    private static boolean saveRunning = false, saveDirty = false;
    private static Context appCtx;

    HeroArt() {}

    static String token() {
        String t = Prefs.str("tmdbAccessToken", "").trim();
        if (t.regionMatches(true, 0, "Bearer ", 0, 7)) t = t.substring(7).trim();
        return t;
    }

    static boolean active() {
        return Prefs.bool("tmdbIntegrationEnabled", true) && !token().isEmpty();
    }

    static String keyOf(String sourceKey, Movie.Video v) {
        String sk = !TextUtils.isEmpty(v.sourceKey) ? v.sourceKey
                : (sourceKey == null ? "default" : sourceKey);
        return sk + ":" + v.id;
    }

    static HeroArt cached(Context c, String sourceKey, Movie.Video v) {
        ensureLoadedAsync(c);
        synchronized (CACHE) { return CACHE.get(keyOf(sourceKey, v)); }
    }

    /** 只给缓存目录定位用（详情页/预取进门先调，响应缓存才能落盘）。
     *  顺带后台预载素材缓存 + 一次性清掉带预告数据的旧响应缓存，
     *  主线程绝不读盘（旧版 cached() 首调在主线程同步读 hero_art.json）。 */
    static void init(Context c) {
        if (c != null && appCtx == null) appCtx = c.getApplicationContext();
        if (appCtx == null) return;
        ensureLoadedAsync();
        purgeTrailerCacheOnce();
    }

    /** 预告功能已删：旧详情响应缓存正文里带 videos 的整份删掉，
     *  内存里 key 带 videos 的一并清。marker 防每次启动全扫；
     *  全程后台线程，扫的只是本路 resp 目录（上限 400 文件）。 */
    private static void purgeTrailerCacheOnce() {
        synchronized (CACHE) {
            if (trailerPurgeQueued) return;
            trailerPurgeQueued = true;
        }
        IO.execute(() -> {
            try {
                synchronized (RESP_MEM) {
                    RESP_MEM.keySet().removeIf(k -> k.contains("videos"));
                }
                File dir = new File(new File(appCtx.getCacheDir(), "tmdb"), "resp");
                File marker = new File(dir.getParentFile(), ".trailer_purged_v1");
                if (marker.isFile()) return;
                File[] files = dir.listFiles((d, n) -> n.endsWith(".json"));
                if (files != null) for (File f : files) {
                    try {
                        if (f.length() > 16L * 1024 * 1024) continue;
                        StringBuilder sb = new StringBuilder();
                        try (BufferedReader br = new BufferedReader(
                                new InputStreamReader(new FileInputStream(f), "UTF-8"))) {
                            String line;
                            while ((line = br.readLine()) != null) sb.append(line);
                        }
                        String body = new JSONObject(sb.toString())
                                .optString("body", "");
                        if (!body.isEmpty()
                                && new JSONObject(body).has("videos")) f.delete();
                    } catch (Throwable ignored) {}
                }
                if (marker.getParentFile() != null)
                    marker.getParentFile().mkdirs();
                marker.createNewFile();
            } catch (Throwable ignored) {}
        });
    }

    /** 按站源条目键取已刮素材（详情页首帧种子：横图/logo/简介不用等详情回来）。 */
    static HeroArt cachedByKey(Context c, String sourceKey, String vodId) {
        if (sourceKey == null || vodId == null || vodId.isEmpty()) return null;
        ensureLoadedAsync(c);
        synchronized (CACHE) { return CACHE.get(sourceKey + ":" + vodId); }
    }

    /** 预取查到的素材写回同一缓存，详情页首帧直接用。 */
    static void putArt(Context c, String sourceKey, String vodId, HeroArt art) {
        if (art == null || sourceKey == null || vodId == null || vodId.isEmpty()) return;
        if (!loaded && Looper.myLooper() == Looper.getMainLooper()) {
            // 主线程不读盘：转后台先载入再写回，素材不丢
            if (appCtx == null && c != null) appCtx = c.getApplicationContext();
            IO.execute(() -> putArt(c, sourceKey, vodId, art));
            return;
        }
        ensureLoaded(c);
        String key = sourceKey + ":" + vodId;
        // 预取素材不许覆盖手动校正过的匹配（savedAt 是手动选匹配才写的）：
        // 预取串片固化进种子图，详情首帧就压错片图。
        int manual = manualMatchId(key);
        if (manual > 0 && art.tmdbId > 0 && art.tmdbId != manual) return;
        synchronized (CACHE) {
            CACHE.put(key, art);
            STAMPS.put(key, new long[]{System.currentTimeMillis()});
            while (CACHE.size() > MAX_ENTRIES) {
                String first = CACHE.keySet().iterator().next();
                CACHE.remove(first);
                STAMPS.remove(first);
            }
        }
        save();
    }

    /** 匹配记忆统一写入口（与刮削同一把锁，整表读-改-写不互相覆盖）。 */
    // 匹配表整表解析缓存：旧版每次查手动匹配都把整表 JSON 重新
    // 解析一遍（putArt 还连查两次）。raw 没变就用缓存，别路写了
    // 同键 raw 会变、自动失效重解析。只供只读查询，写路径仍现解析。
    private static String savedRawCache = null;
    private static JSONObject savedMapCache = null;

    private static JSONObject savedMapReadLocked() throws Exception {
        String raw = Prefs.str("tmdb_saved_matches", "");
        if (raw.equals(savedRawCache) && savedMapCache != null)
            return savedMapCache;
        JSONObject map = raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
        savedRawCache = raw;
        savedMapCache = map;
        return map;
    }

    /** 匹配表封顶：只增不减会把 Hawk 整表越写越大、每次读改写
     *  越来越慢。超限先删自动匹配，手动校正（savedAt）最后才动。 */
    private static void trimSavedMap(JSONObject map) {
        int max = Ui.lite32() ? 300 : 600;
        if (map.length() <= max) return;
        java.util.Iterator<String> it = map.keys();
        while (it.hasNext() && map.length() > max) {
            String k = it.next();
            JSONObject v = map.optJSONObject(k);
            if (v == null || v.optLong("savedAt", 0) <= 0) it.remove();
        }
        it = map.keys();
        while (it.hasNext() && map.length() > max) {
            it.next();
            it.remove();
        }
    }

    /** 手动校正过的匹配 id（savedAt 标记），没有返回 0。 */
    private static int manualMatchId(String key) {
        try {
            synchronized (SAVED_LOCK) {
                JSONObject hit = savedMapReadLocked().optJSONObject(key);
                if (hit != null && hit.optLong("savedAt", 0) > 0)
                    return hit.optInt("tmdbId", 0);
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    static void saveMatch(String key, int tmdbId, boolean isMovie,
                          String title, String posterPath) {
        if (key == null || key.isEmpty() || tmdbId <= 0) return;
        // 自动/预取匹配不许覆盖手动校正（预取串片固化即此）
        int manual = manualMatchId(key);
        if (manual > 0 && manual != tmdbId) return;
        try {
            synchronized (SAVED_LOCK) {
                String raw = Prefs.str("tmdb_saved_matches", "");
                JSONObject map = raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
                map.put(key, new JSONObject().put("tmdbId", tmdbId)
                        .put("isMovie", isMovie)
                        .put("title", title == null ? "" : title)
                        .put("posterPath", posterPath == null ? "" : posterPath));
                trimSavedMap(map);
                Hawk.put("tmdb_saved_matches", map.toString());
            }
        } catch (Throwable ignored) {}
    }

    /** 批量补齐横幅+右侧素材；已新鲜的跳过，每查到一部回调一次。 */
    static void load(Context c, String sourceKey, List<Movie.Video> vods, Callback cb) {
        if (!active() || vods == null || vods.isEmpty()) return;
        if (!loaded && Looper.myLooper() == Looper.getMainLooper()) {
            if (appCtx == null && c != null) appCtx = c.getApplicationContext();
            final List<Movie.Video> copy = new ArrayList<>(vods);
            IO.execute(() -> load(c, sourceKey, copy, cb));
            return;
        }
        ensureLoaded(c);
        long freshMs = Math.max(1, Prefs.integer("kp_cache_tmdb_days", 7)) * DAY;
        long now = System.currentTimeMillis();
        for (Movie.Video v : vods) {
            if (v == null || TextUtils.isEmpty(v.id) || TextUtils.isEmpty(v.name)) continue;
            String key = keyOf(sourceKey, v);
            synchronized (CACHE) {
                HeroArt hit = CACHE.get(key);
                long[] at = STAMPS.get(key);
                // 刮到横图/logo 才算新鲜；空素材（新剧暂无图）不许锁 7 天不重试
                boolean hasArt = hit != null && hit.tmdbId > 0
                        && (!hit.backdrop.isEmpty() || !hit.logo.isEmpty());
                if (hasArt && at != null
                        && now - at[0] >= 0 && now - at[0] < freshMs) continue;
                Long tried = ATTEMPTS.get(key);
                if (!hasArt && tried != null && now - tried < 60 * 1000L) continue;
                // 在途+排队总量封顶：IO 队列无界，旧版一口气把整墙
                // 都塞进去排队。超限本轮跳过，首页续刮等在途降下来再补。
                if (IN_FLIGHT.size() >= (Ui.lite32() ? 24 : 64)) break;
                if (!IN_FLIGHT.add(key)) continue;
                if (ATTEMPTS.size() > 512) {
                    // 只清过期尝试记录，不整表清（整表清会让刚失败的
                    // 一批立刻重试打爆上游）
                    ATTEMPTS.entrySet().removeIf(
                            e -> now - e.getValue() > 10 * 60 * 1000L);
                    if (ATTEMPTS.size() > 1024) ATTEMPTS.clear();
                }
                ATTEMPTS.put(key, now);
            }
            final Movie.Video item = v;
            IO.execute(() -> {
                HeroArt art = null;
                boolean noMatch = false;
                try { art = resolve(sourceKey, item); noMatch = art == null; }
                catch (Throwable ignored) {}
                synchronized (CACHE) { IN_FLIGHT.remove(key); }
                if (art == null) {
                    // 确定没匹配上（非网络异常）：清旧种子图并通知界面
                    // 退回源封面/标题字，不让上一轮串片图常挂。
                    // 网络异常不算失败不清，旧图继续垫底等重试。
                    if (noMatch) {
                        boolean had;
                        synchronized (CACHE) {
                            had = CACHE.remove(key) != null;
                            STAMPS.remove(key);
                        }
                        if (had) {
                            save();
                            HeroArt empty = new HeroArt();
                            MAIN.post(() -> {
                                try { cb.onArt(key, empty); }
                                catch (Throwable ignored) {}
                            });
                        }
                    }
                    return;
                }
                synchronized (CACHE) {
                    CACHE.put(key, art);
                    STAMPS.put(key, new long[]{System.currentTimeMillis()});
                    while (CACHE.size() > MAX_ENTRIES) {
                        String first = CACHE.keySet().iterator().next();
                        CACHE.remove(first);
                        STAMPS.remove(first);
                    }
                }
                save();
                final HeroArt done = art;
                // 回调隔离：刮削回来刷卡异常绝不许拖崩首页
                MAIN.post(() -> {
                    try { cb.onArt(key, done); } catch (Throwable ignored) {}
                });
            });
        }
    }

    /** 在途刮削数：分批续刮等它降下来再续，不往无界队列里堆。 */
    static int inFlightCount() {
        synchronized (CACHE) { return IN_FLIGHT.size(); }
    }

    private static HeroArt resolve(String sourceKey, Movie.Video v) throws Exception {
        String token = token();
        String base = apiBase();
        String key = keyOf(sourceKey, v);
        int savedId = 0;
        boolean savedMovie = true;
        try {
            synchronized (SAVED_LOCK) {
                String raw = Prefs.str("tmdb_saved_matches", "");
                if (!raw.isEmpty()) {
                    JSONObject hit = new JSONObject(raw).optJSONObject(key);
                    if (hit != null) {
                        savedId = hit.optInt("tmdbId", 0);
                        savedMovie = hit.optBoolean("isMovie", true);
                    }
                }
            }
        } catch (Throwable ignored) {}
        int srcYear = v.year > 0 ? v.year : parseYear(v.yearText);
        if (srcYear <= 0) srcYear = parseYear(v.name);
        Boolean preferMovie = null;
        String type = v.type == null ? "" : v.type;
        if (type.contains("剧") || type.contains("综艺")) preferMovie = Boolean.FALSE;
        else if (type.contains("电影")) preferMovie = Boolean.TRUE;
        // 动漫/动画可能是剧也可能是电影版，不拿它判类型（旧版一律判剧串片）

        // 已固化匹配与站源类型明确冲突（预取 tv 优先串的）：不认旧固化，
        // 按年份/类型重搜；手动校正过的除外，手动说了算。
        if (savedId > 0 && preferMovie != null && preferMovie != savedMovie
                && manualMatchId(key) != savedId) {
            savedId = 0;
        }

        int id;
        boolean isMovie;
        boolean confident = savedId > 0;
        if (savedId > 0) {
            id = savedId;
            isMovie = savedMovie;
        } else {
            // 照 A TmdbMatcher：清洗名搜不到再原名、再主标题；只打分不硬过滤
            // 年份/类型（站源年份类型常不准，硬过滤会把正确结果全滤掉刮不到）
            String clean = cleanTitle(v.name);
            String[] queries = {clean, v.name == null ? "" : v.name.trim(), mainTitle(clean)};
            JSONObject best = null;
            boolean bestMovie = true;
            double bestScore = -1;
            int bestYear = 0;
            Set<String> tried = new HashSet<>();
            for (String q : queries) {
                if (q == null || q.isEmpty() || !tried.add(q)) continue;
                String url = base + "/search/multi?language=zh-CN&query="
                        + URLEncoder.encode(q, "UTF-8");
                JSONArray results = new JSONObject(httpGet(url, token)).optJSONArray("results");
                if (results != null) for (int i = 0; i < results.length(); i++) {
                    JSONObject o = results.optJSONObject(i);
                    if (o == null) continue;
                    String mt = o.optString("media_type", "");
                    if (!"movie".equals(mt) && !"tv".equals(mt)) continue;
                    boolean movie = "movie".equals(mt);
                    String name = o.optString("title", o.optString("name", ""));
                    String orig = o.optString("original_title", o.optString("original_name", ""));
                    String date = o.optString("release_date", o.optString("first_air_date", ""));
                    int year = date.length() >= 4 ? parseInt(date.substring(0, 4)) : 0;
                    double score = matchScore(q, name, orig, srcYear, year,
                            o.optDouble("vote_average", 0), o.optInt("vote_count", 0),
                            movie, preferMovie);
                    if (score > bestScore) {
                        bestScore = score; best = o; bestMovie = movie; bestYear = year;
                    }
                }
                if (best != null && bestScore >= 30) break;
            }
            if (best == null) return null;
            if (bestScore < 30) {
                String bn = normalize(best.optString("title",
                        best.optString("name", "")));
                String qn = normalize(clean);
                if (bn.isEmpty() || qn.isEmpty()
                        || !(bn.contains(qn) || qn.contains(bn))) return null;
            }
            id = best.optInt("id", 0);
            isMovie = bestMovie;
            if (id <= 0) return null;
            // 年份+类型双冲突判定串片：同名翻拍/同名剧影年份差 3 年以上
            // 又类型对不上，直接判没匹配，不拿错片图压标题。
            boolean yearConflict = srcYear > 0 && bestYear > 0
                    && Math.abs(srcYear - bestYear) > 2;
            boolean typeConflict = preferMovie != null && preferMovie != bestMovie;
            if (yearConflict && typeConflict) return null;
            // 固化门槛比展示严：年份对得上（或站源没年份）且类型不冲突
            // 才许写匹配记忆；不确定的只供本次展示，不固化串片。
            confident = !yearConflict && !typeConflict && bestScore >= 40;
        }
        String mt = isMovie ? "movie" : "tv";
        // 详情走响应缓存（旧版每次刮都现拉，搜索+详情两段串行等
        // 网络，横幅字先出图后到有它一份）；搜索不缓存，防新剧
        // 空结果被锁。appCtx 未就绪时缓存层自动退直连。
        JSONObject d = new JSONObject(tmdbGetCachedFull("/" + mt + "/" + id
                + "?language=zh-CN&append_to_response=images"
                + "&include_image_language=zh,zh-CN,zh-HK,zh-TW,en,ja,ko,null"));
        HeroArt art = new HeroArt();
        art.tmdbId = id;
        art.isMovie = isMovie;
        art.tagline = d.optString("tagline", "").trim();
        art.overview = d.optString("overview", "").trim();
        String date = d.optString("release_date", d.optString("first_air_date", ""));
        art.year = date.length() >= 4 ? date.substring(0, 4)
                : (srcYear > 0 ? String.valueOf(srcYear) : "");
        double vote = d.optDouble("vote_average", 0);
        art.rating = vote > 0 ? String.format(Locale.US, "%.1f", vote) : "";
        JSONArray gs = d.optJSONArray("genres");
        if (gs != null) {
            List<String> names = new ArrayList<>();
            for (int i = 0; i < gs.length() && names.size() < 2; i++) {
                JSONObject g = gs.optJSONObject(i);
                if (g != null && !g.optString("name", "").isEmpty())
                    names.add(g.optString("name"));
            }
            art.genres = TextUtils.join(" / ", names);
        }
        if (isMovie) {
            int rt = d.optInt("runtime", 0);
            art.runtime = rt > 0 ? rt + " 分钟" : "";
        } else {
            int eps = d.optInt("number_of_episodes", 0);
            int seasons = d.optInt("number_of_seasons", 0);
            art.runtime = eps > 0 ? "全 " + eps + " 集"
                    : (seasons > 0 ? seasons + " 季" : "");
        }
        JSONObject images = d.optJSONObject("images");
        art.backdrop = bestBackdrop(images, d.optString("backdrop_path", ""));
        art.poster = bestPoster(images, d.optString("poster_path", ""));
        art.logo = bestLogo(images);
        if (savedId > 0 && art.backdrop.isEmpty() && art.logo.isEmpty()) {
            try {
                synchronized (SAVED_LOCK) {
                    String raw = Prefs.str("tmdb_saved_matches", "");
                    if (!raw.isEmpty()) {
                        JSONObject map = new JSONObject(raw);
                        map.remove(key);
                        Hawk.put("tmdb_saved_matches", map.toString());
                    }
                }
            } catch (Throwable ignored) {}
        }
        // 查到了记匹配记忆（照 A），下次轮播和详情页都不用再搜；
        // 不确定匹配/没图不固化，免得预取式串片锁死、种子图常挂错片
        if (savedId <= 0 && confident
                && (!art.backdrop.isEmpty() || !art.logo.isEmpty()
                    || !art.poster.isEmpty())) {
            try {
                synchronized (SAVED_LOCK) {
                    String raw = Prefs.str("tmdb_saved_matches", "");
                    JSONObject map = raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
                    map.put(key, new JSONObject().put("tmdbId", id).put("isMovie", isMovie)
                            .put("title", d.optString("title", d.optString("name", "")))
                            .put("posterPath", d.optString("poster_path", "")));
                    trimSavedMap(map);
                    Hawk.put("tmdb_saved_matches", map.toString());
                }
            } catch (Throwable ignored) {}
        }
        return art;
    }

    private static String bestBackdrop(JSONObject images, String fallback) {
        String best = "", anyLang = "";
        double bestScore = -1, anyScore = -1;
        JSONArray arr = images == null ? null : images.optJSONArray("backdrops");
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String path = o.optString("file_path", "");
            if (path.isEmpty() || path.toLowerCase(java.util.Locale.ROOT).endsWith(".svg")) continue;
            double score = o.optDouble("vote_average", 0) * 100 + o.optInt("width", 0) / 1000.0;
            String lang = o.optString("iso_639_1", "");
            if (lang.isEmpty() || "null".equals(lang)) {
                if (score > bestScore) { bestScore = score; best = path; }
            } else if (score > anyScore) { anyScore = score; anyLang = path; }
        }
        // 无字横图优先；没有无字图时带字横图也比竖海报硬裁/蓝块强，
        // 旧版只认无字图，个别剧横图全带字就判刮不到退竖海报。
        String pick = !best.isEmpty() ? best
                : (fallback != null && !fallback.isEmpty() ? fallback : anyLang);
        return img(pick, "w1280");
    }

    private static String bestPoster(JSONObject images, String fallback) {
        String first = "", zh = "";
        JSONArray arr = images == null ? null : images.optJSONArray("posters");
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String path = o.optString("file_path", "");
            if (path.isEmpty()) continue;
            if (first.isEmpty()) first = path;
            if ("zh".equalsIgnoreCase(o.optString("iso_639_1", "").trim())) { zh = path; break; }
        }
        return img(!zh.isEmpty() ? zh : (!first.isEmpty() ? first : fallback), "w780");
    }

    private static String bestLogo(JSONObject images) {
        JSONArray arr = images == null ? null : images.optJSONArray("logos");
        if (arr == null) return "";
        String best = "", bestZh = "";
        double bestScore = -1, bestZhScore = -1;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String path = o.optString("file_path", "");
            if (path.isEmpty() || path.toLowerCase(java.util.Locale.ROOT).endsWith(".svg")) continue;
            double score = o.optDouble("vote_average", 0) * 10 + o.optInt("width", 0) / 1000.0;
            if (score > bestScore) { bestScore = score; best = path; }
            if ("zh".equalsIgnoreCase(o.optString("iso_639_1", "").trim())
                    && score > bestZhScore) { bestZhScore = score; bestZh = path; }
        }
        return img(bestZh.isEmpty() ? best : bestZh, "w500");
    }

    // ---- 缓存落盘 ----
    private static File cacheFile() {
        return new File(new File(appCtx.getCacheDir(), "tmdb"), "hero_art.json");
    }

    /** 主线程调用只排队后台载入、立即返回（缓存未就绪先给空，
     *  刮削回调回来补图）；后台线程调用走同步载入。 */
    private static void ensureLoadedAsync(Context c) {
        if (appCtx == null && c != null) appCtx = c.getApplicationContext();
        if (loaded || appCtx == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            ensureLoaded(c);
            return;
        }
        ensureLoadedAsync();
    }

    private static void ensureLoadedAsync() {
        if (loaded || appCtx == null) return;
        synchronized (CACHE) {
            if (loaded || loadQueued) return;
            loadQueued = true;
        }
        IO.execute(() -> ensureLoaded(null));
    }

    private static void ensureLoaded(Context c) {
        if (appCtx == null && c != null) appCtx = c.getApplicationContext();
        if (loaded || appCtx == null) return;
        synchronized (CACHE) {
            if (loaded) return;
            loaded = true;
            try {
                File f = cacheFile();
                if (!f.isFile()) return;
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(
                        new FileInputStream(f), "UTF-8"))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                JSONArray items = new JSONObject(sb.toString()).optJSONArray("items");
                if (items == null) return;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject o = items.optJSONObject(i);
                    if (o == null || o.optString("k", "").isEmpty()) continue;
                    HeroArt a = new HeroArt();
                    a.isMovie = o.optBoolean("movie", true);
                    a.tmdbId = o.optInt("tmdbId", 0);
                    a.backdrop = o.optString("backdrop", "");
                    a.poster = o.optString("poster", "");
                    a.logo = o.optString("logo", "");
                    a.tagline = o.optString("tagline", "");
                    a.overview = o.optString("overview", "");
                    a.genres = o.optString("genres", "");
                    a.year = o.optString("year", "");
                    a.rating = o.optString("rating", "");
                    a.runtime = o.optString("runtime", "");
                    CACHE.put(o.optString("k"), a);
                    STAMPS.put(o.optString("k"), new long[]{o.optLong("at", 0)});
                }
                // 旧文件可能超上限（上限调小/手工塞过）：载入即修剪，
                // 时间戳表不留无主条目
                while (CACHE.size() > MAX_ENTRIES) {
                    String first = CACHE.keySet().iterator().next();
                    CACHE.remove(first);
                }
                STAMPS.keySet().retainAll(CACHE.keySet());
            } catch (Throwable ignored) {}
        }
    }

    private static void save() {
        synchronized (SAVE_LOCK) {
            if (saveRunning) { saveDirty = true; return; }
            saveRunning = true;
        }
        IO.execute(() -> {
            while (true) {
                try {
                    JSONArray items = new JSONArray();
                    synchronized (CACHE) {
                        for (Map.Entry<String, HeroArt> e : CACHE.entrySet()) {
                            HeroArt a = e.getValue();
                            long[] at = STAMPS.get(e.getKey());
                            items.put(new JSONObject().put("k", e.getKey())
                                    .put("at", at == null ? 0 : at[0])
                                    .put("movie", a.isMovie).put("tmdbId", a.tmdbId)
                                    .put("backdrop", a.backdrop).put("poster", a.poster)
                                    .put("logo", a.logo).put("tagline", a.tagline)
                                    .put("overview", a.overview).put("genres", a.genres)
                                    .put("year", a.year).put("rating", a.rating)
                                    .put("runtime", a.runtime));
                        }
                    }
                    File f = cacheFile();
                    if (f.getParentFile() != null) f.getParentFile().mkdirs();
                    // 唯一 tmp 名：旧版所有线程共写同一 .tmp，互相截断写坏缓存；
                    // 现在落盘本身串行合并，tmp 再带唯一后缀兜底。
                    File tmp = new File(f.getPath() + "." + System.nanoTime() + ".tmp");
                    try {
                        try (FileOutputStream out = new FileOutputStream(tmp)) {
                            out.write(new JSONObject().put("v", 1).put("items", items)
                                    .toString().getBytes("UTF-8"));
                        }
                        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f); }
                    } finally {
                        if (tmp.exists()) tmp.delete();
                    }
                } catch (Throwable ignored) {}
                synchronized (SAVE_LOCK) {
                    if (!saveDirty) { saveRunning = false; return; }
                    saveDirty = false;
                }
            }
        });
    }

    // ---- 工具（与详情页 TMDB 同规则）----
    /** 照 A TmdbApi.apiUrl：代理没带 /3 自动补，带了不重复拼。 */
    private static final java.util.regex.Pattern TRAILING_SLASH =
            java.util.regex.Pattern.compile("/+$");
    private static final java.util.regex.Pattern SIZE_SUFFIX =
            java.util.regex.Pattern.compile(".*/(w\\d+|h\\d+|original)$");
    private static final java.util.regex.Pattern YEAR_PATTERN =
            java.util.regex.Pattern.compile("(19|20)\\d{2}");

    static String apiBase() {
        String proxy = Prefs.str("tmdbApiProxy", "").trim();
        if (proxy.isEmpty()) return "https://api.themoviedb.org/3";
        String url = TRAILING_SLASH.matcher(proxy).replaceAll("");
        if (!url.endsWith("/3")) url += "/3";
        return url;
    }

    /** 照 A TmdbApi.imageUrlBase：图片代理没带 /t/p 自动补。 */
    static String img(String path, String size) {
        if (path == null || path.isEmpty()) return "";
        // 32 位轻量档 TMDB 图降一档下载（w1280->w780->w500->w342）
        if (Ui.lite32()) {
            if ("w1280".equals(size)) size = "w780";
            else if ("w780".equals(size)) size = "w500";
            else if ("w500".equals(size)) size = "w342";
        }
        if (path.startsWith("http://") || path.startsWith("https://")) return path;
        String base = Prefs.str("tmdbImageProxy", "").trim();
        if (base.isEmpty()) base = "https://image.tmdb.org/t/p";
        base = TRAILING_SLASH.matcher(base).replaceAll("");
        if (SIZE_SUFFIX.matcher(base).matches()) return base + path;
        if (!base.endsWith("/t/p")) base += "/t/p";
        return base + "/" + size + path;
    }

    private static String mainTitle(String clean) {
        if (clean == null) return "";
        for (String sep : new String[]{"：", ":", "·", "-", "—", " "}) {
            int i = clean.indexOf(sep);
            if (i >= 2) return clean.substring(0, i).trim();
        }
        return clean;
    }

    // ---- TMDB 响应缓存（照 A TmdbResponseCache） ----
    // 旧版详情页每次进页都现搜现拉：搜索匹配→详情→图片三段串行，
    // 首帧只有种子片名，资料分批回来就是「加载过程」。
    // 现在：保鲜期内直接给缓存不发请求；过保鲜期但可用期内先给旧的、
    // 后台悄悄换新（只写缓存不刷界面，下次进页就是新的，不闪）；
    // 同一请求并发只发一次（预取和进页撞上共用同一次）。
    // key 只看路径+参数。64 位另带令牌/代理指纹：换令牌或换代理
    // 后旧响应不命中、自动重拉（旧条目靠目录封顶淘汰）；32 位键
    // 不变不回退。指纹只存散列，不落令牌原文。
    private static final long RESP_USABLE_MS = 90 * DAY;
    private static final int RESP_MEM_MAX = Ui.lite32() ? 24 : 64;
    private static final Map<String, Object[]> RESP_MEM =
            new LinkedHashMap<>(64, 0.75f, true); // key -> {savedAt, body}
    private static final Map<String, FutureTask<String>> RESP_INFLIGHT =
            new ConcurrentHashMap<>();
    private static final Set<String> RESP_REVALIDATING = new HashSet<>();

    /** 详情页与预取共用同一详情路径，保证缓存 key 逐字一致。 */
    static String detailPath(boolean isMovie, int tmdbId) {
        return "/" + (isMovie ? "movie" : "tv") + "/" + tmdbId
                + "?append_to_response=credits,aggregate_credits,images,"
                + "external_ids,recommendations,similar,keywords,"
                + (isMovie ? "release_dates" : "content_ratings")
                + "&include_image_language=zh,zh-CN,zh-HK,zh-TW,en,ja,ko,null";
    }

    private static long respFreshMs(String path) {
        long user = Math.max(1, Prefs.integer("kp_cache_tmdb_days", 7)) * DAY;
        // 照 A：剧集详情有新集数保鲜期封顶 1 天，季信息封顶 12 小时
        if (path.matches("^/tv/\\d+(\\?.*)?$")) return Math.min(user, DAY);
        if (path.contains("/season/")) return Math.min(user, 12L * 60 * 60 * 1000);
        return user;
    }

    private static File respFile(String key) {
        if (appCtx == null) return null;
        try {
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(key.getBytes("UTF-8"));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b));
            return new File(new File(new File(appCtx.getCacheDir(), "tmdb"), "resp"),
                    hex + ".json");
        } catch (Throwable e) { return null; }
    }

    private static Object[] respRead(String key) {
        synchronized (RESP_MEM) {
            Object[] hit = RESP_MEM.get(key);
            if (hit != null) return hit;
        }
        File f = respFile(key);
        if (f == null || !f.isFile()) return null;
        try {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), "UTF-8"))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            JSONObject wrap = new JSONObject(sb.toString());
            long at = wrap.optLong("at", 0);
            String body = wrap.optString("body", "");
            if (at <= 0 || body.isEmpty()) return null;
            Object[] entry = new Object[]{at, body};
            respMemPut(key, entry);
            return entry;
        } catch (Throwable e) { return null; }
    }

    private static void respMemPut(String key, Object[] entry) {
        synchronized (RESP_MEM) {
            RESP_MEM.put(key, entry);
            while (RESP_MEM.size() > RESP_MEM_MAX)
                RESP_MEM.remove(RESP_MEM.keySet().iterator().next());
        }
    }

    private static void respWrite(String key, String body) {
        long now = System.currentTimeMillis();
        respMemPut(key, new Object[]{now, body});
        File f = respFile(key);
        if (f == null) return;
        try {
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            File tmp = new File(f.getPath() + "." + System.nanoTime() + ".tmp");
            try {
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(new JSONObject().put("at", now).put("body", body)
                            .toString().getBytes("UTF-8"));
                }
                if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f); }
            } finally {
                if (tmp.exists()) tmp.delete();
            }
            respTrim(f.getParentFile());
        } catch (Throwable ignored) {}
    }

    /** 缓存目录封顶：超 400 个文件删最旧的，防无限长。 */
    private static void respTrim(File dir) {
        try {
            File[] files = dir == null ? null : dir.listFiles();
            if (files == null) return;
            java.util.Arrays.sort(files,
                    (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            long total = 0;
            for (File f : files) total += f.length();
            int remain = files.length;
            for (File f : files) {
                if (remain <= 400 && total <= 32L * 1024 * 1024) break;
                total -= f.length();
                remain--;
                f.delete();
            }
        } catch (Throwable ignored) {}
    }

    private static String respFetch(String key, String url) throws Exception {
        FutureTask<String> mine = new FutureTask<>(() -> {
            String body = httpGet(url, token());
            new JSONObject(body); // 只有合法 JSON 才进缓存，失败响应不缓存
            respWrite(key, body);
            return body;
        });
        FutureTask<String> running = RESP_INFLIGHT.putIfAbsent(key, mine);
        if (running != null) return running.get();
        try {
            mine.run();
            String body = mine.get();
            CacheStats.tmdbNetwork();
            return body;
        } finally {
            RESP_INFLIGHT.remove(key, mine);
        }
    }

    /** 64：令牌+接口代理+图片代理指纹（散列前 12 位）。 */
    private static String respKeySuffix() {
        if (Ui.lite32()) return "";
        try {
            String raw = token() + "|" + apiBase() + "|"
                    + Prefs.str("tmdbImageProxy", "").trim();
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes("UTF-8"));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 6 && i < digest.length; i++)
                hex.append(String.format("%02x", digest[i]));
            return "|cfg:" + hex;
        } catch (Throwable e) {
            return "";
        }
    }

    /** 带缓存的 TMDB GET（path 形如 /tv/123?append_to_response=...）。 */
    static String tmdbGetCached(String path) throws Exception {
        String sep = path.contains("?") ? "&" : "?";
        String key = path + sep + "language=zh-CN" + respKeySuffix();
        String url = apiBase() + key;
        Object[] cached = respRead(key);
        if (cached != null) {
            long age = System.currentTimeMillis() - (Long) cached[0];
            if (age >= 0 && age < respFreshMs(path)) { CacheStats.tmdbHit(); return (String) cached[1]; }
            if (age >= 0 && age < RESP_USABLE_MS) {
                // 先给旧的，后台换新只写缓存：本次界面一次到位不分批刷
                synchronized (RESP_REVALIDATING) {
                    if (RESP_REVALIDATING.size() < 16
                            && RESP_REVALIDATING.add(key)) {
                        IO.execute(() -> {
                            try { respFetch(key, url); } catch (Throwable ignored) {}
                            synchronized (RESP_REVALIDATING) {
                                RESP_REVALIDATING.remove(key);
                            }
                        });
                    }
                }
                CacheStats.tmdbStale();
                return (String) cached[1];
            }
        }
        try {
            return respFetch(key, url);
        } catch (Exception e) {
            if (cached != null) { CacheStats.tmdbStale(); return (String) cached[1]; } // 没网用旧的
            throw e;
        }
    }

    /** 带缓存的 TMDB GET（path 自带全部参数，如 /tv/123?language=zh-TW，
     *  不再追加 language）。普通详情页用：二次进页直接给缓存，
     *  不再现刮一遍、界面分批跳变。 */
    static String tmdbGetCachedFull(String path) throws Exception {
        String url = apiBase() + path;
        String key = path + respKeySuffix();
        Object[] cached = respRead(key);
        if (cached != null) {
            long age = System.currentTimeMillis() - (Long) cached[0];
            if (age >= 0 && age < respFreshMs(path)) { CacheStats.tmdbHit(); return (String) cached[1]; }
            if (age >= 0 && age < RESP_USABLE_MS) {
                synchronized (RESP_REVALIDATING) {
                    if (RESP_REVALIDATING.size() < 16
                            && RESP_REVALIDATING.add(key)) {
                        IO.execute(() -> {
                            try { respFetch(key, url); } catch (Throwable ignored) {}
                            synchronized (RESP_REVALIDATING) {
                                RESP_REVALIDATING.remove(key);
                            }
                        });
                    }
                }
                CacheStats.tmdbStale();
                return (String) cached[1];
            }
        }
        try {
            return respFetch(key, url);
        } catch (Exception e) {
            if (cached != null) { CacheStats.tmdbStale(); return (String) cached[1]; }
            throw e;
        }
    }

    static String httpGet(String url, String token) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(10000);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "Yingshiche/1.0");
        if (token != null && !token.isEmpty())
            conn.setRequestProperty("Authorization", "Bearer " + token);
        if (conn.getResponseCode() != 200)
            throw new java.io.IOException("HTTP " + conn.getResponseCode());
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
                // 正文限长：代理返回异常大正文不许直接吃堆（32 位更紧）
                if (sb.length() > 8 * 1024 * 1024)
                    throw new java.io.IOException("响应过大");
            }
        }
        return sb.toString();
    }

    private static String cleanTitle(String title) {
        String t = title == null ? "" : title;
        t = t.replaceAll("[\\(（\\[【]\\d{4}[\\)）\\]】]", " ");
        t = t.replaceAll("\\d{4}年", " ");
        t = t.replaceAll("(?i)[\\[\\(（【]?\\s*(4K|1080p|720p|2160p|HDR|蓝光|超清|高清|标清|HD|BD|DVD|WEB-?DL|BluRay|BDRip|HDRip|WEBRip|HDTV|DVDRip|中字|中英|双语|国语|粤语|日语|韩语|英语|字幕组?|特效)\\s*[\\]\\)）】]?", " ");
        t = t.replaceAll("[\\[\\(（【]?\\s*(第?\\d+[-~至到]\\d+集?|全\\d+集?|共\\d+集?|更新至?\\d+集?|完结|连载中?)\\s*[\\]\\)）】]?", " ");
        t = t.replaceAll("[\\[\\(（【]?\\s*(第?[一二三四五六七八九十\\d]+季)\\s*[\\]\\)）】]?", " ");
        t = t.replaceAll("(?i)\\s*s\\d+(e\\d*)?\\s*$", " ");
        t = t.replaceAll("[\\[\\(（【]?\\s*(剧场版|电影版|完整版|加长版|导演剪辑版?|未删减|删减版?)\\s*[\\]\\)）】]?", " ");
        t = t.replaceAll("[\\[\\(（【]?\\s*(豆瓣评分?[:：]?\\d+\\.?\\d*)\\s*[\\]\\)）】]?", " ");
        t = t.replaceAll("(?i)[\\[\\(（【]?\\s*(臻彩|IMAX|3D|杜比|杜比全景声|杜比视界|DTS|Atmos|全景声|巨幕|激光|CINITY|中国巨幕|CGS|ScreenX|MX4D|4DX|D-BOX|LUXE)\\s*[\\]\\)）】]?", " ");
        t = t.replaceAll("(?i)[\\[\\(（【]?\\s*(Netflix|Disney\\+?|Amazon|HBO|Apple\\s*TV\\+?|优酷|爱奇艺|腾讯|芒果|B站|哔哩哔哩|独播|首播|热播|热映)\\s*[\\]\\)）】]?", " ");
        t = t.replaceAll("^[\\s\\[【(（]*\\d+\\.\\d+[\\s\\]】)）]*", " ");
        t = t.replaceAll("[^\\p{L}\\p{N}\\s：:·\\-—/]+", " ");
        t = t.replaceAll("[\\[\\]【】（）()]+", " ").replaceAll("\\s+", " ").trim();
        return t.isEmpty() ? (title == null ? "" : title.trim()) : t;
    }

    private static String normalize(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\-_\\.·:：，,。！!？?、；;]+", "").trim();
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable e) { return 0; }
    }

    private static int parseYear(String s) {
        if (s == null) return 0;
        java.util.regex.Matcher m = YEAR_PATTERN.matcher(s);
        return m.find() ? parseInt(m.group()) : 0;
    }

    private static double matchScore(String query, String name, String orig, int qYear,
                                     int rYear, double vote, int voteCount,
                                     boolean isMovie, Boolean preferMovie) {
        String nq = normalize(query), nt = normalize(name), no = normalize(orig);
        double score;
        if (nq.equals(nt)) score = 50;
        else if (!no.isEmpty() && nq.equals(no)) score = 48;
        else if (!nt.isEmpty() && (nt.contains(nq) || nq.contains(nt)))
            score = 30 + 15.0 * Math.min(nq.length(), nt.length())
                    / Math.max(1, Math.max(nq.length(), nt.length()));
        else {
            Set<Character> a = new HashSet<>(), b = new HashSet<>();
            for (char c : nq.toCharArray()) a.add(c);
            for (char c : nt.toCharArray()) b.add(c);
            Set<Character> inter = new HashSet<>(a);
            inter.retainAll(b);
            Set<Character> union = new HashSet<>(a);
            union.addAll(b);
            score = union.isEmpty() ? 0 : 40.0 * inter.size() / union.size();
        }
        if (qYear > 0 && rYear > 0) {
            int diff = Math.abs(qYear - rYear);
            // 年份差大真扣分（旧版只不加分，同名翻拍靠片名分照样胜出串片）
            score += diff == 0 ? 20 : diff == 1 ? 15 : diff == 2 ? 10
                    : diff == 3 ? -15 : -25;
        }
        if (vote > 0) score += vote / 10 * 5;
        score += voteCount > 1000 ? 10 : voteCount > 100 ? 6 : voteCount > 10 ? 3 : 0;
        // 类型对不上真扣分（旧版只给对上加分，剧影同名照样串）
        if (preferMovie != null) score += preferMovie == isMovie ? 15 : -20;
        return score;
    }
}
