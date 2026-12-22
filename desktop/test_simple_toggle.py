"""验证「穷举简单密码」开关（桌面版）：
  - 默认不勾选，候选里只有常规密码本，不会默认轮询简单密码池
  - 未勾选时遇到简单密码包会弹密码框而不是自动解
  - 勾选后才会追加简单密码池并自动解开，命中后记进常规密码本
"""
import os
import shutil
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import tkinter as tk
from tkinter import simpledialog, messagebox

import ui
from core import SevenZip

WORK = os.path.join(tempfile.gettempdir(), "xb_simple_toggle_test")
shutil.rmtree(WORK, ignore_errors=True)
os.makedirs(WORK)

src = os.path.join(WORK, "src")
os.makedirs(src, exist_ok=True)
with open(os.path.join(src, "hello.txt"), "w", encoding="utf-8") as f:
    f.write("穷举简单密码开关测试")

sz = SevenZip()
enc = os.path.join(WORK, "simple742.zip")
subprocess.run([sz.exe, "a", "-tzip", "-mx1", "-p742", enc, "."],
               cwd=src, capture_output=True)
assert os.path.exists(enc), "造包失败"

messagebox.showinfo = lambda *a, **k: None
messagebox.showwarning = lambda *a, **k: None
asked = {"n": 0}


def fake_ask(*a, **k):
    asked["n"] += 1
    return None


simpledialog.askstring = fake_ask

root = tk.Tk()
root.withdraw()
app = ui.App(root)
app.book.path = os.path.join(WORK, "passwords.json")
app.book.items = []

failures = []


def check(name, cond, detail=""):
    print(f"[{'PASS' if cond else 'FAIL'}] {name}" + (f" ({detail})" if detail else ""))
    if not cond:
        failures.append(name)


def pump_until_done(limit=30):
    t = time.time()
    while time.time() - t < limit:
        root.update()
        if not app._busy:
            for _ in range(10):
                root.update()
                time.sleep(0.01)
            return True
        time.sleep(0.02)
    return False


# 1) 界面：复选框存在、默认未勾选
check("复选框文案为「穷举简单密码」",
      app.chk_brute_simple.cget("text") == "穷举简单密码",
      str(app.chk_brute_simple.cget("text")))
check("默认未勾选", app.brute_simple_var.get() is False)

# 2) 候选密码：默认只有常规密码本；勾选后才有简单密码池
c0 = app._candidate_passwords(False)
c1 = app._candidate_passwords(True)
check("默认候选只有常规密码本", c0 == app.book.ordered() and "742" not in c0,
      f"count={len(c0)}")
check("勾选后候选包含简单密码池", "742" in c1 and len(c1) > 1000,
      f"count={len(c1)}")

# 3) 未勾选：不自动尝试简单密码，弹密码框（这里模拟点跳过）
out0 = os.path.join(WORK, "out_unchecked")
app.batch = []
app.archive = enc
app.archive_used = enc
app.cur_fmt = "zip"
app.entries = []
app.password = ""
app.checked.clear()
app.out_var.set(out0)
app.do_extract(all_items=True)
done = pump_until_done(30)
files0 = []
for _r, _d, fs in os.walk(out0):
    files0.extend(fs)
check("未勾选时未自动解开简单密码包", done and not files0 and asked["n"] == 1,
      f"done={done} files={len(files0)} asked={asked['n']}")

# 4) 勾选后：自动轮询简单密码池并解开
out1 = os.path.join(WORK, "out_checked")
app.brute_simple_var.set(True)
app.archive = enc
app.archive_used = enc
app.cur_fmt = "zip"
app.entries = []
app.password = ""
app.checked.clear()
app.out_var.set(out1)
app.do_extract(all_items=True)
done = pump_until_done(30)
files1 = []
for _r, _d, fs in os.walk(out1):
    files1.extend(fs)
check("勾选后自动用简单密码池解开", done and "hello.txt" in files1 and asked["n"] == 1,
      f"done={done} files={files1} asked={asked['n']}")

# 5) 自动命中的简单密码会记进常规密码本
app.book.load()
pwd_list = [it.get("password") for it in app.book.items]
check("命中的 742 已记进常规密码本", "742" in pwd_list, str(pwd_list))

root.destroy()
print("\n全部通过" if not failures else "\n失败项: " + ", ".join(failures))
sys.exit(1 if failures else 0)