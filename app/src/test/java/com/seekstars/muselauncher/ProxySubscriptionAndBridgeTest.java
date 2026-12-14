package com.seekstars.muselauncher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * VLESS/多协议解析、多格式订阅解析（含原生 sing-box JSON / Clash YAML / Base64）、
 * sing-box 无 VPN 配置生成、订阅持久化与同步、本地桥接状态机纯 JVM 单元测试。
 */
public class ProxySubscriptionAndBridgeTest {

    private static final String VLESS_REALITY_URI =
            "vless://11111111-1111-1111-1111-111111111111@us.example.com:443"
                    + "?encryption=none&flow=xtls-rprx-vision&security=reality"
                    + "&sni=www.microsoft.com&fp=chrome&pbk=PUBKEY123456&sid=01ab#US-Reality-01";

    private static final String VLESS_WS_URI =
            "vless://22222222-2222-2222-2222-222222222222@jp.example.com:443"
                    + "?security=tls&type=ws&host=cdn.example.com&path=%2Fws%3Fed%3D2048#JP-WS";

    private static final String TROJAN_URI =
            "trojan://secretpass@sg.example.com:443?sni=sg.example.com&fp=firefox#SG-Trojan";

    private static final String HY2_URI =
            "hy2://hy2pass@kr.example.com:8443?sni=kr.example.com&obfs=salamander&obfs-password=obfspw#KR-Hy2";

    @After
    public void tearDown() {
        SingBoxBridge.setEngineForTest(null, null);
    }

    // ---------- 1. ProxyUriParser ----------

    @Test
    public void parseVlessRealityAndConvertToSingBoxOutbound() throws Exception {
        ProxyNode node = ProxyUriParser.parseNode(VLESS_REALITY_URI, "sub1");
        assertNotNull(node);
        assertEquals("vless", node.protocol);
        assertEquals("VLESS", node.protocolDisplayLabel());
        assertEquals("US-Reality-01", node.displayName());
        assertEquals("us.example.com", node.server);
        assertEquals(443, node.port);

        JSONObject out = ProxyUriParser.toSingBoxOutbound(VLESS_REALITY_URI);
        assertEquals("vless", out.getString("type"));
        assertEquals("proxy", out.getString("tag"));
        assertEquals("11111111-1111-1111-1111-111111111111", out.getString("uuid"));
        assertEquals("xtls-rprx-vision", out.getString("flow"));

        JSONObject tls = out.getJSONObject("tls");
        assertTrue(tls.getBoolean("enabled"));
        assertEquals("www.microsoft.com", tls.getString("server_name"));
        assertEquals("chrome", tls.getJSONObject("utls").getString("fingerprint"));
        JSONObject reality = tls.getJSONObject("reality");
        assertTrue(reality.getBoolean("enabled"));
        assertEquals("PUBKEY123456", reality.getString("public_key"));
        assertEquals("01ab", reality.getString("short_id"));
    }

    @Test
    public void parseVlessWsWithEarlyData() throws Exception {
        JSONObject out = ProxyUriParser.toSingBoxOutbound(VLESS_WS_URI);
        JSONObject tr = out.getJSONObject("transport");
        assertEquals("ws", tr.getString("type"));
        assertEquals("/ws", tr.getString("path"));
        assertEquals(2048, tr.getInt("max_early_data"));
        assertEquals("cdn.example.com", tr.getJSONObject("headers").getString("Host"));
    }

    @Test
    public void parseTrojanSsHy2AndVmess() throws Exception {
        JSONObject trojan = ProxyUriParser.toSingBoxOutbound(TROJAN_URI);
        assertEquals("trojan", trojan.getString("type"));
        assertEquals("secretpass", trojan.getString("password"));

        String ssUser = Base64.getEncoder().encodeToString(
                "aes-256-gcm:sspass".getBytes(StandardCharsets.UTF_8));
        String ssUri = "ss://" + ssUser + "@hk.example.com:8388#HK-SS";
        JSONObject ss = ProxyUriParser.toSingBoxOutbound(ssUri);
        assertEquals("shadowsocks", ss.getString("type"));
        assertEquals("aes-256-gcm", ss.getString("method"));
        assertEquals("sspass", ss.getString("password"));

        JSONObject hy2 = ProxyUriParser.toSingBoxOutbound(HY2_URI);
        assertEquals("hysteria2", hy2.getString("type"));
        assertEquals("hy2pass", hy2.getString("password"));
        assertEquals("salamander", hy2.getJSONObject("obfs").getString("type"));
        assertEquals("obfspw", hy2.getJSONObject("obfs").getString("password"));

        String vmessJson = "{\"add\":\"tw.example.com\",\"port\":\"443\",\"id\":\"33333333-3333-3333-3333-333333333333\","
                + "\"aid\":\"0\",\"net\":\"ws\",\"path\":\"/vm\",\"host\":\"tw.example.com\",\"tls\":\"tls\",\"ps\":\"TW-VMess\"}";
        String vmessUri = "vmess://" + Base64.getEncoder().encodeToString(
                vmessJson.getBytes(StandardCharsets.UTF_8));
        ProxyNode vmNode = ProxyUriParser.parseNode(vmessUri, "sub1");
        assertNotNull(vmNode);
        assertEquals("TW-VMess", vmNode.displayName());
        JSONObject vm = ProxyUriParser.toSingBoxOutbound(vmessUri);
        assertEquals("vmess", vm.getString("type"));
        assertEquals("/vm", vm.getJSONObject("transport").getString("path"));
    }

    // ---------- 2. SubscriptionParser (sing-box JSON / Clash YAML / Base64) ----------

    @Test
    public void parseNativeSingBoxJsonSubscriptionLosslessly() throws Exception {
        String singBoxSub = "{\n"
                + "  \"outbounds\": [\n"
                + "    {\"type\": \"selector\", \"tag\": \"auto\", \"outbounds\": [\"US-AnyTLS\", \"WG-Home\"]},\n"
                + "    {\"type\": \"direct\", \"tag\": \"direct\"},\n"
                + "    {\"type\": \"block\", \"tag\": \"block\"},\n"
                + "    {\"type\": \"dns\", \"tag\": \"dns-out\"},\n"
                + "    {\"type\": \"vless\", \"tag\": \"US-Reality-SB\", \"server\": \"1.2.3.4\", \"server_port\": 443, \"uuid\": \"aaaa\", \"flow\": \"xtls-rprx-vision\"},\n"
                + "    {\"type\": \"wireguard\", \"tag\": \"WG-Home\", \"server\": \"5.6.7.8\", \"server_port\": 51820, \"private_key\": \"priv\", \"peer_public_key\": \"pub\", \"local_address\": [\"10.0.0.2/32\"]}\n"
                + "  ]\n"
                + "}";
        SubscriptionParser.ParseResult res = SubscriptionParser.parse(singBoxSub, "sub-sb");
        assertEquals(SubscriptionParser.FORMAT_SINGBOX, res.format);
        assertEquals(2, res.nodes.size());

        ProxyNode first = res.nodes.get(0);
        assertEquals("US-Reality-SB", first.displayName());
        assertEquals("vless", first.protocol);
        assertTrue(first.rawUri.startsWith(ProxyUriParser.SCHEME_SINGBOX));

        ProxyNode wg = res.nodes.get(1);
        assertEquals("WG-Home", wg.displayName());
        assertEquals("wireguard", wg.protocol);
        assertEquals("WG", wg.protocolDisplayLabel());

        // 验证无损还原原始 sing-box 字段
        JSONObject restoredWg = ProxyUriParser.toSingBoxOutbound(wg.rawUri);
        assertEquals("wireguard", restoredWg.getString("type"));
        assertEquals("proxy", restoredWg.getString("tag"));
        assertEquals("priv", restoredWg.getString("private_key"));
        assertEquals("pub", restoredWg.getString("peer_public_key"));
    }

    @Test
    public void parseClashYamlFlowAndBlockProxies() throws Exception {
        String yaml = "port: 7890\n"
                + "proxies:\n"
                + "  - {name: \"美国-Reality\", type: vless, server: us2.example.com, port: 443, uuid: u1, tls: true, flow: xtls-rprx-vision, servername: www.apple.com, client-fingerprint: chrome, reality-opts: {public-key: PK999, short-id: abcd}}\n"
                + "  - name: \"日本-Trojan\"\n"
                + "    type: trojan\n"
                + "    server: jp2.example.com\n"
                + "    port: 443\n"
                + "    password: pw2\n"
                + "    sni: jp2.example.com\n"
                + "proxy-groups:\n"
                + "  - name: PROXY\n";

        SubscriptionParser.ParseResult res = SubscriptionParser.parse(yaml, "sub-clash");
        assertEquals(SubscriptionParser.FORMAT_CLASH, res.format);
        assertEquals(2, res.nodes.size());
        assertEquals("美国-Reality", res.nodes.get(0).displayName());
        assertEquals("vless", res.nodes.get(0).protocol);

        JSONObject vlessOut = ProxyUriParser.toSingBoxOutbound(res.nodes.get(0).rawUri);
        assertEquals("PK999", vlessOut.getJSONObject("tls").getJSONObject("reality").getString("public_key"));
        assertEquals("日本-Trojan", res.nodes.get(1).displayName());
        assertEquals("trojan", res.nodes.get(1).protocol);
    }

    @Test
    public void parseBase64UriSubscriptionWithBadLineTolerance() {
        String plain = VLESS_REALITY_URI + "\n" + "not-a-valid-line\n" + HY2_URI + "\n";
        String b64 = Base64.getEncoder().encodeToString(plain.getBytes(StandardCharsets.UTF_8));

        SubscriptionParser.ParseResult res = SubscriptionParser.parse(b64, "sub-b64");
        assertEquals(SubscriptionParser.FORMAT_URI_LIST, res.format);
        assertEquals(2, res.nodes.size());
        assertEquals(1, res.skippedCount);
        assertEquals("US-Reality-01", res.nodes.get(0).displayName());
        assertEquals("KR-Hy2", res.nodes.get(1).displayName());
    }

    // ---------- 3. SingBoxConfigBuilder ----------

    @Test
    public void singBoxConfigHasLoopbackMixedInboundAndNoTun() throws Exception {
        String json = SingBoxConfigBuilder.buildJson(VLESS_REALITY_URI, 18080);
        JSONObject root = new JSONObject(json);

        JSONArray inbounds = root.getJSONArray("inbounds");
        assertEquals(1, inbounds.length());
        JSONObject in0 = inbounds.getJSONObject(0);
        assertEquals("mixed", in0.getString("type"));
        assertEquals("127.0.0.1", in0.getString("listen"));
        assertEquals(18080, in0.getInt("listen_port"));
        assertFalse(json.contains("\"type\":\"tun\""));
        assertFalse(json.contains("\"address\":\"local\""));
        assertFalse(json.contains("\"auto_detect_interface\":true"));

        JSONArray outbounds = root.getJSONArray("outbounds");
        assertEquals("vless", outbounds.getJSONObject(0).getString("type"));
        assertEquals("proxy", outbounds.getJSONObject(0).getString("tag"));
        assertEquals("direct", outbounds.getJSONObject(1).getString("type"));
        assertEquals("proxy", root.getJSONObject("route").getString("final"));
    }

    // ---------- 4. ProxySubscriptionStore + 加密 + 搜索匹配 + 账号同步 ----------

    @Test
    public void subscriptionStoreEncryptsMatchesAndSyncsAccounts() throws Exception {
        InMemoryKv subKv = new InMemoryKv();
        InMemoryKv acctKv = new InMemoryKv();
        ProxyCrypto crypto = new ProxyCrypto(new ProxyCrypto.MemoryKeyProvider());

        ProxySubscriptionStore subStore = new ProxySubscriptionStore(subKv, crypto);
        AccountsStore acctStore = new AccountsStore(acctKv, crypto);

        SubscriptionParser.ParseResult parsed = SubscriptionParser.parse(
                VLESS_REALITY_URI + "\n" + VLESS_WS_URI + "\n" + HY2_URI, "subA");
        ProxySubscription sub = new ProxySubscription(
                "subA", "主力订阅", "https://sub.example.com/token=secret",
                1000L, parsed.nodes.size(), parsed.format, "");
        assertTrue(subStore.upsertSubscription(sub, parsed.nodes));

        // 磁盘中不应出现明文订阅 token 或 UUID
        assertFalse(subKv.getString("subscriptions", "").contains("token=secret"));
        assertFalse(subKv.getString("nodes", "").contains("11111111-1111-1111-1111-111111111111"));

        // 重载后可正常解密与多关键词搜索
        ProxySubscriptionStore reloaded = new ProxySubscriptionStore(subKv, crypto);
        assertEquals(3, reloaded.totalNodeCount());
        List<ProxyNode> matched = reloaded.searchNodes("us vless", "subA");
        assertEquals(1, matched.size());
        assertEquals("US-Reality-01", matched.get(0).displayName());

        // 绑定账号到 US-Reality-01
        Account a = acctStore.addDefault();
        a.proxy = matched.get(0).rawUri;
        a.proxySubId = "subA";
        a.proxyNodeName = "US-Reality-01";
        acctStore.save();

        // 模拟订阅刷新：US-Reality-01 换了新端口 8443
        String updatedVless = VLESS_REALITY_URI.replace(":443?", ":8443?");
        SubscriptionParser.ParseResult parsed2 = SubscriptionParser.parse(updatedVless, "subA");
        reloaded.upsertSubscription(sub, parsed2.nodes);
        int synced = reloaded.syncBoundAccounts(acctStore, "subA");
        assertEquals(1, synced);
        assertTrue(acctStore.findById(a.id).proxy.contains(":8443?"));
    }

    // ---------- 5. SingBoxBridge 状态机 ----------

    @Test
    public void bridgeReusesSameNodeAndRestartsOnNodeSwitch() {
        FakeBridgeEngine fake = new FakeBridgeEngine();
        SingBoxBridge.setEngineForTest(fake, new File("."));

        String p1 = SingBoxBridge.ensureStarted(VLESS_REALITY_URI);
        assertNotNull(p1);
        assertTrue(p1.startsWith("http://127.0.0.1:"));
        assertEquals(1, fake.startCount);

        // 相同节点不重复重启
        String p1Again = SingBoxBridge.ensureStarted(VLESS_REALITY_URI);
        assertEquals(p1, p1Again);
        assertEquals(1, fake.startCount);

        // 切换不同节点：加入多节点并行池，重载一次且同时保留两个节点端口
        String p2 = SingBoxBridge.ensureStarted(HY2_URI);
        assertNotNull(p2);
        assertEquals(2, fake.startCount);
        assertTrue(fake.lastConfigJson.contains("\"type\":\"hysteria2\""));
        assertTrue(fake.lastConfigJson.contains("\"type\":\"vless\""));

        // 切回第一个节点：命中并行端口池，0ms 复用不触发重载
        String p1Back = SingBoxBridge.ensureStarted(VLESS_REALITY_URI);
        assertEquals(p1, p1Back);
        assertEquals(2, fake.startCount);

        SingBoxBridge.stop();
        assertFalse(fake.running);
        assertEquals("", SingBoxBridge.getActiveLocalProxyUrl());
    }

    // ---------- 6. 脱敏 / 加密 / 协议标签 ----------

    @Test
    public void sanitizeStripAndProtocolLabelForBridgeProtocols() {
        assertTrue(ProxyCrypto.hasCredentials(VLESS_REALITY_URI));
        assertEquals("VLESS", ProxyProbe.protocolLabel(VLESS_REALITY_URI));
        assertEquals("HY2", ProxyProbe.protocolLabel(HY2_URI));

        String logSafe = ProxyHelper.sanitizeForLog(VLESS_REALITY_URI);
        assertEquals("vless://us.example.com:443", logSafe);
        assertFalse(logSafe.contains("11111111"));
        assertFalse(logSafe.contains("PUBKEY123456"));

        String stripped = AccountBackup.stripProxyCredentials(VLESS_REALITY_URI);
        assertEquals("vless://us.example.com:443", stripped);
        assertFalse(stripped.contains("11111111"));
    }

    @Test
    public void museAvatarHelperParsesPayloadAndDecodesDataUrl() throws Exception {
        String earlyHook = MuseAvatarHelper.buildEarlyBlobHookScript();
        assertTrue(earlyHook.contains("URL.createObjectURL"));
        String approvalsScript = MuseAvatarHelper.buildOpenApprovalsScript();
        assertTrue(approvalsScript.contains("Approvals"));
        assertTrue(approvalsScript.contains("data-hatch-avatar-interaction"));
        String statusScript = MuseAvatarHelper.buildOpenStatusPanelScript(false);
        assertTrue(statusScript.contains("wantApprovals=false"));
        assertTrue(statusScript.contains("hatch-nav-chat"));
        String script = MuseAvatarHelper.buildExtractScript();
        assertTrue(script.contains("__museNative"));
        assertTrue(script.contains("onPageAvatarVisibility"));
        assertTrue(script.contains("window.MuseAvatar.onMuseAvatar"));
        assertTrue(script.contains("onMuseVideoChunk"));
        assertTrue(script.contains("data-hatch-media-owner"));
        assertTrue(script.contains("data-hatch-avatar-slot"));
        assertTrue(TaskProbeHelper.buildStartScript().contains("__museNative"));
        assertTrue(MergedPoolBridgeHelper.buildStartBridgeScript("p1", "P1", 1L).contains("__museNative"));
        assertTrue(MediaDownloadHelper.buildWebFetchDownloadScript("tok1", "https://muse.ai/a.png").contains("__museNative"));
        assertFalse(MediaDownloadHelper.buildRevokeObjectUrlGuardScript().contains("__museRevokeGuarded"));
        assertTrue(MediaDownloadHelper.buildRevokeObjectUrlGuardScript().contains("[native code]"));

        byte[] sample = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A};
        String b64 = Base64.getEncoder().encodeToString(sample);
        byte[] fakeMp4 = new byte[300];
        fakeMp4[4] = 'f';
        fakeMp4[5] = 't';
        fakeMp4[6] = 'y';
        fakeMp4[7] = 'p';
        String mp4B64 = Base64.getEncoder().encodeToString(fakeMp4);
        String json = "{\"sig\":\"VIDEO|blob:https://muse.ai/19c5768a|\",\"videoUrl\":\"\","
                + "\"videoTxId\":\"v_123\",\"videoDataUrl\":\"data:video/mp4;base64," + mp4B64 + "\","
                + "\"videoMime\":\"video/mp4\",\"currentTimeMs\":1240,\"transitionMs\":500,"
                + "\"dataUrl\":\"data:image/png;base64," + b64 + "\","
                + "\"url\":\"https://cdn.muse.ai/static.webp\"}";
        MuseAvatarHelper.AvatarPayload p = MuseAvatarHelper.parsePayload(json);
        assertNotNull(p);
        assertEquals("VIDEO|blob:https://muse.ai/19c5768a|", p.signature);
        assertEquals("v_123", p.videoTxId);
        assertEquals(1240, p.currentTimeMs);
        assertEquals(500, p.transitionMs);
        assertEquals("https://cdn.muse.ai/static.webp", p.url);
        byte[] decodedVid = MuseAvatarHelper.decodeDataUrlVideo(p.videoDataUrl);
        assertNotNull(decodedVid);
        assertEquals(fakeMp4.length, decodedVid.length);
        byte[] decodedRaw = MuseAvatarHelper.decodeRawBase64Video(mp4B64);
        assertNotNull(decodedRaw);
        assertEquals(fakeMp4.length, decodedRaw.length);
        byte[] decoded = MuseAvatarHelper.decodeDataUrlPng(p.dataUrl);
        assertNotNull(decoded);

        // 验证多号常驻上限与后台保活配置持久化 + LruAccountRegistry 动态扩容
        InMemoryKv kv = new InMemoryKv();
        AccountsStore s = new AccountsStore(kv, new ProxyCrypto(new ProxyCrypto.MemoryKeyProvider()));
        assertEquals(0, s.getWebViewCapacity());
        assertFalse(s.isBgKeepAliveEnabled());
        s.setWebViewCapacity(16);
        s.setBgKeepAliveEnabled(true);
        assertEquals(16, s.getWebViewCapacity());
        assertTrue(s.isBgKeepAliveEnabled());

        LruAccountRegistry<String> reg = new LruAccountRegistry<>(3);
        reg.setMaxAlive(16);
        assertEquals(16, reg.getMaxAlive());
        for (long i = 1; i <= 16; i++) {
            assertTrue(reg.touchAndEvict(i, "w" + i).isEmpty());
        }
        assertEquals(16, reg.size());
        assertEquals(sample.length, decoded.length);
        assertNull(MuseAvatarHelper.decodeDataUrlPng("not-a-data-url"));
    }

    @Test
    public void fingerprintProfileIsDeterministicCoherentAndPersistsTimezoneLanguage() throws Exception {
        String realUa = "Mozilla/5.0 (Linux; Android 14; Pixel 7) AppleWebKit/537.36 Chrome/134.0.6998.135 Mobile Safari/537.36";
        FingerprintProfile p1 = FingerprintProfile.resolve(1L, "aabbccddeeff", realUa, "America/Los_Angeles", "en-US", true);
        FingerprintProfile p1Same = FingerprintProfile.resolve(1L, "aabbccddeeff", realUa, "America/Los_Angeles", "en-US", true);
        FingerprintProfile p2 = FingerprintProfile.resolve(2L, "112233445566", realUa, "Asia/Tokyo", "ja-JP", true);

        // 相同种子完全确定，符合 Chrome 110+ UA-Reduction 规范（Android 10; K + MAJOR.0.0.0）
        assertEquals(p1.userAgent, p1Same.userAgent);
        assertEquals(p1.canvasNoiseSeed, p1Same.canvasNoiseSeed);
        assertEquals("134", p1.chromeMajor);
        assertTrue(p1.userAgent.contains("Linux; Android 10; K"));
        assertTrue(p1.userAgent.contains("Chrome/134.0.0.0"));
        assertTrue(p1.canvasNoiseSeed != p2.canvasNoiseSeed);
        assertTrue(p1.batteryLevel >= 0.38 && p1.batteryLevel <= 0.96);

        // 真实 Chromium 134 GREASE 顺序校验：[Chromium v134, Not:A-Brand v24, Google Chrome v134]
        assertEquals(3, p1.orderedBrands.size());
        assertEquals("Chromium", p1.orderedBrands.get(0).brand);
        assertEquals("Not:A-Brand", p1.orderedBrands.get(1).brand);
        assertEquals("24", p1.orderedBrands.get(1).majorVersion);
        assertEquals("Google Chrome", p1.orderedBrands.get(2).brand);

        // GPU 芯片系过滤校验（Qualcomm 与 ARM 绝不混配，且 ARM 池扩充后多号多样性充足）
        assertEquals("qualcomm", FingerprintProfile.detectHostGpuFamily("qcom kalama"));
        assertEquals("arm", FingerprintProfile.detectHostGpuFamily("mt6989 dimensity"));
        java.util.Set<String> armModels = new java.util.HashSet<>();
        for (int i = 0; i < 64; i++) {
            FingerprintProfile armFp = FingerprintProfile.resolve(100L + i, "arm_seed_" + i, realUa, "", "", true, "arm");
            assertFalse(armFp.model.startsWith("SM-S"));
            armModels.add(armFp.model);
        }
        assertTrue("ARM pool should expose >= 14 distinct models", armModels.size() >= 14);

        String js1 = FingerprintProfile.buildDocumentStartScript(p1, true);
        assertTrue(js1.contains("NavigatorUAData"));
        assertTrue(js1.contains("defProtoGetter(uadProto,'brands'"));
        assertTrue(js1.contains("architecture:'',bitness:''"));
        assertTrue(js1.contains("America/Los_Angeles"));
        assertTrue(js1.contains("en-US"));
        assertTrue(js1.contains("iceTransportPolicy='relay'"));
        assertTrue(js1.contains("setConfiguration"));
        assertTrue(js1.contains("getTimezoneOffset"));
        assertTrue(js1.contains("getHours"));
        assertTrue(js1.contains("getYear"));
        assertTrue(js1.contains("setHours"));
        assertTrue(js1.contains("origDateParse"));
        assertTrue(js1.contains("setUTCFullYear"));
        assertTrue(js1.contains("NATIVE_MAP.set(PatchedDate"));
        assertTrue(js1.contains("PatchedDate"));
        assertTrue(js1.contains("toTimeString"));
        assertTrue(js1.contains("toDateString"));
        assertTrue(js1.contains("DisplayNames"));
        assertTrue(js1.contains("Segmenter"));
        assertTrue(js1.contains("applyEdgeNoise"));
        assertTrue(js1.contains("OffscreenCanvas"));
        assertTrue(js1.contains("getImageData"));
        assertTrue(js1.contains("copyFromChannel"));
        assertTrue(js1.contains("nudgedChannels"));
        assertTrue(js1.contains("AnalyserNode"));
        assertTrue(js1.contains("BatteryManager"));
        assertTrue(js1.contains("checkBat"));
        assertTrue(js1.contains("contentWindow"));
        assertTrue(js1.contains("appendChild"));
        assertTrue(js1.contains("PatchedWorker"));
        assertTrue(js1.contains("PatchedSW"));
        assertTrue(js1.contains("blobCache"));
        assertTrue(js1.contains("lastTzSec"));
        assertTrue(js1.contains("firstElementChild"));
        assertTrue(js1.contains("collectFragIframes"));
        assertTrue(js1.contains("getWorkerBootstrap"));
        assertTrue(js1.contains("scratchCv"));
        assertFalse(js1.contains("__museFpApplied"));
        assertFalse(js1.contains("Symbol.for"));
        assertFalse(js1.contains("__museN"));
        assertEquals("en-US,en;q=0.9", p1.acceptLanguageHeader());
        assertEquals("en-US,en;q=0.9", FingerprintProfile.formatAcceptLanguage("en-US"));
        assertEquals("ja", FingerprintProfile.formatAcceptLanguage("ja"));
        assertEquals("", FingerprintProfile.formatAcceptLanguage("  "));

        // 扩充机型池（70+ 款，含 OPPO / realme / vivo / iQOO）与手动指定机型锁定校验
        assertTrue(FingerprintProfile.allDeviceSpecs().size() >= 70);
        assertNotNull(FingerprintProfile.findDeviceSpec("PKC110"));   // OPPO Find X8 Pro
        assertNotNull(FingerprintProfile.findDeviceSpec("RMX5010"));  // realme GT7 Pro
        assertNotNull(FingerprintProfile.findDeviceSpec("V2405A"));   // vivo X200 Pro
        assertNotNull(FingerprintProfile.findDeviceSpec("V2408A"));   // iQOO 13
        FingerprintProfile manualFp = FingerprintProfile.resolve(
                1L, "aabbccddeeff", realUa, "Asia/Shanghai", "zh-CN", true, "arm", "RMX5010");
        assertEquals("RMX5010", manualFp.model);
        assertEquals("realme GT7 Pro", manualFp.deviceLabel);
        assertEquals("15", manualFp.androidVersion);
        // 覆盖安装/导入旧版自定义型号也能永久保留不丢失
        FingerprintProfile customFp = FingerprintProfile.resolve(
                1L, "aabbccddeeff", realUa, "", "", true, "qualcomm", "RMX9999");
        assertEquals("RMX9999", customFp.model);

        // AccountJsonCodec + AccountBackup 持久化与导入导出往返验证 fpSeed / fpTimezone / fpLanguage / fpDeviceModel
        InMemoryKv kv = new InMemoryKv();
        AccountsStore store = new AccountsStore(kv, new ProxyCrypto(new ProxyCrypto.MemoryKeyProvider()));
        Account a = store.addDefault();
        assertFalse(a.fpSeed.isEmpty());
        a.fpSeed = "aabbccddeeff";
        a.fpTimezone = "Asia/Tokyo";
        a.fpLanguage = "ja-JP";
        a.fpDeviceModel = "PKC110";
        store.save();
        store.setFingerprintIsolationEnabled(true);

        String exported = AccountBackup.exportJson(store.all(), false);
        assertNotNull(exported);
        assertTrue(exported.contains("aabbccddeeff"));
        assertTrue(exported.contains("Asia/Tokyo"));
        assertTrue(exported.contains("ja-JP"));
        assertTrue(exported.contains("PKC110"));

        AccountsStore reloaded = new AccountsStore(kv, new ProxyCrypto(new ProxyCrypto.MemoryKeyProvider()));
        assertTrue(reloaded.isFingerprintIsolationEnabled());
        Account ra = reloaded.findById(a.id);
        assertNotNull(ra);
        assertEquals("aabbccddeeff", ra.fpSeed);
        assertEquals("Asia/Tokyo", ra.fpTimezone);
        assertEquals("ja-JP", ra.fpLanguage);
        assertEquals("PKC110", ra.fpDeviceModel);
    }

    @Test
    public void parseGladosFormats_SurgeQuantumultXSingBox114AndUserAgent() throws Exception {
        // 1. User-Agent 按 URL 精准匹配
        assertTrue(SubscriptionFetcher.selectUserAgent("https://update.glados-config.com/sfa/1/2").contains("1.14"));
        assertTrue(SubscriptionFetcher.selectUserAgent("https://update.glados-config.com/singbox/1/2").contains("1.14"));
        assertTrue(SubscriptionFetcher.selectUserAgent("https://update.glados-config.com/mihomo/1/glados.yaml").contains("mihomo"));
        assertTrue(SubscriptionFetcher.selectUserAgent("https://update.glados-config.com/surge/1/glados.network.conf").contains("Surge"));

        // 2. sing-box 1.14 endpoints + detour 清理
        String sb114 = "{\"outbounds\":[{\"type\":\"vless\",\"tag\":\"US-1\",\"server\":\"a.com\",\"server_port\":443,\"uuid\":\"u1\",\"detour\":\"relay\"}],"
                + "\"endpoints\":[{\"type\":\"wireguard\",\"tag\":\"WG-1\",\"address\":[\"10.0.0.2/32\"],\"private_key\":\"pk\",\"peers\":[{\"address\":\"b.com\",\"port\":51820,\"public_key\":\"pub\"}]}]}";
        SubscriptionParser.ParseResult sbRes = SubscriptionParser.parse(sb114, "g-sb");
        assertEquals(2, sbRes.nodes.size());
        JSONObject out0 = ProxyUriParser.toSingBoxOutbound(sbRes.nodes.get(0).rawUri);
        assertFalse(out0.has("detour"));
        String wgCfg = SingBoxConfigBuilder.buildJson(sbRes.nodes.get(1).rawUri, 19000);
        assertTrue(wgCfg.contains("\"endpoints\""));
        assertTrue(wgCfg.contains("\"default_domain_resolver\":\"dns-direct\""));

        // 3. Surge / Surfboard .conf
        String surgeConf = "[General]\nloglevel = notify\n[Proxy]\n"
                + "Direct = direct\n"
                + "HK-Trojan = trojan, hk.glados.io, 443, password=tpw, sni=hk.glados.io\n"
                + "US-VMess = vmess, us.glados.io, 443, username=u-123, ws=true, ws-path=/ws, ws-headers=Host:cdn.glados.io, tls=true\n";
        SubscriptionParser.ParseResult surgeRes = SubscriptionParser.parse(surgeConf, "g-surge");
        assertEquals(SubscriptionParser.FORMAT_SURGE, surgeRes.format);
        assertEquals(2, surgeRes.nodes.size());
        assertEquals("HK-Trojan", surgeRes.nodes.get(0).displayName());
        assertEquals("US-VMess", surgeRes.nodes.get(1).displayName());

        // 4. QuantumultX
        String qxConf = "[server_local]\n"
                + "trojan=sg.glados.io:443, password=qpw, over-tls=true, tls-host=sg.glados.io, tag=SG-QX\n"
                + "shadowsocks=jp.glados.io:8388, method=aes-256-gcm, password=spw, tag=JP-QX\n";
        SubscriptionParser.ParseResult qxRes = SubscriptionParser.parse(qxConf, "g-qx");
        assertEquals(SubscriptionParser.FORMAT_QUANTUMULTX, qxRes.format);
        assertEquals(2, qxRes.nodes.size());
        assertEquals("SG-QX", qxRes.nodes.get(0).displayName());
        assertEquals("JP-QX", qxRes.nodes.get(1).displayName());
    }

    // ---------- Helpers ----------

    private static final class FakeBridgeEngine implements BridgeEngine {
        boolean running;
        int startCount;
        String lastConfigJson;

        @Override public boolean isAvailable() { return true; }

        @Override
        public void start(File baseDir, File workDir, File tempDir, String configJson) {
            running = true;
            startCount++;
            lastConfigJson = configJson;
        }

        @Override public void stop() { running = false; }
        @Override public boolean isRunning() { return running; }
    }

    private static final class InMemoryKv implements KeyValueStore {
        private final Map<String, Object> data = new HashMap<>();

        @Override
        public String getString(String key, String def) {
            Object v = data.get(key);
            return v instanceof String ? (String) v : def;
        }

        @Override
        public long getLong(String key, long def) {
            Object v = data.get(key);
            return v instanceof Long ? (Long) v : def;
        }

        @Override
        public boolean getBoolean(String key, boolean def) {
            Object v = data.get(key);
            return v instanceof Boolean ? (Boolean) v : def;
        }

        @Override public void putString(String key, String value) { data.put(key, value); }
        @Override public void putLong(String key, long value) { data.put(key, value); }
        @Override public void putBoolean(String key, boolean value) { data.put(key, value); }

        @Override
        public void putAll(Map<String, Object> values) {
            data.putAll(values);
        }

        @Override
        public boolean commitAll(Map<String, Object> values) {
            data.putAll(values);
            return true;
        }
    }
}
