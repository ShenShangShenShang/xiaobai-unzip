package com.shenshang.lvxia;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 7-Zip 官方引擎（Linux 静态版的 7zzs，作为 lib7zzs.so 打进 APK）。
 * libarchive 不支持加密 7z，凡是加密包都走这里。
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
        return new File(ctx.getApplicationInfo().nativeLibraryDir, "lib7zzs.so");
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

    /** 依次用密码本里的密码试，第一个成功的就算命中 */
    public static Result extract(Context ctx, String archivePath, File outDir,
                                 List<String> pwds, ArchiveEngine.Cb cb) {
        Result r = new Result();
        File bin = binary(ctx);
        if (!bin.isFile()) {
            r.code = ERR_OTHER;
            r.message = "内置的 7-Zip 引擎不在这台设备上（缺 " + bin.getName() + "）";
            return r;
        }
        //noinspection ResultOfMethodCallIgnored
        outDir.mkdirs();

        if (pwds == null) pwds = new ArrayList<>();
        if (pwds.isEmpty()) pwds.add("");

        int tried = 0;
        for (String pwd : pwds) {
            if (cb != null && cb.isCancelled()) { r.code = ERR_CANCELLED; return r; }
            tried++;
            Result one = runOnce(bin, archivePath, outDir, pwd, cb);
            if (one.code == OK) {
                one.matchedPassword = pwd;
                return one;
            }
            if (one.code == ERR_CANCELLED || one.code == ERR_NOT_ARCHIVE) return one;
            if (one.code != ERR_PASSWORD) return one;
            if (cb != null) cb.onLog("密码不对（第 " + tried + " 个），换下一个…");
        }
        r.code = ERR_PASSWORD;
        r.message = "试了 " + tried + " 个密码都不对";
        return r;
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

        Process p = null;
        StringBuilder errBuf = new StringBuilder();
        int lastPct = -1;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(true);
            pb.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));
            pb.environment().put("TMPDIR", outDir.getParent() == null ? "/tmp" : outDir.getParent());
            p = pb.start();

            BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
            String raw;
            while ((raw = br.readLine()) != null) {
                for (String seg : raw.split("\r")) {
                    if (cb != null && cb.isCancelled()) {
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
                        }
                    }
                }
            }
            int exit = p.waitFor();
            String out = errBuf.toString();
            if (cb != null && cb.isCancelled()) {
                r.code = ERR_CANCELLED;
                r.message = "已取消";
                return r;
            }
            switch (exit) {
                case 0:
                case 1:   // 有警告，但主体解出来了
                    r.code = OK;
                    r.message = exit == 1 ? "完成（有部分条目被跳过）" : "完成";
                    return r;
                case 2:
                    if (out.contains("Wrong password") || out.contains("Data Error")
                            || out.contains("Can not open encrypted")
                            || out.contains("Cannot open encrypted")) {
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
            if (p != null) try { p.destroy(); } catch (Exception ignored) { }
        }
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
                || s.startsWith("Open archive:") || s.startsWith("Skipping"))
            return;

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

    /** 数一下目录里落了多少文件、多大 */
    public static long[] countTree(File dir) {
        long files = 0, bytes = 0;
        File[] kids = dir == null ? null : dir.listFiles();
        if (kids == null) return new long[]{0, 0};
        for (File f : kids) {
            if (f.isDirectory()) {
                long[] sub = countTree(f);
                files += sub[0];
                bytes += sub[1];
            } else {
                files++;
                bytes += f.length();
            }
        }
        return new long[]{files, bytes};
    }

    public static String human(long b) {
        return String.format(Locale.US, "%s", Util.size(b));
    }
}
