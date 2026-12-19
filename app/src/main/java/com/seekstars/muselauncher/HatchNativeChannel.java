package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 原生第二通道：直连 wss /v1/noise（Noise_XX_25519_AESGCM_SHA256），
 * 严格遵循账号代理（Fail-Closed）；支持 /fs/list、/fs/upload（带 /fs/write 512KiB 分块自动回退）、
 * /fs/raw 下载、/fs/rename 与 /fs/delete。
 *
 * 性能优化与并发安全：
 * - 按 (edgeHost, vmId, proxy, tokenHash) 维护短连接池（空闲 90s 自动清理，最多保留 4 条）；
 * - 通过 {@code inUse} 引用计数保护正在握手或大文件上传中的连接，绝不被并发清理误杀；
 * - {@link #evictIdleConnectionsAsync(boolean)} 始终在后台线程池执行，永不在 UI 主线程等待连接锁引发 ANR。
 */
public final class HatchNativeChannel {

    private static final Set<String> MULTIPART_UNSUPPORTED =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    static final long POOL_IDLE_TTL_MS = 90_000L;
    private static final int POOL_MAX_ENTRIES = 4;
    private static final ExecutorService EVICT_EXEC = new ThreadPoolExecutor(
            0, 1, 15L, TimeUnit.SECONDS, new LinkedBlockingQueue<>());

    static final class PooledConn {
        final Object lock = new Object();
        final NativeNoiseClient client;
        final AtomicInteger inUse = new AtomicInteger(0);
        volatile long lastUsedAt;

        PooledConn(NativeNoiseClient client) {
            this.client = client;
            this.lastUsedAt = System.currentTimeMillis();
        }
    }

    private static final ConcurrentHashMap<String, PooledConn> CONN_POOL = new ConcurrentHashMap<>();

    private final String vmHost;
    private final String vmId;
    private final String notaryToken;
    private final String jwt;
    private final String cookie;
    private final String userAgent;
    private final String rawProxy;
    private final String acceptLanguage;
    private final String edgeHost;

    public HatchNativeChannel(String edgeBaseUrl, String vmHost, String jwt, String cookie, String userAgent) {
        this(edgeBaseUrl, vmHost, jwt, cookie, userAgent, "", "", "", "");
    }

    public HatchNativeChannel(String edgeBaseUrl, String vmHost, String jwt, String cookie, String userAgent,
                              String vmId, String notaryToken) {
        this(edgeBaseUrl, vmHost, jwt, cookie, userAgent, vmId, notaryToken, "", "");
    }

    public HatchNativeChannel(String edgeBaseUrl, String vmHost, String jwt, String cookie, String userAgent,
                              String vmId, String notaryToken, String rawProxy) {
        this(edgeBaseUrl, vmHost, jwt, cookie, userAgent, vmId, notaryToken, rawProxy, "");
    }

    public HatchNativeChannel(String edgeBaseUrl, String vmHost, String jwt, String cookie, String userAgent,
                              String vmId, String notaryToken, String rawProxy, String acceptLanguage) {
        String base = (edgeBaseUrl == null || edgeBaseUrl.trim().isEmpty())
                ? "https://hatch.metaaivm.com/" : edgeBaseUrl.trim();
        this.vmHost = vmHost == null ? "" : vmHost.trim().toLowerCase(Locale.ROOT);
        String vid = vmId == null ? "" : vmId.trim();
        if (vid.isEmpty() && !this.vmHost.isEmpty()) {
            int dot = this.vmHost.indexOf('.');
            if (dot > 0) vid = this.vmHost.substring(0, dot);
        }
        this.vmId = vid;
        this.notaryToken = notaryToken == null ? "" : notaryToken.trim();
        this.jwt = jwt == null ? "" : jwt.trim();
        this.cookie = cookie == null ? "" : cookie.trim();
        this.userAgent = (userAgent == null || userAgent.trim().isEmpty())
                ? JarvisFsClient.DEFAULT_USER_AGENT : userAgent.trim();
        this.rawProxy = rawProxy == null ? "" : rawProxy.trim();
        this.acceptLanguage = acceptLanguage == null ? "" : acceptLanguage.trim();
        String eh = "hatch.metaaivm.com";
        try {
            URI u = URI.create(base.startsWith("wss://") ? "https://" + base.substring(6) : base);
            if (u.getHost() != null && !u.getHost().isEmpty()) eh = u.getHost().toLowerCase(Locale.ROOT);
        } catch (Exception ignored) {
        }
        this.edgeHost = eh;
    }

    public boolean isConfigured() {
        return !vmId.isEmpty() && !jwt.isEmpty();
    }

    public String vmHost() {
        return vmHost;
    }

    public String edgeHost() {
        return edgeHost;
    }

    /** 异步释放空闲或全部池化连接（主线程安全，绝不阻塞 UI）。 */
    public static void evictIdleConnectionsAsync(boolean forceAll) {
        try {
            EVICT_EXEC.execute(() -> evictIdleConnections(forceAll));
        } catch (Throwable ignored) {
        }
    }

    /** 同步清理池化连接（请在后台线程调用；非 forceAll 时严格跳过正在使用中的连接）。 */
    public static void evictIdleConnections(boolean forceAll) {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, PooledConn>> it = CONN_POOL.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, PooledConn> e = it.next();
            PooledConn pc = e.getValue();
            if (!forceAll && pc.inUse.get() > 0) {
                continue;
            }
            if (forceAll || !pc.client.isConnected() || (now - pc.lastUsedAt) >= POOL_IDLE_TTL_MS) {
                if (CONN_POOL.remove(e.getKey(), pc)) {
                    // forceAll 时直接调用 client.close() 中断底层 WebSocket 唤醒持锁线程，不死等 pc.lock
                    if (forceAll) {
                        pc.client.close();
                    } else {
                        synchronized (pc.lock) {
                            if (pc.inUse.get() == 0) {
                                pc.client.close();
                            }
                        }
                    }
                }
            }
        }
    }

    static String computePoolKey(String edgeHost, String vmId, String rawProxy, String jwt, String notaryToken) {
        String material = (rawProxy == null ? "" : rawProxy) + "|"
                + (jwt == null ? "" : jwt) + "|"
                + (notaryToken == null ? "" : notaryToken);
        return (edgeHost == null ? "" : edgeHost) + "|" + (vmId == null ? "" : vmId) + "|" + shortSha256(material);
    }

    private static String shortSha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8 && i < d.length; i++) {
                sb.append(String.format(Locale.US, "%02x", d[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /** 借出池化连接（返回时已对 inUse +1，调用方必须在 finally 中 releasePooled）。 */
    private PooledConn acquirePooled() {
        evictIdleConnections(false);
        String key = computePoolKey(edgeHost, vmId, rawProxy, jwt, notaryToken);
        while (true) {
            PooledConn existing = CONN_POOL.get(key);
            if (existing != null) {
                existing.inUse.incrementAndGet();
                if (CONN_POOL.get(key) == existing
                        && (existing.client.isConnected() || existing.inUse.get() > 1)
                        && (System.currentTimeMillis() - existing.lastUsedAt) < POOL_IDLE_TTL_MS) {
                    existing.lastUsedAt = System.currentTimeMillis();
                    return existing;
                }
                int rem = existing.inUse.decrementAndGet();
                if (rem == 0 && CONN_POOL.remove(key, existing)) {
                    synchronized (existing.lock) {
                        if (existing.inUse.get() == 0) existing.client.close();
                    }
                }
            }
            // 控制最大连接数：优先淘汰空闲且最久未使用的连接
            if (CONN_POOL.size() >= POOL_MAX_ENTRIES) {
                String oldestKey = null;
                long oldestTs = Long.MAX_VALUE;
                for (Map.Entry<String, PooledConn> e : CONN_POOL.entrySet()) {
                    if (e.getValue().inUse.get() > 0) continue;
                    long ts = e.getValue().lastUsedAt;
                    if (ts < oldestTs) {
                        oldestTs = ts;
                        oldestKey = e.getKey();
                    }
                }
                if (oldestKey != null) {
                    PooledConn removed = CONN_POOL.remove(oldestKey);
                    if (removed != null) {
                        synchronized (removed.lock) {
                            if (removed.inUse.get() == 0) removed.client.close();
                        }
                    }
                }
            }
            PooledConn fresh = new PooledConn(new NativeNoiseClient(
                    edgeBaseHost(), vmId, jwt, notaryToken, userAgent, rawProxy, acceptLanguage));
            fresh.inUse.incrementAndGet(); // 放入池前先占位，防止被并发 evictIdleConnections 立即关闭
            PooledConn prev = CONN_POOL.putIfAbsent(key, fresh);
            if (prev == null) {
                return fresh;
            }
            fresh.inUse.decrementAndGet();
            // 并发线程抢先放入了连接，循环复用 prev
        }
    }

    private void releasePooled(PooledConn pc, boolean drop) {
        if (pc == null) return;
        pc.lastUsedAt = System.currentTimeMillis();
        int rem = pc.inUse.decrementAndGet();
        if (drop || !pc.client.isConnected()) {
            String key = computePoolKey(edgeHost, vmId, rawProxy, jwt, notaryToken);
            CONN_POOL.remove(key, pc);
            if (rem <= 0) {
                pc.client.close();
            }
        }
    }

    /** 原生 Noise 通道：POST /fs/list（HTTP-over-Noise，复用池化连接，旧连接失效自动重连重试 1 次）。 */
    public JarvisFsClient.ListResult listDirectory(String path, List<String> extensions) {
        String normalizedPath = (path == null || path.trim().isEmpty())
                ? JarvisFsClient.UPLOAD_PATH_PREFIX : path.trim();
        PooledConn pc = acquirePooled();
        boolean drop = false;
        try {
            synchronized (pc.lock) {
                NativeNoiseClient nc = pc.client;
                try {
                    JSONObject payload = new JSONObject();
                    payload.put("path", normalizedPath);
                    if (extensions != null && !extensions.isEmpty()) {
                        JSONArray exts = new JSONArray();
                        for (String ext : extensions) {
                            if (ext != null && !ext.trim().isEmpty()) exts.put(ext.trim());
                        }
                        if (exts.length() > 0) payload.put("extensions", exts);
                    }
                    byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                    boolean reused = nc.isConnected();
                    if (!reused) nc.connect();
                    NativeNoiseClient.HttpResult resp = nc.requestOnOpen("POST", apiPath("fs/list"),
                            "application/json", bodyBytes);
                    if (reused && !resp.ok() && (resp.error != null || !nc.isConnected())) {
                        nc.connect();
                        resp = nc.requestOnOpen("POST", apiPath("fs/list"), "application/json", bodyBytes);
                    }
                    if (!resp.ok()) {
                        return new JarvisFsClient.ListResult(false, normalizedPath, new ArrayList<>(),
                                "原生 Noise /fs/list " + (resp.error != null ? resp.error : ("HTTP " + resp.status))
                                        + " vm_id=" + vmId + " notary=" + (notaryToken.isEmpty() ? "no" : "yes")
                                        + " auth=" + (jwt.isEmpty() ? "no" : "yes")
                                        + " proxy=" + nc.proxyMode()
                                        + " " + snippet(resp.text()));
                    }
                    return parseListBody(resp.text(), normalizedPath);
                } catch (Exception e) {
                    drop = true;
                    return new JarvisFsClient.ListResult(false, normalizedPath, new ArrayList<>(),
                            "原生 Noise /fs/list 失败 [proxy=" + nc.proxyMode() + "]: " + e.getMessage());
                }
            }
        } finally {
            releasePooled(pc, drop);
        }
    }

    /** 原生 Noise 通道：GET /fs/raw/{path} 下载文件到 OutputStream。 */
    public boolean downloadToStream(String remotePath, OutputStream out,
                                    JarvisFsClient.ProgressCallback progressCallback) throws IOException {
        PooledConn pc = acquirePooled();
        boolean drop = false;
        try {
            synchronized (pc.lock) {
                NativeNoiseClient nc = pc.client;
                try {
                    boolean reused = nc.isConnected();
                    if (!reused) nc.connect();
                    String path = apiPath("fs/raw/" + JarvisFsClient.quotePath(remotePath));
                    NativeNoiseClient.HttpResult resp = nc.requestOnOpen("GET", path, null, new byte[0]);
                    if (reused && !resp.ok() && (resp.error != null || !nc.isConnected())) {
                        nc.connect();
                        resp = nc.requestOnOpen("GET", path, null, new byte[0]);
                    }
                    if (!resp.ok()) return false;
                    byte[] data = resp.body == null ? new byte[0] : resp.body;
                    int total = data.length;
                    int off = 0;
                    while (off < total) {
                        int n = Math.min(JarvisFsClient.COPY_BUFFER, total - off);
                        out.write(data, off, n);
                        off += n;
                        if (progressCallback != null) {
                            progressCallback.onProgress(off, total);
                        }
                    }
                    out.flush();
                    if (total == 0 && progressCallback != null) {
                        progressCallback.onProgress(0, 0);
                    }
                    return true;
                } catch (Exception e) {
                    drop = true;
                    throw (e instanceof IOException) ? (IOException) e : new IOException(e.getMessage(), e);
                }
            }
        } finally {
            releasePooled(pc, drop);
        }
    }

    /** 原生 Noise 通道：POST /fs/rename。 */
    public JarvisFsClient.WriteResult rename(String source, String destination, boolean createParent) {
        PooledConn pc = acquirePooled();
        boolean drop = false;
        try {
            synchronized (pc.lock) {
                NativeNoiseClient nc = pc.client;
                try {
                    JSONObject payload = new JSONObject();
                    payload.put("source", source);
                    payload.put("destination", destination);
                    payload.put("create_parent", createParent);
                    byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                    boolean reused = nc.isConnected();
                    if (!reused) nc.connect();
                    NativeNoiseClient.HttpResult resp = nc.requestOnOpen("POST", apiPath("fs/rename"), "application/json", bytes);
                    if (reused && !resp.ok() && (resp.error != null || !nc.isConnected())) {
                        nc.connect();
                        resp = nc.requestOnOpen("POST", apiPath("fs/rename"), "application/json", bytes);
                    }
                    if (resp.ok()) {
                        return new JarvisFsClient.WriteResult(true, destination, 0, null, null, resp.status);
                    }
                    return new JarvisFsClient.WriteResult(false, null, 0,
                            "原生 Noise /fs/rename 失败: " + (resp.error != null ? resp.error : ("HTTP " + resp.status)),
                            "http_status", resp.status);
                } catch (Exception e) {
                    drop = true;
                    return new JarvisFsClient.WriteResult(false, null, 0, e.getMessage(), "transport", 0);
                }
            }
        } finally {
            releasePooled(pc, drop);
        }
    }

    /** 原生 Noise 通道：POST /fs/delete。 */
    public JarvisFsClient.WriteResult deleteFile(String path, boolean recursive) {
        PooledConn pc = acquirePooled();
        boolean drop = false;
        try {
            synchronized (pc.lock) {
                NativeNoiseClient nc = pc.client;
                try {
                    JSONObject payload = new JSONObject();
                    payload.put("path", path);
                    payload.put("recursive", recursive);
                    byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
                    boolean reused = nc.isConnected();
                    if (!reused) nc.connect();
                    NativeNoiseClient.HttpResult resp = nc.requestOnOpen("POST", apiPath("fs/delete"), "application/json", bytes);
                    if (reused && !resp.ok() && (resp.error != null || !nc.isConnected())) {
                        nc.connect();
                        resp = nc.requestOnOpen("POST", apiPath("fs/delete"), "application/json", bytes);
                    }
                    if (resp.ok()) {
                        return new JarvisFsClient.WriteResult(true, path, 0, null, null, resp.status);
                    }
                    return new JarvisFsClient.WriteResult(false, null, 0,
                            "原生 Noise /fs/delete 失败: " + (resp.error != null ? resp.error : ("HTTP " + resp.status)),
                            "http_status", resp.status);
                } catch (Exception e) {
                    drop = true;
                    return new JarvisFsClient.WriteResult(false, null, 0, e.getMessage(), "transport", 0);
                }
            }
        } finally {
            releasePooled(pc, drop);
        }
    }

    private JarvisFsClient.ListResult parseListBody(String text, String normalizedPath) {
        try {
            JSONObject body = new JSONObject(text);
            if (!body.isNull("error")) {
                return new JarvisFsClient.ListResult(false, normalizedPath, new ArrayList<>(), "fs/list error");
            }
            JSONArray arr = body.optJSONArray("entries");
            List<JarvisFsClient.FsEntry> list = new ArrayList<>();
            if (arr != null) {
                String basePrefix = normalizedPath.endsWith("/") ? normalizedPath : normalizedPath + "/";
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String name = o.optString("name", "");
                    String entryPath = o.optString("path", "");
                    if (entryPath.isEmpty() && !name.isEmpty()) entryPath = basePrefix + name;
                    if (name.isEmpty() && !entryPath.isEmpty()) {
                        int slash = entryPath.lastIndexOf('/');
                        name = slash >= 0 ? entryPath.substring(slash + 1) : entryPath;
                    }
                    boolean isDir = o.optBoolean("is_dir", false)
                            || "dir".equalsIgnoreCase(o.optString("type"))
                            || "directory".equalsIgnoreCase(o.optString("type"));
                    long size = o.optLong("size", o.optLong("bytes", 0L));
                    list.add(new JarvisFsClient.FsEntry(name, entryPath, isDir, size, o.toString()));
                }
            }
            return new JarvisFsClient.ListResult(true, normalizedPath, list, null);
        } catch (Exception e) {
            return new JarvisFsClient.ListResult(false, normalizedPath, new ArrayList<>(),
                    "原生 Noise list 解析失败: " + e.getMessage());
        }
    }

    /**
     * 原生 Noise 通道上传（复用池化连接，上传期间受 inUse 保护且定期刷新心跳时间）：
     * 1. 若当前 VM 未标记为不支持 multipart，优先走 /fs/upload 流式 multipart；
     * 2. 若 /fs/upload 返回 400/404/405/415/501 或 stream reset，自动切到网页同款 /fs/write（512KiB 分块 + stat + rename）。
     */
    public JarvisFsClient.WriteResult uploadFile(File file, String targetPath, boolean overwrite,
                                                boolean optimisticForSend, String requestId,
                                                JarvisFsClient.ProgressCallback progressCallback) {
        if (file == null || !file.exists() || !file.isFile()) {
            return new JarvisFsClient.WriteResult(false, null, 0, "Empty or missing file",
                    "empty_or_missing_file", 0);
        }
        String vmKey = edgeHost + "|" + vmId;
        PooledConn pc = acquirePooled();
        boolean drop = false;
        JarvisFsClient.ProgressCallback wrappedProgress = (sent, total) -> {
            pc.lastUsedAt = System.currentTimeMillis();
            if (progressCallback != null) progressCallback.onProgress(sent, total);
        };
        try {
            synchronized (pc.lock) {
                NativeNoiseClient nc = pc.client;
                try {
                    if (!nc.isConnected()) nc.connect();
                    boolean tryMultipart = !MULTIPART_UNSUPPORTED.contains(vmKey) && file.length() > 0;
                    NativeNoiseClient.HttpResult resp = null;
                    if (tryMultipart) {
                        resp = nc.uploadMultipartOnOpen(apiPath("fs/upload"), targetPath, file,
                                overwrite, optimisticForSend, wrappedProgress);
                        if (resp.ok()) {
                            JarvisFsClient.WriteResult wr = JarvisFsClient.parseUploadResponse(resp.status, resp.text(), targetPath);
                            if (wr.ok) return wr;
                        }
                        boolean routeUnsupported = (resp.status == 404 || resp.status == 405
                                || resp.status == 415 || resp.status == 501);
                        boolean shouldFallbackFsWrite = routeUnsupported || resp.status == 400 || resp.streamReset;
                        if (routeUnsupported && MULTIPART_UNSUPPORTED.size() < 64) {
                            MULTIPART_UNSUPPORTED.add(vmKey);
                        }
                        if (!shouldFallbackFsWrite) {
                            if (resp.error != null) {
                                return new JarvisFsClient.WriteResult(false, null, 0,
                                        "原生 Noise /fs/upload 失败: " + resp.error
                                                + " vm_id=" + vmId + " notary=" + (notaryToken.isEmpty() ? "no" : "yes")
                                                + " auth=" + (jwt.isEmpty() ? "no" : "yes")
                                                + " proxy=" + nc.proxyMode(), "transport", 0);
                            }
                            JarvisFsClient.WriteResult wr = JarvisFsClient.parseUploadResponse(resp.status, resp.text(), targetPath);
                            return new JarvisFsClient.WriteResult(false, null, 0,
                                    wr.message + " body=" + snippet(resp.text()), wr.code, resp.status);
                        }
                        if (!nc.isConnected()) {
                            nc.connect();
                        }
                    }

                    NativeNoiseClient.HttpResult writeResp = nc.uploadViaFsWriteOnOpen(
                            targetPath, file, overwrite, wrappedProgress);
                    if (writeResp.error != null) {
                        return new JarvisFsClient.WriteResult(false, null, 0,
                                "原生 Noise /fs/write 失败: " + writeResp.error
                                        + " vm_id=" + vmId + " notary=" + (notaryToken.isEmpty() ? "no" : "yes")
                                        + " auth=" + (jwt.isEmpty() ? "no" : "yes")
                                        + " proxy=" + nc.proxyMode(), "transport", 0);
                    }
                    if (writeResp.ok()) {
                        return new JarvisFsClient.WriteResult(true, targetPath, file.length(), null, null, writeResp.status);
                    }
                    JarvisFsClient.WriteResult wr = JarvisFsClient.parseUploadResponse(writeResp.status, writeResp.text(), targetPath);
                    return new JarvisFsClient.WriteResult(false, null, 0,
                            "原生 Noise /fs/write HTTP " + writeResp.status + " body=" + snippet(writeResp.text()),
                            wr.code, writeResp.status);
                } catch (Exception e) {
                    drop = true;
                    return new JarvisFsClient.WriteResult(false, null, 0,
                            "原生 Noise 上传失败 [proxy=" + nc.proxyMode() + "]: " + e.getMessage(), "transport", 0);
                }
            }
        } finally {
            releasePooled(pc, drop);
        }
    }

    private String edgeBaseHost() {
        return edgeHost.startsWith("http") ? edgeHost : ("https://" + edgeHost + "/");
    }

    private String apiPath(String api) {
        return "/" + api;
    }

    private static String snippet(String text) {
        if (text == null) return "";
        String s = text.replaceAll("\\s+", " ");
        return s.length() > 120 ? s.substring(0, 120) : s;
    }
}
