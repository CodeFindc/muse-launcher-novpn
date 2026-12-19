package com.seekstars.muselauncher;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import java.util.concurrent.Executor;

/**
 * 按账号应用/清除 WebView 代理（严格 Fail-Closed）：
 * - 若账号配置了代理但桥接/下发失败，立即下发本地黑洞代理（http://127.0.0.1:1）阻断直连与串用前一号 IP，
 *   并通过 ApplyCallback.onDone(false, err) 明确通知调用方中止 loadUrl 并展示错误遮罩；
 * - 同目标代理且桥接已就绪时 0ms 跳过重复 ProxyController 下发。
 */
public class ProxyHelper {

    public interface ApplyCallback {
        void onDone(boolean ok, String error);
    }

    private static final String FAIL_CLOSED_SINKHOLE = "http://127.0.0.1:1";
    private static final String FAIL_CLOSED_SENTINEL = "__FAIL_CLOSED__";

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

    /** 记录最近一次已下发给 ProxyController 的归一化值，避免重复重置网络栈 */
    private static String lastApplied;
    /** 最近一次应用代理的账号 id（-1 表示未指定账号的通用调用） */
    private static long lastAppliedAccountId = -1;

    private ProxyHelper() {
    }

    public static boolean supported() {
        return WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE);
    }

    public static String normalizedProxyKey(String proxy) {
        String trimmed = proxy == null ? "" : proxy.trim();
        return trimmed.isEmpty() ? "" : normalize(trimmed);
    }

    public static void apply(String proxy) {
        applyForAccount(-1L, proxy, (ApplyCallback) null);
    }

    public static void apply(String proxy, Runnable onApplied) {
        applyForAccount(-1L, proxy, onApplied);
    }

    public static void applyForAccount(long accountId, String proxy) {
        applyForAccount(accountId, proxy, (ApplyCallback) null);
    }

    /** 兼容旧 Runnable 回调：仅在代理真正生效（ok==true）时触发 onApplied。 */
    public static void applyForAccount(long accountId, String proxy, Runnable onApplied) {
        applyForAccount(accountId, proxy, onApplied == null ? null : (ok, err) -> {
            if (ok) onApplied.run();
        });
    }

    /**
     * 按账号应用代理（严格 Fail-Closed）：
     * - 空代理 -> 清除覆盖走直连；
     * - 桥接协议（vless/anytls/hy2/...）-> 通过 SingBoxBridge 16 端口池异步就绪后下发；失败则挂黑洞代理并回调 onDone(false, err)；
     * - 标准 http/https/socks5 -> 下发单规则代理（不加 addDirect()），异常时挂黑洞并回调 onDone(false, err)。
     */
    public static void applyForAccount(long accountId, String proxy, ApplyCallback callback) {
        String target = normalizedProxyKey(proxy);
        if (!supported()) {
            boolean ok = target.isEmpty();
            if (callback != null) postMain(() -> callback.onDone(ok, ok ? "" : "WebView 不支持代理覆盖"));
            return;
        }
        if (target.equals(lastApplied)) {
            if (!ProxyUriParser.isBridgeProtocol(target)
                    || SingBoxBridge.peekRunningLocalProxyUrl(target) != null) {
                lastAppliedAccountId = accountId;
                if (callback != null) postMain(() -> callback.onDone(true, ""));
                return;
            }
        }
        try {
            if (controller == null) controller = ProxyController.getInstance();
            if (target.isEmpty()) {
                controller.clearProxyOverride(EXEC, () -> {
                    if (callback != null) postMain(() -> callback.onDone(true, ""));
                });
                lastApplied = "";
                lastAppliedAccountId = accountId;
                Log.i("MuseProxy", "apply id=" + accountId + " proxy=(direct)");
            } else if (ProxyUriParser.isBridgeProtocol(target)) {
                String cachedLocal = SingBoxBridge.peekRunningLocalProxyUrl(target);
                if (cachedLocal != null) {
                    applyLocalBridgeOverride(accountId, target, cachedLocal, callback);
                } else {
                    SingBoxBridge.ensureStartedAsync(target, (localProxy, err) -> postMain(() -> {
                        if (localProxy == null || localProxy.isEmpty()) {
                            String reason = (err != null && !err.isEmpty()) ? err : "sing-box 桥接启动失败";
                            Log.w("MuseProxy", "bridge failed (fail-closed sinkhole) id=" + accountId + " err=" + reason);
                            applyFailClosedSinkhole(accountId, reason, callback);
                        } else {
                            applyLocalBridgeOverride(accountId, target, localProxy, callback);
                        }
                    }));
                }
            } else {
                // Fail-Closed：显式配置代理时不附加 addDirect()，防止代理异常时静默回退直连泄露本机真实 IP
                ProxyConfig config = new ProxyConfig.Builder()
                        .addProxyRule(target)
                        .build();
                controller.setProxyOverride(config, EXEC, () -> {
                    if (callback != null) postMain(() -> callback.onDone(true, ""));
                });
                lastApplied = target;
                lastAppliedAccountId = accountId;
                Log.i("MuseProxy", "apply id=" + accountId + " proxy=" + sanitizeForLog(target));
            }
        } catch (Throwable t) {
            String err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            if (target.isEmpty()) {
                if (callback != null) postMain(() -> callback.onDone(true, ""));
            } else {
                applyFailClosedSinkhole(accountId, err, callback);
            }
        }
    }

    private static void applyLocalBridgeOverride(long accountId, String target, String localProxy,
                                                 ApplyCallback callback) {
        try {
            if (controller == null) controller = ProxyController.getInstance();
            ProxyConfig config = new ProxyConfig.Builder()
                    .addProxyRule(localProxy)
                    .build();
            controller.setProxyOverride(config, EXEC, () -> {
                if (callback != null) postMain(() -> callback.onDone(true, ""));
            });
            lastApplied = target;
            lastAppliedAccountId = accountId;
            Log.i("MuseProxy", "apply id=" + accountId + " proxy=" + sanitizeForLog(target));
        } catch (Throwable t) {
            String err = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            applyFailClosedSinkhole(accountId, err, callback);
        }
    }

    /** 真正 Fail-Closed：下发不可达本地黑洞代理，阻止直连真实 IP 或串用上一个账号代理。 */
    private static void applyFailClosedSinkhole(long accountId, String reason, ApplyCallback callback) {
        lastApplied = FAIL_CLOSED_SENTINEL;
        lastAppliedAccountId = accountId;
        try {
            if (controller == null) controller = ProxyController.getInstance();
            ProxyConfig sinkhole = new ProxyConfig.Builder()
                    .addProxyRule(FAIL_CLOSED_SINKHOLE)
                    .build();
            controller.setProxyOverride(sinkhole, EXEC, () -> {
                if (callback != null) postMain(() -> callback.onDone(false, reason));
            });
        } catch (Throwable ignored) {
            if (callback != null) postMain(() -> callback.onDone(false, reason));
        }
    }

    /**
     * 将任意账号代理配置解析为 HttpURLConnection / WebView 可直接连接的代理地址：
     * - 桥接协议（vless:// 等）通过 SingBoxBridge 转为 http://127.0.0.1:<port>；
     * - 标准 http/https/socks5 原样归一化返回；
     * - 空串或桥接不可用返回空串。
     */
    public static final class ResolveResult {
        public final String effectiveProxy;
        public final String error;
        public final boolean permanentConfigError;

        public ResolveResult(String effectiveProxy, String error, boolean permanentConfigError) {
            this.effectiveProxy = effectiveProxy == null ? "" : effectiveProxy;
            this.error = error == null ? "" : error;
            this.permanentConfigError = permanentConfigError;
        }
    }

    public static String resolveEffectiveProxy(String rawProxy) {
        return resolveEffectiveProxyDetailed(rawProxy).effectiveProxy;
    }

    /** 原子解析账号代理（返回不可变 ResolveResult，避免并发多账号读取 SingBoxBridge 静态错误字段产生竞态）。 */
    public static ResolveResult resolveEffectiveProxyDetailed(String rawProxy) {
        if (rawProxy == null || rawProxy.trim().isEmpty()) return new ResolveResult("", "", false);
        String target = normalize(rawProxy.trim());
        if (ProxyUriParser.isBridgeProtocol(target)) {
            SingBoxBridge.StartResult sr = SingBoxBridge.ensureStartedDetailed(target);
            return new ResolveResult(sr.localProxyUrl != null ? sr.localProxyUrl : "", sr.error, sr.permanentConfigError);
        }
        return new ResolveResult(target, "", false);
    }

    /** 判断代理是否支持 SOCKS5 UDP Associate（sing-box mixed 入站或显式 socks5 代理），可供本地 TURN 转发 WebRTC UDP。 */
    public static boolean supportsSocks5Udp(String rawProxy) {
        String target = normalizedProxyKey(rawProxy);
        if (target.isEmpty()) return false;
        if (ProxyUriParser.isBridgeProtocol(target)) return true;
        String lower = target.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("socks5://") || lower.startsWith("socks5h://");
    }

    /** 解析账号对应的 SOCKS5 UDP 上游地址（sing-box mixed 本地端口或 socks5 代理服务器）。 */
    public static LocalTurnProxyServer.Socks5Upstream resolveSocks5Upstream(String rawProxy) {
        String target = normalizedProxyKey(rawProxy);
        if (target.isEmpty()) return null;
        if (ProxyUriParser.isBridgeProtocol(target)) {
            String local = SingBoxBridge.peekRunningLocalProxyUrl(target);
            if (local == null || local.isEmpty()) {
                local = SingBoxBridge.ensureStarted(target);
            }
            if (local == null || local.isEmpty()) return null;
            try {
                java.net.URI u = java.net.URI.create(local);
                if (u.getHost() != null && u.getPort() > 0) {
                    return new LocalTurnProxyServer.Socks5Upstream(u.getHost(), u.getPort(), "", "");
                }
            } catch (Exception ignored) {
            }
            return null;
        }
        String lower = target.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("socks5://") || lower.startsWith("socks5h://")) {
            try {
                java.net.URI u = java.net.URI.create(target);
                if (u.getHost() != null && u.getPort() > 0) {
                    String user = "";
                    String pass = "";
                    String ui = u.getRawUserInfo();
                    if (ui != null && !ui.isEmpty()) {
                        int colon = ui.indexOf(':');
                        if (colon >= 0) {
                            user = java.net.URLDecoder.decode(ui.substring(0, colon), "UTF-8");
                            pass = java.net.URLDecoder.decode(ui.substring(colon + 1), "UTF-8");
                        } else {
                            user = java.net.URLDecoder.decode(ui, "UTF-8");
                        }
                    }
                    return new LocalTurnProxyServer.Socks5Upstream(u.getHost(), u.getPort(), user, pass);
                }
            } catch (Exception ignored) {
            }
        }
        return null;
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
                || lower.startsWith("socks5://") || lower.startsWith("socks5h://")
                || lower.startsWith("socks4://")) {
            return p;
        }
        return "http://" + p;
    }
}
