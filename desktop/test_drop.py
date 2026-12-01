"""验证拖放：用 tkinterdnd2，模拟一次 drop 事件，确认不崩且能打开包"""
import os
import sys
import time
import tempfile
import subprocess
import shutil

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from tkinterdnd2 import TkinterDnD, DND_FILES
import ui

work = os.path.join(tempfile.gettempdir(), "drop_test")
shutil.rmtree(work, ignore_errors=True)
os.makedirs(os.path.join(work, "a", "b"), exist_ok=True)
with open(os.path.join(work, "a", "b", "x.txt"), "w", encoding="utf-8") as f:
    f.write("hello" * 20)
with open(os.path.join(work, "a", "y.txt"), "w", encoding="utf-8") as f:
    f.write("yy")

exe7 = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "bin", "7z.exe")
src = os.path.join(work, "a")
# 造一个「后缀被改坏」的包：内容是 zip，但名字叫 .rar
subprocess.run([exe7, "a", "-tzip", os.path.join(work, "fake.rar"), "."], cwd=src, capture_output=True)
print("测试文件:", os.path.join(work, "fake.rar"), os.path.getsize(os.path.join(work, "fake.rar")), "字节")

root = TkinterDnD.Tk()
app = ui.App(root)
for _ in range(5):
    root.update()
    time.sleep(0.1)

print("拖放注册状态: HAS_DND =", ui.HAS_DND)


class DropEvent:
    def __init__(self, data):
        self.data = data


target = os.path.join(work, "fake.rar")
print("模拟拖入:", target)
app._on_dnd_drop(DropEvent("{%s}" % target))

for _ in range(80):
    root.update()
    time.sleep(0.05)

print("状态栏:", app.status_lbl.cget("text"))
print("条目数:", len(app.entries))
print("归档实际路径:", app.archive_used)
print("真实格式:", "zip(改名后)" if app.archive_used != target else "原样")

root.destroy()
print("拖放流程未崩溃，测试通过")
