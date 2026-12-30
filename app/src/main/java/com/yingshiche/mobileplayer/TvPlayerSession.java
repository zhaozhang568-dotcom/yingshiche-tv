package com.yingshiche.mobileplayer;

/**
 * TV 失败口径（哥哥早定删自动跳）：失败停当前线路当前内核，
 * 分类报错，手动换内核/线路/刷新。不自动切 MPV/IJK/System，
 * 不自动换源/线路，不自动重新解析，避免失败死循环。
 */
public final class TvPlayerSession {

    public static final int ENGINE_IJK = 1;
    public static final int ENGINE_EXO = 2;
    public static final int ENGINE_MPV = 3;

    public enum Action { STOP }

    public void resetEpisode() {}
    public void markEngineTried(int engine) {}
    public boolean engineTried(int engine) { return false; }
    public void markLineTried(int line) {}
    public boolean lineTried(int line) { return false; }

    public static boolean isLoopbackUrl(String url) {
        if (url == null) return false;
        try {
            String host = new java.net.URI(url).getHost();
            return "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)
                    || "::1".equals(host);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 任何内核失败都停当前，不自动跳。 */
    public Action onFailure(int engine, String url, boolean hasNextLine) {
        return Action.STOP;
    }
}
