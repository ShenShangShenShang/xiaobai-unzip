"""
ui.py — 小白解压
界面：解压（浏览/选择性解压/密码轮询） / 压缩（三档/分卷/线程 n-1） / 密码本
"""
import os
import re
import sys
import threading
import queue
import time

# Linux/X11 下 Tk 是多线程客户端，不先声明就会在 xcb 里断言失败直接 abort
if sys.platform.startswith("linux"):
    try:
        import ctypes
        import ctypes.util
        _x11 = ctypes.CDLL(ctypes.util.find_library("X11"))
        _x11.XInitThreads()
    except Exception:
        pass

import tkinter as tk
from tkinter import ttk, filedialog, messagebox, simpledialog

# 拖放优先用 tkinterdnd2：它把拖放事件交给 Tk 自己的事件循环，
# 全程在主线程，不会出现「非主线程碰 Tk 直接 __fastfail」的闪退。
try:
    from tkinterdnd2 import TkinterDnD, DND_FILES
    HAS_DND = True
except Exception:
    TkinterDnD = None
    DND_FILES = None
    HAS_DND = False

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from core import (SevenZip, PasswordBook, LEVELS, VOLUMES, OK, ERR_PASSWORD,
                  find_archives_in, out_dir_for, delete_with_volumes,
                  DirProgress, locate_entry)
from treeutil import build_tree_rows, collect_extract_items, default_out_dir, suggest_out_file, human_size

APP_TITLE = "小白解压"
BG = "#ffffff"
FG = "#1b1b1b"
ACCENT = "#C97B12"
CARD = "#f5f6f7"
BORDER = "#dcdcdc"


# Win10/11 有 Microsoft YaHei UI，Win7 只有 Microsoft YaHei；
# 直接写死 UI 字体的话，Win7 上会掉回宋体，整个界面变丑。
UI_FONT = "Microsoft YaHei UI"


def _pick_ui_font(root):
    from tkinter import font as tkfont
    try:
        fams = set(tkfont.families(root))
    except Exception:
        fams = set()
    for name in (UI_FONT, "Microsoft YaHei", "Segoe UI"):
        if name in fams:
            return name
    return "TkDefaultFont"



class Bar(tk.Canvas):
    """自绘进度条。ttk 的进度条在 Sun Valley 主题下高度被锁死成一条细线，
    thickness 不起作用，只能自己画才压得住。对外接口保持 set() / cget('value')。"""

    def __init__(self, master, width=520, height=16, **kw):
        bg = kw.pop("bg", BG)
        super().__init__(master, width=width, height=height, highlightthickness=0,
                         bd=0, bg=bg, **kw)
        self._bw, self._bh = width, height
        self._val = 0.0
        self._trough = "#e3e3e3"
        self._fill = "#0f6cbd"
        self._redraw()

    def _rrect(self, x1, y1, x2, y2, **kw):
        r = min((y2 - y1) / 2, (x2 - x1) / 2)
        pts = [x1 + r, y1, x2 - r, y1, x2, y1, x2, y1 + r,
               x2, y2 - r, x2, y2, x2 - r, y2, x1 + r, y2,
               x1, y2, x1, y2 - r, x1, y1 + r, x1, y1]
        return self.create_polygon(pts, smooth=True, **kw)

    def _redraw(self):
        self.delete("all")
        w, h = self._bw, self._bh
        self._rrect(1, 1, w - 1, h - 1, fill=self._trough, outline="")
        if self._val > 0:
            fw = max(h, (w - 2) * self._val / 100.0)
            self._rrect(1, 1, fw, h - 1, fill=self._fill, outline="")

    def set(self, pct):
        v = max(0.0, min(100.0, float(pct)))
        if abs(v - self._val) < 0.4 and v not in (0.0, 100.0):
            return
        self._val = v
        self._redraw()

    def cget(self, key):
        if key == "value":
            return self._val
        return super().cget(key)



def _palette(dark: bool) -> dict:
    if dark:
        return {"bg": "#1c1c20", "fg": "#e9e9ea", "sub": "#9aa0a6", "card": "#2a2b30",
                "border": "#3b3c42", "log": "#232327", "log_fg": "#c9c9cc",
                "trough": "#3b3c42", "accent": "#4da3ff"}
    return {"bg": "#ffffff", "fg": "#1b1b1b", "sub": "#7a7a7a", "card": "#f5f6f7",
            "border": "#dcdcdc", "log": "#fbfbfb", "log_fg": "#4a4a4a",
            "trough": "#e3e3e3", "accent": "#0f6cbd"}


class App:
    def __init__(self, root):
        self.root = root
        self.sz = SevenZip()
        if getattr(sys, "frozen", False):
            self.base_dir = os.path.dirname(os.path.abspath(sys.executable))
        else:
            self.base_dir = os.path.dirname(os.path.abspath(__file__))
        self.book = PasswordBook(os.path.join(self.base_dir, "passwords.json"))
        self.dark = self._load_dark()
        self.P = _palette(self.dark)
        self.last_dropped = []

        # 当前打开的包
        self.archive = ""
        self.archive_used = ""
        self.password = ""
        self.entries = []
        self.checked = set()
        self.dir_map = {}
        self._last_pwd_reason = ""
        self._last_extract_error = ""

        # 压缩源
        self.sources = []

        # 批量解压队列（一次拖/选多个包时用）
        self.batch = []

        self.msg_q = queue.Queue()
        self._build_style()
        self._build_ui()
        self._bind_drop()
        self._poll()

        # 支持把文件拖到 exe 图标上（可以一次拖多个）
        files = [a for a in sys.argv[1:] if os.path.isfile(a)]
        if len(files) == 1:
            self.root.after(300, lambda: self.open_archive(files[0]))
        elif files:
            self.root.after(300, lambda: self.add_batch(files))

        if not self.sz.available():
            self.log("未找到 7z 引擎，请把 7z.exe 放到程序目录的 bin 文件夹下。")

    # ------------------------------------------------ 样式
    def _sync_titlebar(self, win=None):
        """让 Windows 原生标题栏跟着暗色/浅色走，不然暗色下顶上还是一条白的。"""
        if os.name != "nt":
            return
        win = win or self.root
        try:
            import ctypes
            hwnd = ctypes.windll.user32.GetParent(win.winfo_id()) or win.winfo_id()
            val = ctypes.c_int(1 if self.dark else 0)
            for attr in (20, 19):  # DWMWA_USE_IMMERSIVE_DARK_MODE，新旧两个编号
                if ctypes.windll.dwmapi.DwmSetWindowAttribute(
                        hwnd, attr, ctypes.byref(val), ctypes.sizeof(val)) == 0:
                    break
        except Exception:
            pass

    def _build_style(self):
        global UI_FONT
        UI_FONT = _pick_ui_font(self.root)
        st = ttk.Style()
        # 优先套 Sun Valley（Windows 11 Fluent）主题，配色调交给它；
        # 装不上就退回 clam，界面仍然能用。
        try:
            import sv_ttk
            sv_ttk.set_theme("dark" if self.dark else "light")
        except Exception:
            try:
                st.theme_use("clam")
            except Exception:
                pass
        # 主题只管配色，这里只管字体、行高和间距
        st.configure(".", font=(UI_FONT, 10))
        st.configure("TButton", padding=(14, 6), font=(UI_FONT, 10))
        st.configure("TNotebook.Tab", padding=(18, 9), font=(UI_FONT, 10))
        st.configure("Treeview", rowheight=28, font=(UI_FONT, 9))
        st.configure("Treeview.Heading", font=(UI_FONT, 9, "bold"))
        st.configure("TCombobox", padding=4)
        st.configure("Muted.TLabel", foreground=self.P["sub"])
        st.configure("Big.TButton", padding=(20, 16), font=(UI_FONT, 14, "bold"))
        st.configure("BigAccent.TButton", padding=(20, 16), font=(UI_FONT, 14, "bold"))
        try:
            st.map("BigAccent.TButton",
                   background=[("!disabled", "#0f6cbd" if not self.dark else "#2f7fd1")],
                   foreground=[("!disabled", "#ffffff")])
            st.configure("BigAccent.TButton", background="#0f6cbd" if not self.dark else "#2f7fd1",
                         foreground="#ffffff")
        except Exception:
            pass

    # ------------------------------------------------ 界面
    def _build_ui(self):
        self.root.title(APP_TITLE)
        self.root.geometry("1120x880")
        self.root.minsize(980, 760)
        self.root.configure(bg=self.P["bg"])

        # 顶部条
        top = ttk.Frame(self.root, padding=(18, 16, 18, 8))
        top.pack(fill="x")
        ttk.Label(top, text="小白解压", font=(UI_FONT, 22, "bold")).pack(side="left")
        ttk.Label(top, text="  压缩包工具 · 拖进来就能解", font=(UI_FONT, 10),
                  foreground=self.P["sub"]).pack(side="left", pady=(9, 0))
        ttk.Button(top, text="关于", command=self.show_about).pack(side="right")
        ttk.Button(top, text="密码本", command=self.open_pwd_book).pack(side="right", padx=8)
        self.theme_btn = ttk.Button(top, text=("浅色模式" if self.dark else "暗色模式"),
                                    command=self.toggle_theme)
        self.theme_btn.pack(side="right")

        self.main = ttk.Frame(self.root, padding=(18, 4, 18, 0))
        self.main.pack(fill="both", expand=True)
        self.tab_unzip = ttk.Frame(self.main, padding=8)
        self.tab_unzip.pack(fill="both", expand=True)
        self._build_unzip()

        # 底部三个大按钮
        self._build_actions()

        # 日志
        logf = ttk.Frame(self.root, padding=(18, 2, 18, 12))
        logf.pack(fill="x")
        self.log_text = tk.Text(logf, height=4, bg=self.P["log"], fg=self.P["log_fg"],
                                relief="flat", highlightthickness=1,
                                highlightbackground=self.P["border"],
                                font=("Consolas", 9), wrap="word", state="disabled")
        self.log_text.pack(side="left", fill="x", expand=True)
        sb = ttk.Scrollbar(logf, orient="vertical", command=self.log_text.yview)
        sb.pack(side="left", fill="y")
        self.log_text.configure(yscrollcommand=sb.set)
        self.root.after(10, self._sync_titlebar)
        self.root.after(400, self._sync_titlebar)

    def _build_actions(self):
        bar = ttk.Frame(self.root, padding=(18, 10, 18, 2))
        bar.pack(fill="x")
        for i in range(3):
            bar.columnconfigure(i, weight=1, uniform="act")
        # 用 tk.Button 而不是 ttk：Sun Valley 主题里自建的 ttk 样式画不出按钮底，
        # 大号按钮会变成一行悬空的字。
        self.btn_all = tk.Button(bar, text="全  解", font=(UI_FONT, 15, "bold"),
                                 bg=self.P["accent"], fg="#ffffff",
                                 activebackground=self.P["accent"], activeforeground="#ffffff",
                                 bd=0, relief="flat", cursor="hand2", pady=14,
                                 command=lambda: self.do_extract(all_items=True))
        self.btn_all.grid(row=0, column=0, sticky="ew", padx=(0, 6))
        self.btn_part = tk.Button(bar, text="解压选中", font=(UI_FONT, 15, "bold"),
                                  bg=self.P["card"], fg=self.P["fg"],
                                  activebackground=self.P["border"], activeforeground=self.P["fg"],
                                  bd=0, relief="flat", cursor="hand2", pady=14,
                                  highlightthickness=1, highlightbackground=self.P["border"],
                                  command=self.do_extract)
        self.btn_part.grid(row=0, column=1, sticky="ew", padx=6)
        self.btn_compress = tk.Button(bar, text="压  缩", font=(UI_FONT, 15, "bold"),
                                      bg=self.P["card"], fg=self.P["fg"],
                                      activebackground=self.P["border"], activeforeground=self.P["fg"],
                                      bd=0, relief="flat", cursor="hand2", pady=14,
                                      highlightthickness=1, highlightbackground=self.P["border"],
                                      command=self.open_compress)
        self.btn_compress.grid(row=0, column=2, sticky="ew", padx=(6, 0))

    # ---------- 解压页
    def _build_unzip(self, parent=None):
        f = parent or self.tab_unzip

        bar = ttk.Frame(f)
        bar.pack(fill="x", pady=(0, 8))
        ttk.Button(bar, text="选择压缩包", style="Accent.TButton", command=self.pick_archive).pack(side="left")
        self.arc_lbl = ttk.Label(bar, text="未选择（也可以直接把文件拖进来）", foreground=self.P["sub"])
        self.arc_lbl.pack(side="left", padx=12)

        self.status_lbl = ttk.Label(f, text="", foreground=ACCENT, font=(UI_FONT, 10, "bold"))
        self.status_lbl.pack(fill="x", pady=(0, 6))

        mid = ttk.Frame(f)
        mid.pack(fill="both", expand=True)

        cols = ("size",)
        self.tree = ttk.Treeview(mid, columns=cols, show="tree headings", selectmode="browse")
        self.tree.heading("#0", text="包内内容")
        self.tree.heading("size", text="大小")
        self.tree.column("#0", width=620, anchor="w")
        self.tree.column("size", width=110, anchor="e")
        self.tree.pack(side="left", fill="both", expand=True)

        sb = ttk.Scrollbar(mid, orient="vertical", command=self.tree.yview)
        sb.pack(side="left", fill="y")
        self.tree.configure(yscrollcommand=sb.set)
        self.tree.bind("<Double-1>", self._toggle_check)

        hint = ttk.Label(f, text="双击条目可勾选 / 取消；勾一个文件夹，就只解那个文件夹",
                         foreground=self.P["sub"])
        hint.pack(fill="x", pady=(6, 0))

        bot = ttk.Frame(f)
        bot.pack(fill="x", pady=(10, 0))
        ttk.Label(bot, text="解压到：").pack(side="left")
        self.out_var = tk.StringVar(value="")
        e = ttk.Entry(bot, textvariable=self.out_var, width=58)
        e.pack(side="left", padx=6)
        ttk.Button(bot, text="浏览", command=self.pick_outdir).pack(side="left")
        # 页内不再显示解压按钮，动作统一走底部三个大按钮

        # 两条进度：上面是总进度，下面是当前文件进度
        pf = ttk.Frame(f)
        pf.pack(fill="x", pady=(8, 0))
        ttk.Label(pf, text="总进度", width=8).pack(side="left")
        self.total_bar = Bar(pf, 380, 16, bg=self.P["bg"])
        self.total_bar.pack(side="left", padx=(0, 10))
        self._paint_bar(self.total_bar)
        self.total_lbl = ttk.Label(pf, text="", foreground=self.P["sub"], width=26)
        self.total_lbl.pack(side="left")

        pf2 = ttk.Frame(f)
        pf2.pack(fill="x", pady=(4, 0))
        ttk.Label(pf2, text="当前文件", width=8).pack(side="left")
        self.cur_bar = Bar(pf2, 380, 16, bg=self.P["bg"])
        self.cur_bar.pack(side="left", padx=(0, 10))
        self._paint_bar(self.cur_bar)
        self.cur_lbl = ttk.Label(pf2, text="", foreground=self.P["sub"], width=26)
        self.cur_lbl.pack(side="left")

    # ---------- 压缩页
    def _build_zip(self, parent=None):
        f = parent if parent is not None else ttk.Frame(self.root)

        bar = ttk.Frame(f)
        bar.pack(fill="x", pady=(0, 8))
        ttk.Button(bar, text="添加文件", command=lambda: self.add_src(False)).pack(side="left")
        ttk.Button(bar, text="添加文件夹", command=lambda: self.add_src(True)).pack(side="left", padx=6)
        ttk.Button(bar, text="移除选中", command=self.rm_src).pack(side="left")
        ttk.Button(bar, text="清空", command=self.clear_src).pack(side="left", padx=6)

        box = ttk.Frame(f)
        box.pack(fill="x", pady=(0, 10))
        self.src_list = tk.Listbox(box, height=6, relief="flat", bg=self.P["card"],
                                   fg=self.P["fg"], selectmode="extended", font=(UI_FONT, 9))
        self.src_list.pack(side="left", fill="x", expand=True)
        sb = ttk.Scrollbar(box, orient="vertical", command=self.src_list.yview)
        sb.pack(side="left", fill="y")
        self.src_list.configure(yscrollcommand=sb.set)

        g = ttk.Frame(f)
        g.pack(fill="x", pady=(0, 8))

        ttk.Label(g, text="格式").grid(row=0, column=0, sticky="w", padx=(0, 6))
        self.fmt_var = tk.StringVar(value="7z")
        ttk.Combobox(g, textvariable=self.fmt_var, values=["7z", "zip"], width=8,
                     state="readonly").grid(row=0, column=1, sticky="w", padx=(0, 20))

        ttk.Label(g, text="压缩档位").grid(row=0, column=2, sticky="w", padx=(0, 6))
        self.level_var = tk.StringVar(value="快速压缩")
        ttk.Combobox(g, textvariable=self.level_var, values=list(LEVELS.keys()), width=22,
                     state="readonly").grid(row=0, column=3, sticky="w", padx=(0, 20))

        ttk.Label(g, text="分卷").grid(row=0, column=4, sticky="w", padx=(0, 6))
        self.vol_var = tk.StringVar(value="不分卷")
        self._last_vol = "不分卷"
        self.vol_combo = ttk.Combobox(
            g, textvariable=self.vol_var,
            values=list(VOLUMES.keys()) + ["自定义…"], width=12, state="normal")
        self.vol_combo.grid(row=0, column=5, sticky="w")
        self.vol_combo.bind("<<<ComboboxSelected>>", self._on_vol_selected)

        g2 = ttk.Frame(f)
        g2.pack(fill="x", pady=(0, 8))
        ttk.Label(g2, text="密码（可选）").pack(side="left")
        self.zip_pwd = tk.StringVar(value="")
        ttk.Entry(g2, textvariable=self.zip_pwd, width=24, show="*").pack(side="left", padx=6)
        self.thread_lbl = ttk.Label(g2, text="", foreground="#7a7a7a")
        self.thread_lbl.pack(side="right")
        cpus = os.cpu_count() or 2
        self.threads = max(1, cpus - 1)
        self.thread_lbl.configure(text=f"压缩线程 {self.threads} / {cpus}")

        g3 = ttk.Frame(f)
        g3.pack(fill="x", pady=(0, 10))
        ttk.Label(g3, text="输出文件").pack(side="left")
        self.out_file = tk.StringVar(value="")
        ttk.Entry(g3, textvariable=self.out_file, width=62).pack(side="left", padx=6)
        ttk.Button(g3, text="另存为", command=self.pick_out_file).pack(side="left")

        self.btn_zip = ttk.Button(f, text="开始压缩", style="Accent.TButton", command=self.do_compress)
        self.btn_zip.pack(anchor="e")

        # 压缩只要一条进度：总进度
        pf = ttk.Frame(f)
        pf.pack(fill="x", pady=(10, 0))
        ttk.Label(pf, text="压缩进度", width=8).pack(side="left")
        self.zip_bar = Bar(pf, 520, 16, bg=self.P["bg"])
        self.zip_bar.pack(side="left", padx=(0, 10))
        self._paint_bar(self.zip_bar)
        self.zip_lbl = ttk.Label(pf, text="", foreground="#7a7a7a")
        self.zip_lbl.pack(side="left")

    # ---------- 密码本页
    def _build_pwd(self, parent=None):
        f = parent if parent is not None else ttk.Frame(self.root)

        bar = ttk.Frame(f)
        bar.pack(fill="x", pady=(0, 8))
        ttk.Label(bar, text="密码", width=6).pack(side="left")
        self.new_pwd = tk.StringVar(value="")
        ttk.Entry(bar, textvariable=self.new_pwd, width=30).pack(side="left", padx=(0, 10))
        ttk.Label(bar, text="备注", width=4).pack(side="left")
        self.new_note = tk.StringVar(value="")
        ttk.Entry(bar, textvariable=self.new_note, width=24).pack(side="left", padx=(0, 10))
        ttk.Button(bar, text="添加", style="Accent.TButton", command=self.add_pwd).pack(side="left")

        cols = ("pwd", "note", "hits", "last")
        self.pwd_tree = ttk.Treeview(f, columns=cols, show="headings", selectmode="browse")
        for c, t, w in (("pwd", "密码", 240), ("note", "备注", 260), ("hits", "命中次数", 90), ("last", "最近一次", 150)):
            self.pwd_tree.heading(c, text=t)
            self.pwd_tree.column(c, width=w, anchor="w")
        self.pwd_tree.pack(fill="both", expand=True)
        self.pwd_tree.bind("<Double-1>", self._show_pwd)

        foot = ttk.Frame(f)
        foot.pack(fill="x", pady=(8, 0))
        ttk.Button(foot, text="删除选中", command=self.del_pwd).pack(side="left")
        ttk.Button(foot, text="导入 txt（每行一条）", command=self.import_pwd).pack(side="left", padx=6)
        ttk.Label(foot, text="双击一行可查看明文；列表里默认打码", foreground="#9a9a9a").pack(side="right")

        self.refresh_pwd_tree()

    # ------------------------------------------------ 拖拽
    def _bind_drop(self):
        # 首选 tkinterdnd2：事件由 Tk 主循环派发，天然线程安全
        if HAS_DND:
            try:
                self.root.drop_target_register(DND_FILES)
                self.root.dnd_bind("<<Drop>>", self._on_dnd_drop)
                self.log("已启用拖拽：把压缩包直接拖进来即可")
                return
            except Exception as e:
                self.log(f"拖拽注册失败（{e}），尝试备用方案")

        # 备用 windnd：它的回调跑在独立线程，只能往队列里塞任务，
        # 绝对不能在里面直接调 Tk 的方法，否则会进程级崩溃。
        try:
            import windnd

            def on_drop(files):
                for b in files:
                    try:
                        p = b.decode("gbk")
                    except Exception:
                        p = b.decode("utf-8", "ignore")
                    if os.path.isfile(p):
                        self.msg_q.put(lambda pp=p: self.open_archive(pp))
            windnd.hook_dropfiles(self.root, func=on_drop)
            self.log("已启用拖拽（备用方案）")
        except Exception as e:
            self.log(f"拖拽不可用：{e}")

    def _on_dnd_drop(self, event):
        """tkinterdnd2 的拖放入口，一定在主线程，可以放心直接操作界面"""
        raw = (event.data or "").strip()
        if not raw:
            return
        # Windows 路径里的反斜杠会被 Tcl 当成转义符，先统一成正斜杠再拆列表
        raw = raw.replace("\\", "/")
        try:
            paths = list(self.root.tk.splitlist(raw))
        except Exception:
            paths = [raw.strip("{}")]
        files = [p.strip("{}") for p in paths if os.path.isfile(p.strip("{}"))]
        if not files:
            return
        self.last_dropped = list(files)
        if len(files) == 1:
            self.batch = []
            self.open_archive(files[0])
        else:
            self.add_batch(files)

    # ------------------------------------------------ 消息泵
    def _poll(self):
        try:
            while True:
                fn = self.msg_q.get_nowait()
                fn()
        except queue.Empty:
            pass
        self.root.after(60, self._poll)

    def log(self, s: str):
        def _do():
            self.log_text.configure(state="normal")
            self.log_text.insert("end", s.rstrip() + "\n")
            self.log_text.see("end")
            self.log_text.configure(state="disabled")
        self.msg_q.put(_do)

    def busy(self, on: bool):
        st = "disabled" if on else "normal"

        def _do():
            for name in ("btn_zip", "btn_all", "btn_part", "btn_compress"):
                w = getattr(self, name, None)
                if w is not None:
                    try:
                        w.configure(state=st)
                    except Exception:
                        pass
        self.msg_q.put(_do)

    # ------------------------------------------------ 进度条
    def _push_progress(self, which: str, pct: int, text: str = ""):
        """工作线程调这个：只往队列里塞，不碰控件"""
        def _do():
            val = max(0, min(100, int(pct)))
            name = {"zip": ("zip_bar", "zip_lbl"), "total": ("total_bar", "total_lbl")}.get(
                which, ("cur_bar", "cur_lbl"))
            bar = getattr(self, name[0], None)
            lbl = getattr(self, name[1], None)
            try:
                if bar is not None:
                    bar.set(val)
                if lbl is not None:
                    lbl.configure(text=text)
            except Exception:
                pass
        self.msg_q.put(_do)

    def _mk_progress(self, which: str):
        """造一个节流过的进度回调，避免刷爆消息队列"""
        state = {"t": 0.0, "p": -1}

        def cb(pct, name=""):
            now = time.time()
            if pct == state["p"] and now - state["t"] < 0.2:
                return
            if pct < 100 and now - state["t"] < 0.08:
                return
            state["t"], state["p"] = now, pct
            text = f"{pct}%"
            if name:
                short = os.path.basename(name)
                text = f"{pct}%  {short[:22]}"
            self._push_progress(which, pct, text)
        return cb

    def _mk_dual_progress(self, drive_total=True):
        """双进度回调：总进度驱动「总进度」条，单文件进度驱动「当前文件」条"""
        state = {"t": 0.0}

        def cb(total_pct, cur_pct, name=""):
            now = time.time()
            if now - state["t"] < 0.08 and total_pct < 100:
                return
            state["t"] = now
            if drive_total:
                self._push_progress("total", total_pct, f"{total_pct}%")
            text = f"{cur_pct}%"
            if name:
                text = f"{name[:20]}  {cur_pct}%"
            self._push_progress("cur", cur_pct, text)
        return cb

    def _reset_progress(self):
        for w in ("zip", "total", "cur"):
            self._push_progress(w, 0, "")
    # ------------------------------------------------ 解压流程
    def pick_archive(self):
        ps = filedialog.askopenfilenames(title="选择压缩包（可以按住 Ctrl 多选）")
        if not ps:
            return
        self.last_dropped = list(ps)
        if len(ps) == 1:
            self.batch = []
            self.open_archive(ps[0])
        else:
            self.add_batch(list(ps))

    def add_batch(self, paths):
        """一次选/拖了多个包：进批量模式，点「全解」一次全部解完"""
        self.batch = list(paths)
        self.archive = ""
        self.archive_used = ""
        self.entries = []
        self.checked.clear()
        self._fill_tree([])
        self.status_lbl.configure(
            text=f"批量模式 · 已选 {len(self.batch)} 个包 · 点「全解」逐个解到各自的文件夹",
            foreground=ACCENT)
        self.arc_lbl.configure(text=f"{len(self.batch)} 个压缩包", foreground=self.P['fg'])
        self.out_var.set("")
        for p in self.batch[:6]:
            self.log(f"  待解 {os.path.basename(p)}")
        if len(self.batch) > 6:
            self.log(f"  …… 另外 {len(self.batch) - 6} 个")

    def _batch_worker(self, paths):
        n = len(paths)
        ok_n = 0
        fails = []
        for i, p in enumerate(paths, 1):
            self._last_pwd_reason = ""
            self._last_extract_error = ""
            self._push_progress("total", int((i - 1) / n * 100),
                                f"{i}/{n}  {os.path.basename(p)[:16]}")
            self._push_progress("cur", 0, "")
            self.log(f"[{i}/{n}] {os.path.basename(p)}")
            res = self.sz.smart_open(p, self.book.ordered())
            if res["code"] == ERR_PASSWORD:
                pwd = self._ask_pwd_loop(p)
                if pwd is None:
                    fails.append((p, self._last_pwd_reason or "没提供密码"))
                    continue
                res = self.sz.smart_open(p, [pwd])
            if res["code"] != OK:
                first = (res["message"] or "解不开").splitlines()[0][:40]
                fails.append((p, first))
                self.log(f"   跳过：{first}")
                continue
            out = default_out_dir(p, res["entries"])
            got = self._run_deep_extract(out, None, res["archive_used"],
                                         res["matched_password"] or "", show_done=False)
            if got:
                ok_n += 1
            else:
                fails.append((p, self._last_extract_error or "解压失败"))

        self._push_progress("total", 100, "完成")
        self._push_progress("cur", 100, "完成")
        self.log(f"批量结束：成功 {ok_n} / {n}")

        def done():
            self.busy(False)
            if fails:
                msg = f"完成 {ok_n} 个，失败 {len(fails)} 个：\n\n"
                msg += "\n".join(f"· {os.path.basename(x)}：{r}" for x, r in fails[:8])
                if len(fails) > 8:
                    msg += f"\n…… 另外 {len(fails) - 8} 个"
                messagebox.showwarning("批量解压", msg)
            else:
                messagebox.showinfo("完成", f"{ok_n} 个包全部解完，各自放在源文件旁边的同名文件夹里。")
        self.msg_q.put(done)

    def _ask_pwd_loop(self, archive):
        """批量解压时只问一次密码；输错/取消只跳过当前包，返回可用密码或 None。"""
        self._last_pwd_reason = ""
        tip = ("密码本里没有能解开的密码。\n"
               "请输入这个压缩包的密码（输对会自动存进密码本）：\n\n"
               f"{os.path.basename(archive)}")
        np = self._ask_pwd_from_worker(tip)
        if np is None:
            self._last_pwd_reason = "没有输入密码"
            return None
        np = np.strip()
        if not np:
            self._last_pwd_reason = "密码为空"
            return None
        r = self.sz.smart_open(archive, [np])
        if r["code"] == OK:
            self._remember_password(np)
            self.msg_q.put(self._refresh_pwd_tree_safe)
            return np
        self._last_pwd_reason = ("密码不正确" if r["code"] == ERR_PASSWORD
                                 else f"解压失败（错误码 {r['code']}）")
        return None

    def _remember_password(self, pwd):
        """把成功使用的密码记进密码本，返回它是否本来就在本里。"""
        existed = pwd in self.book.ordered()
        if not existed:
            self.book.add(pwd, "解压时手动输入")
        self.book.hit(pwd)
        self.book.save()
        return existed

    def open_archive(self, path: str):
        self.batch = []          # 单包流程，退出批量模式
        self.status_lbl.configure(text="正在识别并尝试密码……", foreground="#c08a00")
        self.arc_lbl.configure(text=os.path.basename(path), foreground=self.P['fg'])
        threading.Thread(target=self._open_worker, args=(path,), daemon=True).start()

    def _open_worker(self, path: str):
        res = self.sz.smart_open(path, self.book.ordered())
        if res["code"] == ERR_PASSWORD:
            # 表头加密：内容列不出来，但不该说「解不开」，等着要密码就行
            self.archive = path
            self.archive_used = res["archive_used"]
            self.password = ""
            self.entries = []
            self.checked.clear()
            self.msg_q.put(lambda: self._open_locked(res))
            return
        if res["code"] != OK:
            self.msg_q.put(lambda: self._open_failed(res))
            return
        self.archive = path
        self.archive_used = res["archive_used"]
        self.password = res["matched_password"] or ""
        self.entries = res["entries"]
        self.checked.clear()
        if self.password:
            self.book.hit(self.password)
        self.msg_q.put(lambda: self._open_ok(res))

    def _open_meta(self, res):
        fmt = res.get("real_format") or os.path.splitext(self.archive)[1].lstrip(".") or "未知"
        mode = {"direct": "直接识别", "renamed": "改名重试成功",
                "unwrapped": "已剥壳"}.get(res["mode"], "已识别")
        return fmt, mode

    def _open_ok(self, res):
        fmt, mode = self._open_meta(res)
        if self.password:
            pwd = f"密码：{self.password}"
        elif res.get("encrypted"):
            pwd = "加密包 · 解压时要密码"
        else:
            pwd = "无需密码"
        self.status_lbl.configure(
            text=f"格式 {fmt} · {mode} · {pwd} · 共 {len(self.entries)} 项", foreground=ACCENT)
        self._fill_tree(self.entries)
        self.out_var.set(default_out_dir(self.archive, self.entries))
        self.log(f"打开 {os.path.basename(self.archive)}：{fmt}，{len(self.entries)} 项，{pwd}")

    def _open_locked(self, res):
        """表头加密，内容暂时看不到，但照样可以点解压"""
        fmt, mode = self._open_meta(res)
        self.status_lbl.configure(
            text=f"格式 {fmt} · {mode} · 加密包 · 需要密码（内容暂时看不到）",
            foreground="#b7791f")
        self._fill_tree([])
        self.out_var.set(default_out_dir(self.archive, []))
        self.log(f"打开 {os.path.basename(self.archive)}：{fmt}，"
                 f"文件名也被加密了，点「全解」时会让你输入密码")

    def _open_failed(self, res):
        # 别让上一个包的内容留在界面上误导人
        self.entries = []
        self.checked.clear()
        self._fill_tree([])
        self.status_lbl.configure(text=res["message"].splitlines()[0], foreground="#c0392b")
        self.log(res["message"])
        messagebox.showwarning("解不开", res["message"])

    def _fill_tree(self, entries):
        for i in self.tree.get_children():
            self.tree.delete(i)
        self.dir_map = {}
        for parent, iid, text, is_dir, size_text in build_tree_rows(entries):
            if parent and not self.tree.exists(parent):
                parent = ""
            try:
                self.tree.insert(parent, "end", iid=iid, text=text,
                                 values=(size_text,), open=True)
                self.dir_map[iid] = is_dir
            except Exception:
                pass

    def _toggle_check(self, event):
        iid = self.tree.identify_row(event.y)
        if not iid:
            return
        cur = self.tree.item(iid, "text")
        if iid in self.checked:
            self.checked.discard(iid)
            if cur.startswith("☑ "):
                self.tree.item(iid, text="☐ " + cur[2:])
            elif cur.startswith("📁") or cur.startswith("📄"):
                self.tree.item(iid, text="☐ " + cur[2:])
        else:
            self.checked.add(iid)
            if cur.startswith("☐ "):
                self.tree.item(iid, text="☑ " + cur[2:])
            elif cur.startswith("📁") or cur.startswith("📄"):
                self.tree.item(iid, text="☑ " + cur[2:])

    def pick_outdir(self):
        d = filedialog.askdirectory(title="解压到")
        if d:
            self.out_var.set(d)

    def do_extract(self, all_items=False):
        if self.batch and all_items:
            # 一次选了多个包：各自解到各自的文件夹
            self.busy(True)
            self._push_progress("total", 0, "开始")
            threading.Thread(target=self._batch_worker, args=(list(self.batch),), daemon=True).start()
            return
        if not self.archive:
            messagebox.showinfo("提示", "先选一个压缩包")
            return
        out = self.out_var.get().strip()
        if not out:
            out = default_out_dir(self.archive, self.entries)
            self.out_var.set(out)
        if all_items:
            items = None
        else:
            if not self.checked:
                messagebox.showinfo("提示", "双击勾选要解压的条目，或者点「全解」")
                return
            items = collect_extract_items(self.checked, self.dir_map)
        self.log(f"开始解压 {len(items) if items else '全部'} 项 → {out}")
        self.busy(True)
        self._reset_progress()
        threading.Thread(target=self._extract_worker, args=(out, items, self.archive_used, self.password),
                         daemon=True).start()

    MAX_DEPTH = 5

    def _extract_worker(self, out, items, archive_used, password):
        """解压线程入口：一路递归解到底"""
        try:
            self._run_deep_extract(out, items, archive_used, password)
        except Exception:
            import traceback
            tb = traceback.format_exc()
            self.log("递归解压途中出错了：\n" + tb)

            def done_err():
                self.busy(False)
                messagebox.showwarning("解压失败", tb.splitlines()[-1])
            self.msg_q.put(done_err)

    def _run_deep_extract(self, out, items, archive_used, password, show_done=True):
        """逐层解开：每解完一层就扫产物，还有压缩包就继续解，中间包解完就删。
        最多 5 层，防止无限套娃。返回 True 表示这一包成功。"""
        out = os.path.abspath(out)
        # 兜底：万一「解压到」指向的是个文件（比如手填成原包本身），退回它的上级目录
        if os.path.exists(out) and not os.path.isdir(out):
            parent = os.path.dirname(out)
            self.log(f"「解压到」指向的是文件，自动改用它的所在目录：{parent}")
            out = parent
        try:
            os.makedirs(out, exist_ok=True)
        except FileExistsError:
            out = out + "_解压"
            os.makedirs(out, exist_ok=True)

        # 解压前这个目录里已经存在的包不算「我们解出来的」，不碰它们
        pre_existing = {os.path.abspath(p) for p in find_archives_in(out)}

        layer = 1
        cur = [os.path.abspath(archive_used)]
        processed = set()
        final_archives = set()
        self._push_progress("cur", 0, "")
        self._push_progress("total", 0, "开始")
        is_batch = len(self.batch) > 1

        while cur and layer <= self.MAX_DEPTH:
            if layer > 1:
                self.log(f"— 第 {layer} 层：发现 {len(cur)} 个嵌套压缩包，继续解 —")
            nxt = []
            total_n = len(processed) + len(cur)
            for arc in cur:
                if arc in processed:
                    continue
                processed.add(arc)
                dst = out if layer == 1 else out_dir_for(arc)
                done_n = len(processed) - 1
                if is_batch:
                    self._push_progress("total", int(done_n / max(total_n, 1) * 100),
                                        f"第 {layer} 层  {os.path.basename(arc)[:20]}")
                # 进度换算都在 _extract_one_layer 内部做，别在外面再包一层
                dual = self._mk_dual_progress(drive_total=not is_batch)
                ok, pwd = self._extract_one_layer(arc, dst, items if layer == 1 else None, dual,
                                                  show_fail=not is_batch)
                if not ok:
                    if show_done:
                        self.msg_q.put(lambda: self.busy(False))
                    return False
                self._push_progress("cur", 100, "完成")
                if pwd:
                    self.password = pwd
                    self.msg_q.put(self._refresh_pwd_tree_safe)
                if layer >= 2:
                    n = delete_with_volumes(arc)
                    self.log(f"   ↳ 已清掉中间包 {os.path.basename(arc)}（连同分卷共 {n} 个文件）")
                found = find_archives_in(dst, skip=pre_existing)
                for a in found:
                    ap = os.path.abspath(a)
                    if ap not in processed:
                        nxt.append(ap)
            cur = nxt
            layer += 1
            if cur and layer > self.MAX_DEPTH:
                final_archives = set(cur)

        # 统计最终产物
        n_files = 0
        total_bytes = 0
        for root_, _d, fs in os.walk(out):
            for f in fs:
                p = os.path.join(root_, f)
                try:
                    total_bytes += os.path.getsize(p)
                    n_files += 1
                except Exception:
                    pass

        extra = ""
        if final_archives:
            extra = (f"\n\n注意：有 {len(final_archives)} 个包在 {self.MAX_DEPTH} 层之后还没解开，"
                     "已原样保留，没有删除。")
        self.log(f"递归解压完成：共 {n_files} 个文件，{human_size(total_bytes)}{extra}")
        self._push_progress("cur", 100, "完成")
        self._push_progress("total", 100, "完成")

        def done_ok():
            self.busy(False)
            messagebox.showinfo("完成", f"已解压到：\n{out}\n\n最终 {n_files} 个文件{extra}")
        if show_done:
            self.msg_q.put(done_ok)
        return True

    def _pkg_uncompressed(self, archive):
        """本包解开后大概多少字节，用来算进度"""
        try:
            c, ents, _ = self.sz.list_entries(archive, self.password or "")
            if c == OK and ents:
                tot = sum(int(getattr(e, "size", 0) or 0) for e in ents
                          if not getattr(e, "is_dir", False))
                if tot > 0:
                    return tot, ents
        except Exception:
            pass
        try:
            return max(1, os.path.getsize(archive) * 2), []
        except Exception:
            return 1, []

    def _dir_bytes(self, d):
        tot = 0
        for r_, _x, fs in os.walk(d):
            for f in fs:
                try:
                    tot += os.path.getsize(os.path.join(r_, f))
                except Exception:
                    pass
        return tot

    def _extract_one_layer(self, archive, dst, items, progress=None, show_fail=True):
        """解一层。密码本没命中就弹框问用户，输对了自动存进密码本。返回 (成功?, 密码)"""
        self._last_pwd_reason = ""
        self._last_extract_error = ""
        os.makedirs(dst, exist_ok=True)
        total_bytes, ents = self._pkg_uncompressed(archive)
        base_size = self._dir_bytes(dst)   # 已有文件不算我们的进度

        # 按包内顺序排出每个文件的起点，用来把落盘字节换算成「当前文件」进度
        seq = []
        acc = 0
        for e in ents or []:
            if getattr(e, "is_dir", False):
                continue
            raw = (getattr(e, "path", "") or "").replace("\\", "/").lstrip("./")
            if not raw:
                continue
            sz = max(0, int(getattr(e, "size", 0) or 0))
            seq.append((os.path.basename(raw), acc, sz))
            acc += sz

        st = {"total": 0, "cur": 0, "name": "", "idx": 0, "zbx": 0}

        def _emit():
            if not progress:
                return
            try:
                progress(st["total"], st["cur"], st["name"])
            except TypeError:
                try:
                    progress(st["total"], st["cur"])
                except Exception:
                    pass
            except Exception:
                pass

        def on_7z(pct, name=""):
            st["zbx"] = pct
            if name:
                base = os.path.basename(name.replace("\\", "/"))
                st["name"] = base
                for i, (b, _s, _z) in enumerate(seq):
                    if b == base:
                        st["idx"] = i
                        break
            if not st["total"] and pct:
                st["total"] = pct
            _emit()

        def on_dir(p, got=0):
            st["total"] = max(st["total"], p)
            if seq and got:
                idx, cpct = locate_entry(seq, got)
                st["idx"] = idx
                if not st["name"]:
                    st["name"] = seq[idx][0]
                st["cur"] = cpct
            else:
                st["cur"] = p
            _emit()

        watcher = DirProgress(dst, total_bytes, on_dir, baseline=base_size).start()

        try:
            code, pwd, msg = self.sz.extract_with_passwords(
                archive, dst, self.book.ordered(), items, on_7z)
        finally:
            watcher.stop(final_pct=100)

        if code == ERR_PASSWORD:
            tip = ("密码本里没有能解开的密码。\n"
                   f"请输入这个压缩包的密码（输对会自动存进密码本）：\n\n"
                   f"{os.path.basename(archive)}")
            newpwd = self._ask_pwd_from_worker(tip)
            if newpwd is None:
                self._last_pwd_reason = "没有输入密码"
                self._last_extract_error = "没有输入密码"
                self.log("已取消输入密码，跳过当前包。")
                return False, None
            newpwd = newpwd.strip()
            if not newpwd:
                self._last_pwd_reason = "密码为空"
                self._last_extract_error = "密码为空"
                self.log("密码为空，跳过当前包。")
                return False, None
            self.log(f"用输入的密码尝试解 {os.path.basename(archive)} …")
            code, msg = self.sz.extract(archive, dst, newpwd, items, on_7z)
            if code == OK:
                pwd = newpwd
                existed = self._remember_password(newpwd)
                self.log(f"密码正确，已{'更新' if existed else '存入'}密码本：{newpwd}")
            elif code == ERR_PASSWORD:
                self._last_pwd_reason = "密码不正确"

        if code == OK:
            self.log(f"   解出 {os.path.basename(archive)} → {dst}")
            return True, pwd

        warn = msg[-500:] if msg else "解压失败"
        if not self._last_pwd_reason:
            self._last_pwd_reason = f"解压失败（错误码 {code}）"
        self._last_extract_error = self._last_pwd_reason
        self.log(f"   解不开 {os.path.basename(archive)}（code={code}）：{warn}")

        if show_fail:
            def warn_box():
                messagebox.showwarning(
                    "解压失败",
                    f"{os.path.basename(archive)} 解不开（错误码 {code}）\n\n{warn[:300]}")
            self.msg_q.put(warn_box)
        return False, None

    def _ask_pwd_from_worker(self, tip):
        """在工作线程里安全地弹密码框：投递到主线程执行，阻塞等结果"""
        box = {}
        ev = threading.Event()

        def ask():
            try:
                box["pwd"] = simpledialog.askstring("需要密码", tip, show="*", parent=self.root)
            finally:
                ev.set()

        self.msg_q.put(ask)
        ev.wait()
        return box.get("pwd")

    def _refresh_pwd_tree_safe(self):
        try:
            self.refresh_pwd_tree()
        except Exception:
            pass

    # ------------------------------------------------ 压缩流程
    def add_src(self, folder: bool):
        if folder:
            p = filedialog.askdirectory(title="选择文件夹")
            if p:
                self.sources.append(p)
        else:
            ps = filedialog.askopenfilenames(title="选择文件")
            self.sources.extend(list(ps))
        self._refresh_src()

    def rm_src(self):
        for i in reversed(self.src_list.curselection()):
            if 0 <= i < len(self.sources):
                self.sources.pop(i)
        self._refresh_src()

    def clear_src(self):
        self.sources = []
        self._refresh_src()

    def _refresh_src(self):
        self.src_list.delete(0, "end")
        for s in self.sources:
            self.src_list.insert("end", s)
        if self.sources and not self.out_file.get().strip():
            self.out_file.set(suggest_out_file(self.sources[0], self.fmt_var.get()))

    def pick_out_file(self):
        p = filedialog.asksaveasfilename(title="输出文件", defaultextension=".7z",
                                         filetypes=[("7z 压缩包", "*.7z"), ("zip 压缩包", "*.zip")])
        if p:
            self.out_file.set(p)

    def _on_vol_selected(self, event=None):
        val = self.vol_var.get()
        if val == "自定义…":
            text = simpledialog.askstring(
                "自定义分卷", "输入每个分卷的大小，例如 200MB、1.5GB、512KB：",
                initialvalue="200MB", parent=self.root)
            if not text:
                self.vol_var.set(getattr(self, "_last_vol", "不分卷"))
                return
            text = text.strip().upper().replace(" ", "")
            m = re.match(r"^([0-9]+(?:\.[0-9]+)?)(KB|MB|GB)$", text)
            if not m or float(m.group(1)) <= 0:
                messagebox.showinfo("分卷大小不对", "请输入大于 0 的数值，并带 KB / MB / GB，例如 200MB、1.5GB。", parent=self.root)
                self.vol_var.set(getattr(self, "_last_vol", "不分卷"))
                return
            key = "自定义 " + text
            values = list(self.vol_combo["values"])
            if key not in values:
                self.vol_combo.configure(values=values + [key])
            self.vol_var.set(key)
        self._last_vol = self.vol_var.get()

    def do_compress(self):
        if not self.sources:
            messagebox.showinfo("提示", "先添加要压缩的文件或文件夹")
            return
        out = self.out_file.get().strip()
        if not out:
            messagebox.showinfo("提示", "先指定输出文件")
            return
        lv = self.level_var.get()
        vol = self.vol_var.get()
        pwd = self.zip_pwd.get()
        fmt = self.fmt_var.get()
        # 极限档大文件提示
        total = 0
        for s in self.sources:
            if os.path.isfile(s):
                total += os.path.getsize(s)
            else:
                for r, _, fs in os.walk(s):
                    for fn in fs:
                        try:
                            total += os.path.getsize(os.path.join(r, fn))
                        except Exception:
                            pass
        if "极限" in lv and total > 2 * 1024 ** 3:
            if not messagebox.askyesno("提醒",
                                       f"要压的数据约 {human_size(total)}，极限压缩会非常慢。\n仍然继续吗？"):
                return
        self.log(f"开始压缩：{lv}｜{vol}｜线程 {self.threads}｜格式 {fmt} → {out}")
        self.busy(True)
        self._push_progress("zip", 0, "开始")
        threading.Thread(target=self._compress_worker,
                         args=(list(self.sources), out, lv, vol, pwd, self.threads, fmt), daemon=True).start()

    def _compress_worker(self, srcs, out, lv, vol, pwd, threads, fmt):
        cb = self._mk_progress("zip")
        code, msg = self.sz.compress(srcs, out, lv, vol, pwd, threads, fmt, progress=cb)
        if code == OK:
            self.log(f"压缩完成：{out}")
            self._push_progress("zip", 100, "完成")
        else:
            self.log(f"压缩失败（code={code}）：{msg[-400:]}")
            self._push_progress("zip", 0, "失败")

        def done():
            self.busy(False)
            if code == OK:
                messagebox.showinfo("完成", f"已生成：\n{out}")
            else:
                messagebox.showwarning("压缩失败", f"错误码 {code}")
        self.msg_q.put(done)

    # ------------------------------------------------ 密码本
    def refresh_pwd_tree(self):
        for i in self.pwd_tree.get_children():
            self.pwd_tree.delete(i)
        for idx, it in enumerate(self.book.items):
            p = it.get("password", "")
            mask = (p[:2] + "*" * max(1, len(p) - 2)) if len(p) > 2 else "*" * len(p)
            self.pwd_tree.insert("", "end", iid=str(idx),
                                 values=(mask, it.get("note", ""), it.get("hits", 0), it.get("last", "")))

    def add_pwd(self):
        p = self.new_pwd.get().strip()
        if not p:
            return
        self.book.add(p, self.new_note.get().strip())
        self.new_pwd.set("")
        self.new_note.set("")
        self.refresh_pwd_tree()
        self.log(f"密码本已添加一条（共 {len(self.book.items)} 条）")

    def del_pwd(self):
        sel = self.pwd_tree.selection()
        if not sel:
            messagebox.showinfo("提示", "先选中一条")
            return
        self.book.remove(int(sel[0]))
        self.refresh_pwd_tree()

    def _show_pwd(self, event):
        iid = self.pwd_tree.identify_row(event.y)
        if not iid:
            return
        it = self.book.items[int(iid)]
        messagebox.showinfo("密码明文", it.get("password", ""))

    def import_pwd(self):
        p = filedialog.askopenfilename(title="选择密码 txt", filetypes=[("文本", "*.txt"), ("全部", "*.*")])
        if not p:
            return
        n = self.book.import_txt(p)
        self.refresh_pwd_tree()
        self.log(f"导入 {n} 条密码")


    # ------------------------------------------------ 主题 / 弹窗
    def _settings_path(self):
        return os.path.join(self.base_dir, "settings.json")

    def _load_dark(self):
        try:
            import json
            with open(self._settings_path(), "r", encoding="utf-8") as f:
                return bool(json.load(f).get("dark", False))
        except Exception:
            return False

    def _save_dark(self):
        try:
            import json
            with open(self._settings_path(), "w", encoding="utf-8") as f:
                json.dump({"dark": bool(self.dark)}, f, ensure_ascii=False)
        except Exception:
            pass

    def _paint_bar(self, bar):
        try:
            bar._trough = self.P["trough"]
            bar._fill = self.P["accent"]
            bar._redraw()
        except Exception:
            pass

    def toggle_theme(self):
        self.dark = not self.dark
        self.P = _palette(self.dark)
        self._save_dark()
        self._rebuild_all()

    def _rebuild_all(self):
        keep_archive = self.archive
        keep_out = ""
        try:
            keep_out = self.out_var.get()
        except Exception:
            pass
        for w in self.root.winfo_children():
            w.destroy()
        for n in ("btn_zip", "btn_all", "btn_part", "btn_compress",
                  "log_text", "src_list", "pwd_tree", "theme_btn", "zip_bar",
                  "total_bar", "cur_bar"):
            if hasattr(self, n):
                try:
                    delattr(self, n)
                except Exception:
                    pass
        self._build_style()
        self._build_ui()
        self._bind_drop()
        if keep_out:
            try:
                self.out_var.set(keep_out)
            except Exception:
                pass
        if keep_archive and os.path.exists(keep_archive):
            self.root.after(60, lambda: self.open_archive(keep_archive))

    def _new_dialog(self, title, w, h):
        win = tk.Toplevel(self.root)
        win.title(title)
        win.geometry(f"{w}x{h}")
        win.minsize(int(w * 0.78), int(h * 0.7))
        win.configure(bg=self.P["bg"])
        try:
            win.transient(self.root)
        except Exception:
            pass
        fr = ttk.Frame(win, padding=14)
        fr.pack(fill="both", expand=True)
        self._sync_titlebar(win)
        win.after(300, lambda: self._sync_titlebar(win))
        return win, fr

    def open_compress(self):
        win = getattr(self, "_zip_win", None)
        if win is not None and win.winfo_exists():
            win.deiconify()
            win.lift()
            win.focus_force()
            return
        win, fr = self._new_dialog("压缩 · 小白解压", 860, 620)
        self._zip_win = win
        self._build_zip(fr)
        if self.src_list.size() == 0 and self.last_dropped:
            for p in self.last_dropped:
                self.src_list.insert("end", p)
                self.sources.append(p)
            self._refresh_src()

    def open_pwd_book(self):
        win = getattr(self, "_pwd_win", None)
        if win is not None and win.winfo_exists():
            win.deiconify()
            win.lift()
            win.focus_force()
            return
        win, fr = self._new_dialog("密码本 · 小白解压", 780, 540)
        self._pwd_win = win
        self._build_pwd(fr)

    def show_about(self):
        win = getattr(self, "_about_win", None)
        if win is not None and win.winfo_exists():
            win.lift()
            win.focus_force()
            return
        win, fr = self._new_dialog("关于 · 小白解压", 560, 540)
        self._about_win = win
        plat = "Linux 版" if sys.platform.startswith("linux") else "电脑版"
        core_name = "内置 7-Zip（7zz）" if sys.platform.startswith("linux") else "内置 7-Zip（7z.exe / 7z.dll）"
        ttk.Label(fr, text="小白解压", font=(UI_FONT, 20, "bold")).pack(anchor="w")
        ttk.Label(fr, text=f"{plat} · 解压 / 压缩 / 密码本", foreground=self.P["sub"]).pack(anchor="w", pady=(2, 14))

        info = [
            ("版本", "v1.8.2（单页 + 暗色模式）"),
            ("制作者", "神殇"),
            ("反馈与建议", "QQ 群 908745038"),
            ("开源地址", "github.com/ShenShangShenShang/xiaobai-unzip"),
            ("开源协议", "禁止商用（PolyForm Noncommercial 1.0.0）"),
            ("内核", core_name),
        ]
        grid = ttk.Frame(fr)
        grid.pack(fill="x")
        for i, (k, v) in enumerate(info):
            ttk.Label(grid, text=k + "：", width=10, foreground=self.P["sub"]).grid(row=i, column=0, sticky="w", pady=3)
            ttk.Label(grid, text=v).grid(row=i, column=1, sticky="w", pady=3)

        ttk.Label(fr, text="为什么做", font=(UI_FONT, 11, "bold")).pack(anchor="w", pady=(16, 4))
        txt = ("Bandizip 免费版密码本只能存一个密码，多密码要付费。\n"
               "我觉得为这一个功能付费没必要，于是自己手搓了一个。\n"
               "人总是会在某个瞬间，明白自己生来是为什么而存在。\n"
               "于是我想到了那些不会解压缩的小白——他们不会解压，也不会压缩。\n"
               "所以把它做成傻瓜式工具：多层嵌套、后缀自动纠正、单击解压，能少点一步就少点一步。\n"
               "用法：把压缩包拖进窗口，点「全解」；只想解一部分就双击勾选再点「解压选中」；要打包就点「压缩」。")
        ttk.Label(fr, text=txt, justify="left", wraplength=480).pack(anchor="w")

        btns = ttk.Frame(fr)
        btns.pack(fill="x", side="bottom", pady=(16, 0))
        ttk.Button(btns, text="打开 GitHub 页面", command=self._open_repo).pack(side="left")
        ttk.Button(btns, text="复制 QQ 群号", command=lambda: self._copy_text("908745038")).pack(side="left", padx=8)
        ttk.Button(btns, text="关闭", command=win.destroy).pack(side="right")

    def _open_repo(self):
        try:
            import webbrowser
            webbrowser.open("https://github.com/ShenShangShenShang/xiaobai-unzip")
        except Exception:
            pass

    def _copy_text(self, s):
        try:
            self.root.clipboard_clear()
            self.root.clipboard_append(s)
            self.log("已复制：" + s)
        except Exception:
            pass


def main():
    root = None
    if HAS_DND:
        try:
            root = TkinterDnD.Tk()
        except Exception:
            root = None
    if root is None:
        root = tk.Tk()
    App(root)
    root.mainloop()


if __name__ == "__main__":
    main()


