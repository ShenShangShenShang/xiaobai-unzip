package com.shenshang.lvxia;

import android.content.Context;
import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZMethod;
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration;
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile;
import org.apache.commons.compress.archivers.zip.Zip64Mode;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.tukaani.xz.LZMA2Options;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 压缩引擎：纯 Java 写 7z / zip，不依赖任何外部程序。
 * 7z 支持 AES-256 密码（由 Commons Compress 的内置实现完成）。
 */
public final class CompressEngine {

    public static final int OK = 0;
    public static final int ERR_CANCELLED = 1;
    public static final int ERR_OTHER = 2;

    private static final int BUF = 1 << 16;

    private CompressEngine() {}

    public interface Cb {
        void onProgress(long done, long total, String name);
        void onLog(String line);
        boolean isCancelled();
        default void onProcessStart(Process p) { }
        default void onProcessEnd(Process p) { }
    }

    public static class Item {
        public final String arcName;
        public final long size;      // -1 未知
        public final File localFile; // 本地文件（输出记录再压缩时用），否则为 null
        public final Uri sourceUri;  // SAF 来源（校验后删除源文件时用），否则为 null
        private final Opener opener;

        public interface Opener { InputStream open() throws IOException; }

        public Item(String arcName, long size, Opener opener) {
            this(arcName, size, opener, null, null);
        }

        public Item(String arcName, long size, Opener opener, File localFile, Uri sourceUri) {
            this.arcName = arcName;
            this.size = size;
            this.opener = opener;
            this.localFile = localFile;
            this.sourceUri = sourceUri;
        }

        InputStream open() throws IOException { return opener.open(); }
    }

    public static class Options {
        public String format = "7z";     // 7z | zip
        public int level = 3;            // 0 仅储存 / 3 快速压缩 / 9 极限压缩
        public String password = "";
        public long volumeBytes = 0;     // 0 = 不分卷
        public File outDir;
        public String baseName = "压缩包";
        public int threads = defaultThreads();
    }

    /** 最高线程数：N-1（至少 1）。 */
    public static int maxThreads() {
        return Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
    }

    /** 默认线程数 = 最高线程数 = N-1。 */
    public static int defaultThreads() {
        return maxThreads();
    }

    public static int clampThreads(int requested, int maxThreads) {
        int max = Math.max(1, maxThreads);
        if (requested <= 0) return max;
        return Math.max(1, Math.min(requested, max));
    }

    public static class Result {
        public int code = ERR_OTHER;
        public String message = "";
        public final List<File> outFiles = new ArrayList<>();
        public int files;
        public long bytes;
    }

    public static String levelName(int level) {
        if (level <= 0) return "仅储存";
        if (level >= 9) return "极限压缩（速度极慢）";
        return "快速压缩";
    }

    public static Result compress(Context ctx, Options o, List<Item> items, Cb cb) {
        Result r = new Result();
        try {
            if (items == null || items.isEmpty()) {
                r.message = "没有要压缩的内容";
                return r;
            }
            //noinspection ResultOfMethodCallIgnored
            o.outDir.mkdirs();
            File tmp = new File(o.outDir, ".tmp_" + System.currentTimeMillis()
                    + (isZip(o.format) ? ".zip" : ".7z"));

            long total = 0;
            for (Item it : items) if (it.size > 0) total += it.size;

            // 优先走内置 7-Zip 原生引擎：多线程、分卷、密码（含头部加密）都与电脑版一致。
            // 设备上没有可执行引擎或临时空间不够时返回 null，退回下面的纯 Java 单线程实现。
            CompressEngine.Result nativeRes = SevenZip.compressNative(ctx, o, items, cb);
            if (nativeRes != null) return nativeRes;

            boolean zip = isZip(o.format);
            if (zip && o.password != null && !o.password.isEmpty()) {
                r.message = "ZIP 格式暂不支持设密码，要加密请选 7Z";
                return r;
            }
            long written = zip ? writeZip(tmp, o, items, total, cb) : write7z(tmp, o, items, total, cb);

            if (cb != null && cb.isCancelled()) {
                Util.deleteQuiet(tmp);
                r.code = ERR_CANCELLED;
                r.message = "已取消";
                return r;
            }

            String ext = zip ? ".zip" : ".7z";
            File finalFile = uniqueTarget(o.outDir, o.baseName + ext);

            if (o.volumeBytes > 0 && tmp.length() > o.volumeBytes) {
                List<File> parts = split(tmp, finalFile.getName(), o.volumeBytes);
                Util.deleteQuiet(tmp);
                r.outFiles.addAll(parts);
            } else {
                if (!tmp.renameTo(finalFile)) {
                    copyFile(tmp, finalFile);
                    Util.deleteQuiet(tmp);
                }
                r.outFiles.add(finalFile);
            }

            r.code = OK;
            r.files = items.size();
            r.bytes = written;
            r.message = "压缩完成";
            if (cb != null) cb.onLog("完成：" + r.files + " 项 → " + Util.size(written) + "，"
                    + r.outFiles.size() + " 个文件");
            return r;
        } catch (Throwable t) {
            r.code = ERR_OTHER;
            r.message = t.getMessage() == null ? t.toString() : t.getMessage();
            return r;
        }
    }

    // ---------------------------------------------------------------- 7z

    private static long write7z(File tmp, Options o, List<Item> items, long total, Cb cb) throws IOException {
        SevenZOutputFile z;
        char[] pw = (o.password == null || o.password.isEmpty()) ? null : o.password.toCharArray();
        z = pw == null ? new SevenZOutputFile(tmp) : new SevenZOutputFile(tmp, pw);
        if (o.level <= 0) {
            z.setContentCompression(SevenZMethod.COPY);
        } else {
            int preset = o.level >= 9 ? 9 : 3;
            LZMA2Options opt = new LZMA2Options(preset);
            z.setContentMethods(Collections.singletonList(
                    new SevenZMethodConfiguration(SevenZMethod.LZMA2, opt)));
        }

        long done = 0;
        try {
            for (Item it : items) {
                if (cb != null && cb.isCancelled()) break;
                SevenZArchiveEntry e = new SevenZArchiveEntry();
                e.setName(it.arcName);
                e.setHasStream(true);
                if (it.size >= 0) e.setSize(it.size);
                e.setLastModifiedDate(new Date());
                z.putArchiveEntry(e);
                try (InputStream in = it.open()) {
                    byte[] buf = new byte[BUF];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (cb != null && cb.isCancelled()) break;
                        z.write(buf, 0, n);
                        done += n;
                        if (cb != null) cb.onProgress(done, total, it.arcName);
                    }
                }
                z.closeArchiveEntry();
            }
        } finally {
            try { z.close(); } catch (IOException ignored) { }
        }
        return done;
    }

    // ---------------------------------------------------------------- zip

    private static boolean isZip(String fmt) {
        return fmt != null && fmt.toLowerCase(Locale.US).startsWith("zip");
    }

    private static long writeZip(File tmp, Options o, List<Item> items, long total, Cb cb) throws IOException {
        ZipArchiveOutputStream z = new ZipArchiveOutputStream(tmp);
        z.setUseZip64(Zip64Mode.AsNeeded);
        z.setLevel(o.level <= 0 ? 0 : (o.level >= 9 ? 9 : 6));

        long done = 0;
        try {
            for (Item it : items) {
                if (cb != null && cb.isCancelled()) break;
                ZipArchiveEntry e = new ZipArchiveEntry(it.arcName);
                if (it.size >= 0) e.setSize(it.size);
                e.setTime(System.currentTimeMillis());
                z.putArchiveEntry(e);
                try (InputStream in = it.open()) {
                    byte[] buf = new byte[BUF];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (cb != null && cb.isCancelled()) break;
                        z.write(buf, 0, n);
                        done += n;
                        if (cb != null) cb.onProgress(done, total, it.arcName);
                    }
                }
                z.closeArchiveEntry();
            }
        } finally {
            try { z.close(); } catch (IOException ignored) { }
        }
        return done;
    }

    // ---------------------------------------------------------------- 分卷 / 落盘

    /** 按 7-Zip 的方式切成 xxx.7z.001 / .002 …（7-Zip 就是纯字节切分） */
    static List<File> split(File src, String nameWithExt, long volumeBytes) throws IOException {
        List<File> parts = new ArrayList<>();
        File dir = src.getParentFile();
        try (InputStream in = new FileInputStream(src)) {
            int idx = 1;
            byte[] buf = new byte[BUF];
            while (true) {
                String pname = String.format(Locale.US, "%s.%03d", nameWithExt, idx);
                File part = new File(dir, pname);
                long written = 0;
                boolean any = false;
                try (OutputStream out = new FileOutputStream(part)) {
                    while (written < volumeBytes) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, volumeBytes - written));
                        if (n <= 0) break;
                        out.write(buf, 0, n);
                        written += n;
                        any = true;
                    }
                }
                if (!any) {
                    Util.deleteQuiet(part);
                    break;
                }
                parts.add(part);
                idx++;
            }
        }
        return parts;
    }

    static File uniqueTarget(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; i < 1000; i++) {
            File c = new File(dir, base + "(" + i + ")" + ext);
            if (!c.exists()) return c;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    private static void copyFile(File src, File dst) throws IOException {
        try (InputStream in = new FileInputStream(src); OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[BUF];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    // ---------------------------------------------------------------- 选源

    /** 多选文件 → Item 列表（读得到名字和大小） */
    public static List<Item> fromUris(Context ctx, List<Uri> uris) {
        List<Item> out = new ArrayList<>();
        ContentResolver cr = ctx.getContentResolver();
        for (Uri u : uris) {
            String name = displayName(ctx, u);
            long size = sizeOf(ctx, u);
            if (name == null || name.isEmpty()) name = "文件" + out.size();
            final Uri uri = u;
            out.add(new Item(name, size, () -> cr.openInputStream(uri), null, uri));
        }
        return out;
    }

    /** 选一个文件夹（tree uri）→ 递归展开成 Item，包内保留相对路径 */
    public static List<Item> fromTree(Context ctx, Uri treeUri) throws Exception {
        List<Item> out = new ArrayList<>();
        String rootName = displayName(ctx, treeUri);
        if (rootName == null || rootName.isEmpty()) rootName = "文件夹";
        String docId = DocumentsContract.getTreeDocumentId(treeUri);
        walk(ctx, treeUri, docId, rootName, out, 0);
        return out;
    }

    /** 直接拿本地 File（输出记录/分享时用），文件夹递归展开，保留顶层名字。 */
    public static List<Item> fromFiles(List<File> roots) {
        List<Item> out = new ArrayList<>();
        if (roots == null) return out;
        for (File root : roots) {
            if (root == null || !root.exists()) continue;
            if (root.isDirectory()) {
                walkFile(root, root.getName(), out, 0);
            } else {
                String name = root.getName();
                if (name == null || name.isEmpty()) name = "文件" + out.size();
                // 多选时重名会互相覆盖，给后面的同名文件补序号
                String arc = name;
                for (int i = 2; i < 1000 && hasArcName(out, arc); i++) arc = name + "(" + i + ")";
                final File f = root;
                out.add(new Item(arc, f.length(), () -> new FileInputStream(f), f, null));
            }
        }
        return out;
    }

    private static boolean hasArcName(List<Item> items, String name) {
        for (Item it : items) if (it.arcName.equals(name)) return true;
        return false;
    }

    private static void walkFile(File dir, String prefix, List<Item> out, int depth) {
        if (depth > 16) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            String arc = prefix + "/" + f.getName();
            if (f.isDirectory()) {
                walkFile(f, arc, out, depth + 1);
            } else if (f.length() >= 0) {
                final File file = f;
                out.add(new Item(arc, file.length(), () -> new FileInputStream(file), file, null));
            }
        }
    }

    private static void walk(Context ctx, Uri treeUri, String docId, String prefix,
                             List<Item> out, int depth) throws Exception {
        if (depth > 12) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId);
        ContentResolver cr = ctx.getContentResolver();
        try (Cursor c = cr.query(children, new String[]{
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                long size = c.isNull(3) ? -1 : c.getLong(3);
                if (name == null) name = "未命名";
                String arc = prefix + "/" + name;
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    walk(ctx, treeUri, id, arc, out, depth + 1);
                } else {
                    Uri file = DocumentsContract.buildDocumentUriUsingTree(treeUri, id);
                    final Uri furi = file;
                    out.add(new Item(arc, size, () -> cr.openInputStream(furi), null, furi));
                }
            }
        }
    }

    private static String displayName(Context ctx, Uri uri) {
        try {
            if ("file".equals(uri.getScheme())) {
                File f = new File(uri.getPath());
                return f.getName();
            }
            try (Cursor c = ctx.getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) return c.getString(0);
            }
            if (DocumentsContract.isTreeUri(uri)) {
                String id = DocumentsContract.getTreeDocumentId(uri);
                int i = id.indexOf(':');
                if (i >= 0 && i + 1 < id.length()) return id.substring(i + 1);
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static long sizeOf(Context ctx, Uri uri) {
        try {
            if ("file".equals(uri.getScheme())) return new File(uri.getPath()).length();
            try (Cursor c = ctx.getContentResolver().query(uri,
                    new String[]{OpenableColumns.SIZE}, null, null, null)) {
                if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
            }
        } catch (Throwable ignored) { }
        return -1;
    }
}
