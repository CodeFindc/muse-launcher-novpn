package com.seekstars.muselauncher;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 轻量级本地崩溃与 sing-box 内核日志收集器（纯本地落盘，绝不上报）：
 * - 捕获未处理 Java 异常写入 files/singbox/last_java_crash.txt；
 * - 读取 sing-box 自动写入的 files/singbox/work/CrashReport-muse.log；
 * - 便于在手机端一键查看/复制真实堆栈，快速定位问题。
 */
public final class CrashLogHelper {

    private static final int MAX_READ_BYTES = 16 * 1024;
    private static volatile boolean installed = false;

    private CrashLogHelper() {
    }

    public static synchronized void install(Context ctx) {
        if (installed || ctx == null) return;
        installed = true;
        final Context app = ctx.getApplicationContext();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                writeJavaCrash(app, thread, throwable);
            } catch (Throwable ignored) {
            }
            if (prev != null) prev.uncaughtException(thread, throwable);
        });
    }

    private static void writeJavaCrash(Context app, Thread thread, Throwable throwable) {
        File dir = new File(app.getFilesDir(), "singbox");
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, "last_java_crash.txt");
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        pw.println("=== Java Crash @ " + ts + " (thread=" + (thread != null ? thread.getName() : "?") + ") ===");
        if (throwable != null) throwable.printStackTrace(pw);
        pw.flush();
        try (FileOutputStream fos = new FileOutputStream(f, false)) {
            fos.write(sw.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    /** 读取最近一次 Java 崩溃与 sing-box 原生崩溃日志；均为空时返回空串。 */
    public static String readCombinedReport(Context ctx) {
        if (ctx == null) return "";
        File base = new File(ctx.getApplicationContext().getFilesDir(), "singbox");
        String javaLog = readTail(new File(base, "last_java_crash.txt"));
        String goLog = readTail(new File(base, "work/CrashReport-muse.log"));
        String lastErr = SingBoxBridge.getLastError();
        StringBuilder sb = new StringBuilder();
        if (!lastErr.isEmpty()) {
            sb.append("=== Last Bridge Error ===\n").append(lastErr).append("\n\n");
        }
        if (!javaLog.isEmpty()) {
            sb.append(javaLog).append("\n\n");
        }
        if (!goLog.isEmpty()) {
            sb.append("=== sing-box Native Log ===\n").append(goLog).append("\n");
        }
        return sb.toString().trim();
    }

    public static void clear(Context ctx) {
        if (ctx == null) return;
        File base = new File(ctx.getApplicationContext().getFilesDir(), "singbox");
        //noinspection ResultOfMethodCallIgnored
        new File(base, "last_java_crash.txt").delete();
        //noinspection ResultOfMethodCallIgnored
        new File(base, "work/CrashReport-muse.log").delete();
    }

    private static String readTail(File f) {
        if (f == null || !f.exists() || f.length() <= 0) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            long len = f.length();
            if (len > MAX_READ_BYTES) {
                long skipped = in.skip(len - MAX_READ_BYTES);
                if (skipped < 0) return "";
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }
}
