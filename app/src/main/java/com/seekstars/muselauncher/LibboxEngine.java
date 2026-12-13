package com.seekstars.muselauncher;

import android.util.Log;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 基于官方 sing-box libbox（io.nekohasekai.libbox）的无 VPN 纯代理引擎。
 *
 * 特点：
 * - 不申请 Android VpnService、不创建 TUN，仅在本地回环启动 mixed/http 代理；
 * - 通过反射兼容 sing-box 1.10（4 参数 setup）与 1.11+/1.12+（SetupOptions setup）两种 API；
 * - 若构建未内置 app/libs/libbox.aar，isAvailable() 返回 false 并优雅降级，不引发 NoClassDefFoundError。
 */
public final class LibboxEngine implements BridgeEngine {

    private static final String TAG = "MuseSingBox";
    private static final String LIBBOX_CLASS = "io.nekohasekai.libbox.Libbox";
    private static final String SETUP_OPTIONS_CLASS = "io.nekohasekai.libbox.SetupOptions";
    private static final String PLATFORM_INTERFACE_CLASS = "io.nekohasekai.libbox.PlatformInterface";

    private volatile boolean setupDone = false;
    private volatile Object activeService;

    @Override
    public boolean isAvailable() {
        try {
            Class.forName(LIBBOX_CLASS);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public synchronized void start(File baseDir, File workDir, File tempDir, String configJson) throws Exception {
        stop();
        Class<?> libboxClass;
        try {
            libboxClass = Class.forName(LIBBOX_CLASS);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("libbox.aar not bundled in APK");
        }

        ensureSetup(libboxClass, baseDir, workDir, tempDir);

        Class<?> platformIface = Class.forName(PLATFORM_INTERFACE_CLASS);
        Object platformProxy = createNoVpnPlatformInterface(platformIface);

        Method newService = libboxClass.getMethod("newService", String.class, platformIface);
        Object service;
        try {
            service = newService.invoke(null, configJson, platformProxy);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            Throwable cause = ite.getTargetException() != null ? ite.getTargetException() : ite;
            throw new IllegalStateException("newService failed: " + cause.getMessage(), cause);
        }
        if (service == null) {
            throw new IllegalStateException("Libbox.newService returned null");
        }
        try {
            Method startMethod = service.getClass().getMethod("start");
            startMethod.invoke(service);
            activeService = service;
            Log.i(TAG, "sing-box local bridge started");
        } catch (java.lang.reflect.InvocationTargetException ite) {
            closeQuietly(service);
            Throwable cause = ite.getTargetException() != null ? ite.getTargetException() : ite;
            throw new IllegalStateException("start failed: " + cause.getMessage(), cause);
        } catch (Exception e) {
            closeQuietly(service);
            throw e;
        }
    }

    @Override
    public synchronized void stop() {
        if (activeService != null) {
            closeQuietly(activeService);
            activeService = null;
            Log.i(TAG, "sing-box local bridge stopped");
        }
    }

    @Override
    public boolean isRunning() {
        return activeService != null;
    }

    private void ensureSetup(Class<?> libboxClass, File baseDir, File workDir, File tempDir) throws Exception {
        if (setupDone) return;
        if (baseDir != null && !baseDir.exists()) baseDir.mkdirs();
        if (workDir != null && !workDir.exists()) workDir.mkdirs();
        if (tempDir != null && !tempDir.exists()) tempDir.mkdirs();

        String base = baseDir != null ? baseDir.getAbsolutePath() : "";
        String work = workDir != null ? workDir.getAbsolutePath() : base;
        String tmp = tempDir != null ? tempDir.getAbsolutePath() : work;

        try {
            // sing-box 1.11+ / 1.12+: Libbox.setup(SetupOptions)
            Class<?> optsClass = Class.forName(SETUP_OPTIONS_CLASS);
            Object opts = optsClass.getDeclaredConstructor().newInstance();
            invokeIfPresent(opts, "setBasePath", base);
            invokeIfPresent(opts, "setWorkingPath", work);
            invokeIfPresent(opts, "setTempPath", tmp);
            Method setupMethod = libboxClass.getMethod("setup", optsClass);
            setupMethod.invoke(null, opts);
            setupDone = true;
            return;
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
        }

        // sing-box 1.10 fallback: Libbox.setup(String, String, String, boolean)
        Method legacySetup = libboxClass.getMethod(
                "setup", String.class, String.class, String.class, boolean.class);
        legacySetup.invoke(null, base, work, tmp, false);
        setupDone = true;
    }

    private static void invokeIfPresent(Object target, String methodName, String arg) {
        try {
            Method m = target.getClass().getMethod(methodName, String.class);
            m.invoke(target, arg);
        } catch (Exception ignored) {
        }
    }

    /**
     * 提供纯代理模式（无 VPN/TUN）的 PlatformInterface 动态代理实现：
     * - usePlatformAutoDetectInterfaceControl() -> false
     * - useProcFS() -> false
     * - autoDetectInterfaceControl(fd) -> no-op
     * - 其余查询返回安全零值，避免空指针。
     */
    private static Object createNoVpnPlatformInterface(Class<?> platformIface) {
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            if ("equals".equals(name)) return proxy == (args != null && args.length > 0 ? args[0] : null);
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            if ("toString".equals(name)) return "MuseNoVpnPlatformInterface";
            if ("writeLog".equals(name) && args != null && args.length > 0) {
                Log.d(TAG, String.valueOf(args[0]));
                return null;
            }
            if ("openTun".equals(name)) return -1;

            Class<?> ret = method.getReturnType();
            if (ret == boolean.class || ret == Boolean.class) return false;
            if (ret == int.class || ret == Integer.class) return 0;
            if (ret == long.class || ret == Long.class) return 0L;
            if (ret == String.class) return "";
            return null;
        };
        return Proxy.newProxyInstance(
                platformIface.getClassLoader(),
                new Class<?>[]{platformIface},
                handler);
    }

    private static void closeQuietly(Object service) {
        try {
            Method close = service.getClass().getMethod("close");
            close.invoke(service);
        } catch (Exception ignored) {
        }
    }
}
