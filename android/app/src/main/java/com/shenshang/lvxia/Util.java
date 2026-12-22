package com.shenshang.lvxia;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 通用小工具 */
public final class Util {

    private Util() {}

    public static String size(long bytes) {
        if (bytes < 0) return "?";
        if (bytes < 1024) return bytes + " B";
        double k = bytes / 1024.0;
        if (k < 1024) return String.format(Locale.US, "%.1f KB", k);
        double m = k / 1024.0;
        if (m < 1024) return String.format(Locale.US, "%.1f MB", m);
        return String.format(Locale.US, "%.2f GB", m / 1024.0);
    }

    public static String time(long ms) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(ms));
    }

    /** 去掉路径中的危险成分，防止 zip slip（../ 或绝对路径） */
    public static String safeName(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\\', '/');
        while (s.startsWith("/")) s = s.substring(1);
        // 去掉盘符
        if (s.length() > 1 && s.charAt(1) == ':') s = s.substring(2);
        StringBuilder sb = new StringBuilder(s.length());
        String[] parts = s.split("/");
        for (String p : parts) {
            if (p.isEmpty() || p.equals(".") || p.equals("..")) continue;
            if (sb.length() > 0) sb.append('/');
            sb.append(p);
        }
        return sb.toString();
    }

    private static final String[][] MIME = {
            {"jpg", "image/jpeg"}, {"jpeg", "image/jpeg"}, {"png", "image/png"},
            {"gif", "image/gif"}, {"webp", "image/webp"}, {"bmp", "image/bmp"},
            {"heic", "image/heic"}, {"svg", "image/svg+xml"},
            {"mp4", "video/mp4"}, {"mkv", "video/x-matroska"}, {"avi", "video/x-msvideo"},
            {"mov", "video/quicktime"}, {"flv", "video/x-flv"}, {"wmv", "video/x-ms-wmv"},
            {"ts", "video/mp2t"}, {"rmvb", "video/vnd.rn-realvideo"},
            {"mp3", "audio/mpeg"}, {"flac", "audio/flac"}, {"wav", "audio/wav"},
            {"m4a", "audio/mp4"}, {"aac", "audio/aac"}, {"ogg", "audio/ogg"},
            {"pdf", "application/pdf"}, {"txt", "text/plain"}, {"log", "text/plain"},
            {"json", "application/json"}, {"xml", "text/xml"}, {"csv", "text/csv"},
            {"html", "text/html"}, {"htm", "text/html"},
            {"apk", "application/vnd.android.package-archive"},
            {"zip", "application/zip"}, {"7z", "application/x-7z-compressed"},
            {"rar", "application/x-rar-compressed"}, {"tar", "application/x-tar"},
            {"gz", "application/gzip"}, {"bz2", "application/x-bzip2"},
            {"xz", "application/x-xz"}, {"lz4", "application/x-lz4"},
            {"zst", "application/zstd"},
            {"doc", "application/msword"},
            {"docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"},
            {"xls", "application/vnd.ms-excel"},
            {"xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"},
            {"ppt", "application/vnd.ms-powerpoint"},
            {"pptx", "application/vnd.openxmlformats-officedocument.presentationml.presentation"},
            {"epub", "application/epub+zip"},
    };

    public static String mimeOf(String name) {
        int dot = name.lastIndexOf('.');
        if (dot < 0 || dot == name.length() - 1) return "application/octet-stream";
        String ext = name.substring(dot + 1).toLowerCase(Locale.US);
        for (String[] m : MIME) if (m[0].equals(ext)) return m[1];
        return "application/octet-stream";
    }

    /** 常见压缩包后缀，用于扫描"最近压缩包" */
    public static boolean looksArchive(String name) {
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".zip") || n.endsWith(".7z") || n.endsWith(".rar")
                || n.endsWith(".tar") || n.endsWith(".gz") || n.endsWith(".bz2")
                || n.endsWith(".xz") || n.endsWith(".lz4") || n.endsWith(".zst")
                || n.endsWith(".tgz") || n.endsWith(".tbz") || n.endsWith(".txz")
                || n.endsWith(".cab") || n.endsWith(".iso") || n.endsWith(".001")
                || n.endsWith(".zipx") || n.endsWith(".jar") || n.endsWith(".apk")
                || n.endsWith(".tar.gz") || n.endsWith(".tar.xz")
                || n.endsWith(".zip删除") || n.endsWith(".7z删除") || n.endsWith(".rar删除")
                || n.contains(".zip.") || n.contains(".7z.") || n.contains(".rar.")
                || parsePollutedVolume(name) != null;
    }

    /** 插字分卷：OP452.7z.删除汉字部分001 */
    public static final class PollutedVolume {
        public final String stem;
        public final String junk;
        public final int num;

        PollutedVolume(String stem, String junk, int num) {
            this.stem = stem;
            this.junk = junk;
            this.num = num;
        }
    }

    private static final Pattern POLLUTED_VOL = Pattern.compile(
            "^(.+\\.(?:7z|zip|rar))\\.(.*\\D)(\\d{3})$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** 另一种插字：卷号在前、杂字在后，例如 CHUNBAI.7z.002保留非汉字部分 */
    private static final Pattern POLLUTED_VOL_TAIL = Pattern.compile(
            "^(.+\\.(?:7z|zip|rar))\\.(\\d{3})(.*\\D.*)$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    /** 标准分卷：CHUNBAI.7z.001 */
    private static final Pattern STANDARD_VOL = Pattern.compile(
            "^(.+\\.(?:7z|zip|rar))\\.(\\d{3})$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    public static PollutedVolume parsePollutedVolume(String name) {
        if (name == null) return null;
        try {
            java.util.regex.Matcher m = POLLUTED_VOL.matcher(name);
            if (m.matches()) {
                return new PollutedVolume(m.group(1), m.group(2), Integer.parseInt(m.group(3)));
            }
            m = POLLUTED_VOL_TAIL.matcher(name);
            if (m.matches()) {
                return new PollutedVolume(m.group(1), m.group(3), Integer.parseInt(m.group(2)));
            }
        } catch (Exception ignored) { }
        return null;
    }

    /** 标准分卷和两种插字分卷统一解析；标准 .001 返回 junk=""。 */
    public static PollutedVolume parseAnyVolume(String name) {
        if (name == null) return null;
        java.util.regex.Matcher m = STANDARD_VOL.matcher(name);
        if (m.matches()) {
            try {
                return new PollutedVolume(m.group(1), "", Integer.parseInt(m.group(2)));
            } catch (Exception ignored) { }
        }
        return parsePollutedVolume(name);
    }

    /** 是不是某一组编号分卷的入口（标准 .001 / 插字第 1 卷 / 通用 .001） */
    public static boolean isVolumeFirst(String name) {
        if (isSplitFirst(name)) return true;
        PollutedVolume pv = parseAnyVolume(name);
        return pv != null && pv.num == 1;
    }

    public static boolean isVideoName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.US);
        String[] exts = {".mp4", ".mkv", ".avi", ".mov", ".wmv", ".flv", ".webm",
                ".ts", ".m4v", ".mpg", ".mpeg", ".rmvb", ".rm", ".3gp", ".m2ts", ".vob", ".ogv"};
        for (String e : exts) if (n.endsWith(e)) return true;
        return false;
    }

    /** 分卷包判断：xxx.001 / xxx.r00 / xxx.part1.rar / 插字分卷 之类，不能单独删也不能递归 */
    public static boolean isVolumePart(String name) {
        if (parsePollutedVolume(name) != null) return true;
        String n = name.toLowerCase(Locale.US);
        if (n.matches(".*\\.r\\d\\d")) return true;
        if (n.matches(".*\\.part\\d+\\.rar")) return true;
        if (n.matches(".*\\.\\d{3}")) return true;
        return false;
    }

    /** 是不是 xxx.001 这种分卷的第一块 */
    public static boolean isSplitFirst(String name) {
        return name != null && name.toLowerCase(Locale.US).matches(".*\\.001$");
    }

    /** 文件夹批量导入时的候选：压缩包入口，跳过非第一卷/普通文档/插字分卷的后续卷 */
    public static boolean isArchiveEntryName(String name) {
        if (name == null) return false;
        PollutedVolume pv = parsePollutedVolume(name);
        if (pv != null) return pv.num == 1;
        String n = name.toLowerCase(Locale.US);
        if (!looksArchive(name)) return false;
        String[] skip = {".apk", ".jar", ".docx", ".xlsx", ".pptx", ".epub", ".odt",
                ".ods", ".odp", ".whl", ".nupkg", ".vsix", ".ipa", ".xpi", ".crx", ".aab"};
        for (String e : skip) if (n.endsWith(e)) return false;
        if (n.matches(".*\\.part\\d+\\.rar")) return n.endsWith(".part1.rar");
        if (n.matches(".*\\.r\\d\\d")) return false;
        if (n.matches(".*\\.\\d{3}$")) return n.endsWith(".001");
        return true;
    }

    /** 把同目录同组的分卷（标准 .001/.002 和两种插字卷）按卷号拼回一个临时整包（放 cache 里） */
    public static File mergePollutedVolumes(File any, File cacheDir) throws IOException {
        PollutedVolume target = parseAnyVolume(any.getName());
        if (target == null) return any;
        File dir = any.getParentFile();
        File[] all = dir == null ? null : dir.listFiles();
        java.util.TreeMap<Integer, File> parts = new java.util.TreeMap<>();
        boolean hasPolluted = false;
        if (all != null) {
            for (File f : all) {
                if (!f.isFile()) continue;
                PollutedVolume pv = parseAnyVolume(f.getName());
                if (pv != null && pv.stem.equals(target.stem)) {
                    if (!parts.containsKey(pv.num)) parts.put(pv.num, f);
                    if (parsePollutedVolume(f.getName()) != null) hasPolluted = true;
                }
            }
        }
        if (!parts.containsKey(1)) return any;
        // 单个标准 .001 不需要复制；单个插字第 1 卷仍复制成标准名，方便后续引擎读取
        if (parts.size() <= 1 && !hasPolluted) return any;
        if (cacheDir == null) cacheDir = dir != null ? dir : new File(System.getProperty("java.io.tmpdir"));
        //noinspection ResultOfMethodCallIgnored
        cacheDir.mkdirs();
        File merged = new File(cacheDir, ".merged_p_" + System.currentTimeMillis() + "_" + parts.size());
        try (OutputStream out = new FileOutputStream(merged)) {
            byte[] buf = new byte[1 << 16];
            for (File part : parts.values()) {
                try (InputStream in = new FileInputStream(part)) {
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
        }
        return merged;
    }

    /** 把 xxx.001 / .002 / … 按顺序拼回一个整包，返回临时文件（放在 cache 里） */
    public static File mergeVolumes(File first, File cacheDir) throws IOException {
        if (parseAnyVolume(first.getName()) != null) {
            return mergePollutedVolumes(first, cacheDir);
        }
        String path = first.getAbsolutePath();
        String base = path.substring(0, path.length() - 3);   // 去掉 001
        List<File> parts = new ArrayList<>();
        for (int i = 1; i <= 999; i++) {
            File f = new File(String.format(Locale.US, "%s%03d", base, i));
            if (!f.isFile()) break;
            parts.add(f);
        }
        if (parts.size() <= 1) return first;
        if (cacheDir == null) cacheDir = first.getParentFile();
        //noinspection ResultOfMethodCallIgnored
        cacheDir.mkdirs();
        File merged = new File(cacheDir, ".merged_" + System.currentTimeMillis()
                + "_" + parts.size());
        try (OutputStream out = new FileOutputStream(merged)) {
            byte[] buf = new byte[1 << 16];
            for (File part : parts) {
                try (InputStream in = new FileInputStream(part)) {
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
        }
        return merged;
    }

    public static String stripArchiveExt(String name) {
        String n = name;
        String lower = name.toLowerCase(Locale.US);
        String[] exts = {".tar.gz", ".tar.bz2", ".tar.xz", ".tar.zst", ".tar.lz4",
                ".zip", ".7z", ".rar", ".tar", ".gz", ".bz2", ".xz", ".lz4", ".zst",
                ".tgz", ".tbz", ".txz", ".cab", ".iso", ".zipx", ".jar", ".apk",
                ".001", ".zip删除", ".7z删除", ".rar删除",
                ".mp4", ".mkv", ".avi", ".mov", ".wmv", ".flv", ".webm", ".m4v"};
        for (String e : exts) {
            if (lower.endsWith(e)) {
                n = name.substring(0, name.length() - e.length());
                break;
            }
        }
        // 伪装后缀：.zip.xxx
        for (String e : new String[]{".zip.", ".7z.", ".rar."}) {
            int idx = lower.indexOf(e);
            if (idx > 0) {
                n = name.substring(0, idx);
                break;
            }
        }
        if (n.isEmpty()) n = "解压结果";
        return n;
    }

    public static void deleteQuiet(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteQuiet(k);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    public static long dirSize(File dir) {
        if (dir == null || !dir.exists()) return 0;
        if (dir.isFile()) return dir.length();
        long sum = 0;
        File[] kids = dir.listFiles();
        if (kids != null) for (File k : kids) sum += dirSize(k);
        return sum;
    }

    /** 统计目录下文件数和总字节数。 */
    public static long[] countTree(File dir) {
        long files = 0, bytes = 0;
        if (dir == null || !dir.exists()) return new long[]{0, 0};
        if (dir.isFile()) return new long[]{1, dir.length()};
        File[] kids = dir.listFiles();
        if (kids != null) {
            for (File k : kids) {
                if (k.isDirectory()) {
                    long[] sub = countTree(k);
                    files += sub[0];
                    bytes += sub[1];
                } else {
                    files++;
                    bytes += k.length();
                }
            }
        }
        return new long[]{files, bytes};
    }

    public static boolean isAscii(String s) {
        if (s == null) return true;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) > 127) return false;
        return true;
    }

    /** 把临时目录里解出来的内容合并到目标目录：同分区优先 rename，跨分区再复制。 */
    public static void moveTree(File from, File to) throws IOException {
        if (from == null || !from.exists()) return;
        if (to == null) throw new IOException("目标目录为空");
        //noinspection ResultOfMethodCallIgnored
        to.mkdirs();
        File[] kids = from.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            File dst = new File(to, k.getName());
            if (k.isDirectory()) {
                moveTree(k, dst);
                //noinspection ResultOfMethodCallIgnored
                k.delete();
            } else {
                if (dst.exists()) //noinspection ResultOfMethodCallIgnored
                    dst.delete();
                if (!k.renameTo(dst)) {
                    copyFile(k, dst);
                    //noinspection ResultOfMethodCallIgnored
                    k.delete();
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        from.delete();
    }

    public static void copyFile(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null) //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        try (InputStream in = new FileInputStream(src);
             OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    public static void copyStream(InputStream in, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (parent != null) //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        try (OutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    public static boolean deleteQuietBool(File f) {
        if (f == null || !f.exists()) return true;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteQuiet(k);
        }
        //noinspection ResultOfMethodCallIgnored
        return f.delete() || !f.exists();
    }

    /** 从同目录说明文件里找「解压码：xxx / 密码: xxx」这类提示。 */
    private static final Pattern PWD_HINT = Pattern.compile(
            "(?:解压|压缩)?(?:密码|口令|提取码|解压码)\\s*[:：=]\\s*([^\\s，,。;；、|]+)");

    public static List<String> scanPasswordHints(File folder) {
        List<String> out = new ArrayList<>();
        if (folder == null || !folder.isDirectory()) return out;
        File[] kids = folder.listFiles();
        if (kids == null) return out;
        String[] exts = {".txt", ".nfo", ".md", ".ini", ".log", ".url", ".htm", ".html", ".bat"};
        for (File f : kids) {
            if (out.size() >= 20) break;
            if (!f.isFile() || f.length() > 4L * 1024 * 1024) continue;
            String low = f.getName().toLowerCase(Locale.US);
            boolean ok = false;
            for (String e : exts) if (low.endsWith(e)) { ok = true; break; }
            if (!ok) continue;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                char[] buf = new char[4096];
                int n;
                while ((n = br.read(buf)) > 0) sb.append(buf, 0, n);
            } catch (Throwable ignored) { continue; }
            Matcher m = PWD_HINT.matcher(sb.toString());
            while (m.find()) {
                String v = m.group(1).trim();
                while (v.startsWith("\"") || v.startsWith("'") || v.startsWith("`")) v = v.substring(1);
                while (v.endsWith("\"") || v.endsWith("'") || v.endsWith("`")
                        || v.endsWith("。") || v.endsWith("．")) {
                    v = v.substring(0, v.length() - 1);
                }
                if (!v.isEmpty() && v.length() <= 64 && !out.contains(v)) out.add(v);
                if (out.size() >= 20) break;
            }
        }
        return out;
    }

    public static String sha256(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format(Locale.US, "%02x", b & 0xff));
        return sb.toString();
    }

    public static void writeText(File file, String text, Charset cs) throws IOException {
        File parent = file.getParentFile();
        if (parent != null) //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(cs == null ? StandardCharsets.UTF_8 : cs));
        }
    }

    /** 与电脑版一致的「拖我校验.bat」脚本。 */
    public static final String DRAG_VERIFY_BAT = "@echo off\r\n"
            + "chcp 936 >nul 2>nul\r\n"
            + "title 压缩包完整性校验\r\n"
            + "setlocal enabledelayedexpansion\r\n\r\n"
            + "if \"%~1\"==\"\" (\r\n"
            + "  echo.\r\n"
            + "  echo   用法：把压缩包（或它的任意一卷）拖到本文件图标上，\r\n"
            + "  echo         程序会自动算出 SHA-256，并告诉你有没有损坏。\r\n"
            + "  echo.\r\n"
            + "  pause\r\n"
            + "  exit /b 0\r\n"
            + ")\r\n\r\n"
            + "set \"FILE=%~f1\"\r\n"
            + "set \"DIR=%~dp0\"\r\n"
            + "set \"FOUND=\"\r\n"
            + "for %%s in (\"%DIR%*.sha256\") do set \"FOUND=1\"\r\n"
            + "if not defined FOUND (\r\n"
            + "  echo.\r\n"
            + "  echo   这个文件夹里没有 .sha256 校验文件，没法校验。\r\n"
            + "  echo   请把校验文件和压缩包放在一起。\r\n"
            + "  echo.\r\n"
            + "  pause\r\n"
            + "  exit /b 1\r\n"
            + ")\r\n\r\n"
            + "echo.\r\n"
            + "echo   文件：%~nx1\r\n"
            + "echo   正在计算 SHA-256，大文件请稍等 ...\r\n"
            + "set \"GOT=\"\r\n"
            + "for /f \"skip=1 delims=\" %%a in ('certutil -hashfile \"%FILE%\" SHA256') do (\r\n"
            + "  if not defined GOT set \"GOT=%%a\"\r\n"
            + ")\r\n"
            + "set \"GOT=%GOT: =%\"\r\n"
            + "if not defined GOT (\r\n"
            + "  echo   算不出校验值，文件可能读不了或者没下载完整。\r\n"
            + "  echo.\r\n"
            + "  pause\r\n"
            + "  exit /b 1\r\n"
            + ")\r\n"
            + "echo   本机算出：%GOT%\r\n"
            + "echo.\r\n"
            + "findstr /i /c:\"%GOT%\" \"%DIR%*.sha256\" >nul 2>nul\r\n"
            + "if errorlevel 1 (\r\n"
            + "  echo   [失败] 校验值和记录对不上 —— 文件已损坏或被改动，请重新下载\r\n"
            + ") else (\r\n"
            + "  echo   [通过] 文件完好，可以放心使用\r\n"
            + ")\r\n"
            + "echo.\r\n"
            + "pause\r\n"
            + "endlocal\r\n";
}
