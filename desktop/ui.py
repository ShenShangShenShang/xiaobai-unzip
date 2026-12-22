"""
ui.py — 小白解压
界面：解压（浏览/选择性解压/密码轮询） / 压缩（三档/分卷/线程可选 1~N-1） / 密码本
"""
import os
import math
import shutil
import sys
import threading
import queue
import time
import hashlib
import tempfile
import subprocess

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
    from tkinterdnd2 import TkinterDnD, DND_FILES, COPY, REFUSE_DROP
    HAS_DND = True
except Exception:
    TkinterDnD = None
    DND_FILES = None
    COPY = "copy"
    REFUSE_DROP = "refuse_drop"
    HAS_DND = False

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

# 托盘图标：点叉不退出，缩到右下角，右键菜单里才真正退出
try:
    import pystray
    from PIL import Image as PILImage
    HAS_TRAY = True
except Exception:
    pystray = None
    PILImage = None
    HAS_TRAY = False
from core import (SevenZip, PasswordBook, LEVELS, OK, ERR_PASSWORD, ERR_CANCELLED, Entry,
                  find_archives_in, out_dir_for, delete_with_volumes,
                  scan_password_hints, first_volume, split_volume, simple_passwords,
                  cleanup_temps, cleanup_stale_temps, temp_mark, cleanup_temps_since, PAUSE,
                  TaskCancelled, remove_compress_outputs,
                  dedupe_volume_inputs, collect_archives_in_dir,
                  carve_embedded_zip, is_embedded_archive)
from treeutil import build_tree_rows, collect_extract_items, default_out_dir, suggest_out_file, human_size

# 进阶版才带壁纸包解析（Wallpaper Engine 的 scene.pkg）；精简版不导入
wepkg = None
if os.environ.get("XBYJ_EDITION", "full") != "lite":
    try:
        import wepkg
    except Exception:
        wepkg = None


APP_TITLE = "小白解压"
BG = "#ffffff"
# 白字压在这个橙色上是 4.87:1，过无障碍 AA（原来的 #C97B12 只有 3.32:1）
ACCENT = "#C97B12"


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
        self.bind("<Configure>", self._on_resize)
        self._redraw()

    def _on_resize(self, e):
        """跟着窗口拉宽，别永远卡在 520 像素。"""
        if int(e.width) == self._bw or e.width < 20:
            return
        self._bw = int(e.width)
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
    # 一个颜色只代表一件事：accent 就是「主操作 / 当前选中」，不再蓝橙混用。
    # fill 专用于「实心块 + 白字」的场合，明暗两套都用深橙，保证白字 4.87:1。
    if dark:
        return {"bg": "#1c1c20", "fg": "#e9e9ea", "sub": "#9aa0a6", "card": "#2a2b30",
                "border": "#3b3c42", "log": "#232327", "log_fg": "#c9c9cc",
                "trough": "#3b3c42", "accent": "#4da3ff", "accent_hover": "#6FB6FF", "accent_soft": "#233A52"}
    return {"bg": "#ffffff", "fg": "#1b1b1b", "sub": "#7a7a7a", "card": "#f5f6f7",
            "border": "#dcdcdc", "log": "#fbfbfb", "log_fg": "#4a4a4a",
            "trough": "#e3e3e3", "accent": "#0f6cbd", "accent_hover": "#0B5A9E", "accent_soft": "#E7F0FA"}


try:
    from PIL import Image as _PILImage, ImageDraw as _PILDraw, ImageTk as _PILTk
    _HAS_PIL = True
except Exception:
    _HAS_PIL = False


class DepthBar(tk.Canvas):
    """嵌套层数指示：一格代表一层。已解完的层填满，当前层同样亮，没发现的层留空。
    层数只有几次变化，所以每次变化重画一张 PIL 图，开销可以忽略。"""

    def __init__(self, master, width=380, height=14, bg=BG,
                 trough="#e3e3e3", fill="#0f6cbd"):
        super().__init__(master, width=width, height=height,
                         highlightthickness=0, bd=0, bg=bg)
        self._dw, self._dh = width, height
        self._trough, self._fill = trough, fill
        self._cur, self._total = 0, 1
        self._img = None
        self.bind("<Configure>", self._on_cfg)
        self._redraw()

    def _on_cfg(self, e):
        if e.width > 20 and int(e.width) != self._dw:
            self._dw = int(e.width)
            self._redraw()

    def set_depth(self, cur, total):
        cur, total = max(0, int(cur)), max(1, int(total))
        if (cur, total) == (self._cur, self._total):
            return
        self._cur, self._total = cur, total
        self._redraw()

    def _redraw(self):
        self.delete("all")
        w, h, n = max(self._dw, 20), self._dh, max(1, min(self._total, 12))
        gap = 4
        seg = (w - (n - 1) * gap) / n
        if seg < 4:
            gap, seg = 2, max(2.0, (w - (n - 1) * 2) / n)
        try:
            bgc = self.cget("bg")
        except Exception:
            bgc = BG
        if _HAS_PIL:
            ss = 4
            im = _PILImage.new("RGB", (w * ss, h * ss), bgc)
            d = _PILDraw.Draw(im)
            r = max(1, min(int(seg * ss / 2), int(h * ss / 2)))
            for i in range(n):
                x0 = int(i * (seg + gap) * ss)
                x1 = int((i * (seg + gap) + seg) * ss)
                color = self._fill if i < self._cur else self._trough
                d.rounded_rectangle([x0, 0, max(x0 + 2, x1 - 1), h * ss - 1],
                                    radius=r, fill=color)
            im = im.resize((w, h), _PILImage.LANCZOS)
            self._img = _PILTk.PhotoImage(im)
            self.create_image(0, 0, anchor="nw", image=self._img)
        else:
            for i in range(n):
                x0 = i * (seg + gap)
                color = self._fill if i < self._cur else self._trough
                self.create_rectangle(x0, 0, x0 + seg, h, fill=color, outline="")


class RoundButton(tk.Canvas):
    """Tk 没有圆角按钮。这里照 CustomTkinter（TomSchimansky/CustomTkinter）的做法：
    先用 PIL 在 4 倍尺寸上画圆角矩形，再 LANCZOS 缩回原尺寸，得到抗锯齿的圆角。
    用 Canvas 多边形硬拼出来的拐角是斜线，一眼就能看出是「切」出来的。"""

    _cache = {}

    def __init__(self, parent, text, command, *, bg, fg, fill=None, border=None,
                 hover=None, font=None, radius=8, width=90, height=38):
        super().__init__(parent, highlightthickness=0, bd=0, bg=bg,
                         width=width, height=height, cursor="hand2")
        self._text = text
        self._command = command
        self._bg = bg
        self._fg = fg
        self._fill = fill
        self._border = border
        self._hover = hover
        self._font = font
        self._radius = radius
        self._inside = False
        self._pressed = False
        self._enabled = True
        self.bind("<Configure>", lambda e: self._draw())
        self.bind("<Enter>", lambda e: self._hover_on(True))
        self.bind("<Leave>", lambda e: self._hover_on(False))
        self.bind("<Button-1>", self._on_press)
        self.bind("<ButtonRelease-1>", self._on_release)
        self._draw()

    # Canvas 没有 state / text 选项，拦下来自己处理，好让 busy() 和切主题照常生效
    def configure(self, cnf=None, **kw):
        redraw = False
        if "state" in kw:
            self._enabled = kw.pop("state") != "disabled"
            redraw = True
        if "text" in kw:
            self._text = kw.pop("text")
            redraw = True
        if redraw:
            self._draw()
        return super().configure(cnf, **kw)

    config = configure

    def restyle(self, **kw):
        for k, v in kw.items():
            setattr(self, "_" + k, v)
        self._draw()

    def _hover_on(self, on):
        if not self._enabled:
            return
        self._inside = on
        self._draw()

    def _on_press(self, _e):
        if not self._enabled:
            return
        self._inside = True
        self._pressed = True          # 按下内缩，手指有反馈
        self._draw()

    def _on_release(self, e):
        self._pressed = False
        if not self._enabled:
            self._draw()
            return
        inside = 0 <= e.x <= self.winfo_width() and 0 <= e.y <= self.winfo_height()
        self._inside = inside
        self._draw()
        if inside and callable(self._command):
            self._command()

    def _size(self):
        w, h = self.winfo_width(), self.winfo_height()
        if w <= 1:
            w = int(self.cget("width"))
        if h <= 1:
            h = int(self.cget("height"))
        return w, h

    def _rounded(self, x1, y1, x2, y2, r, **kw):
        pts = [x1 + r, y1, x2 - r, y1, x2, y1, x2, y1 + r,
               x2, y2 - r, x2, y2, x2 - r, y2, x1 + r, y2,
               x1, y2, x1, y2 - r, x1, y1 + r, x1, y1]
        return self.create_polygon(pts, smooth=True, **kw)

    def _make_image(self, w, h, color, outline, inset=0):
        """生成抗锯齿圆角贴图，按尺寸+配色缓存，避免每次重绘都算一遍。"""
        if not _HAS_PIL:
            return None
        key = (w, h, color, outline, self._radius, self._bg, inset)
        hit = self._cache.get(key)
        if hit is not None:
            return hit
        ss = 4                                   # 4 倍超采样
        im = _PILImage.new("RGB", (w * ss, h * ss), self._bg)
        d = _PILDraw.Draw(im)
        d.rounded_rectangle([inset * ss, inset * ss, w * ss - 1 - inset * ss,
                             h * ss - 1 - inset * ss],
                            radius=max(1, int((self._radius - inset) * ss)),
                            fill=color, outline=outline, width=ss)
        im = im.resize((w, h), _PILImage.LANCZOS)
        photo = _PILTk.PhotoImage(im)
        if len(self._cache) > 160:
            self._cache.clear()
        self._cache[key] = photo
        return photo

    def _draw(self):
        self.delete("all")
        w, h = self._size()
        w, h = max(int(w), 8), max(int(h), 8)
        if self._enabled:
            color = self._fill or self._bg
            text = self._fg
            if self._inside and self._hover:
                color = self._hover
            outline = self._border or color
        else:
            color = self._fill or self._bg
            text = "#8b8b8b"
            outline = self._border or color
        inset = 2 if (self._pressed and self._enabled) else 0
        img = self._make_image(w, h, color, outline, inset)
        if img is not None:
            self._imgref = img
            self.create_image(w / 2, h / 2, image=img)
        else:
            self._rounded(1, 1, w - 1, h - 1, self._radius,
                          fill=color, outline=outline, width=1)
        self.create_text(w / 2, h / 2 + 1, text=self._text, fill=text, font=self._font)


class App:
    def __init__(self, root):
        self.root = root
        self.sz = SevenZip()
        if getattr(sys, "frozen", False):
            self.base_dir = os.path.dirname(os.path.abspath(sys.executable))
        else:
            self.base_dir = os.path.dirname(os.path.abspath(__file__))
        # 密码本内置默认条目；用户修改保存在 %APPDATA%\XiaobaiUnzip，
        # 不依赖 exe 同目录的 passwords.json。旧版同目录文件只在首次升级时迁移。
        self.book = PasswordBook()
        self.book.import_legacy(os.path.join(self.base_dir, "passwords.json"))
        self.dark = self._load_dark()
        self.close_to_tray = bool(self._setting("close_to_tray", True))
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

        # 当前任务取消清理用：开始时记下输出目录原有内容
        self._task_dirs = []
        self._task_files = []
        self._task_archives = []
        self._cancel_requested = False

        self.msg_q = queue.Queue()
        # 托盘 / 常驻后台
        self._tray = None
        self._busy = False
        self._tray_title = "小白解压"
        self._quit_flag = False
        self._build_style()
        self._build_ui()
        self._bind_drop()
        self.root.protocol("WM_DELETE_WINDOW", self.on_close)
        self._poll()

        # 支持把文件拖到 exe 图标上（可以一次拖多个）
        files = [a for a in sys.argv[1:] if os.path.exists(a)]
        if files:
            self.root.after(300, lambda: self._handle_dropped_paths(files))

        if not self.sz.available():
            self.log("未找到 7z 引擎，请把 7z.exe 放到程序目录的 bin 文件夹下。")

    # ------------------------------------------------ 候选密码
    def _candidate_passwords(self, include_simple=False):
        """解压候选：常规密码本（按命中排序）；只有勾选「穷举简单密码」时才接简单密码池。
        默认不轮询简单密码池，避免批量解压大量压缩包时被上千条候选拖慢。
        简单密码池不写入密码本、不在密码本界面显示；只有真正命中后
        才会通过 _remember_password 记进常规密码本。"""
        cands = list(self.book.ordered())
        if not include_simple:
            return cands
        seen = set(cands)
        for p in simple_passwords():
            if p not in seen:
                seen.add(p)
                cands.append(p)
        return cands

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
        st.configure("Treeview", rowheight=28, font=(UI_FONT, 9), indent=26)
        st.configure("Treeview.Heading", font=(UI_FONT, 9, "bold"))
        st.configure("TCombobox", padding=4)
        st.configure("TEntry", padding=(6, 4))
        st.configure("Muted.TLabel", foreground=self.P["sub"])
        st.configure("Big.TButton", padding=(20, 14), font=(UI_FONT, 13, "bold"))
        st.configure("BigAccent.TButton", padding=(20, 14), font=(UI_FONT, 13, "bold"))
        try:
            st.map("BigAccent.TButton",
                   background=[("!disabled", "#0f6cbd" if not self.dark else "#2f7fd1")],
                   foreground=[("!disabled", "#ffffff")])
            st.configure("BigAccent.TButton", background="#0f6cbd" if not self.dark else "#2f7fd1",
                         foreground="#ffffff")
        except Exception:
            pass

    # ------------------------------------------------ 界面
    def _text_w(self, text, font_size=9):
        """按字数估个够用的宽度，省得中文被裁。"""
        n = 0.0
        for ch in str(text):
            n += 1.0 if ord(ch) > 127 else 0.55
        return max(56, int(n * font_size * 1.4) + 28)

    def _rb(self, parent, text, command, kind="secondary", *,
            height=32, font_size=9, bg=None, width=None, radius=8, bold=False):
        """统一规格的圆角按钮。primary = 蓝色主操作，secondary = 灰底次操作。"""
        bg = bg or self.P["bg"]
        w = width or self._text_w(text, font_size)
        font = (UI_FONT, font_size, "bold") if bold else (UI_FONT, font_size)
        if kind == "primary":
            kw = dict(fill=self.P["accent"], fg="#ffffff", hover=self.P["accent_hover"])
        elif kind == "ghost":
            kw = dict(fill=bg, fg=self.P["sub"], border=bg, hover=self.P["card"])
        else:
            kw = dict(fill=self.P["card"], fg=self.P["fg"],
                      border=self.P["border"], hover=self.P["border"])
        return RoundButton(parent, text, command, bg=bg, font=font,
                           radius=radius, width=w, height=height, **kw)

    def _row(self, parent, label, width=6, pady=(0, 5)):
        """左列一行：「标签 + 右侧控件」，两页共用，省得一处处抄。"""
        fr = ttk.Frame(parent)
        fr.pack(fill="x", pady=pady)
        if label:
            ttk.Label(fr, text=label, width=width, anchor="w",
                      foreground=self.P["sub"]).pack(side="left")
        return fr

    def _bar_row(self, parent, label, cls, height, width=26, pady=(6, 0)):
        """进度行：标签 + 进度条 + 右侧数值。cls 是 Bar 或 DepthBar。"""
        fr = ttk.Frame(parent)
        fr.pack(fill="x", pady=pady)
        ttk.Label(fr, text=label, width=10, anchor="w").pack(side="left")
        kw = {} if cls is Bar else {"trough": self.P["trough"], "fill": self.P["accent"]}
        bar = cls(fr, 380, height, bg=self.P["bg"], **kw)
        bar.pack(side="left", fill="x", expand=True, padx=(0, 10))
        if cls is Bar:
            self._paint_bar(bar)
        lbl = ttk.Label(fr, text="", foreground=self.P["sub"], width=width)
        lbl.pack(side="left")
        return bar, lbl

    def _build_ui(self):
        self.root.title(APP_TITLE)
        self.root.geometry("1120x880")
        self.root.minsize(980, 760)
        self.root.configure(bg=self.P["bg"])

        # 顶部条
        top = ttk.Frame(self.root, padding=(18, 16, 18, 8))
        top.pack(fill="x")
        ttk.Label(top, text="小白解压", font=(UI_FONT, 20, "bold")).pack(side="left")
        ttk.Label(top, text="解压缩工具（有解不开、但你确定是压缩包的文件，欢迎在「关于」里联系我）",
                  font=(UI_FONT, 9),
                  foreground=self.P["sub"]).pack(side="left", pady=(11, 0), padx=(16, 0))
        # 右上四个按钮放进一个容器，间距统一，不再各写各的 padx
        tb = ttk.Frame(top)
        tb.pack(side="right")
        self.theme_btn = self._rb(tb, ("浅色模式" if self.dark else "暗色模式"),
                                  self.toggle_theme, height=30)
        self.theme_btn.pack(side="left")
        for txt, cmd in (("密码本", self.open_pwd_book), ("设置", self.open_settings),
                         ("关于", self.show_about)):
            self._rb(tb, txt, cmd, height=30).pack(side="left", padx=(6, 0))

        self.main = ttk.Frame(self.root, padding=(18, 4, 18, 0))
        self.main.pack(fill="both", expand=True)

        # 页签：解压 / 压缩。点一下就在主窗口里翻页，不再另开窗口
        self.switch_bar = ttk.Frame(self.main)
        self.switch_bar.pack(fill="x", pady=(2, 10))
        self.page_btns = {}
        for key, label in (("unzip", "解压"), ("zip", "压缩")):
            b = RoundButton(self.switch_bar, label,
                            lambda k=key: self.switch_page(k),
                            bg=self.P["bg"], fg=self.P["fg"],
                            border=self.P["border"], hover=self.P["border"],
                            font=(UI_FONT, 10, "bold"),
                            radius=8, width=84, height=36)
            b.pack(side="left", padx=(0, 6))
            self.page_btns[key] = b

        self.page_unzip = ttk.Frame(self.main, padding=8)
        self.page_zip = ttk.Frame(self.main, padding=8)
        self.tab_unzip = self.page_unzip          # 兼容旧引用
        self._zip_built = False
        self._page = None
        self._build_unzip(self.page_unzip)

        # 页面切换要在按钮建好之后
        self.switch_page("unzip")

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

    def switch_page(self, name):
        """在主窗口里翻页：解压 / 压缩。第一次进压缩页时才建它的控件。"""
        if name not in ("unzip", "zip"):
            return
        if name == "zip" and not getattr(self, "_zip_built", False):
            self._build_zip(self.page_zip)
            self._zip_built = True
        for w in (self.page_unzip, self.page_zip):
            try:
                w.pack_forget()
            except Exception:
                pass
        (self.page_unzip if name == "unzip" else self.page_zip).pack(
            fill="both", expand=True)
        self._page = name
        for k, b in self.page_btns.items():
            if k == name:
                # 选中的页签只用浅色底 + 蓝字，把满强度蓝色留给主操作按钮
                b.restyle(fill=self.P["accent_soft"], fg=self.P["accent"],
                          border=None, hover=self.P["accent_soft"])
            else:
                b.restyle(fill=None, fg=self.P["sub"],
                          border=self.P["border"], hover=self.P["card"])

    # ---------- 解压页
    def _build_unzip(self, parent=None):
        f = parent or self.tab_unzip

        # 主体：左列操作（选择压缩包顶在最上），右列包内内容。两者顶边齐平
        body = ttk.Frame(f)
        body.pack(fill="both", expand=True)
        body.columnconfigure(0, minsize=296, weight=0)
        body.columnconfigure(1, weight=1)
        body.rowconfigure(0, weight=1)

        side = ttk.Frame(body)
        side.grid(row=0, column=0, sticky="nsew", padx=(0, 14))

        # 左列第一个大按钮，跟右边文件栏同高起步
        self.btn_pick = self._rb(side, "选择压缩包", self.pick_archive, "primary",
                                 height=44, width=296, font_size=13, bold=True)
        self.btn_pick.pack(fill="x")
        self.btn_pick_dir = self._rb(side, "导入文件夹批量解压", self.pick_archive_dir,
                                     height=36, width=296)
        self.btn_pick_dir.pack(fill="x", pady=(8, 0))
        self.arc_lbl = ttk.Label(side, text="未选择", foreground=self.P["sub"],
                                 wraplength=290, justify="left")
        self.arc_lbl.pack(fill="x", pady=(7, 0))

        ttk.Separator(side, orient="horizontal").pack(fill="x", pady=10)

        ttk.Label(side, text="默认解压目录", foreground=self.P["sub"]).pack(anchor="w", pady=(0, 5))
        rowd = ttk.Frame(side)
        rowd.pack(fill="x", pady=(0, 8))
        self.def_unzip_var = tk.StringVar(value=self._default_unzip_base())
        self.def_unzip_entry = ttk.Entry(rowd, textvariable=self.def_unzip_var)
        self.def_unzip_entry.pack(side="left", fill="x", expand=True)
        self.def_unzip_entry.bind("<Return>", lambda e: self._save_page_default("unzip_out_dir", self.def_unzip_var))
        self.def_unzip_entry.bind("<FocusOut>", lambda e: self._save_page_default("unzip_out_dir", self.def_unzip_var))
        self._rb(rowd, "选择", lambda: self._pick_page_default("unzip_out_dir", self.def_unzip_var),
                 height=30, width=52).pack(side="left", padx=(6, 0))
        self._rb(rowd, "清除", lambda: self._clear_page_default("unzip_out_dir", self.def_unzip_var),
                 height=30, width=52).pack(side="left", padx=(4, 0))

        ttk.Label(side, text="本次解压到", foreground=self.P["sub"]).pack(anchor="w", pady=(0, 5))
        row = ttk.Frame(side)
        row.pack(fill="x")
        self.out_var = tk.StringVar(value="")
        ttk.Entry(row, textvariable=self.out_var).pack(side="left", fill="x", expand=True)
        self._rb(row, "浏览", self.pick_outdir, height=30, width=62).pack(side="left", padx=(6, 0))

        ttk.Separator(side, orient="horizontal").pack(fill="x", pady=10)

        self.verify_unzip_var = tk.BooleanVar(value=False)
        self.del_after_unzip_var = tk.BooleanVar(value=False)
        self.chk_verify_unzip = ttk.Checkbutton(
            side, text="解压后校验", variable=self.verify_unzip_var)
        self.chk_verify_unzip.pack(anchor="w")
        self.chk_del_unzip = ttk.Checkbutton(
            side, text="校验通过后删除原压缩包",
            variable=self.del_after_unzip_var,
            command=self._on_del_unzip_toggle)
        self.chk_del_unzip.pack(anchor="w", pady=(6, 0))
        self.brute_simple_var = tk.BooleanVar(value=False)
        self.chk_brute_simple = ttk.Checkbutton(
            side, text="穷举简单密码", variable=self.brute_simple_var)
        self.chk_brute_simple.pack(anchor="w", pady=(6, 0))
        ttk.Label(side, text="默认关闭；勾选后额外尝试 000–999、连号、重号等简单密码，大量压缩包会变慢",
                  foreground=self.P["sub"], wraplength=290, justify="left").pack(anchor="w", pady=(2, 0))

        ttk.Label(side, text="双击勾选 · 可拖到桌面或文件夹",
                  foreground=self.P["sub"]).pack(anchor="w", pady=(12, 0))

        # 两枚按钮沉到左列底部
        acts = ttk.Frame(side)
        acts.pack(side="bottom", fill="x")
        self.btn_all = self._rb(acts, "全部解压",
                                lambda: self.do_extract(all_items=True),
                                "primary", height=48, width=296,
                                font_size=13, bold=True)
        self.btn_all.pack(fill="x")
        self.btn_part = self._rb(acts, "解压选中", self.do_extract,
                                 height=40, width=296, font_size=12, bold=True)
        self.btn_part.pack(fill="x", pady=(9, 0))
        ctl = ttk.Frame(acts)
        ctl.pack(fill="x", pady=(9, 0))
        self.btn_pause_unzip = self._rb(ctl, "暂停", self.toggle_pause,
                                        height=34, width=140, font_size=11)
        self.btn_pause_unzip.pack(side="left")
        self.btn_pause_unzip.configure(state="disabled")
        self.btn_cancel_unzip = self._rb(ctl, "取消", self.cancel_task,
                                         height=34, width=140, font_size=11)
        self.btn_cancel_unzip.pack(side="right")
        self.btn_cancel_unzip.configure(state="disabled")

        # 右列：列表顶边与左列按钮齐平，状态行压到列表下方
        right = ttk.Frame(body)
        right.grid(row=0, column=1, sticky="nsew")
        self.status_lbl = ttk.Label(right, text="", foreground=self.P["sub"],
                                    font=(UI_FONT, 10, "bold"))
        self.status_lbl.pack(side="bottom", fill="x", pady=(6, 0))

        mid = ttk.Frame(right)
        mid.pack(fill="both", expand=True)

        cols = ("size",)
        self.tree = ttk.Treeview(mid, columns=cols, show="tree headings", selectmode="browse")
        self.tree.heading("#0", text="包内内容", anchor="w")
        self.tree.heading("size", text="大小", anchor="e")
        self.tree.column("#0", width=560, anchor="w")
        self.tree.column("size", width=110, anchor="e")
        self.tree.pack(side="left", fill="both", expand=True)
        # 空列表时的引导文案，有内容自动隐藏
        self.empty_lbl = ttk.Label(mid, text="把压缩包拖进来，或点「选择压缩包」",
                                   foreground=self.P["sub"], font=(UI_FONT, 11))
        self._sync_empty_hint(True)

        sb = ttk.Scrollbar(mid, orient="vertical", command=self.tree.yview)
        sb.pack(side="left", fill="y")
        self.tree.configure(yscrollcommand=sb.set)
        self.tree.bind("<Double-1>", self._toggle_check)
        # 把条目直接拖到桌面/资源管理器 = 只解压这一个
        self._internal_drag = set()
        self._drag_busy = False
        if HAS_DND:
            try:
                self.tree.drag_source_register(1, DND_FILES)
                self.tree.dnd_bind("<<DragInitCmd>>", self._on_drag_out)
            except Exception as e:
                self.log(f"拖出功能不可用：{e}")

        # 底部通栏进度：当前压缩包 → 嵌套层数 → 总进度
        pz = ttk.Frame(f)
        pz.pack(fill="x", pady=(10, 0))
        ttk.Separator(pz, orient="horizontal").pack(fill="x", pady=(0, 8))
        self.cur_bar, self.cur_lbl = self._bar_row(pz, "当前压缩包", Bar, 16, pady=(0, 0))
        self.depth_bar, self.depth_lbl = self._bar_row(pz, "嵌套层数", DepthBar, 14)
        self.depth_lbl.configure(text="—")
        self.total_bar, self.total_lbl = self._bar_row(pz, "总进度", Bar, 16)

    # ---------- 压缩页
    def _build_zip(self, parent=None):
        f = parent if parent is not None else ttk.Frame(self.root)

        # 与解压页同构：左列操作与参数，右列待压缩列表，两者顶边齐平
        body = ttk.Frame(f)
        body.pack(fill="both", expand=True)
        body.columnconfigure(0, minsize=296, weight=0)
        body.columnconfigure(1, weight=1)
        body.rowconfigure(0, weight=1)

        side = ttk.Frame(body)
        side.grid(row=0, column=0, sticky="nsew", padx=(0, 14))

        self.btn_add = self._rb(side, "添加文件", lambda: self.add_src(False),
                                "primary", height=44, width=296, font_size=13, bold=True)
        self.btn_add.pack(fill="x")
        self.src_hint = ttk.Label(side, text="未添加文件", foreground=self.P["sub"],
                                  wraplength=290, justify="left")
        self.src_hint.pack(fill="x", pady=(7, 0))

        ttk.Separator(side, orient="horizontal").pack(fill="x", pady=9)

        self.fmt_var = tk.StringVar(value="7z")
        self.level_var = tk.StringVar(value="快速压缩")
        for text, val, vals in (("格式", self.fmt_var, ["7z", "zip"]),
                                ("档位", self.level_var, list(LEVELS.keys()))):
            ttk.Combobox(self._row(side, text), textvariable=val, values=vals,
                         state="readonly").pack(side="left", fill="x", expand=True)
        self.fmt_var.trace_add("write", lambda *_: self._on_fmt_change())

        # 分卷：先选「按大小」还是「按数量」，下面那行跟着换
        self.vol_mode_var = tk.StringVar(value="不分卷")
        self.vol_var = tk.StringVar(value="100")
        self.vol_unit_var = tk.StringVar(value="MB")
        self.vol_n_var = tk.StringVar(value="4")
        self.vol_row = self._row(side, "分卷")
        self.vol_mode = ttk.Combobox(self.vol_row, textvariable=self.vol_mode_var,
                                     values=["不分卷", "按大小", "按数量"],
                                     width=8, state="readonly")
        self.vol_mode.pack(side="left", fill="x", expand=True)
        self.vol_mode.bind("<<ComboboxSelected>>", lambda e: self._on_vol_mode())

        # 按大小：自己填数字 + 选单位（KB / MB / GB）
        self.vol_size_row = self._row(side, "大小", pady=(0, 0))
        self.vol_size_row.pack_forget()
        self.vol_combo = ttk.Combobox(
            self.vol_size_row, textvariable=self.vol_var, width=7, justify="center",
            values=["10", "50", "100", "500", "1", "4", "10"])
        self.vol_combo.pack(side="left")
        ttk.Combobox(self.vol_size_row, textvariable=self.vol_unit_var, width=4,
                     justify="center", state="readonly",
                     values=["KB", "MB", "GB"]).pack(side="left", padx=(6, 0))

        # 按数量：填几份，按原始总大小均分
        self.vol_cnt_row = self._row(side, "", pady=(0, 0))
        self.vol_cnt_row.pack_forget()
        ttk.Spinbox(self.vol_cnt_row, from_=2, to=99, width=5, justify="center",
                    textvariable=self.vol_n_var).pack(side="left")
        ttk.Label(self.vol_cnt_row, text="份（按原始总大小均分）",
                  foreground=self.P["sub"]).pack(side="left", padx=(8, 0))

        ttk.Separator(side, orient="horizontal").pack(fill="x", pady=9)

        self.zip_pwd = tk.StringVar(value="")
        rp = self._row(side, "密码")
        ttk.Entry(rp, textvariable=self.zip_pwd, show="*").pack(side="left", fill="x", expand=True)
        # 密码本里的密码放在密码框右边的下拉里，选一条就填进左边
        self.pwd_pick = ttk.Combobox(rp, width=11, state="readonly", values=[])
        self.pwd_pick.pack(side="left", padx=(6, 0))
        self.pwd_pick.bind("<<ComboboxSelected>>", self._on_pick_pwd)
        self.pwd_pick.configure(postcommand=self._refresh_pwd_pick)
        self._refresh_pwd_pick()

        rd = self._row(side, "默认压缩目录", width=10)
        self.zip_default_var = tk.StringVar(value=self._output_dir_setting("compress_out_dir"))
        self.zip_default_entry = ttk.Entry(rd, textvariable=self.zip_default_var)
        self.zip_default_entry.pack(side="left", fill="x", expand=True)
        self.zip_default_entry.bind(
            "<Return>", lambda e: self._save_page_default("compress_out_dir", self.zip_default_var))
        self.zip_default_entry.bind(
            "<FocusOut>", lambda e: self._save_page_default("compress_out_dir", self.zip_default_var))
        self._rb(rd, "选择", lambda: self._pick_page_default("compress_out_dir", self.zip_default_var),
                 height=26, width=48).pack(side="left", padx=(6, 0))
        self._rb(rd, "清除", lambda: self._clear_page_default("compress_out_dir", self.zip_default_var),
                 height=26, width=48).pack(side="left", padx=(4, 0))

        self.out_file = tk.StringVar(value="")
        self._out_file_auto = True
        ro = self._row(side, "本次压缩到", width=10)
        self.out_file_entry = ttk.Entry(ro, textvariable=self.out_file)
        self.out_file_entry.pack(side="left", fill="x", expand=True)
        self.out_file_entry.bind("<KeyRelease>", self._on_out_file_edited)
        self._rb(ro, "另存为", self.pick_out_file, height=26, width=64).pack(side="left", padx=(6, 0))

        # 嵌套层数：自己填，1 = 普通压缩，大于 1 就把压好的包再套几层
        rl = self._row(side, "嵌套")
        self.layers_var = tk.StringVar(value="1")
        ttk.Spinbox(rl, from_=1, to=self.MAX_DEPTH, width=4, justify="center",
                    textvariable=self.layers_var).pack(side="left")
        ttk.Label(rl, text=f"层（最多 {self.MAX_DEPTH} 层）",
                  foreground=self.P["sub"]).pack(side="left", padx=(8, 0))

        ttk.Separator(side, orient="horizontal").pack(fill="x", pady=9)

        self.verify_zip_var = tk.BooleanVar(value=False)
        self.del_after_zip_var = tk.BooleanVar(value=False)
        self.mk_sum_var = tk.BooleanVar(value=False)
        self.chk_verify_zip = ttk.Checkbutton(side, text="压缩后校验",
                                             variable=self.verify_zip_var)
        self.chk_verify_zip.pack(anchor="w")
        self.chk_del_zip = ttk.Checkbutton(side, text="校验通过后删除源文件",
                                           variable=self.del_after_zip_var,
                                           command=self._on_del_zip_toggle)
        self.chk_del_zip.pack(anchor="w", pady=(5, 0))
        ttk.Checkbutton(side, text="生成校验文件（.sha256 + 拖我校验.bat）",
                        variable=self.mk_sum_var).pack(anchor="w", pady=(5, 0))

        # 「开始压缩」沉到左列底部
        acts = ttk.Frame(side)
        acts.pack(side="bottom", fill="x", pady=(10, 0))
        self.btn_zip = self._rb(acts, "开始压缩", self.do_compress, "primary",
                                height=48, width=296, font_size=13, bold=True)
        self.btn_zip.pack(fill="x")
        ctl = ttk.Frame(acts)
        ctl.pack(fill="x", pady=(9, 0))
        self.btn_pause_zip = self._rb(ctl, "暂停", self.toggle_pause,
                                      height=34, width=140, font_size=11)
        self.btn_pause_zip.pack(side="left")
        self.btn_pause_zip.configure(state="disabled")
        self.btn_cancel_zip = self._rb(ctl, "取消", self.cancel_task,
                                       height=34, width=140, font_size=11)
        self.btn_cancel_zip.pack(side="right")
        self.btn_cancel_zip.configure(state="disabled")

        # 右列：待压缩列表
        right = ttk.Frame(body)
        right.grid(row=0, column=1, sticky="nsew")
        box = ttk.Frame(right)
        box.pack(fill="both", expand=True)
        self.src_list = tk.Listbox(box, height=6, relief="flat", bg=self.P["card"],
                                   fg=self.P["fg"], selectmode="extended", font=(UI_FONT, 9),
                                   highlightthickness=1,
                                   highlightbackground=self.P["border"],
                                   highlightcolor=self.P["border"])
        self.src_list.pack(side="left", fill="both", expand=True)
        sb = ttk.Scrollbar(box, orient="vertical", command=self.src_list.yview)
        sb.pack(side="left", fill="y")
        self.src_list.configure(yscrollcommand=sb.set)

        bar_r = ttk.Frame(right)
        bar_r.pack(side="bottom", fill="x", pady=(6, 0))
        cpus = os.cpu_count() or 2
        self.max_threads = max(1, cpus - 1)
        self.threads = self.max_threads
        ttk.Label(bar_r, text="线程", foreground=self.P["sub"]).pack(side="left")
        self.thread_var = tk.StringVar(value=str(self.threads))
        self.thread_spin = ttk.Spinbox(
            bar_r, from_=1, to=self.max_threads, width=5, justify="center",
            textvariable=self.thread_var)
        self.thread_spin.pack(side="left", padx=(5, 4))
        ttk.Label(bar_r, text=f"最高 {self.max_threads}（N-1）",
                  foreground=self.P["sub"]).pack(side="left")
        self._rb(bar_r, "清空", self.clear_src, height=28, width=54).pack(side="right")
        self._rb(bar_r, "移除选中", self.rm_src, height=28, width=86).pack(
            side="right", padx=(0, 6))

        # 底部通栏：压缩进度
        pz = ttk.Frame(f)
        pz.pack(fill="x", pady=(10, 0))
        ttk.Separator(pz, orient="horizontal").pack(fill="x", pady=(0, 8))
        pf = ttk.Frame(pz)
        pf.pack(fill="x")
        ttk.Label(pf, text="压缩进度", width=10, anchor="w").pack(side="left")
        self.zip_bar = Bar(pf, 380, 16, bg=self.P["bg"])
        self.zip_bar.pack(side="left", fill="x", expand=True, padx=(0, 10))
        self._paint_bar(self.zip_bar)
        self.zip_lbl = ttk.Label(pf, text="", foreground=self.P["sub"], width=26)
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
        self._rb(bar, "添加", self.add_pwd, "primary", height=30).pack(side="left")

        cols = ("pwd", "note", "hits", "last")
        self.pwd_tree = ttk.Treeview(f, columns=cols, show="headings", selectmode="browse")
        for c, t, w in (("pwd", "密码", 240), ("note", "备注", 260), ("hits", "命中次数", 90), ("last", "最近一次", 150)):
            self.pwd_tree.heading(c, text=t)
            self.pwd_tree.column(c, width=w, anchor="w")
        self.pwd_tree.pack(fill="both", expand=True)
        self.pwd_tree.bind("<Double-1>", self._show_pwd)

        foot = ttk.Frame(f)
        foot.pack(fill="x", pady=(8, 0))
        self._rb(foot, "删除选中", self.del_pwd, height=30).pack(side="left")
        self._rb(foot, "导入 txt（每行一条）", self.import_pwd,
                 height=30).pack(side="left", padx=6)
        ttk.Label(foot, text="双击查看明文", foreground="#9a9a9a").pack(side="right")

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
                        self.msg_q.put(lambda pp=p: self._handle_dropped_paths([pp]))
            windnd.hook_dropfiles(self.root, func=on_drop)
            self.log("已启用拖拽（备用方案）")
        except Exception as e:
            self.log(f"拖拽不可用：{e}")

    def _handle_dropped_paths(self, files):
        files = [p for p in files if os.path.isfile(p) or os.path.isdir(p)]
        if not files:
            return
        # 在压缩页拖进来 = 往压缩列表里加东西，而不是当压缩包打开
        if getattr(self, "_page", "unzip") == "zip":
            added = 0
            for p in files:
                if p not in self.sources:
                    self.sources.append(p)
                    added += 1
            self.last_dropped = list(files)
            self._refresh_src()
            self.log(f"压缩列表加了 {added} 项")
            return
        self.last_dropped = list(files)
        # 正在压缩/解压时又拖进来东西：另开一个窗口处理，不打断当前任务
        if self._busy and self._spawn_instance(files):
            return
        dirs = [p for p in files if os.path.isdir(p)]
        plain = [p for p in files if os.path.isfile(p)]
        if dirs:
            self._scan_folders_async(dirs, plain, auto_start=False)
            return
        if len(files) == 1:
            self.batch = []
            self.open_archive(files[0])
        else:
            self.add_batch(files)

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
        files = [p.strip("{}") for p in paths]
        files = [p for p in files if os.path.isfile(p) or os.path.isdir(p)]
        if not files:
            return
        # 从自己窗口里拖出来的（临时解压的产物）不算新拖入，忽略
        try:
            drag_root = os.path.abspath(self._drag_temp_root())
        except Exception:
            drag_root = ""
        if drag_root:
            files = [p for p in files
                     if not os.path.abspath(p).startswith(drag_root)
                     and os.path.abspath(p) not in self._internal_drag]
        if not files:
            return
        self._handle_dropped_paths(files)

    def _spawn_instance(self, files) -> bool:
        """另起一个本程序进程，把文件交给它。返回是否成功。"""
        try:
            if getattr(sys, "frozen", False):
                cmd = [sys.executable] + list(files)
            else:
                cmd = [sys.executable, os.path.abspath(sys.argv[0])] + list(files)
            subprocess.Popen(cmd, close_fds=True)
        except Exception as e:
            self.log(f"另开窗口失败：{e}")
            return False
        self.log(f"当前正在忙，已另开一个窗口处理这 {len(files)} 个文件")
        return True

    # ------------------------------------------------ 托盘 / 常驻
    def _tray_image(self):
        """托盘小图标：用程序自带的 app.ico（打包后在 _MEIPASS 里）。"""
        cands = []
        res = getattr(sys, "_MEIPASS", None)
        if res:
            cands.append(os.path.join(res, "assets", "app.ico"))
        cands.append(os.path.join(self.base_dir, "assets", "app.ico"))
        cands.append(os.path.join(self.base_dir, "app.ico"))
        for p in cands:
            try:
                if os.path.isfile(p):
                    img = PILImage.open(p)
                    img.load()
                    return img
            except Exception:
                continue
        # 兜底：画一个和主色一致的方块，中间写「解」（不依赖任何外部文件）
        try:
            from PIL import ImageDraw, ImageFont
            img = PILImage.new("RGBA", (64, 64), (0, 0, 0, 0))
            d = ImageDraw.Draw(img)
            d.rounded_rectangle([2, 2, 62, 62], radius=14, fill=(201, 123, 18, 255))
            font = None
            for f in (r"C:\Windows\Fonts\msyh.ttc", r"C:\Windows\Fonts\simhei.ttf"):
                try:
                    font = ImageFont.truetype(f, 42)
                    break
                except Exception:
                    continue
            if font is not None:
                d.text((32, 32), "解", font=font, fill=(255, 255, 255, 255), anchor="mm")
            return img
        except Exception:
            try:
                return PILImage.new("RGB", (64, 64), (201, 123, 18))
            except Exception:
                return None

    def _ensure_tray(self):
        """建一次托盘图标，之后一直常驻。返回是否可用。"""
        if not HAS_TRAY:
            return False
        if self._tray is not None:
            return True
        try:
            menu = pystray.Menu(
                pystray.MenuItem("打开主界面", lambda *_: self.root.after(0, self._restore_window),
                                 default=True),
                pystray.MenuItem("退出小白解压", lambda *_: self.root.after(0, self._quit_app)),
            )
            self._tray = pystray.Icon("xiaobai_unzip", self._tray_image(),
                                      self._tray_title or "小白解压", menu)
            threading.Thread(target=self._tray.run, daemon=True).start()
            return True
        except Exception as e:
            self.log(f"托盘图标创建失败：{e}")
            self._tray = None
            return False

    def _set_tray_title(self, text):
        """鼠标悬停在托盘图标上显示的文字（当前任务 + 进度）。"""
        self._tray_title = text
        t = getattr(self, "_tray", None)
        if t is not None:
            try:
                t.title = text
            except Exception:
                pass

    def _restore_window(self):
        try:
            self.root.deiconify()
            self.root.state("normal")
            self.root.lift()
            self.root.focus_force()
        except Exception:
            pass

    def on_close(self):
        """点右上角叉：默认缩到右下角托盘，任务继续跑；设置里可以改成直接退出。"""
        if not bool(getattr(self, "close_to_tray", True)):
            # 设置成「直接退出」：空闲就退出；有任务在跑时问一句，别白干
            if self._busy and not messagebox.askyesno(
                    "正在处理", "现在关闭会打断正在进行的解压/压缩，确定退出吗？"):
                return
            self._quit_app()
            return
        if self._ensure_tray():
            try:
                self.root.withdraw()
            except Exception:
                pass
            state = "正在处理，已转到后台继续" if self._busy else "已缩到右下角托盘"
            try:
                self._tray.notify(state + "。右键图标可以退出程序。", "小白解压")
            except Exception:
                pass
            self.log("窗口已收到托盘，任务不受影响；右键托盘图标可退出。")
            return
        # 没有托盘可用（极端情况）：任务进行中先确认，避免白干
        if self._busy:
            if not messagebox.askyesno("正在处理",
                                       "没有可用的托盘图标，现在关闭会打断正在进行的解压/压缩。\n确定关闭吗？"):
                return
        self._quit_app()

    def _quit_app(self):
        self._quit_flag = True
        try:
            PAUSE.resume()
        except Exception:
            pass
        try:
            if self._tray is not None:
                self._tray.stop()
        except Exception:
            pass
        cleanup_temps()
        try:
            self.root.destroy()
        except Exception:
            pass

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

    def _sync_pause_buttons(self):
        text = "继续" if PAUSE.is_paused() else "暂停"
        for name in ("btn_pause_unzip", "btn_pause_zip"):
            w = getattr(self, name, None)
            if w is not None:
                try:
                    w.configure(text=text)
                except Exception:
                    pass

    def toggle_pause(self):
        if not getattr(self, "_busy", False) or getattr(self, "_cancel_requested", False):
            return
        if PAUSE.is_paused():
            PAUSE.resume()
            self.log("已继续。")
        else:
            PAUSE.pause()
            self.log("已暂停，点「继续」恢复。")
        self._sync_pause_buttons()

    def cancel_task(self):
        """取消按钮：先确认，确认后停掉任务并清理这次产生的输出。"""
        if not getattr(self, "_busy", False) or getattr(self, "_cancel_requested", False):
            return
        if not messagebox.askyesno(
                "确认取消",
                "确定要取消当前任务吗？\n\n"
                "取消后会停止解压 / 压缩，并清理这次已经解出或压出的文件、"
                "半成品和本次新建的目录；\n"
                "输出目录里原本就有的文件不会动。"):
            return
        self._cancel_requested = True
        PAUSE.cancel()
        self.log("正在取消任务，停止引擎并清理这次产生的文件…")
        for name in ("btn_cancel_unzip", "btn_cancel_zip",
                     "btn_pause_unzip", "btn_pause_zip"):
            w = getattr(self, name, None)
            if w is not None:
                try:
                    w.configure(state="disabled")
                except Exception:
                    pass

    def _task_begin(self):
        self._task_dirs = []
        self._task_files = []
        self._task_archives = []
        self._cancel_requested = False

    def _track_out_dir(self, out):
        """任务开始前记住输出目录原有的顶层条目；取消时只删本次新增的。"""
        out = os.path.abspath(out)
        for rec in getattr(self, "_task_dirs", []):
            if rec["dir"] == out:
                return
        existed = os.path.isdir(out)
        try:
            before = set(os.listdir(out)) if existed else set()
        except Exception:
            before = None
        self._task_dirs.append({"dir": out, "before": before, "existed": existed})

    def _track_task_file(self, path):
        p = os.path.abspath(path)
        if p not in self._task_files:
            self._task_files.append(p)

    def _track_compress_out(self, out):
        p = os.path.abspath(out)
        if p not in self._task_archives:
            self._task_archives.append(p)

    def _cleanup_task_outputs(self):
        """取消后全清本次任务产生的文件、半成品、新建目录；保留原有文件。"""
        removed = 0
        for p in list(getattr(self, "_task_archives", [])):
            d = os.path.dirname(p)
            base = os.path.basename(p)
            try:
                names = os.listdir(d)
            except Exception:
                names = []
            for n in names:
                if n == base or (n.startswith(base + ".") and n[len(base) + 1:].isdigit()):
                    fp = os.path.join(d, n)
                    try:
                        if os.path.isfile(fp):
                            os.remove(fp)
                            removed += 1
                    except Exception:
                        pass
            try:
                if os.path.isfile(p):
                    os.remove(p)
                    removed += 1
            except Exception:
                pass
        self._task_archives = []
        for p in list(getattr(self, "_task_files", [])):
            try:
                if os.path.isfile(p):
                    os.remove(p)
                    removed += 1
            except Exception:
                pass
        self._task_files = []
        for rec in reversed(getattr(self, "_task_dirs", [])):
            out, before, existed = rec["dir"], rec["before"], rec["existed"]
            if before is None:
                continue
            try:
                names = os.listdir(out)
            except Exception:
                continue
            for name in names:
                if name in before:
                    continue
                p = os.path.join(out, name)
                try:
                    if os.path.isdir(p) and not os.path.islink(p):
                        shutil.rmtree(p)
                    else:
                        os.remove(p)
                    removed += 1
                except Exception:
                    pass
            if not existed:
                try:
                    if os.path.isdir(out) and not os.listdir(out):
                        os.rmdir(out)
                except Exception:
                    pass
        self._task_dirs = []
        return removed

    def _finish_cancelled(self, kind):
        removed = self._cleanup_task_outputs()
        self.log(f"{kind}已取消：已清理这次任务产生的文件"
                 + (f"（{removed} 项）" if removed else "") + "。")

        def done():
            self.busy(False)
            try:
                self._push_progress("cur", 0, "已取消")
            except Exception:
                pass
            messagebox.showinfo(
                "已取消",
                f"已取消本次{kind}，这次已经产生或写到一半的文件、新建目录都清理掉了。\n"
                "输出目录里原本就有的文件没有动。")
        self.msg_q.put(done)

    def busy(self, on):
        st = "disabled" if on else "normal"
        if on:
            PAUSE.begin_task()
            self._task_begin()
        else:
            PAUSE.clear_cancel()
        self._busy = bool(on)

        def _do():
            self._busy = bool(on)
            for name in ("btn_zip", "btn_all", "btn_part", "btn_compress"):
                w = getattr(self, name, None)
                if w is not None:
                    try:
                        w.configure(state=st)
                    except Exception:
                        pass
            if not on:
                PAUSE.resume()
            for name in ("btn_pause_unzip", "btn_pause_zip"):
                w = getattr(self, name, None)
                if w is not None:
                    try:
                        w.configure(state="normal" if on else "disabled", text="暂停")
                    except Exception:
                        pass
            for name in ("btn_cancel_unzip", "btn_cancel_zip"):
                w = getattr(self, name, None)
                if w is not None:
                    try:
                        w.configure(state="normal" if on else "disabled")
                    except Exception:
                        pass
            if not on:
                self._set_tray_title("小白解压 · 空闲")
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
            # 托盘悬停提示：正在干什么 + 进度 + 文件/包名
            try:
                if which == "zip":
                    what = "压缩中"
                elif which == "cur":
                    what = "解压中"
                else:
                    what = "解压中"
                nm = (text or "").strip()
                if not nm and which == "zip":
                    nm = os.path.basename(self.out_file.get() or "") if hasattr(self, "out_file") else ""
                if val >= 100 and what:
                    self._set_tray_title(f"小白解压 · {what}完成")
                elif nm:
                    self._set_tray_title(f"{what} {val}% · {nm}")
                else:
                    self._set_tray_title(f"{what} {val}%")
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

    def _push_depth(self, layer: int, total_layer: int, note: str = ""):
        """工作线程调这个：只往队列里塞，不碰控件"""
        def _do():
            bar = getattr(self, "depth_bar", None)
            lbl = getattr(self, "depth_lbl", None)
            try:
                if bar is not None:
                    bar.set_depth(layer, total_layer)
                if lbl is not None:
                    txt = f"第 {layer} 层 / 共 {total_layer} 层"
                    if note:
                        txt = f"{txt} · {note}"
                    lbl.configure(text=txt)
            except Exception:
                pass
        self.msg_q.put(_do)

    def _mk_dual_progress(self, pkg="", base=0.0, span=100.0):
        """双进度：一条驱动「当前压缩包」（本包整体百分比），一条驱动「总进度」。
        单文件进度不再单独占一条——机器快的时候它一闪就没，看不出东西。
        base/span 把本包的百分比映射到总进度的一段：第 1 层 0→50%，第 2 层 50→66%……"""
        state = {"t": 0.0}

        def cb(total_pct, cur_pct, name=""):
            now = time.time()
            if now - state["t"] < 0.08 and total_pct < 100:
                return
            state["t"] = now
            self._push_progress("total", int(base + span * total_pct / 100.0), f"{total_pct}%")
            short = (pkg or "")[:20]
            text = f"{total_pct}%"
            if short:
                text = f"{short}  {total_pct}%"
            self._push_progress("cur", total_pct, text)
        return cb

    def _reset_progress(self):
        for w in ("zip", "total", "cur"):
            self._push_progress(w, 0, "")
        self._push_depth(0, 1, "")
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

    def pick_archive_dir(self):
        """选一个文件夹：递归扫描里面所有压缩包，直接进批量解压。"""
        if self._busy:
            messagebox.showinfo("提示", "当前有任务在跑，先等它结束或取消，再导入文件夹")
            return
        d = filedialog.askdirectory(title="选择文件夹（自动扫描里面所有压缩包）")
        if not d:
            return
        self._scan_folders_async([d], [], auto_start=True)

    def _scan_folders_async(self, dirs, plain_files, auto_start=False):
        if self._busy:
            messagebox.showinfo("提示", "当前有任务在跑，先等它结束或取消，再导入文件夹")
            return
        self.arc_lbl.configure(text="正在扫描文件夹里的压缩包…", foreground=self.P["sub"])
        dirs = list(dirs)
        plain = list(plain_files)

        def work():
            try:
                found = []
                truncated = False
                for d in dirs:
                    fs, tr = collect_archives_in_dir(d)
                    found.extend(fs)
                    truncated = truncated or tr
                for p in plain:
                    found.append(p)
                found = dedupe_volume_inputs(found)
                # 去重保序
                seen = set()
                uniq = []
                for p in found:
                    ap = os.path.abspath(p)
                    if ap not in seen:
                        seen.add(ap)
                        uniq.append(p)
                self.msg_q.put(lambda: self._folder_scan_done(uniq, truncated, auto_start))
            except TaskCancelled:
                return
            except Exception as e:
                self.msg_q.put(lambda: messagebox.showwarning("扫描文件夹失败", str(e)[:300]))

        threading.Thread(target=work, daemon=True).start()

    def _folder_scan_done(self, found, truncated, auto_start=False):
        if not found:
            self.arc_lbl.configure(text="未选择", foreground=self.P["sub"])
            self.log("这个文件夹（含子文件夹）里没有找到压缩包")
            messagebox.showinfo("导入文件夹", "这个文件夹（含子文件夹）里没有找到能识别的压缩包。")
            return
        self.log(f"文件夹扫描完成：找到 {len(found)} 个压缩包"
                 + ("（文件太多，只扫了前 5000 个文件）" if truncated else ""))
        self.add_batch(found)
        if auto_start:
            # 批量模式下「全部解压」走一次一个包的队列，自动开跑
            self.do_extract(all_items=True)

    def add_batch(self, paths):
        """一次选/拖了多个包：进批量模式，点「全部解压」一次全部解完"""
        paths = dedupe_volume_inputs(list(paths))
        if not paths:
            return
        self.batch = list(paths)
        self.archive = ""
        self.archive_used = ""
        self.entries = []
        self.checked.clear()
        self._fill_tree([])
        self.status_lbl.configure(
            text=f"批量模式 · 已选 {len(self.batch)} 个包 · 点「全部解压」逐个解到各自的文件夹",
            foreground=self.P["accent"])
        self.arc_lbl.configure(text=f"{len(self.batch)} 个压缩包", foreground=self.P["fg"])
        self.out_var.set("")
        for p in self.batch[:6]:
            self.log(f"  待解 {os.path.basename(p)}")
        if len(self.batch) > 6:
            self.log(f"  …… 另外 {len(self.batch) - 6} 个")

    def _batch_worker(self, paths, base_dir="", include_simple=False):
        """批量：一个包一段总进度，包内再按嵌套层细分"""
        n = len(paths)
        seg = 100.0 / max(1, n)
        ok_n = 0
        fails = []
        cancelled = False
        for i, p in enumerate(paths):
            if PAUSE.is_cancelled():
                cancelled = True
                break
            self._last_pwd_reason = ""
            self._last_extract_error = ""
            mark = temp_mark()          # 每个包自己一段中间文件，解完就清
            self._push_progress("total", int(i * seg), f"{i + 1}/{n}  {os.path.basename(p)[:16]}")
            self._push_progress("cur", 0, "")
            self.log(f"[{i + 1}/{n}] {os.path.basename(p)}")
            try:
                res = self.sz.smart_open(p, self._candidate_passwords(include_simple))
                if res.get("volume_renamed"):
                    self.log("   分卷文件名带多余文字，已自动整理成标准分卷名")
                if res.get("mode") == "embedded":
                    self.log("   " + (res.get("message") or "识别到内嵌压缩包"))
                if PAUSE.is_cancelled():
                    raise TaskCancelled()
                if res["code"] == ERR_PASSWORD and include_simple:
                    # 表头加密时打开阶段只试前 24 条；勾了穷举简单密码就交给解压阶段跑完整候选
                    out = default_out_dir(p, res.get("entries") or [], base_dir=base_dir or None)
                    got = self._run_deep_extract(out, None, res.get("archive_used") or p, "",
                                                 show_done=False, base=i * seg, span=seg,
                                                 first_entries=res.get("entries"),
                                                 include_simple=True)
                    if PAUSE.is_cancelled():
                        raise TaskCancelled()
                    if got:
                        ok_n += 1
                    else:
                        fails.append((p, self._last_extract_error or "解压失败"))
                    continue
                if res["code"] == ERR_PASSWORD:
                    pwd = self._ask_pwd_loop(p, include_simple=include_simple)
                    if PAUSE.is_cancelled():
                        raise TaskCancelled()
                    if pwd is None:
                        fails.append((p, self._last_pwd_reason or "没提供密码"))
                        continue
                    res = self.sz.smart_open(p, [pwd])
                    if PAUSE.is_cancelled():
                        raise TaskCancelled()
                if res["code"] != OK:
                    first = (res["message"] or "解不开").splitlines()[0][:40]
                    fails.append((p, first))
                    self.log(f"   跳过：{first}")
                    continue
                out = default_out_dir(p, res["entries"], base_dir=base_dir or None)
                got = self._run_deep_extract(out, None, res["archive_used"],
                                             res["matched_password"] or "", show_done=False,
                                             base=i * seg, span=seg,
                                             first_entries=res.get("entries"),
                                             include_simple=include_simple)
                if PAUSE.is_cancelled():
                    raise TaskCancelled()
                if got:
                    ok_n += 1
                else:
                    fails.append((p, self._last_extract_error or "解压失败"))
            except TaskCancelled:
                cancelled = True
                break
            except Exception:
                if PAUSE.is_cancelled():
                    cancelled = True
                    break
                import traceback
                self.log("   这个包解压时出错了：\n" + traceback.format_exc())
                fails.append((p, "解压时出错"))
            finally:
                cleanup_temps_since(mark)

        if cancelled:
            self._finish_cancelled("批量解压")
            return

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
                where = f"统一放在：\n{base_dir}" if base_dir else "各自放在源文件旁边的同名文件夹里。"
                messagebox.showinfo("完成", f"{ok_n} 个包全部解完，{where}")
        self.msg_q.put(done)

    def _ask_pwd_loop(self, archive, include_simple=False):
        """批量解压时只问一次密码；输错/取消只跳过当前包，返回可用密码或 None。"""
        self._last_pwd_reason = ""
        tip = (("密码本和简单密码池里都没有能解开的密码。\n"
                if include_simple else "密码本里没有能解开的密码。\n")
               + "请输入这个压缩包的密码（输对会自动存进密码本）：\n\n"
               + f"{os.path.basename(archive)}")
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

    def _remember_password(self, pwd, note="解压时手动输入"):
        """把成功使用的密码记进密码本，返回它是否本来就在本里。"""
        existed = pwd in self.book.ordered()
        if not existed:
            self.book.add(pwd, note)
        self.book.hit(pwd)
        self.book.save()
        return existed

    def open_archive(self, path: str):
        self.batch = []          # 单包流程，退出批量模式
        self.status_lbl.configure(text="正在识别并尝试密码……", foreground="#c08a00")
        self.arc_lbl.configure(text=os.path.basename(path), foreground=self.P['fg'])
        # .pkg 不是 7z 认得的东西，先进阶版的壁纸解析看一眼
        if wepkg is not None:
            try:
                if wepkg.is_pkg(path):
                    threading.Thread(target=self._open_pkg_worker, args=(path,),
                                     daemon=True).start()
                    return
            except Exception:
                pass
        threading.Thread(target=self._open_worker,
                         args=(path, bool(self.brute_simple_var.get())),
                         daemon=True).start()

    def _open_pkg_worker(self, path: str):
        """壁纸包：只列表，不解压，等用户点全部解压再动手"""
        try:
            rows = wepkg.list_pkg(path)
        except Exception as e:
            self.msg_q.put(lambda: messagebox.showwarning("打不开这个包", str(e)[:200]))
            return
        ents = [Entry(p, False, int(s or 0)) for p, s, _d in rows]

        def _do():
            self.archive = path
            self.archive_used = path
            self.password = None
            self.entries = ents
            self.checked.clear()
            self.status_lbl.configure(
                text=f"壁纸包 · 共 {len(ents)} 项 · 直接解压即可",
                foreground=self.P["accent"])
            self._fill_tree(ents)
            self.out_var.set(self._unzip_default_out(path, ents))
            self.log(f"打开壁纸包 {os.path.basename(path)}：{len(ents)} 项")
        self.msg_q.put(_do)

    def _open_worker(self, path: str, include_simple=False):
        res = self.sz.smart_open(path, self._candidate_passwords(include_simple))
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
            self._remember_password(self.password, "自动命中密码")
            self.msg_q.put(self._refresh_pwd_tree_safe)
        self.msg_q.put(lambda: self._open_ok(res))

    def _open_meta(self, res):
        fmt = res.get("real_format") or os.path.splitext(self.archive)[1].lstrip(".") or "未知"
        mode = {"direct": "直接识别", "renamed": "改名重试成功",
                "unwrapped": "已剥壳", "embedded": "已切掉前缀识别"}.get(res["mode"], "已识别")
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
            text=f"格式 {fmt} · {mode} · {pwd} · 共 {len(self.entries)} 项", foreground=self.P["accent"])
        self._fill_tree(self.entries)
        self.out_var.set(self._unzip_default_out(self.archive, self.entries))
        self.log(f"打开 {os.path.basename(self.archive)}：{fmt}，{len(self.entries)} 项，{pwd}")
        if res.get("volume_renamed"):
            self.log("   分卷文件名带多余文字，已自动整理成标准分卷名")
        if res.get("mode") == "embedded":
            self.log("   " + (res.get("message") or "已切掉前面的视频/杂数据，识别到内嵌压缩包"))

    def _open_locked(self, res):
        """表头加密，内容暂时看不到，但照样可以点解压"""
        fmt, mode = self._open_meta(res)
        self.status_lbl.configure(
            text=f"格式 {fmt} · {mode} · 加密包 · 需要密码（内容暂时看不到）",
            foreground="#b7791f")
        self._fill_tree([])
        self.out_var.set(self._unzip_default_out(self.archive, []))
        self.log(f"打开 {os.path.basename(self.archive)}：{fmt}，"
                 f"文件名也被加密了，点「全部解压」时会让你输入密码")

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
        # 目录亮一点、加粗；文件常规色。配合缩进，层级一眼能分出来
        try:
            self.tree.tag_configure("dir", foreground=self.P["fg"],
                                    font=(UI_FONT, 9, "bold"))
            self.tree.tag_configure("file",
                                    foreground="#c3c7cd" if self.dark else "#454545")
        except Exception:
            pass
        self.dir_map = {}
        n = 0
        for parent, iid, text, is_dir, size_text in build_tree_rows(entries):
            if parent and not self.tree.exists(parent):
                parent = ""
            try:
                self.tree.insert(parent, "end", iid=iid, text=text,
                                 values=(size_text,), open=True,
                                 tags=("dir" if is_dir else "file",))
                self.dir_map[iid] = is_dir
                n += 1
            except Exception:
                pass
        self._sync_empty_hint(n == 0)

    def _sync_empty_hint(self, empty: bool):
        """目录空的时候给一句引导，不空就藏起来。"""
        lbl = getattr(self, "empty_lbl", None)
        if lbl is None:
            return
        try:
            if empty:
                lbl.place(relx=0.5, rely=0.42, anchor="center")
            else:
                lbl.place_forget()
        except Exception:
            pass

    # ---------- 把条目拖出窗口（拖到桌面 = 只解这一个）
    def _drag_temp_root(self):
        d = os.path.join(tempfile.gettempdir(), "小白解压拖出")
        os.makedirs(d, exist_ok=True)
        return d

    def _on_drag_out(self, event):
        """tkdnd 的 <<DragInitCmd>>：返回 (动作, 格式, 数据)。数据是磁盘上的真实路径，
        所以先把这一条目单独解到临时目录，再交给系统拖过去。"""
        try:
            row_y = event.y_root - self.tree.winfo_rooty()
            iid = self.tree.identify_row(row_y)
            sel = self.tree.selection()
            if sel and (not iid or iid not in sel):
                iid = sel[0]
            if not iid or not self.archive_used:
                return (REFUSE_DROP, DND_FILES, "")
            path = self._prepare_drag_payload(iid)
            if not path:
                return (REFUSE_DROP, DND_FILES, "")
            self._internal_drag.add(os.path.abspath(path))
            return ((COPY,), (DND_FILES,), (path,))
        except Exception as e:
            self.log(f"拖出失败：{e}")
            return (REFUSE_DROP, DND_FILES, "")

    def _prepare_drag_payload(self, iid):
        """把一个条目解到临时目录，返回可直接拖给资源管理器的路径。"""
        if self._drag_busy:
            return None
        is_dir = self.dir_map.get(iid, False)
        item = (iid + "/*") if is_dir else iid
        base = os.path.basename(iid.rstrip("/")) or "解压内容"
        root_dir = self._drag_temp_root()
        # 时间戳目录：避免同名兄弟互相覆盖，也方便系统复制完自己清理
        dst = os.path.join(root_dir, f"{base}_{time.strftime('%H%M%S')}")
        try:
            if os.path.isdir(dst):
                shutil.rmtree(dst, ignore_errors=True)
            os.makedirs(dst, exist_ok=True)
        except Exception:
            dst = root_dir

        self._drag_busy = True
        try:
            self.log(f"正在准备拖出「{base}」…（大文件要等一下）")
            try:
                self.status_lbl.configure(text=f"正在解出「{base}」用于拖出，请稍候…",
                                          foreground=ACCENT)
            except Exception:
                pass

            box = {"code": None, "msg": ""}

            def work():
                c, m = self.sz.extract(self.archive_used, dst, self.password or "",
                                       [item], None)
                box["code"], box["msg"] = c, m

            th = threading.Thread(target=work, daemon=True)
            th.start()
            # 解压在工作线程里跑，这边把界面事件泵起来，不然窗口会假死
            while th.is_alive():
                try:
                    self.root.update()
                except Exception:
                    break
                time.sleep(0.05)

            if box["code"] != OK and box["code"] == ERR_PASSWORD and not self.password:
                pwd = self._ask_pwd_from_worker(
                    f"「{base}」这个包需要密码才能解出来，请输入：")
                if pwd:
                    self.password = pwd
                    self.book.add(pwd, os.path.basename(str(self.archive_used)))
                    c, m = self.sz.extract(self.archive_used, dst, pwd, [item], None)
                    box["code"], box["msg"] = c, m

            if box["code"] != OK:
                self.log(f"拖出失败（code={box['code']}）：{(box['msg'] or '')[-200:]}")
                try:
                    self.status_lbl.configure(text="拖出失败，详情看日志", foreground="#c0392b")
                except Exception:
                    pass
                return None

            out_path = os.path.join(dst, *[x for x in iid.split("/") if x])
            if os.path.exists(out_path):
                try:
                    self.status_lbl.configure(text=f"已准备好，可以把「{base}」拖出去了", foreground=self.P["accent"])
                except Exception:
                    pass
                return out_path
            # 某些包会多套一层目录，退一步找唯一的顶层项
            tops = [os.path.join(dst, n) for n in os.listdir(dst)]
            if len(tops) == 1 and os.path.exists(tops[0]):
                return tops[0]
            self.log(f"拖出后没找到预期的条目：{iid}")
            return None
        finally:
            self._drag_busy = False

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

    def _on_del_unzip_toggle(self):
        """勾了「删除原包」就必须校验通过才能删，所以自动把校验勾上。"""
        if self.del_after_unzip_var.get() and not self.verify_unzip_var.get():
            self.verify_unzip_var.set(True)
            self.log("已自动开启「解压后校验」：删除原包必须先校验通过")

    def do_extract(self, all_items=False):
        if self.batch and all_items:
            # 一次选了多个包：各自解到各自的文件夹
            include_simple = bool(self.brute_simple_var.get())
            if include_simple:
                self.log("已勾选「穷举简单密码」：密码本没命中时会继续尝试简单密码池，压缩包多时会慢一些")
            self.busy(True)
            self._push_progress("total", 0, "开始")
            threading.Thread(target=self._batch_worker,
                             args=(list(self.batch), self._default_unzip_base(), include_simple),
                             daemon=True).start()
            return
        if not self.archive:
            messagebox.showinfo("提示", "先选一个压缩包")
            return
        out = self.out_var.get().strip()
        if not out:
            out = self._unzip_default_out(self.archive, self.entries)
            self.out_var.set(out)
        if all_items:
            items = None
        else:
            if not self.checked:
                messagebox.showinfo("提示", "双击勾选要解压的条目，或者点「全部解压」")
                return
            items = collect_extract_items(self.checked, self.dir_map)
        if self.del_after_unzip_var.get():
            if not messagebox.askyesno(
                    "确认删除",
                    "只有校验通过才会删除原压缩包：\n"
                    f"{os.path.basename(str(self.archive_used))}\n\n继续吗？"):
                return
        include_simple = bool(self.brute_simple_var.get())
        if include_simple:
            self.log("已勾选「穷举简单密码」：密码本没命中时会继续尝试简单密码池，压缩包多时会慢一些")
        self.log(f"开始解压 {len(items) if items else '全部'} 项 → {out}")
        self.busy(True)
        self._reset_progress()
        threading.Thread(target=self._extract_worker,
                         args=(out, items, self.archive_used, self.password,
                               list(self.entries) if self.entries else None, include_simple),
                         daemon=True).start()

    MAX_DEPTH = 5

    def _extract_worker(self, out, items, archive_used, password, first_entries=None,
                        include_simple=False):
        """解压线程入口：一路递归解到底。收工时把这次任务产生的中间文件清干净。"""
        mark = temp_mark()
        cancelled = False
        try:
            PAUSE.check_cancelled()
            # 浏览时剥出来的内层包可能已经被清掉了（比如上次任务收尾），重新剥一次
            if not archive_used or not os.path.isfile(archive_used):
                res = self.sz.smart_open(self.archive, self._candidate_passwords(include_simple), dest=out)
                if PAUSE.is_cancelled():
                    raise TaskCancelled()
                if res["code"] == OK and res["archive_used"]:
                    archive_used = res["archive_used"]
                    self.archive_used = archive_used
                    self.password = res["matched_password"] or self.password
                    first_entries = res.get("entries") or first_entries
            self._run_deep_extract(out, items, archive_used, password,
                                   first_entries=first_entries,
                                   include_simple=include_simple)
        except TaskCancelled:
            cancelled = True
        except Exception:
            if PAUSE.is_cancelled():
                cancelled = True
            else:
                import traceback
                tb = traceback.format_exc()
                self.log("递归解压途中出错了：\n" + tb)

                def done_err():
                    self.busy(False)
                    messagebox.showwarning("解压失败", tb.splitlines()[-1])
                self.msg_q.put(done_err)
        finally:
            cleanup_temps_since(mark)
        if cancelled:
            self._finish_cancelled("解压")

    def _run_deep_extract(self, out, items, archive_used, password, show_done=True,
                          base=0.0, span=100.0, first_entries=None, include_simple=False):
        """逐层解开：每解完一层就扫产物，还有压缩包就继续解，中间包解完就删。
        可取消。
        最多 5 层，防止无限套娃。返回 True 表示这一包成功。"""
        PAUSE.check_cancelled()
        out = os.path.abspath(out)
        # 兜底：万一「解压到」指向的是个文件（比如手填成原包本身），退回它的上级目录
        if os.path.exists(out) and not os.path.isdir(out):
            parent = os.path.dirname(out)
            self.log(f"「解压到」指向的是文件，自动改用它的所在目录：{parent}")
            out = parent
        self._track_out_dir(out)
        try:
            os.makedirs(out, exist_ok=True)
        except FileExistsError:
            out = out + "_解压"
            self._track_out_dir(out)
            os.makedirs(out, exist_ok=True)

        layer = 1
        # 选了分卷里的任意一卷（part2/part3/.r01…）都自动改用第一卷，
        # 否则 7z 会把它当成单卷打开，报「无法作为压缩包打开」
        _fv = first_volume(archive_used)
        if _fv and os.path.abspath(_fv) != os.path.abspath(archive_used):
            self.log(f"这是分卷，自动从第一卷开始解：{os.path.basename(_fv)}")
            archive_used = _fv
        cur = [os.path.abspath(archive_used)]
        processed = set()
        final_archives = set()
        n_files = 0
        total_bytes = 0
        discovered = 1                      # 已发现的层数，发现新嵌套包就 +1
        self._push_progress("cur", 0, "")
        self._push_progress("total", int(base), "开始")
        self._push_depth(1, 1, "开始")

        while cur and layer <= self.MAX_DEPTH:
            PAUSE.check_cancelled()
            self._push_depth(layer, discovered)
            if layer > 1:
                self.log(f"— 第 {layer} 层：发现 {len(cur)} 个嵌套压缩包，继续解 —")
            # 总进度按层递进：第 1 层 0→50%，第 2 层 50→66%，第 3 层 66→75%……
            # base/span 是整段的大区间（批量模式下每个包占一段）
            l_base = base + span * (layer - 1) / layer
            l_span = span * (layer / (layer + 1) - (layer - 1) / layer)
            n_arc = max(1, len(cur))
            nxt = []
            for i_arc, arc in enumerate(cur):
                PAUSE.check_cancelled()
                if arc in processed:
                    continue
                processed.add(arc)
                dst = out if layer == 1 else out_dir_for(arc)
                # 进度换算都在 _extract_one_layer 内部做，别在外面再包一层
                dual = self._mk_dual_progress(pkg=os.path.basename(arc),
                                              base=l_base + l_span * i_arc / n_arc,
                                              span=l_span / n_arc)
                ok, pwd = self._extract_one_layer(arc, dst, items if layer == 1 else None, dual,
                                                  include_simple=include_simple)
                if PAUSE.is_cancelled():
                    raise TaskCancelled()
                if not ok:
                    if show_done:
                        self.msg_q.put(lambda: self.busy(False))
                    return False
                self._push_progress("cur", 100, "完成")
                if pwd:
                    self.password = pwd
                    self.msg_q.put(self._refresh_pwd_tree_safe)
                if layer >= 2:
                    PAUSE.check_cancelled()
                    if is_embedded_archive(arc):
                        self.log(f"   ↳ 保留带内嵌压缩包的媒体文件 {os.path.basename(arc)}")
                    else:
                        n = delete_with_volumes(arc)
                        self.log(f"   ↳ 已清掉中间包 {os.path.basename(arc)}（连同分卷共 {n} 个文件）")
                # 只嗅探这一层真正产出的文件：条目清单直接映射成路径，
                # 不再对输出目录做整目录快照（输出目录可能是几十万个文件的老库）
                outs, nf, nb = self._layer_outputs(
                    arc, dst,
                    entries=first_entries if layer == 1 and len(cur) == 1 and i_arc == 0 else None)
                n_files += nf
                total_bytes += nb
                found = find_archives_in(dst, skip=processed, only_files=outs)
                for a in found:
                    ap = os.path.abspath(a)
                    if ap not in processed and os.path.isfile(ap):
                        nxt.append(ap)
            cur = nxt
            if cur:
                # 又发现了嵌套包 → 层数往上长，进度条立刻多一格
                discovered = layer + 1
                self._push_depth(layer, discovered, f"又发现 {len(cur)} 个")
            layer += 1
            if cur and layer > self.MAX_DEPTH:
                final_archives = set(cur)

        extra = ""
        if final_archives:
            extra = (f"\n\n注意：有 {len(final_archives)} 个包在 {self.MAX_DEPTH} 层之后还没解开，"
                     "已原样保留，没有删除。")
        self.log(f"递归解压完成：共 {n_files} 个文件，{human_size(total_bytes)}{extra}")
        self._push_progress("cur", 100, "完成")
        # 批量模式下只推到这一段的上界，整段的 100% 留给 _batch_worker 收尾
        self._push_progress("total", int(base + span), "完成")
        self._push_depth(min(layer - 1, discovered), discovered, "完成")

        # ---- 校验 + 按需删除原包 ----
        PAUSE.check_cancelled()
        verify_note = ""
        verified_ok = None
        if self.verify_unzip_var.get() and not (wepkg is not None and wepkg.is_pkg(archive_used)):
            self._push_progress("total", 100, "校验中")
            self.log("开始校验：普通包逐条比对大小与 CRC，加密包由 7z 整包解密自检…")

            def vprog(n, name):
                # 校验时不要把进度条打回 0，保持在满格，只换文字
                PAUSE.check_cancelled()
                self._push_progress("cur", 100, f"校验 {n} 个：{name[:18]}")

            vok, vmsg = self.sz.verify_extracted(archive_used, out, items,
                                                 self.password or password or "", progress=vprog)
            PAUSE.check_cancelled()
            verified_ok = vok
            verify_note = "\n\n【校验通过】" + vmsg if vok else "\n\n【校验失败】" + vmsg
            self.log(("校验通过：" if vok else "校验失败：") + vmsg)
            self._push_progress("cur", 100, "校验完成")

        del_note = ""
        if verified_ok and self.del_after_unzip_var.get():
            PAUSE.check_cancelled()
            try:
                n = delete_with_volumes(archive_used)
                del_note = f"\n\n已删除原压缩包（含分卷 {n} 个文件）"
                self.log(f"校验通过，已删除原包 {os.path.basename(archive_used)}（含分卷 {n} 个文件）")
            except Exception as e:
                del_note = f"\n\n删除原包失败：{e}"
                self.log(del_note.strip())
        elif self.del_after_unzip_var.get() and verified_ok is False:
            del_note = "\n\n校验未通过，原压缩包已保留"
            self.log("校验未通过，已跳过删除")

        if not (verified_ok and self.del_after_unzip_var.get()):
            # 没有进入「删除原包」这一步时，收尾前再响应一次取消
            PAUSE.check_cancelled()

        def done_ok():
            self.busy(False)
            messagebox.showinfo("完成",
                                f"已解压到：\n{out}\n\n最终 {n_files} 个文件{extra}"
                                f"{verify_note}{del_note}")
        if show_done:
            self.msg_q.put(done_ok)
        return True

    def _extract_pkg_one(self, archive, dst, items, progress=None):
        """壁纸包解析：wepkg 自己解 .tex，不需要密码，也不会有嵌套包"""
        def cb(n, name=""):
            PAUSE.check_cancelled()
            if progress:
                try:
                    progress(n, 0, name or "")
                except TypeError:
                    progress(n, 0)
                except Exception:
                    pass
        try:
            code, msg, stats = wepkg.extract_pkg(archive, dst, items, cb)
        except Exception as e:
            self._last_extract_error = f"壁纸包解析出错：{e}"
            self.log(f"   壁纸包解包出错：{e}")
            return False, None
        PAUSE.check_cancelled()
        made = stats.get("files", 0)
        self.log(f"   壁纸包 {os.path.basename(archive)}：解出 {made} 个文件"
                 f"（png {stats.get('png', 0)} / jpg {stats.get('jpg', 0)}）")
        if code != OK:
            self._last_extract_error = msg or "壁纸包解析失败"
            self.log(f"   壁纸包解不开（code={code}）：{msg}")
            return False, None
        return True, None

    def _layer_outputs(self, arc, dst, entries=None):
        """本层压缩包的条目清单 → dst 下的绝对路径集合（顺带给出条目数与解压后字节数）。
        嵌套包只可能出自这些条目，所以不需要再对输出目录做整目录扫描。
        拿不到清单（包头加密、包损坏）时返回 None，交给 find_archives_in 自己扫。"""
        if entries is not None:
            c, ents = OK, list(entries)
        else:
            try:
                c, ents, _ = self.sz.list_entries(arc, self.password or "")
                if c != OK and is_embedded_archive(arc):
                    emb = carve_embedded_zip(arc, dst)
                    if emb:
                        c, ents, _ = self.sz.list_entries(emb[0], self.password or "")
            except Exception:
                return None, 0, 0
        if c != OK or not ents:
            return None, 0, 0
        files = set()
        nf = nb = 0
        for e in ents:
            if getattr(e, "is_dir", False):
                continue
            raw = (getattr(e, "path", "") or "").replace("\\", "/").lstrip("./")
            if not raw or raw.startswith("../"):
                continue
            files.add(os.path.abspath(os.path.join(dst, *raw.split("/"))))
            nf += 1
            nb += max(0, int(getattr(e, "size", 0) or 0))
        return (files or None), nf, nb

    def _pwd_try_logger(self, total):
        """候选密码很多（例如勾选「穷举简单密码」后）时，轮询过程中每 200 条报一次进度。"""
        if total <= 40:
            return None

        def on_try(i, n, _pwd):
            if i == 0 or (i + 1) % 200 == 0:
                self.log(f"   正在逐个尝试候选密码（第 {i + 1}/{n} 条）…")
        return on_try

    def _extract_one_layer(self, archive, dst, items, progress=None, include_simple=False):
        """解一层。密码本没命中就弹框问用户，输对了自动存进密码本。返回 (成功?, 密码)"""
        PAUSE.check_cancelled()
        self._last_pwd_reason = ""
        self._last_extract_error = ""
        self._track_out_dir(dst)
        try:
            os.makedirs(dst, exist_ok=True)
        except FileExistsError:
            # 目标位置被一个同名普通文件占了（exist_ok 挡不住这种情况）
            dst = dst + "_解压"
            self._track_out_dir(dst)
            os.makedirs(dst, exist_ok=True)
        # 壁纸包（scene.pkg）不走 7z，交给 wepkg 自己解
        if wepkg is not None and wepkg.is_pkg(archive):
            return self._extract_pkg_one(archive, dst, items, progress)
        st = {"total": 0, "cur": 0, "name": ""}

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
            st["total"] = pct
            st["cur"] = pct
            if name:
                st["name"] = os.path.basename(name.replace("\\", "/"))
            _emit()

        # 候选密码 = 常规密码本（默认）或常规密码本 + 简单密码池（勾选穷举时）
        #            + 同目录说明文件里写的「解压码：xxx」
        cands = self._candidate_passwords(include_simple)
        try:
            hints = scan_password_hints(os.path.dirname(os.path.abspath(archive)))
        except Exception:
            hints = []
        if hints:
            self.log("从同目录说明文件里读到候选密码：" + "、".join(hints))
            for h in hints:
                if h not in cands:
                    cands.append(h)

        code, pwd, msg = self.sz.extract_with_passwords(
            archive, dst, cands, items, on_7z, on_try=self._pwd_try_logger(len(cands)))
        if PAUSE.is_cancelled() or code == ERR_CANCELLED:
            raise TaskCancelled()
        pwd_counted = False

        if code == ERR_PASSWORD:
            tip = (("密码本和简单密码池里都没有能解开的密码。\n"
                    if include_simple else "密码本里没有能解开的密码。\n")
                   + f"请输入这个压缩包的密码（输对会自动存进密码本）：\n\n"
                   + f"{os.path.basename(archive)}")
            newpwd = self._ask_pwd_from_worker(tip)
            if PAUSE.is_cancelled():
                raise TaskCancelled()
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
            if PAUSE.is_cancelled() or code == ERR_CANCELLED:
                raise TaskCancelled()
            if code == OK:
                pwd = newpwd
                existed = self._remember_password(newpwd)
                pwd_counted = True
                self.log(f"密码正确，已{'更新' if existed else '存入'}密码本：{newpwd}")
            elif code == ERR_PASSWORD:
                self._last_pwd_reason = "密码不正确"

        if code == OK:
            if pwd and not pwd_counted and pwd != (self.password or ""):
                # 自动轮询命中的密码才记进常规密码本（简单密码池本身不落盘）
                existed = self._remember_password(pwd, "自动命中密码")
                self.msg_q.put(self._refresh_pwd_tree_safe)
                self.log(f"   密码命中，已{'更新' if existed else '存入'}密码本")
            self.log(f"   解出 {os.path.basename(archive)} → {dst}")
            return True, pwd

        warn = msg[-500:] if msg else "解压失败"
        if not self._last_pwd_reason:
            self._last_pwd_reason = f"解压失败（错误码 {code}）"
        self._last_extract_error = self._last_pwd_reason
        self.log(f"   解不开 {os.path.basename(archive)}（code={code}）：{warn}")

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
        n = len(self.sources)
        hint = getattr(self, "src_hint", None)
        if hint is not None and "text" in hint.keys():
            hint.configure(text=f"共 {n} 项" if n else "未添加文件")
        if self.sources:
            if not self.out_file.get().strip() or getattr(self, "_out_file_auto", True):
                self.out_file.set(self._compress_default_file(self.sources[0]))
                self._out_file_auto = True
        elif getattr(self, "_out_file_auto", True):
            self.out_file.set("")

    def _on_out_file_edited(self, event=None):
        self._out_file_auto = False

    def _on_fmt_change(self):
        try:
            if getattr(self, "_out_file_auto", True) and getattr(self, "sources", None):
                self.out_file.set(self._compress_default_file(self.sources[0]))
        except Exception:
            pass

    def pick_out_file(self):
        cur = self.out_file.get().strip()
        init = os.path.dirname(cur) if cur else self._default_compress_base()
        p = filedialog.asksaveasfilename(title="输出文件", defaultextension=".7z",
                                         initialdir=init or None,
                                         filetypes=[("7z 压缩包", "*.7z"), ("zip 压缩包", "*.zip")])
        if p:
            self._out_file_auto = False
            self.out_file.set(p)

    SEP = "  ·  "

    def _refresh_pwd_pick(self):
        """把密码本里的密码刷进下拉栏；每次展开都重新读，新加的密码立刻能用"""
        vals = []
        for it in getattr(self.book, "items", []) or []:
            p = (it.get("password") or "").strip()
            if not p:
                continue
            note = (it.get("note") or "").strip()
            vals.append(p + (self.SEP + note if note else ""))
        if not vals:
            vals = ["（密码本里还没有密码）"]
        self.pwd_pick.configure(values=vals)
        # 框里放个占位提示，打开下拉才看具体条目
        self.pwd_pick.set("（密码本）" if not vals[0].startswith("（") else "（本空）")

    def _on_pick_pwd(self, event=None):
        v = self.pwd_pick.get()
        if not v or v.startswith("（"):
            self.pwd_pick.set("（密码本）")
            return
        self.zip_pwd.set(v.split(self.SEP)[0].strip())
        self.pwd_pick.selection_clear()

    def _on_vol_mode(self, event=None):
        """切换分卷方式：按大小显示大小下拉，按数量显示份数输入。"""
        for r in (self.vol_size_row, self.vol_cnt_row):
            r.pack_forget()
        mode = self.vol_mode_var.get()
        if mode == "按大小":
            self.vol_size_row.pack(fill="x", pady=(0, 5), after=self.vol_row)
        elif mode == "按数量":
            self.vol_cnt_row.pack(fill="x", pady=(0, 5), after=self.vol_row)

    def _on_del_zip_toggle(self):
        """勾了「删除源文件」就必须校验通过才能删，所以自动把校验勾上。"""
        if self.del_after_zip_var.get() and not self.verify_zip_var.get():
            self.verify_zip_var.set(True)
            self.log("已自动开启「压缩后校验」：删除源文件必须先校验通过")

    def _chosen_threads(self):
        """读取线程数选择：限制在 1 ~ N-1，填坏了就回到默认 N-1。"""
        try:
            n = int(str(self.thread_var.get()).strip())
        except Exception:
            n = self.max_threads
        n = max(1, min(n, self.max_threads))
        self.thread_var.set(str(n))
        self.threads = n
        return n

    def do_compress(self):
        if not self.sources:
            messagebox.showinfo("提示", "先添加要压缩的文件或文件夹")
            return
        out = self.out_file.get().strip()
        if not out:
            messagebox.showinfo("提示", "先指定输出文件")
            return
        lv = self.level_var.get()
        pwd = self.zip_pwd.get()
        fmt = self.fmt_var.get()
        try:
            layers = int(str(self.layers_var.get()).strip() or "1")
        except Exception:
            layers = 1
        layers = max(1, min(layers, self.MAX_DEPTH))
        self.layers_var.set(str(layers))

        # 先算要压的总量：按数量分卷要拿它均分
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

        mode = self.vol_mode_var.get()
        if mode == "按大小":
            num = str(self.vol_var.get()).strip().replace(" ", "")
            try:
                if float(num) <= 0:
                    raise ValueError
            except Exception:
                messagebox.showinfo("提示", "分卷大小填大于 0 的数字，单位选 KB / MB / GB。")
                return
            vol = f"自定义 {num}{self.vol_unit_var.get() or 'MB'}"
        elif mode == "按数量":
            try:
                n = max(2, min(99, int(str(self.vol_n_var.get()).strip() or "4")))
            except Exception:
                n = 4
            self.vol_n_var.set(str(n))
            if total <= 0:
                vol = "不分卷"
            else:
                # 每卷 = 原始总量 / 份数，按 KB 取整；压缩后体积会小些，卷数可能比份数少
                kb = max(1, math.ceil(total / n / 1024))
                vol = f"自定义 {kb}KB"
        else:
            vol = "不分卷"

        if layers > 1 and vol != "不分卷":
            messagebox.showinfo("提示", "嵌套压缩要整包再套一层，分卷会关掉，改成不分卷。")
            vol = "不分卷"
            self.vol_mode_var.set("不分卷")
            self._on_vol_mode()

        if "极限" in lv and total > 2 * 1024 ** 3:
            if not messagebox.askyesno("提醒",
                                       f"要压的数据约 {human_size(total)}，极限压缩会非常慢。\n仍然继续吗？"):
                return
        if self.del_after_zip_var.get():
            names = "\n".join("  " + os.path.basename(s.rstrip("\\/")) for s in self.sources[:8])
            more = f"\n  …等共 {len(self.sources)} 项" if len(self.sources) > 8 else ""
            if not messagebox.askyesno(
                    "确认删除源文件",
                    "只有校验通过才会删除这些源文件（文件夹会整个删掉）：\n"
                    f"{names}{more}\n\n继续吗？"):
                return
        threads = self._chosen_threads()
        self.log(f"开始压缩：{lv}｜{vol}｜线程 {threads}｜格式 {fmt}"
                 f"{'｜嵌套 %d 层' % layers if layers > 1 else ''} → {out}")
        self.busy(True)
        self._push_progress("zip", 0, "开始")
        threading.Thread(target=self._compress_worker,
                         args=(list(self.sources), out, lv, vol, pwd, threads, fmt, layers),
                         daemon=True).start()

    def _sha256_of(self, path):
        h = hashlib.sha256()
        with open(path, "rb") as f:
            while True:
                PAUSE.wait_if_paused()
                b = f.read(1024 * 1024 * 4)
                if not b:
                    break
                h.update(b)
        return h.hexdigest()

    DRAG_VERIFY_BAT = r"""@echo off
chcp 936 >nul 2>nul
title 压缩包完整性校验
setlocal enabledelayedexpansion

if "%~1"=="" (
  echo.
  echo   用法：把压缩包（或它的任意一卷）拖到本文件图标上，
  echo         程序会自动算出 SHA-256，并告诉你有没有损坏。
  echo.
  pause
  exit /b 0
)

set "FILE=%~f1"
set "DIR=%~dp0"
set "FOUND="
for %%s in ("%DIR%*.sha256") do set "FOUND=1"
if not defined FOUND (
  echo.
  echo   这个文件夹里没有 .sha256 校验文件，没法校验。
  echo   请把校验文件和压缩包放在一起。
  echo.
  pause
  exit /b 1
)

echo.
echo   文件：%~nx1
echo   正在计算 SHA-256，大文件请稍等 ...
set "GOT="
for /f "skip=1 delims=" %%a in ('certutil -hashfile "%FILE%" SHA256') do (
  if not defined GOT set "GOT=%%a"
)
set "GOT=%GOT: =%"
if not defined GOT (
  echo   算不出校验值，文件可能读不了或者没下载完整。
  echo.
  pause
  exit /b 1
)
echo   本机算出：%GOT%
echo.
findstr /i /c:"%GOT%" "%DIR%*.sha256" >nul 2>nul
if errorlevel 1 (
  echo   [失败] 校验值和记录对不上 —— 文件已损坏或被改动，请重新下载
) else (
  echo   [通过] 文件完好，可以放心使用
)
echo.
pause
endlocal
"""

    def _write_checksum_files(self, archive):
        """给压缩包（含分卷）生成 .sha256 和「拖我校验.bat」，返回给用户看的说明。"""
        d = os.path.dirname(os.path.abspath(archive)) or "."
        files = []
        vol = split_volume(os.path.basename(archive))
        if vol:
            stem = vol[0]
            try:
                for f in sorted(os.listdir(d)):
                    v = split_volume(f)
                    if v and v[0] == stem:
                        files.append(os.path.join(d, f))
            except Exception:
                files = []
        if not files:
            files = [archive]

        lines = []
        for p in files:
            self.log(f"计算校验值：{os.path.basename(p)} …")
            try:
                lines.append(f"{self._sha256_of(p)}  {os.path.basename(p)}")
            except Exception as e:
                self.log(f"算不出 {os.path.basename(p)} 的校验值：{e}")
        if not lines:
            return ""

        base = split_volume(os.path.basename(archive))
        sum_name = (base[0] if base else os.path.splitext(os.path.basename(archive))[0]) + ".sha256"
        sum_path = os.path.join(d, sum_name)
        PAUSE.check_cancelled()
        try:
            self._track_task_file(sum_path)
            with open(sum_path, "w", encoding="utf-8", newline="\n") as f:
                f.write("\n".join(lines) + "\n")
        except TaskCancelled:
            raise
        except Exception as e:
            self.log(f"校验文件写不出来：{e}")
            return ""

        bat_path = os.path.join(d, "拖我校验.bat")
        try:
            if not os.path.exists(bat_path):
                with open(bat_path, "w", encoding="gbk", errors="replace", newline="\r\n") as f:
                    f.write(self.DRAG_VERIFY_BAT)
                self._track_task_file(bat_path)
        except Exception as e:
            self.log(f"校验脚本写不出来：{e}")

        self.log(f"已生成校验文件：{sum_name}" + ("，拖我校验.bat" if os.path.exists(bat_path) else ""))
        return f"\n\n校验文件：{sum_name}（把压缩包拖到「拖我校验.bat」上即可验完整）"

    def _compress_worker(self, srcs, out, lv, vol, pwd, threads, fmt, layers=1):
        cb = self._mk_progress("zip")
        code, msg = ERR_CANCELLED, ""
        cancelled = False
        verify_note = ""
        verified_ok = None
        sum_note = ""
        del_note = ""
        try:
            PAUSE.check_cancelled()
            self._track_compress_out(out)
            code, msg = self.sz.compress(srcs, out, lv, vol, pwd, threads, fmt, progress=cb)
            if PAUSE.is_cancelled() or code == ERR_CANCELLED:
                raise TaskCancelled()

            # 嵌套：把压好的包整体再套一层，中间层压完就删，只留最外层
            if code == OK and layers > 1:
                stem, ext = os.path.splitext(out)
                cur, ok = out, True
                for i in range(2, layers + 1):
                    PAUSE.check_cancelled()
                    outer = f"{stem}_层{i}{ext}"
                    self._track_compress_out(outer)
                    self._push_progress("zip", 0, f"套第 {i} 层")
                    self.log(f"嵌套压缩：第 {i} 层 → {os.path.basename(outer)}")
                    c2, m2 = self.sz.compress([cur], outer, lv, "不分卷", pwd, threads, fmt,
                                              progress=cb)
                    if PAUSE.is_cancelled() or c2 == ERR_CANCELLED:
                        raise TaskCancelled()
                    if c2 != OK:
                        code, msg, ok = c2, m2, False
                        break
                    try:
                        os.remove(cur)
                    except Exception:
                        pass
                    cur = outer
                if ok:
                    out = cur

            if code == OK and self.verify_zip_var.get():
                PAUSE.check_cancelled()
                self._push_progress("zip", 100, "校验中")
                self.log("开始校验压缩包：重算 CRC…" + ("（分卷需要全部就位）" if vol != "不分卷" else ""))
                tcode, terr = self.sz.test(out, pwd)
                PAUSE.check_cancelled()
                verified_ok = (tcode == OK)
                verify_note = "\n\n【校验通过】压缩包完整，可正常解压" if verified_ok \
                    else "\n\n【校验失败】" + (terr or "")[-300:]
                self.log(("压缩包校验通过" if verified_ok else "压缩包校验失败：" + (terr or "")[-300:]))

            if code == OK and getattr(self, "mk_sum_var", None) is not None and self.mk_sum_var.get():
                PAUSE.check_cancelled()
                self._push_progress("zip", 100, "生成校验文件")
                sum_note = self._write_checksum_files(out)

            if code == OK and verified_ok and self.del_after_zip_var.get():
                # 删除源文件是不可逆的最后一步：一旦开始就不再响应取消，避免源没了产物又被清掉
                PAUSE.check_cancelled()
                gone = 0
                failed = []
                for s in srcs:
                    try:
                        if os.path.isdir(s):
                            shutil.rmtree(s)
                        else:
                            os.remove(s)
                        gone += 1
                    except Exception as e:
                        failed.append(f"{s}: {e}")
                del_note = f"\n\n已删除源文件 {gone} 个"
                if failed:
                    del_note += f"，{len(failed)} 个删不掉：\n" + "\n".join(failed[:5])
                self.log(f"校验通过，已删除源文件 {gone} 个" + (f"，失败 {len(failed)} 个" if failed else ""))
                if gone:
                    self.msg_q.put(self.clear_src)
            elif code == OK and self.del_after_zip_var.get() and verified_ok is False:
                del_note = "\n\n校验未通过，源文件已保留"
                self.log("校验未通过，已跳过删除源文件")
        except TaskCancelled:
            cancelled = True
        except Exception:
            if PAUSE.is_cancelled():
                cancelled = True
            else:
                import traceback
                tb = traceback.format_exc()
                self.log("压缩途中出错了：\n" + tb)
                code, msg = ERR_OTHER, tb

        if cancelled:
            self._finish_cancelled("压缩")
            return

        if code == OK:
            self.log(f"压缩完成：{out}")
            self._push_progress("zip", 100, "完成")
        else:
            self.log(f"压缩失败（code={code}）：{msg[-400:]}")
            self._push_progress("zip", 0, "失败")

        def done():
            self.busy(False)
            if code == OK:
                messagebox.showinfo("完成", f"已生成：\n{out}{verify_note}{sum_note}{del_note}")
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
        return bool(self._setting("dark", False))

    def _save_dark(self):
        self._set_setting("dark", bool(self.dark))

    # ---------- 通用设置（settings.json）
    def _read_settings(self):
        import json
        try:
            with open(self._settings_path(), "r", encoding="utf-8") as f:
                data = json.load(f)
            return data if isinstance(data, dict) else {}
        except Exception:
            return {}

    def _setting(self, key, default=None):
        return self._read_settings().get(key, default)

    def _set_setting(self, key, value):
        import json
        data = self._read_settings()
        data[key] = value
        try:
            with open(self._settings_path(), "w", encoding="utf-8") as f:
                json.dump(data, f, ensure_ascii=False)
        except Exception:
            pass

    @staticmethod
    def _desktop_dir():
        if os.name == "nt":
            try:
                import ctypes
                buf = ctypes.create_unicode_buffer(260)
                fn = ctypes.windll.shell32.SHGetFolderPathW
                fn.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_void_p,
                               ctypes.c_uint, ctypes.c_wchar_p]
                fn.restype = ctypes.c_long
                if fn(None, 0x10, None, 0, buf) == 0 and buf.value:
                    return buf.value
            except Exception:
                pass
        return os.path.join(os.path.expanduser("~"), "Desktop")

    def _output_dir_setting(self, key):
        """没写过设置时初始默认桌面；显式清空过则返回空串（跟随源文件/压缩包）。"""
        data = self._read_settings()
        if key in data:
            return str(data.get(key) or "").strip()
        return self._desktop_dir()

    def _default_unzip_base(self):
        return self._output_dir_setting("unzip_out_dir")

    def _default_compress_base(self):
        return self._output_dir_setting("compress_out_dir")

    def _unzip_default_out(self, archive, entries=None):
        return default_out_dir(archive, entries, base_dir=(self._default_unzip_base() or None))

    def _compress_default_file(self, first_source):
        fmt = self.fmt_var.get() if hasattr(self, "fmt_var") else "7z"
        return suggest_out_file(first_source, fmt,
                                base_dir=(self._default_compress_base() or None))

    @staticmethod
    def _same_path(a, b):
        if not a and not b:
            return True
        if not a or not b:
            return False
        return os.path.normcase(os.path.abspath(a)) == os.path.normcase(os.path.abspath(b))

    def _save_page_default(self, key, var, parent=None):
        """页面里的默认目录改动立即写入 settings.json；空值 = 清空默认固定目录。"""
        old = self._output_dir_setting(key)
        label = "解压默认目录" if key == "unzip_out_dir" else "压缩默认目录"
        raw = (var.get() or "").strip().strip('"')
        p = raw
        if p:
            p = os.path.abspath(os.path.expanduser(p))
            if os.path.exists(p) and not os.path.isdir(p):
                messagebox.showwarning("路径不对", f"{label}要填文件夹，不是文件：\n{p}", parent=parent)
                var.set(old)
                return False
            try:
                os.makedirs(p, exist_ok=True)
            except Exception as e:
                messagebox.showwarning("路径不可用", f"{label}无法创建或访问：\n{p}\n\n{e}", parent=parent)
                var.set(old)
                return False
        var.set(p)
        if self._same_path(p, old):
            return True
        self._set_setting(key, p)
        if key == "unzip_out_dir":
            self.log("解压默认目录已设为：" + (p or "跟随压缩包所在目录"))
            if self.archive and hasattr(self, "out_var"):
                cur = self.out_var.get().strip()
                try:
                    old_default = default_out_dir(self.archive, self.entries, base_dir=old or None)
                    same = (not cur) or self._same_path(cur, old_default)
                except Exception:
                    same = not cur
                if same:
                    self.out_var.set(self._unzip_default_out(self.archive, self.entries))
        else:
            self.log("压缩默认目录已设为：" + (p or "跟随源文件所在目录"))
            if (hasattr(self, "out_file") and getattr(self, "_out_file_auto", True)
                    and getattr(self, "sources", None)):
                self.out_file.set(self._compress_default_file(self.sources[0]))
                self._out_file_auto = True
        return True

    def _clear_page_default(self, key, var):
        var.set("")
        self._save_page_default(key, var)

    def _pick_page_default(self, key, var):
        cur = (var.get() or "").strip().strip('"')
        if cur and os.path.isdir(cur):
            init = cur
        elif cur:
            init = os.path.dirname(cur)
        else:
            init = self._desktop_dir()
        d = filedialog.askdirectory(title="选择默认输出目录", initialdir=init or "")
        if d:
            var.set(os.path.normpath(d))
            self._save_page_default(key, var)

    def create_desktop_shortcut(self):
        """在桌面创建一个指向本程序的快捷方式，返回 (成功?, 路径或错误)。"""
        try:
            if getattr(sys, "frozen", False):
                exe = os.path.abspath(sys.executable)
            else:
                exe = os.path.abspath(os.path.join(self.base_dir, "小白解压.exe"))
            if not os.path.isfile(exe):
                return False, f"找不到程序本体：{exe}"
            workdir = os.path.dirname(exe)
            ps = ("$d=[Environment]::GetFolderPath('Desktop');"
                  "$p=Join-Path $d '小白解压.lnk';"
                  "$w=New-Object -ComObject WScript.Shell;"
                  "$s=$w.CreateShortcut($p);"
                  f"$s.TargetPath='{exe}';"
                  f"$s.WorkingDirectory='{workdir}';"
                  f"$s.IconLocation='{exe},0';"
                  "$s.Description='小白解压';"
                  "$s.Save();"
                  "Write-Output $p")
            r = subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass",
                                "-Command", ps],
                               capture_output=True, timeout=60)
            out = (r.stdout or b"").decode("mbcs", "ignore").strip()
            if r.returncode == 0 and out:
                return True, out.splitlines()[-1].strip()
            err = (r.stderr or b"").decode("mbcs", "ignore").strip()
            return False, err[-300:] or "创建失败"
        except Exception as e:
            return False, str(e)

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
        keep_page = getattr(self, "_page", "unzip")
        keep_out = ""
        try:
            keep_out = self.out_var.get()
        except Exception:
            pass
        for w in self.root.winfo_children():
            w.destroy()
        for n in ("btn_zip", "btn_all", "btn_part", "btn_compress", "btn_back",
                  "btn_pause_unzip", "btn_pause_zip", "btn_cancel_unzip", "btn_cancel_zip",
                  "bar_unzip", "bar_zip", "page_unzip", "page_zip", "switch_bar",
                  "page_btns", "_zip_win",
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
        if keep_page == "zip":
            self.switch_page("zip")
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

    def open_settings(self):
        win, fr = self._new_dialog("设置 · 小白解压", 560, 260)

        ttk.Label(fr, text="关闭窗口时", font=(UI_FONT, 11, "bold")).pack(anchor="w")
        self.s_close_tray = tk.BooleanVar(value=bool(self.close_to_tray))
        ttk.Checkbutton(fr, text="缩到右下角托盘", variable=self.s_close_tray).pack(anchor="w", pady=(6, 16))

        ttk.Label(fr, text="桌面快捷方式", font=(UI_FONT, 11, "bold")).pack(anchor="w")
        row = ttk.Frame(fr)
        row.pack(fill="x", pady=(6, 4))
        self._rb(row, "创建桌面快捷方式", self._gui_create_shortcut,
                 height=30).pack(side="left")
        self.shortcut_msg = ttk.Label(row, text="", foreground=self.P["sub"])
        self.shortcut_msg.pack(side="left", padx=10)

        btns = ttk.Frame(fr)
        btns.pack(fill="x", side="bottom")

        def save():
            self.close_to_tray = bool(self.s_close_tray.get())
            self._set_setting("close_to_tray", self.close_to_tray)
            self.log("设置已保存：关闭窗口时" + ("缩到托盘" if self.close_to_tray else "直接退出"))
            win.destroy()

        self._rb(btns, "保存", save, "primary", height=32).pack(side="right")
        self._rb(btns, "取消", win.destroy, height=32).pack(side="right", padx=8)

    def _gui_create_shortcut(self):
        ok, info = self.create_desktop_shortcut()
        if ok:
            self.shortcut_msg.configure(text="已创建", foreground="#1e8449")
            self.log(f"桌面快捷方式已创建：{info}")
        else:
            self.shortcut_msg.configure(text="创建失败", foreground="#c0392b")
            self.log(f"桌面快捷方式创建失败：{info}")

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
            ("版本", "v2.10.8（解压 / 压缩 / 密码本 / 暂停 / 取消清理 / 内嵌压缩包 / 文件夹批量 / 混合分卷 / 单文件压缩包 / 穷举简单密码）"),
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

        ttk.Label(fr, text="解压 / 压缩 / 密码本，内置 7-Zip，支持多层嵌套和 Wallpaper 壁纸包。\n"
                           "有解不开、但你确定是压缩包的文件，或者需要我帮你解开的，\n"
                           "直接进群或发在 GitHub Issues 找我。",
                  justify="left", wraplength=480).pack(anchor="w", pady=(16, 0))

        btns = ttk.Frame(fr)
        btns.pack(fill="x", side="bottom", pady=(16, 0))
        self._rb(btns, "打开 GitHub 页面", self._open_repo, height=30).pack(side="left")
        self._rb(btns, "复制 QQ 群号", lambda: self._copy_text("908745038"),
                 height=30).pack(side="left", padx=8)
        self._rb(btns, "关闭", win.destroy, height=32).pack(side="right")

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
    cleanup_stale_temps()      # 上次崩溃/别的实例留下的剥壳残留，可能好几个 GB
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


