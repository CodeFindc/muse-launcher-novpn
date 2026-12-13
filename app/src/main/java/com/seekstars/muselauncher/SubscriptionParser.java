package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 多格式订阅解析器（纯 Java，可单元测试）。
 *
 * 自动识别以下 3 种格式：
 * 1. 原生 sing-box JSON 订阅（含 outbounds 数组或顶层 outbound 数组，完整保留全部 sing-box 协议与字段）；
 * 2. Clash / Mihomo YAML 订阅（轻量解析 proxies: 段，支持行内 flow map 与多行缩进块）；
 * 3. Base64 编码或纯文本多行分享链接（vless / trojan / ss / hy2 / vmess / tuic / http / socks5）。
 */
public final class SubscriptionParser {

    public static final String FORMAT_SINGBOX = "sing-box";
    public static final String FORMAT_CLASH = "clash";
    public static final String FORMAT_SURGE = "surge";
    public static final String FORMAT_QUANTUMULTX = "quantumultx";
    public static final String FORMAT_URI_LIST = "uri-list";
    public static final String FORMAT_UNKNOWN = "unknown";

    private static final Set<String> NON_NODE_SINGBOX_TYPES = new HashSet<>(Arrays.asList(
            "direct", "block", "dns", "selector", "urltest"
    ));

    private SubscriptionParser() {
    }

    public static final class ParseResult {
        public final String format;
        public final List<ProxyNode> nodes;
        public final int skippedCount;

        public ParseResult(String format, List<ProxyNode> nodes, int skippedCount) {
            this.format = format;
            this.nodes = nodes;
            this.skippedCount = skippedCount;
        }
    }

    public static ParseResult parse(String rawContent, String subscriptionId) {
        if (rawContent == null) return new ParseResult(FORMAT_UNKNOWN, new ArrayList<>(), 0);
        String trimmed = stripBom(rawContent).trim();
        if (trimmed.isEmpty()) return new ParseResult(FORMAT_UNKNOWN, new ArrayList<>(), 0);

        // 1. 原生 sing-box JSON 订阅
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            ParseResult sb = tryParseSingBoxJson(trimmed, subscriptionId);
            if (sb != null) return sb;
        }

        // 2. Clash / Mihomo / OpenClash / Stash YAML 订阅
        if (looksLikeClashYaml(trimmed)) {
            ParseResult clash = tryParseClashYaml(trimmed, subscriptionId);
            if (clash != null && !clash.nodes.isEmpty()) return clash;
        }

        // 3. Surge / Surfboard / Loon .conf 订阅（[Proxy] 段）
        if (looksLikeSurgeConf(trimmed)) {
            ParseResult surge = tryParseSurgeConf(trimmed, subscriptionId);
            if (surge != null && !surge.nodes.isEmpty()) return surge;
        }

        // 4. QuantumultX 订阅（[server_local] 或 shadowsocks=/trojan=/vmess=/vless= 行）
        if (looksLikeQuantumultX(trimmed)) {
            ParseResult qx = tryParseQuantumultX(trimmed, subscriptionId);
            if (qx != null && !qx.nodes.isEmpty()) return qx;
        }

        // 5. 纯文本多行 URI 或 Base64 编码 URI 列表
        String uriText = trimmed;
        if (!containsKnownUriScheme(trimmed)) {
            try {
                String decoded = ProxyUriParser.decodeBase64String(trimmed);
                if (containsKnownUriScheme(decoded)) {
                    uriText = decoded;
                } else if (decoded.trim().startsWith("{") || decoded.trim().startsWith("[")) {
                    ParseResult sb = tryParseSingBoxJson(decoded.trim(), subscriptionId);
                    if (sb != null) return sb;
                }
            } catch (Exception ignored) {
            }
        }
        return parseUriLines(uriText, subscriptionId);
    }

    // ---------- 1. sing-box JSON ----------

    private static ParseResult tryParseSingBoxJson(String json, String subId) {
        try {
            List<JSONObject> items = new ArrayList<>();
            if (json.startsWith("{")) {
                JSONObject root = new JSONObject(json);
                JSONArray outbounds = root.optJSONArray("outbounds");
                if (outbounds != null) {
                    for (int i = 0; i < outbounds.length(); i++) {
                        JSONObject o = outbounds.optJSONObject(i);
                        if (o != null) items.add(o);
                    }
                }
                // sing-box 1.11+/1.14+ 中 wireguard 等节点可能放在 endpoints 段
                JSONArray endpoints = root.optJSONArray("endpoints");
                if (endpoints != null) {
                    for (int i = 0; i < endpoints.length(); i++) {
                        JSONObject o = endpoints.optJSONObject(i);
                        if (o != null) items.add(o);
                    }
                }
                if (items.isEmpty() && !root.optString("type", "").isEmpty()) {
                    items.add(root);
                }
                if (items.isEmpty()) return null;
            } else {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) items.add(o);
                }
                if (items.isEmpty()) return null;
            }

            List<ProxyNode> nodes = new ArrayList<>();
            int skipped = 0;
            for (int i = 0; i < items.size(); i++) {
                JSONObject obj = items.get(i);
                String type = obj.optString("type", "").trim().toLowerCase(Locale.ROOT);
                if (type.isEmpty() || NON_NODE_SINGBOX_TYPES.contains(type)) {
                    continue;
                }
                String tag = obj.optString("tag", "").trim();
                String server = obj.optString("server", "").trim();
                int port = obj.optInt("server_port", 0);
                if (server.isEmpty() && "wireguard".equals(type)) {
                    JSONArray peers = obj.optJSONArray("peers");
                    if (peers != null && peers.length() > 0) {
                        JSONObject p0 = peers.optJSONObject(0);
                        if (p0 != null) {
                            server = p0.optString("address", p0.optString("server", "")).trim();
                            port = p0.optInt("port", p0.optInt("server_port", 0));
                        }
                    }
                }
                if (tag.isEmpty()) {
                    tag = !server.isEmpty() ? server + ":" + port : (type + "-" + (i + 1));
                }
                // 完整保留原 outbound/endpoint JSON；单节点运行时移除外部 detour 避免找不到目标 tag
                JSONObject copy = new JSONObject(obj.toString());
                copy.remove("detour");
                String rawUri = ProxyUriParser.encodeSingBoxOutboundUri(copy, tag);
                String id = ProxyUriParser.stableId(subId, rawUri);
                nodes.add(new ProxyNode(id, subId, tag, type, server, port, rawUri));
            }
            if (nodes.isEmpty()) return null;
            return new ParseResult(FORMAT_SINGBOX, nodes, skipped);
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- 2. Clash YAML ----------

    private static boolean looksLikeClashYaml(String text) {
        return text.contains("\nproxies:") || text.startsWith("proxies:");
    }

    private static ParseResult tryParseClashYaml(String yaml, String subId) {
        String[] lines = yaml.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        int proxiesLine = -1;
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (l.equals("proxies:") || l.startsWith("proxies: ")) {
                proxiesLine = i;
                break;
            }
        }
        if (proxiesLine < 0) return null;

        List<ProxyNode> nodes = new ArrayList<>();
        int skipped = 0;

        int i = proxiesLine + 1;
        while (i < lines.length) {
            String rawLine = lines[i];
            String trimmed = rawLine.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                i++;
                continue;
            }
            int indent = leadingSpaces(rawLine);
            // 到达同级新 section（如 proxy-groups: / rules:）
            if (indent == 0 && !trimmed.startsWith("-")) {
                break;
            }
            if (trimmed.startsWith("-")) {
                String afterDash = trimmed.substring(1).trim();
                if (afterDash.startsWith("{")) {
                    // 行内 flow map: - {name: ..., type: vless, ...}
                    StringBuilder flow = new StringBuilder(afterDash);
                    while (!flow.toString().trim().endsWith("}") && i + 1 < lines.length) {
                        i++;
                        flow.append(' ').append(lines[i].trim());
                    }
                    Map<String, Object> map = parseFlowMap(flow.toString().trim());
                    ProxyNode node = clashMapToNode(map, subId);
                    if (node != null) nodes.add(node);
                    else skipped++;
                    i++;
                } else {
                    // 多行缩进块
                    int itemIndent = indent;
                    Map<String, Object> map = new HashMap<>();
                    if (!afterDash.isEmpty()) {
                        putSimpleKv(map, afterDash);
                    }
                    i++;
                    String currentNestedKey = null;
                    int nestedIndent = -1;
                    String currentSubNestedKey = null;
                    int subNestedIndent = -1;
                    while (i < lines.length) {
                        String subRaw = lines[i];
                        String subTrim = stripInlineComment(subRaw).trim();
                        if (subTrim.isEmpty() || subTrim.startsWith("#")) {
                            i++;
                            continue;
                        }
                        int subIndent = leadingSpaces(subRaw);
                        if (subIndent <= itemIndent) {
                            break;
                        }
                        if (currentSubNestedKey != null && subIndent > subNestedIndent
                                && currentNestedKey != null) {
                            Map<String, Object> nested = mapOf(map.get(currentNestedKey));
                            Map<String, Object> subNested = nested != null ? mapOf(nested.get(currentSubNestedKey)) : null;
                            if (subNested != null) {
                                putSimpleKv(subNested, subTrim);
                            }
                            i++;
                            continue;
                        }
                        currentSubNestedKey = null;
                        subNestedIndent = -1;
                        if (currentNestedKey != null && subIndent > nestedIndent) {
                            Map<String, Object> nested = mapOf(map.get(currentNestedKey));
                            if (nested != null) {
                                if (subTrim.startsWith("- ")) {
                                    @SuppressWarnings("unchecked")
                                    List<String> list = (List<String>) nested.computeIfAbsent(
                                            "__list__", k -> new ArrayList<String>());
                                    list.add(unquote(subTrim.substring(2).trim()));
                                } else {
                                    int nc = findTopLevelColon(subTrim);
                                    if (nc > 0 && subTrim.substring(nc + 1).trim().isEmpty()) {
                                        String nk = unquote(subTrim.substring(0, nc).trim());
                                        nested.put(nk, new HashMap<String, Object>());
                                        currentSubNestedKey = nk;
                                        subNestedIndent = subIndent;
                                    } else {
                                        putSimpleKv(nested, subTrim);
                                    }
                                }
                            }
                            i++;
                            continue;
                        }
                        currentNestedKey = null;
                        nestedIndent = -1;
                        int colon = findTopLevelColon(subTrim);
                        if (colon > 0) {
                            String k = unquote(subTrim.substring(0, colon).trim());
                            String v = subTrim.substring(colon + 1).trim();
                            if (v.isEmpty()) {
                                map.put(k, new HashMap<String, Object>());
                                currentNestedKey = k;
                                nestedIndent = subIndent;
                            } else if (v.startsWith("{") && v.endsWith("}")) {
                                map.put(k, parseFlowMap(v));
                            } else if (v.startsWith("[") && v.endsWith("]")) {
                                map.put(k, parseFlowList(v));
                            } else {
                                map.put(k, unquote(v));
                            }
                        }
                        i++;
                    }
                    ProxyNode node = clashMapToNode(map, subId);
                    if (node != null) nodes.add(node);
                    else skipped++;
                }
            } else {
                i++;
            }
        }
        return new ParseResult(FORMAT_CLASH, nodes, skipped);
    }

    @SuppressWarnings("unchecked")
    private static ProxyNode clashMapToNode(Map<String, Object> m, String subId) {
        if (m == null || m.isEmpty()) return null;
        String type = str(m, "type").toLowerCase(Locale.ROOT);
        String server = str(m, "server");
        int port = ProxyUriParser.parseIntSafe(m.get("port"));
        String name = str(m, "name");
        if (type.isEmpty() || server.isEmpty() || port <= 0) return null;
        if (name.isEmpty()) name = server + ":" + port;

        try {
            if ("http".equals(type) || "socks5".equals(type)) {
                String scheme = "http".equals(type) && bool(m, "tls") ? "https" : type;
                String user = str(m, "username");
                String pass = str(m, "password");
                String auth = !user.isEmpty()
                        ? ProxyUriParser.urlEncode(user) + ":" + ProxyUriParser.urlEncode(pass) + "@"
                        : "";
                String uri = scheme + "://" + auth + server + ":" + port
                        + "#" + ProxyUriParser.urlEncode(name);
                return new ProxyNode(ProxyUriParser.stableId(subId, uri), subId, name, scheme, server, port, uri);
            }

            JSONObject out = new JSONObject();
            out.put("tag", "proxy");
            out.put("server", server);
            out.put("server_port", port);

            String normProtocol;
            if ("vless".equals(type)) {
                normProtocol = "vless";
                String uuid = str(m, "uuid");
                if (uuid.isEmpty()) return null;
                out.put("type", "vless");
                out.put("uuid", uuid);
                String flow = str(m, "flow");
                if (!flow.isEmpty()) out.put("flow", flow);
                out.put("packet_encoding", "xudp");
                applyClashTlsAndTransport(m, out, false);
            } else if ("trojan".equals(type)) {
                normProtocol = "trojan";
                String password = str(m, "password");
                if (password.isEmpty()) return null;
                out.put("type", "trojan");
                out.put("password", password);
                applyClashTlsAndTransport(m, out, true);
            } else if ("ss".equals(type) || "shadowsocks".equals(type)) {
                normProtocol = "shadowsocks";
                String cipher = str(m, "cipher");
                String password = str(m, "password");
                if (cipher.isEmpty() || password.isEmpty()) return null;
                out.put("type", "shadowsocks");
                out.put("method", cipher);
                out.put("password", password);
            } else if ("vmess".equals(type)) {
                normProtocol = "vmess";
                String uuid = str(m, "uuid");
                if (uuid.isEmpty()) return null;
                out.put("type", "vmess");
                out.put("uuid", uuid);
                String cipher = str(m, "cipher");
                out.put("security", cipher.isEmpty() ? "auto" : cipher);
                int aid = ProxyUriParser.parseIntSafe(m.get("alterId"));
                if (aid > 0) out.put("alter_id", aid);
                applyClashTlsAndTransport(m, out, false);
            } else if ("hysteria2".equals(type)) {
                normProtocol = "hysteria2";
                out.put("type", "hysteria2");
                String password = str(m, "password");
                if (!password.isEmpty()) out.put("password", password);
                String obfs = str(m, "obfs");
                if (!obfs.isEmpty() && !"none".equalsIgnoreCase(obfs)) {
                    JSONObject obfsObj = new JSONObject();
                    obfsObj.put("type", obfs);
                    String obfsPwd = str(m, "obfs-password");
                    if (!obfsPwd.isEmpty()) obfsObj.put("password", obfsPwd);
                    out.put("obfs", obfsObj);
                }
                applyClashTlsAndTransport(m, out, true);
            } else if ("tuic".equals(type)) {
                normProtocol = "tuic";
                out.put("type", "tuic");
                String uuid = str(m, "uuid");
                String password = str(m, "password");
                if (uuid.isEmpty()) return null;
                out.put("uuid", uuid);
                if (!password.isEmpty()) out.put("password", password);
                String cc = str(m, "congestion-controller");
                if (!cc.isEmpty()) out.put("congestion_control", cc);
                applyClashTlsAndTransport(m, out, true);
            } else if ("anytls".equals(type)) {
                normProtocol = "anytls";
                String password = str(m, "password");
                if (password.isEmpty()) return null;
                out.put("type", "anytls");
                out.put("password", password);
                applyClashTlsAndTransport(m, out, true);
            } else if ("wireguard".equals(type)) {
                normProtocol = "wireguard";
                String priv = str(m, "private-key");
                String pub = str(m, "public-key");
                if (priv.isEmpty() || pub.isEmpty()) return null;
                out.put("type", "wireguard");
                out.put("private_key", priv);
                String ip = str(m, "ip");
                if (!ip.isEmpty()) {
                    JSONArray addrs = new JSONArray();
                    addrs.put(ip.contains("/") ? ip : ip + "/32");
                    out.put("address", addrs);
                }
                JSONObject peer = new JSONObject();
                peer.put("address", server);
                peer.put("port", port);
                peer.put("public_key", pub);
                JSONArray peers = new JSONArray();
                peers.put(peer);
                out.put("peers", peers);
                out.remove("server");
                out.remove("server_port");
            } else {
                return null;
            }

            String rawUri = ProxyUriParser.encodeSingBoxOutboundUri(out, name);
            return new ProxyNode(ProxyUriParser.stableId(subId, rawUri), subId, name, normProtocol, server, port, rawUri);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static void applyClashTlsAndTransport(Map<String, Object> m, JSONObject out, boolean defaultTls)
            throws Exception {
        Map<String, Object> realityOpts = mapOf(m.get("reality-opts"));
        boolean tlsEnabled = defaultTls || bool(m, "tls") || (realityOpts != null && !realityOpts.isEmpty());
        if (tlsEnabled) {
            JSONObject tls = new JSONObject();
            tls.put("enabled", true);
            String sni = str(m, "servername");
            if (sni.isEmpty()) sni = str(m, "sni");
            if (sni.isEmpty()) sni = str(m, "server");
            if (!sni.isEmpty()) tls.put("server_name", sni);
            if (bool(m, "skip-cert-verify")) tls.put("insecure", true);
            String fp = str(m, "client-fingerprint");
            if (fp.isEmpty() && realityOpts != null && !realityOpts.isEmpty()) fp = "chrome";
            if (!fp.isEmpty()) {
                JSONObject utls = new JSONObject();
                utls.put("enabled", true);
                utls.put("fingerprint", fp);
                tls.put("utls", utls);
            }
            if (realityOpts != null && !realityOpts.isEmpty()) {
                String pbk = str(realityOpts, "public-key");
                if (!pbk.isEmpty()) {
                    JSONObject r = new JSONObject();
                    r.put("enabled", true);
                    r.put("public_key", pbk);
                    String sid = str(realityOpts, "short-id");
                    if (!sid.isEmpty()) r.put("short_id", sid);
                    tls.put("reality", r);
                }
            }
            out.put("tls", tls);
        }

        String network = str(m, "network").toLowerCase(Locale.ROOT);
        if ("ws".equals(network)) {
            JSONObject tr = new JSONObject();
            tr.put("type", "ws");
            Map<String, Object> wsOpts = mapOf(m.get("ws-opts"));
            if (wsOpts != null) {
                String path = str(wsOpts, "path");
                if (!path.isEmpty()) tr.put("path", path);
                Map<String, Object> headers = mapOf(wsOpts.get("headers"));
                if (headers != null && !headers.isEmpty()) {
                    JSONObject hdrs = new JSONObject();
                    for (Map.Entry<String, Object> e : headers.entrySet()) {
                        hdrs.put(e.getKey(), String.valueOf(e.getValue()));
                    }
                    tr.put("headers", hdrs);
                }
            }
            out.put("transport", tr);
        } else if ("grpc".equals(network)) {
            JSONObject tr = new JSONObject();
            tr.put("type", "grpc");
            Map<String, Object> grpcOpts = mapOf(m.get("grpc-opts"));
            if (grpcOpts != null) {
                String sn = str(grpcOpts, "grpc-service-name");
                if (!sn.isEmpty()) tr.put("service_name", sn);
            }
            out.put("transport", tr);
        }
    }

    // ---------- 3. Surge / Surfboard / Loon .conf ----------

    private static boolean looksLikeSurgeConf(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("[proxy]");
    }

    private static ParseResult tryParseSurgeConf(String conf, String subId) {
        String[] lines = conf.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        boolean inProxySection = false;
        List<ProxyNode> nodes = new ArrayList<>();
        int skipped = 0;

        for (String raw : lines) {
            String l = stripInlineComment(raw).trim();
            if (l.isEmpty() || l.startsWith("#") || l.startsWith(";")) continue;
            if (l.startsWith("[") && l.endsWith("]")) {
                inProxySection = "[proxy]".equalsIgnoreCase(l);
                continue;
            }
            if (!inProxySection) continue;
            int eq = l.indexOf('=');
            if (eq <= 0) continue;
            String name = l.substring(0, eq).trim();
            String rhs = l.substring(eq + 1).trim();
            List<String> parts = splitTopLevel(rhs, ',');
            if (parts.isEmpty()) continue;
            String type = parts.get(0).trim().toLowerCase(Locale.ROOT);
            if ("direct".equals(type) || "reject".equals(type) || "reject-tinygif".equals(type)
                    || "reject-drop".equals(type)) {
                continue;
            }
            if (parts.size() < 3) {
                skipped++;
                continue;
            }
            String server = parts.get(1).trim();
            int port = ProxyUriParser.parseIntSafe(parts.get(2).trim());
            if (server.isEmpty() || port <= 0) {
                skipped++;
                continue;
            }
            Map<String, String> kv = new HashMap<>();
            for (int j = 3; j < parts.size(); j++) {
                String p = parts.get(j).trim();
                int peq = p.indexOf('=');
                if (peq > 0) {
                    kv.put(p.substring(0, peq).trim().toLowerCase(Locale.ROOT),
                            unquote(p.substring(peq + 1).trim()));
                } else if (!p.isEmpty() && j == 3 && !kv.containsKey("username")) {
                    kv.put("_pos3", unquote(p));
                } else if (!p.isEmpty() && j == 4 && !kv.containsKey("password")) {
                    kv.put("_pos4", unquote(p));
                }
            }
            ProxyNode node = buildConfProxyNode(name, type, server, port, kv, subId);
            if (node != null) nodes.add(node);
            else skipped++;
        }
        return new ParseResult(FORMAT_SURGE, nodes, skipped);
    }

    // ---------- 4. QuantumultX ----------

    private static boolean looksLikeQuantumultX(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("[server_local]")
                || lower.contains("shadowsocks=")
                || lower.contains("trojan=")
                || lower.contains("vmess=")
                || lower.contains("vless=");
    }

    private static ParseResult tryParseQuantumultX(String text, String subId) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        boolean hasSections = text.toLowerCase(Locale.ROOT).contains("[server_local]");
        boolean inServerSection = !hasSections;
        List<ProxyNode> nodes = new ArrayList<>();
        int skipped = 0;

        for (String raw : lines) {
            String l = stripInlineComment(raw).trim();
            if (l.isEmpty() || l.startsWith("#") || l.startsWith(";")) continue;
            if (l.startsWith("[") && l.endsWith("]")) {
                inServerSection = "[server_local]".equalsIgnoreCase(l);
                continue;
            }
            if (!inServerSection) continue;
            int eq = l.indexOf('=');
            if (eq <= 0) continue;
            String type = l.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            if (!("shadowsocks".equals(type) || "trojan".equals(type) || "vmess".equals(type)
                    || "vless".equals(type) || "http".equals(type) || "socks5".equals(type))) {
                continue;
            }
            List<String> parts = splitTopLevel(l.substring(eq + 1).trim(), ',');
            if (parts.isEmpty()) {
                skipped++;
                continue;
            }
            ProxyUriParser.HostPort hp = ProxyUriParser.parseHostPort(parts.get(0).trim());
            if (hp == null) {
                skipped++;
                continue;
            }
            Map<String, String> kv = new HashMap<>();
            for (int j = 1; j < parts.size(); j++) {
                String p = parts.get(j).trim();
                int peq = p.indexOf('=');
                if (peq > 0) {
                    kv.put(p.substring(0, peq).trim().toLowerCase(Locale.ROOT),
                            unquote(p.substring(peq + 1).trim()));
                }
            }
            String name = kv.getOrDefault("tag", hp.host + ":" + hp.port);
            // 归一化 QuantumultX 特有键名到通用字段
            if (kv.containsKey("tls-host") && !kv.containsKey("sni")) kv.put("sni", kv.get("tls-host"));
            if (kv.containsKey("obfs-host") && !kv.containsKey("sni")) kv.put("sni", kv.get("obfs-host"));
            if ("true".equalsIgnoreCase(kv.get("over-tls")) || "wss".equalsIgnoreCase(kv.get("obfs"))) {
                kv.put("tls", "true");
            }
            if ("ws".equalsIgnoreCase(kv.get("obfs")) || "wss".equalsIgnoreCase(kv.get("obfs"))) {
                kv.put("ws", "true");
                if (kv.containsKey("obfs-uri")) kv.put("ws-path", kv.get("obfs-uri"));
                if (kv.containsKey("obfs-host")) kv.put("ws-host", kv.get("obfs-host"));
            }
            if ("false".equalsIgnoreCase(kv.get("tls-verification"))) {
                kv.put("skip-cert-verify", "true");
            }
            if ("vmess".equals(type) || "vless".equals(type)) {
                if (kv.containsKey("password") && !kv.containsKey("username")) {
                    kv.put("username", kv.get("password"));
                }
            }
            ProxyNode node = buildConfProxyNode(name, type, hp.host, hp.port, kv, subId);
            if (node != null) nodes.add(node);
            else skipped++;
        }
        return new ParseResult(FORMAT_QUANTUMULTX, nodes, skipped);
    }

    private static ProxyNode buildConfProxyNode(String name, String type, String server, int port,
                                                Map<String, String> kv, String subId) {
        try {
            if ("http".equals(type) || "https".equals(type) || "socks5".equals(type) || "socks5-tls".equals(type)) {
                boolean isTls = "https".equals(type) || "socks5-tls".equals(type)
                        || "true".equalsIgnoreCase(kv.get("tls"));
                String scheme = type.startsWith("socks5") ? "socks5" : (isTls ? "https" : "http");
                String user = kv.getOrDefault("username", kv.getOrDefault("_pos3", ""));
                String pass = kv.getOrDefault("password", kv.getOrDefault("_pos4", ""));
                String auth = !user.isEmpty()
                        ? ProxyUriParser.urlEncode(user) + ":" + ProxyUriParser.urlEncode(pass) + "@"
                        : "";
                String uri = scheme + "://" + auth + server + ":" + port + "#" + ProxyUriParser.urlEncode(name);
                return new ProxyNode(ProxyUriParser.stableId(subId, uri), subId, name, scheme, server, port, uri);
            }

            JSONObject out = new JSONObject();
            out.put("tag", "proxy");
            out.put("server", server);
            out.put("server_port", port);
            String normProtocol;

            if ("ss".equals(type) || "shadowsocks".equals(type)) {
                normProtocol = "shadowsocks";
                String method = kv.getOrDefault("encrypt-method", kv.getOrDefault("method", ""));
                String password = kv.getOrDefault("password", "");
                if (method.isEmpty() || password.isEmpty()) return null;
                out.put("type", "shadowsocks");
                out.put("method", method);
                out.put("password", password);
            } else if ("trojan".equals(type)) {
                normProtocol = "trojan";
                String password = kv.getOrDefault("password", "");
                if (password.isEmpty()) return null;
                out.put("type", "trojan");
                out.put("password", password);
                applyConfTlsAndWs(kv, out, server, true);
            } else if ("vmess".equals(type)) {
                normProtocol = "vmess";
                String uuid = kv.getOrDefault("username", kv.getOrDefault("uuid", ""));
                if (uuid.isEmpty()) return null;
                out.put("type", "vmess");
                out.put("uuid", uuid);
                String sec = kv.getOrDefault("method", "auto");
                out.put("security", "none".equalsIgnoreCase(sec) ? "auto" : sec);
                applyConfTlsAndWs(kv, out, server, false);
            } else if ("vless".equals(type)) {
                normProtocol = "vless";
                String uuid = kv.getOrDefault("username", kv.getOrDefault("uuid", ""));
                if (uuid.isEmpty()) return null;
                out.put("type", "vless");
                out.put("uuid", uuid);
                out.put("packet_encoding", "xudp");
                applyConfTlsAndWs(kv, out, server, false);
            } else if ("hysteria2".equals(type)) {
                normProtocol = "hysteria2";
                out.put("type", "hysteria2");
                String password = kv.getOrDefault("password", "");
                if (!password.isEmpty()) out.put("password", password);
                applyConfTlsAndWs(kv, out, server, true);
            } else {
                return null;
            }

            String rawUri = ProxyUriParser.encodeSingBoxOutboundUri(out, name);
            return new ProxyNode(ProxyUriParser.stableId(subId, rawUri), subId, name, normProtocol, server, port, rawUri);
        } catch (Exception e) {
            return null;
        }
    }

    private static void applyConfTlsAndWs(Map<String, String> kv, JSONObject out, String server, boolean defaultTls)
            throws Exception {
        boolean tlsOn = defaultTls || "true".equalsIgnoreCase(kv.get("tls"));
        if (tlsOn) {
            JSONObject tls = new JSONObject();
            tls.put("enabled", true);
            String sni = kv.getOrDefault("sni", "");
            if (sni.isEmpty()) sni = kv.getOrDefault("ws-host", server);
            if (!sni.isEmpty()) tls.put("server_name", sni);
            if ("true".equalsIgnoreCase(kv.get("skip-cert-verify"))) tls.put("insecure", true);
            out.put("tls", tls);
        }
        if ("true".equalsIgnoreCase(kv.get("ws"))) {
            JSONObject tr = new JSONObject();
            tr.put("type", "ws");
            String path = kv.getOrDefault("ws-path", "/");
            if (!path.isEmpty()) tr.put("path", path);
            String wsHost = kv.getOrDefault("ws-host", "");
            if (wsHost.isEmpty()) {
                String hdr = kv.getOrDefault("ws-headers", "");
                int colon = hdr.indexOf(':');
                if (colon > 0 && "host".equalsIgnoreCase(hdr.substring(0, colon).trim())) {
                    wsHost = hdr.substring(colon + 1).trim();
                }
            }
            if (!wsHost.isEmpty()) {
                JSONObject hdrs = new JSONObject();
                hdrs.put("Host", wsHost);
                tr.put("headers", hdrs);
            }
            out.put("transport", tr);
        }
    }

    /** 去除引号外的行内 # 注释，避免 port: 443 # comment 解析失败。 */
    private static String stripInlineComment(String line) {
        if (line == null) return "";
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < line.length()) i++;
                else if (c == quote) quote = 0;
            } else {
                if (c == '\'' || c == '"') quote = c;
                else if (c == '#' && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                    return line.substring(0, i);
                }
            }
        }
        return line;
    }

    // ---------- 5. URI List ----------

    private static ParseResult parseUriLines(String text, String subId) {
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        List<ProxyNode> nodes = new ArrayList<>();
        int skipped = 0;
        for (String line : lines) {
            String l = line.trim();
            if (l.isEmpty() || l.startsWith("#") || l.startsWith("//")) continue;
            ProxyNode node = ProxyUriParser.parseNode(l, subId);
            if (node != null) nodes.add(node);
            else skipped++;
        }
        return new ParseResult(FORMAT_URI_LIST, nodes, skipped);
    }

    private static boolean containsKnownUriScheme(String s) {
        String lower = s.toLowerCase(Locale.ROOT);
        return lower.contains("vless://")
                || lower.contains("trojan://")
                || lower.contains("ss://")
                || lower.contains("hysteria2://")
                || lower.contains("hy2://")
                || lower.contains("vmess://")
                || lower.contains("tuic://")
                || lower.contains("anytls://")
                || lower.contains("singbox://")
                || lower.contains("socks5://")
                || lower.contains("http://")
                || lower.contains("https://");
    }

    // ---------- Lightweight YAML flow helpers ----------

    private static Map<String, Object> parseFlowMap(String s) {
        Map<String, Object> map = new HashMap<>();
        if (s == null || !s.startsWith("{") || !s.endsWith("}")) return map;
        String inner = s.substring(1, s.length() - 1).trim();
        if (inner.isEmpty()) return map;
        List<String> entries = splitTopLevel(inner, ',');
        for (String entry : entries) {
            int colon = findTopLevelColon(entry);
            if (colon <= 0) continue;
            String k = unquote(entry.substring(0, colon).trim());
            String v = entry.substring(colon + 1).trim();
            if (v.startsWith("{") && v.endsWith("}")) {
                map.put(k, parseFlowMap(v));
            } else if (v.startsWith("[") && v.endsWith("]")) {
                map.put(k, parseFlowList(v));
            } else {
                map.put(k, unquote(v));
            }
        }
        return map;
    }

    private static List<String> parseFlowList(String s) {
        List<String> out = new ArrayList<>();
        if (s == null || !s.startsWith("[") || !s.endsWith("]")) return out;
        String inner = s.substring(1, s.length() - 1).trim();
        if (inner.isEmpty()) return out;
        for (String part : splitTopLevel(inner, ',')) {
            String t = unquote(part.trim());
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static List<String> splitTopLevel(String s, char sep) {
        List<String> out = new ArrayList<>();
        int depthBrace = 0;
        int depthBracket = 0;
        char quote = 0;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < s.length()) {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '\'' || c == '"') quote = c;
            else if (c == '{') depthBrace++;
            else if (c == '}') depthBrace--;
            else if (c == '[') depthBracket++;
            else if (c == ']') depthBracket--;
            else if (c == sep && depthBrace == 0 && depthBracket == 0) {
                out.add(s.substring(start, i));
                start = i + 1;
            }
        }
        out.add(s.substring(start));
        return out;
    }

    private static int findTopLevelColon(String s) {
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < s.length()) i++;
                else if (c == quote) quote = 0;
                continue;
            }
            if (c == '\'' || c == '"') quote = c;
            else if (c == ':') return i;
        }
        return -1;
    }

    private static void putSimpleKv(Map<String, Object> map, String line) {
        int colon = findTopLevelColon(line);
        if (colon <= 0) return;
        String k = unquote(line.substring(0, colon).trim());
        String v = line.substring(colon + 1).trim();
        if (v.startsWith("{") && v.endsWith("}")) {
            map.put(k, parseFlowMap(v));
        } else if (v.startsWith("[") && v.endsWith("]")) {
            map.put(k, parseFlowList(v));
        } else {
            map.put(k, unquote(v));
        }
    }

    private static int leadingSpaces(String s) {
        int n = 0;
        while (n < s.length() && (s.charAt(n) == ' ' || s.charAt(n) == '\t')) n++;
        return n;
    }

    private static String unquote(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() >= 2 && ((t.startsWith("\"") && t.endsWith("\""))
                || (t.startsWith("'") && t.endsWith("'")))) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }

    private static String stripBom(String s) {
        return (!s.isEmpty() && s.charAt(0) == '\uFEFF') ? s.substring(1) : s;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    private static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? "" : String.valueOf(v).trim();
    }

    private static boolean bool(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof Boolean) return (Boolean) v;
        return v != null && "true".equalsIgnoreCase(String.valueOf(v).trim());
    }
}
