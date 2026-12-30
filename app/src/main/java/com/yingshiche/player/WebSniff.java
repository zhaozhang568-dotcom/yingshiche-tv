package com.yingshiche.player;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.WebSniffRules;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 网页嗅探（按默影视 Web 串行嗅探行为重写）：
 * 候选依次串行试，任一嗅到媒体地址即回，全失败回最后错误。
 * 嗅探剥掉非浏览器 UA：一律用系统 WebView UA，源 headers 里的
 * 播放层 UA 不带进网页（带了会被站点当爬虫/播放器拒）；
 * Referer/Cookie 保留，嗅到后把 Cookie 带回播放 headers。
 * 候选地址过接口配置规则（hosts/regex/exclude）。
 */
public final class WebSniff {

    public interface Callback {
        void onResult(String url, Map<String, String> headers, String error);
    }

    public static final class Candidate {
        public final String url;
        public final Map<String, String> headers;
        public final String click;

        public Candidate(String url, Map<String, String> headers, String click) {
            this.url = url == null ? "" : url;
            this.headers = headers == null ? Collections.emptyMap() : headers;
            this.click = click == null ? "" : click;
        }
    }

    private static final long TIMEOUT_MS = 30_000L;
    private static final Set<Chain> ACTIVE =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    private WebSniff() {}

    private static final class Chain {
        final AtomicBoolean cancelled = new AtomicBoolean(false);
        volatile Session current;
        long deadlineMs = 0;
    }

    private static final class Session {
        WebView webView;
        final AtomicBoolean done = new AtomicBoolean(false);
        Runnable timeout;
    }

    public static Runnable sniffCandidates(Activity activity,
                                           List<Candidate> candidates,
                                           String sourceKey,
                                           boolean interactive,
                                           Callback cb) {
        return sniffCandidates(activity, candidates, sourceKey, interactive, cb, 0);
    }

    /** deadlineMs 为整条链截止时刻（超级解析 Web 串行整体 90 秒），0 不限。 */
    public static Runnable sniffCandidates(Activity activity,
                                           List<Candidate> candidates,
                                           String sourceKey,
                                           boolean interactive,
                                           Callback cb,
                                           long deadlineMs) {
        List<Candidate> list = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (candidates != null) {
            for (Candidate c : candidates) {
                if (c == null) continue;
                String u = c.url.trim();
                if (!(u.startsWith("http://") || u.startsWith("https://"))) continue;
                if (seen.add(u)) list.add(c);
            }
        }
        Chain chain = new Chain();
        chain.deadlineMs = deadlineMs;
        ACTIVE.add(chain);
        Handler main = new Handler(Looper.getMainLooper());
        main.post(() -> runCandidate(activity, list, 0, chain, cb, ""));
        return () -> cancel(chain);
    }

    public static void cancelActive() {
        for (Chain chain : new ArrayList<>(ACTIVE)) cancel(chain);
    }

    private static void cancel(Chain chain) {
        chain.cancelled.set(true);
        ACTIVE.remove(chain);
        Session session = chain.current;
        if (session != null) destroy(session);
    }

    private static void runCandidate(Activity activity, List<Candidate> list,
                                     int index, Chain chain, Callback cb,
                                     String lastError) {
        if (chain.cancelled.get()) return;
        if (index >= list.size()) {
            ACTIVE.remove(chain);
            cb.onResult("", null,
                    lastError.isEmpty() ? "网页嗅探没拿到播放地址" : lastError);
            return;
        }
        if (chain.deadlineMs > 0 && System.currentTimeMillis() >= chain.deadlineMs) {
            ACTIVE.remove(chain);
            cb.onResult("", null, "网页嗅探超时");
            return;
        }
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            ACTIVE.remove(chain);
            cb.onResult("", null, "页面已关闭，嗅探取消");
            return;
        }
        Candidate candidate = list.get(index);
        Session session = new Session();
        chain.current = session;
        Handler main = new Handler(Looper.getMainLooper());
        WebSniffRules.Snapshot rules = WebSniffRules.snapshot();

        WebView webView = new WebView(activity);
        session.webView = webView;
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setLoadsImagesAutomatically(false);
        // 剥非浏览器 UA：系统 WebView UA 原样，不设播放层 UA
        settings.setUserAgentString(WebSettings.getDefaultUserAgent(activity));
        try {
            CookieManager.getInstance().setAcceptCookie(true);
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
        } catch (Throwable ignored) {}

        AtomicBoolean finished = new AtomicBoolean(false);
        java.util.function.BiConsumer<String, String> finish = (url, error) -> {
            if (!finished.compareAndSet(false, true)) return;
            main.post(() -> {
                destroy(session);
                if (chain.cancelled.get()) return;
                if (url != null && !url.isEmpty()) {
                    ACTIVE.remove(chain);
                    Map<String, String> headers = new LinkedHashMap<>();
                    try {
                        String cookie = CookieManager.getInstance().getCookie(url);
                        if (cookie != null && !cookie.isEmpty())
                            headers.put("Cookie", cookie);
                    } catch (Throwable ignored) {}
                    headers.put("Referer", candidate.url);
                    cb.onResult(url, headers, "");
                } else {
                    runCandidate(activity, list, index + 1, chain, cb,
                            error == null ? "" : error);
                }
            });
        };

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(
                    WebView view, WebResourceRequest request) {
                try {
                    String reqUrl = request.getUrl() == null
                            ? "" : request.getUrl().toString();
                    if (isMedia(candidate.url, reqUrl, rules))
                        finish.accept(reqUrl, "");
                } catch (Throwable ignored) {}
                return null;
            }

            @Override
            public boolean shouldOverrideUrlLoading(
                    WebView view, WebResourceRequest request) {
                try {
                    String reqUrl = request.getUrl() == null
                            ? "" : request.getUrl().toString();
                    if (isMedia(candidate.url, reqUrl, rules)) {
                        finish.accept(reqUrl, "");
                        return true;
                    }
                } catch (Throwable ignored) {}
                return false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // 页面脚本/点击规则：接口配置的 script 与 click 依次注入
                try {
                    for (String script : rules.scripts(url))
                        view.evaluateJavascript(script, null);
                    List<String> clicks = new ArrayList<>(rules.clicks(url));
                    if (!candidate.click.isEmpty()) clicks.add(candidate.click);
                    for (String click : clicks) {
                        String js = click.trim().startsWith("javascript:")
                                ? click.trim().substring("javascript:".length())
                                : "(function(){var e=document.querySelector("
                                + org.json.JSONObject.quote(click)
                                + ");if(e)e.click();})()";
                        view.evaluateJavascript(js, null);
                    }
                    // 扫一遍 DOM 里的 video/source 直链
                    view.evaluateJavascript(
                            "(function(){var out=[];"
                                    + "document.querySelectorAll('video,source')"
                                    + ".forEach(function(e){if(e.src)out.push(e.src);});"
                                    + "return out.join('\\n');})()",
                            value -> {
                                if (value == null) return;
                                String text = value.replace("\\n", "\n")
                                        .replace("\"", "");
                                for (String line : text.split("\n")) {
                                    String found = line.trim();
                                    if (isMedia(candidate.url, found, rules)) {
                                        finish.accept(found, "");
                                        return;
                                    }
                                }
                            });
                } catch (Throwable ignored) {}
            }
        });

        long timeout = TIMEOUT_MS;
        if (chain.deadlineMs > 0)
            timeout = Math.max(1_000L,
                    Math.min(timeout, chain.deadlineMs - System.currentTimeMillis()));
        session.timeout = () -> finish.accept("", "网页嗅探超时");
        main.postDelayed(session.timeout, timeout);

        Map<String, String> pageHeaders = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : candidate.headers.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            // UA 剥掉（系统 UA），其余 Referer/Cookie 等保留
            if (e.getKey().equalsIgnoreCase("User-Agent")) continue;
            pageHeaders.put(e.getKey(), e.getValue());
        }
        try {
            webView.loadUrl(candidate.url, pageHeaders);
        } catch (Throwable t) {
            finish.accept("", "网页打开失败");
        }
    }

    private static boolean isMedia(String pageUrl, String candidate,
                                   WebSniffRules.Snapshot rules) {
        if (candidate == null || candidate.isEmpty()) return false;
        String u = candidate.trim();
        String lower = u.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://"))
            return false;
        if (u.equals(pageUrl)) return false;
        try {
            if (rules != null) {
                if (rules.isAd(u) || rules.isExcluded(pageUrl, u)) return false;
                if (rules.isVideo(pageUrl, u)) return true;
            }
        } catch (Throwable ignored) {}
        String path = lower.contains("?")
                ? lower.substring(0, lower.indexOf('?')) : lower;
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")
                || path.endsWith(".mp4") || path.endsWith(".mkv")
                || path.endsWith(".mov") || path.endsWith(".flv")
                || path.endsWith(".webm")) return true;
        try {
            return DefaultConfig.isVideoFormat(u) && !PlaySpec.isWebPage(u);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void destroy(Session session) {
        if (session == null || !session.done.compareAndSet(false, true)) return;
        Handler main = new Handler(Looper.getMainLooper());
        main.post(() -> {
            try {
                if (session.timeout != null)
                    main.removeCallbacks(session.timeout);
                WebView webView = session.webView;
                if (webView != null) {
                    webView.stopLoading();
                    webView.loadUrl("about:blank");
                    webView.destroy();
                }
            } catch (Throwable ignored) {}
        });
    }
}
