package com.seekstars.muselauncher;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

/** AttachmentStagingHelper 纯 JVM 单元测试（64 KiB 流式暂存、文件名清洗、体积闸门、取消删残片、过期清理）。 */
public class AttachmentStagingHelperTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void sanitizeUploadFilename_blocksTraversalAndSpecialCharsWhilePreservingExt() {
        assertEquals("IMG_2026_01.jpg", AttachmentStagingHelper.sanitizeUploadFilename("../../etc/IMG 2026:01.jpg"));
        assertEquals("upload.pdf", AttachmentStagingHelper.sanitizeUploadFilename("中文报告.pdf"));
        assertEquals("report_2026_.docx", AttachmentStagingHelper.sanitizeUploadFilename("C:\\Users\\a\\report(2026).docx"));
        assertEquals("upload", AttachmentStagingHelper.sanitizeUploadFilename("..."));
        assertEquals("upload", AttachmentStagingHelper.sanitizeUploadFilename(""));

        String staged1 = AttachmentStagingHelper.makeStagedFileName("photo 1.png");
        String staged2 = AttachmentStagingHelper.makeStagedFileName("photo 1.png");
        assertTrue(staged1.endsWith(".png"));
        assertTrue(staged1.startsWith("photo_1_"));
        assertNotEquals(staged1, staged2);
    }

    @Test
    public void stageStream_copiesMultiChunkAndDeletesPartialOnTooLargeOrEmptyOrCancel() throws Exception {
        File cacheDir = tmp.newFolder("cache");
        File uploadDir = new File(cacheDir, AttachmentStagingHelper.UPLOAD_DIR);

        // 1. 正常跨 64 KiB 分块流式暂存（150 KiB）
        byte[] payload = new byte[150 * 1024];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 31 + 7);
        File staged = AttachmentStagingHelper.stageStream(
                new ByteArrayInputStream(payload), uploadDir, "测试 视频 (1).mp4",
                200 * 1024, new AtomicBoolean(false));
        assertTrue(staged.isFile());
        assertTrue(staged.getName().endsWith(".mp4"));
        assertArrayEquals(payload, Files.readAllBytes(staged.toPath()));

        // 2. 超体积上限 -> 抛 AttachmentTooLargeException 且绝不留残片
        int beforeCount = uploadDir.listFiles().length;
        try {
            AttachmentStagingHelper.stageStream(
                    new ByteArrayInputStream(payload), uploadDir, "huge.bin",
                    64 * 1024, new AtomicBoolean(false));
            fail("Expected AttachmentTooLargeException");
        } catch (AttachmentStagingHelper.AttachmentTooLargeException expected) {
            assertEquals(64 * 1024, expected.maxBytes);
        }
        assertEquals("Partial file must be deleted on oversize", beforeCount, uploadDir.listFiles().length);

        // 3. 空文件 -> 抛 EmptyAttachmentException 且不留空文件
        try {
            AttachmentStagingHelper.stageStream(
                    new ByteArrayInputStream(new byte[0]), uploadDir, "empty.txt",
                    1024, new AtomicBoolean(false));
            fail("Expected EmptyAttachmentException");
        } catch (AttachmentStagingHelper.EmptyAttachmentException expected) {
            // ok
        }
        assertEquals(beforeCount, uploadDir.listFiles().length);

        // 4. 取消 -> 抛 CancellationException 且删残片
        AtomicBoolean cancelled = new AtomicBoolean(true);
        try {
            AttachmentStagingHelper.stageStream(
                    new ByteArrayInputStream("abc".getBytes(StandardCharsets.UTF_8)), uploadDir, "c.txt",
                    1024, cancelled);
            fail("Expected CancellationException");
        } catch (CancellationException expected) {
            // ok
        }
        assertEquals(beforeCount, uploadDir.listFiles().length);

        // 5. 过期清理与全量清理
        staged.setLastModified(System.currentTimeMillis() - 10L * 60L * 60L * 1000L);
        File fresh = AttachmentStagingHelper.stageStream(
                new ByteArrayInputStream("fresh".getBytes(StandardCharsets.UTF_8)), uploadDir, "f.txt",
                1024, null);
        assertEquals(1, AttachmentStagingHelper.wipeStaleStagingFiles(cacheDir, AttachmentStagingHelper.STALE_TTL_MS));
        assertFalse(staged.exists());
        assertTrue(fresh.exists());
        assertEquals(1, AttachmentStagingHelper.wipeAllStagingFiles(cacheDir));
        assertFalse(fresh.exists());
    }
}
