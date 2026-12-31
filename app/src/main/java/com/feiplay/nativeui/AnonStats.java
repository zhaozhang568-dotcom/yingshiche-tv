package com.feiplay.nativeui;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Process;

import com.orhanobut.hawk.Hawk;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 匿名统计（内置默认开，关于页不显示开关）：只报版本号、32/64 位、
 * 设备型号、安卓版本、本地随机编号，不报看什么、账号、接口。
 * 免责声明未同意不报。启动后延后后台报一次；同一天同一版本只成功
 * 报一次，换了版本当天立刻可再报（升版当天后台就能看到新版本），
 * 失败静默，不影响启动流畅。
 *
 * 编号/上次日期+版本只存本机 SharedPreferences（不进 Hawk 备份/同步）。
 */
final class AnonStats {
    private AnonStats() {}

    private static final String PREFS = "anon_stats";
    private static final String KEY_ID = "id";
    private static final String KEY_LAST_DATE = "last_date";
    private static final String KEY_LAST_VERSION = "last_version";
    private static final String PING_URL = "https://stats.wentuo.fun/ping";
    // 延后上报，不跟首帧/首页加载抢资源（32 位轻量档再晚一点）
    private static final long DELAY_MS = 20_000;
    private static final long DELAY_LITE_MS = 30_000;

    private static final AtomicBoolean SCHEDULED = new AtomicBoolean(false);

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 启动后调用：延后在后台报一次。同一进程只排一次。 */
    static void schedule(Context ctx) {
        if (ctx == null || !SCHEDULED.compareAndSet(false, true)) return;
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                Thread.sleep(Ui.lite32() ? DELAY_LITE_MS : DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            ping(app);
        }, "anon-stats").start();
    }

    private static void ping(Context app) {
        HttpURLConnection conn = null;
        try {
            // 免责声明未同意不报（键与 MainActivity 同：disclaimerAcceptedVersion>=2）
            Integer accepted = Hawk.get("disclaimerAcceptedVersion", 0);
            if (accepted == null || accepted < 2) return;

            SharedPreferences sp = prefs(app);
            String today = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
                    .format(new Date());
            String version = "";
            try {
                String v = app.getPackageManager()
                        .getPackageInfo(app.getPackageName(), 0).versionName;
                if (v != null) version = v;
            } catch (Throwable ignored) {}
            // 同一天同版本已报过才跳过；版本变了（升版当天）立刻再报。
            // 旧版只存了日期没存版本：last_version 为空时不跳过，补报一次。
            if (today.equals(sp.getString(KEY_LAST_DATE, ""))
                    && version.equals(sp.getString(KEY_LAST_VERSION, ""))) return;

            String id = sp.getString(KEY_ID, "");
            if (id == null || id.isEmpty()) {
                id = UUID.randomUUID().toString();
                sp.edit().putString(KEY_ID, id).apply();
            }
            // 按实际运行包位数报：32 位包在 64 位机器上也报 32
            String abi = Process.is64Bit() ? "64" : "32";
            String model = Build.MODEL == null ? "" : Build.MODEL;
            String android = Build.VERSION.RELEASE == null ? "" : Build.VERSION.RELEASE;

            JSONObject body = new JSONObject();
            body.put("id", id);
            body.put("version", version);
            body.put("abi", abi);
            body.put("model", model);
            body.put("android", android);
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);

            conn = (HttpURLConnection) new URL(PING_URL).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(5_000);
            conn.setReadTimeout(5_000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type",
                    "application/json; charset=utf-8");
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(payload);
            }
            int code = conn.getResponseCode();
            // 成功才记日期+版本：失败静默，下次启动再试
            if (code >= 200 && code < 300) {
                sp.edit().putString(KEY_LAST_DATE, today)
                        .putString(KEY_LAST_VERSION, version).apply();
            }
        } catch (Throwable ignored) {
            // 失败静默，不弹窗、不重试、不影响使用
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
