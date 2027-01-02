package com.yingshiche.nativeui;

import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.view.Gravity;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.FileProvider;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.util.HawkConfig;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.qrcode.QRCodeWriter;
import com.orhanobut.hawk.Hawk;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 扫码同步 / 推送（与手机影视车协议对齐）：二维码只含一次性令牌，
 * 手机确认后 AES-256-GCM 加密直连局域网发送，3 分钟单次有效。
 * POST /sync 为 JSON 载荷，64KB 封顶；POST /file 仅 push 模式接收
 * APK / 压缩包文件（1B~2GB，分帧流式解密落盘，见 handleFile）。
 * 模式：keys 同步密钥 / push 扫码推送 / danmaku_shell / danmaku_logvar / login。
 */
public class YscQrActivity extends TvActivity {
    private static final long TTL_MS = 3 * 60_000L;
    private static final int MAX_BODY = 64 * 1024;
    private static final long MAX_FILE_SIZE = 2L * 1024 * 1024 * 1024;
    private static final int FILE_CHUNK_PLAIN = 256 * 1024;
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
                return "用手机影视车顶部扫一扫扫码，可推送接口、直播、视频，也可推送 APK 安装包和压缩包文件到电视";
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
                        String previousApi = Hawk.get(HawkConfig.API_URL, "");
                        ApiConfig.noteApiSwitch(previousApi, content);
                        if (ApiConfig.isNodeConfigUrl(previousApi)) {
                            ApiConfig.invalidateNode(previousApi);
                        }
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
        private volatile long expiresAt = System.currentTimeMillis() + TTL_MS;
        private volatile boolean transferring = false;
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
                    while (!stopped && (transferring
                            || System.currentTimeMillis() < expiresAt)) {
                        Socket client;
                        try {
                            client = socket.accept();
                        } catch (Throwable t) {
                            continue;
                        }
                        if (handle(client)) break;
                    }
                    if (!stopped && !transferring
                            && System.currentTimeMillis() >= expiresAt) {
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
                BufferedInputStream in = new BufferedInputStream(
                        socket.getInputStream(), 64 * 1024);
                String requestLine = readHeaderLine(in);
                if (requestLine == null) {
                    respond(socket, 404);
                    return false;
                }
                String[] parts = requestLine.split(" ");
                if (parts.length < 2 || !"POST".equals(parts[0])) {
                    respond(socket, 404);
                    return false;
                }
                String path = parts[1];
                int query = path.indexOf('?');
                if (query >= 0) path = path.substring(0, query);
                Map<String, String> headers = new HashMap<>();
                String line;
                int headerCount = 0;
                while ((line = readHeaderLine(in)) != null && !line.isEmpty()) {
                    if (++headerCount > 64) {
                        respond(socket, 400);
                        return false;
                    }
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        headers.put(line.substring(0, colon).trim()
                                        .toLowerCase(Locale.ROOT),
                                line.substring(colon + 1).trim());
                    }
                }
                String sentToken = headers.getOrDefault("x-pair-token", "");
                boolean tokenOk = MessageDigest.isEqual(
                        sentToken.getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8));
                if (!tokenOk) {
                    respond(socket, 403);
                    return false;
                }
                boolean chunked = headers.getOrDefault("transfer-encoding", "")
                        .toLowerCase(Locale.ROOT).contains("chunked");
                if ("/sync".equals(path)) return handleSync(socket, in, headers, chunked);
                if ("/file".equals(path)) return handleFile(socket, in, headers, chunked);
                respond(socket, 404);
                return false;
            } catch (Throwable t) {
                try {
                    respond(client, 400);
                } catch (Throwable ignored) {}
                return false;
            }
        }

        private boolean handleSync(Socket socket, BufferedInputStream in,
                                   Map<String, String> headers, boolean chunked) {
            try {
                InputStream body = chunked ? new ChunkedInputStream(in) : in;
                byte[] data;
                if (chunked) {
                    maybeExpectContinue(socket, headers);
                    data = readLimited(body, MAX_BODY);
                    if (data == null || data.length < 1) {
                        respond(socket, 403);
                        return false;
                    }
                } else {
                    long contentLength = parseLong(headers.get("content-length"), -1);
                    if (contentLength < 1 || contentLength > MAX_BODY) {
                        respond(socket, 403);
                        return false;
                    }
                    maybeExpectContinue(socket, headers);
                    data = readFullyBytes(body, (int) contentLength);
                    if (data == null) {
                        respond(socket, 400);
                        return false;
                    }
                }
                String plain = decrypt(token,
                        new JSONObject(new String(data, StandardCharsets.UTF_8)));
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
                    respond(socket, 400);
                } catch (Throwable ignored) {}
                return false;
            }
        }

        /**
         * 接收手机推送的文件（仅 push 模式）。协议：请求头 X-File-Name 为
         * URL 编码文件名，X-File-Size 为明文总大小，X-File-Sha256 为明文
         * SHA-256 hex；body 分帧 [4 字节大端密文长度][12 字节 IV]
         * [AES/GCM 密文]，明文块 256KB，key=SHA256(token)，
         * AAD=8 字节大端 chunkIndex（从 0 起）。
         * 流式解密写同目录临时文件，校验总大小与 SHA-256 后原子改名；
         * 失败删临时文件且不占一次性名额，可重新推送。传输开始后暂停
         * 二维码过期，失败则续期 3 分钟供重试。
         */
        private boolean handleFile(Socket socket, BufferedInputStream in,
                                   Map<String, String> headers, boolean chunked) {
            if (!"push".equals(recvMode)) {
                try {
                    respond(socket, 403);
                } catch (Throwable ignored) {}
                return false;
            }
            File temp = null;
            File dest = null;
            boolean transferStarted = false;
            boolean saved = false;
            String fileName = "";
            String ext = "";
            try {
                String rawName = headers.get("x-file-name");
                long fileSize = parseLong(headers.get("x-file-size"), -1);
                String expectSha = headers.getOrDefault("x-file-sha256", "")
                        .trim().toLowerCase(Locale.ROOT);
                fileName = rawName == null ? ""
                        : sanitizeFileName(URLDecoder.decode(rawName, "UTF-8"));
                ext = extensionOf(fileName);
                if (fileName.isEmpty() || !isAllowedFileExt(ext)
                        || fileSize < 1 || fileSize > MAX_FILE_SIZE
                        || !isHex64(expectSha)) {
                    respond(socket, 400);
                    postStatus("文件推送被拒绝：只接受 apk、zip、rar、7z、tar、gz、bz2、xz，"
                            + "大小 1B~2GB，可重新推送");
                    return false;
                }
                // 传输开始：暂停二维码过期，大文件传多久都不断；失败时再续期重试。
                transferring = true;
                transferStarted = true;
                expiresAt = Long.MAX_VALUE;
                socket.setSoTimeout(60000);
                File dir = chooseDownloadDir();
                if (dir == null) throw new IOException("电视没有可写的下载目录");
                long usable = dir.getUsableSpace();
                if (usable > 0 && usable < fileSize)
                    throw new IOException("电视存储空间不足");
                temp = new File(dir, ".ysc-recv-" + System.nanoTime() + ".part");
                if (!temp.createNewFile()) throw new IOException("临时文件创建失败");
                maybeExpectContinue(socket, headers);
                InputStream body = chunked ? new ChunkedInputStream(in) : in;
                byte[] key = MessageDigest.getInstance("SHA-256")
                        .digest(token.getBytes(StandardCharsets.UTF_8));
                MessageDigest digest = MessageDigest.getInstance("SHA-256");
                long received = 0;
                long chunkIndex = 0;
                int lastPercent = -1;
                long lastProgressAt = 0;
                postStatus("正在接收文件：" + fileName + " 0%（0 / "
                        + humanSize(fileSize) + "）");
                try (OutputStream out = new BufferedOutputStream(
                        new FileOutputStream(temp), FILE_CHUNK_PLAIN)) {
                    byte[] lenBuf = new byte[4];
                    byte[] iv = new byte[12];
                    while (received < fileSize) {
                        if (stopped) throw new IOException("接收已取消");
                        if (!readFully(body, lenBuf))
                            throw new IOException("文件传输中断");
                        int cipherLen = ((lenBuf[0] & 0xff) << 24)
                                | ((lenBuf[1] & 0xff) << 16)
                                | ((lenBuf[2] & 0xff) << 8)
                                | (lenBuf[3] & 0xff);
                        if (cipherLen < 17 || cipherLen > FILE_CHUNK_PLAIN + 16)
                            throw new IOException("文件分帧长度不对");
                        if (!readFully(body, iv))
                            throw new IOException("文件传输中断");
                        byte[] cipherBytes = new byte[cipherLen];
                        if (!readFully(body, cipherBytes))
                            throw new IOException("文件传输中断");
                        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                                new GCMParameterSpec(128, iv.clone()));
                        cipher.updateAAD(chunkAad(chunkIndex));
                        byte[] plain = cipher.doFinal(cipherBytes);
                        if (plain.length < 1 || plain.length > FILE_CHUNK_PLAIN
                                || received + plain.length > fileSize)
                            throw new IOException("文件分块大小不对");
                        out.write(plain);
                        digest.update(plain);
                        received += plain.length;
                        chunkIndex++;
                        int percent = (int) (received * 100 / fileSize);
                        long now = System.currentTimeMillis();
                        if (percent != lastPercent
                                && (now - lastProgressAt >= 500 || percent == 100)) {
                            lastPercent = percent;
                            lastProgressAt = now;
                            postStatus("正在接收文件：" + fileName + " " + percent
                                    + "%（" + humanSize(received) + " / "
                                    + humanSize(fileSize) + "）");
                        }
                    }
                    out.flush();
                }
                if (received != fileSize || temp.length() != fileSize)
                    throw new IOException("文件大小校验失败");
                if (!expectSha.equals(hex(digest.digest())))
                    throw new IOException("文件校验失败（SHA-256 不一致）");
                dest = uniqueDestFile(dir, fileName);
                moveAtomic(temp, dest);
                temp = null;
                saved = true;
                transferring = false;
                stopped = true;
                respond(socket, 200);
                postFileSaved(dest, ext);
                return true;
            } catch (Throwable t) {
                if (saved && dest != null) {
                    // 文件已落盘，只是回包失败：仍算成功并照常提示/拉安装器。
                    transferring = false;
                    stopped = true;
                    postFileSaved(dest, ext);
                    return true;
                }
                if (temp != null) {
                    try {
                        temp.delete();
                    } catch (Throwable ignored) {}
                }
                transferring = false;
                if (transferStarted && !stopped) {
                    // 失败不占一次性名额：二维码续期 3 分钟，手机可直接重推。
                    expiresAt = System.currentTimeMillis() + TTL_MS;
                }
                try {
                    respond(socket, 400);
                } catch (Throwable ignored) {}
                if (transferStarted && !stopped) {
                    String reason = t.getMessage();
                    postStatus("文件接收失败"
                            + (reason == null || reason.isEmpty() ? "" : "：" + reason)
                            + "，二维码已续期，可重新推送");
                }
                return false;
            }
        }

        private void postStatus(String text) {
            handler.post(() -> {
                if (receiver == Receiver.this) status.setText(text);
            });
        }

        private void postFileSaved(File dest, String ext) {
            boolean apk = "apk".equals(ext);
            String path = dest.getAbsolutePath();
            handler.post(() -> {
                if (receiver == Receiver.this) {
                    status.setText(apk
                            ? "已收到安装包：" + dest.getName() + "，已保存到 " + path
                                    + "，正在打开系统安装器"
                            : "已收到文件：" + dest.getName() + "，已保存到 " + path);
                }
                if (apk) launchInstaller(dest);
            });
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

    /** 保存目录：优先公共 Download/Yingshiche，无写权限回退应用专属 Download。 */
    private File chooseDownloadDir() {
        try {
            File pub = new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS), "Yingshiche");
            if (ensureWritableDir(pub)) return pub;
        } catch (Throwable ignored) {}
        try {
            File ext = getExternalFilesDir(null);
            if (ext != null) {
                File dir = new File(ext, "Download");
                if (ensureWritableDir(dir)) return dir;
            }
        } catch (Throwable ignored) {}
        try {
            File dir = new File(getFilesDir(), "Download");
            if (ensureWritableDir(dir)) return dir;
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean ensureWritableDir(File dir) {
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return false;
            // canWrite 在分区存储下可能误报，真写一个探针文件才算数。
            File probe = new File(dir, ".ysc-write-test-" + System.nanoTime());
            if (!probe.createNewFile()) return false;
            probe.delete();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 重名加时间戳后缀（扩展名前），仍重名再加序号。 */
    private static File uniqueDestFile(File dir, String fileName) {
        File dest = new File(dir, fileName);
        if (!dest.exists()) return dest;
        int dot = fileName.lastIndexOf('.');
        String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
        String suffix = dot > 0 ? fileName.substring(dot) : "";
        String stamp = new SimpleDateFormat("yyyyMMddHHmmss", Locale.ROOT)
                .format(new Date());
        dest = new File(dir, stem + "_" + stamp + suffix);
        int i = 1;
        while (dest.exists()) {
            dest = new File(dir, stem + "_" + stamp + "_" + i + suffix);
            i++;
        }
        return dest;
    }

    private static void moveAtomic(File from, File to) throws IOException {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            // 临时文件与目标同目录，rename 本身即原子改名。
            if (!from.renameTo(to)) throw new IOException("文件保存失败");
        }
    }

    /** APK 保存后自动拉起系统安装器（FileProvider 交文件，授权读权限）。 */
    private void launchInstaller(File apk) {
        try {
            Uri uri = FileProvider.getUriForFile(this,
                    getPackageName() + ".fileprovider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable t) {
            status.setText("安装包已保存到 " + apk.getAbsolutePath()
                    + "，拉起系统安装器失败，请手动安装");
        }
    }

    /** 只取文件名本身，去路径与控制字符，防目录穿越；超长截断保留扩展名。 */
    private static String sanitizeFileName(String raw) {
        if (raw == null) return "";
        String name = raw.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.trim();
        if (name.isEmpty() || name.startsWith(".")) return "";
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f) return "";
            if ("<>:\"|?*".indexOf(c) >= 0) c = '_';
            sb.append(c);
        }
        name = sb.toString();
        if (name.length() > 180) {
            int dot = name.lastIndexOf('.');
            String suffix = dot > 0 ? name.substring(dot) : "";
            if (suffix.length() > 16) suffix = "";
            name = name.substring(0, 180 - suffix.length()) + suffix;
        }
        return name;
    }

    private static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        if (dot <= 0 || dot == fileName.length() - 1) return "";
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static boolean isAllowedFileExt(String ext) {
        switch (ext) {
            case "apk":
            case "zip":
            case "rar":
            case "7z":
            case "tar":
            case "gz":
            case "bz2":
            case "xz":
                return true;
            default:
                return false;
        }
    }

    private static boolean isHex64(String s) {
        if (s == null || s.length() != 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!ok) return false;
        }
        return true;
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    private static byte[] chunkAad(long chunkIndex) {
        byte[] aad = new byte[8];
        for (int i = 7; i >= 0; i--) {
            aad[i] = (byte) (chunkIndex & 0xff);
            chunkIndex >>>= 8;
        }
        return aad;
    }

    private static String humanSize(long bytes) {
        if (bytes >= 1024L * 1024 * 1024)
            return String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0);
        if (bytes >= 1024L * 1024)
            return String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0);
        if (bytes >= 1024)
            return String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0);
        return bytes + " B";
    }

    /** 读一行 HTTP 头（字节级，不预读 body，避免二进制分帧被缓冲吞掉）。 */
    private static String readHeaderLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            buf.write(b);
            if (buf.size() > 16384) throw new IOException("header too long");
        }
        if (!any) return null;
        byte[] bytes = buf.toByteArray();
        int len = bytes.length;
        if (len > 0 && bytes[len - 1] == '\r') len--;
        return new String(bytes, 0, len, StandardCharsets.UTF_8);
    }

    private static boolean readFully(InputStream in, byte[] buf) throws IOException {
        int read = 0;
        while (read < buf.length) {
            int n = in.read(buf, read, buf.length - read);
            if (n < 0) return false;
            read += n;
        }
        return true;
    }

    private static byte[] readFullyBytes(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        return readFully(in, data) ? data : null;
    }

    /** 读到 EOF 为止，超过 limit 返回 null（chunked 的 /sync 封顶）。 */
    private static byte[] readLimited(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (out.size() + n > limit) return null;
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void maybeExpectContinue(Socket socket,
                                            Map<String, String> headers) throws IOException {
        String expect = headers.getOrDefault("expect", "");
        if (expect.toLowerCase(Locale.ROOT).contains("100-continue")) {
            socket.getOutputStream().write(
                    "HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
        }
    }

    private static long parseLong(String s, long fallback) {
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    /** Transfer-Encoding: chunked 解码（手机端流式发送时可能用到）。 */
    private static final class ChunkedInputStream extends InputStream {
        private final InputStream in;
        private long remaining = 0;
        private boolean needCrlf = false;
        private boolean done = false;

        ChunkedInputStream(InputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            if (done) return -1;
            if (remaining == 0 && !nextChunk()) return -1;
            int toRead = (int) Math.min(len, remaining);
            int n = in.read(b, off, toRead);
            if (n < 0) {
                done = true;
                return -1;
            }
            remaining -= n;
            if (remaining == 0) needCrlf = true;
            return n;
        }

        private boolean nextChunk() throws IOException {
            if (needCrlf) {
                String crlf = readHeaderLine(in);
                needCrlf = false;
                if (crlf == null) {
                    done = true;
                    return false;
                }
                if (!crlf.isEmpty()) throw new IOException("chunked framing");
            }
            String line = readHeaderLine(in);
            if (line == null) {
                done = true;
                return false;
            }
            int semi = line.indexOf(';');
            String sizeText = (semi >= 0 ? line.substring(0, semi) : line).trim();
            long size;
            try {
                size = Long.parseLong(sizeText, 16);
            } catch (NumberFormatException e) {
                throw new IOException("chunked size");
            }
            if (size == 0) {
                String trailer;
                while ((trailer = readHeaderLine(in)) != null && !trailer.isEmpty()) {
                    // 丢弃 trailer 头
                }
                done = true;
                return false;
            }
            remaining = size;
            return true;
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
