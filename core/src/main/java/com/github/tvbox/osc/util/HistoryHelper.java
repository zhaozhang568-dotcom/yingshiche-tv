package com.github.tvbox.osc.util;

import com.orhanobut.hawk.Hawk;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

public class HistoryHelper {
    private static final Integer[] hisNumArray = {30,50,100};
    private static final String API_LINE_SPLIT = "\t";

    public static String getHistoryNumName(int index){
        Integer value = getHisNum(index);
        return value + "条";
    }

    public static int getHisNum(int index){
        Integer value = null;
        if(index>=0 && index < hisNumArray.length){
            value = hisNumArray[index];
        }else{
            value = hisNumArray[0];
        }
        return value;
    }

    public static void setSearchHistory(String title){
        // 读取历史记录
        ArrayList<String> history = Hawk.get(HawkConfig.SEARCH_HISTORY, new ArrayList<String>());
        history.remove(title);
        history.add(0, title);
        // 保证最多只保留 30 条，超过的就删除最后一条
        if (history.size() > 30) {
            history.remove(history.size() - 1);
        }
        Hawk.put(HawkConfig.SEARCH_HISTORY, history);
    }

    public static void clearSearchHistory(){
        Hawk.put(HawkConfig.SEARCH_HISTORY, new ArrayList<String>());
    }

    public static void setLiveApiHistory(String value){
        ArrayList<String> history = Hawk.get(HawkConfig.LIVE_API_HISTORY, new ArrayList<String>());
        if (!history.contains(value)) {
            history.add(0, value);
        }
        if (history.size() > 30) {
            history.remove(30);
        }
        Hawk.put(HawkConfig.LIVE_API_HISTORY, history);
    }

    public static void setApiHistory(String value){
        if (value == null || value.trim().isEmpty()) return;
        String plain = ApiLinkCrypto.decryptFromStorage(value.trim());
        ArrayList<String> history = Hawk.get(HawkConfig.API_HISTORY, new ArrayList<String>());
        // 历史里含凭证的接口地址加密落盘；存量明文顺手迁移，去重按解密后比对
        ArrayList<String> migrated = new ArrayList<>();
        for (String item : history) {
            if (item == null || item.trim().isEmpty()) continue;
            String itemUrl = getApiLineUrl(item);
            if (plain.equals(itemUrl)) continue;
            int split = item.indexOf(API_LINE_SPLIT);
            migrated.add(split >= 0
                    ? buildApiLine(item.substring(0, split), itemUrl)
                    : ApiLinkCrypto.encryptForStorage(itemUrl));
        }
        migrated.add(0, ApiLinkCrypto.encryptForStorage(plain));
        while (migrated.size() > 30) migrated.remove(migrated.size() - 1);
        Hawk.put(HawkConfig.API_HISTORY, migrated);
    }

    public static String buildApiLine(String name, String url) {
        String lineName = name == null ? "" : name.trim();
        String lineUrl = url == null ? "" : url.trim();
        if (lineName.isEmpty() || ApiLinkCrypto.isSensitive(lineName)) {
            // 名字不能就是含凭证的地址本身，否则接口行标题会露明文
            lineName = ApiLinkCrypto.isSensitive(lineUrl) ? "影视车" : lineUrl;
        }
        return lineName + API_LINE_SPLIT + ApiLinkCrypto.encryptForStorage(lineUrl);
    }

    public static String getApiLineName(String value) {
        if (value == null) return "";
        int splitIndex = value.indexOf(API_LINE_SPLIT);
        String name = splitIndex >= 0 ? value.substring(0, splitIndex) : value;
        return name.trim();
    }

    public static String getApiLineUrl(String value) {
        if (value == null) return "";
        int splitIndex = value.indexOf(API_LINE_SPLIT);
        String url = splitIndex >= 0 ? value.substring(splitIndex + API_LINE_SPLIT.length()) : value;
        return ApiLinkCrypto.decryptFromStorage(url.trim());
    }

    /** Importing a collection must not erase manually saved or previously imported interfaces. */
    public static ArrayList<String> mergeApiLines(List<String> saved, List<String> imported) {
        LinkedHashMap<String, String> lines = new LinkedHashMap<>();
        for (List<String> group : java.util.Arrays.asList(saved, imported)) {
            for (String line : group) {
                String url = getApiLineUrl(line);
                if (!url.isEmpty() && !lines.containsKey(url)) lines.put(url, line);
            }
        }
        return new ArrayList<>(lines.values());
    }

    public static boolean isApiLineUrl(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        String trimUrl = url.trim();
        ArrayList<String> apiLines = Hawk.get(HawkConfig.API_LINE_LIST, new ArrayList<String>());
        for (String apiLine : apiLines) {
            if (trimUrl.equals(getApiLineUrl(apiLine))) {
                return true;
            }
        }
        return false;
    }

    public static boolean isApiLineSource(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        String source = Hawk.get(HawkConfig.API_LINE_SOURCE, "");
        return url.trim().equals(source);
    }

    public static boolean isApiLineHistory(String url) {
        return isApiLineSource(url) || isApiLineUrl(url);
    }

    public static void clearApiLineList() {
        Hawk.put(HawkConfig.API_LINE_LIST, new ArrayList<String>());
        Hawk.put(HawkConfig.API_LINE_SOURCE, "");
    }
}
