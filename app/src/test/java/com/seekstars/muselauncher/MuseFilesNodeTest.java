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

    @Test
    public void securityRegressions_nullJson_blockedParentList_rootProtection_ReDoS_andEdgeCases() throws Exception {
        // 1. P1-9: JSONObject.NULL 字段绝不解析为字面 "null"
        JSONObject writeWithNullVm = new JSONObject()
                .put("path", "~/null_vm_test.txt")
                .put("content", "ok")
                .put("vm_path", JSONObject.NULL);
        assertTrue(engine.execute("files.write", writeWithNullVm, null).ok);

        JSONObject searchNullFields = new JSONObject()
                .put("path", "~")
                .put("query", JSONObject.NULL)
                .put("kind", JSONObject.NULL);
        assertTrue(engine.execute("files.search", searchNullFields, null).ok);

        JSONObject invokeNullParams = new JSONObject()
                .put("event", "client.invoke")
                .put("payload", new JSONObject()
                        .put("invoke_id", "inv-null-1")
                        .put("command", "files.list")
                        .put("params_json", JSONObject.NULL)
                        .put("path", "~"));
        MuseFilesNodeClient.InvokeEnvelope parsed = MuseFilesNodeClient.Protocol.tryParseClientInvoke(invokeNullParams);
        assertNotNull(parsed);
        assertEquals("~", parsed.args.optString("path"));

        // 2. P0-4: 禁止删除/搬运根目录 ~、~/.claude 以及含 .env 的父目录
        assertFalse(engine.execute("files.delete",
                new JSONObject().put("paths_json", new JSONArray().put("~").toString()), null).ok);

        File claudeDir = new File(workspaceHome, ".claude");
        assertTrue(claudeDir.mkdirs());
        Files.write(new File(claudeDir, ".credentials.json").toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        LocalFilesCommandEngine.CommandResult renameClaude = engine.execute("files.rename",
                new JSONObject().put("from_path", claudeDir.getAbsolutePath())
                        .put("to_path", new File(workspaceHome, "claude_laundered").getAbsolutePath()), null);
        assertFalse(renameClaude.ok);
        assertEquals("permission_denied", renameClaude.errorCode);

        File envProj = new File(workspaceHome, "env_proj");
        assertTrue(envProj.mkdirs());
        Files.write(new File(envProj, ".env").toPath(), "TOKEN=1".getBytes(StandardCharsets.UTF_8));
        assertFalse(engine.execute("files.delete",
                new JSONObject().put("paths_json", new JSONArray().put(envProj.getAbsolutePath()).toString()), null).ok);

        // 3. P1-11: 屏蔽子目录后仍允许列出父目录，同时安卓外置存储大小写不敏感匹配
        File priv = new File(workspaceHome, "PrivateDir");
        assertTrue(priv.mkdirs());
        config.blockedFolders.add(priv.getAbsolutePath());
        LocalFilesCommandEngine.CommandResult lsHome = engine.execute("files.list", new JSONObject().put("path", "~"), null);
        assertTrue(lsHome.ok);
        assertFalse(lsHome.payload.toString().contains("PrivateDir"));
        assertFalse(policy.validatePath(new File(priv, "a.txt").getAbsolutePath()).ok());
        assertTrue(LocalFilesPolicy.isWithin("/storage/emulated/0/PRIVATE/secret.txt", "/storage/emulated/0/private"));

        // 4. P1-11: UTF-8 BOM 与 UTF-16 LE BOM 密码导出 CSV 拦截
        File bomCsv = new File(workspaceHome, "bom_pwd.csv");
        byte[] bomPrefix = new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] csvBody = "name,url,username,password\nx,y,u,p\n".getBytes(StandardCharsets.UTF_8);
        byte[] allBom = new byte[bomPrefix.length + csvBody.length];
        System.arraycopy(bomPrefix, 0, allBom, 0, bomPrefix.length);
        System.arraycopy(csvBody, 0, allBom, bomPrefix.length, csvBody.length);
        Files.write(bomCsv.toPath(), allBom);
        assertEquals("permission_denied", engine.execute("files.read", new JSONObject().put("path", bomCsv.getAbsolutePath()), null).errorCode);

        // 5. P1-11: 迭代通配符匹配免疫 ReDoS
        long t0 = System.currentTimeMillis();
        StringBuilder a60 = new StringBuilder();
        for (int i = 0; i < 60; i++) a60.append('a');
        assertFalse(LocalFilesCommandEngine.globMatchIgnoreCase(a60 + "c", "*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*a*b"));
        assertTrue(System.currentTimeMillis() - t0 < 200L);

        // 6. P2: files.read 末行 line_too_long 不越界 next_offset
        File bigLine = new File(workspaceHome, "big_line.txt");
        char[] chars = new char[LocalFilesPolicy.READ_MAX_BYTES + 4096];
        java.util.Arrays.fill(chars, 'z');
        Files.write(bigLine.toPath(), new String(chars).getBytes(StandardCharsets.UTF_8));
        LocalFilesCommandEngine.CommandResult rdBig = engine.execute("files.read", new JSONObject().put("path", bigLine.getAbsolutePath()), null);
        assertTrue(rdBig.ok);
        assertEquals("line_too_long", rdBig.payload.optString("truncated_reason"));
        assertTrue(rdBig.payload.optBoolean("eof"));
        assertFalse(rdBig.payload.has("next_offset"));

        // 7. P2: files.search 非法日期报错 + 带偏移 ISO 日期支持
        assertEquals("invalid_params", engine.execute("files.search",
                new JSONObject().put("path", "~").put("modified_after", "bad-date"), null).errorCode);
        assertTrue(engine.execute("files.search",
                new JSONObject().put("path", "~").put("modified_after", "2020-01-01T00:00:00+08:00"), null).ok);

        // 8. P2: 拒绝 UTF-32 LE & files.edit 捕获重叠匹配 ("aaa" in "aaaa")
        File utf32 = new File(workspaceHome, "utf32.bin");
        Files.write(utf32.toPath(), new byte[]{(byte) 0xFF, (byte) 0xFE, 0x00, 0x00, 0x41, 0x00, 0x00, 0x00});
        assertEquals("invalid_params", engine.execute("files.read", new JSONObject().put("path", utf32.getAbsolutePath()), null).errorCode);

        File overlap = new File(workspaceHome, "overlap.txt");
        Files.write(overlap.toPath(), "aaaa".getBytes(StandardCharsets.UTF_8));
        assertEquals("invalid_params", engine.execute("files.edit",
                new JSONObject().put("path", overlap.getAbsolutePath()).put("old_text", "aaa").put("new_text", "bbb"), null).errorCode);

        // 9. P1-10: NativeNoiseClient 关闭后不可复活重连
        NativeNoiseClient nc = new NativeNoiseClient("https://hatch.metaaivm.com/", "vm1", "jwt", "", "ua");
        nc.close();
        try {
            nc.connect();
            fail("Expected IOException when connecting a disposed NativeNoiseClient");
        } catch (Exception expected) {
            assertTrue(expected.getMessage() != null && expected.getMessage().contains("已关闭"));
        }
    }

    @Test
    public void round2Regressions_readLastLineNoNl_renameToProtected_restoreBlocked_andAtomicDownload() throws Exception {
        // 1. #2: files.read 无末尾换行符时不丢弃末行（total_lines / eof / next_offset 准确）
        File threeNoNl = new File(workspaceHome, "three_no_nl.txt");
        Files.write(threeNoNl.toPath(), "line1\nline2\nline3".getBytes(StandardCharsets.UTF_8));
        LocalFilesCommandEngine.CommandResult rd = engine.execute("files.read",
                new JSONObject().put("path", threeNoNl.getAbsolutePath()).put("offset", 1).put("limit", 2), null);
        assertTrue(rd.ok);
        assertEquals("line1\nline2", rd.payload.optString("content"));
        assertEquals(2, rd.payload.optInt("line_count"));
        assertEquals(3, rd.payload.optInt("total_lines"));
        assertFalse(rd.payload.optBoolean("eof"));
        assertTrue(rd.payload.optBoolean("truncated"));
        assertEquals(3, rd.payload.optInt("next_offset"));

        File singleNoNl = new File(workspaceHome, "single_no_nl.txt");
        Files.write(singleNoNl.toPath(), "only-one".getBytes(StandardCharsets.UTF_8));
        LocalFilesCommandEngine.CommandResult past = engine.execute("files.read",
                new JSONObject().put("path", singleNoNl.getAbsolutePath()).put("offset", 2).put("limit", 5), null);
        assertFalse(past.ok);
        assertEquals("invalid_params", past.errorCode);

        // 2. #4: files.rename / files.copy 禁止以 ~/.docker 等受保护凭据前缀为目标目录
        File staging = new File(workspaceHome, "staging_cred");
        assertTrue(staging.mkdirs());
        Files.write(new File(staging, "config.json").toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        File dockerDst = new File(workspaceHome, ".docker");

        LocalFilesCommandEngine.CommandResult rn = engine.execute("files.rename",
                new JSONObject().put("from_path", staging.getAbsolutePath()).put("to_path", dockerDst.getAbsolutePath()), null);
        assertFalse(rn.ok);
        assertEquals("permission_denied", rn.errorCode);
        assertFalse(dockerDst.exists());

        LocalFilesCommandEngine.CommandResult cp = engine.execute("files.copy",
                new JSONObject().put("from_path", staging.getAbsolutePath()).put("to_path", dockerDst.getAbsolutePath()), null);
        assertFalse(cp.ok);
        assertEquals("permission_denied", cp.errorCode);
        assertFalse(dockerDst.exists());

        // 3. P2: files.restore 同卷恢复仍复核新增的 blockedFolders
        File proj = new File(workspaceHome, "proj_restore");
        File subBlocked = new File(proj, "now_blocked");
        assertTrue(subBlocked.mkdirs());
        Files.write(new File(subBlocked, "a.txt").toPath(), "data".getBytes(StandardCharsets.UTF_8));

        assertTrue(engine.execute("files.trash",
                new JSONObject().put("paths_json", new JSONArray().put(proj.getAbsolutePath()).toString()), null).ok);
        assertFalse(proj.exists());

        config.blockedFolders.add(subBlocked.getAbsolutePath());
        LocalFilesCommandEngine.CommandResult rst = engine.execute("files.restore",
                new JSONObject().put("path", proj.getAbsolutePath()), null);
        assertFalse(rst.ok);
        assertEquals("permission_denied", rst.errorCode);
        assertFalse(subBlocked.exists());

        // 4. P2: files.download 原子防覆盖（目标已存在时绝不覆盖）
        File existingDst = new File(workspaceHome, "keep_existing.txt");
        Files.write(existingDst.toPath(), "original-keep".getBytes(StandardCharsets.UTF_8));
        LocalFilesCommandEngine.VmFileTransferBridge fakeVm = new LocalFilesCommandEngine.VmFileTransferBridge() {
            @Override
            public LocalFilesCommandEngine.VmUploadOutcome uploadFileToVm(File f, String n) {
                return new LocalFilesCommandEngine.VmUploadOutcome(true, "uploads/x", f.length(), null);
            }
            @Override
            public LocalFilesCommandEngine.VmDownloadOutcome downloadFileFromVm(String p, long max) {
                return new LocalFilesCommandEngine.VmDownloadOutcome(true, "NEW".getBytes(StandardCharsets.UTF_8), null, null);
            }
        };
        LocalFilesCommandEngine.CommandResult dl = engine.execute("files.download",
                new JSONObject().put("vm_path", "outputs/a.txt").put("path", existingDst.getAbsolutePath()), fakeVm);
        assertFalse(dl.ok);
        assertEquals("original-keep", new String(Files.readAllBytes(existingDst.toPath()), StandardCharsets.UTF_8));

        // 5. Round3 P1-#1: files.write(vm_path=...) 覆盖已存在目标文件必须成功（修复 POSIX 双重 renameTo 回归）
        File vmTarget = new File(workspaceHome, "vm_overwrite.txt");
        Files.write(vmTarget.toPath(), "old-local-data".getBytes(StandardCharsets.UTF_8));
        LocalFilesCommandEngine.CommandResult wrVm = engine.execute("files.write",
                new JSONObject().put("path", vmTarget.getAbsolutePath()).put("vm_path", "outputs/fresh.txt"), fakeVm);
        assertTrue("files.write(vm_path) overwriting existing file must succeed", wrVm.ok);
        assertEquals("NEW", new String(Files.readAllBytes(vmTarget.toPath()), StandardCharsets.UTF_8));

        // 6. Round3 P2: UTF-32BE BOM 与 CR 换行后跟 LF 的密码导出 CSV 拦截
        byte[] utf32BeHeader = "\uFEFFname,url,username,password\n".getBytes(java.nio.charset.Charset.forName("UTF-32BE"));
        assertTrue(LocalFilesPolicy.isPasswordExportCsv(utf32BeHeader));
        byte[] crThenLf = "name,url,username,password\rrow1,https://a,u,p\nrow2,https://b,u2,p2".getBytes(StandardCharsets.UTF_8);
        assertTrue(LocalFilesPolicy.isPasswordExportCsv(crThenLf));

        // 7. Round4 P1-#5 & P2: files.copy / files.rename 遇既有目标目录绝不误删或污染已有内容
        File srcDir = new File(workspaceHome, "copy_src_r4");
        assertTrue(srcDir.mkdirs());
        Files.write(new File(srcDir, "a.txt").toPath(), "src-a".getBytes(StandardCharsets.UTF_8));
        File existingDir = new File(workspaceHome, "copy_existing_r4");
        assertTrue(existingDir.mkdirs());
        File existingKeep = new File(existingDir, "keep.txt");
        Files.write(existingKeep.toPath(), "keep-me".getBytes(StandardCharsets.UTF_8));

        LocalFilesCommandEngine.CommandResult cpExist = engine.execute("files.copy",
                new JSONObject().put("from_path", srcDir.getAbsolutePath()).put("to_path", existingDir.getAbsolutePath()), null);
        assertFalse(cpExist.ok);
        assertTrue("Existing destination file must remain untouched", existingKeep.exists());
        assertEquals("keep-me", new String(Files.readAllBytes(existingKeep.toPath()), StandardCharsets.UTF_8));

        // 8. Round4 P2: MuseFilesNodeClient.start(invalidEp) 先停旧会话并置 FAILED，不残留 activeAccountId
        MuseFilesNodeClient node = new MuseFilesNodeClient(() -> config, engine);
        try {
            node.start(new MuseFilesNodeClient.EndpointConfig(1L, "a", "cid", "https://127.0.0.1:1/", "", "", "", "ua", "", "en"));
            assertEquals(MuseFilesNodeClient.ConnectionState.FAILED, node.getState());
            assertEquals(-1L, node.getActiveAccountId());
        } finally {
            node.shutdown();
        }

        // 9. 严格白名单模式拒错与注册 capabilities 必须列明当前授权目录
        File extraAllow = new File(tempRoot, "allow_only_dir");
        assertTrue(extraAllow.mkdirs());
        String extraCanon = LocalFilesPolicy.normalizeCanonical(extraAllow);
        config.scopeMode = LocalFilesPolicy.ScopeMode.ALLOWLIST_ONLY;
        config.allowedFolders.clear();
        config.allowedFolders.add(extraCanon);
        LocalFilesPolicy.PathValidation outside = policy.validatePath("~");
        assertFalse(outside.ok());
        assertEquals("permission_denied", outside.errorCode);
        assertTrue(outside.errorMessage.contains(extraCanon));
        JSONObject allowCaps = MuseFilesNodeClient.Protocol.buildRegisterCapabilitiesPayload(
                "cid-allow", "Android", MuseFilesNodeClient.PLATFORM_ANDROID, MuseFilesNodeClient.CLIENT_VERSION,
                workspaceHome.getCanonicalPath(), true, config.allowedFolders);
        String listDesc = allowCaps.getJSONObject("capabilities").getJSONObject("device_commands")
                .getJSONObject("files.list").getJSONObject("required").getJSONObject("path").getString("description");
        assertTrue(listDesc.contains("Allowlist mode is active"));
        assertTrue(listDesc.contains(extraCanon));

        // 10. 多账号独立 MuseFilesNodeClient 并发隔离、OkHttp 并发槽位、SOCKS5 线程凭据隔离与全 13 工具白名单回归
        assertTrue("OkHttp shared dispatcher must allow >= 64 concurrent Noise sockets per host",
                NativeNoiseClient.sharedMaxRequestsPerHostForTests() >= 64);

        // P0-#2 & P1-#5 & P2: 模拟 SocksSocketImpl 真实 6 参调用（RequestorType.SERVER + "SOCKS5"）与 IPv6 方括号剥离
        ProxyAuthenticatorRegistry.clearForTests();
        ProxyAuthenticatorRegistry.register("gate.res.example", 1080, "global-fallback", "p0");
        ProxyAuthenticatorRegistry.setThreadCredential("gate.res.example", 1080, "acctA-session", "pA");
        java.net.PasswordAuthentication socksAuth = java.net.Authenticator.requestPasswordAuthentication(
                "gate.res.example", java.net.InetAddress.getLoopbackAddress(), 1080,
                "SOCKS5", "SOCKS authentication", null);
        assertNotNull("SocksSocketImpl 6-arg Authenticator call must resolve thread credential", socksAuth);
        assertEquals("acctA-session", socksAuth.getUserName());
        ProxyAuthenticatorRegistry.clearThreadCredential();
        java.net.PasswordAuthentication socksFallback = java.net.Authenticator.requestPasswordAuthentication(
                "gate.res.example", java.net.InetAddress.getLoopbackAddress(), 1080,
                "SOCKS5", "SOCKS authentication", null);
        assertNotNull(socksFallback);
        assertEquals("global-fallback", socksFallback.getUserName());
        ProxyAuthenticatorRegistry.register("[::1]", 1088, "ipv6-user", "p6");
        assertEquals("ipv6-user", ProxyAuthenticatorRegistry.lookup("::1", 1088).getUserName());

        // P1-#6: formatAcceptLanguage 幂等，二次调用绝不产生重复权重
        String langOnce = FingerprintProfile.formatAcceptLanguage("en-US");
        assertEquals("en-US,en;q=0.9", langOnce);
        assertEquals(langOnce, FingerprintProfile.formatAcceptLanguage(langOnce));

        // P1-#3 & P2: 白名单模式全部 13 项工具均不泄露私有工作区路径，超 8 目录显示 (+N more)，支持 ~/ 展开
        List<String> tenDirs = new ArrayList<>();
        for (int i = 1; i <= 10; i++) tenDirs.add("/storage/emulated/0/Dir" + i + "/");
        JSONObject allowAll13 = LocalFilesCommandEngine.buildOfficialDeviceCommandsJson("/private/secret_ws", true, tenDirs);
        String all13Str = allowAll13.toString();
        assertFalse(all13Str.contains("secret_ws"));
        assertTrue(all13Str.contains("(+2 more)"));
        for (String cmd : LocalFilesCommandEngine.ALL_COMMANDS) {
            assertTrue("Missing allowlist hint in " + cmd, allowAll13.getJSONObject(cmd).toString().contains("Allowlist mode is active"));
        }
        JSONObject expandedTilde = LocalFilesCommandEngine.buildOfficialDeviceCommandsJson(
                "/ws_root", true, java.util.Collections.singletonList("~/docs"));
        assertTrue(expandedTilde.getJSONObject("files.list").toString().contains("/ws_root/docs"));

        // P2: allowedFolders 含 ~/ 前缀条目必须正确展开
        File subInWs = new File(workspaceHome, "sub_allow");
        assertTrue(subInWs.mkdirs());
        config.scopeMode = LocalFilesPolicy.ScopeMode.ALLOWLIST_ONLY;
        config.allowedFolders.clear();
        config.allowedFolders.add("~/sub_allow");
        assertTrue(policy.validatePath(new File(subInWs, "a.txt").getAbsolutePath()).ok());

        MuseFilesNodeClient nodeA = new MuseFilesNodeClient(() -> config, engine);
        MuseFilesNodeClient nodeB = new MuseFilesNodeClient(() -> config, engine);
        try {
            nodeA.start(new MuseFilesNodeClient.EndpointConfig(101L, "Acct-US", "cid-101",
                    "https://127.0.0.1:1/", "vm-101", "jwt-101", "", "ua1", "socks5://127.0.0.1:1", "en-US", "Pixel 9"));
            nodeB.start(new MuseFilesNodeClient.EndpointConfig(202L, "Acct-JP", "cid-202",
                    "https://127.0.0.1:1/", "vm-202", "jwt-202", "", "ua2", "socks5://127.0.0.1:2", "ja-JP", "SM-S928B"));
            assertEquals(101L, nodeA.getActiveAccountId());
            assertEquals(202L, nodeB.getActiveAccountId());
            assertEquals("socks5://127.0.0.1:1", nodeA.getActiveProxy());
            assertEquals("socks5://127.0.0.1:2", nodeB.getActiveProxy());

            // 停止账号 A 绝不影响账号 B
            nodeA.stop();
            assertEquals(MuseFilesNodeClient.ConnectionState.STOPPED, nodeA.getState());
            assertEquals(202L, nodeB.getActiveAccountId());
            assertEquals("socks5://127.0.0.1:2", nodeB.getActiveProxy());

            LocalFilesPolicy.ApprovalRequest req = new LocalFilesPolicy.ApprovalRequest(
                    "inv-1", "files.write", "write file", "{}", false, 202L, "Acct-JP");
            assertEquals(202L, req.accountId);
            assertEquals("Acct-JP", req.accountName);
            LocalFilesPolicy.AuditEntry ae = new LocalFilesPolicy.AuditEntry(
                    1234L, "files.list", "~", true, "ok", 5L, 202L, "Acct-JP");
            assertEquals(202L, ae.accountId);
            assertEquals("Acct-JP", ae.accountName);
        } finally {
            nodeA.shutdown();
            nodeB.shutdown();
        }
    }
}
