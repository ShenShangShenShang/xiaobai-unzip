package com.shenshang.lvxia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.net.Uri;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 完整流程回归：加密 7z + 密码本里有正确密码 → 一键解压成功，不弹密码框。
 * 这条就是用户真机上反复弹窗的那个场景。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
public class FlowTest {

    private static File sample(String name) throws Exception {
        File dir = Files.createTempDirectory("lvxia-flow").toFile();
        File dst = new File(dir, name);
        try (InputStream in = FlowTest.class.getClassLoader().getResourceAsStream(name)) {
            assertNotNull("缺测试资源 " + name, in);
            try (FileOutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
        return dst;
    }

    private static Object field(Object o, String name) throws Exception {
        Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }

    private static EditText findEditText(View v) {
        if (v instanceof EditText) return (EditText) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                EditText e = findEditText(g.getChildAt(i));
                if (e != null) return e;
            }
        }
        return null;
    }

    @org.junit.Before
    public void 给足存储权限() {
        MainActivity.storageAccessForTest = true;
        TestPrivacy.accept();
    }

    @org.junit.After
    public void 复位() {
        MainActivity.storageAccessForTest = null;
    }

    @Test
    public void 加密7z_密码本命中_一次解压成功且不弹密码框() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        PasswordBook book = (PasswordBook) field(a, "pwdBook");
        book.add("神殇NB123", "moss_00002");

        File src = sample("enc.7z");
        Uri uri = Uri.fromFile(src);

        Method startQueue = MainActivity.class.getDeclaredMethod("startQueue", java.util.List.class);
        startQueue.setAccessible(true);
        startQueue.invoke(a, Collections.singletonList(uri));

        Thread worker = (Thread) field(a, "worker");
        assertNotNull("解压线程应该起来了", worker);
        worker.join(30_000);
        assertFalse("解压不应该卡住", worker.isAlive());
        ShadowLooper.shadowMainLooper().idle();

        // 1) 全程不该弹任何对话框（尤其不能是密码框）
        assertTrue("不该弹密码框，实际弹了：" + ShadowDialog.getLatestDialog(),
                ShadowDialog.getLatestDialog() == null);

        // 2) 结果卡应该是「解压完成」
        View resultCard = (View) field(a, "resultCard");
        TextView title = (TextView) field(a, "tvResultTitle");
        assertEquals(View.VISIBLE, resultCard.getVisibility());
        assertEquals("解压完成", title.getText().toString());

        // 3) 磁盘上确实有文件
        File outRoot = new File(android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS), "小白解压");
        File root = new File(outRoot, "enc");
        assertTrue("输出目录应该存在", root.isDirectory());
        assertTrue(new File(root, "src/a.txt").isFile());
        assertTrue("中文文件名要还原", new File(root, "src/中文 文件.txt").isFile());
    }

    @Test
    public void 手动输入的密码要排到密码本最前面() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        Method m = MainActivity.class.getDeclaredMethod(
                "withEnteredPassword", List.class, String.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> out = (List<String>) m.invoke(a, Arrays.asList("旧密码"), "新密码");
        assertEquals("新密码", out.get(0));
        assertEquals("旧密码", out.get(1));
        assertEquals(2, out.size());
    }

    @Test
    public void 密码本没有正确密码_弹密码框后关闭不卡住() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        File src = sample("enc.7z");

        Method startQueue = MainActivity.class.getDeclaredMethod("startQueue", java.util.List.class);
        startQueue.setAccessible(true);
        startQueue.invoke(a, Collections.singletonList(Uri.fromFile(src)));
        Thread worker = (Thread) field(a, "worker");
        assertNotNull("解压线程应该起来", worker);
        for (int i = 0; i < 100; i++) {
            ShadowLooper.shadowMainLooper().idle();
            Object pd = field(a, "passwordDialog");
            if (pd instanceof AlertDialog && ((AlertDialog) pd).isShowing()) break;
            Thread.sleep(50);
        }
        ShadowLooper.shadowMainLooper().idle();

        // 密码本空 → 后台线程等待密码框，不能直接报失败
        AlertDialog dlg = (AlertDialog) field(a, "passwordDialog");
        assertNotNull("密码本空，应该弹密码框", dlg);
        assertTrue("等待密码时线程应该还活着", worker.isAlive());

        // 关闭弹窗等同“跳过” → 当前包记为失败，队列继续并结束
        dlg.dismiss();
        ShadowLooper.shadowMainLooper().idle();
        worker.join(30_000);
        assertFalse("关闭密码框后不应该卡住", worker.isAlive());
        ShadowLooper.shadowMainLooper().idle();

        // 结束后才弹失败汇总
        AlertDialog summary = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull("应该弹失败汇总", summary);
    }

    @Test
    public void 密码框输入正确密码_点解压后不会被关闭回调清空() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        PasswordBook book = (PasswordBook) field(a, "pwdBook");
        book.clear();
        File src = sample("enc.7z");

        Method startQueue = MainActivity.class.getDeclaredMethod("startQueue", java.util.List.class);
        startQueue.setAccessible(true);
        startQueue.invoke(a, Collections.singletonList(Uri.fromFile(src)));
        Thread worker = (Thread) field(a, "worker");
        assertNotNull("解压线程应该起来", worker);
        for (int i = 0; i < 100; i++) {
            ShadowLooper.shadowMainLooper().idle();
            Object pd = field(a, "passwordDialog");
            if (pd instanceof AlertDialog && ((AlertDialog) pd).isShowing()) break;
            Thread.sleep(50);
        }
        ShadowLooper.shadowMainLooper().idle();

        AlertDialog dlg = (AlertDialog) field(a, "passwordDialog");
        assertNotNull("密码本空，应该弹密码框", dlg);
        EditText input = findEditText(dlg.getWindow().getDecorView());
        assertNotNull("密码框里应该有输入框", input);
        input.setText("神殇NB123");
        Button ok = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        assertNotNull("应该有解压按钮", ok);
        ok.performClick();
        ShadowLooper.shadowMainLooper().idle();

        worker.join(30_000);
        assertFalse("输入正确密码后应该继续解压并结束", worker.isAlive());
        ShadowLooper.shadowMainLooper().idle();

        TextView title = (TextView) field(a, "tvResultTitle");
        assertEquals("解压完成", title.getText().toString());
        assertTrue("正确密码应被记住", book.ordered().contains("神殇NB123"));

        File outRoot = new File(android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS), "小白解压");
        assertTrue("正确密码输入后应该真的解开",
                new File(outRoot, "enc/src/中文 文件.txt").isFile());
    }

    @Test
    public void 默认不勾选穷举简单密码_简单密码包会弹密码框() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        PasswordBook book = (PasswordBook) field(a, "pwdBook");
        book.clear();
        CheckBox brute = (CheckBox) field(a, "chkBruteSimple");
        assertNotNull(brute);
        assertFalse("穷举简单密码默认必须不勾选", brute.isChecked());

        File src = sample("simple123.7z");
        Method startInternal = MainActivity.class.getDeclaredMethod(
                "startQueueInternal", java.util.List.class);
        startInternal.setAccessible(true);
        startInternal.invoke(a, Collections.singletonList(Uri.fromFile(src)));
        Thread worker = (Thread) field(a, "worker");
        assertNotNull(worker);
        for (int i = 0; i < 100; i++) {
            ShadowLooper.shadowMainLooper().idle();
            Object pd = field(a, "passwordDialog");
            if (pd instanceof AlertDialog && ((AlertDialog) pd).isShowing()) break;
            Thread.sleep(50);
        }
        ShadowLooper.shadowMainLooper().idle();
        AlertDialog dlg = (AlertDialog) field(a, "passwordDialog");
        assertNotNull("未勾选时不应该自动尝试简单密码，应弹密码框；workerAlive=" + worker.isAlive()
                + " log=" + ((TextView) field(a, "tvLog")).getText(), dlg);
        assertTrue("等待密码时线程应该还活着", worker.isAlive());
        dlg.dismiss();
        ShadowLooper.shadowMainLooper().idle();
        worker.join(30_000);
        assertFalse("关闭密码框后不应该卡住", worker.isAlive());
    }

    @Test
    public void 勾选穷举简单密码_自动解开简单密码包() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        PasswordBook book = (PasswordBook) field(a, "pwdBook");
        book.clear();
        CheckBox brute = (CheckBox) field(a, "chkBruteSimple");
        assertNotNull(brute);
        brute.setChecked(true);

        File src = sample("simple123.7z");
        Method startInternal = MainActivity.class.getDeclaredMethod(
                "startQueueInternal", java.util.List.class);
        startInternal.setAccessible(true);
        startInternal.invoke(a, Collections.singletonList(Uri.fromFile(src)));
        Thread worker = (Thread) field(a, "worker");
        assertNotNull(worker);
        worker.join(30_000);
        assertFalse("解压不应卡住", worker.isAlive());
        ShadowLooper.shadowMainLooper().idle();

        assertTrue("勾选后不应再弹密码框，实际弹了：" + ShadowDialog.getLatestDialog()
                        + " title=" + ((TextView) field(a, "tvResultTitle")).getText()
                        + " log=" + ((TextView) field(a, "tvLog")).getText(),
                ShadowDialog.getLatestDialog() == null);
        View resultCard = (View) field(a, "resultCard");
        TextView title = (TextView) field(a, "tvResultTitle");
        assertEquals(View.VISIBLE, resultCard.getVisibility());
        assertEquals("解压完成", title.getText().toString());

        File outRoot = new File(android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS), "小白解压");
        File got = new File(outRoot, "simple123/hello.txt");
        assertTrue("解压产物应存在：" + got.getAbsolutePath(), got.isFile());
        assertTrue("命中的简单密码应记进常规密码本", book.ordered().contains("123"));
    }

    @Test
    public void 压缩面板能打开_一键压缩真的生成7z() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();

        Method show = MainActivity.class.getDeclaredMethod("showCompressSheet");
        show.setAccessible(true);
        show.invoke(a);
        ShadowLooper.shadowMainLooper().idle();
        assertNotNull("压缩面板应该弹出来", ShadowDialog.getLatestDialog());

        // 造两个文件塞进压缩源
        File d = Files.createTempDirectory("lvxia-comp").toFile();
        File f1 = new File(d, "说明.txt");
        File f2 = new File(d, "数据.txt");
        Files.write(f1.toPath(), "hello\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Files.write(f2.toPath(), "data\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        @SuppressWarnings("unchecked")
        java.util.List<CompressEngine.Item> items =
                (java.util.List<CompressEngine.Item>) field(a, "compItems");
        items.clear();
        items.add(new CompressEngine.Item("说明.txt", f1.length(), () -> new java.io.FileInputStream(f1)));
        items.add(new CompressEngine.Item("数据.txt", f2.length(), () -> new java.io.FileInputStream(f2)));

        Method start = MainActivity.class.getDeclaredMethod("startCompress",
                String.class, String.class, int.class, long.class, String.class,
                java.util.List.class, int.class);
        start.setAccessible(true);
        start.invoke(a, "测试包", "7z", 3, 0L, "", items, 1);

        Thread worker = (Thread) field(a, "worker");
        assertNotNull(worker);
        worker.join(30_000);
        assertFalse("压缩不该卡住", worker.isAlive());
        ShadowLooper.shadowMainLooper().idle();

        TextView title = (TextView) field(a, "tvResultTitle");
        assertEquals("压缩完成", title.getText().toString());

        File outDir = new File(android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS), "小白解压");
        File arc = new File(outDir, "测试包.7z");
        assertTrue("应该生成 测试包.7z", arc.isFile());
        assertTrue(arc.length() > 100);

        // 产物要能被自己的引擎读回来
        ArchiveEngine.DeepResult dr = ArchiveEngine.extractDeepAuto(
                a, arc.getAbsolutePath(), arc.getName(), Files.createTempDirectory("back").toFile(),
                new java.util.ArrayList<>(), 3, new ArchiveEngine.Cb() {
                    public void onLog(String l) { }
                    public void onLayer(int dep, String n) { }
                    public void onEntry(String n, long size) { }
                    public void onFileProgress(long dn, long size) { }
                    public void onTotalProgress(long dn, long total) { }
                    public void onMatchedPassword(String p) { }
                    public boolean isCancelled() { return false; }
                }, 2);
        assertEquals(dr.message, ArchiveEngine.OK, dr.code);
        assertEquals(2, dr.files);
    }

    @Test
    public void 本次解压到_优先于默认目录_校验通过后删除原包() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        PasswordBook book = (PasswordBook) field(a, "pwdBook");
        book.add("神殇NB123", "test");

        File thisDir = Files.createTempDirectory("lvxia-this").toFile();
        android.widget.EditText thisEdit = (android.widget.EditText) field(a, "unzipThisEdit");
        thisEdit.setText(thisDir.getAbsolutePath());
        ((android.widget.CheckBox) field(a, "chkVerifyUnzip")).setChecked(true);
        ((android.widget.CheckBox) field(a, "chkDelUnzip")).setChecked(true);

        File src = sample("enc.7z");
        Method startInternal = MainActivity.class.getDeclaredMethod(
                "startQueueInternal", java.util.List.class);
        startInternal.setAccessible(true);
        startInternal.invoke(a, Collections.singletonList(Uri.fromFile(src)));
        Thread worker = (Thread) field(a, "worker");
        assertNotNull(worker);
        worker.join(30_000);
        assertFalse(worker.isAlive());
        ShadowLooper.shadowMainLooper().idle();

        File root = new File(thisDir, "enc");
        assertTrue("本次解压到应优先生效", root.isDirectory());
        assertTrue(new File(root, "src/a.txt").isFile());
        assertFalse("校验通过后原压缩包应被删除", src.exists());
        TextView title = (TextView) field(a, "tvResultTitle");
        assertEquals("解压完成", title.getText().toString());
        TextView path = (TextView) field(a, "tvResultPath");
        assertTrue("结果里应带校验说明：" + path.getText(),
                path.getText().toString().contains("校验通过"));
        assertTrue(path.getText().toString().contains("已删除原压缩包"));
    }

    @Test
    public void 压缩后校验并生成校验文件() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        File d = Files.createTempDirectory("lvxia-comp-verify").toFile();
        File f = new File(d, "材料.txt");
        Files.write(f.toPath(), "content\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.util.List<CompressEngine.Item> items = new java.util.ArrayList<>();
        items.add(new CompressEngine.Item("材料.txt", f.length(),
                () -> new java.io.FileInputStream(f), f, null));
        File outDir = Files.createTempDirectory("lvxia-comp-out").toFile();

        Method start = MainActivity.class.getDeclaredMethod("startCompress",
                String.class, String.class, int.class, long.class, String.class,
                java.util.List.class, int.class, int.class, File.class,
                boolean.class, boolean.class, boolean.class,
                java.util.List.class, java.util.List.class, java.util.List.class);
        start.setAccessible(true);
        start.invoke(a, "校验包", "7z", 3, 0L, "", items, 1,
                CompressEngine.maxThreads(), outDir, true, false, true,
                new java.util.ArrayList<>(), new java.util.ArrayList<>(),
                new java.util.ArrayList<>());
        Thread worker = (Thread) field(a, "worker");
        assertNotNull(worker);
        worker.join(30_000);
        assertFalse(worker.isAlive());
        ShadowLooper.shadowMainLooper().idle();

        TextView title = (TextView) field(a, "tvResultTitle");
        assertEquals("压缩完成", title.getText().toString());
        File arc = new File(outDir, "校验包.7z");
        assertTrue("应该生成压缩包", arc.isFile());
        File sum = new File(outDir, "校验包.sha256");
        assertTrue("应该生成 .sha256", sum.isFile());
        String txt = new String(Files.readAllBytes(sum.toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue("sha256 应记录压缩包哈希", txt.contains(Util.sha256(arc)));
        assertTrue("sha256 应包含文件名", txt.contains("校验包.7z"));
        assertTrue("应该生成拖我校验.bat", new File(outDir, "拖我校验.bat").isFile());
        TextView path = (TextView) field(a, "tvResultPath");
        assertTrue(path.getText().toString().contains("校验通过"));
        assertTrue(path.getText().toString().contains("校验文件"));
    }

    @Test
    public void zip格式带密码_直接拒绝并提示换7z() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        File d = Files.createTempDirectory("lvxia-zipw").toFile();
        File f = new File(d, "a.txt");
        Files.write(f.toPath(), "a\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        @SuppressWarnings("unchecked")
        java.util.List<CompressEngine.Item> items =
                (java.util.List<CompressEngine.Item>) field(a, "compItems");
        items.clear();
        items.add(new CompressEngine.Item("a.txt", f.length(), () -> new java.io.FileInputStream(f)));

        Method start = MainActivity.class.getDeclaredMethod("startCompress",
                String.class, String.class, int.class, long.class, String.class,
                java.util.List.class, int.class);
        start.setAccessible(true);
        start.invoke(a, "zip带密码", "zip", 3, 0L, "pw123", items, 1);
        Thread worker = (Thread) field(a, "worker");
        worker.join(30_000);
        ShadowLooper.shadowMainLooper().idle();

        TextView title = (TextView) field(a, "tvResultTitle");
        assertEquals("压缩失败", title.getText().toString());
        assertFalse(new File(new File(android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS), "小白解压"), "zip带密码.zip").exists());
    }
}
