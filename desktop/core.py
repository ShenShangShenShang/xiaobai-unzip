"""
core.py — 7z 引擎封装（解压/压缩/浏览/密码轮询/伪装识别）
基于 hxz393/BrutalityExtractor 的 7z 调用方式与错误码判定逻辑改写。
"""
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import zlib
from dataclasses import dataclass
from typing import Optional, List, Dict

# ---------------------------------------------------------------- 常量

# 剥壳时解出来的中间文件可能有几个 GB，都记在这里，退出/启动时统一清掉
_TEMP_DIRS: List[str] = []
_TEMP_PREFIXES = ("p7shell_", "p7wrap_", "p7sniff_")
_TEMP_SUBDIR = ".xbyj_tmp"


def _temp_root(near: Optional[str] = None) -> str:
    """中间文件放哪：优先「压缩包所在盘」，其次剩余空间最大的非系统盘。
    系统盘（C）能不放就不放——剥壳中间文件常有几个 GB。"""
    sysdrive = os.path.splitdrive(os.path.abspath(tempfile.gettempdir()))[0].upper()
    cands: List[str] = []
    if near:
        try:
            d0 = os.path.splitdrive(os.path.abspath(near))[0]
            if d0 and d0.upper() != sysdrive:
                cands.append(os.path.join(d0 + os.sep, _TEMP_SUBDIR))
        except Exception:
            pass
    try:
        best, best_free = None, 0
        for letter in "CDEFGHIJKLMNOPQRSTUVWXYZ":
            root = f"{letter}:\\"
            if (letter + ":").upper() == sysdrive:
                continue
            try:
                if not os.path.isdir(root):
                    continue
                free = shutil.disk_usage(root).free
            except Exception:
                continue
            if free > best_free:
                best, best_free = root, free
        if best:
            cands.append(os.path.join(best, _TEMP_SUBDIR))
    except Exception:
        pass
    for c in cands:
        try:
            os.makedirs(c, exist_ok=True)
            probe = os.path.join(c, ".wtest")
            with open(probe, "wb") as f:
                f.write(b"1")
            os.remove(probe)
            return c
        except Exception:
            continue
    return tempfile.gettempdir()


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
        d = _TEMP_DIRS.pop()
        try:
            shutil.rmtree(d, ignore_errors=True)
        except Exception:
            pass


def temp_mark() -> int:
    """记一个位置，配合 cleanup_temps_since 用：一次任务用完就把这段临时目录删掉。"""
    return len(_TEMP_DIRS)


def cleanup_temps_since(mark: int):
    """只清 mark 之后新建的临时目录（一个解压任务结束就清，不管成功还是失败）。"""
    mark = max(0, int(mark))
    while len(_TEMP_DIRS) > mark:
        d = _TEMP_DIRS.pop()
        try:
            shutil.rmtree(d, ignore_errors=True)
        except Exception:
            pass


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
    cmd = [exe] + args
    try:
        return subprocess.run(
            cmd, capture_output=True, startupinfo=_si(),
            timeout=timeout, creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
        )
    except subprocess.TimeoutExpired:
        return subprocess.CompletedProcess(cmd, -9, b"", b"timeout")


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

    err = b"".join(errs).decode("utf-8", "ignore")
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


def detect_shell(path: str) -> Optional[str]:
    """识别外层是不是常见压缩壳（网盘分享常用这招防止在线解压）"""
    head = read_head(path, 8)
    for sig, name in SHELL_SIGS:
        if head.startswith(sig):
            return name
    return None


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
                shutil.copyfileobj(fin, fout, 1024 * 1024)
        elif shell == "zstd":
            import zstandard
            with open(path, "rb") as fi, open(out, "wb") as fo:
                zstandard.ZstdDecompressor().copy_stream(fi, fo)
        elif shell == "gzip":
            import gzip
            with gzip.open(path, "rb") as fin, open(out, "wb") as fout:
                shutil.copyfileobj(fin, fout, 1024 * 1024)
        elif shell == "bzip2":
            import bz2
            with bz2.open(path, "rb") as fin, open(out, "wb") as fout:
                shutil.copyfileobj(fin, fout, 1024 * 1024)
        elif shell == "xz":
            import lzma
            with lzma.open(path, "rb") as fin, open(out, "wb") as fout:
                shutil.copyfileobj(fin, fout, 1024 * 1024)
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
        r = run_7z(self.exe, ["l", "-slt", "-sccUTF-8", f"-p{password}", "--", archive])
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
        args = ["t", "-sccUTF-8", f"-p{password}", "-y", "--", archive]
        if items:
            args += list(items)
        r = run_7z(self.exe, args)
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
        code, ents, err = self.list_entries(archive, password)
        if code != OK or not ents:
            return False, "读不到包内清单，无法校验：" + (err or "")[-160:]
        sel = None
        if items:
            sel = [str(i).replace("\\", "/").strip("/") for i in items]
        ok_n = bad_n = nocrc_n = enc_n = 0
        problems = []
        enc_any = any(getattr(e, "encrypted", False) for e in ents)
        if enc_any:
            # RAR5 加密条目：7z 在列表里报的那个 CRC 不是明文 CRC（拿正确密码
            # 解出来也对不上），逐条复算必然全红。改成让 7z 自己整包测试——
            # 它会解密、逐条验 CRC，返回码为 0 就说明包和解出来的内容都对。
            if progress:
                progress(0, "加密包整包测试中…")
            sel_paths = [e.path for e in ents
                         if not e.is_dir and (not sel or any(
                             str(e.path).replace("\\", "/").lstrip("./") == s
                             or str(e.path).replace("\\", "/").lstrip("./").startswith(s + "/")
                             for s in sel))]
            tc, tmsg = self.test(archive, password, sel_paths)
            if tc != OK:
                return False, ("加密包自检没通过（7z 整包测试报错）：\n"
                               + (tmsg or "")[-300:])
        for e in ents:
            if e.is_dir:
                continue
            p = e.path.replace("\\", "/")
            if sel and not any(p == s or p.startswith(s + "/") for s in sel):
                continue
            local = os.path.join(base_dir, *[seg for seg in p.split("/") if seg])
            if not os.path.isfile(local):
                bad_n += 1
                problems.append(f"{p}  缺失")
                continue
            try:
                sz = os.path.getsize(local)
            except Exception:
                bad_n += 1
                problems.append(f"{p}  读不到")
                continue
            if e.size and sz != e.size:
                bad_n += 1
                problems.append(f"{p}  大小不符 {sz}/{e.size}")
                continue
            # RAR5 加密条目上 7z 报的这个 CRC 不是明文 CRC（拿正确密码解出来也
            # 对不上），只有大小可信；这类条目在解压时 7z 已逐条验过 CRC，
            # 校验阶段就只比大小，免得整包报「全部不符」。
            if e.crc and not e.encrypted:
                got = self.crc32_file(local)
                if got is None:
                    bad_n += 1
                    problems.append(f"{p}  读取失败")
                    continue
                if f"{got:08X}" != e.crc.strip().upper():
                    bad_n += 1
                    problems.append(f"{p}  CRC 不符 {got:08X}/{e.crc}")
                    continue
            elif e.encrypted:
                enc_n += 1
            else:
                nocrc_n += 1
            ok_n += 1
            if progress:
                progress(ok_n + bad_n, p)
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
        args = [self.exe, "x", "-so", "-sccUTF-8", f"-p{password}", "-y", "--", archive, probe]
        try:
            p = subprocess.Popen(args, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                 startupinfo=_si(),
                                 creationflags=subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0)
        except Exception:
            return False
        got = b""
        try:
            got = p.stdout.read(limit)
        except Exception:
            pass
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
        return len(got) > 0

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
            probes = [e for e in enc_entries if not getattr(e, "is_dir", False)]
            probe = min(probes or enc_entries, key=lambda e: getattr(e, "size", 0) or 0).path
            for pwd in passwords[:12]:
                if not pwd:
                    continue
                if self.verify_password(archive, pwd, probe):
                    return OK, pwd, entries, f"命中密码：{pwd}"
            return OK, "", entries, f"加密包（{len(enc_entries)} 项内容已加密），解压时需要密码"
        if code != ERR_PASSWORD:
            return code, None, [], err

        for pwd in passwords:
            code, entries, err = self.list_entries(archive, pwd)
            if code == OK:
                return OK, pwd, entries, f"命中密码：{pwd}"
        return ERR_PASSWORD, None, [], "密码本全部试完，没有匹配密码"

    def extract(self, archive: str, out_dir: str, password: str = "",
                items: Optional[List[str]] = None, progress=None) -> (int, str):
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
                               progress=None) -> (int, Optional[str], str):
        """解压并轮询密码。"""
        code, msg = self.extract(archive, out_dir, "", items, progress)
        if code != ERR_PASSWORD:
            return code, "", msg
        for pwd in passwords:
            code, msg = self.extract(archive, out_dir, pwd, items, progress)
            if code == OK:
                return OK, pwd, msg
            if code != ERR_PASSWORD:
                return code, None, msg
        return ERR_PASSWORD, None, "密码本全部试完，没有匹配密码"

    def unwrap_with_7z(self, path: str, outdir: str) -> Optional[str]:
        """用 7z 解一层「单流容器」（cab / tar / lzma / z 等），
        只有解出恰好一个文件时才认为是外壳，返回该文件路径，否则 None。"""
        try:
            os.makedirs(outdir, exist_ok=True)
            run_7z(self.exe, ["x", "-y", "-sccUTF-8", f"-o{outdir}", "--", path])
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
        if rc == 0:
            if progress:
                try:
                    progress(100, "")
                except Exception:
                    pass
            return OK, err
        return parse_7z_body(err), err

    # ---------- 伪装识别 + 改名重试 ----------
    def smart_open(self, archive: str, passwords: List[str]) -> Dict:
        """
        小白化入口：原样试 → 剥外壳 → 改名重试 → 说人话的失败说明。
        返回 {code, mode, real_format, matched_password, entries, archive_used, message, shell}
        """
        result = {"code": ERR_NOT_ARCHIVE, "mode": "", "real_format": None,
                  "matched_password": None, "entries": [], "archive_used": archive,
                  "message": "", "shell": None, "encrypted": False}
        msg = ""

        # 1. 递归剥壳：一直剥到出现 zip/7z/rar 为止（最多 5 层）
        shell_chain = []
        inner = archive
        for _ in range(5):
            if sniff_format(inner):
                break  # 已经是目标格式了
            # 1a. Python 库可解的外壳：lz4 / zstd / gzip / bzip2 / xz
            shell = detect_shell(inner)
            if shell:
                tmpdir = _mk_temp("p7shell_", inner)
                nxt = unwrap_shell(inner, shell, tmpdir)
                if nxt and os.path.abspath(nxt) != os.path.abspath(inner):
                    shell_chain.append(SHELL_NAMES.get(shell, shell))
                    inner = nxt
                    continue
                # 解不动就往下走 7z 兜底
            # 1b. 7z 原生能解的单流容器：cab / tar / lzma / z
            ext = os.path.splitext(inner)[1].lower()
            tmpdir = _mk_temp("p7wrap_", inner)
            nxt = self.unwrap_with_7z(inner, tmpdir)
            if nxt and os.path.abspath(nxt) != os.path.abspath(inner):
                shell_chain.append(ext or "未知容器")
                inner = nxt
                continue
            break

        if shell_chain and inner != archive:
            result["shell"] = shell_chain[-1]
            inner_fmt = sniff_format(inner)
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
                                       "密码本里没有能打开它的密码，解压时需要你输入。"))
                return result
            if not inner_fmt:
                # 剥出来的是普通文件，不是压缩包
                names = " + ".join(shell_chain)
                result["message"] = (
                    f"这是 {names} 文件，壳已经剥开了。\n"
                    f"但里面装的是单个文件（{os.path.basename(inner)}），"
                    "不是 zip/7z/rar 压缩包，所以这里没有“包内内容”可浏览。\n"
                    "这种单文件压缩直接用系统的解压工具解出即可。"
                )
                return result
            msg = msg1 or msg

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
                                   "密码本里没有能打开它的密码，解压时点「全解」会让你输入。"))
            return result

        # 3. 文件头识别 + 改名重试（用临时副本，不动原文件）
        fmt = sniff_format(archive)
        if fmt and not result["real_format"]:
            result["real_format"] = fmt
        tmpdir = _mk_temp("p7sniff_", archive)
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
                                   " 加密包（表头也加密）。密码本里没有能打开它的密码，"
                                   "解压时需要你输入。"))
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
_VOL_NUM_RE = re.compile(r"^(?P<stem>.+)\.(?:7z|zip|rar)\.(?P<num>\d{3})$", re.I)
_OLD_VOL_RE = re.compile(r"^(?P<stem>.+)\.(?:z|r)(?P<num>\d{2})$", re.I)

ARCHIVE_SUFFIXES = (".7z", ".zip", ".rar", ".lz4", ".zst", ".zstd", ".gz", ".bz2",
                    ".xz", ".lzma", ".tar", ".cab", ".tgz", ".tbz2")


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
        ap = os.path.abspath(p)
        if skip and ap in skip:
            continue
        f = os.path.basename(p)
        if f.lower().endswith(NOT_ARCHIVE_EXTS):
            continue  # 披着 zip 皮的普通数据文件，不拆
        vol = split_volume(f)
        if vol and not vol[2]:
            continue  # 非第一卷，跟着第一卷走
        if sniff_format(p):
            found.append(p)
    return found


def delete_with_volumes(entry: str) -> int:
    """删掉一个压缩包，连同它的分卷兄弟。返回删除的文件数。"""
    n = 0
    d = os.path.dirname(entry) or "."
    base = os.path.basename(entry)
    targets = []
    vol = split_volume(base)
    if vol:
        stem = vol[0]
        try:
            for f in os.listdir(d):
                v = split_volume(f)
                if v and v[0] == stem:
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


# ---------------------------------------------------------------- 密码本

class PasswordBook:
    def __init__(self, path: str):
        self.path = path
        self.items: List[Dict] = []
        self.load()

    def load(self):
        if os.path.isfile(self.path):
            try:
                with open(self.path, "r", encoding="utf-8") as f:
                    raw = json.load(f)
                self.items = ([it for it in raw if isinstance(it, dict) and it.get("password")]
                              if isinstance(raw, list) else [])
            except Exception:
                self.items = []
        if not isinstance(self.items, list):
            self.items = []

    def save(self):
        try:
            with open(self.path, "w", encoding="utf-8") as f:
                json.dump(self.items, f, ensure_ascii=False, indent=2)
        except Exception:
            pass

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
