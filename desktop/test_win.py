"""桌面版全功能测试：用当前 7z 引擎造包并验证每一类功能"""
import os
import shutil
import subprocess
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from core import SevenZip, PasswordBook, LEVELS, VOLUMES, OK, ERR_PASSWORD

SZ = SevenZip()
WORK = os.path.join(tempfile.gettempdir(), "p7win")
PASSBOOK = ["wrong1", "Pass123"]


def sh(cwd, args):
    return subprocess.run([SZ.exe] + args, cwd=cwd, capture_output=True)


def check(name, cond, extra=""):
    print(("  [PASS] " if cond else "  [FAIL] ") + name + (("  " + str(extra)) if extra and not cond else ""))


print("=== 0. 引擎 ===")
print("  7z:", SZ.exe)
check("引擎可用", SZ.available())

shutil.rmtree(WORK, ignore_errors=True)
src = os.path.join(WORK, "src")
os.makedirs(os.path.join(src, "photos", "2024"), exist_ok=True)
os.makedirs(os.path.join(src, "docs"), exist_ok=True)
for p, c in [("photos/2024/a.txt", "a"), ("photos/2024/b.txt", "b"), ("docs/c.txt", "c"), ("root.txt", "r")]:
    with open(os.path.join(src, p), "w", encoding="utf-8") as f:
        f.write(c)

print("\n=== 1. 造包（内置 7z） ===")
sh(src, ["a", "-mx1", os.path.join(WORK, "plain.7z"), "."])
sh(src, ["a", "-mx1", "-pPass123", "-mhe=on", os.path.join(WORK, "enc.7z"), "."])
sh(src, ["a", "-tzip", "-pPass123", os.path.join(WORK, "enc.zip"), "."])
print("  包文件:", [f for f in os.listdir(WORK) if not os.path.isdir(os.path.join(WORK, f))])

print("\n=== 2. 列目录 ===")
code, entries, err = SZ.list_entries(os.path.join(WORK, "plain.7z"))
check("plain.7z 列出条目", code == OK and len(entries) >= 3, f"code={code} n={len(entries)}")
check("条目里不含归档自身", all(not e.path.lower().endswith("plain.7z") for e in entries))

print("\n=== 3. 加密包拒绝 ===")
code, entries, _ = SZ.list_entries(os.path.join(WORK, "enc.7z"))
check("无密码被拒", code == ERR_PASSWORD, code)

print("\n=== 4. 密码轮询 ===")
code, pwd, entries, msg = SZ.open_archive(os.path.join(WORK, "enc.7z"), PASSBOOK)
check("轮询命中", code == OK and pwd == "Pass123", f"{code}/{pwd}")

print("\n=== 5. 选择性解压（只解 photos） ===")
out1 = os.path.join(WORK, "out_photos")
code, msg = SZ.extract(os.path.join(WORK, "enc.7z"), out1, "Pass123", items=["photos/*"])
check("只解出 photos", code == OK and os.path.isfile(os.path.join(out1, "photos", "2024", "a.txt")), f"code={code}")
check("没解出 docs", not os.path.exists(os.path.join(out1, "docs")))

print("\n=== 6. 只解单个文件 ===")
out2 = os.path.join(WORK, "out_single")
code, msg = SZ.extract(os.path.join(WORK, "enc.7z"), out2, "Pass123", items=["root.txt"])
check("只解 root.txt", code == OK and os.path.isfile(os.path.join(out2, "root.txt")))
check("没有其他文件", not os.path.exists(os.path.join(out2, "docs")))

print("\n=== 7. 伪装识别：把加密 zip 改名成 .jpg ===")
fake = os.path.join(WORK, "fake.jpg")
shutil.copy2(os.path.join(WORK, "enc.zip"), fake)
res = SZ.smart_open(fake, PASSBOOK)
check("伪装文件能解开", res["code"] == OK, f"{res['code']} fmt={res['real_format']} mode={res['mode']}")
print("    模式:", res["mode"], "| 真实格式:", res["real_format"], "| 密码:", res["matched_password"])

print("\n=== 8. 非压缩包 ===")
bad = os.path.join(WORK, "notarchive.bin")
with open(bad, "wb") as f:
    f.write(b"\x00\x01\x02" * 500)
res = SZ.smart_open(bad, PASSBOOK)
check("判定不是压缩包", res["code"] != OK)
print("    提示:", res["message"].replace("\n", " / "))

print("\n=== 9. 压缩三档 ===")
for i, lv in enumerate(LEVELS):
    out = os.path.join(WORK, f"c{i}.7z")
    code, msg = SZ.compress([src], out, lv, "不分卷", "", threads=3)
    check(f"[{lv}]", code == OK and os.path.isfile(out), f"code={code}")

print("\n=== 10. 分卷压缩 + 分卷解压 ===")
big = os.path.join(WORK, "big")
os.makedirs(big, exist_ok=True)
with open(os.path.join(big, "blob.bin"), "wb") as f:
    f.write(os.urandom(3 * 1024 * 1024))
code, msg = SZ.compress([big], os.path.join(WORK, "vol.7z"), "仅储存", "100MB", "", threads=2)
shalign = [f for f in os.listdir(WORK) if f.startswith("vol.7z.")]
print("    100MB 档对小文件不分卷，产物:", shalign or "vol.7z")
# 用 -v1m 手动造真分卷验证解压
sh(big, ["a", "-mx0", "-v1m", os.path.join(WORK, "vol2.7z"), "."])
vols = [f for f in os.listdir(WORK) if f.startswith("vol2.7z.")]
check("分出多卷", len(vols) >= 2, vols)
missing = SZ.check_volumes(os.path.join(WORK, "vol2.7z.001"))
check("卷齐全", missing is None, missing)
out3 = os.path.join(WORK, "out_vol")
code, msg = SZ.extract(os.path.join(WORK, "vol2.7z.001"), out3, "")
check("从 .001 整组解出", code == OK and os.path.isfile(os.path.join(out3, "blob.bin")), f"code={code}")

print("\n=== 11. 压缩加密 + 解压轮询 ===")
outenc = os.path.join(WORK, "secret.7z")
code, _ = SZ.compress([src], outenc, "快速压缩", "不分卷", "MyPwd2026", threads=2)
check("加密压缩成功", code == OK)
out4 = os.path.join(WORK, "out_secret")
code, pwd, msg = SZ.extract_with_passwords(outenc, out4, ["x", "MyPwd2026"])
check("密码本解开加密包", code == OK and pwd == "MyPwd2026", f"{code}/{pwd}")

print("\n=== 12. 密码本 ===")
pb = PasswordBook(os.path.join(WORK, "passwords.json"))
pb.items = []
pb.add("MyPwd2026", "测试")
pb.hit("MyPwd2026")
pb2 = PasswordBook(os.path.join(WORK, "passwords.json"))
check("持久化+计数", pb2.items[0]["hits"] == 1, pb2.items)
check("命中优先排序", pb2.ordered()[0] == "MyPwd2026")

print("\n=== 13. rar 能力 ===")
r = subprocess.run([SZ.exe], capture_output=True, text=True)
ver = next((ln.strip() for ln in r.stdout.splitlines() if ln.startswith("7-Zip")), "当前 7-Zip")
print(f"    {ver}；支持解 rar/rar5，但不支持创建 rar（已按设计不提供）")

print("\n桌面版功能测试结束。")
