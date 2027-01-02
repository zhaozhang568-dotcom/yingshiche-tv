package com.yingshiche.nativeui;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Enumeration;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

/**
 * 扫码推送局域网小服务：电视弹窗打开时起、关弹窗即停。
 * 一次性令牌在二维码地址里，两分半钟过期，推送一次或取消即失效；
 * 手机同 WiFi 扫开网页粘贴推送。只绑局域网地址，不经外网。
 * 敏感字段已有值不回填网页、也不在本服务里留存，只记「已填写」；
 * 已填写的敏感字段带「清空」勾选：勾上推送该字段回 null（真清空），
 * 不勾且留空回 ""（保留原值），两者在电视端分得清。
 * 纯 Java 无 Android 依赖，可在桌面 JVM 模拟手机推送测试。
 */
final class QrPushServer {
    private final String title;
    private final String[] labels;
    private static final long TTL_MS = 150_000L; // 两分半钟
    private final String[] values; // 敏感字段已抹空，只留 filled 标记
    private final boolean[] filled;
    private final boolean[] sensitive;
    private final Consumer<String[]> onPush;
    private final Runnable onExpire;
    private final String token;
    private ServerSocket server;
    private Thread thread;
    // 多连接并发处理：手机浏览器预连/图标请求/半截连接不能堵住真正的推送。
    // 同时最多 8 条，超出的直接断开；停服/过期时全部连接一起断。
    private final Set<Socket> clients =
            Collections.synchronizedSet(new HashSet<>());
    private final Semaphore slots = new Semaphore(8);
    private volatile long expiresAt;
    private volatile boolean running;
    private volatile boolean pushed;

    QrPushServer(String title, String[] labels, String[] values,
                 Consumer<String[]> onPush, Runnable onExpire) {
        this.title = title == null ? "添加" : title;
        this.labels = labels;
        this.values = new String[labels.length];
        this.filled = new boolean[labels.length];
        this.sensitive = new boolean[labels.length];
        for (int i = 0; i < labels.length; i++) {
            String v = values != null && i < values.length && values[i] != null
                    ? values[i] : "";
            filled[i] = !v.trim().isEmpty();
            sensitive[i] = isSensitive(labels[i], v);
            this.values[i] = sensitive[i] ? "" : v;
        }
        this.onPush = onPush;
        this.onExpire = onExpire;
        byte[] b = new byte[12];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02x", x));
        token = sb.toString();
    }

    /** 敏感字段：令牌/密码/密钥/账号/Cookie/Auth/Key 类标签，或地址里
     *  带账号密码、令牌/Cookie/Auth 等参数。宁可多认（手机重填），
     *  不能把已有秘密回填到网页。 */
    static boolean isSensitive(String label, String value) {
        String l = label == null ? "" : label.toLowerCase(Locale.ROOT);
        String[] labelKeys = {"密码", "令牌", "密钥", "私钥", "授权码", "账号",
                "帐号", "用户名", "用户", "请求头", "客户端编号", "扩展参数",
                "cookie", "auth", "key", "token", "secret", "password",
                "passwd", "pwd", "header", "credential", "session",
                "client id", "client_id", "ext", "api", "bearer"};
        // "api" 只认 api key / apikey 组合，避免普通「API 地址」被误认；
        // 单独的 key（如站源唯一标识 key）按敏感处理不回填。
        for (String k : labelKeys) {
            if ("api".equals(k)) {
                if (l.contains("api key") || l.contains("apikey")
                        || l.contains("api_key")) return true;
            } else if ("ext".equals(k)) {
                if (l.contains("ext")) return true;
            } else if (l.contains(k)) return true;
        }
        String v = value == null ? "" : value.toLowerCase(Locale.ROOT);
        int scheme = v.indexOf("://");
        if (scheme >= 0) {
            int at = v.indexOf('@', scheme + 3);
            int slash = v.indexOf('/', scheme + 3);
            int query = v.indexOf('?', scheme + 3);
            int end = slash < 0 ? query : (query < 0 ? slash : Math.min(slash, query));
            if (at > scheme + 3 && (end < 0 || at < end)) return true;
        }
        String[] valueKeys = {"token=", "password=", "passwd=", "pwd=",
                "secret=", "api_key=", "apikey=", "api-key", "access_token",
                "cookie", "authorization", "bearer ", "session=", "sid=",
                "auth=", "key=", "credential", "private_key", "x-api-key",
                "set-cookie", "refresh_token", "client_secret"};
        for (String k : valueKeys) if (v.contains(k)) return true;
        // 裸 JWT（eyJ 开头三段）也算秘密
        String t = value == null ? "" : value.trim();
        return t.startsWith("eyJ") && t.split("\\.").length >= 3;
    }

    /** 起服务，返回手机要打开的地址；没局域网地址返回 null。只绑该局域网地址。 */
    String start() {
        String ip = localIp();
        if (ip == null) return null;
        try {
            server = new ServerSocket(0, 8, InetAddress.getByName(ip));
            server.setSoTimeout(1000); // 周期醒来查过期，不等下一个连接
        } catch (Throwable e) {
            server = null;
            return null;
        }
        int port = server.getLocalPort();
        expiresAt = System.currentTimeMillis() + TTL_MS;
        running = true;
        thread = new Thread(this::loop, "qr-push");
        thread.setDaemon(true);
        thread.start();
        return "http://" + ip + ":" + port + "/?t=" + token;
    }

    /** 停服：令牌立即失效，并断开正在处理的连接，取消后推送不能再保存。 */
    void stop() {
        synchronized (this) { running = false; }
        closeSockets();
    }

    boolean isRunning() { return running; }

    private boolean expired() {
        return expiresAt > 0 && System.currentTimeMillis() >= expiresAt;
    }

    private void closeSockets() {
        ServerSocket srv;
        synchronized (this) {
            srv = server;
            server = null;
        }
        try { if (srv != null) srv.close(); } catch (Throwable ignored) { /* 已关 */ }
        synchronized (clients) {
            for (Socket c : clients) {
                try { c.close(); } catch (Throwable ignored) { /* 已断 */ }
            }
            clients.clear();
        }
    }

    private void expire() {
        boolean notify;
        synchronized (this) {
            notify = running && !pushed;
            running = false;
        }
        closeSockets();
        if (notify && onExpire != null) {
            try { onExpire.run(); } catch (Throwable ignored) { /* 过期回调失败不影响停服 */ }
        }
    }

    /** 推送只认一次：完整请求读完、校验过后才在锁里占用；
     *  半截请求/坏请求不占一次性名额。 */
    private synchronized boolean claimPush() {
        if (!running || pushed || expired()) return false;
        pushed = true;
        return true;
    }

    /** 保存回调抛错时释放占用，手机可重推，不必回电视重扫。 */
    private synchronized void releaseClaim() {
        if (running && !expired()) pushed = false;
    }

    private void loop() {
        ServerSocket srv = server;
        while (running) {
            if (expired()) { expire(); break; }
            Socket s;
            try {
                s = srv.accept();
            } catch (SocketTimeoutException e) {
                continue; // 回到循环头查过期/停服
            } catch (Throwable e) {
                if (!running || srv.isClosed()) break;
                continue;
            }
            if (!running || expired() || !slots.tryAcquire()) {
                try { s.close(); } catch (Throwable ignored) { /* 已断 */ }
                if (expired()) { expire(); break; }
                continue;
            }
            clients.add(s);
            Thread worker = new Thread(() -> {
                try {
                    if (running) handle(s);
                } catch (Throwable ignored) {
                    // 单条连接坏掉只断这一条，不影响其它连接与一次性名额
                } finally {
                    clients.remove(s);
                    slots.release();
                    try { s.close(); } catch (Throwable ignored) { /* 已断 */ }
                    if (pushed) stop();
                }
            }, "qr-push-conn");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void handle(Socket s) throws Exception {
        // 整条请求 8 秒读完：半截连接占一条槽位到超时为止，
        // 不堵其它连接、更不占一次性推送名额。
        long deadline = System.currentTimeMillis() + 8000;
        s.setSoTimeout(8000);
        InputStream in = s.getInputStream();
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0; // 找 \r\n\r\n
        int c;
        boolean headComplete = false;
        while (head.size() < 16384) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) return;
            s.setSoTimeout((int) Math.max(1, remain));
            c = in.read();
            if (c == -1) break;
            head.write(c);
            if (state == 0 && c == '\r') state = 1;
            else if (state == 1 && c == '\n') state = 2;
            else if (state == 2 && c == '\r') state = 3;
            else if (state == 3 && c == '\n') { headComplete = true; break; }
            else state = 0;
        }
        if (!headComplete) return; // 半截请求头：直接断，不占名额
        String req = new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
        String[] lines = req.split("\r\n");
        if (lines.length == 0) return;
        String[] first = lines[0].split(" ");
        if (first.length < 2) return;
        String method = first[0], path = first[1];
        Map<String, String> query = parseParams(
                path.contains("?") ? path.substring(path.indexOf('?') + 1) : "");
        String given = query.get("t");
        boolean tokenOk = given != null && java.security.MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8),
                given.getBytes(StandardCharsets.UTF_8));
        if (!tokenOk || !running || pushed || expired()) {
            respond(s, 403, page("链接已失效", "回电视重新扫码。"));
            return;
        }
        if ("GET".equals(method)) {
            respond(s, 200, formPage());
            return;
        }
        if (!"POST".equals(method)) {
            respond(s, 405, page("不支持", ""));
            return;
        }
        int len = -1;
        String contentType = "";
        for (String line : lines) {
            String low = line.toLowerCase(Locale.ROOT);
            if (low.startsWith("content-length:")) {
                int parsed;
                try {
                    parsed = Integer.parseInt(line.substring(15).trim());
                } catch (NumberFormatException e) {
                    respond(s, 400, page("请求不对", "回电视重新扫码。"));
                    return;
                }
                if (len >= 0 && len != parsed) {
                    respond(s, 400, page("请求不对", "回电视重新扫码。"));
                    return;
                }
                len = parsed;
            } else if (low.startsWith("content-type:")) {
                contentType = low.substring(13).trim();
            }
        }
        if (len < 0) {
            respond(s, 400, page("请求不对", "回电视重新扫码。"));
            return;
        }
        if (len > 262144) {
            respond(s, 413, page("内容太长", ""));
            return;
        }
        if (!contentType.isEmpty()
                && !contentType.startsWith("application/x-www-form-urlencoded")) {
            respond(s, 400, page("请求不对", "回电视重新扫码。"));
            return;
        }
        byte[] body = new byte[len];
        int off = 0;
        while (off < len) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) return; // 半截正文超时：不占名额
            s.setSoTimeout((int) Math.max(1, remain));
            int n = in.read(body, off, len - off);
            if (n < 0) return; // 正文没读满就断：不占名额
            off += n;
        }
        Map<String, String> form = parseParams(
                new String(body, 0, off, StandardCharsets.UTF_8));
        boolean anyField = false;
        for (int i = 0; i < labels.length; i++) {
            if (form.containsKey("f" + i) || form.containsKey("c" + i)) {
                anyField = true;
                break;
            }
        }
        if (!anyField) {
            respond(s, 400, page("没收到内容", "回手机页面填好再推送。"));
            return;
        }
        String[] out = new String[labels.length];
        for (int i = 0; i < labels.length; i++) {
            // 勾了清空：回 null 表示真清空（哪怕框里还填了字也以清空为准）；
            // 没勾留空回 ""，电视端据此保留原秘密
            if (sensitive[i] && filled[i] && form.containsKey("c" + i)) {
                out[i] = null;
                continue;
            }
            String v = form.get("f" + i);
            out[i] = v == null ? "" : v.trim();
        }
        if (!claimPush()) {
            respond(s, 403, page("链接已失效", "回电视重新扫码。"));
            return;
        }
        try {
            onPush.accept(out);
        } catch (Throwable e) {
            releaseClaim();
            respond(s, 500, page("推送失败", "再点一次推送试试。"));
            return;
        }
        respond(s, 200, page("已发送到电视", "电视确认后保存，可以关掉这个页面了。"));
    }

    private void respond(Socket s, int code, String html) throws Exception {
        byte[] b = html.getBytes(StandardCharsets.UTF_8);
        OutputStream o = s.getOutputStream();
        String reason = code == 200 ? "OK" : code == 400 ? "Bad Request"
                : code == 403 ? "Forbidden"
                : code == 405 ? "Method Not Allowed"
                : code == 500 ? "Internal Server Error" : "Payload Too Large";
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + b.length + "\r\n"
                + "Cache-Control: no-store\r\nConnection: close\r\n\r\n";
        o.write(head.getBytes(StandardCharsets.ISO_8859_1));
        o.write(b);
        o.flush();
    }

    private Map<String, String> parseParams(String s) {
        Map<String, String> m = new HashMap<>();
        if (s == null || s.isEmpty()) return m;
        for (String pair : s.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            try {
                m.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                        URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
            } catch (Throwable ignored) { /* 坏编码的一对参数跳过 */ }
        }
        return m;
    }

    private String formPage() {
        StringBuilder f = new StringBuilder();
        for (int i = 0; i < labels.length; i++) {
            String label = labels[i] == null ? "" : labels[i];
            String val = values[i] == null ? "" : values[i];
            f.append("<label>").append(esc(label)).append("</label>");
            if (sensitive[i]) {
                // 敏感字段不回填已有秘密：只提示已填写，留空保存保留原值
                f.append("<input type=password autocomplete=off name=f").append(i)
                        .append(" placeholder=\"")
                        .append(filled[i] ? "已填写，留空不改" : "粘贴到这里")
                        .append("\">");
                if (filled[i]) {
                    f.append("<label class=clear><input type=checkbox name=c")
                            .append(i)
                            .append(" value=1> 清空这一项（勾上推送后真清空）</label>");
                }
            } else if (label.length() > 24 || val.length() > 80) {
                f.append("<textarea name=f").append(i).append(" rows=3>")
                        .append(esc(val)).append("</textarea>");
            } else {
                f.append("<input name=f").append(i)
                        .append(" value=\"").append(esc(val))
                        .append("\" placeholder=\"粘贴到这里\">");
            }
        }
        return "<!doctype html><html><head><meta charset=utf-8>"
                + "<meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<title>Yingshiche 推送</title><style>"
                + "body{margin:0;background:#07101e;color:#fff;font-family:sans-serif}"
                + ".box{max-width:520px;margin:0 auto;padding:28px 22px}"
                + ".logo{font-size:30px;font-style:italic}.logo b{color:#8ec9e8}"
                + ".line{height:3px;background:#f5a623;margin:4px 0 2px;width:118px}"
                + ".line2{height:2px;background:#35c4dc;width:96px}"
                + "h1{font-size:28px;margin:26px 0 6px}.sub{color:#a9b7cc;margin:0 0 8px}"
                + "label{display:block;color:#8ec9e8;margin:20px 0 8px;font-size:15px}"
                + "label.clear{color:#f0b4b4;margin:10px 0 0;font-size:15px}"
                + "label.clear input{width:auto;margin-right:8px;transform:scale(1.3)}"
                + "input,textarea{width:100%;box-sizing:border-box;background:#0d1c31;"
                + "border:1px solid #35506f;border-radius:14px;color:#fff;"
                + "padding:16px;font-size:17px}"
                + "button{width:100%;margin-top:30px;background:#8ec9e8;color:#07101e;"
                + "border:0;border-radius:16px;padding:18px;font-size:20px;font-weight:700}"
                + ".foot{color:#a9b7cc;margin-top:18px;font-size:14px}</style></head>"
                + "<body><div class=box><div class=logo>影视<b>车</b></div>"
                + "<div class=line></div><div class=line2></div>"
                + "<h1>" + esc(title) + "</h1>"
                + "<p class=sub>推送到电视 · 同一 WiFi</p>"
                + "<form method=post action='/push?t=" + token + "'>"
                + f + "<button type=submit>推送到电视</button></form>"
                + "<p class=foot>只在家里局域网传，不经过外网；链接两分半钟内有效，只能推送一次</p>"
                + "</div></body></html>";
    }

    private String page(String h, String p) {
        return "<!doctype html><html><head><meta charset=utf-8>"
                + "<meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<title>Yingshiche</title></head>"
                + "<body style='margin:0;background:#07101e;color:#fff;"
                + "font-family:sans-serif;text-align:center;padding:80px 24px'>"
                + "<h1>" + esc(h) + "</h1><p style='color:#a9b7cc'>"
                + esc(p) + "</p></body></html>";
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;");
    }

    /** 局域网 IPv4：只认私有地址，按网卡打分选最像家里 WiFi/有线的，
     *  VPN/隧道/移动数据网卡一律避开（选了手机扫不开）。没有就返回
     *  null 不起服务，绝不绑公网地址。 */
    static String localIp() {
        String best = null;
        int bestScore = -1;
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                String name = ni.getName().toLowerCase(Locale.ROOT);
                String display = ni.getDisplayName() == null ? ""
                        : ni.getDisplayName().toLowerCase(Locale.ROOT);
                if (isTunnelName(name) || isTunnelName(display)) continue;
                int score;
                if (name.startsWith("wlan") || name.startsWith("wifi")) score = 100;
                else if (name.startsWith("eth") || name.startsWith("en")) score = 90;
                else if (name.startsWith("ap")) score = 70; // 电视开热点
                else if (name.startsWith("usb") || name.startsWith("rndis")) score = 40;
                else score = 10;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!(a instanceof Inet4Address) || a.isLoopbackAddress()
                            || a.isLinkLocalAddress() || !a.isSiteLocalAddress())
                        continue;
                    String ip = a.getHostAddress();
                    int s = score;
                    if (ip.startsWith("192.168.")) s += 6;
                    else if (ip.startsWith("10.")) s += 3;
                    else if (ip.startsWith("172.")) s += 1;
                    // 198.18/15 是代理 fake-ip 段，不是家里局域网
                    if (ip.startsWith("198.18.") || ip.startsWith("198.19.")) continue;
                    if (s > bestScore) { bestScore = s; best = ip; }
                }
            }
        } catch (Throwable ignored) { /* 枚举网卡失败按无局域网处理 */ }
        return best;
    }

    private static boolean isTunnelName(String name) {
        String[] bad = {"tun", "tap", "ppp", "wg", "utun", "vpn", "clash",
                "meta", "tailscale", "zerotier", "rmnet", "ccmni", "pdp",
                "wwan", "cellular", "ipsec", "gre", "sit", "dummy"};
        for (String b : bad) if (name.startsWith(b) || name.contains(b)) return true;
        return false;
    }
}
