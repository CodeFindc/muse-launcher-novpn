package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 将代理节点构建为 sing-box 1.11+ 纯本地代理配置（无 TUN / 不开系统 VPN）。
 *
 * 生成的配置结构：
 * - inbounds：仅一个 mixed inbound 监听 127.0.0.1:<localPort>
 * - outbounds：目标节点（tag="proxy"）+ direct（tag="direct"）
 * - dns：远端 DoH（经 proxy）+ 本地回退（仅用于解析代理服务器域名）
 * - route：sniff + 私有地址直连 + 默认全部走 proxy
 */
public final class SingBoxConfigBuilder {

    private SingBoxConfigBuilder() {
    }

    public static String buildJson(String proxyUri, int localPort) {
        if (localPort <= 0 || localPort > 65535) {
            throw new IllegalArgumentException("Invalid localPort: " + localPort);
        }
        JSONObject proxyOutbound = ProxyUriParser.toSingBoxOutbound(proxyUri);
        try {
            JSONObject root = new JSONObject();

            JSONObject log = new JSONObject();
            log.put("level", "warn");
            log.put("timestamp", false);
            root.put("log", log);

            // DNS：Android 无 /etc/resolv.conf，不能使用 "local"；
            // 代理服务器域名走直连 223.5.5.5 解析，业务流量走代理内 1.1.1.1 防泄漏
            JSONObject dns = new JSONObject();
            JSONArray dnsServers = new JSONArray();
            JSONObject remoteDns = new JSONObject();
            remoteDns.put("tag", "dns-remote");
            remoteDns.put("address", "1.1.1.1");
            remoteDns.put("detour", "proxy");
            dnsServers.put(remoteDns);

            JSONObject directDns = new JSONObject();
            directDns.put("tag", "dns-direct");
            directDns.put("address", "223.5.5.5");
            directDns.put("detour", "direct");
            dnsServers.put(directDns);
            dns.put("servers", dnsServers);

            JSONArray dnsRules = new JSONArray();
            JSONObject outboundDnsRule = new JSONObject();
            outboundDnsRule.put("outbound", "any");
            outboundDnsRule.put("server", "dns-direct");
            dnsRules.put(outboundDnsRule);
            dns.put("rules", dnsRules);
            dns.put("final", "dns-remote");
            dns.put("strategy", "prefer_ipv4");
            root.put("dns", dns);

            // Inbound：仅本地回环 mixed（同时支持 HTTP 与 SOCKS5），严禁创建 tun
            JSONArray inbounds = new JSONArray();
            JSONObject mixedIn = new JSONObject();
            mixedIn.put("type", "mixed");
            mixedIn.put("tag", "mixed-in");
            mixedIn.put("listen", "127.0.0.1");
            mixedIn.put("listen_port", localPort);
            inbounds.put(mixedIn);
            root.put("inbounds", inbounds);

            // Outbounds
            JSONArray outbounds = new JSONArray();
            outbounds.put(proxyOutbound);
            JSONObject directOut = new JSONObject();
            directOut.put("type", "direct");
            directOut.put("tag", "direct");
            outbounds.put(directOut);
            root.put("outbounds", outbounds);

            // Route（无 VPN 模式下不要开启 auto_detect_interface，交由 Android 默认网络栈路由）
            JSONObject route = new JSONObject();
            JSONArray rules = new JSONArray();
            JSONObject sniffRule = new JSONObject();
            sniffRule.put("action", "sniff");
            rules.put(sniffRule);

            JSONObject dnsHijack = new JSONObject();
            dnsHijack.put("protocol", "dns");
            dnsHijack.put("action", "hijack-dns");
            rules.put(dnsHijack);

            JSONObject privateDirect = new JSONObject();
            privateDirect.put("ip_is_private", true);
            privateDirect.put("outbound", "direct");
            rules.put(privateDirect);

            route.put("rules", rules);
            route.put("final", "proxy");
            root.put("route", route);

            return root.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build sing-box config", e);
        }
    }
}
