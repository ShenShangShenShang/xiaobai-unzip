"""核心引擎功能自测：造包 → 列目录 → 密码轮询 → 选择性解压 → 伪装改名 → 压缩/分卷"""
import os
import shutil
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from core import SevenZip, PasswordBook, LEVELS, VOLUMES, OK, ERR_NOT_ARCHIVE, ERR_PASSWORD

WORK = "/tmp/p7test"
SZ = SevenZip()
PASSBOOK = ["wrong1", "Pass123"]   # 第二个才是对的，验证轮询


def sh(cmd):
    return subprocess.run(cmd, shell=True, capture_output=True)


def build_fixtures():
    shutil.rmtree(WORK, ignore_errors=True)
    os.makedirs(os.path.join(WORK, "src", "photos", "2024"), exist_ok=True)
    os.makedirs(os.path.join(WORK, "src", "docs"), exist_ok=True)

    with open(os.path.join(WORK, "src", "photos", "2024", "a.txt"), "w") as f:
        f.write("hello a\n")
    with open(os.path.join(WORK, "src", "photos", "2024", "b.txt"), "w") as f:
        f.write("hello b\n")
    with open(os.path.join(WORK, "src", "docs", "c.txt"), "w") as f:
        f.write("doc c\n")
    with open(os.path.join(WORK, "src", "root.txt"), "w") as f:
        f.write("root\n")

    cwd = os.path.join(WORK, "src")
    # 无密码 7z
    sh(f'cd "{cwd}" && 7z a -mx1 "{WORK}/plain.7z" . -sccUTF-8 > /dev/null')
    # 加密 7z（加密文件名）
    sh(f'cd "{cwd}" && 7z a -mx1 -pPass123 -mhe=on "{WORK}/enc.7z" . -sccUTF-8 > /dev/null')
    # 加密 zip
    sh(f'cd "{cwd}" && 7z a -tzip -pPass123 "{WORK}/enc.zip" . -sccUTF-8 > /dev/null')
    # 伪装成 jpg 的 zip
    shutil.copy2(os.path.join(WORK, "enc.zip"), os.path.join(WORK, "fake.jpg"))
    # 完全不是压缩包的文件
    with open(os.path.join(WORK, "notarchive.bin"), "wb") as f:
        f.write(b"\x00\x01\x02" * 1000)


def check(name, cond, extra=""):
    print(("  [PASS] " if cond else "  [FAIL] ") + name + (("  " + str(extra)) if extra and not cond else ""))


print("=== 0. 引擎可用性 ===")
print("7z:", SZ.exe)
check("7z 可执行", SZ.available())

build_fixtures()

print("\n=== 1. 列出条目（无密码包） ===")
code, entries, err = SZ.list_entries(os.path.join(WORK, "plain.7z"))
check("plain.7z 能列出", code == OK and len(entries) >= 3, f"code={code} n={len(entries)}")
for e in entries[:6]:
    print(f"     {'DIR ' if e.is_dir else 'FILE'} {e.path}  {e.size}")

print("\n=== 2. 加密包：无密码应报错 ===")
code, entries, err = SZ.list_entries(os.path.join(WORK, "enc.7z"))
check("enc.7z 无密码被拒", code == ERR_PASSWORD, f"code={code}")

print("\n=== 3. 密码轮询命中 ===")
code, pwd, entries, msg = SZ.open_archive(os.path.join(WORK, "enc.7z"), PASSBOOK)
check("轮询命中 Pass123", code == OK and pwd == "Pass123", f"code={code} pwd={pwd}")
print("     条目数:", len(entries))

print("\n=== 4. 选择性解压：只解 photos 文件夹 ===")
outdir = os.path.join(WORK, "out_photos")
code, msg = SZ.extract(os.path.join(WORK, "enc.7z"), outdir, "Pass123", items=["photos/*"])
ok = code == OK and os.path.isfile(os.path.join(outdir, "photos", "2024", "a.txt"))
check("只解出 photos/*", ok, f"code={code}")
check("没有解出 docs", not os.path.exists(os.path.join(outdir, "docs")))

print("\n=== 5. 解压 + 轮询（不给正确密码，靠密码本） ===")
outdir2 = os.path.join(WORK, "out_all")
code, pwd2, msg = SZ.extract_with_passwords(os.path.join(WORK, "enc.zip"), outdir2, PASSBOOK)
check("靠密码本解开 enc.zip", code == OK and pwd2 == "Pass123", f"code={code} pwd={pwd2}")

print("\n=== 6. 伪装文件：fake.jpg（其实是 zip，加密） ===")
res = SZ.smart_open(os.path.join(WORK, "fake.jpg"), PASSBOOK)
check("识别出 zip 并解开", res["code"] == OK, f"code={res['code']} fmt={res['real_format']} mode={res['mode']}")
print("     模式:", res["mode"], "| 真实格式:", res["real_format"], "| 命中密码:", res["matched_password"])

print("\n=== 7. 非压缩包：notarchive.bin 应报'不是压缩包' ===")
res = SZ.smart_open(os.path.join(WORK, "notarchive.bin"), PASSBOOK)
check("判定为非压缩包", res["code"] != OK)
print("     提示:", res["message"].replace("\n", " / "))

print("\n=== 8. 压缩：三档 + 分卷 100MB ===")
src = os.path.join(WORK, "src")
for lv in LEVELS:
    out = os.path.join(WORK, f"c_{list(LEVELS).index(lv)}.7z")
    code, msg = SZ.compress([src], out, lv, "不分卷", "", threads=3)
    check(f"压缩档[{lv}]", code == OK and os.path.isfile(out), f"code={code}")

code, msg = SZ.compress([src], os.path.join(WORK, "vol.7z"), "快速压缩", "100MB", "", threads=3)
check("分卷压缩 100MB", code == OK)

print("\n=== 9. 分卷解压 ===")
big = os.path.join(WORK, "big")
os.makedirs(big, exist_ok=True)
with open(os.path.join(big, "blob.bin"), "wb") as f:
    f.write(os.urandom(2 * 1024 * 1024))
sh(f'cd "{big}" && 7z a -mx0 -v1m "{WORK}/vol2.7z" . -sccUTF-8 > /dev/null')
vols = [f for f in os.listdir(WORK) if f.startswith("vol2.7z.")]
print("     生成分卷:", vols)
check("确实分出多卷", len(vols) >= 2, vols)

os.rename(os.path.join(WORK, "vol2.7z.002"), os.path.join(WORK, "vol2.7z.002.bak"))
missing = SZ.check_volumes(os.path.join(WORK, "vol2.7z.001"))
check("缺卷能报出文件名", missing == "vol2.7z.002", missing)
os.rename(os.path.join(WORK, "vol2.7z.002.bak"), os.path.join(WORK, "vol2.7z.002"))

d = os.path.join(WORK, "out_vol2")
code, msg = SZ.extract(os.path.join(WORK, "vol2.7z.001"), d, "")
ok = code == OK and os.path.isfile(os.path.join(d, "blob.bin"))
check("从 .001 整组解出", ok, f"code={code}")

print("\n=== 10. 密码本读写 ===")
pb = PasswordBook(os.path.join(WORK, "passwords.json"))
pb.add("Pass123", "测试")
pb.hit("Pass123")
pb2 = PasswordBook(os.path.join(WORK, "passwords.json"))
check("密码本持久化 + 命中计数", len(pb2.items) == 1 and pb2.items[0]["hits"] == 1, pb2.items)
check("排序优先命中", pb2.ordered()[0] == "Pass123")

print("\n=== 11. 缺卷检测 ===")
vol1 = os.path.join(WORK, "vol.7z.001")
check("卷齐全时返回 None", SZ.check_volumes(vol1) is None)

print("\n全部用例跑完。")
