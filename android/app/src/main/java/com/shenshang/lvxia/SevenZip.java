package com.shenshang.lvxia;

import android.content.Context;
import android.system.Os;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 7-Zip 官方引擎（Linux 静态版的 7zzs，作为 lib7zzs.so 打进 APK）。
 * 解压：RAR / 加密包头 / 其它引擎失败时兜底；解压到 ASCII 临时目录后再搬回目标，
 *       避免 7zzs 在中文输出路径下「退出码 0 却没写文件」的老问题。
 * 压缩：支持原生多线程、分卷、7z 密码与加密文件名；准备阶段把素材落到临时目录。
 */
public final class SevenZip {

    public static final int OK = 0;
    public static final int ERR_PASSWORD = 1;
    public static final int ERR_OTHER = 2;
    public static final int ERR_CANCELLED = 3;
    public static final int ERR_NOT_ARCHIVE = 4;

    private static final Pattern PCT = Pattern.compile("(\\d{1,3})%");
    private static final Pattern PCT_NAME =
            Pattern.compile("(\\d{1,3})%\\s*(?:[+\\-ULTSC\\s])?\\s*(.*)");

    private SevenZip() {}

    public static File binary(Context ctx) {
        String dir = null;
        try { dir = ctx.getApplicationInfo().nativeLibraryDir; } catch (Throwable ignored) { }
        if (dir == null || dir.isEmpty()) return new File("lib7zzs.so");
        return new File(dir, "lib7zzs.so");
    }

    public static boolean available(Context ctx) {
        File b = binary(ctx);
        return b.isFile();
    }

    public static class Result {
        public int code = ERR_OTHER;
        public String message = "";
        public String matchedPassword = "";
    }

    /** 把中文路径的压缩包映射成 ASCII 符号链接，避免 7zzs 处理中文 argv 出问题。 */
    private static File asciiLink(Context ctx, String archivePath) {
        if (archivePath == null || Util.isAscii(archivePath)) return null;
        try {
            File dir = ctx.getCacheDir();
            if (dir == null) return null;
            File link = new File(dir, "x7arc_" + System.nanoTime());
            //noinspection ResultOfMethodCallIgnored
            link.delete();
            Os.symlink(archivePath, link.getAbsolutePath());
            return link;
        } catch (Throwable t) {
            return null;
        }
    }

    private static File tempOutDir(Context ctx) {
        File base = null;
        try { base = ctx.getExternalFilesDir(null); } catch (Throwable ignored) { }
        if (base == null || !Util.isAscii(base.getAbsolutePath())) base = ctx.getCacheDir();
        if (base == null) base = new File(System.getProperty("java.io.tmpdir", "/tmp"));
        File d = new File(base, "x7out_" + System.nanoTime());
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    private static void cleanDir(File d) {
        if (d == null) return;
        File[] kids = d.listFiles();
        if (kids != null) for (File k : kids) Util.deleteQuiet(k);
    }

    // ---------------------------------------------------------------- 解压

    /** 依次用密码表里的密码试，第一个成功的就算命中。 */
    public static Result extract(Context ctx, String archivePath, File outDir,
                                 List<String> pwds, ArchiveEngine.Cb cb) {
        Result r = new Result();
        File bin = binary(ctx);
        if (!available(ctx)) {
            r.code = ERR_OTHER;
            r.message = "内置的 7-Zip 引擎不在这台设备上（缺 " + bin.getName() + "）";
            return r;
        }
        //noinspection ResultOfMethodCallIgnored
        outDir.mkdirs();

        if (pwds == null) pwds = new ArrayList<>();
        // 先不带密码试一次：未加密的包直接成功，不能把候选表第一条误记成“命中的密码”。
        List<String> tryList = new ArrayList<>();
        tryList.add("");
        for (String p : pwds) {
            if (p != null && !p.isEmpty()) tryList.add(p);
        }

        File link = asciiLink(ctx, archivePath);
        String arc = link != null ? link.getAbsolutePath() : archivePath;
        File tempOut = tempOutDir(ctx);

        int tried = 0;
        int total = tryList.size();
        try {
            for (String pwd : tryList) {
                if (cb != null && cb.isCancelled()) {
                    r.code = ERR_CANCELLED;
                    r.message = "已取消";
                    return r;
                }
                tried++;
                if (cb != null && tried > 8 && tried % 10 == 0) {
                    cb.onLog("密码不对（已试 " + tried + " / " + total + " 条），继续…");
                }
                cleanDir(tempOut);
                //noinspection ResultOfMethodCallIgnored
                tempOut.mkdirs();
                Result one = runOnce(bin, arc, tempOut, pwd, cb);
                if (one.code == OK) {
                    try {
                        Util.moveTree(tempOut, outDir);
                    } catch (Throwable t) {
                        r.code = ERR_OTHER;
                        r.message = "解压出来了但搬不进目标目录：" + t.getMessage();
                        return r;
                    }
                    one.matchedPassword = pwd == null ? "" : pwd;
                    return one;
                }
                if (one.code == ERR_CANCELLED || one.code == ERR_NOT_ARCHIVE) return one;
                if (one.code != ERR_PASSWORD) return one;
                if (cb != null && tried <= 8 && pwd != null && !pwd.isEmpty()) {
                    cb.onLog("密码不对（第 " + tried + " 个），换下一个…");
                }
            }
            r.code = ERR_PASSWORD;
            r.message = "试了 " + tried + " 个密码都不对";
            return r;
        } finally {
            Util.deleteQuiet(tempOut);
            if (link != null) //noinspection ResultOfMethodCallIgnored
                link.delete();
        }
    }

    private static Result runOnce(File bin, String archivePath, File outDir,
                                  String pwd, ArchiveEngine.Cb cb) {
        Result r = new Result();
        List<String> cmd = new ArrayList<>();
        cmd.add(bin.getAbsolutePath());
        cmd.add("x");
        cmd.add("-y");
        if (pwd != null && !pwd.isEmpty()) cmd.add("-p" + pwd);
        cmd.add("-o" + outDir.getAbsolutePath());
        cmd.add("-bsp1");
        cmd.add("-bso0");
        cmd.add("--");
        cmd.add(archivePath);
        return runProcess(cmd, archivePath, cb, null, 0);
    }

    private static Result runProcess(List<String> cmd, String archivePath, ArchiveEngine.Cb cb,
                                     CompressEngine.Cb zipCb, long totalBytes) {
        return runProcess(cmd, archivePath, cb, zipCb, totalBytes, null, null);
    }

    private static Result runProcess(List<String> cmd, String archivePath, ArchiveEngine.Cb cb,
                                     CompressEngine.Cb zipCb, long totalBytes,
                                     File workDir, File tempDir) {
        Result r = new Result();
        Process p = null;
        StringBuilder errBuf = new StringBuilder();
        int lastPct = -1;
        long lastPost = 0;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
            if (workDir != null && workDir.isDirectory()) pb.directory(workDir);
            File parent = new File(archivePath).getParentFile();
            pb.environment().put("TMPDIR", tempDir != null ? tempDir.getAbsolutePath()
                    : (parent == null ? "/tmp" : parent.getAbsolutePath()));
            p = pb.start();
            if (cb != null) cb.onProcessStart(p);
            if (zipCb != null) zipCb.onProcessStart(p);

            BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String raw;
            while ((raw = br.readLine()) != null) {
                for (String seg : raw.split("\r")) {
                    if (cb != null && cb.isCancelled()) {
                        p.destroy();
                        break;
                    }
                    if (zipCb != null && zipCb.isCancelled()) {
                        p.destroy();
                        break;
                    }
                    handleLine(seg, cb, errBuf);
                    Matcher m = PCT.matcher(seg);
                    if (m.find()) {
                        int pct = Integer.parseInt(m.group(1));
                        if (pct != lastPct) {
                            lastPct = pct;
                            if (cb != null) cb.onPercent(pct);
                            if (zipCb != null) {
                                long now = System.currentTimeMillis();
                                if (now - lastPost >= 160) {
                                    lastPost = now;
                                    zipCb.onProgress(totalBytes * pct / 100L, totalBytes,
                                            "7-Zip " + pct + "%");
                                }
                            }
                        }
                    }
                }
            }
            int exit = p.waitFor();
            if ((cb != null && cb.isCancelled()) || (zipCb != null && zipCb.isCancelled())) {
                r.code = ERR_CANCELLED;
                r.message = "已取消";
                return r;
            }
            String out = errBuf.toString();
            switch (exit) {
                case 0:
                case 1:   // 有警告，但主体完成了
                    r.code = OK;
                    r.message = exit == 1 ? "完成（有部分条目被跳过）" : "完成";
                    return r;
                case 2:
                    if (isWrongPasswordText(out)) {
                        r.code = ERR_PASSWORD;
                        r.message = "密码不对";
                        return r;
                    }
                    if (out.contains("Can not open the file as archive")
                            || out.contains("Can't open as archive")
                            || out.contains("Is not archive")) {
                        r.code = ERR_NOT_ARCHIVE;
                        r.message = "这不是压缩包，或者文件已损坏";
                        return r;
                    }
                    r.code = ERR_OTHER;
                    r.message = firstError(out);
                    return r;
                case 255:
                    r.code = ERR_CANCELLED;
                    r.message = "已取消";
                    return r;
                case 7:
                    r.code = ERR_OTHER;
                    r.message = "引擎参数错误：" + firstError(out);
                    return r;
                case 8:
                    r.code = ERR_OTHER;
                    r.message = "内存不足";
                    return r;
                default:
                    r.code = ERR_OTHER;
                    r.message = "引擎退出码 " + exit + "：" + firstError(out);
                    return r;
            }
        } catch (Throwable t) {
            r.code = ERR_OTHER;
            r.message = t.getMessage() == null ? t.toString() : t.getMessage();
            return r;
        } finally {
            if (cb != null) cb.onProcessEnd(p);
            if (zipCb != null) zipCb.onProcessEnd(p);
            if (p != null) try { p.destroy(); } catch (Exception ignored) { }
        }
    }

    private static boolean isWrongPasswordText(String out) {
        String s = out == null ? "" : out.toLowerCase(Locale.US);
        return s.contains("wrong password") || s.contains("data error")
                || s.contains("can not open encrypted") || s.contains("cannot open encrypted")
                || s.contains("encrypted file. wrong password");
    }

    private static void handleLine(String line, ArchiveEngine.Cb cb, StringBuilder errBuf) {
        String s = line.trim();
        if (s.isEmpty()) return;
        if (s.startsWith("ERROR") || s.contains("Wrong password") || s.contains("Data Error")
                || s.contains("Can not open") || s.contains("Cannot open")
                || s.contains("Is not archive")) {
            errBuf.append(s).append('\n');
            if (cb != null) cb.onLog(s);
            return;
        }
        if (s.startsWith("7-Zip") || s.startsWith("Scanning") || s.startsWith("Extracting")
                || s.startsWith("Path =") || s.startsWith("Type =") || s.startsWith("Method =")
                || s.startsWith("Physical Size") || s.startsWith("Headers Size")
                || s.startsWith("Solid =") || s.startsWith("Blocks =") || s.startsWith("---")
                || s.startsWith("Size:") || s.startsWith("Compressed:") || s.startsWith("Files:")
                || s.startsWith("Folders:") || s.startsWith("Sub items Errors")
                || s.startsWith("Archives with Errors") || s.startsWith("Open Errors")
                || s.startsWith("Open archive:") || s.startsWith("Skipping")) {
            return;
        }

        Matcher m = PCT_NAME.matcher(s);
        if (m.matches()) {
            String name = m.group(2).trim();
            if (!name.isEmpty() && cb != null) cb.onEntry(name, -1);
            return;
        }
        if (cb != null) cb.onLog(s);
    }

    private static String firstError(String out) {
        for (String line : out.split("\n")) {
            if (line.trim().isEmpty()) continue;
            return line.trim();
        }
        return "未知错误";
    }

    // ---------------------------------------------------------------- 校验

    static List<String> buildTestArgs(File bin, String archivePath, String pwd) {
        List<String> cmd = new ArrayList<>();
        cmd.add(bin.getAbsolutePath());
        cmd.add("t");
        cmd.add("-y");
        cmd.add("-bsp0");
        if (pwd != null && !pwd.isEmpty()) cmd.add("-p" + pwd);
        cmd.add("--");
        cmd.add(archivePath);
        return cmd;
    }

    /** 7z 整包自检（逐条 CRC）；用于解压后校验和压缩后校验。 */
    public static Result test(Context ctx, String archivePath, String pwd, ArchiveEngine.Cb cb) {
        Result r = new Result();
        File bin = binary(ctx);
        if (!available(ctx)) {
            r.code = ERR_OTHER;
            r.message = "内置 7-Zip 引擎不可用";
            return r;
        }
        File link = asciiLink(ctx, archivePath);
        String arc = link != null ? link.getAbsolutePath() : archivePath;
        try {
            return runProcess(buildTestArgs(bin, arc, pwd), arc, cb, null, 0);
        } finally {
            if (link != null) //noinspection ResultOfMethodCallIgnored
                link.delete();
        }
    }

    // ---------------------------------------------------------------- 压缩

    static List<String> buildCompressArgs(File bin, File archiveOut, String format, int level,
                                          String password, int threads, long volumeBytes,
                                          List<String> entries) {
        List<String> cmd = new ArrayList<>();
        cmd.add(bin.getAbsolutePath());
        cmd.add("a");
        cmd.add("-t" + (format == null ? "7z" : format));
        cmd.add(level <= 0 ? "-mx0" : (level >= 9 ? "-mx9" : "-mx3"));
        cmd.add("-mmt=" + Math.max(1, threads));
        cmd.add("-bsp1");
        cmd.add("-y");
        if (volumeBytes > 0) cmd.add("-v" + volumeBytes + "b");
        if (password != null && !password.isEmpty()) {
            cmd.add("-p" + password);
            if (format == null || !format.toLowerCase(Locale.US).startsWith("zip")) {
                cmd.add("-mhe=on");
            }
        }
        cmd.add(archiveOut.getAbsolutePath());
        cmd.addAll(entries);
        return cmd;
    }

    /**
     * 原生 7-Zip 压缩。返回 null 表示当前环境不适合（无引擎/临时空间不够），
     * 调用方退回纯 Java 单线程引擎；返回非 null 就是最终结果。
     */
    public static CompressEngine.Result compressNative(Context ctx, CompressEngine.Options o,
                                                       List<CompressEngine.Item> items,
                                                       CompressEngine.Cb cb) {
        CompressEngine.Result r = new CompressEngine.Result();
        if (!available(ctx)) return null;
        if (items == null || items.isEmpty()) {
            r.code = CompressEngine.ERR_OTHER;
            r.message = "没有要压缩的内容";
            return r;
        }

        long total = 0;
        for (CompressEngine.Item it : items) if (it != null && it.size > 0) total += it.size;

        File base = null;
        try { base = ctx.getExternalFilesDir(null); } catch (Throwable ignored) { }
        if (base == null || !Util.isAscii(base.getAbsolutePath())) base = ctx.getCacheDir();
        if (base == null) return null;
        if (total > 0) {
            long usable = base.getUsableSpace();
            if (usable > 0 && usable < total + 64L * 1024 * 1024) {
                if (cb != null) cb.onLog("临时空间不够，改用单线程 Java 引擎边读边压");
                return null;
            }
        }

        File work = new File(base, "x7work_" + System.nanoTime());
        File inDir = new File(work, "in");
        File outDir = new File(work, "out");
        File tmpDir = new File(work, "tmp");
        if (!inDir.mkdirs() || !outDir.mkdirs() || !tmpDir.mkdirs()) {
            Util.deleteQuiet(work);
            return null;
        }

        File bin = binary(ctx);
        try {
            // 1) 准备素材（保持相对路径），支持 content:// 流
            int idx = 0;
            long staged = 0;
            for (CompressEngine.Item it : items) {
                if (cb != null && cb.isCancelled()) {
                    r.code = CompressEngine.ERR_CANCELLED;
                    r.message = "已取消";
                    return r;
                }
                idx++;
                String rel = Util.safeName(it.arcName);
                if (rel.isEmpty()) rel = "file_" + idx;
                File dst = new File(inDir, rel);
                try (InputStream in = it.open()) {
                    if (in == null) throw new IllegalStateException("打不开素材：" + it.arcName);
                    copyWithProgress(in, dst, cb, it, staged, total);
                }
                staged += Math.max(0, it.size);
                if (cb != null) cb.onLog("已准备：" + rel);
            }

            // 2) 选唯一输出名（最终目录里不能撞名）
            String fmt = o.format == null ? "7z" : o.format.toLowerCase(Locale.US);
            if (!fmt.equals("zip")) fmt = "7z";
            String baseName = Util.safeName(o.baseName == null ? "" : o.baseName);
            baseName = baseName.replace('/', '_').replace('\\', '_');
            if (baseName.isEmpty()) baseName = "压缩包";
            String uniqueBase = uniqueBaseName(o.outDir, baseName, fmt);
            File archiveOut = new File(outDir, uniqueBase + "." + fmt);

            // 3) 顶层素材名交给 7z（以 in 目录为工作目录）
            String[] tops = inDir.list();
            List<String> entries = new ArrayList<>();
            if (tops != null) {
                Arrays.sort(tops);
                Collections.addAll(entries, tops);
            }
            if (entries.isEmpty()) {
                r.code = CompressEngine.ERR_OTHER;
                r.message = "没有要压缩的内容";
                return r;
            }

            int threads = CompressEngine.clampThreads(
                    o.threads > 0 ? o.threads : CompressEngine.defaultThreads(),
                    CompressEngine.maxThreads());
            List<String> cmd = buildCompressArgs(bin, archiveOut, fmt,
                    o.level, o.password, threads, o.volumeBytes, entries);
            if (cb != null) cb.onLog("7-Zip 原生压缩：线程 " + threads
                    + (o.volumeBytes > 0 ? "，分卷 " + Util.size(o.volumeBytes) : ""));
            Result pr = runProcess(cmd, work.getAbsolutePath(), null, new CompressEngine.Cb() {
                @Override public void onProgress(long done, long all, String name) {
                    if (cb != null) cb.onProgress(done, all, name);
                }
                @Override public void onLog(String line) {
                    if (cb != null) cb.onLog(line);
                }
                @Override public boolean isCancelled() {
                    return cb != null && cb.isCancelled();
                }
                @Override public void onProcessStart(Process p) {
                    if (cb != null) cb.onProcessStart(p);
                }
                @Override public void onProcessEnd(Process p) {
                    if (cb != null) cb.onProcessEnd(p);
                }
            }, total, inDir, tmpDir);

            if (pr.code == ERR_CANCELLED) {
                r.code = CompressEngine.ERR_CANCELLED;
                r.message = "已取消";
                return r;
            }
            if (pr.code != OK) {
                r.code = CompressEngine.ERR_OTHER;
                r.message = pr.message == null || pr.message.isEmpty() ? "压缩失败" : pr.message;
                return r;
            }

            // 4) 产物搬回目标目录
            File[] outs = outDir.listFiles();
            if (outs == null || outs.length == 0) {
                r.code = CompressEngine.ERR_OTHER;
                r.message = "压缩引擎没有生成文件";
                return r;
            }
            Arrays.sort(outs, (a, b) -> a.getName().compareTo(b.getName()));
            List<File> moved = new ArrayList<>();
            for (File f : outs) {
                File dst = new File(o.outDir, f.getName());
                if (dst.exists()) {
                    String n = f.getName();
                    int dot = n.lastIndexOf('.');
                    String left = dot > 0 ? n.substring(0, dot) : n;
                    String right = dot > 0 ? n.substring(dot) : "";
                    for (int i = 2; i < 1000; i++) {
                        File cand = new File(o.outDir, left + "(" + i + ")" + right);
                        if (!cand.exists()) { dst = cand; break; }
                    }
                }
                try {
                    //noinspection ResultOfMethodCallIgnored
                    dst.getParentFile().mkdirs();
                    if (!f.renameTo(dst)) {
                        Util.copyFile(f, dst);
                        Util.deleteQuiet(f);
                    }
                    moved.add(dst);
                } catch (Throwable t) {
                    r.code = CompressEngine.ERR_OTHER;
                    r.message = "压缩完成但搬回输出目录失败：" + t.getMessage();
                    for (File m : moved) Util.deleteQuiet(m);
                    return r;
                }
            }
            r.code = CompressEngine.OK;
            r.files = items.size();
            r.bytes = staged;
            r.outFiles.addAll(moved);
            r.message = "压缩完成";
            if (cb != null) {
                cb.onProgress(Math.max(1, total), Math.max(1, total), "完成");
                long size = 0;
                for (File f : moved) size += f.length();
                cb.onLog("完成：" + r.files + " 项 → " + Util.size(size) + "，"
                        + moved.size() + " 个文件");
            }
            return r;
        } catch (Throwable t) {
            if ((cb != null && cb.isCancelled()) || t instanceof java.io.InterruptedIOException) {
                r.code = CompressEngine.ERR_CANCELLED;
                r.message = "已取消";
            } else {
                r.code = CompressEngine.ERR_OTHER;
                r.message = t.getMessage() == null ? t.toString() : t.getMessage();
            }
            return r;
        } finally {
            Util.deleteQuiet(work);
        }
    }

    private static void copyWithProgress(InputStream in, File dst, CompressEngine.Cb cb,
                                         CompressEngine.Item it, long baseDone, long total)
            throws Exception {
        File parent = dst.getParentFile();
        if (parent != null) //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        long done = 0;
        byte[] buf = new byte[1 << 16];
        try (OutputStream out = new FileOutputStream(dst)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cb != null && cb.isCancelled()) throw new CancelledCopy();
                out.write(buf, 0, n);
                done += n;
                if (cb != null) cb.onProgress(baseDone + done, Math.max(1, total), it.arcName);
            }
        } catch (CancelledCopy c) {
            Util.deleteQuiet(dst);
            throw new java.io.InterruptedIOException("已取消");
        }
    }

    private static final class CancelledCopy extends RuntimeException {}

    static String uniqueBaseName(File dir, String base, String ext) {
        if (dir == null) return base;
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        if (!existsOutput(dir, base, ext)) return base;
        for (int i = 2; i < 1000; i++) {
            String cand = base + "(" + i + ")";
            if (!existsOutput(dir, cand, ext)) return cand;
        }
        return base + "_" + System.currentTimeMillis();
    }

    private static boolean existsOutput(File dir, String base, String ext) {
        if (new File(dir, base + "." + ext).exists()) return true;
        if (new File(dir, base + "." + ext + ".001").exists()) return true;
        return false;
    }

    /** 数一下目录里落了多少文件、多大 */
    public static long[] countTree(File dir) {
        return Util.countTree(dir);
    }

    public static String human(long b) {
        return String.format(Locale.US, "%s", Util.size(b));
    }
}