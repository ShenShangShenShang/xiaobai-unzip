package com.shenshang.lvxia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
public class ZipEngineTest {

    private static File sample(String name) throws IOException {
        File dir = new File(System.getProperty("java.io.tmpdir"), "lvxia-zip-samples");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("no tmp dir");
        File dst = new File(dir, name);
        try (InputStream in = ZipEngineTest.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) throw new IOException("缺测试资源 " + name);
            try (FileOutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
        return dst;
    }

    static class Cb implements ArchiveEngine.Cb {
        final List<String> logs = new ArrayList<>();
        public void onLog(String line) { logs.add(line); }
        public void onLayer(int depth, String archiveName) { }
        public void onEntry(String name, long size) { }
        public void onFileProgress(long d, long size) { }
        public void onTotalProgress(long d, long t) { }
        public void onMatchedPassword(String pwd) { }
        public boolean isCancelled() { return false; }
    }

    @Test
    public void 未设置UTF8标志的中文ZIP_文件名与内容都要正确() throws Exception {
        File src = sample("cn.zip");
        File out = Files.createTempDirectory("lvxia-cnzip").toFile();
        ArchiveEngine.LayerResult r = ZipEngine.extract(src, out, new Cb());

        assertEquals("中文 ZIP 应该解压成功：" + r.message, ArchiveEngine.OK, r.code);
        assertEquals(5, r.files);
        assertEquals(9366L, r.bytes);

        File cn = new File(out, "第一层目录/中文文件.txt");
        assertTrue("中文文件名应该原样还原", cn.isFile());
        File deep = new File(out, "第一层目录/第二层目录/深层文件.txt");
        assertTrue("多级中文目录应该还原", deep.isFile());
        assertTrue("根目录中文文件应该还原", new File(out, "说明.txt").isFile());
        File apk = new File(out, "小样本.apk");
        assertTrue("小样本.apk 应该还原", apk.isFile());
        assertEquals(9121L, apk.length());
        assertTrue("空目录也应该建出来", new File(out, "另一个空目录").isDirectory());
    }

    @Test
    public void 密码本加密ZIP_正确密码要解出文件_错误密码要报密码错() throws Exception {
        File src = sample("pw.zip");
        File out = Files.createTempDirectory("lvxia-pwzip").toFile()         ;
        ArchiveEngine.LayerResult ok = ZipEngine.extract(src, out,
                Arrays.asList("wrong", "shenshangNB"), new Cb());
        assertEquals("加密 ZIP 应该用密码本里的密码解开：" + ok.message, ArchiveEngine.OK, ok.code);
        assertEquals(1, ok.files);
        assertEquals("shenshangNB", ok.matchedPassword);
        File f = new File(out, "书密码.txt");
        assertTrue("加密包里的文件应该真实落地", f.isFile());
        assertEquals("book-password-ok", new String(Files.readAllBytes(f.toPath()), "UTF-8").trim());

        File out2 = Files.createTempDirectory("lvxia-pwzip-bad").toFile();
        ArchiveEngine.LayerResult bad = ZipEngine.extract(src, out2,
                Arrays.asList("wrong"), new Cb());
        assertEquals(ArchiveEngine.ERR_PASSWORD, bad.code);
    }

    @Test
    public void 简单密码池里的三位密码_加密ZIP也能自动命中() throws Exception {
        File src = sample("simple742.zip");
        File out = Files.createTempDirectory("lvxia-simplezip").toFile();
        ArchiveEngine.LayerResult r = ZipEngine.extract(src, out,
                PasswordBook.simplePasswords(), new Cb());
        assertEquals("简单密码池应该能解开 742 加密 ZIP：" + r.message, ArchiveEngine.OK, r.code);
        assertEquals("742", r.matchedPassword);
        assertEquals(1, r.files);
        File f = new File(out, "hello.txt");
        assertTrue(f.isFile());
        assertTrue(new String(Files.readAllBytes(f.toPath()), "UTF-8").contains("simple-pool-ok"));
    }

    @Test
    public void 简单密码命中后才会写进常规密码本() throws Exception {
        File src = sample("simple742.zip");
        File out = Files.createTempDirectory("lvxia-simpleflow").toFile();
        PasswordBook book = new PasswordBook(RuntimeEnvironment.getApplication());
        book.clear();
        assertTrue(book.load().isEmpty());
        ArchiveEngine.LayerResult r = ZipEngine.extract(src, out, book.allCandidates(), new Cb());
        assertEquals(ArchiveEngine.OK, r.code);
        assertEquals("742", r.matchedPassword);
        assertTrue("命中的简单密码不能在解开前就写进密码本", book.load().isEmpty());
        book.rememberMatched(r.matchedPassword);
        assertEquals(1, book.load().size());
        assertEquals("742", book.ordered().get(0));
        book.clear();
    }
}
