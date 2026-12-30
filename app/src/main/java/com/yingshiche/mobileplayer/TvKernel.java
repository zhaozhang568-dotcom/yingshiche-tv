package com.yingshiche.mobileplayer;

import android.app.Activity;
import android.content.Intent;

import org.json.JSONObject;

import java.util.Map;

/**
 * 内核入口：EXO 默认在详情页内播；MPV/IJK 手动进独立页
 * （遥控可达），失败恢复链自动切入时也走同一页。
 */
public final class TvKernel {

    public enum Type { EXO, IJK, MPV }

    private TvKernel() {}

    public static void launch(Activity activity, Type type, String url,
                              Map<String, String> headers, long positionMs,
                              String title, boolean autoFallback,
                              int requestCode) {
        Intent intent = new Intent(activity, TvEngineActivity.class);
        intent.putExtra(TvEngineActivity.EXTRA_ENGINE, type.name());
        intent.putExtra(TvEngineActivity.EXTRA_URL, url == null ? "" : url);
        intent.putExtra(TvEngineActivity.EXTRA_POSITION, positionMs);
        intent.putExtra(TvEngineActivity.EXTRA_TITLE, title == null ? "" : title);
        intent.putExtra(TvEngineActivity.EXTRA_AUTO_FALLBACK, autoFallback);
        try {
            JSONObject obj = new JSONObject();
            if (headers != null)
                for (Map.Entry<String, String> e : headers.entrySet())
                    obj.put(e.getKey(), e.getValue());
            intent.putExtra(TvEngineActivity.EXTRA_HEADERS, obj.toString());
        } catch (Throwable ignored) {}
        if (requestCode >= 0) activity.startActivityForResult(intent, requestCode);
        else activity.startActivity(intent);
    }
}
