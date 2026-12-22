package com.shenshang.lvxia;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** GitHub issue #1 / #2 / #3 的安卓纯逻辑回归测试。 */
public class IssueFixTest {

    @Test
    public void pollutedVolume_parseAndEntryFilter() {
        Util.PollutedVolume pv = Util.parsePollutedVolume("OP452.7z.删除汉字部分001");
        assertNotNull(pv);
        assertEquals("OP452.7z", pv.stem);
        assertEquals("删除汉字部分", pv.junk);
        assertEquals(1, pv.num);
        assertNull("标准 .001 不是插字分卷", Util.parsePollutedVolume("OP452.7z.001"));
        assertNull("普通 mp4 不是插字分卷", Util.parsePollutedVolume("video.mp4"));

        assertTrue(Util.isVolumePart("OP452.7z.删除汉字部分001"));
        assertTrue(Util.isArchiveEntryName("OP452.7z.删除汉字部分001"));
        assertFalse("非第一卷不能进批量队列", Util.isArchiveEntryName("OP452.7z.删除汉字部分002"));
        assertTrue(Util.isArchiveEntryName("a.zip"));
        assertTrue(Util.isArchiveEntryName("a.7z.001"));
        assertFalse(Util.isArchiveEntryName("a.7z.002"));
        assertFalse("文档/安装包不当压缩包批量解", Util.isArchiveEntryName("a.docx"));
        assertFalse(Util.isArchiveEntryName("a.apk"));
        assertEquals("OP452", Util.stripArchiveExt("OP452.7z.删除汉字部分001"));
    }

    @Test
    public void pollutedVolumes_mergeInOrder() throws Exception {
        File dir = Files.createTempDirectory("lvxia-pv").toFile();
        File cache = new File(dir, "cache");
        byte[] all = new byte[300000];
        for (int i = 0; i < all.length; i++) all[i] = (byte) (i * 31 + 7);
        int cut1 = 100000, cut2 = 210000;
        write(new File(dir, "OP452.7z.删除汉字部分001"), all, 0, cut1);
        write(new File(dir, "OP452.7z.删除汉字部分002"), all, cut1, cut2);
        write(new File(dir, "OP452.7z.删除汉字部分003"), all, cut2, all.length);
        File first = new File(dir, "OP452.7z.删除汉字部分001");
        File merged = Util.mergePollutedVolumes(first, cache);
        assertNotNull(merged);
        assertTrue(merged.length() == all.length);
        byte[] got = Files.readAllBytes(merged.toPath());
        assertArrayEquals(all, got);
        Util.deleteQuiet(merged);
    }

    @Test
    public void embeddedZip_detectAndCarve() throws Exception {
        File dir = Files.createTempDirectory("lvxia-emb").toFile();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            zos.putNextEntry(new ZipEntry("内容.txt"));
            zos.write("小白解压-内嵌ZIP测试".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        byte[] zipBytes = bos.toByteArray();
        File video = new File(dir, "伪装视频.mp4");
        try (FileOutputStream out = new FileOutputStream(video)) {
            byte[] head = "\u0000\u0000\u0000\u0018ftypmp42".getBytes(StandardCharsets.ISO_8859_1);
            out.write(head);
            byte[] chunk = new byte[64 * 1024];
            for (int i = 0; i < 16; i++) out.write(chunk); // 1MB 前缀
            out.write(zipBytes);
        }
        byte[] raw = Files.readAllBytes(video.toPath());
        assertTrue("应该识别出内嵌 ZIP", ArchiveEngine.hasEmbeddedZip(video));
        File carved = ArchiveEngine.carveEmbeddedZip(video, dir);
        assertNotNull(carved);
        assertEquals(zipBytes.length, carved.length());
        byte[] carvedBytes = Files.readAllBytes(carved.toPath());
        assertArrayEquals(zipBytes, carvedBytes);
        try (ZipFile zf = new ZipFile(carved)) {
            ZipEntry e = zf.getEntry("内容.txt");
            assertNotNull(e);
            try (InputStream in = zf.getInputStream(e)) {
                ByteArrayOutputStream text = new ByteArrayOutputStream();
                byte[] buf = new byte[64];
                int n;
                while ((n = in.read(buf)) > 0) text.write(buf, 0, n);
                assertEquals("小白解压-内嵌ZIP测试", text.toString("UTF-8"));
            }
        }
        // 普通 ZIP 头部没有前缀，不应该被当成“内嵌”
        File plain = new File(dir, "plain.zip");
        Files.write(plain.toPath(), zipBytes);
        assertFalse(ArchiveEngine.hasEmbeddedZip(plain));
        Util.deleteQuiet(carved);
    }

    @Test
    public void zipSuffixAfterVideo_doesNotMistakeRandomData() throws Exception {
        File dir = Files.createTempDirectory("lvxia-notzip").toFile();
        File fake = new File(dir, "movie.mp4");
        byte[] junk = new byte[200000];
        for (int i = 0; i < junk.length; i++) junk[i] = (byte) (i * 17);
        Files.write(fake.toPath(), junk);
        assertFalse(ArchiveEngine.hasEmbeddedZip(fake));
        assertNull(ArchiveEngine.carveEmbeddedZip(fake, dir));
    }

    private static void write(File f, byte[] src, int from, int to) throws Exception {
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(src, from, to - from);
        }
    }
}diff --git a/desktop/test_issues_round.py b/desktop/test_issues_round.py
