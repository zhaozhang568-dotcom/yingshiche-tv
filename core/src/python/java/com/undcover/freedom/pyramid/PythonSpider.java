package com.undcover.freedom.pyramid;

import android.content.Context;
import android.net.Uri;
import android.util.Base64;
import android.util.Log;

import com.chaquo.python.PyObject;
import com.github.catvod.crawler.Spider;
import com.github.tvbox.osc.player.MediaUriResolver;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public class PythonSpider extends Spider {
    /**
     * 全局串行门：共享解释器 + 爬虫实例状态不许并发进。
     * 等锁封顶，超时快速返回空，不无限排队。proxyLocal 例外：
     * 爬虫调用中途可能回连本机 proxy，等锁会死锁，短等不到就直进
     * （GIL 本身串行执行 Python 代码）。
     */
    private static final java.util.concurrent.locks.ReentrantLock GATE =
            new java.util.concurrent.locks.ReentrantLock();

    private String callPy(String method, Object... args) {
        boolean locked = false;
        try {
            locked = GATE.tryLock(65, java.util.concurrent.TimeUnit.SECONDS);
            if (!locked) {
                Log.i("PyLoader", "echo-py-gate-timeout " + method);
                return "{}";
            }
            Object[] full = new Object[args.length + 1];
            full[0] = pySpider;
            System.arraycopy(args, 0, full, 1, args.length);
            PyObject po = app.callAttr(method, full);
            String rsp = po == null ? "{}" : po.toString();
            if (rsp.length() > 16 * 1024 * 1024) {
                Log.i("PyLoader", "echo-py-result-too-large " + method);
                return "{}";
            }
            return rsp;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "{}";
        } finally {
            if (locked) GATE.unlock();
        }
    }

    PyObject app;
    PyObject pySpider;
    boolean loadSuccess = false;
    private String cachePath;
    private String name;

    public PythonSpider() {
        this(PythonLoader.getInstance().getCachePath());
    }

    public PythonSpider(String cache) {
        this("", cache);
    }

    public PythonSpider(String name, String cache) {
        this.cachePath = cache;
        this.name = name;
    }

    @Override
    public void init(Context context) {
        app.callAttr("init", pySpider);
    }

    public void init(Context context, String url) {
        init(context, url, "");
    }

    public void init(Context context, String url, String extend) {
        app = PythonLoader.getInstance().pyApp;
        PyObject retValue = app.callAttr("downloadPlugin", cachePath, url);
        Uri uri = Uri.parse(url);
        String extInfo = extend;
        if (extInfo == null || extInfo.length() == 0) extInfo = uri.getQueryParameter("extend");
        if (null == extInfo) extInfo = "";
        String path = retValue.toString();
        Log.i("PyLoader", "echo-init path: " +path);
        File file = new File(path);
        if (file.exists()) {
            pySpider = app.callAttr("loadFromDisk", path);
            try {
                pySpider.put("siteKey", name);
            } catch (Exception e) {
                Log.i("PyLoader", "echo-py-sitekey-error " + e.getMessage());
            }

            List<PyObject> poList = app.callAttr("getDependence", pySpider).asList();
            for (PyObject po : poList) {
                String api = po.toString();
                Log.i("PyLoader", "echo-init api: " +api);
                String depUrl = PythonLoader.getInstance().getUrlByApi(api);
                if (depUrl.isEmpty()) depUrl = resolveDependenceUrl(url, api);
                if (!depUrl.isEmpty()) {
                    Log.i("PyLoader", "echo-init depUrl: " +depUrl);
                    String tmpPath = app.callAttr("downloadPlugin", cachePath, depUrl).toString();
                    if (!new File(tmpPath).exists()) {
                        PyToast.showCancelableToast(api + "加载失败!");
                        return;
                    } else {
                        app.callAttr("registerPluginAlias", api, tmpPath);
                        PyLog.d(api + ": 加载插件依赖成功！");
                    }
                }
            }
            app.callAttr("init", pySpider, extInfo);
            loadSuccess = true;
            PyLog.d(name + ": 下載插件成功！");
        } else {
            PyToast.showCancelableToast(name + "下载插件失败");
        }
    }

    private String resolveDependenceUrl(String baseUrl, String api) {
        if (api == null || api.isEmpty()) return "";
        String dep = api.endsWith(".py") ? api : api + ".py";
        return MediaUriResolver.resolve(baseUrl, dep);
    }

    public String getName() {
        if (name.isEmpty()) {
            PyObject po = app.callAttr("getName", pySpider);
            return po.toString();
        } else {
            return name;
        }
    }

    public boolean isLoadSuccess() {
        return loadSuccess && pySpider != null;
    }

    public JSONObject map2json(HashMap<String, String> extend) {
        JSONObject jo = new JSONObject();
        try {
            if (extend != null) {
                for (String key : extend.keySet()) {
                    jo.put(key, extend.get(key));
                }
            }
        } catch (JSONException e) {
            e.printStackTrace();
        }
        return jo;
    }

    public JSONObject map2json(Map extend) {
        JSONObject jo = new JSONObject();
        try {
            if (extend != null) {
                for (Object key : extend.keySet()) {
                    jo.put(key.toString(), extend.get(key));
                }
            }
        } catch (JSONException e) {
            e.printStackTrace();
        }
        return jo;
    }

    public JSONArray list2json(List<String> array) {
        JSONArray ja = new JSONArray();
        if (array != null) {
            for (String str : array) {
                ja.put(str);
            }
        }
        return ja;
    }

    public String paramLog(Object... obj) {
        StringBuilder sb = new StringBuilder();
        sb.append("request params:[");
        for (Object o : obj) {
            sb.append(o).append("-");
        }
        sb.append("]");
        return sb.toString();
    }

    public Object[] proxyLocal(Map<String,String> params) {
        boolean locked = false;
        try {
            locked = GATE.tryLock(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            return proxyLocalLocked(params);
        } finally {
            if (locked) GATE.unlock();
        }
    }

    private Object[] proxyLocalLocked(Map<String,String> params) {
        PyObject proxyResult = app.callAttr("localProxy", pySpider, map2json(params).toString());
        if (proxyResult == null) return null;
        List<PyObject> list = proxyResult.asList();
        if (list == null || list.size() < 3) return null;
        boolean base64 = list.size() > 4 && list.get(4).toInt() == 1;
        boolean headerAvailable = list.size() > 3 && list.get(3) != null;
        Object[] result = new Object[4];
        result[0] = list.get(0).toInt();
        result[1] = list.get(1).toString();
        result[2] = getStream(list.get(2), base64);
        result[3] = headerAvailable ? getHeader(list.get(3)) : null;
//        result[3] = null;
        return result;
    }


    private Map<String, String> getHeader(PyObject headerObj) {
        if (headerObj == null) {
            return null;
        }
        // 处理 headerObj
        Map<String, String> headerMap = new HashMap<>();
        for (PyObject key : headerObj.asMap().keySet()) {
            headerMap.put(key.toString(), Objects.requireNonNull(headerObj.asMap().get(key)).toString());
        }
        return headerMap;
    }

    private ByteArrayInputStream getStream(PyObject o, boolean base64) {
        if (o == null) return new ByteArrayInputStream(new byte[0]);
        String typeStr = o.type().toString();
        if (typeStr.contains("bytes")) return new ByteArrayInputStream(o.toJava(byte[].class));
        String content = o.toString();
        if (base64 && content.contains("base64,")) {
            content = content.split("base64,")[1];
        }
        return new ByteArrayInputStream(base64 ? decode(content) : content.getBytes());
    }

    public String replaceLocalUrl(String content) {
        return content.replace("http://127.0.0.1:UndCover/proxy", PythonLoader.getInstance().localProxyUrl());
    }

    /**
     * 首页数据内容
     *
     * @param filter 是否开启筛选
     * @return
     */
    public String homeContent(boolean filter) {
        if (pySpider == null) return "{}";
        PyLog.nw("homeContent" + "-" + name, paramLog(filter));
        String rsp = callPy("homeContent", filter);
        PyLog.nw("homeContent" + "-" + name, "len=" + rsp.length());
        return rsp;
    }

    /**
     * 首页最近更新数据 如果上面的homeContent中不包含首页最近更新视频的数据 可以使用这个接口返回
     *
     * @return
     */
    public String homeVideoContent() {
        PyLog.nw("homeVideoContent" + "-" + name, "");
        String rsp = callPy("homeVideoContent");
        PyLog.nw("homeVideoContent" + "-" + name, "len=" + rsp.length());
        return rsp;
    }

    /**
     * 分类数据
     *
     * @param tid
     * @param pg
     * @param filter
     * @param extend
     * @return
     */
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) {
        PyLog.nw("categoryContent" + "-" + name, paramLog(tid, pg, filter, map2json(extend).toString()));
        String rsp = callPy("categoryContent", tid, pg, filter, map2json(extend).toString());
        PyLog.nw("categoryContent" + "-" + name, "len=" + rsp.length());
        return rsp;
    }

    /**
     * 详情数据
     *
     * @param ids
     * @return
     */
    public String detailContent(List<String> ids) {
        PyLog.nw("detailContent" + "-" + name, paramLog(list2json(ids).toString()));
        String rsp = callPy("detailContent", list2json(ids).toString());
        PyLog.nw("detailContent" + "-" + name, "len=" + rsp.length());
        return rsp;
    }

    /**
     * 搜索数据内容
     *
     * @param key
     * @param quick
     * @return
     */
    public String searchContent(String key, boolean quick) {
        PyLog.nw("searchContent" + "-" + name, paramLog(key, quick));
        String rsp = callPy("searchContent", key, quick);
        PyLog.nw("searchContent" + "-" + name, "len=" + rsp.length());
        return rsp;
    }

    /**
     * 播放信息
     *
     * @param flag
     * @param id
     * @return
     */
    public String playerContent(String flag, String id, List<String> vipFlags) {
        PyLog.nw("playerContent" + "-" + name, paramLog(flag, id, list2json(vipFlags).toString()));
        String rsp = replaceLocalUrl(callPy("playerContent", flag, id, list2json(vipFlags).toString()));
        PyLog.nw("playerContent" + "-" + name, "len=" + rsp.length());
        return rsp;
    }

    /**
     * 直播列表数据
     * @return
     */
    public String liveContent(String url) {
        PyLog.nw("liveContent" + "-" + name, "");
        String rsp = callPy("liveContent", url);
        PyLog.nw("liveContent" + "-" + name, "len=" + rsp.length());
        return rsp;
    }

    /**
     * webview解析时使用 可自定义判断当前加载的 url 是否是视频
     *
     * @param url
     * @return
     */
    public boolean isVideoFormat(String url) {
        return false;
    }

    /**
     * 是否手动检测webview中加载的url
     *
     * @return
     */
    public boolean manualVideoCheck() {
        return false;
    }

    @Override
    public void destroy() {
        boolean locked = false;
        try {
            locked = GATE.tryLock(3, java.util.concurrent.TimeUnit.SECONDS);
            if (locked && app != null && pySpider != null) app.callAttr("destroy", pySpider);
            else if (!locked) Log.i("PyLoader", "echo-py-destroy-skipped busy");
        } catch (Exception e) {
            Log.i("PyLoader", "echo-py-destroy-error " + e.getMessage());
        } finally {
            if (locked) GATE.unlock();
        }
    }

    @Override
    public String callExtension(String method, Map<String, Object> args) {
        return callPy("callExtension", method, new JSONObject(args).toString());
    }

    public static byte[] decode(String s) {
        return decode(s, Base64.DEFAULT | Base64.NO_WRAP);
    }

    public static byte[] decode(String s, int flags) {
        return Base64.decode(s, flags);
    }
}
