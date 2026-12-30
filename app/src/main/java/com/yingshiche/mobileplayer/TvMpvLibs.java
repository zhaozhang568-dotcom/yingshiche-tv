package com.yingshiche.mobileplayer;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * MPV 隔离库加载（TV 既有方案保留）：改名隔离库整套同目录
 * （assets/mpv-libs/<abi>，libmv/libmw），释放到 app_mpv-libs
 * 后按固定顺序绝对路径加载，双架构 arm64-v8a + armeabi-v7a；
 * 包装库 libplayer.so 由 MPVLib 自载，依赖靠这里预加载。
 * 不与 EXO 的 libav/libsw 同名抢库、无 pickFirst。
 * 播放逻辑本身走手机端 MpvPlayer（含 HlsRelay 本地中继）。
 */
public final class TvMpvLibs {

    private static final String[] LOAD_ORDER = {
            "libm++_shared.so",
            "libmvutil.so",
            "libmwresample.so",
            "libmwscale.so",
            "libmvcodec.so",
            "libmvformat.so",
            "libmvfilter.so",
            "libmvdevice.so",
            "libmpv.so",
    };

    private static volatile boolean libsLoaded;
    private static volatile String loadError = "";

    private TvMpvLibs() {}

    public static String loadError() { return loadError; }

    public static synchronized boolean ensureLoaded(Context context) {
        if (libsLoaded) return true;
        String abi = null;
        if (Build.SUPPORTED_ABIS != null) {
            for (String candidate : Build.SUPPORTED_ABIS) {
                if ("arm64-v8a".equals(candidate)
                        || "armeabi-v7a".equals(candidate)) {
                    abi = candidate;
                    break;
                }
            }
        }
        if (abi == null) {
            loadError = "本机架构不支持 MPV 内核";
            return false;
        }
        try {
            File dir = new File(context.getDir("mpv-libs", Context.MODE_PRIVATE), abi);
            if (!dir.exists() && !dir.mkdirs()) {
                loadError = "MPV 库目录建不出来";
                return false;
            }
            for (String lib : LOAD_ORDER)
                extract(context, "mpv-libs/" + abi + "/" + lib, new File(dir, lib));
            for (String lib : LOAD_ORDER)
                System.load(new File(dir, lib).getAbsolutePath());
            libsLoaded = true;
            loadError = "";
            return true;
        } catch (Throwable t) {
            loadError = "MPV 库加载失败：" + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " " + t.getMessage());
            return false;
        }
    }

    private static void extract(Context context, String asset, File out)
            throws Exception {
        try (InputStream in = context.getAssets().open(asset)) {
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) all.write(buf, 0, n);
            byte[] bytes = all.toByteArray();
            if (out.isFile() && out.length() == bytes.length) return;
            File tmp = new File(out.getParentFile(), out.getName() + ".tmp");
            try (OutputStream os = new FileOutputStream(tmp)) {
                os.write(bytes);
            }
            if (!tmp.renameTo(out)) {
                try (OutputStream os = new FileOutputStream(out)) {
                    os.write(bytes);
                }
                tmp.delete();
            }
        }
    }
}
