package com.seekstars.muselauncher;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地 sing-box 无 VPN 桥接管理器（单例，线程安全，支持多节点并行端口）。
 *
 * 职责：
 * - 接管 vless://、trojan://、ss://、hy2://、vmess://、tuic://、anytls://、singbox:// 等协议；
 * - 使用 2MB 大栈空间专用后台线程执行 libbox 启动/重载/停机，绝不阻塞或撑爆 Android 主线程栈；
 * - 在单个 sing-box 实例内同时保留最近活跃的最多 4 个节点端口，多账号来回切换 0ms 零重载且不断开旧连接；
 * - 支持测试环境注入自定义 BridgeEngine，无需原生 .so 即可单元测试。
 */
public final class SingBoxBridge {

    public interface StartCallback {
        void onResult(String localProxyUrl, String error);
    }

    private static final String TAG = "MuseSingBoxBridge";
    private static final long WORKER_STACK_BYTES = 2L * 1024 * 1024;
    private static final int MAX_CONCURRENT_NODES = 16;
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

    /** 当前已在 sing-box 实例中运行的节点 URI -> 本地回环端口（按最近使用顺序，最多 4 个） */
    private static final LinkedHashMap<String, Integer> ACTIVE_NODE_PORTS =
            new LinkedHashMap<>(8, 0.75f, true);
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

    /** 若该节点已在并行端口池中运行，立即返回对应本地代理地址（0ms，不阻塞、不重载）；否则返回 null。 */
    public static synchronized String peekRunningLocalProxyUrl(String proxyUri) {
        if (proxyUri == null || proxyUri.trim().isEmpty()) return null;
        if (engine == null || !engine.isRunning()) return null;
        Integer port = ACTIVE_NODE_PORTS.get(proxyUri.trim());
        if (port != null && port > 0) {
            return "http://127.0.0.1:" + port;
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
     * 若节点已在并行端口池中运行，0ms 直接返回；否则将其加入并行端口池并热重载一次。
     */
    public static synchronized String ensureStarted(String proxyUri) {
        if (proxyUri == null || proxyUri.trim().isEmpty()) {
            stop();
            return null;
        }
        String normalized = proxyUri.trim();
        if (engine != null && engine.isRunning()) {
            Integer existingPort = ACTIVE_NODE_PORTS.get(normalized);
            if (existingPort != null && existingPort > 0) {
                activeNodeUri = normalized;
                activeLocalPort = existingPort;
                return "http://127.0.0.1:" + existingPort;
            }
        } else {
            ACTIVE_NODE_PORTS.clear();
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

        LinkedHashMap<String, Integer> nextMap = new LinkedHashMap<>(ACTIVE_NODE_PORTS);
        nextMap.put(normalized, port);
        while (nextMap.size() > MAX_CONCURRENT_NODES) {
            Iterator<String> it = nextMap.keySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
            } else {
                break;
            }
        }

        try {
            String configJson = SingBoxConfigBuilder.buildMultiNodeJson(nextMap);
            engine.start(baseDir, workDir, tempDir, configJson);
            ACTIVE_NODE_PORTS.clear();
            ACTIVE_NODE_PORTS.putAll(nextMap);
            activeNodeUri = normalized;
            activeLocalPort = port;
            lastError = "";
            return "http://127.0.0.1:" + port;
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            lastError = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            Log.e(TAG, "Failed to start sing-box bridge: " + lastError);
            // 若旧节点存在但新节点配置异常，尝试回退仅启动单节点失败时清理状态
            ACTIVE_NODE_PORTS.clear();
            activeNodeUri = "";
            activeLocalPort = -1;
            try {
                engine.stop();
            } catch (Throwable ignored) {
            }
            return null;
        }
    }

    /** 停止本地桥接并释放全部端口。 */
    public static synchronized void stop() {
        ACTIVE_NODE_PORTS.clear();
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
