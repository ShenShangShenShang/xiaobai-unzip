package com.shenshang.lvxia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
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
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 「在别的应用里用其他应用打开」这条入口的回归：
 * 1) 清单必须真的能被 QQ/微信那种 content:// 唤起（MIME 不明、URI 没后缀也要收）
 * 2) 进来之后：是压缩包就直接解，不是就转去打包
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
public class IncomingTest {

    private static File sample(String name) throws Exception {
        File dir = Files.createTempDirectory("lvxia-in").toFile();
        File dst = new File(dir, name);
        try (InputStream in = IncomingTest.class.getClassLoader().getResourceAsStream(name)) {
            assertNotNull("缺测试资源 " + name, in);
            try (FileOutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
        return dst;
    }

    private static Object field(Object o, String n) throws Exception {
        Field f = o.getClass().getDeclaredField(n);
        f.setAccessible(true);
        return f.get(o);
    }

    @Before
    public void 给足存储权限() {
        MainActivity.storageAccessForTest = true;
        TestPrivacy.accept();
    }

    @After
    public void 复位() {
        MainActivity.storageAccessForTest = null;
    }

    // ---------------------------------------------------------------- 清单注册

    @Test
    public void 清单注册了content全收与分享入口() throws Exception {
        String xml = new String(Files.readAllBytes(new File("src/main/AndroidManifest.xml").toPath()),
                "UTF-8");
        assertTrue("必须收 content://（QQ/微信的 FileProvider 常没有后缀）",
                xml.contains("android:scheme=\"content\" android:mimeType=\"*/*\""));
        assertTrue("必须支持 ACTION_SEND 分享进来", xml.contains("android.intent.action.SEND\""));
        assertTrue("必须支持多文件分享", xml.contains("android.intent.action.SEND_MULTIPLE\""));
        assertTrue("常规压缩包 MIME 不能丢：zip", xml.contains("application/zip"));
        assertTrue("常规压缩包 MIME 不能丢：7z", xml.contains("application/x-7z-compressed"));
        assertTrue("常规压缩包 MIME 不能丢：rar", xml.contains("application/x-rar-compressed"));
        assertTrue("octet-stream 要收（很多浏览器下载完就是这么报的）",
                xml.contains("application/octet-stream"));
        assertTrue("要声明 OPENABLE，否则带这个 category 的打开请求匹配不上",
                xml.contains("android.intent.category.OPENABLE"));
        assertTrue("file:// 路径要按后缀注册 .7z", xml.contains(".*\\\\.7z"));
    }

    // ---------------------------------------------------------------- 名字预判

    @Test
    public void 后缀预判_压缩包与非压缩包() {
        assertTrue(MainActivity.looksLikeArchive("moss.7z"));
        assertTrue(MainActivity.looksLikeArchive("A.ZIP"));
        assertTrue(MainActivity.looksLikeArchive("备份.tar.gz"));
        assertTrue(MainActivity.looksLikeArchive("电影.7z.001"));
        assertTrue(MainActivity.looksLikeArchive("包.002"));
        assertFalse(MainActivity.looksLikeArchive("照片.jpg"));
        assertFalse(MainActivity.looksLikeArchive("说明.txt"));
        assertFalse(MainActivity.looksLikeArchive("没有后缀"));
        assertFalse(MainActivity.looksLikeArchive(null));
    }

    // ---------------------------------------------------------------- 真从外部打开

    @Test
    public void 外部打开7z_不用点任何按钮就开始解压() throws Exception {
        File src = sample("plain.7z");
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setData(Uri.fromFile(src));

        MainActivity a = Robolectric.buildActivity(MainActivity.class, i).setup().get();
        ShadowLooper.shadowMainLooper().idle();

        Thread worker = (Thread) field(a, "worker");
        assertNotNull("从外部打开一个 .7z，应该自动开始解压", worker);
        worker.join(30_000);
        assertFalse(worker.isAlive());
        ShadowLooper.shadowMainLooper().idle();

        TextView title = (TextView) field(a, "tvResultTitle");
        View resultCard = (View) field(a, "resultCard");
        assertEquals(View.VISIBLE, resultCard.getVisibility());
        assertEquals("解压完成", title.getText().toString());
        assertEquals("不该再问密码：外部打开也不能弹框", null, ShadowDialog.getLatestDialog());
    }

    @Test
    public void 外部打开普通文件_不误解压_转成打包素材() throws Exception {
        File txt = new File(Files.createTempDirectory("lvxia-in").toFile(), "随手记.txt");
        Files.write(txt.toPath(), "不是压缩包".getBytes("UTF-8"));
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setData(Uri.fromFile(txt));

        MainActivity a = Robolectric.buildActivity(MainActivity.class, i).setup().get();

        @SuppressWarnings("unchecked")
        java.util.List<CompressEngine.Item> compItems =
                (java.util.List<CompressEngine.Item>) field(a, "compItems");

        long until = System.currentTimeMillis() + 20_000;
        while (compItems.isEmpty() && System.currentTimeMillis() < until) {
            Thread.sleep(200);
            ShadowLooper.shadowMainLooper().idle();
        }
        ShadowLooper.shadowMainLooper().idle();

        assertEquals("不是压缩包的文件应该被放进打包列表", 1, compItems.size());
        assertFalse("不该误开解压线程", ((Thread) field(a, "worker")) != null);
        assertNotNull("应该直接弹出新建压缩包面板", ShadowDialog.getLatestDialog());

        // 没被当成压缩包，就不该出现「解压完成」
        TextView title = (TextView) field(a, "tvResultTitle");
        assertFalse("解压完成".equals(title.getText().toString()));
    }
}
