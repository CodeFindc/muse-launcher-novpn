package com.seekstars.muselauncher;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地 sing-box 无 VPN 桥接管理器（单例，线程安全）。
 *
 * 职责：
 * - 接管 vless://、trojan://、ss://、hy2://、vmess://、tuic://、anytls://、singbox:// 等协议；
 * - 使用 2MB 大栈空间专用后台线程执行 libbox 启动/重载/停机，绝不阻塞或撑爆 Android 主线程栈；
 * - 命中相同节点时 0ms 零重启直接复用；切回普通代理/直连时自动停机释放资源；
 * - 支持测试环境注入自定义 BridgeEngine，无需原生 .so 即可单元测试。
 */
public final class SingBoxBridge {

    public interface StartCallback {
        void onResult(String localProxyUrl, String error);
    }

    private static final String TAG = "MuseSingBoxBridge";
    private static final long WORKER_STACK_BYTES = 2L * 1024 * 1024;
    private static final AtomicInteger GENERATION = new AtomicInteger(0);
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(null, r, "singbox-worker", WORKER_STACK_BYTES);
        t.setDaemon(true);
        return t;
    });

    private static volatile File baseDir;
    private static volatile File workDir;
    private static volatile File tempDir;
    private static BridgeEngine engine = new LibboxEngine();

    private static String activeNodeUri = "";
    private static int activeLocalPort = -1;
    private static String lastError = "";

    private SingBoxBridge() {
    }

    /** 在 Application / MainActivity 启动时调用一次，初始化工作目录。 */
    public static synchronized void init(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        baseDir = new File(app.getFilesDir(), "singbox");
        workDir = new File(app.getFilesDir(), "singbox/work");
        tempDir = new File(app.getCacheDir(), "singbox_tmp");
    }

    /** 测试专用：注入自定义引擎与目录，并重置运行状态。 */
    static synchronized void setEngineForTest(BridgeEngine customEngine, File dir) {
        stop();
        engine = customEngine != null ? customEngine : new LibboxEngine();
        baseDir = dir;
        workDir = dir;
        tempDir = dir;
        lastError = "";
    }

    public static synchronized boolean isKernelAvailable() {
        return engine != null && engine.isAvailable();
    }

    public static synchronized String getLastError() {
        return lastError == null ? "" : lastError;
    }

    public static synchronized String getActiveLocalProxyUrl() {
        if (activeLocalPort > 0 && engine != null && engine.isRunning()) {
            return "http://127.0.0.1:" + activeLocalPort;
        }
        return "";
    }

    /** 若当前已在运行完全相同的节点，立即返回本地代理地址（0ms，不阻塞）；否则返回 null。 */
    public static synchronized String peekRunningLocalProxyUrl(String proxyUri) {
        if (proxyUri == null || proxyUri.trim().isEmpty()) return null;
        if (proxyUri.trim().equals(activeNodeUri) && activeLocalPort > 0
                && engine != null && engine.isRunning()) {
            return "http://127.0.0.1:" + activeLocalPort;
        }
        return null;
    }

    /** 在 2MB 栈专用后台线程异步启动/重载节点，按代次丢弃过期回调。 */
    public static void ensureStartedAsync(String proxyUri, StartCallback callback) {
        String cached = peekRunningLocalProxyUrl(proxyUri);
        if (cached != null) {
            if (callback != null) callback.onResult(cached, "");
            return;
        }
        final int gen = GENERATION.incrementAndGet();
        WORKER.execute(() -> {
            if (gen != GENERATION.get()) return;
            String url = ensureStarted(proxyUri);
            if (gen != GENERATION.get()) return;
            if (callback != null) {
                callback.onResult(url, url == null ? getLastError() : "");
            }
        });
    }

    /** 异步停止本地桥接（不阻塞主线程）。 */
    public static void stopAsync() {
        GENERATION.incrementAndGet();
        WORKER.execute(SingBoxBridge::stop);
    }

    /**
     * 确保指定桥接节点已启动并返回本地代理地址（如 {@code http://127.0.0.1:41234}）。
     * 失败时返回 null，可通过 {@link #getLastError()} 获取原因。
     */
    public static synchronized String ensureStarted(String proxyUri) {
        if (proxyUri == null || proxyUri.trim().isEmpty()) {
            stop();
            return null;
        }
        String normalized = proxyUri.trim();
        if (normalized.equals(activeNodeUri) && activeLocalPort > 0
                && engine != null && engine.isRunning()) {
            return "http://127.0.0.1:" + activeLocalPort;
        }
        if (engine == null || !engine.isAvailable()) {
            lastError = "sing-box kernel (libbox.aar) not installed";
            Log.w(TAG, lastError);
            return null;
        }

        int port = allocateFreeLocalPort();
        if (port <= 0) {
            lastError = "Failed to allocate local loopback port";
            return null;
        }

        try {
            String configJson = SingBoxConfigBuilder.buildJson(normalized, port);
            engine.start(baseDir, workDir, tempDir, configJson);
            activeNodeUri = normalized;
            activeLocalPort = port;
            lastError = "";
            return "http://127.0.0.1:" + port;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            lastError = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            Log.e(TAG, "Failed to start sing-box bridge: " + lastError);
            activeNodeUri = "";
            activeLocalPort = -1;
            try {
                engine.stop();
            } catch (Throwable ignored) {
            }
            return null;
        }
    }

    /** 停止本地桥接并释放端口。 */
    public static synchronized void stop() {
        activeNodeUri = "";
        activeLocalPort = -1;
        if (engine != null) {
            try {
                engine.stop();
            } catch (Throwable ignored) {
            }
        }
    }

    private static int allocateFreeLocalPort() {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        } catch (IOException e) {
            return -1;
        }
    }
}
