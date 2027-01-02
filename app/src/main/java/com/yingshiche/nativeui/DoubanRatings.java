package com.yingshiche.nativeui;

import android.content.Context;
import android.util.Base64;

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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
* 豆瓣评分，照现版 A 整套搬：本地豆瓣引擎 DoubanLocal.search（rexxar 免签名优先，
* 失败转 frodo HMAC-SHA1 签名）+ DoubanTmdbBridge（TMDB 片名/年份检索豆瓣、
* 匹配阈值 160、年份差 >2 拒绝、缓存键 /douban/match/{movie|tv}/{id}:v1、
* 保鲜 min(用户天数,1天) 可用 max(用户天数*4,90天)、合并到评分行首位去重，
* 无 MDBList 时豆瓣后并排 TMDB 百分制评分）。原生 View 显示走 MdbRatings.buildRow
* （豆瓣简称「豆」/10 + 票数，照 A marks）。无模糊无阴影无动画。
* 与 A 差异：A 豆瓣源由追剧扩展注册，C 内置同一引擎；TMDB 未匹配时
* 用详情片名/年份走同一检索（A 只在 TMDB 页触发），缓存键改片名键。
*/
final class DoubanRatings {
private DoubanRatings() {}

private static final String REXXAR_BASE = "https://m.douban.com/rexxar/api/v2";
private static final String FRODO_BASE = "https://frodo.douban.com/api/v2";
private static final String FRODO_SIGN_KEY = "bf7dddc7c9cfe6f7";
private static final String APIKEY = "0dad551ec0f84ed02907ff5c42e8ec70";
private static final String UDID = "f489df3e8237b483ff49264beb0dd9ecd81a5e9f";
private static final String DOUBAN_UDID = "bbd65fdc5db2716268b95c70ea8e5097e3a37ce4";
private static final String CHANNEL = "Xiaomi_Market";
private static final String LOC_ID = "108288";
private static final double MATCH_THRESHOLD = 160.0;
private static final String USER_AGENT =
"Rexxar-Core/0.1.3 api-client/1 com.douban.frodo/7.127.0(355) Android/32 "
+ "udid/f489df3e8237b483ff49264beb0dd9ecd81a5e9f "
+ "douban_udid/bbd65fdc5db2716268b95c70ea8e5097e3a37ce4 model/BVL-AN00 brand/HONOR "
+ "rom/android network/wifi platform/mobile foldable/0 nd/1 product/Bvlgari vendor/HONOR "
+ "Rexxar/1.2.151 platform/mobile 1.2.151";

private static final long DAY = 24L * 60 * 60 * 1000;
// 24：内存缓存有界 LRU + 带时间戳（旧版无界且命中绕过可用期，
// 进程常驻永不过期）。值 {savedAt, body}，命中先验可用期。
private static final int MEMORY_MAX = Ui.lite32() ? 80 : 200;
private static final LinkedHashMap<String, String[]> MEMORY =
new LinkedHashMap<String, String[]>(64, 0.75f, true) {
@Override protected boolean removeEldestEntry(
Map.Entry<String, String[]> e) { return size() > MEMORY_MAX; }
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
if (age < 0 || age >= usableMs()) { MEMORY.remove(key); return null; }
return v[1];
}
}

/** 24：磁盘缓存数量封顶，写后偶尔清最旧（只清本前缀）。 */
private static void trimDisk(Context c) {
try {
File dir = new File(c.getCacheDir(), "tmdb");
File[] files = dir.listFiles((d, n) -> n.startsWith("douban_"));
int max = Ui.lite32() ? 300 : 800;
if (files == null || files.length <= max) return;
java.util.Arrays.sort(files,
java.util.Comparator.comparingLong(File::lastModified));
for (int i = 0; i < files.length - max; i++) files[i].delete();
} catch (Throwable ignored) {}
}

private static String cacheKey(int tmdbId, boolean isMovie, String title, String year) {
if (tmdbId > 0) return "/douban/match/" + (isMovie? "movie": "tv") + "/" + tmdbId + ":v1";
return "/douban/match/title/" + (isMovie? "movie": "tv") + "/"
+ cleanSearchKeyword(title == null? "": title) + ":" + (year == null? "": year) + ":v1";
}

private static long freshMs() {
long user = Math.max(1, Prefs.integer("kp_cache_tmdb_days", 7)) * DAY;
return Math.min(user, DAY);
}

private static long usableMs() {
long user = Math.max(1, Prefs.integer("kp_cache_tmdb_days", 7)) * DAY;
return Math.max(user * 4, 90 * DAY);
}

private static String sha256Hex(String s) {
try {
byte[] dig = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
StringBuilder sb = new StringBuilder();
for (byte b: dig) sb.append(String.format("%02x", b));
return sb.toString();
} catch (Throwable e) {
return String.valueOf(s.hashCode());
}
}

private static File cacheFile(Context c, String key) {
File dir = new File(c.getCacheDir(), "tmdb");
if (!dir.exists()) dir.mkdirs();
return new File(dir, "douban_" + sha256Hex(key) + ".json");
}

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
try (FileOutputStream out = new FileOutputStream(cacheFile(c, key))) {
out.write((System.currentTimeMillis() + "\n" + body).getBytes(StandardCharsets.UTF_8));
}
memoryPut(key, System.currentTimeMillis(), body);
if (++writeCount % 32 == 0) trimDisk(c);
} catch (Throwable ignored) {}
}

private static long parseLong(String s) {
try { return Long.parseLong(s);} catch (Throwable e) { return 0;}
}

/** 缓存正文 {found,id,type,title,rating,votes} -> 评分项 {source:douban,value,votes}（照 A）。 */
private static JSONObject toRatingItem(String body) {
try {
JSONObject j = new JSONObject(body);
if (!j.optBoolean("found", false)) return null;
double v = j.optDouble("rating", -1);
if (!(v > 0 && v <= 10)) return null;
JSONObject out = new JSONObject().put("source", "douban").put("value", v);
long votes = j.optLong("votes", -1);
if (votes > 0) out.put("votes", votes);
return out;
} catch (Throwable e) {
return null;
}
}

/** 首帧暖缓存（照 A cachedRatingItem）：可用期内直接给，不发请求。 */
static JSONObject cachedItem(Context c, int tmdbId, boolean isMovie, String title, String year) {
String key = cacheKey(tmdbId, isMovie, title, year);
String body = memoryGet(key);
if (body == null) {
String[] disk = readDisk(c, key);
if (disk == null) return null;
long age = System.currentTimeMillis() - parseLong(disk[0]);
if (age < 0 || age >= usableMs()) return null;
body = disk[1];
memoryPut(key, parseLong(disk[0]), body);
}
return toRatingItem(body);
}

/**
* 后台线程调（照 A resolve+ratingItem）：保鲜期内用缓存，可用期内先用旧的
* （调用方已暖显）后台换新由本方法完成并返回新值，过期/无缓存同步检索；
* 联网失败有旧用旧。检索失败不写负缓存（照 A：缺源不算未匹配）。
*/
static JSONObject loadItem(Context c, int tmdbId, boolean isMovie, String title, String year) {
if (title == null || title.trim().isEmpty()) return cachedItem(c, tmdbId, isMovie, title, year);
String key = cacheKey(tmdbId, isMovie, title, year);
String[] disk = readDisk(c, key);
if (disk!= null) {
long age = System.currentTimeMillis() - parseLong(disk[0]);
if (age >= 0 && age < freshMs()) return toRatingItem(disk[1]);
}
try {
JSONObject matched = search(title.trim(), year, isMovie);
JSONObject body = new JSONObject().put("found", matched!= null);
if (matched!= null) {
body.put("id", matched.optString("id"))
.put("type", matched.optString("type", isMovie? "movie": "tv"))
.put("title", matched.optString("title"));
JSONObject rating = matched.optJSONObject("rating");
double v = rating == null? 0: rating.optDouble("value", 0);
long count = rating == null? 0: rating.optLong("count", 0);
if (v > 0) body.put("rating", v);
if (count > 0) body.put("votes", count);
}
writeDisk(c, key, body.toString());
return toRatingItem(body.toString());
} catch (Throwable e) {
return disk!= null? toRatingItem(disk[1]): null;
}
}

/** 合并到评分数组首位去重（照 A mergeWithDouban）。 */
static JSONArray merge(JSONArray mdbRatings, JSONObject douban, double fallbackTmdbVote) {
JSONArray out = new JSONArray();
boolean hasDouban = false, hasTmdb = false;
if (douban!= null) { out.put(douban); hasDouban = true;}
if (mdbRatings!= null) for (int i = 0; i < mdbRatings.length(); i++) {
JSONObject item = mdbRatings.optJSONObject(i);
if (item == null) continue;
String src = item.optString("source");
if ("douban".equals(src) && hasDouban) continue;
if ("tmdb".equals(src)) hasTmdb = true;
out.put(item);
}
if (!hasTmdb && (mdbRatings == null || mdbRatings.length() == 0)
&& douban!= null && fallbackTmdbVote > 0) {
int pct = (int) Math.max(0, Math.min(100, Math.round(fallbackTmdbVote * 10.0)));
try { out.put(new JSONObject().put("source", "tmdb").put("value", pct));}
catch (Throwable ignored) {}
}
return out;
}

// ------------------------------------------------------------ 豆瓣本地引擎（照 A DoubanLocal.search）

private static String enc(String v) throws Exception {
return URLEncoder.encode(v, "UTF-8");
}

private static String sign(String path, String ts) throws Exception {
String message = "GET&" + enc("/api/v2" + path) + "&" + ts;
Mac mac = Mac.getInstance("HmacSHA1");
mac.init(new SecretKeySpec(FRODO_SIGN_KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
return Base64.encodeToString(mac.doFinal(message.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
}

private static String buildUrl(boolean frodo, String path, Map<String, String> query) throws Exception {
Map<String, String> params = new LinkedHashMap<>();
for (Map.Entry<String, String> e: query.entrySet())
if (e.getValue()!= null &&!e.getValue().isEmpty()) params.put(e.getKey(), e.getValue());
String base;
if (frodo) {
params.put("apikey", APIKEY);
params.put("udid", UDID);
params.put("douban_udid", DOUBAN_UDID);
params.put("channel", CHANNEL);
params.put("os_rom", "android");
params.put("rom", "android");
params.put("timezone", "Asia/Shanghai");
params.put("loc_id", LOC_ID);
String ts = String.valueOf(System.currentTimeMillis() / 1000);
params.put("_sig", sign(path, ts));
params.put("_ts", ts);
base = FRODO_BASE;
} else base = REXXAR_BASE;
StringBuilder qs = new StringBuilder();
for (Map.Entry<String, String> e: params.entrySet()) {
if (qs.length() > 0) qs.append('&');
qs.append(enc(e.getKey())).append('=').append(enc(e.getValue()));
}
return qs.length() == 0? base + path: base + path + "?" + qs;
}

private static JSONObject getJson(String url) throws Exception {
HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
conn.setConnectTimeout(15000);
conn.setReadTimeout(15000);
conn.setRequestProperty("User-Agent", USER_AGENT);
conn.setRequestProperty("Accept", "application/json");
conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
conn.setRequestProperty("Referer", "https://m.douban.com/");
int code = conn.getResponseCode();
if (code!= 200) throw new java.io.IOException("豆瓣返回 " + code);
StringBuilder sb = new StringBuilder();
try (BufferedReader br = new BufferedReader(
new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
String line;
while ((line = br.readLine())!= null) sb.append(line);
}
return new JSONObject(sb.toString());
}

/** 按通道顺序请求 rexxar -> frodo（照 A doubanJson，404 不再换通道）。 */
private static JSONObject doubanJson(String path, Map<String, String> query) throws Exception {
Exception last = null;
for (boolean frodo: new boolean[]{false, true}) {
try {
return getJson(buildUrl(frodo, path, query));
} catch (Exception e) {
last = e;
if (e.getMessage()!= null && e.getMessage().contains("404")) break;
}
}
throw last!= null? last: new java.io.IOException("豆瓣接口不可用");
}

private static String s(JSONObject o, String key) {
if (o == null ||!o.has(key) || o.isNull(key)) return "";
Object v = o.opt(key);
return v == null? "": v.toString().trim();
}

private static String normalizeType(String value) {
switch (value.trim().toLowerCase(Locale.ROOT)) {
case "movie": case "电影": return "movie";
case "tv": case "剧集": case "电视剧": case "series": return "tv";
case "show": case "综艺": return "show";
default: return "";
}
}

private static String yearOf(String value) {
java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d{4}").matcher(value == null? "": value);
return m.find()? m.group(): "";
}

static String cleanSearchKeyword(String value) {
return value.trim()
.replaceAll("[\\[【(（<《][^\\]】)）>》]*(臻彩|真采|真彩)[^\\]】)）>》]*[\\]】)）>》]", " ")
.replaceAll("(?i)\\s*(4k|1080p|720p|2160p|蓝光|超清|高清|国语|粤语|中字|双字|完结|全集|抢先版|臻彩|真采|真彩)\\s*", " ")
.replaceAll("\\s+", " ").trim();
}

private static String normalizeMatchText(String value) {
return cleanSearchKeyword(value)
.replaceAll("[\\s\\p{P}\\p{S}·，。！？：；、‘’“”《》（）()\\[\\]<>_-]+", "")
.toLowerCase(Locale.ROOT).trim();
}

private static double suggestionScore(String keyword, String title, int index) {
if (title.isEmpty()) return -1000.0 - index;
if (title.equals(keyword)) return 300.0 - index;
if (title.startsWith(keyword) || keyword.startsWith(title)) return 220.0 - index;
if (title.contains(keyword) || keyword.contains(title)) return 160.0 - index;
int prefix = 0;
while (prefix < Math.min(keyword.length(), title.length())
&& keyword.charAt(prefix) == title.charAt(prefix)) prefix++;
return prefix * 10.0 - index;
}


/** 豆瓣热榜（照 A DoubanLocal.hot）：subject_collection 条目，rexxar->frodo。 */
static org.json.JSONArray hot(String collection, int count) throws Exception {
Map<String, String> q = new LinkedHashMap<>();
q.put("playable", "0");
q.put("start", "0");
q.put("count", String.valueOf(Math.max(1, count)));
JSONObject json = doubanJson("/subject_collection/" + collection + "/items", q);
org.json.JSONArray rows = json.optJSONArray("subject_collection_items");
if (rows == null) rows = json.optJSONArray("items");
org.json.JSONArray out = new org.json.JSONArray();
if (rows == null) return out;
for (int i = 0; i < rows.length(); i++) {
JSONObject item = rows.optJSONObject(i);
if (item == null) continue;
String title = s(item, "title");
if (title.isEmpty()) continue;
String poster = "";
Object cover = item.opt("cover");
if (cover instanceof String) poster = (String) cover;
else if (cover instanceof JSONObject) {
JSONObject c = (JSONObject) cover;
poster = !s(c, "url").isEmpty() ? s(c, "url")
: !s(c, "large").isEmpty() ? s(c, "large") : s(c, "normal");
}
if (poster.isEmpty() && item.optJSONObject("pic") != null) {
JSONObject pic = item.optJSONObject("pic");
poster = !s(pic, "large").isEmpty() ? s(pic, "large") : s(pic, "normal");
}
if (poster.isEmpty()) poster = s(item, "cover_url");
double rating = 0;
JSONObject r = item.optJSONObject("rating");
if (r != null) rating = r.optDouble("value", 0);
String sub = s(item, "card_subtitle");
if (sub.isEmpty()) sub = s(item, "info");
String ep = s(item, "episodes_info");
out.put(new JSONObject().put("id", s(item, "id"))
.put("type", normalizeType(s(item, "type")))
.put("title", title).put("year", yearOf(s(item, "year")))
.put("poster", poster).put("rating", rating)
.put("subtitle", ep.isEmpty() ? sub : (sub.isEmpty() ? ep : sub + " · " + ep)));
}
return out;
}


/** 推荐页通用豆瓣拉取（照 A DoubanLocal.hot/doulist/recommend）：
 * kind=collection/doulist/recommend，返回 {items:[{id,type,title,year,poster,rating,subtitle}],hasMore}。 */
static JSONObject fetchPage(String kind, String arg, String kind2, String sort,
                            int start, int count) throws Exception {
Map<String, String> q = new LinkedHashMap<>();
String path; String arrayKey = "items";
if ("doulist".equals(kind)) {
path = "/doulist/" + arg + "/items";
} else if ("recommend".equals(kind)) {
path = "/" + ("movie".equals(kind2) ? "movie" : "tv") + "/recommend";
q.put("refresh", "0"); q.put("selected_categories", "{}");
q.put("uncollect", "false"); q.put("tags", arg);
q.put("sort", sort == null || sort.isEmpty() ? "T" : sort);
} else {
path = "/subject_collection/" + arg + "/items";
q.put("playable", "0"); arrayKey = "subject_collection_items";
}
q.put("start", String.valueOf(Math.max(0, start)));
q.put("count", String.valueOf(Math.max(1, count)));
JSONObject json = doubanJson(path, q);
JSONArray rows = json.optJSONArray(arrayKey);
if (rows == null) rows = json.optJSONArray("items");
JSONArray out = new JSONArray();
int total = json.optInt("total", 0);
if (rows != null) for (int i = 0; i < rows.length(); i++) {
JSONObject item = rows.optJSONObject(i);
if (item == null) continue;
String title = s(item, "title");
if (title.isEmpty()) continue;
String id = s(item, "target_id");
if (id.isEmpty()) id = s(item, "id");
String poster = s(item, "cover_url");
Object cover = item.opt("cover");
if (poster.isEmpty() && cover instanceof String) poster = (String) cover;
if (poster.isEmpty() && cover instanceof JSONObject) {
JSONObject c = (JSONObject) cover;
poster = !s(c, "url").isEmpty() ? s(c, "url")
: !s(c, "large").isEmpty() ? s(c, "large") : s(c, "normal");
}
if (poster.isEmpty() && item.optJSONObject("pic") != null) {
JSONObject pic = item.optJSONObject("pic");
poster = !s(pic, "large").isEmpty() ? s(pic, "large") : s(pic, "normal");
}
double rating = 0;
JSONObject r = item.optJSONObject("rating");
if (r != null) rating = r.optDouble("value", 0);
String sub = s(item, "card_subtitle");
if (sub.isEmpty()) sub = s(item, "subtitle");
if (sub.isEmpty()) sub = s(item, "info");
String ep = s(item, "episodes_info");
String type = normalizeType(s(item, "type"));
if (type.isEmpty()) {
java.util.regex.Matcher m = java.util.regex.Pattern
.compile("douban\\.com/(movie|tv|show)/")
.matcher(s(item, "uri") + s(item, "url"));
if (m.find()) type = m.group(1);
}
out.put(new JSONObject().put("id", id).put("type", type)
.put("title", title)
.put("year", !yearOf(s(item, "year")).isEmpty()
? yearOf(s(item, "year")) : yearOf(sub))
.put("poster", poster).put("rating", rating)
.put("subtitle", ep.isEmpty() ? sub
: (sub.isEmpty() ? ep : sub + " · " + ep))
.put("episodes", ep));
}
boolean hasMore = total > 0 ? start + out.length() < total
: out.length() >= count;
return new JSONObject().put("items", out).put("hasMore", hasMore)
.put("total", total);
}

/** 检索匹配（照 A search + bridge 年份差校验）：返回 matched 或 null。 */
private static JSONObject search(String wd, String year, boolean isMovie) throws Exception {
String clean = cleanSearchKeyword(wd);
if (clean.isEmpty()) return null;
Map<String, String> query = new LinkedHashMap<>();
query.put("q", clean);
query.put("loc_id", LOC_ID);
query.put("start", "0");
query.put("count", "20");
JSONObject payload = doubanJson("/search/suggestion", query);
String normKeyword = normalizeMatchText(clean);
Integer targetYear = null;
try { if (year!= null && year.length() == 4) targetYear = Integer.parseInt(year);}
catch (Throwable ignored) {}
List<JSONObject> scored = new ArrayList<>();
JSONArray cards = payload.optJSONArray("cards");
if (cards!= null) for (int index = 0; index < cards.length(); index++) {
JSONObject card = cards.optJSONObject(index);
if (card == null ||!"subject".equals(s(card, "layout"))) continue;
JSONObject target = card.optJSONObject("target");
if (target == null) continue;
String type = normalizeType(s(target, "target_type").isEmpty()
? s(card, "target_type"): s(target, "target_type"));
if (type.isEmpty()) {
java.util.regex.Matcher m = java.util.regex.Pattern
.compile("douban\\.com/(movie|tv|show)/").matcher(s(target, "uri"));
if (m.find()) type = m.group(1);
}
String id = s(target, "id");
String title = s(target, "title").replaceAll("\\s+", " ").trim();
if (id.isEmpty() || title.isEmpty()) continue;
Boolean itemIsMovie = "movie".equals(type)? Boolean.TRUE
: ("tv".equals(type) || "show".equals(type))? Boolean.FALSE: null;
if (itemIsMovie!= null && itemIsMovie!= isMovie) continue;
String itemYear = yearOf(s(target, "year"));
double score = suggestionScore(normKeyword, normalizeMatchText(title), index);
Integer y = null;
try { if (!itemYear.isEmpty()) y = Integer.parseInt(itemYear);} catch (Throwable ignored) {}
if (targetYear!= null && y!= null) {
int diff = Math.abs(targetYear - y);
if (diff == 0) score += 20; else if (diff == 1) score += 8;
}
score = Math.round(score * 10) / 10.0;
JSONObject rating = target.optJSONObject("rating");
JSONObject item = new JSONObject()
.put("id", id)
.put("type", type.isEmpty()? "tv": type)
.put("title", title)
.put("year", itemYear)
.put("score", score);
if (rating!= null) {
double v = rating.optDouble("value", 0);
long count = 0;
try { count = Long.parseLong(s(rating, "count"));} catch (Throwable ignored) {}
item.put("rating", new JSONObject()
.put("value", Double.isNaN(v)? 0: v).put("count", count));
}
scored.add(item);
}
Collections.sort(scored, Comparator.comparingDouble(
(JSONObject o) -> o.optDouble("score")).reversed());
if (scored.isEmpty()) return null;
JSONObject best = scored.get(0);
if (best.optDouble("score") < MATCH_THRESHOLD) return null;
// 年份差异超过 2 年拒绝（照 A bridge，防同名重拍误匹配）
Integer matchedY = null;
try { matchedY = Integer.parseInt(best.optString("year"));} catch (Throwable ignored) {}
if (targetYear!= null && matchedY!= null && Math.abs(targetYear - matchedY) > 2) return null;
return best;
}

/**
 * 豆瓣剧评（照 A DoubanLocal.interests + reviews）：先同检索匹配条目，
 * 再拉短评（热度序）与长评摘要。后台线程调。
 * 返回每项 {作者, 评分, 正文, 日期, 头像}，失败/未匹配返回空表不冒充。
 */
static java.util.List<String[]> reviewsByTitle(String title, String year,
        boolean isMovie) {
java.util.List<String[]> out = new ArrayList<>();
try {
JSONObject matched = search(title == null ? "" : title.trim(), year, isMovie);
if (matched == null) return out;
String id = matched.optString("id");
String type = normalizeType(matched.optString("type"));
if (id.isEmpty()) return out;
if (type.isEmpty()) type = isMovie ? "movie" : "tv";
try {
Map<String, String> q = new LinkedHashMap<>();
q.put("start", "0"); q.put("count", "20"); q.put("order_by", "hot");
JSONObject json = doubanJson("/" + type + "/" + enc(id) + "/interests", q);
JSONArray arr = json.optJSONArray("interests");
if (arr != null) for (int i = 0; i < arr.length(); i++) {
JSONObject it = arr.optJSONObject(i);
if (it == null) continue;
String comment = s(it, "comment");
if (comment.isEmpty()) continue;
JSONObject user = it.optJSONObject("user");
JSONObject rating = it.optJSONObject("rating");
double rv = rating == null ? 0 : rating.optDouble("value", 0);
out.add(new String[]{
user == null ? "豆瓣用户" : s(user, "name"),
rv > 0 ? String.valueOf(rv) : "",
comment,
s(it, "create_time"),
user == null ? "" : s(user, "avatar")});
}
} catch (Throwable ignored) {}
try {
Map<String, String> q = new LinkedHashMap<>();
q.put("start", "0"); q.put("count", "10");
JSONObject json = doubanJson("/" + type + "/" + enc(id) + "/reviews", q);
JSONArray arr = json.optJSONArray("reviews");
if (arr != null) for (int i = 0; i < arr.length(); i++) {
JSONObject it = arr.optJSONObject(i);
if (it == null) continue;
String abs = s(it, "abstract").replaceAll("<[^>]+>", "").trim();
String head = s(it, "title");
String body = head.isEmpty() ? abs : head + "\n" + abs;
if (body.trim().isEmpty()) continue;
JSONObject user = it.optJSONObject("user");
JSONObject rating = it.optJSONObject("rating");
double rv = rating == null ? 0 : rating.optDouble("value", 0);
out.add(new String[]{
(user == null ? "豆瓣用户" : s(user, "name")) + "（长评）",
rv > 0 ? String.valueOf(rv) : "",
body,
s(it, "create_time"),
user == null ? "" : s(user, "avatar")});
}
} catch (Throwable ignored) {}
} catch (Throwable ignored) {}
return out;
}
}
