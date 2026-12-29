package com.github.catvod;

import com.github.tvbox.osc.server.RemoteServer;

public class Proxy {

    private static int port = RemoteServer.serverPort;

    public static void set(int port) {
        Proxy.port = port;
    }

    public static int getPort() {
        return port > 0 ? port : RemoteServer.serverPort;
    }

    public static String getUrl(boolean local) {
        // 生成地址前确保本地服务真起来：32 位轻量档服务延后 6 秒，
        // 只拼地址会让头几秒的 localProxy 播放打到未监听端口；
        // 端口被占递增时先生成的地址也永久错误。getAddress 会起服务
        // 并把实际端口同步回来。
        try {
            String addr = com.github.tvbox.osc.server.ControlManager.get()
                    .getAddress(local);
            if (addr != null && !addr.isEmpty())
                return addr + "proxy";
        } catch (Throwable ignored) {}
        return "http://" + (local ? "127.0.0.1" : getIp()) + ":" + getPort() + "/proxy";
    }

    private static String getIp() {
        try {
            return RemoteServer.getLocalIPAddress(com.github.tvbox.osc.base.App.getInstance());
        } catch (Throwable th) {
            return "127.0.0.1";
        }
    }
}
