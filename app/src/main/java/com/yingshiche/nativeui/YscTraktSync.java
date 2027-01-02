package com.yingshiche.nativeui;

import com.github.tvbox.osc.cache.VodCollect;
import com.github.tvbox.osc.cache.VodRecord;
import com.github.tvbox.osc.data.AppDataManager;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Trakt 双向同步：
 * 拉：待看/观看历史/播放进度落本机（trakt_watchlist / trakt_history / trakt_progress），
 *     待看同时补进本机收藏（同名不重复）。
 * 推：本机收藏 -> Trakt 待看，本机历史 -> Trakt 观看历史（按片名搜索匹配，
 *     已推过的记 trakt_pushed_keys 不重复推）。
 */
final class YscTraktSync {
    private YscTraktSync() {}

    // 与手机端同一 Trakt 应用的公开 Client ID（PKCE，无密钥）；自定义编号优先。
    private static final String DEFAULT_CLIENT_ID =
            "3OWylGMIcUjtlc-Ho8m1T4wUH3ySLcgPT3aLHsIkXn0";
    private static final String REDIRECT_URI =
            "https://ingriddaleusag-dotcom.github.io/Koreplay-site/trakt/callback/";

    private static String clientId() {
        String custom = Prefs.str("trakt_client_id", "").trim();
        return custom.isEmpty() ? DEFAULT_CLIENT_ID : custom;
    }

    /** 读令牌并迁移旧版整包 {tokens,user} 存储；无令牌返回 null。 */
    private static JSONObject tokens() {
        try {
            JSONObject o = new JSONObject(Prefs.str("trakt_tokens", "{}"));
            if (o.optString("access").trim().isEmpty()) {
                JSONObject nested = o.optJSONObject("tokens");
                if (nested == null || nested.optString("access").trim().isEmpty()
                        || nested.optString("refresh").trim().isEmpty()) return null;
                o = new JSONObject()
                        .put("access", nested.optString("access").trim())
                        .put("refresh", nested.optString("refresh").trim())
                        .put("expiresAt", nested.optLong("expiresAt"));
                Hawk.put("trakt_tokens", o.toString());
            }
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 令牌临期/过期先刷新（刷新令牌轮换，整组替换落盘）；刷新失败抛错不假报成功。 */
    private static String accessToken(boolean force) throws Exception {
        JSONObject tokens = tokens();
        if (tokens == null) throw new Exception("还没连接 Trakt");
        long expiresAt = tokens.optLong("expiresAt");
        boolean fresh = expiresAt > System.currentTimeMillis() + 10 * 60_000L;
        if (!force && fresh) return tokens.optString("access");
        String refresh = tokens.optString("refresh").trim();
        if (refresh.isEmpty()) {
            if (fresh) return tokens.optString("access");
            throw new Exception("Trakt 授权已失效，请重新连接");
        }
        Object[] res = http("POST", "/oauth/token", new JSONObject()
                .put("refresh_token", refresh)
                .put("client_id", clientId())
                .put("redirect_uri", REDIRECT_URI)
                .put("grant_type", "refresh_token"), null);
        int code = (Integer) res[0];
        if (code != 200) {
            if (code >= 400 && code <= 403) {
                throw new Exception("Trakt 授权已失效，请重新连接（" + code + "）");
            }
            if (fresh) return tokens.optString("access");
            throw new Exception("Trakt 令牌刷新失败（" + code + "），稍后再试");
        }
        JSONObject grant = new JSONObject((String) res[1]);
        String access = grant.optString("access_token").trim();
        if (access.isEmpty()) throw new Exception("Trakt 未返回新令牌，请重新连接");
        String nextRefresh = grant.optString("refresh_token").trim();
        long created = grant.optLong("created_at", System.currentTimeMillis() / 1000L);
        long expiresIn = grant.optLong("expires_in", 86_400L);
        Hawk.put("trakt_tokens", new JSONObject()
                .put("access", access)
                .put("refresh", nextRefresh.isEmpty() ? refresh : nextRefresh)
                .put("expiresAt", (created + expiresIn) * 1000L).toString());
        return access;
    }

    static String sync() throws Exception {
        String access = accessToken(false);
        int pulledWatch = pullList(access, "/sync/watchlist/shows", "trakt_watchlist_shows")
                + pullList(access, "/sync/watchlist/movies", "trakt_watchlist_movies");
        int pulledHistory = pullList(access, "/sync/history/shows?limit=100", "trakt_history_shows")
                + pullList(access, "/sync/history/movies?limit=100", "trakt_history_movies");
        pullList(access, "/sync/playback/episodes", "trakt_progress_episodes");
        pullList(access, "/sync/playback/movies", "trakt_progress_movies");
        int addedCollect = mergeWatchlistToCollect();
        int pushedWatch = pushCollect(access);
        int pushedHistory = pushHistory(access);
        Hawk.put("trakt_watchlist_count", pulledWatch);
        Hawk.put("trakt_last_sync", System.currentTimeMillis());
        return "Trakt 双向同步完成：待看 " + pulledWatch + " 部（补收藏 " + addedCollect
                + "），历史 " + pulledHistory + " 条；已推收藏 " + pushedWatch
                + "、历史 " + pushedHistory + "。";
    }

    private static int pullList(String access, String path, String hawkKey) throws Exception {
        Object[] res = http("GET", path, null, access);
        int code = (Integer) res[0];
        if (code == 401) { // 令牌被另一台刷新轮换掉：强制刷新一次再重试
            res = http("GET", path, null, accessToken(true));
            code = (Integer) res[0];
        }
        if (code != 200) {
            throw new Exception(code == 401
                    ? "Trakt 授权已失效，请重新连接"
                    : "Trakt 同步失败（" + code + "），检查网络或中转地址");
        }
        JSONArray arr = new JSONArray((String) res[1]);
        Hawk.put(hawkKey, arr.toString());
        return arr.length();
    }

    private static int mergeWatchlistToCollect() {
        int added = 0;
        try {
            Set<String> existing = new HashSet<>();
            for (VodCollect c : AppDataManager.get().getVodCollectDao().getAll()) {
                if (c.name != null) existing.add(c.name.trim());
            }
            for (String key : new String[]{"trakt_watchlist_shows", "trakt_watchlist_movies"}) {
                JSONArray arr = new JSONArray(Prefs.str(key, "[]"));
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    JSONObject media = item.optJSONObject("show");
                    if (media == null) media = item.optJSONObject("movie");
                    if (media == null) continue;
                    String title = media.optString("title").trim();
                    if (title.isEmpty() || existing.contains(title)) continue;
                    VodCollect collect = new VodCollect();
                    collect.name = title;
                    JSONObject ids = media.optJSONObject("ids");
                    collect.vodId = ids == null ? "trakt:" + title
                            : "trakt:" + ids.optInt("trakt");
                    collect.sourceKey = "trakt";
                    collect.pic = "";
                    collect.updateTime = System.currentTimeMillis();
                    AppDataManager.get().getVodCollectDao().insert(collect);
                    existing.add(title);
                    added++;
                }
            }
        } catch (Throwable ignored) {}
        return added;
    }

    private static Set<String> pushedKeys() {
        Set<String> out = new HashSet<>();
        try {
            JSONArray arr = new JSONArray(Prefs.str("trakt_pushed_keys", "[]"));
            for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i));
        } catch (Throwable ignored) {}
        return out;
    }

    private static void savePushedKeys(Set<String> keys) {
        Hawk.put("trakt_pushed_keys", new JSONArray(keys).toString());
    }

    private static int pushCollect(String access) {
        int pushed = 0;
        Set<String> done = pushedKeys();
        try {
            JSONArray shows = new JSONArray();
            JSONArray movies = new JSONArray();
            for (VodCollect c : AppDataManager.get().getVodCollectDao().getAll()) {
                if (c.name == null || c.name.trim().isEmpty()) continue;
                if ("trakt".equals(c.sourceKey)) continue;
                String key = "watch:" + c.name.trim();
                if (done.contains(key)) continue;
                JSONObject hit = search(access, c.name.trim());
                if (hit == null) continue;
                JSONObject entry = new JSONObject().put("ids", hit.getJSONObject("ids"));
                if ("show".equals(hit.optString("_type"))) shows.put(entry);
                else movies.put(entry);
                done.add(key);
                pushed++;
                if (pushed >= 50) break;
            }
            if (shows.length() + movies.length() > 0) {
                JSONObject body = new JSONObject();
                if (shows.length() > 0) body.put("shows", shows);
                if (movies.length() > 0) body.put("movies", movies);
                http("POST", "/sync/watchlist", body, access);
            }
        } catch (Throwable ignored) {}
        savePushedKeys(done);
        return pushed;
    }

    private static int pushHistory(String access) {
        int pushed = 0;
        Set<String> done = pushedKeys();
        try {
            String apiUrl = Hawk.get(HawkConfig.API_URL, "");
            List<VodRecord> records = AppDataManager.get().getVodRecordDao().getAll(apiUrl, 50);
            JSONArray shows = new JSONArray();
            JSONArray movies = new JSONArray();
            for (VodRecord r : records) {
                String title = recordTitle(r);
                if (title.isEmpty()) continue;
                String key = "history:" + title + ":" + r.updateTime;
                if (done.contains(key)) continue;
                JSONObject hit = search(access, title);
                if (hit == null) continue;
                JSONObject entry = new JSONObject().put("ids", hit.getJSONObject("ids"));
                if ("show".equals(hit.optString("_type"))) shows.put(entry);
                else movies.put(entry);
                done.add(key);
                pushed++;
                if (pushed >= 50) break;
            }
            if (shows.length() + movies.length() > 0) {
                JSONObject body = new JSONObject();
                if (shows.length() > 0) body.put("shows", shows);
                if (movies.length() > 0) body.put("movies", movies);
                http("POST", "/sync/history", body, access);
            }
        } catch (Throwable ignored) {}
        savePushedKeys(done);
        return pushed;
    }

    private static String recordTitle(VodRecord r) {
        try {
            if (r.dataJson == null || r.dataJson.isEmpty()) return "";
            JSONObject obj = new JSONObject(r.dataJson);
            String title = obj.optString("name").trim();
            if (title.isEmpty()) title = obj.optString("vodName").trim();
            if (title.isEmpty()) title = obj.optString("title").trim();
            return title;
        } catch (Throwable t) {
            return "";
        }
    }

    /** 按片名搜 Trakt，优先剧集后电影，返回带 ids 与 _type 的条目。 */
    private static JSONObject search(String access, String title) {
        for (String type : new String[]{"show", "movie"}) {
            try {
                String path = "/search/" + type + "?query="
                        + URLEncoder.encode(title, "UTF-8") + "&limit=1";
                Object[] res = http("GET", path, null, access);
                if ((Integer) res[0] != 200) continue;
                JSONArray arr = new JSONArray((String) res[1]);
                if (arr.length() == 0) continue;
                JSONObject item = arr.optJSONObject(0);
                JSONObject media = item == null ? null : item.optJSONObject(type);
                if (media == null || media.optJSONObject("ids") == null) continue;
                media.put("_type", type);
                return media;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Object[] http(String method, String path, JSONObject body, String access) {
        try {
            String proxy = Prefs.str("trakt_api_proxy", "").trim().replaceAll("/+$", "");
            String base = proxy.isEmpty() ? "https://api.trakt.tv" : proxy;
            HttpURLConnection conn = (HttpURLConnection) new URL(base + path).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("trakt-api-key", clientId());
            conn.setRequestProperty("trakt-api-version", "2");
            conn.setRequestProperty("User-Agent", "yingshiche-tv/1.7.4");
            if (access != null && !access.isEmpty())
                conn.setRequestProperty("Authorization", "Bearer " + access);
            if (body != null) {
                conn.setDoOutput(true);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = conn.getResponseCode();
            java.io.InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (in != null) {
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
            }
            conn.disconnect();
            return new Object[]{code, sb.toString()};
        } catch (Throwable t) {
            return new Object[]{0, ""};
        }
    }
}
