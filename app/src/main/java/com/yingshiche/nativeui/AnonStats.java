package com.yingshiche.nativeui;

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
 * 匿名统计：只报版本号、32/64 位、设备型号和本地随机编号，
 * 不报看什么、账号、接口。设置「关于」页可关（默认开），关了不报；
 * 免责声明未同意不报。启动后延后后台报一次，每天最多成功报一次，
 * 失败静默，不影响启动流畅。
 *
 * 开关/编号/上次日期只存本机 SharedPreferences（不进 Hawk 备份/同步）。
 */
final class AnonStats {
    private AnonStats() {}

    private static final String PREFS = "anon_stats";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_ID = "id";
    private static final String KEY_LAST_DATE = "last_date";
    private static final String PING_URL = "https://stats.wentuo.fun/ping";
    // 延后上报，不跟首帧/首页加载抢资源（32 位轻量档再晚一点）
    private static final long DELAY_MS = 20_000;
    private static final long DELAY_LITE_MS = 30_000;

    private static final AtomicBoolean SCHEDULED = new AtomicBoolean(false);

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context ctx) {
        try {
            return prefs(ctx).getBoolean(KEY_ENABLED, true);
        } catch (Throwable e) {
            return true;
        }
    }

    static void setEnabled(Context ctx, boolean on) {
        try {
            prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply();
        } catch (Throwable ignored) {}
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
            // 延后期间用户可能关掉开关：报之前再查一次，关了不报
            if (!isEnabled(app)) return;
            // 免责声明未同意不报（键与 MainActivity 同：disclaimerAcceptedVersion>=2）
            Integer accepted = Hawk.get("disclaimerAcceptedVersion", 0);
            if (accepted == null || accepted < 2) return;

            SharedPreferences sp = prefs(app);
            String today = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
                    .format(new Date());
            if (today.equals(sp.getString(KEY_LAST_DATE, ""))) return;

            String id = sp.getString(KEY_ID, "");
            if (id == null || id.isEmpty()) {
                id = UUID.randomUUID().toString();
                sp.edit().putString(KEY_ID, id).apply();
            }
            String version = "";
            try {
                String v = app.getPackageManager()
                        .getPackageInfo(app.getPackageName(), 0).versionName;
                if (v != null) version = v;
            } catch (Throwable ignored) {}
            // 按实际运行包位数报：32 位包在 64 位机器上也报 32
            String abi = Process.is64Bit() ? "64" : "32";
            String model = Build.MODEL == null ? "" : Build.MODEL;

            JSONObject body = new JSONObject();
            body.put("id", id);
            body.put("version", version);
            body.put("abi", abi);
            body.put("model", model);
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
            // 成功才记日期：失败静默，下次启动再试；同一天成功后不再报
            if (code >= 200 && code < 300) {
                sp.edit().putString(KEY_LAST_DATE, today).apply();
            }
        } catch (Throwable ignored) {
            // 失败静默，不弹窗、不重试、不影响使用
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
