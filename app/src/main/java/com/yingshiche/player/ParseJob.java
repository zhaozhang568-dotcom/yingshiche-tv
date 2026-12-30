package com.yingshiche.player;

import android.app.Activity;
import android.os.Handler;
import android.text.TextUtils;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.ParseBean;
import com.github.tvbox.osc.util.DefaultConfig;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * 解析管线（按默影视 ParseJob 行为重写）：
 * 判定 needParse = parse==1 || jx==1；
 *      shouldUseParse = playUrl 为空且 flag 在接口配置 flags 里，或 jx==1。
 *      playUrl 是 json:/parse: 指定解析器时按指定走。
 * 执行 普通解析单发 15 秒超时，默认解析器 = 配置存名匹配
 *      （ApiConfig 按接口隔离存名），否则 parses[0]；
 *      只有 type3 聚合/type4 超级解析竞速（Demo 等占位名永不进 URL）：JSON 并发 + Web 串行，
 *      首胜只回调一次，整体 90 秒，url 长度大于 40 才算成功
 *      （本地 proxy 短地址例外）。
 *      needParse 但不 shouldUseParse 时走网页解析/嗅探页面本身，
 *      不拿默认解析器乱试。
 * 失败 停当前线路报错，不自动换解析器/换源/换线/切内核；
 *      换靠手动选线路、手动刷新重解析、手动切内核。
 */
public final class ParseJob {

    private static final int TIMEOUT_DEF_SEC = 15;
    private static final int TIMEOUT_SUPER_SEC = 90;

    private static final ExecutorService POOL = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "parse-job");
        t.setDaemon(true);
        return t;
    });

    private ParseJob() {}

    /** 一次解析请求的独立取消令牌。 */
    public static final class Token {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile Runnable cancelAction;

        public boolean cancelled() { return cancelled.get(); }

        void setCancelAction(Runnable action) {
            cancelAction = action;
            if (cancelled.get() && action != null) {
                try { action.run(); } catch (Throwable ignored) {}
            }
        }

        public void cancel() {
            if (!cancelled.compareAndSet(false, true)) return;
            Runnable action = cancelAction;
            if (action != null) {
                try { action.run(); } catch (Throwable ignored) {}
            }
        }
    }

    public interface Callback {
        void onDone(PlaySpec spec, String error, boolean webPage);
    }

    public interface StageListener {
        void onStage(String stage);
    }

    public static boolean needParse(JSONObject result) {
        return result != null
                && (result.optInt("parse", 0) == 1 || result.optInt("jx", 0) == 1);
    }

    public static boolean shouldUseParse(JSONObject result) {
        if (result == null) return false;
        if (result.optInt("jx", 0) == 1) return true;
        String playUrl = result.optString("playUrl", "").trim();
        if (!playUrl.isEmpty()) return false;
        String flag = result.optString("flag", "");
        if (TextUtils.isEmpty(flag)) return false;
        try {
            List<String> flags = ApiConfig.get().getVipParseFlags();
            return flags != null && flags.contains(flag);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 默认解析器：配置存名匹配（ApiConfig 已按接口隔离），否则 parses[0]。 */
    static ParseBean defaultParser() {
        try {
            ParseBean stored = ApiConfig.get().getDefaultParse();
            if (stored != null) return stored;
            List<ParseBean> parses = ApiConfig.get().getParseBeanList();
            if (parses != null && !parses.isEmpty()) return parses.get(0);
        } catch (Throwable ignored) {}
        return null;
    }

    static List<ParseBean> allParsers() {
        try {
            List<ParseBean> parses = ApiConfig.get().getParseBeanList();
            if (parses != null) return new ArrayList<>(parses);
        } catch (Throwable ignored) {}
        return new ArrayList<>();
    }

    public static void resolve(Activity activity, Handler main, Token token,
                               String sourceKey, JSONObject result,
                               String preferredQuality, boolean interactive,
                               StageListener stage, Callback cb) {
        Job job = new Job(activity, main, token, sourceKey, result,
                preferredQuality, interactive, stage, cb);
        job.start();
    }

    private static final class Job {
        private final Activity activity;
        private final Handler main;
        private final Token token;
        private final String sourceKey;
        private final JSONObject result;
        private final String preferredQuality;
        private final boolean interactive;
        private final StageListener stage;
        private final Callback cb;
        private final AtomicBoolean done = new AtomicBoolean(false);
        private final Map<String, String> sourceHeaders;
        private final String pageUrl;
        private final String flag;
        private final String click;

        Job(Activity activity, Handler main, Token token, String sourceKey,
            JSONObject result, String preferredQuality, boolean interactive,
            StageListener stage, Callback cb) {
            this.activity = activity;
            this.main = main;
            this.token = token;
            this.sourceKey = sourceKey;
            this.result = result;
            this.preferredQuality = preferredQuality;
            this.interactive = interactive;
            this.stage = stage;
            this.cb = cb;
            this.sourceHeaders = PlaySpec.headersOf(result);
            this.pageUrl = pickUrl(result);
            this.flag = result == null ? "" : result.optString("flag", "");
            this.click = result == null ? "" : result.optString("click", "");
        }

        void start() {
            if (result == null || pageUrl.isEmpty()) {
                fail("没拿到播放地址，换线路试试", false);
                return;
            }
            String playUrl = result.optString("playUrl", "").trim();
            boolean specified = playUrl.startsWith("json:")
                    || playUrl.startsWith("parse:");
            if (!specified && !needParse(result) && !shouldUseParse(result)
                    && (playUrl.isEmpty() || playUrl.contains("://"))) {
                // 直连：真地址 = playUrl 前缀 + url，源 headers 一份
                PlaySpec spec = baseSpec();
                spec.url = normalize(playUrl + pageUrl);
                spec.setHeaders(PlaySpec.finalizeHeaders(sourceHeaders));
                finishFromResult(spec);
                return;
            }
            if (playUrl.startsWith("json:")) {
                String rest = playUrl.substring("json:".length()).trim();
                if (isHttpUrl(rest)) {
                    stage("json");
                    jsonSingle(rest, TIMEOUT_DEF_SEC);
                } else {
                    // json: 后面是解析器名（如 json:Demo 聚合占位）：
                    // 按名找解析器走其类型，名字本身绝不拼进 URL
                    ParseBean named = parserByName(rest);
                    if (named != null) runParser(named);
                    else fail("未找到指定解析器：" + rest, false);
                }
                return;
            }
            if (playUrl.startsWith("parse:")) {
                String want = playUrl.substring("parse:".length()).trim();
                ParseBean named = parserByName(want);
                if (named != null) {
                    runParser(named);
                    return;
                }
                fail("未找到指定解析器：" + want, false);
                return;
            }
            if (!playUrl.isEmpty() && !isHttpUrl(playUrl)) {
                // 源 playUrl 是裸解析器名/聚合占位（如 Demo）：
                // 按名走解析器类型，名字不当前缀拼地址
                ParseBean named = parserByName(playUrl);
                if (named != null) {
                    runParser(named);
                    return;
                }
            }
            if (shouldUseParse(result)) {
                ParseBean parser = defaultParser();
                if (parser == null) {
                    // 接口没配解析器：空则 playUrl 当 Web 解析/嗅探页面
                    if (isHttpUrl(playUrl)) web(playUrl + pageUrl);
                    else web(pageUrl);
                    return;
                }
                runParser(parser);
                return;
            }
            // needParse 但不 shouldUseParse：网页解析（playUrl 前缀+页面），
            // 前缀为空嗅探页面本身
            web(isHttpUrl(playUrl) ? playUrl + pageUrl : pageUrl);
        }

        private void runParser(ParseBean parser) {
            // type3 聚合（接口常配 name/url 都是 Demo 占位）与
            // type4 超级解析同走竞速，占位名/占位 url 永不拼进请求
            if (parser.getType() == 3 || parser.getType() == 4
                    || !isHttpUrl(parser.mixUrl())) {
                if (parser.getType() == 3 || parser.getType() == 4) {
                    superParse();
                } else {
                    fail("解析器地址无效：" + parser.getName(), false);
                }
            } else if (parser.getType() == 0) {
                web(parser.mixUrl() + pageUrl, parser.getClick());
            } else {
                stage("json");
                jsonSingle(parser.mixUrl(), TIMEOUT_DEF_SEC);
            }
        }

        private ParseBean parserByName(String name) {
            if (name == null || name.isEmpty()) return null;
            for (ParseBean bean : allParsers())
                if (name.equals(bean.getName())) return bean;
            return null;
        }

        /** type4 超级解析：JSON 并发 + Web 串行，首胜一次，整体 90 秒。 */
        private void superParse() {
            stage("json");
            List<ParseBean> jsonParsers = new ArrayList<>();
            List<WebSniff.Candidate> webCandidates = new ArrayList<>();
            for (ParseBean bean : allParsers()) {
                if (bean.getType() == 3 || bean.getType() == 4) continue;
                if (!isHttpUrl(bean.mixUrl())) continue;
                if (bean.getType() == 0) {
                    webCandidates.add(new WebSniff.Candidate(
                            bean.mixUrl() + pageUrl, sourceHeaders, bean.getClick()));
                } else {
                    jsonParsers.add(bean);
                }
            }
            long deadline = System.currentTimeMillis() + TIMEOUT_SUPER_SEC * 1000L;
            if (jsonParsers.isEmpty() && webCandidates.isEmpty()) {
                fail("接口未配置解析器，无法解析", false);
                return;
            }
            if (jsonParsers.isEmpty()) {
                webCandidates(webCandidates, deadline);
                return;
            }
            AtomicBoolean jsonDone = new AtomicBoolean(false);
            java.util.concurrent.atomic.AtomicInteger remaining =
                    new java.util.concurrent.atomic.AtomicInteger(jsonParsers.size());
            for (ParseBean bean : jsonParsers) {
                POOL.execute(() -> {
                    JSONObject parsed = null;
                    try {
                        parsed = requestJson(bean.mixUrl(), TIMEOUT_SUPER_SEC);
                    } catch (Throwable ignored) {}
                    if (done.get() || token.cancelled()) return;
                    if (parsed != null && acceptParsed(parsed)) return;
                    if (remaining.decrementAndGet() == 0
                            && jsonDone.compareAndSet(false, true)
                            && !done.get() && !token.cancelled()) {
                        if (!webCandidates.isEmpty()
                                && System.currentTimeMillis() < deadline) {
                            main.post(() -> {
                                stage("sniff");
                                webCandidates(webCandidates, deadline);
                            });
                        } else {
                            fail("解析失败，换线路或按刷新重试", false);
                        }
                    }
                });
            }
            // 整体 90 秒兜底
            main.postDelayed(() -> {
                if (!done.get() && !token.cancelled())
                    fail("解析超时，换线路或按刷新重试", false);
            }, TIMEOUT_SUPER_SEC * 1000L);
        }

        private void jsonSingle(String parserUrl, int timeoutSec) {
            POOL.execute(() -> {
                JSONObject parsed = null;
                String error = "";
                try {
                    parsed = requestJson(parserUrl, timeoutSec);
                } catch (Throwable t) {
                    error = t.getMessage() == null ? "" : t.getMessage();
                }
                if (done.get() || token.cancelled()) return;
                if (parsed != null && acceptParsed(parsed)) return;
                fail(error.isEmpty() ? "解析失败，换线路或按刷新重试"
                        : "解析失败：" + error, false);
            });
        }

        private JSONObject requestJson(String parserUrl, int timeoutSec)
                throws Exception {
            if (!isHttpUrl(parserUrl))
                throw new java.io.IOException("解析器地址无效");
            String target = parserUrl + pageUrl;
            OkHttpClient client = new OkHttpClient.Builder()
                    .connectTimeout(timeoutSec, TimeUnit.SECONDS)
                    .readTimeout(timeoutSec, TimeUnit.SECONDS)
                    .writeTimeout(timeoutSec, TimeUnit.SECONDS)
                    .build();
            Request.Builder builder = new Request.Builder().url(target);
            for (Map.Entry<String, String> e
                    : PlaySpec.finalizeHeaders(sourceHeaders).entrySet()) {
                if (e.getKey().equalsIgnoreCase(PlaySpec.HEADER_FORMAT)) continue;
                try { builder.header(e.getKey(), e.getValue()); }
                catch (Throwable ignored) {}
            }
            try (Response response = client.newCall(builder.build()).execute()) {
                if (!response.isSuccessful() || response.body() == null)
                    throw new java.io.IOException("HTTP " + response.code());
                String text = response.body().string().trim();
                int start = text.indexOf('{');
                int end = text.lastIndexOf('}');
                if (start < 0 || end <= start)
                    throw new java.io.IOException("解析返回不是 JSON");
                return new JSONObject(text.substring(start, end + 1));
            }
        }

        /** 解析成功判定：url 长度大于 40 且不等于页面地址；本地 proxy 短地址例外。 */
        private boolean acceptParsed(JSONObject parsed) {
            String url = pickUrl(parsed);
            if (url.isEmpty() || url.equals(pageUrl)) return false;
            if (url.length() <= 40 && !PlaySpec.isLocalProxy(url)) return false;
            PlaySpec spec = baseSpec();
            spec.url = normalize(url);
            Map<String, String> winner = PlaySpec.headersOf(parsed);
            // 赢家 headers 一份；赢家为空才回源一份，绝不合并
            spec.setHeaders(PlaySpec.finalizeHeaders(
                    winner.isEmpty() ? sourceHeaders : winner));
            spec.readQualities(parsed, preferredQuality);
            spec.readSubsAndDanmaku(parsed);
            if (spec.subs.isEmpty() && spec.danmakuUrl.isEmpty())
                spec.readSubsAndDanmaku(result);
            finish(spec);
            return true;
        }

        private void web(String target) {
            web(target, click);
        }

        private void web(String target, String clickValue) {
            stage("sniff");
            List<WebSniff.Candidate> candidates = new ArrayList<>();
            candidates.add(new WebSniff.Candidate(target, sourceHeaders,
                    clickValue == null || clickValue.isEmpty() ? click : clickValue));
            webCandidates(candidates, 0);
        }

        private void webCandidates(List<WebSniff.Candidate> candidates,
                                   long deadlineMs) {
            Runnable cancel = WebSniff.sniffCandidates(activity, candidates,
                    sourceKey, interactive, (url, headers, error) -> {
                        if (done.get() || token.cancelled()) return;
                        if (url != null && !url.isEmpty()) {
                            PlaySpec spec = baseSpec();
                            spec.url = normalize(url);
                            Map<String, String> merged = new LinkedHashMap<>();
                            if (headers != null) merged.putAll(headers);
                            // 嗅探没带回的源 Referer/Cookie 不残留到赢家：
                            // 只用嗅探一份，UA 播放层保底
                            spec.setHeaders(PlaySpec.finalizeHeaders(merged));
                            finishFromResult(spec);
                        } else {
                            fail(error == null || error.isEmpty()
                                    ? "网页嗅探没拿到播放地址，换一条线路"
                                    : error, true);
                        }
                    }, deadlineMs);
            token.setCancelAction(cancel);
        }

        private PlaySpec baseSpec() {
            PlaySpec spec = new PlaySpec();
            spec.readSubsAndDanmaku(result);
            return spec;
        }

        private void finishFromResult(PlaySpec spec) {
            spec.readQualities(result, preferredQuality);
            if (!spec.qualities.isEmpty()
                    && spec.qualityIndex < spec.qualities.size()) {
                PlaySpec.Quality q = spec.qualities.get(spec.qualityIndex);
                // 画质档地址优先于裸 url（成对数组场景）
                if (result.opt("url") instanceof JSONArray) {
                    spec.url = normalize(q.url);
                    if (!q.headers.isEmpty())
                        spec.setHeaders(PlaySpec.finalizeHeaders(q.headers));
                }
            }
            finish(spec);
        }

        private void finish(PlaySpec spec) {
            if (!done.compareAndSet(false, true)) return;
            if (token.cancelled()) return;
            main.post(() -> {
                if (!token.cancelled()) cb.onDone(spec, "", false);
            });
        }

        private void fail(String error, boolean webPage) {
            if (!done.compareAndSet(false, true)) return;
            if (token.cancelled()) return;
            main.post(() -> {
                if (!token.cancelled()) cb.onDone(null, error, webPage);
            });
        }

        private void stage(String name) {
            if (stage != null) main.post(() -> stage.onStage(name));
        }
    }

    /** 解析器地址必须是真 http(s) 地址，名字/type/占位不进 URL。 */
    static boolean isHttpUrl(String url) {
        if (url == null) return false;
        String u = url.trim();
        return u.startsWith("http://") || u.startsWith("https://");
    }

    private static String pickUrl(JSONObject obj) {
        if (obj == null) return "";
        Object raw = obj.opt("url");
        if (raw instanceof JSONArray) {
            JSONArray paired = (JSONArray) raw;
            return paired.length() >= 2 ? paired.optString(1, "").trim() : "";
        }
        String url = obj.optString("url", "").trim();
        if (url.isEmpty()) url = obj.optString("playUrl", "").trim();
        return url;
    }

    private static String normalize(String url) {
        if (url == null) return "";
        String out = url.trim();
        try {
            out = DefaultConfig.checkReplaceProxy(out);
        } catch (Throwable ignored) {}
        return out;
    }
}
