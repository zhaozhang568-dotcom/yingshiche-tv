package com.feiplay.nativeui;

import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.server.ControlManager;

/** 复用 Kore core 初始化（Hawk/数据库/本地服务），界面层全新原生。 */
public class NativeApp extends App {
    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // 内存吃紧先吐图片缓存，别等 192MB 堆爆满崩在连接池线程
        if (level >= android.content.ComponentCallbacks2
                .TRIM_MEMORY_RUNNING_LOW)
            Ui.trimImageMemory(this, level);
    }

    /** 已删功能的旧存量清理：一次性标记 + 后台低优先级，
     *  不再每次启动在主线程删键/递归扫缓存目录。 */
    private void cleanRemovedFeatureData() {
        try {
            if (com.orhanobut.hawk.Hawk.get(
                    "ysc_clean_removed_v1", false)) return;
        } catch (Throwable ignored) {}
        Thread t = new Thread(() -> {
        try {
            String[] keys = {
                    "mobile_next_precache_wifi_only", "mobile_play_repeat",
                    "mobile_osd_time", "mobile_osd_speed", "mobile_osd_progress",
                    "mobile_osd_title", "mobile_osd_font",
                    "mobile_sub_color", "mobile_sub_stroke",
                    "mobile_gesture_seek", "mobile_gesture_level",
                    "mobile_double_tap", "mobile_fullscreen_orientation",
                    "danmu_effect_enabled", "danmu_effect_step",
                    "danmu_effect_heart", "danmu_effect_blossom",
                    "danmu_effect_badge", "danmu_effect_aurora",
                    "danmu_effect_candy", "danmu_effect_sword",
                    "remote_tvbox_host",
            };
            for (String k : keys) com.orhanobut.hawk.Hawk.delete(k);
            getSharedPreferences("rand_thunder_id", MODE_PRIVATE)
                    .edit().clear().apply();
            java.io.File thunder = new java.io.File(getCacheDir(), "thunder");
            deleteTree(thunder);
            java.io.File subs = new java.io.File(getCacheDir(), "subtitles");
            java.io.File[] lib = subs.listFiles(
                    (d, n) -> n.startsWith("lib_"));
            if (lib != null) for (java.io.File f : lib) f.delete();
            com.orhanobut.hawk.Hawk.put("ysc_clean_removed_v1", true);
        } catch (Throwable ignored) {}
        }, "ysc-clean-removed");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static void deleteTree(java.io.File f) {
        if (f == null || !f.exists()) return;
        java.io.File[] kids = f.listFiles();
        if (kids != null) for (java.io.File k : kids) deleteTree(k);
        f.delete();
    }

    @Override
    protected void onClientCreate() {
        try {
            com.github.tvbox.osc.api.ApiConfig.get().setNodeSpiderFactory(source ->
                    new com.github.tvbox.osc.mobile.node.NodeSpider(
                            source.getKey(), source.getApi(), source.getType(),
                            com.orhanobut.hawk.Hawk.get(
                                    com.github.tvbox.osc.util.HawkConfig.API_URL, "")));
        } catch (Throwable ignored) {}
        cleanRemovedFeatureData();
        try { Ui.applyTheme(); } catch (Throwable ignored) {}
        // 崩溃日志（设置-日志与诊断真显示）：写 externalFiles/diagnostics/crash_*.log，保留最近 20 份
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, e) -> {
            try {
                java.io.File dir = new java.io.File(getExternalFilesDir(null), "diagnostics");
                dir.mkdirs();
                String name = "crash_" + new java.text.SimpleDateFormat("yyyyMMdd_HHmmss",
                        java.util.Locale.ROOT).format(new java.util.Date()) + ".log";
                java.io.FileWriter w = new java.io.FileWriter(new java.io.File(dir, name));
                w.write("影视车 TV 崩溃日志\n线程：" + thread.getName() + "\n");
                java.io.PrintWriter pw = new java.io.PrintWriter(w);
                e.printStackTrace(pw);
                pw.close();
                java.io.File[] logs = dir.listFiles((d, n) -> n.startsWith("crash_"));
                if (logs != null && logs.length > 20) {
                    java.util.Arrays.sort(logs, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                    for (int i = 0; i < logs.length - 20; i++) logs[i].delete();
                }
            } catch (Throwable ignored) {}
            if (prev != null) prev.uncaughtException(thread, e);
        });
        // 本地服务（9978）供 Python 源代理/本地配置用，后台起不挡首帧。
        new Thread(() -> {
            // 32 位轻量档本地服务延后起，不跟首页首帧抢 CPU/IO
            try { Thread.sleep(Ui.lite32() ? 6_000 : 1_200); }
            catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            try { ControlManager.get().startServer(); } catch (Throwable ignored) {}
        }, "local-server-start").start();
        // Node 项目开软件自启：延后扫描已导入且勾了自启的项目自动拉起，
        // 每进程只扫一次，不挡首帧。
        try { YscNodeProject.autoStartProjects(this); } catch (Throwable ignored) {}
    }
}
