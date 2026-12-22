package com.shenshang.lvxia;

import android.content.Context;

import java.io.File;

/** 解压后 / 压缩后的完整性校验。 */
public final class VerifyEngine {

    private VerifyEngine() {}

    public static class Result {
        public boolean ok;
        public String message;

        public Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message == null ? "" : message;
        }
    }

    /** 解压后校验：优先用内置 7-Zip 整包自检，没有引擎时退化为产物非空检查。 */
    public static Result verifyExtracted(Context ctx, String archivePath, String password,
                                         File outDir, int depth, ArchiveEngine.Cb cb) {
        if (SevenZip.available(ctx)) {
            SevenZip.Result r = SevenZip.test(ctx, archivePath, password, cb);
            if (r.code == SevenZip.OK) {
                long[] c = Util.countTree(outDir);
                if (c[0] <= 0) return new Result(false, "校验失败（压缩包自检通过，但解压目录里没有文件）");
                return new Result(true, "校验通过（7-Zip 逐条 CRC 自检；解压目录 " + c[0] + " 个文件，"
                        + Util.size(c[1]) + "）");
            }
            if (r.code == SevenZip.ERR_PASSWORD) {
                return new Result(false, "校验失败（内置 7-Zip 报密码不正确）");
            }
            String detail = r.message == null ? "未知错误" : r.message;
            if (detail.length() > 260) detail = detail.substring(0, 260);
            return new Result(false, "校验失败（内置 7-Zip 自检报错：" + detail + "）");
        }
        long[] c = Util.countTree(outDir);
        if (c[0] <= 0) return new Result(false, "校验失败（没有找到解压出来的文件）");
        return new Result(true, "基础校验通过（" + c[0] + " 个文件，"
                + Util.size(c[1]) + "；当前环境无 7-Zip 引擎，未做整包 CRC 自检）");
    }

    /** 压缩后校验：对生成的压缩包做 7-Zip 整包自检。 */
    public static Result verifyCompressed(Context ctx, File archive, String password) {
        if (archive == null || !archive.isFile() || archive.length() == 0) {
            return new Result(false, "校验失败（压缩包不存在或为空）");
        }
        if (SevenZip.available(ctx)) {
            SevenZip.Result r = SevenZip.test(ctx, archive.getAbsolutePath(), password, null);
            if (r.code == SevenZip.OK) {
                return new Result(true, "校验通过（7-Zip 逐条 CRC 自检，压缩包完整可解压）");
            }
            String detail = r.message == null ? "未知错误" : r.message;
            if (detail.length() > 260) detail = detail.substring(0, 260);
            return new Result(false, "校验失败（" + detail + "）");
        }
        return new Result(true, "基础校验通过（文件存在且非空；当前环境无 7-Zip 引擎，未做整包 CRC 自检）");
    }
}