package com.seekstars.muselauncher;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 代理凭据加密：只加密代理地址里的账密部分（整条 proxy 字符串），落盘时以
 * {@code ENC1:<base64(iv || ciphertext+tag)>} 形式存放，内存里仍是明文
 * （ProxyHelper / 测活 / 下载都需要明文拼代理）。
 *
 * 密钥：Android Keystore（AndroidKeyStore）里的 AES/GCM 密钥，别名
 * {@code muse-launcher-proxy-key}，应用卸载即丢，备份文件带不走密钥，
 * 所以加密值只在本机有效 —— 这正是想要的：导出的备份默认也不含凭据。
 *
 * 加密时让 Cipher/AndroidKeyStore 自动生成随机 12 字节 IV（{@code cipher.init(ENCRYPT_MODE, key)}
 * 后通过 {@code cipher.getIV()} 取回），避免触发 AndroidKeyStore 在
 * {@code setRandomizedEncryptionRequired(true)} 下拒绝外部传入 IV 的异常。
 */
public class ProxyCrypto {

    static final String PREFIX = "ENC1:";
    private static final String KEY_ALIAS = "muse-launcher-proxy-key";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final int IV_BYTES = 12;

    /** 密钥来源：生产用 Keystore，测试用内存密钥。 */
    public interface KeyProvider {
        SecretKey getOrCreateKey() throws Exception;
    }

    /** 默认：Android Keystore 里的 AES 密钥（不存在则生成，进程内缓存避免反复走硬件 TEE IPC）。 */
    public static final class KeystoreKeyProvider implements KeyProvider {
        private static volatile SecretKey cachedKey;

        @Override
        public SecretKey getOrCreateKey() throws Exception {
            SecretKey hit = cachedKey;
            if (hit != null) return hit;
            synchronized (KeystoreKeyProvider.class) {
                if (cachedKey != null) return cachedKey;
                KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
                ks.load(null);
                if (ks.containsAlias(KEY_ALIAS)) {
                    java.security.Key key = ks.getKey(KEY_ALIAS, null);
                    if (key instanceof SecretKey) {
                        cachedKey = (SecretKey) key;
                        return cachedKey;
                    }
                }
                KeyGenerator gen = KeyGenerator.getInstance(
                        "AES", ANDROID_KEYSTORE);
                android.security.keystore.KeyGenParameterSpec spec =
                        new android.security.keystore.KeyGenParameterSpec.Builder(
                                KEY_ALIAS,
                                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
                                        | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                                .setEncryptionPaddings(
                                        android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                                .setRandomizedEncryptionRequired(true)
                                .build();
                gen.init(spec);
                cachedKey = gen.generateKey();
                return cachedKey;
            }
        }
    }

    /** 测试用：进程内内存密钥（不落地），只测加解密逻辑本身。 */
    public static final class MemoryKeyProvider implements KeyProvider {
        private final SecretKey key;

        public MemoryKeyProvider() throws Exception {
            KeyGenerator gen = KeyGenerator.getInstance("AES");
            gen.init(256, new SecureRandom());
            key = gen.generateKey();
        }

        @Override
        public SecretKey getOrCreateKey() {
            return key;
        }
    }

    private final KeyProvider keyProvider;

    public ProxyCrypto() {
        this(new KeystoreKeyProvider());
    }

    /** 测试构造：注入密钥来源。 */
    public ProxyCrypto(KeyProvider keyProvider) {
        this.keyProvider = keyProvider;
    }

    /** 加密整条 proxy 字符串；失败返回 null。 */
    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) return null;
        try {
            SecretKey key = keyProvider.getOrCreateKey();
            if (key == null) return null;
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length != IV_BYTES) {
                iv = new byte[IV_BYTES];
                new SecureRandom().nextBytes(iv);
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            }
            byte[] cipherText = cipher.doFinal(
                    plaintext.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[IV_BYTES + cipherText.length];
            System.arraycopy(iv, 0, out, 0, IV_BYTES);
            System.arraycopy(cipherText, 0, out, IV_BYTES, cipherText.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            return null;
        }
    }

    /** 解密 {@code ENC1:...} 密文；格式不对或失败返回 null。 */
    public String decrypt(String token) {
        if (token == null || !token.startsWith(PREFIX)) return null;
        try {
            byte[] data = Base64.getDecoder().decode(token.substring(PREFIX.length()));
            if (data.length <= IV_BYTES) return null;
            SecretKey key = keyProvider.getOrCreateKey();
            if (key == null) return null;
            byte[] iv = new byte[IV_BYTES];
            System.arraycopy(data, 0, iv, 0, IV_BYTES);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plain = cipher.doFinal(data, IV_BYTES, data.length - IV_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    static boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    /** 代理地址里是否带敏感凭据（user:pass@ / user@ 或 vless/trojan/ss/hy2/vmess/tuic/singbox 节点）。 */
    static boolean hasCredentials(String proxy) {
        if (proxy == null || proxy.trim().isEmpty()) return false;
        if (ProxyUriParser.isBridgeProtocol(proxy)) return true;
        int at = proxy.indexOf('@');
        if (at < 0) return false;
        int scheme = proxy.indexOf("://");
        String head = scheme >= 0 ? proxy.substring(scheme + 3, at) : proxy.substring(0, at);
        return !head.isEmpty();
    }
}
