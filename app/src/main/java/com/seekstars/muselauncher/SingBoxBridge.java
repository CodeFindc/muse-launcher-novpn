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

    /** 原子启动结果：消除并发多账号读写静态 lastErrorPermanentConfig 产生的跨号 TOCTOU 竞态。 */
    public static final class StartResult {
        public final String localProxyUrl;
        public final String error;
        public final boolean permanentConfigError;

        public StartResult(String localProxyUrl, String error, boolean permanentConfigError) {
            this.localProxyUrl = localProxyUrl;
            this.error = error == null ? "" : error;
            this.permanentConfigError = permanentConfigError;
        }
    }

    private static final String TAG = "MuseSingBoxBridge";
    private static final long WORKER_STACK_BYTES = 2L * 1024 * 1024;
    public static final int MAX_CONCURRENT_NODES = 16;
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
    private static boolean lastErrorPermanentConfig = false;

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

    public static synchronized boolean isLastErrorPermanentConfig() {
        return lastErrorPermanentConfig;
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
        return ensureStartedDetailed(proxyUri).localProxyUrl;
    }

    public static synchronized StartResult ensureStartedDetailed(String proxyUri) {
        if (proxyUri == null || proxyUri.trim().isEmpty()) {
            stop();
            return new StartResult(null, "empty proxy uri", true);
        }
        String normalized = proxyUri.trim();
        if (engine != null && engine.isRunning()) {
            Integer existingPort = ACTIVE_NODE_PORTS.get(normalized);
            if (existingPort != null && existingPort > 0) {
                activeNodeUri = normalized;
                activeLocalPort = existingPort;
                return new StartResult("http://127.0.0.1:" + existingPort, "", false);
            }
        } else {
            ACTIVE_NODE_PORTS.clear();
        }
        if (engine == null || !engine.isAvailable()) {
            lastError = "sing-box kernel (libbox.aar) not installed";
            lastErrorPermanentConfig = true;
            Log.w(TAG, lastError);
            return new StartResult(null, lastError, true);
        }

        int port = allocateFreeLocalPort();
        if (port <= 0) {
            lastError = "Failed to allocate local loopback port";
            lastErrorPermanentConfig = false;
            return new StartResult(null, lastError, false);
        }

        LinkedHashMap<String, Integer> prevMap = new LinkedHashMap<>(ACTIVE_NODE_PORTS);
        boolean hadRunningHealthy = engine.isRunning() && !prevMap.isEmpty();

        // 先独立校验新节点 URI 能否构造合法 sing-box 配置，失败直接返回且绝不破坏已在线健康节点
        try {
            SingBoxConfigBuilder.buildMultiNodeJson(java.util.Collections.singletonMap(normalized, port));
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            lastError = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            lastErrorPermanentConfig = true;
            Log.w(TAG, "Rejected invalid bridge URI without disrupting healthy nodes: " + lastError);
            return new StartResult(null, lastError, true);
        }

        LinkedHashMap<String, Integer> nextMap = new LinkedHashMap<>(prevMap);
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

        String configJson;
        try {
            configJson = SingBoxConfigBuilder.buildMultiNodeJson(nextMap);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            lastError = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            lastErrorPermanentConfig = true;
            Log.e(TAG, "Failed to build multi-node sing-box config: " + lastError);
            return new StartResult(null, lastError, true);
        }

        try {
            engine.start(baseDir, workDir, tempDir, configJson);
            ACTIVE_NODE_PORTS.clear();
            ACTIVE_NODE_PORTS.putAll(nextMap);
            activeNodeUri = normalized;
            activeLocalPort = port;
            lastError = "";
            lastErrorPermanentConfig = false;
            return new StartResult("http://127.0.0.1:" + port, "", false);
        } catch (Throwable t) {
            Throwable cause = t.getCause() != null ? t.getCause() : t;
            lastError = cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName();
            Log.e(TAG, "Failed to start sing-box bridge: " + lastError);
            // 优先回滚至原有健康节点集合：若回滚成功，证明引擎健康且是新节点配置被内核拒收，直接标记永久配置错防止每 30s 反复重启健康节点
            if (hadRunningHealthy) {
                try {
                    String rollbackJson = SingBoxConfigBuilder.buildMultiNodeJson(prevMap);
                    engine.start(baseDir, workDir, tempDir, rollbackJson);
                    ACTIVE_NODE_PORTS.clear();
                    ACTIVE_NODE_PORTS.putAll(prevMap);
                    lastErrorPermanentConfig = true;
                    return new StartResult(null, lastError, true);
                } catch (Throwable rollbackErr) {
                    Log.e(TAG, "Rollback to healthy sing-box nodes failed: " + rollbackErr.getMessage());
                }
            }
            boolean looksPermanent = isPermanentConfigFailureMessage(lastError);
            lastErrorPermanentConfig = looksPermanent;
            ACTIVE_NODE_PORTS.clear();
            activeNodeUri = "";
            activeLocalPort = -1;
            try {
                engine.stop();
            } catch (Throwable ignored) {
            }
            return new StartResult(null, lastError, looksPermanent);
        }
    }

    private static boolean isPermanentConfigFailureMessage(String msg) {
        if (msg == null || msg.isEmpty()) return false;
        String lower = msg.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("invalid") || lower.contains("parse") || lower.contains("decode")
                || lower.contains("missing") || lower.contains("unsupported") || lower.contains("unknown")
                || lower.contains("uuid") || lower.contains("cipher") || lower.contains("json");
    }

    /** 停止本地桥接并释放全部端口（同步递增代次，作废在途异步启动回调）。 */
    public static synchronized void stop() {
        GENERATION.incrementAndGet();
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
