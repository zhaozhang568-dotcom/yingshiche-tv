package com.yingshiche.nativeui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 集号归一化（照原版 A EpisodeNumber/EpisodeRules 移植）：
 * 先用户自定义规则（episode_number_rules，与 A 同键同格式），再预制 8 条，
 * 都没命中才清洗兜底（摘括号/分辨率/体积/编码/年份后取开头编号或末个数字）。
 * TMDB 对齐、智能片段、选集标签统一从这里取，设置页规则真参与匹配。
 * 解析不出返回 -1。
 */
final class EpisodeNumbers {

    private static final class Rule {
        final String pattern;
        final int group;
        final boolean ignoreCase;

        Rule(String pattern, int group, boolean ignoreCase) {
            this.pattern = pattern;
            this.group = group;
            this.ignoreCase = ignoreCase;
        }
    }

    /** 预制规则与设置页展示逐字一致，按顺序匹配。 */
    private static final Rule[] PRESETS = {
            new Rule("(?<!\\d)0*(\\d{1,4})\\s*[-~至到]\\s*0*\\d{1,4}(?!\\d)", 1, true),
            new Rule("(?<![A-Za-z])S\\d{1,3}[\\s._-]*E(\\d{1,4})(?![0-9])", 1, true),
            new Rule("(?<![A-Za-z])(?:EP|EPS|Episode)[\\s._-]?(\\d{1,4})(?![0-9])", 1, true),
            new Rule("第\\s*([零一二三四五六七八九十百千两]{1,6})\\s*[集话話期回]", 1, true),
            new Rule("第\\s*(\\d{1,4})\\s*[集话話期回]", 1, true),
            new Rule("(\\d{1,4})\\s*[集话話期回]", 1, true),
            new Rule("(?<![A-Za-z])E(\\d{1,4})(?![0-9])", 1, true),
            new Rule("^\\s*0*(\\d{1,4})(?![\\d.]*\\s*[GMKT]i?B)(?:\\s|[._\\-~]|$)", 1, true),
    };

    private static final Pattern[] NOISE = {
            Pattern.compile("\\d{3,4}\\s*[pPiI](?![0-9A-Za-z])"),
            Pattern.compile("\\d{1,2}\\s*[Kk](?![0-9A-Za-z])"),
            Pattern.compile("[HhXx]\\.?\\s*26[45]"),
            Pattern.compile("\\b(?:HEVC|AVC|AV1|HDR10|HDR|SDR|WEB-?DL|BluRay|REMUX)\\b",
                    Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\d+(?:\\.\\d+)?\\s*[GMKT]i?B", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\d+(?:\\.\\d+)?\\s*[MK]bps", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\d{1,3}\\s*(?:fps|帧)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\d{1,2}\\s*(?:bit|比特)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("第\\s*\\d{1,3}\\s*季"),
            Pattern.compile("\\bS\\d{1,3}\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\d{1,2}\\s*[xX×]\\s*\\d{1,2}"),
            Pattern.compile("\\b(?:19|20)\\d{2}\\b"),
    };
    private static final Pattern BRACKETED =
            Pattern.compile("\\[[^\\]]*]|【[^】]*】|\\([^)]*\\)|（[^）]*）");
    private static final Pattern BRACKETED_NUMBER =
            Pattern.compile("^(?:【\\s*(\\d{1,4})\\s*】|\\[\\s*(\\d{1,4})\\s*])\\s*");
    private static final Pattern LEADING =
            Pattern.compile("^\\s*0*(\\d{1,4})(?:\\s|[._\\-~]|$)");
    private static final Pattern DIGITS =
            Pattern.compile("(?<![\\d.])(\\d{1,4})(?![\\d.])");

    /** 编译缓存：选集卡绑格热路径不重复编译；写坏的规则缓存 null 不拖累其它。
     * 44：封顶 128，自定义规则反复改也不无界长。 */
    private static final Map<String, Pattern> COMPILED =
            new java.util.LinkedHashMap<String, Pattern>(32, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        Map.Entry<String, Pattern> e) {
                    return size() > 128;
                }
            };
    /** 44：预制规则类加载时预编译，热路径不查表拼 key。 */
    private static final Pattern[] PRESET_PATTERNS = new Pattern[PRESETS.length];
    static {
        for (int i = 0; i < PRESETS.length; i++) {
            try {
                PRESET_PATTERNS[i] = Pattern.compile(PRESETS[i].pattern,
                        PRESETS[i].ignoreCase ? Pattern.CASE_INSENSITIVE : 0);
            } catch (Throwable ignored) { PRESET_PATTERNS[i] = null; }
        }
    }
    private static final Pattern SPACES = Pattern.compile("\\s+");
    /** 自定义规则快照：存储串变了才重读，绑格不反复读 Hawk/解析 JSON。
     * 44：有序表（自定义+预制）整体缓存不可变快照，存储串不变
     * 直接返回同一份，不再每次新建列表复制。 */
    private static String customRaw = null;
    private static List<Rule> orderedRules = null;

    private EpisodeNumbers() {}

    static int parse(String name) {
        String raw = name == null ? "" : name.trim();
        if (raw.isEmpty()) return -1;
        int byRule = byRules(raw);
        if (byRule > 0) return byRule;
        Matcher bracketed = BRACKETED_NUMBER.matcher(raw);
        if (bracketed.find()) {
            String g = bracketed.group(1) != null
                    ? bracketed.group(1) : bracketed.group(2);
            int n = parseInt(g);
            if (plausible(n)) return n;
        }
        String cleaned = clean(raw);
        if (cleaned.isEmpty()) return -1;
        byRule = byRules(cleaned);
        if (byRule > 0) return byRule;
        return pick(cleaned);
    }

    private static List<Rule> ordered() {
        String raw = Prefs.str("episode_number_rules", "");
        synchronized (EpisodeNumbers.class) {
            if (!raw.equals(customRaw) || orderedRules == null) {
                customRaw = raw;
                List<Rule> out = new ArrayList<>(loadCustom(raw));
                for (Rule preset : PRESETS) out.add(preset);
                orderedRules = java.util.Collections.unmodifiableList(out);
            }
            return orderedRules;
        }
    }

    private static List<Rule> loadCustom(String raw) {
        List<Rule> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject item = array.optJSONObject(i);
                if (item == null) continue;
                String pattern = item.optString("pattern").trim();
                if (pattern.isEmpty()) continue;
                out.add(new Rule(pattern,
                        Math.max(0, item.optInt("group", 1)),
                        item.optBoolean("ignoreCase", true)));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static int byRules(String text) {
        for (Rule rule : ordered()) {
            int n = applyRule(rule, text);
            if (n > 0) return n;
        }
        return -1;
    }

    private static int applyRule(Rule rule, String text) {
        Pattern pattern = null;
        for (int i = 0; i < PRESETS.length; i++) {
            if (rule == PRESETS[i]) { pattern = PRESET_PATTERNS[i]; break; }
        }
        if (pattern == null && !isPreset(rule)) pattern = compiled(rule);
        if (pattern == null) return -1;
        Matcher m = pattern.matcher(text);
        if (!m.find()) return -1;
        if (rule.group > m.groupCount()) return -1;
        String value = m.group(rule.group);
        if (value == null) return -1;
        int number = containsChineseNumeral(value)
                ? chineseNumber(value) : parseInt(value);
        return plausible(number) ? number : -1;
    }

    private static boolean isPreset(Rule rule) {
        for (Rule preset : PRESETS) if (rule == preset) return true;
        return false;
    }

    private static Pattern compiled(Rule rule) {
        String key = rule.ignoreCase + "|" + rule.pattern;
        synchronized (COMPILED) {
            if (COMPILED.containsKey(key)) return COMPILED.get(key);
            Pattern compiled;
            try {
                compiled = Pattern.compile(rule.pattern,
                        rule.ignoreCase ? Pattern.CASE_INSENSITIVE : 0);
            } catch (Throwable e) {
                compiled = null;
            }
            COMPILED.put(key, compiled);
            return compiled;
        }
    }

    private static String clean(String raw) {
        String text = BRACKETED.matcher(raw).replaceAll(" ");
        for (Pattern noise : NOISE) text = noise.matcher(text).replaceAll(" ");
        return SPACES.matcher(text).replaceAll(" ").trim();
    }

    private static int pick(String text) {
        Matcher leading = LEADING.matcher(text);
        if (leading.find()) {
            int n = parseInt(leading.group(1));
            if (plausible(n)) return n;
        }
        int last = -1;
        Matcher digits = DIGITS.matcher(text);
        while (digits.find()) {
            int n = parseInt(digits.group(1));
            if (plausible(n)) last = n;
        }
        return last;
    }

    /** 集号上限 2000（2026 这类是年份）。720/1080 是真集号（长剧/综艺
     *  第720集、第1080集）不许当分辨率排除：带 p 的 720p/1080p 已在
     *  NOISE 清洗里摘掉，裸数字到这里就是集号。其余分辨率档保留排除。 */
    static boolean plausible(int number) {
        return number >= 1 && number <= 2000
                && number != 360 && number != 480 && number != 576
                && number != 1440 && number != 2160 && number != 4320;
    }

    private static int parseInt(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Throwable e) {
            return -1;
        }
    }

    private static boolean containsChineseNumeral(String value) {
        for (int i = 0; i < value.length(); i++) {
            if ("一二两三四五六七八九十百千".indexOf(value.charAt(i)) >= 0)
                return true;
        }
        return false;
    }

    private static int chineseDigit(char c) {
        switch (c) {
            case '一': return 1;
            case '二': case '两': return 2;
            case '三': return 3;
            case '四': return 4;
            case '五': return 5;
            case '六': return 6;
            case '七': return 7;
            case '八': return 8;
            case '九': return 9;
            default: return -1;
        }
    }

    private static int chineseNumber(String text) {
        if ("十".equals(text)) return 10;
        int total = 0, temp = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '百') {
                total += (temp == 0 ? 1 : temp) * 100;
                temp = 0;
            } else if (c == '千') {
                total += (temp == 0 ? 1 : temp) * 1000;
                temp = 0;
            } else if (c == '十') {
                total += (temp == 0 ? 1 : temp) * 10;
                temp = 0;
            } else {
                int d = chineseDigit(c);
                if (d >= 0) temp = d;
            }
        }
        return total + temp;
    }
}
