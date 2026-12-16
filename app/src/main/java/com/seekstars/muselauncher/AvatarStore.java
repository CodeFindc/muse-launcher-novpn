package com.seekstars.muselauncher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.net.Uri;
import android.util.AtomicFile;
import android.util.LruCache;

import com.caverock.androidsvg.SVG;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** 图片/SVG 头像导入、裁方及原子保存；缓存位图可以被多个界面借用，不能手动回收。 */
final class AvatarStore {
    private static final int MAX_INPUT_BYTES = 8 * 1024 * 1024;
    private static final int MAX_SVG_BYTES = 1024 * 1024;
    private static final int MAX_DECODE = 1024;
    private static final int OUT_SIZE = 256;
    private static final LruCache<String, Bitmap> CACHE = new LruCache<>(4 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getAllocationByteCount();
        }
    };

    private AvatarStore() {
    }

    static File file(Context c, long id) {
        return new File(new File(c.getFilesDir(), "avatars"), "acct_" + id + ".png");
    }

    /** 页面自动同步的 Muse 形象头像文件（v2 精准顶部形象，独立存放，不覆盖用户手动上传的 acct_<id>.png） */
    static File museFile(Context c, long id) {
        return new File(new File(c.getFilesDir(), "avatars"), "muse_v2_" + id + ".png");
    }

    static File museFrameFile(Context c, long id, int index) {
        return new File(new File(c.getFilesDir(), "avatars"), "muse_v2_" + id + "_f" + index + ".png");
    }

    /** 按视频 URL 哈希缓存的 MP4/WebM 文件（同账号切换 idle/working/making_something 零重复下载） */
    static File museVideoCacheFile(Context c, String videoUrl) {
        String ext = (videoUrl != null && videoUrl.toLowerCase(Locale.ROOT).contains(".webm")) ? ".webm" : ".mp4";
        String hash = ProxyUriParser.stableId("vid", videoUrl == null ? "" : videoUrl);
        return new File(new File(c.getFilesDir(), "avatars"), "muse_vid_" + hash + ext);
    }

    static File museActiveVideoPointerFile(Context c, long id) {
        return new File(new File(c.getFilesDir(), "avatars"), "muse_vid_active_" + id + ".txt");
    }

    private static final java.util.Map<Long, String> ACTIVE_VIDEO_PATH_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 获取该账号当前活跃的本地缓存 Muse 视频路径；不存在返回 null。 */
    static String loadMuseVideoPath(Context c, long id) {
        String cached = ACTIVE_VIDEO_PATH_CACHE.get(id);
        if (cached != null) {
            if (!cached.isEmpty() && new File(cached).exists()) return cached;
            if (cached.isEmpty()) return null;
        }
        File ptr = museActiveVideoPointerFile(c, id);
        if (!ptr.exists()) {
            ACTIVE_VIDEO_PATH_CACHE.put(id, "");
            return null;
        }
        try (InputStream in = new AtomicFile(ptr).openRead()) {
            String path = new String(readAll(in), StandardCharsets.UTF_8).trim();
            if (!path.isEmpty() && new File(path).exists()) {
                ACTIVE_VIDEO_PATH_CACHE.put(id, path);
                return path;
            }
        } catch (Exception ignored) {
        }
        ACTIVE_VIDEO_PATH_CACHE.put(id, "");
        return null;
    }

    /** 检查该 URL 是否已缓存到本地；若已缓存直接切指针返回路径（0ms）。 */
    static String activateCachedMuseVideoIfExists(Context c, long id, String videoUrl) {
        File target = museVideoCacheFile(c, videoUrl);
        if (!target.exists() || target.length() <= 0) return null;
        setActiveMuseVideoPath(c, id, target.getAbsolutePath());
        return target.getAbsolutePath();
    }

    /** 原子写入下载好的 MP4/WebM 视频字节并设为该账号当前活跃视频，返回本地路径。 */
    static String persistMuseVideo(Context c, long id, String videoUrl, byte[] videoBytes) {
        if (videoBytes == null || videoBytes.length < 256 || videoBytes.length > MuseAvatarHelper.MAX_VIDEO_BYTES) {
            return null;
        }
        File target = museVideoCacheFile(c, videoUrl);
        return writeAndActivateMuseVideo(c, id, target, videoBytes);
    }

    /**
     * 按视频内容 SHA-256 去重缓存（用于 blob:https://muse.ai/... 这类每次刷新 URL 都会变的视频源）：
     * 若相同内容的视频已在本地缓存，0 磁盘写入直接切换活跃指针，并清理旧版多帧 PNG。
     */
    static String persistMuseVideoByBytes(Context c, long id, String mimeHint, byte[] videoBytes) {
        if (videoBytes == null || videoBytes.length < 256 || videoBytes.length > MuseAvatarHelper.MAX_VIDEO_BYTES) {
            return null;
        }
        String hash = sha256HexPrefix(videoBytes);
        boolean isWebm = (mimeHint != null && mimeHint.toLowerCase(Locale.ROOT).contains("webm"))
                || (videoBytes.length >= 4
                && (videoBytes[0] & 0xFF) == 0x1A
                && (videoBytes[1] & 0xFF) == 0x45
                && (videoBytes[2] & 0xFF) == 0xDF
                && (videoBytes[3] & 0xFF) == 0xA3);
        String ext = isWebm ? ".webm" : ".mp4";
        File target = new File(new File(c.getFilesDir(), "avatars"), "muse_vid_" + hash + ext);
        if (target.exists() && target.length() == videoBytes.length) {
            setActiveMuseVideoPath(c, id, target.getAbsolutePath());
            clearLegacyMuseFrames(c, id);
            return target.getAbsolutePath();
        }
        return writeAndActivateMuseVideo(c, id, target, videoBytes);
    }

    private static String writeAndActivateMuseVideo(Context c, long id, File target, byte[] videoBytes) {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        AtomicFile atomic = new AtomicFile(target);
        FileOutputStream out = null;
        try {
            out = atomic.startWrite();
            out.write(videoBytes);
            atomic.finishWrite(out);
            out = null;
            setActiveMuseVideoPath(c, id, target.getAbsolutePath());
            clearLegacyMuseFrames(c, id);
            pruneOldVideoCache(parent);
            return target.getAbsolutePath();
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            if (out != null) atomic.failWrite(out);
        }
    }

    private static void clearLegacyMuseFrames(Context c, long id) {
        MUSE_FRAME_CACHE.remove(id);
        for (int i = 1; i < MuseAvatarHelper.MAX_ANIM_FRAMES; i++) {
            File old = museFrameFile(c, id, i);
            if (old.exists()) {
                new AtomicFile(old).delete();
            }
        }
    }

    private static String sha256HexPrefix(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(data);
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8 && i < dig.length; i++) {
                sb.append(String.format(Locale.ROOT, "%02x", dig[i] & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(java.util.Arrays.hashCode(data));
        }
    }

    private static void setActiveMuseVideoPath(Context c, long id, String absPath) {
        ACTIVE_VIDEO_PATH_CACHE.put(id, absPath);
        AtomicFile atomic = new AtomicFile(museActiveVideoPointerFile(c, id));
        FileOutputStream out = null;
        try {
            out = atomic.startWrite();
            out.write(absPath.getBytes(StandardCharsets.UTF_8));
            atomic.finishWrite(out);
            out = null;
        } catch (IOException | RuntimeException ignored) {
        } finally {
            if (out != null) atomic.failWrite(out);
        }
    }

    private static void pruneOldVideoCache(File dir) {
        if (dir == null || !dir.isDirectory()) return;
        File[] vids = dir.listFiles((d, name) -> name.startsWith("muse_vid_")
                && (name.endsWith(".mp4") || name.endsWith(".webm")));
        if (vids == null || vids.length <= 16) return;
        java.util.Arrays.sort(vids, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = 16; i < vids.length; i++) {
            //noinspection ResultOfMethodCallIgnored
            vids[i].delete();
        }
    }

    private static final java.util.Map<Long, java.util.List<Bitmap>> MUSE_FRAME_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    static Bitmap loadMuse(Context c, long id) {
        File f = museFile(c, id);
        synchronized (CACHE) {
            Bitmap hit = CACHE.get(f.getAbsolutePath());
            if (hit != null && !hit.isRecycled()) return hit;
        }
        byte[] raw = savedMuseBytes(c, id);
        Bitmap bmp = raw != null ? decode(raw, OUT_SIZE) : null;
        if (bmp != null) {
            synchronized (CACHE) {
                CACHE.put(f.getAbsolutePath(), bmp);
            }
        }
        return bmp;
    }

    /** 加载该账号的 Muse 动态头像帧列表（若仅有静态图则返回 1 帧，无则返回空）。 */
    static java.util.List<Bitmap> loadMuseFrames(Context c, long id) {
        java.util.List<Bitmap> cached = MUSE_FRAME_CACHE.get(id);
        if (cached != null && !cached.isEmpty()) return cached;
        java.util.List<Bitmap> frames = new java.util.ArrayList<>();
        Bitmap f0 = loadMuse(c, id);
        if (f0 != null) frames.add(f0);
        for (int i = 1; i < MuseAvatarHelper.MAX_ANIM_FRAMES; i++) {
            File ff = museFrameFile(c, id, i);
            if (!ff.exists()) break;
            try (InputStream in = new AtomicFile(ff).openRead()) {
                Bitmap b = decode(readAll(in), 128);
                if (b != null) frames.add(b);
            } catch (Exception ignored) {
                break;
            }
        }
        if (!frames.isEmpty()) {
            MUSE_FRAME_CACHE.put(id, frames);
        }
        return frames;
    }

    static byte[] savedMuseBytes(Context c, long id) {
        try (InputStream in = new AtomicFile(museFile(c, id)).openRead()) {
            return readAll(in);
        } catch (IOException | SecurityException e) {
            return null;
        }
    }

    static void evictMuse(long id) {
        MUSE_FRAME_CACHE.remove(id);
        synchronized (CACHE) {
            String suffix = File.separator + "muse_v2_" + id + ".png";
            for (String key : CACHE.snapshot().keySet()) {
                if (key.endsWith(suffix)) CACHE.remove(key);
            }
        }
    }

    static void clearMuse(Context c, long id) {
        MUSE_FRAME_CACHE.remove(id);
        ACTIVE_VIDEO_PATH_CACHE.remove(id);
        synchronized (CACHE) {
            CACHE.remove(museFile(c, id).getAbsolutePath());
        }
        new AtomicFile(museFile(c, id)).delete();
        new AtomicFile(museActiveVideoPointerFile(c, id)).delete();
        for (int i = 1; i < MuseAvatarHelper.MAX_ANIM_FRAMES; i++) {
            new AtomicFile(museFrameFile(c, id, i)).delete();
        }
    }

    /** 将从页面抓到的多帧动态图片保存为 muse_v2_<id>.png + muse_v2_<id>_f1..N.png。 */
    static boolean persistMuseFrames(Context c, long id, java.util.List<byte[]> rawFrames) {
        if (rawFrames == null || rawFrames.isEmpty()) return false;
        boolean changed = persistMuseFromRaw(c, id, rawFrames.get(0));
        int count = Math.min(rawFrames.size(), MuseAvatarHelper.MAX_ANIM_FRAMES);
        for (int i = 1; i < count; i++) {
            byte[] raw = rawFrames.get(i);
            if (raw == null || raw.length == 0) continue;
            Bitmap bmp = decode(raw, 128);
            if (bmp == null) continue;
            byte[] png;
            try {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                if (!bmp.compress(Bitmap.CompressFormat.PNG, 90, bytes)) continue;
                png = bytes.toByteArray();
            } finally {
                bmp.recycle();
            }
            AtomicFile atomic = new AtomicFile(museFrameFile(c, id, i));
            FileOutputStream out = null;
            try {
                out = atomic.startWrite();
                out.write(png);
                atomic.finishWrite(out);
                out = null;
                changed = true;
            } catch (IOException | RuntimeException ignored) {
            } finally {
                if (out != null) atomic.failWrite(out);
            }
        }
        for (int i = count; i < MuseAvatarHelper.MAX_ANIM_FRAMES; i++) {
            File old = museFrameFile(c, id, i);
            if (old.exists()) {
                new AtomicFile(old).delete();
                changed = true;
            }
        }
        if (changed) {
            evictMuse(id);
        }
        return changed;
    }

    /** 将从页面抓到的原始图片字节裁方为 256x256 PNG 并原子写入 muse_<id>.png。 */
    static boolean persistMuseFromRaw(Context c, long id, byte[] rawImage) {
        if (rawImage == null || rawImage.length == 0 || rawImage.length > MAX_INPUT_BYTES) return false;
        Bitmap bmp = decode(rawImage, OUT_SIZE);
        if (bmp == null) return false;
        byte[] png;
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, bytes)) return false;
            png = bytes.toByteArray();
        } finally {
            bmp.recycle();
        }
        if (java.util.Arrays.equals(png, savedMuseBytes(c, id))) return false;
        AtomicFile atomic = new AtomicFile(museFile(c, id));
        FileOutputStream out = null;
        try {
            out = atomic.startWrite();
            out.write(png);
            atomic.finishWrite(out);
            out = null;
            if (!java.util.Arrays.equals(png, savedMuseBytes(c, id))) return false;
            evictMuse(id);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            if (out != null) atomic.failWrite(out);
        }
    }

    /** 从本地已缓存的 Muse 状态视频提取首帧作为静态兜底图（自愈历史上可能残留的错误兜底图）。 */
    static boolean persistMusePosterFromVideo(Context c, long id, String videoPath) {
        if (videoPath == null || videoPath.isEmpty()) return false;
        File vf = new File(videoPath);
        if (!vf.exists() || vf.length() < 256) return false;
        android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
        Bitmap frame = null;
        Bitmap cropped = null;
        try {
            mmr.setDataSource(videoPath);
            frame = mmr.getFrameAtTime(0, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame == null) return false;
            int side = Math.min(frame.getWidth(), frame.getHeight());
            if (side <= 0) return false;
            int sx = (frame.getWidth() - side) / 2;
            int sy = (frame.getHeight() - side) / 2;
            cropped = Bitmap.createBitmap(OUT_SIZE, OUT_SIZE, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(cropped);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
            canvas.drawBitmap(frame, new Rect(sx, sy, sx + side, sy + side),
                    new Rect(0, 0, OUT_SIZE, OUT_SIZE), paint);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (!cropped.compress(Bitmap.CompressFormat.PNG, 95, bytes)) return false;
            byte[] png = bytes.toByteArray();
            if (java.util.Arrays.equals(png, savedMuseBytes(c, id))) return false;
            AtomicFile atomic = new AtomicFile(museFile(c, id));
            FileOutputStream out = null;
            try {
                out = atomic.startWrite();
                out.write(png);
                atomic.finishWrite(out);
                out = null;
                evictMuse(id);
                return true;
            } finally {
                if (out != null) atomic.failWrite(out);
            }
        } catch (Throwable ignored) {
            return false;
        } finally {
            if (cropped != null && !cropped.isRecycled()) cropped.recycle();
            if (frame != null && !frame.isRecycled()) frame.recycle();
            try {
                mmr.release();
            } catch (Throwable ignored) {
            }
        }
    }

    static File poolFile(Context c, String poolId) {
        String safe = poolId == null ? "pool" : poolId.replaceAll("[^A-Za-z0-9_-]", "_");
        return new File(new File(c.getFilesDir(), "avatars"), "pool_" + safe + ".png");
    }

    static Bitmap loadPool(Context c, String poolId) {
        if (poolId == null || poolId.isEmpty()) return null;
        File f = poolFile(c, poolId);
        synchronized (CACHE) {
            Bitmap hit = CACHE.get(f.getAbsolutePath());
            if (hit != null && !hit.isRecycled()) return hit;
        }
        byte[] raw = savedPoolBytes(c, poolId);
        Bitmap bmp = raw != null ? decode(raw, OUT_SIZE) : null;
        if (bmp != null) {
            synchronized (CACHE) {
                CACHE.put(f.getAbsolutePath(), bmp);
            }
        }
        return bmp;
    }

    static byte[] savedPoolBytes(Context c, String poolId) {
        try (InputStream in = new AtomicFile(poolFile(c, poolId)).openRead()) {
            return readAll(in);
        } catch (IOException | SecurityException e) {
            return null;
        }
    }

    static void evictPool(String poolId) {
        if (poolId == null || poolId.isEmpty()) return;
        String safe = poolId.replaceAll("[^A-Za-z0-9_-]", "_");
        synchronized (CACHE) {
            String suffix = File.separator + "pool_" + safe + ".png";
            for (String key : CACHE.snapshot().keySet()) {
                if (key.endsWith(suffix)) CACHE.remove(key);
            }
        }
    }

    static void clearPool(Context c, String poolId) {
        if (poolId == null || poolId.isEmpty()) return;
        File f = poolFile(c, poolId);
        synchronized (CACHE) {
            CACHE.remove(f.getAbsolutePath());
        }
        new AtomicFile(f).delete();
    }

    static boolean persistPool(Context c, String poolId, byte[] png) {
        if (poolId == null || poolId.isEmpty() || png == null || png.length == 0 || png.length > MAX_INPUT_BYTES) return false;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(png, 0, png.length, bounds);
        if (bounds.outWidth != OUT_SIZE || bounds.outHeight != OUT_SIZE) return false;
        AtomicFile atomic = new AtomicFile(poolFile(c, poolId));
        FileOutputStream out = null;
        try {
            out = atomic.startWrite();
            out.write(png);
            atomic.finishWrite(out);
            out = null;
            if (!java.util.Arrays.equals(png, savedPoolBytes(c, poolId))) return false;
            evictPool(poolId);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            if (out != null) atomic.failWrite(out);
        }
    }

    static Bitmap load(Context c, long id) {
        File f = file(c, id);
        synchronized (CACHE) {
            Bitmap hit = CACHE.get(f.getAbsolutePath());
            if (hit != null && !hit.isRecycled()) return hit;
        }
        byte[] raw = savedBytes(c, id);
        Bitmap bmp = raw != null ? decode(raw, OUT_SIZE) : null;
        if (bmp != null) {
            synchronized (CACHE) {
                CACHE.put(f.getAbsolutePath(), bmp);
            }
        }
        return bmp;
    }

    static byte[] savedBytes(Context c, long id) {
        try (InputStream in = new AtomicFile(file(c, id)).openRead()) {
            return readAll(in);
        } catch (IOException | SecurityException e) {
            return null;
        }
    }

    static void evict(long id) {
        synchronized (CACHE) {
            String suffix = File.separator + "acct_" + id + ".png";
            for (String key : CACHE.snapshot().keySet()) {
                if (key.endsWith(suffix)) CACHE.remove(key);
            }
        }
    }

    static void clear(Context c, long id) {
        synchronized (CACHE) {
            CACHE.remove(file(c, id).getAbsolutePath());
        }
        new AtomicFile(file(c, id)).delete();
    }

    /** 系统内存紧张或退到后台时清空位图缓存（磁盘文件保留，下次按需重新解码） */
    static void trimMemory() {
        synchronized (CACHE) {
            CACHE.evictAll();
        }
    }

    /** 只返回标准化 PNG 草稿，不保存选择器 URI，不需要长期媒体权限。 */
    static byte[] readAndConvert(Context c, Uri uri) {
        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            Bitmap bmp = decode(readAll(in), OUT_SIZE);
            if (bmp == null) return null;
            try {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                return bmp.compress(Bitmap.CompressFormat.PNG, 100, bytes)
                        ? bytes.toByteArray() : null;
            } finally {
                bmp.recycle();
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** 失败回滚旧文件；null/损坏的草稿在打开目标文件之前拒绝。 */
    static boolean persist(Context c, long id, byte[] png) {
        if (png == null || png.length == 0 || png.length > MAX_INPUT_BYTES) return false;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(png, 0, png.length, bounds);
        if (bounds.outWidth != OUT_SIZE || bounds.outHeight != OUT_SIZE) return false;
        AtomicFile atomic = new AtomicFile(file(c, id));
        FileOutputStream out = null;
        try {
            out = atomic.startWrite();
            out.write(png);
            atomic.finishWrite(out);
            out = null;
            // finishWrite 对“重命名失败”只记日志不抛异常（如目标被目录占用），
            // 必须读回校验，否则会出现假成功并静默丢头像。
            if (!java.util.Arrays.equals(png, savedBytes(c, id))) return false;
            evict(id);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            if (out != null) atomic.failWrite(out);
        }
    }

    static Bitmap shortcutIcon(Context c, Account a) {
        Bitmap img = null;
        if (a != null) {
            img = a.hasImage ? load(c, a.id) : loadMuse(c, a.id);
        }
        return renderShortcutIcon(img, a != null ? a.avatar : "m");
    }

    static Bitmap poolShortcutIcon(Context c, MergedPoolStore.MergedAccountPool pool, Account fallbackMember) {
        Bitmap img = null;
        String text = "m";
        if (pool != null) {
            if (pool.hasImage) img = loadPool(c, pool.id);
            if (img == null && pool.avatar != null && !pool.avatar.trim().isEmpty()) {
                text = pool.avatar;
            } else if (img == null && fallbackMember != null) {
                img = fallbackMember.hasImage ? load(c, fallbackMember.id) : loadMuse(c, fallbackMember.id);
                text = fallbackMember.avatar;
            }
        }
        return renderShortcutIcon(img, text);
    }

    private static Bitmap renderShortcutIcon(Bitmap img, String rawAvatar) {
        final int size = 192;
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        float radius = size * 0.275f;
        Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        bg.setColor(0xFFFFFFFF);
        cv.drawRoundRect(new RectF(0, 0, size, size), radius, radius, bg);
        if (img != null) {
            Bitmap square = centerCropSquare(img, size);
            Paint src = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            src.setShader(new BitmapShader(square, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
            cv.drawRoundRect(new RectF(0, 0, size, size), radius, radius, src);
            if (square != img) square.recycle();
            return out;
        }
        String text = AvatarTile.normalize(rawAvatar);
        Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
        tp.setColor(0xFF2F7CF6);
        tp.setTypeface(Typeface.create("serif", Typeface.BOLD_ITALIC));
        float px = 108f;
        tp.setTextSize(px);
        while (px > 1f && (tp.measureText(text) > size * AvatarTile.WIDTH_BUDGET
                || tp.getFontMetrics().descent - tp.getFontMetrics().ascent
                > size * AvatarTile.WIDTH_BUDGET)) {
            tp.setTextSize(px -= 1f);
        }
        Paint.FontMetrics fm = tp.getFontMetrics();
        cv.drawText(text, (size - tp.measureText(text)) / 2f,
                (size - fm.descent - fm.ascent) / 2f, tp);
        return out;
    }

    private static Bitmap decode(byte[] raw, int size) {
        if (raw == null || raw.length == 0) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                if ((long) bounds.outWidth * bounds.outHeight > 100_000_000L) return null;
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight);
                options.inPreferredConfig = Bitmap.Config.ARGB_8888;
                Bitmap src = BitmapFactory.decodeByteArray(raw, 0, raw.length, options);
                if (src == null) return null;
                Bitmap result = centerCropSquare(src, size);
                if (result != src) src.recycle();
                return result;
            }
            return decodeSvg(raw, size);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Bitmap decodeSvg(byte[] raw, int size) {
        if (raw.length > MAX_SVG_BYTES) return null;
        String xml = new String(raw, StandardCharsets.UTF_8);
        String lower = xml.toLowerCase(Locale.ROOT);
        // SVG 是静态矢量图，不允许实体、嵌入位图或外部资源；避免解析与位图解压炸弹。
        if (lower.contains("<!doctype") || lower.contains("<!entity")
                || lower.contains("<image") || lower.contains(":image")
                || xml.chars().filter(ch -> ch == '<').count() > 4000) return null;
        try {
            SVG.setInternalEntitiesEnabled(false);
            SVG svg = SVG.getFromInputStream(new ByteArrayInputStream(raw));
            float w = svg.getDocumentWidth();
            float h = svg.getDocumentHeight();
            if (!Float.isFinite(w) || !Float.isFinite(h) || w <= 0 || h <= 0) {
                RectF viewBox = svg.getDocumentViewBox();
                if (viewBox == null || viewBox.isEmpty()) return null;
                w = viewBox.width();
                h = viewBox.height();
            }
            if (!Float.isFinite(w) || !Float.isFinite(h) || w <= 0 || h <= 0) return null;
            if (svg.getDocumentViewBox() == null) {
                svg.setDocumentViewBox(0f, 0f, w, h);
            }
            float scale = size / Math.max(w, h);
            int width = Math.max(1, Math.round(w * scale));
            int height = Math.max(1, Math.round(h * scale));
            svg.setDocumentWidth(width);
            svg.setDocumentHeight(height);
            Bitmap src = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            svg.renderToCanvas(new Canvas(src));
            Bitmap result = centerCropSquare(src, size);
            if (result != src) src.recycle();
            return result;
        } catch (Exception e) {
            return null;
        }
    }

    private static int sampleSize(int width, int height) {
        int sample = 1;
        while (Math.max(width, height) / sample > MAX_DECODE) sample *= 2;
        return sample;
    }

    /** 用 Canvas 直接裁剪缩放，始终不回收借用的源位图。 */
    private static Bitmap centerCropSquare(Bitmap src, int size) {
        if (src.getWidth() == size && src.getHeight() == size) return src;
        int side = Math.min(src.getWidth(), src.getHeight());
        int x = (src.getWidth() - side) / 2;
        int y = (src.getHeight() - side) / 2;
        Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        new Canvas(out).drawBitmap(src, new Rect(x, y, x + side, y + side),
                new Rect(0, 0, size, size), new Paint(Paint.FILTER_BITMAP_FLAG));
        return out;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted() || bytes.size() + n > MAX_INPUT_BYTES)
                throw new IOException("头像文件过大或导入已取消");
            bytes.write(buffer, 0, n);
        }
        return bytes.toByteArray();
    }
}
