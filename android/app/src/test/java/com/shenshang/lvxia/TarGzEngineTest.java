package com.shenshang.lvxia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;

@RunWith(RobolectricTestRunner.class)
public class TarGzEngineTest {

    private static File sample(String name) throws IOException {
        File dir = new File(System.getProperty("java.io.tmpdir"), "lvxia-targz-samples");
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("no tmp dir");
        File dst = new File(dir, name);
        try (InputStream in = TarGzEngineTest.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) throw new IOException("缺测试资源 " + name);
            try (FileOutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        }
        return dst;
    }

    @Test
    public void 中文tar_gz_文件名与内容都要正确() throws Exception {
        File src = sample("cn.tar.gz");
        File out = Files.createTempDirectory("lvxia-cntargz").toFile();
        ArchiveEngine.LayerResult r = TarGzEngine.extract(src, out, new ZipEngineTest.Cb());

        assertEquals("中文 tar.gz 应该解压成功：" + r.message, ArchiveEngine.OK, r.code);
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
    }
}
