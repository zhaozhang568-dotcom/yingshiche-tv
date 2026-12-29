package com.github.tvbox.osc.server;

import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

/**
 * @author pj567
 * @date :2021/1/5
 * @description: 响应按键和输入
 */

public class InputRequestProcess implements RequestProcess {
    private RemoteServer remoteServer;

    public InputRequestProcess(RemoteServer remoteServer) {
        this.remoteServer = remoteServer;
    }

    @Override
    public boolean isRequest(NanoHTTPD.IHTTPSession session, String fileName) {
        if (session.getMethod() == NanoHTTPD.Method.POST) {
            switch (fileName) {
                case "/action":
                    return true;
            }
        }
        return false;
    }

    private static String trimCap(String value, int max) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.length() > max ? null : trimmed;
    }

    /** 配置地址只认常见协议，挡 intent/file 等乱入。 */
    private static boolean isConfigUrl(String url) {
        if (url == null || url.isEmpty()) return false;
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://")
                || lower.startsWith("clan://") || lower.startsWith("assets://");
    }

    @Override
    public NanoHTTPD.Response doResponse(NanoHTTPD.IHTTPSession session, String fileName, Map<String, String> params, Map<String, String> files) {
        DataReceiver mDataReceiver = remoteServer.getDataReceiver();
        switch (fileName) {
            case "/action":
                if (params != null && params.get("do") != null && mDataReceiver != null) {
                    String action = params.get("do");
                    String word = trimCap(params.get("word"), 512);
                    String url = trimCap(params.get("url"), 8192);
                    switch (action) {
                        case "search":
                            if (word != null) mDataReceiver.onTextReceived(word);
                            break;
                        case "api":
                            if (isConfigUrl(url)) mDataReceiver.onApiReceived(url);
                            break;
                        case "liveApi":
                            if (isConfigUrl(url)) mDataReceiver.onLiveApiReceived(url);
                            break;
                        case "danmuApi":
                            if (isConfigUrl(url)) mDataReceiver.onDanmuApiReceived(url);
                            break;
                        case "push":
                            if (url != null && !url.isEmpty()) mDataReceiver.onPushReceived(url);
                            break;
                    }
                }
                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "ok");
            default:
                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.NOT_FOUND, "Error 404, file not found.");
        }
    }
}
