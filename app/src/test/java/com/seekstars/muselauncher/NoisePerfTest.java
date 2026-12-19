package com.seekstars.muselauncher;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.*;

/** 验证 NoiseXX CipherState 复用优化与 HatchNativeChannel 连接池分桶键隔离。 */
public class NoisePerfTest {

    @Test
    public void cipherState_reuseMatchesStandardAesGcmAcrossManyChunks() throws Exception {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) (i * 7 + 3);

        NoiseXX.CipherState sender = new NoiseXX.CipherState();
        NoiseXX.CipherState receiver = new NoiseXX.CipherState();
        sender.initializeKey(key);
        receiver.initializeKey(key);

        byte[] ad = "noise-ad-test".getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < 64; i++) {
            byte[] plain = ("chunk-payload-" + i + "-" + "x".repeat(i * 17)).getBytes(StandardCharsets.UTF_8);
            byte[] ct = sender.encryptWithAd(ad, plain);
            assertEquals(plain.length + 16, ct.length);
            byte[] dec = receiver.decryptWithAd(ad, ct);
            assertArrayEquals("chunk #" + i + " mismatch", plain, dec);
        }
        assertEquals(64L, sender.nonce);
        assertEquals(64L, receiver.nonce);
    }

    @Test
    public void hatchPoolKey_isolatesByProxyJwtAndVm() {
        String k1 = HatchNativeChannel.computePoolKey("hatch.metaaivm.com", "vm-1", "http://127.0.0.1:7890", "jwtA", "n1");
        String k2 = HatchNativeChannel.computePoolKey("hatch.metaaivm.com", "vm-1", "http://127.0.0.1:7890", "jwtA", "n1");
        String kDiffProxy = HatchNativeChannel.computePoolKey("hatch.metaaivm.com", "vm-1", "socks5://127.0.0.1:7891", "jwtA", "n1");
        String kDiffJwt = HatchNativeChannel.computePoolKey("hatch.metaaivm.com", "vm-1", "http://127.0.0.1:7890", "jwtB", "n1");
        String kDiffVm = HatchNativeChannel.computePoolKey("hatch.metaaivm.com", "vm-2", "http://127.0.0.1:7890", "jwtA", "n1");

        assertEquals(k1, k2);
        assertNotEquals(k1, kDiffProxy);
        assertNotEquals(k1, kDiffJwt);
        assertNotEquals(k1, kDiffVm);
    }

    @Test
    public void autoCaptureScript_usesAdaptiveBackoffAndSkipsForcedInnerTextReflow() {
        String js = JarvisSessionStore.buildAutoCaptureScript();
        assertTrue(js.contains("document.hidden"));
        assertTrue(js.contains("adaptiveTick"));
        assertTrue(js.contains("attachVerticalDrag"));
        assertTrue(js.contains("applyGlassBarStyle"));
        // 默认 rescanNow 不再主动拉取网页所有 .js 源码
        assertFalse(js.contains("scanDomAndResources();scanScriptsForApis();"));
        // 不再使用强制回流的 document.body.innerText 全文切片
        assertFalse(js.contains("document.body.innerText)?document.body.innerText.slice(0,6000)"));
    }
}
