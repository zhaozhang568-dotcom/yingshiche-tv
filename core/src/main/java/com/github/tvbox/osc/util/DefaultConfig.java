package com.github.tvbox.osc.util;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.text.TextUtils;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.bean.MovieSort;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.server.ControlManager;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * @author pj567
 * @date :2020/12/21
 * @description:
 */
public class DefaultConfig {

    public static List<MovieSort.SortData> adjustSort(String sourceKey, List<MovieSort.SortData> list, boolean withMy) {
        List<MovieSort.SortData> data = new ArrayList<>();
        if (sourceKey != null && list != null) {
            SourceBean sb = ApiConfig.get().getSource(sourceKey);
            if (sb == null || sb.getCategories() == null) {
                for (MovieSort.SortData sortData : list) {
                    if (sortData.filters == null)
                        sortData.filters = new ArrayList<>();
                    data.add(sortData);
                }
                if (withMy)
                    data.add(0, new MovieSort.SortData("my0", "主页"));
                Collections.sort(data);
                return data;
            }
            ArrayList<String> categories = sb.getCategories();
            if (!categories.isEmpty()) {
                for (String cate : categories) {
                    for (MovieSort.SortData sortData : list) {
                        if (sortData.name.equals(cate)) {
                            if (sortData.filters == null)
                                sortData.filters = new ArrayList<>();
                            data.add(sortData);
                        }
                    }
                }
            } else {
                for (MovieSort.SortData sortData : list) {
                    if (sortData.filters == null)
                        sortData.filters = new ArrayList<>();
                    data.add(sortData);
                }
            }
        }
        if (withMy)
            data.add(0, new MovieSort.SortData("my0", "主页"));
        Collections.sort(data);
        return data;
    }

    public static int getAppVersionCode(Context mContext) {
        //包管理操作管理类
        PackageManager pm = mContext.getPackageManager();
        try {
            PackageInfo packageInfo = pm.getPackageInfo(mContext.getPackageName(), 0);
            return packageInfo.versionCode;
        } catch (PackageManager.NameNotFoundException e) {
            e.printStackTrace();
        }
        return -1;
    }

    public static String getAppVersionName(Context mContext) {
        //包管理操作管理类
        PackageManager pm = mContext.getPackageManager();
        try {
            PackageInfo packageInfo = pm.getPackageInfo(mContext.getPackageName(), 0);
            return packageInfo.versionName;
        } catch (PackageManager.NameNotFoundException e) {
            e.printStackTrace();
        }
        return "";
    }

    /**
     * 后缀
     *
     * @param name
     * @return
     */
    public static String getFileSuffix(String name) {
        if (TextUtils.isEmpty(name)) {
            return "";
        }
        int endP = name.lastIndexOf(".");
        return endP > -1 ? name.substring(endP) : "";
    }

    /**
     * 获取文件的前缀
     *
     * @param fileName
     * @return
     */
    public static String getFilePrefixName(String fileName) {
        if (TextUtils.isEmpty(fileName)) {
            return "";
        }
        int start = fileName.lastIndexOf(".");
        return start > -1 ? fileName.substring(0, start) : fileName;
    }

    private static final Pattern snifferMatch = Pattern.compile(
            "http((?!http).){12,}?\\.(m3u8|mp4|flv|avi|mkv|rm|wmv|mpg|m4a|mp3|aac|mpd)\\?.*|" +
            "http((?!http).){12,}\\.(m3u8|mp4|flv|avi|mkv|rm|wmv|mpg|m4a|mp3|aac|mpd)|" +
            "http((?!http).)*?video/tos*|" +
            "http((?!http).){20,}?/m3u8\\?pt=m3u8.*|" +
            "http((?!http).)*?default\\.ixigua\\.com/.*|" +
            "http((?!http).)*?dycdn-tos\\.pstatp[^\\?]*|" +
            "http.*?/player/m3u8play\\.php\\?url=.*|" +
            "http.*?/player/.*?[pP]lay\\.php\\?url=.*|" +
            "http.*?/playlist/m3u8/\\?vid=.*|" +
            "http.*?\\.php\\?type=m3u8&.*|" +
            "http.*?/download.aspx\\?.*|" +
            "http.*?/api/up_api.php\\?.*|" +
            "https.*?\\.66yk\\.cn.*|" +
            "http((?!http).)*?netease\\.com/file/.*"
    );
    public static boolean isVideoFormat(String url) {
        Uri uri = Uri.parse(url);
        String path = uri.getPath();
        if (TextUtils.isEmpty(path)) {
            return false;
        }
        if (snifferMatch.matcher(url).find()) return true;
        return false;
    }


    public static String safeJsonString(JsonObject obj, String key, String defaultVal) {
        try {
            if (obj.has(key)){
                return obj.get(key).isJsonObject() || obj.get(key).isJsonArray()?obj.get(key).toString().trim():obj.getAsJsonPrimitive(key).getAsString().trim();
            }
            else
                return defaultVal;
        } catch (Throwable th) {
        }
        return defaultVal;
    }

    public static int safeJsonInt(JsonObject obj, String key, int defaultVal) {
        try {
            if (obj.has(key))
                return obj.getAsJsonPrimitive(key).getAsInt();
            else
                return defaultVal;
        } catch (Throwable th) {
        }
        return defaultVal;
    }

    public static ArrayList<String> safeJsonStringList(JsonObject obj, String key) {
        ArrayList<String> result = new ArrayList<>();
        try {
            if (obj.has(key)) {
                if (obj.get(key).isJsonObject()) {
                    result.add(obj.get(key).getAsString());
                } else {
                    for (JsonElement opt : obj.getAsJsonArray(key)) {
                        result.add(opt.getAsString());
                    }
                }
            }
        } catch (Throwable th) {
        }
        return result;
    }

    /**
     * 照 FeiPlay 壳子 1.6.4 原样：只认 proxy:// 换本壳代理（9978）。
     * 聚合解析写死的 http://127.0.0.1:12360/proxy?do=... 原样不动——
     * 12360 不是本壳代理，是 jar 自己 startGoProxy 起的 Go 代理口，
     * do=tencent 一类动作只有它认。换成 9978 等于送错门：
     * 本壳 proxyLocal 转 jar Proxy.proxy 不认 do= 回 404（run91-94 实证）。
     * 作者已确认 jar 没限制，不是包名白名单。
     */
    public static String checkReplaceProxy(String urlOri) {
        if (urlOri == null) return null;
        if (urlOri.startsWith("proxy://"))
            return urlOri.replace("proxy://", ControlManager.get().getAddress(true) + "proxy?");
        return urlOri;
    }

    /** 本地代理地址的端口（诊断用，取不到回 -1）。 */
    public static int localProxyPort(String url) {
        if (url == null) return -1;
        java.util.regex.Matcher m = LOCAL_PROXY.matcher(url);
        if (!m.matches()) return -1;
        String portStr = m.group(1);
        if (portStr == null || portStr.isEmpty()) return 80;
        try { return Integer.parseInt(portStr); } catch (Throwable th) { return -1; }
    }

    /** 本机端口探活（诊断用，250ms 超时不缓存）：只能后台线程调，
     *  主线程 socket 会被系统拦出假阴性。探活只记诊断、不改地址——
     *  旧口径探活判死就换 9978，正是把活着的 12360 掐掉的来源之一。 */
    public static boolean probeLocalPort(int port) {
        if (port <= 0) return false;
        java.net.Socket socket = null;
        try {
            socket = new java.net.Socket();
            socket.connect(new java.net.InetSocketAddress("127.0.0.1", port), 250);
            return socket.isConnected();
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (socket != null) try { socket.close(); } catch (Throwable ignored) {}
        }
    }

    private static final Pattern LOCAL_PROXY = Pattern.compile(
            "https?://(?:127\\.0\\.0\\.1|localhost)(?::(\\d+))?/proxy\\?(.*)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** 是否本机代理地址（proxy:// 或写死端口的 127.0.0.1/localhost /proxy?）。 */
    public static boolean isLocalProxy(String url) {
        return url != null && (url.startsWith("proxy://") || LOCAL_PROXY.matcher(url).matches());
    }

    /**
     * 空壳本机代理：本地代理地址里没有真地址参数（h/u/url），
     * 只有 do/vid/kind 一类动作参数。这是聚合解析（4K官解等）回的
     * jar Go 代理动作地址（12360），照壳子原样直接喂播放器，
     * jar 代理自己出流——不能丢弃、不能换端口。带 h/u/url 的
     * 本地代理是真地址，不在此列。本判定只剩诊断/分类用途。
     */
    public static boolean isEmptyShellLocalProxy(String url) {
        if (!isLocalProxy(url)) return false;
        try {
            String query = url.startsWith("proxy://")
                    ? url.substring("proxy://".length())
                    : Uri.parse(url).getEncodedQuery();
            if (TextUtils.isEmpty(query)) return true;
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                String name = eq > 0 ? pair.substring(0, eq) : pair;
                String value = eq > 0 ? pair.substring(eq + 1) : "";
                if (("h".equals(name) || "u".equals(name) || "url".equals(name))
                        && !value.isEmpty())
                    return false;
            }
            return true;
        } catch (Throwable th) {
            return false;
        }
    }

    private static final List<String> NO_AD_KEYWORDS = Arrays.asList(
            "tx", "youku", "qq","qiyi", "letv", "leshi","sohu", "mgtv", "bilibili", "imgo","优酷", "芒果", "腾讯", "奇艺"
    );

    public static boolean noAd(String flag) {
        if (flag == null || flag.isEmpty()) return false;
        for (String keyword : NO_AD_KEYWORDS) {
            if (flag.equals(keyword) || flag.contains(keyword)) {
                return true;
            }
        }
        return false;
    }
}