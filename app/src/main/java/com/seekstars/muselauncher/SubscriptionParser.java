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

        // 2. Clash / Mihomo YAML 订阅
        if (looksLikeClashYaml(trimmed)) {
            ParseResult clash = tryParseClashYaml(trimmed, subscriptionId);
            if (clash != null && !clash.nodes.isEmpty()) return clash;
        }

        // 3. 纯文本多行 URI 或 Base64 编码 URI 列表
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
            JSONArray outbounds;
            if (json.startsWith("{")) {
                JSONObject root = new JSONObject(json);
                outbounds = root.optJSONArray("outbounds");
                if (outbounds == null) {
                    // 单条 outbound JSON
                    if (!root.optString("type", "").isEmpty()) {
                        outbounds = new JSONArray();
                        outbounds.put(root);
                    } else {
                        return null;
                    }
                }
            } else {
                outbounds = new JSONArray(json);
            }

            List<ProxyNode> nodes = new ArrayList<>();
            int skipped = 0;
            for (int i = 0; i < outbounds.length(); i++) {
                JSONObject obj = outbounds.optJSONObject(i);
                if (obj == null) {
                    skipped++;
                    continue;
                }
                String type = obj.optString("type", "").trim().toLowerCase(Locale.ROOT);
                if (type.isEmpty() || NON_NODE_SINGBOX_TYPES.contains(type)) {
                    continue;
                }
                String tag = obj.optString("tag", "").trim();
                String server = obj.optString("server", "").trim();
                int port = obj.optInt("server_port", 0);
                if (tag.isEmpty()) {
                    tag = !server.isEmpty() ? server + ":" + port : (type + "-" + (i + 1));
                }
                // 完整保留原 outbound JSON，仅归一化为 singbox:// URI
                JSONObject copy = new JSONObject(obj.toString());
                String rawUri = ProxyUriParser.encodeSingBoxOutboundUri(copy, tag);
                String id = ProxyUriParser.stableId(subId, rawUri);
                nodes.add(new ProxyNode(id, subId, tag, type, server, port, rawUri));
            }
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
                    while (i < lines.length) {
                        String subRaw = lines[i];
                        String subTrim = subRaw.trim();
                        if (subTrim.isEmpty() || subTrim.startsWith("#")) {
                            i++;
                            continue;
                        }
                        int subIndent = leadingSpaces(subRaw);
                        if (subIndent <= itemIndent) {
                            break;
                        }
                        if (currentNestedKey != null && subIndent > nestedIndent) {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> nested = (Map<String, Object>) map.get(currentNestedKey);
                            if (nested != null) {
                                if (subTrim.startsWith("- ")) {
                                    @SuppressWarnings("unchecked")
                                    List<String> list = (List<String>) nested.computeIfAbsent(
                                            "__list__", k -> new ArrayList<String>());
                                    list.add(unquote(subTrim.substring(2).trim()));
                                } else {
                                    putSimpleKv(nested, subTrim);
                                }
                            }
                            i++;
                            continue;
                        }
                        currentNestedKey = null;
                        nestedIndent = -1;
                        int colon = subTrim.indexOf(':');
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

    // ---------- 3. URI List ----------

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
