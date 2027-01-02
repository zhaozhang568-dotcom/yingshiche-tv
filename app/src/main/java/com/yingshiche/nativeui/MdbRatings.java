package com.yingshiche.nativeui;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.icu.text.CompactDecimalFormat;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * MDBList 多平台评分，照现版 A MdbListRatings + MdbRatingsRow(detail) 原生搬：
 * 请求 GET https://api.mdblist.com/tmdb/{movie|show}/{id}/?apikey=（键 tmdbMdbListApiKey），
 * 10 秒超时、不跟随重定向；响应校验 ids.tmdb 与 type 对得上才收；
 * 详情只显六源（imdb/trakt/tmdb/letterboxd/tomatoes/popcorn，顺序同 A scales），
 * normalized（只有 score 百分制）项详情不显，value 超量程不显；
 * 缓存照 A TmdbResponseCache 的 /mdblist/ 策略：保鲜 min(用户天数,1天)，
 * 可用 max(用户天数*4,90天)，过期先用旧的后台换新，联网失败有旧用旧；
 * 缓存键与 A 同格式（endpoint:all-v1:sha256(apikey)），旧版六源键只读兜底。
 * 显示照 A 详情行：简称/名 + 分数+后缀（tmdb 详情 /100，normalized %），
 * 下方紧凑票数「x 票」，13sp、项间距 10dp、放不下均衡折行。无模糊无阴影无动画。
 */
final class MdbRatings {
    private MdbRatings() {}

    // A scales 顺序与量程
    private static final String[][] SCALES = {
            {"imdb", "10"}, {"trakt", "100"}, {"tmdb", "100"},
            {"letterboxd", "5"}, {"tomatoes", "100"}, {"popcorn", "100"},
    };
    // A marks：source -> {名, 后缀, 简称}
    private static String[] mark(String source) {
        switch (source) {
            case "douban": return new String[]{"豆瓣", "/10", "豆"};
            case "imdb": return new String[]{"IMDb", "/10", "IMDb"};
            case "trakt": return new String[]{"Trakt", "%", "Trakt"};
            case "tmdb": return new String[]{"TMDB", "%", "TMDB"};
            case "letterboxd": return new String[]{"Letterboxd", "/5", "Letterboxd"};
            case "tomatoes": return new String[]{"烂番茄影评人", "%", "烂番茄影评人"};
            case "popcorn": return new String[]{"烂番茄观众", "%", "烂番茄观众"};
            case "metacritic": return new String[]{"Metacritic", "/100", "MC"};
            case "metacriticuser": return new String[]{"Metacritic 用户", "/10", "MCu"};
            case "rogerebert": return new String[]{"Roger Ebert", "/4", "RE"};
            case "myanimelist": return new String[]{"MyAnimeList", "/10", "MAL"};
            default: return new String[]{source, "", source};
        }
    }

    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final ConcurrentHashMap<String, Boolean> INFLIGHT = new ConcurrentHashMap<>();
    // 24：内存缓存有界 LRU + 带时间戳（旧版无界且命中绕过可用期，
    // 进程常驻永不过期）。值 {savedAt, body}，命中先验可用期。
    private static final int MEMORY_MAX = Ui.lite32() ? 80 : 200;
    private static final LinkedHashMap<String, String[]> MEMORY =
            new LinkedHashMap<String, String[]>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, String[]> e) {
                    return size() > MEMORY_MAX;
                }
            };
    private static int writeCount = 0;

    private static void memoryPut(String key, long savedAt, String body) {
        synchronized (MEMORY) {
            MEMORY.put(key, new String[]{String.valueOf(savedAt), body});
        }
    }

    private static String memoryGet(String key) {
        synchronized (MEMORY) {
            String[] v = MEMORY.get(key);
            if (v == null) return null;
            long age = System.currentTimeMillis() - parseLong(v[0]);
            if (age < 0 || age >= usableMs()) {
                MEMORY.remove(key);
                return null;
            }
            return v[1];
        }
    }

    /** 24：磁盘缓存数量封顶，写后偶尔清最旧（只清本前缀）。 */
    private static void trimDisk(Context c) {
        try {
            File dir = new File(c.getCacheDir(), "tmdb");
            File[] files = dir.listFiles((d, n) -> n.startsWith("mdb_"));
            int max = Ui.lite32() ? 300 : 800;
            if (files == null || files.length <= max) return;
            java.util.Arrays.sort(files,
                    java.util.Comparator.comparingLong(File::lastModified));
            for (int i = 0; i < files.length - max; i++) files[i].delete();
        } catch (Throwable ignored) {}
    }

    private static String path(int id, boolean isMovie) {
        return "/tmdb/" + (isMovie ? "movie" : "show") + "/" + id + "/";
    }

    /** Key 清洗：去空格/引号，误贴的 apikey=、Bearer 前缀剥掉（同 TMDB Token 处理）。 */
    static String sanitizeKey(String key) {
        if (key == null) return "";
        String k = key.trim();
        if (k.length() >= 2 && ((k.startsWith("\"") && k.endsWith("\""))
                || (k.startsWith("'") && k.endsWith("'"))))
            k = k.substring(1, k.length() - 1).trim();
        if (k.regionMatches(true, 0, "apikey=", 0, 7)) k = k.substring(7).trim();
        if (k.regionMatches(true, 0, "Bearer ", 0, 7)) k = k.substring(7).trim();
        return k;
    }

    /** 最近一次拉取失败原因（设置页保存时实测回显用），成功清空。 */
    static volatile String lastError = "";

    private static String sha256Hex(String s) {
        try {
            byte[] dig = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : dig) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable e) {
            return String.valueOf(s.hashCode());
        }
    }

    private static String allCacheKey(int id, boolean isMovie, String apiKey) {
        return "/mdblist" + path(id, isMovie) + ":all-v1:" + sha256Hex(apiKey);
    }

    private static String legacyCacheKey(int id, boolean isMovie, String apiKey) {
        return "/mdblist" + path(id, isMovie) + ":" + sha256Hex(apiKey);
    }

    private static long freshMs() {
        long user = Math.max(1, Prefs.integer("kp_cache_tmdb_days", 7)) * DAY;
        return Math.min(user, DAY);
    }

    private static long usableMs() {
        long user = Math.max(1, Prefs.integer("kp_cache_tmdb_days", 7)) * DAY;
        return Math.max(user * 4, 90 * DAY);
    }

    private static File cacheFile(Context c, String key) {
        File dir = new File(c.getCacheDir(), "tmdb");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "mdb_" + sha256Hex(key) + ".json");
    }

    /** 磁盘缓存格式：首行 savedAt 毫秒，余下正文。返回 {savedAt, body} 或 null。 */
    private static String[] readDisk(Context c, String key) {
        try {
            File f = cacheFile(c, key);
            if (!f.isFile()) return null;
            byte[] buf = new byte[(int) Math.min(f.length(), 2 * 1024 * 1024)];
            try (FileInputStream in = new FileInputStream(f)) {
                int off = 0, n;
                while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            }
            String text = new String(buf, StandardCharsets.UTF_8);
            int nl = text.indexOf('\n');
            if (nl <= 0) return null;
            return new String[]{text.substring(0, nl).trim(), text.substring(nl + 1)};
        } catch (Throwable e) {
            return null;
        }
    }

    private static void writeDisk(Context c, String key, String body) {
        try {
            File f = cacheFile(c, key);
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write((System.currentTimeMillis() + "\n" + body).getBytes(StandardCharsets.UTF_8));
            }
            memoryPut(key, System.currentTimeMillis(), body);
            if (++writeCount % 32 == 0) trimDisk(c);
        } catch (Throwable ignored) {}
    }

    /** 首帧暖缓存（照 A cachedAll）：可用期内直接给，不发请求。主线程可调（只读小文件）。 */
    static JSONArray cachedDetail(Context c, int tmdbId, boolean isMovie, String apiKey) {
        String clean = sanitizeKey(apiKey);
        if (clean.isEmpty() || tmdbId <= 0) return null;
        String key = allCacheKey(tmdbId, isMovie, clean);
        String body = memoryGet(key);
        if (body == null) {
            String[] disk = readDisk(c, key);
            if (disk == null) return null;
            long age = System.currentTimeMillis() - parseLong(disk[0]);
            if (age < 0 || age >= usableMs()) return null;
            body = disk[1];
            memoryPut(key, parseLong(disk[0]), body);
        }
        try {
            JSONArray all = new JSONArray(body);
            JSONArray detail = toDetail(all);
            return detail.length() > 0 ? detail : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 后台线程调（照 A load）：全量拉取/缓存后筛详情六源；
     * 全量为空时读旧版六源缓存兜底。失败返回空数组，不抛。
     */
    static JSONArray loadDetail(Context c, int tmdbId, boolean isMovie, String apiKey) {
        String key = sanitizeKey(apiKey);
        if (key.isEmpty() || tmdbId <= 0) return new JSONArray();
        JSONArray all = loadAll(c, tmdbId, isMovie, key);
        if (all.length() == 0) {
            String[] disk = readDisk(c, legacyCacheKey(tmdbId, isMovie, key));
            if (disk != null) {
                try { return new JSONArray(disk[1]); } catch (Throwable ignored) {}
            }
            return new JSONArray();
        }
        return toDetail(all);
    }

    private static JSONArray toDetail(JSONArray all) {
        JSONArray result = new JSONArray();
        for (String[] scale : SCALES) {
            double max = Double.parseDouble(scale[1]);
            for (int i = 0; i < all.length(); i++) {
                JSONObject item = all.optJSONObject(i);
                if (item == null || !scale[0].equals(item.optString("source"))) continue;
                double value = item.optDouble("value", Double.NaN);
                if (!item.optBoolean("normalized") && value >= 0 && value <= max) result.put(item);
                break;
            }
        }
        return result;
    }

    private static JSONArray loadAll(Context c, int tmdbId, boolean isMovie, String apiKey) {
        String cacheKey = allCacheKey(tmdbId, isMovie, apiKey);
        String[] disk = readDisk(c, cacheKey);
        if (disk != null) {
            long age = System.currentTimeMillis() - parseLong(disk[0]);
            if (age >= 0 && age < freshMs()) return parseArray(disk[1]);
            if (age >= 0 && age < usableMs()) {
                revalidate(c, tmdbId, isMovie, apiKey, cacheKey);
                return parseArray(disk[1]);
            }
        }
        try {
            String body = fetchAndNormalize(tmdbId, isMovie, apiKey);
            writeDisk(c, cacheKey, body);
            return parseArray(body);
        } catch (Throwable e) {
            if (lastError.isEmpty()) lastError = e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage());
            // 联网失败有旧用旧（照 A）
            return disk != null ? parseArray(disk[1]) : new JSONArray();
        }
    }

    private static void revalidate(Context c, int tmdbId, boolean isMovie, String apiKey, String cacheKey) {
        if (INFLIGHT.putIfAbsent(cacheKey, Boolean.TRUE) != null) return;
        Context app = c.getApplicationContext();
        new Thread(() -> {
            try {
                writeDisk(app, cacheKey, fetchAndNormalize(tmdbId, isMovie, apiKey));
            } catch (Throwable ignored) {
            } finally {
                INFLIGHT.remove(cacheKey);
            }
        }, "mdb-revalidate").start();
    }

    /** 请求 + 校验 + 归一化（照 A loadAll 的 fetch 闭包），返回 items JSON 正文。 */
    private static String fetchAndNormalize(int tmdbId, boolean isMovie, String apiKey) throws Exception {
        String type = isMovie ? "movie" : "show";
        String url = "https://api.mdblist.com" + path(tmdbId, isMovie)
                + "?apikey=" + java.net.URLEncoder.encode(apiKey, "UTF-8");
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(10000);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 11; TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36");
        int code = conn.getResponseCode();
        if (code != 200) { lastError = "HTTP " + code; throw new java.io.IOException("MDBList HTTP " + code); }
        StringBuilder sb = new StringBuilder();
        try (java.io.BufferedReader br = new java.io.BufferedReader(
                new java.io.InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        JSONObject data = new JSONObject(sb.toString());
        JSONObject ids = data.optJSONObject("ids");
        if (ids == null || ids.optInt("tmdb", -1) != tmdbId || !type.equals(data.optString("type")))
            throw new java.io.IOException("MDBList 条目校验未过");
        JSONArray ratings = data.getJSONArray("ratings");
        JSONArray items = new JSONArray();
        for (int i = 0; i < ratings.length(); i++) {
            JSONObject item = ratings.optJSONObject(i);
            if (item == null) continue;
            Object srcObj = item.opt("source");
            String source = srcObj instanceof String ? ((String) srcObj).trim() : "";
            if (source.isEmpty()) continue;
            double value = item.optDouble("value", Double.NaN);
            boolean hasValue = Double.isFinite(value) && value >= 0;
            double score = hasValue ? value : item.optDouble("score", Double.NaN);
            if (!hasValue && !(score >= 0 && score <= 100)) continue;
            long votes = item.optLong("votes", -1);
            JSONObject out = new JSONObject().put("source", source).put("value", score);
            if (!hasValue) out.put("normalized", true);
            if (votes >= 0) out.put("votes", votes);
            items.put(out);
        }
        if (items.length() == 0) { lastError = "无评分数据"; throw new java.io.IOException("MDBList 无评分"); }
        lastError = "";
        return items.toString();
    }

    private static JSONArray parseArray(String body) {
        try { return new JSONArray(body); } catch (Throwable e) { return new JSONArray(); }
    }

    private static long parseLong(String s) {
        try { return Long.parseLong(s); } catch (Throwable e) { return 0; }
    }

    // ------------------------------------------------------------ 原生评分行

    /**
     * 详情评分行（照 A MdbRatingsRow detail=true, showVotes=true, showDenominators=true）：
     * 每项「简称 分数+后缀」13sp 中等字重，下方 10sp 票数；单行放不下均衡折两行。
     * 非聚焦纯展示，不抢焦点。items 为空返回 GONE 空容器。
     */
    static View buildRow(Context c, JSONArray items) {
        LinearLayout root = new LinearLayout(c);
        root.setOrientation(LinearLayout.VERTICAL);
        if (items == null || items.length() == 0) {
            root.setVisibility(View.GONE);
            return root;
        }
        CompactDecimalFormat fmt = CompactDecimalFormat.getInstance(Locale.US, CompactDecimalFormat.CompactStyle.SHORT);
        fmt.setMaximumFractionDigits(1);
        List<LinearLayout> cells = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String source = item.optString("source");
            String[] m = mark(source);
            String suffix = item.optBoolean("normalized") ? "%"
                    : "tmdb".equals(source) ? "/100" : m[1];
            double v = item.optDouble("value");
            String num = v == Math.rint(v) ? String.valueOf((long) v)
                    : String.format(Locale.ROOT, "%s", new java.math.BigDecimal(String.valueOf(v)).stripTrailingZeros().toPlainString());
            String text = num + suffix;
            LinearLayout cell = new LinearLayout(c);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER_HORIZONTAL);
            LinearLayout top = new LinearLayout(c);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            View mark = RatingMarks.mark(c, source, 15);
            if (mark != null) top.addView(mark);
            else {
                TextView name = Ui.text(c, m[2], 11.5f, Ui.MUTED);
                name.setTypeface(Typeface.DEFAULT_BOLD);
                name.setSingleLine(true);
                top.addView(name);
            }
            TextView score = Ui.text(c, text, 13, Color.WHITE);
            score.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            score.setSingleLine(true);
            LinearLayout.LayoutParams scoreLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            scoreLp.leftMargin = Ui.dp(c, 3);
            top.addView(score, scoreLp);
            cell.addView(top);
            long votes = item.optLong("votes", -1);
            if (votes >= 0) {
                TextView voteTv = Ui.text(c, fmt.format(votes) + " 票", 10, Ui.MUTED);
                voteTv.setSingleLine(true);
                cell.addView(voteTv);
            }
            cell.setContentDescription(m[0] + " " + text + (votes >= 0 ? "，" + votes + " 票" : ""));
            cells.add(cell);
        }
        if (cells.isEmpty()) {
            root.setVisibility(View.GONE);
            return root;
        }
        // 宽度已知后按实测折行（照 A partitionRatingLines 均衡两行），只排一次不动画
        root.post(() -> layoutCells(c, root, cells));
        // post 前先单行挂上，避免首帧空白跳动；宽度不够时 post 再折
        LinearLayout first = newRow(c);
        for (int i = 0; i < cells.size(); i++) {
            LinearLayout.LayoutParams lp = cellLp(c, i > 0);
            first.addView(cells.get(i), lp);
        }
        root.addView(first);
        return root;
    }

    private static LinearLayout newRow(Context c) {
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private static LinearLayout.LayoutParams cellLp(Context c, boolean gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (gap) lp.leftMargin = Ui.dp(c, 10);
        return lp;
    }

    private static void layoutCells(Context c, LinearLayout root, List<LinearLayout> cells) {
        int available = root.getWidth();
        if (available <= 0) return;
        int gap = Ui.dp(c, 10);
        int[] widths = new int[cells.size()];
        int total = 0;
        for (int i = 0; i < cells.size(); i++) {
            cells.get(i).measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            widths[i] = cells.get(i).getMeasuredWidth();
            total += widths[i] + (i > 0 ? gap : 0);
        }
        if (total <= available) return; // 单行已放下
        // 均衡两行：找让两行宽度差最小的切分（照 A）
        int bestSplit = -1, bestDiff = Integer.MAX_VALUE;
        for (int split = 1; split < cells.size(); split++) {
            int first = 0, second = 0;
            for (int i = 0; i < split; i++) first += widths[i] + (i > 0 ? gap : 0);
            for (int i = split; i < cells.size(); i++) second += widths[i] + (i > split ? gap : 0);
            if (first <= available && second <= available && Math.abs(first - second) < bestDiff) {
                bestDiff = Math.abs(first - second);
                bestSplit = split;
            }
        }
        if (bestSplit < 0) {
            // 两行也放不下：贪心折行
            root.removeAllViews();
            LinearLayout row = newRow(c);
            int used = 0;
            for (int i = 0; i < cells.size(); i++) {
                int need = widths[i] + (used > 0 ? gap : 0);
                if (used > 0 && used + need > available) {
                    root.addView(row);
                    row = newRow(c);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rlp.topMargin = Ui.dp(c, 6);
                    row.setLayoutParams(rlp);
                    used = 0;
                    need = widths[i];
                }
                row.addView(cells.get(i), cellLp(c, used > 0));
                used += need;
            }
            root.addView(row);
            return;
        }
        root.removeAllViews();
        LinearLayout row1 = newRow(c), row2 = newRow(c);
        for (int i = 0; i < cells.size(); i++) {
            if (i < bestSplit) row1.addView(cells.get(i), cellLp(c, i > 0));
            else row2.addView(cells.get(i), cellLp(c, i > bestSplit));
        }
        root.addView(row1);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.topMargin = Ui.dp(c, 6);
        root.addView(row2, lp2);
    }
}
