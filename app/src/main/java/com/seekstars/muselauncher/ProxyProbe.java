package com.seekstars.muselauncher;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Clash 本地监听端口的协议探测（纯 Java，可单元测试）。
 *
 * 背景：7890..7899 原来一律按 HTTP/mixed 处理；某个口若是纯 SOCKS5，
 * 会被误判不可用或测活异常。探测按端口逐个试协议：先试 HTTP，再试 SOCKS5。
 *
 * 判定方法（只发探测字节，不走任何真实流量）：
 * - HTTP：连上后发 {@code GET / HTTP/1.0}，读到以 {@code HTTP/} 开头的响应即为 HTTP/mixed。
 *   纯 SOCKS5 端口收到非 0x05 开头的字节不会回 HTTP 响应，只会超时或断开。
 * - SOCKS5：发握手 {@code 05 01 00}，收到 {@code 05 00}（无认证）即为 SOCKS5。
 * 两个都失败视为该端口无可用协议，继续扫下一个端口。
 */
public final class ProxyProbe {

    public static final String PROTOCOL_HTTP = "http";
    public static final String PROTOCOL_SOCKS5 = "socks5";

    static final int CONNECT_TIMEOUT_MS = 400;
    static final int READ_TIMEOUT_MS = 400;
    static final int MAX_PROBE_BYTES = 64;

    private ProxyProbe() {
    }

    public static final class Result {
        public final int port;
        public final String protocol;

        public Result(int port, String protocol) {
            this.port = port;
            this.protocol = protocol;
        }

        /** 探测到的监听端口对应的代理地址（协议与实际相符）。 */
        public String proxyUrl() {
            return proxyUrlFor(port, protocol);
        }
    }

    /** 扫描端口范围，返回首个有可用协议的端口；都没有返回 null。 */
    public static Result probeRange(int startPort, int endPort) {
        for (int port = startPort; port <= endPort; port++) {
            String protocol = detectProtocol("127.0.0.1", port);
            if (protocol != null) return new Result(port, protocol);
        }
        return null;
    }

    /** 探测单个端口的协议：先 HTTP，失败再试 SOCKS5；都失败返回 null。 */
    public static String detectProtocol(String host, int port) {
        if (isHttp(host, port)) return PROTOCOL_HTTP;
        if (isSocks5(host, port)) return PROTOCOL_SOCKS5;
        return null;
    }

    static boolean isHttp(String host, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            s.setSoTimeout(READ_TIMEOUT_MS);
            OutputStream out = s.getOutputStream();
            out.write(("GET / HTTP/1.0\r\nHost: " + host + "\r\n\r\n")
                    .getBytes("UTF-8"));
            out.flush();
            byte[] buf = readUpTo(s.getInputStream(), MAX_PROBE_BYTES);
            return isHttpResponse(buf);
        } catch (Exception e) {
            return false;
        }
    }

    static boolean isSocks5(String host, int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
            s.setSoTimeout(READ_TIMEOUT_MS);
            OutputStream out = s.getOutputStream();
            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();
            byte[] buf = readUpTo(s.getInputStream(), 2);
            return isSocks5Reply(buf);
        } catch (Exception e) {
            return false;
        }
    }

    static byte[] readUpTo(InputStream in, int max) throws IOException {
        byte[] buf = new byte[max];
        int read = 0;
        while (read < max) {
            int n = in.read(buf, read, max - read);
            if (n < 0) break;
            read += n;
            if (read >= 4) break; // 判定只看头部几个字节
        }
        byte[] out = new byte[read];
        System.arraycopy(buf, 0, out, 0, read);
        return out;
    }

    /** 响应以 "HTTP/" 开头即为 HTTP 服务。 */
    static boolean isHttpResponse(byte[] bytes) {
        if (bytes == null || bytes.length < 5) return false;
        return bytes[0] == 'H' && bytes[1] == 'T' && bytes[2] == 'T' && bytes[3] == 'P'
                && bytes[4] == '/';
    }

    /** SOCKS5 无认证握手应答：05 00。 */
    static boolean isSocks5Reply(byte[] bytes) {
        return bytes != null && bytes.length >= 2 && bytes[0] == 0x05 && bytes[1] == 0x00;
    }

    /** 按探测到的协议拼代理地址。 */
    public static String proxyUrlFor(int port, String protocol) {
        if (PROTOCOL_SOCKS5.equals(protocol)) {
            return "socks5://127.0.0.1:" + port;
        }
        return "http://127.0.0.1:" + port;
    }

    /** 从代理地址取协议标签（测活结果展示用）："HTTP" / "SOCKS5" / "VLESS" / "TROJAN" / "SS" / "HY2" 等。 */
    public static String protocolLabel(String proxy) {
        if (proxy == null) return "HTTP";
        String trimmed = proxy.trim();
        String lower = trimmed.toLowerCase();
        if (lower.startsWith(ProxyUriParser.SCHEME_SINGBOX)) {
            ProxyNode node = ProxyUriParser.parseNode(trimmed, "");
            return node != null ? node.protocolDisplayLabel() : "SING-BOX";
        }
        if (lower.startsWith("vless://")) return "VLESS";
        if (lower.startsWith("trojan://")) return "TROJAN";
        if (lower.startsWith("ss://")) return "SS";
        if (lower.startsWith("hysteria2://") || lower.startsWith("hy2://")) return "HY2";
        if (lower.startsWith("vmess://")) return "VMESS";
        if (lower.startsWith("tuic://")) return "TUIC";
        if (lower.startsWith("anytls://")) return "ANYTLS";
        if (lower.startsWith("socks5://") || lower.startsWith("socks://")) return "SOCKS5";
        if (lower.startsWith("socks4://")) return "SOCKS4";
        if (lower.startsWith("https://")) return "HTTPS";
        return "HTTP";
    }
}
