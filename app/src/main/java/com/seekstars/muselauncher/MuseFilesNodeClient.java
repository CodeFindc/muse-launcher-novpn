package com.seekstars.muselauncher;

import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 安卓端原生 Muse 本地文件节点客户端（复刻 Muse_6.20.0.0-Windows 的 Muse.Core.Node 协议）：
 * - 经由 NativeNoiseClient（Noise XX 隧道 + 账号 Fail-Closed 代理）订阅 POST /chat/subscribe；
 * - 通过 POST /client/register-capabilities 注册持久 client_id 与全部 13 项 files.* 工具；
 * - 维持 POST /api/ping 心跳与指数退避自动重连；
 * - 收到服务端 client.invoke 后按本地目录边界与读/写审批策略执行，经 POST /client/invoke-result 回执。
 */
public final class MuseFilesNodeClient {

    public static final String PLATFORM_ANDROID = "android";
    public static final String CLIENT_VERSION = "6.20.0.0";
    public static final int MAX_INVOKE_ID_LEN = 256;
    public static final int MAX_RESULT_BYTES = 16_711_680;
    public static final String PATH_CHAT_SUBSCRIBE = "/chat/subscribe";
    public static final String PATH_REGISTER_CAPABILITIES = "/client/register-capabilities";
    public static final String PATH_INVOKE_RESULT = "/client/invoke-result";
    public static final String PATH_PING = "/api/ping";

    private static final long KEEPALIVE_INTERVAL_MS = 25_000L;
    private static final int MAX_IN_FLIGHT = 64;
    private static final int REMEMBERED_IDS = 256;
    private static final int MAX_AUDIT = 500;
    private static final long TASK_GRANT_MS = 5L * 60L * 1000L;

    public enum ConnectionState {
        STOPPED,
        CONNECTING,
        REGISTERED,
        RECONNECTING,
        UNPAIRED,
        FAILED
    }

    public interface StateListener {
        void onStateChanged(ConnectionState state, String message);
    }

    public interface AuditListener {
        void onAuditLogged(LocalFilesPolicy.AuditEntry entry);
    }

    public interface ApprovalHandler {
        LocalFilesPolicy.ApprovalDecision requestApproval(LocalFilesPolicy.ApprovalRequest request, long timeoutMs);
    }

    public static final class EndpointConfig {
        public final long accountId;
        public final String accountName;
        public final String clientId;
        public final String edgeBaseUrl;
        public final String vmId;
        public final String jwt;
        public final String notaryToken;
        public final String userAgent;
        public final String rawProxy;
        public final String acceptLanguage;

        public EndpointConfig(long accountId, String accountName, String clientId,
                              String edgeBaseUrl, String vmId, String jwt, String notaryToken,
                              String userAgent, String rawProxy, String acceptLanguage) {
            this.accountId = accountId;
            this.accountName = accountName == null ? "" : accountName;
            this.clientId = clientId == null ? "" : clientId;
            this.edgeBaseUrl = (edgeBaseUrl == null || edgeBaseUrl.trim().isEmpty()) ? "https://hatch.metaaivm.com/" : edgeBaseUrl.trim();
            this.vmId = vmId == null ? "" : vmId.trim();
            this.jwt = jwt == null ? "" : jwt.trim();
            this.notaryToken = notaryToken == null ? "" : notaryToken.trim();
            this.userAgent = (userAgent == null || userAgent.trim().isEmpty()) ? JarvisFsClient.DEFAULT_USER_AGENT : userAgent.trim();
            this.rawProxy = rawProxy == null ? "" : rawProxy.trim();
            this.acceptLanguage = acceptLanguage == null ? "" : acceptLanguage.trim();
        }
    }

    public static final class InvokeEnvelope {
        public final String invokeId;
        public final String command;
        public final JSONObject args;
        public final int serverTimeoutMs;

        public InvokeEnvelope(String invokeId, String command, JSONObject args, int serverTimeoutMs) {
            this.invokeId = invokeId;
            this.command = command;
            this.args = args;
            this.serverTimeoutMs = serverTimeoutMs;
        }
    }

    /** 复刻 Muse.Core.Node.EventLineBuffer：从 /chat/subscribe 字节流安全切分 NDJSON（兼容 SSE data: 前缀）。 */
    public static final class EventLineBuffer {
        public static final int MAX_EVENT_BYTES = 16 * 1024 * 1024;
        public static final int MAX_LINES_PER_CHUNK = 4096;

        private final ByteArrayOutputStream lineBuf = new ByteArrayOutputStream(4096);
        private boolean discarding = false;

        public List<JSONObject> append(byte[] chunk) {
            List<JSONObject> out = new ArrayList<>();
            if (chunk == null || chunk.length == 0) return out;
            int lines = 0;
            for (byte b : chunk) {
                if (b == '\n') {
                    lines++;
                    if (lines > MAX_LINES_PER_CHUNK) {
                        reset();
                        break;
                    }
                    tryEmit(out);
                    lineBuf.reset();
                    discarding = false;
                    continue;
                }
                if (discarding) continue;
                if (lineBuf.size() >= MAX_EVENT_BYTES) {
                    discarding = true;
                    lineBuf.reset();
                    continue;
                }
                lineBuf.write(b);
            }
            return out;
        }

        public void reset() {
            lineBuf.reset();
            discarding = false;
        }

        private void tryEmit(List<JSONObject> out) {
            if (discarding || lineBuf.size() == 0) return;
            String text = new String(lineBuf.toByteArray(), StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) return;
            if (text.regionMatches(true, 0, "data:", 0, 5)) {
                text = text.substring(5).trim();
            }
            if (text.length() < 2 || text.charAt(0) != '{' || text.charAt(text.length() - 1) != '}') return;
            try {
                out.add(new JSONObject(text));
            } catch (Exception ignored) {
            }
        }
    }

    /** 协议帧构造与解析（与 Windows 端 MuseNodeProtocol 100% 字节级对齐）。 */
    public static final class Protocol {
        private static final Set<String> ENVELOPE_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
                "request_id", "invoke_id", "command_id", "node_id", "client_id", "idempotency_key", "timeout_ms", "command"
        )));

        public static JSONObject buildRegisterCapabilitiesPayload(String clientId, String displayName,
                                                                  String platform, String version, String workspaceHome) {
            JSONObject root = new JSONObject();
            try {
                String model = (Build.MODEL != null && !Build.MODEL.trim().isEmpty()) ? Build.MODEL.trim() : "Android";
                root.put("client_id", clientId);
                root.put("platform", platform != null && !platform.isEmpty() ? platform : PLATFORM_ANDROID);
                root.put("display_name", (displayName == null || displayName.trim().isEmpty()) ? ("Android (" + model + ")") : displayName.trim());
                root.put("version", (version == null || version.isEmpty()) ? CLIENT_VERSION : version);

                JSONObject meta = new JSONObject();
                meta.put("device_family", "Phone");
                meta.put("model_id", model);
                meta.put("is_wakeup_supported", false);
                meta.put("delivery_app", "hatch");
                root.put("device_metadata", meta);
                root.put("enabled_permissions", new JSONArray());

                JSONObject caps = new JSONObject();
                caps.put("data_sources", new JSONObject());
                caps.put("device_commands", LocalFilesCommandEngine.buildOfficialDeviceCommandsJson(workspaceHome));
                caps.put("hatch_app_commands", new JSONObject());
                root.put("capabilities", caps);
            } catch (Exception ignored) {
            }
            return root;
        }

        public static InvokeEnvelope tryParseClientInvoke(JSONObject evt) {
            if (evt == null) return null;
            String eventName = evt.optString("event", "");
            String methodName = evt.optString("method", "");
            JSONObject payload = null;
            if ("client.invoke".equals(eventName)) {
                payload = evt.optJSONObject("payload");
                if (payload == null) payload = evt.optJSONObject("params");
            } else if ("client.invoke".equals(methodName)) {
                payload = evt.optJSONObject("params");
                if (payload == null) payload = evt.optJSONObject("payload");
            }
            if (payload == null) return null;

            String invokeId = firstNonEmpty(payload.optString("invoke_id", ""),
                    payload.optString("request_id", ""), evt.optString("id", ""));
            String command = firstNonEmpty(payload.optString("command", ""), payload.optString("command_id", ""));
            if (invokeId.isEmpty() || invokeId.length() > MAX_INVOKE_ID_LEN || command.isEmpty()) return null;

            JSONObject args = new JSONObject();
            String paramsJson = payload.optString("params_json", "");
            if (!paramsJson.trim().isEmpty()) {
                try {
                    args = new JSONObject(paramsJson);
                } catch (Exception ignored) {
                }
            } else if (payload.optJSONObject("params") != null) {
                args = payload.optJSONObject("params");
            } else {
                Iterator<String> it = payload.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (!ENVELOPE_KEYS.contains(k)) {
                        try { args.put(k, payload.get(k)); } catch (Exception ignored) {}
                    }
                }
            }
            int timeoutMs = payload.optInt("timeout_ms", 90_000);
            if (timeoutMs <= 0) timeoutMs = 90_000;
            return new InvokeEnvelope(invokeId, command, args, timeoutMs);
        }

        public static boolean isUnpairedEvent(JSONObject evt, String ownClientId) {
            if (evt == null || !"node.unpaired".equals(evt.optString("event", ""))) return false;
            JSONObject p = evt.optJSONObject("payload");
            String id = p != null ? p.optString("node_id", "") : "";
            return id.isEmpty() || id.equalsIgnoreCase(ownClientId);
        }

        public static int tryGetServiceNoticeCode(JSONObject evt) {
            if (evt == null || !"service.notice".equals(evt.optString("event", ""))) return -1;
            JSONObject p = evt.optJSONObject("payload");
            return p != null ? p.optInt("code", -1) : -1;
        }

        public static JSONObject buildInvokeResultPayload(String clientId, String invokeId, String command,
                                                          LocalFilesCommandEngine.CommandResult result) {
            JSONObject env = new JSONObject();
            try {
                env.put("client_id", clientId);
                env.put("invoke_id", invokeId);
                env.put("command", command);
                env.put("ok", result.ok);
                if (result.ok) {
                    JSONObject p = result.payload != null ? result.payload : new JSONObject().put("ok", true);
                    env.put("payload_json", p.toString());
                    if (!result.files.isEmpty()) {
                        JSONArray arr = new JSONArray();
                        for (LocalFilesCommandEngine.NodeAttachment att : result.files) {
                            JSONObject f = new JSONObject();
                            f.put("name", att.name);
                            f.put("mime_type", att.mimeType);
                            f.put("data_base64", Base64.getEncoder().encodeToString(att.data));
                            arr.put(f);
                        }
                        env.put("files", arr);
                    }
                } else {
                    JSONObject err = new JSONObject();
                    err.put("code", (result.errorCode == null || result.errorCode.isEmpty()) ? "internal_error" : result.errorCode);
                    err.put("message", (result.errorMessage == null || result.errorMessage.isEmpty()) ? "The command failed." : result.errorMessage);
                    env.put("error", err);
                }

                if (env.toString().getBytes(StandardCharsets.UTF_8).length > MAX_RESULT_BYTES) {
                    JSONObject tooLarge = new JSONObject();
                    tooLarge.put("client_id", clientId);
                    tooLarge.put("invoke_id", invokeId);
                    tooLarge.put("command", command);
                    tooLarge.put("ok", false);
                    JSONObject err = new JSONObject();
                    err.put("code", "too_large");
                    err.put("message", "The result was too large to send.");
                    tooLarge.put("error", err);
                    return tooLarge;
                }
            } catch (Exception ignored) {
            }
            return env;
        }

        private static String firstNonEmpty(String... vals) {
            for (String v : vals) {
                if (v != null && !v.trim().isEmpty()) return v.trim();
            }
            return "";
        }
    }

    /** 复用活跃 Noise 连接执行 files.upload 与 files.download 双向传输。 */
    private static final class NoiseVmTransferBridge implements LocalFilesCommandEngine.VmFileTransferBridge {
        private static final int RANGE_BYTES = 8 * 1024 * 1024;
        private final NativeNoiseClient noise;
        private final String jwt;

        NoiseVmTransferBridge(NativeNoiseClient noise, String jwt) {
            this.noise = noise;
            this.jwt = jwt == null ? "" : jwt;
        }

        @Override
        public LocalFilesCommandEngine.VmUploadOutcome uploadFileToVm(File localFile, String originalName) throws Exception {
            String safe = JarvisFsClient.sanitizeFilename(originalName == null || originalName.isEmpty() ? "file" : originalName);
            String target = "uploads/" + UUID.randomUUID().toString().replace("-", "") + "/" + safe;
            NativeNoiseClient.HttpResult r = noise.uploadMultipartOnOpen("/fs/upload", target, localFile, false, false, null);
            if (!r.ok()) {
                r = noise.uploadViaFsWriteOnOpen(target, localFile, false, null);
            }
            if (!r.ok()) {
                return new LocalFilesCommandEngine.VmUploadOutcome(false, null, 0L, r.error != null ? r.error : ("HTTP " + r.status));
            }
            String outPath = target;
            long written = localFile.length();
            try {
                JSONObject j = new JSONObject(r.text());
                if (j.has("path") && !j.optString("path").isEmpty()) outPath = j.optString("path");
                else if (j.optJSONObject("result") != null && !j.optJSONObject("result").optString("path").isEmpty()) {
                    outPath = j.optJSONObject("result").optString("path");
                }
                if (j.has("bytes_written")) written = j.optLong("bytes_written", written);
            } catch (Exception ignored) {
            }
            return new LocalFilesCommandEngine.VmUploadOutcome(true, outPath, written, null);
        }

        @Override
        public LocalFilesCommandEngine.VmDownloadOutcome downloadFileFromVm(String vmPath, long maxBytes) throws Exception {
            List<String[]> auth = jwt.isEmpty() ? null : Collections.singletonList(new String[]{"Authorization", "Bearer " + jwt});
            JSONObject req = new JSONObject();
            req.put("path", vmPath);
            NativeNoiseClient.HttpResult statResp = noise.requestOnOpenWithHeaders("POST", "/fs/stat",
                    "application/json", req.toString().getBytes(StandardCharsets.UTF_8), auth);
            if (statResp.status == 404) {
                return new LocalFilesCommandEngine.VmDownloadOutcome(false, null, "not_found", "No file at that path on the VM.");
            }
            if (!statResp.ok()) {
                return new LocalFilesCommandEngine.VmDownloadOutcome(false, null, "temporarily_unavailable",
                        statResp.error != null ? statResp.error : ("VM stat HTTP " + statResp.status));
            }
            String kind = "";
            long size = -1L;
            try {
                JSONObject j = new JSONObject(statResp.text());
                JSONObject src = j.optJSONObject("result") != null ? j.optJSONObject("result") : j;
                kind = src.optString("kind", "");
                size = src.optLong("size", -1L);
            } catch (Exception ignored) {
            }
            if (!"file".equalsIgnoreCase(kind)) {
                return new LocalFilesCommandEngine.VmDownloadOutcome(false, null, "invalid_params", "VM path is not a regular file.");
            }
            if (size < 0 || size > maxBytes) {
                return new LocalFilesCommandEngine.VmDownloadOutcome(false, null, "invalid_params", "VM file exceeds size limit.");
            }
            if (size == 0) {
                return new LocalFilesCommandEngine.VmDownloadOutcome(true, new byte[0], null, null);
            }

            String[] segs = vmPath.split("/");
            StringBuilder rawPath = new StringBuilder("/fs/raw/");
            for (int i = 0; i < segs.length; i++) {
                if (i > 0) rawPath.append('/');
                rawPath.append(URLEncoder.encode(segs[i], "UTF-8").replace("+", "%20"));
            }

            byte[] out = new byte[(int) size];
            long off = 0;
            while (off < size) {
                long end = Math.min(size - 1, off + RANGE_BYTES - 1);
                List<String[]> hdrs = new ArrayList<>();
                hdrs.add(new String[]{"Range", "bytes=" + off + "-" + end});
                if (!jwt.isEmpty()) hdrs.add(new String[]{"Authorization", "Bearer " + jwt});
                NativeNoiseClient.HttpResult resp = noise.requestOnOpenWithHeaders("GET", rawPath.toString(), null, new byte[0], hdrs);
                if (!resp.ok() && resp.status != 206) {
                    return new LocalFilesCommandEngine.VmDownloadOutcome(false, null, "temporarily_unavailable",
                            resp.error != null ? resp.error : ("VM download HTTP " + resp.status));
                }
                if (resp.body == null || resp.body.length == 0) {
                    return new LocalFilesCommandEngine.VmDownloadOutcome(false, null, "temporarily_unavailable", "VM returned empty chunk.");
                }
                int copy = (int) Math.min(resp.body.length, size - off);
                System.arraycopy(resp.body, 0, out, (int) off, copy);
                off += copy;
            }
            return new LocalFilesCommandEngine.VmDownloadOutcome(true, out, null, null);
        }
    }

    private final LocalFilesPolicy.ConfigSupplier configSupplier;
    private final LocalFilesCommandEngine engine;
    private final Object stateLock = new Object();
    private final Set<String> seenIds = new HashSet<>();
    private final Queue<String> seenOrder = new ArrayDeque<>();
    private final List<LocalFilesPolicy.AuditEntry> auditLog = new ArrayList<>();
    private final CopyOnWriteArrayList<StateListener> stateListeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<AuditListener> auditListeners = new CopyOnWriteArrayList<>();
    private final AtomicInteger inFlight = new AtomicInteger(0);
    private final AtomicInteger generation = new AtomicInteger(0);
    private final ExecutorService invokeExec = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "muse-files-invoke");
        t.setDaemon(true);
        return t;
    });

    private volatile ConnectionState state = ConnectionState.STOPPED;
    private volatile String statusMessage = "未连接";
    private volatile int registeredCommandCount = 0;
    private volatile long taskGrantUntilMs = 0L;
    private volatile ApprovalHandler approvalHandler;
    private volatile Thread supervisorThread;
    private volatile NativeNoiseClient activeNoise;
    private volatile long activeSubscribeStreamId = 0L;
    private volatile long activeAccountId = -1L;

    public MuseFilesNodeClient(LocalFilesPolicy.ConfigSupplier configSupplier, LocalFilesCommandEngine engine) {
        this.configSupplier = configSupplier;
        this.engine = engine;
    }

    public LocalFilesCommandEngine getEngine() { return engine; }
    public ConnectionState getState() { return state; }
    public String getStatusMessage() { return statusMessage; }
    public int getRegisteredCommandCount() { return registeredCommandCount; }
    public long getActiveAccountId() { return activeAccountId; }
    public boolean isTaskGrantActive() { return System.currentTimeMillis() < taskGrantUntilMs; }
    public void revokeTaskGrant() { taskGrantUntilMs = 0L; }
    public void setApprovalHandler(ApprovalHandler handler) { this.approvalHandler = handler; }

    public void addStateListener(StateListener l) { if (l != null) stateListeners.addIfAbsent(l); }
    public void removeStateListener(StateListener l) { stateListeners.remove(l); }
    public void addAuditListener(AuditListener l) { if (l != null) auditListeners.addIfAbsent(l); }
    public void removeAuditListener(AuditListener l) { auditListeners.remove(l); }

    public List<LocalFilesPolicy.AuditEntry> getAuditLog() {
        synchronized (stateLock) { return new ArrayList<>(auditLog); }
    }

    public void clearAuditLog() {
        synchronized (stateLock) { auditLog.clear(); }
    }

    public void start(EndpointConfig ep) {
        if (ep == null || ep.vmId.isEmpty() || ep.jwt.isEmpty()) {
            setState(ConnectionState.FAILED, "当前账号尚未捕获到 Muse VM 凭据（请先打开 muse.ai 对话页）");
            return;
        }
        stop();
        final int myGen = generation.incrementAndGet();
        activeAccountId = ep.accountId;
        setState(ConnectionState.CONNECTING, "正在连接 Muse VM…");
        Thread t = new Thread(() -> supervisorLoop(ep, myGen), "muse-files-node");
        t.setDaemon(true);
        supervisorThread = t;
        t.start();
    }

    public void stop() {
        generation.incrementAndGet();
        activeAccountId = -1L;
        NativeNoiseClient n = activeNoise;
        long sid = activeSubscribeStreamId;
        activeNoise = null;
        activeSubscribeStreamId = 0L;
        if (n != null) {
            invokeExec.execute(() -> {
                try { if (sid > 0) n.unsubscribeStream(sid); } catch (Throwable ignored) {}
                try { n.close(); } catch (Throwable ignored) {}
            });
        }
        Thread t = supervisorThread;
        supervisorThread = null;
        if (t != null) t.interrupt();
        registeredCommandCount = 0;
        setState(ConnectionState.STOPPED, "已停止本地文件节点");
    }

    private void supervisorLoop(EndpointConfig ep, int myGen) {
        int backoffSec = 2;
        while (generation.get() == myGen && !Thread.currentThread().isInterrupted()) {
            try {
                int outcome = runSingleSession(ep, myGen);
                if (generation.get() != myGen) return;
                if (outcome == 2) {
                    setState(ConnectionState.UNPAIRED, "服务端已移除此节点配对，需重新手动连接");
                    return;
                }
                backoffSec = outcome == 1 ? 2 : Math.min(30, backoffSec * 2);
                setState(ConnectionState.RECONNECTING, "连接已断开，" + backoffSec + "s 后自动重连…");
            } catch (Throwable t) {
                if (generation.get() != myGen) return;
                backoffSec = Math.min(30, backoffSec * 2);
                setState(ConnectionState.RECONNECTING, "连接异常（" + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()) + "），" + backoffSec + "s 后重试…");
            }
            try {
                Thread.sleep(backoffSec * 1000L);
            } catch (InterruptedException ie) {
                return;
            }
        }
    }

    /** 返回 0=未注册断开，1=曾注册成功断开，2=被服务端 unpair */
    private int runSingleSession(EndpointConfig ep, int myGen) throws Exception {
        setState(ConnectionState.CONNECTING, "正在建立 Noise XX 加密隧道…");
        NativeNoiseClient noise = new NativeNoiseClient(
                ep.edgeBaseUrl, ep.vmId, ep.jwt, ep.notaryToken, ep.userAgent, ep.rawProxy, ep.acceptLanguage,
                NativeNoiseClient.OFFICIAL_NODE_APP_ID, NativeNoiseClient.OFFICIAL_NODE_APP_VERSION);
        activeNoise = noise;
        final CountDownLatch streamClosed = new CountDownLatch(1);
        final AtomicBoolean unpaired = new AtomicBoolean(false);
        final EventLineBuffer lineBuf = new EventLineBuffer();
        final NoiseVmTransferBridge vmBridge = new NoiseVmTransferBridge(noise, ep.jwt);

        try {
            noise.connect();
            if (generation.get() != myGen) return 0;

            NativeNoiseClient.SubscribeResult sub = noise.subscribeStream(
                    PATH_CHAT_SUBSCRIBE,
                    "{}".getBytes(StandardCharsets.UTF_8),
                    new NativeNoiseClient.EventStreamListener() {
                        @Override
                        public void onChunk(byte[] data) {
                            if (generation.get() != myGen) return;
                            List<JSONObject> events = lineBuf.append(data);
                            for (JSONObject evt : events) {
                                if (Protocol.isUnpairedEvent(evt, ep.clientId)) {
                                    unpaired.set(true);
                                    streamClosed.countDown();
                                    return;
                                }
                                int notice = Protocol.tryGetServiceNoticeCode(evt);
                                if (notice == 1001 || notice == 1006 || notice == 1012) {
                                    streamClosed.countDown();
                                    return;
                                }
                                InvokeEnvelope inv = Protocol.tryParseClientInvoke(evt);
                                if (inv != null) {
                                    invokeExec.execute(() -> handleInvoke(noise, vmBridge, ep, inv, myGen));
                                }
                            }
                        }

                        @Override
                        public void onEnded(String reason) {
                            streamClosed.countDown();
                        }
                    },
                    20_000L);

            if (!sub.response.ok()) {
                setState(ConnectionState.FAILED, "订阅 /chat/subscribe 失败: "
                        + (sub.response.error != null ? sub.response.error : ("HTTP " + sub.response.status)));
                return 0;
            }
            activeSubscribeStreamId = sub.streamId;

            String model = (Build.MODEL != null && !Build.MODEL.trim().isEmpty()) ? Build.MODEL.trim() : "Android";
            JSONObject regPayload = Protocol.buildRegisterCapabilitiesPayload(
                    ep.clientId,
                    "Android (" + model + ")",
                    PLATFORM_ANDROID,
                    CLIENT_VERSION,
                    engine.getPolicy().getWorkspaceHome());

            NativeNoiseClient.HttpResult regResp = noise.requestOnOpen(
                    "POST", PATH_REGISTER_CAPABILITIES, "application/json",
                    regPayload.toString().getBytes(StandardCharsets.UTF_8));
            if (!regResp.ok()) {
                setState(ConnectionState.FAILED, "注册节点失败: "
                        + (regResp.error != null ? regResp.error : ("HTTP " + regResp.status)));
                return 0;
            }

            registeredCommandCount = LocalFilesCommandEngine.ALL_COMMANDS.size();
            setState(ConnectionState.REGISTERED,
                    "已注册原生文件节点（" + registeredCommandCount + " 项 files.* 在线 · 代理: " + noise.proxyMode() + "）");

            while (generation.get() == myGen && !Thread.currentThread().isInterrupted()) {
                if (streamClosed.await(KEEPALIVE_INTERVAL_MS, TimeUnit.MILLISECONDS)) break;
                if (generation.get() != myGen) break;
                NativeNoiseClient.HttpResult ping = noise.requestOnOpen(
                        "POST", PATH_PING, "application/json",
                        "{\"presence\":\"active\"}".getBytes(StandardCharsets.UTF_8));
                if (!ping.ok()) break;
            }
            return unpaired.get() ? 2 : 1;
        } finally {
            if (activeNoise == noise) {
                activeNoise = null;
                activeSubscribeStreamId = 0L;
            }
            try { noise.close(); } catch (Throwable ignored) {}
        }
    }

    private void handleInvoke(NativeNoiseClient noise, LocalFilesCommandEngine.VmFileTransferBridge vmBridge,
                              EndpointConfig ep, InvokeEnvelope inv, int myGen) {
        if (generation.get() != myGen) return;
        if (!claimInvokeId(inv.invokeId)) return;
        if (inFlight.incrementAndGet() > MAX_IN_FLIGHT) {
            inFlight.decrementAndGet();
            deliverResult(noise, ep.clientId, inv,
                    LocalFilesCommandEngine.CommandResult.fail("temporarily_unavailable", "Too many file operations in flight."), myGen);
            return;
        }

        long t0 = System.currentTimeMillis();
        LocalFilesCommandEngine.CommandResult res;
        String targetPath = extractAuditTarget(inv.args);
        try {
            LocalFilesPolicy.Config cfg = configSupplier.get();
            boolean needApprove = LocalFilesPolicy.requiresApproval(inv.command, cfg, isTaskGrantActive());
            if (needApprove) {
                ApprovalHandler handler = approvalHandler;
                if (handler == null) {
                    res = LocalFilesCommandEngine.CommandResult.fail("permission_denied", "File operation requires user approval in Muse Launcher.");
                } else {
                    LocalFilesPolicy.ApprovalRequest req = new LocalFilesPolicy.ApprovalRequest(
                            inv.invokeId, inv.command, engine.describeAction(inv.command, inv.args),
                            inv.args.toString(), "files.delete".equals(inv.command));
                    long waitMs = Math.max(15_000L, Math.min(95_000L, inv.serverTimeoutMs - 5_000L));
                    LocalFilesPolicy.ApprovalDecision dec = handler.requestApproval(req, waitMs);
                    if (dec == null || dec == LocalFilesPolicy.ApprovalDecision.DENY) {
                        res = LocalFilesCommandEngine.CommandResult.fail("permission_denied", "The user declined this local file operation.");
                    } else {
                        if (dec == LocalFilesPolicy.ApprovalDecision.ALLOW_FOR_TASK && !"files.delete".equals(inv.command)) {
                            taskGrantUntilMs = System.currentTimeMillis() + TASK_GRANT_MS;
                        }
                        res = engine.execute(inv.command, inv.args, vmBridge);
                    }
                }
            } else {
                res = engine.execute(inv.command, inv.args, vmBridge);
            }
        } catch (Throwable t) {
            res = LocalFilesCommandEngine.CommandResult.fail("internal_error",
                    t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
        } finally {
            inFlight.decrementAndGet();
        }

        long cost = Math.max(0L, System.currentTimeMillis() - t0);
        recordAudit(new LocalFilesPolicy.AuditEntry(
                System.currentTimeMillis(), inv.command, targetPath, res.ok,
                res.ok ? res.summary : (res.errorCode + ": " + res.errorMessage), cost));
        deliverResult(noise, ep.clientId, inv, res, myGen);
    }

    private void deliverResult(NativeNoiseClient noise, String clientId, InvokeEnvelope inv,
                               LocalFilesCommandEngine.CommandResult res, int myGen) {
        byte[] bytes = Protocol.buildInvokeResultPayload(clientId, inv.invokeId, inv.command, res)
                .toString().getBytes(StandardCharsets.UTF_8);
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (generation.get() != myGen || !noise.isConnected()) return;
            try {
                NativeNoiseClient.HttpResult resp = noise.requestOnOpen("POST", PATH_INVOKE_RESULT, "application/json", bytes);
                if (resp.ok()) return;
            } catch (Throwable ignored) {
            }
            if (attempt < 3) {
                try { Thread.sleep(500L * attempt); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private boolean claimInvokeId(String id) {
        synchronized (stateLock) {
            if (!seenIds.add(id)) return false;
            seenOrder.add(id);
            while (seenOrder.size() > REMEMBERED_IDS) {
                String old = seenOrder.poll();
                if (old != null) seenIds.remove(old);
            }
            return true;
        }
    }

    private void recordAudit(LocalFilesPolicy.AuditEntry entry) {
        synchronized (stateLock) {
            if (auditLog.size() >= MAX_AUDIT) auditLog.remove(0);
            auditLog.add(entry);
        }
        for (AuditListener l : auditListeners) {
            try { l.onAuditLogged(entry); } catch (Throwable ignored) {}
        }
    }

    private void setState(ConnectionState next, String msg) {
        state = next;
        statusMessage = msg == null ? "" : msg;
        for (StateListener l : stateListeners) {
            try { l.onStateChanged(state, statusMessage); } catch (Throwable ignored) {}
        }
    }

    private static String extractAuditTarget(JSONObject args) {
        if (args == null) return "";
        for (String k : new String[]{"path", "from_path", "vm_path", "paths_json"}) {
            String v = args.optString(k, "").trim();
            if (!v.isEmpty()) return v.length() > 120 ? (v.substring(0, 120) + "…") : v;
        }
        return "";
    }
}
