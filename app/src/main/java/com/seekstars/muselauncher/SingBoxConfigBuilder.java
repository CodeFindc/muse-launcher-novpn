package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 将代理节点构建为 sing-box 1.11+/1.14+ 纯本地代理配置（无 TUN / 不开系统 VPN）。
 *
 * 支持单节点与多节点并行（每节点一个独立本地 mixed inbound + route 精确分流）：
 * - inbounds：127.0.0.1:<port_i> -> mixed-i
 * - outbounds：各目标节点（tag="proxy" 或 "proxy-i"）+ direct（tag="direct"）
 * - dns：远端 UDP DNS（经主代理）+ 直连 DNS（用于解析代理服务器域名）
 * - route：sniff + 私有地址直连 + 按 inbound 精确路由至对应节点 outbound
 */
public final class SingBoxConfigBuilder {

    private SingBoxConfigBuilder() {
    }

    public static String buildJson(String proxyUri, int localPort) {
        if (localPort <= 0 || localPort > 65535) {
            throw new IllegalArgumentException("Invalid localPort: " + localPort);
        }
        LinkedHashMap<String, Integer> single = new LinkedHashMap<>();
        single.put(proxyUri, localPort);
        return buildMultiNodeJson(single);
    }

    /**
     * 构建多节点并行本地代理配置：每个节点绑定独立本地回环端口，
     * 使不同账号可同时保持活跃且切号零重载。
     */
    public static String buildMultiNodeJson(Map<String, Integer> uriToPort) {
        if (uriToPort == null || uriToPort.isEmpty()) {
            throw new IllegalArgumentException("uriToPort is empty");
        }
        try {
            JSONObject root = new JSONObject();

            JSONObject log = new JSONObject();
            log.put("level", "warn");
            log.put("timestamp", false);
            root.put("log", log);

            JSONArray inbounds = new JSONArray();
            JSONArray outbounds = new JSONArray();
            JSONArray endpoints = new JSONArray();
            JSONArray inboundRules = new JSONArray();

            boolean singleMode = uriToPort.size() == 1;
            String defaultProxyTag = "proxy";
            int idx = 0;
            for (Map.Entry<String, Integer> entry : uriToPort.entrySet()) {
                String uri = entry.getKey();
                int port = entry.getValue() != null ? entry.getValue() : -1;
                if (port <= 0 || port > 65535) {
                    throw new IllegalArgumentException("Invalid localPort: " + port);
                }
                String inTag = singleMode ? "mixed-in" : ("mixed-" + idx);
                String outTag = singleMode ? "proxy" : ("proxy-" + idx);
                if (idx == 0) {
                    defaultProxyTag = outTag;
                }

                JSONObject proxyOutbound = ProxyUriParser.toSingBoxOutbound(uri);
                proxyOutbound.put("tag", outTag);

                JSONObject mixedIn = new JSONObject();
                mixedIn.put("type", "mixed");
                mixedIn.put("tag", inTag);
                mixedIn.put("listen", "127.0.0.1");
                mixedIn.put("listen_port", port);
                inbounds.put(mixedIn);

                String outType = proxyOutbound.optString("type", "").toLowerCase();
                if ("wireguard".equals(outType) && proxyOutbound.has("address")) {
                    endpoints.put(proxyOutbound);
                } else {
                    outbounds.put(proxyOutbound);
                }

                if (!singleMode) {
                    JSONObject rule = new JSONObject();
                    JSONArray inArr = new JSONArray();
                    inArr.put(inTag);
                    rule.put("inbound", inArr);
                    rule.put("outbound", outTag);
                    inboundRules.put(rule);
                }
                idx++;
            }

            // DNS（sing-box 1.12+/1.14+ 新格式：多节点时每个节点独立 dns-remote-<i> 经对应 proxy-<i> 出站，杜绝跨账号 DNS 串流）
            JSONObject dns = new JSONObject();
            JSONArray dnsServers = new JSONArray();
            JSONArray dnsRules = new JSONArray();
            if (singleMode) {
                JSONObject remoteDns = new JSONObject();
                remoteDns.put("type", "udp");
                remoteDns.put("tag", "dns-remote");
                remoteDns.put("server", "1.1.1.1");
                remoteDns.put("detour", defaultProxyTag);
                dnsServers.put(remoteDns);
            } else {
                for (int i = 0; i < idx; i++) {
                    String dTag = "dns-remote-" + i;
                    JSONObject remoteDns = new JSONObject();
                    remoteDns.put("type", "udp");
                    remoteDns.put("tag", dTag);
                    remoteDns.put("server", "1.1.1.1");
                    remoteDns.put("detour", "proxy-" + i);
                    dnsServers.put(remoteDns);

                    JSONObject dRule = new JSONObject();
                    JSONArray inArr = new JSONArray();
                    inArr.put("mixed-" + i);
                    dRule.put("inbound", inArr);
                    dRule.put("server", dTag);
                    dnsRules.put(dRule);
                }
            }

            JSONObject directDns = new JSONObject();
            directDns.put("type", "udp");
            directDns.put("tag", "dns-direct");
            directDns.put("server", "223.5.5.5");
            dnsServers.put(directDns);
            dns.put("servers", dnsServers);
            if (dnsRules.length() > 0) {
                dns.put("rules", dnsRules);
            }
            dns.put("final", singleMode ? "dns-remote" : "dns-remote-0");
            dns.put("strategy", "prefer_ipv4");
            root.put("dns", dns);

            root.put("inbounds", inbounds);
            if (endpoints.length() > 0) {
                root.put("endpoints", endpoints);
            }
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

            for (int i = 0; i < inboundRules.length(); i++) {
                rules.put(inboundRules.get(i));
            }

            route.put("rules", rules);
            route.put("default_domain_resolver", "dns-direct");
            route.put("final", defaultProxyTag);
            root.put("route", route);

            return root.toString();
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to build sing-box config", e);
        }
    }
}
