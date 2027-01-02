package com.yingshiche.nativeui;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import com.github.tvbox.osc.util.EpgUtil;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.OkGoHelper;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.StringReader;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

/**
 * 节目单：照原版 A 的 LiveEpg.kt 原样搬（2026-12-27 Koh 下令试原版链）。
 * 以下为演进记录，后文修订覆盖前文；当前行为以文末审计批 1-5 为准。
 *
 * 原版链，不要再自创优化：
 * - 地址优先级 address()：配置 epg（手动条目/自填，trim 后长度≥5）
 *   → 订阅 x-tvg-url（Hawk EPG_URL，整串不拆逗号）→ 默认 diyp。
 * - 源队列只有两个：选中源 → 默认 diyp；选中就是默认时只试默认。
 *   没有频道 epg、没有兜底 XMLTV、没有死源名单、没有总预算、
 *   没有多路竞速、没有第二轮。订阅双地址整串请求失败后直接落默认，
 *   这正是原版能较快出单的原因：死源不被拆成两个串行烧时间。
 * - 一天取条数最多的那份，≥3 条就不再问下一个源；模板源逐候选名试，
 *   非模板源只试第一个查询名（tagName）。
 * - 请求走 OkGoHelper 默认客户端（接口代理规则/自定义 DNS/SSL 兼容，
 *   连接/读取/写入各 20 秒），不带 UA、不改超时；非 200 当空。
 * - buildUrl 照原版：模板替换；路径以 .xml 结尾原样请求；
 *   其余（包括 /xml 结尾）拼 ?ch=频道名&date=日期。
 * - 会话内同 URL 只下载/解析一次，XMLTV 七天共用一份按天切片；
 *   今天先发布，过去 6 天后台补齐，完整结果按「台名+月日」进程内缓存。
 * - XML 匹配照原版：只用 tagName 归一化后与 channel id/display-name
 *   精确比对，不带 tvg 名、不剥 HD/4K 后缀。
 *
 * 与原版仅有的两处外围差异（不改变拉取链）：
 * - C 设置里自填的 native_user_epg_url 对应原版手动条目的 epg，
 *   作为 configEpg 传入 address()，自填优先于接口 lives 的 epg；
 * - Token 取消时顺带取消在途 Call（原版只在请求间查取消），
 *   以及空单时显示的调试轨迹（只记录，不参与判定）。
 *
 * 2026-12-27 真机实证：原版链原样搬到 C 后，深圳卫视选中源
 * epg.aptv.app 1097ms 0 条、默认 epg.51zmt.top 185ms 0 条，
 * 节目单仍空。代码层核对：LiveEpgNative 与 A 的 LiveEpg.kt
 * 逐项一致，OkGoHelper 客户端构建、OkProxySelector、ProxyRule、
 * epg_data.json、明文流量配置两版也一致——差异不在代码，
 * 在 C 这份安装的客户端状态（接口代理规则/hosts/DoH 选择与
 * A 那份安装不同，默认源请求被这层状态带偏，本地同地址
 * 浙江 32 条/江苏 30 条）。所以原版链照走、能出就停；
 * 原版链全 0 时才依次补两条救回路，顺序固定、不并行：
 * ① 默认源绕开代理/hosts/DoH 用系统 DNS 直连重试；
 * ② 慢版真机救回过的七天 XMLTV 兜底（plsy1/epg，
 * 浙江 id32/江苏 id34/深圳 id39，164 台有数据），
 * 走 fetchLiveText 多路下载+镜像，整份只下一次、进程内
 * 缓存 30 分钟，七天切片。轨迹带 HTTP 码/正文字数/异常类，
 * 下一张真机照片能直接定位默认源是被拒、回空还是解析空。
 *
 * 2026-12-27 15:30 真机浙江卫视：选中 aptv 403/4909 字、
 * 默认与默认直连都是 204/0 字，兜底行被裁出画面。204 是
 * 默认源服务器按电视出口 IP 回空，不是请求写错：Koh 手机
 * 开 VPN 换出口就能出。代理规则只来自点播接口配置的 proxy
 * 数组（ApiConfig.loadProxyRules），C 这份没加载到就是直连；
 * 原版那份能出是其安装状态里有代理/订阅 EPG。修法不靠 VPN：
 * 兜底预算 15 秒→30 秒给 gh-proxy 镜像留时间（15 秒时五路
 * 竞速烧完镜像只剩约 2 秒），raw 全失败再试 jsdelivr 镜像；
 * 轨迹压短、结果行标代理规则条数，空单字号调小防裁。
 *
 * 2026-12-27 15:38 真机浙江卫视（截图轨迹）：选中 aptv
 * 2150ms 403/4909 字、默认与默认直连 204/0 字、兜底
 * raw.githubusercontent.com 19881ms SocketException、
 * 代理规则 0 条。串行兜底的毛病实锤：raw 五路 DNS 竞速
 * 全死才轮 gh-proxy 镜像，jsdelivr 又串行再烧一轮，
 * 近 20 秒全败。改多主机并行竞速：国内分发的
 * 112114 pp.xml / fanmingming e.xml 先发（无 VPN 直达），
 * gh-proxy 镜像、jsdelivr、raw 随后补发，先拿到含本台
 * 节目的整份 XML 者胜并取消其余，总封顶 15 秒。
 *
 * 2026-12-27 节目单审计批 1-5 修订（在上述链上加约束，
 * 不改源顺序的骨架）：
 * 1) 兜底胜出验请求日条数与近七天覆盖天数：覆盖≥6 天
 *    立即胜；只有一天（如 112114）先作暂定、留 5 秒窗口
 *    等多天源，窗口内无多天源才用它，且只进 3 分钟短
 *    缓存，补过去六天时再竞速一次只要多天源补拉，
 *    不锁死回看。
 * 2) 今天为空也先发布空单+轨迹（LiveActivity），
 *    过去六天后台补齐后再发布一次。
 * 3) 结果缓存键带源队列签名（换源不串旧单）；七天都
 *    ≥3 条才长缓存，部分覆盖只短缓存允许后续补拉。
 * 4) 源队列 = 自填 → 配置 epg → 订阅 x-tvg-url（逗号
 *    拆开逐个进队列）→ 默认；自填不再遮蔽订阅。
 *    设置页回填只回填自填值，不把订阅地址固化成自填。
 * 5) 主链总预算封顶（今天 14 秒/过去每天 8 秒，单请求
 *    callTimeout 今天 9 秒/过去 6 秒），超时进下一路，
 *    预算耗尽直接进兜底，不再串行挂几分钟。
 *
 * 2026-12-27 16:11 真机江苏卫视（手机无 VPN）：订阅 aptv
 * 两路 403、默认与默认直连 204/0 字、兜底 15004ms 全败
 * （112114/fanmingming 均 SocketTimeoutException），代理
 * 规则 0 条；Koh 实证手机开 VPN 才有节目单。根因：旧兜底
 * 候选全是 Cloudflare/GitHub 分发（112114/fanmingming/
 * gh-proxy/jsdelivr/raw），国内直连超时，不是「国内源」。
 * 修法：兜底先发真正国内直达的整份源——51zmt 自家
 * e.xml.gz（四川电信 IP，默认 diyp 同一台机，他手机无 VPN
 * 70ms 就通到它，只是 diyp 接口按出口回 204，静态文件
 * 不走接口判定；103KB，今天+明天，江苏 id29）与 wwwsta
 * cc.xml.gz（nginx 直连非 CF）；主链默认直连后再加 wwwsta
 * diyp 模板备用（过去六天靠它，51zmt 整份只有今明两天）；
 * 一天源暂定等待窗 5 秒→2 秒防今天出单被拖；兜底失败
 * 轨迹异常名压短（超时/DNS失败），五行不再截断。
 *
 * 2026-12-27 Koh 下令搬主聊定的 APTV 三件（竞速/源顺序不变）：
 * 1) 落盘缓存：整份 XMLTV 与逐日 JSON 按 URL 哈希存 cacheDir/epg，
 *    重启先读落盘出单（XML 验含今天节目、JSON 按日期分档保鲜），
 *    总量封顶 32MB 删最旧；只存成功正文，空/403/204 不落盘。
 * 2) tvg 匹配：频道 tvg-id/tvg-name 进匹配链——XML 先比 tvg-id，
 *    再比 display-name（含 tvg-name），DIYP 查询名带 tvg-name。
 * 3) 轨迹结构化：每行带来源标签、缓存状态（落盘命中/写入/会话）、
 *    匹配字段，够条数的源标成功源，结果行点名成功源。
 */
final class LiveEpgNative {
    private LiveEpgNative() {}

    static final String DEFAULT_EPG_ADDRESS =
            "http://epg.51zmt.top:8000/api/diyp/?ch={name}&date={date}";
    /** 主链备用 diyp（nginx 直连非 CF）：默认源按出口回 204 时
     *  过去六天靠它逐天查，整份兜底只有今明两天补不了回看 */
    private static final String BACKUP_EPG_ADDRESS =
            "https://epg.wwwsta.com/api/diyp/?ch={name}&date={date}";
    /** 慢版真机救回过的七天 XMLTV 兜底，原版链全 0 时最后才走 */
    private static final String FALLBACK_XMLTV_URL =
            "https://raw.githubusercontent.com/plsy1/epg/main/e/seven-days.xml.gz";
    /**
     * 兜底竞速候选（按补发顺序）：国内分发的整份 XMLTV 先发，
     * 无 VPN 也直达；七天版的 gh-proxy 镜像/jsdelivr/raw 随后
     * 补发（真机 raw 与 jsdelivr 都 SocketException，不能串行等）。
     * 先拿到含本台节目的整份 XML 者胜。
     */
    private static final String[] FALLBACK_URLS = {
            // 国内直达先发：51zmt 整份（与默认 diyp 同机，静态文件
            // 不按出口回 204）、wwwsta 整份（nginx 直连非 CF）
            "http://epg.51zmt.top:8000/e.xml.gz",
            "https://epg.wwwsta.com/download/cc.xml.gz",
            "https://epg.112114.xyz/pp.xml",
            "https://live.fanmingming.cn/e.xml",
            "https://live.fanmingming.com/e.xml",
            "http://epg.51zmt.top:8000/e.xml",
            "https://gh-proxy.com/" + FALLBACK_XMLTV_URL,
            "https://mirror.ghproxy.com/" + FALLBACK_XMLTV_URL,
            "https://cdn.jsdelivr.net/gh/plsy1/epg@main/e/seven-days.xml.gz",
            FALLBACK_XMLTV_URL,
    };
    /** 兜底整份缓存时长按覆盖天数分档：多天长缓存、一天只短缓存不锁死回看 */
    private static final long FALLBACK_CACHE_MS = 30 * 60 * 1000L;
    private static final long FALLBACK_MID_CACHE_MS = 10 * 60 * 1000L;
    private static final long FALLBACK_PARTIAL_CACHE_MS = 3 * 60 * 1000L;
    /** 多天补拉全败后的抑制期：防每个频道都重烧一轮竞速，过期可再补 */
    private static final long FALLBACK_MULTI_FAIL_SUPPRESS_MS = 5 * 60 * 1000L;
    private static final Object FALLBACK_LOCK = new Object();
    private static volatile String fallbackBody = null;
    private static volatile String fallbackBodyUrl = "";
    private static volatile long fallbackBodyAt = 0L;
    private static volatile long fallbackBodyTtlMs = 0L;
    private static volatile int fallbackBodyCoverDays = 0;
    private static volatile long fallbackMultiFailAt = 0L;
    /** 落盘缓存目录 cacheDir/epg，LiveActivity 进直播时 init 注入 */
    private static volatile File diskCacheDir = null;
    private static final Object DISK_LOCK = new Object();
    private static final long DISK_MAX_BYTES = 32L * 1024 * 1024;
    private static final long DISK_BODY_MAX_BYTES = 16L * 1024 * 1024;

    /** 正文上限：32 位轻量档降到 10MB，64 位 16MB 不变。竞速两路
     *  整份 XML 并存、每路还有 byte[]/解压/String 几份峰值，
     *  峰值随上限走；超限的源按失败换下一路，不整单陪葬。
     *  下载/解压/落盘读写共用这一口径，免得写得进读不出。 */
    private static long bodyCapBytes() {
        return Ui.lite32() ? 10L * 1024 * 1024 : DISK_BODY_MAX_BYTES;
    }

    /** 32 位保底上限：竞速/主链仍 10MB 封峰值；但全部候选都超
     *  10MB 时旧版整单陪葬（64 位 16MB 能出、32 位全灭）。保底
     *  只在全超限且无暂定胜出时单路串行放宽到 16MB（与 64 位
     *  同上限）逐个重拉，先出单者胜，峰值只有一份正文。 */
    private static long relaxedBodyCapBytes() {
        return DISK_BODY_MAX_BYTES;
    }

    static void init(Context context) {
        if (context == null || diskCacheDir != null) return;
        try {
            diskCacheDir = new File(context.getCacheDir(), "epg");
        } catch (Throwable e) { Ui.logIgnored("epgInit", e); }
    }
    /** 主链总预算与单请求 callTimeout：超时进下一路，预算耗尽进兜底 */
    // 慢点封顶：旧版今天主链 14 秒 + 兜底竞速 15 秒 = 最坏 29 秒
    // 才出空单，过去六天每天 8 秒串行 = 48 秒。现主链/单请求
    // 收紧（能出的源实测都在 3 秒内回，403/204 更是秒回），
    // 今天总封顶 18 秒、过去六天总封顶 24 秒（见 Session 截止），
    // 兜底竞速 12 秒且补发间隔 0.8 秒。源顺序/胜出规则不变。
    private static final long MAIN_BUDGET_TODAY_MS = 10_000L;
    private static final long MAIN_BUDGET_PAST_MS = 6_000L;
    private static final long MAIN_BUDGET_PAST_DEAD_MS = 3_000L;
    private static final long PER_REQUEST_TODAY_MS = 6_000L;
    private static final long PER_REQUEST_PAST_MS = 4_000L;
    private static final long TODAY_TOTAL_MS = 18_000L;
    private static final long REST_TOTAL_MS = 24_000L;
    private static final long FALLBACK_RACE_MS = 12_000L;
    /** 结果缓存：七天齐全长缓存，部分覆盖短缓存允许后续补拉 */
    private static final long CACHE_COMPLETE_MS = 6 * 60 * 60 * 1000L;
    private static final long CACHE_PARTIAL_MS = 2 * 60 * 1000L;
    private static final long CACHE_NO_TODAY_MS = 60 * 1000L;
    /** 兜底整份 XML 解析结果按台名缓存，换台不重复 DOM 解析整份文件 */
    private static final ConcurrentHashMap<String, List<Program>> FALLBACK_PARSED =
            new ConcurrentHashMap<>();
    private static final int REPLAY_DAYS = 7;
    /** 一天少于这么多条就算这个源没给全，换下一个源 */
    private static final int MIN_DAY_PROGRAMS = 3;

    private static final TimeZone GMT8 = TimeZone.getTimeZone("GMT+8:00");
    private static final Pattern CCTV =
            Pattern.compile("(?i)^(CCTV\\d+(?:\\+|K)?)(?:[\\u4e00-\\u9fa5].*|$)");
    // 主线程读（cached）、后台线程写（补齐后缓存），普通 HashMap 并发不安全
    private static final ConcurrentHashMap<String, CacheEntry> CACHE =
            new ConcurrentHashMap<>();

    private static final class CacheEntry {
        final List<Program> list; final long expiresAt;
        CacheEntry(List<Program> l, long e) { list = l; expiresAt = e; }
    }

    static final class Program {
        final String title; final long start; final long stop;
        Program(String t, long s, long e) { title = t; start = s; stop = e; }
    }

    /** 换台取消令牌 + 调试轨迹（只进日志，不露界面；只露主机名）。 */
    static final class Token {
        volatile boolean cancelled = false;
        public volatile String debugText = "";
        private final Set<okhttp3.Call> calls =
                Collections.synchronizedSet(new HashSet<>());
        void cancel() {
            cancelled = true;
            synchronized (calls) {
                for (okhttp3.Call c : calls) {
                    try { c.cancel(); } catch (Throwable e) { Ui.logIgnored("epgTokenCancel", e); }
                }
            }
        }
        void add(okhttp3.Call c) {
            calls.add(c);
            if (cancelled) { try { c.cancel(); } catch (Throwable e) { Ui.logIgnored("epgTokenCancel", e); } }
        }
        void remove(okhttp3.Call c) { calls.remove(c); }
    }

    /** 台标与 EPG 查询名：配置 logo 模板优先，"false" 关闭，否则查内置 epg_data.json */
    static String[] resolveLogoAndTag(String channelName, String channelLogo,
                                      String logoTemplate) {
        String realName = normalize(firstPart(channelName));
        String tagName = realName;
        String logo = "";
        if (TextUtils.isEmpty(logoTemplate)) {
            try {
                String[] info = EpgUtil.getEpgInfo(realName);
                if (info != null) {
                    if (info.length > 0) logo = info[0];
                    if (info.length > 1 && !TextUtils.isEmpty(info[1])) tagName = info[1];
                }
            } catch (Throwable e) { Ui.logIgnored("epgResolveLogo", e); }
        } else if (!"false".equals(logoTemplate)) {
            logo = logoTemplate.replace("{name}", tagName);
        }
        if (!TextUtils.isEmpty(channelLogo)) logo = channelLogo;
        return new String[]{logo == null ? "" : logo, tagName};
    }

    /**
     * 源队列（审计批 4）：自填 → 配置 epg（接口 lives/手动条目）
     * → 订阅 x-tvg-url（Hawk EPG_URL，逗号拆开逐个进队列）
     * → 默认 diyp。自填只排第一、不遮蔽订阅：自填 403/空时
     * 继续试订阅与默认。每项 {轨迹标签, 地址}，同地址去重。
     */
    private static List<String[]> sourceQueue(String configEpg) {
        List<String[]> queue = new ArrayList<>();
        try {
            addSource(queue, "自填", Hawk.get("native_user_epg_url", ""));
        } catch (Throwable e) { Ui.logIgnored("epgSourceUser", e); }
        addSource(queue, "配置", configEpg);
        try {
            String sub = Hawk.get(HawkConfig.EPG_URL, "");
            if (sub != null) {
                for (String part : sub.split(",")) addSource(queue, "订阅", part);
            }
        } catch (Throwable e) { Ui.logIgnored("epgSourceSub", e); }
        addSource(queue, "默认", DEFAULT_EPG_ADDRESS);
        return queue;
    }

    private static void addSource(List<String[]> queue, String label, String addr) {
        String a = addr == null ? "" : addr.trim();
        if (a.length() < 5) return;
        for (String[] s : queue) if (s[1].equals(a)) return;
        queue.add(new String[]{label, a});
    }

    /** 源队列签名进结果缓存键：换源/改自填后不串旧单（审计批 3） */
    private static String sourceSignature(List<String[]> queue) {
        StringBuilder sb = new StringBuilder();
        for (String[] s : queue) sb.append(s[0]).append('=').append(s[1]).append('\n');
        return Integer.toHexString(sb.toString().hashCode());
    }

    static List<Program> cached(String channelName, String tagName, String configEpg,
                                String tvgId, String tvgName) {
        String key = cacheKey(channelName, tagName, tvgId, tvgName,
                sourceSignature(sourceQueue(configEpg)), new Date());
        CacheEntry entry = CACHE.get(key);
        if (entry == null) return null;
        if (System.currentTimeMillis() >= entry.expiresAt) {
            CACHE.remove(key, entry);
            return null;
        }
        return entry.list;
    }

    /**
     * 一次换台的 EPG 拉取会话（阻塞调用，放后台线程）：
     * 先 today() 发布今天、再 rest() 后台补过去 6 天供回看。
     */
    static Session session(String channelName, String tagName, String configEpg,
                           Token token) {
        return new Session(channelName, tagName, configEpg, token, "", "");
    }

    /** 带频道 tvg-id/tvg-name 的会话（APTV tvg 匹配件） */
    // 单会话：新会话建立即取消上一会话令牌。旧版快速换台时旧
    // 会话 rest/兜底竞速与新会话 today 并行双跑，抢带宽抢 CPU，
    // 新台节目单反而更慢（双会话竞速）。
    private static volatile Token activeToken = null;

    static Session session(String channelName, String tagName, String configEpg,
                           Token token, String tvgId, String tvgName) {
        Token prev = activeToken;
        if (prev != null && prev != token) prev.cancel();
        activeToken = token;
        return new Session(channelName, tagName, configEpg, token,
                tvgId == null ? "" : tvgId.trim(),
                tvgName == null ? "" : tvgName.trim());
    }

    static final class Session {
        private final String channelName;
        private final String tagName;
        private final String tvgId;
        private final String tvgName;
        /** XML display-name 匹配目标（归一化）：tag/台名/tvg-name */
        private final Set<String> matchTargets = new HashSet<>();
        private final Token token;
        private final List<String> names;
        /** 源队列 {标签, 地址}：自填→配置→订阅→默认（审计批 4） */
        private final List<String[]> sources;
        private final String sourceSig;
        private final HashMap<String, String> bodyCache = new HashMap<>();
        private final HashMap<String, List<Program>> xmlCache = new HashMap<>();
        private final Date todayDate = new Date();
        private final StringBuilder trace = new StringBuilder();
        /** 最近一次下载的状态说明（HTTP 码/正文字数/异常类），进轨迹定位 */
        private String lastFetchInfo = "";
        /** 今天主链全败、靠兜底出单：过去天先切兜底，已覆盖就不重烧死源；
         *  兜底没覆盖的那天仍给主链一次短预算机会，不锁死回看（审计批 1） */
        private boolean mainDeadToday = false;
        private boolean mainPastRetried = false;
        /** 今天/补齐总截止：兜底竞速不许越过它（最坏时长封顶） */
        private long activeDeadlineMs = Long.MAX_VALUE;
        /** 今天够条数的源下标：过去天先试它，不逐天重走全队列 */
        private int successSourceIndex = -1;
        /** 今天单请求耗满超时仍 0 条的源地址：过去天跳过不重烧 */
        private final Set<String> timeoutSources = new HashSet<>();
        /** 本会话兜底整份（可多份合并：一天源 + 后补的多天源） */
        private final List<String> fallbackBodies = new ArrayList<>();
        private final List<String> fallbackUrls = new ArrayList<>();
        private final List<List<Program>> fallbackParsed = new ArrayList<>();
        private boolean fallbackInitDone = false;
        private boolean fallbackRaceTried = false;
        private boolean fallbackMultiTried = false;
        /** 兜底胜出地址，轨迹露真实主机（旧版恒写 raw 误导定位） */
        private String fallbackWinnerUrl = "";
        /** 轨迹结构化：下一次 appendTrace 带的缓存状态/匹配字段，写完清掉 */
        private String lastCacheStatus = "";
        private String lastMatch = "";
        /** 首个够条数的源（标签+主机），结果行点名成功源 */
        private String successSource = "";

        Session(String channelName, String tagName, String configEpg, Token token,
                String tvgId, String tvgName) {
            this.channelName = channelName;
            this.tagName = tagName;
            this.tvgId = tvgId;
            this.tvgName = tvgName;
            matchTargets.add(normalize(tagName));
            matchTargets.add(normalize(firstPart(channelName)));
            if (!tvgName.isEmpty()) matchTargets.add(normalize(tvgName));
            this.token = token != null ? token : new Token();
            this.names = queryNames(channelName, tagName, tvgName);
            this.sources = sourceQueue(configEpg);
            this.sourceSig = sourceSignature(sources);
        }

        private boolean shouldContinue() { return !token.cancelled; }

        List<Program> today() {
            activeDeadlineMs = System.currentTimeMillis() + TODAY_TOTAL_MS;
            List<Program> list = day(0);
            publishTrace(list);
            return list;
        }

        /** 补齐过去 6 天并缓存结果；中途取消返回 null，不缓存半成品。
         *  审计批 3：七天都 ≥MIN 条才长缓存；部分覆盖（含一天兜底
         *  锁不住的过去六天）只短缓存，过期后重进允许补拉；
         *  今天为空更短。全空不缓存。键带源签名，换源不串旧单。 */
        List<Program> rest(List<Program> todayPrograms) {
            activeDeadlineMs = System.currentTimeMillis() + REST_TOTAL_MS;
            List<Program> all = new ArrayList<>(todayPrograms);
            Set<String> seen = new HashSet<>();
            for (Program p : todayPrograms) {
                seen.add(p.start + "|" + p.stop + "|" + p.title);
            }
            boolean complete = todayPrograms.size() >= MIN_DAY_PROGRAMS;
            for (int offset = 1; offset < REPLAY_DAYS; offset++) {
                if (!shouldContinue()) return null;
                // 补齐总预算耗尽：剩下天只切已有兜底整份，不再逐天
                // 发请求（旧版六天串行最坏 48 秒还占着会话）
                List<Program> dayList =
                        System.currentTimeMillis() > activeDeadlineMs
                                ? fallbackSliceForOffset(offset)
                                : day(offset);
                if (dayList.size() < MIN_DAY_PROGRAMS) complete = false;
                for (Program p : dayList) {
                    String key = p.start + "|" + p.stop + "|" + p.title;
                    if (seen.add(key)) all.add(p);
                }
            }
            if (!shouldContinue()) return null;
            Collections.sort(all, (a, b) -> Long.compare(a.start, b.start));
            if (!all.isEmpty()) {
                long ttl = complete ? CACHE_COMPLETE_MS
                        : todayPrograms.size() >= MIN_DAY_PROGRAMS
                                ? CACHE_PARTIAL_MS : CACHE_NO_TODAY_MS;
                if (CACHE.size() > 64) CACHE.clear();
                // 键日期用会话的 todayDate 不用落盘时刻：补齐跨过
                // 午夜时单子还是昨天的七天，键若写新日期，明天
                // 查缓存会把旧单当今天的命中。
                CACHE.put(cacheKey(channelName, tagName, tvgId, tvgName,
                                sourceSig, todayDate),
                        new CacheEntry(all, System.currentTimeMillis() + ttl));
            }
            // 补齐过程的轨迹（多天补拉等）刷新进 debugText，空单时能看到
            publishTrace(todayPrograms);
            return all;
        }

        private List<Program> fallbackSliceForOffset(int offset) {
            // 日期推算统一 GMT+8，与 buildUrl/切片同口径，
            // 设备时区/夏令时不把请求日推错一天
            Calendar cal = Calendar.getInstance(GMT8);
            cal.setTime(todayDate);
            cal.add(Calendar.DAY_OF_YEAR, -offset);
            return fallbackSlice(cal.getTime());
        }

        private List<Program> day(int offset) {
            // 日期推算统一 GMT+8，与 buildUrl/切片同口径，
            // 设备时区/夏令时不把请求日推错一天
            Calendar cal = Calendar.getInstance(GMT8);
            cal.setTime(todayDate);
            cal.add(Calendar.DAY_OF_YEAR, -offset);
            return bestDay(cal.getTime(), offset == 0);
        }

        /** 一天里取条数最多的那份节目单，够 MIN_DAY_PROGRAMS 条就不再问下一个源。
         *  主链（源队列+默认直连）带总预算；主链不够才进 XMLTV 兜底竞速。 */
        private List<Program> bestDay(Date date, boolean isToday) {
            // 今天主链已确认全败、靠兜底出单：过去天先切已有兜底整份，
            // 覆盖够就不重烧死源；没覆盖（一天源）先给主链一次短预算
            // 机会，再去兜底补拉多天源，不被一天源锁死六天（审计批 1）
            if (mainDeadToday && !isToday) {
                long t0 = System.currentTimeMillis();
                List<Program> slice = fallbackSlice(date);
                if (slice.size() >= MIN_DAY_PROGRAMS) {
                    lastFetchInfo = "会话缓存";
                    lastCacheStatus = "会话命中";
                    appendTrace("兜底", fallbackWinnerUrl,
                            System.currentTimeMillis() - t0, slice.size());
                    return slice;
                }
                List<Program> best = new ArrayList<>(slice);
                if (!mainPastRetried) {
                    mainPastRetried = true;
                    List<Program> main = mainChain(date, false,
                            MAIN_BUDGET_PAST_DEAD_MS);
                    if (main.size() > best.size()) best = main;
                    if (best.size() >= MIN_DAY_PROGRAMS) return best;
                }
                if (!shouldContinue()) return best;
                t0 = System.currentTimeMillis();
                List<Program> list = ensureFallback(date);
                appendTrace("兜底", fallbackWinnerUrl,
                        System.currentTimeMillis() - t0, list.size());
                if (list.size() > best.size()) best = list;
                return best;
            }
            List<Program> best = mainChain(date, isToday,
                    isToday ? MAIN_BUDGET_TODAY_MS : MAIN_BUDGET_PAST_MS);
            if (best.size() >= MIN_DAY_PROGRAMS || !shouldContinue()) return best;
            long t0 = System.currentTimeMillis();
            List<Program> list = ensureFallback(date);
            appendTrace("兜底", fallbackWinnerUrl,
                    System.currentTimeMillis() - t0, list.size());
            if (isToday && list.size() >= MIN_DAY_PROGRAMS) mainDeadToday = true;
            if (list.size() > best.size()) best = list;
            return best;
        }

        /**
         * 主链：源队列逐个试（模板源逐候选名、非模板只试 tagName），
         * 最后默认源系统 DNS 直连重试。审计批 5：整链总预算封顶，
         * 单请求 callTimeout = min(单请求上限, 剩余预算)，
         * 超时进下一路，预算耗尽立即返回进兜底。
         */
        private List<Program> mainChain(Date date, boolean isToday, long budgetMs) {
            List<Program> best = new ArrayList<>();
            long deadline = Math.min(System.currentTimeMillis() + budgetMs,
                    activeDeadlineMs);
            long perRequestCap = isToday ? PER_REQUEST_TODAY_MS : PER_REQUEST_PAST_MS;
            // 过去天先试今天够条数的源，其余按原序补；今天超时
            // 耗满的源过去天跳过（403/204 快回的不跳，只跳真超时）
            List<String[]> ordered = new ArrayList<>(sources);
            if (!isToday && successSourceIndex > 0
                    && successSourceIndex < ordered.size()) {
                ordered.add(0, ordered.remove(successSourceIndex));
            }
            for (String[] source : ordered) {
                if (!isToday && timeoutSources.contains(source[1])) continue;
                List<String> query = isTemplate(source[1])
                        ? names : names.subList(0, Math.min(1, names.size()));
                for (String name : query) {
                    if (!shouldContinue()) return best;
                    String url = buildUrl(source[1], name, date);
                    long remain = deadline - System.currentTimeMillis();
                    // 已缓存正文不发请求，不受预算门挡
                    if (remain <= 300 && !bodyCache.containsKey(url)) {
                        appendTraceNote("主链预算耗尽");
                        return best;
                    }
                    long t0 = System.currentTimeMillis();
                    long cap = Math.min(perRequestCap, remain);
                    boolean wasCached = bodyCache.containsKey(url);
                    List<Program> list = requestDay(url, date, cap);
                    long took = System.currentTimeMillis() - t0;
                    appendTrace(source[0], url, took, list.size());
                    if (list.isEmpty() && cap > 0 && took >= cap - 100
                            && !wasCached) {
                        timeoutSources.add(source[1]);
                    }
                    if (list.size() > best.size()) best = list;
                    if (best.size() >= MIN_DAY_PROGRAMS) {
                        if (isToday) {
                            successSourceIndex = sources.indexOf(source);
                        }
                        return best;
                    }
                }
            }
            // 救回路一：默认源绕开接口代理/hosts/DoH 状态，系统 DNS 直连
            for (String name : names) {
                if (!shouldContinue()) return best;
                String url = buildUrl(DEFAULT_EPG_ADDRESS, name, date);
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 300 && !bodyCache.containsKey("direct:" + url)) {
                    appendTraceNote("主链预算耗尽");
                    return best;
                }
                long t0 = System.currentTimeMillis();
                List<Program> list = requestDayDirect(url, date,
                        Math.min(5_000L, remain));
                appendTrace("默认直连", url,
                        System.currentTimeMillis() - t0, list.size());
                if (list.size() > best.size()) best = list;
                if (best.size() >= MIN_DAY_PROGRAMS) return best;
            }
            // 救回路二：备用 diyp 模板（只试第一个查询名，预算内）
            if (shouldContinue() && !names.isEmpty()) {
                String url = buildUrl(BACKUP_EPG_ADDRESS, names.get(0), date);
                long remain = deadline - System.currentTimeMillis();
                if (remain > 300 || bodyCache.containsKey(url)) {
                    long t0 = System.currentTimeMillis();
                    List<Program> list = requestDay(url, date,
                            Math.min(5_000L, remain));
                    appendTrace("备用", url,
                            System.currentTimeMillis() - t0, list.size());
                    if (list.size() > best.size()) best = list;
                }
            }
            return best;
        }

        private List<Program> requestDay(String url, Date date, long timeoutMs) {
            String body = bodyCache.get(url);
            if (body != null) {
                lastCacheStatus = "会话命中";
                return parseDayBody(url, body, date);
            }
            body = readDiskBody(url);
            if (body != null) {
                lastCacheStatus = "落盘命中";
                lastFetchInfo = "落盘" + body.length() + "字";
                bodyCache.put(url, body);
                return parseDayBody(url, body, date);
            }
            body = fetchBody(url, timeoutMs);
            bodyCache.put(url, body);
            List<Program> list = parseDayBody(url, body, date);
            if (list.size() >= MIN_DAY_PROGRAMS && writeDiskBody(url, body)) {
                lastCacheStatus = "落盘写入";
            }
            return list;
        }

        /** 默认源直连重试：系统 DNS、无代理，不吃接口代理/hosts/DoH 状态 */
        private List<Program> requestDayDirect(String url, Date date, long timeoutMs) {
            String key = "direct:" + url;
            String body = bodyCache.get(key);
            if (body != null) {
                lastCacheStatus = "会话命中";
                return parseDayBody(key, body, date);
            }
            body = readDiskBody(url);
            if (body != null) {
                lastCacheStatus = "落盘命中";
                lastFetchInfo = "落盘" + body.length() + "字";
                bodyCache.put(key, body);
                return parseDayBody(key, body, date);
            }
            body = fetchBodyDirect(url, timeoutMs);
            bodyCache.put(key, body);
            List<Program> list = parseDayBody(key, body, date);
            if (list.size() >= MIN_DAY_PROGRAMS && writeDiskBody(url, body)) {
                lastCacheStatus = "落盘写入";
            }
            return list;
        }

        /** 兜底竞速一手结果：正文 + 本台请求日/今天条数 + 近七天覆盖天数 */
        private static final class FallbackResult {
            final String url; final String body; final String fail;
            final int reqCount; final int todayCount; final int coverDays;
            final String match;
            FallbackResult(String u, String b, String f, int r, int t, int c) {
                this(u, b, f, r, t, c, "");
            }
            FallbackResult(String u, String b, String f, int r, int t, int c,
                           String m) {
                url = u; body = b; fail = f; reqCount = r; todayCount = t;
                coverDays = c; match = m == null ? "" : m;
            }
            static FallbackResult fail(String u, String f) {
                return new FallbackResult(u, "", f, 0, 0, 0);
            }
        }

        /**
         * 兜底入口（审计批 1）：先切已有整份（进程缓存/会话已下），
         * 请求日够条数直接用；不够才竞速。首次竞速允许一天源暂定
         * 胜出（留窗口等多天源）；之后请求日仍不够时再竞速一次，
         * 这次只要覆盖≥2 天的多天源补拉，一天源不算胜出，
         * 不被一天源锁死过去六天。补拉全败进 5 分钟抑制期。
         */
        private List<Program> ensureFallback(Date date) {
            if (!fallbackInitDone) {
                fallbackInitDone = true;
                String cachedBody; String cachedUrl; long cachedAt; long cachedTtl;
                synchronized (FALLBACK_LOCK) {
                    cachedBody = fallbackBody; cachedUrl = fallbackBodyUrl;
                    cachedAt = fallbackBodyAt; cachedTtl = fallbackBodyTtlMs;
                }
                if (cachedBody != null
                        && System.currentTimeMillis() - cachedAt < cachedTtl) {
                    addFallbackBody(cachedBody, cachedUrl);
                    lastFetchInfo = "缓存" + cachedBody.length() + "字";
                }
            }
            List<Program> slice = fallbackSlice(date);
            if (slice.size() >= MIN_DAY_PROGRAMS) {
                if (lastFetchInfo.isEmpty()) lastFetchInfo = "会话缓存";
                if (lastCacheStatus.isEmpty()) lastCacheStatus = "会话命中";
                return slice;
            }
            if (!shouldContinue()) return slice;
            // 落盘整份先行（APTV 落盘件）：重启不重下，验请求日条数
            // 与覆盖天数，够条数才用；不够仍走竞速拉新，不被旧文件锁死
            if (!fallbackRaceTried) {
                FallbackResult disk = bestDiskFallback(date);
                if (disk != null) {
                    maybeCacheFallback(disk);
                    addFallbackBody(disk.body, disk.url);
                    lastCacheStatus = "落盘命中";
                    lastMatch = disk.match;
                    lastFetchInfo = "落盘" + disk.body.length() + "字 覆盖"
                            + disk.coverDays + "天";
                    List<Program> diskSlice = fallbackSlice(date);
                    if (diskSlice.size() >= MIN_DAY_PROGRAMS) return diskSlice;
                }
            }
            if (!fallbackRaceTried) {
                fallbackRaceTried = true;
                // 已有整份但过去天没覆盖：首轮竞速就只要多天源，
                // 不再让另一个一天源暂定胜出白烧一轮
                boolean requireMulti = !fallbackBodies.isEmpty()
                        && !ymd(date).equals(ymd(todayDate));
                FallbackResult winner = raceFallback(date, requireMulti);
                if (winner == null) {
                    // 首轮全败：多天补拉只会更严，本会话不再重烧，
                    // 进程抑制期内其它频道也不重烧
                    fallbackMultiTried = true;
                    fallbackMultiFailAt = System.currentTimeMillis();
                } else {
                    maybeCacheFallback(winner);
                    addFallbackBody(winner.body, winner.url);
                    lastCacheStatus = "落盘写入";
                    lastMatch = winner.match;
                }
                return fallbackSlice(date);
            }
            if (!fallbackMultiTried
                    && System.currentTimeMillis() - fallbackMultiFailAt
                            >= FALLBACK_MULTI_FAIL_SUPPRESS_MS) {
                fallbackMultiTried = true;
                FallbackResult winner = raceFallback(date, true);
                if (winner == null) {
                    fallbackMultiFailAt = System.currentTimeMillis();
                } else {
                    maybeCacheFallback(winner);
                    addFallbackBody(winner.body, winner.url);
                    lastCacheStatus = "落盘写入";
                    lastMatch = winner.match;
                }
                return fallbackSlice(date);
            }
            if (lastFetchInfo.isEmpty()) lastFetchInfo = "会话缓存";
            return slice;
        }

        /** 已有兜底整份（可多份）按天切片合并去重，不发请求 */
        private List<Program> fallbackSlice(Date date) {
            List<Program> out = new ArrayList<>();
            if (fallbackParsed.isEmpty()) return out;
            try {
                SimpleDateFormat dayFormat =
                        new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
                dayFormat.setTimeZone(GMT8);
                long dayStart = dayFormat.parse(dayFormat.format(date)).getTime();
                long dayEnd = dayStart + TimeUnit.DAYS.toMillis(1);
                Set<String> seen = new HashSet<>();
                for (List<Program> all : fallbackParsed) {
                    for (Program p : all) {
                        if (p.stop > p.start && p.start < dayEnd && p.stop > dayStart
                                && seen.add(p.start + "|" + p.stop + "|" + p.title)) {
                            out.add(p);
                        }
                    }
                }
                Collections.sort(out, (a, b) -> Long.compare(a.start, b.start));
            } catch (Throwable e) { Ui.logIgnored("epgFallbackSlice", e); }
            return out;
        }

        /** 整份入会话：同地址不重复下/解析；进程缓存那份的解析结果跨会话复用 */
        private void addFallbackBody(String body, String url) {
            if (body == null || body.isEmpty()) return;
            if (url != null && fallbackUrls.contains(url)) return;
            // 解析缓存键同样带全身份：台名不同但 tag/tvg 相同的
            // 两台匹配目标不同，不许共用一份解析结果串单
            String parsedKey = channelName + "|" + tagName + "|" + tvgId + "|" + tvgName;
            List<Program> parsed = null;
            if (body == fallbackBody) parsed = FALLBACK_PARSED.get(parsedKey);
            if (parsed == null) {
                String[] mOut = new String[1];
                parsed = parseXmlAll(body, tagName, tvgId, matchTargets, mOut);
                if (lastMatch.isEmpty() && mOut[0] != null) lastMatch = mOut[0];
                if (body == fallbackBody) {
                    if (FALLBACK_PARSED.size() > 32) FALLBACK_PARSED.clear();
                    FALLBACK_PARSED.put(parsedKey, parsed);
                }
            }
            // 解析完不留会话原文（原文只判空、从不回读，切片用
            // fallbackParsed，32/64 同）：占位保判空语义，胜出份
            // 进程缓存那一份是唯一常驻，其余整份解析完立即释放，
            // 不在会话里攒多份。
            fallbackBodies.add("");
            fallbackUrls.add(url == null ? "" : url);
            fallbackParsed.add(parsed);
            if (url != null && !url.isEmpty()) fallbackWinnerUrl = url;
        }

        /**
         * 胜出整份进进程缓存（审计批 1/3）：今天没条数的不进
         * （防毒化下一台的今天）；覆盖天数分档 TTL，一天源只
         * 3 分钟；已有更高覆盖的缓存不被低覆盖胜出者覆盖。
         */
        private void maybeCacheFallback(FallbackResult winner) {
            if (winner.todayCount < MIN_DAY_PROGRAMS) return;
            long now = System.currentTimeMillis();
            synchronized (FALLBACK_LOCK) {
                boolean valid = fallbackBody != null
                        && now - fallbackBodyAt < fallbackBodyTtlMs;
                if (valid && fallbackBodyCoverDays > winner.coverDays) return;
                if (fallbackBody != winner.body) FALLBACK_PARSED.clear();
                fallbackBody = winner.body;
                fallbackBodyUrl = winner.url;
                fallbackBodyAt = now;
                fallbackBodyCoverDays = winner.coverDays;
                // 32 位轻量档整份原文常驻缩短（30/10/3 分钟→10/5/2，
                // 过期靠落盘那份续，不重烧竞速）；64 位分档不变。
                fallbackBodyTtlMs = Ui.lite32()
                        ? (winner.coverDays >= 4 ? 10 * 60 * 1000L
                                : winner.coverDays >= 2 ? 5 * 60 * 1000L
                                : 2 * 60 * 1000L)
                        : winner.coverDays >= 4 ? FALLBACK_CACHE_MS
                        : winner.coverDays >= 2 ? FALLBACK_MID_CACHE_MS
                        : FALLBACK_PARTIAL_CACHE_MS;
            }
        }

        /**
         * 兜底竞速：候选主机错峰补发（国内三路先发，镜像/raw
         * 每 0.8 秒补一路），总封顶 12 秒且不越今天/补齐总截止。审计批 1 胜出规则：
         * 必须验本台请求日有条数（旧版只含台名就胜出）；
         * 覆盖≥6 天且请求日≥MIN 立即胜；覆盖少者先暂定，
         * 留等待窗口（一天源 5 秒、2-5 天 2.5 秒）等覆盖
         * 更多者，窗口/全部结束/封顶时取暂定最优。
         * requireMulti=true 为多天补拉：覆盖<2 天不算候选。
         * 已在会话里的地址不重复竞速。
         */
        private FallbackResult raceFallback(Date date, boolean requireMulti) {
            List<String> candidates = new ArrayList<>();
            for (String url : FALLBACK_URLS) {
                if (!fallbackUrls.contains(url)) candidates.add(url);
            }
            if (candidates.isEmpty()) {
                lastFetchInfo = "无候选";
                return null;
            }
            String reqDate = ymd(date);
            String today = ymd(todayDate);
            Set<String> last7 = new HashSet<>();
            Calendar cal = Calendar.getInstance(GMT8);
            cal.setTime(todayDate);
            for (int i = 0; i < REPLAY_DAYS; i++) {
                last7.add(ymd(cal.getTime()));
                cal.add(Calendar.DAY_OF_YEAR, -1);
            }
            final long deadline = Math.min(
                    System.currentTimeMillis() + FALLBACK_RACE_MS,
                    activeDeadlineMs);
            // 竞速并发封顶（整份 XML 多路并存吃堆）：32 位轻量档
            // 固定 2 并发，64 位固定 4 并发——候选仍是全部 10 路
            // 按序补发，只是同时在内存的整份正文最多 4 份（每份
            // 上限 16MB），不再 10 路一起下、峰值攥 10 份。
            final int raceConcurrency = Ui.lite32() ? 2 : 4;
            java.util.concurrent.ExecutorService exec =
                    java.util.concurrent.Executors.newFixedThreadPool(
                            raceConcurrency, r -> {
                        Thread t = new Thread(r, "epg-fallback-race");
                        t.setDaemon(true);
                        return t;
                    });
            java.util.concurrent.ExecutorCompletionService<FallbackResult> done =
                    new java.util.concurrent.ExecutorCompletionService<>(exec);
            List<java.util.concurrent.Future<FallbackResult>> futures = new ArrayList<>();
            List<String> failures = new ArrayList<>();
            List<String> tooLargeUrls = new ArrayList<>();
            FallbackResult provisional = null;
            long provisionalDeadline = Long.MAX_VALUE;
            int submitted = 0;
            int finished = 0;
            try {
                while (finished < candidates.size() && shouldContinue()) {
                    long now = System.currentTimeMillis();
                    if (now >= deadline || now >= provisionalDeadline) break;
                    // 在途达并发上限就不补发，等一路完成再补下一候选：
                    // 10 路候选一个不少，只是排队等位、不整份并存。
                    boolean gated = submitted - finished >= raceConcurrency;
                    if (!gated && submitted < candidates.size()) {
                        final String url = candidates.get(submitted++);
                        futures.add(done.submit(() -> fetchFallbackOnce(
                                url, deadline, reqDate, today, last7)));
                    }
                    // 前三路（国内）立即全发，之后每 0.8 秒补一路；
                    // 被并发上限挡住时等完成/暂定窗口/总封顶先到者
                    long waitMs = gated
                            ? Math.max(1, Math.min(deadline,
                                    provisionalDeadline)
                                    - System.currentTimeMillis())
                            : submitted < (Ui.lite32() ? 2 : 3) ? 0
                            : submitted < candidates.size()
                                    ? (Ui.lite32() ? 2000 : 800)
                            : Math.max(1, deadline - System.currentTimeMillis());
                    waitMs = Math.min(waitMs, Math.max(0,
                            Math.min(deadline, provisionalDeadline)
                                    - System.currentTimeMillis()));
                    java.util.concurrent.Future<FallbackResult> f =
                            done.poll(waitMs, TimeUnit.MILLISECONDS);
                    if (f == null) continue;
                    finished++;
                    // 已完成路立即从 futures 摘掉（32/64 同）：败者
                    // 整份正文不再被 Future 攥到竞速结束，摘掉即
                    // 释放，只留暂定一份+还在跑的几份。
                    futures.remove(f);
                    FallbackResult result;
                    try {
                        result = f.get();
                    } catch (Throwable th) {
                        failures.add("异常");
                        continue;
                    }
                    if (result.body.isEmpty() || result.reqCount <= 0
                            || (requireMulti && result.coverDays < 2)) {
                        if ("正文超限".equals(result.fail))
                            tooLargeUrls.add(result.url);
                        failures.add(hostOf(result.url) + ":"
                                + (result.body.isEmpty() ? result.fail
                                        : "仅" + result.coverDays + "天"));
                        continue;
                    }
                    if (result.reqCount >= MIN_DAY_PROGRAMS
                            && result.coverDays >= REPLAY_DAYS - 1) {
                        fallbackWinnerUrl = result.url;
                        lastFetchInfo = result.body.length() + "字 覆盖"
                                + result.coverDays + "天";
                        return result;
                    }
                    if (provisional == null) {
                        provisional = result;
                        long window = result.coverDays <= 1 ? 2_000L : 1_500L;
                        provisionalDeadline = Math.min(deadline,
                                System.currentTimeMillis() + window);
                    } else if (betterFallback(result, provisional)) {
                        provisional = result;
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                for (java.util.concurrent.Future<FallbackResult> other : futures) {
                    other.cancel(true);
                }
                futures.clear(); // 已完成未取的整份正文一并释放
                exec.shutdownNow();
            }
            if (provisional != null) {
                fallbackWinnerUrl = provisional.url;
                lastFetchInfo = provisional.body.length() + "字 覆盖"
                        + provisional.coverDays + "天";
                return provisional;
            }
            // 32 位保底：无暂定胜出且有候选死于超 10MB，单路串行
            // 放宽到 16MB 逐个重拉（只重拉超限的那几路、一次一份
            // 正文，峰值可控），够条数立即胜出；全超也能出单，
            // 不再 64 位有单 32 位空单。64 位上限本就是 16MB，不走。
            if (Ui.lite32() && !tooLargeUrls.isEmpty() && shouldContinue()) {
                long relaxedDeadline = System.currentTimeMillis() + 10_000L;
                FallbackResult bestRelaxed = null;
                for (String url : tooLargeUrls) {
                    if (!shouldContinue()
                            || System.currentTimeMillis() >= relaxedDeadline)
                        break;
                    FallbackResult r = fetchFallbackOnce(url,
                            relaxedDeadline, reqDate, today, last7,
                            relaxedBodyCapBytes());
                    if (r.body.isEmpty() || r.reqCount <= 0
                            || (requireMulti && r.coverDays < 2)) continue;
                    if (r.reqCount >= MIN_DAY_PROGRAMS) {
                        bestRelaxed = r;
                        break;
                    }
                    if (bestRelaxed == null
                            || betterFallback(r, bestRelaxed))
                        bestRelaxed = r;
                }
                if (bestRelaxed != null) {
                    fallbackWinnerUrl = bestRelaxed.url;
                    lastFetchInfo = bestRelaxed.body.length()
                            + "字 覆盖" + bestRelaxed.coverDays + "天 保底放宽";
                    return bestRelaxed;
                }
            }
            lastFetchInfo = failures.isEmpty() ? "全败"
                    : "全败" + String.join(",", failures);
            if (lastFetchInfo.length() > 90) {
                lastFetchInfo = lastFetchInfo.substring(0, 90);
            }
            return null;
        }

        /** 暂定最优比较：请求日够条数优先，其次覆盖天数、请求日条数、今天条数 */
        private boolean betterFallback(FallbackResult a, FallbackResult b) {
            boolean aEnough = a.reqCount >= MIN_DAY_PROGRAMS;
            boolean bEnough = b.reqCount >= MIN_DAY_PROGRAMS;
            if (aEnough != bEnough) return aEnough;
            if (a.coverDays != b.coverDays) return a.coverDays > b.coverDays;
            if (a.reqCount != b.reqCount) return a.reqCount > b.reqCount;
            return a.todayCount > b.todayCount;
        }

        private String matchLabel(int code) {
            if (code == 1) return "tvg-id=" + tvgId;
            if (code == 2) return "display-name";
            if (code == 3) return "id名";
            return "";
        }

        /** 落盘整份里挑最优一份（请求日够条数优先、覆盖天数次之），
         *  请求日不够条数返回 null，交竞速拉新。 */
        private FallbackResult bestDiskFallback(Date date) {
            String reqDate = ymd(date);
            String today = ymd(todayDate);
            Set<String> last7 = new HashSet<>();
            Calendar cal = Calendar.getInstance(GMT8);
            cal.setTime(todayDate);
            for (int i = 0; i < REPLAY_DAYS; i++) {
                last7.add(ymd(cal.getTime()));
                cal.add(Calendar.DAY_OF_YEAR, -1);
            }
            FallbackResult best = null;
            for (String url : FALLBACK_URLS) {
                if (fallbackUrls.contains(url)) continue;
                // 整份落盘保底读放宽到 16MB：64 位时期写的 10-16MB
                // 文件 32 位旧版直接删掉重竞速；逐个读、只留最优
                // 一份，峰值可控。主链逐日读仍按 10MB 不放宽。
                String body = readDiskBody(url, true);
                if (body == null || !body.contains("<programme")) continue;
                int[] cov = scanCoverage(body, reqDate, today, last7);
                if (cov[0] < MIN_DAY_PROGRAMS) continue;
                FallbackResult r = new FallbackResult(url, body, "",
                        cov[0], cov[1], cov[2], matchLabel(cov[3]));
                if (best == null || betterFallback(r, best)) best = r;
            }
            return best;
        }

        /** 兜底失败原因压短，轨迹一行能列全各路不被截断 */
        private String shortFail(Throwable th) {
            String n = th.getClass().getSimpleName();
            if (n.contains("Timeout")) return "超时";
            if (n.contains("UnknownHost")) return "DNS失败";
            if (n.contains("SSL")) return "SSL失败";
            if (n.contains("Socket")) return "连接断";
            if (n.contains("Connect")) return "连不上";
            return n;
        }

        private String ymd(Date date) {
            SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.getDefault());
            f.setTimeZone(GMT8);
            return f.format(date);
        }

        /** 单路兜底下载：系统 DNS 直连，gzip 按魔数手动解；
         *  下载后验本台请求日条数与近七天覆盖（审计批 1），
         *  只含台名/只有别的日子不算胜出。 */
        private FallbackResult fetchFallbackOnce(String url, long deadlineMs,
                                                 String reqDate, String today,
                                                 Set<String> last7) {
            return fetchFallbackOnce(url, deadlineMs, reqDate, today,
                    last7, bodyCapBytes());
        }

        private FallbackResult fetchFallbackOnce(String url, long deadlineMs,
                                                 String reqDate, String today,
                                                 Set<String> last7, long capBytes) {
            long remain = deadlineMs - System.currentTimeMillis();
            if (remain <= 500) return FallbackResult.fail(url, "超时");
            okhttp3.OkHttpClient client = new okhttp3.OkHttpClient.Builder()
                    .dns(okhttp3.Dns.SYSTEM)
                    .proxy(java.net.Proxy.NO_PROXY)
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .callTimeout(remain, TimeUnit.MILLISECONDS)
                    .build();
            okhttp3.Call call = client.newCall(
                    new okhttp3.Request.Builder().url(url)
                            .header("User-Agent", "Mozilla/5.0 (Linux; Android 12) "
                                    + "AppleWebKit/537.36 Chrome/120.0 Safari/537.36")
                            .build());
            token.add(call);
            try (okhttp3.Response resp = call.execute()) {
                if (resp.code() != 200 || resp.body() == null) {
                    return FallbackResult.fail(url, "HTTP" + resp.code());
                }
                byte[] bytes = readCapped(resp.body().byteStream(),
                        capBytes);
                if (bytes == null) {
                    return FallbackResult.fail(url, "正文超限");
                }
                String body = decodeMaybeGzip(bytes, capBytes);
                if (!body.contains("<programme")) {
                    return FallbackResult.fail(url, "无节目" + body.length() + "字");
                }
                int[] cov = scanCoverage(body, reqDate, today, last7);
                if (cov[0] <= 0) {
                    return FallbackResult.fail(url,
                            "无当日条" + body.length() + "字");
                }
                // 保底放宽拉到的整份也落盘（落盘读已放宽），
                // 下次冷启动直接命中，不再重烧一轮竞速+保底
                writeDiskBody(url, body, capBytes);
                return new FallbackResult(url, body, "", cov[0], cov[1], cov[2],
                        matchLabel(cov[3]));
            } catch (Throwable th) {
                // gzip 解压超限与下载超限同标，保底放宽才认得这路
                if (th.getMessage() != null
                        && th.getMessage().contains("too large"))
                    return FallbackResult.fail(url, "正文超限");
                return FallbackResult.fail(url, shortFail(th));
            } finally {
                token.remove(call);
            }
        }

        /**
         * 轻量扫描整份 XMLTV 算本台覆盖：先找 channel id/display-name
         * 归一化等于 tagName 的频道 id，再数其 programme 的
         * 请求日条数、今天条数、近七天有节目的天数。
         * 不做 DOM 解析，竞速各路并行扫也不重。
         * 返回 {请求日条数, 今天条数, 覆盖天数}。
         */
        private static final Pattern SCAN_CHANNEL_PATTERN =
                Pattern.compile("<channel\\b[^>]*>");
        private static final Pattern SCAN_DISPLAY_PATTERN =
                Pattern.compile("<display-name[^>]*>([^<]*)</display-name>");
        private static final Pattern SCAN_PROGRAMME_PATTERN =
                Pattern.compile("<programme\\b[^>]*>");

        private int[] scanCoverage(String body, String reqDate, String today,
                                   Set<String> last7) {
            Set<String> ids = new HashSet<>();
            int matchCode = 0;
            java.util.regex.Matcher ch = SCAN_CHANNEL_PATTERN.matcher(body);
            while (ch.find()) {
                String tag = ch.group();
                String id = attrOf(tag, "id");
                if (id == null) continue;
                if (!tvgId.isEmpty() && (tvgId.equals(id)
                        || normalize(tvgId).equals(normalize(id)))) {
                    ids.add(id);
                    if (matchCode == 0) matchCode = 1;
                    continue;
                }
                if (matchTargets.contains(normalize(id))) {
                    ids.add(id);
                    if (matchCode == 0) matchCode = 3;
                    continue;
                }
                if (tag.endsWith("/>")) continue;
                // 只在紧随其后的小段里找 display-name，
                // 自闭合 channel 不会吞掉后面的频道
                int close = body.indexOf("</channel>", ch.end());
                if (close < 0 || close - ch.end() > 4096) continue;
                java.util.regex.Matcher dn = SCAN_DISPLAY_PATTERN
                        .matcher(body.substring(ch.end(), close));
                while (dn.find()) {
                    if (matchTargets.contains(normalize(dn.group(1)))) {
                        ids.add(id);
                        if (matchCode == 0) matchCode = 2;
                        break;
                    }
                }
            }
            int req = 0, todayCount = 0;
            Set<String> cover = new HashSet<>();
            // channel 是否本台按 id 缓存判定，整份十万条 programme
            // 不逐条跑 normalize 的正则
            HashMap<String, Boolean> channelMatch = new HashMap<>();
            java.util.regex.Matcher pg = SCAN_PROGRAMME_PATTERN.matcher(body);
            int scanned = 0;
            while (pg.find()) {
                // 会话已取消就停扫：整份十万条正则扫完才发现
                // 没人要了，纯抢新会话 CPU
                if ((++scanned & 0x3FF) == 0 && !shouldContinue()) {
                    return new int[]{0, 0, 0, 0};
                }
                String tag = pg.group();
                String channel = attrOf(tag, "channel");
                if (channel == null) continue;
                Boolean match = channelMatch.get(channel);
                if (match == null) {
                    match = ids.contains(channel)
                            || matchTargets.contains(normalize(channel))
                            || (!tvgId.isEmpty() && tvgId.equals(channel));
                    channelMatch.put(channel, match);
                }
                if (!match) continue;
                String start = attrOf(tag, "start");
                if (start == null || start.length() < 8) continue;
                String day = start.substring(0, 8);
                if (day.equals(reqDate)) req++;
                if (day.equals(today)) todayCount++;
                if (last7.contains(day)) cover.add(day);
            }
            return new int[]{req, todayCount, cover.size(), matchCode};
        }

        private String attrOf(String tag, String name) {
            for (String quote : new String[]{"\"", "'"}) {
                String key = name + "=" + quote;
                int i = tag.indexOf(key);
                if (i >= 0) {
                    int from = i + key.length();
                    int to = tag.indexOf(quote, from);
                    if (to > from) return tag.substring(from, to);
                }
            }
            return null;
        }

        private String decodeMaybeGzip(byte[] bytes, long capBytes)
                throws java.io.IOException {
            if (bytes.length > 2 && (bytes[0] & 0xFF) == 0x1F
                    && (bytes[1] & 0xFF) == 0x8B) {
                java.io.ByteArrayOutputStream out =
                        new java.io.ByteArrayOutputStream();
                try (java.util.zip.GZIPInputStream gz =
                             new java.util.zip.GZIPInputStream(
                                     new java.io.ByteArrayInputStream(bytes))) {
                    byte[] buf = new byte[16384];
                    int n;
                    // gzip 炸弹限长：解压后超限直接抛，调用方按失败处理
                    while ((n = gz.read(buf)) > 0) {
                        if (out.size() + n > capBytes) {
                            throw new java.io.IOException("gzip body too large");
                        }
                        out.write(buf, 0, n);
                    }
                }
                return out.toString("UTF-8");
            }
            return new String(bytes, "UTF-8");
        }

        private List<Program> parseDayBody(String url, String body, Date date) {
            if (body == null) body = "";
            String trim = body.trim();
            if (trim.isEmpty()) return new ArrayList<>();
            if (trim.startsWith("<?xml") || trim.startsWith("<tv")
                    || trim.contains("<programme")) {
                // 整份 XML 只解析一次，七天按日期切片
                // （兜底整份走 fallbackSlice 合并切片，不经这里）
                List<Program> all = xmlCache.get(url);
                if (all == null) {
                    String[] mOut = new String[1];
                    all = parseXmlAll(body, tagName, tvgId, matchTargets, mOut);
                    if (lastMatch.isEmpty() && mOut[0] != null) lastMatch = mOut[0];
                    xmlCache.put(url, all);
                }
                try {
                    SimpleDateFormat dayFormat =
                            new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
                    dayFormat.setTimeZone(GMT8);
                    long dayStart = dayFormat.parse(dayFormat.format(date)).getTime();
                    long dayEnd = dayStart + TimeUnit.DAYS.toMillis(1);
                    List<Program> out = new ArrayList<>();
                    for (Program p : all) {
                        if (p.stop > p.start && p.start < dayEnd && p.stop > dayStart) {
                            out.add(p);
                        }
                    }
                    return out;
                } catch (Throwable th) {
                    return new ArrayList<>();
                }
            }
            if (body.contains("epg_data") || trim.startsWith("{")) {
                List<Program> list = parseJson(body, date);
                if (!list.isEmpty() && lastMatch.isEmpty()) {
                    lastMatch = "名字查询";
                }
                return list;
            }
            return new ArrayList<>();
        }

        /** 下载原文，失败返回空串（会话内按 URL 缓存，XMLTV 七天共用一份）。
         *  审计批 5：派生客户端加 callTimeout 封顶单请求总时长，
         *  共享原客户端连接池/代理/DNS，不改其 20 秒分项超时。 */
        private String fetchBody(String url, long timeoutMs) {
            try {
                okhttp3.OkHttpClient client = OkGoHelper.getDefaultClient();
                if (client == null) client = com.github.catvod.net.OkHttp.client();
                if (client == null) {
                    lastFetchInfo = "无客户端";
                    return "";
                }
                client = client.newBuilder()
                        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                        .build();
                return executeBody(client, url);
            } catch (Throwable th) {
                lastFetchInfo = fetchFailInfo(th);
                return "";
            }
        }

        /** 系统 DNS 直连下载：绕开接口代理规则/hosts/DoH 的安装状态差异 */
        private String fetchBodyDirect(String url, long timeoutMs) {
            try {
                okhttp3.OkHttpClient client = new okhttp3.OkHttpClient.Builder()
                        .dns(okhttp3.Dns.SYSTEM)
                        .proxy(java.net.Proxy.NO_PROXY)
                        .connectTimeout(5, TimeUnit.SECONDS)
                        .readTimeout(7, TimeUnit.SECONDS)
                        .writeTimeout(7, TimeUnit.SECONDS)
                        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                        .build();
                return executeBody(client, url);
            } catch (Throwable th) {
                lastFetchInfo = fetchFailInfo(th);
                return "";
            }
        }

        private String fetchFailInfo(Throwable th) {
            String name = th.getClass().getSimpleName();
            return name.contains("Interrupted") || name.contains("Timeout")
                    ? "超时" : "异常" + name;
        }

        private String executeBody(okhttp3.OkHttpClient client, String url)
                throws java.io.IOException {
            okhttp3.Call call = client.newCall(
                    new okhttp3.Request.Builder().url(url).build());
            token.add(call);
            try (okhttp3.Response resp = call.execute()) {
                if (resp.body() == null) {
                    lastFetchInfo = resp.code() + "/0字";
                    return "";
                }
                // 流式限长读：旧版 resp.body().string() 无上限，
                // 异常大正文直接 OOM，且大正文进会话/落盘缓存后
                // 每台重复解析毒化后续节目单。超限整份丢弃。
                byte[] bytes = readCapped(resp.body().byteStream(),
                        bodyCapBytes());
                if (bytes == null) {
                    lastFetchInfo = resp.code() + "/正文超限";
                    return "";
                }
                String body = new String(bytes, "UTF-8");
                lastFetchInfo = resp.code() + "/" + body.length() + "字";
                return resp.code() == 200 ? body : "";
            } finally {
                token.remove(call);
            }
        }

        /** 限长读流：超过 cap 返回 null（不把超限正文留在内存） */
        private byte[] readCapped(java.io.InputStream in, long cap)
                throws java.io.IOException {
            java.io.ByteArrayOutputStream out =
                    new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > cap) return null;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }

        /** 轨迹结构化（APTV 调试件）：来源标签 主机 耗时 条数
         *  [状态] [缓存:落盘命中/落盘写入/会话命中] [匹配:字段]
         *  够条数标成功源，结果行再点名。 */
        private void appendTrace(String label, String url, long ms, int count) {
            if (trace.length() > 0) trace.append('\n');
            trace.append(label)
                    .append(' ').append(hostOf(url)).append(' ')
                    .append(ms).append("ms ").append(count).append('条');
            if (!lastFetchInfo.isEmpty()) {
                trace.append(' ').append(lastFetchInfo);
                lastFetchInfo = "";
            }
            if (!lastCacheStatus.isEmpty()) {
                trace.append(" 缓存:").append(lastCacheStatus);
                lastCacheStatus = "";
            }
            if (!lastMatch.isEmpty()) {
                trace.append(" 匹配:").append(lastMatch);
                lastMatch = "";
            }
            if (count >= MIN_DAY_PROGRAMS) {
                trace.append(" 成功源");
                if (successSource.isEmpty()) {
                    successSource = label + " " + hostOf(url);
                }
            }
        }

        private void appendTraceNote(String note) {
            if (trace.length() > 0) trace.append('\n');
            trace.append(note);
        }

        private void publishTrace(List<Program> today) {
            StringBuilder sb = new StringBuilder(trace);
            if (sb.length() > 0) sb.append('\n');
            sb.append("结果：").append(today.isEmpty()
                    ? "无节目单" : "共" + today.size() + "条");
            if (!successSource.isEmpty()) {
                sb.append(" 成功源:").append(successSource);
            }
            // 代理规则只来自点播接口配置的 proxy 数组；0 条就是直连，
            // 默认源按电视出口回 204 空（手机开 VPN 换出口能出）。
            try {
                int proxyCount = OkGoHelper.proxySelector().getProxy().size();
                sb.append(" 代理规则").append(proxyCount).append('条');
            } catch (Throwable e) { Ui.logIgnored("epgProxyCount", e); }
            token.debugText = sb.toString();
            Log.i("LiveEpg", "EPG轨迹 " + channelName + "\n" + token.debugText);
        }
    }

    // ---- 落盘缓存（APTV 件 1）：整份 XMLTV / 逐日 JSON 按 URL 哈希存
    // cacheDir/epg，重启先读落盘；只存成功正文，总量封顶删最旧 ----

    private static File diskFile(String url) {
        File dir = diskCacheDir;
        if (dir == null || url == null) return null;
        try {
            java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(url.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return new File(dir, sb.toString() + ".epg");
        } catch (Throwable th) {
            return null;
        }
    }

    /** 读落盘正文并验保鲜：XML 整份须含今天节目且 36 小时内；
     *  逐日 JSON 过去日期 7 天、今天 2 小时；其余 2 小时。 */
    private static final Pattern DISK_DATE_PATTERN =
            Pattern.compile("date=(\\d{4}-\\d{2}-\\d{2})");

    private static String readDiskBody(String url) {
        return readDiskBody(url, false);
    }

    private static String readDiskBody(String url, boolean relaxed) {
        File file = diskFile(url);
        if (file == null) return null;
        synchronized (DISK_LOCK) {
            try {
                if (!file.isFile() || file.length() <= 0) return null;
                long cap = relaxed ? relaxedBodyCapBytes() : bodyCapBytes();
                if (file.length() > cap) {
                    // 超限毒文件删掉：留着每次读都白判一遍还占总量
                    // （保底读只删超 16MB 的，10-16MB 留着出单）
                    file.delete();
                    return null;
                }
                long age = System.currentTimeMillis() - file.lastModified();
                if (age < 0) age = 0;
                byte[] bytes = new byte[(int) file.length()];
                try (FileInputStream in = new FileInputStream(file)) {
                    int off = 0;
                    while (off < bytes.length) {
                        int n = in.read(bytes, off, bytes.length - off);
                        if (n < 0) break;
                        off += n;
                    }
                    if (off < bytes.length) return null;
                }
                String body = new String(bytes, "UTF-8");
                if (body.contains("<programme")) {
                    SimpleDateFormat f =
                            new SimpleDateFormat("yyyyMMdd", Locale.getDefault());
                    f.setTimeZone(GMT8);
                    String today = f.format(new Date());
                    boolean hasToday = body.contains("\"" + today)
                            || body.contains("'" + today);
                    if (!hasToday || age > 36L * 60 * 60 * 1000) return null;
                    return body;
                }
                String day = null;
                java.util.regex.Matcher m = DISK_DATE_PATTERN.matcher(url);
                if (m.find()) day = m.group(1);
                SimpleDateFormat f =
                        new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
                f.setTimeZone(GMT8);
                String today = f.format(new Date());
                long ttl = day != null && day.compareTo(today) < 0
                        ? 7L * 24 * 60 * 60 * 1000 : 2L * 60 * 60 * 1000;
                if (age > ttl) return null;
                return body;
            } catch (Throwable th) {
                return null;
            }
        }
    }

    /** 写落盘：tmp+改名防半截文件；总量超 32MB 删最旧。成功返回 true。 */
    private static boolean writeDiskBody(String url, String body) {
        return writeDiskBody(url, body, bodyCapBytes());
    }

    private static boolean writeDiskBody(String url, String body, long capBytes) {
        File file = diskFile(url);
        if (file == null || body == null || body.isEmpty()) return false;
        // 按字节判：旧版按字符数，中文正文落盘可达上限 3 倍，
        // 写进去读不出来（读侧按字节拒）还挤掉正常缓存
        byte[] bodyBytes;
        try { bodyBytes = body.getBytes("UTF-8"); }
        catch (Throwable th) { return false; }
        if (bodyBytes.length > capBytes) return false;
        String trim = body.trim();
        if (!body.contains("<programme") && !trim.startsWith("{")) return false;
        synchronized (DISK_LOCK) {
            try {
                File dir = file.getParentFile();
                if (dir != null && !dir.exists()) dir.mkdirs();
                File tmp = new File(dir, file.getName() + "."
                        + Thread.currentThread().getId() + "."
                        + System.nanoTime() + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(bodyBytes);
                }
                if (file.exists()) file.delete();
                if (!tmp.renameTo(file)) {
                    tmp.delete();
                    return false;
                }
                pruneDiskCache(dir, file);
                return true;
            } catch (Throwable th) {
                return false;
            }
        }
    }

    private static void pruneDiskCache(File dir, File keep) {
        try {
            File[] files = dir == null ? null : dir.listFiles();
            if (files == null) return;
            long total = 0;
            List<File> list = new ArrayList<>();
            for (File f : files) {
                if (f.isFile() && f.getName().endsWith(".epg")) {
                    list.add(f);
                    total += f.length();
                }
            }
            Collections.sort(list,
                    (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (File f : list) {
                if (total <= DISK_MAX_BYTES) break;
                if (f.equals(keep)) continue;
                total -= f.length();
                f.delete();
            }
        } catch (Throwable e) { Ui.logIgnored("epgPruneDisk", e); }
    }

    private static boolean isTemplate(String address) {
        return address.contains("{name}") || address.contains("{date}");
    }

    /** 结果缓存键：台名+tag+tvg-id+tvg-name 全身份（同名异台
     *  不串单）+ 带年日期（yyyy-MM-dd，GMT+8 与节目单切片
     *  同口径；旧版 MM-dd 默认时区，跨年/午夜/异时区都串）
     *  + 源队列签名。各段带长度防拼接撞键。 */
    private static String cacheKey(String channelName, String tagName,
                                   String tvgId, String tvgName,
                                   String sourceSig, Date day) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
        f.setTimeZone(GMT8);
        StringBuilder sb = new StringBuilder();
        for (String part : new String[]{channelName, tagName, tvgId, tvgName}) {
            String v = part == null ? "" : part.trim();
            sb.append(v.length()).append(':').append(v).append('|');
        }
        return sb.append(f.format(day == null ? new Date() : day))
                .append('_').append(sourceSig).toString();
    }

    private static List<String> queryNames(String channelName, String tagName,
                                           String tvgName) {
        List<String> list = new ArrayList<>();
        addName(list, tagName);
        addName(list, tvgName);
        addName(list, normalize(firstPart(channelName)));
        addName(list, firstPart(channelName));
        addName(list, channelName);
        if (list.isEmpty()) list.add("");
        return list;
    }

    private static void addName(List<String> list, String v) {
        String t = v == null ? "" : v.trim();
        if (!t.isEmpty() && !list.contains(t)) list.add(t);
    }

    private static String buildUrl(String address, String name, Date date) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
        f.setTimeZone(GMT8);
        String day = f.format(date);
        if (address.contains("{name}") || address.contains("{date}")) {
            return address.replace("{name}", encode(name)).replace("{date}", day);
        }
        if (address.toLowerCase(Locale.ROOT).split("\\?", 2)[0].endsWith(".xml")) {
            return address;
        }
        return address + (address.contains("?") ? "&" : "?")
                + "ch=" + encode(name) + "&date=" + day;
    }

    private static List<Program> parseJson(String response, Date date) {
        List<Program> list = new ArrayList<>();
        JSONObject obj;
        try { obj = new JSONObject(response); } catch (Throwable th) { return list; }
        String channelName = obj.optString("channel_name", obj.optString("channel", ""));
        if (unavailable(channelName)) return list;
        JSONArray array = findArray(obj);
        if (array == null) return list;
        // 格式化器整份只建一次复用
        List<SimpleDateFormat> formats = new ArrayList<>();
        for (String pattern : new String[]{"yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm",
                "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm"}) {
            SimpleDateFormat f = new SimpleDateFormat(pattern, Locale.getDefault());
            f.setTimeZone(GMT8);
            f.setLenient(false);
            formats.add(f);
        }
        SimpleDateFormat dayF = new SimpleDateFormat("yyyy-MM-dd", Locale.getDefault());
        dayF.setTimeZone(GMT8);
        String dayPrefix = dayF.format(date);
        for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item == null) continue;
            String title = item.optString("title", item.optString("name", ""))
                    .replace(" --免费使用", "").replace("--免费使用", "").trim();
            if (title.isEmpty() || unavailable(title)) continue;
            Long start = parseJsonDate(dayPrefix, formats,
                    firstNonEmpty(item, "start", "start_time", "starttime"));
            Long end = parseJsonDate(dayPrefix, formats,
                    firstNonEmpty(item, "end", "end_time", "endtime"));
            if (start == null || end == null) continue;
            if (end <= start) end += TimeUnit.DAYS.toMillis(1);
            list.add(new Program(title, start, end));
        }
        return list;
    }

    private static String firstNonEmpty(JSONObject obj, String... keys) {
        for (String k : keys) {
            String v = obj.optString(k, "");
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    private static JSONArray findArray(JSONObject obj) {
        JSONArray a = obj.optJSONArray("epg_data");
        if (a != null) return a;
        a = obj.optJSONArray("data");
        if (a != null) return a;
        a = obj.optJSONArray("list");
        if (a != null) return a;
        JSONObject data = obj.optJSONObject("data");
        if (data != null) {
            a = data.optJSONArray("epg_data");
            if (a != null) return a;
            return data.optJSONArray("list");
        }
        return null;
    }

    /** formats 前两个解析带日期文本，后两个解析补上 dayPrefix 的纯时间文本 */
    private static Long parseJsonDate(String dayPrefix, List<SimpleDateFormat> formats,
                                      String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return null;
        if (t.contains("-")) {
            for (int i = 0; i < 2; i++) {
                try { return formats.get(i).parse(t).getTime(); }
                catch (Throwable ignored) { /* 此格式不合，试下一种 */ }
            }
        } else {
            for (int i = 2; i < 4; i++) {
                try { return formats.get(i).parse(dayPrefix + " " + t).getTime(); }
                catch (Throwable ignored) { /* 此格式不合，试下一种 */ }
            }
        }
        return null;
    }

    private static boolean unavailable(String text) {
        return text != null && (text.contains("未提供") || text.contains("暂无"));
    }

    /** 整份 XMLTV 一次解析出该频道全部日期的节目，会话内缓存后按天切片 */
    private static List<Program> parseXmlAll(String xml, String tagName,
                                             String tvgId, Set<String> matchTargets,
                                             String[] matchOut) {
        List<Program> list = new ArrayList<>();
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setIgnoringComments(true);
            factory.setCoalescing(true);
            try {
                factory.setFeature(
                        "http://xml.org/sax/features/external-general-entities", false);
                factory.setFeature(
                        "http://xml.org/sax/features/external-parameter-entities", false);
                factory.setFeature(
                        "http://apache.org/xml/features/nonvalidating/load-external-dtd",
                        false);
            } catch (Throwable ignored) { /* 解析器不支持此 feature，entityResolver 已兜底 */ }
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) ->
                    new InputSource(new StringReader("")));
            org.w3c.dom.Document doc =
                    builder.parse(new InputSource(new StringReader(xml)));
            Set<String> ids = new HashSet<>();
            NodeList channels = doc.getElementsByTagName("channel");
            for (int i = 0; i < channels.getLength(); i++) {
                if (!(channels.item(i) instanceof Element)) continue;
                Element el = (Element) channels.item(i);
                String id = el.getAttribute("id");
                if (tvgId != null && !tvgId.isEmpty() && (tvgId.equals(id)
                        || normalize(tvgId).equals(normalize(id)))) {
                    ids.add(id);
                    if (matchOut != null && matchOut[0] == null) {
                        matchOut[0] = "tvg-id=" + tvgId;
                    }
                    continue;
                }
                if (matchTargets.contains(normalize(id))) {
                    ids.add(id);
                    if (matchOut != null && matchOut[0] == null) {
                        matchOut[0] = "id=" + id;
                    }
                    continue;
                }
                NodeList names = el.getElementsByTagName("display-name");
                for (int j = 0; j < names.getLength(); j++) {
                    String dn = names.item(j).getTextContent();
                    if (matchTargets.contains(normalize(dn))) {
                        ids.add(id);
                        if (matchOut != null && matchOut[0] == null) {
                            matchOut[0] = "display-name=" + (dn == null ? "" : dn.trim());
                        }
                        break;
                    }
                }
            }
            SimpleDateFormat withZone =
                    new SimpleDateFormat("yyyyMMddHHmmss Z", Locale.getDefault());
            SimpleDateFormat plain =
                    new SimpleDateFormat("yyyyMMddHHmmss", Locale.getDefault());
            plain.setTimeZone(GMT8);
            NodeList programmes = doc.getElementsByTagName("programme");
            for (int i = 0; i < programmes.getLength(); i++) {
                if (!(programmes.item(i) instanceof Element)) continue;
                Element el = (Element) programmes.item(i);
                String channel = el.getAttribute("channel");
                if (!ids.contains(channel)
                        && !matchTargets.contains(normalize(channel))
                        && !(tvgId != null && !tvgId.isEmpty()
                                && tvgId.equals(channel))) continue;
                Long start = parseXmlDate(el.getAttribute("start"), withZone, plain);
                Long end = parseXmlDate(el.getAttribute("stop"), withZone, plain);
                if (start == null || end == null || end <= start) continue;
                NodeList titles = el.getElementsByTagName("title");
                String title = titles.getLength() > 0
                        ? titles.item(0).getTextContent() : "";
                list.add(new Program(title == null ? "" : title, start, end));
            }
        } catch (Throwable e) { Ui.logIgnored("epgParseXmlAll", e); }
        Collections.sort(list, (a, b) -> Long.compare(a.start, b.start));
        return list;
    }

    private static Long parseXmlDate(String text, SimpleDateFormat withZone,
                                     SimpleDateFormat plain) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return null;
        try { return withZone.parse(t).getTime(); } catch (Throwable ignored) { /* 此格式不合，试下一种/放弃 */ }
        try { return plain.parse(t).getTime(); } catch (Throwable ignored) { /* 此格式不合，试下一种/放弃 */ }
        return null;
    }

    private static String firstPart(String str) {
        if (str == null) return "";
        int i = str.indexOf(' ');
        return i >= 0 ? str.substring(0, i) : str;
    }

    static String normalize(String name) {
        if (name == null) return "";
        String trim = name.trim();
        String compact = trim.replace("-", "").replace(" ", "");
        java.util.regex.Matcher m = CCTV.matcher(compact);
        if (m.matches()) return m.group(1).toUpperCase(Locale.ROOT);
        if (compact.toUpperCase(Locale.ROOT).startsWith("CCTV")) {
            return compact.toUpperCase(Locale.ROOT);
        }
        return trim;
    }

    private static String encode(String value) {
        try { return URLEncoder.encode(value, "UTF-8").replace("+", "%20"); }
        catch (Throwable th) { return value; }
    }

    /** 轨迹只露主机名，不露完整 URL 防自填源 token 外泄 */
    private static String hostOf(String url) {
        if (url == null || url.trim().isEmpty()) return "未知主机";
        String s = url.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int end = s.length();
        for (char c : new char[]{'/', '?', '#'}) {
            int i = s.indexOf(c);
            if (i >= 0 && i < end) end = i;
        }
        s = s.substring(0, end);
        int at = s.lastIndexOf('@');
        if (at >= 0) s = s.substring(at + 1);
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close > 0) s = s.substring(1, close);
        } else {
            int colon = s.indexOf(':');
            if (colon >= 0) s = s.substring(0, colon);
        }
        return s.isEmpty() ? "未知主机" : s;
    }

    /** 「正在播 xx（HH:mm–HH:mm）· 接下来 yy HH:mm」，没有节目返回空串。 */
    static String nowNextText(List<Program> programs) {
        if (programs == null || programs.isEmpty()) return "";
        long now = System.currentTimeMillis();
        SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.getDefault());
        hm.setTimeZone(GMT8);
        Program current = null;
        Program next = null;
        for (Program p : programs) {
            if (p.start <= now && now < p.stop) current = p;
            if (p.start > now && next == null) next = p;
        }
        StringBuilder sb = new StringBuilder();
        if (current != null) {
            sb.append("正在播 ").append(current.title)
                    .append("（").append(hm.format(new Date(current.start)))
                    .append("–").append(hm.format(new Date(current.stop))).append("）");
        }
        if (next != null) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("接下来 ").append(next.title)
                    .append(" ").append(hm.format(new Date(next.start)));
        }
        return sb.toString();
    }
}
