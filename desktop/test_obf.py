"""伪装/加料文件压力测试：改名、尾部加中文、前部塞垃圾"""
import os
import sys
import shutil
import subprocess
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from core import SevenZip, OK

SZ = SevenZip()
WORK = os.path.join(tempfile.gettempdir(), "obf_test")
shutil.rmtree(WORK, ignore_errors=True)
os.makedirs(WORK, exist_ok=True)

src = os.path.join(WORK, "src")
os.makedirs(os.path.join(src, "文件夹"), exist_ok=True)
for p in ("文件夹/a.txt", "b.txt"):
    with open(os.path.join(src, p), "w", encoding="utf-8") as f:
        f.write("内容" * 50)

exe7 = SZ.exe
base_zip = os.path.join(WORK, "base.zip")
base_7z = os.path.join(WORK, "base.7z")
subprocess.run([exe7, "a", "-tzip", "-mx1", base_zip, "."], cwd=src, capture_output=True)
subprocess.run([exe7, "a", "-mx1", base_7z, "."], cwd=src, capture_output=True)
print("基础包:", os.path.getsize(base_zip), os.path.getsize(base_7z))


def mk(name, base, prefix=b"", suffix=b"", newname=None):
    """造一个变体文件"""
    p = os.path.join(WORK, newname or name)
    with open(p, "wb") as out:
        out.write(prefix)
        with open(base, "rb") as f:
            out.write(f.read())
        out.write(suffix)
    return p


cases = []

# 1. zip 改名叫 .exe
cases.append(("zip 改名 .exe", mk("1.exe", base_zip)))

# 2. zip 改名叫 .apk
cases.append(("zip 改名 .apk", mk("2.apk", base_zip)))

# 3. zip 后面加一段中文
cases.append(("zip 尾部追加中文", mk("3.zip", base_zip, suffix="这是一段无关的中文字符，用来模拟下载后多出来的文本".encode("utf-8"))))

# 4. 7z 后面加垃圾
cases.append(("7z 尾部追加垃圾", mk("4.7z", base_7z, suffix=b"\x00" * 100 + "垃圾数据".encode("utf-8") * 10)))

# 5. 7z 前面塞 200KB 垃圾
cases.append(("7z 前部塞 200KB", mk("5.7z", base_7z, prefix=os.urandom(200 * 1024))))

# 6. zip 前面塞 64 字节垃圾再改名 .rar
cases.append(("zip 前部 64B 垃圾 + 改名 .rar", mk("6.rar", base_zip, prefix=b"GARBAGE-HEADER-0123456789" * 2)))

# 7. 完全没有后缀
cases.append(("无后缀", mk("7_nosuffix", base_zip)))

print("\n=== 现状测试 ===\n")
for name, path in cases:
    res = SZ.smart_open(path, [])
    ok = "PASS" if res["code"] == OK and res["entries"] else "FAIL"
    print(f"[{ok}] {name}")
    print(f"        code={res['code']} mode={res['mode']} fmt={res['real_format']} entries={len(res['entries'])}")
    if res["code"] != OK:
        print("        原因:", res["message"].splitlines()[0])
