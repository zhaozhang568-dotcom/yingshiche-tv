package com.yingshiche.nativeui;

import android.content.Context;
import android.text.TextUtils;

import com.bumptech.glide.Glide;
import com.github.tvbox.osc.bean.Movie;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 样式二详情预取：搜索结果焦点停留时后台把整套资料先拉好，
 * 点进去直接是加载完的界面，不再看匹配→详情→图片三段加载过程。
 *
 * 拉的全是详情页进页要拉的同一批请求（同一路径、同一响应缓存）：
 * 匹配（写匹配记忆）→ 详情 append 全量 → 最新季分集 → 豆瓣/MDB 评分
 * → 横图/Logo/海报图片预载进 Glide 缓存。素材同时写回 HeroArt 缓存，
 * 详情页首帧种子直接带横图/logo/简介。
 *
 * 只在样式二/内联路由（点进去真进 TMDB 详情页）时预取；快速滑过不触发
 * （调用方停留防抖），同一条目只预取一次，失败不锁死、下次停留可重试。
 */
final class TmdbPrefetch {
    private static final ExecutorService IO =
            Executors.newFixedThreadPool(Ui.lite32() ? 1 : 2);
    // 已预取集合有界（审计 42）：进程内无限涨、旧匹配永不重预；
    // 超 512 条淘汰最旧，下次停留可重新预取。
    private static final Set<String> DONE =
            new java.util.LinkedHashSet<>();
    private static final Set<String> IN_FLIGHT = new HashSet<>();

    private TmdbPrefetch() {}

    /** 点进去会不会进 TMDB 详情页（与 Ui.detailIntent 同判定）。 */
    static boolean routeEnabled() {
        boolean integration = Prefs.bool("tmdbIntegrationEnabled", true);
        boolean style2 = integration
                && Prefs.bool("tmdbInlinePlaybackStyle2Enabled", false);
        boolean inline = integration && Prefs.bool("tmdbDisableDetailJump", false)
                && !Prefs.str("tmdbAccessToken", "").isEmpty();
        return style2 || inline;
    }

    static void warm(Context ctx, String sourceKey, Movie.Video v) {
        if (ctx == null || v == null || TextUtils.isEmpty(v.id)
                || TextUtils.isEmpty(v.name)) return;
        if (!routeEnabled() || !HeroArt.active()) return;
        // 站源匹配管理里关了的站源不预取、不写匹配记忆（与点击路由同判定）
        if (!Ui.tmdbSourceMatchEnabled(sourceKey)) return;
        if (Ui.isFolder(v) || Ui.isActionItem(v, sourceKey)) return;
        final String key = (sourceKey == null ? "" : sourceKey) + ":" + v.id;
        synchronized (DONE) {
            if (DONE.contains(key) || !IN_FLIGHT.add(key)) return;
        }
        final Context app = ctx.getApplicationContext();
        final String title = v.name;
        final String year = v.year > 0 ? String.valueOf(v.year)
                : v.yearText == null ? "" : v.yearText;
        HeroArt.init(app);
        IO.execute(() -> {
            boolean ok = false;
            try {
                ok = warmBlocking(app, sourceKey, v.id, title, year);
            } catch (Throwable e) { Ui.logIgnored("tmdbPrefetchWarm", e); }
            synchronized (DONE) {
                IN_FLIGHT.remove(key);
                if (ok) {
                    DONE.add(key);
                    while (DONE.size() > 512) {
                        java.util.Iterator<String> it = DONE.iterator();
                        it.next(); it.remove();
                    }
                }
            }
        });
    }

    private static boolean warmBlocking(Context app, String sourceKey, String vodId,
                                        String title, String year) throws Exception {
        String key = (sourceKey == null ? "" : sourceKey) + ":" + vodId;
        int tmdbId = 0;
        boolean isMovie = true;
        boolean prefetchAmbiguous = false;
        // 1) 匹配记忆命中直达；没命中照详情页规则搜（tv 优先、精确同名），
        //    两类并行拉、仍按 tv 优先选，结果与串行一致但少等一轮。
        try {
            String raw = Prefs.str("tmdb_saved_matches", "");
            if (!raw.isEmpty()) {
                JSONObject hit = new JSONObject(raw).optJSONObject(key);
                if (hit != null && hit.optInt("tmdbId", 0) > 0) {
                    tmdbId = hit.optInt("tmdbId", 0);
                    isMovie = hit.optBoolean("isMovie", true);
                }
            }
        } catch (Throwable e) { Ui.logIgnored("tmdbPrefetchMatch", e); }
        if (tmdbId <= 0) {
            final String q = URLEncoder.encode(title, "UTF-8");
            final JSONObject[] found = new JSONObject[2]; // 0=tv 1=movie
            Thread[] threads = new Thread[2];
            for (int i = 0; i < 2; i++) {
                final int idx = i;
                threads[i] = new Thread(() -> {
                    try {
                        String path = (idx == 0 ? "/search/tv" : "/search/movie")
                                + "?query=" + q;
                        JSONArray rows = new JSONObject(
                                HeroArt.tmdbGetCached(path)).optJSONArray("results");
                        if (rows == null) return;
                        JSONObject best = null;
                        for (int j = 0; j < rows.length(); j++) {
                            JSONObject o = rows.optJSONObject(j);
                            if (o == null) continue;
                            String name = o.optString("title", o.optString("name", ""));
                            String d = o.optString("release_date",
                                    o.optString("first_air_date", ""));
                            String y = d.length() >= 4 ? d.substring(0, 4) : "";
                            if (name.equals(title) && (year.isEmpty() || y.isEmpty()
                                    || Math.abs(parseInt(y) - parseInt(year)) <= 1)) {
                                best = o;
                                break;
                            }
                            // 年份对不上不兜底：同名异年串片固化就是这里
                        }
                        found[idx] = best;
                    } catch (Throwable e) { Ui.logIgnored("tmdbPrefetchSearch", e); }
                });
                threads[i].start();
                if (Ui.lite32()) threads[i].join(15000); // 轻量档串行搜，不双线程抢
            }
            for (Thread t : threads) t.join(15000);
            JSONObject best = found[0] != null ? found[0] : found[1];
            if (best == null || best.optInt("id", 0) <= 0) return false;
            tmdbId = best.optInt("id", 0);
            isMovie = found[0] == null;
            // 没年份且剧/影同名都命中=分不清，只预热不固化匹配
            prefetchAmbiguous = year.isEmpty() && found[0] != null && found[1] != null;
        }

        // 2) 详情全量（与详情页同一路径，进页直接吃响应缓存）
        JSONObject d = new JSONObject(
                HeroArt.tmdbGetCached(HeroArt.detailPath(isMovie, tmdbId)));
        String realTitle = d.optString("title", d.optString("name", title));
        if (!prefetchAmbiguous)
            HeroArt.saveMatch(key, tmdbId, isMovie, realTitle,
                    d.optString("poster_path", ""));

        // 3) 素材写回 HeroArt 缓存：详情页首帧种子带横图/logo/简介/评分
        HeroArt art = artOf(d, tmdbId, isMovie);
        HeroArt.putArt(app, sourceKey, vodId, art);

        // 4) 最新季分集（详情页进页自动拉的那一季）+ 评分，并行不串等
        final int fid = tmdbId;
        final boolean fMovie = isMovie;
        String date = d.optString("release_date", d.optString("first_air_date", ""));
        final String fYear = date.length() >= 4 ? date.substring(0, 4) : year;
        final double vote = d.optDouble("vote_average", 0);
        Thread seasonThread = null;
        if (!isMovie) {
            int season = featuredSeason(d);
            if (season > 0) {
                seasonThread = new Thread(() -> {
                    try {
                        HeroArt.tmdbGetCached("/tv/" + fid + "/season/" + season);
                    } catch (Throwable e) { Ui.logIgnored("tmdbPrefetchSeason", e); }
                });
                seasonThread.start();
            }
        }
        Thread ratingsThread = new Thread(() -> {
            try {
                DoubanRatings.loadItem(app, fid, fMovie, realTitle, fYear);
            } catch (Throwable e) { Ui.logIgnored("tmdbPrefetchDouban", e); }
            try {
                String apiKey = Prefs.str("tmdbMdbListApiKey", "");
                if (apiKey != null && !apiKey.trim().isEmpty())
                    MdbRatings.loadDetail(app, fid, fMovie, apiKey);
            } catch (Throwable e) { Ui.logIgnored("tmdbPrefetchMdb", e); }
        });
        ratingsThread.start();

        // 5) 首屏图片预载进直连缓存（尺寸照详情页实际请求同钥匙）
        // 详情页横图按 dp(960)xdp(540) 直连加载；预取若按裸
        // 960x540 预解码，密度不是 1 的电视内存钥匙尺寸对不上、
        // 进页还要重解码一遍。32/64 同按密度预取（32 位原口径
        // 不变，64 位补齐同钥匙）。
        preload(app, art.backdrop, Ui.dp(app, 960), Ui.dp(app, 540));
        // logo 按样式二大字 logo 的实际加载框 dp300x84 预（Ui
        // 入口再 imgDim 降解码、与详情 loadDirectImage 同钥匙），
        // 进页 logo 秒出不现下载；不再按 720x200/原图尺寸预载
        // 一张详情页根本不用的钥匙白占缓存。32 位生成处已降一档
        // （logo w500→w342），Ui 加载处不再二次降。
        preload(app, art.logo, Ui.dp(app, 300), Ui.dp(app, 84));
        if (!Ui.lite32() && art.backdrop.isEmpty()) {
            // 海报只在无横图时才是详情首屏图（样式一拿海报当
            // 背景、按 dp960x540 加载），就按那个钥匙预；有横图
            // 时海报首屏不用，不按原图/720x200 白预一张占缓存
            // （字节落盘那份进普通详情仍可读盘解码，不白下）。
            // 32 位轻量档海报仍不预取，省一下载，不回退。
            preload(app, art.poster, Ui.dp(app, 960), Ui.dp(app, 540));
        }
        if (seasonThread != null) seasonThread.join(15000);
        ratingsThread.join(15000);
        return true;
    }

    /** 照详情页 parseDetail 的首屏选图规则抽素材（无字横图评分序、中文 logo 优先）。 */
    private static HeroArt artOf(JSONObject d, int tmdbId, boolean isMovie) {
        HeroArt art = new HeroArt();
        art.tmdbId = tmdbId;
        art.isMovie = isMovie;
        art.tagline = d.optString("tagline", "").trim();
        art.overview = d.optString("overview", "").trim();
        String date = d.optString("release_date", d.optString("first_air_date", ""));
        art.year = date.length() >= 4 ? date.substring(0, 4) : "";
        double vote = d.optDouble("vote_average", 0);
        art.rating = vote > 0 ? String.format(java.util.Locale.US, "%.1f", vote) : "";
        JSONArray gs = d.optJSONArray("genres");
        if (gs != null) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < gs.length() && i < 3; i++) {
                JSONObject g = gs.optJSONObject(i);
                if (g == null || g.optString("name", "").isEmpty()) continue;
                if (sb.length() > 0) sb.append(" / ");
                sb.append(g.optString("name"));
            }
            art.genres = sb.toString();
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
        String bp = d.optString("backdrop_path", "");
        String pp = d.optString("poster_path", "");
        if (!pp.isEmpty()) art.poster = HeroArt.img(pp, "w780");
        JSONObject images = d.optJSONObject("images");
        String clean = "";
        double cleanScore = -1;
        String bestLogo = "", bestZh = "";
        double bs = -1, bzs = -1;
        if (images != null) {
            JSONArray bds = images.optJSONArray("backdrops");
            if (bds != null) for (int i = 0; i < bds.length(); i++) {
                JSONObject o = bds.optJSONObject(i);
                if (o == null || o.optString("file_path", "").isEmpty()) continue;
                String lang = o.isNull("iso_639_1") ? "" : o.optString("iso_639_1", "");
                if (!lang.isEmpty() && !"null".equals(lang)) continue;
                double score = o.optDouble("vote_average", 0) * 100
                        + o.optInt("width", 0) / 1000.0;
                if (score > cleanScore) {
                    cleanScore = score;
                    clean = o.optString("file_path");
                }
            }
            JSONArray logos = images.optJSONArray("logos");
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
                    bzs = score;
                    bestZh = o.optString("file_path");
                }
            }
        }
        String chosenBackdrop = !clean.isEmpty() ? clean : bp;
        if (!chosenBackdrop.isEmpty())
            art.backdrop = HeroArt.img(chosenBackdrop, "w1280");
        String chosenLogo = bestZh.isEmpty() ? bestLogo : bestZh;
        if (!chosenLogo.isEmpty()) art.logo = HeroArt.img(chosenLogo, "w500");
        return art;
    }

    /** 照详情页 pickFeaturedSeason：最新一季（有集数优先）。 */
    private static int featuredSeason(JSONObject d) {
        JSONArray ss = d.optJSONArray("seasons");
        if (ss == null) return -1;
        int best = -1, bestWithEps = -1;
        for (int i = 0; i < ss.length(); i++) {
            JSONObject o = ss.optJSONObject(i);
            if (o == null || o.optInt("season_number", 0) <= 0) continue;
            int n = o.optInt("season_number");
            if (n > best) best = n;
            if (o.optInt("episode_count", 0) > 0 && n > bestWithEps) bestWithEps = n;
        }
        return bestWithEps > 0 ? bestWithEps : best;
    }

    private static void preload(Context app, String url, int w, int h) {
        if (url == null || url.isEmpty()) return;
        // TMDB 图预取走直连落盘（旧版 Glide 预载打图床真机全灭，
        // 预取等于没预，进详情还是现下载）
        try {
            Ui.prefetchDirectImage(app, url,
                    w > 0 ? w : 720, h > 0 ? h : 200);
        } catch (Throwable e) { Ui.logIgnored("tmdbPrefetchPreload", e); }
    }

    private static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Throwable e) { return 0; }
    }
}
