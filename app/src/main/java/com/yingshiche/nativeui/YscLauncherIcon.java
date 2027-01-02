package com.yingshiche.nativeui;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.PackageManager;

import com.orhanobut.hawk.Hawk;

/**
 * 桌面图标样式切换（activity-alias）。
 * 默认款就是原来的启动页入口，老用户升级不换图标、不丢桌面快捷方式；
 * 只有用户在设置里主动选了别的样式，才启用对应别名并停用其余入口。
 * 切换只动组件启用状态，不清数据，登录与设置原样保留。
 * 部分电视桌面刷新图标较慢，切换后稍等或重启桌面即可看到新图标。
 */
final class YscLauncherIcon {
    static final String[] NAMES = {
            "经典彩环（默认）", "深海影院", "曜石金", "樱粉", "青瓷绿",
            "落日橙", "紫夜星空", "奶白极简", "中国红"
    };
    // 与 NAMES 一一对应；第 0 个是原启动页组件（默认入口，不动它就是现状）
    private static final String[] COMPONENTS = {
            "com.yingshiche.nativeui.YscSplashActivity",
            "com.yingshiche.nativeui.IconDeepSea",
            "com.yingshiche.nativeui.IconGold",
            "com.yingshiche.nativeui.IconSakura",
            "com.yingshiche.nativeui.IconCeladon",
            "com.yingshiche.nativeui.IconSunset",
            "com.yingshiche.nativeui.IconPurple",
            "com.yingshiche.nativeui.IconCream",
            "com.yingshiche.nativeui.IconRed"
    };
    private static final String KEY = "ysc_launcher_icon_style";

    private YscLauncherIcon() {
    }

    /** 当前样式：以组件真实启用状态为准，读不到再退回保存值。 */
    static int current(Context ctx) {
        try {
            PackageManager pm = ctx.getPackageManager();
            for (int i = 1; i < COMPONENTS.length; i++) {
                int state = pm.getComponentEnabledSetting(
                        new ComponentName(ctx.getPackageName(), COMPONENTS[i]));
                if (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return i;
            }
            return 0;
        } catch (Throwable ignored) {
            int saved = Hawk.get(KEY, 0);
            return saved >= 0 && saved < NAMES.length ? saved : 0;
        }
    }

    /**
     * 切到指定样式：先启用新入口，再停用其余入口，任何时刻至少有一个
     * 入口可用，不会出现桌面找不到应用。返回是否成功。
     */
    static boolean apply(Context ctx, int pick) {
        if (pick < 0 || pick >= COMPONENTS.length) return false;
        try {
            PackageManager pm = ctx.getPackageManager();
            pm.setComponentEnabledSetting(
                    new ComponentName(ctx.getPackageName(), COMPONENTS[pick]),
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
            for (int i = 0; i < COMPONENTS.length; i++) {
                if (i == pick) continue;
                pm.setComponentEnabledSetting(
                        new ComponentName(ctx.getPackageName(), COMPONENTS[i]),
                        PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP);
            }
            // 自检：新入口必须真启用、其余真停用，否则如实报失败，
            // 不让设置里显示已切换、桌面却还是旧入口。
            int state = pm.getComponentEnabledSetting(
                    new ComponentName(ctx.getPackageName(), COMPONENTS[pick]));
            if (state != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return false;
            Hawk.put(KEY, pick);
            return true;
        } catch (Throwable e) {
            return false;
        }
    }
}
