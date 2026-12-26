package com.shenshang.lvxia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;

/** 首次启动隐私政策弹窗与「关于 → 隐私政策」入口。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
public class PrivacyPolicyTest {

    private static File sample(String name) throws Exception {
        File dir = Files.createTempDirectory("lvxia-privacy").toFile();
        File dst = new File(dir, name);
        try (InputStream in = PrivacyPolicyTest.class.getClassLoader().getResourceAsStream(name)) {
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

    private static boolean hasText(View v, String text) {
        if (v instanceof TextView && ((TextView) v).getText() != null
                && ((TextView) v).getText().toString().contains(text)) {
            return true;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (hasText(g.getChildAt(i), text)) return true;
            }
        }
        return false;
    }

    private static TextView findText(View v, String text) {
        if (v instanceof TextView && ((TextView) v).getText() != null
                && ((TextView) v).getText().toString().contains(text)) {
            return (TextView) v;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView found = findText(g.getChildAt(i), text);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean accepted() {
        return RuntimeEnvironment.getApplication()
                .getSharedPreferences("privacy_consent", Context.MODE_PRIVATE)
                .getBoolean("accepted", false);
    }

    @Before
    public void 重置状态() {
        MainActivity.storageAccessForTest = true;
        TestPrivacy.reset();
    }

    @After
    public void 复位() {
        MainActivity.storageAccessForTest = null;
        TestPrivacy.reset();
    }

    @Test
    public void 首次启动弹出隐私弹窗_同意前不处理外部压缩包() throws Exception {
        File src = sample("plain.7z");
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setData(Uri.fromFile(src));

        MainActivity a = Robolectric.buildActivity(MainActivity.class, i).setup().get();
        ShadowLooper.shadowMainLooper().idle();

        AlertDialog dlg = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull("首次启动必须弹出隐私政策弹窗", dlg);
        assertTrue("弹窗应显示隐私政策标题/说明",
                hasText(dlg.getWindow().getDecorView(), "隐私政策"));
        assertNotNull("必须有查看完整隐私政策的入口",
                findText(dlg.getWindow().getDecorView(), "查看完整《隐私政策》"));
        assertNotNull("必须有同意按钮", dlg.getButton(AlertDialog.BUTTON_POSITIVE));
        assertNotNull("必须有不同意按钮", dlg.getButton(AlertDialog.BUTTON_NEGATIVE));
        assertFalse("同意前不能开始解压", ((Thread) field(a, "worker")) != null);
        assertFalse("同意前不能自动进入打包", !((java.util.List<?>) field(a, "compItems")).isEmpty());

        dlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
        ShadowLooper.shadowMainLooper().idle();

        assertTrue("同意后应记住选择", accepted());
        assertFalse("同意后弹窗应关闭", dlg.isShowing());
        Thread worker = (Thread) field(a, "worker");
        assertNotNull("同意后应开始处理启动时带入的压缩包", worker);
        worker.join(30_000);
        assertFalse(worker.isAlive());
        ShadowLooper.shadowMainLooper().idle();
        TextView title = (TextView) field(a, "tvResultTitle");
        assertEquals("解压完成", title.getText().toString());
    }

    @Test
    public void 不同意并退出_不记录同意并结束界面() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        AlertDialog dlg = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(dlg);

        dlg.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();
        ShadowLooper.shadowMainLooper().idle();

        assertFalse("点不同意不能记录为已同意", accepted());
        assertTrue("点不同意并退出后界面应结束", a.isFinishing());
    }

    @Test
    public void 已同意后不再弹窗_关于页可打开隐私政策() throws Exception {
        TestPrivacy.accept();
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        ShadowLooper.shadowMainLooper().idle();

        assertEquals("已同意后启动不应再弹窗", null, ShadowDialog.getLatestDialog());

        Method showAbout = MainActivity.class.getDeclaredMethod("showAbout");
        showAbout.setAccessible(true);
        showAbout.invoke(a);
        AlertDialog about = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull(about);
        assertTrue("关于页必须有隐私政策入口",
                hasText(about.getWindow().getDecorView(), "查看《小白解压隐私政策》"));

        TextView row = findText(about.getWindow().getDecorView(), "查看《小白解压隐私政策》");
        assertNotNull(row);
        assertTrue(row.performClick());
        ShadowLooper.shadowMainLooper().idle();

        Intent opened = Shadows.shadowOf(a).getNextStartedActivity();
        assertNotNull("点击隐私政策应打开链接", opened);
        assertEquals(Intent.ACTION_VIEW, opened.getAction());
        assertEquals("https://shenshangshenshang.github.io/xiaobai-unzip/privacy.html",
                String.valueOf(opened.getData()));
    }
}