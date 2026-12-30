package com.yingshiche.player;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;

import org.json.JSONObject;

import java.util.Map;

/**
 * 播放器总管（按默影视 PlayerManager 行为重写，哥哥定差异）：
 * 内核 EXO/IJK/MPV/System 手动选；删自动跳——失败先同地址
 * 瞬时重试不超过 2 次，再停当前内核/当前线路分类报错；
 * 手动刷新必须重新解析，不复用死地址。
 */
public final class PlayerManager {

    public static final int MAX_SAME_ADDRESS_RETRY = 2;

    private PlayerManager() {}

    public static PlayerEngine createEngine(Context context,
                                            PlayerEngine.Type type) {
        switch (type) {
            case MPV: return new MpvEngine(context);
            case IJK: return new IjkEngine(context);
            case SYSTEM: return new SystemEngine(context);
            case EXO:
            default:
                throw new IllegalArgumentException(
                        "EXO 在详情页内播放，不走独立引擎页");
        }
    }

    /** 手动切内核：只带已解析 url+headers+进度进独立页。 */
    public static void launchEngine(Activity activity, PlayerEngine.Type type,
                                    String url, Map<String, String> headers,
                                    long positionMs, String title) {
        Intent intent = new Intent(activity, EngineActivity.class);
        intent.putExtra(EngineActivity.EXTRA_ENGINE, type.name());
        intent.putExtra(EngineActivity.EXTRA_URL, url == null ? "" : url);
        intent.putExtra(EngineActivity.EXTRA_POSITION, positionMs);
        intent.putExtra(EngineActivity.EXTRA_TITLE, title == null ? "" : title);
        try {
            JSONObject obj = new JSONObject();
            if (headers != null)
                for (Map.Entry<String, String> e : headers.entrySet())
                    obj.put(e.getKey(), e.getValue());
            intent.putExtra(EngineActivity.EXTRA_HEADERS, obj.toString());
        } catch (Throwable ignored) {}
        activity.startActivity(intent);
    }

    /**
     * 失败分类：瞬时网络类才允许同地址重试（不超过 2 次），
     * 其余（404/403/解码/容器）停当前报错。返回 true=可重试。
     */
    public static boolean shouldRetrySameAddress(int errorCode,
                                                 int alreadyRetried) {
        if (alreadyRetried >= MAX_SAME_ADDRESS_RETRY) return false;
        // media3 PlaybackException 瞬时类：网络连接失败/超时/IO 未指定
        switch (errorCode) {
            case 2000: // ERROR_CODE_IO_UNSPECIFIED
            case 2001: // ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
            case 2002: // ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
            case 2005: // ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE 不重试
                return errorCode != 2005;
            default:
                return false;
        }
    }

    public static String errorMessage(int errorCode, String errorCodeName) {
        String category;
        switch (errorCode) {
            case 2004: category = "地址不存在（404）"; break;
            case 2003: category = "地址被拒绝（403）"; break;
            case 2001:
            case 2002: category = "网络连接失败"; break;
            default:
                if (errorCode >= 3000 && errorCode < 4000)
                    category = "容器/格式不支持";
                else if (errorCode >= 4000 && errorCode < 5000)
                    category = "解码失败";
                else
                    category = errorCodeName == null ? "播放失败" : errorCodeName;
                break;
        }
        return category + "，已停在当前线路，可按刷新重新解析或手动换线路/内核";
    }
}
