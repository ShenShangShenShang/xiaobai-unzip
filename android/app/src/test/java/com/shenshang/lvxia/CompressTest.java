package com.shenshang.lvxia;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * 压缩引擎实测：生成的包要能被自己的解压引擎再读回来（往返一致）。
 */
@RunWith(RobolectricTestRunner.class)
public class CompressTest {

    private Context ctx() { return RuntimeEnvironment.getApplication(); }

    private static File tempDir(String tag) throws IOException {
        return Files.createTempDirectory("lvxia-zip-" + tag).toFile();
    }

    private static File writeFile(File dir, String name, String content) throws IOException {
        File f = new File(dir, name);
        File parent = f.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
        return f;
    }

    private static CompressEngine.Item item(File f) {
        return new CompressEngine.Item(f.getName(), f.length(), () -> new FileInputStream(f));
    }

    private static CompressEngine.Cb quiet() {
        return new CompressEngine.Cb() {
            public void onProgress(long done, long total, String name) { }
            public void onLog(String line) { }
            public boolean isCancelled() { return false; }
        };
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    @Test
    public void 压缩成7z_再解回来内容一致() throws Exception {
        File src = tempDir("7z");
        File out = tempDir("7zout");
        List<CompressEngine.Item> items = new ArrayList<>();
        items.add(item(writeFile(src, "a.txt", "hello lvxia\n")));
        items.add(item(writeFile(src, "中文 文件.txt", "chinese\n")));

        CompressEngine.Options o = new CompressEngine.Options();
        o.format = "7z"; o.level = 3; o.outDir = out; o.baseName = "包";
        CompressEngine.Result r = CompressEngine.compress(ctx(), o, items, quiet());

        assertEquals(r.message, CompressEngine.OK, r.code);
        assertEquals(1, r.outFiles.size());
        File arc = r.outFiles.get(0);
        assertEquals("包.7z", arc.getName());

        File extractTo = tempDir("7zback");
        ArchiveEngine.DeepResult dr = ArchiveEngine.extractDeepAuto(
                ctx(), arc.getAbsolutePath(), arc.getName(), extractTo,
                new ArrayList<>(), 3, new ArchiveEngine.Cb() {
                    public void onLog(String l) { }
                    public void onLayer(int d, String n) { }
                    public void onEntry(String n, long s) { }
                    public void onFileProgress(long d, long s) { }
                    public void onTotalProgress(long d, long t) { }
                    public void onMatchedPassword(String p) { }
                    public boolean isCancelled() { return false; }
                }, 2);

        assertEquals(dr.message, ArchiveEngine.OK, dr.code);
        assertEquals(2, dr.files);
        assertEquals("hello lvxia\n", new String(Files.readAllBytes(
                new File(dr.rootDir, "a.txt").toPath()), StandardCharsets.UTF_8));
        assertEquals("chinese\n", new String(Files.readAllBytes(
                new File(dr.rootDir, "中文 文件.txt").toPath()), StandardCharsets.UTF_8));
    }

    @Test
    public void 压缩成7z带密码_密码对了才解得开() throws Exception {
        File src = tempDir("pwd");
        File out = tempDir("pwdout");
        CompressEngine.Options o = new CompressEngine.Options();
        o.format = "7z"; o.level = 3; o.outDir = out; o.baseName = "加密包";
        o.password = "神殇NB123";
        CompressEngine.Result r = CompressEngine.compress(ctx(), o,
                Arrays.asList(item(writeFile(src, "secret.txt", "top secret\n")),
                        item(writeFile(src, "b.txt", "b\n"))), quiet());

        assertEquals(r.message, CompressEngine.OK, r.code);
        List<String> pw = Arrays.asList("错的密码", "神殇NB123");

        File ok = tempDir("pwdok");
        ArchiveEngine.DeepResult dr = ArchiveEngine.extractDeepAuto(ctx(),
                r.outFiles.get(0).getAbsolutePath(), r.outFiles.get(0).getName(), ok, pw, 3,
                new ArchiveEngine.Cb() {
                    public void onLog(String l) { }
                    public void onLayer(int d, String n) { }
                    public void onEntry(String n, long s) { }
                    public void onFileProgress(long d, long s) { }
                    public void onTotalProgress(long d, long t) { }
                    public void onMatchedPassword(String p) { }
                    public boolean isCancelled() { return false; }
                }, 2);
        assertEquals(dr.message, ArchiveEngine.OK, dr.code);
        assertEquals("神殇NB123", dr.matchedPassword);
        assertEquals("top secret\n", new String(Files.readAllBytes(
                new File(dr.rootDir, "secret.txt").toPath()), StandardCharsets.UTF_8));

        File bad = tempDir("pwdbad");
        ArchiveEngine.DeepResult drBad = ArchiveEngine.extractDeepAuto(ctx(),
                r.outFiles.get(0).getAbsolutePath(), r.outFiles.get(0).getName(), bad,
                Arrays.asList("x", "y"), 3, new ArchiveEngine.Cb() {
                    public void onLog(String l) { }
                    public void onLayer(int d, String n) { }
                    public void onEntry(String n, long s) { }
                    public void onFileProgress(long d, long s) { }
                    public void onTotalProgress(long d, long t) { }
                    public void onMatchedPassword(String p) { }
                    public boolean isCancelled() { return false; }
                }, 2);
        assertEquals(ArchiveEngine.ERR_PASSWORD, drBad.code);
    }

    @Test
    public void 压缩成zip_能被标准解压库读回() throws Exception {
        File src = tempDir("zip");
        File out = tempDir("zipout");
        CompressEngine.Options o = new CompressEngine.Options();
        o.format = "zip"; o.level = 3; o.outDir = out; o.baseName = "zip包";
        File x = writeFile(src, "x.txt", "x\n");
        File y = writeFile(src, "目录/下面的.txt", "y\n");
        CompressEngine.Result r = CompressEngine.compress(ctx(), o,
                Arrays.asList(new CompressEngine.Item("x.txt", x.length(), () -> new FileInputStream(x)),
                        new CompressEngine.Item("目录/下面的.txt", y.length(), () -> new FileInputStream(y))), quiet());

        assertEquals(r.message, CompressEngine.OK, r.code);
        File arc = r.outFiles.get(0);
        assertEquals("zip包.zip", arc.getName());

        java.util.zip.ZipFile zf = new java.util.zip.ZipFile(arc);
        try {
            assertEquals(2, zf.size());
            assertNotNull(zf.getEntry("x.txt"));
            assertNotNull(zf.getEntry("目录/下面的.txt"));
            java.io.InputStream in = zf.getInputStream(zf.getEntry("x.txt"));
            byte[] b = new byte[64];
            int n = in.read(b);
            in.close();
            assertEquals("x\n", new String(b, 0, n, StandardCharsets.UTF_8));
        } finally {
            zf.close();
        }
    }

    @Test
    public void 仅储存档位不压缩_体积接近原文件() throws Exception {
        File src = tempDir("store");
        File out = tempDir("storeout");
        byte[] data = new byte[200_000];
        new Random(1).nextBytes(data);
        File raw = new File(src, "rnd.bin");
        try (FileOutputStream fo = new FileOutputStream(raw)) { fo.write(data); }

        CompressEngine.Options o = new CompressEngine.Options();
        o.format = "7z"; o.level = 0; o.outDir = out; o.baseName = "store";
        CompressEngine.Result r = CompressEngine.compress(ctx(), o,
                Arrays.asList(item(raw)), quiet());
        assertEquals(CompressEngine.OK, r.code);
        long len = r.outFiles.get(0).length();
        assertTrue("仅储存不该明显大于原文件：" + len, len < data.length + 20000);
    }

    @Test
    public void 分卷_切成三块再拼回_字节完全一致() throws Exception {
        File dir = tempDir("vol");
        byte[] data = new byte[250_000];
        new Random(2).nextBytes(data);
        File whole = new File(dir, "v.7z");
        try (FileOutputStream fo = new FileOutputStream(whole)) { fo.write(data); }
        String before = sha256(whole);

        List<File> parts = CompressEngine.split(whole, "v.7z", 100_000);
        assertEquals(3, parts.size());
        assertEquals("v.7z.001", parts.get(0).getName());
        assertEquals("v.7z.003", parts.get(2).getName());
        assertTrue(parts.get(0).length() <= 100_000);

        File merged = Util.mergeVolumes(parts.get(0), dir);
        assertEquals(before, sha256(merged));
        Util.deleteQuiet(merged);
    }

    @Test
    public void 压缩时分卷_解压端自动合并() throws Exception {
        File src = tempDir("volsrc");
        File out = tempDir("volout");
        byte[] big = new byte[300_000];
        new Random(3).nextBytes(big);
        File raw = new File(src, "big.bin");
        try (FileOutputStream fo = new FileOutputStream(raw)) { fo.write(big); }

        CompressEngine.Options o = new CompressEngine.Options();
        o.format = "7z"; o.level = 0; o.outDir = out; o.baseName = "分卷包";
        o.volumeBytes = 100_000;
        CompressEngine.Result r = CompressEngine.compress(ctx(), o, Arrays.asList(item(raw)), quiet());
        assertEquals(r.message, CompressEngine.OK, r.code);
        assertTrue("应该切出多卷", r.outFiles.size() >= 2);
        assertTrue(r.outFiles.get(0).getName().endsWith(".001"));

        File extractTo = tempDir("volback");
        ArchiveEngine.DeepResult dr = ArchiveEngine.extractDeepAuto(ctx(),
                r.outFiles.get(0).getAbsolutePath(), r.outFiles.get(0).getName(), extractTo,
                new ArrayList<>(), 3, new ArchiveEngine.Cb() {
                    public void onLog(String l) { }
                    public void onLayer(int d, String n) { }
                    public void onEntry(String n, long s) { }
                    public void onFileProgress(long d, long s) { }
                    public void onTotalProgress(long d, long t) { }
                    public void onMatchedPassword(String p) { }
                    public boolean isCancelled() { return false; }
                }, 1);

        assertEquals(dr.message, ArchiveEngine.OK, dr.code);
        assertEquals(1, dr.files);
        File back = new File(dr.rootDir, "big.bin");
        assertTrue(back.isFile());
        assertEquals(big.length, back.length());
        byte[] readBack = Files.readAllBytes(back.toPath());
        assertArrayEquals(big, readBack);
    }

    @Test
    public void 打包文件夹_保留相对路径() throws Exception {
        File src = tempDir("tree");
        File sub = new File(src, "子目录");
        assertTrue(sub.mkdirs());
        List<CompressEngine.Item> items = Arrays.asList(
                new CompressEngine.Item("资料/a.txt", 6, () -> new FileInputStream(writeFile(src, "a.txt", "hello\n"))),
                new CompressEngine.Item("资料/子目录/b.txt", 3, () -> new FileInputStream(writeFile(sub, "b.txt", "bb\n"))));

        File out = tempDir("treeout");
        CompressEngine.Options o = new CompressEngine.Options();
        o.format = "7z"; o.level = 3; o.outDir = out; o.baseName = "目录包";
        CompressEngine.Result r = CompressEngine.compress(ctx(), o, items, quiet());
        assertEquals(r.message, CompressEngine.OK, r.code);

        File extractTo = tempDir("treeback");
        ArchiveEngine.DeepResult dr = ArchiveEngine.extractDeepAuto(ctx(),
                r.outFiles.get(0).getAbsolutePath(), r.outFiles.get(0).getName(), extractTo,
                new ArrayList<>(), 3, new ArchiveEngine.Cb() {
                    public void onLog(String l) { }
                    public void onLayer(int d, String n) { }
                    public void onEntry(String n, long s) { }
                    public void onFileProgress(long d, long s) { }
                    public void onTotalProgress(long d, long t) { }
                    public void onMatchedPassword(String p) { }
                    public boolean isCancelled() { return false; }
                }, 2);
        assertEquals(dr.message, ArchiveEngine.OK, dr.code);
        assertTrue(new File(dr.rootDir, "资料/a.txt").isFile());
        assertTrue(new File(dr.rootDir, "资料/子目录/b.txt").isFile());
    }
}
