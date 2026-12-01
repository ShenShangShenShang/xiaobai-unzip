# -*- coding: utf-8 -*-
"""桌面版单页改版 + 暗色模式 的功能自测（不点鼠标，直接驱动 App）"""
import os, sys, tempfile, shutil, random

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import ui
import core

ui.messagebox.showinfo = lambda *a, **k: None
ui.messagebox.showwarning = lambda *a, **k: None
ui.messagebox.askyesno = lambda *a, **k: True

tmp = tempfile.mkdtemp(prefix="xb_uitest_")
src_dir = os.path.join(tmp, "src")
os.makedirs(os.path.join(src_dir, "sub"))
open(os.path.join(src_dir, "a.txt"), "w", encoding="utf-8").write("hello 小白解压\n" * 200)
open(os.path.join(src_dir, "sub", "c.txt"), "w", encoding="utf-8").write("nested\n" * 50)
with open(os.path.join(src_dir, "b.bin"), "wb") as f:
    f.write(os.urandom(1024 * 1024))

arc = os.path.join(tmp, "sample.7z")
code, msg = core.SevenZip().compress([src_dir], arc, "标准", "不分卷", "", None, "7z")
assert code == core.OK, msg

root = ui.TkinterDnD.Tk() if ui.HAS_DND else ui.tk.Tk()
app = ui.App(root)
if not app.dark:
    app.toggle_theme()  # 固定从暗色起步，下面才能先测「暗→浅」

fails = []
total = [0]
def check(name, cond):
    total[0] += 1
    print(("PASS  " if cond else "FAIL  ") + name)
    if not cond:
        fails.append(name)

def p1():
    app.open_archive(arc)

def p2():
    check("打开压缩包→条目数 > 0", len(app.entries) > 0)
    out = os.path.join(tmp, "out")
    os.makedirs(out, exist_ok=True)
    app.out_var.set(out)
    app.do_extract(all_items=True)

def p3():
    files = []
    for r, _, fs in os.walk(os.path.join(tmp, "out")):
        files += fs
    check("全解→输出文件 >= 3", len(files) >= 3)
    app.toggle_theme()
    check("暗→浅切换后窗口仍在", bool(root.winfo_exists()))
    check("切浅色后日志区跟着变白", app.log_text.cget("bg") == "#fbfbfb")
    check("切浅色后进度条槽跟着变浅", app.total_bar._trough == "#e3e3e3")
    app.toggle_theme()
    check("浅→暗切换后窗口仍在", bool(root.winfo_exists()))
    check("切暗色后日志区不再是白底", app.log_text.cget("bg") == "#232327")
    check("切暗色后进度条槽不再是浅色", app.total_bar._trough == "#3b3c42")
    check("切暗色后窗口底色为深色", root.cget("bg") == "#1c1c20")

def p4():
    check("切主题后压缩包状态保留", app.archive == arc)
    app.open_compress()

def p5():
    check("压缩窗口能打开", bool(app._zip_win.winfo_exists()))
    app.sources = [src_dir]
    app._refresh_src()
    zout = os.path.join(tmp, "re.7z")
    app.out_file.set(zout)
    app.do_compress()

def p6():
    zout = os.path.join(tmp, "re.7z")
    check("压缩窗口发起压缩→产物非空", os.path.exists(zout) and os.path.getsize(zout) > 0)
    app.open_pwd_book()
    app.show_about()

def p7():
    check("密码本窗口能打开", bool(app._pwd_win.winfo_exists()))
    check("关于窗口能打开", bool(app._about_win.winfo_exists()))
    print("\n结果：%d 项通过，%d 项失败" % (total[0] - len(fails), len(fails)))
    root.destroy()

root.after(300, p1)
root.after(1600, p2)
root.after(3600, p3)
root.after(4200, p4)
root.after(5000, p5)
root.after(7000, p6)
root.after(7600, p7)
root.mainloop()

shutil.rmtree(tmp, ignore_errors=True)
try:
    os.remove(os.path.join(HERE, "settings.json"))
except OSError:
    pass
sys.exit(1 if fails else 0)
