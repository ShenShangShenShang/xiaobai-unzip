"""
core.py — 7z 引擎封装（解压/压缩/浏览/密码轮询/伪装识别）
基于 hxz393/BrutalityExtractor 的 7z 调用方式与错误码判定逻辑改写。
"""
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
from dataclasses import dataclass, field
from typing import Optional, List, Dict

# ---------------------------------------------------------------- 常量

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

# 7-Zip 自己能解、但打开只显示单个文件的「单流容器」后缀
SINGLE_STREAM_EXTS = {".gz", ".gzip", ".bz2", ".xz", ".lzma", ".z", ".cab",
                      ".tar", ".tgz", ".tbz2", ".txz", ".lz4", ".zst"}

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


class ProgressMapper:
    """7z 只报「整包」百分比。这里把它换算成「当前文件」的百分比。

    做法：解压前先知道每个条目多大、总多大，7z 给的整包百分比乘以总量
    就是「已经处理了多少字节」，再跟当前文件在包里的起点比，就得到
    这个文件自己解到几成了。
    """

    def __init__(self, entries, cb):
        self.cb = cb
        self.starts = {}
        self.total = 0
        for e in entries or []:
            if getattr(e, "is_dir", False):
                continue
            raw = (getattr(e, "path", "") or "").replace("\\", "/").lstrip("./")
            if not raw:
                continue
            sz = max(0, int(getattr(e, "size", 0) or 0))
            span = (self.total, sz)
            self.starts[raw] = span
            self.starts.setdefault(os.path.basename(raw), span)
            self.total += sz

    def __call__(self, pct, name=""):
        pct = max(0, min(100, int(pct)))
        key = (name or "").replace("\\", "/").lstrip("./")
        st, sz = self.starts.get(key, (None, None))
        if st is None and key:
            st, sz = self.starts.get(os.path.basename(key), (None, None))
        if st is None or not sz:
            cur = pct
        else:
            done = self.total * pct / 100.0
            cur = int(max(0, min(100, (done - st) / sz * 100)))
        try:
            self.cb(pct, cur, os.path.basename(key) if key else "")
        except Exception:
            pass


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

    def test(self, archive: str, password: str = "") -> (int, str):
        """整包校验，成功判据只看返回码 0。"""
        r = run_7z(self.exe, ["t", "-sccUTF-8", f"-p{password}", "-y", "--", archive])
        err = (r.stderr + b"\n" + r.stdout).decode("utf-8", "ignore")
        if r.returncode == 0:
            return OK, err
        return parse_7z_body(err), err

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
            # 拿密码本里最可能的那几条，对一个加密条目做「开头一点点」的快速校验。
            probe = min(enc_entries, key=lambda e: getattr(e, "size", 0) or 0).path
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
        v = VOLUMES.get(volume_key)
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
                tmpdir = tempfile.mkdtemp(prefix="p7shell_")
                nxt = unwrap_shell(inner, shell, tmpdir)
                if nxt and os.path.abspath(nxt) != os.path.abspath(inner):
                    shell_chain.append(SHELL_NAMES.get(shell, shell))
                    inner = nxt
                    continue
                # 解不动就往下走 7z 兜底
            # 1b. 7z 原生能解的单流容器：cab / tar / lzma / z
            ext = os.path.splitext(inner)[1].lower()
            tmpdir = tempfile.mkdtemp(prefix="p7wrap_")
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
        tmpdir = tempfile.mkdtemp(prefix="p7sniff_")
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


def out_dir_for(archive: str) -> str:
    """递归解压时这个包该解到哪：同目录、去掉分卷号和后缀的同名文件夹"""
    d = os.path.dirname(os.path.abspath(archive))
    name = os.path.basename(archive)
    vol = split_volume(name)
    if vol:
        return os.path.join(d, vol[0] or "解压输出")
    stem = name
    for suf in ARCHIVE_SUFFIXES:
        if stem.lower().endswith(suf) and len(stem) > len(suf):
            stem = stem[: -len(suf)]
            break
    return os.path.join(d, stem or "解压输出")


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


def find_archives_in(dirpath: str, skip: Optional[set] = None) -> List[str]:
    """扫描目录（含子目录），返回所有能独立打开的压缩包入口。
    按文件头判断，不看后缀；分卷只保留第一卷。"""
    found: List[str] = []
    if not os.path.isdir(dirpath):
        return found
    for root_, _dirs, files in os.walk(dirpath):
        for f in files:
            p = os.path.join(root_, f)
            ap = os.path.abspath(p)
            if skip and ap in skip:
                continue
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
                    self.items = json.load(f)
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
        with open(path, "r", encoding="utf-8", errors="ignore") as f:
            for line in f:
                p = line.strip()
                if p and not any(it["password"] == p for it in self.items):
                    self.items.append({"password": p, "note": "导入", "hits": 0, "last": ""})
                    n += 1
        self.save()
        return n


import json  # noqa: E402  (放在此处避免与上方重复导入冲突)
