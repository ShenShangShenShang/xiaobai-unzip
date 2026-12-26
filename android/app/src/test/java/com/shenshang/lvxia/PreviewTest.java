package com.shenshang.lvxia;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;

/** 用 Robolectric 的原生 Skia 渲染真图，没有真机也能看界面长什么样 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 33, qualifiers = "zh-rCN-w411dp-h891dp-xhdpi")
public class PreviewTest {

    @Before
    public void 同意隐私政策() {
        TestPrivacy.accept();
    }

    private File shotFile(String name) {
        File dir = new File(System.getProperty("java.io.tmpdir"), "lvxia-preview");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new File(dir, name);
    }

    @Test
    public void renderHome() throws Exception {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        shoot(c.get(), shotFile("lvxia_ui_home.png").getAbsolutePath(), false);
    }

    @Test
    public void renderTask() throws Exception {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();

        View task = field(a, "taskCard");
        View result = field(a, "resultCard");
        task.setVisibility(View.VISIBLE);
        result.setVisibility(View.GONE);

        setText(a, "tvTaskName", "某游戏的完整版.zip");
        setText(a, "tvTaskMeta", "128 个条目 · 3.4 GB · 加密");
        setText(a, "tvEntryLabel", "data/pak/chapter03.pak  ·  412.6 MB");
        setText(a, "tvLog", "› 识别到 128 个条目，解压中…\n› 密码本命中：123456\n› 第 2 层：patch.7z");
        fieldBar(a, "barTotal").setProgress(0.62f);
        fieldBar(a, "barFile").setProgress(0.35f);

        shoot(a, shotFile("lvxia_ui_task.png").getAbsolutePath(), true);
    }

    private UiKit.Bar fieldBar(MainActivity a, String name) throws Exception {
        Field f = MainActivity.class.getDeclaredField(name);
        f.setAccessible(true);
        return (UiKit.Bar) f.get(a);
    }

    private View field(MainActivity a, String name) throws Exception {
        Field f = MainActivity.class.getDeclaredField(name);
        f.setAccessible(true);
        return (View) f.get(a);
    }

    private void setText(MainActivity a, String name, String text) throws Exception {
        Field f = MainActivity.class.getDeclaredField(name);
        f.setAccessible(true);
        ((android.widget.TextView) f.get(a)).setText(text);
    }

    private void shoot(MainActivity a, String path, boolean mark) throws Exception {
        View decor = a.getWindow().getDecorView();
        int w = 1080, h = 2000;
        decor.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, w, h);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(0xFFFFFFFF);
        decor.draw(canvas);
        File f = new File(path);
        try (FileOutputStream out = new FileOutputStream(f)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
        if (decor instanceof ViewGroup) {
            int n = ((ViewGroup) decor).getChildCount();
            if (n == 0) throw new IllegalStateException("没有内容");
        }
    }

    @Test
    public void renderCompressSheet() throws Exception {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = c.get();

        Field cf = MainActivity.class.getDeclaredField("compItems");
        cf.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<CompressEngine.Item> items = (List<CompressEngine.Item>) cf.get(a);
        items.clear();
        items.add(new CompressEngine.Item("旅行视频.mp4", 1_288_490_188L, () -> null));
        items.add(new CompressEngine.Item("照片/2026春节/IMG_0001.jpg", 3_145_728L, () -> null));
        items.add(new CompressEngine.Item("说明.txt", 4_096L, () -> null));

        Method show = MainActivity.class.getDeclaredMethod("showCompressSheet");
        show.setAccessible(true);
        show.invoke(a);
        ShadowLooper.shadowMainLooper().idle();

        View decor = ShadowDialog.getLatestDialog().getWindow().getDecorView();
        int w = 822, h = 1497;
        decor.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, w, h);

        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(0xFFF2F3F5);
        decor.draw(canvas);
        File out = shotFile("lvxia_ui_compress.png");
        try (FileOutputStream fo = new FileOutputStream(out)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, fo);
        }
    }
}
