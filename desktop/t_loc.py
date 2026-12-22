"""验收：中间文件只落「目的地盘」或「系统临时目录」，任务结束连空壳一起清掉。"""
import os
import sys
import shutil
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import core
from core import SevenZip, PasswordBook, temp_mark, cleanup_temps_since

SHELL = r"D:\AAagalgame\x"
TMP_SHELL = os.path.join("D:\\", core._TEMP_SUBDIR)
SYS_TMP = tempfile.gettempdir()

print("A. 无目的地 → 系统临时目录")
shutil.rmtree(TMP_SHELL, ignore_errors=True)
mk = temp_mark()
d1 = core._mk_temp("p7sniff_", None)
print("   落点:", d1)
print("   在系统临时目录下:", os.path.abspath(d1).startswith(os.path.abspath(SYS_TMP)))
open(os.path.join(d1, "a.bin"), "wb").write(b"x" * 1024)
cleanup_temps_since(mk)
print("   用完已删:", not os.path.exists(d1))

print("B. 目的地是 D 盘 → 放 D 盘 .xbyj_tmp")
shutil.rmtree(TMP_SHELL, ignore_errors=True)
mk = temp_mark()
d2 = core._mk_temp("p7shell_", SHELL)
print("   落点:", d2)
print("   在 D:\\.xbyj_tmp 下:", os.path.dirname(os.path.abspath(d2)) == os.path.abspath(TMP_SHELL))
open(os.path.join(d2, "b.bin"), "wb").write(b"y" * 2048)
cleanup_temps_since(mk)
print("   中间目录已删:", not os.path.exists(d2))
print("   .xbyj_tmp 空壳也已收掉:", not os.path.exists(TMP_SHELL))

print("C. 真包端到端：剥壳 + 解压，中间文件落 D 盘，收工清空")
arc = r"E:\下载\PC.rar(1).lz4"
dst = r"D:\AAagalgame\_xbyj_loc"
shutil.rmtree(dst, ignore_errors=True)
shutil.rmtree(TMP_SHELL, ignore_errors=True)
sz = SevenZip(os.path.join(os.path.dirname(os.path.abspath(__file__)), "bin", "7z.exe"))
book = PasswordBook(r"F:\Tools\小白解压\passwords.json")
mk = temp_mark()
res = sz.smart_open(arc, book.ordered(), dest=dst)
print("   code:", res["code"], "格式:", res["real_format"], "剥壳:", res["shell"])
inner = res["archive_used"]
print("   内层包位置:", inner)
print("   落在 D:\\.xbyj_tmp 下:", os.path.abspath(inner).startswith(os.path.abspath(TMP_SHELL) + os.sep))
ok = False
if res["code"] == core.OK:
    pwd_ok = res["matched_password"] or ""
    if not pwd_ok:
        for p in book.ordered():
            r0, _e0 = sz.test(inner, p)
            if r0 == 0:
                pwd_ok = p
                break
    print("   找到可用密码:", bool(pwd_ok))
    rc, err = sz.extract(inner, dst, pwd_ok, None)
    print("   解压 rc:", rc, "err:", (err or "")[:120])
    p = os.path.join(dst, "PC", "locales", "am.pak")
    ok = rc == 0 and os.path.isfile(p) and os.path.getsize(p) == 298835
    print("   解出 am.pak:", ok, os.path.getsize(p) if os.path.exists(p) else 0)
    if not ok:
        for r, dnames, fnames in os.walk(dst):
            print("     ", r.replace(dst, "…"), len(fnames))
            if r.count(os.sep) - dst.count(os.sep) > 2:
                dnames[:] = []
cleanup_temps_since(mk)
print("   收工后 .xbyj_tmp 还在吗:", os.path.exists(TMP_SHELL))
left = [n for n in os.listdir(SYS_TMP) if n.startswith(("p7shell_", "p7wrap_", "p7sniff_"))]
print("   系统临时目录 p7* 残留:", len(left))
shutil.rmtree(dst, ignore_errors=True)
print("CHECK", "PASS" if ok and not os.path.exists(TMP_SHELL) and not left else "FAIL")