package com.shenshang.lvxia;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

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
                || n.contains(".zip.") || n.contains(".7z.") || n.contains(".rar.");
    }

    /** 分卷包判断：xxx.001 / xxx.r00 / xxx.part1.rar 之类，不能单独删也不能递归 */
    public static boolean isVolumePart(String name) {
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

    /** 把 xxx.001 / .002 / … 按顺序拼回一个整包，返回临时文件（放在 cache 里） */
    public static File mergeVolumes(File first, File cacheDir) throws IOException {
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
                ".001", ".zip删除", ".7z删除", ".rar删除"};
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
}
