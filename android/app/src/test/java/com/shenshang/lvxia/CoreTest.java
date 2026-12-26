package com.shenshang.lvxia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 桌面 JVM 上的验证：UI 能不能搭起来、密码本、工具类、文件出口。
 * 原生 libarchive 是 Android .so，在这里加载不了，所以解压内核本身不在本测试范围内。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
public class CoreTest {

    private Application app() {
        return RuntimeEnvironment.getApplication();
    }

    @Before
    public void 同意隐私政策() {
        TestPrivacy.accept();
    }

    // ---------------------------------------------------------------- Util

    @Test
    public void safeName_blocksZipSlip() {
        assertEquals("etc/passwd", Util.safeName("../../etc/passwd"));
        assertEquals("a/b.txt", Util.safeName("/a/b.txt").replace('\\', '/'));
        assertFalse(Util.safeName("..").contains(".."));
        assertFalse(Util.safeName("..\\..\\x").contains(".."));
    }

    @Test
    public void stripArchiveExt_handlesDisguisedSuffix() {
        assertEquals("片子", Util.stripArchiveExt("片子.zip删除"));
        assertEquals("片子", Util.stripArchiveExt("片子.rar.lz4"));
        assertEquals("片子.r10", Util.stripArchiveExt("片子.r10.rar"));
        assertEquals("片子", Util.stripArchiveExt("片子"));
        assertEquals("a.b", Util.stripArchiveExt("a.b.7z"));
    }

    @Test
    public void looksArchive_acceptsDisguiseAndPlain() {
        assertTrue(Util.looksArchive("x.zip"));
        assertTrue(Util.looksArchive("x.zip删除"));
        assertTrue(Util.looksArchive("x.rar.lz4"));
        assertTrue(Util.looksArchive("X.ZIP"));
        assertFalse(Util.looksArchive("x.mp4"));
    }

    @Test
    public void isVolumePart_detects() {
        assertTrue(Util.isVolumePart("a.r00"));
        assertTrue(Util.isVolumePart("a.part1.rar"));
        assertTrue(Util.isVolumePart("a.001"));
        assertFalse(Util.isVolumePart("a.zip"));
    }

    @Test
    public void size_formats() {
        assertEquals("0 B", Util.size(0));
        assertTrue(Util.size(1536).contains("1.5"));
        assertTrue(Util.size(5L * 1024 * 1024 * 1024L).contains("GB"));
    }

    @Test
    public void mimeOf_commonTypes() {
        assertEquals("image/jpeg", Util.mimeOf("a.JPG"));
        assertEquals("video/mp4", Util.mimeOf("a.mp4"));
        assertEquals("application/pdf", Util.mimeOf("a.pdf"));
        assertEquals("application/octet-stream", Util.mimeOf("a.unknownext"));
    }

    // ---------------------------------------------------------------- 密码本

    @Test
    public void passwordBook_addDedupeRemove() {
        PasswordBook b = new PasswordBook(app());
        b.clear();
        b.add("123", "");
        b.add("456", "");
        b.add("123", "");          // 重复应被去重并提到最前
        assertEquals(2, b.load().size());
        assertEquals("123", b.ordered().get(0));
        b.remove(0);
        assertEquals(1, b.load().size());
        assertEquals("456", b.ordered().get(0));
        b.clear();
        assertEquals(0, b.load().size());
    }

    @Test
    public void simplePasswords_sameContentAndOrderAsDesktop() throws Exception {
        java.util.List<String> list = PasswordBook.simplePasswords();
        assertEquals(1302, list.size());
        assertEquals("123", list.get(0));
        assertEquals("123456", list.get(2));
        assertTrue(list.contains("000"));
        assertTrue(list.contains("001"));
        assertTrue(list.contains("999"));
        assertTrue(list.contains("742"));
        assertTrue(list.contains("99"));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(list.get(i));
        }
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(sb.toString().getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte x : digest) hex.append(String.format("%02x", x & 0xff));
        assertEquals("c88c0d721871c5c1b2eee78083bb3629eb22cb49a75dc72efae25aee46cf1866",
                hex.toString());
    }

    @Test
    public void candidates_withoutSimple_onlyRegularBook() {
        PasswordBook b = new PasswordBook(app());
        b.clear();
        b.add("myOwnPwd", "常用");
        java.util.List<String> off = b.candidates(false);
        assertEquals(1, off.size());
        assertEquals("myOwnPwd", off.get(0));
        assertFalse("未勾选穷举时不能带简单密码池", off.contains("742"));

        java.util.List<String> on = b.candidates(true);
        assertTrue(on.contains("myOwnPwd"));
        assertTrue(on.contains("742"));
        assertEquals("allCandidates 应等于勾选后的完整候选", on, b.allCandidates());
        b.clear();
    }

    @Test
    public void simplePool_notStoredInBook_untilMatched() {
        PasswordBook b = new PasswordBook(app());
        b.clear();
        b.add("myOwnPwd", "常用");
        java.util.List<String> cands = b.allCandidates();
        assertTrue(cands.contains("myOwnPwd"));
        assertTrue(cands.contains("742"));
        assertEquals("简单密码池不能写进常规密码本", 1, b.load().size());
        b.hit("999");
        assertEquals("没命中过的简单密码不能因为 hit 被加进去", 1, b.load().size());

        assertFalse(b.rememberMatched("742"));
        assertEquals(2, b.load().size());
        assertTrue(b.rememberMatched("742"));
        assertEquals(2, b.load().size());
        assertEquals("742", b.ordered().get(0));
        b.clear();
    }

    // ---------------------------------------------------------------- 出口

    @Test
    public void exportProvider_servesFileInsideSdcard() throws Exception {
        File dir = Environment.getExternalStorageDirectory();
        File f = new File(dir, "Download/_t_" + System.nanoTime() + ".txt");
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write("hello-lvxia".getBytes("UTF-8"));
        }
        Uri u = ExportProvider.uriFor(f);
        ParcelFileDescriptor pfd = app().getContentResolver().openFileDescriptor(u, "r");
        assertNotNull(pfd);
        assertTrue("长度要能被读出来", pfd.getStatSize() == 11 || pfd.getStatSize() == -1);
        ParcelFileDescriptor.AutoCloseInputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd);
        byte[] buf = new byte[64];
        int n = in.read(buf);
        assertEquals("hello-lvxia", new String(buf, 0, n, "UTF-8"));
        in.close();
        Util.deleteQuiet(f);
    }

    @Test
    public void exportProvider_rejectsOutsidePath() {
        Uri u = ExportProvider.uriFor(new File("/data/local/tmp/evil.so"));
        boolean thrown = false;
        try {
            app().getContentResolver().openFileDescriptor(u, "r");
        } catch (Exception e) {
            thrown = true;
        }
        assertTrue("越界路径必须被拒绝", thrown);
    }

    // ---------------------------------------------------------------- 界面

    @Test
    public void activity_buildsUiWithoutCrash() {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        Activity a = c.get();
        assertNotNull(a.getWindow().getDecorView());
        // 有没有把标题画上去
        String dump = dumpText(a.getWindow().getDecorView());
        assertTrue(dump.contains("小白解压"));
        assertTrue(dump.contains("选择压缩包"));
        assertTrue(dump.contains("密码本"));
        c.pause().stop().destroy();
    }

    @Test
    public void dialogs_open() throws Exception {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();

        for (String m : new String[]{"showPwdBook", "showAbout"}) {
            java.lang.reflect.Method md = MainActivity.class.getDeclaredMethod(m);
            md.setAccessible(true);
            md.invoke(a);
            ShadowLooper.idleMainLooper();
            Dialog d = ShadowDialog.getLatestDialog();
            assertNotNull(m + " 应该弹出对话框", d);
            assertTrue(m + " 对话框应该显示", d.isShowing());
            d.dismiss();
        }
        c.pause().stop().destroy();
    }

    @Test
    public void startQueue_survivesMissingNativeLib() throws Exception {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();

        File f = new File(Environment.getExternalStorageDirectory(), "Download/native_probe.zip");
        //noinspection ResultOfMethodCallIgnored
        f.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write("PK\u0003\u0004fake".getBytes("UTF-8"));
        }

        java.lang.reflect.Method m = MainActivity.class.getDeclaredMethod("startQueue", java.util.List.class);
        m.setAccessible(true);
        java.util.List<Uri> one = new java.util.ArrayList<>();
        one.add(Uri.fromFile(f));
        m.invoke(a, one);

        java.lang.reflect.Field wf = MainActivity.class.getDeclaredField("worker");
        wf.setAccessible(true);
        Thread t = (Thread) wf.get(a);
        assertNotNull(t);
        t.join(8000);
        ShadowLooper.idleMainLooper();

        // 引擎抛 UnsatisfiedLinkError 也必须被吞掉，界面显示错误而不是崩掉
        assertFalse("线程不应还活着", t.isAlive());
        Util.deleteQuiet(f);
        c.pause().stop().destroy();
    }

    private String dumpText(android.view.View v) {
        StringBuilder sb = new StringBuilder();
        walk(v, sb);
        return sb.toString();
    }

    private void walk(android.view.View v, StringBuilder sb) {
        if (v instanceof android.widget.TextView) {
            CharSequence t = ((android.widget.TextView) v).getText();
            if (t != null) sb.append(t).append('\n');
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) walk(g.getChildAt(i), sb);
        }
    }
}
