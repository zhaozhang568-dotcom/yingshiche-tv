package com.github.catvod.crawler.js;

import android.content.Context;
import android.text.TextUtils;
import android.util.Base64;
import com.github.catvod.crawler.Spider;
import com.github.tvbox.osc.util.FileUtils;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.MD5;

import com.whl.quickjs.wrapper.ContextSetter;
import com.whl.quickjs.wrapper.Function;
import com.whl.quickjs.wrapper.JSArray;

import com.whl.quickjs.wrapper.JSCallFunction;
import com.whl.quickjs.wrapper.JSMethod;
import com.whl.quickjs.wrapper.JSObject;
import com.whl.quickjs.wrapper.JSUtils;
import com.whl.quickjs.wrapper.QuickJSContext;
import com.whl.quickjs.wrapper.UriUtil;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;


public class JsSpider extends Spider {

    private static final byte BYTECODE_VERSION = 67;
    private static final String SEARCH_TAG = ":search";
    private static final String EMPTY_MODULE_CODE =
            "const empty = null;\n" +
            "export default empty;\n" +
            "export const JSEncrypt = empty;\n" +
            "export const NodeRSA = empty;\n" +
            "export const pako = empty;\n" +
            "export const JSON5 = empty;\n" +
            "export const mb = empty;\n" +
            "export const parse = empty;\n" +
            "export const stringify = empty;\n" +
            "export const inflate = empty;\n" +
            "export const deflate = empty;\n" +
            "export const gzip = empty;\n" +
            "export const ungzip = empty;\n" +
            "export const encrypt = empty;\n" +
            "export const decrypt = empty;";

    private final ExecutorService executor;
    private final Class<?> dex;
    private QuickJSContext ctx;
    private JSObject jsObject;
    private final String key;
    private final String api;
    private Global global;
    private boolean cat;
    private volatile boolean loaded;
    private byte[] emptyModuleBytecode;
    private final AtomicBoolean destroyed = new AtomicBoolean(false);
    /** JS 调用超时后置位：线程可能卡死在 native 里，后续调用直接快速失败，
     *  不再排队堆僵尸，也不从别的线程强行销毁 ctx（native 并发销毁会崩）。 */
    private volatile boolean poisoned;

    public JsSpider(String key, String api, Class<?> cls) throws Exception {
        this.key = "J" + MD5.encode(key);
        // 单线程保 ctx 线程约束，队列封顶 32，满了拒绝快速失败
        this.executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(32), runnable -> {
                    Thread thread = new Thread(runnable, "js-spider");
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        this.api = api;
        this.dex = cls;
        initializeJS();
    }
    public void cancelByTag() {
        Connect.cancelByTag(key);
    }

    /** 只掐搜索请求，不碰正在跑的详情/播放 */
    @Override
    public void cancelSearch() {
        Connect.cancelByTag(key + SEARCH_TAG);
    }

    private JSObject createObject() {
        return ctx.createNewJSObject();
    }

    private JSArray createArray() {
        return ctx.createNewJSArray();
    }

    private void set(JSObject object, String name, Object value) {
        ctx.setProperty(object, name, value);
    }

    private Object get(JSObject object, String name) {
        return ctx.getProperty(object, name);
    }

    private JSONArray toJsonArray(JSArray array) {
        return JSUtils.toJsonArray(array);
    }

    private void bind(JSObject target, Object receiver) {
        for (Method method : receiver.getClass().getMethods()) {
            if (method.isAnnotationPresent(ContextSetter.class)) {
                try {
                    method.invoke(receiver, ctx);
                } catch (Throwable th) {
                    LOG.i("echo-js-bind-error " + method.getName() + " " + th.getMessage());
                }
            }
        }
        for (Method method : receiver.getClass().getMethods()) {
            if (!isQuickJsMethod(method)) continue;
            String name = methodName(method);
            set(target, name, new JSCallFunction() {
                @Override
                public Object call(Object... args) {
                    try {
                        return method.invoke(receiver, args);
                    } catch (Throwable th) {
                        LOG.i("echo-js-dex-error " + method.getName() + " " + th.getMessage());
                        return null;
                    }
                }
            });
        }
    }

    private boolean isQuickJsMethod(Method method) {
        return method.isAnnotationPresent(Function.class) || method.isAnnotationPresent(JSMethod.class);
    }

    private String methodName(Method method) {
        Function function = method.getAnnotation(Function.class);
        if (function != null && !TextUtils.isEmpty(function.name())) return function.name();
        return method.getName();
    }

    private void submit(Runnable runnable) {
        if (!destroyed.get()) executor.submit(runnable);
    }

    private <T> Future<T> submit(Callable<T> callable) {
        return executor.submit(callable);
    }

    private static long timeoutSeconds(String func) {
        switch (func) {
            case "sniffer":
            case "isVideo":
                return 5;
            case "play":
            case "action":
                return 30;
            default:
                return 60;
        }
    }

    /** 带超时的等待：超时掐网络、尝试中断、标记毒化，抛 TimeoutException。 */
    private <T> T await(Future<T> future, long seconds, String func) throws Exception {
        try {
            return future.get(seconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            poisoned = true;
            Connect.cancelByTag(key);
            future.cancel(true);
            JsSpiderDiag.report(api, func, "JS 调用超时 " + seconds + "s，源已隔离");
            throw e;
        }
    }

    private Object call(String func, Object... args) {
        if (destroyed.get() || poisoned || jsObject == null) {
            JsSpiderDiag.report(api, func, poisoned ? "源已超时隔离" : "源未加载完成");
            return null;
        }
        try {
            Object value = await(submit(() -> {
                JsSpiderDiag.enter(api);
                if (global != null) global.setFunc(func);
                try {
                    Async.Result result = Async.run(jsObject, func, args);
                    Object v = result.get();
                    if (result.isMissing()) JsSpiderDiag.report(api, func, "源没有实现 " + func);
                    return v;
                } finally {
                    if (global != null) global.clearFunc();
                    JsSpiderDiag.leave();
                }
            }), timeoutSeconds(func), func);
            if (value instanceof String && ((String) value).length() > 16 * 1024 * 1024) {
                JsSpiderDiag.report(api, func, "JS 返回过大，已丢弃");
                return null;
            }
            return value;
        } catch (Exception e) {
            if (!(e instanceof TimeoutException)) JsSpiderDiag.report(api, func, e);
            return null;
        }
    }

    /** 源脚本是否加载成功 */
    public boolean isLoaded() {
        return loaded && jsObject != null;
    }

    private JSObject cfg(String ext) {
        JSObject cfg = createObject();
        set(cfg, "stype", 3);
        set(cfg, "skey", TextUtils.isEmpty(siteKey) ? key : siteKey);
        if (Json.invalid(ext)) set(cfg, "ext", ext);
        else set(cfg, "ext", (JSObject) ctx.parse(ext));
        return cfg;
    }

    @Override
    public void init(Context context, String extend) {
        try {
            if (cat) call("init", await(submit(() -> cfg(extend)), 10, "init"));
            else call("init", await(submit(() -> Json.valid(extend) ? ctx.parse(extend) : extend), 10, "init"));
        }catch (Exception e){

        }
    }

    @Override
    public String homeContent(boolean filter) {
        try {
            return (String) call("home", filter);
        }catch (Exception e){
           return null;
        }
    }

    @Override
    public String homeVideoContent() {
        try {
            return (String) call("homeVod");
        }catch (Exception e){
            return null;
        }
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend)  {
        try {
            JSObject obj = await(submit(() -> new JSUtils<String>().toObj(ctx, extend)), 10, "category");
            String result = (String) call("category", tid, pg, filter, obj);
            return Json.categoryPage(result, pg);
        }catch (Exception e){
            return null;
        }
    }

    @Override
    public String detailContent(List<String> ids)  {
        try {
            return (String) call("detail", ids.get(0));
        }catch (Exception e){
            return null;
        }
    }

    @Override
    public String searchContent(String key, boolean quick)  {
        try {
            return (String) call("search", key, quick);
        }catch (Exception e){
            return null;
        }
    }


    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) {
        try {
            JSArray array = await(submit(() -> new JSUtils<String>().toArray(ctx, vipFlags)), 10, "play");
            return (String) call("play", flag, id, array);
        }catch (Exception e){
            return null;
        }
    }

    @Override
    public String liveContent(String url) {
        try {
            return (String) call("live", url);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public boolean manualVideoCheck()  {
        try {
            return (Boolean) call("sniffer");
        }catch (Exception e){
            return false;
        }
    }

    @Override
    public boolean isVideoFormat(String url) {
        try {
            return (Boolean) call("isVideo", url);
        }catch (Exception e){
            return false;
        }
    }

    @Override
    public Object[] proxyLocal(Map<String, String> params)  {
        if (poisoned || destroyed.get()) return new Object[0];
        try {
            if ("catvod".equals(params.get("from"))) return proxy2(params);
            else return await(submit(() -> proxy1(params)), 30, "proxy");

        }catch (Exception E){
            return new Object[0];
        }
    }

    @Override
    public String action(String action) {
        try {
            return (String) call("action", action);
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    public String callExtension(String method, Map<String, Object> args) throws Exception {
        Object result;
        if ("commentContent".equals(method) || "comment".equals(method)) {
            Object ids = await(submit(() -> ctx.parse(new org.json.JSONArray((List<?>) args.get("ids")).toString())), 10, method);
            result = call(method, ids, String.valueOf(args.get("pg")));
        } else {
            Object object = await(submit(() -> ctx.parse(new JSONObject(args).toString())), 10, method);
            result = call(method, object);
        }
        if (result instanceof JSObject) {
            JSObject object = (JSObject) result;
            String json = await(submit(object::stringify), 10, method);
            return json != null && json.length() > 16 * 1024 * 1024 ? null : json;
        }
        return result == null ? null : result.toString();
    }

    @Override
    public void destroy() {
        if (!destroyed.compareAndSet(false, true)) return;
        if (poisoned) {
            // 线程卡在 JS 里，销毁任务排不进去；直接停池，ctx 随进程回收
            Connect.cancelByTag(key);
            executor.shutdownNow();
            return;
        }
        try {
            executor.submit(() -> {
                try {
                    jsObject = null;
                    if (ctx != null) ctx.destroy();
                } catch (Throwable th) {
                    LOG.i("echo-js-destroy-error " + th.getMessage());
                } finally {
                    executor.shutdown();
                }
            });
        } catch (Throwable th) {
            executor.shutdownNow();
        }
    }

    private static final String SPIDER_STRING_CODE = "import * as spider from '%s'\n\n" +
            "if (!globalThis.__JS_SPIDER__) {\n" +
            "    if (spider.__jsEvalReturn) {\n" +
            "        globalThis.req = http\n" +
            "        globalThis.__JS_SPIDER__ = spider.__jsEvalReturn()\n" +
            "        globalThis.__JS_SPIDER__.is_cat = true\n" +
            "    } else if (spider.default) {\n" +
            "        globalThis.__JS_SPIDER__ = typeof spider.default === 'function' ? spider.default() : spider.default\n" +
            "    }\n" +
            "}\n";
    private void initializeJS() throws Exception {
        Future<Object> future = submit(() -> {
            if (ctx == null) createCtx();
            if (dex != null) createDex();

            String content = FileUtils.loadModule(api);            
            if (isInvalidModuleContent(content)) {
                JsSpiderDiag.report(api, "load", "源脚本为空或抓取失败");
                return null;
            }
            
            if(content.startsWith("//bb")){
                cat = true;
                byte[] b = Base64.decode(content.replace("//bb",""), 0);
                try {
                    ctx.execute(byteFF(b));
                    ctx.evaluateModule(String.format(SPIDER_STRING_CODE, key + ".js") + "globalThis." + key + " = globalThis.__JS_SPIDER__;", "tv_box_root.js");
                } catch (Throwable th) {
                    JsSpiderDiag.report(api, "load", th);
                    return null;
                }
                //ctx.execute(byteFF(b), key + ".js","__jsEvalReturn");
                //ctx.evaluate("globalThis." + key + " = __JS_SPIDER__;");
            } else {
                if (content.contains("__JS_SPIDER__")) {
                    content = content.replaceAll("__JS_SPIDER__\\s*=", "export default ");
                }
                String moduleExtName = "default";
                if (content.contains("__jsEvalReturn") && !content.contains("export default")) {
                    moduleExtName = "__jsEvalReturn";
                    cat = true;
                }
                try {
                    ctx.evaluateModule(content, api);
                    ctx.evaluateModule(String.format(SPIDER_STRING_CODE, api) + "globalThis." + key + " = globalThis.__JS_SPIDER__;", "tv_box_root.js");
                } catch (Throwable th) {
                    JsSpiderDiag.report(api, "load", th);
                    return null;
                }
                //ctx.evaluateModule(content, api, moduleExtName);
                //ctx.evaluate("globalThis." + key + " = __JS_SPIDER__;");                
            }
            jsObject = (JSObject) get(ctx.getGlobalObject(), key);
            if (jsObject != null) {
                jsObject.hold();
                loaded = true;
            } else {
                JsSpiderDiag.report(api, "load", "源没有导出爬虫对象");
            }
            return null;
        });
        try {
            await(future, 60, "load");
        } catch (Exception e) {
            JsSpiderDiag.report(api, "load", e);
        }
    }

    public static byte[] byteFF(byte[] bytes) {
        byte[] newBt = new byte[bytes.length - 4];
        newBt[0] = BYTECODE_VERSION;
        System.arraycopy(bytes, 5, newBt, 1, bytes.length - 5);
        return newBt;
    }

    private void createCtx() {
        ctx = QuickJSContext.create();
        emptyModuleBytecode = ctx.compileModule(EMPTY_MODULE_CODE, "empty.js");
        ctx.setModuleLoader(new QuickJSContext.BytecodeModuleLoader() {
            @Override
            public byte[] getModuleBytecode(String moduleName) {
                String ss = FileUtils.loadModule(moduleName);
                if (isInvalidModuleContent(ss)) {
                    JsSpiderDiag.report(api, "module", moduleName + " 加载为空");
                    return compileEmptyModule(moduleName);
                }
                if(ss.startsWith("//DRPY")){
                    try {
                        byte[] bytes = bytecode(Base64.decode(ss.replace("//DRPY",""), Base64.URL_SAFE));
                        if (bytes == null) JsSpiderDiag.report(api, "module", moduleName + " 字节码版本不匹配");
                        return bytes == null ? compileEmptyModule(moduleName) : bytes;
                    } catch (Throwable th) {
                        JsSpiderDiag.report(api, "module", th);
                        return compileEmptyModule(moduleName);
                    }
                } else if(ss.startsWith("//bb")){
                    try {
                        byte[] b = Base64.decode(ss.replace("//bb",""), 0);
                        return byteFF(b);
                    } catch (Throwable th) {
                        JsSpiderDiag.report(api, "module", th);
                        return compileEmptyModule(moduleName);
                    }
                } else {
                    return compileModule(moduleName, ss);
                }
            }

            @Override
            public String moduleNormalizeName(String moduleBaseName, String moduleName) {
                return UriUtil.resolve(moduleBaseName, moduleName);
            }
        });
        ctx.setConsole(new QuickJSContext.Console() {
            @Override
            public void log(String s) {
                LOG.i("echo-QuJs " + s);
            }
            @Override
            public void info(String s) {
                LOG.i("echo-QuJs " + s);
            }
            @Override
            public void warn(String s) {
                LOG.i("echo-QuJs " + s);
            }
            @Override
            public void error(String s) {
                LOG.i("echo-QuJs " + s);
            }
        });

        global = new Global(executor, key);
        bind(ctx.getGlobalObject(), global);

        JSObject local = createObject();
        set(ctx.getGlobalObject(), "local", local);
        bind(local, new local());

        String net = FileUtils.loadModule("net.js");
        if (!isInvalidModuleContent(net)) ctx.getGlobalObject().getContext().evaluate(net);
        String polyfill = FileUtils.loadModule("polyfill.js");
        if (!isInvalidModuleContent(polyfill)) {
            try {
                ctx.getGlobalObject().getContext().evaluate(polyfill);
            } catch (Throwable th) {
                JsSpiderDiag.report(api, "polyfill", th);
            }
        }
        preloadTemplate();
    }

    private byte[] compileEmptyModule(String moduleName) {
        LOG.i("echo-getModuleBytecode empty :" + moduleName);
        return emptyModuleBytecode;
    }

    private static byte[] bytecode(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        if (bytes[0] == BYTECODE_VERSION) return bytes;
        LOG.i("echo-bytecode-version-mismatch actual=" + bytes[0] + ", expected=" + BYTECODE_VERSION);
        return null;
    }

    private byte[] compileModule(String moduleName, String content) {
        try {
            if (moduleName != null && moduleName.contains("cheerio.min.js")) {
                byte[] bytecode = ctx.compileModule(content, "cheerio.min.js");
                FileUtils.setCacheByte("cheerio.min", bytecode);
                return bytecode;
            } else if (moduleName != null && moduleName.contains("crypto-js.js")) {
                byte[] bytecode = ctx.compileModule(content, "crypto-js.js");
                FileUtils.setCacheByte("crypto-js", bytecode);
                return bytecode;
            }
            return ctx.compileModule(content, moduleName);
        } catch (Throwable th) {
            JsSpiderDiag.report(api, "compile " + moduleName, th);
            return compileEmptyModule(moduleName);
        }
    }

    private boolean isInvalidModuleContent(String content) {
        if (TextUtils.isEmpty(content)) return true;
        String trim = content.trim();
        if (trim.startsWith("\uFEFF")) trim = trim.substring(1).trim();
        String lower = trim.toLowerCase();
        return lower.startsWith("<")
                || lower.startsWith("{\"code\":404")
                || lower.startsWith("404")
                || lower.startsWith("not found");
    }

    private void preloadTemplate() {
        try {
            String template = "import tpl from '模板.js';\n"
                    + "globalThis.muban = tpl.muban;\n"
                    + "globalThis.getMubans = tpl.getMubans;";
            ctx.evaluateModule(template, "tv_box_template.js");
        } catch (Throwable th) {
            LOG.i("echo-preloadTemplate-error " + th.getMessage());
        }
    }

    private void createDex() {
        try {
            JSObject obj = createObject();
            Class<?> clz = dex;
            Class<?>[] classes = clz.getDeclaredClasses();
            set(ctx.getGlobalObject(), "jsapi", obj);
            if (classes.length == 0) invokeSingle(clz, obj);
            if (classes.length >= 1) invokeMultiple(clz, obj);
        } catch (Throwable e) {
            e.printStackTrace();
        }
    }

    private void invokeSingle(Class<?> clz, JSObject jsObj) throws Throwable {
        invoke(clz, jsObj, clz.getDeclaredConstructor(QuickJSContext.class).newInstance(ctx));
    }

    private void invokeMultiple(Class<?> clz, JSObject jsObj) throws Throwable {
        for (Class<?> subClz : clz.getDeclaredClasses()) {
            Object javaObj = subClz.getDeclaredConstructor(clz).newInstance(clz.getDeclaredConstructor(QuickJSContext.class).newInstance(ctx));
            JSObject subObj = createObject();
            invoke(subClz, subObj, javaObj);
            set(jsObj, subClz.getSimpleName(), subObj);
        }
    }

    private void invoke(Class<?> clz, JSObject jsObj, Object javaObj) {
        for (Method method : clz.getMethods()) {
            if (!isQuickJsMethod(method)) continue;
            invoke(jsObj, method, javaObj);
        }
    }

    private void invoke(JSObject jsObj, Method method, Object javaObj) {
        set(jsObj, methodName(method), new JSCallFunction() {
            @Override
            public Object call(Object... objects) {
                try {
                    return method.invoke(javaObj, objects);
                } catch (Throwable e) {
                    return null;
                }
            }
        });
    }

    private String getContent() {
        String global = "globalThis." + key;
        String content = FileUtils.loadModule(api);
        if (isInvalidModuleContent(content)) {return null;}
        if (content.contains("__jsEvalReturn")) {
            ctx.evaluate("req = http");
            return content.concat(global).concat(" = __jsEvalReturn()");
        } else if (content.contains("__JS_SPIDER__")) {
            return content.replace("__JS_SPIDER__", global);
        } else {
            return content.replaceAll("export default.*?[{]", global + " = {");
        }
    }

    private Object[] proxy1(Map<String, String> params) {
        JSObject object = new JSUtils<String>().toObj(ctx, params);
        JSONArray array = toJsonArray((JSArray) jsObject.getJSFunction("proxy").call(object));
        boolean headerAvailable = array.length() > 3 && array.opt(3) != null;
        Object[] result = new Object[4];
        result[0] = array.opt(0);
        result[1] = array.opt(1);
        result[2] = getStream(array.opt(2));
        result[3] = headerAvailable ? getHeader(array.opt(3)) : null;
        if (array.length() > 4) {
            try {
                if ( array.optInt(4) == 1) {
                    String content = array.optString(2);
                    if (content.contains("base64,")) content = content.substring(content.indexOf("base64,") + 7);
                    result[2] = new ByteArrayInputStream(Base64.decode(content, Base64.DEFAULT));
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        return result;
    }

    private Map<String, String> getHeader(Object headerRaw) {
        Map<String, String> headers = new HashMap<>();
        if (headerRaw instanceof JSONObject) {
            JSONObject json = (JSONObject) headerRaw;
            Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                headers.put(key, json.optString(key));
            }
        } else if (headerRaw instanceof String) {
            try {
                JSONObject json = new JSONObject((String) headerRaw);
                Iterator<String> keys = json.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    headers.put(key, json.optString(key));
                }
            } catch (JSONException e) {
                LOG.i("getHeader: 无法解析 String 为 JSON"+ e);
            }
        } else if (headerRaw instanceof Map) {
            //noinspection unchecked
            for (Map.Entry<Object, Object> entry : ((Map<Object, Object>) headerRaw).entrySet()) {
                headers.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
            }
        }
        return headers;
    }
    
    private Object[] proxy2(Map<String, String> params) throws Exception {
        String url = params.get("url");
        String header = params.get("header");
        JSArray array = await(submit(() -> new JSUtils<String>().toArray(ctx, Arrays.asList(url.split("/")))), 10, "proxy");
        Object object = await(submit(() -> ctx.parse(header)), 10, "proxy");
        String json = (String) call("proxy", array, object);
        Res res = Res.objectFrom(json);
        String contentType = res.getContentType();
        if (TextUtils.isEmpty(contentType)) contentType = "application/octet-stream";
        Object[] result = new Object[3];
        result[0] = 200;
        result[1] = contentType;
        if (res.getBuffer() == 2) {
            result[2] = new ByteArrayInputStream(Base64.decode(res.getContent(), Base64.DEFAULT));
        } else {
            result[2] = new ByteArrayInputStream(res.getContent().getBytes());
        }
        return result;
    }
    private ByteArrayInputStream getStream(Object o) {
        if (o instanceof JSONArray) {
            JSONArray a = (JSONArray) o;
            byte[] bytes = new byte[a.length()];
            for (int i = 0; i < a.length(); i++) bytes[i] = (byte) a.optInt(i);
            return new ByteArrayInputStream(bytes);
        } else {
            return new ByteArrayInputStream(o.toString().getBytes());
        }
    }
}
