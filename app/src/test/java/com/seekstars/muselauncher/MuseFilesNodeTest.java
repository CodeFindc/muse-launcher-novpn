package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

public class MuseFilesNodeTest {

    private File tempRoot;
    private File appDataRoot;
    private File workspaceHome;
    private File trashRoot;
    private LocalFilesPolicy.Config config;
    private LocalFilesPolicy policy;
    private LocalFilesCommandEngine engine;

    @Before
    public void setUp() throws Exception {
        tempRoot = Files.createTempDirectory("muse_android_files_test_").toFile();
        appDataRoot = new File(tempRoot, "app_data");
        workspaceHome = new File(appDataRoot, "files/muse_workspace");
        trashRoot = new File(appDataRoot, "files/muse_workspace_trash");
        assertTrue(workspaceHome.mkdirs());
        assertTrue(trashRoot.mkdirs());

        config = new LocalFilesPolicy.Config();
        policy = new LocalFilesPolicy(() -> config, workspaceHome, appDataRoot, trashRoot);
        engine = new LocalFilesCommandEngine(policy);
    }

    @After
    public void tearDown() {
        deleteQuietly(tempRoot);
    }

    private static void deleteQuietly(File f) {
        if (f == null || !f.exists()) return;
        File[] ch = f.listFiles();
        if (ch != null) {
            for (File c : ch) deleteQuietly(c);
        }
        f.delete();
    }

    @Test
    public void registerPayload_matchesOfficialMuse620WireSchema() {
        JSONObject reg = MuseFilesNodeClient.Protocol.buildRegisterCapabilitiesPayload(
                "11111111-2222-3333-4444-555555555555", "Android Phone", "android", "6.20.0.0", workspaceHome.getAbsolutePath());

        assertEquals("11111111-2222-3333-4444-555555555555", reg.optString("client_id"));
        assertEquals("android", reg.optString("platform"));
        assertEquals("6.20.0.0", reg.optString("version"));
        assertEquals("hatch", reg.optJSONObject("device_metadata").optString("delivery_app"));

        JSONObject cmds = reg.optJSONObject("capabilities").optJSONObject("device_commands");
        assertNotNull(cmds);
        assertEquals(13, cmds.length());
        for (String name : LocalFilesCommandEngine.ALL_COMMANDS) {
            assertTrue("Missing command: " + name, cmds.has(name));
        }
        assertEquals(1, cmds.optJSONObject("files.list").optJSONObject("required").optJSONObject("path").optInt("type"));
        assertEquals(2, cmds.optJSONObject("files.list").optJSONObject("optional").optJSONObject("limit").optInt("type"));
        assertEquals(4, cmds.optJSONObject("files.search").optJSONObject("optional").optJSONObject("recursive").optInt("type"));
    }

    @Test
    public void eventLineBuffer_and_tryParseInvoke_handleChunkedStreams() {
        MuseFilesNodeClient.EventLineBuffer buf = new MuseFilesNodeClient.EventLineBuffer();
        String stream = "{\"type\":\"event\",\"event\":\"client.invoke\",\"payload\":{\"invoke_id\":\"inv-42\",\"command\":\"files.read\",\"params_json\":\"{\\\"path\\\":\\\"~/a.txt\\\"}\"}}\n"
                + "data: {\"type\":\"event\",\"event\":\"service.notice\",\"payload\":{\"code\":1006}}\n";
        byte[] raw = stream.getBytes(StandardCharsets.UTF_8);
        List<JSONObject> events = new ArrayList<>();
        for (int i = 0; i < raw.length; i += 19) {
            int len = Math.min(19, raw.length - i);
            byte[] slice = new byte[len];
            System.arraycopy(raw, i, slice, 0, len);
            events.addAll(buf.append(slice));
        }
        assertEquals(2, events.size());
        MuseFilesNodeClient.InvokeEnvelope inv = MuseFilesNodeClient.Protocol.tryParseClientInvoke(events.get(0));
        assertNotNull(inv);
        assertEquals("inv-42", inv.invokeId);
        assertEquals("files.read", inv.command);
        assertEquals("~/a.txt", inv.args.optString("path"));
        assertEquals(1006, MuseFilesNodeClient.Protocol.tryGetServiceNoticeCode(events.get(1)));
    }

    @Test
    public void policy_isolatesAppPrivateData_credentials_apks_andBlockedDirs() throws Exception {
        // App 私有数据（WebView Cookie / SharedPreferences / 账号库）必须严格拦截
        File prefsFile = new File(appDataRoot, "shared_prefs/jarvis_fs_prefs.xml");
        prefsFile.getParentFile().mkdirs();
        Files.write(prefsFile.toPath(), "<map/>".getBytes(StandardCharsets.UTF_8));
        assertFalse(policy.validatePath(prefsFile.getAbsolutePath()).ok());

        File webviewDir = new File(appDataRoot, "app_webview_acct1/Cookies");
        webviewDir.getParentFile().mkdirs();
        Files.write(webviewDir.toPath(), "secret".getBytes(StandardCharsets.UTF_8));
        assertFalse(policy.validatePath(webviewDir.getAbsolutePath()).ok());

        // 凭证 / .env / 密码导出 / 系统目录拦截
        assertFalse(policy.validatePath(new File(workspaceHome, ".ssh/id_rsa").getAbsolutePath()).ok());
        assertFalse(policy.validatePath(new File(workspaceHome, ".env").getAbsolutePath()).ok());
        assertTrue(policy.validatePath(new File(workspaceHome, ".env.example").getAbsolutePath()).ok());
        assertFalse(policy.validatePath("/proc/self/environ").ok());

        // 禁止写 APK / sh 脚本
        JSONObject writeApk = new JSONObject();
        writeApk.put("path", "~/bad.apk");
        writeApk.put("content", "fake");
        assertFalse(engine.execute("files.write", writeApk, null).ok);

        // 密码导出 CSV 检测
        File csv = new File(workspaceHome, "export.csv");
        Files.write(csv.toPath(), "url,username,password\nhttps://x,alice,123456\n".getBytes(StandardCharsets.UTF_8));
        JSONObject readCsv = new JSONObject().put("path", csv.getAbsolutePath());
        LocalFilesCommandEngine.CommandResult csvRes = engine.execute("files.read", readCsv, null);
        assertFalse(csvRes.ok);
        assertEquals("permission_denied", csvRes.errorCode);

        // 审批策略默认值校验
        assertEquals(LocalFilesPolicy.ApprovalMode.CONFIRM_WRITES, config.approvalMode);
        assertFalse(LocalFilesPolicy.requiresApproval("files.list", config, false));
        assertFalse(LocalFilesPolicy.requiresApproval("files.read", config, false));
        assertTrue(LocalFilesPolicy.requiresApproval("files.write", config, false));
        assertFalse(LocalFilesPolicy.requiresApproval("files.write", config, true));
        assertTrue(LocalFilesPolicy.requiresApproval("files.delete", config, true));
    }

    @Test
    public void all13Commands_endToEndExecution_worksInIsolatedWorkspace() throws Exception {
        Map<String, byte[]> vmFiles = new HashMap<>();
        vmFiles.put("outputs/vm.txt", "from-vm-android".getBytes(StandardCharsets.UTF_8));

        LocalFilesCommandEngine.VmFileTransferBridge vm = new LocalFilesCommandEngine.VmFileTransferBridge() {
            @Override
            public LocalFilesCommandEngine.VmUploadOutcome uploadFileToVm(File localFile, String originalName) throws Exception {
                byte[] b = Files.readAllBytes(localFile.toPath());
                String p = "uploads/fake/" + originalName;
                vmFiles.put(p, b);
                return new LocalFilesCommandEngine.VmUploadOutcome(true, p, b.length, null);
            }

            @Override
            public LocalFilesCommandEngine.VmDownloadOutcome downloadFileFromVm(String vmPath, long maxBytes) {
                byte[] b = vmFiles.get(vmPath);
                if (b == null) return new LocalFilesCommandEngine.VmDownloadOutcome(false, null, "not_found", "missing");
                return new LocalFilesCommandEngine.VmDownloadOutcome(true, b, null, null);
            }
        };

        // 1. mkdir
        assertTrue(engine.execute("files.mkdir", new JSONObject().put("path", "~/notes/sub").put("create_intermediates", true), vm).ok);
        // 2. write
        assertTrue(engine.execute("files.write", new JSONObject().put("path", "~/notes/sub/demo.txt").put("content", "a\nhello\nc"), vm).ok);
        // 3. read text + PNG inline attachment
        LocalFilesCommandEngine.CommandResult rd = engine.execute("files.read", new JSONObject().put("path", "~/notes/sub/demo.txt"), vm);
        assertTrue(rd.ok);
        assertTrue(rd.payload.optString("content").contains("hello"));

        File png = new File(workspaceHome, "notes/pic.png");
        try (FileOutputStream fos = new FileOutputStream(png)) {
            fos.write(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00});
        }
        LocalFilesCommandEngine.CommandResult rdPng = engine.execute("files.read", new JSONObject().put("path", png.getAbsolutePath()), vm);
        assertTrue(rdPng.ok);
        assertEquals("image/png", rdPng.payload.optString("mime_type"));
        assertEquals(1, rdPng.files.size());
        JSONObject env = MuseFilesNodeClient.Protocol.buildInvokeResultPayload("c1", "inv1", "files.read", rdPng);
        assertTrue(env.optBoolean("ok"));
        assertEquals("image/png", env.optJSONArray("files").optJSONObject(0).optString("mime_type"));

        // 4. edit
        assertTrue(engine.execute("files.edit", new JSONObject()
                .put("path", "~/notes/sub/demo.txt").put("old_text", "hello").put("new_text", "muse"), vm).ok);
        // 5. list
        LocalFilesCommandEngine.CommandResult ls = engine.execute("files.list", new JSONObject().put("path", "~/notes/sub"), vm);
        assertTrue(ls.ok);
        assertEquals(1, ls.payload.optInt("match_count"));
        // 6. search
        LocalFilesCommandEngine.CommandResult sr = engine.execute("files.search", new JSONObject()
                .put("path", "~/notes").put("query", "*.txt").put("recursive", true), vm);
        assertTrue(sr.ok);
        assertEquals(1, sr.payload.optInt("match_count"));
        // 7. copy
        assertTrue(engine.execute("files.copy", new JSONObject()
                .put("from_path", "~/notes/sub/demo.txt").put("to_path", "~/notes/sub/copy.txt"), vm).ok);
        // 8. rename
        assertTrue(engine.execute("files.rename", new JSONObject()
                .put("from_path", "~/notes/sub/copy.txt").put("to_path", "~/notes/sub/moved.txt"), vm).ok);
        // 9. upload
        LocalFilesCommandEngine.CommandResult up = engine.execute("files.upload", new JSONObject().put("path", "~/notes/sub/demo.txt"), vm);
        assertTrue(up.ok);
        assertEquals("uploads/fake/demo.txt", up.payload.optString("uploaded_path"));
        // 10. download (never overwrite + block apk)
        LocalFilesCommandEngine.CommandResult dl = engine.execute("files.download", new JSONObject()
                .put("vm_path", "outputs/vm.txt").put("path", "~/notes/from_vm.txt"), vm);
        assertTrue(dl.ok);
        assertEquals("from-vm-android", new String(Files.readAllBytes(new File(workspaceHome, "notes/from_vm.txt").toPath()), StandardCharsets.UTF_8));
        assertFalse(engine.execute("files.download", new JSONObject().put("vm_path", "outputs/vm.txt").put("path", "~/notes/from_vm.txt"), vm).ok);
        assertFalse(engine.execute("files.download", new JSONObject().put("vm_path", "outputs/vm.txt").put("path", "~/notes/x.apk"), vm).ok);

        // 11 & 12. trash -> restore
        File moved = new File(workspaceHome, "notes/sub/moved.txt");
        JSONArray paths = new JSONArray().put(moved.getAbsolutePath());
        assertTrue(engine.execute("files.trash", new JSONObject().put("paths_json", paths.toString()), vm).ok);
        assertFalse(moved.exists());
        assertTrue(engine.execute("files.restore", new JSONObject().put("path", moved.getAbsolutePath()), vm).ok);
        assertTrue(moved.exists());

        // 13. delete
        LocalFilesCommandEngine.CommandResult del = engine.execute("files.delete", new JSONObject().put("paths_json", paths.toString()), vm);
        assertTrue(del.ok);
        assertTrue(del.payload.optBoolean("permanent"));
        assertFalse(moved.exists());
    }
}
