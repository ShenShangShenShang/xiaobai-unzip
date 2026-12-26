package com.shenshang.lvxia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.AlertDialog;
import android.os.Environment;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;

/**
 * 「打开输出目录」回归：之前一按就只弹网盘列表，因为系统根本没把文件夹交给文件管理器。
 * 现在规则是：只认文件管理器 → 认不出就自己列目录，绝不再把用户丢给网盘。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
public class OpenDirTest {

    @Before
    public void 给足存储权限() {
        MainActivity.storageAccessForTest = true;
        TestPrivacy.accept();
    }

    @After
    public void 复位() {
        MainActivity.storageAccessForTest = null;
    }

    @Test
    public void 网盘与文件管理器要能分清() throws Exception {
        Method cloud = MainActivity.class.getDeclaredMethod("isCloudApp", String.class);
        cloud.setAccessible(true);
        assertTrue("百度网盘属于网盘", (Boolean) cloud.invoke(null, "com.baidu.netdisk"));
        assertTrue("夸克属于网盘", (Boolean) cloud.invoke(null, "com.quark.browser"));
        assertTrue("迅雷属于下载/网盘类", (Boolean) cloud.invoke(null, "com.xunlei.downloadprovider"));
        assertTrue("Google Drive 属于网盘", (Boolean) cloud.invoke(null, "com.google.android.apps.docs"));
        assertFalse("MT 管理器不是网盘", (Boolean) cloud.invoke(null, "bin.mt.plus"));
        assertFalse("系统文档不是网盘", (Boolean) cloud.invoke(null, "com.android.documentsui"));
        assertFalse("微信不是网盘", (Boolean) cloud.invoke(null, "com.tencent.mm"));

        Method fm = MainActivity.class.getDeclaredMethod("isFileManager", String.class);
        fm.setAccessible(true);
        assertTrue("MT 要认", (Boolean) fm.invoke(null, "bin.mt.plus"));
        assertTrue("系统文档要认", (Boolean) fm.invoke(null, "com.android.documentsui"));
        assertFalse("网盘不算文件管理器", (Boolean) fm.invoke(null, "com.baidu.netdisk"));
    }

    @Test
    public void 没有文件管理器时_用自己的目录列表而不是弹网盘() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();

        File out = new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "小白解压");
        File sub = new File(out, "演示目录");
        assertTrue(sub.mkdirs() || sub.isDirectory());
        Files.write(new File(sub, "解出来的.txt").toPath(), "hi".getBytes("UTF-8"));

        Method openDir = MainActivity.class.getDeclaredMethod("openDir", File.class);
        openDir.setAccessible(true);
        openDir.invoke(a, sub);

        AlertDialog dlg = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull("应该弹出内置目录列表", dlg);
        assertTrue("列表里要能看见目录和文件",
                dlg.getListView().getAdapter().getCount() >= 2);
        String first = String.valueOf(dlg.getListView().getAdapter().getItem(0));
        assertTrue("第一项应该是「返回上一级」，实际：" + first, first.contains("返回上一级"));
        assertNotNull("要有复制路径的按钮", dlg.getButton(AlertDialog.BUTTON_NEUTRAL));
        assertNotNull("要有打开方式的入口", dlg.getButton(AlertDialog.BUTTON_NEGATIVE));
        boolean hasFile = false;
        for (int i = 0; i < dlg.getListView().getAdapter().getCount(); i++) {
            if (String.valueOf(dlg.getListView().getAdapter().getItem(i)).contains("解出来的.txt")) {
                hasFile = true;
            }
        }
        assertTrue("列表里要能看见解压出来的文件", hasFile);
    }

    @Test
    public void 私有目录也能进列表不崩() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        MainActivity.storageAccessForTest = false;              // 没给「所有文件访问」

        File dir = new File(a.getExternalFilesDir(null), "out");
        assertTrue(dir.mkdirs() || dir.isDirectory());
        Files.write(new File(dir, "a.txt").toPath(), "x".getBytes("UTF-8"));

        Method openDir = MainActivity.class.getDeclaredMethod("openDir", File.class);
        openDir.setAccessible(true);
        openDir.invoke(a, dir);

        AlertDialog dlg = (AlertDialog) ShadowDialog.getLatestDialog();
        assertNotNull("私有目录也必须能自己列出来", dlg);
        assertTrue("至少要列出那个 a.txt",
                dlg.getListView().getAdapter().getCount() >= 1);
    }
}
