package com.yingshiche.nativeui;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.util.ApiLinkCrypto;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.HistoryHelper;
import com.orhanobut.hawk.Hawk;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;

/**
 * 影视车内部登录（与手机端 InternalAuth 同键同口径）：填账号即进，
 * 保存后生成「影视车」接口并设为当前使用，不做服务器校验。
 * 密码与登录链接落盘加密（ApiLinkCrypto，与旧版同 Keystore 别名，
 * 覆盖升级可直接解密）；扫码同步的旧明文键读时迁移并删除。
 */
final class YscLogin {
    private static final String KEY_USER = "internalLoginUser";
    private static final String KEY_PASS = "internalLoginPass";
    private static final String KEY_IMEI = "internalLoginImei";
    private static final String KEY_OK = "internalLoginOk";
    private static final String KEY_URL = "internalLoginUrl";
    private static final String KEY_VERIFIED_HASHES = "ysc_verified_url_hashes";
    private static final String API_NAME = "影视车";

    private YscLogin() {}

    static String savedUser() {
        String user = Hawk.get(KEY_USER, "");
        if (user == null || user.trim().isEmpty())
            user = Hawk.get("ysc_login_user", "");
        return user == null ? "" : user.trim();
    }

    static String savedPass() {
        String pass = ApiLinkCrypto.decryptSecret(Hawk.get(KEY_PASS, ""));
        if (pass == null || pass.isEmpty())
            pass = Hawk.get("ysc_login_pass", "");
        return pass == null ? "" : pass;
    }

    static String savedImei() {
        String imei = Hawk.get(KEY_IMEI, "");
        return imei == null ? "" : imei.trim();
    }

    /** 旧版当前接口链接加密落盘，TV 原生 ApiConfig 直读明文，启动时迁移。
     *  接口线路表与接口历史里的含凭证地址一律加密落盘，存量明文在此迁移；
     *  界面显示另行打码，不露账号密码。 */
    static void migrateApiUrl() {
        String raw = Hawk.get(HawkConfig.API_URL, "");
        if (raw != null && ApiLinkCrypto.isEncrypted(raw)) {
            String plain = ApiLinkCrypto.decryptFromStorage(raw);
            if (!plain.isEmpty()) Hawk.put(HawkConfig.API_URL, plain);
        }
        ArrayList<String> saved = Hawk.get(HawkConfig.API_LINE_LIST,
                new ArrayList<String>());
        if (saved != null && !saved.isEmpty()) {
            ArrayList<String> lines = new ArrayList<>();
            for (String line : saved) {
                if (line == null || line.trim().isEmpty()) continue;
                lines.add(canonicalApiLine(line));
            }
            // 已是规范形态（含已加密行）原样保留，不重加密、不写盘。
            if (!lines.equals(saved)) Hawk.put(HawkConfig.API_LINE_LIST, lines);
        }
        ArrayList<String> hist = Hawk.get(HawkConfig.API_HISTORY,
                new ArrayList<String>());
        if (hist != null && !hist.isEmpty()) {
            ArrayList<String> migrated = new ArrayList<>();
            for (String item : hist) {
                if (item == null || item.trim().isEmpty()) continue;
                int split = item.indexOf('\t');
                migrated.add(split >= 0 ? canonicalApiLine(item)
                        : ApiLinkCrypto.isEncrypted(item.trim())
                                ? item
                                : ApiLinkCrypto.encryptForStorage(
                                        HistoryHelper.getApiLineUrl(item)));
            }
            if (!migrated.equals(hist)) Hawk.put(HawkConfig.API_HISTORY, migrated);
        }
    }

    /** 接口行已规范（名字不露凭证、敏感地址已加密）就原样保留，
     *  避免每次启动把敏感行重新加密一遍并整表写盘。 */
    private static String canonicalApiLine(String line) {
        int split = line.indexOf('\t');
        if (split < 0) {
            return HistoryHelper.buildApiLine(
                    HistoryHelper.getApiLineName(line),
                    HistoryHelper.getApiLineUrl(line));
        }
        String name = line.substring(0, split);
        String stored = line.substring(split + 1).trim();
        if (!name.trim().isEmpty() && !ApiLinkCrypto.isSensitive(name)
                && (ApiLinkCrypto.isEncrypted(stored)
                        || !ApiLinkCrypto.isSensitive(stored))) {
            return line;
        }
        return HistoryHelper.buildApiLine(name,
                HistoryHelper.getApiLineUrl(line));
    }

    /** 登录生成的「影视车」接口地址（验证账号用，与手机端 loginUrl 同口径）。 */
    static String loginUrl() {
        String url = ApiLinkCrypto.decryptSecret(Hawk.get(KEY_URL, ""));
        if (url != null && !url.isEmpty()) return url;
        String user = savedUser(), pass = savedPass(), imei = savedImei();
        if (!user.isEmpty() && !pass.isEmpty() && imei.length() == 5)
            return buildLoginUrl(user, pass, imei);
        return "";
    }

    /**
     * 接口只验证一次：验证成功的接口地址只存 md5 摘要落盘（不含
     * 账号密码），重启、每次启动、再进设置都不重复验证；换账号
     * 地址变了、或退出登录清掉摘要后，才再验证一次。多个接口
     * 各记各的，切换接口不会把登录接口的已验证状态冲掉。
     */
    static boolean isVerifiedOnce(String url) {
        if (url == null || url.trim().isEmpty()) return false;
        ArrayList<String> hashes = Hawk.get(KEY_VERIFIED_HASHES,
                new ArrayList<String>());
        return hashes != null && hashes.contains(md5(url.trim()));
    }

    static void markVerifiedOnce(String url) {
        if (url == null || url.trim().isEmpty()
                || isVerifiedOnce(url)) return;
        ArrayList<String> hashes = Hawk.get(KEY_VERIFIED_HASHES,
                new ArrayList<String>());
        if (hashes == null) hashes = new ArrayList<>();
        hashes.add(md5(url.trim()));
        while (hashes.size() > 20) hashes.remove(0);
        Hawk.put(KEY_VERIFIED_HASHES, hashes);
    }

    static void clearVerifiedOnce(String url) {
        if (url == null || url.trim().isEmpty()) return;
        ArrayList<String> hashes = Hawk.get(KEY_VERIFIED_HASHES,
                new ArrayList<String>());
        if (hashes != null && hashes.remove(md5(url.trim())))
            Hawk.put(KEY_VERIFIED_HASHES, hashes);
    }

    static boolean isLoggedIn() {
        return Hawk.get(KEY_OK, false)
                && !savedUser().isEmpty()
                && !savedPass().isEmpty()
                && savedImei().length() == 5;
    }

    /** 扫码同步账号：先存为预填（加密），imei 已填过则直接完成登录。 */
    static boolean saveFromQr(String user, String pass) {
        if (user == null || user.trim().isEmpty()
                || pass == null || pass.isEmpty()) return false;
        Hawk.put(KEY_USER, user.trim());
        Hawk.put(KEY_PASS, ApiLinkCrypto.encryptSecret(pass));
        Hawk.delete("ysc_login_pass");
        String imei = savedImei();
        if (imei.length() == 5) {
            save(user.trim(), pass, imei);
            return true;
        }
        return false;
    }

    /** 退出登录（与手机端 InternalAuth.clear 同口径并清接口）：
     * 删账号/密码/imei/登录链接与旧明文键，移除「影视车」接口行；
     * 当前接口正是登录接口时切到剩余第一条（没有则清空），
     * 置强制刷新标记，回首页由登录检测重新弹登录框。 */
    static void logout() {
        String loginUrl = ApiLinkCrypto.decryptSecret(Hawk.get(KEY_URL, ""));
        if (loginUrl == null || loginUrl.isEmpty()) {
            String user = savedUser(), pass = savedPass(), imei = savedImei();
            if (!user.isEmpty() && !pass.isEmpty() && imei.length() == 5)
                loginUrl = buildLoginUrl(user, pass, imei);
            else loginUrl = "";
        }
        Hawk.delete(KEY_USER);
        Hawk.delete(KEY_PASS);
        Hawk.delete(KEY_IMEI);
        Hawk.delete(KEY_OK);
        Hawk.delete(KEY_URL);
        // 退出登录清掉这个账号的已验证摘要，重新登录再验证一次
        if (loginUrl.isEmpty()) Hawk.delete(KEY_VERIFIED_HASHES);
        else clearVerifiedOnce(loginUrl);
        Hawk.delete("ysc_login_user");
        Hawk.delete("ysc_login_pass");
        ArrayList<String> saved = Hawk.get(HawkConfig.API_LINE_LIST,
                new ArrayList<String>());
        ArrayList<String> lines = new ArrayList<>();
        for (String line : saved) {
            if (line == null || line.trim().isEmpty()) continue;
            if (API_NAME.equals(HistoryHelper.getApiLineName(line))) continue;
            lines.add(HistoryHelper.buildApiLine(
                    HistoryHelper.getApiLineName(line),
                    HistoryHelper.getApiLineUrl(line)));
        }
        Hawk.put(HawkConfig.API_LINE_LIST, lines);
        String current = Hawk.get(HawkConfig.API_URL, "");
        if (current == null) current = "";
        current = ApiLinkCrypto.decryptFromStorage(current.trim());
        if (!loginUrl.isEmpty() && loginUrl.equals(current)) {
            String next = lines.isEmpty() ? ""
                    : HistoryHelper.getApiLineUrl(lines.get(0));
            ApiConfig.noteApiSwitch(current, next);
            if (ApiConfig.isNodeConfigUrl(current)) ApiConfig.invalidateNode(current);
            Hawk.put(HawkConfig.API_URL, next);
            Hawk.put(HawkConfig.HOME_API,
                    next.isEmpty() ? "" : Hawk.get("api_home_" + md5(next), ""));
            if (!next.isEmpty()) HistoryHelper.setApiHistory(next);
        }
        Hawk.put("ysc_force_refresh_pending", true);
    }

    static void save(String user, String pass, String imei) {
        Hawk.put(KEY_USER, user);
        Hawk.put(KEY_PASS, ApiLinkCrypto.encryptSecret(pass));
        Hawk.put(KEY_IMEI, imei);
        Hawk.put(KEY_OK, true);
        Hawk.delete("ysc_login_pass");
        String url = buildLoginUrl(user, pass, imei);
        Hawk.put(KEY_URL, ApiLinkCrypto.encryptSecret(url));
        ensureApiLine(url);
    }

    private static String buildLoginUrl(String user, String pass, String imei) {
        try {
            return "https://vip.115yun.cc/login.php?username="
                    + URLEncoder.encode(user, "UTF-8")
                    + "&password=" + URLEncoder.encode(pass, "UTF-8")
                    + "&imei=" + URLEncoder.encode(imei, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    /** 生成「影视车」接口设为当前使用，其他接口原样保留，不产生重复条目。 */
    private static void ensureApiLine(String url) {
        ArrayList<String> saved = Hawk.get(HawkConfig.API_LINE_LIST,
                new ArrayList<String>());
        ArrayList<String> lines = new ArrayList<>();
        for (String line : saved) {
            if (line == null || line.trim().isEmpty()) continue;
            lines.add(HistoryHelper.buildApiLine(
                    HistoryHelper.getApiLineName(line),
                    HistoryHelper.getApiLineUrl(line)));
        }
        String line = HistoryHelper.buildApiLine(API_NAME, url);
        int index = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (API_NAME.equals(HistoryHelper.getApiLineName(lines.get(i)))) {
                index = i;
                break;
            }
        }
        if (index >= 0) {
            lines.set(index, line);
            for (int i = lines.size() - 1; i >= 0; i--) {
                if (i != index && API_NAME.equals(
                        HistoryHelper.getApiLineName(lines.get(i))))
                    lines.remove(i);
            }
        } else {
            lines.removeIf(l -> url.equals(HistoryHelper.getApiLineUrl(l)));
            lines.add(line);
        }
        Hawk.put(HawkConfig.API_LINE_LIST, lines);
        String previous = Hawk.get(HawkConfig.API_URL, "");
        if (previous == null) previous = "";
        previous = ApiLinkCrypto.decryptFromStorage(previous.trim());
        if (!previous.equals(url)) {
            if (!previous.isEmpty())
                Hawk.put("api_home_" + md5(previous),
                        Hawk.get(HawkConfig.HOME_API, ""));
            Hawk.put(HawkConfig.HOME_API, Hawk.get("api_home_" + md5(url), ""));
            ApiConfig.noteApiSwitch(previous, url);
            if (ApiConfig.isNodeConfigUrl(previous)) ApiConfig.invalidateNode(previous);
            Hawk.put(HawkConfig.API_URL, url);
            HistoryHelper.setApiHistory(url);
        }
    }

    private static String md5(String text) {
        try {
            byte[] bytes = MessageDigest.getInstance("MD5")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : bytes) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}
