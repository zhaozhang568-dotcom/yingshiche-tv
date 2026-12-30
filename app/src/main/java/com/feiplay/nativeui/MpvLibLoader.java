package com.feiplay.nativeui;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * MPV native libs isolated in one directory: renamed FFmpeg libs
 * (libmv and libmw series) plus libmpv and renamed C++ runtime are
 * extracted from assets/mpv-libs per ABI to app_mpv-libs per ABI and
 * loaded by absolute path in fixed order. No name clash with EXO
 * libav or libsw series. Wrapper libplayer.so stays in jniLibs and is
 * loaded by MPVLib itself; its dependencies are preloaded here.
 * ABIs: arm64-v8a and armeabi-v7a.
 */libmw*）+ libmpv + 改名 C++ 运行时 释放到
 * app_mpv-libs/<abi>/，按固定顺序绝对路径 System.load。
 * 与 EXO 的 libav、libsw 系列零同名，不抢库。包装库 libplayer.so
 * 在 jniLibs，由 MPVLib 自己 loadLibrary（其 libmpv/libmvcodec
 * 依赖已由本加载器预加载）。双架构：arm64-v8a / armeabi-v7a。
 */
final class MpvLibLoader {
    private static volatile boolean loaded;
    private static volatile String error = "";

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

    private MpvLibLoader() {}

    static String error() { return error; }

    static synchronized boolean ensureLoaded(Context context) {
        if (loaded) return true;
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
            error = "本机架构不支持 MPV 内核";
            return false;
        }
        try {
            File dir = new File(context.getDir("mpv-libs", Context.MODE_PRIVATE), abi);
            if (!dir.exists() && !dir.mkdirs()) {
                error = "MPV 库目录建不出来";
                return false;
            }
            for (String lib : LOAD_ORDER) {
                File out = new File(dir, lib);
                extract(context, "mpv-libs/" + abi + "/" + lib, out);
            }
            for (String lib : LOAD_ORDER) {
                System.load(new File(dir, lib).getAbsolutePath());
            }
            loaded = true;
            error = "";
            return true;
        } catch (Throwable t) {
            error = "MPV 库加载失败：" + t.getClass().getSimpleName()
                    + (t.getMessage() == null ? "" : " " + t.getMessage());
            return false;
        }
    }

    private static void extract(Context context, String asset, File out)
            throws Exception {
        // 资产长度与已释放文件一致就复用；不一致（升级换包）重写
        long assetLen;
        try (InputStream in = context.getAssets().open(asset)) {
            assetLen = 0;
            byte[] buf = new byte[16384];
            int n;
            // 先量长度再决定是否重写，避免每次进 MPV 都重抄几十 MB
            java.io.ByteArrayOutputStream all =
                    new java.io.ByteArrayOutputStream();
            while ((n = in.read(buf)) > 0) all.write(buf, 0, n);
            byte[] bytes = all.toByteArray();
            assetLen = bytes.length;
            if (out.isFile() && out.length() == assetLen) return;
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
