package com.github.tvbox.osc.mobile.bootstrap;

/**
 * TV 端无插件机制：能力检查改直连库存在性（类在包内即有）。
 * Node 运行时随包内置；media3/ijk/mpv 三内核随包。
 */
public final class CapabilityBootstrap {
    private CapabilityBootstrap() {}

    public static boolean hasCapability(String name) {
        if (name == null) return false;
        switch (name) {
            case "node":
                return true;
            case "media3":
                return classExists("xyz.doikki.videoplayer.exo.ExoMediaSourceHelper");
            case "ijk":
                return classExists("xyz.doikki.videoplayer.ijk.IjkPlayer");
            case "mpv":
                return classExists("xyz.doikki.videoplayer.mpv.MpvPlayer")
                        && classExists("dev.jdtech.mpv.MPVLib");
            default:
                return false;
        }
    }

    private static boolean classExists(String className) {
        try {
            Class.forName(className, false,
                    CapabilityBootstrap.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static String libraryPath(String name) { return null; }
}
