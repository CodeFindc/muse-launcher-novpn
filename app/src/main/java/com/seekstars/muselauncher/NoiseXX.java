package com.seekstars.muselauncher;

import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;
import org.bouncycastle.crypto.agreement.X25519Agreement;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Noise_XX_25519_AESGCM_SHA256，与网页 0dcbah224elen.js 的实现逐字节对齐：
 * - 空 prologue，协议名零填充到 32 字节后 MixHash(空)；
 * - 消息 1：e || payload（无密钥，payload 明文）；
 * - 消息 2：e || 加密的 s || 加密的 payload；消息 3：加密的 s || 加密的 payload；
 * - HKDF 两段输出，AES-GCM 128-bit tag，nonce = 0(4) || high(4,BE) || low(4,BE)。
 */
public final class NoiseXX {

    public static final int MAX_FRAME = 65535;
    private static final byte[] EMPTY = new byte[0];
    private static final String PROTOCOL = "Noise_XX_25519_AESGCM_SHA256";
    private static final SecureRandom RANDOM = new SecureRandom();

    public static final class CipherState {
        byte[] key;
        long nonce;
        boolean hasKey;
        private SecretKeySpec keySpec;
        private Cipher cipher;
        private final byte[] ivBuf = new byte[12];

        void initializeKey(byte[] k) {
            this.key = k == null ? null : Arrays.copyOf(k, k.length);
            this.nonce = 0;
            this.hasKey = this.key != null && this.key.length == 32;
            this.keySpec = this.hasKey ? new SecretKeySpec(this.key, "AES") : null;
            this.cipher = null;
        }

        private Cipher ensureCipher() throws Exception {
            if (cipher == null) {
                cipher = Cipher.getInstance("AES/GCM/NoPadding");
            }
            return cipher;
        }

        byte[] encryptWithAd(byte[] ad, byte[] plaintext) throws Exception {
            if (!hasKey) return plaintext;
            fillNonceBytes(nonce, ivBuf);
            Cipher c = ensureCipher();
            c.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(128, ivBuf));
            if (ad != null && ad.length > 0) c.updateAAD(ad);
            byte[] out = c.doFinal(plaintext);
            nonce++;
            return out;
        }

        byte[] decryptWithAd(byte[] ad, byte[] ciphertext) throws Exception {
            if (!hasKey) return ciphertext;
            fillNonceBytes(nonce, ivBuf);
            Cipher c = ensureCipher();
            c.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(128, ivBuf));
            if (ad != null && ad.length > 0) c.updateAAD(ad);
            byte[] out = c.doFinal(ciphertext);
            nonce++;
            return out;
        }
    }

    private static void fillNonceBytes(long n, byte[] iv) {
        iv[0] = 0;
        iv[1] = 0;
        iv[2] = 0;
        iv[3] = 0;
        long high = n >>> 32;
        long low = n & 0xffffffffL;
        iv[4] = (byte) (high >>> 24);
        iv[5] = (byte) (high >>> 16);
        iv[6] = (byte) (high >>> 8);
        iv[7] = (byte) high;
        iv[8] = (byte) (low >>> 24);
        iv[9] = (byte) (low >>> 16);
        iv[10] = (byte) (low >>> 8);
        iv[11] = (byte) low;
    }

    private static byte[] hmac(byte[] key, byte[] data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    private static byte[] sha256(byte[]... parts) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (byte[] p : parts) {
            if (p != null) md.update(p);
        }
        return md.digest();
    }

    /** 返回 HKDF 的两段输出（ck', k）。 */
    private static byte[][] hkdf2(byte[] chainingKey, byte[] input) throws Exception {
        byte[] temp = hmac(chainingKey, input);
        byte[] out1 = hmac(temp, new byte[]{1});
        byte[] out2 = hmac(temp, concat(out1, new byte[]{2}));
        byte[] ck = Arrays.copyOf(out1, 32);
        byte[] k = Arrays.copyOf(out2, 32);
        return new byte[][]{ck, k};
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static final class KeyPair {
        final X25519PrivateKeyParameters priv;
        final byte[] pub;

        KeyPair() {
            priv = new X25519PrivateKeyParameters(RANDOM);
            pub = priv.generatePublicKey().getEncoded();
        }
    }

    private static byte[] dh(X25519PrivateKeyParameters priv, byte[] remotePub) {
        X25519Agreement agreement = new X25519Agreement();
        agreement.init(priv);
        byte[] out = new byte[32];
        agreement.calculateAgreement(new X25519PublicKeyParameters(remotePub, 0), out, 0);
        return out;
    }

    private byte[] h;
    private byte[] ck;
    private CipherState cs;
    private KeyPair eph;
    private KeyPair localStatic;
    private byte[] remoteEph;
    private byte[] remoteStatic;

    public void initialize() throws Exception {
        byte[] name = PROTOCOL.getBytes(StandardCharsets.UTF_8);
        byte[] initial = new byte[32];
        System.arraycopy(name, 0, initial, 0, Math.min(name.length, 32));
        this.h = Arrays.copyOf(initial, 32);
        this.ck = Arrays.copyOf(initial, 32);
        this.cs = new CipherState();
        // MixHash(空 prologue)
        this.h = sha256(this.h, EMPTY);
    }

    private void mixHash(byte[] data) throws Exception {
        this.h = sha256(this.h, data);
    }

    private void mixKey(byte[] input) throws Exception {
        byte[][] out = hkdf2(this.ck, input);
        this.ck = out[0];
        this.cs = new CipherState();
        this.cs.initializeKey(out[1]);
    }

    private byte[] encryptAndHash(byte[] plaintext) throws Exception {
        byte[] ct = cs.encryptWithAd(this.h, plaintext);
        mixHash(ct);
        return ct;
    }

    private byte[] decryptAndHash(byte[] ciphertext) throws Exception {
        byte[] pt = cs.decryptWithAd(this.h, ciphertext);
        mixHash(ciphertext);
        return pt;
    }

    public byte[] writeMessage1(byte[] payload) throws Exception {
        this.eph = new KeyPair();
        mixHash(this.eph.pub);
        byte[] enc = encryptAndHash(payload == null ? EMPTY : payload);
        return concat(this.eph.pub, enc);
    }

    public byte[] readMessage2(byte[] message2) throws Exception {
        if (message2 == null || message2.length < 96) {
            throw new IllegalArgumentException("Noise message2 too short: " + (message2 == null ? 0 : message2.length));
        }
        int off = 0;
        byte[] remoteEph = Arrays.copyOfRange(message2, off, off + 32);
        off += 32;
        this.remoteEph = remoteEph;
        mixHash(remoteEph);
        mixKey(dh(this.eph.priv, remoteEph));
        byte[] encStatic = Arrays.copyOfRange(message2, off, off + 48);
        off += 48;
        this.remoteStatic = decryptAndHash(encStatic);
        if (this.remoteStatic == null || this.remoteStatic.length != 32) {
            throw new IllegalStateException("Noise server static key invalid");
        }
        mixKey(dh(this.eph.priv, this.remoteStatic));
        byte[] payloadCt = Arrays.copyOfRange(message2, off, message2.length);
        return decryptAndHash(payloadCt);
    }

    public byte[] writeMessage3(byte[] payload) throws Exception {
        this.localStatic = new KeyPair();
        byte[] encStatic = encryptAndHash(this.localStatic.pub);
        mixKey(dh(this.localStatic.priv, this.remoteEph));
        byte[] encPayload = encryptAndHash(payload == null ? EMPTY : payload);
        return concat(encStatic, encPayload);
    }

    /** 返回 [发送 CipherState, 接收 CipherState]。 */
    public CipherState[] split() throws Exception {
        byte[][] out = hkdf2(this.ck, EMPTY);
        CipherState send = new CipherState();
        CipherState recv = new CipherState();
        send.initializeKey(out[0]);
        recv.initializeKey(out[1]);
        return new CipherState[]{send, recv};
    }

    public static byte[] randomBytes(int count) {
        byte[] b = new byte[count];
        RANDOM.nextBytes(b);
        return b;
    }

    /** 供 NativeNoiseClient 使用的传输加解密接口。 */
    public static byte[] transportEncrypt(Object cipherState, byte[] plaintext) {
        try {
            return ((CipherState) cipherState).encryptWithAd(EMPTY, plaintext);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static byte[] transportDecrypt(Object cipherState, byte[] ciphertext) {
        try {
            return ((CipherState) cipherState).decryptWithAd(EMPTY, ciphertext);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
