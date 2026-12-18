package com.seekstars.muselauncher;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * WebView 附件上传本地暂存层（参考 Hatch 64KiB 流式暂存与清洗设计）：
 * - 64 KiB 流式分块拷贝到 cacheDir/uploads/，绝不整文件读入内存，杜绝大文件 OOM；
 * - 主名按 [^a-zA-Z0-9._-] -> "_" 清洗并防路径穿越，附带递增序号与随机后缀防止并发选多文件重名；
 * - 内置空文件拦截与体积上限闸门（默认 250 MiB），每个分块检查取消，失败或取消必删残片；
 * - 拷贝完成后通过本应用 FileProvider 暴露永久可读的 content:// Uri，解决国产 ROM 第三方相册/文件管理器
 *   返回的临时 Uri 权限瞬时失效导致 WebView 上传失败的问题。
 */
public final class AttachmentStagingHelper {

    public static final int COPY_BUFFER_BYTES = 64 * 1024;
    public static final String UPLOAD_DIR = "uploads";
    public static final long DEFAULT_MAX_FILE_BYTES = 250L * 1024L * 1024L;
    public static final long STALE_TTL_MS = 6L * 60L * 60L * 1000L;

    private static final int MAX_BASE_LEN = 64;
    private static final int MAX_EXT_LEN = 16;
    private static final Pattern UNSAFE_NAME_CHARS = Pattern.compile("[^a-zA-Z0-9._-]");
    private static final Pattern UNSAFE_EXT_CHARS = Pattern.compile("[^a-zA-Z0-9.]");
    private static final AtomicLong UPLOAD_SEQ = new AtomicLong(0);
    private static final SecureRandom RNG = new SecureRandom();

    public static final class AttachmentTooLargeException extends IOException {
        public final long maxBytes;

        public AttachmentTooLargeException(long maxBytes) {
            super("Attachment exceeds max size: " + maxBytes + " bytes");
            this.maxBytes = maxBytes;
        }
    }

    public static final class EmptyAttachmentException extends IOException {
        public EmptyAttachmentException() {
            super("Empty or missing file");
        }
    }

    private AttachmentStagingHelper() {
    }

    /** 清洗上传文件名：主名非法字符压成下划线，保留合法扩展名，天然免疫 ../ 目录穿越。 */
    public static String sanitizeUploadFilename(String rawName) {
        String name = lastPathComponent(rawName);
        if (name.isEmpty()) return "upload";

        int dot = name.lastIndexOf('.');
        String rawBase = dot > 0 ? name.substring(0, dot) : name;
        String rawExt = dot > 0 ? name.substring(dot) : "";

        String cleanBase = UNSAFE_NAME_CHARS.matcher(rawBase).replaceAll("_");
        // 去掉首尾点号，防止 ".." 或 ".hidden"
        while (cleanBase.startsWith(".")) cleanBase = cleanBase.substring(1);
        while (cleanBase.endsWith(".")) cleanBase = cleanBase.substring(0, cleanBase.length() - 1);
        if (cleanBase.isEmpty() || cleanBase.replace("_", "").isEmpty()) {
            cleanBase = "upload";
        }
        if (cleanBase.length() > MAX_BASE_LEN) {
            cleanBase = cleanBase.substring(0, MAX_BASE_LEN);
        }

        String cleanExt = "";
        if (!rawExt.isEmpty()) {
            String filtered = UNSAFE_EXT_CHARS.matcher(rawExt).replaceAll("");
            if (filtered.startsWith(".") && filtered.length() > 1 && !filtered.contains("..")) {
                cleanExt = filtered.length() > MAX_EXT_LEN
                        ? filtered.substring(0, MAX_EXT_LEN) : filtered;
            }
        }
        return cleanBase + cleanExt;
    }

    /** 生成防冲突的暂存文件名：<cleanBase>_<seq36>_<randHex><ext> */
    public static String makeStagedFileName(String displayName) {
        String sanitized = sanitizeUploadFilename(displayName);
        int dot = sanitized.lastIndexOf('.');
        String base = dot > 0 ? sanitized.substring(0, dot) : sanitized;
        String ext = dot > 0 ? sanitized.substring(dot) : "";
        long seq = UPLOAD_SEQ.getAndIncrement();
        String seq36 = Long.toString(seq, 36);
        if (seq36.length() > 4) seq36 = seq36.substring(seq36.length() - 4);
        String randHex = String.format(Locale.ROOT, "%02x", RNG.nextInt(256));
        return base + "_" + seq36 + "_" + randHex + ext;
    }

    /** 64 KiB 流式暂存到指定目录，超限/空文件/取消/IO 异常必删残片（纯 Java，可 JVM 单元测试）。 */
    public static File stageStream(InputStream in, File uploadDir, String displayName,
                                   long maxSizeBytes, AtomicBoolean cancelled) throws IOException {
        if (in == null) {
            throw new IOException("Failed to open input stream");
        }
        if (uploadDir == null) {
            throw new IOException("Upload staging directory is null");
        }
        if (!uploadDir.exists() && !uploadDir.mkdirs() && !uploadDir.isDirectory()) {
            throw new IOException("Failed to create upload staging dir: " + uploadDir);
        }
        long limit = maxSizeBytes > 0 ? maxSizeBytes : DEFAULT_MAX_FILE_BYTES;
        File dest = new File(uploadDir, makeStagedFileName(displayName));
        byte[] buf = new byte[COPY_BUFFER_BYTES];
        long total = 0L;
        try (FileOutputStream out = new FileOutputStream(dest)) {
            while (true) {
                if (cancelled != null && cancelled.get()) {
                    throw new CancellationException("Upload staging cancelled");
                }
                int n = in.read(buf);
                if (n < 0) break;
                if (n == 0) continue;
                if (total + n > limit) {
                    throw new AttachmentTooLargeException(limit);
                }
                out.write(buf, 0, n);
                total += n;
            }
            out.flush();
            if (total <= 0L) {
                throw new EmptyAttachmentException();
            }
            return dest;
        } catch (Throwable t) {
            try {
                dest.delete();
            } catch (Throwable ignored) {
            }
            if (t instanceof IOException) throw (IOException) t;
            if (t instanceof CancellationException) throw (CancellationException) t;
            throw new IOException("Staging failed: " + t.getMessage(), t);
        }
    }

    /** 将系统选择器返回的 content:// Uri 经 64 KiB 流式暂存到 cacheDir/uploads 并转为本应用 FileProvider Uri。 */
    public static Uri stageUri(Context ctx, Uri sourceUri, long maxSizeBytes, AtomicBoolean cancelled)
            throws IOException {
        if (ctx == null || sourceUri == null) {
            throw new IOException("Missing context or source URI");
        }
        String ownAuthority = ctx.getPackageName() + ".fileprovider";
        if ("content".equalsIgnoreCase(sourceUri.getScheme())
                && ownAuthority.equalsIgnoreCase(sourceUri.getAuthority())) {
            // 已经是本应用 FileProvider 暴露的本地文件（如拍照捕获或共享区直投），无需重复拷贝
            return sourceUri;
        }

        ContentResolver cr = ctx.getContentResolver();
        String displayName = resolveDisplayName(cr, sourceUri);
        File uploadDir = new File(ctx.getCacheDir(), UPLOAD_DIR);
        try (InputStream in = openUriInputStream(cr, sourceUri)) {
            if (in == null) {
                throw new IOException("Failed to open input stream for " + sourceUri);
            }
            File staged = stageStream(in, uploadDir, displayName, maxSizeBytes, cancelled);
            return FileProvider.getUriForFile(ctx, ownAuthority, staged);
        }
    }

    /** 打开 content:// 输入流，若遇到云盘虚拟文件导致 openInputStream 失败，自动回退 openTypedAssetFileDescriptor。 */
    public static InputStream openUriInputStream(ContentResolver cr, Uri sourceUri) throws IOException {
        if (cr == null || sourceUri == null) return null;
        try {
            InputStream in = cr.openInputStream(sourceUri);
            if (in != null) return in;
        } catch (FileNotFoundException ignored) {
            // 虚拟文档（如 Google Docs 等）需走 openTypedAssetFileDescriptor
        }
        AssetFileDescriptor afd = cr.openTypedAssetFileDescriptor(sourceUri, "*/*", null);
        if (afd != null) {
            return afd.createInputStream();
        }
        return null;
    }

    /** 清理超过 maxAgeMs 的过期暂存残片（传 0 表示清空全部）。 */
    public static int wipeStaleStagingFiles(File cacheDir, long maxAgeMs) {
        if (cacheDir == null) return 0;
        File dir = new File(cacheDir, UPLOAD_DIR);
        if (!dir.isDirectory()) return 0;
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return 0;
        long cutoff = maxAgeMs > 0 ? (System.currentTimeMillis() - maxAgeMs) : Long.MAX_VALUE;
        int deleted = 0;
        for (File f : files) {
            if (f != null && f.isFile() && (maxAgeMs <= 0 || f.lastModified() < cutoff)) {
                if (f.delete()) deleted++;
            }
        }
        return deleted;
    }

    public static int wipeAllStagingFiles(File cacheDir) {
        return wipeStaleStagingFiles(cacheDir, 0L);
    }

    static String lastPathComponent(String path) {
        if (path == null) return "";
        String s = path.trim();
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        return slash >= 0 ? s.substring(slash + 1).trim() : s;
    }

    private static String resolveDisplayName(ContentResolver cr, Uri uri) {
        String name = null;
        if (cr != null && "content".equalsIgnoreCase(uri.getScheme())) {
            try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (idx >= 0) name = c.getString(idx);
                }
            } catch (Exception ignored) {
            }
        }
        if (name == null || name.trim().isEmpty()) {
            name = uri.getLastPathSegment();
        }
        name = lastPathComponent(name);
        if (name.isEmpty()) name = "upload";
        if (name.lastIndexOf('.') <= 0 && cr != null) {
            try {
                String mime = cr.getType(uri);
                if (mime != null) {
                    String ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime);
                    if (ext != null && !ext.isEmpty()) {
                        name = name + "." + ext;
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return name;
    }
}
