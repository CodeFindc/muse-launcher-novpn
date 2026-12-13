package com.seekstars.muselauncher;

import java.util.Locale;

/**
 * 统一的代理节点模型（纯 Java，可单元测试）。
 *
 * rawUri 既可以是标准分享链接（vless://、trojan://、ss://、hy2://、vmess://、tuic://、http://、socks5://），
 * 也可以是保留完整 sing-box outbound JSON 的 {@code singbox://<base64url>#<name>} 编码格式，
 * 以便 100% 保留原生 sing-box 订阅的所有协议与高级参数。
 */
public final class ProxyNode {

    public final String id;
    public final String subscriptionId;
    public final String name;
    public final String protocol;
    public final String server;
    public final int port;
    public final String rawUri;

    public ProxyNode(String id,
                     String subscriptionId,
                     String name,
                     String protocol,
                     String server,
                     int port,
                     String rawUri) {
        this.id = id == null ? "" : id;
        this.subscriptionId = subscriptionId == null ? "" : subscriptionId;
        this.name = name == null ? "" : name;
        this.protocol = protocol == null ? "" : protocol.toLowerCase(Locale.ROOT);
        this.server = server == null ? "" : server;
        this.port = port;
        this.rawUri = rawUri == null ? "" : rawUri;
    }

    /** 展示名称：优先备注名，否则回退为 server:port。 */
    public String displayName() {
        if (!name.isEmpty()) return name;
        if (!server.isEmpty() && port > 0) return server + ":" + port;
        return protocolDisplayLabel();
    }

    /** 展示协议徽章标签（大写短名）。 */
    public String protocolDisplayLabel() {
        switch (protocol) {
            case "vless":
                return "VLESS";
            case "trojan":
                return "TROJAN";
            case "shadowsocks":
            case "ss":
                return "SS";
            case "hysteria2":
            case "hy2":
                return "HY2";
            case "hysteria":
                return "HY1";
            case "vmess":
                return "VMESS";
            case "tuic":
                return "TUIC";
            case "wireguard":
            case "wg":
                return "WG";
            case "anytls":
                return "ANYTLS";
            case "shadowtls":
                return "STLS";
            case "socks":
            case "socks5":
                return "SOCKS5";
            case "socks4":
                return "SOCKS4";
            case "https":
                return "HTTPS";
            case "http":
                return "HTTP";
            default:
                return protocol.isEmpty() ? "PROXY" : protocol.toUpperCase(Locale.ROOT);
        }
    }

    /** 展示主机摘要（server:port）。 */
    public String endpointSummary() {
        if (server.isEmpty()) return "";
        return port > 0 ? server + ":" + port : server;
    }

    /**
     * 多关键词空格分词匹配（不区分大小写）：所有词都命中名称 / 协议 / 主机 / 订阅名 才返回 true。
     */
    public boolean matchesQuery(String query, String subscriptionName) {
        if (query == null || query.trim().isEmpty()) return true;
        String haystack = (name + " " + protocol + " " + protocolDisplayLabel() + " "
                + server + " " + (subscriptionName == null ? "" : subscriptionName))
                .toLowerCase(Locale.ROOT);
        String[] tokens = query.trim().toLowerCase(Locale.ROOT).split("\\s+");
        for (String token : tokens) {
            if (token.isEmpty()) continue;
            if (!haystack.contains(token)) return false;
        }
        return true;
    }

    public ProxyNode withSubscriptionId(String subId) {
        return new ProxyNode(id, subId, name, protocol, server, port, rawUri);
    }
}
