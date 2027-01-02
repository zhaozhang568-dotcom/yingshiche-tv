package com.yingshiche.nativeui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * 追剧推荐目录与数据，照原版 A RecommendCatalog 全量搬原生：
 * 主视觉（TMDB 全球焦点/豆瓣正在热播）、今日剧集精选、热门电影、国产热播、
 * 热播综艺、人气动漫、国漫热番、影业与动画厂牌、国国产招牌剧场、
 * 流媒体厂牌、口碑典藏片单。数据源豆瓣榜单/片单/标签推荐 + TMDB
 * trending/discover/company/network，无 Token 自动豆瓣兜底（照 A）。
 */
final class RecommendData {
    private RecommendData() {}

    static final int STYLE_LOGO = 0, STYLE_POSTER = 1, STYLE_STILL = 2,
            STYLE_DECK = 3, STYLE_STUDIO = 4;
    static final int ARCH_DOUBAN = 0, ARCH_WIDE = 1, ARCH_STUDIO = 2;

    static class Item {
        String id = "", doubanId = "", type = "tv", title = "", year = "";
        String poster = "", backdrop = "", logo = "", genre = "", sub = "";
        String episodes = "", desc = "";
        int tmdbId = 0;
        double rating = 0, doubanRating = 0;
        boolean isMovie() { return "movie".equals(type); }
        String heroArt() { return !backdrop.isEmpty() ? backdrop : poster; }
    }

    static class Shelf {
        String key, title, subtitle, tag = "";
        int accent, style, archetype;
        // source: kind + args
        String kind; // douban/doulist/dbrecommend/trending/discover/company/domestic
        String arg = "", arg2 = "", sort = "T";
        boolean isMovie;
        Map<String, String> filters = new LinkedHashMap<>();
        String companyIds = "", fallbackTag = "", fallbackKind = "movie";
        boolean includeTv = true;
        String platformTag = "", primaryForm = "电视剧", secondaryForm = "综艺";
        Shelf(String key, String title, String subtitle, int accent,
              int style, int archetype, String kind) {
            this.key = key; this.title = title; this.subtitle = subtitle;
            this.accent = accent; this.style = style;
            this.archetype = archetype; this.kind = kind;
        }
    }

    static class Entry {
        String key, name, subtitle, nativeTag;
        int accent, tint;
        Shelf shelf;
    }

    static class Page {
        List<Item> items = new ArrayList<>();
        boolean hasMore;
    }

    static boolean tmdbReady() { return HeroArt.active(); }

    // ---------- 目录（照 A 数值与文案） ----------
    static Shelf hero() {
        if (tmdbReady()) {
            Shelf s = new Shelf("hero_tmdb", "全球焦点", "TMDB 今日热门",
                    0xFF6BA6FF, STYLE_LOGO, ARCH_WIDE, "trending");
            s.arg = "all"; return s;
        }
        Shelf s = new Shelf("hero_douban", "正在热播", "豆瓣实时热度",
                0xFF6BA6FF, STYLE_LOGO, ARCH_DOUBAN, "douban");
        s.arg = "tv_hot"; return s;
    }

    private static Shelf trendTv() {
        Shelf s = new Shelf("top10_tv", "今日剧集精选", "TMDB 24 小时全球热播",
                0xFFE58C5A, STYLE_LOGO, ARCH_WIDE, "trending");
        s.arg = "tv"; s.tag = "TV TRENDING"; return s;
    }

    private static Shelf hotMovies() {
        if (tmdbReady()) {
            Shelf s = new Shelf("top10_movie", "热门电影", "全球院线与流媒体热映大片",
                    0xFFF5B74F, STYLE_POSTER, ARCH_STUDIO, "trending");
            s.arg = "movie"; s.tag = "MOVIES"; return s;
        }
        Shelf s = new Shelf("db_movie_hot_gaia", "热门电影", "豆瓣实时高热电影",
                0xFFF5B74F, STYLE_POSTER, ARCH_DOUBAN, "douban");
        s.arg = "movie_hot_gaia"; s.tag = "豆瓣电影"; return s;
    }

    private static Shelf domestic() {
        if (tmdbReady()) {
            Shelf s = new Shelf("tmdb_domestic", "国产热播", "热门华语剧集 · 宽幕剧照",
                    0xFF42D185, STYLE_STILL, ARCH_WIDE, "discover");
            s.isMovie = false;
            s.filters.put("with_original_language", "zh");
            s.filters.put("without_genres", "16,10764,10767");
            s.filters.put("sort_by", "popularity.desc");
            s.tag = "华语热剧"; return s;
        }
        Shelf s = new Shelf("db_tv_domestic", "国产热播", "豆瓣实时华语口碑",
                0xFF42D185, STYLE_POSTER, ARCH_DOUBAN, "douban");
        s.arg = "tv_domestic"; s.tag = "豆瓣热剧"; return s;
    }

    private static Shelf variety() {
        Shelf s = new Shelf("db_tv_variety_show", "热播综艺", "豆瓣热门真人秀与晚会",
                0xFFFFA84D, STYLE_POSTER, ARCH_DOUBAN, "douban");
        s.arg = "tv_variety_show"; s.tag = "豆瓣综艺"; return s;
    }

    private static Shelf anime() {
        if (tmdbReady()) {
            Shelf s = new Shelf("hot_anime", "人气动漫", "全球热门番剧与经典连载",
                    0xFF7B8BFF, STYLE_POSTER, ARCH_STUDIO, "discover");
            s.isMovie = false;
            s.filters.put("with_genres", "16");
            s.filters.put("sort_by", "popularity.desc");
            s.tag = "ANIME"; return s;
        }
        Shelf s = new Shelf("db_tv_animation", "人气动漫", "豆瓣高口碑动画番剧",
                0xFF7B8BFF, STYLE_POSTER, ARCH_DOUBAN, "douban");
        s.arg = "tv_animation"; s.tag = "豆瓣动画"; return s;
    }

    private static Shelf donghua() {
        Shelf s = new Shelf("db_donghua_hot", "国漫热番", "热门国产动画与年番更新",
                0xFF3FD6B8, STYLE_POSTER, ARCH_DOUBAN, "dbrecommend");
        s.arg = "动画,哔哩哔哩"; s.arg2 = "tv"; s.sort = "R";
        s.tag = "国创动漫"; return s;
    }

    static List<Shelf> mainModules() {
        List<Shelf> out = new ArrayList<>();
        if (tmdbReady()) out.add(trendTv());
        out.add(hotMovies()); out.add(domestic()); out.add(variety());
        out.add(anime()); out.add(donghua());
        return out;
    }

    private static Entry company(String key, String name, String sub, String tag,
                                 String ids, int accent, int tint,
                                 boolean includeTv, String fb, String fbKind) {
        Entry e = new Entry();
        e.key = key; e.name = name; e.subtitle = sub; e.nativeTag = tag;
        e.accent = accent; e.tint = tint;
        Shelf s = new Shelf("co_" + key, name, sub + " · 厂牌经典与热门全集",
                accent, STYLE_STUDIO, ARCH_STUDIO, "company");
        s.companyIds = ids; s.includeTv = includeTv;
        s.fallbackTag = fb == null ? "" : fb;
        s.fallbackKind = fbKind == null ? "movie" : fbKind;
        s.tag = tag;
        e.shelf = s;
        return e;
    }

    static List<Entry> companies() {
        List<Entry> all = new ArrayList<>();
        all.add(company("marvel", "漫威影业", "MCU 电影与剧集宇宙", "MARVEL STUDIOS", "420", 0xFFE62429, 0xFF230A0C, true, "漫威", null));
        all.add(company("dc", "DC 影业", "超级英雄电影与剧集", "DC STUDIOS", "128064|9993|429", 0xFF2979FF, 0xFF0A162C, true, "DC", null));
        all.add(company("pixar", "皮克斯", "顶级动画电影殿堂", "PIXAR", "3", 0xFF38B6FF, 0xFF0D1E2E, false, "皮克斯", null));
        all.add(company("ghibli", "吉卜力", "宫崎骏与高畑勋动画", "STUDIO GHIBLI", "10342", 0xFF2EC997, 0xFF0B211C, false, "宫崎骏", null));
        all.add(company("disney", "迪士尼", "经典动画与真人奇幻", "WALT DISNEY", "2|6125", 0xFF4C8DFF, 0xFF0C1830, true, "迪士尼", null));
        all.add(company("a24", "A24", "独立口碑先锋影业", "A24 FILMS", "41077", 0xFFB8C1D1, 0xFF171920, true, "A24", null));
        all.add(company("dreamworks", "梦工厂", "奇幻喜剧动画大片", "DREAMWORKS", "521", 0xFF5A8BFF, 0xFF0E1730, false, "梦工厂", null));
        all.add(company("warner", "华纳兄弟", "好莱坞经典巨制", "WARNER BROS.", "174", 0xFFE8B042, 0xFF221A0B, true, "华纳", null));
        all.add(company("universal", "环球影业", "院线商业大片厂牌", "UNIVERSAL", "33", 0xFF3DA6F2, 0xFF0C1C29, false, null, null));
        all.add(company("kyoani", "京都动画", "细腻治愈系动画名厂", "KYOTO ANIMATION", "5438", 0xFFFF75A6, 0xFF28111B, true, "京都动画", "tv"));
        all.add(company("mappa", "MAPPA", "高燃现象级新番制作", "MAPPA STUDIO", "21444", 0xFFFF4D6D, 0xFF260D15, true, "MAPPA", "tv"));
        all.add(company("ufotable", "飞碟社", "顶配经费光影作画", "UFOTABLE", "5887", 0xFF9C72FF, 0xFF1B112E, true, "ufotable", "tv"));
        if (tmdbReady()) return all;
        List<Entry> out = new ArrayList<>();
        for (Entry e : all) if (!e.shelf.fallbackTag.isEmpty()) out.add(e);
        return out;
    }

    private static Shelf theater(String key, String title, String sub,
                                 String doulist, int accent, String tag) {
        Shelf s = new Shelf("th_" + key, title, sub, accent,
                STYLE_DECK, ARCH_DOUBAN, "doulist");
        s.arg = doulist; s.tag = tag; return s;
    }

    static List<Shelf> theaterDecks() {
        List<Shelf> out = new ArrayList<>();
        out.add(theater("mist", "迷雾剧场", "爱奇艺 · 悬疑口碑厂牌", "159144487", 0xFF2EE086, "爱奇艺"));
        out.add(theater("baiye", "白夜剧场", "优酷 · 硬核悬疑推理", "159189792", 0xFF4CA3FF, "优酷"));
        out.add(theater("x_theater", "X 剧场", "腾讯视频 · 品质精品短剧", "159189812", 0xFFF5B74F, "腾讯视频"));
        out.add(theater("sweeton", "恋恋剧场", "爱奇艺 · 热门甜宠古偶", "156646518", 0xFFFF6B9E, "爱奇艺"));
        out.add(theater("monsoon", "芒果季风", "芒果TV · 都市精品剧场", "160255879", 0xFFFF8C38, "芒果TV"));
        out.add(theater("shifen", "十分剧场", "腾讯视频 · 高能精品短剧", "160255864", 0xFF7B8BFF, "腾讯视频"));
        out.add(theater("xiaodou", "小逗剧场", "爱奇艺 · 下饭高分喜剧", "153875040", 0xFF3FD6B8, "爱奇艺"));
        return out;
    }

    private static Shelf deck(String key, String title, String sub, int accent,
                              String kind, String arg, String arg2, String sort, String tag) {
        Shelf s = new Shelf(key, title, sub, accent, STYLE_DECK, ARCH_DOUBAN, kind);
        s.arg = arg; s.arg2 = arg2 == null ? "" : arg2;
        s.sort = sort == null ? "T" : sort; s.tag = tag; return s;
    }

    static List<Shelf> collectorDecks() {
        List<Shelf> out = new ArrayList<>();
        out.add(deck("db_tv_domestic_deck", "豆瓣华语热剧", "豆瓣实时口碑国产剧", 0xFF42D185, "douban", "tv_domestic", null, null, "豆瓣国产"));
        out.add(deck("db_movie_showing", "院线热映新片", "豆瓣国内院线在映", 0xFFFF7A59, "douban", "movie_showing", null, null, "正在热映"));
        out.add(deck("db_movie_chinese_hot", "华语口碑电影", "豆瓣高分华语大片精选", 0xFFE8A838, "dbrecommend", "华语", "movie", "T", "华语电影"));
        out.add(deck("db_movie_anime_top", "高分动画电影", "豆瓣动画电影人气精选", 0xFF56B4FF, "dbrecommend", "动画", "movie", "T", "动画电影"));
        out.add(deck("db_tv_american", "欧美口碑剧集", "豆瓣实时英美剧", 0xFF8C7BFF, "douban", "tv_american", null, null, "豆瓣欧美"));
        out.add(deck("db_tv_korean", "热门口碑韩剧", "豆瓣人气韩剧", 0xFFFF6B9E, "douban", "tv_korean", null, null, "豆瓣韩剧"));
        if (tmdbReady()) {
            Shelf s = new Shelf("acclaimed_tv", "全球高分殿堂", "TMDB 8.0+ 甄选神剧",
                    0xFFF5C451, STYLE_DECK, ARCH_DOUBAN, "discover");
            s.isMovie = false;
            s.filters.put("sort_by", "vote_average.desc");
            s.filters.put("vote_average.gte", "8.0");
            s.filters.put("vote_count.gte", "1200");
            s.tag = "8.0+ 殿堂";
            out.add(s);
        }
        out.add(deck("db_tv_japanese", "人气日剧典藏", "豆瓣近期热门日剧", 0xFF3FD6B8, "douban", "tv_japanese", null, null, "豆瓣日剧"));
        out.add(deck("db_tv_documentary", "高分纪录片单", "人文、自然与探索", 0xFF56C999, "douban", "tv_documentary", null, null, "高分纪录"));
        return out;
    }

    private static Entry network(String key, String name, String sub, String tag,
                                 int id, int accent, int tint) {
        Entry e = new Entry();
        e.key = key; e.name = name; e.subtitle = sub; e.nativeTag = tag;
        e.accent = accent; e.tint = tint;
        Shelf s = new Shelf("net_" + key, name, sub + " · 品牌精选剧库",
                accent, STYLE_STUDIO, ARCH_STUDIO, "discover");
        s.isMovie = false;
        s.filters.put("with_networks", String.valueOf(id));
        s.filters.put("sort_by", "popularity.desc");
        s.filters.put("vote_count.gte", "30");
        s.tag = tag;
        e.shelf = s;
        return e;
    }

    private static Entry domesticPlatform(String key, String name, String sub,
                                          String tag, String platformTag,
                                          String primary, String secondary,
                                          int accent, int tint) {
        Entry e = new Entry();
        e.key = key; e.name = name; e.subtitle = sub; e.nativeTag = tag;
        e.accent = accent; e.tint = tint;
        Shelf s = new Shelf("dom_" + key, name, sub + " · 最新热播与口碑全集",
                accent, STYLE_STUDIO, ARCH_STUDIO, "domestic");
        s.platformTag = platformTag;
        s.primaryForm = primary; s.secondaryForm = secondary;
        s.tag = tag;
        e.shelf = s;
        return e;
    }

    static List<Entry> studios() {
        List<Entry> out = new ArrayList<>();
        if (tmdbReady()) {
            out.add(network("netflix", "Netflix", "网飞原创", "ORIGINAL", 213, 0xFFE50914, 0xFF220B0D));
            out.add(network("apple", "Apple TV+", "苹果出品", "ORIGINAL", 2552, 0xFFD8E0EE, 0xFF171B24));
            out.add(network("hbo", "HBO", "品质旗舰", "MAX", 49, 0xFF9D73FF, 0xFF1A122B));
            out.add(network("disney_plus", "Disney+", "迪士尼流媒体", "PLUS", 2739, 0xFF4788FF, 0xFF0E1B36));
            out.add(network("prime", "Prime Video", "亚马逊原创", "PRIME", 1024, 0xFF29B8ED, 0xFF0B202A));
        }
        out.add(domesticPlatform("tencent", "腾讯视频", "热剧与王牌综艺", "TENCENT", "腾讯视频", "电视剧", "综艺", 0xFF4CA3FF, 0xFF0E1D30));
        out.add(domesticPlatform("iqiyi", "爱奇艺", "口碑剧集与综艺", "IQIYI", "爱奇艺", "电视剧", "综艺", 0xFF2EE086, 0xFF0C2217));
        out.add(domesticPlatform("youku", "优酷", "古装悬疑与热综", "YOUKU", "优酷", "电视剧", "综艺", 0xFF35B4FF, 0xFF0B1C2B));
        out.add(domesticPlatform("mango", "芒果TV", "王牌综艺与热剧", "MANGO TV", "芒果TV", "综艺", "电视剧", 0xFFFF8C38, 0xFF29180B));
        out.add(domesticPlatform("bilibili", "哔哩哔哩", "国创年番与纪录片", "BILIBILI", "哔哩哔哩", "动画", "纪录片", 0xFFFF6B9E, 0xFF26111B));
        return out;
    }

    // ---------- 加载（后台线程调用） ----------
    static Page load(Shelf shelf, int page, int pageSize, boolean withLogo) {
        try {
            Page p;
            switch (shelf.kind) {
                case "douban":
                    p = doubanPage("collection", shelf.arg, "", "T",
                            page * pageSize, pageSize);
                    break;
                case "doulist":
                    p = doubanPage("doulist", shelf.arg, "", "T",
                            page * pageSize, pageSize);
                    if (page == 0) { // 已播有评分优先（照 A）
                        List<Item> rated = new ArrayList<>(), rest = new ArrayList<>();
                        for (Item it : p.items)
                            (it.doubanRating > 0 ? rated : rest).add(it);
                        rated.addAll(rest);
                        p.items = rated;
                    }
                    break;
                case "dbrecommend":
                    p = doubanPage("recommend", shelf.arg, shelf.arg2, shelf.sort,
                            page * pageSize, pageSize);
                    break;
                case "trending":
                    p = tmdbList("/trending/" + shelf.arg + "/day?page=" + (page + 1),
                            "movie".equals(shelf.arg) ? Boolean.TRUE
                                    : "tv".equals(shelf.arg) ? Boolean.FALSE : null);
                    break;
                case "discover":
                    p = tmdbDiscover(shelf.isMovie, shelf.filters, page);
                    break;
                case "company":
                    p = loadCompany(shelf, page, pageSize);
                    break;
                case "domestic":
                    p = loadDomestic(shelf, page, pageSize);
                    break;
                default:
                    return null;
            }
            if (p == null) return null;
            if (p.items.size() > pageSize)
                p.items = new ArrayList<>(p.items.subList(0, pageSize));
            if (withLogo && tmdbReady()) enrichArt(p.items, Ui.lite32() ? 4 : 8);
            else if (tmdbReady() && (shelf.style == STYLE_STILL))
                enrichArt(p.items, Ui.lite32() ? 4 : 8);
            return p;
        } catch (Throwable e) {
            return null;
        }
    }

    private static Page doubanPage(String kind, String arg, String kind2,
                                   String sort, int start, int count) throws Exception {
        JSONObject j = DoubanRatings.fetchPage(kind, arg, kind2, sort, start, count);
        Page p = new Page();
        p.hasMore = j.optBoolean("hasMore", false);
        JSONArray rows = j.optJSONArray("items");
        if (rows != null) for (int i = 0; i < rows.length(); i++) {
            JSONObject o = rows.optJSONObject(i);
            if (o == null) continue;
            Item it = new Item();
            it.doubanId = o.optString("id", "");
            it.id = "douban_" + it.doubanId;
            String t = o.optString("type", "");
            it.type = "movie".equals(t) ? "movie" : "tv";
            it.title = o.optString("title", "");
            it.year = o.optString("year", "");
            it.poster = o.optString("poster", "");
            it.doubanRating = o.optDouble("rating", 0);
            it.sub = o.optString("subtitle", "");
            it.episodes = o.optString("episodes", "");
            if (!it.title.isEmpty()) p.items.add(it);
        }
        return p;
    }

    private static String tmdbGet(String path) throws Exception {
        String sep = path.contains("?") ? "&" : "?";
        return HeroArt.httpGet(HeroArt.apiBase() + path + sep + "language=zh-CN",
                HeroArt.token());
    }

    private static final Map<Integer, String> GENRES = new HashMap<>();
    static {
        int[][] g = {{28,0},{12,1},{16,2},{35,3},{80,4},{99,5},{18,6},{10751,7},
                {14,8},{36,9},{27,10},{10402,11},{9648,12},{10749,13},{878,14},
                {10770,15},{53,16},{10752,17},{37,18},{10759,19},{10762,20},
                {10763,21},{10764,22},{10765,23},{10766,24},{10767,25},{10768,26}};
        String[] names = {"动作","冒险","动画","喜剧","犯罪","纪录","剧情","家庭",
                "奇幻","历史","恐怖","音乐","悬疑","爱情","科幻","电视电影",
                "惊悚","战争","西部","动作冒险","儿童","新闻","真人秀",
                "科幻奇幻","肥皂剧","脱口秀","战争政治"};
        for (int[] e : g) GENRES.put(e[0], names[e[1]]);
    }

    private static Item fromTmdb(JSONObject o, Boolean forcedMovie) {
        String mt = o.optString("media_type", "");
        boolean movie = forcedMovie != null ? forcedMovie : "movie".equals(mt);
        Item it = new Item();
        it.tmdbId = o.optInt("id", 0);
        it.id = "tmdb_" + (movie ? "m" : "t") + "_" + it.tmdbId;
        it.type = movie ? "movie" : "tv";
        it.title = o.optString("title", o.optString("name", ""));
        String date = o.optString("release_date", o.optString("first_air_date", ""));
        it.year = date.length() >= 4 ? date.substring(0, 4) : "";
        it.poster = HeroArt.img(o.optString("poster_path", ""), "w500");
        it.backdrop = HeroArt.img(o.optString("backdrop_path", ""), "w780");
        it.rating = o.optDouble("vote_average", 0);
        it.desc = o.optString("overview", "").trim();
        JSONArray gs = o.optJSONArray("genre_ids");
        if (gs != null) {
            List<String> names = new ArrayList<>();
            for (int i = 0; i < gs.length() && names.size() < 3; i++) {
                String n = GENRES.get(gs.optInt(i));
                if (n != null && !names.contains(n)) names.add(n);
            }
            it.genre = String.join(" / ", names);
        }
        return it;
    }

    private static Page tmdbList(String path, Boolean forcedMovie) throws Exception {
        JSONObject j = new JSONObject(tmdbGet(path));
        Page p = new Page();
        int page = j.optInt("page", 1), total = j.optInt("total_pages", 1);
        p.hasMore = page < Math.min(total, 500);
        JSONArray rows = j.optJSONArray("results");
        if (rows != null) for (int i = 0; i < rows.length(); i++) {
            JSONObject o = rows.optJSONObject(i);
            if (o == null) continue;
            String mt = o.optString("media_type", "");
            if (forcedMovie == null && !"movie".equals(mt) && !"tv".equals(mt))
                continue;
            Item it = fromTmdb(o, forcedMovie);
            if (!it.title.isEmpty()) p.items.add(it);
        }
        return p;
    }

    private static Page tmdbDiscover(boolean isMovie, Map<String, String> filters,
                                     int page) throws Exception {
        StringBuilder path = new StringBuilder(isMovie ? "/discover/movie" : "/discover/tv");
        path.append("?page=").append(page + 1);
        for (Map.Entry<String, String> e : filters.entrySet())
            path.append('&').append(e.getKey()).append('=')
                    .append(URLEncoder.encode(e.getValue(), "UTF-8"));
        return tmdbList(path.toString(), isMovie);
    }

    private static Page loadCompany(Shelf shelf, int page, int pageSize) throws Exception {
        if (!tmdbReady()) {
            if (shelf.fallbackTag.isEmpty()) return null;
            return doubanPage("recommend", shelf.fallbackTag, shelf.fallbackKind,
                    "T", page * pageSize, pageSize);
        }
        Map<String, String> f = new LinkedHashMap<>();
        f.put("with_companies", shelf.companyIds);
        f.put("sort_by", "popularity.desc");
        f.put("vote_count.gte", "20");
        Page movies = tmdbDiscover(true, f, page);
        Page tvs = shelf.includeTv ? tmdbDiscover(false, f, page) : null;
        Page p = new Page();
        Set<String> seen = new HashSet<>();
        int mi = 0, ti = 0;
        List<Item> m = movies == null ? new ArrayList<>() : movies.items;
        List<Item> t = tvs == null ? new ArrayList<>() : tvs.items;
        while (p.items.size() < pageSize && (mi < m.size() || ti < t.size())) {
            if (mi < m.size()) {
                Item it = m.get(mi++);
                if (seen.add(it.id)) p.items.add(it);
            }
            if (p.items.size() < pageSize && ti < t.size()) {
                Item it = t.get(ti++);
                if (seen.add(it.id)) p.items.add(it);
            }
        }
        p.hasMore = (movies != null && movies.hasMore)
                || (tvs != null && tvs.hasMore);
        if (p.items.isEmpty() && !shelf.fallbackTag.isEmpty())
            return doubanPage("recommend", shelf.fallbackTag, shelf.fallbackKind,
                    "T", page * pageSize, pageSize);
        return p;
    }

    private static Page loadDomestic(Shelf shelf, int page, int pageSize) throws Exception {
        int half = Math.max(8, pageSize / 2);
        int start = page * half;
        Page recent = doubanPage("recommend",
                shelf.platformTag + "," + shelf.primaryForm, "tv", "U", start, half);
        Page hot = doubanPage("recommend",
                shelf.platformTag + "," + shelf.primaryForm, "tv", "T", start, half);
        Page secondary = doubanPage("recommend",
                shelf.platformTag + "," + shelf.secondaryForm, "tv", "T",
                start, Math.max(6, half / 2));
        Page p = new Page();
        Set<String> seen = new HashSet<>();
        List<List<Item>> lists = new ArrayList<>();
        lists.add(hot.items); lists.add(recent.items); lists.add(secondary.items);
        int max = 0;
        for (List<Item> l : lists) max = Math.max(max, l.size());
        for (int i = 0; i < max && p.items.size() < pageSize; i++)
            for (List<Item> l : lists) {
                if (i >= l.size() || p.items.size() >= pageSize) continue;
                Item it = l.get(i);
                if (seen.add(it.title)) p.items.add(it);
            }
        p.hasMore = recent.hasMore || hot.hasMore || secondary.hasMore;
        return p;
    }

    // ---------- TMDB 素材补齐：无字横图 + 中文 logo（照 A enrich） ----------
    // 补图池队列有界：旧版固定池+无界队列，多货架同时补图全堆队列；
    // 满了在调用线程直接跑（背压），不丢补图也不无限堆。
    private static final ExecutorService POOL =
            new java.util.concurrent.ThreadPoolExecutor(
                    Ui.lite32() ? 2 : 6, Ui.lite32() ? 2 : 6,
                    30, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.ArrayBlockingQueue<>(
                            Ui.lite32() ? 24 : 48),
                    r -> {
                        Thread t = new Thread(r, "recommend-enrich");
                        t.setDaemon(true);
                        return t;
                    },
                    new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
    // 24：匹配缓存有界 LRU+7 天过期+存快照副本。旧版无界
    // ConcurrentHashMap 存可变 Item 本体，永不过期且后续补图
    // 字段修改串到缓存/其他货架。
    private static final int MATCH_MAX = Ui.lite32() ? 120 : 300;
    private static final long MATCH_TTL_MS = 7L * 24 * 3600 * 1000;
    private static final Map<String, Object[]> MATCH_CACHE =
            new LinkedHashMap<String, Object[]>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, Object[]> e) {
                    return size() > MATCH_MAX;
                }
            };

    private static Item copyItem(Item it) {
        Item c = new Item();
        c.id = it.id; c.doubanId = it.doubanId; c.type = it.type;
        c.title = it.title; c.year = it.year; c.poster = it.poster;
        c.backdrop = it.backdrop; c.logo = it.logo; c.genre = it.genre;
        c.sub = it.sub; c.episodes = it.episodes; c.desc = it.desc;
        c.tmdbId = it.tmdbId; c.rating = it.rating;
        c.doubanRating = it.doubanRating;
        return c;
    }

    /** 强制刷新时清 TMDB 匹配缓存，否则「刷新」仍吃旧匹配结果等于没刷。 */
    static void clearMatchCache() {
        synchronized (MATCH_CACHE) { MATCH_CACHE.clear(); }
    }

    private static void enrichArt(List<Item> items, int limit) {
        List<Future<?>> futures = new ArrayList<>();
        int n = Math.min(limit, items.size());
        for (int i = 0; i < n; i++) {
            final Item it = items.get(i);
            futures.add(POOL.submit(() -> {
                try { enrichOne(it); } catch (Throwable ignored) {}
            }));
        }
        for (Future<?> f : futures) {
            try {
                f.get(25, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable ignored) {
                f.cancel(true); // 超时取消，不让一处挂死拖住整页
            }
        }
    }

    private static void enrichOne(Item it) throws Exception {
        if (it.tmdbId <= 0) {
            String cacheKey = it.type + "|" + it.title + "|" + it.year;
            Item cached = null;
            synchronized (MATCH_CACHE) {
                Object[] entry = MATCH_CACHE.get(cacheKey);
                if (entry != null) {
                    if (System.currentTimeMillis() - (Long) entry[0]
                            < MATCH_TTL_MS) {
                        cached = copyItem((Item) entry[1]);
                    } else {
                        MATCH_CACHE.remove(cacheKey); // 过期不吃旧匹配
                    }
                }
            }
            if (cached != null) {
                it.tmdbId = cached.tmdbId;
                if (it.poster.isEmpty()) it.poster = cached.poster;
                it.backdrop = cached.backdrop;
                it.logo = cached.logo;
                if (it.genre.isEmpty()) it.genre = cached.genre;
                if (it.desc.isEmpty()) it.desc = cached.desc;
                return;
            }
            String path = (it.isMovie() ? "/search/movie" : "/search/tv")
                    + "?query=" + URLEncoder.encode(it.title, "UTF-8");
            JSONObject j = new JSONObject(tmdbGet(path));
            JSONArray rows = j.optJSONArray("results");
            JSONObject best = null;
            if (rows != null) for (int i = 0; i < rows.length(); i++) {
                JSONObject o = rows.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("title", o.optString("name", ""));
                String date = o.optString("release_date",
                        o.optString("first_air_date", ""));
                String year = date.length() >= 4 ? date.substring(0, 4) : "";
                if (name.equals(it.title)
                        && (it.year.isEmpty() || year.isEmpty()
                        || Math.abs(parseYear(year) - parseYear(it.year)) <= 1)) {
                    best = o; break;
                }
                if (best == null && name.equals(it.title)) best = o;
            }
            if (best == null) return;
            Item matched = fromTmdb(best, it.isMovie());
            it.tmdbId = matched.tmdbId;
            if (it.poster.isEmpty()) it.poster = matched.poster;
            it.backdrop = matched.backdrop;
            if (it.genre.isEmpty()) it.genre = matched.genre;
            if (it.desc.isEmpty()) it.desc = matched.desc;
            synchronized (MATCH_CACHE) {
                MATCH_CACHE.put(cacheKey, new Object[]{
                        System.currentTimeMillis(), copyItem(it)});
            }
        }
        if (it.tmdbId > 0 && it.logo.isEmpty()) {
            String mt = it.isMovie() ? "movie" : "tv";
            JSONObject j = new JSONObject(tmdbGet("/" + mt + "/" + it.tmdbId
                    + "/images?include_image_language=zh,en,null"));
            it.logo = bestLogo(j.optJSONArray("logos"));
            String clean = bestCleanBackdrop(j.optJSONArray("backdrops"));
            if (!clean.isEmpty()) it.backdrop = clean;
        }
    }

    private static int parseYear(String s) {
        try { return Integer.parseInt(s); } catch (Throwable e) { return 0; }
    }

    private static String bestLogo(JSONArray arr) {
        if (arr == null) return "";
        String best = "", bestZh = "";
        double bs = -1, bzs = -1;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String path = o.optString("file_path", "");
            if (path.isEmpty()) continue;
            double aspect = o.optDouble("aspect_ratio", 1);
            double score = o.optDouble("vote_average", 0) * 10
                    + o.optInt("width", 0) / 1000.0
                    + (aspect >= 1.2 && aspect <= 6.5 ? 15 : 0);
            if (score > bs) { bs = score; best = path; }
            if ("zh".equalsIgnoreCase(o.optString("iso_639_1", "").trim())
                    && score > bzs) { bzs = score; bestZh = path; }
        }
        return HeroArt.img(bestZh.isEmpty() ? best : bestZh, "w500");
    }

    private static String bestCleanBackdrop(JSONArray arr) {
        if (arr == null) return "";
        String best = "";
        double bs = -1;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String lang = o.optString("iso_639_1", "");
            if (!lang.isEmpty() && !"null".equals(lang)) continue;
            String path = o.optString("file_path", "");
            if (path.isEmpty()) continue;
            double score = o.optDouble("vote_average", 0) * 100
                    + o.optInt("width", 0) / 1000.0;
            if (score > bs) { bs = score; best = path; }
        }
        return HeroArt.img(best, "w780");
    }

    /** 厂牌卡背图：取该厂牌第一条有横图的（照 A preloadEntryBackdrops）。 */
    static String entryBackdrop(Entry e) {
        Page p = load(e.shelf, 0, 3, true);
        if (p == null) return "";
        for (Item it : p.items)
            if (!it.backdrop.isEmpty()) return it.backdrop;
        for (Item it : p.items)
            if (!it.poster.isEmpty()) return it.poster;
        return "";
    }
}
