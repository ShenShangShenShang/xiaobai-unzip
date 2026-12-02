"""外壳剥离测试：lz4 / zstd / gzip / bzip2 套在压缩包外面"""
import os
import sys
import shutil
import subprocess
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from core import SevenZip, OK, detect_shell, unwrap_shell, SHELL_NAMES

SZ = SevenZip()
WORK = os.path.join(tempfile.gettempdir(), "shell_test")
shutil.rmtree(WORK, ignore_errors=True)
os.makedirs(WORK, exist_ok=True)

src = os.path.join(WORK, "src")
os.makedirs(os.path.join(src, "子目录"), exist_ok=True)
for p in ("子目录/x.txt", "y.txt"):
    with open(os.path.join(src, p), "w", encoding="utf-8") as f:
        f.write("内容" * 50)

base_zip = os.path.join(WORK, "base.zip")
base_rar_menu = os.path.join(WORK, "base.7z")
subprocess.run([SZ.exe, "a", "-tzip", "-mx1", base_zip, "."], cwd=src, capture_output=True)
subprocess.run([SZ.exe, "a", "-mx1", base_rar_menu, "."], cwd=src, capture_output=True)

data = open(base_zip, "rb").read()

made = []

# lz4
try:
    import lz4.frame
    p = os.path.join(WORK, "套了lz4.rar.lz4")
    with open(p, "wb") as f:
        f.write(lz4.frame.compress(data))
    made.append(("LZ4 外壳", p))
except Exception as e:
    print("lz4 不可用:", e)

# zstd
try:
    import zstandard
    p = os.path.join(WORK, "套了zstd.zip.zst")
    with open(p, "wb") as f:
        f.write(zstandard.ZstdCompressor().compress(data))
    made.append(("Zstd 外壳", p))
except Exception as e:
    print("zstd 不可用（可跳过）:", e)

# gzip
import gzip
p = os.path.join(WORK, "套了gzip.7z.gz")
with open(p, "wb") as f:
    f.write(gzip.compress(data))
made.append(("gzip 外壳", p))

# bzip2
import bz2
p = os.path.join(WORK, "套了bz2.apk.bz2")
with open(p, "wb") as f:
    f.write(bz2.compress(data))
made.append(("bzip2 外壳", p))

# xz（Python 标准库可解）
import lzma
p = os.path.join(WORK, "套了xz.7z.xz")
with open(p, "wb") as f:
    f.write(lzma.compress(data, format=lzma.FORMAT_XZ))
made.append(("xz 外壳", p))

# lzma 单流（7z 兜底）
p = os.path.join(WORK, "套了lzma.zip.lzma")
with open(p, "wb") as f:
    f.write(lzma.compress(data, format=lzma.FORMAT_ALONE))
made.append(("lzma 单流", p))

# tar 打包（7z 兜底）
import tarfile
p = os.path.join(WORK, "套了tar.zip.tar")
with tarfile.open(p, "w") as tf:
    tf.add(base_zip, arcname="inner.zip")
made.append(("tar 打包", p))

# cab 压缩柜（Windows 自带 makecab 生成，走 7z 兜底）
p = os.path.join(WORK, "套了cab.zip.cab")
if os.name == "nt":
    mk = os.path.join(os.environ.get("SystemRoot", r"C:\Windows"), "System32", "makecab.exe")
    r = subprocess.run([mk, "/D", "CompressionType=LZX", "/D", "CompressionMemory=21",
                        base_zip, p], capture_output=True)
else:
    mk = shutil.which("gcab")
    r = subprocess.run([mk, "-c", p, base_zip], capture_output=True) if mk else None
if os.path.exists(p) and os.path.getsize(p) > 0:
    made.append(("CAB 压缩柜", p))
else:
    print("CAB 生成失败，跳过")

# 双层嵌套：xz → tar → zip
p = os.path.join(WORK, "双层.xz.tar.zip.xz")
tar_bytes_path = os.path.join(WORK, "_double.tar")
with tarfile.open(tar_bytes_path, "w") as tf:
    tf.add(base_zip, arcname="inner.zip")
with open(p, "wb") as f:
    f.write(lzma.compress(open(tar_bytes_path, "rb").read(), format=lzma.FORMAT_XZ))
made.append(("双层 xz→tar→zip", p))

print("\n=== 外壳识别 ===")
for name, path in made:
    print(f"  {name:14s} → detect_shell = {detect_shell(path)}  文件 {os.path.getsize(path)} 字节")

print("\n=== 剥壳 + 打开 ===")
for name, path in made:
    res = SZ.smart_open(path, [])
    ok = "PASS" if res["code"] == OK and res["entries"] else "FAIL"
    print(f"[{ok}] {name}")
    print(f"        mode={res['mode']} 内层={res['real_format']} entries={len(res['entries'])}")
    if res["code"] != OK:
        print("        ", res["message"].splitlines()[0])

print("\n=== 真·不可能的格式（应给人话提示） ===")
bad = os.path.join(WORK, "纯文本.txt")
with open(bad, "w", encoding="utf-8") as f:
    f.write("这就是一段普通文字，不是压缩包。")
res = SZ.smart_open(bad, [])
print(f"  code={res['code']}")
for line in res["message"].splitlines():
    print("   ", line)
