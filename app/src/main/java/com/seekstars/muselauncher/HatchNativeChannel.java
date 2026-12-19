package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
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

/**
 * 原生第二通道：直连 wss /v1/noise（Noise_XX_25519_AESGCM_SHA256），
 * 严格遵循账号代理（Fail-Closed）；在 Noise 隧道内优先尝试 /fs/upload 流式 multipart，
 * 若服务端不支持 multipart 路由则在同一原生 Noise 隧道内自动回退至网页同款 /fs/write（512KiB 分块 + stat + rename）。
 *
 * 性能优化：按 (edgeHost, vmId, proxy, tokenHash) 维度维护短连接池（空闲 90s 自动清理，最多保留 4 条），
 * 连续目录浏览、下载与多文件上传直接复用已握手的 Noise 隧道，免去重复 TLS + WebSocket + Noise XX 三次握手开销。
 */
public final class HatchNativeChannel {

    private static final Set<String> MULTIPART_UNSUPPORTED =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    static final long POOL_IDLE_TTL_MS = 90_000L;
    private static final int POOL_MAX_ENTRIES = 4;

    private static final class PooledConn {
        final Object lock = new Object();
        final NativeNoiseClient client;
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
    private final String edgeHost;

    public HatchNativeChannel(String edgeBaseUrl, String vmHost, String jwt, String cookie, String userAgent) {
        this(edgeBaseUrl, vmHost, jwt, cookie, userAgent, "", "", "");
    }

    public HatchNativeChannel(String edgeBaseUrl, String vmHost, String jwt, String cookie, String userAgent,
                              String vmId, String notaryToken) {
        this(edgeBaseUrl, vmHost, jwt, cookie, userAgent, vmId, notaryToken, "");
    }

    public HatchNativeChannel(String edgeBaseUrl, String vmHost, String jwt, String cookie, String userAgent,
                              String vmId, String notaryToken, String rawProxy) {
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

    /** 释放所有空闲或过期的池化 Noise 连接（如切后台或释放内存时调用）。 */
    public static void evictIdleConnections(boolean forceAll) {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, PooledConn>> it = CONN_POOL.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, PooledConn> e = it.next();
            PooledConn pc = e.getValue();
            if (forceAll || !pc.client.isConnected() || (now - pc.lastUsedAt) >= POOL_IDLE_TTL_MS) {
                if (CONN_POOL.remove(e.getKey(), pc)) {
                    synchronized (pc.lock) {
                        pc.client.close();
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

    private PooledConn acquirePooled() {
        evictIdleConnections(false);
        String key = computePoolKey(edgeHost, vmId, rawProxy, jwt, notaryToken);
        PooledConn existing = CONN_POOL.get(key);
        if (existing != null) {
            if (existing.client.isConnected() && (System.currentTimeMillis() - existing.lastUsedAt) < POOL_IDLE_TTL_MS) {
                return existing;
            }
            if (CONN_POOL.remove(key, existing)) {
                synchronized (existing.lock) {
                    existing.client.close();
                }
            }
        }
        // 控制最大连接数：淘汰最久未使用的连接
        if (CONN_POOL.size() >= POOL_MAX_ENTRIES) {
            String oldestKey = null;
            long oldestTs = Long.MAX_VALUE;
            for (Map.Entry<String, PooledConn> e : CONN_POOL.entrySet()) {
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
                        removed.client.close();
                    }
                }
            }
        }
        PooledConn fresh = new PooledConn(new NativeNoiseClient(
                edgeBaseHost(), vmId, jwt, notaryToken, userAgent, rawProxy));
        PooledConn prev = CONN_POOL.putIfAbsent(key, fresh);
        return prev != null ? prev : fresh;
    }

    private void dropPooled(PooledConn pc) {
        String key = computePoolKey(edgeHost, vmId, rawProxy, jwt, notaryToken);
        CONN_POOL.remove(key, pc);
        pc.client.close();
    }

    /** 原生 Noise 通道：POST /fs/list（HTTP-over-Noise，复用池化连接，旧连接失效自动重连重试 1 次）。 */
    public JarvisFsClient.ListResult listDirectory(String path, List<String> extensions) {
        String normalizedPath = (path == null || path.trim().isEmpty())
                ? JarvisFsClient.UPLOAD_PATH_PREFIX : path.trim();
        PooledConn pc = acquirePooled();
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
                // 复用空闲旧连接偶发服务端半关闭：重连一次兜底
                if (reused && !resp.ok() && (resp.error != null || !nc.isConnected())) {
                    nc.connect();
                    resp = nc.requestOnOpen("POST", apiPath("fs/list"), "application/json", bodyBytes);
                }
                pc.lastUsedAt = System.currentTimeMillis();
                if (!nc.isConnected()) dropPooled(pc);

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
                dropPooled(pc);
                return new JarvisFsClient.ListResult(false, normalizedPath, new ArrayList<>(),
                        "原生 Noise /fs/list 失败 [proxy=" + nc.proxyMode() + "]: " + e.getMessage());
            }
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
     * 原生 Noise 通道上传（复用池化连接）：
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
        synchronized (pc.lock) {
            NativeNoiseClient nc = pc.client;
            try {
                if (!nc.isConnected()) nc.connect();
                boolean tryMultipart = !MULTIPART_UNSUPPORTED.contains(vmKey) && file.length() > 0;
                NativeNoiseClient.HttpResult resp = null;
                if (tryMultipart) {
                    resp = nc.uploadMultipartOnOpen(apiPath("fs/upload"), targetPath, file,
                            overwrite, optimisticForSend, progressCallback);
                    if (resp.ok()) {
                        pc.lastUsedAt = System.currentTimeMillis();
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
                        if (!nc.isConnected()) dropPooled(pc);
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
                    // 若 /fs/upload 触发了连接关闭，重新建立 Noise 隧道再走 /fs/write
                    if (!nc.isConnected()) {
                        nc.connect();
                    }
                }

                NativeNoiseClient.HttpResult writeResp = nc.uploadViaFsWriteOnOpen(
                        targetPath, file, overwrite, progressCallback);
                pc.lastUsedAt = System.currentTimeMillis();
                if (!nc.isConnected()) dropPooled(pc);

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
                dropPooled(pc);
                return new JarvisFsClient.WriteResult(false, null, 0,
                        "原生 Noise 上传失败 [proxy=" + nc.proxyMode() + "]: " + e.getMessage(), "transport", 0);
            }
        }
    }

    private String edgeBaseHost() {
        // Noise 网关始终是 host 根路径 /v1/noise；base 里的密钥路径只给直连 HTTP 用。
        return edgeHost.startsWith("http") ? edgeHost : ("https://" + edgeHost + "/");
    }

    private String apiPath(String api) {
        // 网页 Noise RPC 的 ApplicationRequest.path 就是 /fs/list、/fs/upload、/fs/write。
        return "/" + api;
    }

    private static String snippet(String text) {
        if (text == null) return "";
        String s = text.replaceAll("\\s+", " ");
        return s.length() > 120 ? s.substring(0, 120) : s;
    }
}
