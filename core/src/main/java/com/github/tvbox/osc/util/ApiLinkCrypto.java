package com.github.tvbox.osc.util;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 影视车内部接口链接（含账号/密码/imei）的存储加密。
 * 落盘一律 AES-GCM（Android Keystore 托管密钥），使用时解密；
 * 界面显示打码。旧明文数据读时原样返回，下次写入自动迁移为密文。
 */
public class ApiLinkCrypto {
    private static final String PREFIX = "enc:v1:";
    private static final String KEY_ALIAS = "yingshiche_api_link";
    public static final String MASK = "影视车内部接口 •••";

    /** 含登录凭证的接口链接才加密/打码，普通接口不受影响：
     *  影视车内部登录链接，或地址里带账号/密码/imei 等凭证参数的。 */
    public static boolean isSensitive(String url) {
        if (url == null) return false;
        if (url.contains("vip.115yun.cc/login.php")) return true;
        String u = url.toLowerCase(java.util.Locale.ROOT);
        return u.contains("password=") || u.contains("passwd=")
                || u.contains("pwd=") || u.contains("imei=")
                || (u.contains("username=") && u.contains("login"));
    }

    public static boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    /** 存储前加密（仅敏感链接）；已加密或非敏感原样返回。 */
    public static String encryptForStorage(String url) {
        if (url == null || url.isEmpty() || isEncrypted(url) || !isSensitive(url)) return url;
        return encryptSecret(url);
    }

    /** 读取后解密；旧明文原样返回（兼容迁移）。 */
    public static String decryptFromStorage(String value) {
        if (!isEncrypted(value)) return value == null ? "" : value;
        return decryptSecret(value);
    }

    /** 界面显示：敏感链接打码（不露账号密码），其余原样。
     *  入参是接口名且本身就是敏感链接时同样打码。 */
    public static String maskForDisplay(String url) {
        if (url == null) return "";
        if (isEncrypted(url)) return MASK;
        return isSensitive(url) ? MASK : url;
    }

    /** 强制加密任意敏感文本（如登录密码、登录链接）。失败回退明文，保证可用。 */
    public static String encryptSecret(String plain) {
        if (plain == null || plain.isEmpty() || isEncrypted(plain)) return plain;
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return PREFIX + Base64.encodeToString(iv, Base64.NO_WRAP)
                    + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
        } catch (Exception e) {
            return plain;
        }
    }

    /** 解密 encryptSecret 的产物；非密文（旧明文）原样返回。 */
    public static String decryptSecret(String value) {
        if (!isEncrypted(value)) return value == null ? "" : value;
        try {
            String[] parts = value.substring(PREFIX.length()).split(":", 2);
            byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            byte[] ct = Base64.decode(parts[1], Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }
}
