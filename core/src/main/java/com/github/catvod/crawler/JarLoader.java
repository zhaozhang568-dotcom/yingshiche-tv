package com.github.catvod.crawler;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.os.Environment;
import android.text.TextUtils;
import android.util.Log;

import com.github.catvod.net.OkHttp;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.server.RemoteServer;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.MD5;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import dalvik.system.DexClassLoader;

public class JarLoader {

    private static final String TAG = "JarLoader";
    private static final String MAIN_KEY = "main";

    private final ConcurrentHashMap<String, DexClassLoader> loaders = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Method> proxyMethods = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Method> danmuClickMethods = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Method> danmuLongClickMethods = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Spider> spiders = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> siteJarKeys = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> aliases = new ConcurrentHashMap<>();
    private final ProtectedInitJar protectedInitJar = new ProtectedInitJar();
    private volatile String recent = MAIN_KEY;
    // 诊断版：jar lib ABI 清单与 Init 路径上屏
    private static volatile String lastLibDiag = "jar lib未查";
    private static volatile String lastInitDiag = "Init未跑";
    // 诊断版：Init 后扫 cache/files 的 goProxy 释放文件/日志/进程/12360 就绪
    private static volatile String lastGoProxyFileDiag = "goProxy文件未扫";
    private static volatile long lastGoProxyScanAt = 0;
    // goProxy 实际监听端口（从 goProxy.log 解析，如 5575）：4K 返回的
    // 12360 与实际端口不一致时，交付前改口到实际端口。
    private static volatile int actualGoProxyPort = 0;

    /** 已缓存的实际 goProxy 端口（不扫盘，主线程可读）。 */
    public static int cachedActualGoProxyPort() {
        return actualGoProxyPort;
    }

    /** 实际 goProxy 端口：缓存优先，没有就同步扫日志解析（有界小扫）。 */
    public static int actualGoProxyPort() {
        int p = actualGoProxyPort;
        if (p > 0) return p;
        return scanActualGoProxyPort(false);
    }

    /** 后台交付前重扫日志刷新实际端口：jar 重启换端口时不拿旧缓存，
     *  日志里解析不到就清掉旧值，免得改到死端口。只许后台线程调。 */
    public static int refreshActualGoProxyPort() {
        return scanActualGoProxyPort(true);
    }

    private static int scanActualGoProxyPort(boolean clearIfMissing) {
        try {
            Context ctx = App.getInstance();
            java.util.List<File> roots = new java.util.ArrayList<>();
            if (ctx.getCacheDir() != null) roots.add(ctx.getCacheDir());
            if (ctx.getFilesDir() != null) roots.add(ctx.getFilesDir());
            try {
                if (ctx.getExternalCacheDir() != null)
                    roots.add(ctx.getExternalCacheDir());
            } catch (Throwable ignored) {}
            java.util.List<File> hits = new java.util.ArrayList<>();
            int[] visited = {0};
            for (File root : roots) collectGoProxy(root, 0, hits, visited);
            for (File f : hits) {
                if (!f.getName().toLowerCase().endsWith(".log")) continue;
                int parsed = parseGoProxyPort(readLogRaw(f));
                if (parsed > 0) { actualGoProxyPort = parsed; return parsed; }
            }
            if (clearIfMissing) actualGoProxyPort = 0;
        } catch (Throwable ignored) {
            if (!clearIfMissing) return actualGoProxyPort;
        }
        return clearIfMissing ? 0 : actualGoProxyPort;
    }

    /** 从日志解析监听端口：认「运行在 5575 端口」/ port 5575 / :5575。 */
    static int parseGoProxyPort(String text) {
        if (text == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(?:运行在|监听|端口|port|listen(?:ing)?(?:\\s+on)?)\\D{0,6}(\\d{2,5})",
                java.util.regex.Pattern.CASE_INSENSITIVE).matcher(text);
        int found = 0;
        while (m.find()) {
            int p = Integer.parseInt(m.group(1));
            if (p >= 1024 && p <= 65535 && p != 9978) found = p;
        }
        if (found > 0) return found;
        m = java.util.regex.Pattern.compile(":(\\d{4,5})\\b").matcher(text);
        while (m.find()) {
            int p = Integer.parseInt(m.group(1));
            if (p >= 1024 && p <= 65535 && p != 9978) found = p;
        }
        return found;
    }

    private static String readLogRaw(File f) {
        try {
            long len = f.length();
            int want = (int) Math.min(len, 4096);
            byte[] buf = new byte[want];
            try (java.io.RandomAccessFile raf =
                         new java.io.RandomAccessFile(f, "r")) {
                raf.seek(len - want);
                raf.readFully(buf);
            }
            return new String(buf, "UTF-8");
        } catch (Throwable e) {
            return "";
        }
    }
    private static final java.util.concurrent.atomic.AtomicBoolean goProxyScanning =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public static String proxyDiag() {
        refreshGoProxyDiagAsync();
        return lastInitDiag + " " + ProtectedInitJar.goProxyDiag() + " " + lastLibDiag
                + "\n" + lastGoProxyFileDiag;
    }

    /** 后台扫 goProxy 释放文件并等 12360 就绪，结果缓存供状态行读，
     *  绝不在 UI 线程扫盘/探端口。3 秒内不重复扫。 */
    static void refreshGoProxyDiagAsync() {
        long now = System.currentTimeMillis();
        if (now - lastGoProxyScanAt < 3000) return;
        if (!goProxyScanning.compareAndSet(false, true)) return;
        lastGoProxyScanAt = now;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(600);
                String files = scanGoProxyFiles();
                lastGoProxyFileDiag = files + " 12360await=探中";
                long start = System.currentTimeMillis();
                boolean ready = false;
                while (System.currentTimeMillis() - start < 5000) {
                    try (java.net.Socket socket = new java.net.Socket()) {
                        socket.connect(new java.net.InetSocketAddress(
                                "127.0.0.1", 12360), 250);
                        ready = true;
                        break;
                    } catch (Throwable e) {
                        Thread.sleep(200);
                    }
                }
                lastGoProxyFileDiag = files + " 12360await="
                        + (ready ? "通(" + (System.currentTimeMillis() - start) + "ms)"
                                 : "不通(等5s)");
            } catch (Throwable e) {
                lastGoProxyFileDiag = "goProxy扫描异常:"
                        + e.getClass().getSimpleName();
            } finally {
                goProxyScanning.set(false);
            }
        }, "goproxy-diag");
        t.setDaemon(true);
        t.start();
    }

    private static String scanGoProxyFiles() {
        StringBuilder sb = new StringBuilder("goProxy文件:");
        try {
            Context ctx = App.getInstance();
            java.util.List<File> roots = new java.util.ArrayList<>();
            if (ctx.getCacheDir() != null) roots.add(ctx.getCacheDir());
            if (ctx.getFilesDir() != null) roots.add(ctx.getFilesDir());
            try {
                if (ctx.getExternalCacheDir() != null)
                    roots.add(ctx.getExternalCacheDir());
            } catch (Throwable ignored) {}
            java.util.List<File> hits = new java.util.ArrayList<>();
            int[] visited = {0};
            for (File root : roots) collectGoProxy(root, 0, hits, visited);
            if (hits.isEmpty()) sb.append("无");
            int shown = 0;
            String logTail = "";
            StringBuilder logDiag = new StringBuilder();
            for (File f : hits) {
                String name = f.getName();
                if (name.toLowerCase().endsWith(".log")) {
                    int parsed = parseGoProxyPort(readLogRaw(f));
                    if (parsed > 0) actualGoProxyPort = parsed;
                    if (logTail.isEmpty()) logTail = readLogTail(f);
                    if (logDiag.length() > 0) logDiag.append(" | ");
                    logDiag.append(f.getParentFile() == null ? ""
                                    : f.getParentFile().getName() + "/")
                            .append(name).append("端口=")
                            .append(parsed > 0 ? parsed : "未知");
                    continue;
                }
                if (shown >= 6) break;
                shown++;
                sb.append(shown == 1 ? "" : " | ")
                        .append(f.getParentFile() == null ? ""
                                : f.getParentFile().getName() + "/")
                        .append(name)
                        .append(" ").append(f.length()).append("B")
                        .append(f.canExecute() ? " x" : " -x")
                        .append(f.canRead() ? "r" : "-")
                        .append(f.canWrite() ? "w" : "-")
                        .append(" ").append(elfAbi(f));
            }
            if (shown == 0 && hits.size() > 0) sb.append("仅日志");
            sb.append(" 进程:").append(goProxyProcesses());
            sb.append("\n监听:").append(listenerDiag());
            if (logDiag.length() > 0)
                sb.append("\n日志:").append(logDiag);
            if (!logTail.isEmpty()) sb.append("\ngoProxy.log尾:").append(logTail);
        } catch (Throwable e) {
            sb.append("扫描异常:").append(e.getClass().getSimpleName());
        }
        return sb.toString();
    }

    private static void collectGoProxy(File dir, int depth,
                                       java.util.List<File> hits, int[] visited) {
        if (dir == null || depth > 4 || visited[0] > 4000 || hits.size() >= 24)
            return;
        File[] kids;
        try { kids = dir.listFiles(); } catch (Throwable e) { return; }
        if (kids == null) return;
        for (File k : kids) {
            if (++visited[0] > 4000 || hits.size() >= 24) return;
            String n = k.getName().toLowerCase();
            if (k.isDirectory()) {
                collectGoProxy(k, depth + 1, hits, visited);
            } else if (n.contains("goproxy") || n.contains("tgsou")) {
                hits.add(k);
            }
        }
    }

    /** ELF 头判 ABI：class 1=32/2=64，machine 40=ARM 183=AArch64。 */
    private static String elfAbi(File f) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] h = new byte[20];
            int n = in.read(h);
            if (n < 20 || h[0] != 0x7f || h[1] != 'E' || h[2] != 'L' || h[3] != 'F')
                return "非ELF";
            int cls = h[4] & 0xff;
            boolean little = (h[5] & 0xff) != 2;
            int machine = little ? (h[18] & 0xff) | ((h[19] & 0xff) << 8)
                    : ((h[18] & 0xff) << 8) | (h[19] & 0xff);
            String arch = machine == 40 ? "ARM" : machine == 183 ? "AArch64"
                    : machine == 3 ? "x86" : machine == 62 ? "x86_64"
                    : "machine" + machine;
            return "ELF" + (cls == 1 ? "32" : cls == 2 ? "64" : "?") + "/" + arch;
        } catch (Throwable e) {
            return "ELF读不了";
        }
    }

    /** 日志尾巴打码：URL 与长串 token 一律抹掉，只留末 3 行。 */
    private static String readLogTail(File f) {
        try {
            long len = f.length();
            int want = (int) Math.min(len, 1200);
            byte[] buf = new byte[want];
            try (java.io.RandomAccessFile raf =
                         new java.io.RandomAccessFile(f, "r")) {
                raf.seek(len - want);
                raf.readFully(buf);
            }
            String text = new String(buf, "UTF-8")
                    .replaceAll("https?://\\S+", "url打码")
                    .replaceAll("[A-Za-z0-9_\\-]{24,}", "长串打码");
            String[] lines = text.split("\n");
            StringBuilder sb = new StringBuilder();
            for (int i = Math.max(0, lines.length - 3); i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.isEmpty()) continue;
                if (sb.length() > 0) sb.append(" / ");
                sb.append(line.length() > 90 ? line.substring(0, 90) : line);
            }
            return sb.toString();
        } catch (Throwable e) {
            return "";
        }
    }

    /** 诊断打码：URL、长串 token、query 值一律抹掉。 */
    public static String maskDiag(String text) {
        if (text == null) return "";
        return text.replaceAll("https?://\\S+", "url打码")
                .replaceAll("([?&][A-Za-z0-9_\\-]+=)[^&\\s]+", "$1打码")
                .replaceAll("[A-Za-z0-9_\\-]{24,}", "长串打码")
                .replaceAll("\\s+", " ").trim();
    }

    private static String goProxyProcesses() {
        StringBuilder sb = new StringBuilder();
        try {
            File[] procs = new File("/proc").listFiles();
            if (procs == null) return "查不了";
            for (File proc : procs) {
                String pid = proc.getName();
                if (!pid.matches("\\d+")) continue;
                try {
                    byte[] raw = java.nio.file.Files.readAllBytes(
                            new File(proc, "cmdline").toPath());
                    String cmd = new String(raw, "UTF-8").replace('\0', ' ').trim();
                    String low = cmd.toLowerCase();
                    if (!low.contains("goproxy") && !low.contains("tgsou"))
                        continue;
                    String exe = "";
                    try {
                        exe = java.nio.file.Files.readSymbolicLink(
                                new File(proc, "exe").toPath()).toString();
                    } catch (Throwable e) { exe = "exe读不了"; }
                    if (sb.length() > 0) sb.append(" | ");
                    String masked = maskDiag(cmd);
                    if (masked.length() > 140) masked = masked.substring(0, 140);
                    sb.append(pid).append(" exe=").append(exe)
                            .append(" 参数=").append(masked);
                    if (sb.length() > 320) break;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return sb.length() == 0 ? "无" : sb.toString();
    }

    /** 12360/5575/9978 监听归属：/proc/net/tcp{,6} 状态0A + fd inode 对 pid。 */
    private static String listenerDiag() {
        java.util.Map<Integer, String> inodeByPort = new java.util.HashMap<>();
        for (String netFile : new String[]{"/proc/net/tcp", "/proc/net/tcp6"}) {
            try {
                java.util.List<String> lines = java.nio.file.Files.readAllLines(
                        new File(netFile).toPath());
                for (int i = 1; i < lines.size(); i++) {
                    String[] parts = lines.get(i).trim().split("\\s+");
                    if (parts.length < 10 || !"0A".equals(parts[3])) continue;
                    int colon = parts[1].lastIndexOf(':');
                    if (colon < 0) continue;
                    int port = Integer.parseInt(parts[1].substring(colon + 1), 16);
                    if (port == 12360 || port == 5575 || port == 9978)
                        inodeByPort.put(port, parts[9]);
                }
            } catch (Throwable ignored) {}
        }
        java.util.Map<String, String> ownerByInode = new java.util.HashMap<>();
        try {
            File[] procs = new File("/proc").listFiles();
            if (procs != null) for (File proc : procs) {
                String pid = proc.getName();
                if (!pid.matches("\\d+")) continue;
                File[] fds;
                try { fds = new File(proc, "fd").listFiles(); }
                catch (Throwable e) { continue; }
                if (fds == null) continue;
                for (File fd : fds) {
                    try {
                        String target = java.nio.file.Files.readSymbolicLink(
                                fd.toPath()).toString();
                        if (target.startsWith("socket:["))
                            ownerByInode.put(target.substring(8,
                                    target.length() - 1), pid);
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        StringBuilder sb = new StringBuilder();
        for (int port : new int[]{12360, 5575, 9978}) {
            if (sb.length() > 0) sb.append(" ");
            String inode = inodeByPort.get(port);
            if (inode == null) { sb.append(port).append("=无监听"); continue; }
            String pid = ownerByInode.get(inode);
            sb.append(port).append("=监听");
            if (pid == null) sb.append("(pid未知)");
            else {
                sb.append(" pid=").append(pid);
                try {
                    sb.append(" exe=").append(java.nio.file.Files
                            .readSymbolicLink(new File("/proc/" + pid, "exe")
                                    .toPath()).toString());
                } catch (Throwable e) { sb.append(" exe读不了"); }
            }
        }
        return sb.toString();
    }
    private final ConcurrentHashMap<String, Object> spiderLocks = new ConcurrentHashMap<>();
    private volatile int generation;
    // 当前主 jar 的内容键（contentNamed 的 md5 文件名）：切接口时主 jar 换了，
    // 爬虫缓存键必须跟着换，否则同站源 key 会复用旧 jar 的爬虫类。
    private volatile String mainContentKey = MAIN_KEY;

    public boolean load(String cache) {
        File file = FileUtils.contentNamed(new File(cache), jarDir());
        if (!exists(file)) return false;
        String contentKey = file.getName();
        synchronized (lock(MAIN_KEY)) {
            // 照影视仓实测路：loader 不复用，每次 load 新建 DexClassLoader
            // 并重跑 Init，避免旧 loader 里 Init 下载/启动状态残留不触发。
            loaders.remove(contentKey);
            proxyMethods.remove(contentKey);
            danmuClickMethods.remove(contentKey);
            danmuLongClickMethods.remove(contentKey);
            spiders.keySet().removeIf(k -> k.startsWith(contentKey + "|"));
            boolean success = load(contentKey, file);
            if (success) {
                loaders.put(MAIN_KEY, loaders.get(contentKey));
                Method proxy = proxyMethods.get(contentKey);
                if (proxy != null) proxyMethods.put(MAIN_KEY, proxy);
                Method danmu = danmuClickMethods.get(contentKey);
                if (danmu != null) danmuClickMethods.put(MAIN_KEY, danmu);
                Method danmuLong = danmuLongClickMethods.get(contentKey);
                if (danmuLong != null) danmuLongClickMethods.put(MAIN_KEY, danmuLong);
                mainContentKey = contentKey;
                recent = contentKey;
            }
            return success;
        }
    }

    public void setRecentJarKey(String key) {
        if (TextUtils.isEmpty(key)) return;
        recent = realKey(key);
        injectProxyPort(loaders.get(recent));
    }

    public void loadLiveJar(String jar) {
        String key = jarKey(jar);
        parseJar(key, jar);
        setRecentJarKey(key);
    }

    public void clear() {
        generation++;
        for (Spider spider : spiders.values()) {
            try {
                spider.destroy();
            } catch (Throwable ignored) {
            }
        }
        loaders.clear();
        proxyMethods.clear();
        danmuClickMethods.clear();
        danmuLongClickMethods.clear();
        spiders.clear();
        spiderLocks.clear();
        locks.clear();
        siteJarKeys.clear();
        aliases.clear();
        recent = MAIN_KEY;
        mainContentKey = MAIN_KEY;
    }

    private boolean load(String key, File file) {
        com.github.tvbox.osc.security.ExecutionGuard.require("java");
        if (Thread.interrupted()) return false;
        if (!exists(file)) return false;
        if (loaders.containsKey(key)) return true;
        try {
            file.setReadOnly();
            String cachePath = jarDir().getAbsolutePath();
            // jar 内自带原生库：DexClassLoader 不会解 lib/<abi>/*.so，
            // 靠 System.loadLibrary 的爬虫必挂。加载前把本机 ABI 的
            // .so 解到 jar 目录，搜索路径再并上 app 自己的库目录。
            // native 搜索路径只用 cache/jar 一处，照影视仓，不拼 app 库目录。
            String nativePath = extractJarNativeLibs(file, jarDir());
            DexClassLoader loader = new DexClassLoader(file.getAbsolutePath(), cachePath, nativePath, App.getInstance().getClassLoader());
            if (!invokeInit(loader, file.getAbsolutePath())) {
                Log.i(TAG, "load error key=" + key + ", protected jar loader not bound");
                return false;
            }
            invokeProxy(key, loader);
            invokeDanmaku(key, loader);
            injectProxyPort(loader);
            loaders.put(key, loader);
            Log.i(TAG, "load success key=" + key + ", file=" + file.getAbsolutePath());
            return true;
        } catch (Throwable e) {
            Log.i(TAG, "load error key=" + key + ", msg=" + e.getMessage());
            e.printStackTrace();
            return false;
        }
    }

    /** 照影视仓：jar 内 lib/<本机主 ABI>/*.so 直接解到 cacheDir/jar，
     *  DexClassLoader 的 native 搜索路径也并入同一目录（不再用 _lib 子目录），
     *  jar 按相对路径找下载的 executable/.so 时不差一层。 */
    private String extractJarNativeLibs(File file, File dir) {
        File outDir = dir;
        try {
            String[] abis = android.os.Build.SUPPORTED_ABIS;
            boolean anySo = false, matched = false;
            java.util.TreeMap<String, Integer> abiCounts = new java.util.TreeMap<>();
            java.util.List<String> matchedNames = new java.util.ArrayList<>();
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(file)) {
                java.util.Enumeration<? extends java.util.zip.ZipEntry> es = zip.entries();
                while (es.hasMoreElements()) {
                    java.util.zip.ZipEntry e = es.nextElement();
                    String name = e.getName();
                    if (!name.startsWith("lib/") || !name.endsWith(".so")) continue;
                    anySo = true;
                    String[] parts = name.split("/");
                    if (parts.length != 3) continue;
                    abiCounts.merge(parts[1], 1, Integer::sum);
                    boolean mine = false;
                    if (abis != null) for (String a : abis)
                        if (a.equals(parts[1])) { mine = true; break; }
                    if (!mine) continue;
                    if (parts[2].contains("..") || e.getSize() > 64L * 1024 * 1024) continue;
                    matched = true;
                    if (matchedNames.size() < 8) matchedNames.add(parts[2]);
                    outDir.mkdirs();
                    File out = new File(outDir, parts[2]);
                    if (out.isFile() && out.length() == e.getSize()) continue;
                    long written = 0;
                    try (InputStream in = zip.getInputStream(e);
                         FileOutputStream fos = new FileOutputStream(out)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            written += n;
                            if (written > 64L * 1024 * 1024) throw new java.io.IOException(".so 过大");
                            fos.write(buf, 0, n);
                        }
                    }
                    out.setExecutable(true, false);
                }
            }
            if (anySo && !matched)
                Log.i(TAG, "jar native libs have no ABI for this device: "
                        + file.getName());
            StringBuilder diag = new StringBuilder("设备ABI=");
            if (abis != null) for (int i = 0; i < abis.length; i++)
                diag.append(i == 0 ? "" : ",").append(abis[i]);
            diag.append(" jarLib=");
            if (abiCounts.isEmpty()) diag.append("无.so");
            boolean firstAbi = true;
            for (Map.Entry<String, Integer> e : abiCounts.entrySet()) {
                diag.append(firstAbi ? "" : ",").append(e.getKey())
                        .append("x").append(e.getValue());
                firstAbi = false;
            }
            diag.append(" 本机匹配=").append(matchedNames.isEmpty()
                    ? "无" : String.join(",", matchedNames));
            diag.append(" native=cache/jar spiderPkg=com.fongmi.android.tv");
            lastLibDiag = diag.toString();
        } catch (Throwable th) {
            Log.i(TAG, "extract jar native libs failed: " + th.getMessage());
        }
        return outDir.getAbsolutePath();
    }

    private boolean invokeInit(DexClassLoader loader, String jar) {
        // 照影视仓：无条件 Init.init，不走 protected 旁路，
        // 也不手动反射 startGoProxy，代理由 jar 自己在 init 里起。
        try {
            Class<?> clz = loader.loadClass("com.github.catvod.spider.Init");
            Method method = clz.getMethod("init", Context.class);
            // Init 与 spider.init 用同一伪装 Context，包名一致，
            // 不再 Init 真包名、spider 伪装包名一半一半。
            method.invoke(null, spiderContext());
            lastInitDiag = "Init.init已调用 pkg=com.fongmi.android.tv";
            refreshGoProxyDiagAsync();
        } catch (Throwable e) {
            Throwable cause = e;
            while (cause.getCause() != null && cause.getCause() != cause)
                cause = cause.getCause();
            String msg = cause.getMessage();
            if (msg != null && msg.length() > 120) msg = msg.substring(0, 120);
            lastInitDiag = "Init异常:" + cause.getClass().getSimpleName()
                    + (msg == null || msg.isEmpty() ? "" : " " + msg);
            e.printStackTrace();
        }
        return true;
    }

    private void invokeProxy(String key, DexClassLoader loader) {
        try {
            Class<?> clz = loader.loadClass("com.github.catvod.spider.Proxy");
            Method method = clz.getMethod("proxy", Map.class);
            proxyMethods.put(key, method);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    private void invokeDanmaku(String key, DexClassLoader loader) {
        try {
            Class<?> clz = loader.loadClass("com.github.catvod.spider.Danmaku");
            try {
                danmuClickMethods.put(key, clz.getMethod("onClick", String.class, String.class));
            } catch (Throwable ignored) {
            }
            try {
                danmuLongClickMethods.put(key, clz.getMethod("onLongClick", String.class, String.class));
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
    }

    public void parseJar(String key, String jar) {
        if (TextUtils.isEmpty(key) || TextUtils.isEmpty(jar)) return;
        if (loaders.containsKey(key)) return;
        Object lock = lock(key);
        synchronized (lock) {
            if (loaders.containsKey(key)) return;
            String source = jar;
            String md5 = "";
            String[] texts = jar.split(";md5;");
            if (texts.length > 1) {
                source = texts[0];
                md5 = texts[1].trim();
            }
            aliases.put(jarKey(source), key);
            if (md5.startsWith("http")) {
                String value = OkHttp.string(md5, null);
                md5 = value == null ? "" : value.trim();
            }
            File file = fileForJar(source);
            if (!com.github.tvbox.osc.util.LocalConfigSources.isManaged(App.getInstance(), source) &&
                    !TextUtils.isEmpty(md5) && exists(file) && MD5.getFileMd5(file).equalsIgnoreCase(md5)) {
                load(key, FileUtils.contentNamed(file, jarDir()));
            } else if (source.startsWith("http")) {
                load(key, FileUtils.contentNamed(FileUtils.refreshSpiderFile(file, source), jarDir()));
            } else if (source.startsWith("assets")) {
                load(key, FileUtils.contentNamed(copyAsset(source, file), jarDir()));
            } else if (source.startsWith("file")) {
                load(key, FileUtils.contentNamed(local(source), jarDir()));
            } else if (source.startsWith("clan://")) {
                load(key, FileUtils.contentNamed(FileUtils.refreshSpiderFile(file, clanToAddress(source)), jarDir()));
            } else if (exists(file) && !FileUtils.isWeekAgo(file)) {
                load(key, FileUtils.contentNamed(file, jarDir()));
            }
        }
    }

    public DexClassLoader dex(String jar) {
        try {
            String key = jarKey(jar);
            parseJar(key, jar);
            return loaders.get(key);
        } catch (Throwable e) {
            e.printStackTrace();
            return null;
        }
    }

    /** 照影视仓给 spider.init 的 Context：包名伪装成影视仓的
     *  com.fongmi.android.tv，其余（cache/files/服务）全走本壳真实 Context，
     *  jar 里按包名判断的下载/启动条件才对得上。 */
    private static Context spiderContext() {
        Context base = App.getInstance();
        Context wrapper = new ContextWrapper(base) {
            @Override public String getPackageName() {
                return "com.fongmi.android.tv";
            }
            @Override public String getOpPackageName() {
                return "com.fongmi.android.tv";
            }
            @Override public ApplicationInfo getApplicationInfo() {
                ApplicationInfo info = new ApplicationInfo(super.getApplicationInfo());
                info.packageName = "com.fongmi.android.tv";
                return info;
            }
            @Override public Context getApplicationContext() {
                return this;
            }
        };
        // Application 垫片：jar 若把 Context 强转 Application，
        // ContextWrapper 会 ClassCast。反射 attach 一个真 Application
        // 垫在伪装 wrapper 上，包名/cache/files 仍走 wrapper；
        // attach 不可用时退回 wrapper，不阻断加载。
        try {
            android.app.Application shim = new android.app.Application();
            java.lang.reflect.Method attach = android.content.ContextWrapper.class
                    .getDeclaredMethod("attachBaseContext", Context.class);
            attach.setAccessible(true);
            attach.invoke(shim, wrapper);
            return shim;
        } catch (Throwable ignored) {
            return wrapper;
        }
    }

    public Spider getSpider(String key, String api, String ext, String jar) {
        key = key == null ? "" : key;
        api = api == null ? "" : api;
        ext = ext == null ? "" : ext;
        jar = jar == null ? "" : jar;
        if (TextUtils.isEmpty(api)) return new SpiderNull();

        String jaKey = TextUtils.isEmpty(jar) ? mainContentKey : jarKey(jar);
        // 照影视仓：爬虫缓存键 jar+站源，ext 不入键，同站源只 init 一次。
        String spKey = jaKey + "|" + key;
        recent = jaKey;
        siteJarKeys.put(key, jaKey);
        injectProxyPort(loaders.get(jaKey));

        Spider cached = spiders.get(spKey);
        if (cached != null) {
            Log.i(TAG, "getSpider cached key=" + spKey);
            return cached;
        }
        // 同 spKey 并发只 init 一个；clear 后旧 spider 不复活进缓存
        Object lock = spiderLocks.computeIfAbsent(spKey, k -> new Object());
        synchronized (lock) {
            cached = spiders.get(spKey);
            if (cached != null) return cached;
            int gen = generation;
            try {
                if (!TextUtils.isEmpty(jar)) parseJar(jaKey, jar);
                DexClassLoader loader = loaders.get(jaKey);
                if (loader == null) return new SpiderNull();
                Spider spider = (Spider) loader.loadClass("com.github.catvod.spider." + className(api)).newInstance();
                spider.siteKey = key;
                try {
                    spider.net = com.github.catvod.Proxy.getUrl(false);
                    spider.local = com.github.catvod.Proxy.getUrl(true);
                } catch (Throwable ignored) {}
                spider.initApi(new SpiderApi());
                spider.init(spiderContext(), ext);
                if (gen != generation) {
                    spider.destroy();
                    return new SpiderNull();
                }
                spiders.put(spKey, spider);
                Log.i(TAG, "getSpider success key=" + spKey);
                return spider;
            } catch (Throwable e) {
                Log.i(TAG, "getSpider error key=" + spKey + ", msg=" + e.getMessage());
                e.printStackTrace();
                return new SpiderNull();
            }
        }
    }

    public void searchDanmuUi(String name, String episode, boolean longClick) {
        try {
            ConcurrentHashMap<String, Method> methods = longClick ? danmuLongClickMethods : danmuClickMethods;
            Method method = methods.get(recent);
            if (method == null) method = methods.get("main");
            if (method == null) return;
            method.invoke(null, name, episode);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    public boolean hasDanmuSearchUi() {
        return danmuClickMethods.containsKey(recent) || danmuLongClickMethods.containsKey(recent);
    }

    public JSONObject jsonExt(String key, LinkedHashMap<String, String> jxs, String url) {
        try {
            Class<?> clz = loadParserClass("com.github.catvod.parser.Json" + key);
            Method method = clz.getMethod("parse", LinkedHashMap.class, String.class);
            return (JSONObject) method.invoke(null, jxs, url);
        } catch (Throwable e) {
            e.printStackTrace();
            return null;
        }
    }

    public JSONObject jsonExtMix(String flag, String key, String name, LinkedHashMap<String, HashMap<String, String>> jxs, String url) {
        try {
            Class<?> clz = loadParserClass("com.github.catvod.parser.Mix" + key);
            Method method = clz.getMethod("parse", LinkedHashMap.class, String.class, String.class, String.class);
            return (JSONObject) method.invoke(null, jxs, name, flag, url);
        } catch (Throwable e) {
            e.printStackTrace();
            return null;
        }
    }

    public int proxyMethodCount() {
        return proxyMethods.size();
    }

    public Object[] proxyInvoke(Map<String, String> params) {
        String siteKey = params == null ? null : params.get("siteKey");
        if (!TextUtils.isEmpty(siteKey)) {
            Object[] result = proxyInvoke(proxyMethods.get(siteJarKeys.get(siteKey)), params);
            if (result != null) return result;
        }
        Object[] result = proxyInvoke(proxyMethods.get(recent), params);
        if (result != null) return result;
        for (Map.Entry<String, Method> entry : proxyMethods.entrySet()) {
            if (entry.getKey().equals(recent)) continue;
            result = proxyInvoke(entry.getValue(), params);
            if (result != null) return result;
        }
        return null;
    }

    private Object[] proxyInvoke(Method method, Map<String, String> params) {
        try {
            return method == null ? null : (Object[]) method.invoke(null, params);
        } catch (Throwable e) {
            e.printStackTrace();
            return null;
        }
    }

    private DexClassLoader requireRecentLoader() {
        DexClassLoader loader = loaders.get(recent);
        if (loader == null) loader = loaders.get(MAIN_KEY);
        if (loader == null) throw new IllegalStateException("No jar loaded for recent key: " + recent);
        return loader;
    }

    private Class<?> loadParserClass(String name) throws ClassNotFoundException {
        DexClassLoader loader = loaders.get(recent);
        if (loader != null) {
            try {
                return loader.loadClass(name);
            } catch (ClassNotFoundException ignored) {
            }
        }
        loader = loaders.get(MAIN_KEY);
        if (loader != null) return loader.loadClass(name);
        throw new ClassNotFoundException(name);
    }

    private File copyAsset(String url, File file) {
        InputStream is = null;
        FileOutputStream os = null;
        try {
            String path = url.replace("assets://", "").replace("assets/", "");
            is = App.getInstance().getAssets().open(path);
            os = new FileOutputStream(create(file));
            byte[] buffer = new byte[16384];
            int length;
            while ((length = is.read(buffer)) != -1) {
                os.write(buffer, 0, length);
            }
            os.flush();
        } catch (Throwable e) {
            e.printStackTrace();
        } finally {
            close(is);
            close(os);
        }
        return file;
    }

    private File local(String path) {
        path = path.replace("file:/", "");
        File file = new File(Environment.getExternalStorageDirectory(), path);
        return file.exists() ? file : new File(path);
    }

    private File fileForJar(String jar) {
        return new File(jarDir(), jarKey(jar) + ".jar");
    }

    private File jarDir() {
        File dir = new File(App.getInstance().getCacheDir(), "jar");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File create(File file) throws Exception {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        if (file.exists()) file.delete();
        file.createNewFile();
        file.setReadable(true);
        file.setWritable(true);
        file.setExecutable(true);
        return file;
    }

    private boolean exists(File file) {
        return file != null && file.exists() && file.length() > 0;
    }

    private Object lock(String key) {
        Object lock = locks.get(key);
        if (lock != null) return lock;
        Object created = new Object();
        Object old = locks.putIfAbsent(key, created);
        return old == null ? created : old;
    }

    private String jarKey(String jar) {
        String key = MD5.string2MD5(jar == null ? "" : jar);
        return TextUtils.isEmpty(key) ? MAIN_KEY : key;
    }

    private String realKey(String key) {
        String alias = aliases.get(key);
        return TextUtils.isEmpty(alias) ? key : alias;
    }

    private String className(String api) {
        return api.contains("csp_") ? api.split("csp_")[1] : api;
    }

    private String clanToAddress(String url) {
        if (url.startsWith("clan://localhost/")) {
            return url.replace("clan://localhost/", ControlManager.get().getAddress(true) + "file/");
        }
        if (url.startsWith("clan://")) {
            String text = url.substring(7);
            int index = text.indexOf('/');
            if (index > 0) return "http://" + text.substring(0, index) + "/file/" + text.substring(index + 1);
        }
        return url;
    }

    private volatile DexClassLoader lastProxyLoader;
    private volatile int lastProxyPort = -1;

    private void injectProxyPort(DexClassLoader loader) {
        // Proxy 不双写：只写 jar 自己的 Proxy 类，不再同时写本壳
        // com.github.catvod.Proxy；同 loader 同端口只注入一次，
        // load/getSpider/setRecent 反复调用不重复写。
        if (loader == null) return;
        int port = getServerPort();
        if (loader == lastProxyLoader && port == lastProxyPort) return;
        try {
            Class<?> proxy = loader.loadClass("com.github.catvod.Proxy");
            Method set = proxy.getMethod("set", int.class);
            set.invoke(null, port);
            lastProxyLoader = loader;
            lastProxyPort = port;
        } catch (Throwable ignored) {
        }
    }

    private int getServerPort() {
        try {
            String address = ControlManager.get().getAddress(true);
            if (address != null && address.startsWith("http://127.0.0.1:")) {
                String baseUrl = address.endsWith("/") ? address.substring(0, address.length() - 1) : address;
                return Integer.parseInt(baseUrl.substring(baseUrl.lastIndexOf(":") + 1));
            }
        } catch (Throwable ignored) {
        }
        return RemoteServer.serverPort;
    }

    private void close(java.io.Closeable closeable) {
        try {
            if (closeable != null) closeable.close();
        } catch (Throwable ignored) {
        }
    }
}
