"""验证递归解到底：多层压缩包自动解开，中间包自动删除，分卷自动跟卷"""
import os
import sys
import time
import shutil
import tempfile
import subprocess

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import tkinter as tk
from tkinter import messagebox

import ui
from core import SevenZip, find_archives_in, split_volume

WORK = os.path.join(tempfile.gettempdir(), "deep_test")
shutil.rmtree(WORK, ignore_errors=True)
os.makedirs(WORK)

sz = SevenZip()
messagebox.showinfo = lambda *a, **k: None
messagebox.showwarning = lambda *a, **k: None


def make_tree(base, n=3, size=400):
    os.makedirs(base, exist_ok=True)
    for i in range(n):
        with open(os.path.join(base, f"真实文件{i}.txt"), "w", encoding="utf-8") as f:
            f.write((f"这是第 {i} 个真实文件的内容" + "字" * 40) * max(1, size // 200))


def pack(name, kind, members, cwd, vol=None):
    out = os.path.join(WORK, name)
    args = [sz.exe, "a", f"-t{kind}", "-mx1"]
    if vol:
        args.append(f"-v{vol}")  # 分卷
    args += [out] + members
    subprocess.run(args, cwd=cwd, capture_output=True)
    return out


# --- 场景 A：三层套娃 zip → zip → 7z → 真实文件
leaf = os.path.join(WORK, "leaf")
make_tree(leaf, 3)
inner7z = pack("第3层.7z", "7z", ["."], leaf)

mid_dir = os.path.join(WORK, "mid")
os.makedirs(mid_dir)
shutil.copy2(inner7z, os.path.join(mid_dir, "第3层.7z"))
mid_zip = pack("第2层.zip", "zip", ["第3层.7z"], mid_dir)

outer_dir = os.path.join(WORK, "outer")
os.makedirs(outer_dir)
shutil.copy2(mid_zip, os.path.join(outer_dir, "第2层.zip"))
outer_zip = pack("第1层.zip", "zip", ["第2层.zip"], outer_dir)

# --- 场景 B：分卷包塞进 zip（还原 PC.rar.lz4 那种「解开还是压缩包」的情形）
vol_dir = os.path.join(WORK, "vol")
os.makedirs(vol_dir, exist_ok=True)
for i in range(2):
    with open(os.path.join(vol_dir, f"随机{i}.bin"), "wb") as f:
        f.write(os.urandom(20000))  # 不可压缩，才分得出多卷
pack("分卷包.7z", "7z", ["."], vol_dir, vol="2k")
print("  生成的分卷:", sorted(f for f in os.listdir(WORK) if f.startswith("分卷包.7z.")))


def run_case(name, archive, expect_files):
    out = os.path.join(WORK, "_out_" + name)
    root = tk.Tk()
    root.withdraw()
    app = ui.App(root)
    app.book.items = []
    app.archive = archive
    app.archive_used = archive
    app.cur_fmt = "zip"
    app.entries = []
    app.password = ""
    app.out_var.set(out)

    app.do_extract(all_items=True)
    t = time.time()
    while time.time() - t < 40:
        root.update()
        time.sleep(0.02)
        # 递归跑完的标志：按钮恢复可用 且 已经不再出现新文件
    remaining = find_archives_in(out) if os.path.isdir(out) else []
    files = []
    for r_, _d, fs in os.walk(out):
        for f in fs:
            files.append(os.path.relpath(os.path.join(r_, f), out))
    root.destroy()

    ok = (len(files) == expect_files) and (len(remaining) == 0)
    print(f"[{'PASS' if ok else 'FAIL'}] {name}")
    print(f"        最终文件 {len(files)} 个 / 期望 {expect_files}，残留压缩包 {len(remaining)} 个")
    if remaining:
        print("        残留:", [os.path.basename(x) for x in remaining])
    return ok


print("=== A. 三层套娃 zip→zip→7z ===")
run_case("三层套娃", outer_zip, 3)

print("\n=== B. zip 里装 7z 分卷 ===")
vol_zip_dir = os.path.join(WORK, "volwrap")
os.makedirs(vol_zip_dir)
for f in os.listdir(WORK):
    if f.startswith("分卷包.7z."):
        shutil.copy2(os.path.join(WORK, f), vol_zip_dir)
print("  分卷文件:", sorted(os.listdir(vol_zip_dir)))
wrap_zip = pack("带分卷的包.zip", "zip", sorted(os.listdir(vol_zip_dir)), vol_zip_dir)
run_case("分卷套娃", wrap_zip, 2)

print("\n=== C. 辅助函数 ===")
print("  split_volume('x.part1.rar') =", split_volume("x.part1.rar"))
print("  split_volume('x.part2.rar') =", split_volume("x.part2.rar"))
print("  判定: 非第一卷应返回 False →",
      "PASS" if split_volume("x.part2.rar")[2] is False else "FAIL")

print("\n测试结束。")
