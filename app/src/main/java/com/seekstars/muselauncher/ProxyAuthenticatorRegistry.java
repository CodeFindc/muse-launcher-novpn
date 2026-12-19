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

    private static final ConcurrentHashMap<String, PasswordAuthentication> TABLE = new ConcurrentHashMap<>();
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private ProxyAuthenticatorRegistry() {}

    public static void register(String host, int port, String user, String pass) {
        if (host == null || host.trim().isEmpty() || port <= 0 || user == null) return;
        System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "");
        String key = keyOf(host, port);
        TABLE.put(key, new PasswordAuthentication(user, (pass == null ? "" : pass).toCharArray()));
        ensureInstalled();
    }

    static PasswordAuthentication lookup(String host, int port) {
        if (host == null || host.trim().isEmpty() || port <= 0) return null;
        return TABLE.get(keyOf(host, port));
    }

    static void clearForTests() {
        TABLE.clear();
    }

    private static String keyOf(String host, int port) {
        return host.trim().toLowerCase(Locale.ROOT) + ":" + port;
    }

    private static void ensureInstalled() {
        if (INSTALLED.compareAndSet(false, true)) {
            Authenticator.setDefault(new Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    if (getRequestorType() == RequestorType.PROXY && getRequestingHost() != null) {
                        return lookup(getRequestingHost(), getRequestingPort());
                    }
                    return null;
                }
            });
        }
    }
}
