package com.github.tvbox.osc.mobile.bootstrap;

/** TV 端 Node 运行时随包内置，不走插件能力包。 */
public final class CapabilityBootstrap {
    private CapabilityBootstrap() {}
    public static boolean hasCapability(String name) { return "node".equals(name); }
    public static String libraryPath(String name) { return null; }
}
