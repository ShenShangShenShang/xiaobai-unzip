"""验证：密码本没命中时不报错了事，而是弹框要密码；输对后自动存进密码本"""
import os
import sys
import json
import time
import shutil
import tempfile
import subprocess

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import tkinter as tk
from tkinter import simpledialog, messagebox

import ui
from core import SevenZip, OK, ERR_PASSWORD

WORK = os.path.join(tempfile.gettempdir(), "pw_prompt_test")
shutil.rmtree(WORK, ignore_errors=True)
os.makedirs(WORK)

# --- 造一个加密 7z（密码 Pass123）
src = os.path.join(WORK, "src")
os.makedirs(src, exist_ok=True)
for i in range(3):
    with open(os.path.join(src, f"f{i}.txt"), "w", encoding="utf-8") as f:
        f.write("内容" * 80)

sz = SevenZip()
enc = os.path.join(WORK, "enc.7z")
subprocess.run([sz.exe, "a", f"-pPass123", "-mx1", enc, "."], cwd=src, capture_output=True)
assert os.path.exists(enc), "造包失败"

out = os.path.join(WORK, "out")

# --- 屏蔽弹窗，模拟用户输入
messagebox.showinfo = lambda *a, **k: None
messagebox.showwarning = lambda *a, **k: None
asked = {"n": 0}


def fake_ask(*a, **k):
    asked["n"] += 1
    return "Pass123" if asked["n"] == 1 else None


simpledialog.askstring = fake_ask

root = tk.Tk()
root.withdraw()
app = ui.App(root)
app.book.path = os.path.join(WORK, "passwords.json")
app.book.items = []

# 直接摆好状态（不跑打开流程，聚焦解压那条路径）
app.archive = enc
app.archive_used = enc
app.cur_fmt = "7z"
app.entries = []
app.password = ""
app.out_var.set(out)


def pump(sec):
    t = time.time()
    while time.time() - t < sec:
        root.update()
        time.sleep(0.02)


print("=== 1. 密码本为空时解压加密包 ===")
app.do_extract(all_items=True)
pump(25)
files = []
for r_, _d, fs in os.walk(out):
    files.extend(fs)
print(f"  解出文件数: {len(files)}  弹框次数: {asked['n']}")
print("  [PASS]" if files else "  [FAIL]", "弹框输入密码后成功解压")

print("\n=== 2. 输入的密码是否自动进密码本 ===")
app.book.load()
pwds = [it.get("password") for it in app.book.items]
print(f"  密码本内容: {pwds}")
print("  [PASS]" if "Pass123" in pwds else "  [FAIL]", "密码已自动保存")

print("\n=== 3. 下次打开同款包应自动命中（不再弹框）===")
app2_book_items = app.book.items
res = sz.smart_open(enc, [it["password"] for it in app2_book_items])
print(f"  code={res['code']} matched={res['matched_password']} entries={len(res['entries'])}")
print("  [PASS]" if res["code"] == OK and res["matched_password"] == "Pass123"
      else "  [FAIL]", "密码本命中")

root.destroy()
print("\n测试结束。")
