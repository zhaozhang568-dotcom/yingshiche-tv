package com.feiplay.nativeui;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Gravity;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.util.HawkConfig;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 扫码同步 / 推送（与手机影视车协议对齐）：二维码只含一次性令牌，
 * 手机确认后 AES-256-GCM 加密直连局域网发送，3 分钟单次有效，64KB 封顶。
 * 模式：keys 同步密钥 / push 扫码推送 / danmaku_shell / danmaku_logvar / login。
 */
public class YscQrActivity extends TvActivity {
    private static final long TTL_MS = 3 * 60_000L;
    private static final int MAX_BODY = 64 * 1024;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String mode = "keys";
    private TextView status;
    private ImageView qrView;
    private Receiver receiver;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        String m = getIntent() == null ? null : getIntent().getStringExtra("mode");
        if (m != null && !m.isEmpty()) mode = m;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setBackgroundColor(Ui.BG);
        root.setPadding(Ui.dp(this, 40), Ui.dp(this, 24), Ui.dp(this, 40), Ui.dp(this, 24));
        TextView title = Ui.text(this, "扫码同步 / 推送", 26, Ui.TEXT);
        root.addView(title);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER);
        String[][] modes = {
                {"同步密钥", "keys"}, {"扫码推送", "push"},
                {"壳子弹幕", "danmaku_shell"}, {"LogVar弹幕", "danmaku_logvar"},
                {"登录同步", "login"}};
        Button first = null;
        for (String[] pair : modes) {
            Button b = Ui.capsule(this, pair[0], pair[1].equals(mode));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 40));
            lp.leftMargin = Ui.dp(this, 6);
            lp.rightMargin = Ui.dp(this, 6);
            chips.addView(b, lp);
            if (first == null) first = b;
            b.setOnClickListener(v -> {
                mode = pair[1];
                startReceiver();
            });
        }
        LinearLayout.LayoutParams chipsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        chipsLp.topMargin = Ui.dp(this, 16);
        root.addView(chips, chipsLp);
        qrView = new ImageView(this);
        qrView.setBackgroundColor(Color.WHITE);
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(Ui.dp(this, 300), Ui.dp(this, 300));
        qrLp.topMargin = Ui.dp(this, 20);
        root.addView(qrView, qrLp);
        status = Ui.text(this, "", 16, Ui.MUTED);
        status.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = Ui.dp(this, 16);
        root.addView(status, stLp);
        setContentView(root);
        if (first != null) first.requestFocus();
        startReceiver();
    }

    private void startReceiver() {
        stopReceiver();
        status.setText(hint());
        receiver = new Receiver(mode);
        receiver.start();
        handler.postDelayed(() -> {
            if (receiver == null) return;
            String text = receiver.qrText();
            if (text == null) {
                status.setText("没拿到电视局域网地址，确认电视已连 Wi-Fi/网线再重试");
            } else {
                try {
                    qrView.setImageBitmap(qrBitmap(text, 720));
                } catch (Throwable t) {
                    status.setText("二维码生成失败，返回重试");
                }
            }
        }, 400);
    }

    private String hint() {
        switch (mode) {
            case "push":
                return "用手机影视车顶部扫一扫扫码，可推送接口、直播、视频";
            case "danmaku_shell":
                return "用手机影视车顶部扫一扫扫码，填好壳子弹幕地址推过来";
            case "danmaku_logvar":
                return "用手机影视车顶部扫一扫扫码，填好 LogVar 地址推过来";
            case "login":
                return "用手机影视车顶部扫一扫扫码，账号密码自动同步，imei 在电视上自己填";
            default:
                return "用手机影视车顶部扫一扫扫码，同步 TMDB / MDBList / Trakt 密钥";
        }
    }

    private void stopReceiver() {
        if (receiver != null) receiver.stop();
        receiver = null;
    }

    @Override
    protected void onDestroy() {
        stopReceiver();
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private static Bitmap qrBitmap(String text, int size) throws Exception {
        com.google.zxing.common.BitMatrix matrix =
                new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size);
        Bitmap bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        for (int x = 0; x < size; x++)
            for (int y = 0; y < size; y++)
                bitmap.setPixel(x, y, matrix.get(x, y) ? Color.BLACK : Color.WHITE);
        return bitmap;
    }

    /** 落地手机发来的载荷，返回已应用项标签；空表表示拒绝。 */
    private List<String> applyPayload(JSONObject json) {
        List<String> out = new ArrayList<>();
        try {
            if ("keys".equals(mode)) {
                putIf(json, "tmdbAccessToken", "tmdbAccessToken", "TMDB Access Token", out);
                putIf(json, "tmdbMdbListApiKey", "tmdbMdbListApiKey", "MDBList API Key", out);
                putIf(json, "tmdbApiProxy", "tmdbApiProxy", "TMDB API 代理", out);
                putIf(json, "tmdbImageProxy", "tmdbImageProxy", "TMDB 图片代理", out);
                putIf(json, "traktClientId", "trakt_client_id", "Trakt Client ID", out);
                putIf(json, "traktApiProxy", "trakt_api_proxy", "Trakt API 中转", out);
                JSONObject trakt = json.optJSONObject("trakt");
                if (trakt != null) {
                    // 手机端载荷是 {tokens:{access,refresh,expiresAt}, user:{...}}，
                    // 必须拆开落盘；整包存进 trakt_tokens 会让状态判定读不到 access。
                    JSONObject tokens = trakt.optJSONObject("tokens");
                    if (tokens == null) tokens = trakt; // 兼容旧版扁平格式
                    String access = tokens.optString("access").trim();
                    String refresh = tokens.optString("refresh").trim();
                    if (!access.isEmpty() && !"null".equals(access)
                            && !refresh.isEmpty() && !"null".equals(refresh)) {
                        Hawk.put("trakt_tokens", new JSONObject()
                                .put("access", access).put("refresh", refresh)
                                .put("expiresAt", tokens.optLong("expiresAt")).toString());
                        JSONObject user = trakt.optJSONObject("user");
                        if (user != null && !user.optString("username").trim().isEmpty()) {
                            Hawk.put("trakt_user", user.toString());
                        }
                        out.add("Trakt 登录令牌");
                    }
                }
            } else if ("login".equals(mode)) {
                String user = json.optString("loginUser").trim();
                String pass = json.optString("loginPass");
                if (!user.isEmpty() && !pass.isEmpty()) {
                    // 同步到登录框预填（加密存）；imei 已填过直接完成登录
                    boolean done = YscLogin.saveFromQr(user, pass);
                    out.add("用户名");
                    out.add("密码");
                    out.add(done ? "已登录" : "回登录框填 imei");
                }
            } else {
                String type = json.optString("pushType").trim();
                String content = json.optString("pushContent").trim();
                String name = json.optString("pushName").trim();
                if (name.length() > 60) name = name.substring(0, 60);
                if (content.isEmpty() || content.length() > 8000) return out;
                boolean needHttp = !"video".equals(type);
                if (needHttp && !content.startsWith("http://") && !content.startsWith("https://"))
                    return out;
                switch (type) {
                    case "api": {
                        ArrayList<String> lines = Hawk.get(HawkConfig.API_LINE_LIST,
                                new ArrayList<String>());
                        if (!lines.contains(content)) lines.add(0, content);
                        Hawk.put(HawkConfig.API_LINE_LIST, lines);
                        Hawk.put(HawkConfig.API_URL, content);
                        out.add("接口配置");
                        handler.post(() -> {
                            try {
                                ApiConfig.get().loadConfig(false, new ApiConfig.LoadConfigCallback() {
                                    @Override public void success() {}
                                    @Override public void error(String msg) {}
                                    @Override public void notice(String msg) {}
                                }, YscQrActivity.this);
                            } catch (Throwable ignored) {}
                            startActivity(new Intent(YscQrActivity.this, MainActivity.class));
                        });
                        break;
                    }
                    case "live": {
                        JSONArray list;
                        try {
                            list = new JSONArray(Hawk.get("mobile_live_configs", "[]"));
                        } catch (Throwable t) {
                            list = new JSONArray();
                        }
                        String id = String.valueOf(System.currentTimeMillis());
                        JSONObject entry = new JSONObject();
                        entry.put("id", id);
                        entry.put("name", name.isEmpty() ? "扫码直播" : name);
                        entry.put("url", content);
                        JSONArray next = new JSONArray();
                        next.put(entry);
                        for (int i = 0; i < list.length(); i++) {
                            JSONObject o = list.optJSONObject(i);
                            if (o != null && !content.equals(o.optString("url"))) next.put(o);
                        }
                        Hawk.put("mobile_live_configs", next.toString());
                        Hawk.put("mobile_live_current", id);
                        Hawk.put(HawkConfig.LIVE_API_URL, content);
                        Hawk.put("mobile_live_revision", System.currentTimeMillis());
                        out.add("直播源");
                        handler.post(() -> startActivity(
                                new Intent(YscQrActivity.this, LiveActivity.class)));
                        break;
                    }
                    case "video": {
                        out.add("视频链接");
                        final String link = content;
                        handler.post(() -> {
                            Intent detail = Ui.detailIntent(YscQrActivity.this,
                                    "push_agent", link, "扫码视频", "");
                            startActivity(detail);
                        });
                        break;
                    }
                    case "danmaku":
                    case "danmaku_shell": {
                        String base = trimSlash(content);
                        Hawk.put("danmaku_shell_base", base);
                        Hawk.put(HawkConfig.DANMU_API, base);
                        out.add("壳子弹幕地址");
                        break;
                    }
                    case "danmaku_logvar": {
                        String base = trimSlash(content);
                        JSONArray list;
                        try {
                            list = new JSONArray(Hawk.get("mobile_logvar_sources", "[]"));
                        } catch (Throwable t) {
                            list = new JSONArray();
                        }
                        JSONArray next = new JSONArray();
                        JSONObject entry = new JSONObject();
                        entry.put("id", String.valueOf(System.currentTimeMillis()));
                        entry.put("name", name.isEmpty() ? "LogVar 接口" : name);
                        entry.put("url", base);
                        next.put(entry);
                        for (int i = 0; i < list.length(); i++) {
                            JSONObject o = list.optJSONObject(i);
                            if (o != null && !base.equals(trimSlash(o.optString("url")))) next.put(o);
                        }
                        Hawk.put("mobile_logvar_sources", next.toString());
                        out.add("LogVar地址");
                        break;
                    }
                    default:
                        break;
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private void putIf(JSONObject json, String field, String hawkKey, String label,
                       List<String> out) {
        String v = json.optString(field).trim();
        if (!v.isEmpty()) {
            Hawk.put(hawkKey, v);
            out.add(label);
        }
    }

    private static String trimSlash(String s) {
        String v = s == null ? "" : s.trim();
        while (v.endsWith("/")) v = v.substring(0, v.length() - 1);
        return v;
    }

    private final class Receiver {
        private final String recvMode;
        private final String token;
        private final long expiresAt = System.currentTimeMillis() + TTL_MS;
        private volatile ServerSocket server;
        private volatile boolean stopped = false;

        Receiver(String recvMode) {
            this.recvMode = recvMode;
            byte[] raw = new byte[32];
            new SecureRandom().nextBytes(raw);
            token = Base64.encodeToString(raw,
                    Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
        }

        String qrText() {
            String host = lanIpv4();
            ServerSocket s = server;
            if (host == null || s == null) return null;
            try {
                return "ysctv://sync?v=1&m=" + recvMode
                        + "&h=" + URLEncoder.encode(host, "UTF-8")
                        + "&p=" + s.getLocalPort()
                        + "&t=" + URLEncoder.encode(token, "UTF-8")
                        + "&e=" + expiresAt;
            } catch (Throwable t) {
                return null;
            }
        }

        void start() {
            new Thread(() -> {
                try {
                    ServerSocket socket = new ServerSocket(0);
                    server = socket;
                    socket.setSoTimeout(5000);
                    while (!stopped && System.currentTimeMillis() < expiresAt) {
                        Socket client;
                        try {
                            client = socket.accept();
                        } catch (Throwable t) {
                            continue;
                        }
                        if (handle(client)) break;
                    }
                    if (!stopped && System.currentTimeMillis() >= expiresAt) {
                        handler.post(() -> status.setText("二维码已过期，切换模式或返回重开再扫"));
                    }
                } catch (Throwable t) {
                    if (!stopped) handler.post(() ->
                            status.setText("接收服务启动失败，返回重试"));
                } finally {
                    stop();
                }
            }, "ysc-qr-recv").start();
        }

        private boolean handle(Socket client) {
            try (Socket socket = client) {
                if (!socket.getInetAddress().isSiteLocalAddress()
                        && !socket.getInetAddress().isLoopbackAddress()) {
                    respond(socket, 403);
                    return false;
                }
                socket.setSoTimeout(10000);
                BufferedReader reader = new BufferedReader(new InputStreamReader(
                        socket.getInputStream(), StandardCharsets.UTF_8));
                String requestLine = reader.readLine();
                if (requestLine == null || !requestLine.startsWith("POST /sync")) {
                    respond(socket, 404);
                    return false;
                }
                int contentLength = 0;
                String sentToken = "";
                String line;
                while ((line = reader.readLine()) != null && !line.isEmpty()) {
                    String lower = line.toLowerCase(java.util.Locale.ROOT);
                    if (lower.startsWith("content-length:"))
                        contentLength = parseInt(line.substring(15).trim());
                    if (lower.startsWith("x-pair-token:"))
                        sentToken = line.substring(13).trim();
                }
                boolean tokenOk = MessageDigest.isEqual(
                        sentToken.getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8));
                if (!tokenOk || contentLength < 1 || contentLength > MAX_BODY) {
                    respond(socket, 403);
                    return false;
                }
                char[] body = new char[contentLength];
                int read = 0;
                while (read < contentLength) {
                    int n = reader.read(body, read, contentLength - read);
                    if (n < 0) break;
                    read += n;
                }
                String plain = decrypt(token, new JSONObject(new String(body, 0, read)));
                List<String> applied = applyPayload(new JSONObject(plain));
                if (applied.isEmpty()) {
                    respond(socket, 400);
                    return false;
                }
                respond(socket, 200);
                stopped = true;
                handler.post(() -> status.setText(
                        "已收到：" + String.join("、", applied) + "，已保存"));
                return true;
            } catch (Throwable t) {
                try {
                    respond(client, 400);
                } catch (Throwable ignored) {}
                return false;
            }
        }

        private void respond(Socket socket, int code) throws Exception {
            String text = "HTTP/1.1 " + code + " OK\r\nContent-Length: 2\r\n"
                    + "Connection: close\r\n\r\nok";
            socket.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
        }

        void stop() {
            stopped = true;
            try {
                if (server != null) server.close();
            } catch (Throwable ignored) {}
            server = null;
        }
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return 0;
        }
    }

    private static String decrypt(String token, JSONObject json) throws Exception {
        byte[] iv = Base64.decode(json.getString("iv"), Base64.NO_WRAP);
        byte[] data = Base64.decode(json.getString("data"), Base64.NO_WRAP);
        byte[] key = MessageDigest.getInstance("SHA-256")
                .digest(token.getBytes(StandardCharsets.UTF_8));
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
    }

    private static String lanIpv4() {
        try {
            List<NetworkInterface> ifaces =
                    Collections.list(NetworkInterface.getNetworkInterfaces());
            ifaces.sort((a, b) -> Boolean.compare(
                    b.getName().startsWith("wlan") || b.getName().startsWith("eth"),
                    a.getName().startsWith("wlan") || a.getName().startsWith("eth")));
            for (NetworkInterface ni : ifaces) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (java.net.InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address && addr.isSiteLocalAddress())
                        return addr.getHostAddress();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }
}
