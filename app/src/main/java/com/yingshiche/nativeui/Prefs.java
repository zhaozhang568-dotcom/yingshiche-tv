package com.yingshiche.nativeui;

import android.os.Environment;

import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LocalConfigSources;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/** 设置存储键（照现版 A 同名键，备份/同步与 A 互认）。 */
final class Prefs {
    private Prefs() {}

    static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] dig = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : dig) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable e) {
            return String.valueOf(s.hashCode());
        }
    }

    /** 短剧手动归类作用域键，照现版 A ShortDramaRepository.scoped。 */
    static String shortDramaScoped(String key) {
        String api = Hawk.get(HawkConfig.API_URL, "");
        if (api == null || api.trim().isEmpty()) api = "__default__";
        return "short_drama_" + key + "_" + md5(api.trim());
    }

    static List<String> shortDramaManualKeys() {
        try {
            ArrayList<String> list = Hawk.get(shortDramaScoped("assignments"),
                    new ArrayList<String>());
            return list == null ? new ArrayList<>() : list;
        } catch (Throwable e) {
            return new ArrayList<>();
        }
    }

    /** 当前手动直播源条目（mobile_live_configs/current，字段照现版 A：ua/epg/logo/formatHint/variants/fromApi）。 */
    static JSONObject currentLiveEntry() {
        try {
            String cur = str("mobile_live_current", "");
            if (cur.isEmpty()) return null;
            JSONArray arr = new JSONArray(str("mobile_live_configs", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && cur.equals(o.optString("id"))) return o;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    static boolean bool(String key, boolean def) {
        try {
            Object v = Hawk.get(key, null);
            if (v instanceof Boolean) return (Boolean) v;
            if (v instanceof Number) return ((Number) v).intValue() != 0;
        } catch (Throwable ignored) {}
        return def;
    }

    static String str(String key, String def) {
        try {
            Object v = Hawk.get(key, null);
            return v == null ? def : String.valueOf(v);
        } catch (Throwable e) {
            return def;
        }
    }

    static int integer(String key, int def) {
        try {
            Object v = Hawk.get(key, null);
            if (v instanceof Number) return ((Number) v).intValue();
            if (v instanceof Boolean) return (Boolean) v ? 1 : 0;
            if (v != null) return Integer.parseInt(String.valueOf(v).trim());
        } catch (Throwable ignored) {}
        return def;
    }

    static float floating(String key, float def) {
        try {
            Object v = Hawk.get(key, null);
            if (v instanceof Number) return ((Number) v).floatValue();
            if (v != null) return Float.parseFloat(String.valueOf(v).trim());
        } catch (Throwable ignored) {}
        return def;
    }

    static long longVal(String key, long def) {
        try {
            Object v = Hawk.get(key, null);
            if (v instanceof Number) return ((Number) v).longValue();
            if (v != null) return Long.parseLong(String.valueOf(v).trim());
        } catch (Throwable ignored) {}
        return def;
    }

    // ------------------------------------------------------------ 键互认迁移（主题/弹幕）
    /** A 主题键 themeConfig(JSON: fluentTheme/homeLayout/fontScale/corner…) 与原生 native_theme(int) 双向互认；
     *  A 弹幕 danmu_stroke 是 int 宽度（默认3），原生旧版误存 bool，这里迁回 int。 */
    static final String[] FLUENT_THEMES = {"DEEP_SEA", "GRAPHITE", "INK_GREEN", "WINE"};
    static final String[] HOME_LAYOUTS = {"POSTER_WALL", "QIYIGUO_BANNER", "TENCENT_HOME", "EMBY_CINEMA"};
    static final String[] HOME_LAYOUT_NAMES = {"现行海报墙", "奇异果大横幅", "腾讯风格", "Emby影院"};
    static final String[] FONT_SCALES = {"SMALL", "NORMAL", "LARGE", "XLARGE"};
    static final String[] FONT_SCALE_NAMES = {"小", "标准", "大", "特大"};
    static final String[] CORNERS = {"SQUARE", "STANDARD", "ROUND"};
    static final String[] CORNER_NAMES = {"方正", "标准", "圆润"};

    static JSONObject themeConfig() {
        String raw = "";
        try {
            raw = str("themeConfig", "");
            if (!raw.trim().isEmpty()) return new JSONObject(raw);
        } catch (Throwable ignored) {}
        // JSON 整体坏了逐项捞回能认的键值，不整份丢
        JSONObject o = new JSONObject();
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "\"([A-Za-z0-9_]+)\"\\s*:\\s*(\"([^\"]*)\"|(-?\\d+(?:\\.\\d+)?)|(true|false))")
                    .matcher(raw == null ? "" : raw);
            while (m.find()) {
                try {
                    if (m.group(3) != null) o.put(m.group(1), m.group(3));
                    else if (m.group(4) != null)
                        o.put(m.group(1), Double.parseDouble(m.group(4)));
                    else o.put(m.group(1), Boolean.parseBoolean(m.group(5)));
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return o;
    }

    static String themeField(String field, String def) {
        String v = themeConfig().optString(field, "");
        return v.isEmpty() ? def : v;
    }

    /** 写 themeConfig 单字段（保留其余字段不互毁，缺 accent 时补 A 默认钴蓝使 A 能解码）。 */
    static void putThemeField(String field, String value) {
        try {
            JSONObject o = themeConfig();
            if (!o.has("accent")) o.put("accent", "#2F45FF");
            if (!o.has("v")) o.put("v", 2);
            o.put(field, value);
            Hawk.put("themeConfig", o.toString());
        } catch (Throwable ignored) {}
    }

    static void migrateThemeDanmakuKeys() {
        try {
            Object stroke = Hawk.get(HawkConfig.DANMU_STROKE, null);
            if (stroke instanceof Boolean) {
                Hawk.put(HawkConfig.DANMU_STROKE, (Boolean) stroke ? 3 : 0);
            }
        } catch (Throwable ignored) {}
        try {
            JSONObject o = themeConfig();
            String fluent = o.optString("fluentTheme", "");
            int idx = -1;
            for (int i = 0; i < FLUENT_THEMES.length; i++) {
                if (FLUENT_THEMES[i].equals(fluent)) idx = i;
            }
            Object nativeTheme = Hawk.get("native_theme", null);
            if (idx >= 0) {
                if (!(nativeTheme instanceof Number)
                        || ((Number) nativeTheme).intValue() != idx) {
                    Hawk.put("native_theme", idx);
                }
            } else if (nativeTheme instanceof Number) {
                int i = Math.max(0, Math.min(3, ((Number) nativeTheme).intValue()));
                putThemeField("fluentTheme", FLUENT_THEMES[i]);
            }
        } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------ 自定义站源（照 A LocalScriptSourceStore）
    static final String CUSTOM_SOURCES_KEY = "koreplay_local_script_sources";

    static File scriptDir() {
        return new File(Environment.getExternalStorageDirectory(),
                LocalConfigSources.SCRIPT_DIRECTORY);
    }

    static String aggregateApi() {
        return LocalConfigSources.SCRIPT_CATALOG_URL;
    }

    static JSONArray customSources() {
        try {
            return new JSONArray(str(CUSTOM_SOURCES_KEY, "[]"));
        } catch (Throwable e) {
            return new JSONArray();
        }
    }

    /** 保存记录并重建 sources.json 聚合目录（格式照 A rebuildAggregate）；空则删目录文件。 */
    static void saveCustomSources(JSONArray records) throws Exception {
        Hawk.put(CUSTOM_SOURCES_KEY, records.toString());
        File dir = scriptDir();
        File catalog = new File(dir, LocalConfigSources.SCRIPT_CATALOG_NAME);
        if (records.length() == 0) {
            catalog.delete();
            return;
        }
        JSONArray sites = new JSONArray();
        for (int i = 0; i < records.length(); i++) {
            JSONObject r = records.optJSONObject(i);
            if (r == null) continue;
            JSONObject site = new JSONObject();
            site.put("key", r.optString("key"));
            site.put("name", r.optString("name"));
            site.put("type", r.has("siteType") && !r.isNull("siteType")
                    ? r.optInt("siteType", 3) : 3);
            String api = r.optString("apiUrl", "");
            if (api.isEmpty()) api = clanApi(new File(r.optString("path")));
            site.put("api", api);
            putFlexible(site, "ext", r.optString("ext", ""));
            putFlexible(site, "header", r.optString("header", ""));
            site.put("searchable", 1);
            site.put("quickSearch", 1);
            site.put("changeable", 1);
            sites.put(site);
        }
        dir.mkdirs();
        FileOutputStream out = new FileOutputStream(catalog);
        out.write(new JSONObject().put("sites", sites).toString().getBytes("UTF-8"));
        out.close();
    }

    private static void putFlexible(JSONObject site, String field, String raw) throws Exception {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty()) return;
        try {
            if (v.startsWith("{")) site.put(field, new JSONObject(v));
            else if (v.startsWith("[")) site.put(field, new JSONArray(v));
            else site.put(field, v);
        } catch (Throwable e) {
            site.put(field, v);
        }
    }

    /** 照 A LocalConfig.toApi：外部存储内文件转 clan://localhost/相对路径。 */
    static String clanApi(File file) {
        try {
            String root = Environment.getExternalStorageDirectory().getCanonicalPath();
            String path = file.getCanonicalPath();
            if (path.startsWith(root + "/")) {
                return "clan://localhost/" + android.net.Uri.encode(
                        path.substring(root.length() + 1), "/");
            }
            return path;
        } catch (Throwable e) {
            return file.getAbsolutePath();
        }
    }

    /** 扫描脚本目录双向同步（照 A syncDirectory 简化版）：新增登记、目录内已删移除，HTTP 记录保留。
     *  目录不可读时不做破坏性变更。返回 {added, removed, total}，不可读返回 null。 */
    static int[] syncScriptDir() {
        File dir = scriptDir();
        migrateLegacyScriptDir(dir);
        if (android.os.Build.VERSION.SDK_INT >= 30
                && !Environment.isExternalStorageManager() && dir.exists()) {
            // Android 11+ 无所有文件权限时 listFiles 会隐藏他人文件，视为不可读
            File[] probe = dir.listFiles();
            if (probe == null) return null;
        }
        File[] listed = dir.isDirectory() ? dir.listFiles() : new File[0];
        if (listed == null) return null;
        java.util.Map<String, File> disk = new java.util.LinkedHashMap<>();
        for (File f : listed) {
            String n = f.getName().toLowerCase(java.util.Locale.ROOT);
            if (f.isFile() && !n.startsWith(".") && (n.endsWith(".py") || n.endsWith(".js"))) {
                try { disk.put(f.getCanonicalPath(), f); }
                catch (Throwable e) { disk.put(f.getAbsolutePath(), f); }
            }
        }
        JSONArray current = customSources();
        JSONArray kept = new JSONArray();
        java.util.Set<String> matched = new java.util.HashSet<>();
        int removed = 0;
        String root;
        try { root = dir.getCanonicalPath(); } catch (Throwable e) { root = dir.getAbsolutePath(); }
        for (int i = 0; i < current.length(); i++) {
            JSONObject r = current.optJSONObject(i);
            if (r == null) continue;
            String path = r.optString("path", "");
            if (path.isEmpty()) { kept.put(r); continue; }
            File f = new File(path);
            String canon;
            try { canon = f.getCanonicalPath(); } catch (Throwable e) { canon = path; }
            if (disk.containsKey(canon)) {
                matched.add(canon);
                kept.put(r);
            } else if (canon.startsWith(root + "/") || !f.isFile()) {
                removed++;
            } else {
                kept.put(r);
            }
        }
        int added = 0;
        for (java.util.Map.Entry<String, File> e : disk.entrySet()) {
            if (matched.contains(e.getKey())) continue;
            kept.put(newScriptRecord(e.getValue(), kept));
            added++;
        }
        try {
            if (added > 0 || removed > 0
                    || (kept.length() > 0
                            && !new File(dir, LocalConfigSources.SCRIPT_CATALOG_NAME).isFile())) {
                saveCustomSources(kept);
            }
        } catch (Throwable e) {
            return null;
        }
        return new int[]{added, removed, kept.length()};
    }

    /** 脚本目录由 Koreplay/peekpro_sources 改 Yingshiche/peekpro_sources：旧目录 py/js 复制过来，不丢已导入脚本。 */
    private static void migrateLegacyScriptDir(File dir) {
        try {
            File legacy = new File(Environment.getExternalStorageDirectory(),
                    "Koreplay/peekpro_sources");
            if (!legacy.isDirectory()) return;
            if (legacy.getCanonicalPath().equals(dir.getCanonicalPath())) return;
            File[] files = legacy.listFiles();
            if (files == null) return;
            dir.mkdirs();
            for (File f : files) {
                String n = f.getName().toLowerCase(java.util.Locale.ROOT);
                if (!f.isFile() || !(n.endsWith(".py") || n.endsWith(".js"))) continue;
                File target = new File(dir, f.getName());
                if (target.exists()) continue;
                FileInputStream in = new FileInputStream(f);
                FileOutputStream out = new FileOutputStream(target);
                byte[] buf = new byte[65536]; int read;
                while ((read = in.read(buf)) > 0) out.write(buf, 0, read);
                in.close(); out.close();
            }
        } catch (Throwable ignored) {}
    }

    static JSONObject newScriptRecord(File file, JSONArray existing) {
        String path = file.getAbsolutePath();
        String name = file.getName();
        String ext = name.toLowerCase(java.util.Locale.ROOT).endsWith(".py") ? "py" : "js";
        String baseId = md5(path).substring(0, 16);
        String baseKey = ext + "_" + md5(path).substring(0, 12);
        java.util.Set<String> ids = new java.util.HashSet<>();
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (int i = 0; i < existing.length(); i++) {
            JSONObject r = existing.optJSONObject(i);
            if (r != null) { ids.add(r.optString("id")); keys.add(r.optString("key")); }
        }
        String id = baseId, key = baseKey;
        int suffix = 2;
        while (ids.contains(id)) id = baseId + "_" + (suffix++);
        suffix = 2;
        while (keys.contains(key)) key = baseKey + "_" + (suffix++);
        JSONObject r = new JSONObject();
        try {
            r.put("id", id);
            r.put("name", name.contains(".") ? name.substring(0, name.lastIndexOf('.')) : name);
            r.put("key", key);
            r.put("path", path);
            r.put("type", ext);
            r.put("sourceId", md5(path));
        } catch (Throwable ignored) {}
        return r;
    }

    /** 导入一个本地 py/js 文件副本到脚本目录并登记（照 A importSources）。 */
    static boolean importScriptFile(File src) {
        try {
            String n = src.getName().toLowerCase(java.util.Locale.ROOT);
            if (!src.isFile() || !(n.endsWith(".py") || n.endsWith(".js"))) return false;
            File dir = scriptDir();
            dir.mkdirs();
            syncScriptDir();
            JSONArray records = customSources();
            String sourceId = md5(src.getCanonicalPath());
            int known = -1;
            for (int i = 0; i < records.length(); i++) {
                JSONObject r = records.optJSONObject(i);
                if (r != null && sourceId.equals(r.optString("sourceId"))) known = i;
            }
            String targetName = known >= 0
                    ? new File(records.optJSONObject(known).optString("path")).getName()
                    : uniqueName(dir, src.getName());
            File target = new File(dir, targetName);
            if (!src.getCanonicalPath().equals(target.getCanonicalPath())) {
                FileInputStream in = new FileInputStream(src);
                FileOutputStream out = new FileOutputStream(target);
                byte[] buf = new byte[65536];
                int read;
                while ((read = in.read(buf)) > 0) out.write(buf, 0, read);
                in.close();
                out.close();
            }
            if (known < 0) records.put(newScriptRecord(target, records));
            saveCustomSources(records);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    static String uniqueName(File dir, String original) {
        String clean = original.substring(original.lastIndexOf('/') + 1);
        if (clean.isEmpty()) clean = "source.js";
        String base = clean.contains(".") ? clean.substring(0, clean.lastIndexOf('.')) : clean;
        String suffix = clean.contains(".") ? clean.substring(clean.lastIndexOf('.') + 1) : "js";
        String candidate = clean;
        int i = 2;
        while (new File(dir, candidate).exists()) candidate = base + "-" + (i++) + "." + suffix;
        return candidate;
    }

    /** 接口行里确保有「自定义站源」聚合行（照 A ensureCustomSourceLine），返回聚合地址。 */
    static String ensureCustomSourceLine() {
        String url = aggregateApi();
        try {
            ArrayList<String> lines = Hawk.get(HawkConfig.API_LINE_LIST, new ArrayList<String>());
            if (lines == null) lines = new ArrayList<>();
            boolean has = false;
            for (String line : lines) {
                if (url.equals(com.github.tvbox.osc.util.HistoryHelper.getApiLineUrl(line))) {
                    has = true;
                    break;
                }
            }
            if (!has) {
                lines.add(com.github.tvbox.osc.util.HistoryHelper.buildApiLine("自定义站源", url));
                Hawk.put(HawkConfig.API_LINE_LIST, lines);
            }
        } catch (Throwable ignored) {}
        return url;
    }
}
