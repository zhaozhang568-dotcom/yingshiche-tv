package com.github.tvbox.osc.util;

import android.graphics.Bitmap;

import androidx.annotation.NonNull;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.bean.ProxyRule;
import com.github.tvbox.osc.util.net.OkProxySelector;
import com.github.tvbox.osc.util.net.ProxyAuthenticator;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.interceptor.HttpLoggingInterceptor;
import com.lzy.okgo.model.HttpHeaders;
import com.orhanobut.hawk.Hawk;

import java.io.File;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import java.util.concurrent.TimeUnit;
import java.util.logging.Level;


import okhttp3.Cache;
import okhttp3.ConnectionPool;
import okhttp3.Dispatcher;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.dnsoverhttps.DnsOverHttps;
import okhttp3.internal.Version;
import xyz.doikki.videoplayer.exo.ExoMediaSourceHelper;


public class OkGoHelper {
    public static final long DEFAULT_MILLISECONDS = 20000;      //默认的超时时间

    // 内置doh json
    private static final String dnsConfigJson = "["
            + "{\"name\": \"腾讯\", \"url\": \"https://doh.pub/dns-query\"},"
            + "{\"name\": \"阿里\", \"url\": \"https://dns.alidns.com/dns-query\"},"
            + "{\"name\": \"360\", \"url\": \"https://doh.360.cn/dns-query\"}"
            + "]";
    static OkHttpClient ItvClient = null;
    private static OkProxySelector proxySelector = null;
    private static ProxyAuthenticator proxyAuthenticator = null;

    public static synchronized OkProxySelector proxySelector() {
        if (proxySelector == null) proxySelector = new OkProxySelector();
        return proxySelector;
    }

    public static synchronized ProxyAuthenticator proxyAuthenticator() {
        if (proxyAuthenticator == null) proxyAuthenticator = new ProxyAuthenticator(proxySelector());
        return proxyAuthenticator;
    }

    // 代理规则分两份存：点播配置一份、直播配置一份，生效表 = 点播在前
    // + 直播在后合并（选择器先命中者胜，点播已有规则不被直播覆盖）。
    // 旧版只有一份整表替换：直播 JSON 自带的 proxy 从没被加载（真机
    // 0 条），若直接在直播解析里调 setProxyList 又会把点播规则整表冲掉。
    private static List<ProxyRule> vodProxyRules = null;
    private static List<ProxyRule> liveProxyRules = null;

    /** 点播配置的 proxy（parseJson 调用，语义不变：整份替换点播那份）。 */
    public static synchronized void setProxyList(List<ProxyRule> proxyRules) {
        vodProxyRules = proxyRules;
        applyProxyRules();
    }

    /** 直播配置的 proxy（parseLiveJson 调用，只替换直播那份，不动点播）。 */
    public static synchronized void setLiveProxyList(List<ProxyRule> proxyRules) {
        liveProxyRules = proxyRules;
        applyProxyRules();
    }

    private static void applyProxyRules() {
        proxySelector().clear();
        List<ProxyRule> merged = new ArrayList<>();
        java.util.Set<String> seen = new HashSet<>();
        // 同一配置既当点播又当直播时两份规则相同，去重免得生效表翻倍；
        // 点播那份先入表，去重时保留点播的。
        for (List<ProxyRule> part : new List[]{vodProxyRules, liveProxyRules}) {
            if (part == null) continue;
            for (ProxyRule rule : part) {
                if (rule == null) continue;
                String sig = rule.getName() + "|" + rule.getHosts()
                        + "|" + rule.getUrls();
                if (seen.add(sig)) merged.add(rule);
            }
        }
        if (!merged.isEmpty()) proxySelector().addAll(merged);
        com.github.catvod.net.OkHttp.reset();
    }

    static void initExoOkHttpClient() {
        OkHttpClient base = getDefaultClient();
        OkHttpClient.Builder builder = base != null ? base.newBuilder() : new OkHttpClient.Builder();
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor("OkExoPlayer");

        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.BODY);
            loggingInterceptor.setColorLevel(Level.INFO);
        } else {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.NONE);
            loggingInterceptor.setColorLevel(Level.OFF);
        }
        builder.addInterceptor(loggingInterceptor);

        builder.retryOnConnectionFailure(true);
        builder.followRedirects(true);
        builder.followSslRedirects(true);
        builder.proxySelector(proxySelector());
        builder.proxyAuthenticator(proxyAuthenticator());


        // 证书：从默认客户端派生时已继承严格+降级拦截器；无默认客户端时自加一份
        Object[] sslFallback = base == null ? addSslFallback(builder) : null;
        builder.dns(new CustomDns());
        ItvClient = builder.build();
        if (sslFallback != null) bindSslFallback(ItvClient, sslFallback);

        if (com.github.tvbox.osc.security.ExecutionGuard.available("media3")) {
            // 手机端同款注入：EXO 数据源走本客户端（代理/DoH/SSL 降级一份到底）
            ExoMediaSourceHelper.getInstance(App.getInstance()).setOkClient(ItvClient);
            ExoMediaSourceHelper.setProxySelector(proxySelector());
        }
    }

    public static DnsOverHttps dnsOverHttps = null;

    public static ArrayList<String> dnsHttpsList = new ArrayList<>();

    public static boolean is_doh = false;
    public static Map<String, String> myHosts = null;

    public static String getDohUrl(int type) {
        String json=Hawk.get(HawkConfig.DOH_JSON,"");
        if(json.isEmpty())json=dnsConfigJson;
        JsonArray jsonArray = JsonParser.parseString(json).getAsJsonArray();
        if (type >= 1 && type < dnsHttpsList.size()) {
            JsonObject dnsConfig = jsonArray.get(type - 1).getAsJsonObject();
            return dnsConfig.get("url").getAsString();  // 获取对应的 URL
        }
        return "";
    }

    public static void setDnsList() {
        dnsHttpsList.clear();
        String json=Hawk.get(HawkConfig.DOH_JSON,"");
        if(json.isEmpty())json=dnsConfigJson;
        JsonArray jsonArray = JsonParser.parseString(json).getAsJsonArray();
        dnsHttpsList.add("关闭");
        for (int i = 0; i < jsonArray.size(); i++) {
            JsonObject dnsConfig = jsonArray.get(i).getAsJsonObject();
            String name = dnsConfig.has("name") ? dnsConfig.get("name").getAsString() : "Unknown Name";
            dnsHttpsList.add(name);
        }
        if(Hawk.get(HawkConfig.DOH_URL, 0)+1>dnsHttpsList.size())Hawk.put(HawkConfig.DOH_URL, 0);
        myHosts = ApiConfig.get().getMyHost();
    }

    private static List<InetAddress> DohIps(JsonArray ips) {
        List<InetAddress> inetAddresses = new ArrayList<>();
        if (ips != null) {
            for (int j = 0; j < ips.size(); j++) {
                try {
                    InetAddress inetAddress = InetAddress.getByName(ips.get(j).getAsString());
                    inetAddresses.add(inetAddress);  // 添加到 List 中
                } catch (Exception e) {
                    e.printStackTrace();  // 处理无效的 IP 字符串
                }
            }
        }
        return inetAddresses;
    }

    static void initDnsOverHttps() {
        Integer dohSelector=Hawk.get(HawkConfig.DOH_URL, 0);
        JsonArray ips=null;
        try {
            dnsHttpsList.clear();
            dnsHttpsList.add("关闭");
            String json=Hawk.get(HawkConfig.DOH_JSON,"");
            if(json.isEmpty())json=dnsConfigJson;
            JsonArray jsonArray = JsonParser.parseString(json).getAsJsonArray();
            if(dohSelector>jsonArray.size()) {
                Hawk.put(HawkConfig.DOH_URL, 0);
                dohSelector = 0;
            }
            for (int i = 0; i < jsonArray.size(); i++) {
                JsonObject dnsConfig = jsonArray.get(i).getAsJsonObject();
                String name = dnsConfig.has("name") ? dnsConfig.get("name").getAsString() : "Unknown Name";
                dnsHttpsList.add(name);
                if(dohSelector==(i+1))ips = dnsConfig.has("ips") ? dnsConfig.getAsJsonArray("ips") : null;
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        builder.proxySelector(proxySelector());
        builder.proxyAuthenticator(proxyAuthenticator());
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor("OkExoPlayer");
        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.BODY);
            loggingInterceptor.setColorLevel(Level.INFO);
        } else {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.NONE);
            loggingInterceptor.setColorLevel(Level.OFF);
        }
        builder.addInterceptor(loggingInterceptor);
        // DoH 端点是正规服务，证书严格校验不降级
        builder.connectionPool(new ConnectionPool(1, 1, TimeUnit.MINUTES));
        builder.cache(new Cache(new File(App.getInstance().getCacheDir().getAbsolutePath(), "dohcache"), 10 * 1024 * 1024));
        OkHttpClient dohClient = builder.build();
        String dohUrl = getDohUrl(Hawk.get(HawkConfig.DOH_URL, 0));
//        if (!dohUrl.isEmpty()) is_doh = true;
//        LOG.i("echo-initDnsOverHttps dohUrl:"+dohUrl);
//        LOG.i("echo-initDnsOverHttps ips:"+ips);
        dnsOverHttps = new DnsOverHttps.Builder().client(dohClient).url(dohUrl.isEmpty() ? null : HttpUrl.get(dohUrl)).bootstrapDnsHosts((ips!=null && !dohUrl.equals("https://doh.pub/dns-query"))?DohIps(ips):null).build();
    }

    // 自定义 DNS 解析器
    static class CustomDns implements Dns {
        private  ConcurrentHashMap<String, List<InetAddress>> map;
        private final String excludeIps = "2409:8087:6c02:14:100::14,2409:8087:6c02:14:100::18,39.134.108.253,39.134.108.245";

        // 接收外部注入的 DoH 实例
        public CustomDns() {
        }
        @NonNull
        @Override
        public List<InetAddress> lookup(@NonNull String hostname) throws UnknownHostException {
            String originalHost = hostname;
            Map<String, String> hosts = myHosts;
            if (hosts == null) hosts = ApiConfig.get().getMyHost();
            if(hosts != null && !hosts.isEmpty() && hosts.containsKey(hostname)) {
                hostname=hosts.get(hostname);
            }
            assert hostname != null;
            if (isValidIpAddress(hostname)) {
                return Collections.singletonList(InetAddress.getByName(hostname));
            }
            else {
                Dns dns = dnsOverHttps != null ? dnsOverHttps : Dns.SYSTEM;
                return  dns.lookup(hostname);
            }
        }

        public synchronized void mapHosts(Map<String,String> hosts) throws UnknownHostException {
            map=new ConcurrentHashMap<>();
            for (Map.Entry<String, String> entry : hosts.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if(isValidIpAddress(value)){
                    map.put(key,Collections.singletonList(InetAddress.getByName(value)));
                }else {
                    map.put(key,getAllByName(value));
                }
            }
        }

        private List<InetAddress> getAllByName(String host) {
            try {
                // 获取所有与主机名关联的 IP 地址
                InetAddress[] allAddresses = InetAddress.getAllByName(host);
                if(excludeIps.isEmpty())return Arrays.asList(allAddresses);
                // 创建一个列表用于存储有效的 IP 地址
                List<InetAddress> validAddresses = new ArrayList<>();
                Set<String> excludeIpsSet = new HashSet<>();
                for (String ip : excludeIps.split(",")) {
                    excludeIpsSet.add(ip.trim());  // 添加到集合，去除多余的空格
                }
                for (InetAddress address : allAddresses) {
                    if (!excludeIpsSet.contains(address.getHostAddress())) {
                        validAddresses.add(address);
                    }
                }
                return validAddresses;
            } catch (Exception e) {
                return new ArrayList<>();
            }
        }

        //简单判断减少开销
        private boolean isValidIpAddress(String str) {
            if (str.indexOf('.') > 0) return isValidIPv4(str);
            return str.indexOf(':') > 0;
        }

        private boolean isValidIPv4(String str) {
            String[] parts = str.split("\\.");
            if (parts.length != 4) return false;
            for (String part : parts) {
                try {
                    Integer.parseInt(part);
                } catch (NumberFormatException e) {
                    return false;
                }
            }
            return true;
        }
    }

    static OkHttpClient defaultClient = null;
    static OkHttpClient noRedirectClient = null;

    // 启动优化：OkHttpClient + DoH 解析不在 Application.onCreate
    // 主线程同步做（弱电视上拖首帧）。后台线程初始化，真正取 client 时
    // ensureInit 等它完成，语义与同步 init 一致，不会拿到 null。
    private static volatile boolean initDone = false;
    private static Thread initThread = null;
    private static volatile Thread initializingThread = null;

    public static void initAsync() {
        synchronized (OkGoHelper.class) {
            if (initDone || initThread != null) return;
            initThread = new Thread(() -> {
                try { init(); } catch (Throwable ignored) {}
            }, "okgo-init");
            initThread.start();
        }
    }

    private static void ensureInit() {
        if (initDone || Thread.currentThread() == initializingThread) return;
        Thread t;
        synchronized (OkGoHelper.class) { t = initThread; }
        if (t != null && t != Thread.currentThread()) {
            try { t.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (!initDone) init();
    }

    public static OkHttpClient getDefaultClient() {
        ensureInit();
        return defaultClient;
    }

    public static OkHttpClient getNoRedirectClient() {
        ensureInit();
        return noRedirectClient;
    }

    public static OkHttpClient getItvClient() {
        ensureInit();
        return ItvClient;
    }

    /**
     * 直播订阅多路拉取：bit.ly 短链跳 raw.githubusercontent 这类地址，
     * 电视上默认客户端（接口代理规则+自定义 DNS）和系统 DNS 直连
     * 都可能到不了（DNS 污染/连接被断，SocketException）。
     * 依次试：默认客户端 → 系统 DNS+系统代理 → 系统 DNS 直连 →
     * 腾讯 DoH 直连 → 阿里 DoH 直连；最终地址（跟完重定向）是
     * raw.githubusercontent 时再试 gh-proxy 镜像——短链本身不含
     * raw 字样，只查传入 URL 镜像永远不触发，必须记重定向落点。
     * 总预算封顶（默认 30 秒，与 LiveLoader 等待窗对齐；旧版每路
     * 8+12 秒串行五路加镜像最坏 100 秒以上，等待窗先超时误报）。
     * 单路 callTimeout 封顶，HTTP 错误码只废这一路、继续下一路
     * 与镜像（代理/DoH 路由不同，403/404 未必每路都一样）。
     * 全失败抛最后一条路的异常（调用方把原文显示出来方便定位）。
     */
    public static String fetchLiveText(String url, String ua) throws java.io.IOException {
        return fetchLiveText(url, ua, 30_000);
    }

    public static String fetchLiveText(String url, String ua, long budgetMs)
            throws java.io.IOException {
        ensureInit();
        long deadline = System.currentTimeMillis() + Math.max(3_000, budgetMs);
        OkHttpClient base = defaultClient != null ? defaultClient
                : com.github.catvod.net.OkHttp.client();
        java.util.List<OkHttpClient> clients = new ArrayList<>();
        clients.add(base.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(7, TimeUnit.SECONDS).build());
        java.net.ProxySelector system = java.net.ProxySelector.getDefault();
        OkHttpClient.Builder sysDns = base.newBuilder().dns(Dns.SYSTEM)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(7, TimeUnit.SECONDS);
        if (system != null) sysDns.proxySelector(system);
        else sysDns.proxy(java.net.Proxy.NO_PROXY);
        clients.add(sysDns.build());
        clients.add(base.newBuilder().dns(Dns.SYSTEM)
                .proxy(java.net.Proxy.NO_PROXY)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(7, TimeUnit.SECONDS).build());
        clients.add(dohClient(base, "https://doh.pub/dns-query",
                "1.12.12.12", "120.53.53.53"));
        clients.add(dohClient(base, "https://dns.alidns.com/dns-query",
                "223.5.5.5", "223.6.6.6"));
        // 路由竞速（对冲）：旧版五路串行，电视上默认路由（接口代理/
        // 自定义 DNS）是死路时先烧满 8 秒才轮到能通的系统 DNS/DoH，
        // 首次进直播慢主要慢在这里。现首路立即发，后续路每 1.2 秒
        // 还没结果才补发一路，先成功者胜并取消其余在途请求；
        // 首路正常快回时不产生额外请求。
        java.util.concurrent.atomic.AtomicReference<String> finalRef =
                new java.util.concurrent.atomic.AtomicReference<>(url);
        // 先回来的不像订阅的正文（200 的 HTML 错误页等）先记下不胜出，
        // 继续等其他路；全部路都耗尽还没像订阅的，才把这份交回调用方
        // （探测靠它报「返回的是网页」，配置/订阅解析靠它走失败回缓存）。
        java.util.concurrent.atomic.AtomicReference<String> invalidRef =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        java.util.Set<okhttp3.Call> active =
                java.util.Collections.newSetFromMap(new ConcurrentHashMap<>());
        java.io.IOException last = null;
        try {
            return raceRoutes(clients, url, ua, deadline, finalRef, active, invalidRef);
        } catch (java.io.IOException e) {
            last = e;
        }
        String mirrorTarget = isRawGithub(finalRef.get()) ? finalRef.get()
                : isRawGithub(url) ? url : null;
        if (mirrorTarget != null && deadline - System.currentTimeMillis() > 800) {
            java.util.List<OkHttpClient> mirrorClients = new ArrayList<>();
            java.util.List<String> mirrorUrls = new ArrayList<>();
            for (String mirror : new String[]{
                    "https://gh-proxy.com/", "https://mirror.ghproxy.com/"}) {
                mirrorClients.add(clients.get(2));
                mirrorUrls.add(mirror + mirrorTarget);
            }
            try {
                return raceRoutes(mirrorClients, mirrorUrls, ua, deadline,
                        finalRef, active, invalidRef);
            } catch (java.io.IOException e) {
                last = e;
            }
        }
        if (invalidRef.get() != null) return invalidRef.get();
        throw last != null ? last : new java.io.IOException("直播订阅拉取失败");
    }

    /**
     * 正文像不像直播订阅/直播配置：m3u（#EXTM3U/#EXTINF）、txt
     * （#genre# 分组行或「名,协议://」频道行）、JSON（带 lives 的
     * 配置对象或带 channels/urls 的分组数组）。200 的 HTML/XML
     * 错误页、JSON 错误对象不算——竞速里这种正文不许先到先胜，
     * 否则错误页跑得快就把真订阅顶掉。加密配置正文（2423…/base64）
     * 这里认不出也按不像处理：竞速耗尽后仍会交回调用方，不丢。
     */
    public static boolean isLiveSubscriptionBody(String body) {
        if (body == null) return false;
        String t = body.trim();
        while (t.startsWith("\ufeff")) t = t.substring(1).trim();
        if (t.isEmpty()) return false;
        // 网页/XML 错误页：哪怕里面带 ,http 链接也不算订阅
        if (t.startsWith("<")) return false;
        if (t.contains("#EXTM3U") || t.contains("#EXTINF")
                || t.contains("#genre#")) return true;
        if (t.startsWith("{")) return t.contains("\"lives\"");
        if (t.startsWith("[")) {
            return t.contains("\"channels\"") || t.contains("\"urls\"")
                    || t.contains("\"group\"");
        }
        return t.contains(",http://") || t.contains(",https://")
                || t.contains(",rtsp://") || t.contains(",rtmp://")
                || t.contains(",rtp://") || t.contains(",udp://");
    }

    private static String raceRoutes(java.util.List<OkHttpClient> clients, String url,
                                     String ua, long deadline,
                                     java.util.concurrent.atomic.AtomicReference<String> finalRef,
                                     java.util.Set<okhttp3.Call> active,
                                     java.util.concurrent.atomic.AtomicReference<String> invalidRef)
            throws java.io.IOException {
        java.util.List<String> urls = new ArrayList<>();
        for (int i = 0; i < clients.size(); i++) urls.add(url);
        return raceRoutes(clients, urls, ua, deadline, finalRef, active, invalidRef);
    }

    private static String raceRoutes(java.util.List<OkHttpClient> clients,
                                     java.util.List<String> urls, String ua, long deadline,
                                     java.util.concurrent.atomic.AtomicReference<String> finalRef,
                                     java.util.Set<okhttp3.Call> active,
                                     java.util.concurrent.atomic.AtomicReference<String> invalidRef)
            throws java.io.IOException {
        java.util.concurrent.ExecutorService exec =
                java.util.concurrent.Executors.newCachedThreadPool(r -> {
                    Thread t = new Thread(r, "live-fetch-race");
                    t.setDaemon(true);
                    return t;
                });
        java.util.concurrent.ExecutorCompletionService<String> done =
                new java.util.concurrent.ExecutorCompletionService<>(exec);
        java.util.List<java.util.concurrent.Future<String>> futures = new ArrayList<>();
        java.io.IOException last = null;
        int submitted = 0;
        int finished = 0;
        try {
            while (finished < clients.size()) {
                long now = System.currentTimeMillis();
                if (now >= deadline) break;
                // 首路立即发；之后每 1.2 秒无结果补发一路
                if (submitted < clients.size()) {
                    final int idx = submitted++;
                    final long cap = Math.min(8_000,
                            Math.max(800, deadline - System.currentTimeMillis()));
                    futures.add(done.submit(() -> fetchTextOnce(clients.get(idx),
                            urls.get(idx), ua,
                            System.currentTimeMillis() + cap, finalRef, active)));
                }
                long waitMs = submitted < clients.size() ? 1_200 : Math.max(1,
                        deadline - System.currentTimeMillis());
                java.util.concurrent.Future<String> f =
                        done.poll(waitMs, TimeUnit.MILLISECONDS);
                if (f == null) continue;
                finished++;
                try {
                    String body = f.get();
                    // 胜出先验正文：不像订阅（200 的 HTML 错误页等）
                    // 不取消其他路，记下这份继续等真订阅；下一轮循环
                    // 立刻补发下一路，不白等 1.2 秒对冲间隔。
                    if (!isLiveSubscriptionBody(body)) {
                        if (invalidRef != null && invalidRef.get() == null) {
                            invalidRef.set(body);
                        }
                        if (last == null) {
                            last = new java.io.IOException("返回的不是直播订阅正文");
                        }
                        continue;
                    }
                    for (java.util.concurrent.Future<String> other : futures) {
                        other.cancel(true);
                    }
                    for (okhttp3.Call call : active) {
                        try { call.cancel(); } catch (Throwable ignored) {}
                    }
                    return body;
                } catch (java.util.concurrent.ExecutionException e) {
                    Throwable cause = e.getCause();
                    last = cause instanceof java.io.IOException
                            ? (java.io.IOException) cause
                            : new java.io.IOException(String.valueOf(cause));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            last = new java.io.IOException("拉取被中断");
        } finally {
            exec.shutdownNow();
        }
        throw last != null ? last : new java.io.IOException("直播订阅拉取失败");
    }


    private static boolean isRawGithub(String url) {
        return url != null && url.contains("raw.githubusercontent.com");
    }

    private static OkHttpClient dohClient(OkHttpClient base, String dohUrl,
                                          String... bootstrapIps) {
        try {
            java.util.List<InetAddress> bootstrap = new ArrayList<>();
            for (String ip : bootstrapIps) bootstrap.add(InetAddress.getByName(ip));
            OkHttpClient dohHttp = base.newBuilder()
                    .dns(Dns.SYSTEM).proxy(java.net.Proxy.NO_PROXY)
                    .connectTimeout(4, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS).build();
            DnsOverHttps doh = new DnsOverHttps.Builder()
                    .client(dohHttp).url(HttpUrl.get(dohUrl))
                    .bootstrapDnsHosts(bootstrap).build();
            return base.newBuilder().dns(doh)
                    .proxy(java.net.Proxy.NO_PROXY)
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(7, TimeUnit.SECONDS).build();
        } catch (Throwable th) {
            return base.newBuilder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(7, TimeUnit.SECONDS).build();
        }
    }

    /**
     * 单路拉取，手动跟重定向（最多 8 跳）并把最终地址写回 finalUrl：
     * 自动跟随时最终跳失败只剩异常、拿不到落点，短链镜像无从触发。
     * 每跳 callTimeout 按本路截止时间收紧；gzip 正文（.xml.gz 等）
     * 手动解压，OkHttp 只自动解 Content-Encoding。
     */
    private static String fetchTextOnce(OkHttpClient client, String url, String ua,
                                        long deadlineMs,
                                        java.util.concurrent.atomic.AtomicReference<String> finalUrl,
                                        java.util.Set<okhttp3.Call> active)
            throws java.io.IOException {
        String current = url;
        for (int hop = 0; hop <= 8; hop++) {
            long remain = deadlineMs - System.currentTimeMillis();
            if (remain <= 300) throw new java.io.IOException("拉取超时");
            finalUrl.set(current);
            OkHttpClient hopClient = client.newBuilder()
                    .followRedirects(false).followSslRedirects(false)
                    .callTimeout(remain, TimeUnit.MILLISECONDS).build();
            okhttp3.Request.Builder req = new okhttp3.Request.Builder().url(current);
            if (ua != null && !ua.isEmpty()) req.header("User-Agent", ua);
            okhttp3.Call call = hopClient.newCall(req.build());
            if (active != null) active.add(call);
            try (okhttp3.Response resp = call.execute()) {
                int code = resp.code();
                if (code == 301 || code == 302 || code == 303
                        || code == 307 || code == 308) {
                    String loc = resp.header("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        throw new java.io.IOException("HTTP " + code);
                    }
                    HttpUrl next = resp.request().url().resolve(loc.trim());
                    if (next == null) throw new java.io.IOException("HTTP " + code);
                    current = next.toString();
                    finalUrl.set(current);
                    continue;
                }
                if (!resp.isSuccessful()) {
                    throw new java.io.IOException("HTTP " + code);
                }
                okhttp3.ResponseBody body = resp.body();
                byte[] bytes = body == null ? null : BoundedBody.bytes(body);
                if (bytes != null && bytes.length > 2
                        && (bytes[0] & 0xFF) == 0x1F && (bytes[1] & 0xFF) == 0x8B) {
                    try (java.util.zip.GZIPInputStream gz = new java.util.zip.GZIPInputStream(
                            new java.io.ByteArrayInputStream(bytes))) {
                        bytes = BoundedBody.read(gz, BoundedBody.MAX_TEXT_BYTES);
                    }
                }
                String text = bytes == null ? null
                        : new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                if (text == null || text.trim().isEmpty()) {
                    throw new java.io.IOException("empty body");
                }
                return text;
            } finally {
                if (active != null) active.remove(call);
            }
        }
        throw new java.io.IOException("重定向次数过多");
    }

    public static synchronized void init() {
        if (initDone) return;
        initializingThread = Thread.currentThread();
        initDnsOverHttps();

        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        // 连接封顶：空闲连接只留 3 条 2 分钟，并发请求封顶 24/单站 4，
        // 星河封面多域名时不攒一堆连接和线程吃堆（192MB 盒子爆满崩）。
        builder.connectionPool(new ConnectionPool(3, 2, TimeUnit.MINUTES));
        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setMaxRequests(24);
        dispatcher.setMaxRequestsPerHost(4);
        builder.dispatcher(dispatcher);
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor("OkGo");

        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.BODY);
            loggingInterceptor.setColorLevel(Level.INFO);
        } else {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.NONE);
            loggingInterceptor.setColorLevel(Level.OFF);
        }

        //builder.retryOnConnectionFailure(false);

        builder.addInterceptor(loggingInterceptor);

        builder.readTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);
        builder.writeTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);
        builder.connectTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);

        builder.dns(new CustomDns());
        builder.proxySelector(proxySelector());
        builder.proxyAuthenticator(proxyAuthenticator());
        Object[] sslFallback = addSslFallback(builder);

        HttpHeaders.setUserAgent(Version.userAgent());

        OkHttpClient okHttpClient = builder.build();
        bindSslFallback(okHttpClient, sslFallback);
        OkGo.getInstance().setOkHttpClient(okHttpClient);

        defaultClient = okHttpClient;

        // 不重定向客户端与默认共用连接池/调度器，不再各攒一份；
        // 降级拦截器换一份自己的，孪生客户端也保持不重定向
        builder.connectionPool(okHttpClient.connectionPool());
        builder.dispatcher(okHttpClient.dispatcher());
        builder.followRedirects(false);
        builder.followSslRedirects(false);
        builder.interceptors().remove((okhttp3.Interceptor) sslFallback[0]);
        Object[] noRedirectFallback = addSslFallback(builder);
        noRedirectClient = builder.build();
        bindSslFallback(noRedirectClient, noRedirectFallback);

        initExoOkHttpClient();
        // 图片库界面没在用，不开机初始化占内存；jar 源真用到时它自己建单例。
        initDone = true;
    }

    public static synchronized void reloadDns() {
        initDnsOverHttps();

        OkHttpClient.Builder builder = new OkHttpClient.Builder();
        // 连接封顶：空闲连接只留 3 条 2 分钟，并发请求封顶 24/单站 4，
        // 星河封面多域名时不攒一堆连接和线程吃堆（192MB 盒子爆满崩）。
        builder.connectionPool(new ConnectionPool(3, 2, TimeUnit.MINUTES));
        Dispatcher dispatcher = new Dispatcher();
        dispatcher.setMaxRequests(24);
        dispatcher.setMaxRequestsPerHost(4);
        builder.dispatcher(dispatcher);
        HttpLoggingInterceptor loggingInterceptor = new HttpLoggingInterceptor("OkGo");

        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.BODY);
            loggingInterceptor.setColorLevel(Level.INFO);
        } else {
            loggingInterceptor.setPrintLevel(HttpLoggingInterceptor.Level.NONE);
            loggingInterceptor.setColorLevel(Level.OFF);
        }

        builder.addInterceptor(loggingInterceptor);

        builder.readTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);
        builder.writeTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);
        builder.connectTimeout(DEFAULT_MILLISECONDS, TimeUnit.MILLISECONDS);

        builder.dns(new CustomDns());
        builder.proxySelector(proxySelector());
        builder.proxyAuthenticator(proxyAuthenticator());
        Object[] sslFallback = addSslFallback(builder);

        HttpHeaders.setUserAgent(Version.userAgent());

        OkHttpClient okHttpClient = builder.build();
        bindSslFallback(okHttpClient, sslFallback);
        OkGo.getInstance().setOkHttpClient(okHttpClient);

        defaultClient = okHttpClient;

        // 不重定向客户端与默认共用连接池/调度器，不再各攒一份；
        // 降级拦截器换一份自己的，孪生客户端也保持不重定向
        builder.connectionPool(okHttpClient.connectionPool());
        builder.dispatcher(okHttpClient.dispatcher());
        builder.followRedirects(false);
        builder.followSslRedirects(false);
        builder.interceptors().remove((okhttp3.Interceptor) sslFallback[0]);
        Object[] noRedirectFallback = addSslFallback(builder);
        noRedirectClient = builder.build();
        bindSslFallback(noRedirectClient, noRedirectFallback);

        initExoOkHttpClient();
        com.github.catvod.net.OkHttp.resetClient();
    }


    /**
     * 证书严格校验 + 坏证书降级：builder 建严格客户端，证书失败时
     * SslCompat 拦截器用信任所有证书的孪生客户端重试一次。
     * 返回 [拦截器, 孪生引用]，build 后调 bindSslFallback 绑定。
     */
    private static Object[] addSslFallback(OkHttpClient.Builder builder) {
        java.util.concurrent.atomic.AtomicReference<OkHttpClient> twin =
                new java.util.concurrent.atomic.AtomicReference<>();
        okhttp3.Interceptor fallback = SslCompat.fallbackInterceptor(twin);
        builder.addInterceptor(fallback);
        return new Object[]{fallback, twin};
    }

    @SuppressWarnings("unchecked")
    private static void bindSslFallback(OkHttpClient client, Object[] fallback) {
        SslCompat.bindUnsafeTwin(client, (okhttp3.Interceptor) fallback[0],
                (java.util.concurrent.atomic.AtomicReference<OkHttpClient>) fallback[1]);
    }
}
