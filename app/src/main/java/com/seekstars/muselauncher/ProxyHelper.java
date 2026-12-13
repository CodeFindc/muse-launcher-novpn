package com.seekstars.muselauncher;

import android.os.Handler;
import android.os.Looper;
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
    private static volatile Handler mainHandler;

    private static void postMain(Runnable r) {
        if (r == null) return;
        try {
            Handler h = mainHandler;
            if (h == null) {
                Looper looper = Looper.getMainLooper();
                if (looper != null) {
                    h = new Handler(looper);
                    mainHandler = h;
                }
            }
            if (h != null) {
                h.post(r);
                return;
            }
        } catch (Throwable ignored) {
        }
        r.run();
    }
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
        applyForAccount(-1L, proxy, null);
    }

    public static void apply(String proxy, Runnable onApplied) {
        applyForAccount(-1L, proxy, onApplied);
    }

    public static void applyForAccount(long accountId, String proxy) {
        applyForAccount(accountId, proxy, null);
    }

    /**
     * 按账号应用代理：先设代理，再由调用方加载/激活该账号的 WebView。
     * 若代理是 VLESS/Trojan/SS/Hy2/VMess/TUIC/AnyTLS/sing-box 协议：
     * - 同节点已在运行时 0ms 立即下发 ProxyController；
     * - 否则通过 SingBoxBridge 2MB 栈专用后台线程启动/热重载后再回主线程下发，绝不阻塞或撑爆主线程。
     */
    public static void applyForAccount(long accountId, String proxy, Runnable onApplied) {
        if (!supported()) {
            if (onApplied != null) onApplied.run();
            return;
        }
        String trimmed = proxy == null ? "" : proxy.trim();
        String target = trimmed.isEmpty() ? "" : normalize(trimmed);
        if (target.equals(lastApplied)) {
            if (!ProxyUriParser.isBridgeProtocol(target)
                    || SingBoxBridge.peekRunningLocalProxyUrl(target) != null) {
                lastAppliedAccountId = accountId;
                if (onApplied != null) onApplied.run();
                return;
            }
        }
        try {
            if (controller == null) controller = ProxyController.getInstance();
            if (target.isEmpty()) {
                // 不主动停掉 SingBoxBridge，避免中断其他后台活跃账号的既有代理连接
                controller.clearProxyOverride(EXEC, () -> {
                    if (onApplied != null) postMain(onApplied);
                });
                lastApplied = "";
                lastAppliedAccountId = accountId;
                Log.i("MuseProxy", "apply id=" + accountId + " proxy=(direct)");
            } else if (ProxyUriParser.isBridgeProtocol(target)) {
                String cachedLocal = SingBoxBridge.peekRunningLocalProxyUrl(target);
                if (cachedLocal != null) {
                    applyLocalBridgeOverride(accountId, target, cachedLocal, onApplied);
                } else {
                    SingBoxBridge.ensureStartedAsync(target, (localProxy, err) -> postMain(() -> {
                        if (localProxy == null || localProxy.isEmpty()) {
                            Log.w("MuseProxy", "bridge unavailable for id=" + accountId + " err=" + err);
                            try {
                                controller.clearProxyOverride(EXEC, () -> {
                                    if (onApplied != null) postMain(onApplied);
                                });
                            } catch (Throwable ignored) {
                                if (onApplied != null) onApplied.run();
                            }
                            lastApplied = "";
                            lastAppliedAccountId = accountId;
                        } else {
                            applyLocalBridgeOverride(accountId, target, localProxy, onApplied);
                        }
                    }));
                }
            } else {
                // 不主动停掉 SingBoxBridge，保留其他后台活跃账号的代理隧道
                ProxyConfig config = new ProxyConfig.Builder()
                        .addProxyRule(target)
                        .addDirect()
                        .build();
                controller.setProxyOverride(config, EXEC, () -> {
                    if (onApplied != null) postMain(onApplied);
                });
                lastApplied = target;
                lastAppliedAccountId = accountId;
                Log.i("MuseProxy", "apply id=" + accountId + " proxy=" + sanitizeForLog(target));
            }
        } catch (Throwable ignored) {
            if (onApplied != null) onApplied.run();
        }
    }

    private static void applyLocalBridgeOverride(long accountId, String target, String localProxy, Runnable onApplied) {
        try {
            if (controller == null) controller = ProxyController.getInstance();
            ProxyConfig config = new ProxyConfig.Builder()
                    .addProxyRule(localProxy)
                    .build();
            controller.setProxyOverride(config, EXEC, () -> {
                if (onApplied != null) postMain(onApplied);
            });
            lastApplied = target;
            lastAppliedAccountId = accountId;
            Log.i("MuseProxy", "apply id=" + accountId + " proxy=" + sanitizeForLog(target));
        } catch (Throwable ignored) {
            if (onApplied != null) onApplied.run();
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
