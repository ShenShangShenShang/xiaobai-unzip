package com.shenshang.lvxia;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import java.io.File;

/**
 * 解压 / 压缩各自的默认输出目录（与电脑版一致：解压页和压缩页分开设置）。
 * 没设置过时默认 Download/小白解压；用户点「清除」后存空串，解压时回退到压缩包所在目录
 * （拿不到真实路径时仍回退默认目录），压缩时回退到默认目录。
 */
public final class OutputSettings {
    private static final String PREF = "lvxia_output";
    public static final String KEY_UNZIP = "unzip_default_dir";
    public static final String KEY_COMPRESS = "compress_default_dir";

    private final SharedPreferences sp;

    public OutputSettings(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static File fallbackBase() {
        return new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS), "小白解压");
    }

    /** 没设置过 → 默认 Download/小白解压；用户清除过 → 空串。 */
    public String getUnzipDefault() {
        if (!sp.contains(KEY_UNZIP)) return fallbackBase().getAbsolutePath();
        return sp.getString(KEY_UNZIP, "");
    }

    public String getCompressDefault() {
        if (!sp.contains(KEY_COMPRESS)) return fallbackBase().getAbsolutePath();
        return sp.getString(KEY_COMPRESS, "");
    }

    public void setUnzipDefault(String path) {
        sp.edit().putString(KEY_UNZIP, clean(path)).apply();
    }

    public void setCompressDefault(String path) {
        sp.edit().putString(KEY_COMPRESS, clean(path)).apply();
    }

    public void clearUnzipDefault() { setUnzipDefault(""); }
    public void clearCompressDefault() { setCompressDefault(""); }

    private static String clean(String s) {
        if (s == null) return "";
        s = s.trim();
        while (s.length() > 1 && (s.endsWith("/") || s.endsWith("\\"))) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    public static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /**
     * 解析本次实际输出根目录：
     * 本次指定 > 默认目录 > 源文件所在目录（仅解压且可写时）> 兜底目录。
     */
    public static File resolveDir(String thisTime, String defaultDir, File sourceFile, File fallback) {
        if (!isBlank(thisTime)) return new File(thisTime.trim());
        if (!isBlank(defaultDir)) return new File(defaultDir.trim());
        if (sourceFile != null && sourceFile.isFile()) {
            File parent = sourceFile.getAbsoluteFile().getParentFile();
            if (parent != null && parent.isDirectory() && parent.canWrite()) return parent;
        }
        return fallback;
    }

    public File resolveUnzipDir(String thisTime, File sourceFile) {
        return resolveDir(thisTime, getUnzipDefault(), sourceFile, fallbackBase());
    }

    public File resolveCompressDir(String thisTime) {
        return resolveDir(thisTime, getCompressDefault(), null, fallbackBase());
    }
}