package com.github.tvbox.osc.util;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import androidx.core.content.FileProvider;

import com.orhanobut.hawk.Hawk;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 本机诊断日志中心：崩溃日志始终自动记录，运行日志（接口 / 爬虫源解析链路）按设置页的开关记录。
 * 所有内容只落在设备本地，不会自动上传；排查问题时用户自己在「设置 → 日志与诊断」里查看或分享给源作者。
 *
 * 设计要点：
 * - 崩溃捕获不受任何开关影响，保证"崩溃了但抓不到日志"的情况不会再发生；
 * - 运行日志默认关闭，避免长期写盘；排查爬虫源问题时打开，复现后导出即可；
 * - 所有磁盘写入都在单独的后台线程队列里完成，不拖慢网络 / 解析主流程；
 * - 文件按大小与时间自动轮转、清理，不会无限增长。
 */
public final class DiagnosticLogger {

    private DiagnosticLogger() {
    }

    /** 一份日志文件，供设置页展示列表用 */
    public static final class LogFile {
        public final File file;
        public final boolean crash;

        LogFile(File file, boolean crash) {
            this.file = file;
            this.crash = crash;
        }

        public String getName() {
            return file.getName();
        }

        public long getSize() {
            return file.length();
        }

        public long getLastModified() {
            return file.lastModified();
        }
    }

    /** 悬浮日志小窗订阅实时条目用；Compose 侧包一层 Flow，核心只负责搬数据，不依赖协程 */
    public interface LiveLogListener {
        void onUpdate(List<String> recentLines);
    }

    private static final String DIR_NAME = "diagnostics";
    private static final String RUNTIME_LOG = "runtime.log";
    private static final String RUNTIME_LOG_BACKUP = "runtime.log.1";
    private static final String CRASH_PREFIX = "crash_";
    private static final String CRASH_SUFFIX = ".log";
    /** 系统退出记录（内存杀/原生崩/卡死等 Java handler 抓不到的死法） */
    private static final String EXIT_PREFIX = "exit_";
    /** 面包屑：进详情/起播前落，正常回首页清；进程死了它还在 */
    private static final String BREADCRUMB_FILE = "breadcrumb.txt";
    private static final String PREFS_NAME = "diagnostic_logger";
    private static final String PREF_LAST_EXIT_TS = "last_exit_ts";
    /** 运行日志单文件超过这个大小就轮转一份 .1 备份，总占用最多约两倍 */
    private static final long RUNTIME_LOG_MAX_BYTES = 2L * 1024 * 1024;
    /** 崩溃现场最多保留这么多份，超出的从最旧的开始删 */
    private static final int CRASH_LOG_MAX_COUNT = 20;
    /** 崩溃现场超过这个天数自动清理，避免占用户空间 */
    private static final long CRASH_LOG_MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000;

    private static volatile Context appContext;
    private static volatile File logDir;
    private static final AtomicBoolean installed = new AtomicBoolean(false);
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static final Object liveLock = new Object();
    private static final ArrayDeque<String> liveRing = new ArrayDeque<>();
    private static final int LIVE_RING_CAP = 300;
    private static final CopyOnWriteArrayList<LiveLogListener> liveListeners = new CopyOnWriteArrayList<>();

    private static final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "diag-logger-io");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    private static final ThreadLocal<SimpleDateFormat> LINE_TIME_FORMAT =
            ThreadLocal.withInitial(() -> new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault()));
    private static final ThreadLocal<SimpleDateFormat> FILE_TIME_FORMAT =
            ThreadLocal.withInitial(() -> new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()));

    /**
     * 在 App.onCreate() 里尽早调用：崩溃兜底必须在其余初始化流程之前就位，
     * 否则初始化阶段本身出问题也抓不到现场。
     */
    public static void init(Context context) {
        if (!installed.compareAndSet(false, true)) return;
        appContext = context.getApplicationContext();
        logDir = resolveLogDir(appContext);
        //noinspection ResultOfMethodCallIgnored
        logDir.mkdirs();

        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                recordCrash(thread, throwable);
            } catch (Throwable ignored) {
                // 记录崩溃日志本身绝不能再引发一次崩溃
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable);
            } else {
                Process.killProcess(Process.myPid());
                System.exit(10);
            }
        });

        ioExecutor.execute(DiagnosticLogger::purgeOldCrashLogsQuietly);
        // 上次进程怎么死的：Java 崩溃 handler 只抓得到 Java 崩，内存被系统
        // 杀、原生崩、卡死都抓不到。安卓 11+ 系统自己记了退出原因，下次
        // 启动读出来写进诊断日志；面包屑还在说明死在详情/起播那一步。
        ioExecutor.execute(DiagnosticLogger::recordLastExitQuietly);
    }

    // ---------------------------------------------------------------- 面包屑 + 系统退出原因

    /** 进详情/起播前落面包屑（同步写小文件，进程马上死也留得下）。 */
    public static void writeBreadcrumb(String step, String sourceKey, String title) {
        File dir = logDir;
        if (dir == null) return;
        try {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            String text = "步骤: " + safe(step) + "\n"
                    + "站源: " + safe(sourceKey) + "\n"
                    + "剧名: " + safe(title) + "\n"
                    + "时间: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                            Locale.getDefault()).format(new Date()) + "\n";
            try (Writer w = new OutputStreamWriter(
                    new FileOutputStream(new File(dir, BREADCRUMB_FILE), false),
                    StandardCharsets.UTF_8)) {
                w.write(text);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 正常离开详情/起播（回首页）清面包屑。 */
    public static void clearBreadcrumb() {
        File dir = logDir;
        if (dir == null) return;
        ioExecutor.execute(() -> {
            try {
                //noinspection ResultOfMethodCallIgnored
                new File(dir, BREADCRUMB_FILE).delete();
            } catch (Throwable ignored) {
            }
        });
    }

    private static String safe(String s) {
        return s == null ? "" : s.replace('\n', ' ').trim();
    }

    private static String readBreadcrumb() {
        File dir = logDir;
        if (dir == null) return "";
        File f = new File(dir, BREADCRUMB_FILE);
        if (!f.isFile() || f.length() == 0) return "";
        try {
            byte[] buf = new byte[(int) Math.min(f.length(), 4096)];
            try (FileInputStream in = new FileInputStream(f)) {
                int n = in.read(buf);
                return n > 0 ? new String(buf, 0, n, StandardCharsets.UTF_8).trim() : "";
            }
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void recordLastExitQuietly() {
        try {
            Context context = appContext;
            File dir = logDir;
            if (context == null || dir == null) return;
            String breadcrumb = readBreadcrumb();
            // 面包屑先清掉再判断：这次启动已经消费了它，留着会误报下一次
            //noinspection ResultOfMethodCallIgnored
            new File(dir, BREADCRUMB_FILE).delete();

            if (Build.VERSION.SDK_INT < 30) {
                // 安卓 11 以下系统不记退出原因；面包屑还在就说明上次没正常
                // 回首页，至少把死在哪一步记下来。
                if (!breadcrumb.isEmpty()) {
                    writeExitLog("系统没记退出原因（安卓版本低于 11）", 0, "", breadcrumb);
                }
                return;
            }
            ActivityManager am = (ActivityManager)
                    context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            List<ApplicationExitInfo> exits = am.getHistoricalProcessExitReasons(
                    context.getPackageName(), 0, 5);
            if (exits == null || exits.isEmpty()) return;
            ApplicationExitInfo latest = null;
            for (ApplicationExitInfo e : exits) {
                // 只认主进程的死活，子进程死了 App 还在不算闪退
                if (context.getPackageName().equals(e.getProcessName())) {
                    latest = e;
                    break;
                }
            }
            if (latest == null) return;
            SharedPreferences prefs = context.getSharedPreferences(
                    PREFS_NAME, Context.MODE_PRIVATE);
            long ts = latest.getTimestamp();
            if (ts <= prefs.getLong(PREF_LAST_EXIT_TS, 0)) return; // 这次已记过
            prefs.edit().putLong(PREF_LAST_EXIT_TS, ts).apply();
            int reason = latest.getReason();
            if (!isAbnormalExit(reason)) return; // 用户手动结束/正常退出不记
            String desc = latest.getDescription();
            writeExitLog(exitReasonText(reason), ts,
                    desc == null ? "" : desc, breadcrumb);
        } catch (Throwable ignored) {
            // 记退出原因本身绝不能影响启动
        }
    }

    /** ApplicationExitInfo.REASON_* 原始值，避免低版本编译/运行问题。 */
    private static boolean isAbnormalExit(int reason) {
        switch (reason) {
            case 2:  // SIGNALED 被信号杀
            case 3:  // LOW_MEMORY 内存不够被系统杀
            case 4:  // CRASH Java 崩（与 crash 日志互证）
            case 5:  // CRASH_NATIVE 原生崩
            case 6:  // ANR 卡死无响应
            case 7:  // INITIALIZATION_FAILURE 初始化失败
            case 9:  // EXCESSIVE_RESOURCE_USAGE 资源用太多被杀
            case 12: // DEPENDENCY_DIED 依赖进程死了
                return true;
            default:
                return false;
        }
    }

    private static String exitReasonText(int reason) {
        switch (reason) {
            case 2: return "被系统信号杀掉";
            case 3: return "内存不够，被系统杀掉";
            case 4: return "程序报错崩溃";
            case 5: return "原生层崩溃（播放器/爬虫等底层）";
            case 6: return "卡死无响应，被系统杀掉";
            case 7: return "初始化失败";
            case 9: return "资源用得太多，被系统杀掉";
            case 12: return "依赖的进程死了";
            default: return "异常退出（原因码 " + reason + "）";
        }
    }

    private static void writeExitLog(String reasonText, long exitTs,
                                     String systemDesc, String breadcrumb) {
        File dir = logDir;
        if (dir == null) return;
        try {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            Date when = exitTs > 0 ? new Date(exitTs) : new Date();
            File file = new File(dir, EXIT_PREFIX
                    + FILE_TIME_FORMAT.get().format(when) + CRASH_SUFFIX);
            StringBuilder sb = new StringBuilder();
            sb.append("上次退出记录\n");
            sb.append("退出时间: ").append(new SimpleDateFormat(
                    "yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(when)).append('\n');
            sb.append("死因: ").append(reasonText).append('\n');
            if (!systemDesc.isEmpty()) {
                sb.append("系统说明: ").append(systemDesc).append('\n');
            }
            if (!breadcrumb.isEmpty()) {
                sb.append("死时停在哪一步:\n").append(breadcrumb).append('\n');
            } else {
                sb.append("死时停在哪一步: 没留下面包屑（不在详情/起播，或已正常回首页）\n");
            }
            Context context = appContext;
            if (context != null) {
                sb.append("设备: ").append(Build.MANUFACTURER).append(' ')
                        .append(Build.MODEL).append('\n');
                sb.append("系统: Android ").append(Build.VERSION.RELEASE)
                        .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
            }
            try (Writer w = new OutputStreamWriter(
                    new FileOutputStream(file, false), StandardCharsets.UTF_8)) {
                w.write(sb.toString());
            }
            purgeOldExitLogsQuietly();
        } catch (Throwable ignored) {
        }
    }

    private static void purgeOldExitLogsQuietly() {
        File dir = logDir;
        if (dir == null) return;
        File[] files = dir.listFiles((d, name) ->
                name.startsWith(EXIT_PREFIX) && name.endsWith(CRASH_SUFFIX));
        if (files == null || files.length <= CRASH_LOG_MAX_COUNT) return;
        List<File> list = new ArrayList<>(Arrays.asList(files));
        Collections.sort(list, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = CRASH_LOG_MAX_COUNT; i < list.size(); i++) {
            //noinspection ResultOfMethodCallIgnored
            list.get(i).delete();
        }
    }

    private static File resolveLogDir(Context context) {
        File external = context.getExternalFilesDir(null);
        File base = external != null ? external : context.getFilesDir();
        return new File(base, DIR_NAME);
    }

    // ---------------------------------------------------------------- 运行日志（开关控制）

    public static boolean isVerboseEnabled() {
        return Hawk.get(HawkConfig.DIAGNOSTIC_LOG_VERBOSE, false);
    }

    public static void setVerboseEnabled(boolean enabled) {
        Hawk.put(HawkConfig.DIAGNOSTIC_LOG_VERBOSE, enabled);
    }

    public static boolean isFloatingOverlayEnabled() {
        return Hawk.get(HawkConfig.DIAGNOSTIC_LOG_FLOATING_OVERLAY, false);
    }

    public static void setFloatingOverlayEnabled(boolean enabled) {
        Hawk.put(HawkConfig.DIAGNOSTIC_LOG_FLOATING_OVERLAY, enabled);
    }

    /** 注册后立即收到一次当前快照，不用等下一条新日志才看到内容 */
    public static void addLiveListener(LiveLogListener listener) {
        liveListeners.add(listener);
        List<String> snapshot;
        synchronized (liveLock) {
            snapshot = new ArrayList<>(liveRing);
        }
        listener.onUpdate(snapshot);
    }

    public static void removeLiveListener(LiveLogListener listener) {
        liveListeners.remove(listener);
    }

    private static void pushLive(String line) {
        if (liveListeners.isEmpty()) return;
        List<String> snapshot;
        synchronized (liveLock) {
            liveRing.addLast(line);
            while (liveRing.size() > LIVE_RING_CAP) liveRing.removeFirst();
            snapshot = new ArrayList<>(liveRing);
        }
        // 监听者是 Compose 状态，统一在主线程回调，省得每个订阅者各自处理线程切换
        mainHandler.post(() -> {
            for (LiveLogListener l : liveListeners) l.onUpdate(snapshot);
        });
    }

    /** LOG.trace / LOG.i / LOG.e 在开关打开时会调用这个；异步写盘，不拖主流程 */
    public static void appendRuntime(String tag, String message) {
        if (logDir == null || !isVerboseEnabled()) return;
        final String line = LINE_TIME_FORMAT.get().format(new Date())
                + (tag == null || tag.isEmpty() ? " " : " [" + tag + "] ")
                + message;
        pushLive(line);
        ioExecutor.execute(() -> writeRuntimeLine(line));
    }

    private static void writeRuntimeLine(String line) {
        try {
            File file = new File(logDir, RUNTIME_LOG);
            if (file.exists() && file.length() > RUNTIME_LOG_MAX_BYTES) {
                File backup = new File(logDir, RUNTIME_LOG_BACKUP);
                //noinspection ResultOfMethodCallIgnored
                backup.delete();
                //noinspection ResultOfMethodCallIgnored
                file.renameTo(backup);
            }
            try (Writer writer = new OutputStreamWriter(new FileOutputStream(file, true), StandardCharsets.UTF_8)) {
                writer.write(line);
                writer.write('\n');
            }
        } catch (IOException ignored) {
        }
    }

    // ---------------------------------------------------------------- 崩溃日志（始终记录，不受开关影响）

    private static void recordCrash(Thread thread, Throwable throwable) {
        if (logDir == null) return;
        //noinspection ResultOfMethodCallIgnored
        logDir.mkdirs();
        File file = new File(logDir, CRASH_PREFIX + FILE_TIME_FORMAT.get().format(new Date()) + CRASH_SUFFIX);
        try (Writer writer = new OutputStreamWriter(new FileOutputStream(file, false), StandardCharsets.UTF_8)) {
            writer.write(buildCrashReport(thread, throwable));
        } catch (IOException ignored) {
        }
        purgeOldCrashLogsQuietly();
    }

    private static String buildCrashReport(Thread thread, Throwable throwable) {
        StringBuilder sb = new StringBuilder();
        sb.append("时间: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(new Date())).append('\n');
        Context context = appContext;
        if (context != null) {
            try {
                PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                sb.append("应用版本: ").append(info.versionName).append(" (").append(versionCodeOf(info)).append(")\n");
            } catch (Exception ignored) {
            }
            sb.append("包名: ").append(context.getPackageName()).append('\n');
        }
        sb.append("设备: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("系统: Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ABI: ").append(Arrays.toString(Build.SUPPORTED_ABIS)).append('\n');
        Runtime runtime = Runtime.getRuntime();
        long usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024);
        long maxMb = runtime.maxMemory() / (1024 * 1024);
        sb.append("内存: 已用 ").append(usedMb).append("MB / 上限 ").append(maxMb).append("MB\n");
        sb.append("线程: ").append(thread.getName()).append("main".equals(thread.getName()) ? "（主线程）" : "").append('\n');
        sb.append("--------------------------------\n");
        StringWriter stackWriter = new StringWriter();
        throwable.printStackTrace(new PrintWriter(stackWriter));
        sb.append(stackWriter);
        return sb.toString();
    }

    private static long versionCodeOf(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return info.getLongVersionCode();
        }
        //noinspection deprecation
        return info.versionCode;
    }

    private static void purgeOldCrashLogsQuietly() {
        File dir = logDir;
        if (dir == null) return;
        File[] files = dir.listFiles((d, name) -> name.startsWith(CRASH_PREFIX) && name.endsWith(CRASH_SUFFIX));
        if (files == null || files.length == 0) return;
        long cutoff = System.currentTimeMillis() - CRASH_LOG_MAX_AGE_MS;
        List<File> list = new ArrayList<>(Arrays.asList(files));
        Collections.sort(list, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = 0; i < list.size(); i++) {
            File f = list.get(i);
            if (i >= CRASH_LOG_MAX_COUNT || f.lastModified() < cutoff) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
    }

    // ---------------------------------------------------------------- 查看 / 导出 / 清空（设置页用）

    public static List<LogFile> listLogFiles() {
        List<LogFile> result = new ArrayList<>();
        File dir = logDir;
        if (dir == null) return result;
        File[] files = dir.listFiles();
        if (files == null) return result;
        for (File f : files) {
            if (!f.isFile() || f.length() == 0) continue;
            if (BREADCRUMB_FILE.equals(f.getName())) continue; // 面包屑不是日志
            result.add(new LogFile(f, f.getName().startsWith(CRASH_PREFIX)
                    || f.getName().startsWith(EXIT_PREFIX)));
        }
        Collections.sort(result, (a, b) -> Long.compare(b.getLastModified(), a.getLastModified()));
        return result;
    }

    public static long totalSizeBytes() {
        long total = 0;
        for (LogFile f : listLogFiles()) total += f.getSize();
        return total;
    }

    /** 读内容用于页内预览；文件太大时只取末尾一段（最新内容通常更有用） */
    public static String readPreview(File file, int maxChars) {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long length = raf.length();
            long approxBytesWanted = maxChars * 4L; // UTF-8 一个字符最多占 4 字节，粗略估算
            long skip = Math.max(0, length - approxBytesWanted);
            raf.seek(skip);
            byte[] buffer = new byte[(int) (length - skip)];
            raf.readFully(buffer);
            String text = new String(buffer, StandardCharsets.UTF_8);
            if (text.length() > maxChars) {
                text = text.substring(text.length() - maxChars);
            }
            return (skip > 0 ? "……（前面内容已省略）……\n" : "") + text;
        } catch (IOException e) {
            return "读取失败：" + e.getMessage();
        }
    }

    public static void clearAll() {
        ioExecutor.execute(() -> {
            File dir = logDir;
            if (dir == null) return;
            File[] files = dir.listFiles();
            if (files == null) return;
            for (File f : files) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        });
    }

    public static void delete(LogFile logFile) {
        ioExecutor.execute(() -> {
            //noinspection ResultOfMethodCallIgnored
            logFile.file.delete();
        });
    }

    /** 把当前所有日志打包成一个 zip，放在 cacheDir 下，供分享用；没有日志时返回 null */
    public static File exportZip(Context context) {
        List<LogFile> files = listLogFiles();
        if (files.isEmpty()) return null;
        File shareDir = new File(context.getCacheDir(), "diagnostics_share");
        //noinspection ResultOfMethodCallIgnored
        shareDir.mkdirs();
        File zipFile = new File(shareDir, "Koreplay_logs_" + FILE_TIME_FORMAT.get().format(new Date()) + ".zip");
        byte[] buffer = new byte[8192];
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipFile))) {
            for (LogFile logFile : files) {
                try (FileInputStream fis = new FileInputStream(logFile.file)) {
                    zos.putNextEntry(new ZipEntry(logFile.getName()));
                    int read;
                    while ((read = fis.read(buffer)) > 0) {
                        zos.write(buffer, 0, read);
                    }
                    zos.closeEntry();
                }
            }
        } catch (IOException e) {
            return null;
        }
        return zipFile;
    }

    /** 分享单个日志 / 打包 zip；统一走 FileProvider，避免高版本 Android 的 FileUriExposedException */
    public static Intent shareIntent(Context context, File file, String subject) {
        Uri uri = FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", file);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType(file.getName().endsWith(".zip") ? "application/zip" : "text/plain");
        intent.putExtra(Intent.EXTRA_STREAM, uri);
        intent.putExtra(Intent.EXTRA_SUBJECT, subject);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return Intent.createChooser(intent, "分享诊断日志");
    }
}
