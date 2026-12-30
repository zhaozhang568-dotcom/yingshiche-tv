package com.yingshiche.mobileplayer;

import java.util.HashSet;
import java.util.Set;

/**
 * 失败恢复链（照手机端 PlayerSession 逻辑抽取，TV 回调适配）：
 * MPV 播本地代理失败先重新解析、仍失败切 EXO；
 * 自动换内核只在 EXO/MPV 间轮换，IJK 不自动（原生库在部分
 * 电视上崩进程，留手动）；内核都试过再换线路；都试过停报错。
 * 黑屏检测 TV 不做（手机端 PlayerSession 本就对 TV 关闭）。
 * 注意：此链含自动换内核/换线，与此前 TV「删自动跳」口径不同，
 * 按哥哥最新规矩整套搬手机正常逻辑。
 */
public final class TvPlayerSession {

    public static final int ENGINE_IJK = 1;
    public static final int ENGINE_EXO = 2;
    public static final int ENGINE_MPV = 3;

    public enum Action { REPARSE, SWITCH_MPV, SWITCH_EXO, NEXT_LINE, STOP }

    private final Set<Integer> triedEngines = new HashSet<>();
    private final Set<Integer> triedLines = new HashSet<>();
    private int mpvRecoveryStage = 0;

    public void resetEpisode() {
        triedEngines.clear();
        triedLines.clear();
        mpvRecoveryStage = 0;
    }

    public void markEngineTried(int engine) { triedEngines.add(engine); }
    public boolean engineTried(int engine) { return triedEngines.contains(engine); }
    public void markLineTried(int line) { triedLines.add(line); }
    public boolean lineTried(int line) { return triedLines.contains(line); }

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

    /**
     * 当前内核播放失败后的下一步。
     * @param engine 当前内核（1 IJK / 2 EXO / 3 MPV）
     * @param url 当前播放地址
     * @param hasNextLine 是否还有未试线路
     */
    public Action onFailure(int engine, String url, boolean hasNextLine) {
        triedEngines.add(engine);
        // MPV 本地代理：先重解析拿新链接，仍失败切 EXO（手机端 recoverMpvLoopback）
        if (engine == ENGINE_MPV && isLoopbackUrl(url)) {
            if (mpvRecoveryStage == 0) {
                mpvRecoveryStage = 1;
                return Action.REPARSE;
            }
            if (mpvRecoveryStage < 2 && !triedEngines.contains(ENGINE_EXO)) {
                mpvRecoveryStage = 2;
                return Action.SWITCH_EXO;
            }
        }
        // EXO/MPV 轮换（IJK 不自动）
        if (engine == ENGINE_EXO && !triedEngines.contains(ENGINE_MPV))
            return Action.SWITCH_MPV;
        if (engine == ENGINE_MPV && !triedEngines.contains(ENGINE_EXO))
            return Action.SWITCH_EXO;
        if (hasNextLine) return Action.NEXT_LINE;
        return Action.STOP;
    }
}
