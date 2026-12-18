package com.seekstars.muselauncher;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Authenticator;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.PasswordAuthentication;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Jarvis FS 客户端（Java 版，对应 fs_client.py 与《接口文档》）：
 * - 强制走账号代理（Fail-Closed：若配置了代理但桥接不可用则拒绝直连，防真实 IP 泄露）；
 * - 严格仅放行 https://（与 AndroidManifest usesCleartextTraffic="false" 对齐）；
 * - 文件名清洗覆盖主名与扩展名，防路径穿越与 multipart 头注入；
 * - 支持流式下载到任意 OutputStream（适配 Android 10+ MediaStore/SAF）；
 * - 上传协议对齐官方客户端 APK（HatchFileOperations / HatchAttachmentStaging）：
 *   multipart path/create_parent/overwrite/file，fresh path 为 workspace/user/files/<name>_<seq>_<4位base36><ext>，
 *   超时 180s + 每 64KiB 1s；chat.stream 帧信封 id 为当前 thread_id，items 携带 file_ref。
 */
public final class JarvisFsClient {

    public static final String UPLOAD_PATH_PREFIX = "workspace/user/files/";
    public static final int COPY_BUFFER = 64 * 1024;
    public static final long DEFAULT_MAX_ATTACHMENT_BYTES = 100L * 1024L * 1024L;
    public static final int DEFAULT_UPLOAD_ATTEMPTS = 3;
    private static final AtomicLong SEQ = new AtomicLong(0);
    private static final SecureRandom RAND = new SecureRandom();
    private static final ConcurrentHashMap<String, PasswordAuthentication> PROXY_AUTH_TABLE = new ConcurrentHashMap<>();
    private static final AtomicBoolean PROXY_AUTH_INSTALLED = new AtomicBoolean(false);

    public static final String DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36";

    private final String baseUrl;
    private final String jwt;
    private final String rawProxy;
    private final String cookieHeader;
    private final String userAgent;
    private final int defaultTimeoutMs;

    public JarvisFsClient(String baseUrl, String jwt) {
        this(baseUrl, jwt, null, null, null, 600_000);
    }

    public JarvisFsClient(String baseUrl, String jwt, String rawProxy) {
        this(baseUrl, jwt, rawProxy, null, null, 600_000);
    }

    public JarvisFsClient(String baseUrl, String jwt, String rawProxy, String cookieHeader) {
        this(baseUrl, jwt, rawProxy, cookieHeader, null, 600_000);
    }

    public JarvisFsClient(String baseUrl, String jwt, String rawProxy, String cookieHeader, int defaultTimeoutMs) {
        this(baseUrl, jwt, rawProxy, cookieHeader, null, defaultTimeoutMs);
    }

    public JarvisFsClient(String baseUrl, String jwt, String rawProxy, String cookieHeader,
                          String userAgent, int defaultTimeoutMs) {
        if (baseUrl == null || !baseUrl.startsWith("https://")) {
            throw new IllegalArgumentException("baseUrl must start with https:// (cleartext traffic is disabled)");
        }
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
        this.jwt = jwt == null ? "" : jwt.trim();
        this.rawProxy = rawProxy == null ? "" : rawProxy.trim();
        this.cookieHeader = cookieHeader == null ? "" : cookieHeader.trim();
        this.userAgent = (userAgent != null && !userAgent.trim().isEmpty()) ? userAgent.trim() : DEFAULT_USER_AGENT;
        this.defaultTimeoutMs = defaultTimeoutMs;
    }

    private void applyAuthHeaders(HttpURLConnection conn) {
        conn.setRequestProperty("User-Agent", userAgent);
        conn.setRequestProperty("Accept", "application/json, */*");
        String lang = Locale.getDefault().toLanguageTag();
        if (lang == null || lang.isEmpty()) lang = "zh-CN";
        conn.setRequestProperty("Accept-Language", lang);
        conn.setRequestProperty("Origin", "https://muse.ai");
        conn.setRequestProperty("Referer", "https://muse.ai/");
        if (!jwt.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + jwt);
        }
        if (!cookieHeader.isEmpty()) {
            conn.setRequestProperty("Cookie", cookieHeader);
        }
    }

    public static final class WriteResult {
        public final boolean ok;
        public final String path;
        public final long bytesWritten;
        public final String message;
        public final String code;
        public final int httpStatus;

        public WriteResult(boolean ok, String path, long bytesWritten, String message, String code, int httpStatus) {
            this.ok = ok;
            this.path = path;
            this.bytesWritten = bytesWritten;
            this.message = message;
            this.code = code;
            this.httpStatus = httpStatus;
        }
    }

    public static final class FsEntry {
        public final String name;
        public final String path;
        public final boolean isDir;
        public final long size;
        public final String rawJson;

        public FsEntry(String name, String path, boolean isDir, long size, String rawJson) {
            this.name = name;
            this.path = path;
            this.isDir = isDir;
            this.size = size;
            this.rawJson = rawJson;
        }
    }

    public static final class ListResult {
        public final boolean ok;
        public final String path;
        public final List<FsEntry> entries;
        public final String message;

        public ListResult(boolean ok, String path, List<FsEntry> entries, String message) {
            this.ok = ok;
            this.path = path;
            this.entries = entries;
            this.message = message;
        }
    }

    public interface ProgressCallback {
        void onProgress(long transferredBytes, long totalBytes);
    }

    // ---------------- 路径与 URL 工具 ---------------- //

    /**
     * 清洗文件名（主名与扩展名均严格过滤，复用 AttachmentStagingHelper 规则，防止 ../ 路径穿越与 CRLF 头注入）。
     */
    public static String sanitizeFilename(String name) {
        return AttachmentStagingHelper.sanitizeUploadFilename(name);
    }

    public static String makeUploadPath(String fileName, String prefix) {
        String p = (prefix == null || prefix.isEmpty()) ? UPLOAD_PATH_PREFIX : prefix;
        if (!p.endsWith("/")) p += "/";
        String clean = sanitizeFilename(fileName);
        int dot = clean.lastIndexOf('.');
        String base = dot > 0 ? clean.substring(0, dot) : clean;
        String ext = dot > 0 ? clean.substring(dot) : "";
        long seq = SEQ.getAndIncrement();
        // 与官方客户端 HatchAttachmentStaging.makeUploadPath 对齐：24-bit 随机数转 base36 取末 4 位
        String rand = Long.toString(RAND.nextInt(1 << 24), 36);
        String suffix = rand.length() >= 4
                ? rand.substring(rand.length() - 4)
                : ("0000" + rand);
        return String.format(Locale.US, "%s%s_%d_%s%s", p, base, seq, suffix, ext);
    }

    /**
     * 解析 https:// 或 wss:// 的网关 URL 为规范的 https://.../ 基址。
     * 兼容旧版 /gateway/.../ws 与新版 Noise 网关：
     * - wss://<vm>.meta aivm.com/              -> https://<vm>.meta aivm.com/
     * - wss://hatch.metaaivm.com/v1/noise?...&vm_id=<vm> -> https://<vm>.meta aivm.com/
     * 因应用启用了 usesCleartextTraffic="false"，拒绝 http:// 与 ws:// 并校验 host 非空。
     */
    public static String jarvisHttpBaseUrl(String gatewayUrl) {
        if (gatewayUrl == null) return null;
        String s = gatewayUrl.trim();
        if (s.startsWith("https://")) {
            try {
                URI u = URI.create(s);
                if (u.getHost() == null || u.getHost().trim().isEmpty()) return null;
                String path = u.getPath() == null ? "" : u.getPath();
                if (path.contains("/v1/noise")) {
                    NoiseBase nb = deriveNoiseBase(u, path);
                    if (nb != null) return nb.url;
                }
                return s.endsWith("/") ? s : s + "/";
            } catch (Exception e) {
                return null;
            }
        }
        if (!s.startsWith("wss://")) {
            return null;
        }
        String http = "https://" + s.substring(6);
        try {
            URI u = URI.create(http);
            String host = u.getHost();
            if (host == null || host.trim().isEmpty()) return null;
            String path = u.getPath() == null ? "" : u.getPath();
            if (path.contains("/v1/noise")) {
                NoiseBase nb = deriveNoiseBase(u, path);
                if (nb == null) return null;
                return nb.url;
            }
            if (path.contains("/gateway")) {
                path = path.replaceFirst("/gateway", "");
                if (path.endsWith("/ws")) {
                    path = path.substring(0, path.length() - 3);
                }
            } else if (path.endsWith("/ws")) {
                path = path.substring(0, path.length() - 3);
            } else if (!path.isEmpty() && !"/".equals(path)) {
                return null;
            } else {
                path = "/";
            }
            String port = (u.getPort() > 0) ? (":" + u.getPort()) : "";
            String base = u.getScheme() + "://" + host + port + path;
            return base.endsWith("/") ? base : base + "/";
        } catch (Exception e) {
            return null;
        }
    }

    /** Noise 网关入口（hatch.metaaivm.com/v1/noise?vm_id=...）推导出该 VM 的独立 HTTP/FS 主机。 */
    private static final class NoiseBase {
        final String url;
        NoiseBase(String url) { this.url = url; }
    }

    private static NoiseBase deriveNoiseBase(URI u, String path) {
        try {
            String host = u.getHost();
            if (host == null || host.trim().isEmpty()) return null;
            String h = host.toLowerCase(Locale.ROOT);
            String vmId = queryParam(u.getRawQuery(), "vm_id");
            // Noise 入口本身就是可达的共享网关主机（如 hatch.metaaivm.com / vm.muse.ai）；
            // 其 HTTP/FS API 同主机根路径（或前缀），不要改写成公网不可解析的 <vm_id>.metaaivm.com。
            int idx = path.indexOf("/v1/noise");
            String prefix = idx >= 0 ? path.substring(0, idx) : "";
            if (prefix.isEmpty()) prefix = "/";
            if (!prefix.endsWith("/")) prefix += "/";
            String port = (u.getPort() > 0) ? (":" + u.getPort()) : "";
            return new NoiseBase("https://" + h + port + prefix);
        } catch (Exception e) {
            return null;
        }
    }

    private static String queryParam(String rawQuery, String key) {
        if (rawQuery == null || rawQuery.isEmpty()) return null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = pair.substring(0, eq);
            String v = pair.substring(eq + 1);
            try {
                k = URLDecoder.decode(k, "UTF-8");
                v = URLDecoder.decode(v, "UTF-8");
            } catch (Exception ignored) {
            }
            if (key.equals(k)) return v;
        }
        return null;
    }

    /**
     * 判断 baseUrl 是否是可用于原生 /fs/* 调用的 VM 网关地址。
     * muse.ai / meta.ai 的 Web 前端与 API 主机不是 Jarvis 文件网关，向它们 POST /fs/list 只会得到 403，
     * 且历史版本曾把 https://muse.ai/gateway/... 误解析并持久化为 baseUrl，因此这里统一拒绝。
     */
    public static boolean isValidFsBaseUrl(String baseUrl) {
        if (baseUrl == null) return false;
        String s = baseUrl.trim();
        if (!s.startsWith("https://")) return false;
        try {
            URI u = URI.create(s);
            String host = u.getHost();
            if (host == null || host.trim().isEmpty()) return false;
            String h = host.toLowerCase(Locale.ROOT);
            if (h.equals("muse.ai") || h.equals("www.muse.ai") || h.equals("api.muse.ai")
                    || h.equals("meta.ai") || h.equals("www.meta.ai") || h.equals("api.meta.ai")) {
                return false;
            }
            // <uuid>.metaaivm.com 是开发/直连 VM 主机（公网 DNS 为 NXDOMAIN，真机直连会 connection closed），
            // 浏览器与官方客户端实际走共享入口 hatch.metaaivm.com / vm.muse.ai，这里拒绝其作为 base。
            if (h.matches("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.(?:test-only\\.)?metaaivm\\.com$")
                    || h.matches("^[0-9a-f]{32}\\.(?:test-only\\.)?metaaivm\\.com$")) {
                return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static String quotePath(String path) {
        if (path == null) return "";
        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        String[] parts = trimmed.split("/", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            try {
                sb.append(URLEncoder.encode(parts[i], "UTF-8").replace("+", "%20"));
            } catch (Exception e) {
                sb.append(parts[i]);
            }
        }
        return sb.toString();
    }

    public static long uploadDeadlineMs(long size) {
        long safeSize = Math.max(0L, size);
        // 官方客户端：180s 超时 + 每 64KiB 增加 1s
        return 180_000L + (safeSize * 1000L) / (64L * 1024L);
    }

    // ---------------- 代理路由连接（Fail-Closed） ---------------- //

    private HttpURLConnection openConnection(URL url) throws IOException {
        if (rawProxy.isEmpty()) {
            return (HttpURLConnection) url.openConnection();
        }
        String effective = ProxyHelper.resolveEffectiveProxy(rawProxy);
        if (effective == null || effective.isEmpty()) {
            throw new IOException("账号代理不可用，已阻止直连以防泄露真实 IP");
        }
        MediaDownloadHelper.ProxySpec spec = MediaDownloadHelper.parseProxy(effective);
        if (spec == null) {
            throw new IOException("账号代理地址无效，已阻止直连");
        }
        if (spec.user != null) {
            System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "");
            String authKey = spec.host.toLowerCase(Locale.ROOT) + ":" + spec.port;
            PROXY_AUTH_TABLE.put(authKey, new PasswordAuthentication(spec.user, spec.pass.toCharArray()));
            if (PROXY_AUTH_INSTALLED.compareAndSet(false, true)) {
                Authenticator.setDefault(new Authenticator() {
                    @Override
                    protected PasswordAuthentication getPasswordAuthentication() {
                        if (getRequestorType() == RequestorType.PROXY && getRequestingHost() != null) {
                            String k = getRequestingHost().toLowerCase(Locale.ROOT) + ":" + getRequestingPort();
                            return PROXY_AUTH_TABLE.get(k);
                        }
                        return null;
                    }
                });
            }
        }
        Proxy proxy = new Proxy(spec.type, InetSocketAddress.createUnresolved(spec.host, spec.port));
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(proxy);
        if (spec.type == Proxy.Type.HTTP && spec.user != null) {
            String cred = spec.user + ":" + spec.pass;
            String encoded = Base64.encodeToString(cred.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            conn.setRequestProperty("Proxy-Authorization", "Basic " + encoded);
        }
        return conn;
    }

    // ---------------- 上传 ---------------- //

    /**
     * 零拷贝流式上传（直接从 ContentResolver InputStream 推向网关，免写 cacheDir 临时文件）：
     * - 已知 contentLength > 0 时精确计算 multipart 总字节并使用 setFixedLengthStreamingMode，兼容性与速度最优；
     * - 未知长度时自动回退 setChunkedStreamingMode(64 KiB)。
     */
    public WriteResult uploadStream(InputStream sourceStream, long contentLength, String originalFileName,
                                    String relativePath, Map<String, String> extraFormFields,
                                    boolean overwrite, boolean optimisticForSend, String requestId,
                                    ProgressCallback progressCallback) {
        if (sourceStream == null) {
            return new WriteResult(false, null, 0, "Empty or missing stream", "empty_or_missing_file", 0);
        }
        String fallbackName = (originalFileName != null && !originalFileName.isEmpty()) ? originalFileName : "upload";
        String targetPath = (relativePath == null || relativePath.isEmpty())
                ? makeUploadPath(fallbackName, UPLOAD_PATH_PREFIX)
                : relativePath;
        String rawFilename = targetPath.contains("/")
                ? targetPath.substring(targetPath.lastIndexOf('/') + 1)
                : fallbackName;
        String filename = sanitizeFilename(rawFilename.isEmpty() ? fallbackName : rawFilename);

        long knownSize = Math.max(0L, contentLength);
        int timeoutMs = (int) Math.min(Integer.MAX_VALUE, Math.max(defaultTimeoutMs, uploadDeadlineMs(knownSize)));
        String boundary = "----MuseJarvisBoundary" + UUID.randomUUID().toString().replace("-", "");

        HttpURLConnection conn = null;
        try {
            ByteArrayOutputStream prefixBuf = new ByteArrayOutputStream(512);
            if (extraFormFields != null) {
                for (Map.Entry<String, String> entry : extraFormFields.entrySet()) {
                    writeFormField(prefixBuf, boundary, entry.getKey(), entry.getValue());
                }
            }
            writeFormField(prefixBuf, boundary, "path", targetPath);
            writeFormField(prefixBuf, boundary, "create_parent", "true");
            writeFormField(prefixBuf, boundary, "overwrite", overwrite ? "true" : "false");
            if (optimisticForSend) {
                writeFormField(prefixBuf, boundary, "optimistic_upload_for_send", "true");
            }
            String safeHeaderName = filename.replaceAll("[\"\\r\\n]", "_");
            String fileHeader = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"" + safeHeaderName + "\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n";
            prefixBuf.write(fileHeader.getBytes(StandardCharsets.UTF_8));
            byte[] prefixBytes = prefixBuf.toByteArray();
            byte[] suffixBytes = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);

            URL url = new URL(baseUrl + "fs/upload");
            conn = openConnection(url);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(30_000);
            conn.setReadTimeout(timeoutMs);
            if (contentLength > 0) {
                conn.setFixedLengthStreamingMode(prefixBytes.length + contentLength + suffixBytes.length);
            } else {
                conn.setChunkedStreamingMode(COPY_BUFFER);
            }
            applyAuthHeaders(conn);
            if (requestId != null && !requestId.isEmpty()) {
                conn.setRequestProperty("x-request-id", requestId);
            }
            conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);

            try (OutputStream out = new BufferedOutputStream(conn.getOutputStream(), COPY_BUFFER)) {
                out.write(prefixBytes);
                byte[] buf = new byte[COPY_BUFFER];
                long sent = 0;
                int n;
                while ((n = sourceStream.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    sent += n;
                    if (progressCallback != null) {
                        progressCallback.onProgress(sent, contentLength);
                    }
                }
                out.write(suffixBytes);
                out.flush();
            }

            int code = conn.getResponseCode();
            String respText = readResponseText(conn, code);
            return parseUploadResponse(code, respText, targetPath);
        } catch (Exception e) {
            return new WriteResult(false, null, 0, e.getMessage(), "transport", 0);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public WriteResult uploadFile(File file, String relativePath, Map<String, String> extraFormFields,
                                  boolean overwrite, boolean optimisticForSend, String requestId,
                                  ProgressCallback progressCallback) {
        if (file == null || !file.exists() || !file.isFile() || file.length() <= 0) {
            return new WriteResult(false, null, 0, "Empty or missing file", "empty_or_missing_file", 0);
        }
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), COPY_BUFFER)) {
            return uploadStream(in, file.length(), file.getName(), relativePath,
                    extraFormFields, overwrite, optimisticForSend, requestId, progressCallback);
        } catch (Exception e) {
            return new WriteResult(false, null, 0, e.getMessage(), "transport", 0);
        }
    }

    private static void writeFormField(OutputStream out, String boundary, String name, String value) throws IOException {
        String safeName = name == null ? "" : name.replaceAll("[\"\\r\\n]", "_");
        String part = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + safeName + "\"\r\n\r\n"
                + (value == null ? "" : value) + "\r\n";
        out.write(part.getBytes(StandardCharsets.UTF_8));
    }

    static WriteResult parseUploadResponse(int http, String respText) {
        return parseUploadResponse(http, respText, null);
    }

    static WriteResult parseUploadResponse(int http, String respText, String fallbackPath) {
        JSONObject body = null;
        try {
            if (respText != null && !respText.isEmpty()) {
                body = new JSONObject(respText);
            }
        } catch (Exception ignored) {
        }
        boolean is2xx = http >= 200 && http < 300;
        if (is2xx && body != null && body.isNull("error")) {
            String respPath = body.optString("path", "");
            boolean okFlag = body.optBoolean("ok", false);
            if (!respPath.isEmpty() && (okFlag || !body.has("ok"))) {
                return new WriteResult(true, respPath, body.optLong("bytes_written", 0L), null, null, http);
            }
            if (okFlag && fallbackPath != null && !fallbackPath.isEmpty()) {
                return new WriteResult(true, fallbackPath, body.optLong("bytes_written", 0L), null, null, http);
            }
        }
        String code;
        if (!is2xx) code = "http_status";
        else if (body == null) code = "undecodable_response";
        else if (!body.isNull("error") || (body.has("ok") && !body.optBoolean("ok", false))) code = "ok_false";
        else code = "missing_path";

        String msg = "Jarvis /fs/upload failed: HTTP " + http;
        if (body != null) {
            JSONObject err = body.optJSONObject("error");
            if (err != null && !err.optString("message", "").isEmpty()) {
                msg += " - " + err.optString("message");
            } else if (!body.optString("message", "").isEmpty()) {
                msg += " - " + body.optString("message");
            }
        }
        return new WriteResult(false, null, 0, msg, code, http);
    }

    // ---------------- 列表 / 删 / 重命名 / 下载 ---------------- //

    public ListResult listDirectory(String path, List<String> extensions) {
        String normalizedPath = (path == null || path.trim().isEmpty()) ? UPLOAD_PATH_PREFIX : path.trim();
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

            HttpResp resp = postJson("fs/list", payload);
            if (resp.code == 200 && resp.json != null && resp.json.isNull("error")) {
                JSONArray arr = resp.json.optJSONArray("entries");
                List<FsEntry> list = new ArrayList<>();
                if (arr != null) {
                    String basePrefix = normalizedPath.endsWith("/") ? normalizedPath : normalizedPath + "/";
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        if (o == null) continue;
                        String name = o.optString("name", "");
                        String entryPath = o.optString("path", "");
                        if (entryPath.isEmpty() && !name.isEmpty()) {
                            entryPath = basePrefix + name;
                        }
                        if (name.isEmpty() && !entryPath.isEmpty()) {
                            int slash = entryPath.lastIndexOf('/');
                            name = slash >= 0 ? entryPath.substring(slash + 1) : entryPath;
                        }
                        boolean isDir = o.optBoolean("is_dir", false)
                                || "dir".equalsIgnoreCase(o.optString("type"))
                                || "directory".equalsIgnoreCase(o.optString("type"));
                        long size = o.optLong("size", o.optLong("bytes", 0L));
                        list.add(new FsEntry(name, entryPath, isDir, size, o.toString()));
                    }
                }
                return new ListResult(true, normalizedPath, list, null);
            }
            return new ListResult(false, normalizedPath, new ArrayList<>(),
                    formatHttpError("fs/list", resp));
        } catch (Exception e) {
            return new ListResult(false, normalizedPath, new ArrayList<>(), e.getMessage());
        }
    }

    public WriteResult deleteFile(String path, boolean recursive) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("path", path);
            payload.put("recursive", recursive);
            HttpResp resp = postJson("fs/delete", payload);
            boolean ok = resp.code == 200 && resp.json != null && path.equals(resp.json.optString("path"));
            return new WriteResult(ok, ok ? path : null, 0, ok ? null : formatHttpError("fs/delete", resp),
                    ok ? null : "http_status", resp.code);
        } catch (Exception e) {
            return new WriteResult(false, null, 0, e.getMessage(), "transport", 0);
        }
    }

    public WriteResult rename(String source, String destination, boolean createParent) {
        try {
            JSONObject payload = new JSONObject();
            payload.put("source", source);
            payload.put("destination", destination);
            payload.put("create_parent", createParent);
            HttpResp resp = postJson("fs/rename", payload);
            boolean ok = resp.code == 200 && resp.json != null && destination.equals(resp.json.optString("destination"));
            return new WriteResult(ok, ok ? destination : null, 0, ok ? null : formatHttpError("fs/rename", resp),
                    ok ? null : "http_status", resp.code);
        } catch (Exception e) {
            return new WriteResult(false, null, 0, e.getMessage(), "transport", 0);
        }
    }

    /**
     * 流式下载到调用方提供的 OutputStream（供 MediaStore / SAF 使用，不发送有 416/损坏风险的 Range）。
     */
    public boolean downloadToStream(String remotePath, OutputStream out, ProgressCallback progressCallback) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl + "fs/raw/" + quotePath(remotePath));
            conn = openConnection(url);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(30_000);
            conn.setReadTimeout(defaultTimeoutMs);
            applyAuthHeaders(conn);

            int code = conn.getResponseCode();
            if (code != 200) {
                return false;
            }
            long total = conn.getContentLengthLong();
            try (InputStream in = new BufferedInputStream(conn.getInputStream(), COPY_BUFFER)) {
                byte[] buf = new byte[COPY_BUFFER];
                long received = 0L;
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    received += n;
                    if (progressCallback != null) {
                        progressCallback.onProgress(received, total);
                    }
                }
                out.flush();
            }
            return true;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 下载到本地文件（先写 .part 临时文件再原子替换，避免重下 416 或覆盖损坏）。
     */
    public boolean downloadToFile(String remotePath, File dest, ProgressCallback progressCallback) throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File part = new File(parent, dest.getName() + ".part." + System.currentTimeMillis());
        boolean ok = false;
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(part), COPY_BUFFER)) {
            ok = downloadToStream(remotePath, out, progressCallback);
        } catch (IOException e) {
            if (part.exists()) part.delete();
            throw e;
        }
        if (!ok) {
            if (part.exists()) part.delete();
            return false;
        }
        if (dest.exists() && !dest.delete()) {
            if (part.exists()) part.delete();
            return false;
        }
        if (!part.renameTo(dest)) {
            if (part.exists()) part.delete();
            return false;
        }
        return true;
    }

    // ---------------- 大文件重试上传 & chat.stream 帧组装 ---------------- //

    public static final class AttachmentResult {
        public final String uploadedPath;
        public final String mimeType;
        public final String fileName;
        public final long byteLen;

        public AttachmentResult(String uploadedPath, String mimeType, String fileName, long byteLen) {
            this.uploadedPath = uploadedPath;
            this.mimeType = mimeType;
            this.fileName = fileName;
            this.byteLen = byteLen;
        }

        /** 官方 chat.stream 附件项：{type:"file_ref", mime_type, path, filename}。 */
        public JSONObject toChatItemJson() {
            try {
                JSONObject item = new JSONObject();
                item.put("type", "file_ref");
                if (mimeType != null && !mimeType.isEmpty()) item.put("mime_type", mimeType);
                item.put("path", uploadedPath == null ? "" : uploadedPath);
                if (fileName != null && !fileName.isEmpty()) item.put("filename", fileName);
                return item;
            } catch (Exception e) {
                return new JSONObject();
            }
        }
    }

    public AttachmentResult uploadAttachmentWithRetry(File file, String displayName, String mimeType,
                                                      int attempts, long maxBytes, boolean optimistic,
                                                      ProgressCallback progressCallback) {
        if (file == null || !file.exists() || !file.isFile()) return null;
        long size = file.length();
        if (size <= 0 || size > maxBytes) return null;

        String name = (displayName != null && !displayName.isEmpty()) ? displayName : file.getName();
        String mime = (mimeType != null && !mimeType.isEmpty()) ? mimeType : "application/octet-stream";

        for (int attempt = 1; attempt <= Math.max(1, attempts); attempt++) {
            String freshPath = makeUploadPath(name, UPLOAD_PATH_PREFIX);
            // 官方语义：optimisticUpload=true 时 overwrite=false，否则 overwrite=true
            WriteResult wr = uploadFile(file, freshPath, null, !optimistic, optimistic, null, progressCallback);
            if (wr.ok && wr.path != null) {
                long written = wr.bytesWritten > 0 ? wr.bytesWritten : size;
                return new AttachmentResult(wr.path, mime, name, written);
            }
            if (attempt < attempts) {
                try {
                    Thread.sleep(400L * attempt);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return null;
    }

    public static String buildChatStreamFrame(String text, List<AttachmentResult> attachments,
                                              String threadId, String sessionId) {
        return buildChatStreamFrame(text, attachments, threadId, sessionId, null, null);
    }

    public static String buildChatStreamFrame(String text, List<AttachmentResult> attachments,
                                              String threadId, String sessionId, String acceptLanguage) {
        return buildChatStreamFrame(text, attachments, threadId, sessionId, acceptLanguage, null);
    }

    /**
     * 组装官方客户端 chat.stream 请求帧（对应 APK 的 JarvisProtocolJsonKt.buildChatStreamBody）：
     * - 信封 id = 当前对话 thread_id（不是随机请求号；chat.stream 依靠它路由会话）；
     * - items = 已上传附件(file_ref) + text 项；无附件时省略 items，仅发送 message；
     * - metadata 固定带 mobile_app_session_id，可选 in_reply_to。
     */
    public static String buildChatStreamFrame(String text, List<AttachmentResult> attachments,
                                              String threadId, String sessionId,
                                              String acceptLanguage, String inReplyTo) {
        try {
            String msg = text == null ? "" : text;
            JSONArray items = new JSONArray();
            boolean hasAttachments = attachments != null && !attachments.isEmpty();
            if (hasAttachments) {
                for (AttachmentResult att : attachments) {
                    if (att == null || att.uploadedPath == null || att.uploadedPath.isEmpty()) continue;
                    items.put(att.toChatItemJson());
                }
                JSONObject txt = new JSONObject();
                txt.put("type", "text");
                txt.put("text", msg);
                items.put(txt);
            }

            JSONObject params = new JSONObject();
            params.put("message", msg);
            if (inReplyTo != null && !inReplyTo.trim().isEmpty()) {
                params.put("in_reply_to", inReplyTo.trim());
            }
            JSONObject meta = new JSONObject();
            meta.put("mobile_app_session_id",
                    (sessionId != null && !sessionId.isEmpty()) ? sessionId : UUID.randomUUID().toString());
            params.put("metadata", meta);
            if (items.length() > 0) {
                params.put("items", items);
            }

            String lang = (acceptLanguage != null && !acceptLanguage.trim().isEmpty())
                    ? acceptLanguage.trim()
                    : Locale.getDefault().toLanguageTag();
            if (lang == null || lang.isEmpty()) lang = "zh-CN";

            JSONObject env = new JSONObject();
            env.put("type", "req");
            env.put("id", (threadId != null && !threadId.trim().isEmpty())
                    ? threadId.trim() : UUID.randomUUID().toString());
            env.put("method", "chat.stream");
            env.put("accept_language", lang);
            env.put("params", params);
            return env.toString(2);
        } catch (Exception e) {
            return "{}";
        }
    }

    // ---------------- 内部 HTTP 辅助 ---------------- //

    private static final class HttpResp {
        final int code;
        final JSONObject json;
        final String rawText;

        HttpResp(int code, JSONObject json, String rawText) {
            this.code = code;
            this.json = json;
            this.rawText = rawText == null ? "" : rawText;
        }
    }

    private static String formatHttpError(String action, HttpResp resp) {
        String base = action + " failed: HTTP " + resp.code;
        if (resp.json != null) {
            JSONObject err = resp.json.optJSONObject("error");
            if (err != null && !err.optString("message", "").isEmpty()) {
                return base + " - " + err.optString("message");
            }
            if (!resp.json.optString("message", "").isEmpty()) {
                return base + " - " + resp.json.optString("message");
            }
            if (!resp.json.optString("detail", "").isEmpty()) {
                return base + " - " + resp.json.optString("detail");
            }
        }
        String raw = resp.rawText.replaceAll("\\s+", " ").trim();
        if (!raw.isEmpty()) {
            if (raw.length() > 120) raw = raw.substring(0, 120) + "...";
            return base + " - " + raw;
        }
        return base;
    }

    private HttpResp postJson(String endpoint, JSONObject payload) throws IOException {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(baseUrl + endpoint);
            conn = openConnection(url);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(30_000);
            conn.setReadTimeout(defaultTimeoutMs);
            applyAuthHeaders(conn);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");

            byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bodyBytes.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bodyBytes);
            }

            int code = conn.getResponseCode();
            String text = readResponseText(conn, code);
            JSONObject json = null;
            try {
                if (text != null && !text.isEmpty()) json = new JSONObject(text);
            } catch (Exception ignored) {
            }
            return new HttpResp(code, json, text);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readResponseText(HttpURLConnection conn, int code) throws IOException {
        InputStream stream = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
        if (stream == null) return "";
        try (InputStream in = new BufferedInputStream(stream);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toString(StandardCharsets.UTF_8.name());
        }
    }
}
