package com.feiplay.nativeui;

import android.content.Context;

import com.orhanobut.hawk.Hawk;

import java.io.File;
import java.io.FileWriter;
import java.util.Locale;

import xyz.doikki.videoplayer.mpv.MpvPlayer;

/**
 * LUT 调色（与手机端 LutGrading 同口径）：内置风格 电影/鲜艳/暖色/冷色/黑白，
 * 强度可调。TV 是 SurfaceView，RenderEffect 染不到视频，统一走 MPV lut3d
 * 完整滤镜：内置风格按色彩矩阵生成 .cube 挂载；自定义 cube（ysc_lut_path
 * 指向已导入文件）直接挂载。滤镜挂不上不假报，播放照常。
 */
final class YscLut {
    private YscLut() {}

    static final String[] STYLE_KEYS = {"off", "film", "vivid", "warm", "cool", "bw", "custom"};
    static final String[] STYLE_NAMES = {"关闭", "电影", "鲜艳", "暖色", "冷色", "黑白", "自定义"};

    static String style() {
        String s = Prefs.str("ysc_lut_style", "off");
        for (String k : STYLE_KEYS) if (k.equals(s)) return s;
        return "off";
    }

    static float intensity() {
        try {
            Object v = Hawk.get("ysc_lut_intensity", null);
            if (v instanceof Number) {
                float f = ((Number) v).floatValue();
                return Math.max(0f, Math.min(1f, f));
            }
        } catch (Throwable ignored) {}
        return 1f;
    }

    static String label() {
        String s = style();
        if ("custom".equals(s)) {
            String n = Prefs.str("ysc_lut_name", "");
            if (!n.isEmpty()) return n;
        }
        for (int i = 0; i < STYLE_KEYS.length; i++)
            if (STYLE_KEYS[i].equals(s)) return STYLE_NAMES[i];
        return "关闭";
    }

    private static float[] sat(float s) {
        float r = 0.213f, g = 0.715f, b = 0.072f;
        return new float[]{
                r + (1 - r) * s, g - g * s, b - b * s, 0f, 0f,
                r - r * s, g + (1 - g) * s, b - b * s, 0f, 0f,
                r - r * s, g - g * s, b + (1 - b) * s, 0f, 0f,
                0f, 0f, 0f, 1f, 0f};
    }

    private static float[] mul(float[] a, float[] b) {
        float[] out = new float[20];
        for (int row = 0; row < 4; row++) for (int col = 0; col < 5; col++) {
            float v = col == 4 ? a[row * 5 + 4] : 0f;
            for (int k = 0; k < 4; k++) v += a[row * 5 + k] * b[k * 5 + col];
            out[row * 5 + col] = v;
        }
        return out;
    }

    private static float[] tint(float r, float g, float b, float lift) {
        return new float[]{r, 0f, 0f, 0f, lift, 0f, g, 0f, 0f, lift,
                0f, 0f, b, 0f, lift, 0f, 0f, 0f, 1f, 0f};
    }

    /** 与手机端 LutGrading.matrix 同数值，强度向单位矩阵插值。 */
    static float[] matrix(String style, float intensity) {
        float[] base;
        switch (style) {
            case "film": base = mul(tint(1.06f, 1.0f, 0.92f, 6f), sat(0.82f)); break;
            case "vivid": base = mul(tint(1.05f, 1.03f, 1.05f, 0f), sat(1.35f)); break;
            case "warm": base = tint(1.12f, 1.02f, 0.86f, 0f); break;
            case "cool": base = tint(0.88f, 0.98f, 1.14f, 0f); break;
            case "bw": base = sat(0f); break;
            default: return null;
        }
        float t = Math.max(0f, Math.min(1f, intensity));
        float[] out = new float[20];
        for (int i = 0; i < 20; i++) {
            float identity = i % 6 == 0 ? 1f : 0f;
            out[i] = identity + (base[i] - identity) * t;
        }
        return out;
    }

    /** 内置风格矩阵生成 17^3 .cube（R 最快，偏移列按 0..255 换算到 0..1）。 */
    private static File cubeFor(Context ctx, String style, float intensity) {
        float[] m = matrix(style, intensity);
        if (m == null) return null;
        try {
            File dir = new File(ctx.getFilesDir(), "luts");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File f = new File(dir, "ysc-" + style + "-" + Math.round(intensity * 100) + ".cube");
            if (f.exists() && f.length() > 0) return f;
            int size = 17;
            StringBuilder sb = new StringBuilder();
            sb.append("TITLE \"ysc-").append(style).append("\"\n");
            sb.append("LUT_3D_SIZE ").append(size).append('\n');
            sb.append("DOMAIN_MIN 0 0 0\nDOMAIN_MAX 1 1 1\n");
            for (int bi = 0; bi < size; bi++) for (int gi = 0; gi < size; gi++)
                for (int ri = 0; ri < size; ri++) {
                    float r = ri / (size - 1f), g = gi / (size - 1f), b = bi / (size - 1f);
                    float[] in = {r, g, b};
                    for (int c = 0; c < 3; c++) {
                        float v = m[c * 5] * in[0] + m[c * 5 + 1] * in[1] + m[c * 5 + 2] * in[2]
                                + m[c * 5 + 4] / 255f;
                        v = Math.max(0f, Math.min(1f, v));
                        sb.append(String.format(Locale.ROOT, "%.6f", v));
                        sb.append(c == 2 ? '\n' : ' ');
                    }
                }
            try (FileWriter w = new FileWriter(f)) { w.write(sb.toString()); }
            return f;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * 应用到 MPV 会话：先摘旧 @lut，再按当前设置挂 lut3d。
     * 命令发出不等于挂上，读 vf 链核对，没有 lut3d 就摘掉如实返回 false。
     */
    static boolean apply(Context ctx, MpvPlayer player) {
        if (player == null) return false;
        try {
            player.mpvCommand("vf", "remove", "@lut");
            String style = style();
            float intensity = intensity();
            if ("off".equals(style) || intensity <= 0f) return true;
            // lut3d是CPU逐帧滤镜且逼硬解回读拷贝，电视上4K/2K必冻帧只剩声音；
            // 超1080p不挂LUT保流畅，1080p及以下照常调色
            try {
                String w = player.mpvGetPropertyString("video-params/w");
                String h = player.mpvGetPropertyString("video-params/h");
                int vw = w == null ? 0 : Integer.parseInt(w.trim());
                int vh = h == null ? 0 : Integer.parseInt(h.trim());
                if (vw > 1920 || vh > 1080) return false;
            } catch (Throwable ignored) {}
            File cube;
            if ("custom".equals(style)) {
                String path = Prefs.str("ysc_lut_path", "");
                cube = path.isEmpty() ? null : new File(path);
                if (cube == null || !cube.exists()) return false;
            } else {
                cube = cubeFor(ctx, style, intensity);
                if (cube == null) return false;
            }
            String path = cube.getAbsolutePath().replace("'", "\\'");
            if (!player.mpvCommand("vf", "add", "@lut:lavfi=[lut3d=file='" + path + "']"))
                return false;
            String vf = player.mpvGetPropertyString("vf");
            if (vf == null || vf.contains("lut3d")) return true;
            player.mpvCommand("vf", "remove", "@lut");
            return false;
        } catch (Throwable e) {
            return false;
        }
    }
}
