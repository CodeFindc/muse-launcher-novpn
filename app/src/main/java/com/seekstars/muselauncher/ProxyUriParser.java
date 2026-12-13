package com.seekstars.muselauncher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 代理节点 URI 解析器与 sing-box outbound 转换器（纯 Java，可单元测试）。
 *
 * 支持：
 * - vless://（含 REALITY / TLS / xtls-rprx-vision / TCP / WS / gRPC / HTTP / HTTPUpgrade）
 * - trojan://（含 TLS / REALITY / WS / gRPC）
 * - ss://（SIP002 与传统 Base64）
 * - hysteria2:// 与 hy2://（含 obfs=salamander / TLS / SNI）
 * - vmess://（v2rayN Base64 JSON）
 * - tuic://
 * - singbox://<base64url(outboundJson)>#<name>（无损保留原生 sing-box 任意 outbound 协议）
 * - http:// / https:// / socks5:// / socks4://
 */
public final class ProxyUriParser {

    public static final String SCHEME_SINGBOX = "singbox://";

    private ProxyUriParser() {
    }

    /** 是否属于需要由内置 sing-box 本地桥接的协议。 */
    public static boolean isBridgeProtocol(String raw) {
        if (raw == null) return false;
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return lower.startsWith("vless://")
                || lower.startsWith("trojan://")
                || lower.startsWith("ss://")
                || lower.startsWith("hysteria2://")
                || lower.startsWith("hy2://")
                || lower.startsWith("vmess://")
                || lower.startsWith("tuic://")
                || lower.startsWith("anytls://")
                || lower.startsWith(SCHEME_SINGBOX);
    }

    /** 将原生 sing-box outbound JSON 编码为无损的 singbox:// URI。 */
    public static String encodeSingBoxOutboundUri(JSONObject outbound, String displayName) {
        String json = outbound.toString();
        String b64 = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(json.getBytes(StandardCharsets.UTF_8));
        String name = displayName == null ? "" : displayName.trim();
        if (name.isEmpty()) {
            return SCHEME_SINGBOX + b64;
        }
        return SCHEME_SINGBOX + b64 + "#" + urlEncode(name);
    }

    /** 从任意节点 URI 提取展示名（#fragment 或 vmess ps）；无备注时返回 null。 */
    public static String extractDisplayName(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        int hash = s.indexOf('#');
        if (hash >= 0 && hash + 1 < s.length()) {
            String frag = urlDecode(s.substring(hash + 1)).trim();
            if (!frag.isEmpty()) return frag;
        }
        if (s.toLowerCase(Locale.ROOT).startsWith("vmess://")) {
            try {
                String body = s.substring("vmess://".length());
                if (hash >= 0) body = s.substring("vmess://".length(), hash);
                JSONObject o = new JSONObject(decodeBase64String(body));
                String ps = o.optString("ps", "").trim();
                if (!ps.isEmpty()) return ps;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** 解析单条代理 URI 为 ProxyNode；格式非法或不支持返回 null。 */
    public static ProxyNode parseNode(String rawUri, String subscriptionId) {
        if (rawUri == null) return null;
        String s = rawUri.trim();
        if (s.isEmpty()) return null;
        String lower = s.toLowerCase(Locale.ROOT);
        try {
            if (lower.startsWith(SCHEME_SINGBOX)) {
                return parseSingBoxUri(s, subscriptionId);
            }
            if (lower.startsWith("vless://")) {
                return parseVlessNode(s, subscriptionId);
            }
            if (lower.startsWith("trojan://")) {
                return parseTrojanNode(s, subscriptionId);
            }
            if (lower.startsWith("ss://")) {
                return parseShadowsocksNode(s, subscriptionId);
            }
            if (lower.startsWith("hysteria2://") || lower.startsWith("hy2://")) {
                return parseHysteria2Node(s, subscriptionId);
            }
            if (lower.startsWith("vmess://")) {
                return parseVmessNode(s, subscriptionId);
            }
            if (lower.startsWith("tuic://")) {
                return parseTuicNode(s, subscriptionId);
            }
            if (lower.startsWith("anytls://")) {
                return parseAnyTlsNode(s, subscriptionId);
            }
            if (lower.startsWith("http://") || lower.startsWith("https://")
                    || lower.startsWith("socks5://") || lower.startsWith("socks4://")) {
                return parseStandardProxyNode(s, subscriptionId);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    /** 将支持的桥接协议 URI 转换为 sing-box outbound JSONObject（tag 固定为 "proxy"）。 */
    public static JSONObject toSingBoxOutbound(String rawUri) throws IllegalArgumentException {
        if (rawUri == null || rawUri.trim().isEmpty()) {
            throw new IllegalArgumentException("Empty proxy URI");
        }
        String s = rawUri.trim();
        String lower = s.toLowerCase(Locale.ROOT);
        try {
            if (lower.startsWith(SCHEME_SINGBOX)) {
                return decodeSingBoxOutbound(s);
            }
            if (lower.startsWith("vless://")) {
                return buildVlessOutbound(s);
            }
            if (lower.startsWith("trojan://")) {
                return buildTrojanOutbound(s);
            }
            if (lower.startsWith("ss://")) {
                return buildShadowsocksOutbound(s);
            }
            if (lower.startsWith("hysteria2://") || lower.startsWith("hy2://")) {
                return buildHysteria2Outbound(s);
            }
            if (lower.startsWith("vmess://")) {
                return buildVmessOutbound(s);
            }
            if (lower.startsWith("tuic://")) {
                return buildTuicOutbound(s);
            }
            if (lower.startsWith("anytls://")) {
                return buildAnyTlsOutbound(s);
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse proxy URI: " + e.getMessage(), e);
        }
        throw new IllegalArgumentException("Unsupported bridge protocol");
    }

    // ---------- singbox:// ----------

    private static ProxyNode parseSingBoxUri(String s, String subId) throws Exception {
        JSONObject out = decodeSingBoxOutbound(s);
        String type = out.optString("type", "").trim().toLowerCase(Locale.ROOT);
        if (type.isEmpty()) return null;
        String server = out.optString("server", "").trim();
        int port = out.optInt("server_port", 0);
        String name = extractDisplayName(s);
        if (name == null || name.isEmpty()) {
            name = out.optString("tag", "").trim();
        }
        if (name.isEmpty()) name = !server.isEmpty() ? server + ":" + port : type;
        return new ProxyNode(stableId(subId, s), subId, name, type, server, port, s);
    }

    private static JSONObject decodeSingBoxOutbound(String s) throws Exception {
        String body = s.substring(SCHEME_SINGBOX.length());
        int hash = body.indexOf('#');
        if (hash >= 0) body = body.substring(0, hash);
        String json = decodeBase64String(body);
        JSONObject out = new JSONObject(json);
        if (out.optString("type", "").trim().isEmpty()) {
            throw new IllegalArgumentException("Missing sing-box outbound type");
        }
        out.put("tag", "proxy");
        return out;
    }

    // ---------- vless:// ----------

    private static ProxyNode parseVlessNode(String s, String subId) throws Exception {
        ParsedUri u = splitUri(s);
        if (u.userInfo.isEmpty() || u.host.isEmpty() || u.port <= 0) return null;
        String name = u.fragment.isEmpty() ? u.host + ":" + u.port : u.fragment;
        return new ProxyNode(stableId(subId, s), subId, name, "vless", u.host, u.port, s);
    }

    private static JSONObject buildVlessOutbound(String s) throws Exception {
        ParsedUri u = splitUri(s);
        if (u.userInfo.isEmpty() || u.host.isEmpty() || u.port <= 0) {
            throw new IllegalArgumentException("Invalid VLESS URI");
        }
        JSONObject out = new JSONObject();
        out.put("type", "vless");
        out.put("tag", "proxy");
        out.put("server", u.host);
        out.put("server_port", u.port);
        out.put("uuid", urlDecode(u.userInfo));

        String flow = param(u.query, "flow", "");
        if (!flow.isEmpty()) {
            out.put("flow", flow);
        }
        String packetEncoding = param(u.query, "packetEncoding",
                param(u.query, "packet_encoding", "xudp"));
        if (!packetEncoding.isEmpty() && !"none".equalsIgnoreCase(packetEncoding)) {
            out.put("packet_encoding", packetEncoding);
        }

        String security = param(u.query, "security", "none").toLowerCase(Locale.ROOT);
        if ("tls".equals(security) || "reality".equals(security)) {
            out.put("tls", buildTlsObject(u, "reality".equals(security)));
        }

        JSONObject transport = buildTransportObject(u);
        if (transport != null) {
            out.put("transport", transport);
        }
        return out;
    }

    // ---------- trojan:// ----------

    private static ProxyNode parseTrojanNode(String s, String subId) throws Exception {
        ParsedUri u = splitUri(s);
        if (u.userInfo.isEmpty() || u.host.isEmpty() || u.port <= 0) return null;
        String name = u.fragment.isEmpty() ? u.host + ":" + u.port : u.fragment;
        return new ProxyNode(stableId(subId, s), subId, name, "trojan", u.host, u.port, s);
    }

    private static JSONObject buildTrojanOutbound(String s) throws Exception {
        ParsedUri u = splitUri(s);
        if (u.userInfo.isEmpty() || u.host.isEmpty() || u.port <= 0) {
            throw new IllegalArgumentException("Invalid Trojan URI");
        }
        JSONObject out = new JSONObject();
        out.put("type", "trojan");
        out.put("tag", "proxy");
        out.put("server", u.host);
        out.put("server_port", u.port);
        out.put("password", urlDecode(u.userInfo));

        String security = param(u.query, "security", "tls").toLowerCase(Locale.ROOT);
        if (!"none".equals(security)) {
            out.put("tls", buildTlsObject(u, "reality".equals(security)));
        }

        JSONObject transport = buildTransportObject(u);
        if (transport != null) {
            out.put("transport", transport);
        }
        return out;
    }

    // ---------- ss:// ----------

    private static ProxyNode parseShadowsocksNode(String s, String subId) throws Exception {
        SsParts p = parseSsParts(s);
        if (p == null) return null;
        String name = p.name.isEmpty() ? p.host + ":" + p.port : p.name;
        return new ProxyNode(stableId(subId, s), subId, name, "shadowsocks", p.host, p.port, s);
    }

    private static JSONObject buildShadowsocksOutbound(String s) throws Exception {
        SsParts p = parseSsParts(s);
        if (p == null) throw new IllegalArgumentException("Invalid Shadowsocks URI");
        JSONObject out = new JSONObject();
        out.put("type", "shadowsocks");
        out.put("tag", "proxy");
        out.put("server", p.host);
        out.put("server_port", p.port);
        out.put("method", p.method);
        out.put("password", p.password);
        return out;
    }

    private static final class SsParts {
        final String method;
        final String password;
        final String host;
        final int port;
        final String name;

        SsParts(String method, String password, String host, int port, String name) {
            this.method = method;
            this.password = password;
            this.host = host;
            this.port = port;
            this.name = name;
        }
    }

    private static SsParts parseSsParts(String s) {
        String body = s.substring("ss://".length());
        String name = "";
        int hash = body.indexOf('#');
        if (hash >= 0) {
            name = urlDecode(body.substring(hash + 1)).trim();
            body = body.substring(0, hash);
        }
        int q = body.indexOf('?');
        if (q >= 0) {
            body = body.substring(0, q);
        }
        String userPart;
        String hostPortPart;
        int at = body.lastIndexOf('@');
        if (at >= 0) {
            userPart = body.substring(0, at);
            hostPortPart = body.substring(at + 1);
            if (!userPart.contains(":")) {
                userPart = decodeBase64String(userPart);
            } else {
                userPart = urlDecode(userPart);
            }
        } else {
            String decoded = decodeBase64String(body);
            int dAt = decoded.lastIndexOf('@');
            if (dAt < 0) return null;
            userPart = decoded.substring(0, dAt);
            hostPortPart = decoded.substring(dAt + 1);
        }
        int colon = userPart.indexOf(':');
        if (colon <= 0) return null;
        String method = userPart.substring(0, colon);
        String password = userPart.substring(colon + 1);
        HostPort hp = parseHostPort(hostPortPart);
        if (hp == null) return null;
        return new SsParts(method, password, hp.host, hp.port, name);
    }

    // ---------- hysteria2:// & hy2:// ----------

    private static ProxyNode parseHysteria2Node(String s, String subId) throws Exception {
        ParsedUri u = splitUri(s);
        if (u.host.isEmpty() || u.port <= 0) return null;
        String name = u.fragment.isEmpty() ? u.host + ":" + u.port : u.fragment;
        return new ProxyNode(stableId(subId, s), subId, name, "hysteria2", u.host, u.port, s);
    }

    private static JSONObject buildHysteria2Outbound(String s) throws Exception {
        ParsedUri u = splitUri(s);
        if (u.host.isEmpty() || u.port <= 0) {
            throw new IllegalArgumentException("Invalid Hysteria2 URI");
        }
        JSONObject out = new JSONObject();
        out.put("type", "hysteria2");
        out.put("tag", "proxy");
        out.put("server", u.host);
        out.put("server_port", u.port);
        if (!u.userInfo.isEmpty()) {
            out.put("password", urlDecode(u.userInfo));
        }
        String obfs = param(u.query, "obfs", "");
        String obfsPassword = param(u.query, "obfs-password", "");
        if (!obfs.isEmpty() && !"none".equalsIgnoreCase(obfs)) {
            JSONObject obfsObj = new JSONObject();
            obfsObj.put("type", obfs);
            if (!obfsPassword.isEmpty()) obfsObj.put("password", obfsPassword);
            out.put("obfs", obfsObj);
        }
        JSONObject tls = new JSONObject();
        tls.put("enabled", true);
        String sni = param(u.query, "sni", u.host);
        if (!sni.isEmpty()) tls.put("server_name", sni);
        if (isTruthy(param(u.query, "insecure", param(u.query, "allowInsecure", "")))) {
            tls.put("insecure", true);
        }
        out.put("tls", tls);
        return out;
    }

    // ---------- vmess:// ----------

    private static ProxyNode parseVmessNode(String s, String subId) throws Exception {
        JSONObject o = decodeVmessJson(s);
        String host = o.optString("add", "").trim();
        int port = parseIntSafe(o.opt("port"));
        String uuid = o.optString("id", "").trim();
        if (host.isEmpty() || port <= 0 || uuid.isEmpty()) return null;
        String name = o.optString("ps", "").trim();
        if (name.isEmpty()) name = host + ":" + port;
        return new ProxyNode(stableId(subId, s), subId, name, "vmess", host, port, s);
    }

    private static JSONObject buildVmessOutbound(String s) throws Exception {
        JSONObject o = decodeVmessJson(s);
        String host = o.optString("add", "").trim();
        int port = parseIntSafe(o.opt("port"));
        String uuid = o.optString("id", "").trim();
        if (host.isEmpty() || port <= 0 || uuid.isEmpty()) {
            throw new IllegalArgumentException("Invalid VMess URI");
        }
        JSONObject out = new JSONObject();
        out.put("type", "vmess");
        out.put("tag", "proxy");
        out.put("server", host);
        out.put("server_port", port);
        out.put("uuid", uuid);
        out.put("security", o.optString("scy", "auto"));
        int aid = parseIntSafe(o.opt("aid"));
        if (aid > 0) out.put("alter_id", aid);

        String tlsMode = o.optString("tls", "").trim();
        if ("tls".equalsIgnoreCase(tlsMode)) {
            JSONObject tls = new JSONObject();
            tls.put("enabled", true);
            String sni = o.optString("sni", "").trim();
            if (sni.isEmpty()) sni = o.optString("host", "").trim();
            if (sni.isEmpty()) sni = host;
            tls.put("server_name", sni);
            String fp = o.optString("fp", "").trim();
            if (!fp.isEmpty()) {
                JSONObject utls = new JSONObject();
                utls.put("enabled", true);
                utls.put("fingerprint", fp);
                tls.put("utls", utls);
            }
            out.put("tls", tls);
        }

        String net = o.optString("net", "tcp").trim().toLowerCase(Locale.ROOT);
        String path = o.optString("path", "").trim();
        String hostHdr = o.optString("host", "").trim();
        if ("ws".equals(net)) {
            JSONObject tr = new JSONObject();
            tr.put("type", "ws");
            if (!path.isEmpty()) tr.put("path", path);
            if (!hostHdr.isEmpty()) {
                JSONObject hdrs = new JSONObject();
                hdrs.put("Host", hostHdr);
                tr.put("headers", hdrs);
            }
            out.put("transport", tr);
        } else if ("grpc".equals(net)) {
            JSONObject tr = new JSONObject();
            tr.put("type", "grpc");
            if (!path.isEmpty()) tr.put("service_name", path);
            out.put("transport", tr);
        } else if ("h2".equals(net) || "http".equals(net)) {
            JSONObject tr = new JSONObject();
            tr.put("type", "http");
            if (!path.isEmpty()) tr.put("path", path);
            if (!hostHdr.isEmpty()) {
                JSONArray hosts = new JSONArray();
                for (String h : hostHdr.split(",")) {
                    if (!h.trim().isEmpty()) hosts.put(h.trim());
                }
                if (hosts.length() > 0) tr.put("host", hosts);
            }
            out.put("transport", tr);
        }
        return out;
    }

    private static JSONObject decodeVmessJson(String s) throws Exception {
        String body = s.substring("vmess://".length());
        int hash = body.indexOf('#');
        if (hash >= 0) body = body.substring(0, hash);
        return new JSONObject(decodeBase64String(body));
    }

    // ---------- tuic:// ----------

    private static ProxyNode parseTuicNode(String s, String subId) throws Exception {
        ParsedUri u = splitUri(s);
        if (u.userInfo.isEmpty() || u.host.isEmpty() || u.port <= 0) return null;
        String name = u.fragment.isEmpty() ? u.host + ":" + u.port : u.fragment;
        return new ProxyNode(stableId(subId, s), subId, name, "tuic", u.host, u.port, s);
    }

    private static JSONObject buildTuicOutbound(String s) throws Exception {
        ParsedUri u = splitUri(s);
        if (u.userInfo.isEmpty() || u.host.isEmpty() || u.port <= 0) {
            throw new IllegalArgumentException("Invalid TUIC URI");
        }
        String decodedUser = urlDecode(u.userInfo);
        int colon = decodedUser.indexOf(':');
        String uuid = colon >= 0 ? decodedUser.substring(0, colon) : decodedUser;
        String password = colon >= 0 ? decodedUser.substring(colon + 1) : "";

        JSONObject out = new JSONObject();
        out.put("type", "tuic");
        out.put("tag", "proxy");
        out.put("server", u.host);
        out.put("server_port", u.port);
        out.put("uuid", uuid);
        if (!password.isEmpty()) out.put("password", password);
        String cc = param(u.query, "congestion_control", "bbr");
        if (!cc.isEmpty()) out.put("congestion_control", cc);
        String udpMode = param(u.query, "udp_relay_mode", "");
        if (!udpMode.isEmpty()) out.put("udp_relay_mode", udpMode);

        JSONObject tls = new JSONObject();
        tls.put("enabled", true);
        String sni = param(u.query, "sni", u.host);
        if (!sni.isEmpty()) tls.put("server_name", sni);
        String alpn = param(u.query, "alpn", "h3");
        if (!alpn.isEmpty()) {
            JSONArray arr = new JSONArray();
            for (String a : alpn.split(",")) {
                if (!a.trim().isEmpty()) arr.put(a.trim());
            }
            if (arr.length() > 0) tls.put("alpn", arr);
        }
        if (isTruthy(param(u.query, "allow_insecure", param(u.query, "insecure", "")))) {
            tls.put("insecure", true);
        }
        out.put("tls", tls);
        return out;
    }

    // ---------- anytls:// ----------

    private static ProxyNode parseAnyTlsNode(String s, String subId) throws Exception {
        ParsedUri u = splitUri(s);
        if (u.userInfo.isEmpty() || u.host.isEmpty() || u.port <= 0) return null;
        String name = u.fragment.isEmpty() ? u.host + ":" + u.port : u.fragment;
        return new ProxyNode(stableId(subId, s), subId, name, "anytls", u.host, u.port, s);
    }

    private static JSONObject buildAnyTlsOutbound(String s) throws Exception {
        ParsedUri u = splitUri(s);
        if (u.userInfo.isEmpty() || u.host.isEmpty() || u.port <= 0) {
            throw new IllegalArgumentException("Invalid AnyTLS URI");
        }
        JSONObject out = new JSONObject();
        out.put("type", "anytls");
        out.put("tag", "proxy");
        out.put("server", u.host);
        out.put("server_port", u.port);
        out.put("password", urlDecode(u.userInfo));
        out.put("tls", buildTlsObject(u, false));
        return out;
    }

    // ---------- http/https/socks ----------

    private static ProxyNode parseStandardProxyNode(String s, String subId) throws Exception {
        ParsedUri u = splitUri(s);
        if (u.host.isEmpty() || u.port <= 0) return null;
        String name = u.fragment.isEmpty() ? u.host + ":" + u.port : u.fragment;
        return new ProxyNode(stableId(subId, s), subId, name, u.scheme, u.host, u.port, s);
    }

    // ---------- TLS & Transport helpers ----------

    private static JSONObject buildTlsObject(ParsedUri u, boolean reality) throws Exception {
        JSONObject tls = new JSONObject();
        tls.put("enabled", true);
        String sni = param(u.query, "sni", param(u.query, "peer",
                param(u.query, "host", u.host)));
        if (!sni.isEmpty()) tls.put("server_name", sni);

        if (isTruthy(param(u.query, "allowInsecure", param(u.query, "insecure", "")))) {
            tls.put("insecure", true);
        }
        String alpn = param(u.query, "alpn", "");
        if (!alpn.isEmpty()) {
            JSONArray arr = new JSONArray();
            for (String item : alpn.split(",")) {
                String t = item.trim();
                if (!t.isEmpty()) arr.put(t);
            }
            if (arr.length() > 0) tls.put("alpn", arr);
        }
        String fp = param(u.query, "fp", reality ? "chrome" : "");
        if (!fp.isEmpty()) {
            JSONObject utls = new JSONObject();
            utls.put("enabled", true);
            utls.put("fingerprint", fp);
            tls.put("utls", utls);
        }
        if (reality) {
            String pbk = param(u.query, "pbk", "");
            if (pbk.isEmpty()) {
                throw new IllegalArgumentException("REALITY requires pbk (public_key)");
            }
            JSONObject r = new JSONObject();
            r.put("enabled", true);
            r.put("public_key", pbk);
            String sid = param(u.query, "sid", "");
            if (!sid.isEmpty()) r.put("short_id", sid);
            tls.put("reality", r);
        }
        return tls;
    }

    private static JSONObject buildTransportObject(ParsedUri u) throws Exception {
        String type = param(u.query, "type", "tcp").toLowerCase(Locale.ROOT);
        if ("tcp".equals(type) || "none".equals(type) || type.isEmpty()) {
            return null;
        }
        String path = param(u.query, "path", "");
        String host = param(u.query, "host", "");
        if ("ws".equals(type)) {
            JSONObject tr = new JSONObject();
            tr.put("type", "ws");
            if (!path.isEmpty()) {
                int edIdx = path.indexOf("?ed=");
                if (edIdx >= 0) {
                    String edStr = path.substring(edIdx + 4);
                    int amp = edStr.indexOf('&');
                    if (amp >= 0) edStr = edStr.substring(0, amp);
                    int ed = parseIntSafe(edStr);
                    path = path.substring(0, edIdx);
                    if (ed > 0) {
                        tr.put("max_early_data", ed);
                        tr.put("early_data_header_name", "Sec-WebSocket-Protocol");
                    }
                }
                tr.put("path", path.isEmpty() ? "/" : path);
            }
            if (!host.isEmpty()) {
                JSONObject hdrs = new JSONObject();
                hdrs.put("Host", host);
                tr.put("headers", hdrs);
            }
            return tr;
        }
        if ("grpc".equals(type)) {
            JSONObject tr = new JSONObject();
            tr.put("type", "grpc");
            String sn = param(u.query, "serviceName", path);
            if (!sn.isEmpty()) tr.put("service_name", sn);
            return tr;
        }
        if ("http".equals(type) || "h2".equals(type)) {
            JSONObject tr = new JSONObject();
            tr.put("type", "http");
            if (!path.isEmpty()) tr.put("path", path);
            if (!host.isEmpty()) {
                JSONArray arr = new JSONArray();
                for (String h : host.split(",")) {
                    if (!h.trim().isEmpty()) arr.put(h.trim());
                }
                if (arr.length() > 0) tr.put("host", arr);
            }
            return tr;
        }
        if ("httpupgrade".equals(type)) {
            JSONObject tr = new JSONObject();
            tr.put("type", "httpupgrade");
            if (!path.isEmpty()) tr.put("path", path);
            if (!host.isEmpty()) tr.put("host", host);
            return tr;
        }
        return null;
    }

    // ---------- Low-level URI & Base64 helpers ----------

    private static final class ParsedUri {
        final String scheme;
        final String userInfo;
        final String host;
        final int port;
        final Map<String, String> query;
        final String fragment;

        ParsedUri(String scheme, String userInfo, String host, int port,
                  Map<String, String> query, String fragment) {
            this.scheme = scheme;
            this.userInfo = userInfo;
            this.host = host;
            this.port = port;
            this.query = query;
            this.fragment = fragment;
        }
    }

    private static ParsedUri splitUri(String raw) {
        int schemeIdx = raw.indexOf("://");
        if (schemeIdx <= 0) throw new IllegalArgumentException("Missing scheme");
        String scheme = raw.substring(0, schemeIdx).toLowerCase(Locale.ROOT);
        String rest = raw.substring(schemeIdx + 3);

        String fragment = "";
        int hash = rest.indexOf('#');
        if (hash >= 0) {
            fragment = urlDecode(rest.substring(hash + 1)).trim();
            rest = rest.substring(0, hash);
        }

        Map<String, String> query = new HashMap<>();
        int q = rest.indexOf('?');
        if (q >= 0) {
            String qs = rest.substring(q + 1);
            rest = rest.substring(0, q);
            for (String pair : qs.split("&")) {
                if (pair.isEmpty()) continue;
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    String k = urlDecode(pair.substring(0, eq));
                    String v = urlDecode(pair.substring(eq + 1));
                    query.put(k, v);
                }
            }
        }

        // 去掉路径部分（如 vless://uuid@host:port/?...）
        int slash = rest.indexOf('/');
        if (slash >= 0) {
            rest = rest.substring(0, slash);
        }

        String userInfo = "";
        int at = rest.lastIndexOf('@');
        String authority;
        if (at >= 0) {
            userInfo = rest.substring(0, at);
            authority = rest.substring(at + 1);
        } else {
            authority = rest;
        }

        HostPort hp = parseHostPort(authority);
        if (hp == null) {
            // 尝试使用 java.net.URI 兜底
            URI u = URI.create(raw);
            if (u.getHost() != null && u.getPort() > 0) {
                hp = new HostPort(stripIpv6Brackets(u.getHost()), u.getPort());
            } else {
                throw new IllegalArgumentException("Invalid host:port");
            }
        }
        return new ParsedUri(scheme, userInfo, hp.host, hp.port, query, fragment);
    }

    static final class HostPort {
        final String host;
        final int port;

        HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }
    }

    static HostPort parseHostPort(String authority) {
        if (authority == null) return null;
        String s = authority.trim();
        if (s.isEmpty()) return null;
        String host;
        String portStr;
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close < 0 || close + 2 > s.length() || s.charAt(close + 1) != ':') return null;
            host = s.substring(1, close);
            portStr = s.substring(close + 2);
        } else {
            int colon = s.lastIndexOf(':');
            if (colon <= 0 || colon == s.length() - 1) return null;
            host = s.substring(0, colon);
            portStr = s.substring(colon + 1);
        }
        int port = parseIntSafe(portStr);
        if (host.isEmpty() || port <= 0 || port > 65535) return null;
        return new HostPort(host, port);
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String param(Map<String, String> q, String key, String fallback) {
        String v = q.get(key);
        return (v == null || v.isEmpty()) ? fallback : v;
    }

    private static boolean isTruthy(String v) {
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    static int parseIntSafe(Object obj) {
        if (obj instanceof Number) return ((Number) obj).intValue();
        if (obj == null) return -1;
        try {
            return Integer.parseInt(String.valueOf(obj).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    static String decodeBase64String(String raw) {
        String clean = raw.replaceAll("\\s+", "")
                .replace('-', '+')
                .replace('_', '/');
        int mod = clean.length() % 4;
        if (mod == 2) clean += "==";
        else if (mod == 3) clean += "=";
        byte[] bytes = Base64.getDecoder().decode(clean);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    static String urlDecode(String s) {
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s;
        }
    }

    static String stableId(String subId, String rawUri) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update((subId == null ? "" : subId).getBytes(StandardCharsets.UTF_8));
            md.update((byte) '|');
            md.update((rawUri == null ? "" : rawUri).getBytes(StandardCharsets.UTF_8));
            byte[] dig = md.digest();
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format(Locale.ROOT, "%02x", dig[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString((subId + "|" + rawUri).hashCode());
        }
    }
}
