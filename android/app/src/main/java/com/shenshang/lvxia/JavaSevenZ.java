package com.shenshang.lvxia;

import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry;
import org.apache.commons.compress.archivers.sevenz.SevenZFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 纯 Java 的 7z 解码器（Apache Commons Compress + XZ）。
 * libarchive 的 7z 读取器不支持加密，这里支持 AES-256 + 加密头（-mhe=on）。
 * 不依赖任何外部可执行文件，任何 CPU 架构都能跑。
 */
public final class JavaSevenZ {

    public static final int OK = 0;
    public static final int BAD_PASSWORD = 1;
    public static final int OTHER = 2;
    public static final int CANCELLED = 3;

    private static final int BUF = 1 << 16;

    private JavaSevenZ() {}

    public static class Result {
        public int code = OTHER;
        public String message = "";
        public String matchedPassword = "";
        public int files;
        public long bytes;
    }

    /** 先试无密码，再按密码本逐个试 */
    public static Result extract(String path, File outDir, List<String> pwds, ArchiveEngine.Cb cb) {
        Result r = new Result();
        List<String> tries = new ArrayList<>();
        tries.add(null);
        if (pwds != null) {
            for (String p : pwds) {
                if (p != null && !p.isEmpty() && !tries.contains(p)) tries.add(p);
            }
        }

        boolean suspectPwd = false;
        String lastMsg = "";
        for (String pwd : tries) {
            if (cb != null && cb.isCancelled()) {
                r.code = CANCELLED;
                r.message = "已取消";
                return r;
            }
            List<File> written = new ArrayList<>();
            try {
                attempt(path, outDir, pwd, cb, written, r);
                r.code = OK;
                r.matchedPassword = pwd == null ? "" : pwd;
                return r;
            } catch (CancelC ignored) {
                cleanup(written, outDir);
                r.code = CANCELLED;
                r.message = "已取消";
                return r;
            } catch (Throwable t) {
                cleanup(written, outDir);
                lastMsg = t.getMessage() == null ? t.toString() : t.getMessage();
                if (pwd == null) {
                    if (isUnsupported(lastMsg)) {
                        r.code = OTHER;
                        r.message = lastMsg;
                        return r;
                    }
                    suspectPwd = true;
                } else {
                    suspectPwd = true;
                }
            }
        }
        r.code = BAD_PASSWORD;
        r.message = suspectPwd ? ("密码都不对（也可能是包本身损坏）。引擎最后说：" + lastMsg) : "打不开";
        return r;
    }

    private static void attempt(String path, File outDir, String pwd, ArchiveEngine.Cb cb,
                                List<File> written, Result r) throws IOException {
        File file = new File(path);
        //noinspection ResultOfMethodCallIgnored
        outDir.mkdirs();

        // 第一遍：只读包头，算总量（加密头在这一步就会校验密码）
        long total = 0;
        int count = 0;
        try (SevenZFile zf = open(file, pwd)) {
            SevenZArchiveEntry e;
            while ((e = zf.getNextEntry()) != null) {
                count++;
                if (!e.isDirectory()) total += Math.max(0, e.getSize());
            }
        }

        // 第二遍：真正落盘
        File root = new File(outDir.getCanonicalPath());
        long globalDone = 0, bytes = 0;
        int files = 0, idx = 0;
        try (SevenZFile zf = open(file, pwd)) {
            SevenZArchiveEntry e;
            while ((e = zf.getNextEntry()) != null) {
                if (cb != null && cb.isCancelled()) throw new CancelC();
                idx++;
                String raw = e.getName();
                if (raw == null || raw.isEmpty()) continue;
                String name = raw.replace('\\', '/');
                File target = new File(root, name);
                if (!target.getCanonicalPath().startsWith(root.getPath())) {
                    throw new IOException("包里有非法路径：" + name);
                }
                if (e.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.mkdirs();
                    continue;
                }
                File parent = target.getParentFile();
                if (parent != null) {
                    //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();
                }
                if (cb != null) {
                    cb.onEntry(name, e.getSize());
                    cb.onTotalProgress(globalDone, total);
                }
                long size = 0;
                FileOutputStream fos = new FileOutputStream(target);
                written.add(target);
                try {
                    byte[] buf = new byte[BUF];
                    int n;
                    while ((n = zf.read(buf)) >= 0) {
                        if (n == 0) continue;
                        if (cb != null && cb.isCancelled()) throw new CancelC();
                        fos.write(buf, 0, n);
                        size += n;
                        globalDone += n;
                        if (cb != null) {
                            cb.onFileProgress(size, Math.max(1, e.getSize()));
                            cb.onTotalProgress(globalDone, total);
                        }
                    }
                } finally {
                    try { fos.close(); } catch (IOException ignored) { }
                }
                files++;
                bytes += size;
            }
        }
        r.files = files;
        r.bytes = bytes;
        if (cb != null) cb.onLog("Java 7z：解开 " + files + "/" + count + " 项 · " + Util.size(bytes));
    }

    private static SevenZFile open(File file, String pwd) throws IOException {
        char[] pw = (pwd == null || pwd.isEmpty()) ? null : pwd.toCharArray();
        return new SevenZFile(file, pw);
    }

    private static boolean isUnsupported(String msg) {
        if (msg == null) return false;
        String m = msg.toLowerCase(Locale.US);
        return m.contains("unsupported") || m.contains("not implemented") || m.contains("no decoder");
    }

    private static void cleanup(List<File> written, File outDir) {
        String stop = null;
        try { stop = outDir == null ? null : outDir.getCanonicalPath(); } catch (IOException ignored) { }
        for (File f : written) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            File p = f.getParentFile();
            while (p != null) {
                String pp = null;
                try { pp = p.getCanonicalPath(); } catch (IOException ignored) { }
                if (stop != null && stop.equals(pp)) break;
                String[] kids = p.list();
                if (kids == null || kids.length > 0) break;
                //noinspection ResultOfMethodCallIgnored
                p.delete();
                p = p.getParentFile();
            }
        }
    }

    private static final class CancelC extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
