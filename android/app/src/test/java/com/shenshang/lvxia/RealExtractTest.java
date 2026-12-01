package com.shenshang.lvxia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 真解压测试：把加密 7z 样本放进测试资源，跑真实的解压代码。
 * （不是模拟 —— 落到磁盘的是真文件，字节数、中文文件名、密码命中全都验。）
 */
@RunWith(RobolectricTestRunner.class)
public class RealExtractTest {

    private Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private static File sample(String name) throws IOException {
        File dir = new File(System.getProperty("java.io.tmpdir"), "lvxia-samples");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("no tmp dir");
        File dst = new File(dir, name);
        try (InputStream in = RealExtractTest.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) throw new IOException("缺测试资源 " + name);
            try (FileOutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
        return dst;
    }

    private static File tempOut(String tag) throws IOException {
        File d = Files.createTempDirectory("lvxia-" + tag).toFile();
        return d;
    }

    static class Cb implements ArchiveEngine.Cb {
        final List<String> logs = new ArrayList<>();
        String matched = "";
        String lastEntry = "";
        long done, total;

        public void onLog(String line) { logs.add(line); }
        public void onLayer(int depth, String archiveName) { }
        public void onEntry(String name, long size) { lastEntry = name; }
        public void onFileProgress(long d, long size) { }
        public void onTotalProgress(long d, long t) { done = d; total = t; }
        public void onMatchedPassword(String pwd) { matched = pwd; }
        public boolean isCancelled() { return false; }
    }

    @Test
    public void 加密7z带加密头_用密码本能解开() throws Exception {
        File src = sample("enc.7z");
        File out = tempOut("enc");
        Cb cb = new Cb();
        List<String> pwds = Arrays.asList("先给个错密码", "神殇NB123");

        ArchiveEngine.DeepResult dr = ArchiveEngine.extractDeepAuto(
                ctx(), src.getAbsolutePath(), "enc.7z", out, pwds, 3, cb, 5);

        assertEquals("应该解压成功，实际：" + dr.message, ArchiveEngine.OK, dr.code);
        assertEquals("神殇NB123", dr.matchedPassword);
        assertEquals(3, dr.files);
        assertEquals(22, dr.bytes);

        File root = dr.rootDir;
        File a = new File(root, "src/a.txt");
        assertTrue("a.txt 应该存在", a.isFile());
        assertEquals("hello lvxia\n", new String(Files.readAllBytes(a.toPath()), StandardCharsets.UTF_8));

        File cn = new File(root, "src/中文 文件.txt");
        assertTrue("中文文件名应该原样还原", cn.isFile());
        assertEquals("chinese\n", new String(Files.readAllBytes(cn.toPath()), StandardCharsets.UTF_8));

        File bin = new File(root, "src/sub/b.bin");
        assertTrue("子目录里的文件应该存在", bin.isFile());
        assertEquals(2, bin.length());
    }

    @Test
    public void 加密7z_密码不对时明确报密码错_不会假成功() throws Exception {
        File src = sample("enc.7z");
        File out = tempOut("bad");
        Cb cb = new Cb();

        ArchiveEngine.DeepResult dr = ArchiveEngine.extractDeepAuto(
                ctx(), src.getAbsolutePath(), "enc.7z", out, Arrays.asList("错的", "也错的"), 3, cb, 5);

        assertEquals(ArchiveEngine.ERR_PASSWORD, dr.code);
        // 失败时不能留下半截垃圾
        long left = 0;
        File root = dr.rootDir;
        if (root != null) {
            long[] c = SevenZip.countTree(root);
            left = c[0];
        }
        assertEquals("错密码不该留下文件", 0, left);
    }

    @Test
    public void 内容加密40MB_解开后大小正确() throws Exception {
        File src = sample("enc2.7z");
        File out = tempOut("enc2");
        Cb cb = new Cb();

        ArchiveEngine.DeepResult dr = ArchiveEngine.extractDeepAuto(
                ctx(), src.getAbsolutePath(), "enc2.7z", out, Arrays.asList("pw"), 3, cb, 1);

        assertEquals(dr.message, ArchiveEngine.OK, dr.code);
        assertEquals(1, dr.files);
        assertEquals(41943040L, dr.bytes);
        File big = new File(dr.rootDir, "big.bin");
        assertTrue(big.isFile());
        assertEquals(41943040L, big.length());
    }

    @Test
    public void 普通未加密7z_不带密码直接解开() throws Exception {
        File src = sample("plain.7z");
        File out = tempOut("plain");
        Cb cb = new Cb();

        ArchiveEngine.DeepResult dr = ArchiveEngine.extractDeepAuto(
                ctx(), src.getAbsolutePath(), "plain.7z", out, new ArrayList<>(), 3, cb, 1);

        assertEquals(dr.message, ArchiveEngine.OK, dr.code);
        assertEquals(1, dr.files);
        assertEquals(200000L, dr.bytes);
        assertTrue(new File(dr.rootDir, "bcjsrc/fake.exe").isFile());
    }

    @Test
    public void 空密码本_加密包直接判密码错而不是崩溃() throws Exception {
        File src = sample("enc.7z");
        File out = tempOut("nopw");
        Cb cb = new Cb();
        ArchiveEngine.DeepResult dr = ArchiveEngine.extractDeepAuto(
                ctx(), src.getAbsolutePath(), "enc.7z", out, new ArrayList<>(), 3, cb, 5);
        assertEquals(ArchiveEngine.ERR_PASSWORD, dr.code);
    }

    @Test
    public void 坏文件_报错而不是死循环() throws Exception {
        File bad = new File(tempOut("junk"), "假的.7z");
        Files.write(bad.toPath(), new byte[]{1, 2, 3, 4, 5, 6, 7, 8});
        File out = tempOut("junkout");
        Cb cb = new Cb();
        ArchiveEngine.DeepResult dr = ArchiveEngine.extractDeepAuto(
                ctx(), bad.getAbsolutePath(), "假的.7z", out, Arrays.asList("x", "y"), 3, cb, 5);
        assertTrue("非压缩包应该报错", dr.code != ArchiveEngine.OK);
        assertTrue("错误信息不能为空", dr.message != null && !dr.message.isEmpty());
    }
}
