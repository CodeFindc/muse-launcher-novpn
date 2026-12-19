package com.seekstars.muselauncher;

import java.net.Authenticator;
import java.net.PasswordAuthentication;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 进程级统一代理认证注册表：
 * - 整个 JVM 进程仅调用一次 {@link Authenticator#setDefault(Authenticator)}，彻底避免
 *   NativeNoiseClient / JarvisFsClient / MediaDownloadHelper 互相覆盖全局 Authenticator；
 * - 按 {@code host:port} 精确匹配凭据，支持多账号不同带账密代理并发不串用。
 */
public final class ProxyAuthenticatorRegistry {

    private static final class ScopedCredential {
        final String key;
        final PasswordAuthentication auth;

        ScopedCredential(String key, PasswordAuthentication auth) {
            this.key = key;
            this.auth = auth;
        }
    }

    private static final ConcurrentHashMap<String, PasswordAuthentication> TABLE = new ConcurrentHashMap<>();
    private static final ThreadLocal<ScopedCredential> THREAD_CRED = new ThreadLocal<>();
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private ProxyAuthenticatorRegistry() {}

    public static void register(String host, int port, String user, String pass) {
        if (host == null || host.trim().isEmpty() || port <= 0 || user == null) return;
        System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "");
        String key = keyOf(host, port);
        TABLE.put(key, new PasswordAuthentication(user, (pass == null ? "" : pass).toCharArray()));
        ensureInstalled();
    }

    /** 线程作用域凭据（优先于全局表）：支持多账号共用同一住宅 SOCKS5 网关（同 host:port 不同 session 用户名）并发零串号。 */
    public static void setThreadCredential(String host, int port, String user, String pass) {
        if (host == null || host.trim().isEmpty() || port <= 0 || user == null) return;
        System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "");
        ensureInstalled();
        THREAD_CRED.set(new ScopedCredential(
                keyOf(host, port),
                new PasswordAuthentication(user, (pass == null ? "" : pass).toCharArray())));
    }

    public static void clearThreadCredential() {
        THREAD_CRED.remove();
    }

    static PasswordAuthentication lookup(String host, int port) {
        if (host == null || host.trim().isEmpty() || port <= 0) return null;
        String key = keyOf(host, port);
        ScopedCredential scoped = THREAD_CRED.get();
        if (scoped != null && key.equals(scoped.key)) {
            return scoped.auth;
        }
        return TABLE.get(key);
    }

    static void clearForTests() {
        THREAD_CRED.remove();
        TABLE.clear();
    }

    private static String keyOf(String host, int port) {
        String h = host.trim().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]") && h.length() > 2) {
            h = h.substring(1, h.length() - 1);
        }
        return h + ":" + port;
    }

    private static void ensureInstalled() {
        if (INSTALLED.compareAndSet(false, true)) {
            Authenticator.setDefault(new Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    String proto = getRequestingProtocol();
                    boolean isProxyOrSocks = getRequestorType() == RequestorType.PROXY
                            || "SOCKS5".equalsIgnoreCase(proto)
                            || "SOCKS".equalsIgnoreCase(proto);
                    if (isProxyOrSocks && getRequestingHost() != null) {
                        return lookup(getRequestingHost(), getRequestingPort());
                    }
                    return null;
                }
            });
        }
    }
}
