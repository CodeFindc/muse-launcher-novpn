package com.seekstars.muselauncher;

import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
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
    private static final int MAX_IN_FLIGHT = 16;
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

    public interface EndpointRefresher {
        EndpointConfig refresh();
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
        public final String deviceModel;

        public EndpointConfig(long accountId, String accountName, String clientId,
                              String edgeBaseUrl, String vmId, String jwt, String notaryToken,
                              String userAgent, String rawProxy, String acceptLanguage) {
            this(accountId, accountName, clientId, edgeBaseUrl, vmId, jwt, notaryToken,
                    userAgent, rawProxy, acceptLanguage, "");
        }

        public EndpointConfig(long accountId, String accountName, String clientId,
                              String edgeBaseUrl, String vmId, String jwt, String notaryToken,
                              String userAgent, String rawProxy, String acceptLanguage, String deviceModel) {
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
            this.deviceModel = deviceModel == null ? "" : deviceModel.trim();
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
            return buildRegisterCapabilitiesPayload(clientId, displayName, platform, version, workspaceHome, false, Collections.emptyList());
        }

        public static JSONObject buildRegisterCapabilitiesPayload(String clientId, String displayName,
                                                                  String platform, String version, String workspaceHome,
                                                                  boolean allowlistOnly, List<String> allowedFolders) {
            return buildRegisterCapabilitiesPayload(clientId, displayName, platform, version, workspaceHome,
                    allowlistOnly, allowedFolders, "");
        }

        public static JSONObject buildRegisterCapabilitiesPayload(String clientId, String displayName,
                                                                  String platform, String version, String workspaceHome,
                                                                  boolean allowlistOnly, List<String> allowedFolders,
                                                                  String deviceModel) {
            JSONObject root = new JSONObject();
            try {
                String model = (deviceModel != null && !deviceModel.trim().isEmpty())
                        ? deviceModel.trim()
                        : ((Build.MODEL != null && !Build.MODEL.trim().isEmpty()) ? Build.MODEL.trim() : "Android");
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
                caps.put("device_commands", LocalFilesCommandEngine.buildOfficialDeviceCommandsJson(workspaceHome, allowlistOnly, allowedFolders));
                caps.put("hatch_app_commands", new JSONObject());
                root.put("capabilities", caps);
            } catch (Exception ignored) {
            }
            return root;
        }

        /** 修复 Android AOSP JSONObject.optString 对 JSON null 返回字面 "null" 的差异。 */
        static String optStr(JSONObject obj, String key, String def) {
            if (obj == null || key == null || obj.isNull(key)) return def;
            String v = obj.optString(key, def);
            return v == null ? def : v;
        }

        public static InvokeEnvelope tryParseClientInvoke(JSONObject evt) {
            if (evt == null) return null;
            String eventName = optStr(evt, "event", "");
            String methodName = optStr(evt, "method", "");
            JSONObject payload = null;
            if ("client.invoke".equals(eventName)) {
                payload = evt.optJSONObject("payload");
                if (payload == null) payload = evt.optJSONObject("params");
            } else if ("client.invoke".equals(methodName)) {
                payload = evt.optJSONObject("params");
                if (payload == null) payload = evt.optJSONObject("payload");
            }
            if (payload == null) return null;

            String invokeId = firstNonEmpty(optStr(payload, "invoke_id", ""),
                    optStr(payload, "request_id", ""), optStr(evt, "id", ""));
            String command = firstNonEmpty(optStr(payload, "command", ""), optStr(payload, "command_id", ""));
            if (invokeId.isEmpty() || invokeId.length() > MAX_INVOKE_ID_LEN || command.isEmpty()) return null;

            JSONObject args = new JSONObject();
            String paramsJson = optStr(payload, "params_json", "");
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
            if (evt == null || !"node.unpaired".equals(optStr(evt, "event", ""))) return false;
            JSONObject p = evt.optJSONObject("payload");
            String id = p != null ? optStr(p, "node_id", "") : "";
            return id.isEmpty() || id.equalsIgnoreCase(ownClientId);
        }

        public static int tryGetServiceNoticeCode(JSONObject evt) {
            if (evt == null || !"service.notice".equals(optStr(evt, "event", ""))) return -1;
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
            NativeNoiseClient.HttpResult r = noise.uploadMultipartOnOpen("/fs/upload", target, localFile, false, false, null, false);
            if (!r.ok()) {
                r = noise.uploadViaFsWriteOnOpen(target, localFile, false, null, false);
            }
            if (!r.ok()) {
                return new LocalFilesCommandEngine.VmUploadOutcome(false, null, 0L, r.error != null ? r.error : ("HTTP " + r.status));
            }
            String outPath = target;
            long written = localFile.length();
            try {
                JSONObject j = new JSONObject(r.text());
                String p1 = Protocol.optStr(j, "path", "");
                if (!p1.isEmpty()) outPath = p1;
                else if (j.optJSONObject("result") != null) {
                    String p2 = Protocol.optStr(j.optJSONObject("result"), "path", "");
                    if (!p2.isEmpty()) outPath = p2;
                }
                if (j.has("bytes_written") && !j.isNull("bytes_written")) written = j.optLong("bytes_written", written);
            } catch (Exception ignored) {
            }
            return new LocalFilesCommandEngine.VmUploadOutcome(true, outPath, written, null);
        }

        @Override
        public LocalFilesCommandEngine.VmDownloadOutcome downloadFileFromVm(String vmPath, long maxBytes) throws Exception {
            File tmp = File.createTempFile("muse_vm_dl_", ".tmp");
            try {
                LocalFilesCommandEngine.VmStreamDownloadOutcome out = downloadFileFromVmToFile(vmPath, tmp, maxBytes);
                if (!out.ok) return new LocalFilesCommandEngine.VmDownloadOutcome(false, null, out.errorCode, out.errorMessage);
                byte[] data = java.nio.file.Files.readAllBytes(tmp.toPath());
                return new LocalFilesCommandEngine.VmDownloadOutcome(true, data, null, null);
            } finally {
                tmp.delete();
            }
        }

        /** 分块 Range 直写磁盘（零 50 MB 堆缓冲），且显式校验 HTTP 200 vs 206 防止忽略 Range 写坏文件。 */
        @Override
        public LocalFilesCommandEngine.VmStreamDownloadOutcome downloadFileFromVmToFile(
                String vmPath, File destTempFile, long maxBytes) throws Exception {
            List<String[]> auth = jwt.isEmpty() ? null : Collections.singletonList(new String[]{"Authorization", "Bearer " + jwt});
            JSONObject req = new JSONObject();
            req.put("path", vmPath);
            NativeNoiseClient.HttpResult statResp = noise.requestOnOpenWithHeaders("POST", "/fs/stat",
                    "application/json", req.toString().getBytes(StandardCharsets.UTF_8), auth, false);
            if (statResp.status == 404) {
                return new LocalFilesCommandEngine.VmStreamDownloadOutcome(false, 0L, "not_found", "No file at that path on the VM.");
            }
            if (!statResp.ok()) {
                return new LocalFilesCommandEngine.VmStreamDownloadOutcome(false, 0L, "temporarily_unavailable",
                        statResp.error != null ? statResp.error : ("VM stat HTTP " + statResp.status));
            }
            String kind = "";
            long size = -1L;
            try {
                JSONObject j = new JSONObject(statResp.text());
                JSONObject src = j.optJSONObject("result") != null ? j.optJSONObject("result") : j;
                kind = Protocol.optStr(src, "kind", "");
                size = src.optLong("size", -1L);
            } catch (Exception ignored) {
            }
            if (!"file".equalsIgnoreCase(kind)) {
                return new LocalFilesCommandEngine.VmStreamDownloadOutcome(false, 0L, "invalid_params", "VM path is not a regular file.");
            }
            if (size < 0 || size > maxBytes) {
                return new LocalFilesCommandEngine.VmStreamDownloadOutcome(false, 0L, "invalid_params", "VM file exceeds size limit.");
            }
            if (size == 0) {
                try (FileOutputStream fos = new FileOutputStream(destTempFile)) {
                    fos.getFD().sync();
                }
                return new LocalFilesCommandEngine.VmStreamDownloadOutcome(true, 0L, null, null);
            }

            String[] segs = vmPath.split("/");
            StringBuilder rawPath = new StringBuilder("/fs/raw/");
            for (int i = 0; i < segs.length; i++) {
                if (i > 0) rawPath.append('/');
                rawPath.append(URLEncoder.encode(segs[i], "UTF-8").replace("+", "%20"));
            }

            try (FileOutputStream fos = new FileOutputStream(destTempFile)) {
                long off = 0L;
                while (off < size) {
                    long end = Math.min(size - 1L, off + RANGE_BYTES - 1L);
                    List<String[]> hdrs = new ArrayList<>();
                    hdrs.add(new String[]{"Range", "bytes=" + off + "-" + end});
                    if (!jwt.isEmpty()) hdrs.add(new String[]{"Authorization", "Bearer " + jwt});
                    NativeNoiseClient.HttpResult resp = noise.requestOnOpenWithHeaders(
                            "GET", rawPath.toString(), null, new byte[0], hdrs, false);
                    if (!resp.ok() && resp.status != 206) {
                        return new LocalFilesCommandEngine.VmStreamDownloadOutcome(false, 0L, "temporarily_unavailable",
                                resp.error != null ? resp.error : ("VM download HTTP " + resp.status));
                    }
                    if (resp.body == null || resp.body.length == 0) {
                        return new LocalFilesCommandEngine.VmStreamDownloadOutcome(false, 0L, "temporarily_unavailable", "VM returned empty chunk.");
                    }
                    // 若服务端忽略 Range 返回完整 200，校验体积匹配后归零重写，绝不错位追加损坏文件
                    if (resp.status == 200) {
                        if (resp.body.length != size) {
                            return new LocalFilesCommandEngine.VmStreamDownloadOutcome(false, 0L, "temporarily_unavailable",
                                    "VM ignored Range and returned mismatched size (" + resp.body.length + " vs " + size + ").");
                        }
                        if (off > 0) {
                            fos.getChannel().truncate(0L);
                            fos.getChannel().position(0L);
                        }
                        fos.write(resp.body, 0, (int) size);
                        off = size;
                        break;
                    }
                    int copy = (int) Math.min(resp.body.length, size - off);
                    fos.write(resp.body, 0, copy);
                    off += copy;
                }
                fos.getFD().sync();
                return new LocalFilesCommandEngine.VmStreamDownloadOutcome(true, off, null, null);
            }
        }
    }

    private final LocalFilesPolicy.ConfigSupplier configSupplier;
    private final LocalFilesCommandEngine engine;
    private final Object stateLock = new Object();
    private final Object lifecycleLock = new Object();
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
    private volatile String activeProxy = "";
    private volatile EndpointConfig activeEndpoint;
    private final Object reregisterLock = new Object();
    private volatile boolean pendingReregister = false;
    private volatile boolean reregisterRunning = false;

    public MuseFilesNodeClient(LocalFilesPolicy.ConfigSupplier configSupplier, LocalFilesCommandEngine engine) {
        this.configSupplier = configSupplier;
        this.engine = engine;
    }

    public LocalFilesCommandEngine getEngine() { return engine; }
    public ConnectionState getState() { return state; }
    public String getStatusMessage() { return statusMessage; }
    public int getRegisteredCommandCount() { return registeredCommandCount; }
    public long getActiveAccountId() { return activeAccountId; }
    public String getActiveProxy() { return activeProxy; }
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
        start(ep, null);
    }

    public void start(EndpointConfig ep, EndpointRefresher refresher) {
        ConnectionState notifyState;
        String notifyMsg;
        synchronized (lifecycleLock) {
            if (invokeExec.isShutdown()) {
                state = ConnectionState.STOPPED;
                statusMessage = "本地文件节点已关闭";
                notifyState = state;
                notifyMsg = statusMessage;
            } else if (ep == null || ep.vmId.isEmpty() || ep.jwt.isEmpty()) {
                // 非法/缺失凭据时也先停止旧会话，杜绝旧连接后台残留
                stopLocked();
                state = ConnectionState.FAILED;
                statusMessage = "当前账号尚未捕获到 Muse VM 凭据（请先打开 muse.ai 对话页）";
                notifyState = state;
                notifyMsg = statusMessage;
            } else {
                stopLocked();
                revokeTaskGrant();
                final int myGen = generation.incrementAndGet();
                activeAccountId = ep.accountId;
                activeProxy = ep.rawProxy;
                activeEndpoint = ep;
                state = ConnectionState.CONNECTING;
                statusMessage = "正在连接 Muse VM…";
                notifyState = state;
                notifyMsg = statusMessage;
                Thread t = new Thread(() -> supervisorLoop(ep, refresher, myGen), "muse-files-node");
                t.setDaemon(true);
                supervisorThread = t;
                t.start();
            }
        }
        notifyStateListeners(notifyState, notifyMsg);
    }

    public void stop() {
        ConnectionState notifyState;
        String notifyMsg;
        synchronized (lifecycleLock) {
            stopLocked();
            notifyState = state;
            notifyMsg = statusMessage;
        }
        notifyStateListeners(notifyState, notifyMsg);
    }

    private void stopLocked() {
        generation.incrementAndGet();
        revokeTaskGrant();
        activeAccountId = -1L;
        activeProxy = "";
        activeEndpoint = null;
        pendingReregister = false;
        NativeNoiseClient n = activeNoise;
        long sid = activeSubscribeStreamId;
        activeNoise = null;
        activeSubscribeStreamId = 0L;
        if (n != null) {
            Runnable closer = () -> {
                try { if (sid > 0) n.unsubscribeStream(sid); } catch (Throwable ignored) {}
                try { n.close(); } catch (Throwable ignored) {}
            };
            if (!invokeExec.isShutdown()) {
                try {
                    invokeExec.execute(closer);
                } catch (Throwable ignored) {
                    Thread ct = new Thread(closer, "muse-files-close");
                    ct.setDaemon(true);
                    ct.start();
                }
            } else {
                Thread ct = new Thread(closer, "muse-files-close");
                ct.setDaemon(true);
                ct.start();
            }
        }
        Thread t = supervisorThread;
        supervisorThread = null;
        if (t != null) t.interrupt();
        registeredCommandCount = 0;
        state = ConnectionState.STOPPED;
        statusMessage = "已停止本地文件节点";
    }

    /** 在已在线连接上串行重推 capabilities（CONNECTING/RECONNECTING 期间自动暂存待注册后补发，消除乱序与漏推）。 */
    public void reregisterCapabilitiesAsync() {
        reregisterCapabilitiesAsync(0L);
    }

    public void reregisterCapabilitiesAsync(long staggerDelayMs) {
        synchronized (lifecycleLock) {
            if (invokeExec.isShutdown()) return;
            if (state == ConnectionState.CONNECTING || state == ConnectionState.RECONNECTING) {
                pendingReregister = true;
                return;
            }
            if (state != ConnectionState.REGISTERED || activeNoise == null || activeEndpoint == null) {
                return;
            }
            pendingReregister = true;
            if (reregisterRunning) return;
            reregisterRunning = true;
        }
        try {
            invokeExec.execute(() -> {
                try {
                    if (staggerDelayMs > 0L) {
                        try { Thread.sleep(staggerDelayMs); } catch (InterruptedException ie) { return; }
                    }
                    while (true) {
                        final NativeNoiseClient noise;
                        final EndpointConfig ep;
                        final int myGen;
                        synchronized (lifecycleLock) {
                            if (!pendingReregister || state != ConnectionState.REGISTERED
                                    || activeNoise == null || activeEndpoint == null || invokeExec.isShutdown()) {
                                reregisterRunning = false;
                                return;
                            }
                            pendingReregister = false;
                            noise = activeNoise;
                            ep = activeEndpoint;
                            myGen = generation.get();
                        }
                        synchronized (reregisterLock) {
                            if (generation.get() != myGen) continue;
                            try {
                                String model = !ep.deviceModel.isEmpty()
                                        ? ep.deviceModel
                                        : ((Build.MODEL != null && !Build.MODEL.trim().isEmpty()) ? Build.MODEL.trim() : "Android");
                                LocalFilesPolicy.Config regCfg = configSupplier.get().copy();
                                JSONObject regPayload = Protocol.buildRegisterCapabilitiesPayload(
                                        ep.clientId,
                                        "Android (" + model + ")",
                                        PLATFORM_ANDROID,
                                        CLIENT_VERSION,
                                        engine.getPolicy().getWorkspaceHome(),
                                        regCfg.scopeMode == LocalFilesPolicy.ScopeMode.ALLOWLIST_ONLY,
                                        regCfg.allowedFolders,
                                        model);
                                noise.requestOnOpen(
                                        "POST", PATH_REGISTER_CAPABILITIES, "application/json",
                                        regPayload.toString().getBytes(StandardCharsets.UTF_8), false);
                            } catch (Throwable ignored) {
                            }
                        }
                    }
                } finally {
                    synchronized (lifecycleLock) {
                        reregisterRunning = false;
                    }
                }
            });
        } catch (Throwable ignored) {
            synchronized (lifecycleLock) {
                reregisterRunning = false;
            }
        }
    }

    /** Activity 销毁时彻底关闭节点并回收 invokeExec 线程池。 */
    public void shutdown() {
        ConnectionState notifyState;
        String notifyMsg;
        synchronized (lifecycleLock) {
            stopLocked();
            invokeExec.shutdownNow();
            notifyState = state;
            notifyMsg = statusMessage;
        }
        notifyStateListeners(notifyState, notifyMsg);
    }

    private static final class SessionOutcome {
        final int code; // 0=未注册断开，1=曾注册成功断开，2=被服务端 unpair
        final String detail;
        SessionOutcome(int code, String detail) {
            this.code = code;
            this.detail = detail;
        }
    }

    private void supervisorLoop(EndpointConfig initialEp, EndpointRefresher refresher, int myGen) {
        EndpointConfig ep = initialEp;
        int backoffSec = 2;
        int attempt = 0;
        while (generation.get() == myGen && !Thread.currentThread().isInterrupted()) {
            try {
                if (attempt > 0 && refresher != null) {
                    EndpointConfig refreshed = refresher.refresh();
                    if (generation.get() != myGen) return;
                    if (refreshed == null || refreshed.vmId.isEmpty() || refreshed.jwt.isEmpty()) {
                        finishTerminalIfCurrent(myGen, ConnectionState.STOPPED, "账号凭据或代理策略已变化，已停止本地文件节点自动重连");
                        return;
                    }
                    synchronized (lifecycleLock) {
                        if (generation.get() != myGen) return;
                        activeProxy = refreshed.rawProxy;
                        activeEndpoint = refreshed;
                    }
                    ep = refreshed;
                }
                attempt++;

                SessionOutcome outcome = runSingleSession(ep, myGen);
                if (generation.get() != myGen) return;
                if (outcome.code == 2) {
                    finishTerminalIfCurrent(myGen, ConnectionState.UNPAIRED, "服务端已移除此节点配对，需重新手动连接");
                    return;
                }
                backoffSec = outcome.code == 1 ? 2 : Math.min(30, backoffSec * 2);
                String reasonText = (outcome.detail == null || outcome.detail.isEmpty()) ? "连接已断开" : outcome.detail;
                setStateIfCurrent(myGen, ConnectionState.RECONNECTING, reasonText + "，" + backoffSec + "s 后自动重连…");
            } catch (NativeNoiseClient.InvalidProxyConfigException ipce) {
                if (generation.get() != myGen) return;
                // 永久性非法代理配置不再无限重试，彻底避免周期性拖垮全局 SingBoxBridge
                finishTerminalIfCurrent(myGen, ConnectionState.FAILED,
                        ipce.getMessage() == null ? "代理配置无效，已停止自动重连" : ipce.getMessage());
                return;
            } catch (Throwable t) {
                if (generation.get() != myGen) return;
                backoffSec = Math.min(30, backoffSec * 2);
                setStateIfCurrent(myGen, ConnectionState.RECONNECTING, "连接异常（" + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage()) + "），" + backoffSec + "s 后重试…");
            }
            try {
                Thread.sleep(backoffSec * 1000L);
            } catch (InterruptedException ie) {
                return;
            }
        }
    }

    private SessionOutcome runSingleSession(EndpointConfig ep, int myGen) throws Exception {
        if (generation.get() != myGen) return new SessionOutcome(0, null);
        setStateIfCurrent(myGen, ConnectionState.CONNECTING, "正在建立 Noise XX 加密隧道…");
        NativeNoiseClient noise = new NativeNoiseClient(
                ep.edgeBaseUrl, ep.vmId, ep.jwt, ep.notaryToken, ep.userAgent, ep.rawProxy, ep.acceptLanguage,
                NativeNoiseClient.OFFICIAL_NODE_APP_ID, NativeNoiseClient.OFFICIAL_NODE_APP_VERSION);
        synchronized (lifecycleLock) {
            if (generation.get() != myGen) {
                try { noise.close(); } catch (Throwable ignored) {}
                return new SessionOutcome(0, null);
            }
            activeNoise = noise;
        }
        final CountDownLatch streamClosed = new CountDownLatch(1);
        final AtomicBoolean unpaired = new AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<String> closeDetail = new java.util.concurrent.atomic.AtomicReference<>();
        final EventLineBuffer lineBuf = new EventLineBuffer();
        final NoiseVmTransferBridge vmBridge = new NoiseVmTransferBridge(noise, ep.jwt);

        try {
            noise.connect();
            if (generation.get() != myGen) return new SessionOutcome(0, null);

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
                                    closeDetail.compareAndSet(null, "unpaired");
                                    streamClosed.countDown();
                                    return;
                                }
                                int notice = Protocol.tryGetServiceNoticeCode(evt);
                                if (notice == 1001 || notice == 1006 || notice == 1012) {
                                    closeDetail.compareAndSet(null, "vm_restart_" + notice);
                                    streamClosed.countDown();
                                    return;
                                }
                                InvokeEnvelope inv = Protocol.tryParseClientInvoke(evt);
                                if (inv != null && !invokeExec.isShutdown()) {
                                    try {
                                        invokeExec.execute(() -> handleInvoke(noise, vmBridge, ep, inv, myGen));
                                    } catch (Throwable ignored) {}
                                }
                            }
                        }

                        @Override
                        public void onEnded(String reason) {
                            closeDetail.compareAndSet(null, reason);
                            streamClosed.countDown();
                        }
                    },
                    20_000L);

            if (generation.get() != myGen) return new SessionOutcome(0, null);
            if (!sub.response.ok()) {
                String err = "订阅 /chat/subscribe 失败: "
                        + (sub.response.error != null ? sub.response.error : ("HTTP " + sub.response.status));
                return new SessionOutcome(0, err);
            }
            synchronized (lifecycleLock) {
                if (generation.get() != myGen) return new SessionOutcome(0, null);
                activeSubscribeStreamId = sub.streamId;
            }

            String model = !ep.deviceModel.isEmpty()
                    ? ep.deviceModel
                    : ((Build.MODEL != null && !Build.MODEL.trim().isEmpty()) ? Build.MODEL.trim() : "Android");
            synchronized (lifecycleLock) {
                if (generation.get() != myGen) return new SessionOutcome(0, null);
                // 在快照 regCfg 前复位 pendingReregister，确保初次注册期间新到的变更能被后续补推
                pendingReregister = false;
            }
            LocalFilesPolicy.Config regCfg = configSupplier.get().copy();
            JSONObject regPayload = Protocol.buildRegisterCapabilitiesPayload(
                    ep.clientId,
                    "Android (" + model + ")",
                    PLATFORM_ANDROID,
                    CLIENT_VERSION,
                    engine.getPolicy().getWorkspaceHome(),
                    regCfg.scopeMode == LocalFilesPolicy.ScopeMode.ALLOWLIST_ONLY,
                    regCfg.allowedFolders,
                    model);

            NativeNoiseClient.HttpResult regResp;
            synchronized (reregisterLock) {
                regResp = noise.requestOnOpen(
                        "POST", PATH_REGISTER_CAPABILITIES, "application/json",
                        regPayload.toString().getBytes(StandardCharsets.UTF_8), false);
            }
            if (generation.get() != myGen) return new SessionOutcome(0, null);
            if (!regResp.ok()) {
                String err = "注册节点失败: "
                        + (regResp.error != null ? regResp.error : ("HTTP " + regResp.status));
                return new SessionOutcome(0, err);
            }

            ConnectionState regState = null;
            String regMsg = null;
            boolean needFlushReregister;
            synchronized (lifecycleLock) {
                if (generation.get() != myGen) return new SessionOutcome(0, null);
                registeredCommandCount = LocalFilesCommandEngine.ALL_COMMANDS.size();
                state = ConnectionState.REGISTERED;
                statusMessage = "已注册原生文件节点（" + registeredCommandCount + " 项 files.* 在线 · 代理: " + noise.proxyMode() + "）";
                regState = state;
                regMsg = statusMessage;
                needFlushReregister = pendingReregister;
            }
            notifyStateListeners(regState, regMsg);
            if (needFlushReregister) {
                reregisterCapabilitiesAsync(0L);
            }

            while (generation.get() == myGen && !Thread.currentThread().isInterrupted()) {
                if (streamClosed.await(KEEPALIVE_INTERVAL_MS, TimeUnit.MILLISECONDS)) break;
                if (generation.get() != myGen) break;
                NativeNoiseClient.HttpResult ping = noise.requestOnOpen(
                        "POST", PATH_PING, "application/json",
                        "{\"presence\":\"active\"}".getBytes(StandardCharsets.UTF_8), false);
                if (!ping.ok()) {
                    closeDetail.compareAndSet(null, "心跳失败 (" + (ping.error != null ? ping.error : ("HTTP " + ping.status)) + ")");
                    break;
                }
            }
            return new SessionOutcome(unpaired.get() ? 2 : 1, closeDetail.get());
        } finally {
            synchronized (lifecycleLock) {
                if (activeNoise == noise) {
                    activeNoise = null;
                    activeSubscribeStreamId = 0L;
                }
            }
            try { noise.close(); } catch (Throwable ignored) {}
        }
    }

    private void finishTerminalIfCurrent(int myGen, ConnectionState terminalState, String msg) {
        ConnectionState snapState;
        String snapMsg;
        synchronized (lifecycleLock) {
            if (generation.get() != myGen) return;
            activeAccountId = -1L;
            activeProxy = "";
            activeEndpoint = null;
            registeredCommandCount = 0;
            state = terminalState;
            statusMessage = msg == null ? "" : msg;
            snapState = state;
            snapMsg = statusMessage;
        }
        notifyStateListeners(snapState, snapMsg);
    }

    private void setStateIfCurrent(int myGen, ConnectionState next, String msg) {
        ConnectionState snapState;
        String snapMsg;
        synchronized (lifecycleLock) {
            if (generation.get() != myGen) return;
            state = next;
            statusMessage = msg == null ? "" : msg;
            snapState = state;
            snapMsg = statusMessage;
        }
        notifyStateListeners(snapState, snapMsg);
    }

    private void notifyStateListeners(ConnectionState st, String msg) {
        for (StateListener l : stateListeners) {
            try { l.onStateChanged(st, msg); } catch (Throwable ignored) {}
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
            LocalFilesPolicy.Config cfg = configSupplier.get().copy();
            boolean needApprove = LocalFilesPolicy.requiresApproval(inv.command, cfg, isTaskGrantActive());
            if (needApprove) {
                ApprovalHandler handler = approvalHandler;
                if (handler == null) {
                    res = LocalFilesCommandEngine.CommandResult.fail("permission_denied", "File operation requires user approval in Muse Launcher.");
                } else {
                    LocalFilesPolicy.ApprovalRequest req = new LocalFilesPolicy.ApprovalRequest(
                            inv.invokeId, inv.command, engine.describeAction(inv.command, inv.args),
                            inv.args.toString(), "files.delete".equals(inv.command),
                            ep.accountId, ep.accountName);
                    long waitMs = Math.max(15_000L, Math.min(95_000L, inv.serverTimeoutMs - 5_000L));
                    LocalFilesPolicy.ApprovalDecision dec = handler.requestApproval(req, waitMs);
                    // 审批返回后复验 generation，杜绝切号/断连后旧审批放行
                    if (generation.get() != myGen) {
                        res = LocalFilesCommandEngine.CommandResult.fail("cancelled", "Session changed before approval completed.");
                    } else if (dec == null || dec == LocalFilesPolicy.ApprovalDecision.DENY) {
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
                res.ok ? res.summary : (res.errorCode + ": " + res.errorMessage), cost,
                ep.accountId, ep.accountName));
        deliverResult(noise, ep.clientId, inv, res, myGen);
    }

    private void deliverResult(NativeNoiseClient noise, String clientId, InvokeEnvelope inv,
                               LocalFilesCommandEngine.CommandResult res, int myGen) {
        byte[] bytes = Protocol.buildInvokeResultPayload(clientId, inv.invokeId, inv.command, res)
                .toString().getBytes(StandardCharsets.UTF_8);
        for (int attempt = 1; attempt <= 3; attempt++) {
            if (generation.get() != myGen || !noise.isConnected()) return;
            try {
                NativeNoiseClient.HttpResult resp = noise.requestOnOpen("POST", PATH_INVOKE_RESULT, "application/json", bytes, false);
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
            String v = Protocol.optStr(args, k, "").trim();
            if (!v.isEmpty()) return v.length() > 120 ? (v.substring(0, 120) + "…") : v;
        }
        return "";
    }
}
