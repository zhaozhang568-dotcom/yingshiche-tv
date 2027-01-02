package com.yingshiche.nativeui;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/** WS 实时弹幕（照原版 A WsDanmakuService 直译）：弹幕地址是 ws:// 或 wss://
 *  （允许 danmaku: 前缀，星河共影等源自带）时不走拉取解析，连上 WebSocket
 *  持续收弹幕，每条解码后立即推入弹幕层。同地址已连接不重连；
 *  换集/换线路/关弹幕/退页时 close。 */
public class WsDanmakuService {
    public interface Listener {
        void onDanmaku(String content, int mode, int colorRgb);
        void onState(String msg); // 连接/异常/关闭提示（主线程）
    }

    private static class LiveItem {
        String content; int mode; int color;
    }

    /** 单条消息最多推多少条：旧版 512 条一次全塞主线程+屏上叠满，
     *  直播高峰一包就卡一帧；64 条已超同屏上限，多了也是被轨道丢。 */
    private static final int MAX_ITEMS_PER_MESSAGE = 64;
    /** 单条文本上限：超长条目贴图画不了走文字直画，一条拖一帧。 */
    private static final int MAX_TEXT_LENGTH = 120;

    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    // 客户端随连接生灭：close 时连调度线程池+连接池一起关（旧版只关
    // WebSocket，OkHttp 调度线程和连接池一直留着，退页也不回收）；
    // 下次 connect 再新建，关弹幕再开照常连。
    private OkHttpClient client;
    private volatile WebSocket webSocket;
    private String currentUrl;
    private volatile long generation = 0;

    public WsDanmakuService(Listener listener) {
        this.listener = listener;
    }

    /** 剥掉 danmaku: 前缀；非 ws 地址返回 null。 */
    public static String normalizeWsUrl(String url) {
        if (url == null) return null;
        String t = url.trim();
        if (t.startsWith("danmaku:")) t = t.substring("danmaku:".length()).trim();
        return (t.startsWith("ws://") || t.startsWith("wss://")) ? t : null;
    }

    public boolean isConnected() { return webSocket != null; }

    public void connect(String rawUrl) {
        String wsUrl = normalizeWsUrl(rawUrl);
        if (wsUrl == null) return;
        if (wsUrl.equals(currentUrl) && webSocket != null) return;
        close();
        final long gen = generation;
        currentUrl = wsUrl;
        Request request = new Request.Builder().url(wsUrl).build();
        webSocket = client().newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) {
                if (gen != generation) { ws.close(1000, null); return; }
                mainHandler.post(() -> {
                    if (gen == generation) listener.onState("WS弹幕已连接");
                });
            }

            @Override public void onMessage(WebSocket ws, String text) {
                if (gen != generation) return;
                List<LiveItem> items = collectDanmakuItems(text);
                if (items.isEmpty()) return;
                mainHandler.post(() -> {
                    for (LiveItem it : items) {
                        if (gen != generation) break;
                        listener.onDanmaku(it.content, it.mode, it.color);
                    }
                });
            }

            @Override public void onFailure(WebSocket ws, Throwable t, Response response) {
                mainHandler.post(() -> {
                    if (gen != generation || webSocket != ws) return;
                    webSocket = null;
                    currentUrl = null;
                    shutdownClient();
                    listener.onState("WS弹幕连接异常");
                });
            }

            @Override public void onClosed(WebSocket ws, int code, String reason) {
                mainHandler.post(() -> {
                    if (gen != generation || webSocket != ws) return;
                    webSocket = null;
                    currentUrl = null;
                    shutdownClient();
                });
            }
        });
    }

    public void close() {
        generation++;
        WebSocket ws = webSocket;
        webSocket = null;
        currentUrl = null;
        if (ws != null) {
            try { ws.close(1000, null); } catch (Throwable ignored) {}
        }
        shutdownClient();
    }

    private OkHttpClient client() {
        if (client == null) {
            client = new OkHttpClient.Builder()
                    .connectionPool(new okhttp3.ConnectionPool(
                            1, 1, TimeUnit.MINUTES))
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(0, TimeUnit.MILLISECONDS)
                    .pingInterval(30, TimeUnit.SECONDS)
                    .build();
        }
        return client;
    }

    /** 关调度线程池+连接池：只关 WebSocket 的话 OkHttp 的线程一直活着，
     *  换集/退页/关弹幕都回收不掉（32 位线程和栈都金贵）。 */
    private void shutdownClient() {
        OkHttpClient c = client;
        client = null;
        if (c == null) return;
        try { c.dispatcher().executorService().shutdown(); }
        catch (Throwable ignored) {}
        try { c.connectionPool().evictAll(); } catch (Throwable ignored) {}
    }

    // ---- 递归遍历并解码弹幕消息（照 A） ----

    private List<LiveItem> collectDanmakuItems(String raw) {
        List<LiveItem> out = new ArrayList<>();
        Object parsed = normalizeMessage(raw);
        if (parsed != null) {
            // 同一包里同一条常在 data/message/content 等多个键下重复出现，
            // 递归全收会一条变几条叠上屏；按内容+模式+颜色去重，
            // 同一对象子树也只走一遍。
            collect(parsed, out, 0, new HashSet<>(),
                    java.util.Collections.newSetFromMap(
                            new java.util.IdentityHashMap<>()));
        }
        return out;
    }

    private Object normalizeMessage(String raw) {
        String t = raw == null ? "" : raw.trim();
        if (t.isEmpty()) return null;
        char first = t.charAt(0);
        if (first != '{' && first != '[' && first != '"' && first != '\'') return t;
        try {
            return new JSONTokener(t).nextValue();
        } catch (Throwable e) {
            return t;
        }
    }

    private void collect(Object source, List<LiveItem> out, int depth,
                         Set<String> seen, Set<Object> visited) {
        if (depth > 8 || out.size() >= MAX_ITEMS_PER_MESSAGE
                || source == null) return;
        if (source instanceof JSONArray) {
            if (!visited.add(source)) return;
            JSONArray arr = (JSONArray) source;
            for (int i = 0; i < arr.length()
                    && out.size() < MAX_ITEMS_PER_MESSAGE; i++)
                collect(arr.opt(i), out, depth + 1, seen, visited);
        } else if (source instanceof String) {
            addItem(out, seen, item(((String) source).trim(), 1, 16777215));
        } else if (source instanceof JSONObject) {
            if (!visited.add(source)) return;
            JSONObject map = (JSONObject) source;
            LiveItem direct = buildFromMap(map);
            if (direct != null) addItem(out, seen, direct);
            String[] childKeys = {"data", "list", "items", "danmakus", "danmaku_list",
                    "messages", "message", "payload", "body", "msg", "content"};
            for (String key : childKeys) {
                if (out.size() >= MAX_ITEMS_PER_MESSAGE) break;
                if (!map.has(key)) continue;
                Object child = map.opt(key);
                if (direct != null && child instanceof String
                        && (key.equals("message") || key.equals("body")
                        || key.equals("msg") || key.equals("content"))) continue;
                collect(child, out, depth + 1, seen, visited);
            }
        }
    }

    private void addItem(List<LiveItem> out, Set<String> seen, LiveItem it) {
        if (it == null || it.content == null) return;
        String text = it.content.trim();
        if (text.isEmpty()) return;
        if (text.length() > MAX_TEXT_LENGTH)
            text = text.substring(0, MAX_TEXT_LENGTH);
        it.content = text;
        // 模式 6/7（逆向/定位）弹幕层按滚动画，归一成 1 去重口径一致
        if (it.mode != 4 && it.mode != 5) it.mode = 1;
        if (!seen.add(it.mode + "\n" + it.color + "\n" + text)) return;
        if (out.size() < MAX_ITEMS_PER_MESSAGE) out.add(it);
    }

    private LiveItem buildFromMap(JSONObject map) {
        String content = extractText(map);
        if (content == null || content.trim().isEmpty()) return null;
        Integer mode = readInt(map, new String[]{"mode", "type", "position"});
        Integer color = readColor(map, new String[]{"color", "colour", "textColor"});
        int m = mode == null ? 1 : mode;
        if (m != 4 && m != 5 && m != 6 && m != 7) m = 1;
        return item(content.trim(), m, color == null ? 16777215 : color);
    }

    private LiveItem item(String content, int mode, int color) {
        LiveItem it = new LiveItem();
        it.content = content;
        it.mode = mode;
        it.color = color;
        return it;
    }

    private String extractText(JSONObject map) {
        String[] keys = {"content", "text", "msg", "message", "danmaku", "body",
                "textContent", "name"};
        for (String k : keys) {
            Object v = map.opt(k);
            if (v instanceof String && !((String) v).trim().isEmpty()) return (String) v;
        }
        return null;
    }

    private Integer readInt(JSONObject map, String[] keys) {
        for (String k : keys) {
            Object v = map.opt(k);
            if (v instanceof Number) return ((Number) v).intValue();
            if (v instanceof String) {
                try { return Integer.parseInt(((String) v).trim()); }
                catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }

    private Integer readColor(JSONObject map, String[] keys) {
        for (String k : keys) {
            Object v = map.opt(k);
            if (v instanceof Number) return ((Number) v).intValue();
            if (v instanceof String) {
                String t = ((String) v).trim();
                if (t.isEmpty()) continue;
                try {
                    if (t.startsWith("#")) return Integer.parseInt(t.substring(1), 16);
                    if (t.startsWith("0x") || t.startsWith("0X"))
                        return Integer.parseInt(t.substring(2), 16);
                    return Integer.parseInt(t);
                } catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }
}
