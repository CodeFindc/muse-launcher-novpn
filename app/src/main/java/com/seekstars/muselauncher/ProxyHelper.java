package com.seekstars.muselauncher;

import android.util.Log;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import java.util.concurrent.Executor;

/**
 * 按账号应用/清除 WebView 代理。
 * ProxyController 是 App 级全局开关，本应用同一时刻只有一个账号在前台，切换时应用对应代理即可。
 * proxy 为空表示清除覆盖，走系统网络。
 *
 * 隔离纪律：
 * 1. 任何账号的 WebView 被激活 / 加载前，优先通过 applyForAccount() 按该账号重设代理；
 * 2. 每次应用代理记录脱敏日志（账号 id + 协议/主机/端口，绝不含账密）。
 */
public class ProxyHelper {

    private static ProxyController controller;
    private static final Executor EXEC = Runnable::run;
    /** 记录最近一次已下发给 ProxyController 的归一化值，避免 onResume 重复重置网络栈 */
    private static String lastApplied;
    /** 最近一次应用代理的账号 id（-1 表示未指定账号的通用调用） */
    private static long lastAppliedAccountId = -1;

    private ProxyHelper() {
    }

    public static boolean supported() {
        return WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE);
    }

    public static void apply(String proxy) {
        applyForAccount(-1L, proxy);
    }

    /**
     * 按账号应用代理：先设代理，再由调用方加载/激活该账号的 WebView。
     * 若代理是 VLESS/Trojan/SS/Hy2/VMess/TUIC/sing-box 协议，则先通过本地 SingBoxBridge
     * 建立无 VPN 本地回环代理，再把 127.0.0.1:<port> 下发给 WebView ProxyController。
     * 记一条脱敏日志（账号 id + 协议/主机/端口，绝不含账密/UUID/密钥）。
     */
    public static void applyForAccount(long accountId, String proxy) {
        if (!supported()) return;
        String trimmed = proxy == null ? "" : proxy.trim();
        String target = trimmed.isEmpty() ? "" : normalize(trimmed);
        if (target.equals(lastApplied) && accountId == lastAppliedAccountId) {
            if (!ProxyUriParser.isBridgeProtocol(target)
                    || !SingBoxBridge.getActiveLocalProxyUrl().isEmpty()) {
                return;
            }
        }
        try {
            if (controller == null) controller = ProxyController.getInstance();
            if (target.isEmpty()) {
                SingBoxBridge.stop();
                controller.clearProxyOverride(EXEC, () -> {
                });
                lastApplied = "";
            } else if (ProxyUriParser.isBridgeProtocol(target)) {
                String localProxy = SingBoxBridge.ensureStarted(target);
                if (localProxy == null || localProxy.isEmpty()) {
                    Log.w("MuseProxy", "bridge unavailable for id=" + accountId
                            + " err=" + SingBoxBridge.getLastError());
                    controller.clearProxyOverride(EXEC, () -> {
                    });
                    lastApplied = "";
                } else {
                    ProxyConfig config = new ProxyConfig.Builder()
                            .addProxyRule(localProxy)
                            .addDirect()
                            .build();
                    controller.setProxyOverride(config, EXEC, () -> {
                    });
                    lastApplied = target;
                }
            } else {
                SingBoxBridge.stop();
                ProxyConfig config = new ProxyConfig.Builder()
                        .addProxyRule(target)
                        .addDirect()
                        .build();
                controller.setProxyOverride(config, EXEC, () -> {
                });
                lastApplied = target;
            }
            lastAppliedAccountId = accountId;
            Log.i("MuseProxy", "apply id=" + accountId + " proxy=" + sanitizeForLog(target));
        } catch (Exception ignored) {
        }
    }

    /**
     * 将任意账号代理配置解析为 HttpURLConnection / WebView 可直接连接的代理地址：
     * - 桥接协议（vless:// 等）通过 SingBoxBridge 转为 http://127.0.0.1:<port>；
     * - 标准 http/https/socks5 原样归一化返回；
     * - 空串或桥接不可用返回空串。
     */
    public static String resolveEffectiveProxy(String rawProxy) {
        if (rawProxy == null || rawProxy.trim().isEmpty()) return "";
        String target = normalize(rawProxy.trim());
        if (ProxyUriParser.isBridgeProtocol(target)) {
            String local = SingBoxBridge.ensureStarted(target);
            return local != null ? local : "";
        }
        return target;
    }

    /** 最近一次应用代理的账号 id（测试/日志用）。 */
    public static long getLastAppliedAccountId() {
        return lastAppliedAccountId;
    }

    /** 脱敏：只保留协议 + 主机 + 端口，去掉 user:pass@ / UUID / 公钥等敏感内容，空代理显示 (direct)。 */
    public static String sanitizeForLog(String proxy) {
        if (proxy == null || proxy.trim().isEmpty()) return "(direct)";
        String p = proxy.trim();
        if (ProxyUriParser.isBridgeProtocol(p)) {
            ProxyNode node = ProxyUriParser.parseNode(p, "");
            if (node != null && !node.server.isEmpty() && node.port > 0) {
                return node.protocol + "://" + node.server + ":" + node.port;
            }
            return ProxyProbe.protocolLabel(p).toLowerCase() + "://(redacted)";
        }
        int at = p.indexOf('@');
        if (at < 0) return p;
        int scheme = p.indexOf("://");
        String head = scheme >= 0 ? p.substring(0, scheme + 3) : "";
        return head + p.substring(at + 1);
    }

    /** 统一代理地址格式：补全 scheme（默认 http）；桥接协议原样保留。 */
    public static String normalize(String p) {
        if (ProxyUriParser.isBridgeProtocol(p)) {
            return p;
        }
        String lower = p.toLowerCase();
        if (lower.startsWith("http://") || lower.startsWith("https://")
                || lower.startsWith("socks5://") || lower.startsWith("socks4://")) {
            return p;
        }
        return "http://" + p;
    }
}
