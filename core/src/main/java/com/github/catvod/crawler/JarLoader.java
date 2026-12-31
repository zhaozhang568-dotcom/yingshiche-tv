package com.github.catvod.crawler;

import android.content.Context;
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
    private final ConcurrentHashMap<String, Object> spiderLocks = new ConcurrentHashMap<>();
    private volatile int generation;
    // 当前主 jar 的内容键（contentNamed 的 md5 文件名）：切接口时主 jar 换了，
    // 爬虫缓存键必须跟着换，否则同站源 key 会复用旧 jar 的爬虫类。
    private volatile String mainContentKey = MAIN_KEY;
    // 诊断：最近一次 proxyInvoke 试了哪些 jar、各自回什么码，
    // 失败提示里显示，分清主 jar 没加载还是不认 do= 动作。
    private volatile String lastProxyDiag = "";
    // 诊断：最近一次 invokeInit 分支与异常（旧版全被吞，Go 代理
    // 没起来也看不见）。protected/dexNative/Init 结果进诊断行。
    private volatile String lastInitDiag = "";

    public boolean load(String cache) {
        File file = FileUtils.contentNamed(new File(cache), jarDir());
        if (!exists(file)) return false;
        String contentKey = file.getName();
        synchronized (lock(MAIN_KEY)) {
            // 同一份 jar 切回来直接复用已加载的 DexClassLoader，不重跑 Init。
            if (loaders.containsKey(contentKey)) {
                loaders.put(MAIN_KEY, loaders.get(contentKey));
                Method proxy = proxyMethods.get(contentKey);
                if (proxy != null) proxyMethods.put(MAIN_KEY, proxy);
                Method danmu = danmuClickMethods.get(contentKey);
                if (danmu != null) danmuClickMethods.put(MAIN_KEY, danmu);
                Method danmuLong = danmuLongClickMethods.get(contentKey);
                if (danmuLong != null) danmuLongClickMethods.put(MAIN_KEY, danmuLong);
                mainContentKey = contentKey;
                recent = contentKey;
                injectProxyPort(loaders.get(contentKey));
                return true;
            }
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
            String nativePath = extractJarNativeLibs(file, jarDir());
            try {
                String appLib = App.getInstance().getApplicationInfo().nativeLibraryDir;
                if (appLib != null && !appLib.isEmpty())
                    nativePath = nativePath + File.pathSeparator + appLib;
            } catch (Throwable ignored) {}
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

    /** 解 jar 内 lib/<本机主 ABI>/*.so 到 jarDir/<jar名>_lib 并返回该目录；
     *  jar 里只有别的架构 .so 时记日志明说（32 位包装 arm64-only jar 无声失败）。 */
    private String extractJarNativeLibs(File file, File dir) {
        File outDir = new File(dir, file.getName() + "_lib");
        try {
            String[] abis = android.os.Build.SUPPORTED_ABIS;
            boolean anySo = false, matched = false;
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(file)) {
                java.util.Enumeration<? extends java.util.zip.ZipEntry> es = zip.entries();
                while (es.hasMoreElements()) {
                    java.util.zip.ZipEntry e = es.nextElement();
                    String name = e.getName();
                    if (!name.startsWith("lib/") || !name.endsWith(".so")) continue;
                    anySo = true;
                    String[] parts = name.split("/");
                    if (parts.length != 3) continue;
                    boolean mine = false;
                    if (abis != null) for (String a : abis)
                        if (a.equals(parts[1])) { mine = true; break; }
                    if (!mine) continue;
                    if (parts[2].contains("..") || e.getSize() > 64L * 1024 * 1024) continue;
                    matched = true;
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
        } catch (Throwable th) {
            Log.i(TAG, "extract jar native libs failed: " + th.getMessage());
        }
        return outDir.getAbsolutePath();
    }

    private boolean invokeInit(DexClassLoader loader, String jar) {
        boolean protectedJar = false;
        boolean dexNative = false;
        try {
            Class<?> clz = loader.loadClass("com.github.catvod.spider.Init");
            dexNative = hasDexNative(loader);
            protectedJar = protectedInitJar.check(jar) && dexNative;
            if (protectedJar) {
                Log.i(TAG, "echo-load initProtectedJar file=" + jar);
                boolean ok = protectedInitJar.init(clz);
                lastInitDiag = "init protected=true dexNative=true 结果=" + ok;
                return ok;
            } else {
                Method method = clz.getMethod("init", Context.class);
                method.invoke(null, App.getInstance());
                lastInitDiag = "init protected=false dexNative=" + dexNative
                        + " 结果=Init.init完成";
            }
        } catch (Throwable e) {
            e.printStackTrace();
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException
                    && ((java.lang.reflect.InvocationTargetException) e).getTargetException() != null
                    ? ((java.lang.reflect.InvocationTargetException) e).getTargetException() : e;
            lastInitDiag = "init protected=" + protectedJar
                    + " dexNative=" + dexNative
                    + " 异常=" + cause.getClass().getSimpleName()
                    + ":" + String.valueOf(cause.getMessage());
        }
        return !protectedJar;
    }

    // 没有 DexNative 的包里 killProcess 只是包名校验，不是加固壳
    private boolean hasDexNative(DexClassLoader loader) {
        try {
            loader.loadClass("com.github.catvod.spider.DexNative");
            return true;
        } catch (Throwable e) {
            return false;
        }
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

    public Spider getSpider(String key, String api, String ext, String jar) {
        key = key == null ? "" : key;
        api = api == null ? "" : api;
        ext = ext == null ? "" : ext;
        jar = jar == null ? "" : jar;
        if (TextUtils.isEmpty(api)) return new SpiderNull();

        String jaKey = TextUtils.isEmpty(jar) ? mainContentKey : jarKey(jar);
        // 爬虫按 jar+站源+api+ext 缓存：切接口回来同定义直接复用，
        // ext 变了新建，不串源也不重初始化。
        String spKey = jaKey + "|" + key + "|" + api + "|" + ext;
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
                spider.initApi(new SpiderApi());
                spider.init(App.getInstance(), ext);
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

    public Object[] proxyInvoke(Map<String, String> params) {
        // 错误码结果（某 jar 不认 do= 动作回 404）不能截断：继续试其余 jar，
        // 全失败才回第一个错误。站源 jar 先试、recent 次之、其余兜底。
        Object[] error = null;
        StringBuilder diag = new StringBuilder();
        java.util.LinkedHashSet<String> tried = new java.util.LinkedHashSet<>();
        String siteKey = params == null ? null : params.get("siteKey");
        if (!TextUtils.isEmpty(siteKey)) {
            String key = siteJarKeys.get(siteKey);
            if (key != null && tried.add(key)) {
                Object[] result = proxyInvoke(proxyMethods.get(key), params);
                diag.append(shortKey(key)).append('=').append(resultCode(result)).append(';');
                if (result != null && !isProxyError(result)) { lastProxyDiag = diag.toString(); return result; }
                if (result != null && error == null) error = result;
            }
        }
        if (tried.add(recent)) {
            Object[] result = proxyInvoke(proxyMethods.get(recent), params);
            diag.append(shortKey(recent)).append('=').append(resultCode(result)).append(';');
            if (result != null && !isProxyError(result)) { lastProxyDiag = diag.toString(); return result; }
            if (result != null && error == null) error = result;
        }
        for (Map.Entry<String, Method> entry : proxyMethods.entrySet()) {
            if (!tried.add(entry.getKey())) continue;
            Object[] result = proxyInvoke(entry.getValue(), params);
            diag.append(shortKey(entry.getKey())).append('=').append(resultCode(result)).append(';');
            if (result != null && !isProxyError(result)) { lastProxyDiag = diag.toString(); return result; }
            if (result != null && error == null) error = result;
        }
        lastProxyDiag = diag.toString();
        return error;
    }

    private static String shortKey(String key) {
        if (key == null) return "null";
        return key.length() > 8 ? key.substring(0, 8) : key;
    }

    private static String resultCode(Object[] result) {
        if (result == null) return "null";
        if (result.length > 0 && result[0] instanceof Number)
            return String.valueOf(((Number) result[0]).intValue());
        return "ok";
    }

    /** 诊断行：代理方法/加载器数、recent、主 jar 内容键、最近试 jar 结果。 */
    public String proxyDiag() {
        return "jar代理 methods=" + proxyMethods.size()
                + " loaders=" + loaders.size()
                + " recent=" + shortKey(recent)
                + " main=" + shortKey(mainContentKey)
                + " 试=" + lastProxyDiag
                + " " + lastInitDiag;
    }

    private static boolean isProxyError(Object[] result) {
        return result != null && result.length > 0
                && result[0] instanceof Number
                && ((Number) result[0]).intValue() >= 400;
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

    private void injectProxyPort(DexClassLoader loader) {
        com.github.catvod.Proxy.set(getServerPort());
        if (loader == null) return;
        try {
            Class<?> proxy = loader.loadClass("com.github.catvod.Proxy");
            Method set = proxy.getMethod("set", int.class);
            set.invoke(null, getServerPort());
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
