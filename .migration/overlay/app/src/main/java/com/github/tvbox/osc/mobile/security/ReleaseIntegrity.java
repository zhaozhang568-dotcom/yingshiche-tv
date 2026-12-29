package com.github.tvbox.osc.mobile.security;

/** TV 端签名完整性由系统安装器保证，运行时不额外拦截 Node。 */
public final class ReleaseIntegrity {
    private ReleaseIntegrity() {}
    public static void requireCapability(String name) {}
}
