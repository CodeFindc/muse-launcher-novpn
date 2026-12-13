package com.seekstars.muselauncher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 远程订阅拉取器（纯 Java，复用当前有效代理并支持失败回退直连）。
 */
public final class SubscriptionFetcher {

    private static final int CONNECT_TIMEOUT_MS = 12000;
    private static final int READ_TIMEOUT_MS = 15000;
    private static final int MAX_BODY_BYTES = 4 * 1024 * 1024; // 4 MB 上限防 OOM
    private static final int MAX_REDIRECTS = 5;

    private SubscriptionFetcher() {
    }

    public static final class FetchResult {
        public final String body;
        public final String trafficInfo;

        public FetchResult(String body, String trafficInfo) {
            this.body = body;
            this.trafficInfo = trafficInfo == null ? "" : trafficInfo;
        }
    }

    /** 拉取远程订阅内容：优先走 proxyUrl，不通时自动回退直连。 */
    public static FetchResult fetch(String subUrl, String proxyUrl) throws IOException {
        if (subUrl == null || subUrl.trim().isEmpty()) {
            throw new IOException("Empty subscription URL");
        }
        String effectiveProxy = ProxyHelper.resolveEffectiveProxy(proxyUrl);
        IOException firstErr = null;
        if (effectiveProxy != null && !effectiveProxy.isEmpty()) {
            try {
                return fetchOnce(subUrl.trim(), effectiveProxy);
            } catch (IOException e) {
                firstErr = e;
            }
        }
        try {
            return fetchOnce(subUrl.trim(), null);
        } catch (IOException directErr) {
            throw firstErr != null ? firstErr : directErr;
        }
    }

    private static FetchResult fetchOnce(String urlStr, String proxyUrl) throws IOException {
        String current = urlStr;
        Proxy javaProxy = buildJavaProxy(proxyUrl);
        for (int hops = 0; hops < MAX_REDIRECTS; hops++) {
            URL url = new URL(current);
            HttpURLConnection conn = javaProxy != null
                    ? (HttpURLConnection) url.openConnection(javaProxy)
                    : (HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", selectUserAgent(current));
            conn.setRequestProperty("Accept", "*/*");

            int code = conn.getResponseCode();
            if (code >= 300 && code < 400) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.trim().isEmpty()) {
                    throw new IOException("Redirect without Location (" + code + ")");
                }
                current = new URL(url, loc.trim()).toString();
                continue;
            }
            if (code < 200 || code >= 300) {
                conn.disconnect();
                throw new IOException("HTTP " + code);
            }

            String userInfoHdr = conn.getHeaderField("Subscription-Userinfo");
            String traffic = formatSubscriptionUserinfo(userInfoHdr);
            try (InputStream in = conn.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() > MAX_BODY_BYTES) {
                        throw new IOException("Subscription too large (> 4MB)");
                    }
                }
                return new FetchResult(new String(out.toByteArray(), StandardCharsets.UTF_8), traffic);
            } finally {
                conn.disconnect();
            }
        }
        throw new IOException("Too many redirects");
    }

    /** 按订阅 URL 路径自动匹配客户端 User-Agent，兼容 GLaDOS 等按 UA/版本分发格式的订阅源。 */
    static String selectUserAgent(String url) {
        if (url == null) return "sing-box/1.14.9 clash.meta";
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.contains("/sfa/")) return "SFA/1.14.9 (sing-box 1.14.9)";
        if (lower.contains("/singbox/") || lower.contains("/sft/")) return "sing-box/1.14.9";
        if (lower.contains("/mihomo/") || lower.contains("/clash/")
                || lower.contains("/openclash/") || lower.contains("/stash/")
                || lower.endsWith(".yaml") || lower.endsWith(".yml")) {
            return "clash.meta/1.19.0 mihomo";
        }
        if (lower.contains("/surge/")) return "Surge/5.0";
        if (lower.contains("/surfboard/")) return "Surfboard/2.25.0";
        if (lower.contains("/quantumultx/")) return "Quantumult%20X/1.5.0";
        if (lower.contains("/subscribe/") || lower.contains("/servers")) return "Shadowrocket/2.2";
        return "sing-box/1.14.9 clash.meta";
    }

    private static Proxy buildJavaProxy(String proxyUrl) {
        if (proxyUrl == null || proxyUrl.trim().isEmpty()) return null;
        try {
            String p = ProxyHelper.normalize(proxyUrl.trim());
            String lower = p.toLowerCase(Locale.ROOT);
            Proxy.Type type = (lower.startsWith("socks5://") || lower.startsWith("socks4://"))
                    ? Proxy.Type.SOCKS : Proxy.Type.HTTP;
            String rest = p.substring(p.indexOf("://") + 3);
            int at = rest.lastIndexOf('@');
            if (at >= 0) rest = rest.substring(at + 1);
            int slash = rest.indexOf('/');
            if (slash >= 0) rest = rest.substring(0, slash);
            ProxyUriParser.HostPort hp = ProxyUriParser.parseHostPort(rest);
            if (hp == null) return null;
            return new Proxy(type, new InetSocketAddress(hp.host, hp.port));
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析标准 Subscription-Userinfo: upload=...; download=...; total=...; expire=... */
    static String formatSubscriptionUserinfo(String header) {
        if (header == null || header.trim().isEmpty()) return "";
        long upload = -1, download = -1, total = -1, expire = -1;
        for (String part : header.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String k = part.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String v = part.substring(eq + 1).trim();
            try {
                long num = Long.parseLong(v);
                switch (k) {
                    case "upload": upload = num; break;
                    case "download": download = num; break;
                    case "total": total = num; break;
                    case "expire": expire = num; break;
                    default: break;
                }
            } catch (Exception ignored) {
            }
        }
        StringBuilder sb = new StringBuilder();
        if (total > 0 && (upload >= 0 || download >= 0)) {
            long used = Math.max(0L, upload) + Math.max(0L, download);
            sb.append(formatBytes(used)).append(" / ").append(formatBytes(total));
        }
        if (expire > 0) {
            if (sb.length() > 0) sb.append(" · ");
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            sb.append(fmt.format(new Date(expire * 1000L)));
        }
        return sb.toString();
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }
}
