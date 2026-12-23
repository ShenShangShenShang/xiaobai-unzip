package com.shenshang.lvxia;

import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import me.zhanghai.android.libarchive.Archive;
import me.zhanghai.android.libarchive.ArchiveEntry;
import me.zhanghai.android.libarchive.ArchiveException;

/**
 * 解压引擎：直接调 libarchive（so 已随 AAR 打进包里）。
 * 支持 zip / 7z / rar / rar5 / tar / gz / bz2 / xz / lz4 / zstd / iso / cab 等，
 * 靠读文件头识别格式，后缀是假的也无所谓 —— 这点和桌面版一致。
 */
public final class ArchiveEngine {

    public static final int OK = 0;
    public static final int ERR_PASSWORD = 2;
    public static final int ERR_NOT_ARCHIVE = 3;
    public static final int ERR_NOT_FOUND = 4;
    public static final int ERR_MISSING_VOL = 5;
    public static final int ERR_CRC = 6;
    public static final int ERR_HEADER = 7;
    public static final int ERR_TRUNCATED = 8;
    public static final int ERR_CORRUPT = 9;
    public static final int ERR_OTHER = 10;
    public static final int ERR_CANCELLED = 11;

    private static final int BLOCK = 1 << 16;

    /**
     * 7z / 7zzs 每试一个密码都要算一次 KDF 或起进程，上千条三位数全量轮询在手机上会慢到不可用。
     * 未勾选「穷举简单密码」时慢引擎保留全部常规密码本，再补前 80 条热点简单密码；
     * 勾选后传入 bruteSimple=true，慢引擎也走完整候选表（会明显变慢）；ZIP 始终可走完整池子。
     */
    static final int SLOW_PWD_LIMIT = 80;

    static List<String> slowCandidates(List<String> pwds) {
        if (pwds == null || pwds.size() <= SLOW_PWD_LIMIT) return pwds;
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        int simple = 0;
        for (String p : pwds) {
            if (p == null || p.isEmpty()) continue;
            if (!PasswordBook.isSimplePassword(p)) {
                out.add(p);
            } else if (simple < SLOW_PWD_LIMIT) {
                out.add(p);
                simple++;
            }
        }
        return new ArrayList<>(out);
    }

    /** 这些看起来是压缩包，其实是文档/安装包，递归解压时必须跳过 */
    private static final String[] NOT_RECURSIVE = {
            ".apk", ".jar", ".docx", ".xlsx", ".pptx", ".epub", ".odt", ".ods", ".odp",
            ".whl", ".nupkg", ".vsix", ".ipa", ".xpi", ".crx", ".aab"
    };

    private ArchiveEngine() {}

    public interface Cb {
        void onLog(String line);
        void onLayer(int depth, String archiveName);
        void onEntry(String name, long size);
        void onFileProgress(long done, long size);
        void onTotalProgress(long done, long total);
        void onMatchedPassword(String pwd);
        boolean isCancelled();
        default void onPercent(int percent) { }
        /** 外部 7-Zip 子进程启动/结束，暂停时可借此挂起子进程。 */
        default void onProcessStart(Process p) { }
        default void onProcessEnd(Process p) { }
    }

    public static class Info {
        public int code = ERR_OTHER;
        public String format = "";
        public int entries = 0;
        public long bytes = 0;
        public boolean encrypted = false;
        public String message = "";
    }

    static class Cancel extends RuntimeException {
        Cancel() { super("cancelled"); }
    }

    // ---------------------------------------------------------------- 打开

    /**
     * 能重新打开一次的输入源。libarchive 读完一个包后 fd 偏移已在末尾，
     * 同一 fd 二次 readOpenFd 会从 EOF 开始，所以每次都要拿一个全新的 fd。
     */
    public interface Source {
        ParcelFileDescriptor open() throws IOException;
    }

    public static class FileSource implements Source {
        private final File file;
        public FileSource(File f) { this.file = f; }
        @Override public ParcelFileDescriptor open() throws IOException {
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
    }

    private static class Open {
        long a;
        ParcelFileDescriptor pfd;
    }

    private static Open openArchive(Source src, List<String> pwd) throws ArchiveException {
        ParcelFileDescriptor pfd;
        try {
            pfd = src.open();
        } catch (IOException e) {
            throw new ArchiveException(Archive.ERRNO_FATAL, "打不开这个文件：" + e.getMessage());
        }
        if (pfd == null) throw new ArchiveException(Archive.ERRNO_FATAL, "打不开这个文件");

        long a = 0;
        try {
            a = Archive.readNew();
            // 安卓进程默认是 C locale，libarchive 把 UTF-8 文件名转成当前 locale
            // 会直接报 "Pathname cannot be converted from UTF-8 to current locale."。
            // 先把归档会话的 locale 字符集固定为 UTF-8，带 UTF-8 标志位的
            // 中文 ZIP（手机压缩出来的包基本都是）才能在探测和解压时正常读条目。
            try {
                Archive.setCharset(a, "UTF-8".getBytes(StandardCharsets.UTF_8));
            } catch (Throwable ignored) { }
            Archive.readSupportFormatAll(a);
            Archive.readSupportFilterAll(a);

            // 密码必须在 open 之前注册：libarchive 规定 archive_read_add_passphrase
            // 只能在 ARCHIVE_STATE_NEW 阶段调用，open 之后状态变成 header 就会直接报错。
            if (pwd != null) {
                for (String p : pwd) {
                    if (p == null || p.isEmpty()) continue;
                    try {
                        Archive.readAddPassphrase(a, p.getBytes(StandardCharsets.UTF_8));
                    } catch (Throwable ignored) { }
                }
            }
            Archive.readOpenFd(a, pfd.getFd(), BLOCK);
            Open o = new Open();
            o.a = a;
            o.pfd = pfd;
            return o;
        } catch (Throwable ex) {
            if (a != 0) {
                try { Archive.readClose(a); } catch (Throwable ignored) { }
                try { Archive.free(a); } catch (Throwable ignored) { }
            }
            try { pfd.close(); } catch (Exception ignored) { }
            if (ex instanceof ArchiveException) throw (ArchiveException) ex;
            String m = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            throw new ArchiveException(Archive.ERRNO_FATAL, m);
        }
    }

    private static void closeArchive(Open o) {
        try { Archive.readClose(o.a); } catch (Exception ignored) { }
        try { Archive.free(o.a); } catch (Exception ignored) { }
        try { o.pfd.close(); } catch (Exception ignored) { }
    }

    /**
     * 取条目路径。部分 ZIP 由 Windows 工具生成时没有设置 UTF-8 标志位，
     * libarchive 的 pathnameUtf8 会返回空串，导致所有中文条目被当成空路径跳过。
     * 这里回退到原始字节：先按 UTF-8 解，出现替换字符再按 GBK 解。
     */
    private static String entryPath(long e) {
        String name = null;
        try { name = ArchiveEntry.pathnameUtf8(e); } catch (Throwable ignored) { }
        if (name != null && !name.isEmpty() && !name.contains("\uFFFD")) return name;
        try {
            byte[] bytes = ArchiveEntry.pathname(e);
            if (bytes != null && bytes.length > 0) {
                String utf8 = new String(bytes, StandardCharsets.UTF_8);
                if (!utf8.contains("\uFFFD")) return utf8;
                String gbk = new String(bytes, Charset.forName("GBK"));
                if (!gbk.contains("\uFFFD")) return gbk;
                return utf8;
            }
        } catch (Throwable ignored) { }
        return name == null ? "" : name;
    }

    // ---------------------------------------------------------------- 探测

    /** 读一遍目录，判断是不是压缩包、多少条目、总量、是否加密 */
    public static Info probe(Source src, List<String> pwd) {
        Info info = new Info();
        Open o = null;
        long a = 0;
        try {
            o = openArchive(src, pwd);
            a = o.a;
            long e;
            int n = 0;
            long sum = 0;
            boolean enc = false;
            while (true) {
                try {
                    e = Archive.readNextHeader(a);
                } catch (ArchiveException ex) {
                    if (n == 0) throw ex;      // 一条都没读到 = 根本不是压缩包
                    break;                       // 读到一半到末尾了
                }
                if (e == 0) break;
                n++;
                long sz = ArchiveEntry.size(e);
                if (sz > 0) sum += sz;
                try { if (ArchiveEntry.isEncrypted(e)) enc = true; } catch (Throwable ignored) { }
                try { Archive.readDataSkip(a); } catch (ArchiveException ignored) { }
                if (n > 200000) break;
            }
            try { if (Archive.readHasEncryptedEntries(a) != 0) enc = true; } catch (Throwable ignored) { }
            info.code = OK;
            info.entries = n;
            info.bytes = sum;
            info.encrypted = enc;
            return info;
        } catch (ArchiveException ex) {
            info.code = classify(ex);
            info.message = describe(ex);
            return info;
        } catch (Throwable t) {
            info.code = ERR_OTHER;
            info.message = t.getMessage() == null ? t.toString() : t.getMessage();
            return info;
        } finally {
            if (o != null) closeArchive(o);
        }
    }

    // ---------------------------------------------------------------- 解压

    /** 单层解压的结果 */
    public static class LayerResult {
        public int code = OK;
        public String message = "";
        public int files = 0;
        public long bytes = 0;
        public String matchedPassword = "";
        public File outDir;
    }

    /**
     * 解一层到 outDir。monitor 用来给"当前文件"进度条喂数据。
     */
    public static LayerResult extractOne(Source src, File outDir, List<String> pwd, Cb cb) {
        LayerResult r = new LayerResult();
        r.outDir = outDir;
        Open o = null;
        long a = 0;
        try {
            o = openArchive(src, pwd);
            a = o.a;
            //noinspection ResultOfMethodCallIgnored
            outDir.mkdirs();

            long e;
            int count = 0;
            long done = 0;
            while (true) {
                if (cb != null && cb.isCancelled()) throw new Cancel();
                try {
                    e = Archive.readNextHeader(a);
                } catch (ArchiveException ex) {
                    if (count == 0) throw ex;
                    r.message = "读到尾部：" + describe(ex);
                    break;
                }
                if (e == 0) break;

                String raw = entryPath(e);
                String safe = Util.safeName(raw);
                long size = 0;
                try { size = ArchiveEntry.size(e); } catch (Throwable ignored) { }
                int ft = ArchiveEntry.AE_IFREG;
                try { ft = ArchiveEntry.filetype(e); } catch (Throwable ignored) { }


                if (safe.isEmpty()) {
                    try { Archive.readDataSkip(a); } catch (ArchiveException ignored) { }
                    continue;
                }

                if (ft == ArchiveEntry.AE_IFDIR) {
                    //noinspection ResultOfMethodCallIgnored
                    new File(outDir, safe).mkdirs();
                    try { Archive.readDataSkip(a); } catch (ArchiveException ignored) { }
                    continue;
                }

                if (ft == ArchiveEntry.AE_IFLNK || ft == ArchiveEntry.AE_IFSOCK
                        || ft == ArchiveEntry.AE_IFCHR || ft == ArchiveEntry.AE_IFBLK
                        || ft == ArchiveEntry.AE_IFIFO) {
                    // 符号链接/设备文件一律不落地，安全
                    try { Archive.readDataSkip(a); } catch (ArchiveException ignored) { }
                    continue;
                }

                File target = new File(outDir, safe);
                File parent = target.getParentFile();
                if (parent != null) //noinspection ResultOfMethodCallIgnored
                    parent.mkdirs();

                if (cb != null) cb.onEntry(safe, size);

                ParcelFileDescriptor out = null;
                FileMonitor mon = null;
                try {
                    out = ParcelFileDescriptor.open(target,
                            ParcelFileDescriptor.MODE_CREATE
                                    | ParcelFileDescriptor.MODE_WRITE_ONLY
                                    | ParcelFileDescriptor.MODE_TRUNCATE);
                    if (cb != null && size > 2L * 1024 * 1024) {
                        mon = new FileMonitor(target, size, cb);
                        mon.start();
                    }
                    Archive.readDataIntoFd(a, out.getFd());
                } catch (ArchiveException ex) {
                    Util.deleteQuiet(target);
                    throw ex;
                } finally {
                    if (mon != null) mon.finish();
                    if (out != null) try { out.close(); } catch (Exception ignored) { }
                }

                // 兜底：声称有内容却一个字节都没写出来 —— 多半是密码不对或包损坏，
                // 宁可报错也不能让用户拿到一堆打不开的空文件
                long wrote = target.length();
                if (size > 0 && wrote == 0) {
                    Util.deleteQuiet(target);
                    throw new ArchiveException(Archive.ERRNO_FATAL,
                            "数据没能写出来（密码可能不对，或包已损坏）：" + safe);
                }

                count++;
                r.files++;
                done += (size > 0 ? size : target.length());
                r.bytes = done;
                if (cb != null) {
                    cb.onFileProgress(size, size);
                    cb.onTotalProgress(done, -1);
                }
            }
            r.code = OK;
            if (r.message.isEmpty()) r.message = count + " 个条目";
            return r;
        } catch (Cancel c) {
            r.code = ERR_CANCELLED;
            r.message = "已取消";
            return r;
        } catch (ArchiveException ex) {
            r.code = classify(ex);
            r.message = describe(ex);
            return r;
        } catch (Throwable t) {
            r.code = ERR_OTHER;
            r.message = t.getMessage() == null ? t.toString() : t.getMessage();
            return r;
        } finally {
            if (o != null) closeArchive(o);
        }
    }

    // ---------------------------------------------------------------- 递归解到底

    public static class DeepResult {
        public int code = OK;
        public String message = "";
        public File rootDir;
        public int layers = 0;
        public int files = 0;
        public long bytes = 0;
        public String matchedPassword = "";
        /** 这一轮真正新产生的顶层文件/文件夹，用来记输出历史。 */
        public final List<File> outputs = new ArrayList<>();
    }

    /**
     * 解到底：解完一层后，产物里如果还有压缩包，继续解，最多 maxDepth 层，
     * 中间包解完就删（和桌面版行为一致）。
     */
    // ---------------------------------------------------------------- 分引擎解压

    private static final String[] SZ_EXTS = {
            ".7z", ".zip", ".rar", ".tar", ".gz", ".tgz", ".bz2", ".tbz", ".xz", ".txz",
            ".cab", ".iso", ".apk", ".jar", ".lzma"
    };

    static boolean sevenZipCanHandle(String name) {
        String n = name.toLowerCase(Locale.US);
        for (String e : SZ_EXTS) if (n.endsWith(e)) return true;
        return false;
    }

    // ---------------------------------------------------------------- 视频等数据后面藏 ZIP

    private static final byte[] ZIP_EOCD = {'P', 'K', 5, 6};

    private static int lastIndexOf(byte[] data, byte[] pat, int from) {
        int max = Math.min(from, data.length - pat.length);
        outer:
        for (int i = max; i >= 0; i--) {
            for (int j = 0; j < pat.length; j++) {
                if (data[i + j] != pat[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    /** 找前面拼了视频/杂数据的 ZIP 的准确字节范围 [prefix, end]；普通 ZIP 或找不到返回 null。 */
    private static long[] embeddedZipRange(File f) {
        if (f == null || !f.isFile()) return null;
        long size = f.length();
        if (size < 22) return null;
        int tailLen = (int) Math.min(size, 22L + 65535L + 1024L * 1024L);
        byte[] tail = new byte[tailLen];
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(size - tailLen);
            raf.readFully(tail);
            int pos = lastIndexOf(tail, ZIP_EOCD, tailLen - ZIP_EOCD.length);
            while (pos >= 0) {
                if (pos + 22 <= tailLen) {
                    ByteBuffer bb = ByteBuffer.wrap(tail, pos, 22).order(ByteOrder.LITTLE_ENDIAN);
                    int sig = bb.getInt();
                    if (sig == 0x06054b50) {
                        bb.getShort(); // disk
                        bb.getShort(); // cd disk
                        bb.getShort(); // entries on disk
                        int nTotal = bb.getShort() & 0xffff;
                        long cdSize = bb.getInt() & 0xffffffffL;
                        long cdOffset = bb.getInt() & 0xffffffffL;
                        int commentLen = bb.getShort() & 0xffff;
                        if (cdSize != 0xffffffffL && cdOffset != 0xffffffffL && nTotal != 0xffff) {
                            long eocdAbs = size - tailLen + pos;
                            long endAbs = eocdAbs + 22 + commentLen;
                            if (endAbs <= size) {
                                long prefix = eocdAbs - cdSize - cdOffset;
                                if (prefix > 0 && prefix < eocdAbs && prefix + cdSize <= eocdAbs) {
                                    byte[] cdSig = new byte[]{'P', 'K', 1, 2};
                                    byte[] localSig = new byte[4];
                                    if (nTotal > 0) {
                                        raf.seek(prefix + cdOffset);
                                        raf.readFully(cdSig);
                                    }
                                    raf.seek(prefix);
                                    raf.readFully(localSig);
                                    boolean cdOk = nTotal == 0 || Arrays.equals(cdSig, new byte[]{'P', 'K', 1, 2});
                                    boolean localOk = (localSig[0] == 'P' && localSig[1] == 'K'
                                            && ((localSig[2] == 3 && localSig[3] == 4)
                                            || (localSig[2] == 5 && localSig[3] == 6)
                                            || (localSig[2] == 7 && localSig[3] == 8)));
                                    if (cdOk && localOk) return new long[]{prefix, endAbs};
                                }
                            }
                        }
                    }
                }
                pos = lastIndexOf(tail, ZIP_EOCD, pos - 1);
            }
        } catch (Throwable ignored) { }
        return null;
    }

    public static boolean hasEmbeddedZip(File f) {
        return embeddedZipRange(f) != null;
    }

    /** 把内嵌 ZIP 从视频/杂数据里切出来，放到 cache；不是内嵌 ZIP 返回 null。 */
    public static File carveEmbeddedZip(File src, File cacheDir) {
        long[] range = embeddedZipRange(src);
        if (range == null) return null;
        File dir = cacheDir != null ? cacheDir : src.getParentFile();
        if (dir == null) return null;
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File dst = new File(dir, ".embedded_" + System.currentTimeMillis() + "_"
                + System.nanoTime() + ".zip");
        try (RandomAccessFile raf = new RandomAccessFile(src, "r");
             OutputStream out = new FileOutputStream(dst)) {
            raf.seek(range[0]);
            long left = range[1] - range[0];
            byte[] buf = new byte[1 << 16];
            while (left > 0) {
                int n = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
            return dst;
        } catch (Throwable t) {
            Util.deleteQuiet(dst);
            return null;
        }
    }

    /**
     * 单层解压：.7z 先走纯 Java（支持 AES 加密和加密头），
     * 其余走 libarchive；两边都不行时再试内置的 7-Zip 可执行引擎。
     */
    public static int extractOneAuto(android.content.Context ctx, String path, String displayName,
                                     File outDir, List<String> pwd, Cb cb) {
        return extractOneAuto(ctx, path, displayName, outDir, pwd, cb, false);
    }

    public static int extractOneAuto(android.content.Context ctx, String path, String displayName,
                                     File outDir, List<String> pwd, Cb cb, boolean bruteSimple) {
        File first = new File(path);
        File merged = null;
        File carved = null;
        try {
            // 分卷（标准 .001/.002 与两种插字命名混用也可以）：同组卷按顺序拼回整包
            Util.PollutedVolume pv = Util.parseAnyVolume(first.getName());
            if (pv == null && displayName != null) pv = Util.parseAnyVolume(displayName);
            if (pv != null) {
                File srcVol = first;
                boolean byRealName = Util.parseAnyVolume(first.getName()) != null;
                if (byRealName) {
                    File mergedPv = Util.mergePollutedVolumes(first, ctx.getCacheDir());
                    if (mergedPv != null && !mergedPv.equals(first)) merged = mergedPv;
                } else {
                    // 通过 content:// 拿到的 /proc/.../fd/N 路径：拿不到同目录兄弟卷，
                    // 先按正常卷名复制一份到 cache 尝试（单卷包可直接解开）
                    String ext = "";
                    int dot = pv.stem.lastIndexOf('.');
                    if (dot >= 0) ext = pv.stem.substring(dot);
                    File tmp = new File(ctx.getCacheDir(), ".vol_" + System.currentTimeMillis()
                            + "_" + pv.num + ext);
                    try (InputStream in = new FileInputStream(first);
                         OutputStream out = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[1 << 16];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                    if (tmp.length() > 0) {
                        merged = tmp;
                        srcVol = tmp;
                    }
                }
                if (merged != null && !merged.equals(first)) {
                    if (cb != null) cb.onLog((byRealName ? "分卷自动整理合并：" : "分卷按标准名读取：")
                            + displayName + " … → " + Util.size(merged.length()));
                    String dn = displayName == null ? pv.stem : displayName;
                    dn = Util.stripArchiveExt(dn);
                    return extractOneAutoInner(ctx, merged.getAbsolutePath(), dn, outDir, pwd, cb, bruteSimple);
                }
            }
            // .001 分卷先拼回整包（7-Zip 的分卷就是纯字节切分）
            if (Util.isSplitFirst(first.getName())) {
                merged = Util.mergeVolumes(first, ctx.getCacheDir());
                if (cb != null) cb.onLog("分卷合并：" + first.getName() + " … → " + Util.size(merged.length()));
                String dn = displayName;
                if (dn != null && Util.isSplitFirst(dn)) dn = dn.substring(0, dn.length() - 4);   // 去掉 ".001"
                return extractOneAutoInner(ctx, merged.getAbsolutePath(), dn, outDir, pwd, cb, bruteSimple);
            }
            // 视频等数据后面藏 ZIP：文件头认不出时才切出真正的 ZIP 段
            if ("other".equals(sniffPath(path))) {
                carved = carveEmbeddedZip(first, ctx.getCacheDir());
                if (carved != null) {
                    if (cb != null) cb.onLog("发现文件里内嵌 ZIP（前面有多余数据），已切出来读取");
                    return extractOneAutoInner(ctx, carved.getAbsolutePath(), displayName, outDir, pwd, cb, bruteSimple);
                }
            }
            return extractOneAutoInner(ctx, path, displayName, outDir, pwd, cb, bruteSimple);
        } catch (Throwable t) {
            if (cb != null) cb.onLog("分卷合并/预处理失败：" + t.getMessage());
            return ERR_OTHER;
        } finally {
            if (merged != null && merged != first) Util.deleteQuiet(merged);
            if (carved != null) Util.deleteQuiet(carved);
        }
    }

    /** 只看文件头判断真实格式；伪装后缀 / 中文路径都能认。 */
    public static String sniffPath(String path) {
        if (path == null) return "other";
        try (InputStream in = new FileInputStream(path)) {
            byte[] b = new byte[8];
            int n = in.read(b);
            if (n >= 4 && b[0] == 'P' && b[1] == 'K'
                    && ((b[2] == 3 && b[3] == 4) || (b[2] == 5 && b[3] == 6)
                    || (b[2] == 7 && b[3] == 8))) return "zip";
            if (n >= 6 && b[0] == 0x37 && b[1] == 0x7A && b[2] == (byte) 0xBC
                    && b[3] == (byte) 0xAF && b[4] == 0x27 && b[5] == 0x1C) return "7z";
            if (n >= 7 && b[0] == 'R' && b[1] == 'a' && b[2] == 'r' && b[3] == '!'
                    && b[4] == 0x1A && b[5] == 0x07
                    && (b[6] == 0x00 || (n >= 8 && b[6] == 0x01 && b[7] == 0x00))) return "rar";
            if (n >= 2 && b[0] == 0x1F && b[1] == (byte) 0x8B) return "gzip";
            if (n >= 3 && b[0] == 'B' && b[1] == 'Z' && b[2] == 'h') return "bzip2";
            if (n >= 6 && b[0] == (byte) 0xFD && b[1] == '7' && b[2] == 'z'
                    && b[3] == 'X' && b[4] == 'Z' && b[5] == 0x00) return "xz";
            if (n >= 4 && b[0] == 0x28 && b[1] == (byte) 0xB5
                    && b[2] == 0x2F && b[3] == (byte) 0xFD) return "zstd";
            if (n >= 4 && b[0] == 0x04 && b[1] == 0x22
                    && b[2] == 0x4D && b[3] == 0x18) return "lz4";
            if (n >= 4 && b[0] == 'M' && b[1] == 'S' && b[2] == 'C' && b[3] == 'F') return "cab";
        } catch (Throwable ignored) { }
        return "other";
    }

    static int mapSevenZip(int code) {
        switch (code) {
            case SevenZip.OK: return OK;
            case SevenZip.ERR_PASSWORD: return ERR_PASSWORD;
            case SevenZip.ERR_CANCELLED: return ERR_CANCELLED;
            case SevenZip.ERR_NOT_ARCHIVE: return ERR_NOT_ARCHIVE;
            default: return ERR_OTHER;
        }
    }

    private static int extractBySevenZip(android.content.Context ctx, String path, File outDir,
                                         List<String> pwd, String displayName, Cb cb) {
        if (!SevenZip.available(ctx)) return ERR_OTHER;
        SevenZip.Result sr = SevenZip.extract(ctx, path, outDir, pwd, cb);
        if (sr.code == SevenZip.OK) {
            if (cb != null && !sr.matchedPassword.isEmpty()) cb.onMatchedPassword(sr.matchedPassword);
            return OK;
        }
        if (cb != null) cb.onLog("内置 7-Zip 未解开（" + sr.message + "）");
        return mapSevenZip(sr.code);
    }

    private static int extractOneAutoInner(android.content.Context ctx, String path, String displayName,
                                           File outDir, List<String> pwd, Cb cb, boolean bruteSimple) {
        //noinspection ResultOfMethodCallIgnored
        outDir.mkdirs();
        List<String> cands = bruteSimple ? pwd : slowCandidates(pwd);
        String fmt = sniffPath(path);
        String lowerName = (displayName == null ? "" : displayName).toLowerCase(Locale.US);
        String lowerPath = path == null ? "" : path.toLowerCase(Locale.US);

        boolean is7z = "7z".equals(fmt)
                || ("other".equals(fmt) && (lowerName.endsWith(".7z") || lowerPath.endsWith(".7z")));
        boolean isRar = "rar".equals(fmt)
                || ("other".equals(fmt) && (lowerName.endsWith(".rar") || lowerPath.endsWith(".rar")));
        boolean isZip = "zip".equals(fmt)
                || ("other".equals(fmt) && (lowerName.endsWith(".zip") || lowerPath.endsWith(".zip")));
        boolean isTarGz = lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz")
                || lowerPath.endsWith(".tar.gz") || lowerPath.endsWith(".tgz");

        // RAR / RAR5（尤其是加密 RAR5）：libarchive 的多密码回调在手机上不可靠，
        // 直接交给官方 7-Zip 引擎；密码按完整候选（勾选穷举时）或常规 + 热点简单密码逐个试，错了立刻退出。
        if (isRar && SevenZip.available(ctx)) {
            int rc = extractBySevenZip(ctx, path, outDir, cands, displayName, cb);
            if (rc == OK || rc == ERR_CANCELLED || rc == ERR_PASSWORD) return rc;
            if (cb != null) cb.onLog("7-Zip 没解开 RAR，换 libarchive 再试一次");
        }

        if (is7z) {
            List<String> slow = cands;
            JavaSevenZ.Result jr = JavaSevenZ.extract(path, outDir, slow, cb);
            if (jr.code == JavaSevenZ.OK) {
                if (cb != null && !jr.matchedPassword.isEmpty()) cb.onMatchedPassword(jr.matchedPassword);
                return OK;
            }
            if (jr.code == JavaSevenZ.CANCELLED) return ERR_CANCELLED;
            if (jr.code == JavaSevenZ.BAD_PASSWORD) return ERR_PASSWORD;
            if (SevenZip.available(ctx)) {
                if (cb != null) cb.onLog("Java 引擎没解开（" + jr.message + "），换内置 7-Zip 再试一次");
                int rc = extractBySevenZip(ctx, path, outDir, slow, displayName, cb);
                if (rc != ERR_OTHER) return rc;
            }
            return jr.code == JavaSevenZ.BAD_PASSWORD ? ERR_PASSWORD : ERR_OTHER;
        }

        if (isTarGz) {
            LayerResult tr = TarGzEngine.extract(new File(path), outDir, cb);
            if (tr.code == OK) {
                if (cb != null) cb.onLog("tar.gz 引擎：" + tr.files + " 个文件，UTF-8 文件名已还原");
                return OK;
            }
            if (tr.code == ERR_CANCELLED) return ERR_CANCELLED;
            if (cb != null) cb.onLog("Java tar.gz 没解开（" + tr.message + "），换 libarchive 再试");
        }

        if (isZip) {
            LayerResult zr = ZipEngine.extract(new File(path), outDir, pwd, cb);
            if (zr.code == OK) {
                if (cb != null && !zr.matchedPassword.isEmpty()) cb.onMatchedPassword(zr.matchedPassword);
                if (cb != null) cb.onLog("ZIP 引擎：" + zr.files + " 个文件，编码已自动识别");
                return OK;
            }
            if (zr.code == ERR_CANCELLED) return ERR_CANCELLED;
            // zip4j 已经用完整候选试完并确认密码都不对，别再让 libarchive/7-Zip 重试一遍
            if (zr.code == ERR_PASSWORD) return ERR_PASSWORD;
            if (cb != null) cb.onLog("Java ZIP 没解开（" + zr.message + "），换 libarchive 再试");
        }

        List<String> slow = cands;
        LayerResult lr = extractOne(new FileSource(new File(path)), outDir, slow, cb);
        if (lr.code == OK || lr.code == ERR_CANCELLED) return lr.code;
        // 以前这里遇到 ERR_PASSWORD 且候选多就直接返回，导致 RAR 永远轮不到 7-Zip 兜底。
        // 现在无论候选多少，都继续让内置 7-Zip 再试一次。
        if (SevenZip.available(ctx)) {
            if (cb != null) cb.onLog("libarchive 没解开（" + lr.message + "），换内置 7-Zip 再试一次");
            int rc = extractBySevenZip(ctx, path, outDir, slow, displayName, cb);
            if (rc != ERR_OTHER) return rc;
        }
        return lr.code;
    }

    /**
     * 全自动多层解压：路径必须是真实文件路径（content:// 可先用 /proc/<pid>/fd/N）。
     */
    /** 转发回调，同时把命中的密码记下来 */
    private static Cb relay(final Cb inner, final String[] hit) {
        return new Cb() {
            public void onLog(String line) { if (inner != null) inner.onLog(line); }
            public void onLayer(int depth, String n) { if (inner != null) inner.onLayer(depth, n); }
            public void onEntry(String n, long size) { if (inner != null) inner.onEntry(n, size); }
            public void onFileProgress(long d, long size) { if (inner != null) inner.onFileProgress(d, size); }
            public void onTotalProgress(long d, long t) { if (inner != null) inner.onTotalProgress(d, t); }
            public void onMatchedPassword(String pwd) {
                hit[0] = pwd;
                if (inner != null) inner.onMatchedPassword(pwd);
            }
            public boolean isCancelled() { return inner != null && inner.isCancelled(); }
            public void onProcessStart(Process p) { if (inner != null) inner.onProcessStart(p); }
            public void onProcessEnd(Process p) { if (inner != null) inner.onProcessEnd(p); }
            public void onPercent(int percent) { if (inner != null) inner.onPercent(percent); }
        };
    }

    public static DeepResult extractDeepAuto(android.content.Context ctx, String path, String archiveName,
                                             File baseDir, List<String> pwd, int maxDepth, Cb cb0,
                                             int topEntries) {
        return extractDeepAuto(ctx, path, archiveName, baseDir, pwd, maxDepth, cb0, topEntries, false);
    }

    public static DeepResult extractDeepAuto(android.content.Context ctx, String path, String archiveName,
                                             File baseDir, List<String> pwd, int maxDepth, Cb cb0,
                                             int topEntries, boolean bruteSimple) {
        final String[] pwdHit = {""};
        final Cb cb = relay(cb0, pwdHit);
        DeepResult res = new DeepResult();
        File root = baseDir;
        if (topEntries != 1) root = new File(baseDir, Util.stripArchiveExt(archiveName));
        res.rootDir = root;
        boolean rootExisted = root.exists();
        //noinspection ResultOfMethodCallIgnored
        root.mkdirs();

        // 记一下解压前已有的顶层项，结束后只把新增的记进输出历史，
        // 避免把输出目录里原来的文件也算成这次解出来的。
        java.util.Set<String> before = new java.util.HashSet<>();
        File[] beforeKids = root.listFiles();
        if (beforeKids != null) for (File f : beforeKids) before.add(f.getName());

        if (cb != null) cb.onLayer(1, archiveName);
        int code = extractOneAuto(ctx, path, archiveName, root, pwd, cb, bruteSimple);
        if (code != OK) {
            res.code = code;
            res.message = code == ERR_PASSWORD ? "密码都不对" : "没解开";
            if (code == ERR_CANCELLED) {
                res.message = "已取消";
            }
            // 失败时也清掉本轮新产生的半成品和刚建的空输出目录，
            // 免得修好问题后重试时被「文件名已存在」挡住。
            cleanupCancelledOutputs(root, before, rootExisted);
            return res;
        }
        res.layers = 1;
        res.matchedPassword = pwdHit[0];

        File cur = root;
        java.util.Set<String> handledVolumeEntries = new java.util.HashSet<>();
        for (int depth = 2; depth <= maxDepth; depth++) {
            if (cb != null && cb.isCancelled()) {
                res.code = ERR_CANCELLED;
                res.message = "已取消";
                cleanupCancelledOutputs(root, before, rootExisted);
                return res;
            }
            List<File> nested = findNestedArchives(cur);
            java.util.Iterator<File> it = nested.iterator();
            while (it.hasNext()) {
                File nf = it.next();
                if (!sevenZipCanHandle(nf.getName()) && !hasEmbeddedZip(nf)
                        && !Util.isVolumeFirst(nf.getName())) it.remove();
            }
            if (nested.isEmpty()) break;

            boolean any = false;
            for (File nest : nested) {
                if (cb != null && cb.isCancelled()) {
                    res.code = ERR_CANCELLED;
                    res.message = "已取消";
                    cleanupCancelledOutputs(root, before, rootExisted);
                    return res;
                }
                if (Util.isVolumeFirst(nest.getName())) {
                    if (!handledVolumeEntries.add(nest.getAbsolutePath())) continue;
                }
                if (cb != null) cb.onLayer(depth, nest.getName());
                File nestOut = new File(nest.getParentFile(), Util.stripArchiveExt(nest.getName()));
                if (nestOut.getAbsolutePath().equals(nest.getAbsolutePath())) nestOut = new File(nest.getParentFile(), nest.getName() + "_x");
                int nc = extractOneAuto(ctx, nest.getAbsolutePath(), nest.getName(), nestOut, pwd, cb, bruteSimple);
                if (nc == OK) {
                    any = true;
                    if (cb != null) cb.onLog("剥壳：" + nest.getName() + " → " + nestOut.getName());
                    if (!Util.isVolumePart(nest.getName()) && !hasEmbeddedZip(nest)) Util.deleteQuiet(nest);
                } else if (nc == ERR_PASSWORD) {
                    res.code = ERR_PASSWORD;
                    res.message = "内层 " + nest.getName() + " 的密码不对";
                    break;
                } else if (nc == ERR_CANCELLED) {
                    res.code = ERR_CANCELLED;
                    res.message = "已取消";
                    cleanupCancelledOutputs(root, before, rootExisted);
                    return res;
                } else {
                    if (cb != null) cb.onLog("跳过 " + nest.getName() + "：打不开");
                }
            }
            if (!res.message.isEmpty()) break;
            if (!any) break;
            res.layers = depth;
            cur = root;
        }

        if (cb != null && cb.isCancelled()) {
            res.code = ERR_CANCELLED;
            res.message = "已取消";
            cleanupCancelledOutputs(root, before, rootExisted);
            return res;
        }

        long[] c = SevenZip.countTree(root);
        res.files = (int) c[0];
        res.bytes = c[1];

        File[] afterKids = root.listFiles();
        if (afterKids != null) {
            for (File f : afterKids) {
                if (!before.contains(f.getName())) res.outputs.add(f);
            }
        }
        if (res.code == 0 && res.files == 0) {
            res.code = ERR_OTHER;
            res.message = "解出来的东西是空的，这个包可能有问题";
        }
        return res;
    }

    /**
     * 取消时把这次任务新产生的东西清掉：根目录里解压前没有的顶层文件/文件夹全删；
     * 如果根目录本身是这次新建的，空了也一起删掉。解压前已有的文件不动。
     */
    private static void cleanupCancelledOutputs(File root, java.util.Set<String> before, boolean rootExisted) {
        if (root == null) return;
        File[] kids = root.listFiles();
        if (kids != null) {
            for (File f : kids) {
                if (!before.contains(f.getName())) Util.deleteQuiet(f);
            }
        }
        if (!rootExisted) {
            File[] left = root.listFiles();
            if (left != null && left.length == 0) {
                //noinspection ResultOfMethodCallIgnored
                root.delete();
            }
        }
    }

    /** 找目录里还能继续解的包（排除文档类 zip 容器、分卷、空文件） */
    static List<File> findNestedArchives(File dir) {
        List<File> out = new ArrayList<>();
        scan(dir, out, 0);
        return out;
    }

    private static void scan(File dir, List<File> out, int depth) {
        if (depth > 3 || dir == null) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) {
                scan(f, out, depth + 1);
                continue;
            }
            String n = f.getName().toLowerCase(Locale.US);
            boolean namedArchive = Util.looksArchive(n);
            if (!namedArchive) {
                if (!Util.isVideoName(n) || !hasEmbeddedZip(f)) continue;
            }
            if (Util.isVolumePart(n) && !Util.isVolumeFirst(n)) continue;
            boolean skip = false;
            for (String bad : NOT_RECURSIVE) if (n.endsWith(bad)) { skip = true; break; }
            if (skip) continue;
            if (f.length() < 1024) continue;
            out.add(f);
        }
    }

    // ---------------------------------------------------------------- 错误归类

    static int classify(ArchiveException ex) {
        String m = describe(ex).toLowerCase(Locale.US);
        if (m.contains("passphrase") || m.contains("password") || m.contains("encrypted")) return ERR_PASSWORD;
        if (m.contains("crc")) return ERR_CRC;
        if (m.contains("truncat") || m.contains("unexpected end")) return ERR_TRUNCATED;
        if (m.contains("header")) return ERR_HEADER;
        if (m.contains("corrupt") || m.contains("malformed")) return ERR_CORRUPT;
        if (m.contains("no such file") || m.contains("cannot open")) return ERR_NOT_FOUND;
        if (m.contains("unrecognized format") || m.contains("not an archive")
                || m.contains("empty file")) return ERR_NOT_ARCHIVE;
        return ERR_OTHER;
    }

    public static String describe(ArchiveException ex) {
        String m = ex.getMessage();
        return m == null ? ex.toString() : m.trim();
    }

    public static String friendly(int code) {
        switch (code) {
            case OK: return "完成";
            case ERR_PASSWORD: return "需要密码";
            case ERR_NOT_ARCHIVE: return "这不像是压缩包（或格式不受支持）";
            case ERR_NOT_FOUND: return "文件找不到了，可能已被移动或删除";
            case ERR_MISSING_VOL: return "缺少分卷";
            case ERR_CRC: return "校验失败，包可能损坏";
            case ERR_HEADER: return "包头损坏";
            case ERR_TRUNCATED: return "包不完整，可能没下载完";
            case ERR_CORRUPT: return "包已损坏";
            case ERR_CANCELLED: return "已取消";
            default: return "解压失败";
        }
    }

    // ---------------------------------------------------------------- 复制到临时文件

    public static File copyToCache(InputStream in, File cacheDir, String name) throws IOException {
        File tmp = new File(cacheDir, "in_" + System.currentTimeMillis() + "_" + Math.abs(name.hashCode()));
        try (OutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return tmp;
    }

    // ---------------------------------------------------------------- 当前文件进度采样

    private static class FileMonitor extends Thread {
        private final File file;
        private final long size;
        private final Cb cb;
        private volatile boolean running = true;

        FileMonitor(File file, long size, Cb cb) {
            this.file = file;
            this.size = size;
            this.cb = cb;
            setDaemon(true);
        }

        void finish() { running = false; }

        @Override
        public void run() {
            while (running) {
                long len = file.length();
                if (len > 0) cb.onFileProgress(len, size);
                try { Thread.sleep(140); } catch (InterruptedException e) { return; }
            }
            cb.onFileProgress(Math.max(file.length(), size), size);
        }

            }
}

