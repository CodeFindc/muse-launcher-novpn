package com.seekstars.muselauncher;

import org.junit.After;
import org.junit.Test;

import java.net.PasswordAuthentication;
import java.nio.charset.StandardCharsets;
import java.util.Collections;

import static org.junit.Assert.*;

/** 回归单元测试：覆盖安全与并发代码审查的全部核心修复项（P0/P1/P2）。 */
public class SecurityReviewFixesTest {

    @After
    public void tearDown() {
        ProxyAuthenticatorRegistry.clearForTests();
        HatchNativeChannel.evictIdleConnections(true);
    }

    @Test
    public void proxyAuthenticatorRegistry_isolatesMultipleHostsAndPortsWithoutClobbering() {
        ProxyAuthenticatorRegistry.register("Proxy-A.Example.COM", 1080, "userA", "passA");
        ProxyAuthenticatorRegistry.register("proxy-b.example.com", 7890, "userB", "passB");
        ProxyAuthenticatorRegistry.register("proxy-a.example.com", 1081, "userA2", "passA2");

        PasswordAuthentication pa1 = ProxyAuthenticatorRegistry.lookup("proxy-a.example.com", 1080);
        PasswordAuthentication pa2 = ProxyAuthenticatorRegistry.lookup("PROXY-B.example.com", 7890);
        PasswordAuthentication pa3 = ProxyAuthenticatorRegistry.lookup("proxy-a.example.com", 1081);

        assertNotNull(pa1);
        assertEquals("userA", pa1.getUserName());
        assertEquals("passA", new String(pa1.getPassword()));

        assertNotNull(pa2);
        assertEquals("userB", pa2.getUserName());
        assertEquals("passB", new String(pa2.getPassword()));

        assertNotNull(pa3);
        assertEquals("userA2", pa3.getUserName());
        assertEquals("passA2", new String(pa3.getPassword()));

        assertNull(ProxyAuthenticatorRegistry.lookup("unknown.host", 1080));
        assertNull(ProxyAuthenticatorRegistry.lookup("proxy-a.example.com", 9999));
    }

    @Test
    public void noiseCipherState_doesNotAdvanceNonceWhenDecryptFails() throws Exception {
        byte[] key = new byte[32];
        for (int i = 0; i < key.length; i++) key[i] = (byte) (i + 11);

        NoiseXX.CipherState sender = new NoiseXX.CipherState();
        NoiseXX.CipherState receiver = new NoiseXX.CipherState();
        sender.initializeKey(key);
        receiver.initializeKey(key);

        byte[] ad = "aad".getBytes(StandardCharsets.UTF_8);
        byte[] plain = "hello-noise".getBytes(StandardCharsets.UTF_8);
        byte[] validCt = sender.encryptWithAd(ad, plain);
        assertEquals(1L, sender.nonce);

        byte[] tampered = validCt.clone();
        tampered[0] ^= 0x55;
        boolean threw = false;
        try {
            receiver.decryptWithAd(ad, tampered);
        } catch (Exception expected) {
            threw = true;
        }
        assertTrue("tampered ciphertext must fail authentication", threw);
        assertEquals("receiver nonce must remain 0 after failed decrypt", 0L, receiver.nonce);

        // 重放原有效密文仍应正常解密且同步 nonce
        byte[] recovered = receiver.decryptWithAd(ad, validCt);
        assertArrayEquals(plain, recovered);
        assertEquals(1L, receiver.nonce);
    }

    @Test
    public void jarvisAutoCaptureHostAllowlist_blocksThirdPartyPoisoning() {
        assertTrue(JarvisSessionStore.isAllowedAutoCaptureHost("hatch.metaaivm.com"));
        assertTrue(JarvisSessionStore.isAllowedAutoCaptureHost("41ad16c5.metaaivm.com"));
        assertTrue(JarvisSessionStore.isAllowedAutoCaptureHost("vm-1.ecto1usercontent.com"));
        assertTrue(JarvisSessionStore.isAllowedAutoCaptureHost("x.metaaiusercontent.com"));
        assertTrue(JarvisSessionStore.isAllowedAutoCaptureHost("muse.ai"));
        assertTrue(JarvisSessionStore.isAllowedAutoCaptureHost("app.meta.ai"));

        assertFalse(JarvisSessionStore.isAllowedAutoCaptureHost("attacker.com"));
        assertFalse(JarvisSessionStore.isAllowedAutoCaptureHost("evil-muse.ai"));
        assertFalse(JarvisSessionStore.isAllowedAutoCaptureHost("muse.ai.attacker.com"));
        assertFalse(JarvisSessionStore.isAllowedAutoCaptureHost("metaaivm.com.evil.org"));
        assertFalse(JarvisSessionStore.isAllowedAutoCaptureHost(""));
        assertFalse(JarvisSessionStore.isAllowedAutoCaptureHost(null));

        assertNull(JarvisSessionStore.extractAutoCaptureBaseUrl("wss://attacker.com/gateway/x/ws"));
        assertNull(JarvisSessionStore.extractAutoCaptureBaseUrl("https://attacker.com/fs/list"));
        assertEquals("https://hatch.metaaivm.com/",
                JarvisSessionStore.extractAutoCaptureBaseUrl("wss://hatch.metaaivm.com/v1/noise?vm_id=abc"));
        assertEquals("https://vm-1.ecto1usercontent.com/u1/",
                JarvisSessionStore.extractAutoCaptureBaseUrl("https://vm-1.ecto1usercontent.com/u1/fs/upload"));
    }

    @Test
    public void autoCaptureScript_enforcesOriginAndFrameGuardsAndRemovesGlobalBridge() {
        String js = JarvisSessionStore.buildAutoCaptureScript();
        // 严格限定 muse.ai 顶层框架
        assertTrue(js.contains("window.self!==window.top"));
        assertTrue(js.contains("if(h!=='muse.ai'&&!h.endsWith('.muse.ai'))return;"));
        // 全面迁移到 __museNative.postMessage，不再引用全局 __museJarvisBridge 或同步分块注入
        assertTrue(js.contains("__museNative.postMessage"));
        assertTrue(js.contains("msg.ch='jarvis'"));
        assertFalse(js.contains("__museJarvisBridge"));
        assertFalse(js.contains("__museJarvisInjectNativeFiles"));
        // SSE 与大响应体排除 + metaaivm 拼写修复
        assertTrue(js.contains("event-stream"));
        assertTrue(js.contains("1048576"));
        assertFalse(js.contains("meta aivm"));
        assertTrue(js.contains("txt.indexOf('metaaivm')"));
        // 异步同源虚拟流上传与样式缓存
        assertTrue(js.contains("__museJarvisInjectVirtualFiles"));
        assertTrue(js.contains(JarvisSessionStore.VIRTUAL_WEB_UPLOAD_PREFIX));
        assertTrue(js.contains("cachedFabBottom"));
        assertTrue(js.contains("__mjStyledDark"));
        // replyProxy 文档绑定回传与单次 fin 保护
        assertTrue(js.contains("addEventListener('message'"));
        assertTrue(js.contains("jarvis_state:"));
        assertFalse(js.contains("window.__museJarvisApplySavedState"));
        assertTrue(js.contains("var done=false;"));
    }

    @Test
    public void vmIdentityHostAndVmId_rejectSandboxUserContentAndMalformedIds() {
        assertTrue(JarvisSessionStore.isAllowedVmIdentityHost("hatch.metaaivm.com"));
        assertTrue(JarvisSessionStore.isAllowedVmIdentityHost("41ad16c5.metaaivm.com"));
        assertTrue(JarvisSessionStore.isAllowedVmIdentityHost("muse.ai"));
        assertTrue(JarvisSessionStore.isAllowedVmIdentityHost("app.meta.ai"));
        // 内容预览沙箱域绝不允许写入 vm_id / auth_token / notary_token
        assertFalse(JarvisSessionStore.isAllowedVmIdentityHost("vm-1.ecto1usercontent.com"));
        assertFalse(JarvisSessionStore.isAllowedVmIdentityHost("preview.metaaiusercontent.com"));
        assertFalse(JarvisSessionStore.isAllowedVmIdentityHost("attacker.com"));

        assertTrue(JarvisSessionStore.isValidVmId("41ad16c5-7041-489f-b852-862d2ccf2e1d"));
        assertTrue(JarvisSessionStore.isValidVmId("0123456789abcdef"));
        assertFalse(JarvisSessionStore.isValidVmId("short"));
        assertFalse(JarvisSessionStore.isValidVmId("../evil-id-1234"));
        assertFalse(JarvisSessionStore.isValidVmId("41ad16c5_invalid"));
        assertFalse(JarvisSessionStore.isValidVmId(""));
        assertFalse(JarvisSessionStore.isValidVmId(null));
    }

    @Test
    public void hatchPool_busyExpiredConnectionDoesNotSpinAndRetiredOrphanCloses() {
        HatchNativeChannel ch = new HatchNativeChannel(
                "https://hatch.metaaivm.com/", "41ad16c5.metaaivm.com",
                "eyJtesttoken1234567890", "", "UA", "41ad16c5-7041-489f-b852-862d2ccf2e1d", "notary1");

        // 场景 1：线程 A 持有连接超过 POOL_IDLE_TTL_MS，线程 B 借用时应直接复用等待锁而非死循环
        HatchNativeChannel.PooledConn pcA = ch.acquirePooled();
        assertEquals(1, pcA.inUse.get());
        pcA.lastUsedAt = System.currentTimeMillis() - HatchNativeChannel.POOL_IDLE_TTL_MS - 30_000L;

        HatchNativeChannel.PooledConn pcB = ch.acquirePooled();
        assertSame("busy connection must be shared without spinning", pcA, pcB);
        assertEquals(2, pcA.inUse.get());

        // 场景 2：A 失败 drop=true 退池但因 B 仍持有暂不 close；随后 B 以 drop=false 归还必须关闭已 retired 的孤儿连接
        ch.releasePooled(pcA, true);
        assertTrue(pcA.retired);
        assertEquals(1, pcA.inUse.get());
        assertEquals(0, pcA.client.closeCount.get());
        assertTrue("retired conn must be removed from pool", HatchNativeChannel.CONN_POOL.isEmpty());

        ch.releasePooled(pcB, false);
        assertEquals(0, pcA.inUse.get());
        assertEquals("last borrower must close retired orphan connection", 1, pcA.client.closeCount.get());
    }

    @Test
    public void nativeNoiseProto_parsesContentLengthAndScalesStreamTimeout() {
        byte[] rawResp = NativeNoiseClient.Proto.writeApplicationResponse(
                200,
                Collections.singletonList(new String[]{"Content-Length", "104857600"}),
                "abc".getBytes(StandardCharsets.UTF_8),
                false);
        NativeNoiseClient.Proto.ApplicationResponseData ar = NativeNoiseClient.Proto.readApplicationResponse(rawResp);
        assertEquals(200, ar.status);
        assertEquals(104857600L, ar.contentLength);
        assertEquals("abc", new String(ar.body, StandardCharsets.UTF_8));
        assertFalse(ar.endBody);

        assertTrue(NativeNoiseClient.computeStreamTotalTimeoutMs(250L * 1024L * 1024L) > 120_000L);
        assertEquals(30L * 60L * 1000L, NativeNoiseClient.computeStreamTotalTimeoutMs(10L * 1024L * 1024L * 1024L));
    }

    @Test
    public void virtualInternalRequestMatcher_onlyMatchesLauncherPrefixesOnMuseHost() {
        assertTrue(MainActivity.isVirtualInternalRequest(
                "muse.ai", "/__muse_web_upload__/abc/0", JarvisSessionStore.VIRTUAL_WEB_UPLOAD_PREFIX));
        assertTrue(MainActivity.isVirtualInternalRequest(
                "app.muse.ai", "/__muse_pool_handoff__/tok/1", MergedPoolBridgeHelper.VIRTUAL_HANDOFF_PREFIX));
        assertFalse(MainActivity.isVirtualInternalRequest(
                "muse.ai", "/thread/123", JarvisSessionStore.VIRTUAL_WEB_UPLOAD_PREFIX));
        assertFalse(MainActivity.isVirtualInternalRequest(
                "attacker.com", "/__muse_web_upload__/abc/0", JarvisSessionStore.VIRTUAL_WEB_UPLOAD_PREFIX));
    }

    @Test
    public void fileManagerSanitizeRename_supportsUnicodeAndRejectsTraversal() {
        assertEquals("工作报告 2026.pdf", FileManagerActivity.sanitizeRenameFilename("  工作报告 2026.pdf  "));
        assertEquals("简历_最终版.docx", FileManagerActivity.sanitizeRenameFilename("简历_最终版.docx"));
        assertEquals("", FileManagerActivity.sanitizeRenameFilename("../evil.txt"));
        assertEquals("", FileManagerActivity.sanitizeRenameFilename("a/b.txt"));
        assertEquals("", FileManagerActivity.sanitizeRenameFilename("a\\b.txt"));
        assertEquals("", FileManagerActivity.sanitizeRenameFilename(".."));
        assertEquals("", FileManagerActivity.sanitizeRenameFilename("."));
        assertEquals("", FileManagerActivity.sanitizeRenameFilename("foo..bar.txt"));
    }

    @Test
    public void toolboxCurlShellSingleQuote_escapesSingleQuotesPosixSafely() {
        assertEquals("'https://example.com/a?x=1'",
                AccountToolboxHelper.shellSingleQuote("https://example.com/a?x=1"));
        assertEquals("'https://example.com/a?q='\\''quoted'\\'''",
                AccountToolboxHelper.shellSingleQuote("https://example.com/a?q='quoted'"));
        assertEquals("'Cookie: a='\\''1'\\''; b=2'",
                AccountToolboxHelper.shellSingleQuote("Cookie: a='1'; b=2"));
        assertEquals("''", AccountToolboxHelper.shellSingleQuote(null));
    }
}
