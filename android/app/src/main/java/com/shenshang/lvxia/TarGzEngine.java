package com.shenshang.lvxia;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 纯 Java 的 .tar.gz / .tgz 解压兜底。
 *
 * 安卓上的 libarchive 在把 UTF-8 条目名转成本地 locale 时会报
 * "Pathname can't be converted from UTF-8 to current locale."，
 * 中文文件名因此整包失败。这里直接按 UTF-8 读 tar 头，绕开 locale。
 */
final class TarGzEngine {

    private TarGzEngine() { }

    static ArchiveEngine.LayerResult extract(File file, File outDir, ArchiveEngine.Cb cb) {
        ArchiveEngine.LayerResult r = new ArchiveEngine.LayerResult();
        r.outDir = outDir;
        List<File> written = new ArrayList<>();

        try {
            outDir.mkdirs();
            try (InputStream fin = new BufferedInputStream(new FileInputStream(file));
                 GzipCompressorInputStream gz = new GzipCompressorInputStream(fin);
                 TarArchiveInputStream tar = new TarArchiveInputStream(gz, "UTF-8")) {
                TarArchiveEntry e;
                while ((e = tar.getNextTarEntry()) != null) {
                    if (cb != null && cb.isCancelled()) {
                        r.code = ArchiveEngine.ERR_CANCELLED;
                        r.message = "已取消";
                        for (File f : written) Util.deleteQuiet(f);
                        return r;
                    }
                    String safe = Util.safeName(e.getName());
                    if (safe.isEmpty()) continue;
                    if (e.isDirectory()) {
                        //noinspection ResultOfMethodCallIgnored
                        new File(outDir, safe).mkdirs();
                        continue;
                    }
                    if (e.isSymbolicLink() || e.isLink()) continue;

                    File target = new File(outDir, safe);
                    File parent = target.getParentFile();
                    if (parent != null) //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    long size = e.getSize();
                    if (cb != null) cb.onEntry(safe, size);

                    long wrote = 0;
                    boolean stop = false;
                    try (OutputStream out = new FileOutputStream(target)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = tar.read(buf)) > 0) {
                            if (cb != null && cb.isCancelled()) { stop = true; break; }
                            out.write(buf, 0, n);
                            wrote += n;
                            if (cb != null) cb.onFileProgress(wrote, size);
                        }
                        if (!stop && cb != null && cb.isCancelled()) stop = true;
                        out.flush();
                    }
                    if (stop) {
                        Util.deleteQuiet(target);
                        for (File f : written) Util.deleteQuiet(f);
                        r.code = ArchiveEngine.ERR_CANCELLED;
                        r.message = "已取消";
                        return r;
                    }
                    if (size > 0 && wrote == 0) {
                        throw new IOException("数据没能写出来：" + safe);
                    }
                    written.add(target);
                    r.files++;
                    r.bytes += wrote;
                    if (cb != null) cb.onTotalProgress(r.bytes, -1);
                }
            }
            if (r.files == 0) {
                r.code = ArchiveEngine.ERR_OTHER;
                r.message = "解出来的东西是空的，这个包可能有问题";
            }
            return r;
        } catch (Throwable t) {
            r.code = ArchiveEngine.ERR_OTHER;
            r.message = t.getMessage() == null ? t.toString() : t.getMessage();
            for (File f : written) Util.deleteQuiet(f);
            return r;
        }
    }
}
