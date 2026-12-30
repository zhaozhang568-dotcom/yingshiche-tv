package com.yingshiche.player;

import android.content.Context;

import com.github.catvod.Proxy;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.server.ControlManager;
import com.github.tvbox.osc.server.RemoteServer;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 本地代理（按默影视本地 proxy 行为重写口径）：
 * 主服务 9978 起；/proxy?do= 路由顺序——请求带 siteKey 时
 * 该站 spider 最高优先，其次 do=js / do=py，最后逐 jar 试，
 * 错误落 jar 兜底，返回透传 headers。
 * 实际 HTTP 服务与 spider 执行在 core（RemoteServer/ApiConfig
 * 配置与源基础设施，非播放器代码保留）；本类是播放器侧唯一入口：
 * 起服务、拼地址、路由判定，不再让各页面自己猜源改道。
 * HLS/DASH 不改道本地代理（ExoEngine 直喂）。
 */
public final class LocalProxy {

    public static final int PORT = 9978;

    private LocalProxy() {}

    /** 确保 9978 服务起来，返回实际端口。 */
    public static int ensureStarted(Context context) {
        try {
            String address = ControlManager.get().getAddress(true);
            if (address != null && !address.isEmpty())
                return Proxy.getPort();
        } catch (Throwable ignored) {}
        return RemoteServer.serverPort > 0 ? RemoteServer.serverPort : PORT;
    }

    public static String baseUrl(Context context) {
        ensureStarted(context);
        try {
            return Proxy.getUrl(true);
        } catch (Throwable ignored) {
            return "http://127.0.0.1:" + PORT + "/proxy";
        }
    }

    /** 拼本地代理地址：siteKey 最高优先标记，do=js/py 次之。 */
    public static String urlFor(Context context, String siteKey,
                                String action, Map<String, String> params) {
        Map<String, String> all = new LinkedHashMap<>();
        if (params != null) all.putAll(params);
        if (siteKey != null && !siteKey.isEmpty()) all.put("siteKey", siteKey);
        if (action != null && !action.isEmpty()) all.put("do", action);
        StringBuilder sb = new StringBuilder(baseUrl(context));
        char separator = sb.toString().contains("?") ? '&' : '?';
        for (Map.Entry<String, String> e : all.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            sb.append(separator)
                    .append(encode(e.getKey()))
                    .append('=')
                    .append(encode(e.getValue()));
            separator = '&';
        }
        return sb.toString();
    }

    /**
     * 路由执行（服务层回调）：siteKey 站 spider → do=js/py → 逐 jar。
     * 返回 [状态码, 内容类型, 流/字节, headers]，headers 透传。
     */
    public static Object[] route(Map<String, String> params) {
        if (params == null) return null;
        try {
            return ApiConfig.get().proxyLocal(params);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean isLocalProxyUrl(String url) {
        return PlaySpec.isLocalProxy(url);
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return value;
        }
    }
}
