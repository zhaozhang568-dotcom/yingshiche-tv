package com.yingshiche.player;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Map;

import dev.jdtech.mpv.MPVLib;

/**
 * MPV 内核（按默影视 MPVLib 行为重写）：
 * 改名隔离库整套同目录（assets/mpv-libs/<abi>，libmv*/libmw*），
 * 释放到 app_mpv-libs 后按固定顺序绝对路径加载，双架构
 * arm64-v8a + armeabi-v7a；包装库 libplayer.so 由 MPVLib 自载，
 * 依赖靠这里预加载。不与 EXO 的 libav*/libsw* 同名抢库。
 * 失败停当前内核报错，不自动跳其他内核。
 */
public final class MpvEngine implements PlayerEngine,
        MPVLib.EventObserver, MPVLib.LogObserver {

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

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MPVLib mpv;
    private Listener listener;
    private String url = "";
    private Map<String, String> headers;
    private boolean playing;
    private boolean prepared;

    public MpvEngine(Context context) {
        appContext = context.getApplicationContext();
    }

    public static String loadError() { return loadError; }

    public static synchronized boolean ensureLibsLoaded(Context context) {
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

    @Override public Type type() { return Type.MPV; }

    @Override public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Override public void attachSurface(Surface surface, int width, int height) {
        ensureMpv();
        if (mpv != null && surface != null) {
            try {
                mpv.attachSurface(surface);
                mpv.setPropertyString("android-surface-size", width + "x" + height);
            } catch (Throwable ignored) {}
        }
    }

    @Override public void detachSurface() {
        if (mpv != null) {
            try { mpv.detachSurface(); } catch (Throwable ignored) {}
        }
    }

    @Override public void setDataSource(String url, Map<String, String> headers) {
        this.url = url == null ? "" : url;
        this.headers = PlaySpec.finalizeHeaders(headers);
    }

    @Override public void prepare() {
        if (!ensureLibsLoaded(appContext)) {
            error(loadError);
            return;
        }
        ensureMpv();
        if (mpv == null) {
            error("MPV 内核初始化失败");
            return;
        }
        try {
            String ua = PlaySpec.PLAYBACK_UA;
            String referer = "";
            StringBuilder fields = new StringBuilder();
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey().equalsIgnoreCase("User-Agent")) ua = e.getValue();
                    else if (e.getKey().equalsIgnoreCase("Referer")) referer = e.getValue();
                    else if (!e.getKey().equalsIgnoreCase(PlaySpec.HEADER_FORMAT)) {
                        if (fields.length() > 0) fields.append(',');
                        fields.append(e.getKey()).append(": ").append(e.getValue());
                    }
                }
            }
            mpv.setPropertyString("user-agent", ua);
            mpv.setPropertyString("referrer", referer);
            mpv.setPropertyString("http-header-fields", fields.toString());
            String format = ExoEngine.guessFormat(url, headers);
            mpv.setPropertyString("demuxer-lavf-format",
                    "hls".equals(format) ? "hls" : "");
            mpv.setPropertyBoolean("pause", false);
            mpv.command(new String[]{"loadfile", url, "replace"});
            prepared = true;
        } catch (Throwable t) {
            error("MPV 起播失败：" + t.getMessage());
        }
    }

    private void ensureMpv() {
        if (mpv != null) return;
        if (!ensureLibsLoaded(appContext)) return;
        try {
            mpv = MPVLib.create(appContext);
            mpv.setOptionString("vo", "gpu");
            mpv.setOptionString("gpu-context", "android");
            mpv.setOptionString("opengl-es", "yes");
            mpv.setOptionString("force-window", "no");
            mpv.setOptionString("hwdec", "mediacodec");
            mpv.setOptionString("idle", "yes");
            mpv.setOptionString("keep-open", "no");
            mpv.setOptionString("cache", "yes");
            mpv.setOptionString("ao", "audiotrack,opensles");
            mpv.init();
            mpv.addObserver(this);
            mpv.addLogObserver(this);
            mpv.requestLogMessages("warn");
            mpv.observeProperty("pause", 3);
            mpv.observeProperty("duration", 5);
        } catch (Throwable t) {
            mpv = null;
            loadError = "MPV 初始化失败：" + t.getMessage();
        }
    }

    @Override public void play() {
        if (mpv != null) {
            mpv.setPropertyBoolean("pause", false);
            playing = true;
        }
    }

    @Override public void pause() {
        if (mpv != null) {
            mpv.setPropertyBoolean("pause", true);
            playing = false;
        }
    }

    @Override public void stop() {
        if (mpv != null) {
            try { mpv.command(new String[]{"stop"}); } catch (Throwable ignored) {}
        }
        playing = false;
    }

    @Override public void release() {
        if (mpv != null) {
            try {
                mpv.detachSurface();
                mpv.destroy();
            } catch (Throwable ignored) {}
            mpv = null;
        }
        playing = false;
        prepared = false;
    }

    @Override public void seekTo(long positionMs) {
        if (mpv != null) {
            try {
                mpv.command(new String[]{"seek",
                        String.valueOf(Math.max(0, positionMs) / 1000.0),
                        "absolute+exact"});
            } catch (Throwable ignored) {}
        }
    }

    @Override public long positionMs() {
        if (mpv == null) return 0;
        try {
            Double pos = mpv.getPropertyDouble("time-pos");
            return pos == null ? 0 : (long) (pos * 1000);
        } catch (Throwable ignored) { return 0; }
    }

    @Override public long durationMs() {
        if (mpv == null) return 0;
        try {
            Double duration = mpv.getPropertyDouble("duration");
            return duration == null ? 0 : (long) (duration * 1000);
        } catch (Throwable ignored) { return 0; }
    }

    @Override public boolean isPlaying() { return playing && prepared; }

    private void error(String message) {
        main.post(() -> {
            if (listener != null) listener.onError(message);
        });
    }

    // MPVLib.EventObserver
    @Override public void eventProperty(String property, long value) {}
    @Override public void eventProperty(String property, boolean value) {
        if ("pause".equals(property)) playing = !value;
    }
    @Override public void event(int eventId) {
        // MPV_EVENT_FILE_LOADED=8, MPV_EVENT_END_FILE=7
        if (eventId == 8) {
            playing = true;
            main.post(() -> {
                if (listener != null) listener.onPrepared();
            });
        } else if (eventId == 7) {
            playing = false;
            main.post(() -> {
                if (listener != null) listener.onEnded();
            });
        }
    }

    // MPVLib.LogObserver
    @Override public void logMessage(String prefix, int level, String text) {}
}
