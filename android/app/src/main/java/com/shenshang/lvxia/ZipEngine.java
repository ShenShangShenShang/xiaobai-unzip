package com.shenshang.lvxia;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

import net.lingala.zip4j.exception.ZipException;
import net.lingala.zip4j.model.FileHeader;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * 纯 Java 的 ZIP 解压兜底。
 *
 * 安卓上的 libarchive 遇到「中文名但没设 UTF-8 标志位」的 ZIP 时，
 * pathnameUtf8 和 pathname 都会返回 null，条目全被当成空路径跳过。
 * 这里先用 Commons Compress 读原始文件名字节判断编码，再逐条解压。
 *
 * 加密 ZIP 以前直接丢给内置 7-Zip，但它在中文输出路径下会出现
 * 「退出码 0、实际没写文件」的情况。现在用 zip4j 自己解密，
 * 支持 ZipCrypto 和 AES，密码从密码本里逐个试。
 */
final class ZipEngine {

    private ZipEngine() { }

    static ArchiveEngine.LayerResult extract(File file, File outDir, ArchiveEngine.Cb cb) {
        return extract(file, outDir, Collections.emptyList(), cb);
    }

    static ArchiveEngine.LayerResult extract(File file, File outDir, List<String> pwds,
                                             ArchiveEngine.Cb cb) {
        ArchiveEngine.LayerResult r = new ArchiveEngine.LayerResult();
        r.outDir = outDir;

        List<File> written = new ArrayList<>();
        try {
            outDir.mkdirs();
            Charset charset = detectCharset(file);
            if (isEncrypted(file, charset)) {
                return extractEncrypted(file, outDir, pwds, charset, cb);
            }

            try (ZipFile zf = new ZipFile(file, charset.name())) {
                Enumeration<ZipArchiveEntry> en = zf.getEntries();
                while (en.hasMoreElements()) {
                    if (cb != null && cb.isCancelled()) {
                        r.code = ArchiveEngine.ERR_CANCELLED;
                        r.message = "已取消";
                        for (File f : written) Util.deleteQuiet(f);
                        return r;
                    }
                    ZipArchiveEntry e = en.nextElement();
                    String safe = Util.safeName(e.getName());
                    if (safe.isEmpty()) continue;
                    if (e.isDirectory()) {
                        //noinspection ResultOfMethodCallIgnored
                        new File(outDir, safe).mkdirs();
                        continue;
                    }
                    if (e.isUnixSymlink()) continue;

                    File target = new File(outDir, safe);
                    File parent = target.getParentFile();
                    if (parent != null) //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    if (cb != null) cb.onEntry(safe, e.getSize());

                    long wrote = 0;
                    boolean stop = false;
                    try (InputStream in = zf.getInputStream(e);
                         OutputStream out = new FileOutputStream(target)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (cb != null && cb.isCancelled()) { stop = true; break; }
                            out.write(buf, 0, n);
                            if (cb != null) cb.onFileProgress(n, e.getSize());
                        }
                        if (!stop && cb != null && cb.isCancelled()) stop = true;
                        out.flush();
                        wrote = target.length();
                    }
                    if (stop) {
                        Util.deleteQuiet(target);
                        for (File f : written) Util.deleteQuiet(f);
                        r.code = ArchiveEngine.ERR_CANCELLED;
                        r.message = "已取消";
                        return r;
                    }
                    if (e.getSize() > 0 && wrote == 0) {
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

    /** 加密 ZIP：用 zip4j 按密码本顺序试，成功一个就解完。 */
    private static ArchiveEngine.LayerResult extractEncrypted(File file, File outDir, List<String> pwds,
                                                             Charset charset, ArchiveEngine.Cb cb) {
        ArchiveEngine.LayerResult r = new ArchiveEngine.LayerResult();
        r.outDir = outDir;
        if (pwds == null || pwds.isEmpty()) {
            r.code = ArchiveEngine.ERR_PASSWORD;
            r.message = "需要密码";
            return r;
        }

        String lastError = "密码都不对";
        int tried = 0;
        int total = pwds.size();
        for (String pwd : pwds) {
            if (pwd == null || pwd.isEmpty()) continue;
            tried++;
            if (cb != null && cb.isCancelled()) {
                r.code = ArchiveEngine.ERR_CANCELLED;
                r.message = "已取消";
                return r;
            }
            if (cb != null && tried > 15 && tried % 100 == 0) {
                cb.onLog("正在自动试常见密码（第 " + tried + " / " + total + " 条）…");
            }
            List<File> written = new ArrayList<>();
            try {
                net.lingala.zip4j.ZipFile zf = new net.lingala.zip4j.ZipFile(file);
                zf.setCharset(charset);
                zf.setPassword(pwd.toCharArray());
                List<FileHeader> headers = zf.getFileHeaders();
                for (FileHeader h : headers) {
                    if (cb != null && cb.isCancelled()) {
                        r.code = ArchiveEngine.ERR_CANCELLED;
                        r.message = "已取消";
                        for (File f : written) Util.deleteQuiet(f);
                        return r;
                    }
                    String safe = Util.safeName(h.getFileName());
                    if (safe.isEmpty()) continue;
                    if (h.isDirectory()) {
                        //noinspection ResultOfMethodCallIgnored
                        new File(outDir, safe).mkdirs();
                        continue;
                    }
                    File target = new File(outDir, safe);
                    File parent = target.getParentFile();
                    if (parent != null) //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    if (cb != null) cb.onEntry(safe, h.getUncompressedSize());

                    long wrote = 0;
                    boolean stop = false;
                    try (InputStream in = zf.getInputStream(h);
                         OutputStream out = new FileOutputStream(target)) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (cb != null && cb.isCancelled()) { stop = true; break; }
                            out.write(buf, 0, n);
                            if (cb != null) cb.onFileProgress(n, h.getUncompressedSize());
                        }
                        if (!stop && cb != null && cb.isCancelled()) stop = true;
                        out.flush();
                        wrote = target.length();
                    }
                    if (stop) {
                        Util.deleteQuiet(target);
                        for (File f : written) Util.deleteQuiet(f);
                        r.code = ArchiveEngine.ERR_CANCELLED;
                        r.message = "已取消";
                        return r;
                    }
                    written.add(target);
                    r.files++;
                    r.bytes += wrote;
                    if (cb != null) cb.onTotalProgress(r.bytes, -1);
                }
                if (r.files > 0) {
                    r.matchedPassword = pwd;
                    return r;
                }
            } catch (ZipException ze) {
                lastError = ze.getMessage() == null ? ze.toString() : ze.getMessage();
                for (File f : written) Util.deleteQuiet(f);
                r.files = 0;
                r.bytes = 0;
                if (!isWrongPassword(ze)) {
                    r.code = ArchiveEngine.ERR_OTHER;
                    r.message = lastError;
                    return r;
                }
            } catch (Throwable t) {
                lastError = t.getMessage() == null ? t.toString() : t.getMessage();
                for (File f : written) Util.deleteQuiet(f);
                r.files = 0;
                r.bytes = 0;
            }
        }
        r.code = ArchiveEngine.ERR_PASSWORD;
        r.message = lastError;
        return r;
    }

    private static boolean isWrongPassword(ZipException ze) {
        if (ze.getType() == ZipException.Type.WRONG_PASSWORD) return true;
        String m = ze.getMessage();
        return m != null && (m.toLowerCase().contains("wrong password")
                || m.contains("password"));
    }

    private static boolean isEncrypted(File file, Charset charset) throws IOException {
        try (ZipFile zf = new ZipFile(file, charset.name())) {
            Enumeration<ZipArchiveEntry> en = zf.getEntries();
            while (en.hasMoreElements()) {
                ZipArchiveEntry e = en.nextElement();
                if (e.getGeneralPurposeBit().usesEncryption()) return true;
            }
        }
        return false;
    }

    /** 读中央目录里的原始文件名字节，判断这批名字是 UTF-8 还是 GBK。 */
    private static Charset detectCharset(File file) {
        boolean hasNonAscii = false;
        boolean allUtf8 = true;
        try (ZipFile zf = new ZipFile(file, "GBK")) {
            Enumeration<ZipArchiveEntry> en = zf.getEntries();
            while (en.hasMoreElements()) {
                ZipArchiveEntry e = en.nextElement();
                // 设了 UTF-8 标志的条目，Commons Compress 自己会按 UTF-8 解，不参与判断
                if ((e.getRawFlag() & 0x800) != 0) continue;
                byte[] raw = e.getRawName();
                if (raw == null || raw.length == 0) continue;
                for (byte b : raw) {
                    if (b < 0) {
                        hasNonAscii = true;
                        break;
                    }
                }
                if (hasNonAscii && !isValidUtf8(raw)) {
                    allUtf8 = false;
                    break;
                }
            }
        } catch (Throwable ignored) {
            return StandardCharsets.UTF_8;
        }
        return hasNonAscii && !allUtf8 ? Charset.forName("GBK") : StandardCharsets.UTF_8;
    }

    private static boolean isValidUtf8(byte[] bytes) {
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }
}
