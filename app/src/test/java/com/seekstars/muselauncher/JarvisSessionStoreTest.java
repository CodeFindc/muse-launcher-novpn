package com.seekstars.muselauncher;

import org.junit.Test;

import static org.junit.Assert.*;

/** JarvisSessionStore 与 JarvisFsClient 纯 JVM 单元测试（URL 解析、Token 提取、上传响应解析）。 */
public class JarvisSessionStoreTest {

    @Test
    public void jarvisHttpBaseUrl_supportsGatewayAndWsAndRejectsCleartext() {
        assertEquals(
                "https://vm-1.ecto1usercontent.com/abc/",
                JarvisFsClient.jarvisHttpBaseUrl("wss://vm-1.ecto1usercontent.com/gateway/abc/ws"));
        assertEquals(
                "https://vm-1.ecto1usercontent.com/",
                JarvisFsClient.jarvisHttpBaseUrl("wss://vm-1.ecto1usercontent.com/ws"));
        assertEquals(
                "https://vm-1.ecto1usercontent.com/v1/",
                JarvisFsClient.jarvisHttpBaseUrl("wss://vm-1.ecto1usercontent.com/v1/ws?token=eyJabc"));
        assertEquals(
                "https://muse.ai/",
                JarvisFsClient.jarvisHttpBaseUrl("https://muse.ai"));
        assertNull(JarvisFsClient.jarvisHttpBaseUrl("http://muse.ai/"));
        assertNull(JarvisFsClient.jarvisHttpBaseUrl("ws://vm-1.ecto1usercontent.com/gateway/ws"));
        assertNull(JarvisFsClient.jarvisHttpBaseUrl("wss://vm-1.ecto1usercontent.com/other"));
    }

    @Test
    public void extractBaseUrl_handlesFsGatewayAndWsUrls() {
        assertEquals(
                "https://vm-1.ecto1usercontent.com/u1/",
                JarvisSessionStore.extractBaseUrl("https://vm-1.ecto1usercontent.com/u1/fs/list"));
        assertNull(JarvisSessionStore.extractBaseUrl("https://muse.ai/gateway/connect"));
        assertEquals(
                "https://vm-1.ecto1usercontent.com/",
                JarvisSessionStore.extractBaseUrl("wss://vm-1.ecto1usercontent.com/ws?token=eyJhbGciOiJIUzI1NiJ9.x.y"));
        assertNull(JarvisSessionStore.extractBaseUrl("https://muse.ai/thread/123"));
        // muse.ai / meta.ai 是 Web 主机，不能当作 Jarvis 文件网关
        assertEquals("https://hatch.metaaivm.com/",
                JarvisSessionStore.extractBaseUrl("wss://hatch.metaaivm.com/v1/noise?vm_id=41ad16c5-7041-489f-b852-862d2ccf2e1d&auth_token=eyJabc&notary_token=x"));
        assertNull(JarvisSessionStore.extractBaseUrl("https://muse.ai/fs/list"));
        assertNull(JarvisSessionStore.extractBaseUrl("https://api.muse.ai/fs/upload"));
        assertNull(JarvisSessionStore.extractBaseUrl("wss://muse.ai/gateway/abc/ws"));
    }

    @Test
    public void extractTokens_handlesBearerAndQueryParams() {
        String fakeJwt = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjMifQ.sig";
        assertEquals(fakeJwt, JarvisSessionStore.extractBearerJwt("Bearer " + fakeJwt));
        assertEquals(fakeJwt, JarvisSessionStore.extractBearerJwt("bearer   " + fakeJwt));
        assertNull(JarvisSessionStore.extractBearerJwt("Basic abc123456789012345"));

        assertEquals(fakeJwt, JarvisSessionStore.extractQueryToken("wss://vm.ecto1usercontent.com/ws?foo=1&token=" + fakeJwt + "#frag"));
        assertEquals(fakeJwt, JarvisSessionStore.extractQueryToken("https://vm.ecto1usercontent.com/fs/list?vm_jwt=" + fakeJwt));
        assertNull(JarvisSessionStore.extractQueryToken("https://vm.ecto1usercontent.com/fs/list?token=short"));
        assertEquals(fakeJwt, JarvisSessionStore.extractQueryToken(
                "wss://hatch.metaaivm.com/v1/noise?vm_id=41ad&auth_token=" + fakeJwt + "&notary_token=x"));
    }

    @Test
    public void parseUploadResponse_accepts2xxWithOkOrPathAndRejectsError() {
        JarvisFsClient.WriteResult r1 = JarvisFsClient.parseUploadResponse(
                200, "{\"ok\":true,\"path\":\"workspace/user/files/a.txt\",\"bytes_written\":42}", null);
        assertTrue(r1.ok);
        assertEquals("workspace/user/files/a.txt", r1.path);
        assertEquals(42L, r1.bytesWritten);

        JarvisFsClient.WriteResult r2 = JarvisFsClient.parseUploadResponse(
                201, "{\"path\":\"workspace/user/files/b.txt\",\"bytes_written\":10}", null);
        assertTrue(r2.ok);
        assertEquals("workspace/user/files/b.txt", r2.path);

        JarvisFsClient.WriteResult r3 = JarvisFsClient.parseUploadResponse(
                200, "{\"ok\":true}", "workspace/user/files/fallback.txt");
        assertTrue(r3.ok);
        assertEquals("workspace/user/files/fallback.txt", r3.path);

        JarvisFsClient.WriteResult rErr = JarvisFsClient.parseUploadResponse(
                200, "{\"ok\":false,\"error\":{\"message\":\"denied\"}}", "workspace/user/files/c.txt");
        assertFalse(rErr.ok);
        assertTrue(rErr.message.contains("denied"));

        JarvisFsClient.WriteResult r401 = JarvisFsClient.parseUploadResponse(401, "{}", null);
        assertFalse(r401.ok);
        assertEquals("http_status", r401.code);
    }

    @Test
    public void diagnosticsAndHelpers_redactSecretsAndDetectBareMuseRoot() {
        assertEquals(
                "wss://vm.ecto1usercontent.com/ws?foo=1&token=<redacted>",
                JarvisSessionStore.redactUrlQuery("wss://vm.ecto1usercontent.com/ws?foo=1&token=eyJsecret123456"));
        assertEquals("hatch_sess, theme", JarvisSessionStore.describeCookieNames("hatch_sess=secret123; theme=dark"));
        assertTrue(new JarvisSessionStore.Credentials("https://muse.ai/", "", "").isBareMuseRootWithoutJwt());
        assertFalse(new JarvisSessionStore.Credentials("https://muse.ai/", "eyJabc12345678901234", "").isBareMuseRootWithoutJwt());
        assertFalse(new JarvisSessionStore.Credentials("https://vm-1.ecto1usercontent.com/", "", "").isBareMuseRootWithoutJwt());
        // 旧版本误存的 muse.ai + JWT 不能算就绪，必须重新捕获 VM 网关
        assertFalse(new JarvisSessionStore.Credentials("https://muse.ai/", "eyJabc12345678901234", "").isReady());
        assertFalse(new JarvisSessionStore.Credentials("https://muse.ai/", "eyJabc12345678901234", "").hasValidBaseUrl());
        assertTrue(new JarvisSessionStore.Credentials("https://vm-1.ecto1usercontent.com/abc/", "eyJabc12345678901234", "").isReady());

        JarvisSessionStore.recordTrace(99999L, "WS_OPEN", "wss://vm.ecto1usercontent.com/gateway/u1/ws");
        String summary = JarvisSessionStore.getTraceSummary(99999L);
        assertTrue(summary.contains("[WS_OPEN]"));
        assertTrue(summary.contains("vm.ecto1usercontent.com"));
    }

    @Test
    public void buildAutoCaptureScript_containsKeyHooksAndRescanEntry() {
        String js = JarvisSessionStore.buildAutoCaptureScript();
        assertTrue(js.contains("window.__museJarvisRescan"));
        assertTrue(js.contains("ct.indexOf('text/')>=0"));
        assertTrue(js.contains("scoreJwt"));
        assertTrue(js.contains("getSavedStateJson"));
        // 客户端侧上传与聊天附件注入
        assertTrue(js.contains("__museJarvisAddPendingAttachments"));
        assertTrue(js.contains("mergePendingIntoChatFrame"));
        assertTrue(js.contains("openClientChatUpload"));
        assertTrue(js.contains("__muse_chat_upload_bar"));
        assertTrue(js.contains("openSystemFilesUpload"));
        // 悬浮上传条默认隐藏，仅按需或存在待发附件时展示
        assertTrue(js.contains("barOpen:false"));
        assertTrue(js.contains("window.__museJarvisToggleUploadBar"));
        assertTrue(js.contains("window.__museJarvisSetUploadBarOpen"));
        assertFalse(js.contains("hiddenChatUi:false"));
        // VM 网关过滤与 /hatch/fetch_vms 探测
        assertTrue(js.contains("isDisallowedBaseHost"));
        assertTrue(js.contains("vm_auth_token"));
        assertTrue(js.contains("probeVmList"));
        assertTrue(js.contains("__museJarvisProbeVm"));
        assertTrue(js.contains("/hatch/fetch_vms?notary_token=true"));
    }
}
