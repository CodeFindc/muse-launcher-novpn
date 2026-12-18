package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.*;

/** 官方客户端侧上传协议（/fs/upload fresh path + chat.stream 帧）纯 JVM 单测。 */
public class JarvisClientUploadTest {

    @Test
    public void makeUploadPath_matchesClientFreshDestinationFormat() {
        String p = JarvisFsClient.makeUploadPath("photo.PNG", JarvisFsClient.UPLOAD_PATH_PREFIX);
        assertTrue(p.startsWith("workspace/user/files/photo_"));
        assertTrue(p.endsWith(".PNG"));
        assertTrue(p.matches("workspace/user/files/photo_\\d+_[0-9a-z]{4}\\.PNG"));
        assertNotEquals(p, JarvisFsClient.makeUploadPath("photo.PNG", JarvisFsClient.UPLOAD_PATH_PREFIX));
    }

    @Test
    public void makeUploadPath_stripsTraversalAndHeaderInjection() {
        String p = JarvisFsClient.makeUploadPath("../../evil\r\nName.txt", JarvisFsClient.UPLOAD_PATH_PREFIX);
        assertTrue(p.startsWith(JarvisFsClient.UPLOAD_PATH_PREFIX));
        assertFalse(p.contains(".."));
        assertFalse(p.contains("\r"));
        assertFalse(p.contains("\n"));
        assertEquals(4, p.split("/").length);
        assertFalse(p.contains("/../"));
    }

    @Test
    public void jarvisHttpBaseUrl_supportsNoiseGatewayAndDedicatedVmHost() {
        assertEquals("https://41ad16c5-7041-489f-b852-862d2ccf2e1d.metaaivm.com/",
                JarvisFsClient.jarvisHttpBaseUrl("wss://41ad16c5-7041-489f-b852-862d2ccf2e1d.metaaivm.com/"));
        assertEquals("https://41ad16c5-7041-489f-b852-862d2ccf2e1d.metaaivm.com/",
                JarvisFsClient.jarvisHttpBaseUrl("wss://hatch.metaaivm.com/v1/noise?vm_id=41ad16c5-7041-489f-b852-862d2ccf2e1d&auth_token=eyJabc&notary_token=x"));
        assertEquals("https://41ad16c5-7041-489f-b852-862d2ccf2e1d.metaaivm.com/",
                JarvisFsClient.jarvisHttpBaseUrl("https://hatch.metaaivm.com/v1/noise?vm_id=41ad16c5-7041-489f-b852-862d2ccf2e1d"));
        // 旧格式保持兼容
        assertEquals("https://vm-1.ecto1usercontent.com/abc/",
                JarvisFsClient.jarvisHttpBaseUrl("wss://vm-1.ecto1usercontent.com/gateway/abc/ws"));
    }

    @Test
    public void fsBaseUrl_rejectsWebHostsAndAcceptsVmGateway() {
        assertFalse(JarvisFsClient.isValidFsBaseUrl("https://muse.ai/"));
        assertFalse(JarvisFsClient.isValidFsBaseUrl("https://muse.ai/fs/list"));
        assertFalse(JarvisFsClient.isValidFsBaseUrl("https://api.muse.ai/"));
        assertFalse(JarvisFsClient.isValidFsBaseUrl("https://www.muse.ai/"));
        assertFalse(JarvisFsClient.isValidFsBaseUrl("https://meta.ai/"));
        assertFalse(JarvisFsClient.isValidFsBaseUrl("https://hatch.metaaivm.com/"));
        assertFalse(JarvisFsClient.isValidFsBaseUrl("http://muse.ai/"));
        assertFalse(JarvisFsClient.isValidFsBaseUrl(null));
        assertTrue(JarvisFsClient.isValidFsBaseUrl("https://vm-1.ecto1usercontent.com/abc/"));
        assertTrue(JarvisFsClient.isValidFsBaseUrl("https://vm-1.metaaiusercontent.com/"));
        assertTrue(JarvisFsClient.isValidFsBaseUrl("https://custom-vm.example.com/u1/"));
        assertTrue(JarvisFsClient.isValidFsBaseUrl("https://41ad16c5-7041-489f-b852-862d2ccf2e1d.metaaivm.com/"));
    }

    @Test
    public void uploadDeadline_matchesClientSizeFormula() {
        assertEquals(180_000L, JarvisFsClient.uploadDeadlineMs(0L));
        assertEquals(181_000L, JarvisFsClient.uploadDeadlineMs(64L * 1024L));
        assertEquals(210_000L, JarvisFsClient.uploadDeadlineMs(30L * 64L * 1024L));
        assertEquals(180_000L, JarvisFsClient.uploadDeadlineMs(-1L));
    }

    @Test
    public void attachmentResult_serializesFileRefItemLikeClient() throws Exception {
        JarvisFsClient.AttachmentResult att = new JarvisFsClient.AttachmentResult(
                "workspace/user/files/a_1_abcd.pdf", "application/pdf", "a.pdf", 12L);
        JSONObject item = att.toChatItemJson();
        assertEquals("file_ref", item.getString("type"));
        assertEquals("application/pdf", item.getString("mime_type"));
        assertEquals("workspace/user/files/a_1_abcd.pdf", item.getString("path"));
        assertEquals("a.pdf", item.getString("filename"));
    }

    @Test
    public void chatStreamFrame_usesThreadIdAsEnvelopeIdAndClientItemsShape() throws Exception {
        JarvisFsClient.AttachmentResult att = new JarvisFsClient.AttachmentResult(
                "workspace/user/files/photo_7_abcd.jpg", "image/jpeg", "photo.jpg", 2048L);
        String raw = JarvisFsClient.buildChatStreamFrame(
                "看看这张图", Collections.singletonList(att),
                "thread_12345678", "sess-1", "zh-CN", "msg_12345678901234567890");
        JSONObject env = new JSONObject(raw);
        assertEquals("req", env.getString("type"));
        assertEquals("thread_12345678", env.getString("id"));
        assertEquals("chat.stream", env.getString("method"));
        assertEquals("zh-CN", env.getString("accept_language"));

        JSONObject params = env.getJSONObject("params");
        assertEquals("看看这张图", params.getString("message"));
        assertEquals("msg_12345678901234567890", params.getString("in_reply_to"));
        assertEquals("sess-1", params.getJSONObject("metadata").getString("mobile_app_session_id"));

        JSONArray items = params.getJSONArray("items");
        assertEquals(2, items.length());
        JSONObject fileRef = items.getJSONObject(0);
        assertEquals("file_ref", fileRef.getString("type"));
        assertEquals("workspace/user/files/photo_7_abcd.jpg", fileRef.getString("path"));
        assertEquals("image/jpeg", fileRef.getString("mime_type"));
        assertEquals("photo.jpg", fileRef.getString("filename"));
        JSONObject text = items.getJSONObject(1);
        assertEquals("text", text.getString("type"));
        assertEquals("看看这张图", text.getString("text"));
    }

    @Test
    public void chatStreamFrame_attachmentOnlyStillCarriesTextItem() throws Exception {
        List<JarvisFsClient.AttachmentResult> list = new ArrayList<>();
        list.add(new JarvisFsClient.AttachmentResult("workspace/user/files/x_1_abcd.bin",
                "application/octet-stream", "x.bin", 3L));
        JSONObject env = new JSONObject(JarvisFsClient.buildChatStreamFrame(
                "", list, "thread_abcdefgh", "sess-2", "en-US", null));
        JSONArray items = env.getJSONObject("params").getJSONArray("items");
        assertEquals(2, items.length());
        assertEquals("text", items.getJSONObject(1).getString("type"));
        assertEquals("", items.getJSONObject(1).getString("text"));
    }

    @Test
    public void chatStreamFrame_textOnlyOmitsItems() throws Exception {
        JSONObject env = new JSONObject(JarvisFsClient.buildChatStreamFrame(
                "hello", null, "thread_abcdefgh", "sess-3"));
        JSONObject params = env.getJSONObject("params");
        assertEquals("hello", params.getString("message"));
        assertFalse(params.has("items"));
        assertFalse(params.has("in_reply_to"));
    }
}
