package com.shenshang.lvxia;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;

/**
 * v2.6.0 输出记录 / 分享加密命名 / 本地文件构造的纯 JVM 测试。
 */
public class HistoryTest {

    @Test
    public void shareNameUsesLockedSuffix() {
        assertEquals("我的包_20261202_密码_[神殇(拼音)NB]",
                OutputHistory.shareName("我的包", true, "20261202"));
    }

    @Test
    public void shareNamePlainHasNoPasswordSuffix() {
        assertEquals("我的包_20261202_分享",
                OutputHistory.shareName("我的包", false, "20261202"));
    }

    @Test
    public void shareNameStripsIllegalCharsButKeepsReadableName() {
        assertEquals("a_b_c_20261202_密码_[神殇(拼音)NB]",
                OutputHistory.shareName("a/b:c", true, "20261202"));
    }

    @Test
    public void fromFilesKeepsFolderRootAndNestedNames() throws Exception {
        File root = Files.createTempDirectory("lvxia-fromfiles").toFile();
        File sub = new File(root, "sub");
        assertTrue(sub.mkdirs());
        Files.write(new File(root, "a.txt").toPath(), "a".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(sub, "b.txt").toPath(), "b".getBytes(StandardCharsets.UTF_8));

        List<CompressEngine.Item> items = CompressEngine.fromFiles(Collections.singletonList(root));
        assertEquals(2, items.size());
        boolean hasA = false, hasB = false;
        for (CompressEngine.Item it : items) {
            if ((root.getName() + "/a.txt").equals(it.arcName)) hasA = true;
            if ((root.getName() + "/sub/b.txt").equals(it.arcName)) hasB = true;
        }
        assertTrue(hasA);
        assertTrue(hasB);
    }

    @Test
    public void compressRecordKeepsAllVolumePaths() throws Exception {
        File a = File.createTempFile("lvxia-a", ".7z.001");
        File b = File.createTempFile("lvxia-b", ".7z.002");
        OutputHistory.Record r = OutputHistory.compress("包.7z", java.util.Arrays.asList(a, b), 123);
        assertNotNull(r);
        assertEquals(OutputHistory.KIND_COMPRESS, r.kind);
        assertEquals(2, r.paths.size());
        assertEquals(123, r.bytes);
    }

    @Test
    public void importedRecordUsesInboxCopy() throws Exception {
        File copy = File.createTempFile("lvxia-inbox", ".bin");
        OutputHistory.Record r = OutputHistory.imported(copy, "原始名字.bin", copy.length());
        assertNotNull(r);
        assertEquals(OutputHistory.KIND_IMPORT, r.kind);
        assertEquals("原始名字.bin", r.title);
        assertEquals(copy.getAbsolutePath(), r.path);
    }

    @Test
    public void canDeleteOnlyInsideRootNotRootItself() throws Exception {
        File root = Files.createTempDirectory("lvxia-root").toFile();
        File child = new File(root, "out.txt");
        assertTrue(child.createNewFile());
        File outside = File.createTempFile("lvxia-outside", ".txt");
        assertTrue(OutputHistory.canDelete(root, child));
        assertFalse(OutputHistory.canDelete(root, root));
        assertFalse(OutputHistory.canDelete(root, outside));
    }
}
