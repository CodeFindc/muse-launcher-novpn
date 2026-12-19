package com.seekstars.muselauncher;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import okhttp3.Credentials;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * 原生 Noise 第二通道（网页同款）：wss /v1/noise + Noise_XX_25519_AESGCM_SHA256，
 * 握手后发送 protobuf(NoiseTransportFrame(ServiceRequest(ServiceFrame(ApplicationRequest)))) 的 HTTP-over-Noise 帧。
 * 严格遵循账号代理配置（Fail-Closed，防直连失败与真实 IP 泄露），支持 /fs/upload 流式 multipart 与 /fs/write 分块 JSON。
 */
public final class NativeNoiseClient {

    private static final int CHUNK_BYTES = 65489;
    private static final int BODY_CHUNK_BYTES = 48 * 1024;
    private static final int FS_WRITE_CHUNK_BYTES = 512 * 1024; // 524288，与网页 web-uploader.js 一致
    private static final long MAX_WS_QUEUE_BYTES = 4L * 1024L * 1024L; // 低于 OkHttp 16MiB 队列硬上限
    private static final int SERVICE_DAEMON = 0;
    private static final String DEFAULT_APP_ID = "hatch-web";
    private static final String DEFAULT_APP_VERSION = "2";
    public static final String OFFICIAL_NODE_APP_ID = "1831149514895559";
    public static final String OFFICIAL_NODE_APP_VERSION = "6.20.0.0";

    public interface EventStreamListener {
        void onChunk(byte[] data);
        void onEnded(String reason);
    }

    public static final class SubscribeResult {
        public final HttpResult response;
        public final long streamId;

        public SubscribeResult(HttpResult response, long streamId) {
            this.response = response;
            this.streamId = streamId;
        }
    }

    /** 永久性代理配置非法异常（非瞬时网络波动，节点监督器遇到后不再无限重试，防止拖垮全局桥接）。 */
    public static final class InvalidProxyConfigException extends IOException {
        public InvalidProxyConfigException(String message) {
            super(message);
        }
    }

    private static final long ASSEMBLY_TTL_MS = 60_000L;
    private static final int MAX_ASSEMBLIES = 64;
    /** 共享基础 OkHttpClient（高并发 Dispatcher 防止多账号长连 Noise WebSocket 占满默认 5/host 槽位导致死锁饿死） */
    private static final OkHttpClient SHARED_HTTP_BASE = buildSharedBaseClient();

    private static OkHttpClient buildSharedBaseClient() {
        okhttp3.Dispatcher dispatcher = new okhttp3.Dispatcher();
        dispatcher.setMaxRequests(128);
        dispatcher.setMaxRequestsPerHost(64);
        return new OkHttpClient.Builder()
                .dispatcher(dispatcher)
                .connectTimeout(25, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(0, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .build();
    }

    static int sharedMaxRequestsPerHostForTests() {
        return SHARED_HTTP_BASE.dispatcher().getMaxRequestsPerHost();
    }

    public static final class HttpResult {
        public int status;
        public byte[] body = new byte[0];
        public long bytesTransferred;
        public String error;
        public boolean streamReset;
        public int resetCode;

        public boolean ok() { return error == null && status >= 200 && status < 300; }
        public String text() { return new String(body, StandardCharsets.UTF_8); }
    }

    private final String edgeBaseUrl;
    private final String vmId;
    private final String jwt;
    private final String notaryToken;
    private final String userAgent;
    private final String rawProxy;
    private final String acceptLanguage;
    private final int timeoutMs;
    private final String appId;
    private final String appVersion;
    private OkHttpClient http;
    private volatile WebSocket ws;
    private volatile boolean disposed = false;
    private CountDownLatch opened;
    private CountDownLatch handshakeDone;
    private final Object connectLock = new Object();
    private final Object stateLock = new Object();
    private final Object sendLock = new Object();
    private volatile Throwable failure;
    private volatile String stage = "init";
    private volatile String proxyMode = "direct";
    private NoiseXX noise;
    private NoiseXX.CipherState sendCs;
    private NoiseXX.CipherState recvCs;
    private boolean handshakeEstablished = false;
    private long nextStreamId = 1L;
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();
    private final Map<Long, Assembly> assemblies = new HashMap<>();
    final java.util.concurrent.atomic.AtomicInteger closeCount = new java.util.concurrent.atomic.AtomicInteger(0);

    private static final int STREAM_ERROR_SNIPPET_LIMIT = 64 * 1024;
    private static final long STREAM_IDLE_TIMEOUT_MS = 60_000L;
    private static final long STREAM_MAX_TOTAL_TIMEOUT_MS = 30L * 60L * 1000L;

    private static final class Pending {
        final CountDownLatch done = new CountDownLatch(1);
        volatile HttpResult result;
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        final OutputStream streamOut;
        final JarvisFsClient.ProgressCallback progressCallback;
        final EventStreamListener eventListener;
        volatile boolean eventEnded;
        volatile long expectedTotal;
        volatile long writtenBytes;
        volatile long lastActivityAt = System.currentTimeMillis();
        volatile boolean gotResponse;
        volatile int status;

        Pending() {
            this(null, -1L, null, null);
        }

        Pending(OutputStream streamOut, long expectedTotal, JarvisFsClient.ProgressCallback progressCallback) {
            this(streamOut, expectedTotal, progressCallback, null);
        }

        Pending(OutputStream streamOut, long expectedTotal, JarvisFsClient.ProgressCallback progressCallback,
                EventStreamListener eventListener) {
            this.streamOut = streamOut;
            this.expectedTotal = expectedTotal;
            this.progressCallback = progressCallback;
            this.eventListener = eventListener;
        }

        boolean isEventStream() {
            return eventListener != null;
        }
    }

    private static final class Assembly {
        int total;
        int totalBytes;
        final long createdAt = System.currentTimeMillis();
        final Map<Integer, byte[]> chunks = new HashMap<>();
    }

    public NativeNoiseClient(String edgeBaseUrl, String vmId, String jwt, String notaryToken, String userAgent) {
        this(edgeBaseUrl, vmId, jwt, notaryToken, userAgent, "", "");
    }

    public NativeNoiseClient(String edgeBaseUrl, String vmId, String jwt, String notaryToken, String userAgent, String rawProxy) {
        this(edgeBaseUrl, vmId, jwt, notaryToken, userAgent, rawProxy, "");
    }

    public NativeNoiseClient(String edgeBaseUrl, String vmId, String jwt, String notaryToken,
                             String userAgent, String rawProxy, String acceptLanguage) {
        this(edgeBaseUrl, vmId, jwt, notaryToken, userAgent, rawProxy, acceptLanguage,
                DEFAULT_APP_ID, DEFAULT_APP_VERSION);
    }

    public NativeNoiseClient(String edgeBaseUrl, String vmId, String jwt, String notaryToken,
                             String userAgent, String rawProxy, String acceptLanguage,
                             String appId, String appVersion) {
        this.edgeBaseUrl = (edgeBaseUrl == null || edgeBaseUrl.trim().isEmpty())
                ? "https://hatch.metaaivm.com/" : edgeBaseUrl.trim();
        this.vmId = vmId == null ? "" : vmId.trim();
        this.jwt = jwt == null ? "" : jwt.trim();
        this.notaryToken = notaryToken == null ? "" : notaryToken.trim();
        this.userAgent = (userAgent == null || userAgent.trim().isEmpty())
                ? JarvisFsClient.DEFAULT_USER_AGENT : userAgent.trim();
        this.rawProxy = rawProxy == null ? "" : rawProxy.trim();
        String fmtLang = FingerprintProfile.formatAcceptLanguage(acceptLanguage);
        this.acceptLanguage = (fmtLang != null && !fmtLang.isEmpty()) ? fmtLang : "en-US,en;q=0.9";
        this.timeoutMs = 120_000;
        this.appId = (appId == null || appId.trim().isEmpty()) ? DEFAULT_APP_ID : appId.trim();
        this.appVersion = (appVersion == null || appVersion.trim().isEmpty()) ? DEFAULT_APP_VERSION : appVersion.trim();
    }

    public String proxyMode() {
        return proxyMode;
    }

    private String buildWsUrl() throws Exception {
        String base = edgeBaseUrl;
        if (base.startsWith("https://")) base = "wss://" + base.substring(8);
        else if (base.startsWith("http://")) base = "ws://" + base.substring(7);
        else if (base.startsWith("wss://") || base.startsWith("ws://")) { /* ok */ }
        else base = "wss://" + base;
        URI u = URI.create(base);
        String scheme = "ws".equalsIgnoreCase(u.getScheme()) ? "ws" : "wss";
        String host = u.getHost();
        if (host == null || host.isEmpty()) throw new IOException("edge host missing");
        int port = u.getPort();
        String authority = host + (port > 0 ? ":" + port : "");
        StringBuilder sb = new StringBuilder(scheme).append("://").append(authority).append("/v1/noise");
        sb.append("?vm_id=").append(enc(vmId));
        sb.append("&auth_token=").append(enc(jwt));
        if (!notaryToken.isEmpty()) sb.append("&notary_token=").append(enc(notaryToken));
        sb.append("&app_id=").append(enc(appId));
        sb.append("&app_version=").append(enc(appVersion));
        sb.append("&request_id=").append(enc(UUID.randomUUID().toString()));
        return sb.toString();
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }

    private OkHttpClient buildOkHttpClient() throws IOException {
        if (rawProxy.isEmpty()) {
            proxyMode = "direct";
            return SHARED_HTTP_BASE;
        }

        ProxyHelper.ResolveResult resolved = ProxyHelper.resolveEffectiveProxyDetailed(rawProxy);
        String effective = resolved.effectiveProxy;
        if (effective == null || effective.isEmpty()) {
            proxyMode = "unavailable";
            if (resolved.permanentConfigError) {
                throw new InvalidProxyConfigException("桥接代理 URI 配置无效：" + resolved.error);
            }
            throw new IOException("账号代理不可用，已阻止直连以防泄露真实 IP"
                    + (resolved.error.isEmpty() ? "" : (" (" + resolved.error + ")")));
        }
        MediaDownloadHelper.ProxySpec spec = MediaDownloadHelper.parseProxy(effective);
        if (spec == null) {
            proxyMode = "invalid";
            throw new InvalidProxyConfigException("账号代理地址无效，已阻止直连");
        }

        proxyMode = spec.type == Proxy.Type.SOCKS ? "socks" : "http";
        Proxy proxy = new Proxy(spec.type, InetSocketAddress.createUnresolved(spec.host, spec.port));
        // 从共享基础客户端派生：复用高并发 Dispatcher 线程池，仅覆盖独立 proxy / connectionPool，避免多代理串池
        OkHttpClient.Builder builder = SHARED_HTTP_BASE.newBuilder()
                .connectionPool(new okhttp3.ConnectionPool(2, 60, TimeUnit.SECONDS))
                .proxy(proxy);

        if (spec.user != null) {
            if (spec.type == Proxy.Type.HTTP) {
                final String basicCred = Credentials.basic(spec.user, spec.pass == null ? "" : spec.pass);
                builder.proxyAuthenticator((route, response) -> {
                    if (response.request().header("Proxy-Authorization") != null) return null;
                    return response.request().newBuilder()
                            .header("Proxy-Authorization", basicCred)
                            .build();
                });
            } else if (spec.type == Proxy.Type.SOCKS) {
                // 注意：OkHttp 4.12 RealWebSocket.connect() 会把 EventListener 重置为 EventListener.NONE，
                // 但会完整保留应用拦截器且与 ConnectInterceptor/Socket.connect() 同线程同步执行；
                // 故在应用拦截器 try/finally 中绑定线程级 SOCKS5 凭据，支持同网关多账号并发零串号。
                final String sHost = spec.host;
                final int sPort = spec.port;
                final String sUser = spec.user;
                final String sPass = spec.pass == null ? "" : spec.pass;
                builder.addInterceptor(chain -> {
                    ProxyAuthenticatorRegistry.setThreadCredential(sHost, sPort, sUser, sPass);
                    try {
                        return chain.proceed(chain.request());
                    } finally {
                        ProxyAuthenticatorRegistry.clearThreadCredential();
                    }
                });
            }
        }
        return builder.build();
    }

    private void fail(Throwable t) {
        if (failure == null) failure = t;
        CountDownLatch o = opened;
        if (o != null) o.countDown();
        CountDownLatch h = handshakeDone;
        if (h != null) h.countDown();
        List<Runnable> endNotifications = new ArrayList<>();
        for (Map.Entry<Long, Pending> e : new ArrayList<>(pending.entrySet())) {
            Pending p = e.getValue();
            synchronized (p) {
                String msg = "Noise 通道失败 [" + stage + " proxy=" + proxyMode + "] "
                        + (t == null ? "unknown" : (t.getClass().getName() + ": " + (t.getMessage() == null ? "(no message)" : t.getMessage())));
                if (p.isEventStream() && !p.eventEnded) {
                    p.eventEnded = true;
                    pending.remove(e.getKey());
                    final EventStreamListener listener = p.eventListener;
                    final String reason = msg;
                    endNotifications.add(() -> listener.onEnded(reason));
                }
                if (p.result == null) {
                    HttpResult r = new HttpResult();
                    r.status = p.status;
                    r.bytesTransferred = p.writtenBytes;
                    r.error = msg;
                    p.result = r;
                }
            }
            p.done.countDown();
        }
        for (Runnable r : endNotifications) {
            try { r.run(); } catch (Throwable ignored) {}
        }
    }

    public boolean isConnected() {
        synchronized (stateLock) {
            return !disposed && handshakeEstablished && failure == null && ws != null;
        }
    }

    public void connect() throws Exception {
        synchronized (connectLock) {
            if (disposed) throw new IOException("Noise 客户端已关闭");
            synchronized (stateLock) {
                if (handshakeEstablished && failure == null && ws != null) return;
            }
            closeConnectionOnly("重连前清理旧连接");
            if (disposed) throw new IOException("Noise 客户端已关闭");
            synchronized (stateLock) {
                failure = null;
                stage = "init";
                handshakeEstablished = false;
                sendCs = null;
                recvCs = null;
                noise = null;
                assemblies.clear();
                pending.clear();
                opened = new CountDownLatch(1);
                handshakeDone = new CountDownLatch(1);
            }

            String url = buildWsUrl();
            stage = "proxy-init";
            http = buildOkHttpClient();
            if (disposed) {
                closeConnectionOnly("Noise 客户端已关闭");
                throw new IOException("Noise 客户端已关闭");
            }
            Request request = new Request.Builder()
                    .url(url)
                    .header("User-Agent", userAgent)
                    .header("Accept-Language", acceptLanguage)
                    .header("Origin", "https://muse.ai")
                    .build();
            stage = "wait-open";
            ws = http.newWebSocket(request, new WebSocketListener() {
                @Override public void onOpen(WebSocket webSocket, Response response) {
                    if (webSocket != NativeNoiseClient.this.ws) return;
                    CountDownLatch o = opened;
                    if (o != null) o.countDown();
                }

                @Override public void onMessage(WebSocket webSocket, ByteString bytes) {
                    if (webSocket != NativeNoiseClient.this.ws) return;
                    try {
                        handleIncoming(bytes.toByteArray());
                    } catch (Throwable t) {
                        fail(new IOException("Noise 收包处理失败 [" + stage + "] "
                                + t.getClass().getName() + ": " + (t.getMessage() == null ? "(no message)" : t.getMessage()), t));
                        try { webSocket.close(1000, "noise error"); } catch (Exception ignored) {}
                    }
                }

                @Override public void onMessage(WebSocket webSocket, String text) {
                    // Noise 通道应为二进制帧；忽略其他文本。
                }

                @Override public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                    if (webSocket != NativeNoiseClient.this.ws) return;
                    String httpDetail = "";
                    if (response != null) {
                        String bodyHint = "";
                        try (ResponseBody rb = response.body()) {
                            if (rb != null) {
                                String raw = rb.string();
                                if (raw != null && !raw.trim().isEmpty()) {
                                    String clean = raw.replaceAll("\\s+", " ").trim();
                                    bodyHint = " body=" + (clean.length() > 160 ? clean.substring(0, 160) : clean);
                                }
                            }
                        } catch (Throwable ignored) {
                        }
                        httpDetail = " http=" + response.code() + " " + response.message() + bodyHint;
                    }
                    fail(new IOException("Noise WebSocket 失败 [" + stage + " proxy=" + proxyMode + "] "
                            + (t == null ? "unknown" : (t.getClass().getName() + ": " + (t.getMessage() == null ? "(no message)" : t.getMessage())))
                            + httpDetail));
                }

                @Override public void onClosed(WebSocket webSocket, int code, String reason) {
                    if (webSocket != NativeNoiseClient.this.ws) return;
                    fail(new IOException("Noise WebSocket 已关闭 [" + stage + "] code=" + code + " reason=" + reason));
                }
            });
            try {
                if (!opened.await(25, TimeUnit.SECONDS)) throw new IOException("Noise WebSocket 连接超时 [wait-open proxy=" + proxyMode + "]");
                if (failure != null) throw asException(failure);
                if (disposed) throw new IOException("Noise 客户端已关闭");

                stage = "send-msg1";
                noise = new NoiseXX();
                noise.initialize();
                byte[] nonce = NoiseXX.randomBytes(32);
                byte[] payload = new byte[34];
                payload[0] = 0x0a;
                payload[1] = 0x20;
                System.arraycopy(nonce, 0, payload, 2, 32);
                byte[] message1 = noise.writeMessage1(payload);
                WebSocket curWs = ws;
                if (curWs == null || !curWs.send(ByteString.of(message1))) throw new IOException("Noise message1 发送失败 [send-msg1]");

                stage = "wait-msg2";
                if (!handshakeDone.await(20, TimeUnit.SECONDS)) throw new IOException("Noise 握手超时 [wait-msg2]");
                if (failure != null) throw asException(failure);
                if (disposed) throw new IOException("Noise 客户端已关闭");
                synchronized (stateLock) {
                    if (!handshakeEstablished) throw new IOException("Noise 握手未完成");
                }
            } catch (Exception e) {
                closeConnectionOnly(e.getMessage() == null ? "Noise 连接失败" : e.getMessage());
                throw e;
            }
        }
    }

    private static Exception asException(Throwable t) {
        return t instanceof Exception ? (Exception) t : new IOException(t);
    }

    private void handleIncoming(byte[] raw) throws Exception {
        synchronized (stateLock) {
            if (!handshakeEstablished) {
                stage = "read-msg2(len=" + raw.length + ")";
                noise.readMessage2(raw);
                stage = "write-msg3";
                byte[] message3 = noise.writeMessage3(new byte[0]);
                ws.send(ByteString.of(message3));
                NoiseXX.CipherState[] cs = noise.split();
                sendCs = cs[0];
                recvCs = cs[1];
                handshakeEstablished = true;
                stage = "handshake-ok";
                CountDownLatch h = handshakeDone;
                if (h != null) h.countDown();
                return;
            }
        }
        byte[] plain;
        synchronized (stateLock) {
            plain = recvCs.decryptWithAd(new byte[0], raw);
        }
        Proto.NoiseFrameData frame = Proto.readNoiseFrame(plain);
        byte[] assembled = null;
        synchronized (assemblies) {
            long now = System.currentTimeMillis();
            if (assemblies.size() >= MAX_ASSEMBLIES) {
                Iterator<Map.Entry<Long, Assembly>> it = assemblies.entrySet().iterator();
                while (it.hasNext()) {
                    if (now - it.next().getValue().createdAt > ASSEMBLY_TTL_MS) {
                        it.remove();
                    }
                }
                if (assemblies.size() >= MAX_ASSEMBLIES) {
                    assemblies.clear();
                }
            }
            Assembly a = assemblies.get(frame.chunkId);
            if (a == null) {
                a = new Assembly();
                a.total = frame.totalChunks;
                assemblies.put(frame.chunkId, a);
            }
            if (a.total != frame.totalChunks) {
                assemblies.remove(frame.chunkId);
                throw new IOException("NoiseFrame total mismatch");
            }
            if (a.chunks.containsKey(frame.chunkIndex)) throw new IOException("NoiseFrame duplicate chunk");
            a.chunks.put(frame.chunkIndex, frame.payload);
            a.totalBytes += frame.payload.length;
            if (a.totalBytes > 32 * 1024 * 1024) throw new IOException("NoiseFrame assembly too large");
            if (a.chunks.size() == a.total) {
                assemblies.remove(frame.chunkId);
                byte[] all = new byte[a.totalBytes];
                int off = 0;
                for (int i = 0; i < a.total; i++) {
                    byte[] c = a.chunks.get(i);
                    if (c == null) throw new IOException("NoiseFrame missing chunk");
                    System.arraycopy(c, 0, all, off, c.length);
                    off += c.length;
                }
                assembled = all;
            }
        }
        if (assembled == null) return;
        // 服务端回包是 ServiceResponse{payload=1}，不是 ServiceRequest{service,payload}。
        Proto.ServiceResponseData sr = Proto.readServiceResponse(assembled);
        if (sr.payload == null || sr.payload.length == 0) throw new IOException("empty ServiceResponse payload");
        Proto.ServiceFrameData sf = Proto.readServiceFrame(sr.payload);
        Pending p = pending.get(sf.streamId);
        if (p == null) return;
        byte[] eventChunkToDeliver = null;
        String eventEndReason = null;
        EventStreamListener listener = p.eventListener;
        synchronized (p) {
            if (p.isEventStream()) {
                if (p.eventEnded) return;
                if (sf.response != null) {
                    Proto.ApplicationResponseData ar = Proto.readApplicationResponse(sf.response);
                    p.gotResponse = true;
                    p.status = ar.status;
                    p.lastActivityAt = System.currentTimeMillis();
                    if (ar.status >= 200 && ar.status < 300) {
                        if (p.result == null) {
                            HttpResult open = new HttpResult();
                            open.status = ar.status;
                            p.result = open;
                            p.done.countDown();
                        }
                        if (ar.body != null && ar.body.length > 0) {
                            eventChunkToDeliver = ar.body;
                        }
                        if (ar.endBody) {
                            p.eventEnded = true;
                            pending.remove(sf.streamId);
                            eventEndReason = "eof";
                        }
                    } else {
                        if (ar.body != null && ar.body.length > 0) p.body.write(ar.body, 0, ar.body.length);
                        if (ar.endBody) {
                            p.eventEnded = true;
                            pending.remove(sf.streamId);
                            finishPendingSuccess(p);
                            eventEndReason = "http_" + ar.status;
                        }
                    }
                } else if (sf.bodyChunk != null) {
                    Proto.BodyChunkData bc = Proto.readBodyChunk(sf.bodyChunk);
                    p.lastActivityAt = System.currentTimeMillis();
                    if (p.status >= 200 && p.status < 300) {
                        if (bc.data != null && bc.data.length > 0) {
                            eventChunkToDeliver = bc.data;
                        }
                        if (bc.endBody) {
                            p.eventEnded = true;
                            pending.remove(sf.streamId);
                            eventEndReason = "eof";
                        }
                    } else {
                        if (bc.data != null && bc.data.length > 0) p.body.write(bc.data, 0, bc.data.length);
                        if (bc.endBody) {
                            p.eventEnded = true;
                            pending.remove(sf.streamId);
                            finishPendingSuccess(p);
                            eventEndReason = "http_" + p.status;
                        }
                    }
                } else if (sf.reset != null) {
                    Proto.ResetData rd = Proto.readReset(sf.reset);
                    p.eventEnded = true;
                    pending.remove(sf.streamId);
                    HttpResult r = new HttpResult();
                    r.streamReset = true;
                    r.resetCode = rd.code;
                    r.error = "Noise stream reset code=" + rd.code
                            + (rd.reason.isEmpty() ? "" : (" reason=" + rd.reason));
                    if (p.result == null) {
                        p.result = r;
                        p.done.countDown();
                    }
                    eventEndReason = r.error;
                }
            } else {
                if (p.result != null) return;
                if (sf.response != null) {
                    Proto.ApplicationResponseData ar = Proto.readApplicationResponse(sf.response);
                    p.gotResponse = true;
                    p.status = ar.status;
                    p.lastActivityAt = System.currentTimeMillis();
                    if (ar.contentLength > 0) {
                        p.expectedTotal = ar.contentLength;
                    }
                    if (!appendResponseBytes(p, ar.body)) {
                        return;
                    }
                    if (ar.endBody) {
                        finishPendingSuccess(p);
                    }
                } else if (sf.bodyChunk != null) {
                    Proto.BodyChunkData bc = Proto.readBodyChunk(sf.bodyChunk);
                    p.lastActivityAt = System.currentTimeMillis();
                    if (!appendResponseBytes(p, bc.data)) {
                        return;
                    }
                    if (bc.endBody) {
                        finishPendingSuccess(p);
                    }
                } else if (sf.reset != null) {
                    Proto.ResetData rd = Proto.readReset(sf.reset);
                    HttpResult r = new HttpResult();
                    r.streamReset = true;
                    r.resetCode = rd.code;
                    r.error = "Noise stream reset code=" + rd.code
                            + (rd.reason.isEmpty() ? "" : (" reason=" + rd.reason));
                    p.result = r;
                    p.done.countDown();
                }
            }
        }
        if (eventChunkToDeliver != null && listener != null) {
            try { listener.onChunk(eventChunkToDeliver); } catch (Throwable ignored) {}
        }
        if (eventEndReason != null && listener != null) {
            try { listener.onEnded(eventEndReason); } catch (Throwable ignored) {}
        }
    }

    private boolean appendResponseBytes(Pending p, byte[] chunk) {
        if (chunk == null || chunk.length == 0) return true;
        if (p.streamOut != null) {
            // 仅对 2xx 响应直写目标流，避免 4xx/5xx 错误 JSON 污染已打开的文件流
            if (p.status >= 200 && p.status < 300) {
                try {
                    p.streamOut.write(chunk);
                    p.writtenBytes += chunk.length;
                    if (p.progressCallback != null) {
                        p.progressCallback.onProgress(p.writtenBytes, p.expectedTotal);
                    }
                    return true;
                } catch (IOException ioe) {
                    HttpResult r = new HttpResult();
                    r.status = p.status;
                    r.bytesTransferred = p.writtenBytes;
                    r.error = "流式落盘失败: " + ioe.getMessage();
                    p.result = r;
                    p.done.countDown();
                    return false;
                }
            } else {
                int remain = STREAM_ERROR_SNIPPET_LIMIT - p.body.size();
                if (remain > 0) {
                    p.body.write(chunk, 0, Math.min(remain, chunk.length));
                }
                return true;
            }
        }
        p.body.write(chunk, 0, chunk.length);
        return true;
    }

    private void finishPendingSuccess(Pending p) {
        HttpResult r = new HttpResult();
        r.status = p.status;
        if (p.streamOut != null) {
            if (p.status >= 200 && p.status < 300) {
                try {
                    p.streamOut.flush();
                } catch (IOException ioe) {
                    r.error = "流式刷新失败: " + ioe.getMessage();
                }
                r.bytesTransferred = p.writtenBytes;
                r.body = new byte[0];
                if (r.error == null && p.writtenBytes == 0 && p.progressCallback != null) {
                    p.progressCallback.onProgress(0L, Math.max(0L, p.expectedTotal));
                }
            } else {
                r.body = p.body.toByteArray();
            }
        } else {
            r.body = p.body.toByteArray();
            r.bytesTransferred = r.body.length;
        }
        p.result = r;
        p.done.countDown();
    }

    private void awaitSendQueueDrain() throws IOException {
        WebSocket socket = this.ws;
        if (socket == null) throw new IOException("Noise WebSocket 未连接");
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (socket.queueSize() > MAX_WS_QUEUE_BYTES) {
            if (failure != null) throw new IOException("Noise 连接已断开: " + failure.getMessage(), failure);
            if (System.currentTimeMillis() > deadline) {
                throw new IOException("Noise 发送队列背压超时");
            }
            try {
                Thread.sleep(15);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Noise 发送被中断");
            }
        }
    }

    private void sendServiceFrame(long streamId, byte[] serviceFrameBytes) throws Exception {
        byte[] serviceReq = Proto.writeServiceRequest(SERVICE_DAEMON, serviceFrameBytes);
        int total = Math.max(1, (serviceReq.length + CHUNK_BYTES - 1) / CHUNK_BYTES);
        if (total > 256) {
            throw new IOException("Noise payload too large for single frame: " + serviceReq.length + " bytes (" + total + " chunks)");
        }
        byte[] rnd = NoiseXX.randomBytes(8);
        long chunkId = 0;
        for (int i = 0; i < 8; i++) chunkId = (chunkId << 8) | (rnd[i] & 0xffL);
        chunkId &= 0x7fffffffffffffffL;
        for (int i = 0; i < total; i++) {
            awaitSendQueueDrain();
            int from = i * CHUNK_BYTES;
            int to = Math.min(serviceReq.length, from + CHUNK_BYTES);
            byte[] payload = Arrays.copyOfRange(serviceReq, from, to);
            byte[] frame = Proto.writeNoiseFrame(chunkId, i, total, payload);
            synchronized (sendLock) {
                if (disposed) throw new IOException("Noise 客户端已关闭");
                if (failure != null) throw asException(failure);
                WebSocket socket = this.ws;
                NoiseXX.CipherState cs = this.sendCs;
                if (socket == null || cs == null) throw new IOException("Noise 连接已断开");
                byte[] ct = cs.encryptWithAd(new byte[0], frame);
                boolean enqueued;
                try {
                    enqueued = socket.send(ByteString.of(ct));
                } catch (Throwable t) {
                    // 加密后发送抛异常会导致 AEAD 发送 Nonce 失步，必须立即作废会话并切断连接
                    fail(t);
                    try { socket.cancel(); } catch (Throwable ignored) {}
                    throw asException(t);
                }
                if (!enqueued) {
                    IOException ioe = new IOException("Noise 帧发送失败");
                    fail(ioe);
                    try { socket.cancel(); } catch (Throwable ignored) {}
                    throw ioe;
                }
            }
        }
    }

    private long startRequest(String verb, String path, List<String[]> headers, byte[] body, boolean endBody, Pending p) throws Exception {
        long streamId;
        synchronized (stateLock) { streamId = nextStreamId++; }
        pending.put(streamId, p);
        try {
            byte[] appReq = Proto.writeApplicationRequest(verb, path, headers, body == null ? new byte[0] : body, endBody);
            byte[] sf = Proto.writeServiceFrameRequest(streamId, appReq);
            sendServiceFrame(streamId, sf);
            return streamId;
        } catch (Throwable t) {
            pending.remove(streamId);
            throw t;
        }
    }

    private HttpResult await(Pending p, long streamId) {
        return await(p, streamId, timeoutMs, timeoutMs);
    }

    private HttpResult await(Pending p, long streamId, long idleTimeoutMs, long maxTotalTimeoutMs) {
        try {
            long startMs = System.currentTimeMillis();
            long hardDeadline = startMs + Math.max(timeoutMs, maxTotalTimeoutMs);
            long effectiveIdle = Math.max(15_000L, idleTimeoutMs);
            while (true) {
                if (p.done.await(5_000L, TimeUnit.MILLISECONDS)) {
                    return p.result == null ? new HttpResult() : p.result;
                }
                long now = System.currentTimeMillis();
                if (now >= hardDeadline || (now - p.lastActivityAt) >= effectiveIdle) {
                    synchronized (p) {
                        if (p.result != null) return p.result;
                        HttpResult r = new HttpResult();
                        r.status = p.status;
                        r.bytesTransferred = p.writtenBytes;
                        r.error = "Noise 请求超时 [" + stage + "]";
                        p.result = r;
                        p.done.countDown();
                        return r;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            synchronized (p) {
                if (p.result != null) return p.result;
                HttpResult r = new HttpResult();
                r.status = p.status;
                r.bytesTransferred = p.writtenBytes;
                r.error = "Noise 请求被中断";
                p.result = r;
                p.done.countDown();
                return r;
            }
        } finally {
            pending.remove(streamId);
        }
    }

    private List<String[]> buildBaseHeaders(String contentType) {
        return buildBaseHeaders(contentType, null);
    }

    private List<String[]> buildBaseHeaders(String contentType, List<String[]> extraHeaders) {
        List<String[]> headers = new ArrayList<>();
        if (contentType != null && !contentType.isEmpty()) {
            headers.add(new String[]{"Content-Type", contentType});
        }
        headers.add(new String[]{"x-request-id", UUID.randomUUID().toString()});
        headers.add(new String[]{"x-app-id", appId});
        headers.add(new String[]{"Accept-Language", acceptLanguage});
        headers.add(new String[]{"Accept", "application/json, */*"});
        if (extraHeaders != null) {
            headers.addAll(extraHeaders);
        }
        return headers;
    }

    /** 在已建立的 Noise 连接上发送普通请求（不关闭连接，供复用）。 */
    public HttpResult requestOnOpen(String verb, String path, String contentType, byte[] body) throws Exception {
        return requestOnOpenWithHeaders(verb, path, contentType, body, null, true);
    }

    public HttpResult requestOnOpen(String verb, String path, String contentType, byte[] body, boolean allowReconnect) throws Exception {
        return requestOnOpenWithHeaders(verb, path, contentType, body, null, allowReconnect);
    }

    public HttpResult requestOnOpenWithHeaders(String verb, String path, String contentType,
                                               byte[] body, List<String[]> extraHeaders) throws Exception {
        return requestOnOpenWithHeaders(verb, path, contentType, body, extraHeaders, true);
    }

    public HttpResult requestOnOpenWithHeaders(String verb, String path, String contentType,
                                               byte[] body, List<String[]> extraHeaders, boolean allowReconnect) throws Exception {
        if (disposed) throw new IOException("Noise 客户端已关闭");
        if (!isConnected()) {
            if (!allowReconnect) {
                HttpResult r = new HttpResult();
                r.error = "Noise 会话已断开";
                return r;
            }
            connect();
        }
        stage = "request:" + path;
        Pending p = new Pending();
        long streamId = startRequest(verb, path, buildBaseHeaders(contentType, extraHeaders), body, true, p);
        return await(p, streamId);
    }

    /**
     * 订阅长连接事件流（对应官方 GatewayRpc.SubscribeAsync("/chat/subscribe")）：
     * 收到 2xx ResponseHead 后立即返回 SubscribeResult，后续 BodyChunk 持续回调 listener。
     */
    public SubscribeResult subscribeStream(String path, byte[] body, EventStreamListener listener,
                                           long openTimeoutMs) throws Exception {
        if (listener == null) throw new IllegalArgumentException("listener is null");
        if (!isConnected()) connect();
        stage = "subscribe:" + path;
        Pending p = new Pending(null, -1L, null, listener);
        byte[] payload = (body == null || body.length == 0) ? "{}".getBytes(StandardCharsets.UTF_8) : body;
        long streamId = startRequest("POST", path, buildBaseHeaders("application/json"), payload, true, p);
        long waitMs = Math.max(3_000L, openTimeoutMs);
        if (!p.done.await(waitMs, TimeUnit.MILLISECONDS)) {
            pending.remove(streamId);
            HttpResult timeout = new HttpResult();
            timeout.error = "订阅打开超时 [" + path + "]";
            return new SubscribeResult(timeout, streamId);
        }
        HttpResult res = p.result != null ? p.result : new HttpResult();
        if (!res.ok()) {
            pending.remove(streamId);
        }
        return new SubscribeResult(res, streamId);
    }

    public void unsubscribeStream(long streamId) {
        if (streamId <= 0) return;
        Pending removed = pending.remove(streamId);
        if (removed != null) {
            synchronized (removed) { removed.eventEnded = true; }
        }
        if (isConnected()) {
            try {
                byte[] reset = Proto.writeReset(0, "client_unsubscribe");
                sendServiceFrame(streamId, Proto.writeServiceFrameReset(streamId, reset));
            } catch (Throwable ignored) {}
        }
    }

    /**
     * 在已建立的 Noise 连接上流式下载到 OutputStream：
     * 收到 ApplicationResponse.body 与每个 BodyChunkData.data 时即刻落盘并回调实时进度，
     * 绝不将整个大文件缓存在 Java 堆内存；超时按预期体积与活跃心跳动态放宽。
     */
    public HttpResult downloadToStreamOnOpen(String path, OutputStream out, long expectedSize,
                                             JarvisFsClient.ProgressCallback progressCallback) throws Exception {
        if (out == null) throw new IllegalArgumentException("out is null");
        if (!isConnected()) connect();
        stage = "download:" + path;
        Pending p = new Pending(out, expectedSize > 0 ? expectedSize : -1L, progressCallback);
        long streamId = startRequest("GET", path, buildBaseHeaders(null), new byte[0], true, p);
        long totalTimeout = computeStreamTotalTimeoutMs(expectedSize);
        return await(p, streamId, STREAM_IDLE_TIMEOUT_MS, totalTimeout);
    }

    static long computeStreamTotalTimeoutMs(long expectedSize) {
        if (expectedSize <= 0) return Math.max(300_000L, 120_000L);
        long extraMs = (expectedSize / (128L * 1024L)) * 1000L;
        long total = 120_000L + extraMs;
        return Math.min(STREAM_MAX_TOTAL_TIMEOUT_MS, Math.max(120_000L, total));
    }

    /** 发送普通 JSON 请求（GET/POST），完成后关闭连接。 */
    public HttpResult request(String verb, String path, String contentType, byte[] body) throws Exception {
        connect();
        try {
            return requestOnOpen(verb, path, contentType, body);
        } finally {
            close();
        }
    }

    /** 流式 multipart 上传（单次连接），完成后关闭连接。 */
    public HttpResult uploadMultipart(String path, String targetPath, File file, boolean overwrite, boolean optimisticForSend) throws Exception {
        return uploadMultipart(path, targetPath, file, overwrite, optimisticForSend, null);
    }

    public HttpResult uploadMultipart(String path, String targetPath, File file, boolean overwrite,
                                      boolean optimisticForSend, JarvisFsClient.ProgressCallback progressCallback) throws Exception {
        connect();
        try {
            return uploadMultipartOnOpen(path, targetPath, file, overwrite, optimisticForSend, progressCallback);
        } finally {
            close();
        }
    }

    /** 在已建立的 Noise 连接上执行流式 multipart /fs/upload（含 Content-Length、发送队列背压与早停检测）。 */
    public HttpResult uploadMultipartOnOpen(String path, String targetPath, File file, boolean overwrite,
                                            boolean optimisticForSend, JarvisFsClient.ProgressCallback progressCallback) throws Exception {
        return uploadMultipartOnOpen(path, targetPath, file, overwrite, optimisticForSend, progressCallback, true);
    }

    public HttpResult uploadMultipartOnOpen(String path, String targetPath, File file, boolean overwrite,
                                            boolean optimisticForSend, JarvisFsClient.ProgressCallback progressCallback,
                                            boolean allowReconnect) throws Exception {
        if (disposed) throw new IOException("Noise 客户端已关闭");
        if (file == null || !file.exists() || !file.isFile()) {
            HttpResult r = new HttpResult();
            r.error = "文件不存在";
            return r;
        }
        if (!isConnected()) {
            if (!allowReconnect) {
                HttpResult r = new HttpResult();
                r.error = "Noise 会话已断开";
                return r;
            }
            connect();
        }
        stage = "upload-multipart";

        String boundary = "----MuseNoise" + UUID.randomUUID().toString().replace("-", "");
        StringBuilder sb = new StringBuilder();
        sb.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"path\"\r\n\r\n").append(targetPath).append("\r\n");
        sb.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"create_parent\"\r\n\r\ntrue\r\n");
        sb.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"overwrite\"\r\n\r\n")
                .append(overwrite ? "true" : "false").append("\r\n");
        if (optimisticForSend) {
            sb.append("--").append(boundary).append("\r\n")
                    .append("Content-Disposition: form-data; name=\"optimistic_upload_for_send\"\r\n\r\ntrue\r\n");
        }
        int slashIdx = targetPath == null ? -1 : targetPath.lastIndexOf('/');
        String rawName = (targetPath != null && slashIdx >= 0 && slashIdx < targetPath.length() - 1)
                ? targetPath.substring(slashIdx + 1)
                : ((targetPath != null && !targetPath.isEmpty()) ? targetPath : file.getName());
        String safeName = rawName.replaceAll("[\"\\r\\n]", "_");
        sb.append("--").append(boundary).append("\r\n")
                .append("Content-Disposition: form-data; name=\"file\"; filename=\"").append(safeName).append("\"\r\n")
                .append("Content-Type: application/octet-stream\r\n\r\n");
        byte[] prefix = sb.toString().getBytes(StandardCharsets.UTF_8);
        byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        long fileLen = file.length();
        long totalWireBody = prefix.length + fileLen + suffix.length;

        List<String[]> headers = buildBaseHeaders("multipart/form-data; boundary=" + boundary);
        headers.add(new String[]{"Content-Length", String.valueOf(totalWireBody)});

        Pending p = new Pending();
        long streamId;
        synchronized (stateLock) { streamId = nextStreamId++; }
        pending.put(streamId, p);
        try {
            // 首帧：请求头，body 留空，end_body=false，后续走 body_chunk
            byte[] appReq = Proto.writeApplicationRequest("POST", path, headers, new byte[0], false);
            sendServiceFrame(streamId, Proto.writeServiceFrameRequest(streamId, appReq));

            boolean abortedEarly = false;
            long sentFileBytes = 0L;
            ByteArrayOutputStream pendingBuf = new ByteArrayOutputStream(BODY_CHUNK_BYTES + prefix.length);
            pendingBuf.write(prefix);
            try (InputStream in = new FileInputStream(file)) {
                byte[] buf = new byte[BODY_CHUNK_BYTES];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (p.done.getCount() == 0 || failure != null) {
                        abortedEarly = true;
                        break;
                    }
                    pendingBuf.write(buf, 0, n);
                    sentFileBytes += n;
                    if (pendingBuf.size() >= BODY_CHUNK_BYTES) {
                        sendBodyChunk(streamId, pendingBuf.toByteArray(), false);
                        pendingBuf.reset();
                        if (progressCallback != null) {
                            progressCallback.onProgress(sentFileBytes, fileLen);
                        }
                    }
                }
            }
            if (!abortedEarly && p.done.getCount() > 0 && failure == null) {
                pendingBuf.write(suffix);
                sendBodyChunk(streamId, pendingBuf.toByteArray(), true);
                if (progressCallback != null) {
                    progressCallback.onProgress(fileLen, fileLen);
                }
            }
            return await(p, streamId);
        } catch (Throwable t) {
            pending.remove(streamId);
            throw t;
        }
    }

    /**
     * 在已建立的 Noise 连接上走网页同款 /fs/write 分块 JSON 上传：
     * - 每块 512 KiB（524288 字节）原始数据转 Base64；
     * - 多块文件先写同目录 .upload-<uuid>.part，再 /fs/stat 校验字节数并 /fs/rename 原子发布；
     * - 失败时自动清理临时 .part 文件。
     */
    public HttpResult uploadViaFsWriteOnOpen(String targetPath, File file, boolean overwrite,
                                             JarvisFsClient.ProgressCallback progressCallback) throws Exception {
        return uploadViaFsWriteOnOpen(targetPath, file, overwrite, progressCallback, true);
    }

    public HttpResult uploadViaFsWriteOnOpen(String targetPath, File file, boolean overwrite,
                                             JarvisFsClient.ProgressCallback progressCallback,
                                             boolean allowReconnect) throws Exception {
        if (disposed) throw new IOException("Noise 客户端已关闭");
        if (file == null || !file.exists() || !file.isFile()) {
            HttpResult r = new HttpResult();
            r.error = "文件不存在";
            return r;
        }
        if (!isConnected()) {
            if (!allowReconnect) {
                HttpResult r = new HttpResult();
                r.error = "Noise 会话已断开";
                return r;
            }
            connect();
        }
        stage = "upload-fs-write";

        long fileSize = file.length();
        int totalChunks = fileSize == 0L ? 0 : (int) ((fileSize + FS_WRITE_CHUNK_BYTES - 1L) / FS_WRITE_CHUNK_BYTES);
        boolean staged = totalChunks > 1;
        int slash = targetPath.lastIndexOf('/');
        String dirPrefix = slash >= 0 ? targetPath.substring(0, slash + 1) : "";
        String partPath = dirPrefix + ".upload-" + UUID.randomUUID() + ".part";
        String writePath = staged ? partPath : targetPath;

        try {
            if (totalChunks == 0) {
                JSONObject req = new JSONObject();
                req.put("path", writePath);
                req.put("data_base64", "");
                req.put("overwrite", overwrite);
                req.put("append", false);
                req.put("create_parent", true);
                HttpResult wr = requestOnOpen("POST", "/fs/write", "application/json",
                        req.toString().getBytes(StandardCharsets.UTF_8), allowReconnect);
                if (!wr.ok()) return wr;
                if (progressCallback != null) progressCallback.onProgress(0L, 0L);
            } else {
                long sent = 0L;
                byte[] buf = new byte[FS_WRITE_CHUNK_BYTES];
                try (InputStream in = new FileInputStream(file)) {
                    for (int chunkIdx = 0; chunkIdx < totalChunks; chunkIdx++) {
                        int readTotal = 0;
                        while (readTotal < buf.length) {
                            int n = in.read(buf, readTotal, buf.length - readTotal);
                            if (n == -1) break;
                            readTotal += n;
                        }
                        if (readTotal <= 0) break;
                        byte[] slice = (readTotal == buf.length) ? buf : Arrays.copyOf(buf, readTotal);
                        String b64 = Base64.getEncoder().encodeToString(slice);

                        JSONObject req = new JSONObject();
                        req.put("path", writePath);
                        req.put("data_base64", b64);
                        req.put("overwrite", chunkIdx == 0 && (staged || overwrite));
                        req.put("append", chunkIdx != 0);
                        req.put("create_parent", chunkIdx == 0);

                        stage = "upload-fs-write(" + (chunkIdx + 1) + "/" + totalChunks + ")";
                        HttpResult wr = requestOnOpen("POST", "/fs/write", "application/json",
                                req.toString().getBytes(StandardCharsets.UTF_8), allowReconnect);
                        if (!wr.ok()) {
                            if (staged) cleanupPartQuietly(partPath);
                            return wr;
                        }
                        sent += readTotal;
                        if (progressCallback != null) {
                            progressCallback.onProgress(sent, fileSize);
                        }
                    }
                }
            }

            if (staged) {
                stage = "upload-fs-stat";
                JSONObject statReq = new JSONObject();
                statReq.put("path", partPath);
                HttpResult statResp = requestOnOpen("POST", "/fs/stat", "application/json",
                        statReq.toString().getBytes(StandardCharsets.UTF_8), allowReconnect);
                if (!statResp.ok()) {
                    cleanupPartQuietly(partPath);
                    return statResp;
                }
                JSONObject statJson = new JSONObject(statResp.text());
                long remoteSize = statJson.optLong("size", -1L);
                String kind = statJson.optString("kind", "");
                if (!"file".equals(kind) || remoteSize != fileSize) {
                    cleanupPartQuietly(partPath);
                    HttpResult mismatch = new HttpResult();
                    mismatch.error = "fs/stat 校验失败: kind=" + kind + " remoteSize=" + remoteSize + " localSize=" + fileSize;
                    return mismatch;
                }

                stage = "upload-fs-rename";
                JSONObject renameReq = new JSONObject();
                renameReq.put("source", partPath);
                renameReq.put("destination", targetPath);
                renameReq.put("create_parent", true);
                renameReq.put("overwrite", overwrite);
                HttpResult renameResp = requestOnOpen("POST", "/fs/rename", "application/json",
                        renameReq.toString().getBytes(StandardCharsets.UTF_8), allowReconnect);
                if (!renameResp.ok()) {
                    cleanupPartQuietly(partPath);
                    return renameResp;
                }
            }

            HttpResult ok = new HttpResult();
            ok.status = 200;
            JSONObject okJson = new JSONObject();
            okJson.put("ok", true);
            okJson.put("path", targetPath);
            okJson.put("bytes_written", fileSize);
            ok.body = okJson.toString().getBytes(StandardCharsets.UTF_8);
            return ok;
        } catch (Exception e) {
            if (staged) cleanupPartQuietly(partPath);
            throw e;
        }
    }

    private void cleanupPartQuietly(String partPath) {
        try {
            if (!isConnected()) return;
            JSONObject del = new JSONObject();
            del.put("path", partPath);
            del.put("recursive", false);
            requestOnOpen("POST", "/fs/delete", "application/json",
                    del.toString().getBytes(StandardCharsets.UTF_8), false);
        } catch (Exception ignored) {
        }
    }

    private void sendBodyChunk(long streamId, byte[] data, boolean endBody) throws Exception {
        byte[] bc = Proto.writeBodyChunk(data, endBody);
        byte[] sf = Proto.writeServiceFrameBodyChunk(streamId, bc);
        sendServiceFrame(streamId, sf);
    }

    private void wakeAllPendingOnClose(String reason) {
        CountDownLatch o = opened;
        if (o != null) o.countDown();
        CountDownLatch h = handshakeDone;
        if (h != null) h.countDown();
        List<Runnable> endNotifications = new ArrayList<>();
        for (Map.Entry<Long, Pending> e : new ArrayList<>(pending.entrySet())) {
            Pending p = pending.remove(e.getKey());
            if (p == null) continue;
            synchronized (p) {
                if (p.isEventStream() && !p.eventEnded) {
                    p.eventEnded = true;
                    final EventStreamListener listener = p.eventListener;
                    endNotifications.add(() -> listener.onEnded(reason));
                }
                if (p.result == null) {
                    HttpResult r = new HttpResult();
                    r.status = p.status;
                    r.bytesTransferred = p.writtenBytes;
                    r.error = reason;
                    p.result = r;
                }
            }
            p.done.countDown();
        }
        for (Runnable r : endNotifications) {
            try { r.run(); } catch (Throwable ignored) {}
        }
    }

    private void closeConnectionOnly(String reason) {
        closeCount.incrementAndGet();
        WebSocket socket;
        synchronized (sendLock) {
            socket = this.ws;
            this.ws = null;
            this.sendCs = null;
        }
        try {
            if (socket != null) socket.close(1000, "done");
        } catch (Exception ignored) {
        }
        OkHttpClient client = this.http;
        this.http = null;
        if (client != null && client != SHARED_HTTP_BASE) {
            try { client.connectionPool().evictAll(); } catch (Exception ignored) {}
        }
        synchronized (stateLock) {
            handshakeEstablished = false;
            recvCs = null;
        }
        wakeAllPendingOnClose(reason);
    }

    public void close() {
        disposed = true;
        closeConnectionOnly("Noise 连接已关闭");
    }

    // ------------------- protobuf helpers ------------------- //

    static final class Proto {
        static final int WIRE_VARINT = 0;
        static final int WIRE_BYTES = 2;

        static final class NoiseFrameData {
            long chunkId;
            int chunkIndex;
            int totalChunks;
            byte[] payload;
        }

        static final class ServiceRequestData {
            int service;
            byte[] payload;
        }

        static final class ServiceResponseData {
            byte[] payload;
        }

        static final class ServiceFrameData {
            long streamId;
            byte[] request;
            byte[] response;
            byte[] bodyChunk;
            byte[] reset;
        }

        static final class ApplicationResponseData {
            int status;
            long contentLength = -1L;
            byte[] body = new byte[0];
            boolean endBody;
        }

        static final class BodyChunkData {
            byte[] data = new byte[0];
            boolean endBody;
        }

        static final class ResetData {
            int code;
            String reason = "";
        }

        static final class Reader {
            final byte[] data;
            int pos;
            Reader(byte[] data) { this.data = data; }
            boolean eof() { return pos >= data.length; }
            long readVarint() {
                long result = 0;
                int shift = 0;
                while (pos < data.length) {
                    int b = data[pos++] & 0xff;
                    result |= (long) (b & 0x7f) << shift;
                    if ((b & 0x80) == 0) return result;
                    shift += 7;
                    if (shift > 63) throw new IllegalArgumentException("varint too long");
                }
                throw new IllegalArgumentException("truncated varint");
            }
            byte[] readBytes() {
                int len = (int) readVarint();
                if (len < 0 || pos + len > data.length) throw new IllegalArgumentException("truncated bytes");
                byte[] out = Arrays.copyOfRange(data, pos, pos + len);
                pos += len;
                return out;
            }
            void skip(int wire) {
                if (wire == WIRE_VARINT) readVarint();
                else if (wire == WIRE_BYTES) readBytes();
                else if (wire == 5) pos += 4;
                else if (wire == 1) pos += 8;
                else throw new IllegalArgumentException("unsupported wire " + wire);
            }
        }

        static final class Writer {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            void varint(long v) {
                while ((v & ~0x7fL) != 0) {
                    out.write((int) ((v & 0x7f) | 0x80));
                    v >>>= 7;
                }
                out.write((int) v);
            }
            void tag(int field, int wire) { varint(((long) field << 3) | wire); }
            void bytes(int field, byte[] b) {
                if (b == null) b = new byte[0];
                tag(field, WIRE_BYTES);
                varint(b.length);
                out.write(b, 0, b.length);
            }
            void string(int field, String s) {
                bytes(field, (s == null ? "" : s).getBytes(StandardCharsets.UTF_8));
            }
            void varintField(int field, long v) {
                tag(field, WIRE_VARINT);
                varint(v);
            }
            byte[] toByteArray() { return out.toByteArray(); }
        }

        static byte[] writeNoiseFrame(long chunkId, int chunkIndex, int totalChunks, byte[] payload) {
            Writer w = new Writer();
            w.varintField(1, chunkId);
            w.varintField(2, chunkIndex);
            w.varintField(3, totalChunks);
            w.bytes(4, payload);
            return w.toByteArray();
        }

        static NoiseFrameData readNoiseFrame(byte[] data) {
            NoiseFrameData f = new NoiseFrameData();
            Reader r = new Reader(data);
            while (!r.eof()) {
                long tag = r.readVarint();
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7);
                if (field == 1 && wire == WIRE_VARINT) f.chunkId = r.readVarint();
                else if (field == 2 && wire == WIRE_VARINT) f.chunkIndex = (int) r.readVarint();
                else if (field == 3 && wire == WIRE_VARINT) f.totalChunks = (int) r.readVarint();
                else if (field == 4 && wire == WIRE_BYTES) f.payload = r.readBytes();
                else r.skip(wire);
            }
            if (f.totalChunks <= 0) f.totalChunks = 1;
            if (f.payload == null) f.payload = new byte[0];
            return f;
        }

        static byte[] writeServiceRequest(int service, byte[] payload) {
            Writer w = new Writer();
            w.varintField(1, service);
            w.bytes(2, payload);
            return w.toByteArray();
        }

        static ServiceResponseData readServiceResponse(byte[] data) {
            ServiceResponseData s = new ServiceResponseData();
            Reader r = new Reader(data);
            while (!r.eof()) {
                long tag = r.readVarint();
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7);
                if (field == 1 && wire == WIRE_BYTES) s.payload = r.readBytes();
                else r.skip(wire);
            }
            return s;
        }

        static ServiceRequestData readServiceRequest(byte[] data) {
            ServiceRequestData s = new ServiceRequestData();
            Reader r = new Reader(data);
            while (!r.eof()) {
                long tag = r.readVarint();
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7);
                if (field == 1 && wire == WIRE_VARINT) s.service = (int) r.readVarint();
                else if (field == 2 && wire == WIRE_BYTES) s.payload = r.readBytes();
                else r.skip(wire);
            }
            return s;
        }

        static byte[] writeHeader(String key, String value) {
            Writer w = new Writer();
            w.string(1, key);
            w.string(2, value);
            return w.toByteArray();
        }

        static byte[] writeApplicationRequest(String verb, String path, List<String[]> headers, byte[] body, boolean endBody) {
            Writer w = new Writer();
            w.string(1, verb);
            w.string(2, path);
            if (headers != null) {
                for (String[] h : headers) w.bytes(3, writeHeader(h[0], h[1]));
            }
            w.bytes(4, body == null ? new byte[0] : body);
            w.varintField(5, endBody ? 1 : 0);
            return w.toByteArray();
        }

        static byte[] writeApplicationResponse(int status, List<String[]> headers, byte[] body, boolean endBody) {
            Writer w = new Writer();
            w.varintField(1, status);
            if (headers != null) for (String[] h : headers) w.bytes(2, writeHeader(h[0], h[1]));
            w.bytes(3, body == null ? new byte[0] : body);
            w.varintField(4, endBody ? 1 : 0);
            return w.toByteArray();
        }

        static String[] readHeader(byte[] data) {
            String key = "";
            String value = "";
            Reader r = new Reader(data);
            while (!r.eof()) {
                long tag = r.readVarint();
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7);
                if (field == 1 && wire == WIRE_BYTES) key = new String(r.readBytes(), StandardCharsets.UTF_8);
                else if (field == 2 && wire == WIRE_BYTES) value = new String(r.readBytes(), StandardCharsets.UTF_8);
                else r.skip(wire);
            }
            return new String[]{key, value};
        }

        static ApplicationResponseData readApplicationResponse(byte[] data) {
            ApplicationResponseData a = new ApplicationResponseData();
            Reader r = new Reader(data);
            while (!r.eof()) {
                long tag = r.readVarint();
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7);
                if (field == 1 && wire == WIRE_VARINT) a.status = (int) r.readVarint();
                else if (field == 2 && wire == WIRE_BYTES) {
                    String[] h = readHeader(r.readBytes());
                    if ("content-length".equalsIgnoreCase(h[0].trim())) {
                        try {
                            long cl = Long.parseLong(h[1].trim());
                            if (cl >= 0) a.contentLength = cl;
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                else if (field == 3 && wire == WIRE_BYTES) a.body = r.readBytes();
                else if (field == 4 && wire == WIRE_VARINT) a.endBody = r.readVarint() != 0;
                else r.skip(wire);
            }
            return a;
        }

        static byte[] writeBodyChunk(byte[] data, boolean endBody) {
            Writer w = new Writer();
            w.bytes(1, data == null ? new byte[0] : data);
            w.varintField(2, endBody ? 1 : 0);
            return w.toByteArray();
        }

        static BodyChunkData readBodyChunk(byte[] data) {
            BodyChunkData b = new BodyChunkData();
            Reader r = new Reader(data);
            while (!r.eof()) {
                long tag = r.readVarint();
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7);
                if (field == 1 && wire == WIRE_BYTES) b.data = r.readBytes();
                else if (field == 2 && wire == WIRE_VARINT) b.endBody = r.readVarint() != 0;
                else r.skip(wire);
            }
            return b;
        }

        static byte[] writeReset(int code, String reason) {
            Writer w = new Writer();
            w.varintField(1, code);
            if (reason != null && !reason.isEmpty()) w.string(2, reason);
            return w.toByteArray();
        }

        static ResetData readReset(byte[] data) {
            ResetData rd = new ResetData();
            Reader r = new Reader(data);
            while (!r.eof()) {
                long tag = r.readVarint();
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7);
                if (field == 1 && wire == WIRE_VARINT) rd.code = (int) r.readVarint();
                else if (field == 2 && wire == WIRE_BYTES) rd.reason = new String(r.readBytes(), StandardCharsets.UTF_8);
                else r.skip(wire);
            }
            return rd;
        }

        static byte[] writeServiceFrameRequest(long streamId, byte[] appReq) {
            Writer w = new Writer();
            w.varintField(1, streamId);
            w.bytes(2, appReq);
            return w.toByteArray();
        }

        static byte[] writeServiceFrameBodyChunk(long streamId, byte[] bodyChunk) {
            Writer w = new Writer();
            w.varintField(1, streamId);
            w.bytes(4, bodyChunk);
            return w.toByteArray();
        }

        static byte[] writeServiceFrameReset(long streamId, byte[] reset) {
            Writer w = new Writer();
            w.varintField(1, streamId);
            w.bytes(5, reset);
            return w.toByteArray();
        }

        static ServiceFrameData readServiceFrame(byte[] data) {
            ServiceFrameData f = new ServiceFrameData();
            Reader r = new Reader(data);
            while (!r.eof()) {
                long tag = r.readVarint();
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7);
                if (field == 1 && wire == WIRE_VARINT) f.streamId = r.readVarint();
                else if (field == 2 && wire == WIRE_BYTES) f.request = r.readBytes();
                else if (field == 3 && wire == WIRE_BYTES) f.response = r.readBytes();
                else if (field == 4 && wire == WIRE_BYTES) f.bodyChunk = r.readBytes();
                else if (field == 5 && wire == WIRE_BYTES) f.reset = r.readBytes();
                else r.skip(wire);
            }
            return f;
        }
    }
}
