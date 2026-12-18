package com.seekstars.muselauncher;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

/**
 * 原生 Noise 第二通道（网页同款）：wss /v1/noise + Noise_XX_25519_AESGCM_SHA256，
 * 握手后发送 protobuf(NoiseTransportFrame(ServiceRequest(ServiceFrame(ApplicationRequest)))) 的 HTTP-over-Noise 帧。
 * 不依赖 WebView；与网页 Noise 通道并存。
 */
public final class NativeNoiseClient {

    private static final int CHUNK_BYTES = 65489;
    private static final int BODY_CHUNK_BYTES = 48 * 1024;
    private static final int SERVICE_DAEMON = 0;
    private static final String APP_ID = "hatch-web";

    public static final class HttpResult {
        public int status;
        public byte[] body = new byte[0];
        public String error;
        public boolean ok() { return error == null && status >= 200 && status < 300; }
        public String text() { return new String(body, StandardCharsets.UTF_8); }
    }

    private final String edgeBaseUrl;
    private final String vmId;
    private final String jwt;
    private final String notaryToken;
    private final String userAgent;
    private final int timeoutMs;
    private OkHttpClient http;
    private WebSocket ws;
    private final CountDownLatch opened = new CountDownLatch(1);
    private final CountDownLatch handshakeDone = new CountDownLatch(1);
    private final Object stateLock = new Object();
    private volatile Throwable failure;
    private volatile String stage = "init";
    private NoiseXX noise;
    private NoiseXX.CipherState sendCs;
    private NoiseXX.CipherState recvCs;
    private boolean handshakeEstablished = false;
    private long nextStreamId = 1L;
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();
    private final Map<Long, Assembly> assemblies = new HashMap<>();

    private static final class Pending {
        final CountDownLatch done = new CountDownLatch(1);
        volatile HttpResult result;
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        volatile boolean gotResponse;
        volatile int status;
        volatile boolean responseEnded;
    }

    private static final class Assembly {
        int total;
        int totalBytes;
        final Map<Integer, byte[]> chunks = new HashMap<>();
    }

    public NativeNoiseClient(String edgeBaseUrl, String vmId, String jwt, String notaryToken, String userAgent) {
        this.edgeBaseUrl = (edgeBaseUrl == null || edgeBaseUrl.trim().isEmpty())
                ? "https://hatch.metaaivm.com/" : edgeBaseUrl.trim();
        this.vmId = vmId == null ? "" : vmId.trim();
        this.jwt = jwt == null ? "" : jwt.trim();
        this.notaryToken = notaryToken == null ? "" : notaryToken.trim();
        this.userAgent = (userAgent == null || userAgent.trim().isEmpty())
                ? JarvisFsClient.DEFAULT_USER_AGENT : userAgent.trim();
        this.timeoutMs = 60_000;
    }

    private String buildWsUrl() throws Exception {
        String base = edgeBaseUrl;
        if (base.startsWith("https://")) base = "wss://" + base.substring(8);
        else if (base.startsWith("http://")) base = "ws://" + base.substring(7);
        else if (base.startsWith("wss://")) { /* ok */ }
        else base = "wss://" + base;
        URI u = URI.create(base);
        String host = u.getHost();
        if (host == null || host.isEmpty()) throw new IOException("edge host missing");
        int port = u.getPort();
        String authority = host + (port > 0 ? ":" + port : "");
        StringBuilder sb = new StringBuilder("wss://").append(authority).append("/v1/noise");
        sb.append("?vm_id=").append(enc(vmId));
        sb.append("&auth_token=").append(enc(jwt));
        if (!notaryToken.isEmpty()) sb.append("&notary_token=").append(enc(notaryToken));
        sb.append("&app_id=").append(enc(APP_ID));
        sb.append("&app_version=2");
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

    private void fail(Throwable t) {
        if (failure == null) failure = t;
        opened.countDown();
        handshakeDone.countDown();
        for (Pending p : pending.values()) {
            if (p.result == null) {
                HttpResult r = new HttpResult();
                r.error = "Noise 通道失败 [" + stage + "] "
                        + (t == null ? "unknown" : (t.getClass().getName() + ": " + (t.getMessage() == null ? "(no message)" : t.getMessage())));
                p.result = r;
            }
            p.done.countDown();
        }
    }

    public void connect() throws Exception {
        String url = buildWsUrl();
        http = new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.SECONDS)
                .writeTimeout(0, TimeUnit.SECONDS)
                .pingInterval(25, TimeUnit.SECONDS)
                .build();
        Request request = new Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Origin", "https://muse.ai")
                .header("Referer", "https://muse.ai/")
                .header("x-app-id", APP_ID)
                .build();
        ws = http.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket webSocket, Response response) {
                opened.countDown();
            }

            @Override public void onMessage(WebSocket webSocket, ByteString bytes) {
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
                fail(new IOException("Noise WebSocket 失败 [" + stage + "] "
                        + (t == null ? "unknown" : (t.getClass().getName() + ": " + (t.getMessage() == null ? "(no message)" : t.getMessage())))
                        + (response == null ? "" : " http=" + response.code())));
            }

            @Override public void onClosed(WebSocket webSocket, int code, String reason) {
                fail(new IOException("Noise WebSocket 已关闭 code=" + code + " reason=" + reason));
            }
        });
        stage = "wait-open";
        if (!opened.await(20, TimeUnit.SECONDS)) throw new IOException("Noise WebSocket 连接超时 [wait-open]");
        if (failure != null) throw asException(failure);
        stage = "send-msg1";
        noise = new NoiseXX();
        noise.initialize();
        byte[] nonce = NoiseXX.randomBytes(32);
        byte[] payload = new byte[34];
        payload[0] = 0x0a;
        payload[1] = 0x20;
        System.arraycopy(nonce, 0, payload, 2, 32);
        byte[] message1 = noise.writeMessage1(payload);
        boolean sent = ws.send(ByteString.of(message1));
        if (!sent) throw new IOException("Noise message1 发送失败 [send-msg1]");
        stage = "wait-msg2";
        if (!handshakeDone.await(20, TimeUnit.SECONDS)) throw new IOException("Noise 握手超时 [wait-msg2]");
        if (failure != null) throw asException(failure);
        synchronized (stateLock) {
            if (!handshakeEstablished) throw new IOException("Noise 握手未完成");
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
                handshakeDone.countDown();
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
        if (sf.response != null) {
            Proto.ApplicationResponseData ar = Proto.readApplicationResponse(sf.response);
            p.gotResponse = true;
            p.status = ar.status;
            if (ar.body.length > 0) p.body.write(ar.body);
            if (ar.endBody) {
                HttpResult r = new HttpResult();
                r.status = ar.status;
                r.body = p.body.toByteArray();
                p.result = r;
                p.done.countDown();
            }
        } else if (sf.bodyChunk != null) {
            Proto.BodyChunkData bc = Proto.readBodyChunk(sf.bodyChunk);
            if (bc.data.length > 0) p.body.write(bc.data);
            if (bc.endBody) {
                HttpResult r = new HttpResult();
                r.status = p.status;
                r.body = p.body.toByteArray();
                p.result = r;
                p.done.countDown();
            }
        } else if (sf.reset != null) {
            HttpResult r = new HttpResult();
            r.error = "Noise stream reset";
            p.result = r;
            p.done.countDown();
        }
    }

    private void sendServiceFrame(long streamId, byte[] serviceFrameBytes) throws Exception {
        byte[] serviceReq = Proto.writeServiceRequest(SERVICE_DAEMON, serviceFrameBytes);
        int total = Math.max(1, (serviceReq.length + CHUNK_BYTES - 1) / CHUNK_BYTES);
        long chunkId = NoiseXX.randomBytes(8).hashCode() & 0x7fffffffL;
        // use a proper random 63-bit id
        byte[] rnd = NoiseXX.randomBytes(8);
        chunkId = 0;
        for (int i = 0; i < 8; i++) chunkId = (chunkId << 8) | (rnd[i] & 0xffL);
        chunkId &= 0x7fffffffffffffffL;
        for (int i = 0; i < total; i++) {
            int from = i * CHUNK_BYTES;
            int to = Math.min(serviceReq.length, from + CHUNK_BYTES);
            byte[] payload = Arrays.copyOfRange(serviceReq, from, to);
            byte[] frame = Proto.writeNoiseFrame(chunkId, i, total, payload);
            byte[] ct;
            synchronized (stateLock) {
                ct = sendCs.encryptWithAd(new byte[0], frame);
            }
            if (!ws.send(ByteString.of(ct))) throw new IOException("Noise 帧发送失败");
        }
    }

    private Pending registerPending(long streamId) {
        Pending p = new Pending();
        pending.put(streamId, p);
        return p;
    }

    private long startRequest(String verb, String path, List<String[]> headers, byte[] body, boolean endBody, Pending p) throws Exception {
        long streamId;
        synchronized (stateLock) { streamId = nextStreamId++; }
        pending.put(streamId, p);
        byte[] appReq = Proto.writeApplicationRequest(verb, path, headers, body == null ? new byte[0] : body, endBody);
        byte[] sf = Proto.writeServiceFrameRequest(streamId, appReq);
        sendServiceFrame(streamId, sf);
        return streamId;
    }

    private HttpResult await(Pending p, long streamId) {
        try {
            if (!p.done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                HttpResult r = new HttpResult();
                r.error = "Noise 请求超时";
                return r;
            }
            return p.result == null ? new HttpResult() : p.result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            HttpResult r = new HttpResult();
            r.error = "Noise 请求被中断";
            return r;
        } finally {
            pending.remove(streamId);
        }
    }

    /** 发送普通 JSON 请求（GET/POST）。 */
    public HttpResult request(String verb, String path, String contentType, byte[] body) throws Exception {
        connect();
        stage = "request";
        try {
            List<String[]> headers = new ArrayList<>();
            headers.add(new String[]{"x-app-id", APP_ID});
            headers.add(new String[]{"x-request-id", UUID.randomUUID().toString()});
            if (contentType != null && !contentType.isEmpty()) headers.add(new String[]{"Content-Type", contentType});
            headers.add(new String[]{"Accept", "application/json, */*"});
            Pending p = new Pending();
            long streamId = startRequest(verb, path, headers, body, true, p);
            return await(p, streamId);
        } finally {
            close();
        }
    }

    /** 流式 multipart 上传，避免把整个文件放进内存。 */
    public HttpResult uploadMultipart(String path, String targetPath, File file, boolean overwrite, boolean optimisticForSend) throws Exception {
        if (file == null || !file.exists() || !file.isFile()) {
            HttpResult r = new HttpResult();
            r.error = "文件不存在";
            return r;
        }
        connect();
        stage = "upload";
        try {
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
            String safeName = file.getName().replaceAll("[\"\\r\\n]", "_");
            sb.append("--").append(boundary).append("\r\n")
                    .append("Content-Disposition: form-data; name=\"file\"; filename=\"").append(safeName).append("\"\r\n")
                    .append("Content-Type: application/octet-stream\r\n\r\n");
            byte[] prefix = sb.toString().getBytes(StandardCharsets.UTF_8);
            byte[] suffix = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);

            List<String[]> headers = new ArrayList<>();
            headers.add(new String[]{"x-app-id", APP_ID});
            headers.add(new String[]{"x-request-id", UUID.randomUUID().toString()});
            headers.add(new String[]{"Content-Type", "multipart/form-data; boundary=" + boundary});
            headers.add(new String[]{"Accept", "application/json, */*"});

            Pending p = new Pending();
            long streamId;
            synchronized (stateLock) { streamId = nextStreamId++; }
            pending.put(streamId, p);
            // 首帧：请求头，body 留空，end_body=false，后续走 body_chunk
            byte[] appReq = Proto.writeApplicationRequest("POST", path, headers, new byte[0], false);
            sendServiceFrame(streamId, Proto.writeServiceFrameRequest(streamId, appReq));

            // 发送正文块
            ByteArrayOutputStream pendingBuf = new ByteArrayOutputStream(BODY_CHUNK_BYTES + prefix.length);
            pendingBuf.write(prefix);
            try (InputStream in = new FileInputStream(file)) {
                byte[] buf = new byte[BODY_CHUNK_BYTES];
                int n;
                while ((n = in.read(buf)) != -1) {
                    pendingBuf.write(buf, 0, n);
                    if (pendingBuf.size() >= BODY_CHUNK_BYTES) {
                        sendBodyChunk(streamId, pendingBuf.toByteArray(), false);
                        pendingBuf.reset();
                    }
                }
            }
            pendingBuf.write(suffix);
            // 如果还有数据，最后一并发送并 end_body=true；如果正文为空则前面没发过，也在这里发。
            if (pendingBuf.size() > 0) {
                sendBodyChunk(streamId, pendingBuf.toByteArray(), true);
            } else {
                sendBodyChunk(streamId, new byte[0], true);
            }
            return await(p, streamId);
        } finally {
            close();
        }
    }

    private void sendBodyChunk(long streamId, byte[] data, boolean endBody) throws Exception {
        byte[] bc = Proto.writeBodyChunk(data, endBody);
        byte[] sf = Proto.writeServiceFrameBodyChunk(streamId, bc);
        sendServiceFrame(streamId, sf);
    }

    public void close() {
        try {
            if (ws != null) ws.close(1000, "done");
        } catch (Exception ignored) {
        }
        if (http != null) {
            try { http.connectionPool().evictAll(); } catch (Exception ignored) {}
            try { http.dispatcher().executorService().shutdown(); } catch (Exception ignored) {}
        }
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
            byte[] body = new byte[0];
            boolean endBody;
        }

        static final class BodyChunkData {
            byte[] data = new byte[0];
            boolean endBody;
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
            int nextTag() {
                long tag = readVarint();
                return (int) (tag >>> 3);
            }
            int nextWire() {
                // caller should use peek; not used
                return 0;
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

        static ApplicationResponseData readApplicationResponse(byte[] data) {
            ApplicationResponseData a = new ApplicationResponseData();
            Reader r = new Reader(data);
            while (!r.eof()) {
                long tag = r.readVarint();
                int field = (int) (tag >>> 3);
                int wire = (int) (tag & 7);
                if (field == 1 && wire == WIRE_VARINT) a.status = (int) r.readVarint();
                else if (field == 2 && wire == WIRE_BYTES) r.skip(wire);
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
