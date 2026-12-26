package com.shenshang.lvxia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
public class UpdateFeaturesTest {

    private Application app() {
        return RuntimeEnvironment.getApplication();
    }

    @Before
    public void reset() {
        MainActivity.storageAccessForTest = true;
        TestPrivacy.accept();
        PasswordBook b = new PasswordBook(app());
        b.clear();
        OutputSettings os = new OutputSettings(app());
        os.setUnzipDefault(OutputSettings.fallbackBase().getAbsolutePath());
        os.setCompressDefault(OutputSettings.fallbackBase().getAbsolutePath());
    }

    @After
    public void done() {
        MainActivity.storageAccessForTest = null;
    }

    @Test
    public void passwordBook_metaImportAndOrder() throws Exception {
        PasswordBook b = new PasswordBook(app());
        b.add("alpha", "备注A");
        b.add("beta", "备注B");
        assertTrue("已有密码应返回 true", b.rememberMatched("beta"));
        List<PasswordBook.Item> items = b.load();
        assertEquals("命中次数高的排前", "beta", b.ordered().get(0));
        PasswordBook.Item beta = null;
        for (PasswordBook.Item it : items) if (it.pwd.equals("beta")) beta = it;
        assertNotNull(beta);
        assertEquals(1, beta.hits);
        assertEquals("备注B", beta.note);
        assertFalse("最近命中时间应该被写入", beta.last == null || beta.last.isEmpty());

        assertFalse("新密码应返回 false", b.rememberMatched("gamma"));
        List<String> lines = new ArrayList<>();
        for (PasswordBook.Item it : b.load()) {
            if (it.pwd.equals("gamma")) {
                assertEquals("自动命中密码", it.note);
                assertEquals(1, it.hits);
            }
        }
        String txt = "\uFEFFalpha\ndelta\n\n delta \n";
        int added = b.importTxt(new ByteArrayInputStream(txt.getBytes(StandardCharsets.UTF_8)));
        assertEquals("只新增 delta 一条", 1, added);
        boolean hasDelta = false;
        for (PasswordBook.Item it : b.load()) {
            if (it.pwd.equals("delta")) {
                hasDelta = true;
                assertEquals("导入", it.note);
            }
        }
        assertTrue(hasDelta);
        assertFalse("简单密码池不能因为导入出现在常规密码本",
                b.load().stream().anyMatch(it -> it.pwd.equals("742")));
        b.clear();
    }

    @Test
    public void outputSettings_resolvePriority() throws Exception {
        OutputSettings os = new OutputSettings(app());
        os.clearUnzipDefault();
        os.clearCompressDefault();
        assertEquals("", os.getUnzipDefault());
        assertEquals("", os.getCompressDefault());

        File tmp = Files.createTempDirectory("lvxia-out").toFile();
        File src = new File(tmp, "源包.7z");
        Files.write(src.toPath(), new byte[]{1, 2, 3});
        File fallback = new File(tmp, "fallback");
        File defaultDir = new File(tmp, "default");
        File thisDir = new File(tmp, "this");
        assertTrue(defaultDir.mkdirs());
        assertTrue(thisDir.mkdirs());

        os.setUnzipDefault(defaultDir.getAbsolutePath());
        assertEquals(defaultDir.getAbsolutePath(), os.getUnzipDefault());
        assertEquals(defaultDir, os.resolveUnzipDir("", src));
        assertEquals(thisDir, os.resolveUnzipDir(thisDir.getAbsolutePath(), src));

        os.clearUnzipDefault();
        assertEquals("", os.getUnzipDefault());
        assertEquals("清除后回退到源文件旁边", tmp.getAbsoluteFile(), os.resolveUnzipDir("", src));
        assertEquals("content:// 没有真实路径时回退兜底目录", OutputSettings.fallbackBase(),
                os.resolveUnzipDir("", null));
    }

    @Test
    public void util_scanHintsAndSha256() throws Exception {
        File dir = Files.createTempDirectory("lvxia-hint").toFile();
        try (FileOutputStream out = new FileOutputStream(new File(dir, "说明.txt"))) {
            out.write("整合包说明\n解压密码：abc123\n提取码: z9y8\n".getBytes(StandardCharsets.UTF_8));
        }
        List<String> hints = Util.scanPasswordHints(dir);
        assertTrue(hints.contains("abc123"));
        assertTrue(hints.contains("z9y8"));

        File f = new File(dir, "abc.txt");
        Files.write(f.toPath(), "abc".getBytes(StandardCharsets.UTF_8));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                Util.sha256(f));
        assertTrue(Util.DRAG_VERIFY_BAT.contains("SHA-256"));
    }

    @Test
    public void sniffPath_recognizesMagicRegardlessOfSuffix() throws Exception {
        File dir = Files.createTempDirectory("lvxia-sniff").toFile();
        File rar = new File(dir, "伪装后缀.xyz");
        Files.write(rar.toPath(), new byte[]{'R', 'a', 'r', '!', 0x1A, 0x07, 0x01, 0x00});
        assertEquals("rar", ArchiveEngine.sniffPath(rar.getAbsolutePath()));
        File zip = new File(dir, "a.bin");
        Files.write(zip.toPath(), new byte[]{'P', 'K', 3, 4, 0});
        assertEquals("zip", ArchiveEngine.sniffPath(zip.getAbsolutePath()));
        File seven = new File(dir, "b.dat");
        Files.write(seven.toPath(), new byte[]{0x37, 0x7A, (byte) 0xBC, (byte) 0xAF, 0x27, 0x1C});
        assertEquals("7z", ArchiveEngine.sniffPath(seven.getAbsolutePath()));
        File junk = new File(dir, "c.bin");
        Files.write(junk.toPath(), new byte[]{1, 2, 3, 4});
        assertEquals("other", ArchiveEngine.sniffPath(junk.getAbsolutePath()));
    }

    @Test
    public void prepareQueueUris_mergesPollutedVolumesFromFileUris() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        File dir = Files.createTempDirectory("lvxia-qvol").toFile();
        byte[] all = new byte[180000];
        for (int i = 0; i < all.length; i++) all[i] = (byte) (i * 13 + 5);
        File p1 = new File(dir, "OP452.7z.删除汉字部分001");
        File p2 = new File(dir, "OP452.7z.删除汉字部分002");
        try (FileOutputStream o1 = new FileOutputStream(p1); FileOutputStream o2 = new FileOutputStream(p2)) {
            o1.write(all, 0, 70000);
            o2.write(all, 70000, all.length - 70000);
        }
        Method m = MainActivity.class.getDeclaredMethod("prepareQueueUris", List.class);
        m.setAccessible(true);
        List<Uri> out = (List<Uri>) m.invoke(a,
                Arrays.asList(Uri.fromFile(p1), Uri.fromFile(p2)));
        assertEquals(1, out.size());
        File merged = new File(out.get(0).getPath());
        assertEquals("OP452.7z", merged.getName());
        assertTrue("合并后的字节应与原分卷一致", Arrays.equals(all, Files.readAllBytes(merged.toPath())));
        Method cleanup = MainActivity.class.getDeclaredMethod("cleanupQueueTemps");
        cleanup.setAccessible(true);
        cleanup.invoke(a);
        assertFalse("任务收尾应清掉临时合并文件", merged.exists());
    }

    @Test
    public void prepareQueueUris_mergesStandardAndPollutedMixedVolumes() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        File dir = Files.createTempDirectory("lvxia-qvolmixed").toFile();
        byte[] all = new byte[150000];
        for (int i = 0; i < all.length; i++) all[i] = (byte) (i * 7 + 11);
        File p1 = new File(dir, "CHUNBAI.7z.001");
        File p2 = new File(dir, "CHUNBAI.7z.002保留非汉字部分");
        try (FileOutputStream o1 = new FileOutputStream(p1); FileOutputStream o2 = new FileOutputStream(p2)) {
            o1.write(all, 0, 60000);
            o2.write(all, 60000, all.length - 60000);
        }
        Method m = MainActivity.class.getDeclaredMethod("prepareQueueUris", List.class);
        m.setAccessible(true);
        List<Uri> out = (List<Uri>) m.invoke(a,
                Arrays.asList(Uri.fromFile(p1), Uri.fromFile(p2)));
        assertEquals("标准 .001 与插字 .002 应合成一个任务", 1, out.size());
        File merged = new File(out.get(0).getPath());
        assertEquals("CHUNBAI.7z", merged.getName());
        assertTrue("混合命名分卷合并字节应完全一致",
                Arrays.equals(all, Files.readAllBytes(merged.toPath())));
        Method cleanup = MainActivity.class.getDeclaredMethod("cleanupQueueTemps");
        cleanup.setAccessible(true);
        cleanup.invoke(a);
        assertFalse("任务收尾应清掉临时合并文件", merged.exists());
    }

    @Test
    public void archiveEngine_keepsAllRegularPasswordsBeyond80() {
        List<String> all = new ArrayList<>();
        for (int i = 0; i < 90; i++) all.add("MyRegularPwd_" + i);
        all.addAll(PasswordBook.simplePasswords());
        List<String> slow = ArchiveEngine.slowCandidates(all);
        for (int i = 0; i < 90; i++) {
            assertTrue("常规密码本一条都不能截掉：" + i, slow.contains("MyRegularPwd_" + i));
        }
        int simple = 0;
        for (String p : slow) if (PasswordBook.isSimplePassword(p)) simple++;
        assertEquals("只补前 80 条简单密码", 80, simple);
        assertFalse("超出的简单密码不在慢引擎候选里", slow.contains("899"));
    }

    @Test
    public void sevenZip_argsAndUniqueName() throws Exception {
        List<String> seven = SevenZip.buildCompressArgs(new File("7zzs"),
                new File("/tmp/a.7z"), "7z", 9, "pw", 3, 1048576L,
                Arrays.asList("a.txt", "dir"));
        assertTrue(seven.contains("-t7z"));
        assertTrue(seven.contains("-mx9"));
        assertTrue(seven.contains("-mmt=3"));
        assertTrue(seven.contains("-v1048576b"));
        assertTrue(seven.contains("-ppw"));
        assertTrue(seven.contains("-mhe=on"));

        List<String> zip = SevenZip.buildCompressArgs(new File("7zzs"),
                new File("/tmp/a.zip"), "zip", 0, "pw", 2, 0, Arrays.asList("a.txt"));
        assertTrue(zip.contains("-tzip"));
        assertTrue(zip.contains("-mx0"));
        assertFalse(zip.contains("-mhe=on"));

        List<String> test = SevenZip.buildTestArgs(new File("7zzs"), "/tmp/a.rar", "123");
        assertTrue(test.contains("t"));
        assertTrue(test.contains("-p123"));

        File dir = Files.createTempDirectory("lvxia-name").toFile();
        assertEquals("base", SevenZip.uniqueBaseName(dir, "base", "7z"));
        Files.write(new File(dir, "base.7z.001").toPath(), new byte[]{1});
        assertEquals("base(2)", SevenZip.uniqueBaseName(dir, "base", "7z"));
    }

    @Test
    public void compressThreads_defaultAndMaxAreNm1() {
        int expect = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        assertEquals(expect, CompressEngine.maxThreads());
        assertEquals(expect, CompressEngine.defaultThreads());
        CompressEngine.Options o = new CompressEngine.Options();
        assertEquals(expect, o.threads);
        assertEquals(expect, CompressEngine.clampThreads(0, expect));
        assertEquals(expect, CompressEngine.clampThreads(expect + 99, expect));
        assertEquals("填坏/负数回默认 N-1", expect, CompressEngine.clampThreads(-3, expect));
        assertEquals(1, CompressEngine.clampThreads(1, expect));
    }

    @Test
    public void pauseButton_togglesAndBlocksJavaLoops() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        java.lang.reflect.Field bpf = MainActivity.class.getDeclaredField("btnPause");
        bpf.setAccessible(true);
        android.widget.TextView btnPause = (android.widget.TextView) bpf.get(a);
        assertNotNull("任务卡里应该有暂停按钮", btnPause);
        assertEquals("暂停", btnPause.getText().toString());
        assertEquals(android.view.View.GONE, btnPause.getVisibility());

        Thread dummy = new Thread(() -> {
            try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
        });
        dummy.start();
        java.lang.reflect.Field wf = MainActivity.class.getDeclaredField("worker");
        wf.setAccessible(true);
        wf.set(a, dummy);

        java.lang.reflect.Method toggle = MainActivity.class.getDeclaredMethod("togglePause");
        toggle.setAccessible(true);
        toggle.invoke(a);
        java.lang.reflect.Field pf = MainActivity.class.getDeclaredField("paused");
        pf.setAccessible(true);
        assertTrue("点暂停后 paused 应为 true", (Boolean) pf.get(a));
        assertEquals("继续", btnPause.getText().toString());

        java.lang.reflect.Method waitM = MainActivity.class.getDeclaredMethod("waitIfPaused");
        waitM.setAccessible(true);
        Thread waiter = new Thread(() -> {
            try { waitM.invoke(a); } catch (Throwable ignored) { }
        });
        waiter.start();
        waiter.join(180);
        assertTrue("暂停时 Java 引擎的循环应被卡住", waiter.isAlive());

        toggle.invoke(a);
        waiter.join(1500);
        assertFalse("点继续后循环应恢复", waiter.isAlive());
        assertFalse((Boolean) pf.get(a));
        assertEquals("暂停", btnPause.getText().toString());
        dummy.interrupt();
    }

    @Test
    public void ui_hasSeparateDefaultAndThisDirsAndChecks() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        String dump = dumpText(a.getWindow().getDecorView());
        assertTrue(dump.contains("默认解压目录"));
        assertTrue(dump.contains("本次解压到"));
        assertTrue(dump.contains("解压后校验"));
        assertTrue(dump.contains("校验通过后删除原压缩包"));
        assertTrue(dump.contains("穷举简单密码"));

        Field bf = MainActivity.class.getDeclaredField("chkBruteSimple");
        bf.setAccessible(true);
        CheckBox brute = (CheckBox) bf.get(a);
        assertNotNull(brute);
        assertEquals("穷举简单密码", brute.getText().toString());
        assertFalse("穷举简单密码默认必须不勾选", brute.isChecked());

        Field uf = MainActivity.class.getDeclaredField("unzipDefaultEdit");
        uf.setAccessible(true);
        EditText unzipDef = (EditText) uf.get(a);
        assertNotNull(unzipDef);
        assertTrue(unzipDef.getText().toString().contains("小白解压"));

        Method show = MainActivity.class.getDeclaredMethod("showCompressSheet");
        show.setAccessible(true);
        show.invoke(a);
        ShadowLooper.shadowMainLooper().idle();
        assertNotNull(ShadowDialog.getLatestDialog());
        View decor = ShadowDialog.getLatestDialog().getWindow().getDecorView();
        String compDump = dumpText(decor);
        assertTrue(compDump.contains("默认压缩目录"));
        assertTrue(compDump.contains("本次压缩到"));
        assertTrue(compDump.contains("压缩后校验"));
        assertTrue(compDump.contains("校验通过后删除源文件"));
        assertTrue(compDump.contains("生成校验文件"));
        assertTrue(compDump.contains("线程"));

        Field tf = MainActivity.class.getDeclaredField("compThreadsInput");
        tf.setAccessible(true);
        EditText threads = (EditText) tf.get(a);
        assertNotNull(threads);
        assertEquals(String.valueOf(CompressEngine.maxThreads()), threads.getText().toString());
    }

    private String dumpText(View v) {
        StringBuilder sb = new StringBuilder();
        walk(v, sb);
        return sb.toString();
    }

    private void walk(View v, StringBuilder sb) {
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null) sb.append(t).append('\n');
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) walk(g.getChildAt(i), sb);
        }
    }
}