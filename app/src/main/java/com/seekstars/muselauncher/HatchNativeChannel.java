package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;

/**
 * 原生第二通道：按官方 APK 的 HatchFileOperations 走 /fs/upload（VM_JWT + multipart），
 * 但把 <vm_id>.metaaivm.com 通过自定义 Dns 指到 hatch 边缘 IP，让 OkHttp 用 VM 主机做 SNI/Host。
 * 与网页 Noise RPC fs.write 通道并存；失败时调用方回退网页通道。
 */
public final class HatchNativeChannel {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final MediaType OCTET = MediaType.get("application/octet-stream");

    private final String vmHost;
    private final String vmId;
    private final String notaryToken;
    private final String jwt;
    private final String cookie;
    private final String userAgent;
    private final String edgeHost;
    private final String pathPrefix;
    private final OkHttpClient http;

    public HatchNativeChannel(String edgeBaseUrl, String vmHost, String jwt, String cookie, String userAgent) {
        this(edgeBaseUrl, vmHost, jwt, cookie, userAgent, "", "");
    }

    public HatchNativeChannel(String edgeBaseUrl, String vmHost, String jwt, String cookie, String userAgent,
                              String vmId, String notaryToken) {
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
        String eh = "hatch.metaaivm.com";
        String prefix = "";
        try {
            URI u = URI.create(base.startsWith("wss://") ? "https://" + base.substring(6) : base);
            if (u.getHost() != null && !u.getHost().isEmpty()) eh = u.getHost().toLowerCase(Locale.ROOT);
            String p = u.getPath() == null ? "" : u.getPath();
            while (p.startsWith("/")) p = p.substring(1);
            if (!p.isEmpty() && !p.endsWith("/")) p += "/";
            prefix = p;
        } catch (Exception ignored) {
        }
        this.edgeHost = eh;
        this.pathPrefix = prefix;
        final String connectHost = this.edgeHost;
        final String targetHost = this.vmHost;
        Dns dns = hostname -> {
            if (hostname != null && (hostname.equalsIgnoreCase(targetHost) || hostname.equalsIgnoreCase(connectHost))) {
                return java.util.Arrays.asList(InetAddress.getAllByName(connectHost));
            }
            return java.util.Arrays.asList(InetAddress.getAllByName(hostname));
        };
        this.http = new OkHttpClient.Builder()
                .dns(dns)
                .connectTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(600, java.util.concurrent.TimeUnit.SECONDS)
                .writeTimeout(600, java.util.concurrent.TimeUnit.SECONDS)
                .build();
    }

    public boolean isConfigured() {
        return !vmHost.isEmpty() && !jwt.isEmpty();
    }

    public String vmHost() {
        return vmHost;
    }

    public String edgeHost() {
        return edgeHost;
    }

    private String apiUrl(String apiPath) {
        return "https://" + vmHost + "/" + pathPrefix + apiPath;
    }

    private Request.Builder baseRequest(String apiPath) {
        Request.Builder b = new Request.Builder()
                .url(apiUrl(apiPath))
                .header("User-Agent", userAgent)
                .header("Accept", "application/json, */*")
                .header("Accept-Language", Locale.getDefault().toLanguageTag())
                .header("Origin", "https://muse.ai")
                .header("Referer", "https://muse.ai/")
                .header("Authorization", "Bearer " + jwt);
        if (!cookie.isEmpty()) b.header("Cookie", cookie);
        return b;
    }

    /** 原生 Noise 通道：POST /fs/list（HTTP-over-Noise）。 */
    public JarvisFsClient.ListResult listDirectory(String path, List<String> extensions) {
        String normalizedPath = (path == null || path.trim().isEmpty())
                ? JarvisFsClient.UPLOAD_PATH_PREFIX : path.trim();
        try {
            JSONObject payload = new JSONObject();
            payload.put("path", normalizedPath);
            JSONArray exts = new JSONArray();
            if (extensions != null) for (String ext : extensions) exts.put(ext);
            payload.put("extensions", exts);
            NativeNoiseClient nc = new NativeNoiseClient(edgeBaseHost(), vmId, jwt, notaryToken, userAgent);
            NativeNoiseClient.HttpResult resp = nc.request("POST", apiPath("fs/list"),
                    "application/json; charset=utf-8", payload.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (!resp.ok()) {
                return new JarvisFsClient.ListResult(false, normalizedPath, new ArrayList<>(),
                        "原生 Noise /fs/list " + (resp.error != null ? resp.error : ("HTTP " + resp.status))
                                + " vm_id=" + vmId + " notary=" + (notaryToken.isEmpty() ? "no" : "yes")
                                + " auth=" + (jwt.isEmpty() ? "no" : "yes")
                                + " " + snippet(resp.text()));
            }
            return parseListBody(resp.text(), normalizedPath);
        } catch (Exception e) {
            return new JarvisFsClient.ListResult(false, normalizedPath, new ArrayList<>(),
                    "原生 Noise /fs/list 失败: " + e.getMessage());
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

    /** 原生 Noise 通道：POST /fs/upload（multipart，HTTP-over-Noise，流式）。 */
    public JarvisFsClient.WriteResult uploadFile(File file, String targetPath, boolean overwrite,
                                                boolean optimisticForSend, String requestId,
                                                JarvisFsClient.ProgressCallback progressCallback) {
        if (file == null || !file.exists() || !file.isFile() || file.length() <= 0) {
            return new JarvisFsClient.WriteResult(false, null, 0, "Empty or missing file",
                    "empty_or_missing_file", 0);
        }
        String rawFilename = targetPath != null && targetPath.contains("/")
                ? targetPath.substring(targetPath.lastIndexOf('/') + 1) : file.getName();
        String safeName = JarvisFsClient.sanitizeFilename(rawFilename.isEmpty() ? file.getName() : rawFilename);
        try {
            NativeNoiseClient nc = new NativeNoiseClient(edgeBaseHost(), vmId, jwt, notaryToken, userAgent);
            NativeNoiseClient.HttpResult resp = nc.uploadMultipart(apiPath("fs/upload"), targetPath, file,
                    overwrite, optimisticForSend);
            if (resp.error != null) {
                return new JarvisFsClient.WriteResult(false, null, 0,
                        "原生 Noise /fs/upload 失败: " + resp.error
                                + " vm_id=" + vmId + " notary=" + (notaryToken.isEmpty() ? "no" : "yes")
                                + " auth=" + (jwt.isEmpty() ? "no" : "yes"), "transport", 0);
            }
            JarvisFsClient.WriteResult wr = JarvisFsClient.parseUploadResponse(resp.status, resp.text(), targetPath);
            if (!wr.ok) {
                return new JarvisFsClient.WriteResult(false, null, 0,
                        wr.message + " body=" + snippet(resp.text()), wr.code, resp.status);
            }
            return wr;
        } catch (Exception e) {
            return new JarvisFsClient.WriteResult(false, null, 0,
                    "原生 Noise /fs/upload 失败: " + e.getMessage(), "transport", 0);
        }
    }

    private String edgeBaseHost() {
        // Noise 网关始终是 host 根路径 /v1/noise；base 里的密钥路径只给直连 HTTP 用。
        return edgeHost.startsWith("http") ? edgeHost : ("https://" + edgeHost + "/");
    }

    private String apiPath(String api) {
        // 网页 Noise RPC 的 ApplicationRequest.path 就是 /fs/list、/fs/upload。
        return "/" + api;
    }

    private static String snippet(String text) {
        if (text == null) return "";
        String s = text.replaceAll("\\s+", " ");
        return s.length() > 120 ? s.substring(0, 120) : s;
    }
}
