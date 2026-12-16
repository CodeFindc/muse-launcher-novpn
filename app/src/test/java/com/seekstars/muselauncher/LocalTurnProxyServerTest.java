package com.seekstars.muselauncher;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

/**
 * 端到端闭环集成测试：
 * 真实 RFC 5766 TCP TURN 客户端 <-> LocalTurnProxyServer <-> 模拟 sing-box SOCKS5 UDP Associate <-> 模拟 LiveKit UDP SFU。
 */
public class LocalTurnProxyServerTest {

    @Test
    public void fullTurnTcpToSocks5UdpRoundTrip_SendIndicationAndChannelData() throws Exception {
        // 1. 模拟远端 LiveKit SFU（UDP Echo）+ 模拟公网 STUN 节点（返回模拟代理出口 IP 44.228.10.20）
        DatagramSocket sfuSocket = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        sfuSocket.setSoTimeout(5000);
        int sfuPort = sfuSocket.getLocalPort();
        Thread sfuThread = new Thread(() -> {
            byte[] buf = new byte[2048];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                for (int i = 0; i < 3; i++) {
                    sfuSocket.receive(p);
                    int n = p.getLength();
                    if (n == 20 && buf[0] == 0x00 && buf[1] == 0x01) {
                        // STUN Binding Request -> 返回真实代理出口 IPv4: 44.228.10.20:54321
                        byte[] tx = Arrays.copyOfRange(buf, 8, 20);
                        ByteArrayOutputStream b = new ByteArrayOutputStream();
                        LocalTurnProxyServer.writeXorAddressAttr(b, 0x0020,
                                new InetSocketAddress(InetAddress.getByAddress(new byte[]{44, (byte) 228, 10, 20}), 54321), tx);
                        byte[] resp = LocalTurnProxyServer.buildStunMessage(0x0101, tx, b.toByteArray(), null);
                        sfuSocket.send(new DatagramPacket(resp, resp.length, p.getAddress(), p.getPort()));
                        continue;
                    }
                    String msg = new String(p.getData(), 0, n, StandardCharsets.UTF_8);
                    byte[] reply = ("ECHO:" + msg).getBytes(StandardCharsets.UTF_8);
                    sfuSocket.send(new DatagramPacket(reply, reply.length, p.getAddress(), p.getPort()));
                }
            } catch (Exception ignored) {
            }
        });
        sfuThread.setDaemon(true);
        sfuThread.start();

        // 2. 模拟 sing-box mixed inbound 的 SOCKS5 UDP ASSOCIATE 服务端
        ServerSocket socks5Tcp = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        DatagramSocket socks5Udp = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
        socks5Udp.setSoTimeout(5000);
        int socks5Port = socks5Tcp.getLocalPort();
        int socks5UdpPort = socks5Udp.getLocalPort();

        Thread socks5TcpThread = new Thread(() -> {
            try (Socket c = socks5Tcp.accept()) {
                InputStream in = c.getInputStream();
                OutputStream out = c.getOutputStream();
                byte[] g = new byte[3];
                if (in.read(g) != 3) return;
                out.write(new byte[]{0x05, 0x00});
                out.flush();
                byte[] req = new byte[10];
                int r = 0;
                while (r < 10) {
                    int n = in.read(req, r, 10 - r);
                    if (n < 0) return;
                    r += n;
                }
                assertEquals(0x03, req[1] & 0xFF); // UDP ASSOCIATE
                out.write(new byte[]{
                        0x05, 0x00, 0x00, 0x01,
                        127, 0, 0, 1,
                        (byte) ((socks5UdpPort >> 8) & 0xFF), (byte) (socks5UdpPort & 0xFF)
                });
                out.flush();
                in.read(); // keep alive until closed
            } catch (Exception ignored) {
            }
        });
        socks5TcpThread.setDaemon(true);
        socks5TcpThread.start();

        Thread socks5UdpThread = new Thread(() -> {
            byte[] buf = new byte[4096];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            InetSocketAddress clientAddr = null;
            try {
                for (int i = 0; i < 6; i++) {
                    socks5Udp.receive(p);
                    int n = p.getLength();
                    if (p.getPort() != sfuPort) {
                        // 来自 LocalTurnProxyServer 的 SOCKS5 封装包 -> 脱壳转发给 SFU
                        clientAddr = new InetSocketAddress(p.getAddress(), p.getPort());
                        assertEquals(0x01, buf[3] & 0xFF);
                        int dstPort = ((buf[8] & 0xFF) << 8) | (buf[9] & 0xFF);
                        byte[] payload = Arrays.copyOfRange(buf, 10, n);
                        socks5Udp.send(new DatagramPacket(payload, payload.length,
                                InetAddress.getByName("127.0.0.1"), dstPort));
                    } else if (clientAddr != null) {
                        // 来自 SFU 的原始 UDP 回包 -> 封装 SOCKS5 头还给 LocalTurnProxyServer
                        byte[] out = new byte[10 + n];
                        out[3] = 0x01;
                        out[4] = 127;
                        out[5] = 0;
                        out[6] = 0;
                        out[7] = 1;
                        out[8] = (byte) ((sfuPort >> 8) & 0xFF);
                        out[9] = (byte) (sfuPort & 0xFF);
                        System.arraycopy(buf, 0, out, 10, n);
                        socks5Udp.send(new DatagramPacket(out, out.length, clientAddr));
                    }
                }
            } catch (Exception ignored) {
            }
        });
        socks5UdpThread.setDaemon(true);
        socks5UdpThread.start();

        // 3. 启动 LocalTurnProxyServer（仅本闭环测试放行 127.0.0.1 模拟 SFU 与本地模拟 STUN 探测）
        AtomicLong resolvedAcct = new AtomicLong(-1);
        LocalTurnProxyServer turn = new LocalTurnProxyServer();
        turn.setAllowPrivatePeersForTest(true);
        turn.setStunProbeTargetsForTest(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), sfuPort));
        turn.setUpstreamResolver(acctId -> {
            resolvedAcct.set(acctId);
            return new LocalTurnProxyServer.Socks5Upstream("127.0.0.1", socks5Port, "", "");
        });
        int turnPort = turn.ensureStarted();
        assertTrue(turnPort > 0);
        String user = turn.usernameForAccount(42L);
        String pass = turn.getPassword();

        try (Socket client = new Socket("127.0.0.1", turnPort)) {
            client.setSoTimeout(5000);
            OutputStream out = client.getOutputStream();
            DataInputStream in = new DataInputStream(client.getInputStream());

            // A. 未鉴权 Allocate -> 应返回 401 + REALM + NONCE
            byte[] tx1 = new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
            out.write(LocalTurnProxyServer.buildStunMessage(0x0003, tx1, new byte[0], null));
            out.flush();
            byte[] resp401 = readStunFrame(in);
            assertEquals(0x0113, ((resp401[0] & 0xFF) << 8) | (resp401[1] & 0xFF));
            List<LocalTurnProxyServer.StunAttr> attrs401 = LocalTurnProxyServer.parseAttrs(resp401);
            String realm = findStr(attrs401, 0x0014);
            String nonce = findStr(attrs401, 0x0015);
            assertEquals("muse.local", realm);
            assertNotNull(nonce);
            assertFalse(nonce.isEmpty());

            // B. 携带 HMAC-SHA1 MESSAGE-INTEGRITY 的 Allocate -> 应返回 0x0103 并路由至账号 42
            byte[] key = LocalTurnProxyServer.computeLongTermKey(user, realm, pass);
            byte[] tx2 = new byte[]{2, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
            ByteArrayOutputStream allocBody = new ByteArrayOutputStream();
            LocalTurnProxyServer.writeAttr(allocBody, 0x0006, user.getBytes(StandardCharsets.UTF_8));
            LocalTurnProxyServer.writeAttr(allocBody, 0x0014, realm.getBytes(StandardCharsets.UTF_8));
            LocalTurnProxyServer.writeAttr(allocBody, 0x0015, nonce.getBytes(StandardCharsets.UTF_8));
            out.write(LocalTurnProxyServer.buildStunMessage(0x0003, tx2, allocBody.toByteArray(), key));
            out.flush();
            byte[] respOk = readStunFrame(in);
            assertEquals(0x0103, ((respOk[0] & 0xFF) << 8) | (respOk[1] & 0xFF));
            assertEquals(42L, resolvedAcct.get());
            List<LocalTurnProxyServer.StunAttr> allocAttrs = LocalTurnProxyServer.parseAttrs(respOk);
            InetSocketAddress relayed = findXor(allocAttrs, 0x0016, tx2);
            assertNotNull(relayed);
            assertEquals("44.228.10.20", relayed.getAddress().getHostAddress());
            assertTrue(relayed.getPort() > 0);
            InetSocketAddress mapped = findXor(allocAttrs, 0x0020, tx2);
            assertNotNull(mapped);
            assertEquals("0.0.0.0", mapped.getAddress().getHostAddress());
            assertEquals(0, mapped.getPort());

            // C. CreatePermission -> 0x0108
            InetSocketAddress sfuAddr = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), sfuPort);
            byte[] tx3 = new byte[]{3, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
            ByteArrayOutputStream permBody = new ByteArrayOutputStream();
            LocalTurnProxyServer.writeXorAddressAttr(permBody, 0x0012, sfuAddr, tx3);
            LocalTurnProxyServer.writeAttr(permBody, 0x0006, user.getBytes(StandardCharsets.UTF_8));
            LocalTurnProxyServer.writeAttr(permBody, 0x0014, realm.getBytes(StandardCharsets.UTF_8));
            LocalTurnProxyServer.writeAttr(permBody, 0x0015, nonce.getBytes(StandardCharsets.UTF_8));
            out.write(LocalTurnProxyServer.buildStunMessage(0x0008, tx3, permBody.toByteArray(), key));
            out.flush();
            byte[] permResp = readStunFrame(in);
            assertEquals(0x0108, ((permResp[0] & 0xFF) << 8) | (permResp[1] & 0xFF));

            // D. Send Indication -> 经 SOCKS5 UDP 到 SFU -> 收到 Data Indication 回包
            byte[] tx4 = new byte[]{4, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
            ByteArrayOutputStream sendBody = new ByteArrayOutputStream();
            LocalTurnProxyServer.writeXorAddressAttr(sendBody, 0x0012, sfuAddr, tx4);
            LocalTurnProxyServer.writeAttr(sendBody, 0x0013, "HELLO-IND".getBytes(StandardCharsets.UTF_8));
            out.write(LocalTurnProxyServer.buildStunMessage(0x0016, tx4, sendBody.toByteArray(), null));
            out.flush();
            byte[] dataInd = readStunFrame(in);
            assertEquals(0x0017, ((dataInd[0] & 0xFF) << 8) | (dataInd[1] & 0xFF));
            byte[] indPayload = findBytes(LocalTurnProxyServer.parseAttrs(dataInd), 0x0013);
            assertEquals("ECHO:HELLO-IND", new String(indPayload, StandardCharsets.UTF_8));

            // E. ChannelBind (0x4001) -> 0x0109
            byte[] tx5 = new byte[]{5, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
            ByteArrayOutputStream bindBody = new ByteArrayOutputStream();
            LocalTurnProxyServer.writeAttr(bindBody, 0x000C, new byte[]{0x40, 0x01, 0x00, 0x00});
            LocalTurnProxyServer.writeXorAddressAttr(bindBody, 0x0012, sfuAddr, tx5);
            LocalTurnProxyServer.writeAttr(bindBody, 0x0006, user.getBytes(StandardCharsets.UTF_8));
            LocalTurnProxyServer.writeAttr(bindBody, 0x0014, realm.getBytes(StandardCharsets.UTF_8));
            LocalTurnProxyServer.writeAttr(bindBody, 0x0015, nonce.getBytes(StandardCharsets.UTF_8));
            out.write(LocalTurnProxyServer.buildStunMessage(0x0009, tx5, bindBody.toByteArray(), key));
            out.flush();
            byte[] bindResp = readStunFrame(in);
            assertEquals(0x0109, ((bindResp[0] & 0xFF) << 8) | (bindResp[1] & 0xFF));

            // F. ChannelData (0x4001, 4 字节对齐填充) -> 收到 ChannelData 回包
            byte[] rtp = "VOICE-RTP-PKT".getBytes(StandardCharsets.UTF_8); // 13 bytes -> padded to 16
            byte[] cdFrame = new byte[4 + 16];
            cdFrame[0] = 0x40;
            cdFrame[1] = 0x01;
            cdFrame[2] = 0x00;
            cdFrame[3] = (byte) rtp.length;
            System.arraycopy(rtp, 0, cdFrame, 4, rtp.length);
            out.write(cdFrame);
            out.flush();

            int ch = in.readUnsignedShort();
            int len = in.readUnsignedShort();
            int padded = (len + 3) & ~3;
            byte[] cdReply = new byte[padded];
            in.readFully(cdReply);
            assertEquals(0x4001, ch);
            assertEquals("ECHO:VOICE-RTP-PKT", new String(cdReply, 0, len, StandardCharsets.UTF_8));

            // G. Refresh(LIFETIME=0) -> 0x0104
            byte[] tx6 = new byte[]{6, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12};
            ByteArrayOutputStream refBody = new ByteArrayOutputStream();
            LocalTurnProxyServer.writeUint32Attr(refBody, 0x000D, 0);
            LocalTurnProxyServer.writeAttr(refBody, 0x0006, user.getBytes(StandardCharsets.UTF_8));
            LocalTurnProxyServer.writeAttr(refBody, 0x0014, realm.getBytes(StandardCharsets.UTF_8));
            LocalTurnProxyServer.writeAttr(refBody, 0x0015, nonce.getBytes(StandardCharsets.UTF_8));
            out.write(LocalTurnProxyServer.buildStunMessage(0x0004, tx6, refBody.toByteArray(), key));
            out.flush();
            byte[] refResp = readStunFrame(in);
            assertEquals(0x0104, ((refResp[0] & 0xFF) << 8) | (refResp[1] & 0xFF));
        } finally {
            turn.stop();
            sfuSocket.close();
            socks5Udp.close();
            socks5Tcp.close();
        }
    }

    @Test
    public void proxyHelperSupportsSocks5UdpAndFingerprintInjectsTurnOnMuseOnly() throws Exception {
        assertTrue(ProxyHelper.supportsSocks5Udp("vless://11111111-1111-1111-1111-111111111111@us.example.com:443"));
        assertTrue(ProxyHelper.supportsSocks5Udp("socks5://user:pass@127.0.0.1:1080"));
        assertFalse(ProxyHelper.supportsSocks5Udp("http://127.0.0.1:7890"));
        assertFalse(ProxyHelper.supportsSocks5Udp(""));

        LocalTurnProxyServer.Socks5Upstream s5 = ProxyHelper.resolveSocks5Upstream("socks5://alice:s%3Aecret@10.0.0.2:1080");
        assertNotNull(s5);
        assertEquals("10.0.0.2", s5.host);
        assertEquals(1080, s5.port);
        assertEquals("alice", s5.username);
        assertEquals("s:ecret", s5.password);

        FingerprintProfile fp = FingerprintProfile.resolve(1L, "seed1", null, "", "", false);
        String js = FingerprintProfile.buildDocumentStartScript(fp, true, 34780, "tok:1", "pw123", false);
        assertTrue(js.contains("turn:127.0.0.1:"));
        assertTrue(js.contains("34780"));
        assertTrue(js.contains("tok:1"));
        assertTrue(js.contains("isMuseCallHost"));
        assertTrue(js.contains("getConfiguration"));
        assertTrue(js.contains("getStats"));
        assertTrue(js.contains("wrapStatsReport"));

        // 私网/回环/Fake-IP/RFC5737 测试段拦截校验 + 兜底随机 IP 绝不落入 DoD/保留段
        assertTrue(LocalTurnProxyServer.isBlockedPeerAddress(InetAddress.getByName("127.0.0.1")));
        assertTrue(LocalTurnProxyServer.isBlockedPeerAddress(InetAddress.getByName("192.168.1.10")));
        assertTrue(LocalTurnProxyServer.isBlockedPeerAddress(InetAddress.getByName("10.0.0.1")));
        assertTrue(LocalTurnProxyServer.isBlockedPeerAddress(InetAddress.getByName("198.18.0.1")));
        assertTrue(LocalTurnProxyServer.isBlockedPeerAddress(InetAddress.getByName("100.64.0.1")));
        assertTrue(LocalTurnProxyServer.isBlockedPeerAddress(InetAddress.getByName("192.0.2.1")));
        assertTrue(LocalTurnProxyServer.isBlockedPeerAddress(InetAddress.getByName("198.51.100.1")));
        assertTrue(LocalTurnProxyServer.isBlockedPeerAddress(InetAddress.getByName("203.0.113.1")));
        assertFalse(LocalTurnProxyServer.isBlockedPeerAddress(InetAddress.getByName("8.8.8.8")));
        for (int i = 0; i < 64; i++) {
            byte[] fb = LocalTurnProxyServer.randomUnicastRelayIp();
            int b0 = fb[0] & 0xFF;
            assertTrue("Fallback IP first octet must avoid DoD ranges", b0 >= 34 && b0 <= 208 && b0 != 55);
            assertFalse(LocalTurnProxyServer.isBlockedPeerAddress(InetAddress.getByAddress(fb)));
        }

        // Pixel 8 / 9 Tensor 硬件代号识别为 ARM
        assertEquals("arm", FingerprintProfile.detectHostGpuFamily("shiba"));
        assertEquals("arm", FingerprintProfile.detectHostGpuFamily("husky"));
        assertEquals("arm", FingerprintProfile.detectHostGpuFamily("tokay"));
        assertEquals("arm", FingerprintProfile.detectHostGpuFamily("komodo"));

        // 多节点 sing-box DNS 按节点严格隔离（dns-remote-0 -> proxy-0, dns-remote-1 -> proxy-1）
        java.util.LinkedHashMap<String, Integer> multi = new java.util.LinkedHashMap<>();
        multi.put("vless://11111111-1111-1111-1111-111111111111@us.example.com:443?encryption=none#US", 18081);
        multi.put("vless://22222222-2222-2222-2222-222222222222@jp.example.com:443?encryption=none#JP", 18082);
        String multiJson = SingBoxConfigBuilder.buildMultiNodeJson(multi);
        assertTrue(multiJson.contains("\"dns-remote-0\""));
        assertTrue(multiJson.contains("\"dns-remote-1\""));
        assertTrue(multiJson.contains("\"mixed-1\""));
    }

    private static byte[] readStunFrame(DataInputStream in) throws Exception {
        byte[] hdr = new byte[20];
        in.readFully(hdr);
        int len = ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
        byte[] full = new byte[20 + len];
        System.arraycopy(hdr, 0, full, 0, 20);
        in.readFully(full, 20, len);
        return full;
    }

    private static String findStr(List<LocalTurnProxyServer.StunAttr> attrs, int type) {
        byte[] b = findBytes(attrs, type);
        return b != null ? new String(b, StandardCharsets.UTF_8) : null;
    }

    private static byte[] findBytes(List<LocalTurnProxyServer.StunAttr> attrs, int type) {
        for (LocalTurnProxyServer.StunAttr a : attrs) if (a.type == type) return a.value;
        return null;
    }

    private static InetSocketAddress findXor(List<LocalTurnProxyServer.StunAttr> attrs, int type, byte[] txId) {
        byte[] b = findBytes(attrs, type);
        return LocalTurnProxyServer.decodeXorAddress(b, txId);
    }
}
