package com.seekstars.muselauncher;

import android.util.Log;

import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 基于官方 sing-box libbox（io.nekohasekai.libbox）的无 VPN 纯代理引擎。
 *
 * 特点：
 * - 不申请 Android VpnService、不创建 TUN，仅在本地回环启动 mixed/http 代理；
 * - 兼容 sing-box v1.14+（Libbox.newCommandServer + CommandServer.startOrReloadService）
 *   以及旧版 v1.10–v1.13（Libbox.newService + BoxService.start）；
 * - 若构建未内置 app/libs/libbox.aar，isAvailable() 返回 false 并优雅降级，不引发 NoClassDefFoundError。
 */
public final class LibboxEngine implements BridgeEngine {

    private static final String TAG = "MuseSingBox";
    private static final String LIBBOX_CLASS = "io.nekohasekai.libbox.Libbox";
    private static final String SETUP_OPTIONS_CLASS = "io.nekohasekai.libbox.SetupOptions";
    private static final String PLATFORM_INTERFACE_CLASS = "io.nekohasekai.libbox.PlatformInterface";
    private static final String COMMAND_HANDLER_CLASS = "io.nekohasekai.libbox.CommandServerHandler";
    private static final String OVERRIDE_OPTIONS_CLASS = "io.nekohasekai.libbox.OverrideOptions";

    private volatile boolean setupDone = false;
    private volatile Object commandServer;
    private volatile Object legacyService;
    private volatile boolean running = false;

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
        Class<?> libboxClass;
        try {
            libboxClass = Class.forName(LIBBOX_CLASS);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("libbox.aar not bundled in APK");
        }

        ensureSetup(libboxClass, baseDir, workDir, tempDir);

        Class<?> platformIface = Class.forName(PLATFORM_INTERFACE_CLASS);
        Object platformProxy = createSafeProxy(platformIface, "MuseNoVpnPlatformInterface");

        // 优先走 sing-box v1.14+ API：Libbox.newCommandServer(handler, platformInterface) + startOrReloadService
        Method newCommandServer = findMethod(libboxClass, "newCommandServer");
        if (newCommandServer != null) {
            startWithCommandServer(newCommandServer, platformProxy, configJson);
            return;
        }

        // 回退旧版 sing-box v1.10–v1.13 API：Libbox.newService(configJson, platformInterface)
        stop();
        Method newService = libboxClass.getMethod("newService", String.class, platformIface);
        Object service;
        try {
            service = newService.invoke(null, configJson, platformProxy);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getTargetException() != null ? ite.getTargetException() : ite;
            throw new IllegalStateException("newService failed: " + cause.getMessage(), cause);
        }
        if (service == null) {
            throw new IllegalStateException("Libbox.newService returned null");
        }
        try {
            Method startMethod = service.getClass().getMethod("start");
            startMethod.invoke(service);
            legacyService = service;
            running = true;
            Log.i(TAG, "sing-box local bridge started (legacy BoxService)");
        } catch (InvocationTargetException ite) {
            closeQuietly(service, "close");
            Throwable cause = ite.getTargetException() != null ? ite.getTargetException() : ite;
            throw new IllegalStateException("start failed: " + cause.getMessage(), cause);
        } catch (Exception e) {
            closeQuietly(service, "close");
            throw e;
        }
    }

    private void startWithCommandServer(Method newCommandServer, Object platformProxy, String configJson)
            throws Exception {
        if (commandServer == null) {
            Class<?> handlerIface = Class.forName(COMMAND_HANDLER_CLASS);
            Object handlerProxy = createSafeProxy(handlerIface, "MuseNoVpnCommandHandler");
            try {
                commandServer = newCommandServer.invoke(null, handlerProxy, platformProxy);
            } catch (InvocationTargetException ite) {
                Throwable cause = ite.getTargetException() != null ? ite.getTargetException() : ite;
                throw new IllegalStateException("newCommandServer failed: " + cause.getMessage(), cause);
            }
            if (commandServer == null) {
                throw new IllegalStateException("Libbox.newCommandServer returned null");
            }
        }

        Class<?> overrideClass = Class.forName(OVERRIDE_OPTIONS_CLASS);
        Object overrideOpts = overrideClass.getDeclaredConstructor().newInstance();
        Method startOrReload = commandServer.getClass()
                .getMethod("startOrReloadService", String.class, overrideClass);
        try {
            startOrReload.invoke(commandServer, configJson, overrideOpts);
            running = true;
            Log.i(TAG, "sing-box local bridge started/reloaded (v1.14 CommandServer)");
        } catch (InvocationTargetException ite) {
            running = false;
            Throwable cause = ite.getTargetException() != null ? ite.getTargetException() : ite;
            throw new IllegalStateException("startOrReloadService failed: " + cause.getMessage(), cause);
        }
    }

    @Override
    public synchronized void stop() {
        running = false;
        if (commandServer != null) {
            closeQuietly(commandServer, "closeService");
            Log.i(TAG, "sing-box CommandServer service closed");
        }
        if (legacyService != null) {
            closeQuietly(legacyService, "close");
            legacyService = null;
            Log.i(TAG, "sing-box legacy service stopped");
        }
    }

    @Override
    public boolean isRunning() {
        return running && (commandServer != null || legacyService != null);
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
            Class<?> optsClass = Class.forName(SETUP_OPTIONS_CLASS);
            Object opts = optsClass.getDeclaredConstructor().newInstance();
            invokeIfPresent(opts, "setBasePath", base);
            invokeIfPresent(opts, "setWorkingPath", work);
            invokeIfPresent(opts, "setTempPath", tmp);
            invokeIfPresent(opts, "setCrashReportSource", "muse");
            invokeBoolIfPresent(opts, "setFixAndroidStack", true);
            Method setupMethod = libboxClass.getMethod("setup", optsClass);
            setupMethod.invoke(null, opts);
            setupDone = true;
            return;
        } catch (ClassNotFoundException | NoSuchMethodException ignored) {
        }

        Method legacySetup = libboxClass.getMethod(
                "setup", String.class, String.class, String.class, boolean.class);
        legacySetup.invoke(null, base, work, tmp, false);
        setupDone = true;
    }

    private static Method findMethod(Class<?> cls, String name) {
        for (Method m : cls.getMethods()) {
            if (name.equals(m.getName())) return m;
        }
        return null;
    }

    private static void invokeIfPresent(Object target, String methodName, String arg) {
        try {
            Method m = target.getClass().getMethod(methodName, String.class);
            m.invoke(target, arg);
        } catch (Exception ignored) {
        }
    }

    private static void invokeBoolIfPresent(Object target, String methodName, boolean arg) {
        try {
            Method m = target.getClass().getMethod(methodName, boolean.class);
            m.invoke(target, arg);
        } catch (Exception ignored) {
        }
    }

    private static Object createSafeProxy(Class<?> iface, String label) {
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            if ("equals".equals(name)) return proxy == (args != null && args.length > 0 ? args[0] : null);
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            if ("toString".equals(name)) return label;
            if (("writeLog".equals(name) || "writeDebugMessage".equals(name)) && args != null && args.length > 0) {
                Log.d(TAG, String.valueOf(args[0]));
                return null;
            }
            if ("openTun".equals(name)) return -1;

            Class<?> ret = method.getReturnType();
            if (ret == boolean.class || ret == Boolean.class) return false;
            if (ret == int.class || ret == Integer.class) return 0;
            if (ret == long.class || ret == Long.class) return 0L;
            if (ret == String.class) return "";
            // 避免 Go 侧对返回的 Iterator 接口触发 typed-nil 解引用 panic
            if (ret.isInterface() && ret.getSimpleName().endsWith("Iterator")) {
                return createSafeProxy(ret, label + "." + ret.getSimpleName());
            }
            // sing-box v1.14 service.go 在 err==nil 时直接解引用 ConnectionOwner / PlatformUser 字段，不能返回 null
            if ("findConnectionOwner".equals(name) || "lookupUser".equals(name)) {
                try {
                    return ret.getDeclaredConstructor().newInstance();
                } catch (Throwable ignored) {
                    throw new UnsupportedOperationException(name + " not supported in no-VPN mode");
                }
            }
            return null;
        };
        return Proxy.newProxyInstance(
                iface.getClassLoader(),
                new Class<?>[]{iface},
                handler);
    }

    private static void closeQuietly(Object target, String methodName) {
        try {
            Method m = target.getClass().getMethod(methodName);
            m.invoke(target);
        } catch (Exception ignored) {
        }
    }
}
