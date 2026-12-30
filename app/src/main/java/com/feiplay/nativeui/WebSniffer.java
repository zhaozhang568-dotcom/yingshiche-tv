package com.feiplay.nativeui;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.net.http.SslError;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import com.github.catvod.crawler.Spider;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.WebSniffRules;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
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
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * type0 网页嗅探（照原版 A MobileWebSniffer 移植 Java 版）：
 * 隐藏 WebView 打开解析页，拦截全部请求 + 轮询 video/audio 元素，
 * 候选地址过配置规则（WebSniffRules：hosts/regex/exclude/script/click、
 * 旧版 host/rule/filter、ads）与内置媒体识别（扩展名/DefaultConfig），
 * 源爬虫声明 manualVideoCheck 时以源 isVideoFormat 为准。
 * 子播放器页（player.*https://…）再开子 WebView 深挖（上限 5 个，
 * 32 位轻量档 2 个、超时减半，见 TIMEOUT_MS/MAX_CHILDREN）。
 * Cloudflare 验证：前台起播弹验证窗让用户完成（暂停超时），
 * 后台预载直接放弃该候选。成功/失败/超时/取消都销毁全部 WebView。
 * 与 A 的一处差异：不做 Range 字节 MIME 探测，避免烧掉一次性签名页地址，
 * WebView 拦截本身能拿到媒体请求。
 */
final class WebSniffer {

    interface Callback {
        /** url 非空为成功；为空为失败，error 是给用户看的原因。主线程回调。 */
        void onResult(String url, Map<String, String> headers, String error);
    }

    /** 一个嗅探候选：type0 解析器前缀+页面地址，或裸页面地址。 */
    static final class Candidate {
        final String url;
        final Map<String, String> headers;
        final String click;

        Candidate(String url, Map<String, String> headers, String click) {
            this.url = url;
            this.headers = headers == null ? Collections.emptyMap() : headers;
            this.click = click == null ? "" : click;
        }
    }

    // 32 位轻量档嗅探降档：单候选超时 10 秒（64 位 20 秒不变），
    // 子播放器页最多再开 2 个 WebView（主+2=3 个同时，64 位主+5=6）。
    // 每个 WebView 都是整套渲染进程内存，32 位堆里 6 个并存太重；
    // 候选链顺序/规则判定不变，只是深挖面窄一点、放弃快一点。
    private static final long TIMEOUT_MS = Ui.lite32() ? 15_000L : 30_000L;
    private static final int MAX_CHILDREN = Ui.lite32() ? 2 : 5;
    private static final Set<Session> ACTIVE =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    /** 在飞的候选链（含排队等空位、还没建会话的）：cancelActive
     *  按链置 cancelled，只摘会话的话链会推进到下一候选继续嗅探。 */
    private static final Set<Chain> ACTIVE_CHAINS =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    // 32 位全局封顶：同时最多 2 条嗅探链、4 个 WebView（主+子合计）。
    // 旧版每条链各开各的，详情+预载+换源叠起来 WebView 无上限，
    // 每个都是整套渲染进程，32 位堆直接被吃满。64 位不封（照旧）。
    private static final int MAX_ACTIVE_SESSIONS_LITE = 2;
    private static final int MAX_BROWSERS_LITE = 4;
    private static final java.util.concurrent.atomic.AtomicInteger BROWSER_COUNT =
            new java.util.concurrent.atomic.AtomicInteger(0);
    /** 验证窗全局只许一个（主线程读写）：多会话各弹一个叠在一起，
     *  焦点在哪个窗都说不清。后来者排队等，有界不无限等。 */
    private static Session challengeOwner;
    /** 验证窗总时限：旧版弹窗一开超时就摘掉，用户不点取消就无限挂着，
     *  WebView 和会话永远不回收。2 分钟没完成判失败走下一候选。 */
    private static final long CHALLENGE_LIMIT_MS = 120_000L;
    private static final long CHALLENGE_WAIT_MS = 60_000L;

    private WebSniffer() {}

    /** 单次嗅探链的取消句柄：只摘自己这一轮，不误伤别的请求。 */
    private static final class Chain {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        volatile Session current;
        long waitDeadline = 0; // 32 位全局封顶时排队等空位的截止时刻
        long deadlineMs = 0;   // 整条链截止（超级解析 90 秒），0 不限
    }

    /** 依次试候选（默认解析在前由调用方排），任一成功即返回，全失败回最后错误。
     *  返回取消动作：取消后整条候选链停住、不再回调（调用方已作废这一轮）。 */
    static Runnable sniffCandidates(Activity activity, List<Candidate> candidates,
                                String sourceKey, boolean interactive, Callback cb) {
        return sniffCandidates(activity, candidates, sourceKey, interactive, cb, 0);
    }

    /** deadlineMs 为整条链截止时刻（超级解析 Web 串行整体 90 秒）。 */
    static Runnable sniffCandidates(Activity activity, List<Candidate> candidates,
                                String sourceKey, boolean interactive, Callback cb,
                                long deadlineMs) {
        List<Candidate> list = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Candidate c : candidates) {
            if (c == null || httpUrl(c.url) == null) continue;
            if (seen.add(c.url)) list.add(c);
        }
        Chain chain = new Chain();
        chain.deadlineMs = deadlineMs;
        Runnable cancel = () -> {
            ACTIVE_CHAINS.remove(chain);
            if (!chain.cancelled.compareAndSet(false, true)) return;
            Session s = chain.current;
            if (s != null) s.cancel();
        };
        if (list.isEmpty()) {
            cb.onResult(null, null, "没有可嗅探的网页地址");
            return cancel;
        }
        ACTIVE_CHAINS.add(chain);
        sniffAt(chain, activity, list, 0, sourceKey, interactive,
                (url, headers, error) -> {
                    ACTIVE_CHAINS.remove(chain);
                    cb.onResult(url, headers, error);
                }, "网页嗅探没找到视频");
        return cancel;
    }

    private static void sniffAt(Chain chain, Activity activity, List<Candidate> list,
                                int idx, String sourceKey, boolean interactive,
                                Callback cb, String lastError) {
        if (chain.cancelled.get()) return;
        if (idx >= list.size() || (chain.deadlineMs > 0
                && System.currentTimeMillis() >= chain.deadlineMs)) {
            cb.onResult(null, null, lastError);
            return;
        }
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            cb.onResult(null, null, "页面已关闭，嗅探取消");
            return;
        }
        // 32 位全局封顶：活跃链满了先排队等（最多等一条链的超时），
        // 不硬开新 WebView 叠内存；等不到就报忙，调用方走直连/换源。
        if (Ui.lite32() && ACTIVE.size() >= MAX_ACTIVE_SESSIONS_LITE) {
            long now = SystemClock.uptimeMillis();
            if (chain.waitDeadline == 0) chain.waitDeadline = now + TIMEOUT_MS;
            if (now < chain.waitDeadline) {
                new Handler(Looper.getMainLooper()).postDelayed(
                        () -> sniffAt(chain, activity, list, idx, sourceKey,
                                interactive, cb, lastError), 500);
                return;
            }
            cb.onResult(null, null, "网页嗅探忙，请稍后重试");
            return;
        }
        chain.waitDeadline = 0;
        Candidate c = list.get(idx);
        Session session = new Session(activity, sourceKey, c.click, interactive,
                (url, headers, error) -> {
                    if (chain.cancelled.get()) return;
                    if (url != null) cb.onResult(url, headers, null);
                    else sniffAt(chain, activity, list, idx + 1, sourceKey,
                            interactive, cb, error == null ? lastError : error);
                });
        chain.current = session;
        ACTIVE.add(session);
        session.start(c.url, c.headers);
    }

    /** 换集/退页时取消全部在飞嗅探，WebView 立即销毁不留后台跑。
     *  按链取消：先置每条链 cancelled 再摘当前会话，否则会话
     *  finish 回调会把链推进到下一候选，取消了还在后台继续嗅；
     *  排队等空位的链没有会话，也靠这里置 cancelled 停住。 */
    static void cancelActive() {
        for (Chain chain : new ArrayList<>(ACTIVE_CHAINS)) {
            chain.cancelled.set(true);
            ACTIVE_CHAINS.remove(chain);
            Session s = chain.current;
            if (s != null) s.cancel();
        }
        for (Session s : new ArrayList<>(ACTIVE)) s.cancel();
    }

    // ------------------------------------------------------------ 会话

    private static final class Browser {
        final WebView view;
        final String initialUrl;
        final Map<String, String> headers;
        final boolean detect;
        volatile String page;
        final Set<String> checked = ConcurrentHashMap.newKeySet();
        String userAgent = "";
        int generation = 0;
        int rulesGeneration = -1;
        boolean failed = false;
        boolean closed = false;
        AlertDialog dialog;
        Runnable automationCancel;
        long challengeWaitSince = 0;
        boolean challengeRetryScheduled = false;

        Browser(WebView view, String initialUrl, Map<String, String> headers,
                boolean detect) {
            this.view = view;
            this.initialUrl = initialUrl;
            this.headers = headers;
            this.detect = detect;
            this.page = initialUrl;
        }
    }

    private static final class Session {
        private final Activity activity;
        private final String sourceKey;
        private final String click;
        private final boolean interactive;
        private final Callback cb;
        private final WebSniffRules.Snapshot rules = WebSniffRules.snapshot();
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final List<Browser> browsers = new ArrayList<>();
        private final Set<String> children = ConcurrentHashMap.newKeySet();
        private final AtomicBoolean active = new AtomicBoolean(true);
        private final ExecutorService detectors = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "web-sniff-detector");
            t.setDaemon(true);
            return t;
        });
        private final Runnable timeout = () ->
                finish(null, null, "网页嗅探没找到视频，页面可能需要登录或验证");
        private volatile Spider spider;
        private volatile boolean spiderLoaded = false;
        private String sourceClick = "";
        private Browser pendingChallenge; // 本会话已有验证窗时排队的第二个
        private long challengeDeadlineAt = 0;
        private final Runnable challengeTimeout = () ->
                fail("网页验证超时，已跳过，请重试");
        private final java.util.concurrent.atomic.AtomicInteger detectorPending =
                new java.util.concurrent.atomic.AtomicInteger(0);

        Session(Activity activity, String sourceKey, String click,
                boolean interactive, Callback cb) {
            this.activity = activity;
            this.sourceKey = sourceKey == null ? "" : sourceKey;
            this.click = click == null ? "" : click;
            this.interactive = interactive;
            this.cb = cb;
        }

        void start(String url, Map<String, String> headers) {
            // 嗅探层 UA（照参考实现）：页面 headers 里非浏览器 UA
            // （自家播放 UA 等）剥掉，WebView 用系统浏览器 UA；
            // headers 自带浏览器 UA 才用自带的。
            Map<String, String> safe = pageHeaders(headers);
            seedCookies(url, safe);
            String ua = "";
            for (Map.Entry<String, String> e : safe.entrySet())
                if (e.getKey().equalsIgnoreCase("User-Agent")) ua = e.getValue();
            if (ua.isEmpty()) ua = systemBrowserUa(activity);
            Map<String, String> initial = playbackHeaders(url, url, url, safe,
                    Collections.emptyMap(), ua,
                    CookieManager.getInstance().getCookie(url));
            handler.postDelayed(timeout, TIMEOUT_MS);
            try {
                createBrowser(url, initial, true);
            } catch (Throwable e) {
                // 建窗中途抛错也要回收已建的窗并回调失败，不挂会话
                finish(null, null, "网页嗅探初始化失败（WebView 不可用）");
                return;
            }
            if (browsers.isEmpty())
                finish(null, null, "网页嗅探初始化失败（WebView 不可用）");
        }

        void cancel() {
            if (!active.get()) return;
            finish(null, null, "嗅探已取消");
        }

        private void finish(String url, Map<String, String> headers, String error) {
            if (!active.compareAndSet(true, false)) return;
            ACTIVE.remove(this);
            handler.removeCallbacksAndMessages(null);
            detectors.shutdownNow();
            for (Browser b : new ArrayList<>(browsers)) destroyBrowser(b);
            browsers.clear();
            cb.onResult(url, headers, error);
        }

        private void fail(String error) { finish(null, null, error); }

        /** 源爬虫（type3 且 manualVideoCheck）懒加载：探测线程里载，不挡主线程。 */
        private Spider spider() {
            if (spiderLoaded) return spider;
            synchronized (this) {
                if (spiderLoaded) return spider;
                try {
                    SourceBean source = sourceKey.isEmpty() ? null
                            : ApiConfig.get().getSource(sourceKey);
                    if (source != null) {
                        if (source.getClickSelector() != null
                                && !source.getClickSelector().trim().isEmpty())
                            sourceClick = source.getClickSelector();
                        if (source.getType() == 3) {
                            Spider loaded = ApiConfig.get().getCSP(source);
                            if (loaded != null && loaded.manualVideoCheck())
                                spider = loaded;
                        }
                    }
                } catch (Throwable ignored) {}
                spiderLoaded = true;
                return spider;
            }
        }

        private void offer(Browser browser, String candidate,
                           Map<String, String> headers, boolean media, String page) {
            if (!active.get() || mediaUrl(candidate) == null) return;
            if (rules.isAd(candidate) || rules.isExcluded(page, candidate)) return;
            if (!browser.checked.add(media + "\n" + page + "\n" + candidate)) return;
            // 探测队列封顶：页面刷几千个请求时旧版全排进无界队列，
            // 会话都结束了还在逐个判。满了先丢这一条并摘记账，
            // 轮询下次还会再报这个媒体地址，不误杀。
            int detectorCap = Ui.lite32() ? 64 : 128;
            if (detectorPending.incrementAndGet() > detectorCap) {
                detectorPending.decrementAndGet();
                browser.checked.remove(media + "\n" + page + "\n" + candidate);
                return;
            }
            try {
                detectors.execute(() -> {
                    detectorPending.decrementAndGet();
                    if (!active.get()) return;
                    boolean accepted;
                    try {
                        Spider sp = spider();
                        if (sp != null) accepted = sp.isVideoFormat(candidate);
                        else accepted = rules.isVideo(page, candidate)
                                || (allowsMediaCandidate(candidate) && (media
                                        || hasMediaExtension(candidate)
                                        || DefaultConfig.isVideoFormat(candidate)));
                    } catch (Throwable e) {
                        accepted = rules.isVideo(page, candidate)
                                || hasMediaExtension(candidate);
                    }
                    if (!accepted) return;
                    handler.post(() -> {
                        if (!active.get() || browser.failed || browser.closed) return;
                        String cookie = CookieManager.getInstance()
                                .getCookie(candidate);
                        finish(candidate, playbackHeaders(browser.initialUrl,
                                candidate, page, browser.headers, headers,
                                browser.userAgent, cookie), null);
                    });
                });
            } catch (RejectedExecutionException ignored) {
                detectorPending.decrementAndGet();
                browser.checked.remove(media + "\n" + page + "\n" + candidate);
            }
        }

        @SuppressLint("SetJavaScriptEnabled")
        private void createBrowser(String url, Map<String, String> headers,
                                   boolean detect) {
            if (!active.get()) return;
            // 32 位 WebView 总量封顶：子播放器页开不出来就少挖一层，
            // 主窗开不出来会话直接失败，不叠内存。
            if (Ui.lite32() && BROWSER_COUNT.get() >= MAX_BROWSERS_LITE) {
                if (detect) fail("网页嗅探忙，请稍后重试");
                return;
            }
            WebView view;
            try {
                view = new WebView(activity.getApplicationContext());
            } catch (Throwable e) {
                return;
            }
            BROWSER_COUNT.incrementAndGet();
            Browser browser = new Browser(view, url, headers, detect);
            browsers.add(browser);
            WebSettings settings = view.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setJavaScriptCanOpenWindowsAutomatically(false);
            settings.setSupportMultipleWindows(false);
            settings.setMediaPlaybackRequiresUserGesture(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
            settings.setUseWideViewPort(true);
            settings.setLoadWithOverviewMode(true);
            boolean uaSet = false;
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase("User-Agent")
                        && isBrowserUa(e.getValue())) {
                    settings.setUserAgentString(e.getValue());
                    uaSet = true;
                }
            }
            if (!uaSet) {
                String sysUa = systemBrowserUa(activity);
                if (!sysUa.isEmpty()) settings.setUserAgentString(sysUa);
            }
            browser.userAgent = settings.getUserAgentString() == null
                    ? "" : settings.getUserAgentString();
            CookieManager.getInstance().setAcceptThirdPartyCookies(view, true);
            seedCookies(url, headers);
            view.setWebChromeClient(new WebChromeClient());
            view.setDownloadListener((address, ua, disposition, mime, length) -> {
                Map<String, String> h = new HashMap<>();
                if (ua != null) h.put("User-Agent", ua);
                offer(browser, address, h, isMediaContentType(mime), browser.page);
            });
            view.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView v,
                                                        WebResourceRequest request) {
                    String address = request.getUrl().toString();
                    if (address.regionMatches(true, 0, "rtmp", 0, 4))
                        offer(browser, address, request.getRequestHeaders(),
                                false, browser.page);
                    return httpUrl(address) == null;
                }

                @Override
                public void onPageStarted(WebView v, String pageUrl, Bitmap favicon) {
                    browser.generation++;
                    if (browser.automationCancel != null) {
                        browser.automationCancel.run();
                        browser.automationCancel = null;
                    }
                    String http = pageUrl == null ? null : httpUrl(pageUrl);
                    if (http != null) browser.page = http;
                }

                @Override
                public WebResourceResponse shouldInterceptRequest(
                        WebView v, WebResourceRequest request) {
                    if (!active.get()) return emptyResponse();
                    String address = request.getUrl().toString();
                    String scheme = request.getUrl().getScheme();
                    if ("file".equalsIgnoreCase(scheme)
                            || "content".equalsIgnoreCase(scheme))
                        return emptyResponse();
                    String host = request.getUrl().getHost();
                    String path = request.getUrl().getPath();
                    boolean challenge = "challenges.cloudflare.com".equals(host)
                            || (path != null && path.startsWith("/cdn-cgi/"));
                    if (!challenge && rules.isAd(address)) return emptyResponse();
                    if (challenge && address.contains("/turnstile/"))
                        handler.post(() -> showChallenge(browser));
                    if (!"GET".equalsIgnoreCase(request.getMethod())) return null;
                    Map<String, String> requestHeaders =
                            new HashMap<>(request.getRequestHeaders());
                    if (browser.detect && PLAYER.matcher(address).find()
                            && children.size() < MAX_CHILDREN
                            && children.add(address)) {
                        handler.post(() -> {
                            if (!browser.failed) createBrowser(address,
                                    playbackHeaders(browser.initialUrl, address,
                                            browser.page, browser.headers,
                                            requestHeaders, browser.userAgent,
                                            CookieManager.getInstance()
                                                    .getCookie(address)),
                                    false);
                        });
                    } else if (!request.isForMainFrame()
                            || !address.equals(browser.initialUrl)) {
                        // 带视频参数的入口网页本身不能当直链；跳转后的媒体请求仍识别
                        offer(browser, address, requestHeaders, false, browser.page);
                    }
                    return null;
                }

                @Override
                public void onPageFinished(WebView v, String pageUrl) {
                    if ("about:blank".equals(pageUrl)
                            || browser.failed || browser.closed) return;
                    int generation = browser.generation;
                    v.evaluateJavascript(CHALLENGE_SCRIPT, challenge -> {
                        if (!current(browser, generation)) return;
                        if ("true".equals(challenge)) showChallenge(browser);
                        else {
                            finishChallenge(browser);
                            applyRules(browser);
                        }
                    });
                }

                @Override
                public void onReceivedError(WebView v, WebResourceRequest request,
                                            WebResourceError error) {
                    if (request.isForMainFrame())
                        loadError(browser, "网页加载失败，请检查地址和网络");
                }

                @Override
                public void onReceivedHttpError(WebView v,
                                                WebResourceRequest request,
                                                WebResourceResponse response) {
                    boolean challenge = false;
                    Map<String, String> rh = response.getResponseHeaders();
                    if (rh != null) for (Map.Entry<String, String> e : rh.entrySet()) {
                        if (e.getKey() != null
                                && e.getKey().equalsIgnoreCase("cf-mitigated")
                                && "challenge".equalsIgnoreCase(e.getValue()))
                            challenge = true;
                    }
                    if (challenge) showChallenge(browser);
                    else if (request.isForMainFrame()
                            && response.getStatusCode() >= 400)
                        loadError(browser,
                                "网页加载失败：HTTP " + response.getStatusCode());
                }

                @Override
                public void onReceivedSslError(WebView v, SslErrorHandler h,
                                               SslError error) {
                    h.cancel();
                    if (error.getUrl() != null
                            && error.getUrl().equals(browser.page))
                        loadError(browser, "网页证书验证失败，无法解析");
                }

                @Override
                public boolean onRenderProcessGone(WebView v,
                                                   RenderProcessGoneDetail detail) {
                    loadError(browser, "网页解析进程已退出，请重试");
                    destroyBrowser(browser);
                    return true;
                }
            });
            view.layout(0, 0, 1280, 720);
            view.loadUrl(url, headers);
            pollMedia(browser);
        }

        private boolean current(Browser b, int generation) {
            return active.get() && !b.closed && !b.failed
                    && generation == b.generation;
        }

        /** 350ms 轮询页面 video/audio 元素（含 iframe），并催播放触发媒体请求。 */
        private void pollMedia(Browser browser) {
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    if (!active.get() || browser.failed || browser.closed) return;
                    if (browser.dialog != null) {
                        int generation = browser.generation;
                        browser.view.evaluateJavascript(CHALLENGE_SCRIPT, challenge -> {
                            if (current(browser, generation)
                                    && "false".equals(challenge)) {
                                finishChallenge(browser);
                                applyRules(browser);
                            }
                        });
                    }
                    try {
                    browser.view.evaluateJavascript(MEDIA_SCRIPT, value -> {
                        if (!active.get() || browser.closed) return;
                        try {
                            Object outer = new JSONTokener(value).nextValue();
                            if (!(outer instanceof String)) return;
                            JSONArray array = new JSONArray((String) outer);
                            for (int i = 0; i < array.length(); i++) {
                                JSONObject media = array.optJSONObject(i);
                                if (media == null) continue;
                                offer(browser, media.optString("url"),
                                        Collections.emptyMap(), true,
                                        media.optString("page", browser.page));
                            }
                        } catch (Throwable ignored) {}
                    });
                    } catch (Throwable ignored) {
                        // evaluate 同步抛错也不能断轮询链（旧版一抛就停，
                        // 会话只能等超时）；下一拍照常排。
                    }
                    handler.postDelayed(this, 350);
                }
            }, 350);
        }

        private void loadError(Browser browser, String message) {
            browser.failed = true;
            if (browser.automationCancel != null) {
                browser.automationCancel.run();
                browser.automationCancel = null;
            }
            finishChallenge(browser);
            for (Browser b : browsers)
                if (!b.failed && !b.closed) return;
            fail(message);
        }

        /** 配置规则 script/click + 源 clickSelector + 解析器 click，照 A 顺序。 */
        private void applyRules(Browser browser) {
            if (browser.rulesGeneration == browser.generation) return;
            browser.rulesGeneration = browser.generation;
            int generation = browser.generation;
            String url = browser.page;
            List<String> scripts = new ArrayList<>(rules.scripts(url));
            List<String> clicks = new ArrayList<>(rules.clicks(url));
            String custom = pageScript(
                    !sourceClick.isEmpty() ? sourceClick : click, url);
            if (custom != null) {
                if (isClickSelector(custom)) clicks.add(0, custom);
                else if (!scripts.contains(custom)) scripts.add(0, custom);
            }
            if (browser.automationCancel != null) browser.automationCancel.run();
            browser.automationCancel = Automation.apply(browser.view, scripts,
                    clicks, () -> current(browser, generation));
        }

        private void finishChallenge(Browser browser) {
            AlertDialog dialog = browser.dialog;
            if (dialog == null) return;
            browser.dialog = null;
            if (challengeOwner == this) challengeOwner = null;
            try {
                if (browser.view.getParent() instanceof ViewGroup)
                    ((ViewGroup) browser.view.getParent())
                            .removeView(browser.view);
            } catch (Throwable ignored) {}
            try { dialog.dismiss(); } catch (Throwable ignored) {}
            if (!active.get()) return;
            // 本会话还有排队的验证（子播放器页也要验）：接着弹，
            // 总时限从第一个窗起算，不因换窗重新计时无限延长。
            Browser pending = pendingChallenge;
            pendingChallenge = null;
            if (pending != null && !pending.failed && !pending.closed
                    && pending.dialog == null) {
                showChallenge(pending);
                return;
            }
            handler.removeCallbacks(challengeTimeout);
            challengeDeadlineAt = 0;
            // 验证结束恢复超时；还有别的验证窗开着就不排
            boolean anyAlive = false, anyDialog = false;
            for (Browser b : browsers) {
                if (!b.failed && !b.closed) anyAlive = true;
                if (b.dialog != null) anyDialog = true;
            }
            if (anyAlive && !anyDialog) {
                handler.removeCallbacks(timeout);
                handler.postDelayed(timeout, TIMEOUT_MS);
            }
        }

        private void showChallenge(Browser browser) {
            if (!active.get() || browser.failed || browser.closed
                    || browser.dialog != null) return;
            if (!interactive) {
                fail("后台预加载遇到网页验证，已跳过");
                return;
            }
            if (activity.isFinishing() || activity.isDestroyed()) {
                fail("网页需要验证，请在播放页面重试");
                return;
            }
            // 本会话已有验证窗：这个排队，第一个验完接着弹，不叠窗
            for (Browser b : browsers) {
                if (b != browser && b.dialog != null) {
                    pendingChallenge = browser;
                    return;
                }
            }
            // 别的会话正弹着验证窗：排队等它关（最多等 60 秒），不叠窗；
            // 等待期间摘普通超时，免得排队中被判死，但总等待有界。
            if (challengeOwner != null && challengeOwner != this) {
                long now = SystemClock.uptimeMillis();
                if (browser.challengeWaitSince == 0)
                    browser.challengeWaitSince = now;
                if (now - browser.challengeWaitSince > CHALLENGE_WAIT_MS) {
                    fail("已有网页验证窗未完成，已跳过，请重试");
                    return;
                }
                handler.removeCallbacks(timeout);
                if (!browser.challengeRetryScheduled) {
                    browser.challengeRetryScheduled = true;
                    handler.postDelayed(() -> {
                        browser.challengeRetryScheduled = false;
                        showChallenge(browser);
                    }, 1000);
                }
                return;
            }
            browser.challengeWaitSince = 0;
            handler.removeCallbacks(timeout);
            // 验证总时限：到点判失败回收 WebView，不无限挂着
            long now = SystemClock.uptimeMillis();
            if (challengeDeadlineAt == 0)
                challengeDeadlineAt = now + CHALLENGE_LIMIT_MS;
            long remain = challengeDeadlineAt - now;
            if (remain <= 0) {
                fail("网页验证超时，已跳过，请重试");
                return;
            }
            handler.removeCallbacks(challengeTimeout);
            handler.postDelayed(challengeTimeout, remain);
            try {
                if (browser.view.getParent() instanceof ViewGroup)
                    ((ViewGroup) browser.view.getParent())
                            .removeView(browser.view);
            } catch (Throwable ignored) {}
            try {
                int viewportHeight = (int) (activity.getResources()
                        .getDisplayMetrics().heightPixels * 0.7f);
                FrameLayout container = new FrameLayout(activity);
                container.setMinimumHeight(viewportHeight);
                container.addView(browser.view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, viewportHeight));
                browser.dialog = new AlertDialog.Builder(activity)
                        .setTitle("请完成网页验证")
                        .setView(container)
                        .setNegativeButton("取消",
                                (d, w) -> fail("已取消网页验证"))
                        .setOnCancelListener(d -> fail("已取消网页验证"))
                        .create();
                challengeOwner = this;
                browser.dialog.show();
                if (browser.dialog.getWindow() != null)
                    browser.dialog.getWindow().setLayout(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT);
                // 焦点落「取消」：遥控器一按返回/确认就能退出验证，
                // 不落在 WebView 里找不到出口（要验再方向键进页面）。
                android.widget.Button cancelBtn = browser.dialog
                        .getButton(AlertDialog.BUTTON_NEGATIVE);
                if (cancelBtn != null) cancelBtn.requestFocus();
            } catch (Throwable e) {
                // 弹窗建失败不能把会话挂死（超时已摘）：直接判失败回收
                browser.dialog = null;
                if (challengeOwner == this) challengeOwner = null;
                fail("网页验证窗打开失败，请重试");
            }
        }

        private void destroyBrowser(Browser browser) {
            if (browser.closed) return;
            browser.closed = true;
            BROWSER_COUNT.decrementAndGet();
            if (pendingChallenge == browser) pendingChallenge = null;
            if (browser.automationCancel != null) {
                browser.automationCancel.run();
                browser.automationCancel = null;
            }
            finishChallenge(browser);
            WebView view = browser.view;
            try {
                if (view.getParent() instanceof ViewGroup)
                    ((ViewGroup) view.getParent()).removeView(view);
            } catch (Throwable ignored) {}
            try { view.stopLoading(); } catch (Throwable ignored) {}
            try { view.setDownloadListener(null); } catch (Throwable ignored) {}
            try { view.setWebViewClient(new WebViewClient()); }
            catch (Throwable ignored) {}
            try { view.setWebChromeClient(null); } catch (Throwable ignored) {}
            try { view.removeAllViews(); } catch (Throwable ignored) {}
            // destroy 同步等渲染进程收尾，爱奇艺/优酷这类重页面
            // 能把主线程堵住、返回键像卡死。先停载摘窗，销毁
            // 延后一拍执行，让退页/下一候选先走。
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try { view.destroy(); } catch (Throwable ignored) {}
            }, 250L);
        }
    }

    // ------------------------------------------------------------ 页面自动化
    // 照 A MobileWebAutomation：脚本按序执行完，再用真实触摸事件点选择器。

    private static final class Automation {
        private static final int MAX_ATTEMPTS = 20;
        private static final long RETRY_DELAY_MS = 250L;
        private static final long UP_DELAY_MS = 50L;

        private final WebView view;
        private final List<String> scripts;
        private final List<String> clicks;
        private final java.util.function.BooleanSupplier pageCurrent;
        private final Handler handler;
        private boolean cancelled = false;
        private long touchDownTime = -1;
        private float touchX, touchY;

        private Automation(WebView view, List<String> scripts, List<String> clicks,
                           java.util.function.BooleanSupplier pageCurrent,
                           Handler handler) {
            this.view = view;
            this.scripts = scripts;
            this.clicks = clicks;
            this.pageCurrent = pageCurrent;
            this.handler = handler;
        }

        static Runnable apply(WebView view, List<String> scripts,
                              List<String> clicks,
                              java.util.function.BooleanSupplier current) {
            // 独立 Handler：cancel 时 removeCallbacksAndMessages 只清自己的，
            // 不许连带清掉会话的超时/轮询
            Automation run = new Automation(view, new ArrayList<>(scripts),
                    new ArrayList<>(clicks), current,
                    new Handler(Looper.getMainLooper()));
            run.start();
            return run::cancel;
        }

        private void start() {
            if (!current()) return;
            ensureViewport(view);
            evaluate(0);
        }

        private void cancel() {
            if (cancelled) return;
            cancelled = true;
            handler.removeCallbacksAndMessages(null);
            if (touchDownTime >= 0)
                dispatchEvent(view, touchDownTime, MotionEvent.ACTION_CANCEL,
                        touchX, touchY);
            touchDownTime = -1;
        }

        private boolean current() {
            if (cancelled) return false;
            if (pageCurrent.getAsBoolean()) return true;
            cancel();
            return false;
        }

        private void evaluate(int index) {
            if (!current()) return;
            if (index >= scripts.size()) {
                click(0, 0);
                return;
            }
            String script = scripts.get(index);
            if (script == null || script.trim().isEmpty()) {
                evaluate(index + 1);
                return;
            }
            try {
                view.evaluateJavascript(script, value -> {
                    if (current()) evaluate(index + 1);
                });
            } catch (Throwable e) {
                if (current()) evaluate(index + 1);
            }
        }

        private void click(int index, int attempt) {
            if (!current() || index >= clicks.size()) return;
            String selector = clicks.get(index);
            if (selector == null || selector.trim().isEmpty()) {
                click(index + 1, 0);
                return;
            }
            String script = "(function() {"
                    + "var e = document.querySelector("
                    + JSONObject.quote(selector) + ");"
                    + "if (!e) return null;"
                    + "e.scrollIntoView({block: 'center', inline: 'center'});"
                    + "var r = e.getBoundingClientRect(), s = getComputedStyle(e);"
                    + "if (r.width <= 0 || r.height <= 0 || s.display === 'none'"
                    + " || s.visibility === 'hidden') return null;"
                    + "return JSON.stringify([r.left + r.width / 2,"
                    + " r.top + r.height / 2, window.innerWidth, window.innerHeight]);"
                    + "})();";
            try {
                view.evaluateJavascript(script, value -> {
                    if (!current()) return;
                    float[] point = decodePoint(value);
                    if (point == null) {
                        if (attempt + 1 < MAX_ATTEMPTS)
                            handler.postDelayed(() -> {
                                if (current()) click(index, attempt + 1);
                            }, RETRY_DELAY_MS);
                        else click(index + 1, 0);
                        return;
                    }
                    dispatchClick(point);
                    handler.postDelayed(() -> {
                        if (current()) click(index + 1, 0);
                    }, RETRY_DELAY_MS);
                });
            } catch (Throwable e) {
                // evaluate 同步抛错也要推进点击链，旧版吞掉后整条自动化停住
                if (current()) click(index + 1, 0);
            }
        }

        private void dispatchClick(float[] point) {
            if (!current() || point[2] <= 0 || point[3] <= 0) return;
            float x = point[0] * view.getWidth() / point[2];
            float y = point[1] * view.getHeight() / point[3];
            if (!Float.isFinite(x) || !Float.isFinite(y)
                    || x < 0 || y < 0 || x >= view.getWidth()
                    || y >= view.getHeight()) return;
            long downTime = SystemClock.uptimeMillis();
            touchDownTime = downTime;
            touchX = x;
            touchY = y;
            dispatchEvent(view, downTime, MotionEvent.ACTION_DOWN, x, y);
            handler.postDelayed(() -> {
                if (current()) {
                    touchDownTime = -1;
                    dispatchEvent(view, downTime, MotionEvent.ACTION_UP, x, y);
                }
            }, UP_DELAY_MS);
        }

        private static float[] decodePoint(String value) {
            if (value == null) return null;
            try {
                Object outer = new JSONTokener(value).nextValue();
                if (!(outer instanceof String)) return null;
                JSONArray array = new JSONArray((String) outer);
                if (array.length() != 4) return null;
                float[] point = new float[4];
                for (int i = 0; i < 4; i++) {
                    point[i] = (float) array.getDouble(i);
                    if (!Float.isFinite(point[i])) return null;
                }
                return point;
            } catch (Throwable e) {
                return null;
            }
        }

        private static void dispatchEvent(WebView view, long downTime, int action,
                                          float x, float y) {
            MotionEvent event = MotionEvent.obtain(downTime,
                    SystemClock.uptimeMillis(), action, x, y, 0);
            try {
                event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
                try { view.dispatchTouchEvent(event); } catch (Throwable ignored) {}
            } finally {
                event.recycle();
            }
        }

        private static void ensureViewport(WebView view) {
            if (view.getWidth() > 0 && view.getHeight() > 0) return;
            android.util.DisplayMetrics metrics =
                    view.getResources().getDisplayMetrics();
            view.measure(
                    View.MeasureSpec.makeMeasureSpec(metrics.widthPixels,
                            View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(metrics.heightPixels,
                            View.MeasureSpec.EXACTLY));
            view.layout(0, 0, metrics.widthPixels, metrics.heightPixels);
        }
    }

    // ------------------------------------------------------------ 地址/请求头筛选
    // 照 A MobileWebSniffRules：别把网页、分片、参数里嵌套的视频地址误当媒体。

    private static final Set<String> MEDIA_EXT = new HashSet<>(java.util.Arrays.asList(
            "m3u8", "mpd", "mp4", "m4v", "webm", "flv", "avi", "mkv", "mov", "rm",
            "rmvb", "wmv", "mpg", "mpeg", "mp3", "m4a", "aac", "ogg", "wav", "flac"));
    private static final Set<String> EXCLUDED_EXT = new HashSet<>(java.util.Arrays.asList(
            "html", "htm", "js", "css", "json", "xml", "jpg", "jpeg", "png", "gif",
            "webp", "svg", "ico", "woff", "woff2", "ttf", "ts", "m4s", "vtt", "srt",
            "ass"));
    private static final Set<String> BLOCKED_HEADERS =
            new HashSet<>(java.util.Arrays.asList(
                    "host", "connection", "content-length", "transfer-encoding",
                    "accept-encoding", "range", "if-range", "if-none-match",
                    "if-modified-since", "proxy-authorization", "proxy-connection",
                    "keep-alive", "te", "trailer", "upgrade"));
    private static final Pattern HEADER_NAME =
            Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    private static final Pattern MEDIA_MIME =
            Pattern.compile("(?:video|audio)/[a-z0-9.+-]+");
    private static final Pattern NESTED_MEDIA_PARAM = Pattern.compile(
            "(?:^|&)(?:url|v|target|redirect|redirect_uri|src)=https?(?::|%3a)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PLAYER =
            Pattern.compile("player.*https?(?:://|%3[aA]%2[fF]%2[fF])");

    static boolean isMediaContentType(String contentType) {
        String mime = contentType == null ? "" : contentType;
        int semi = mime.indexOf(';');
        if (semi >= 0) mime = mime.substring(0, semi);
        mime = mime.trim().toLowerCase(Locale.ROOT);
        return MEDIA_MIME.matcher(mime).matches()
                || mime.equals("application/vnd.apple.mpegurl")
                || mime.equals("application/x-mpegurl")
                || mime.equals("application/mpegurl")
                || mime.equals("application/dash+xml");
    }

    static String httpUrl(String value) {
        if (value == null) return null;
        String text = value.trim();
        if (text.isEmpty()) return null;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 32 || c == 127) return null;
        }
        URI uri;
        try {
            uri = new URI(text);
        } catch (Throwable e) {
            return null;
        }
        if (!"http".equalsIgnoreCase(uri.getScheme())
                && !"https".equalsIgnoreCase(uri.getScheme())) return null;
        if (uri.getHost() == null || uri.getHost().isEmpty()
                || uri.getRawUserInfo() != null) return null;
        return text;
    }

    static String mediaUrl(String value) {
        String http = httpUrl(value);
        if (http != null) return http;
        if (value == null) return null;
        String text = value.trim();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 32 || c == 127) return null;
        }
        try {
            URI uri = new URI(text);
            boolean rtmp = "rtmp".equalsIgnoreCase(uri.getScheme())
                    || "rtmps".equalsIgnoreCase(uri.getScheme());
            if (rtmp && uri.getHost() != null && !uri.getHost().isEmpty()
                    && uri.getRawUserInfo() == null) return text;
        } catch (Throwable ignored) {}
        return null;
    }

    /** 兼容旧站点 host;script，普通含分号的 JS 不作域名条件截断。 */
    static String pageScript(String value, String pageUrl) {
        if (value == null) return null;
        String script = value.trim();
        if (script.startsWith("javascript:"))
            script = script.substring("javascript:".length()).trim();
        if (script.isEmpty()) return null;
        int semi = script.indexOf(';');
        if (semi > 0) {
            String condition = script.substring(0, semi);
            if (condition.matches("(?:https?://)?[A-Za-z0-9*.-]+(?::[0-9]+)?(?:/[^; ]*)?")
                    && (condition.contains(".") || condition.equals("*")
                            || condition.equals("localhost"))) {
                if (!condition.equals("*")
                        && !pageUrl.toLowerCase(Locale.ROOT)
                                .contains(condition.toLowerCase(Locale.ROOT)))
                    return null;
                String rest = script.substring(semi + 1).trim();
                return rest.isEmpty() ? null : rest;
            }
        }
        return script;
    }

    static boolean isClickSelector(String value) {
        String v = value.trim();
        if (v.contains(";") || v.contains("{") || v.contains("}")
                || v.startsWith("javascript:")) return false;
        return !Pattern.compile("^(?:(?:window|document|location|self|top)\\b"
                + "|(?:var|let|const|function|return|if)\\s|\\("
                + "|[A-Za-z_$][\\w$]*(?:\\.[A-Za-z_$][\\w$]*)*\\s*\\()")
                .matcher(v).find();
    }

    static boolean allowsMediaCandidate(String value) {
        String url = mediaUrl(value);
        if (url == null) return false;
        URI uri;
        try {
            uri = new URI(url);
        } catch (Throwable e) {
            return false;
        }
        String path = uri.getPath() == null ? ""
                : uri.getPath().toLowerCase(Locale.ROOT);
        if (EXCLUDED_EXT.contains(extensionOf(path))) return false;
        String query = uri.getRawQuery() == null ? "" : uri.getRawQuery();
        // 解析页面中 url=https://...mp4 的参数不能作为播放器直链
        return !NESTED_MEDIA_PARAM.matcher(query).find();
    }

    static boolean hasMediaExtension(String value) {
        if (!allowsMediaCandidate(value)) return false;
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("rtmp://") || v.startsWith("rtmps://")) return true;
        try {
            String path = new URI(value.trim()).getPath();
            return MEDIA_EXT.contains(extensionOf(
                    path == null ? "" : path.toLowerCase(Locale.ROOT)));
        } catch (Throwable e) {
            return false;
        }
    }

    private static String extensionOf(String path) {
        int slash = path.lastIndexOf('/');
        String last = slash >= 0 ? path.substring(slash + 1) : path;
        int dot = last.lastIndexOf('.');
        return dot >= 0 ? last.substring(dot + 1) : "";
    }

    static Map<String, String> safeHeaders(Map<String, String> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        if (headers == null) return out;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            String name = e.getKey().trim();
            String value = e.getValue();
            if (!HEADER_NAME.matcher(name).matches()) continue;
            if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0
                    || value.indexOf(0) >= 0) continue;
            if (BLOCKED_HEADERS.contains(name.toLowerCase(Locale.ROOT))
                    || name.regionMatches(true, 0, "sec-", 0, 4)) continue;
            putHeader(out, name, value);
        }
        return out;
    }

    private static void putHeader(Map<String, String> out, String name,
                                  String value) {
        String existing = null;
        for (String k : out.keySet())
            if (k.equalsIgnoreCase(name)) existing = k;
        if (existing != null) out.remove(existing);
        out.put(name, value);
    }

    static boolean isBrowserUa(String ua) {
        if (ua == null) return false;
        String lower = ua.toLowerCase(Locale.ROOT);
        return lower.contains("mozilla/")
                && (lower.contains("applewebkit/") || lower.contains("gecko/"));
    }

    /** 系统 WebView UA 去掉 wv 标记，作嗅探层浏览器 UA。 */
    static String systemBrowserUa(Activity activity) {
        try {
            String ua = WebSettings.getDefaultUserAgent(activity);
            if (ua == null) return "";
            return ua.replace("; wv)", ")").replace(" Version/4.0", "");
        } catch (Throwable ignored) { return ""; }
    }

    /** 页面 headers：安全过滤 + 剥非浏览器 UA（自家播放 UA 不进 WebView）。 */
    static Map<String, String> pageHeaders(Map<String, String> headers) {
        Map<String, String> out = safeHeaders(headers);
        out.entrySet().removeIf(e -> e.getKey().equalsIgnoreCase("User-Agent")
                && !isBrowserUa(e.getValue()));
        return out;
    }

    /**
     * 嗅探成功 headers 一份到底：媒体请求实际 headers 为赢家一份；
     * 请求 headers 为空才回页面 headers 一份。不把源 headers 与
     * 请求 headers 合并（源 Host/Referer 残留会让赢家地址 403/404）。
     * 只补缺失的 UA/Referer/Cookie（浏览器实际值）。
     */
    static Map<String, String> playbackHeaders(String initialUrl, String mediaUrl,
                                               String pageUrl,
                                               Map<String, String> initialHeaders,
                                               Map<String, String> requestHeaders,
                                               String userAgent, String cookie) {
        Map<String, String> request = safeHeaders(requestHeaders);
        Map<String, String> out = new LinkedHashMap<>(
                request.isEmpty() ? pageHeaders(initialHeaders) : request);
        boolean hasUa = false, hasReferer = false, hasCookie = false;
        for (String k : out.keySet()) {
            if (k.equalsIgnoreCase("User-Agent")) hasUa = true;
            if (k.equalsIgnoreCase("Referer")) hasReferer = true;
            if (k.equalsIgnoreCase("Cookie")) hasCookie = true;
        }
        if (!hasUa && userAgent != null && !userAgent.trim().isEmpty())
            putHeader(out, "User-Agent", userAgent);
        if (!hasReferer && httpUrl(pageUrl) != null)
            putHeader(out, "Referer", httpUrl(pageUrl));
        if (!hasCookie && cookie != null && !cookie.trim().isEmpty()) {
            Map<String, String> one = new HashMap<>();
            one.put("Cookie", cookie);
            String safe = safeHeaders(one).get("Cookie");
            if (safe != null) putHeader(out, "Cookie", safe);
        }
        return out;
    }

    private static void seedCookies(String url, Map<String, String> headers) {
        try {
            CookieManager manager = CookieManager.getInstance();
            manager.setAcceptCookie(true);
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (!e.getKey().equalsIgnoreCase("Cookie")) continue;
                for (String part : e.getValue().split(";")) {
                    String item = part.trim();
                    if (item.contains("="))
                        manager.setCookie(url, item + "; Path=/");
                }
            }
            manager.flush();
        } catch (Throwable ignored) {}
    }

    private static WebResourceResponse emptyResponse() {
        return new WebResourceResponse("text/plain", "UTF-8",
                new ByteArrayInputStream(new byte[0]));
    }

    private static final String CHALLENGE_SCRIPT =
            "(function() {"
            + "if (document.querySelector('#challenge-running,#challenge-stage,"
            + "form#challenge-form')) return true;"
            + "var widgets = document.querySelectorAll('.cf-turnstile');"
            + "if (!widgets.length && !document.querySelector("
            + "'iframe[src*=\"challenges.cloudflare.com\"]')) return false;"
            + "function hasToken(name) {"
            + "var fields = document.getElementsByName(name);"
            + "for (var i = 0; i < fields.length; i++) {"
            + "if (typeof fields[i].value === 'string'"
            + " && fields[i].value.trim()) return true;}"
            + "return false;}"
            + "if (hasToken('cf-turnstile-response')) return false;"
            + "for (var i = 0; i < widgets.length; i++) {"
            + "var name = widgets[i].getAttribute('data-response-field-name');"
            + "if (name && hasToken(name)) return false;}"
            + "try { if (window.turnstile"
            + " && typeof window.turnstile.getResponse === 'function') {"
            + "var token = window.turnstile.getResponse();"
            + "if (typeof token === 'string' && token.trim()) return false;"
            + "} } catch (e) {}"
            + "return true;})();";

    private static final String MEDIA_SCRIPT =
            "(function() {"
            + "var result = [], visited = 0;"
            + "function visit(win) {"
            + "if (++visited > 16) return;"
            + "try {"
            + "var doc = win.document;"
            + "var nodes = doc.querySelectorAll('video,audio');"
            + "for (var i = 0; i < nodes.length; i++) {"
            + "var media = nodes[i];"
            + "var src = media.currentSrc || media.src || '';"
            + "if (/^(https?|rtmps?):\\/\\//i.test(src))"
            + " result.push({url: src, page: doc.location.href});"
            + "if (media.paused) { media.muted = true;"
            + "var playing = media.play();"
            + "if (playing && playing.catch) playing.catch(function() {}); }"
            + "}"
            + "for (var n = 0; n < win.frames.length; n++) visit(win.frames[n]);"
            + "} catch (e) {}"
            + "}"
            + "visit(window);"
            + "return JSON.stringify(result.slice(0, 24));"
            + "})();";
}
