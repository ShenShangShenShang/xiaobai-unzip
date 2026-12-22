"""
core.py — 7z 引擎封装（解压/压缩/浏览/密码轮询/伪装识别）
基于 hxz393/BrutalityExtractor 的 7z 调用方式与错误码判定逻辑改写。
"""
import hashlib
import json
import os
import re
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zipfile
import zlib
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from typing import Optional, List, Dict

# ---------------------------------------------------------------- 常量

# 剥壳时解出来的中间文件可能有几个 GB，都记在这里，退出/启动时统一清掉
_TEMP_DIRS: List[str] = []
_TEMP_PREFIXES = ("p7shell_", "p7wrap_", "p7sniff_", "p7emb_", "p7vol_")
_TEMP_SUBDIR = ".xbyj_tmp"


def _temp_root(near: Optional[str] = None) -> str:
    """中间文件只放两个地方：目的地所在盘，其次系统临时目录。
    near 传目的地（解压输出目录）；不给就是系统临时目录。
    两处都是用完即清，任务结束连 .xbyj_tmp 这个壳一起收掉。"""
    sysroot = os.path.abspath(tempfile.gettempdir())
    sysdrive = os.path.splitdrive(sysroot)[0].upper()
    if near:
        try:
            d0 = os.path.splitdrive(os.path.abspath(near))[0]
            if d0 and d0.upper() != sysdrive:
                c = os.path.join(d0 + os.sep, _TEMP_SUBDIR)
                os.makedirs(c, exist_ok=True)
                probe = os.path.join(c, ".wtest")
                with open(probe, "wb") as f:
                    f.write(b"1")
                os.remove(probe)
                return c
        except Exception:
            pass
    return sysroot


def _rm_temp(d: str):
    """删一个中间目录；如果它的父目录就是 .xbyj_tmp 且已经空了，连空壳一起收掉。"""
    try:
        shutil.rmtree(d, ignore_errors=True)
    except Exception:
        pass
    parent = os.path.dirname(os.path.abspath(d))
    if os.path.basename(parent) == _TEMP_SUBDIR:
        try:
            os.rmdir(parent)
        except Exception:
            pass


def _mk_temp(prefix: str, near: Optional[str] = None) -> str:
    try:
        d = tempfile.mkdtemp(prefix=prefix, dir=_temp_root(near))
    except Exception:
        d = tempfile.mkdtemp(prefix=prefix)
    _TEMP_DIRS.append(d)
    return d


def cleanup_temps():
    """清掉本次运行产生的临时目录。"""
    while _TEMP_DIRS:
        _rm_temp(_TEMP_DIRS.pop())


def temp_mark() -> int:
    """记一个位置，配合 cleanup_temps_since 用：一次任务用完就把这段临时目录删掉。"""
    return len(_TEMP_DIRS)


def cleanup_temps_since(mark: int):
    """只清 mark 之后新建的临时目录（一个解压任务结束就清，不管成功还是失败）。"""
    mark = max(0, int(mark))
    while len(_TEMP_DIRS) > mark:
        _rm_temp(_TEMP_DIRS.pop())


def _stale_roots() -> List[str]:
    roots = [tempfile.gettempdir()]
    for letter in "CDEFGHIJKLMNOPQRSTUVWXYZ":
        p = os.path.join(f"{letter}:\\", _TEMP_SUBDIR)
        try:
            if os.path.isdir(p):
                roots.append(p)
        except Exception:
            pass
    return roots


def cleanup_stale_temps(hours: int = 24):
    """清别的实例/上次崩溃留下的临时目录。只动够老的，避免撞上正在用的。"""
    now = time.time()
    for tmp in _stale_roots():
        try:
            names = os.listdir(tmp)
        except Exception:
            continue
        for name in names:
            if not name.startswith(_TEMP_PREFIXES):
                continue
            p = os.path.join(tmp, name)
            try:
                if now - os.path.getmtime(p) > hours * 3600:
                    shutil.rmtree(p, ignore_errors=True)
            except Exception:
                pass

MAGIC_SIGS = [
    (b"PK\x03\x04", "zip"),
    (b"PK\x05\x06", "zip"),
    (b"PK\x07\x08", "zip"),
    (b"7z\xbc\xaf\x27\x1c", "7z"),
    (b"Rar!\x1a\x07\x00", "rar"),
    (b"Rar!\x1a\x07\x01\x00", "rar"),
]

# 常见「再套一层」的外壳格式（网盘分享为了防止在线解压常这么干）
SHELL_SIGS = [
    (b"\x04\x22\x4d\x18", "lz4"),        # LZ4 帧（新版）
    (b"\x02\x21\x4c\x18", "lz4legacy"),  # LZ4 旧版帧
    (b"\x28\xb5\x2f\xfd", "zstd"),       # Zstandard
    (b"\x1f\x8b", "gzip"),               # gzip
    (b"BZh", "bzip2"),                   # bzip2
    (b"\xfd7zXZ\x00", "xz"),             # xz
    (b"MSCF", "cab"),                    # Windows 压缩柜
]

SHELL_NAMES = {
    "lz4": "LZ4 压缩",
    "lz4legacy": "LZ4 压缩（旧格式）",
    "zstd": "Zstandard 压缩",
    "gzip": "gzip 压缩",
    "bzip2": "bzip2 压缩",
    "xz": "xz 压缩",
    "cab": "CAB 压缩柜",
}

LEVELS = {
    "仅储存": "-mx0",
    "快速压缩": "-mx3",
    "极限压缩（速度极慢）": "-mx9",
}

VOLUMES = {
    "不分卷": None,
    "100MB": "-v100m",
    "500MB": "-v500m",
    "1GB": "-v1g",
    "4GB": "-v4g",
    "10GB": "-v10g",
}


def volume_arg(volume_key: str):
    """固定档位直接映射；「自定义 200MB / 1.5GB / 512KB」转成 7z 参数。"""
    if not volume_key or volume_key == "不分卷":
        return None
    if volume_key in VOLUMES:
        return VOLUMES[volume_key]
    m = re.match(r"自定义\s*([0-9]+(?:\.[0-9]+)?)\s*(KB|MB|GB)", str(volume_key).strip().upper())
    if not m:
        return None
    number, unit = m.group(1), m.group(2)
    try:
        if float(number) <= 0:
            return None
    except ValueError:
        return None
    return f"-v{number}{unit[0].lower()}"

# 7z 返回码语义（本工具内部使用）
OK = 0
ERR_PASSWORD = 2
ERR_NOT_ARCHIVE = 3
ERR_NOT_FOUND = 4
ERR_MISSING_VOL = 5
ERR_CRC = 6
ERR_HEADER = 7
ERR_TRUNCATED = 8
ERR_CORRUPT = 9
ERR_OTHER = 10
ERR_CANCELLED = 11


class TaskCancelled(BaseException):
    """用户取消当前任务时抛出。继承 BaseException，避免被兜底的 except Exception 吞掉。"""


def remove_compress_outputs(out_file: str):
    """删掉一个压缩产物和同名的 7z 分卷（out.001 / out.002 …）。"""
    if not out_file:
        return
    d = os.path.dirname(os.path.abspath(out_file)) or "."
    base = os.path.basename(out_file)
    try:
        names = os.listdir(d)
    except OSError:
        names = [base]
    for name in names:
        if name == base or re.match(r"^" + re.escape(base) + r"\.\d{3}$", name):
            p = os.path.join(d, name)
            try:
                if os.path.isfile(p):
                    os.remove(p)
            except OSError:
                pass


# ---------------------------------------------------------------- 工具

def base_dir() -> str:
    """打包成单文件 exe 时，内置资源在 _MEIPASS 临时目录。"""
    if getattr(sys, "frozen", False):
        return getattr(sys, "_MEIPASS", os.path.dirname(sys.executable))
    return os.path.dirname(os.path.abspath(__file__))


def find_7z() -> Optional[str]:
    """优先用程序自带 bin/，其次系统 PATH。
    Windows 认 7z.exe；Linux/macOS 只认无后缀的 7z / 7zz，
    否则会把随包的 Windows 版误当成引擎，直接 Permission denied。"""
    here = base_dir()
    names = ("7z.exe", "7z") if os.name == "nt" else ("7z", "7zz")
    for base in (here, os.path.dirname(here)):
        for name in names:
            c = os.path.normpath(os.path.join(base, "bin", name))
            if os.path.isfile(c) and os.access(c, os.X_OK):
                return c
    for name in ("7z", "7z.exe", "7za", "7zz"):
        p = shutil.which(name)
        if p:
            return p
    return None


def _si():
    """Windows 下隐藏控制台窗口。"""
    if os.name == "nt":
        si = subprocess.STARTUPINFO()
        si.dwFlags |= subprocess.STARTF_USESHOWWINDOW
        return si
    return None


def run_7z(exe: str, args: List[str], timeout: int = 900) -> subprocess.CompletedProcess:
    """同步调用 7z；支持暂停和取消（取消时杀掉子进程并返回 -9）。"""
    cmd = [exe] + args
    kw = dict(stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if os.name == "nt":
        kw["creationflags"] = subprocess.CREATE_NO_WINDOW
        si = _si()
        if si is not None:
            kw["startupinfo"] = si
    try:
        p = subprocess.Popen(cmd, **kw)
    except Exception as e:
        return subprocess.CompletedProcess(cmd, -1, b"", str(e).encode("utf-8", "ignore"))
    PAUSE.attach(p)
    try:
        t0 = time.time()
        out = err = b""
        while True:
            try:
                out, err = p.communicate(timeout=0.15)
                break
            except subprocess.TimeoutExpired:
                if PAUSE.is_cancelled():
                    try:
                        p.kill()
                    except Exception:
                        pass
                    try:
                        out, err = p.communicate(timeout=5)
                    except Exception:
                        pass
                    return subprocess.CompletedProcess(cmd, -9, out or b"",
                                                       (err or b"") + b"\ncancelled")
                if time.time() - t0 > timeout:
                    try:
                        p.kill()
                    except Exception:
                        pass
                    try:
                        out, err = p.communicate(timeout=5)
                    except Exception:
                        pass
                    return subprocess.CompletedProcess(cmd, -9, out or b"",
                                                       (err or b"") + b"\ntimeout")
        return subprocess.CompletedProcess(cmd, p.returncode, out, err)
    finally:
        PAUSE.detach(p)


def locate_entry(seq, got: int):
    """seq = [(名字, 起点, 大小), ...]，按包内顺序排好。
    给「已经落盘多少字节」，算出当前是第几个文件、这个文件自己走到几成。"""
    if not seq:
        return 0, 0
    n = len(seq)
    idx = n - 1
    for i in range(n):
        start, size = seq[i][1], seq[i][2]
        if got <= start + size:
            idx = i
            break
    start, size = seq[idx][1], seq[idx][2]
    if size <= 0:
        return idx, 100
    pct = int(max(0, min(100, (got - start) * 100.0 / size)))
    return idx, pct


class DirProgress:
    """盯着目标目录的字节增长来算平滑进度。

    7z 自己的百分比一秒才刷一两档，看着像卡住；直接统计「已经落盘多少字节」
    更细腻，也正好符合「当前文件进度」的观感。
    """

    def __init__(self, root_dir: str, total_bytes: int, cb, baseline: int = 0,
                 interval: float = 0.05):
        self.root = root_dir
        self.total = max(1, int(total_bytes))
        self.cb = cb
        self.baseline = baseline
        self.interval = interval
        self._stop = False
        self._th = None

    def _size(self) -> int:
        total = 0
        for root_, _dirs, files in os.walk(self.root):
            for f in files:
                try:
                    total += os.path.getsize(os.path.join(root_, f))
                except OSError:
                    pass
        return total

    def _loop(self):
        while not self._stop:
            try:
                got = max(0, self._size() - self.baseline)
                pct = int(max(0, min(99, got * 100.0 / self.total)))
                try:
                    self.cb(pct, got)
                except TypeError:
                    self.cb(pct)
            except Exception:
                pass
            time.sleep(self.interval)

    def start(self):
        self._th = threading.Thread(target=self._loop, daemon=True)
        self._th.start()
        return self

    def stop(self, final_pct=None):
        self._stop = True
        if self._th is not None:
            self._th.join(timeout=1.0)
        if final_pct is not None:
            for args in ((final_pct, self.total), (final_pct,)):
                try:
                    self.cb(*args)
                    break
                except TypeError:
                    continue
                except Exception:
                    break


_PCT_RE = re.compile(rb"(\d{1,3})%")
# 7z -bsp1 的一行长这样：「 12% 34 - 路径\文件.txt」或「 12% + 路径」
_LINE_RE = re.compile(rb"^\s*(\d{1,3})%(?:\s+[\d+\-]+\s*-?)?\s*(.*)$", re.S)


def _set_process_paused(proc, paused: bool):
    """暂停/继续外部 7z 子进程：Windows 用 NtSuspendProcess，类 Unix 用 SIGSTOP/SIGCONT。"""
    try:
        if proc is None or proc.poll() is not None:
            return
        if os.name == "nt":
            import ctypes
            from ctypes import wintypes
            ntdll = ctypes.WinDLL("ntdll")
            fn = getattr(ntdll, "NtSuspendProcess" if paused else "NtResumeProcess")
            fn.argtypes = [wintypes.HANDLE]
            fn.restype = ctypes.c_long
            fn(wintypes.HANDLE(int(proc._handle)))
        else:
            os.kill(proc.pid, signal.SIGSTOP if paused else signal.SIGCONT)
    except Exception:
        pass


class PauseController:
    """全局暂停开关：所有正在跑的 7z 子进程一起挂起/恢复，Python 拷贝循环也能等这里。"""

    def __init__(self):
        self._paused = threading.Event()
        self._cancelled = threading.Event()
        self._lock = threading.Lock()
        self._procs = set()

    def is_paused(self) -> bool:
        return self._paused.is_set()

    def is_cancelled(self) -> bool:
        return self._cancelled.is_set()

    def check_cancelled(self):
        if self._cancelled.is_set():
            raise TaskCancelled()

    def begin_task(self):
        """开始新任务：清掉上一次的取消标记并恢复暂停状态。"""
        self._cancelled.clear()
        self._paused.clear()

    def clear_cancel(self):
        self._cancelled.clear()

    def cancel(self):
        """取消当前任务：恢复被挂起的子进程并立即杀掉，暂停等待也随之退出。"""
        self._cancelled.set()
        self._paused.clear()
        with self._lock:
            procs = list(self._procs)
        for p in procs:
            _set_process_paused(p, False)
        for p in procs:
            try:
                if p.poll() is None:
                    p.kill()
            except Exception:
                pass

    def pause(self):
        self._paused.set()
        with self._lock:
            procs = list(self._procs)
        for p in procs:
            _set_process_paused(p, True)

    def resume(self):
        self._paused.clear()
        with self._lock:
            procs = list(self._procs)
        for p in procs:
            _set_process_paused(p, False)

    def attach(self, proc):
        with self._lock:
            self._procs.add(proc)
        if self._paused.is_set():
            _set_process_paused(proc, True)

    def detach(self, proc):
        with self._lock:
            self._procs.discard(proc)

    def wait_if_paused(self):
        while self._paused.is_set():
            if self._cancelled.is_set():
                raise TaskCancelled()
            time.sleep(0.05)
        if self._cancelled.is_set():
            raise TaskCancelled()

    def nap(self, seconds: float):
        """可暂停、可取消的等待。"""
        end = time.time() + max(0.0, seconds)
        while True:
            self.wait_if_paused()
            left = end - time.time()
            if left <= 0:
                return
            time.sleep(min(0.05, left))


PAUSE = PauseController()


def _copy_stream_pause(fin, fout, chunk: int = 1024 * 1024):
    while True:
        PAUSE.wait_if_paused()
        buf = fin.read(chunk)
        if not buf:
            break
        fout.write(buf)


def run_7z_stream(exe: str, args: List[str], cb=None, timeout: int = 900):
    """带进度的 7z 调用。

    cb(percent:int, current:str) —— percent 是「这一个包」的解压/压缩进度，
    current 是 7z 顺便报出来的当前文件名（可能为空）。
    返回 (returncode, 合并后的日志文本)。
    """
    cmd = [exe] + args
    kw = dict(stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if os.name == "nt":
        kw["creationflags"] = subprocess.CREATE_NO_WINDOW
        si = _si()
        if si is not None:
            kw["startupinfo"] = si
    p = subprocess.Popen(cmd, **kw)
    PAUSE.attach(p)
    errs: List[bytes] = []

    def _drain():
        try:
            errs.append(p.stderr.read())
        except Exception:
            pass

    th = threading.Thread(target=_drain, daemon=True)
    th.start()

    buf = b""
    last_pct = -1
    last_name = ""
    t0 = time.time()
    timed_out = False
    try:
        while True:
            if PAUSE.is_cancelled():
                try:
                    p.kill()
                except Exception:
                    pass
                break
            if time.time() - t0 > timeout:
                timed_out = True
                p.kill()
                break
            chunk = p.stdout.read1(2048)
            if not chunk:
                break
            buf += chunk
            if len(buf) > 8192:
                buf = buf[-8192:]
            for seg in buf.replace(b"\r", b"\n").split(b"\n")[-4:]:
                m = _LINE_RE.match(seg.strip())
                if not m:
                    continue
                pct = int(m.group(1))
                name = m.group(2).decode("utf-8", "ignore").strip()
                name = re.sub(r"^[+\-]\s*", "", name).strip()
                if cb and (pct != last_pct or name != last_name):
                    last_pct, last_name = pct, name
                    try:
                        cb(pct, name)
                    except Exception:
                        pass
        p.wait()
    finally:
        th.join(timeout=2)
        PAUSE.detach(p)

    err = b"".join(errs).decode("utf-8", "ignore")
    if PAUSE.is_cancelled():
        return ERR_CANCELLED, err + "\ncancelled"
    if timed_out:
        return -9, err + "\ntimeout"
    return p.returncode, err


def read_head(path: str, n: int = 64) -> bytes:
    try:
        with open(path, "rb") as f:
            return f.read(n)
    except Exception:
        return b""


def sniff_format(path: str) -> Optional[str]:
    head = read_head(path)
    for sig, fmt in MAGIC_SIGS:
        if head.startswith(sig):
            return fmt
    return None


# ---------------------------------------------------------------- 视频等数据后面藏压缩包

VIDEO_EXTS = (
    ".mp4", ".mkv", ".avi", ".mov", ".wmv", ".flv", ".webm", ".ts", ".m4v",
    ".mpg", ".mpeg", ".rmvb", ".rm", ".3gp", ".m2ts", ".vob", ".ogv",
)


def _zip_eocd_info(path: str) -> Optional[tuple]:
    """找一个「前面拼了别的东西」的 ZIP 的准确范围 (prefix, end)。
    ZIP 的结束记录在文件尾部；普通 ZIP 的 prefix 会是 0。
    找不到、损坏或 ZIP64 特例都返回 None，绝不猜。"""
    try:
        size = os.path.getsize(path)
        if size < 22:
            return None
        # EOCD 最长 22 + 65535，再留 1MB 容忍尾部追加的杂数据
        tail_len = min(size, 22 + 65535 + 1024 * 1024)
        with open(path, "rb") as f:
            f.seek(size - tail_len)
            tail = f.read(tail_len)
        pos = tail.rfind(b"PK\x05\x06")
        with open(path, "rb") as f:
            while pos != -1:
                if pos + 22 <= len(tail):
                    try:
                        fields = struct.unpack("<4s4H2LH", tail[pos:pos + 22])
                    except struct.error:
                        fields = None
                    if fields:
                        _sig, _disk, _cd_disk, _n_disk, n_total, cd_size, cd_offset, comment_len = fields
                        if (cd_size == 0xFFFFFFFF or cd_offset == 0xFFFFFFFF
                                or n_total == 0xFFFF):
                            pos = tail.rfind(b"PK\x05\x06", 0, pos)
                            continue
                        eocd_abs = size - tail_len + pos
                        end_abs = eocd_abs + 22 + comment_len
                        if end_abs <= size:
                            prefix = eocd_abs - cd_size - cd_offset
                            if 0 < prefix < eocd_abs and prefix + cd_size <= eocd_abs:
                                cd_abs = prefix + cd_offset
                                try:
                                    f.seek(cd_abs)
                                    cd_sig = f.read(4) if n_total else b"PK\x01\x02"
                                    f.seek(prefix)
                                    local_sig = f.read(4)
                                except OSError:
                                    cd_sig = local_sig = b""
                                if (cd_sig == b"PK\x01\x02"
                                        and local_sig in (b"PK\x03\x04", b"PK\x05\x06", b"PK\x07\x08")):
                                    return prefix, end_abs
                pos = tail.rfind(b"PK\x05\x06", 0, pos)
    except Exception:
        return None
    return None


def embedded_zip_info(path: str) -> Optional[tuple]:
    """如果是「视频/其他数据 + ZIP」且 ZIP 前有真实前缀，返回 (prefix, end)。"""
    return _zip_eocd_info(path)


def _copy_range_pause(src: str, start: int, end: int, dst: str):
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    with open(src, "rb") as fin, open(dst, "wb") as fout:
        fin.seek(start)
        left = end - start
        while left > 0:
            PAUSE.wait_if_paused()
            PAUSE.check_cancelled()
            buf = fin.read(min(1024 * 1024, left))
            if not buf:
                break
            fout.write(buf)
            left -= len(buf)


def carve_embedded_zip(path: str, dest: Optional[str] = None) -> Optional[tuple]:
    """把 ZIP 前面的视频等前缀切掉，只把真正的 ZIP 段复制到临时 .zip。
    返回 (临时文件路径, 前缀字节数)，不是内嵌 ZIP 返回 None。"""
    info = embedded_zip_info(path)
    if not info:
        return None
    prefix, end_abs = info
    try:
        tmpdir = _mk_temp("p7emb_", dest)
        safe = re.sub(r'[\\/:*?"<>|]+', "_", os.path.basename(path)) or "embedded"
        tmp = os.path.join(tmpdir, safe + ".zip")
        _copy_range_pause(path, prefix, end_abs, tmp)
        return tmp, prefix
    except TaskCancelled:
        raise
    except Exception:
        return None


def carve_embedded_archive(path: str, dest: Optional[str] = None) -> Optional[tuple]:
    """内嵌压缩包提取：优先 ZIP（视频伪装最常见），其次 7z / RAR 签名。
    返回 (临时文件路径, 格式, 前缀字节数) 或 None。"""
    z = carve_embedded_zip(path, dest)
    if z:
        return z[0], "zip", z[1]
    # 7z / RAR 前面塞大量垃圾：扫描签名（只做失败后的兜底）
    sigs = ((b"7z\xbc\xaf\x27\x1c", "7z"),
            (b"Rar!\x1a\x07\x01\x00", "rar"), (b"Rar!\x1a\x07\x00", "rar"))
    try:
        size = os.path.getsize(path)
        if size < 64:
            return None
        chunk_sz = 4 * 1024 * 1024
        overlap = 16
        found = None
        with open(path, "rb") as f:
            offset = 0
            prev = b""
            while offset < size and found is None:
                PAUSE.wait_if_paused()
                PAUSE.check_cancelled()
                data = f.read(chunk_sz)
                if not data:
                    break
                buf = prev + data
                base = offset - len(prev)
                for sig, fmt in sigs:
                    idx = buf.find(sig)
                    while idx != -1:
                        abs_off = base + idx
                        if abs_off > 0:
                            if fmt == "7z" and abs_off + 32 <= size:
                                try:
                                    with open(path, "rb") as fh:
                                        fh.seek(abs_off)
                                        hdr = fh.read(32)
                                    _sz, _off = struct.unpack_from("<QQ", hdr, 12)
                                    end_abs = abs_off + 32 + _off + _sz
                                    if abs_off < end_abs <= size:
                                        found = (abs_off, end_abs, fmt)
                                        break
                                except Exception:
                                    pass
                            else:
                                found = (abs_off, size, fmt)
                                break
                        idx = buf.find(sig, idx + 1)
                prev = buf[-overlap:]
                offset += len(data)
        if not found:
            return None
        start, end_abs, fmt = found
        tmpdir = _mk_temp("p7emb_", dest)
        safe = re.sub(r'[\\/:*?"<>|]+', "_", os.path.basename(path)) or "embedded"
        tmp = os.path.join(tmpdir, safe + "." + fmt)
        _copy_range_pause(path, start, end_abs, tmp)
        return tmp, fmt, start
    except TaskCancelled:
        raise
    except Exception:
        return None


def is_embedded_archive(path: str) -> bool:
    try:
        return embedded_zip_info(path) is not None
    except Exception:
        return False


def detect_shell(path: str) -> Optional[str]:
    """识别外层是不是常见压缩壳（网盘分享常用这招防止在线解压）"""
    head = read_head(path, 8)
    for sig, name in SHELL_SIGS:
        if head.startswith(sig):
            return name
    return None


def is_archive_like(path: str) -> bool:
    """文件头是不是能识别的压缩格式（含 bz2/gz/xz/lz4/zstd/cab 等外壳）。"""
    head = read_head(path)
    for sig, _fmt in MAGIC_SIGS:
        if head.startswith(sig):
            return True
    for sig, _name in SHELL_SIGS:
        if head.startswith(sig):
            return True
    return False


def unwrap_shell(path: str, shell: str, outdir: str) -> Optional[str]:
    """把外壳解掉，返回解出来的文件路径；解不开返回 None"""
    out = os.path.join(outdir, os.path.basename(path))
    for suf in (".lz4", ".zst", ".zstd", ".gz", ".gzip", ".bz2", ".xz",
                ".lzma", ".cab", ".tar"):
        if out.lower().endswith(suf):
            out = out[: -len(suf)]
            break
    if os.path.basename(out) == os.path.basename(path):
        out = out + ".inner"
    try:
        if shell in ("lz4", "lz4legacy"):
            import lz4.frame
            with lz4.frame.open(path, "rb") as fin, open(out, "wb") as fout:
                _copy_stream_pause(fin, fout)
        elif shell == "zstd":
            import zstandard
            with open(path, "rb") as fi, open(out, "wb") as fo:
                zstandard.ZstdDecompressor().copy_stream(fi, fo)
        elif shell == "gzip":
            import gzip
            with gzip.open(path, "rb") as fin, open(out, "wb") as fout:
                _copy_stream_pause(fin, fout)
        elif shell == "bzip2":
            import bz2
            with bz2.open(path, "rb") as fin, open(out, "wb") as fout:
                _copy_stream_pause(fin, fout)
        elif shell == "xz":
            import lzma
            with lzma.open(path, "rb") as fin, open(out, "wb") as fout:
                _copy_stream_pause(fin, fout)
        else:
            return None
    except Exception:
        try:
            if os.path.exists(out):
                os.remove(out)
        except Exception:
            pass
        return None
    try:
        if os.path.getsize(out) > 0:
            return out
    except Exception:
        return None
    return None


def parse_7z_body(stderr: str) -> int:
    """把 7z 的报错文本翻译成内部错误码（照抄 BrutalityExtractor 的判定思路）。"""
    s = stderr or ""
    if re.search(r"Wrong password", s):
        return ERR_PASSWORD
    if re.search(r"(Can\s*not|Cannot)\s+open.*as archive|Is not archive|不支持的压缩", s, re.I):
        return ERR_NOT_ARCHIVE
    if re.search(r"系统找不到指定的|Cannot find|No such file", s):
        return ERR_NOT_FOUND
    if re.search(r"Missing volume", s):
        return ERR_MISSING_VOL
    if re.search(r"CRC Failed|CRC Error|Data Error", s):
        return ERR_CRC
    if re.search(r"Headers Error", s):
        return ERR_HEADER
    if re.search(r"Unexpected end of archive", s):
        return ERR_TRUNCATED
    return ERR_OTHER


# ---------------------------------------------------------------- 条目

@dataclass
class Entry:
    path: str
    is_dir: bool
    size: int = 0
    packed: int = 0
    crc: str = ""
    encrypted: bool = False
    method: str = ""
    modified: str = ""

    @property
    def name(self) -> str:
        return self.path.rstrip("/").split("/")[-1]


def parse_slt(text: str) -> List[Entry]:
    """解析 7z l -slt 输出。"""
    entries: List[Entry] = []
    block: Dict[str, str] = {}

    def flush():
        if not block.get("Path"):
            block.clear()
            return
        # 归档自身头信息块带 Type 字段，文件条目没有，直接跳过
        if "Type" in block:
            block.clear()
            return
        p = block.get("Path", "")
        is_dir = block.get("Folder", "") == "+" or block.get("Attributes", "").startswith("D") or p.endswith("/")
        entries.append(Entry(
            path=p,
            is_dir=is_dir,
            size=int(block.get("Size", "0") or 0),
            packed=int(block.get("Packed Size", "0") or 0),
            crc=block.get("CRC", ""),
            encrypted=(block.get("Encrypted", "") == "+"),
            method=block.get("Method", ""),
            modified=block.get("Modified", ""),
        ))
        block.clear()

    for line in text.splitlines():
        if line.strip() == "":
            flush()
            continue
        if " = " in line:
            k, v = line.split(" = ", 1)
            block[k.strip()] = v.strip()
    flush()

    # 去掉归档自身那一条与重复项
    out = []
    seen = set()
    for e in entries:
        if e.path in seen:
            continue
        seen.add(e.path)
        out.append(e)
    return out


# ---------------------------------------------------------------- ZIP 快速校验

_ZIP_PY_METHODS = (0, 8, 12, 14)   # Python zipfile 自己能解的压缩方式：存储 / deflate / bzip2 / lzma


def _zip_aes_strength(info) -> Optional[int]:
    """从 ZIP 条目的扩展字段 0x9901 里读 WinZip AES 强度：1=AES-128, 2=AES-192, 3=AES-256。"""
    ex = info.extra or b""
    i = 0
    while i + 4 <= len(ex):
        hid = ex[i] | (ex[i + 1] << 8)
        ln = ex[i + 2] | (ex[i + 3] << 8)
        if hid == 0x9901 and ln >= 7 and i + 4 + ln <= len(ex):
            return ex[i + 8]      # 数据段：版本(2) + "AE"(2) + 强度(1) + 实际压缩方式(2)
        if ln <= 0:
            break
        i += 4 + ln
    return None


def _make_zip_checker(archive: str):
    """造一个「进程内秒验 ZIP 密码」的函数 check(pwd) -> bool；不是 ZIP / 校验不了返回 None。
    支持 ZipCrypto（标准库 zipfile）和 WinZip AES（PBKDF2-HMAC-SHA1 1000 轮 + 2 字节校验值）。
    密码本里上千条候选时，走这里 1 秒内就能筛完，不用每条都启动一次 7z。"""
    try:
        fh = open(archive, "rb")
        zf = zipfile.ZipFile(fh)
        infos = zf.infolist()
    except Exception:
        return None
    enc = [i for i in infos if (i.flag_bits & 0x1) and i.file_size > 0 and not i.is_dir()]
    if not enc:
        return None
    info = min(enc, key=lambda i: i.file_size or 0)

    if info.compress_type == 99:          # WinZip AES
        key_len = {1: 16, 2: 24, 3: 32}.get(_zip_aes_strength(info))
        if not key_len:
            return None
        salt_len = key_len // 2
        try:
            fh.seek(info.header_offset)
            hdr = fh.read(30)
            if len(hdr) < 30 or hdr[:4] != b"PK\x03\x04":
                return None
            fn_len, ex_len = struct.unpack("<HH", hdr[26:30])
            fh.seek(info.header_offset + 30 + fn_len + ex_len)
            blob = fh.read(salt_len + 2)
        except Exception:
            return None
        if len(blob) != salt_len + 2:
            return None
        salt, ver = blob[:salt_len], blob[salt_len:]

        def check_aes(pwd: str) -> bool:
            try:
                dk = hashlib.pbkdf2_hmac("sha1", pwd.encode("utf-8"), salt, 1000,
                                         2 * key_len + 2)
            except Exception:
                return False
            return dk[-2:] == ver

        return check_aes

    if info.compress_type not in _ZIP_PY_METHODS:
        return None

    def check_zipcrypto(pwd: str) -> bool:
        try:
            zf.setpassword(pwd.encode("utf-8"))
            with zf.open(info) as f:
                if not f.read(1):
                    return False
        except Exception:
            return False
        # ZipCrypto 的校验位只有 1 字节，286 次里会有一次撞车（1/256）。
        # 撞车时 7z 会吐出一小段乱码再报 CRC 错，所以要用 Python 再严格核实一次：
        # 读完整个探针条目，让 zipfile 自己核对 CRC32；条目太大就多读一截，
        # Deflate/Bzip2 的乱码基本当场报错。
        try:
            size = info.file_size or 0
            with zf.open(info) as f2:
                if size <= 32 * 1024 * 1024:
                    f2.read()
                else:
                    f2.read(256 * 1024)
            return True
        except Exception:
            return False

    return check_zipcrypto


# ---------------------------------------------------------------- 引擎

class SevenZip:
    def __init__(self, exe: Optional[str] = None):
        self.exe = exe or find_7z()

    # ---------- 基础 ----------
    def available(self) -> bool:
        return bool(self.exe) and os.path.isfile(self.exe)

    def list_entries(self, archive: str, password: str = "") -> (int, List[Entry], str):
        """返回 (code, entries, stderr)

        关键放宽：7z 对「前面塞了垃圾 / 外面套了壳」的文件常能扫描出内部条目，
        但同时返回非 0（Headers Error 之类）。只要它确实列出了内容，就当能打开，
        不能因为返回码非 0 把结果整份丢掉。
        """
        PAUSE.check_cancelled()
        r = run_7z(self.exe, ["l", "-slt", "-sccUTF-8", f"-p{password}", "--", archive])
        PAUSE.check_cancelled()
        out = r.stdout.decode("utf-8", "ignore")
        err = r.stderr.decode("utf-8", "ignore") + out
        entries = parse_slt(out)
        if r.returncode == 0:
            return OK, entries, err
        if entries:
            return OK, entries, err
        return parse_7z_body(err), [], err

    def test(self, archive: str, password: str = "", items=None) -> (int, str):
        """整包（或指定条目）校验，成功判据只看返回码 0。"""
        PAUSE.check_cancelled()
        args = ["t", "-sccUTF-8", f"-p{password}", "-y", "--", archive]
        if items:
            args += list(items)
        r = run_7z(self.exe, args)
        PAUSE.check_cancelled()
        err = (r.stderr + b"\n" + r.stdout).decode("utf-8", "ignore")
        if r.returncode == 0:
            return OK, err
        return parse_7z_body(err), err

    # ---------- 校验：解压产物与包内清单是否一致 ----------
    @staticmethod
    def crc32_file(path: str) -> Optional[int]:
        """算文件的 CRC32；读不动返回 None。"""
        crc = 0
        try:
            with open(path, "rb") as f:
                while True:
                    PAUSE.wait_if_paused()
                    buf = f.read(1024 * 1024)
                    if not buf:
                        break
                    crc = zlib.crc32(buf, crc)
        except Exception:
            return None
        return crc & 0xFFFFFFFF

    def verify_extracted(self, archive: str, base_dir: str, items=None,
                         password: str = "", progress=None) -> (bool, str):
        """解压后校验：按包内清单逐条比对落盘文件的「大小 + CRC32」。
        items 为 None 表示整包校验，否则只校验这些条目路径（前缀匹配）。
        返回 (是否全部通过, 汇总文本)。
        """
        PAUSE.check_cancelled()
        code, ents, err = self.list_entries(archive, password)
        if code != OK or not ents:
            return False, "读不到包内清单，无法校验：" + (err or "")[-160:]
        def clean_rel(x) -> str:
            x = str(x).replace("\\", "/")
            while x.startswith("./"):
                x = x[2:]
            return x.strip("/")

        sel = None
        if items:
            sel = []
            for i in items:
                s = clean_rel(i)
                if s.endswith("/*"):
                    s = s[:-2]
                elif s.endswith("*"):
                    s = s[:-1].rstrip("/")
                sel.append(s)
        ok_n = bad_n = nocrc_n = enc_n = 0
        problems = []
        matched_sel = False
        enc_any = any(getattr(e, "encrypted", False) for e in ents)
        is_rar = sniff_format(archive) == "rar"
        def in_sel(e) -> bool:
            if not sel:
                return True
            pn = clean_rel(e.path)
            return any(pn == s or pn.startswith(s + "/") for s in sel)
        if enc_any:
            # RAR5 加密条目：7z 在列表里报的那个 CRC 不是明文 CRC（拿正确密码
            # 解出来也对不上），逐条复算必然全红。改成让 7z 自己整包测试——
            # 它会解密、逐条验 CRC，返回码为 0 就说明包和解出来的内容都对。
            if progress:
                progress(0, "加密包整包测试中…")
            sel_paths = [e.path for e in ents if not e.is_dir and in_sel(e)]
            tc, tmsg = self.test(archive, password, sel_paths)
            if tc != OK:
                return False, ("加密包自检没通过（7z 整包测试报错）：\n"
                               + (tmsg or "")[-300:])
        for e in ents:
            PAUSE.check_cancelled()
            p = e.path.replace("\\", "/")
            pn = clean_rel(p)
            chosen = in_sel(e)
            if sel and chosen:
                matched_sel = True
            if not chosen or e.is_dir:
                continue
            local = os.path.join(base_dir, *[seg for seg in p.split("/") if seg and seg != "."])
            if not os.path.isfile(local):
                bad_n += 1
                problems.append(f"{pn}  缺失")
                continue
            try:
                sz = os.path.getsize(local)
            except Exception:
                bad_n += 1
                problems.append(f"{pn}  读不到")
                continue
            # 空文件（期望大小 0）也要比大小，不能因为 0 是假值就跳过
            if sz != e.size:
                bad_n += 1
                problems.append(f"{pn}  大小不符 {sz}/{e.size}")
                continue
            # RAR 加密条目上 7z 报的 CRC 不是明文 CRC（拿正确密码解出来也
            # 对不上），只有大小可信；这类条目在解压时 7z 已逐条验过 CRC，
            # 校验阶段就只比大小，免得整包报「全部不符」。其它格式（如 7z
            # 加密条目）只要列表给了明文 CRC，就继续逐条复算。
            if e.crc and not (e.encrypted and is_rar):
                got = self.crc32_file(local)
                if got is None:
                    bad_n += 1
                    problems.append(f"{pn}  读取失败")
                    continue
                if f"{got:08X}" != e.crc.strip().upper():
                    bad_n += 1
                    problems.append(f"{pn}  CRC 不符 {got:08X}/{e.crc}")
                    continue
            elif e.encrypted:
                enc_n += 1
            else:
                nocrc_n += 1
            ok_n += 1
            if progress:
                progress(ok_n + bad_n, pn)
        if sel and not matched_sel:
            return False, "选中的条目在包内清单里找不到，无法校验"
        total = ok_n + bad_n
        head = f"校验 {total} 个文件：通过 {ok_n}，失败 {bad_n}"
        if nocrc_n:
            head += f"（其中 {nocrc_n} 个包内没记 CRC，只比了大小）"
        if enc_n:
            head += (f"（另有 {enc_n} 个是加密条目，它们的 CRC 在包外没法复算，"
                     "逐条只比了大小；整包已由 7z 解密自检过）")
        if problems:
            head += "\n" + "\n".join(problems[:20])
            if len(problems) > 20:
                head += f"\n…另有 {len(problems) - 20} 条未列出"
        return (bad_n == 0), head

    # ---------- 浏览 + 选择性解压 ----------
    def verify_password(self, archive: str, password: str, probe: str,
                        limit: int = 4096) -> bool:
        """快速校验密码：只解 probe 这一个条目的开头一小段就掐断进程。
        比整包 test 快得多，大文件也不吃亏。
        判据：能读出数据 = 密码对；密码错时 7z 立刻报 Wrong password，一个字节都出不来。
        """
        PAUSE.check_cancelled()
        args = [self.exe, "x", "-so", "-sccUTF-8", f"-p{password}", "-y", "--", archive, probe]
        kw = dict(stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if os.name == "nt":
            kw["creationflags"] = subprocess.CREATE_NO_WINDOW
            si = _si()
            if si is not None:
                kw["startupinfo"] = si
        try:
            p = subprocess.Popen(args, **kw)
        except Exception:
            return False
        PAUSE.attach(p)
        try:
            got = b""
            try:
                got = p.stdout.read(limit)
            except Exception:
                pass
            PAUSE.check_cancelled()
            # 读到数据不一定就是密码对：ZipCrypto 校验位只有 1 字节，撞车时 7z 会吐出
            # 一小段乱码再报 CRC Failed 退出（返回码 2）。所以要看 7z 自己的结局：
            #   · 进程已经退出 → 返回码 0 才算命中；
            #   · 还在吐数据（大文件没吐完，读满 limit）→ 掐断进程，算命中。
            rc = p.poll()
            if rc is None and len(got) < limit:
                try:
                    rc = p.wait(timeout=0.3)
                except Exception:
                    rc = None
            if rc is None:
                try:
                    p.terminate()
                except Exception:
                    pass
                try:
                    p.wait(timeout=5)
                except Exception:
                    try:
                        p.kill()
                    except Exception:
                        pass
                return len(got) >= limit
            return rc == 0 and len(got) > 0
        finally:
            PAUSE.detach(p)

    # 打开 / 浏览阶段最多拿前几条候选去验密码；密码本里塞了上千条简单密码后，
    # 剩下的留给「解压」阶段（那里有快速校验，不卡界面）
    OPEN_PWD_LIMIT = 24

    @staticmethod
    def _pick_probe(entries) -> Optional[str]:
        """从条目里挑一个加密文件当「试密码探针」：优先非空条目里体积最小的那个。"""
        enc = [e for e in entries
               if getattr(e, "encrypted", False) and not getattr(e, "is_dir", False)]
        if not enc:
            return None
        nonempty = [e for e in enc if (getattr(e, "size", 0) or 0) > 0]
        pick = min(nonempty or enc, key=lambda e: getattr(e, "size", 0) or 0)
        return pick.path or None

    def open_archive(self, archive: str, passwords: List[str]) -> (int, Optional[str], List[Entry], str):
        """
        打开并列出条目，期间自动轮询密码。
        返回 (code, matched_password, entries, message)

        注意 RAR5 的行为：文件名表是明文存的，内容才是 AES 加密的。
        所以「能列出条目」不代表「不用密码」，要靠每个条目的 Encrypted 标记判别。
        """
        code, entries, err = self.list_entries(archive, "")
        if code == OK:
            enc_entries = [e for e in entries if getattr(e, "encrypted", False)]
            if not enc_entries:
                return OK, "", entries, "无需密码"
            # 有加密条目：列目录不要密码，但解压要。
            # 拿密码本里最可能的那几条，对一个加密文件做「开头一点点」的快速校验。
            zip_check = _make_zip_checker(archive)
            probe = None if zip_check is not None else self._pick_probe(entries)
            for pwd in passwords[:self.OPEN_PWD_LIMIT]:
                if not pwd:
                    continue
                if zip_check is not None:
                    ok = zip_check(pwd)
                else:
                    ok = bool(probe) and self.verify_password(archive, pwd, probe)
                if ok:
                    return OK, pwd, entries, f"命中密码：{pwd}"
            return OK, "", entries, f"加密包（{len(enc_entries)} 项内容已加密），解压时需要密码"
        if code != ERR_PASSWORD:
            return code, None, [], err

        # 表头也加密：不输密码连目录都列不出来，只能逐条用 7z 试列目录。
        # 只试前面几条（常用的都排在前面），免得上千条候选把打开界面卡死。
        for pwd in passwords[:self.OPEN_PWD_LIMIT]:
            if not pwd:
                continue
            code, entries, err = self.list_entries(archive, pwd)
            if code == OK:
                return OK, pwd, entries, f"命中密码：{pwd}"
        return ERR_PASSWORD, None, [], "密码本里没有能直接匹配的密码"

    def extract(self, archive: str, out_dir: str, password: str = "",
                items: Optional[List[str]] = None, progress=None) -> (int, str):
        PAUSE.check_cancelled()
        norm_vol = normalize_polluted_volume(archive)
        if norm_vol:
            archive = norm_vol
        # 目标路径可能是：不存在 / 是已有目录 / 是个文件 / 所在盘没有 / 没权限
        try:
            os.makedirs(out_dir, exist_ok=True)
        except FileExistsError:
            return ERR_OTHER, f"「解压到」指向的是一个文件，不是文件夹：{out_dir}"
        except PermissionError:
            return ERR_OTHER, f"没有权限写这个目录：{out_dir}"
        except OSError as e:
            return ERR_OTHER, f"这个目录建不了：{out_dir}\n原因：{e}"
        if not os.path.isdir(out_dir):
            return ERR_OTHER, f"「解压到」不是一个目录：{out_dir}"
        # 先看分卷齐不齐，别等 7z 报一堆英文再猜
        missing = self.check_volumes(archive)
        if missing:
            return ERR_MISSING_VOL, f"分卷不全，少了这一卷：{missing}"
        # 记下解压前的状态不经济（输出目录可能是几十万文件的老库），
        # 失败回滚改成按包内清单逐条对，见 _rollback_partials
        snap = None
        start_ts = time.time()
        expected = None
        try:
            _c, _ents, _e = self.list_entries(archive, password)
            if _c == OK:
                expected = {(e.path or "").replace("\\", "/").lstrip("./"): int(e.size or 0)
                            for e in _ents if not e.is_dir}
        except Exception:
            expected = None
        args = ["x", "-aoa", "-bsp1", "-sccUTF-8", f"-o{out_dir}", f"-p{password}", "--", archive]
        if items:
            args += items
        rc, err = run_7z_stream(self.exe, args, cb=progress)
        if rc == ERR_CANCELLED or PAUSE.is_cancelled():
            removed = _rollback_partials(out_dir, snap, expected, start_ts)
            if removed:
                err = (err or "") + f"\n（已清理 {len(removed)} 个未完成的残留文件）"
            return ERR_CANCELLED, err
        if rc == 0:
            if progress:
                try:
                    progress(100, "")
                except Exception:
                    pass
            return OK, err
        removed = _rollback_partials(out_dir, snap, expected, start_ts)
        if removed:
            err = (err or "") + f"\n（已清理 {len(removed)} 个没解完整的残留文件）"
        return parse_7z_body(err), err

    def extract_with_passwords(self, archive: str, out_dir: str, passwords: List[str],
                               items: Optional[List[str]] = None,
                               progress=None, on_try=None) -> (int, Optional[str], str):
        """解压并轮询密码。

        先不输密码试一次；要密码时「先快速校验、命中才真正解压」：
          - ZIP：进程内校验（ZipCrypto / WinZip AES），上千条候选一秒内筛完；
          - 其它能列出目录的包：挑一个加密条目当探针，只解它开头几 KB；
          - 表头也加密、列不出目录的包：用 7z 逐个试列目录。
        on_try(i, total, pwd) 可选，用来给界面报轮询进度（不传密码原文也行）。
        """
        norm_vol = normalize_polluted_volume(archive)
        if norm_vol:
            archive = norm_vol
        code, msg = self.extract(archive, out_dir, "", items, progress)
        embedded_used = False
        if code not in (OK, ERR_PASSWORD, ERR_CANCELLED):
            emb = carve_embedded_archive(archive, out_dir)
            if emb:
                archive = emb[0]
                embedded_used = True
                code, msg = self.extract(archive, out_dir, "", items, progress)
        if code == ERR_CANCELLED:
            return ERR_CANCELLED, None, msg
        if code != ERR_PASSWORD:
            return code, "", msg
        cands = [p for p in passwords if p]
        if not cands:
            return ERR_PASSWORD, None, "密码本全部试完，没有匹配密码"

        zip_check = _make_zip_checker(archive)
        probe = None
        if zip_check is None:
            try:
                lc, ents, _ = self.list_entries(archive, "")
                if lc == OK:
                    probe = self._pick_probe(ents)
            except Exception:
                probe = None

        def try_real(pwd: str) -> (int, Optional[str], str):
            """快速校验说命中了才真正解一遍；误报（ZipCrypto 校验位撞了）就继续。"""
            PAUSE.check_cancelled()
            c2, msg2 = self.extract(archive, out_dir, pwd, items, progress)
            if c2 == OK:
                return OK, pwd, msg2
            if c2 == ERR_CANCELLED:
                return ERR_CANCELLED, None, msg2
            if c2 != ERR_PASSWORD:
                return c2, None, msg2
            return -1, None, msg2

        if zip_check is not None:
            for i, pwd in enumerate(cands):
                PAUSE.check_cancelled()
                if on_try is not None:
                    try:
                        on_try(i, len(cands), pwd)
                    except Exception:
                        pass
                if not zip_check(pwd):
                    continue
                r = try_real(pwd)
                if r[0] != -1:
                    return r
            return ERR_PASSWORD, None, "密码本全部试完，没有匹配密码"

        def check_cand(p: str) -> (int, str):
            """单条快速校验，返回 (code, err)：OK=密码对，ERR_PASSWORD=不对，其它=包有问题。"""
            PAUSE.check_cancelled()
            if probe:
                return (OK if self.verify_password(archive, p, probe) else ERR_PASSWORD), ""
            # 表头加密：列目录都列不出来，只能拿「能不能列出目录」验密码
            c2, _e2, e2 = self.list_entries(archive, p)
            return c2, e2

        def handle_check(pwd: str, c: int, err: str):
            """处理一条校验结果：通过就真解；误报或不对返回 None 继续下一条。"""
            PAUSE.check_cancelled()
            if c == ERR_CANCELLED:
                return ERR_CANCELLED, None, err
            if c not in (OK, ERR_PASSWORD):
                return c, None, err
            if c != OK:
                return None
            r = try_real(pwd)
            return r if r[0] != -1 else None

        if len(cands) > 16:
            # 非 ZIP 每条都要起一个 7z 进程（约 15~30ms）。候选上千条时开线程池并行，
            # 多核机器能快好几倍；按批走，批内仍按密码本顺序判定命中。
            workers = min(8, max(2, os.cpu_count() or 2))
            try:
                with ThreadPoolExecutor(max_workers=workers) as ex:
                    for base in range(0, len(cands), workers):
                        batch = cands[base:base + workers]
                        if on_try is not None:
                            try:
                                on_try(base, len(cands), batch[0])
                            except Exception:
                                pass
                        res = list(ex.map(check_cand, batch))
                        for j, (c, err) in enumerate(res):
                            r = handle_check(batch[j], c, err)
                            if r is not None:
                                return r
                return ERR_PASSWORD, None, "密码本全部试完，没有匹配密码"
            except Exception:
                pass    # 线程池出问题就退回下面单线程慢慢试

        for i, pwd in enumerate(cands):
            PAUSE.check_cancelled()
            if on_try is not None:
                try:
                    on_try(i, len(cands), pwd)
                except Exception:
                    pass
            c, err = check_cand(pwd)
            r = handle_check(pwd, c, err)
            if r is not None:
                return r
        return ERR_PASSWORD, None, "密码本全部试完，没有匹配密码"

    def unwrap_with_7z(self, path: str, outdir: str) -> Optional[str]:
        """用 7z 解一层「单流容器」（cab / tar / lzma / z 等），
        只有解出恰好一个文件时才认为是外壳，返回该文件路径，否则 None。"""
        try:
            os.makedirs(outdir, exist_ok=True)
            run_7z(self.exe, ["x", "-y", "-sccUTF-8", f"-o{outdir}", "--", path])
            PAUSE.check_cancelled()
        except TaskCancelled:
            raise
        except Exception:
            return None
        files = []
        for root_, _dirs, fs in os.walk(outdir):
            for f in fs:
                fp = os.path.join(root_, f)
                if os.path.isfile(fp):
                    files.append(fp)
        if len(files) == 1:
            return files[0]
        return None

    # ---------- 压缩 ----------
    def compress(self, sources: List[str], out_file: str, level_key: str,
                 volume_key: str = "不分卷", password: str = "",
                 threads: Optional[int] = None, fmt: str = "7z",
                 progress=None) -> (int, str):
        PAUSE.check_cancelled()
        if os.path.exists(out_file):
            try:
                os.remove(out_file)
            except Exception:
                pass
        args = ["a", f"-t{fmt}", LEVELS.get(level_key, "-mx3"), "-bsp1", "-sccUTF-8"]
        if threads and threads >= 1:
            args.append(f"-mmt={threads}")
        v = volume_arg(volume_key)
        if v:
            args.append(v)
        if password:
            args += [f"-p{password}", "-mhe=on"]  # 加密文件名
        args.append(out_file)
        args += sources
        rc, err = run_7z_stream(self.exe, args, cb=progress)
        if rc == ERR_CANCELLED or PAUSE.is_cancelled():
            remove_compress_outputs(out_file)
            return ERR_CANCELLED, err
        if rc == 0:
            if progress:
                try:
                    progress(100, "")
                except Exception:
                    pass
            return OK, err
        return parse_7z_body(err), err

    # ---------- 伪装识别 + 改名重试 ----------
    def smart_open(self, archive: str, passwords: List[str], dest: Optional[str] = None) -> Dict:
        """
        小白化入口：原样试 → 剥外壳 → 改名重试 → 说人话的失败说明。
        dest 是目的地（解压输出目录），给了就把中间文件放在目的地盘，没给就放系统临时目录。
        返回 {code, mode, real_format, matched_password, entries, archive_used, message, shell}
        """
        result = {"code": ERR_NOT_ARCHIVE, "mode": "", "real_format": None,
                  "matched_password": None, "entries": [], "archive_used": archive,
                  "message": "", "shell": None, "encrypted": False,
                  "volume_renamed": False}
        PAUSE.check_cancelled()
        # 0. 插字分卷（OP452.7z.删除汉字部分001）：先自动整理成标准分卷名
        norm_vol = normalize_polluted_volume(archive)
        if norm_vol:
            archive = norm_vol
            result["archive_used"] = archive
            result["volume_renamed"] = True
        msg = ""

        # 1. 递归剥壳：一直剥到出现 zip/7z/rar 为止（最多 5 层）
        shell_chain = []
        shell_keys = []
        inner = archive
        for _ in range(5):
            PAUSE.check_cancelled()
            if sniff_format(inner) or embedded_zip_info(inner):
                break  # 已经是目标格式，或视频后面藏着 ZIP，直接交给后面的内嵌提取
            # 1a. Python 库可解的外壳：lz4 / zstd / gzip / bzip2 / xz
            shell = detect_shell(inner)
            if shell == "cab":
                break  # CAB 本身就能让 7z 直接列目录/解压，别把它当单文件壳拆掉
            if shell:
                tmpdir = _mk_temp("p7shell_", dest)
                nxt = unwrap_shell(inner, shell, tmpdir)
                if nxt and os.path.abspath(nxt) != os.path.abspath(inner):
                    shell_chain.append(SHELL_NAMES.get(shell, shell))
                    shell_keys.append(shell)
                    inner = nxt
                    continue
                # 解不动就往下走 7z 兜底
            # 1b. 7z 原生能解的单流容器：cab / tar / lzma / z
            ext = os.path.splitext(inner)[1].lower()
            if ext == ".tar":
                break  # tar 自身就有完整目录，交给 7z 列目录/解压，不拆里面的单文件
            tmpdir = _mk_temp("p7wrap_", dest)
            nxt = self.unwrap_with_7z(inner, tmpdir)
            if nxt and os.path.abspath(nxt) != os.path.abspath(inner):
                shell_chain.append(ext or "未知容器")
                shell_keys.append(ext.lstrip(".") or "7zwrap")
                inner = nxt
                continue
            break

        if shell_chain and inner != archive:
            result["shell"] = shell_chain[-1]
            inner_fmt = sniff_format(inner)
            if not inner_fmt and inner.lower().endswith(".tar"):
                inner_fmt = "tar"
            code1, pwd1, entries1, msg1 = self.open_archive(inner, passwords)
            if code1 == OK:
                names = " + ".join(shell_chain)
                result.update(code=OK, mode="unwrapped", real_format=inner_fmt,
                              matched_password=pwd1, entries=entries1, archive_used=inner,
                              encrypted=any(getattr(e, "encrypted", False) for e in entries1),
                              message=f"已剥开 {names} 外壳，里面是 {inner_fmt or '压缩包'}")
                return result
            if code1 == ERR_PASSWORD:
                result.update(code=ERR_PASSWORD, mode="unwrapped", real_format=inner_fmt,
                              archive_used=inner,
                              message=("已剥开外壳，里面是个加密包，"
                                       "连文件名（表头）都被加密了，列不出内容。\n"
                                       "解压时会拿密码本里的密码继续挨个试，都不行再让你输入。"))
                return result
            if not inner_fmt:
                # 剥出来的是普通文件，不是 zip/7z/rar：单文件压缩（如 xxx.bz2）也要能解
                try:
                    inner_size = os.path.getsize(inner)
                except OSError:
                    inner_size = 0
                if inner_size > 0:
                    inner_name = os.path.basename(inner) or "解压文件"
                    entries1 = [Entry(inner_name, False, inner_size)]
                    # bz2/gz/xz 7z 可以直接解原文件；其它外壳把已剥出的单文件打成一个
                    # 临时 stored zip，让后续浏览、解压、校验走统一流程。
                    if len(shell_keys) == 1 and shell_keys[0] in ("bzip2", "gzip", "xz"):
                        used_path = archive
                    else:
                        tmpdir = _mk_temp("p7shell_", dest)
                        used_path = os.path.join(tmpdir, inner_name + ".zip")
                        with zipfile.ZipFile(used_path, "w", zipfile.ZIP_STORED) as zf:
                            zf.write(inner, arcname=inner_name)
                    names = " + ".join(shell_chain)
                    result.update(code=OK, mode="unwrapped",
                                  real_format=shell_keys[-1] if shell_keys else None,
                                  matched_password=None, entries=entries1,
                                  archive_used=used_path, encrypted=False,
                                  message=f"已剥开 {names} 外壳，里面是单个文件 {inner_name}")
                    return result
                names = " + ".join(shell_chain)
                result["message"] = (
                    f"这是 {names} 文件，壳已经剥开了。\n"
                    f"但里面装的是单个文件（{os.path.basename(inner)}），"
                    "不是 zip/7z/rar 压缩包，所以这里没有“包内内容”可浏览。\n"
                    "这种单文件压缩直接用系统的解压工具解出即可。"
                )
                return result
            msg = msg1 or msg

        # 2a. 视频/其他数据后面藏了 ZIP：先切掉前缀再读（比让 7z 自己扫整段视频快得多）
        emb_tried_zip = False
        emb = carve_embedded_zip(archive, dest)
        if emb:
            emb_tried_zip = True
            tmp_emb, emb_off = emb
            emb_fmt = "zip"
            code_e, pwd_e, entries_e, msg_e = self.open_archive(tmp_emb, passwords)
            if code_e == OK:
                result.update(code=OK, mode="embedded", real_format=emb_fmt,
                              matched_password=pwd_e, entries=entries_e,
                              archive_used=tmp_emb,
                              encrypted=any(getattr(e, "encrypted", False) for e in entries_e),
                              message=f"发现文件里内嵌了 {emb_fmt} 压缩包（前面有 {emb_off} 字节多余数据），已切出来直接读取")
                return result
            if code_e == ERR_PASSWORD:
                result.update(code=ERR_PASSWORD, mode="embedded", real_format=emb_fmt,
                              archive_used=tmp_emb,
                              message=("这个文件前面是视频/其他数据，后面藏着一个加密压缩包"
                                       "（连文件名都被加密了）。点「全解」会拿密码本继续试，"
                                       "都不行再让你输入。"))
                return result

        # 2. 原样试（7z 自带扫描，能吃到「前面塞了垃圾」的文件）
        code, pwd, entries, msg2 = self.open_archive(archive, passwords)
        if code == OK:
            result.update(code=OK, mode="direct", real_format=sniff_format(archive),
                          matched_password=pwd, entries=entries,
                          encrypted=any(getattr(e, "encrypted", False) for e in entries),
                          message="直接解压：格式正确")
            return result
        if code in (ERR_CRC, ERR_TRUNCATED, ERR_CORRUPT, ERR_MISSING_VOL):
            result.update(code=code, mode="direct", message=msg2)
            return result
        if code == ERR_PASSWORD:
            # 表头加密：7z/rar 都可能把文件名表一起加密，一条都列不出来。
            # 这不是「不是压缩包」，而是「要密码才能看里面有什么」。
            result.update(code=ERR_PASSWORD, mode="direct",
                          real_format=sniff_format(archive),
                          message=("这是个加密包，连文件名（表头）都被加密了，所以列不出内容。\n"
                                   "点「全解」会拿密码本里的密码挨个试，都不行再让你输入。"))
            return result

        # 2b. 7z / RAR 签名被藏在长前缀后面：直接读失败后再扫描切出来
        emb = None if emb_tried_zip else carve_embedded_archive(archive, dest)
        if emb:
            tmp_emb, emb_fmt, emb_off = emb
            code_e, pwd_e, entries_e, msg_e = self.open_archive(tmp_emb, passwords)
            if code_e == OK:
                result.update(code=OK, mode="embedded", real_format=emb_fmt,
                              matched_password=pwd_e, entries=entries_e,
                              archive_used=tmp_emb,
                              encrypted=any(getattr(e, "encrypted", False) for e in entries_e),
                              message=f"发现文件里内嵌了 {emb_fmt} 压缩包（前面有 {emb_off} 字节多余数据），已切出来直接读取")
                return result
            if code_e == ERR_PASSWORD:
                result.update(code=ERR_PASSWORD, mode="embedded", real_format=emb_fmt,
                              archive_used=tmp_emb,
                              message=("这个文件前面是视频/其他数据，后面藏着一个加密压缩包"
                                       "（连文件名都被加密了）。点「全解」会拿密码本继续试，"
                                       "都不行再让你输入。"))
                return result
            if emb_fmt == "zip":
                msg = msg_e or msg

        # 3. 文件头识别 + 改名重试（用临时副本，不动原文件）
        fmt = sniff_format(archive)
        if fmt and not result["real_format"]:
            result["real_format"] = fmt
        tmpdir = _mk_temp("p7sniff_", dest)
        locked = None
        for ext in ("zip", "7z", "rar"):
            tmp = os.path.join(tmpdir, os.path.basename(archive) + "." + ext)
            try:
                shutil.copy2(archive, tmp)
            except Exception:
                continue
            code3, pwd3, entries3, msg3 = self.open_archive(tmp, passwords)
            if code3 == OK:
                result.update(code=OK, mode="renamed", real_format=ext,
                              matched_password=pwd3, entries=entries3,
                              encrypted=any(getattr(e, "encrypted", False) for e in entries3),
                              archive_used=tmp, message=f"改名 .{ext} 后成功")
                return result
            if code3 == ERR_PASSWORD:
                locked = (tmp, ext)

        if locked:
            # 改名后认出来了，但表头加密、密码本没命中
            result.update(code=ERR_PASSWORD, mode="renamed", real_format=locked[1],
                          archive_used=locked[0],
                          message=("认出来了，它其实是个 ." + locked[1] +
                                   " 加密包（表头也加密）。点「全解」会拿密码本里的密码挨个试，"
                                   "都不行再让你输入。"))
            return result

        # 4. 全部失败 → 给能看懂的说明
        result["message"] = self._explain_failure(archive, result["shell"], msg)
        return result

    def _explain_failure(self, archive: str, shell: Optional[str], last_msg: str) -> str:
        """把失败原因整理成人话，不再直接甩 7z 原始日志"""
        lines = ["这个文件解不开。我已经按下面的顺序全试过：", ""]
        lines.append("  1) 直接按它现在的名字读")
        lines.append("  2) 按文件头判断它真实是什么格式")
        if shell:
            lines.append(f"  3) 发现外面套了 {SHELL_NAMES.get(shell, shell)} 壳，剥壳后重试")
        else:
            lines.append("  3) 复制一份，分别改名成 .zip / .7z / .rar，各试一次")
        lines.append("  4) 用密码本里的密码逐个尝试")
        lines.append("")
        if shell:
            lines.append(f"结论：它确实是 {SHELL_NAMES.get(shell, shell)} 文件，壳也剥开了，")
            lines.append("      但里面装的东西不是 zip/7z/rar，或者已经损坏。")
        else:
            lines.append("结论：它的内容既不是 zip、也不是 7z、也不是 rar，")
            lines.append("      或者文件在下载时就没下完整。")

        hint = ""
        for line in (last_msg or "").splitlines():
            if re.search(r"(Can\s*not|Cannot)\s+open|Is not archive|Wrong password|"
                         r"Data Error|Headers Error|Unexpected end|CRC Failed", line, re.I):
                hint = line.strip()
                break
        if hint:
            lines.append("")
            lines.append(f"技术细节：{hint}")
        return "\n".join(lines)

    # ---------- 分卷检查 ----------
    def check_volumes(self, archive: str) -> Optional[str]:
        """检查分卷是否齐全，缺哪个就返回哪个。"""
        base = os.path.basename(archive)
        d = os.path.dirname(os.path.abspath(archive))
        m = re.search(r"\.(\d{3})$", base)
        if m:
            stem = base[: m.start()]
            idx = int(m.group(1))
            nums = []
            for f in os.listdir(d):
                mm = re.match(re.escape(stem) + r"\.(\d{3})$", f)
                if mm:
                    nums.append(int(mm.group(1)))
            if not nums:
                return None
            top = max(nums)
            for i in range(1, top + 1):
                p = os.path.join(d, f"{stem}.{i:03d}")
                if not os.path.exists(p):
                    return os.path.basename(p)
        return None


# ---------------------------------------------------------------- 递归解到底

_VOL_PART_RE = re.compile(r"^(?P<stem>.+)\.part(?P<num>\d+)\.rar$", re.I)
_VOL_NUM_FULL_RE = re.compile(r"^(?P<stem>.+\.(?:7z|zip|rar))\.(?P<num>\d{3})$", re.I)
_VOL_NUM_RE = re.compile(r"^(?P<stem>.+)\.(?:7z|zip|rar)\.(?P<num>\d{3})$", re.I)
_OLD_VOL_RE = re.compile(r"^(?P<stem>.+)\.(?:z|r)(?P<num>\d{2})$", re.I)
# 下载站/网盘有时会在分卷名里插一段汉字：
#   OP452.7z.删除汉字部分001        （杂字在前、卷号在后）
#   CHUNBAI.7z.002保留非汉字部分    （卷号在前、杂字在后）
_POLLUTED_VOL_RES = (
    re.compile(r"^(?P<stem>.+\.(?:7z|zip|rar))\.(?P<junk>.*\D)(?P<num>\d{3})$", re.I),
    re.compile(r"^(?P<stem>.+\.(?:7z|zip|rar))\.(?P<num>\d{3})(?P<junk>.*\D.*)$", re.I),
)

ARCHIVE_SUFFIXES = (".7z", ".zip", ".rar", ".lz4", ".zst", ".zstd", ".gz", ".bz2",
                    ".xz", ".lzma", ".tar", ".cab", ".tgz", ".tbz2",
                    ".mp4", ".mkv", ".avi", ".mov", ".wmv", ".flv", ".webm", ".m4v")


def parse_polluted_volume(name: str):
    """识别插字分卷（杂字在前或在后）。
    返回 (标准文件名前缀, 插入的杂字, 卷号)；不是这类名字返回 None。"""
    for pat in _POLLUTED_VOL_RES:
        m = pat.match(name or "")
        if m:
            return m.group("stem"), m.group("junk"), int(m.group("num"))
    return None


def _parse_any_volume(name: str):
    """标准分卷名或插字分卷名 → (带归档后缀的标准前缀, 杂字, 卷号)；都不是返回 None。"""
    m = _VOL_NUM_FULL_RE.match(name or "")
    if m:
        return m.group("stem"), "", int(m.group("num"))
    return parse_polluted_volume(name)


def normalize_polluted_volume(path: str) -> Optional[str]:
    """发现插字分卷时，把同组分卷自动改名成标准 xxx.7z.001 / .002 …。
    传入任意一卷（包括已经标准的第 1 卷）都会检查同目录里的插字兄弟卷。
    任一步失败会尽量回滚；没有插字分卷/整理失败返回 None。"""
    ap = os.path.abspath(path)
    d, name = os.path.split(ap)
    info = _parse_any_volume(name)
    if not info:
        return None
    stem, _junk, _num = info
    try:
        names = os.listdir(d)
    except OSError:
        return None
    parts = {}
    has_polluted = False
    for f in names:
        inf = _parse_any_volume(f)
        if inf and inf[0] == stem and 1 <= inf[2] <= 999:
            parts[inf[2]] = os.path.join(d, f)
            if inf[1]:
                has_polluted = True
    if not has_polluted or 1 not in parts:
        return None
    # 标准名字不能撞上已有文件；撞了就在同目录换一个不冲突的前缀
    def targets_for(st: str):
        return {n: os.path.join(d, f"{st}.{n:03d}") for n in parts}

    targets = targets_for(stem)
    collide = any(os.path.exists(t) and os.path.abspath(t) != os.path.abspath(parts[n])
                  for n, t in targets.items())
    if collide:
        root, ext = os.path.splitext(stem)
        k = 1
        while True:
            cand = f"{root}_修复{'' if k == 1 else k}{ext}"
            t = targets_for(cand)
            if not any(os.path.exists(x) for x in t.values()):
                stem = cand
                targets = t
                break
            k += 1
    renamed = []
    try:
        for n in sorted(parts):
            if os.path.abspath(parts[n]) == os.path.abspath(targets[n]):
                continue
            os.rename(parts[n], targets[n])
            renamed.append((targets[n], parts[n]))
    except Exception:
        for new_p, old_p in reversed(renamed):
            try:
                os.rename(new_p, old_p)
            except OSError:
                pass
        return None
    return targets[1]


def dedupe_volume_inputs(paths: List[str]) -> List[str]:
    """批量导入时把插字分卷组收成标准第一卷，并跳过非第一卷。"""
    out: List[str] = []
    seen = set()
    for p in paths:
        ap = os.path.abspath(p)
        name = os.path.basename(ap)
        norm = normalize_polluted_volume(ap)
        if norm:
            ap = norm
            name = os.path.basename(ap)
        vol = split_volume(name)
        if vol:
            key = (os.path.dirname(ap), vol[0])
            if key in seen:
                continue
            seen.add(key)
            if vol[2]:
                out.append(ap)
                continue
            fv = first_volume(ap)
            if fv:
                out.append(fv)
            continue
        out.append(ap)
    return out


def split_volume(name: str):
    """判断分卷。返回 (组前缀, 序号, 是否第一卷)；不是分卷返回 None。"""
    for pat in (_VOL_PART_RE, _VOL_NUM_RE):
        m = pat.match(name)
        if m:
            num = int(m.group("num"))
            return m.group("stem"), num, num == 1
    m = _OLD_VOL_RE.match(name)
    if m:
        return m.group("stem"), None, False
    info = parse_polluted_volume(name)
    if info:
        num = info[2]
        base = re.sub(r"\.(?:7z|zip|rar)$", "", info[0], flags=re.I)
        return base, num, num == 1
    return None


def first_volume(path: str) -> Optional[str]:
    """分卷组里任意一卷 → 第一卷的路径。不是分卷、或找不到第一卷时返回 None。"""
    d = os.path.dirname(os.path.abspath(path))
    base = os.path.basename(path)
    vol = split_volume(base)
    if not vol:
        return None
    stem = vol[0]
    try:
        names = os.listdir(d)
    except OSError:
        return None
    best = None
    for f in names:
        v = split_volume(f)
        if not v or v[0] != stem:
            continue
        if v[2]:
            return os.path.join(d, f)
        if v[1] is not None and (best is None or v[1] < best[0]):
            best = (v[1], f)
    if best:
        return os.path.join(d, best[1])
    # .r00 / .z00 这种老式分卷，第一卷是同名的 .rar / .zip
    for cand in (stem + ".rar", stem + ".zip", stem + ".7z"):
        p = os.path.join(d, cand)
        if os.path.exists(p):
            return p
    return None


PWD_HINT_RE = re.compile(r"(?:解压|压缩)?(?:密码|口令|提取码|解压码)\s*[:：=]\s*([^\s，,。;；、|]+)")


def scan_password_hints(folder: str, limit: int = 20) -> List[str]:
    """从同目录的说明文件里找「解压码：xxx」这类提示，当作候选密码试试。
    很多整合包把密码写在旁边的 txt 里，这样就不用人工输入。"""
    out: List[str] = []
    try:
        names = os.listdir(folder)
    except OSError:
        return out
    for n in names:
        if len(out) >= limit:
            break
        low = n.lower()
        if not low.endswith((".txt", ".nfo", ".md", ".ini", ".log", ".url", ".htm", ".html", ".bat")):
            continue
        p = os.path.join(folder, n)
        try:
            if not os.path.isfile(p) or os.path.getsize(p) > 4 * 1024 * 1024:
                continue
            with open(p, "r", encoding="utf-8", errors="ignore") as f:
                txt = f.read()
        except OSError:
            continue
        for m in PWD_HINT_RE.finditer(txt):
            v = m.group(1).strip().strip('"\u2018\u2019\'`\u3002\uff0e')
            if v and 0 < len(v) <= 64 and v not in out:
                out.append(v)
    return out


def out_dir_for(archive: str) -> str:
    """递归解压时这个包该解到哪：同目录、去掉分卷号和后缀的同名文件夹"""
    d = os.path.dirname(os.path.abspath(archive))
    name = os.path.basename(archive)
    vol = split_volume(name)
    if vol:
        out = os.path.join(d, vol[0] or "解压输出")
    else:
        stem = name
        for suf in ARCHIVE_SUFFIXES:
            if stem.lower().endswith(suf) and len(stem) > len(suf):
                stem = stem[: -len(suf)]
                break
        out = os.path.join(d, stem or "解压输出")
    # 同名位置已经被一个普通文件占了（多半是把数据文件误判成包），
    # 就别跟它抢名字，否则 os.makedirs 会抛 WinError 183
    if os.path.exists(out) and not os.path.isdir(out):
        base = out
        n = 2
        while os.path.exists(out) and not os.path.isdir(out):
            out = f"{base}_{n}"
            n += 1
    return out


# 这些后缀本质是 zip 结构，但语义上是「普通数据文件」，不是待解压的包。
# 递归解到底时必须放过它们，否则 .zipmod / .jar / .docx 会被一层层扒开。
NOT_ARCHIVE_EXTS = (
    ".zipmod", ".jar", ".war", ".ear", ".apk", ".aab", ".ipa", ".xpi", ".vsix",
    ".crx", ".nupkg", ".whl", ".egg", ".aar", ".epub", ".odt", ".ods", ".odp",
    ".docx", ".xlsx", ".pptx", ".docm", ".xlsm", ".pptm", ".pages", ".numbers",
    ".key", ".sketch", ".fig", ".kra", ".ora", ".blend1", ".unity3d", ".love",
    ".dwgx", ".kmz", ".wmz", ".xlsxm", ".skp", ".3mf", ".usdz", ".glb2",
    ".pk3", ".pk4", ".vpk", ".bsa", ".ba2", ".pak", ".wad", ".npk",
)


def _snapshot_dir(root: str, cap: int = 200000) -> Optional[Dict[str, int]]:
    """记下目录里现有文件（路径 → 大小）。文件太多就返回 None，放弃回滚。"""
    snap: Dict[str, int] = {}
    try:
        for r_, _d, fs in os.walk(root):
            for f in fs:
                p = os.path.join(r_, f)
                try:
                    snap[p] = os.path.getsize(p)
                except OSError:
                    snap[p] = -1
                if len(snap) > cap:
                    return None
    except Exception:
        return None
    return snap


def _rollback_partials(root: str, snap: Optional[Dict[str, int]],
                       expected: Optional[Dict[str, int]], since: float = 0.0) -> List[str]:
    """解压失败后，把本次解出来但没解完整的文件删掉，不留垃圾。
    只按包内清单逐条查（几十万文件的老目录也扫得动），
    解压前就在、大小又没变的文件一律不碰。"""
    removed: List[str] = []
    if not expected:
        return removed
    root_abs = os.path.abspath(root)
    for rel, want in expected.items():
        p = os.path.join(root, *[s for s in str(rel).split("/") if s])
        try:
            if not os.path.isfile(p):
                continue
            got = os.path.getsize(p)
        except OSError:
            continue
        if snap is not None and snap.get(p) == got:
            continue                      # 解压前就是这个大小，不是我们弄的
        if since:
            try:
                if os.path.getmtime(p) < since - 2:
                    continue              # 老文件，别动
            except OSError:
                pass
        if want and got == want:
            continue                      # 完整，留着
        try:
            os.remove(p)
            removed.append(p)
        except OSError:
            pass
    # 顺手收掉因此变空的目录（只往上收到解压目标为止）
    for rel in expected:
        d = os.path.dirname(os.path.join(root, *[s for s in str(rel).split("/") if s]))
        while d and os.path.abspath(d) != root_abs and os.path.abspath(d).startswith(root_abs):
            try:
                if os.listdir(d):
                    break
                os.rmdir(d)
            except OSError:
                break
            d = os.path.dirname(d)
    return removed


def find_archives_in(dirpath: str, skip: Optional[set] = None,
                     only_files: Optional[set] = None) -> List[str]:
    """扫描目录（含子目录），返回所有能独立打开的压缩包入口。
    按文件头判断，不看后缀；分卷只保留第一卷。
    only_files 给了就只判断这些文件（整目录 walk + 逐个嗅探很慢，
    嵌套解压时只关心这一层新解出来的东西）。"""
    found: List[str] = []
    if only_files is not None:
        cand = list(only_files)
    elif os.path.isdir(dirpath):
        cand = []
        # 输出目录可能是几十万个文件的老库，整目录 walk 太贵：给个时间预算
        deadline = time.time() + 5.0
        for root_, _dirs, files in os.walk(dirpath):
            for f in files:
                cand.append(os.path.join(root_, f))
            if time.time() > deadline:
                break
    else:
        return found
    for p in cand:
        PAUSE.check_cancelled()
        ap = os.path.abspath(p)
        if skip and ap in skip:
            continue
        f = os.path.basename(p)
        if f.lower().endswith(NOT_ARCHIVE_EXTS):
            continue  # 披着 zip 皮的普通数据文件，不拆
        pinfo = parse_polluted_volume(f)
        if pinfo:
            if pinfo[2] != 1:
                continue  # 插字分卷非第一卷，跟着第一卷走
            norm = normalize_polluted_volume(p)
            if not norm:
                continue
            p = norm
            f = os.path.basename(p)
            if is_archive_like(p):
                found.append(p)
            continue
        vol = split_volume(f)
        if vol:
            if not vol[2]:
                continue  # 非第一卷，跟着第一卷走
            norm = normalize_polluted_volume(p)
            if norm:
                p = norm
                f = os.path.basename(p)
            if is_archive_like(p):
                found.append(p)
            continue
        if is_archive_like(p):
            found.append(p)
            continue
        # 视频后面藏 ZIP：按文件尾的 ZIP 目录判断，真正解压时再切前缀
        if f.lower().endswith(VIDEO_EXTS) and embedded_zip_info(p):
            found.append(ap)
    return found


def collect_archives_in_dir(root: str, max_files: int = 5000):
    """扫描一个文件夹（含所有子目录），返回 (压缩包入口列表, 是否被数量上限截断)。
    用于「导入文件夹批量解压」：按文件头/文件尾识别，不只看后缀；分卷只收第一卷。"""
    found: List[str] = []
    if not root or not os.path.isdir(root):
        return found, False
    seen_n = 0
    truncated = False
    for dirpath, dirs, files in os.walk(root):
        dirs.sort(key=str.lower)
        files.sort(key=str.lower)
        for f in files:
            PAUSE.check_cancelled()
            seen_n += 1
            if seen_n > max_files:
                truncated = True
                return found, truncated
            p = os.path.join(dirpath, f)
            low = f.lower()
            if low.endswith(NOT_ARCHIVE_EXTS):
                continue
            pinfo = parse_polluted_volume(f)
            if pinfo:
                if pinfo[2] != 1:
                    continue
                norm = normalize_polluted_volume(p)
                if norm and is_archive_like(norm):
                    found.append(norm)
                continue
            vol = split_volume(f)
            if vol:
                if not vol[2]:
                    continue
                norm = normalize_polluted_volume(p)
                if norm:
                    p = norm
                fv = first_volume(p)
                if fv and is_archive_like(fv) and fv not in found:
                    found.append(fv)
                continue
            if is_archive_like(p):
                found.append(p)
                continue
            if low.endswith(VIDEO_EXTS) and embedded_zip_info(p):
                found.append(p)
    return found, truncated


def delete_with_volumes(entry: str) -> int:
    """删掉一个压缩包，连同它的分卷兄弟。返回删除的文件数。"""
    n = 0
    d = os.path.dirname(entry) or "."
    base = os.path.basename(entry)
    targets = []
    vol = split_volume(base)
    pinfo = parse_polluted_volume(base)
    if vol:
        stem = vol[0]
        try:
            for f in os.listdir(d):
                v = split_volume(f)
                if v and v[0] == stem:
                    targets.append(os.path.join(d, f))
        except Exception:
            targets.append(entry)
    elif pinfo:
        stem, junk, _num = pinfo
        try:
            for f in os.listdir(d):
                inf = parse_polluted_volume(f)
                if inf and inf[0] == stem and inf[1] == junk:
                    targets.append(os.path.join(d, f))
        except Exception:
            targets.append(entry)
    else:
        targets.append(entry)
    for t in targets:
        try:
            os.remove(t)
            n += 1
        except Exception:
            pass
    return n


# ---------------------------------------------------------------- 简单密码池

def simple_passwords() -> List[str]:
    """常见简单密码池（按命中概率排好序，已去重）：
    最常用热点 → 重号（1111…88888888）→ 连号（1234…0123456789、9876…）→
    成对/回文（112233、123123、123321…）→ 000~999 三位数全量（含 001~099）→ 0~99 不补零短号。
    安卓版 PasswordBook.simplePasswords() 用同一套内容和顺序。"""
    out: List[str] = []
    seen = set()

    def add(p: str):
        if p and p not in seen:
            seen.add(p)
            out.append(p)

    # 1. 最常用的热点
    for p in ("123", "111", "123456", "88888", "66666", "77777",
              "000", "888", "666", "999", "520", "521", "1314",
              "8888", "6666", "1111", "9999", "7777", "2222", "3333", "4444", "5555",
              "1234", "12345", "1234567", "12345678", "123456789", "1234567890",
              "666666", "888888", "777777", "111111", "999999",
              "7777777", "6666666", "8888888", "77777777", "66666666", "88888888",
              "5201314", "1314520", "520520", "woaini", "admin", "abc123",
              "123321", "123123", "112233", "121212", "654321", "012345", "0123456"):
        add(p)

    # 2. 重号：1111、22222、88888888、0000 …（最长 9 位）
    for d in "0123456789":
        for n in range(4, 10):
            add(d * n)

    # 3. 连号：正向 1234… / 反向 9876…（4~9 位，含跨 9-0 回绕的）
    for length in range(4, 10):
        for start in range(10):
            add("".join(str((start + i) % 10) for i in range(length)))
            add("".join(str((start - i) % 10) for i in range(length)))

    # 4. 成对 / 回文 / 叠字
    for p in ("11223344", "12341234", "56785678", "12121212", "131313",
              "5201314520", "888999", "666888", "abc123456", "a123456", "qwerty"):
        add(p)

    # 5. 000~999 三位数全量（001~099 也在里面）
    for n in range(1000):
        add("%03d" % n)

    # 6. 不补零的短号 1~99（100~999 与上面补零写法相同，不用重复放）
    for n in range(1, 100):
        add(str(n))

    return out


# ---------------------------------------------------------------- 密码本

APP_DATA_DIR_NAME = "XiaobaiUnzip"
PASSWORD_FILE_NAME = "passwords.json"

# 内置默认密码本：随 exe 一起分发，首次运行不依赖任何外部文件。
DEFAULT_PASSWORDS = (
    {"password": "shenshangNB", "note": "默认密码", "hits": 0, "last": ""},
    {"password": "tg@ishaonv", "note": "群常用", "hits": 0, "last": ""},
    {"password": "zxcvbnm", "note": "群常用", "hits": 0, "last": ""},
    {"password": "yuanshen", "note": "群常用", "hits": 0, "last": ""},
    {"password": "nx0704", "note": "群常用", "hits": 0, "last": ""},
    {"password": "4KHD", "note": "群常用", "hits": 0, "last": ""},
    {"password": "acg18", "note": "群常用", "hits": 0, "last": ""},
    {"password": "123", "note": "群常用", "hits": 0, "last": ""},
    {"password": "lllxy", "note": "hs2整合包", "hits": 4, "last": "2026-12-15 01:48"},
)


def user_data_dir() -> str:
    """程序自己的用户数据目录（不放在 exe 旁边，保持单文件分发）。"""
    appdata = os.environ.get("APPDATA")
    if appdata:
        return os.path.join(appdata, APP_DATA_DIR_NAME)
    if os.name == "nt":
        return os.path.join(os.path.expanduser("~"), "AppData", "Roaming", APP_DATA_DIR_NAME)
    xdg = os.environ.get("XDG_CONFIG_HOME") or os.path.join(os.path.expanduser("~"), ".config")
    return os.path.join(xdg, APP_DATA_DIR_NAME)


def default_passwords_path() -> str:
    return os.path.join(user_data_dir(), PASSWORD_FILE_NAME)


def _clean_password_items(raw) -> Optional[List[Dict]]:
    if not isinstance(raw, list):
        return None
    out: List[Dict] = []
    seen = set()
    for it in raw:
        if not isinstance(it, dict):
            continue
        pwd = str(it.get("password") or "").strip()
        if not pwd or pwd in seen:
            continue
        seen.add(pwd)
        try:
            hits = int(it.get("hits", 0) or 0)
        except Exception:
            hits = 0
        out.append({
            "password": pwd,
            "note": str(it.get("note") or ""),
            "hits": hits,
            "last": str(it.get("last") or ""),
        })
    return out


class PasswordBook:
    """常规密码本。

    默认条目内置于 exe；界面里新增、删除、自动命中的记录保存在用户目录的
    passwords.json（Windows：%APPDATA%\\XiaobaiUnzip\\passwords.json），
    exe 所在目录不再生成或读取密码本文件。
    """

    def __init__(self, path: Optional[str] = None):
        self.path = path or default_passwords_path()
        self.items: List[Dict] = []
        self.loaded_from_store = False
        self.load()

    @staticmethod
    def _default_items() -> List[Dict]:
        return [dict(it) for it in DEFAULT_PASSWORDS]

    def load(self):
        self.loaded_from_store = False
        if os.path.isfile(self.path):
            try:
                with open(self.path, "r", encoding="utf-8") as f:
                    raw = json.load(f)
                items = _clean_password_items(raw)
                if items is not None:
                    self.items = items
                    self.loaded_from_store = True
                    return
            except Exception:
                pass
        self.items = self._default_items()

    def import_legacy(self, path: str) -> bool:
        """首次升级时把旧版 exe 同目录的 passwords.json 迁进来；已迁过则忽略。"""
        if self.loaded_from_store or not os.path.isfile(path):
            return False
        try:
            with open(path, "r", encoding="utf-8-sig") as f:
                raw = json.load(f)
        except Exception:
            return False
        items = _clean_password_items(raw)
        if items is None:
            return False
        self.items = items
        return self.save()

    def save(self) -> bool:
        try:
            folder = os.path.dirname(os.path.abspath(self.path))
            os.makedirs(folder, exist_ok=True)
            tmp = self.path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self.items, f, ensure_ascii=False, indent=2)
                f.flush()
                try:
                    os.fsync(f.fileno())
                except Exception:
                    pass
            os.replace(tmp, self.path)
            self.loaded_from_store = True
            return True
        except Exception:
            return False

    def add(self, password: str, note: str = ""):
        for it in self.items:
            if it.get("password") == password:
                it["hits"] = it.get("hits", 0) + 1
                self.save()
                return
        self.items.append({"password": password, "note": note, "hits": 0, "last": ""})
        self.save()

    def hit(self, password: str):
        for it in self.items:
            if it.get("password") == password:
                it["hits"] = it.get("hits", 0) + 1
                it["last"] = time.strftime("%Y-%m-%d %H:%M")
                self.save()
                return

    def remove(self, index: int):
        if 0 <= index < len(self.items):
            self.items.pop(index)
            self.save()

    def ordered(self) -> List[str]:
        """命中次数高的先试。"""
        s = sorted(self.items, key=lambda x: (-x.get("hits", 0),))
        return [x["password"] for x in s if x.get("password")]

    def import_txt(self, path: str) -> int:
        n = 0
        try:
            f = open(path, "r", encoding="utf-8", errors="ignore")
        except OSError:
            return 0
        with f:
            for line in f:
                p = line.strip()
                if p and not any(it.get("password") == p for it in self.items):
                    self.items.append({"password": p, "note": "导入", "hits": 0, "last": ""})
                    n += 1
        self.save()
        return n
