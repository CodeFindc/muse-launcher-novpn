package com.seekstars.muselauncher;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 纯 Java 本地 TCP TURN 服务器（RFC 5766 / RFC 5389）+ SOCKS5 UDP Associate（RFC 1928）中继：
 *
 * 无需 Android VpnService / TUN / Root，即可让 WebView 内 Muse 语音电话（WebRTC）
 * 经本机 127.0.0.1 零丢包 TCP 接入，再由内置 sing-box（mixed inbound）以真 UDP
 * 经账号独立代理节点发往 Muse/LiveKit SFU，解决无 VPN 模式下语音电话卡顿问题。
 */
public final class LocalTurnProxyServer {

    public static final class Socks5Upstream {
        public final String host;
        public final int port;
        public final String username;
        public final String password;

        public Socks5Upstream(String host, int port, String username, String password) {
            this.host = host;
            this.port = port;
            this.username = username == null ? "" : username;
            this.password = password == null ? "" : password;
        }
    }

    public interface UpstreamResolver {
        Socks5Upstream resolve(long accountId);
    }

    private static final int STUN_MAGIC = 0x2112A442;
    private static final byte[] MAGIC_BYTES = new byte[]{0x21, 0x12, (byte) 0xA4, 0x42};
    private static final int FINGERPRINT_XOR = 0x5354554E;

    private static final int MSG_BINDING_REQ = 0x0001;
    private static final int MSG_BINDING_OK = 0x0101;
    private static final int MSG_ALLOCATE_REQ = 0x0003;
    private static final int MSG_ALLOCATE_OK = 0x0103;
    private static final int MSG_ALLOCATE_ERR = 0x0113;
    private static final int MSG_REFRESH_REQ = 0x0004;
    private static final int MSG_REFRESH_OK = 0x0104;
    private static final int MSG_REFRESH_ERR = 0x0114;
    private static final int MSG_CREATE_PERM_REQ = 0x0008;
    private static final int MSG_CREATE_PERM_OK = 0x0108;
    private static final int MSG_CREATE_PERM_ERR = 0x0118;
    private static final int MSG_CHANNEL_BIND_REQ = 0x0009;
    private static final int MSG_CHANNEL_BIND_OK = 0x0109;
    private static final int MSG_CHANNEL_BIND_ERR = 0x0119;
    private static final int MSG_SEND_IND = 0x0016;
    private static final int MSG_DATA_IND = 0x0017;

    private static final int ATTR_USERNAME = 0x0006;
    private static final int ATTR_MESSAGE_INTEGRITY = 0x0008;
    private static final int ATTR_ERROR_CODE = 0x0009;
    private static final int ATTR_CHANNEL_NUMBER = 0x000C;
    private static final int ATTR_LIFETIME = 0x000D;
    private static final int ATTR_XOR_PEER_ADDRESS = 0x0012;
    private static final int ATTR_DATA = 0x0013;
    private static final int ATTR_REALM = 0x0014;
    private static final int ATTR_NONCE = 0x0015;
    private static final int ATTR_XOR_RELAYED_ADDRESS = 0x0016;
    private static final int ATTR_XOR_MAPPED_ADDRESS = 0x0020;
    private static final int ATTR_FINGERPRINT = 0x8028;

    private static final String REALM = "muse.local";
    private static final int DEFAULT_LIFETIME_SEC = 600;

    private static final SecureRandom RNG = new SecureRandom();
    private static volatile LocalTurnProxyServer INSTANCE;

    private final String userPrefix;
    private final String password;
    private final String nonce;
    private volatile UpstreamResolver resolver;
    /** 默认严禁向私有/回环/局域网目标 IP 建权限或转发，防止经 sing-box direct 规则探测本机局域网；仅单元测试可开启 */
    private volatile boolean allowPrivatePeers = false;

    private ServerSocket serverSocket;
    private volatile int listenPort = -1;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ExecutorService pool;
    private final Set<TurnClientSession> activeSessions = Collections.newSetFromMap(new ConcurrentHashMap<>());

    public static LocalTurnProxyServer getInstance() {
        if (INSTANCE == null) {
            synchronized (LocalTurnProxyServer.class) {
                if (INSTANCE == null) {
                    INSTANCE = new LocalTurnProxyServer();
                }
            }
        }
        return INSTANCE;
    }

    public LocalTurnProxyServer() {
        this.userPrefix = randomHex(12);
        this.password = randomHex(16);
        this.nonce = randomHex(16);
    }

    public void setUpstreamResolver(UpstreamResolver resolver) {
        this.resolver = resolver;
    }

    private static final class CachedExitIp {
        final byte[] ipv4;
        final long expireAtMs;

        CachedExitIp(byte[] ipv4, long expireAtMs) {
            this.ipv4 = ipv4;
            this.expireAtMs = expireAtMs;
        }
    }

    private static final long EXIT_IP_CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final int STUN_PROBE_TIMEOUT_MS = 650;
    private static final InetSocketAddress[] DEFAULT_STUN_PROBES = buildDefaultStunProbes();

    private static InetSocketAddress[] buildDefaultStunProbes() {
        try {
            return new InetSocketAddress[]{
                    new InetSocketAddress(InetAddress.getByAddress(new byte[]{74, 125, (byte) 250, (byte) 129}), 19302),
                    new InetSocketAddress(InetAddress.getByAddress(new byte[]{64, (byte) 233, (byte) 163, 127}), 19302)
            };
        } catch (Exception e) {
            return new InetSocketAddress[0];
        }
    }

    private final Map<String, CachedExitIp> exitIpCache = new ConcurrentHashMap<>();
    private volatile InetSocketAddress[] stunProbeTargets = DEFAULT_STUN_PROBES;

    /** 仅单元测试用：自定义 STUN 探测目标（传空数组可跳过探测验证回退逻辑）。 */
    void setStunProbeTargetsForTest(InetSocketAddress... targets) {
        this.stunProbeTargets = targets != null ? targets : new InetSocketAddress[0];
        this.exitIpCache.clear();
    }

    /** 仅单元测试用：允许向 127.0.0.1 本地模拟 SFU 建权限与转发。 */
    void setAllowPrivatePeersForTest(boolean allow) {
        this.allowPrivatePeers = allow;
    }

    /** 判断目标对端 IP 是否为私网/回环/链路本地/CGNAT/Fake-IP/文档保留/组播地址（默认拒绝转发防探测局域网）。 */
    static boolean isBlockedPeerAddress(InetAddress addr) {
        if (addr == null) return true;
        if (addr.isAnyLocalAddress()
                || addr.isLoopbackAddress()
                || addr.isLinkLocalAddress()
                || addr.isSiteLocalAddress()
                || addr.isMulticastAddress()) {
            return true;
        }
        byte[] b = addr.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            int b2 = b[2] & 0xFF;
            if (b0 == 0 || b0 == 10 || b0 == 127) return true;
            if (b0 == 100 && (b1 >= 64 && b1 <= 127)) return true;         // 100.64.0.0/10 CGNAT
            if (b0 == 169 && b1 == 254) return true;                       // 169.254.0.0/16 link-local
            if (b0 == 172 && (b1 >= 16 && b1 <= 31)) return true;          // 172.16.0.0/12
            if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) return true; // 192.0.0.0/24 & 192.0.2.0/24 TEST-NET-1
            if (b0 == 192 && b1 == 168) return true;                       // 192.168.0.0/16
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true;          // 198.18.0.0/15 RFC 2544 / Fake-IP
            if (b0 == 198 && b1 == 51 && b2 == 100) return true;           // 198.51.100.0/24 TEST-NET-2
            if (b0 == 203 && b1 == 0 && b2 == 113) return true;            // 203.0.113.0/24 TEST-NET-3
            if (b0 >= 224) return true;                                    // multicast / reserved
        } else if (b.length == 16) {
            int b0 = b[0] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) return true; // fc00::/7 ULA
        }
        return false;
    }

    /** 仅当 STUN 探测代理出口 IP 失败时的兜底：避开全部私网、RFC 5737 测试段及美军 DoD 保留段。 */
    static byte[] randomUnicastRelayIp() {
        byte[] ip = new byte[4];
        for (int attempt = 0; attempt < 64; attempt++) {
            int b0 = 34 + RNG.nextInt(175); // 34..208，自然避开 11/21/22/26/28/29/30/33/214/215
            if (b0 == 55) continue;         // DoD 55.0.0.0/8
            int b1 = 1 + RNG.nextInt(250);
            int b2 = 1 + RNG.nextInt(250);
            int b3 = 2 + RNG.nextInt(250);
            ip[0] = (byte) b0;
            ip[1] = (byte) b1;
            ip[2] = (byte) b2;
            ip[3] = (byte) b3;
            try {
                if (!isBlockedPeerAddress(InetAddress.getByAddress(ip))) {
                    return ip;
                }
            } catch (Exception ignored) {
            }
        }
        return new byte[]{45, 67, (byte) (1 + RNG.nextInt(250)), (byte) (2 + RNG.nextInt(250))};
    }

    public String usernameForAccount(long accountId) {
        return userPrefix + ":" + accountId;
    }

    public String getPassword() {
        return password;
    }

    public int getListenPort() {
        return listenPort;
    }

    public synchronized int ensureStarted() {
        if (running.get() && listenPort > 0 && serverSocket != null && !serverSocket.isClosed()) {
            return listenPort;
        }
        try {
            serverSocket = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
            listenPort = serverSocket.getLocalPort();
            running.set(true);
            pool = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "muse-local-turn");
                t.setDaemon(true);
                return t;
            });
            Thread acceptThread = new Thread(this::acceptLoop, "muse-turn-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            return listenPort;
        } catch (IOException e) {
            listenPort = -1;
            running.set(false);
            return -1;
        }
    }

    public synchronized void stop() {
        running.set(false);
        listenPort = -1;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        for (TurnClientSession s : activeSessions) {
            s.close();
        }
        activeSessions.clear();
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            ServerSocket ss = serverSocket;
            if (ss == null || ss.isClosed()) break;
            try {
                Socket sock = ss.accept();
                sock.setTcpNoDelay(true);
                TurnClientSession session = new TurnClientSession(sock);
                activeSessions.add(session);
                ExecutorService exec = pool;
                if (exec != null && !exec.isShutdown()) {
                    exec.execute(session::run);
                } else {
                    session.close();
                }
            } catch (IOException ignored) {
                if (!running.get()) break;
            }
        }
    }

    private final class TurnClientSession {
        private final Socket tcpSocket;
        private final Object writeLock = new Object();
        private OutputStream tcpOut;

        private Socket socks5Ctrl;
        private DatagramSocket udpSocket;
        private InetSocketAddress socks5UdpRelay;
        private byte[] sessionRelayIp;
        private long boundAccountId = -1L;
        private String authedUsername;
        private byte[] authKey;
        private volatile boolean closed = false;

        private final Set<InetAddress> permittedPeers = Collections.newSetFromMap(new ConcurrentHashMap<>());
        private final Map<Integer, InetSocketAddress> channelToPeer = new ConcurrentHashMap<>();
        private final Map<InetSocketAddress, Integer> peerToChannel = new ConcurrentHashMap<>();

        TurnClientSession(Socket tcpSocket) {
            this.tcpSocket = tcpSocket;
        }

        void run() {
            try {
                tcpOut = tcpSocket.getOutputStream();
                DataInputStream in = new DataInputStream(new BufferedInputStream(tcpSocket.getInputStream(), 16384));
                while (!closed && running.get()) {
                    int b0 = in.read();
                    if (b0 < 0) break;
                    int b1 = in.read();
                    if (b1 < 0) break;
                    int first16 = ((b0 & 0xFF) << 8) | (b1 & 0xFF);
                    int len = in.readUnsignedShort();

                    if ((first16 & 0xC000) == 0x4000) {
                        // RFC 5766 §11.5 ChannelData over TCP (4-byte padded)
                        int padded = (len + 3) & ~3;
                        if (padded > 65536) break;
                        byte[] payload = new byte[padded];
                        in.readFully(payload);
                        handleChannelData(first16, payload, len);
                    } else if ((first16 & 0xC000) == 0x0000) {
                        // STUN message: remaining 16 bytes of header + len bytes body
                        if (len > 32768 || (len & 3) != 0) break;
                        byte[] raw = new byte[20 + len];
                        raw[0] = (byte) b0;
                        raw[1] = (byte) b1;
                        raw[2] = (byte) ((len >> 8) & 0xFF);
                        raw[3] = (byte) (len & 0xFF);
                        in.readFully(raw, 4, 16 + len);
                        if (readInt(raw, 4) != STUN_MAGIC) break;
                        handleStunMessage(first16, raw);
                    } else {
                        break;
                    }
                }
            } catch (EOFException ignored) {
            } catch (IOException ignored) {
            } finally {
                close();
            }
        }

        private void handleStunMessage(int msgType, byte[] raw) throws IOException {
            byte[] txId = Arrays.copyOfRange(raw, 8, 20);
            List<StunAttr> attrs = parseAttrs(raw);

            if (msgType == MSG_BINDING_REQ) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                writeXorAddressAttr(body, ATTR_XOR_MAPPED_ADDRESS,
                        (InetSocketAddress) tcpSocket.getRemoteSocketAddress(), txId);
                sendStun(MSG_BINDING_OK, txId, body.toByteArray(), null);
                return;
            }

            if (msgType == MSG_SEND_IND) {
                InetSocketAddress peer = findXorAddr(attrs, ATTR_XOR_PEER_ADDRESS, txId);
                byte[] data = findBytes(attrs, ATTR_DATA);
                if (peer != null && data != null) {
                    if (!allowPrivatePeers && isBlockedPeerAddress(peer.getAddress())) {
                        return;
                    }
                    permittedPeers.add(peer.getAddress());
                    sendUdpViaSocks5(peer, data, data.length);
                }
                return;
            }

            // Authenticated TURN requests: Allocate / Refresh / CreatePermission / ChannelBind
            if (!verifyRequestAuth(raw, attrs)) {
                int errType = errorTypeFor(msgType);
                if (errType > 0) {
                    sendUnauthorized(errType, txId);
                }
                return;
            }

            if (msgType == MSG_ALLOCATE_REQ) {
                handleAllocate(txId);
            } else if (msgType == MSG_REFRESH_REQ) {
                handleRefresh(txId, attrs);
            } else if (msgType == MSG_CREATE_PERM_REQ) {
                handleCreatePermission(txId, attrs);
            } else if (msgType == MSG_CHANNEL_BIND_REQ) {
                handleChannelBind(txId, attrs);
            }
        }

        private boolean verifyRequestAuth(byte[] raw, List<StunAttr> attrs) {
            String user = findString(attrs, ATTR_USERNAME);
            StunAttr miAttr = findAttr(attrs, ATTR_MESSAGE_INTEGRITY);
            if (user == null || miAttr == null || miAttr.value.length != 20) {
                return false;
            }
            if (!user.startsWith(userPrefix + ":")) {
                return false;
            }
            long acctId;
            try {
                acctId = Long.parseLong(user.substring(userPrefix.length() + 1));
            } catch (NumberFormatException e) {
                return false;
            }
            byte[] key = computeLongTermKey(user, REALM, password);
            if (!verifyMessageIntegrity(raw, miAttr.wireOffset, miAttr.value, key)) {
                return false;
            }
            authedUsername = user;
            authKey = key;
            boundAccountId = acctId;
            return true;
        }

        private void handleAllocate(byte[] txId) throws IOException {
            if (udpSocket == null) {
                UpstreamResolver res = resolver;
                Socks5Upstream upstream = res != null ? res.resolve(boundAccountId) : null;
                if (upstream == null || upstream.host == null || upstream.host.isEmpty() || upstream.port <= 0) {
                    sendError(MSG_ALLOCATE_ERR, txId, 500, "No SOCKS5 UDP upstream", authKey);
                    return;
                }
                try {
                    openSocks5UdpAssociate(upstream);
                } catch (IOException e) {
                    sendError(MSG_ALLOCATE_ERR, txId, 500, "SOCKS5 UDP associate failed", authKey);
                    return;
                }
            }
            int relayPort = udpSocket.getLocalPort();
            if (sessionRelayIp == null) {
                sessionRelayIp = randomUnicastRelayIp();
            }
            InetSocketAddress relayed = new InetSocketAddress(InetAddress.getByAddress(sessionRelayIp), relayPort);
            // 使用 RFC 隐私脱敏地址 0.0.0.0:0 作为 XOR-MAPPED-ADDRESS，避免 SDP candidate 暴露 raddr 127.0.0.1
            InetSocketAddress mapped = new InetSocketAddress(InetAddress.getByAddress(new byte[]{0, 0, 0, 0}), 0);

            ByteArrayOutputStream body = new ByteArrayOutputStream();
            writeXorAddressAttr(body, ATTR_XOR_RELAYED_ADDRESS, relayed, txId);
            writeXorAddressAttr(body, ATTR_XOR_MAPPED_ADDRESS, mapped, txId);
            writeUint32Attr(body, ATTR_LIFETIME, DEFAULT_LIFETIME_SEC);
            sendStun(MSG_ALLOCATE_OK, txId, body.toByteArray(), authKey);
        }

        private void handleRefresh(byte[] txId, List<StunAttr> attrs) throws IOException {
            byte[] ltBytes = findBytes(attrs, ATTR_LIFETIME);
            int lt = (ltBytes != null && ltBytes.length == 4) ? readInt(ltBytes, 0) : DEFAULT_LIFETIME_SEC;
            int granted = lt <= 0 ? 0 : Math.min(lt, DEFAULT_LIFETIME_SEC);
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            writeUint32Attr(body, ATTR_LIFETIME, granted);
            sendStun(MSG_REFRESH_OK, txId, body.toByteArray(), authKey);
            if (granted == 0) {
                close();
            }
        }

        private void handleCreatePermission(byte[] txId, List<StunAttr> attrs) throws IOException {
            for (StunAttr a : attrs) {
                if (a.type == ATTR_XOR_PEER_ADDRESS) {
                    InetSocketAddress peer = decodeXorAddress(a.value, txId);
                    if (peer != null) {
                        if (!allowPrivatePeers && isBlockedPeerAddress(peer.getAddress())) {
                            sendError(MSG_CREATE_PERM_ERR, txId, 403, "Forbidden", authKey);
                            return;
                        }
                        permittedPeers.add(peer.getAddress());
                    }
                }
            }
            sendStun(MSG_CREATE_PERM_OK, txId, new byte[0], authKey);
        }

        private void handleChannelBind(byte[] txId, List<StunAttr> attrs) throws IOException {
            byte[] chBytes = findBytes(attrs, ATTR_CHANNEL_NUMBER);
            InetSocketAddress peer = findXorAddr(attrs, ATTR_XOR_PEER_ADDRESS, txId);
            if (chBytes == null || chBytes.length < 2 || peer == null) {
                sendError(MSG_CHANNEL_BIND_ERR, txId, 400, "Bad Request", authKey);
                return;
            }
            if (!allowPrivatePeers && isBlockedPeerAddress(peer.getAddress())) {
                sendError(MSG_CHANNEL_BIND_ERR, txId, 403, "Forbidden", authKey);
                return;
            }
            int ch = ((chBytes[0] & 0xFF) << 8) | (chBytes[1] & 0xFF);
            if (ch < 0x4000 || ch > 0x7FFF) {
                sendError(MSG_CHANNEL_BIND_ERR, txId, 400, "Invalid Channel", authKey);
                return;
            }
            permittedPeers.add(peer.getAddress());
            channelToPeer.put(ch, peer);
            peerToChannel.put(peer, ch);
            sendStun(MSG_CHANNEL_BIND_OK, txId, new byte[0], authKey);
        }

        private void handleChannelData(int channel, byte[] payload, int actualLen) {
            InetSocketAddress peer = channelToPeer.get(channel);
            if (peer == null) return;
            if (!allowPrivatePeers && isBlockedPeerAddress(peer.getAddress())) return;
            sendUdpViaSocks5(peer, payload, actualLen);
        }

        private void openSocks5UdpAssociate(Socks5Upstream upstream) throws IOException {
            Socket ctrl = new Socket();
            ctrl.connect(new InetSocketAddress(upstream.host, upstream.port), 5000);
            ctrl.setTcpNoDelay(true);
            OutputStream out = ctrl.getOutputStream();
            InputStream in = ctrl.getInputStream();

            boolean hasAuth = !upstream.username.isEmpty();
            if (hasAuth) {
                out.write(new byte[]{0x05, 0x02, 0x00, 0x02});
            } else {
                out.write(new byte[]{0x05, 0x01, 0x00});
            }
            out.flush();

            byte[] greetResp = readExact(in, 2);
            if (greetResp[0] != 0x05) {
                ctrl.close();
                throw new IOException("Invalid SOCKS5 version");
            }
            int method = greetResp[1] & 0xFF;
            if (method == 0x02 && hasAuth) {
                byte[] ub = upstream.username.getBytes(StandardCharsets.UTF_8);
                byte[] pb = upstream.password.getBytes(StandardCharsets.UTF_8);
                ByteArrayOutputStream auth = new ByteArrayOutputStream(3 + ub.length + pb.length);
                auth.write(0x01);
                auth.write(ub.length);
                auth.write(ub);
                auth.write(pb.length);
                auth.write(pb);
                out.write(auth.toByteArray());
                out.flush();
                byte[] authResp = readExact(in, 2);
                if (authResp[1] != 0x00) {
                    ctrl.close();
                    throw new IOException("SOCKS5 auth failed");
                }
            } else if (method != 0x00) {
                ctrl.close();
                throw new IOException("SOCKS5 unsupported auth method: " + method);
            }

            // CMD = 0x03 (UDP ASSOCIATE), ATYP = 0x01 (0.0.0.0:0)
            out.write(new byte[]{0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
            out.flush();

            byte[] repHead = readExact(in, 4);
            if (repHead[0] != 0x05 || repHead[1] != 0x00) {
                ctrl.close();
                throw new IOException("SOCKS5 UDP ASSOCIATE rejected: " + (repHead[1] & 0xFF));
            }
            InetAddress bndAddr;
            int atyp = repHead[3] & 0xFF;
            if (atyp == 0x01) {
                bndAddr = InetAddress.getByAddress(readExact(in, 4));
            } else if (atyp == 0x04) {
                bndAddr = InetAddress.getByAddress(readExact(in, 16));
            } else if (atyp == 0x03) {
                int dlen = in.read();
                if (dlen < 0) throw new EOFException();
                bndAddr = InetAddress.getByName(new String(readExact(in, dlen), StandardCharsets.UTF_8));
            } else {
                ctrl.close();
                throw new IOException("Unknown SOCKS5 ATYP: " + atyp);
            }
            byte[] portBytes = readExact(in, 2);
            int bndPort = ((portBytes[0] & 0xFF) << 8) | (portBytes[1] & 0xFF);
            if (bndAddr.isAnyLocalAddress()) {
                bndAddr = InetAddress.getByName(upstream.host);
            }

            DatagramSocket ds = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
            this.socks5Ctrl = ctrl;
            this.socks5UdpRelay = new InetSocketAddress(bndAddr, bndPort);
            this.udpSocket = ds;

            // 优先经已建立的 SOCKS5 UDP 通道探测当前代理节点真实公网出口 IPv4（带 5 分钟缓存），
            // 使 SDP typ relay IP 与 SFU 实收 UDP 源 IP 100% 一致，杜绝国家不符或 prflx 冲突。
            String cacheKey = upstream.host + ":" + upstream.port;
            CachedExitIp cached = exitIpCache.get(cacheKey);
            long now = System.currentTimeMillis();
            if (cached != null && now < cached.expireAtMs) {
                this.sessionRelayIp = cached.ipv4;
            } else {
                byte[] probed = probeExitIpViaSocks5Udp(ds);
                if (probed != null) {
                    exitIpCache.put(cacheKey, new CachedExitIp(probed, now + EXIT_IP_CACHE_TTL_MS));
                    this.sessionRelayIp = probed;
                }
            }

            ExecutorService exec = pool;
            if (exec != null && !exec.isShutdown()) {
                exec.execute(this::udpReceiveLoop);
            }
        }

        private byte[] probeExitIpViaSocks5Udp(DatagramSocket ds) {
            InetSocketAddress[] targets = stunProbeTargets;
            if (targets == null || targets.length == 0) return null;
            byte[] txId = new byte[12];
            RNG.nextBytes(txId);
            byte[] req = new byte[20];
            req[0] = 0x00;
            req[1] = 0x01; // STUN Binding Request
            System.arraycopy(MAGIC_BYTES, 0, req, 4, 4);
            System.arraycopy(txId, 0, req, 8, 12);
            for (InetSocketAddress t : targets) {
                if (t != null) sendUdpViaSocks5(t, req, req.length);
            }
            byte[] buf = new byte[1024];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            long deadline = System.currentTimeMillis() + STUN_PROBE_TIMEOUT_MS;
            try {
                while (System.currentTimeMillis() < deadline && !closed) {
                    int rem = (int) Math.max(20L, deadline - System.currentTimeMillis());
                    ds.setSoTimeout(rem);
                    ds.receive(pkt);
                    int n = pkt.getLength();
                    if (n < 30 || buf[2] != 0) continue;
                    int atyp = buf[3] & 0xFF;
                    int dataOff;
                    if (atyp == 0x01) dataOff = 10;
                    else if (atyp == 0x04) dataOff = 22;
                    else if (atyp == 0x03) dataOff = 7 + (buf[4] & 0xFF);
                    else continue;
                    if (n - dataOff < 20) continue;
                    byte[] stun = Arrays.copyOfRange(buf, dataOff, n);
                    int mt = ((stun[0] & 0xFF) << 8) | (stun[1] & 0xFF);
                    if (mt != MSG_BINDING_OK || readInt(stun, 4) != STUN_MAGIC) continue;
                    if (!Arrays.equals(txId, Arrays.copyOfRange(stun, 8, 20))) continue;
                    List<StunAttr> attrs = parseAttrs(stun);
                    InetSocketAddress mapped = findXorAddr(attrs, ATTR_XOR_MAPPED_ADDRESS, txId);
                    if (mapped != null && mapped.getAddress() instanceof Inet4Address
                            && !isBlockedPeerAddress(mapped.getAddress())) {
                        return mapped.getAddress().getAddress();
                    }
                }
            } catch (IOException ignored) {
            } finally {
                try {
                    ds.setSoTimeout(0);
                } catch (Exception ignored) {
                }
            }
            return null;
        }

        private void sendUdpViaSocks5(InetSocketAddress peer, byte[] data, int len) {
            DatagramSocket ds = udpSocket;
            InetSocketAddress relay = socks5UdpRelay;
            if (ds == null || relay == null || closed) return;
            try {
                byte[] ip = peer.getAddress().getAddress();
                int atyp = ip.length == 4 ? 0x01 : 0x04;
                byte[] pkt = new byte[4 + ip.length + 2 + len];
                pkt[0] = 0;
                pkt[1] = 0;
                pkt[2] = 0;
                pkt[3] = (byte) atyp;
                System.arraycopy(ip, 0, pkt, 4, ip.length);
                int portOff = 4 + ip.length;
                pkt[portOff] = (byte) ((peer.getPort() >> 8) & 0xFF);
                pkt[portOff + 1] = (byte) (peer.getPort() & 0xFF);
                System.arraycopy(data, 0, pkt, portOff + 2, len);
                ds.send(new DatagramPacket(pkt, pkt.length, relay));
            } catch (IOException ignored) {
            }
        }

        private void udpReceiveLoop() {
            byte[] buf = new byte[65535];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            while (!closed && running.get()) {
                DatagramSocket ds = udpSocket;
                if (ds == null || ds.isClosed()) break;
                try {
                    ds.receive(pkt);
                    int n = pkt.getLength();
                    if (n < 10 || buf[2] != 0) continue; // ignore malformed or fragmented
                    int atyp = buf[3] & 0xFF;
                    int pos;
                    InetAddress peerIp;
                    if (atyp == 0x01) {
                        if (n < 10) continue;
                        peerIp = InetAddress.getByAddress(Arrays.copyOfRange(buf, 4, 8));
                        pos = 8;
                    } else if (atyp == 0x04) {
                        if (n < 22) continue;
                        peerIp = InetAddress.getByAddress(Arrays.copyOfRange(buf, 4, 20));
                        pos = 20;
                    } else if (atyp == 0x03) {
                        int dlen = buf[4] & 0xFF;
                        if (n < 7 + dlen) continue;
                        peerIp = InetAddress.getByName(new String(buf, 5, dlen, StandardCharsets.UTF_8));
                        pos = 5 + dlen;
                    } else {
                        continue;
                    }
                    int peerPort = ((buf[pos] & 0xFF) << 8) | (buf[pos + 1] & 0xFF);
                    int dataOff = pos + 2;
                    int dataLen = n - dataOff;
                    if (dataLen < 0) continue;

                    InetSocketAddress peer = new InetSocketAddress(peerIp, peerPort);
                    Integer ch = peerToChannel.get(peer);
                    if (ch != null) {
                        sendChannelData(ch, buf, dataOff, dataLen);
                    } else if (permittedPeers.contains(peerIp)) {
                        byte[] txId = new byte[12];
                        RNG.nextBytes(txId);
                        ByteArrayOutputStream body = new ByteArrayOutputStream(dataLen + 32);
                        writeXorAddressAttr(body, ATTR_XOR_PEER_ADDRESS, peer, txId);
                        writeAttr(body, ATTR_DATA, Arrays.copyOfRange(buf, dataOff, dataOff + dataLen));
                        sendStun(MSG_DATA_IND, txId, body.toByteArray(), null);
                    }
                } catch (IOException ignored) {
                    if (closed) break;
                }
            }
        }

        private void sendChannelData(int channel, byte[] data, int off, int len) throws IOException {
            int padded = (len + 3) & ~3;
            byte[] frame = new byte[4 + padded];
            frame[0] = (byte) ((channel >> 8) & 0xFF);
            frame[1] = (byte) (channel & 0xFF);
            frame[2] = (byte) ((len >> 8) & 0xFF);
            frame[3] = (byte) (len & 0xFF);
            System.arraycopy(data, off, frame, 4, len);
            synchronized (writeLock) {
                if (!closed && tcpOut != null) {
                    tcpOut.write(frame);
                    tcpOut.flush();
                }
            }
        }

        private void sendUnauthorized(int errMsgType, byte[] txId) throws IOException {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            writeErrorCodeAttr(body, 401, "Unauthorized");
            writeAttr(body, ATTR_REALM, REALM.getBytes(StandardCharsets.UTF_8));
            writeAttr(body, ATTR_NONCE, nonce.getBytes(StandardCharsets.UTF_8));
            sendStun(errMsgType, txId, body.toByteArray(), null);
        }

        private void sendError(int errMsgType, byte[] txId, int code, String reason, byte[] key) throws IOException {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            writeErrorCodeAttr(body, code, reason);
            sendStun(errMsgType, txId, body.toByteArray(), key);
        }

        private void sendStun(int msgType, byte[] txId, byte[] body, byte[] key) throws IOException {
            byte[] msg = buildStunMessage(msgType, txId, body, key);
            synchronized (writeLock) {
                if (!closed && tcpOut != null) {
                    tcpOut.write(msg);
                    tcpOut.flush();
                }
            }
        }

        void close() {
            if (closed) return;
            closed = true;
            activeSessions.remove(this);
            if (udpSocket != null) {
                try {
                    udpSocket.close();
                } catch (Exception ignored) {
                }
            }
            if (socks5Ctrl != null) {
                try {
                    socks5Ctrl.close();
                } catch (IOException ignored) {
                }
            }
            try {
                tcpSocket.close();
            } catch (IOException ignored) {
            }
        }
    }

    // ---------- STUN / TURN 编解码与签名工具（静态纯函数，便于单元测试） ----------

    static final class StunAttr {
        final int type;
        final int wireOffset;
        final byte[] value;

        StunAttr(int type, int wireOffset, byte[] value) {
            this.type = type;
            this.wireOffset = wireOffset;
            this.value = value;
        }
    }

    static List<StunAttr> parseAttrs(byte[] raw) {
        List<StunAttr> out = new ArrayList<>();
        int pos = 20;
        while (pos + 4 <= raw.length) {
            int type = ((raw[pos] & 0xFF) << 8) | (raw[pos + 1] & 0xFF);
            int len = ((raw[pos + 2] & 0xFF) << 8) | (raw[pos + 3] & 0xFF);
            if (pos + 4 + len > raw.length) break;
            byte[] val = Arrays.copyOfRange(raw, pos + 4, pos + 4 + len);
            out.add(new StunAttr(type, pos, val));
            pos += 4 + ((len + 3) & ~3);
        }
        return out;
    }

    static byte[] buildStunMessage(int msgType, byte[] txId, byte[] body, byte[] key) {
        int extraMi = key != null ? 24 : 0;
        int extraFp = 8;
        int totalBody = body.length + extraMi + extraFp;
        byte[] out = new byte[20 + totalBody];
        out[0] = (byte) ((msgType >> 8) & 0xFF);
        out[1] = (byte) (msgType & 0xFF);
        System.arraycopy(MAGIC_BYTES, 0, out, 4, 4);
        System.arraycopy(txId, 0, out, 8, 12);
        System.arraycopy(body, 0, out, 20, body.length);

        int cursor = 20 + body.length;
        if (key != null) {
            int lenUpToMi = body.length + 24;
            out[2] = (byte) ((lenUpToMi >> 8) & 0xFF);
            out[3] = (byte) (lenUpToMi & 0xFF);
            byte[] hmac = hmacSha1(key, out, 0, cursor);
            out[cursor] = 0x00;
            out[cursor + 1] = (byte) ATTR_MESSAGE_INTEGRITY;
            out[cursor + 2] = 0x00;
            out[cursor + 3] = 20;
            System.arraycopy(hmac, 0, out, cursor + 4, 20);
            cursor += 24;
        }

        // FINGERPRINT (RFC 5389 §15.5)
        out[2] = (byte) ((totalBody >> 8) & 0xFF);
        out[3] = (byte) (totalBody & 0xFF);
        CRC32 crc = new CRC32();
        crc.update(out, 0, cursor);
        int fp = ((int) crc.getValue()) ^ FINGERPRINT_XOR;
        out[cursor] = (byte) ((ATTR_FINGERPRINT >> 8) & 0xFF);
        out[cursor + 1] = (byte) (ATTR_FINGERPRINT & 0xFF);
        out[cursor + 2] = 0x00;
        out[cursor + 3] = 4;
        writeInt(out, cursor + 4, fp);
        return out;
    }

    static byte[] computeLongTermKey(String user, String realm, String pass) {
        try {
            MessageDigest md5 = MessageDigest.getInstance("MD5");
            return md5.digest((user + ":" + realm + ":" + pass).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static boolean verifyMessageIntegrity(byte[] raw, int miOffset, byte[] expectedHmac, byte[] key) {
        if (miOffset < 20 || miOffset > raw.length) return false;
        byte[] copy = Arrays.copyOf(raw, miOffset);
        int lenInclMi = (miOffset - 20) + 24;
        copy[2] = (byte) ((lenInclMi >> 8) & 0xFF);
        copy[3] = (byte) (lenInclMi & 0xFF);
        byte[] actual = hmacSha1(key, copy, 0, copy.length);
        return MessageDigest.isEqual(actual, expectedHmac);
    }

    private static byte[] hmacSha1(byte[] key, byte[] data, int off, int len) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            mac.update(data, off, len);
            return mac.doFinal();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static void writeAttr(ByteArrayOutputStream out, int type, byte[] value) {
        out.write((type >> 8) & 0xFF);
        out.write(type & 0xFF);
        out.write((value.length >> 8) & 0xFF);
        out.write(value.length & 0xFF);
        out.write(value, 0, value.length);
        int pad = (4 - (value.length & 3)) & 3;
        for (int i = 0; i < pad; i++) out.write(0);
    }

    static void writeUint32Attr(ByteArrayOutputStream out, int type, int val) {
        byte[] b = new byte[4];
        writeInt(b, 0, val);
        writeAttr(out, type, b);
    }

    static void writeErrorCodeAttr(ByteArrayOutputStream out, int code, String reason) {
        byte[] rb = reason.getBytes(StandardCharsets.UTF_8);
        byte[] val = new byte[4 + rb.length];
        val[2] = (byte) (code / 100);
        val[3] = (byte) (code % 100);
        System.arraycopy(rb, 0, val, 4, rb.length);
        writeAttr(out, ATTR_ERROR_CODE, val);
    }

    static void writeXorAddressAttr(ByteArrayOutputStream out, int type, InetSocketAddress addr, byte[] txId) {
        byte[] ip = addr.getAddress().getAddress();
        int port = addr.getPort();
        int xPort = port ^ 0x2112;
        if (addr.getAddress() instanceof Inet4Address) {
            byte[] val = new byte[8];
            val[1] = 0x01;
            val[2] = (byte) ((xPort >> 8) & 0xFF);
            val[3] = (byte) (xPort & 0xFF);
            for (int i = 0; i < 4; i++) val[4 + i] = (byte) (ip[i] ^ MAGIC_BYTES[i]);
            writeAttr(out, type, val);
        } else if (addr.getAddress() instanceof Inet6Address) {
            byte[] val = new byte[20];
            val[1] = 0x02;
            val[2] = (byte) ((xPort >> 8) & 0xFF);
            val[3] = (byte) (xPort & 0xFF);
            for (int i = 0; i < 4; i++) val[4 + i] = (byte) (ip[i] ^ MAGIC_BYTES[i]);
            for (int i = 0; i < 12; i++) val[8 + i] = (byte) (ip[4 + i] ^ txId[i]);
            writeAttr(out, type, val);
        }
    }

    static InetSocketAddress decodeXorAddress(byte[] val, byte[] txId) {
        if (val == null || val.length < 8) return null;
        int family = val[1] & 0xFF;
        int xPort = ((val[2] & 0xFF) << 8) | (val[3] & 0xFF);
        int port = xPort ^ 0x2112;
        try {
            if (family == 0x01 && val.length >= 8) {
                byte[] ip = new byte[4];
                for (int i = 0; i < 4; i++) ip[i] = (byte) (val[4 + i] ^ MAGIC_BYTES[i]);
                return new InetSocketAddress(InetAddress.getByAddress(ip), port);
            }
            if (family == 0x02 && val.length >= 20) {
                byte[] ip = new byte[16];
                for (int i = 0; i < 4; i++) ip[i] = (byte) (val[4 + i] ^ MAGIC_BYTES[i]);
                for (int i = 0; i < 12; i++) ip[4 + i] = (byte) (val[8 + i] ^ txId[i]);
                return new InetSocketAddress(InetAddress.getByAddress(ip), port);
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static StunAttr findAttr(List<StunAttr> attrs, int type) {
        for (StunAttr a : attrs) if (a.type == type) return a;
        return null;
    }

    private static byte[] findBytes(List<StunAttr> attrs, int type) {
        StunAttr a = findAttr(attrs, type);
        return a != null ? a.value : null;
    }

    private static String findString(List<StunAttr> attrs, int type) {
        byte[] b = findBytes(attrs, type);
        return b != null ? new String(b, StandardCharsets.UTF_8) : null;
    }

    private static InetSocketAddress findXorAddr(List<StunAttr> attrs, int type, byte[] txId) {
        byte[] b = findBytes(attrs, type);
        return decodeXorAddress(b, txId);
    }

    private static int errorTypeFor(int reqType) {
        switch (reqType) {
            case MSG_ALLOCATE_REQ: return MSG_ALLOCATE_ERR;
            case MSG_REFRESH_REQ: return MSG_REFRESH_ERR;
            case MSG_CREATE_PERM_REQ: return MSG_CREATE_PERM_ERR;
            case MSG_CHANNEL_BIND_REQ: return MSG_CHANNEL_BIND_ERR;
            default: return -1;
        }
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] b = new byte[len];
        int off = 0;
        while (off < len) {
            int r = in.read(b, off, len - off);
            if (r < 0) throw new EOFException();
            off += r;
        }
        return b;
    }

    private static int readInt(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static void writeInt(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 24) & 0xFF);
        b[off + 1] = (byte) ((v >>> 16) & 0xFF);
        b[off + 2] = (byte) ((v >>> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        RNG.nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte v : b) sb.append(String.format(Locale.ROOT, "%02x", v & 0xFF));
        return sb.toString();
    }
}
