"""回归测试：GitHub issue #1 / #2 / #3（桌面版）。

覆盖：
  1. 视频前缀 + 加密 ZIP：能切出内嵌 ZIP、命中密码并解出来
  2. OP452.7z.删除汉字部分001 这类插字分卷：自动整理成标准卷名并解开
  3. 导入文件夹：递归扫描所有子目录里的压缩包（含分卷去重）
"""
import os
import shutil
import subprocess
import sys
import tempfile
import zipfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from core import (SevenZip, OK, ERR_PASSWORD, normalize_polluted_volume,
                  collect_archives_in_dir, dedupe_volume_inputs,
                  split_volume, parse_polluted_volume, cleanup_temps,
                  embedded_zip_info)

SZ = SevenZip()
WORK = os.path.join(tempfile.gettempdir(), "xb_issues_test")
shutil.rmtree(WORK, ignore_errors=True)
os.makedirs(WORK, exist_ok=True)

src = os.path.join(WORK, "src")
os.makedirs(os.path.join(src, "文件夹"), exist_ok=True)
for rel, text in (("文件夹/说明.txt", "这是说明"), ("内容.txt", "小白解压测试内容" * 20)):
    with open(os.path.join(src, rel), "w", encoding="utf-8") as f:
        f.write(text)

exe7 = SZ.exe
base_zip = os.path.join(WORK, "plain.zip")
subprocess.run([exe7, "a", "-tzip", "-mx1", base_zip, "."], cwd=src, capture_output=True)
enc_zip = os.path.join(WORK, "enc.zip")
subprocess.run([exe7, "a", "-tzip", "-mx1", "-p123", enc_zip, "."],
               cwd=src, capture_output=True)

failures = []


def check(name, cond, detail=""):
    print(f"[{'PASS' if cond else 'FAIL'}] {name}" + (f" ({detail})" if detail else ""))
    if not cond:
        failures.append(name)


def extract_matches(archive, out_dir, pwd_candidates, want="内容.txt"):
    code, pwd, msg = SZ.extract_with_passwords(archive, out_dir, pwd_candidates)
    return code == OK and os.path.isfile(os.path.join(out_dir, want)), code, pwd, msg


# ---------------- issue #1: 视频前缀 + ZIP ----------------
# 按 issue 的规模：前面约 150MB 视频数据，后面才是 ZIP
video_path = os.path.join(WORK, "伪装视频.mp4")
ftyp = b"\x00\x00\x00\x18ftypmp42"
with open(video_path, "wb") as out:
    out.write(ftyp)
    chunk = b"\x00" * (1024 * 1024)
    for _ in range(150):
        out.write(chunk)
    with open(enc_zip, "rb") as f:
        out.write(f.read())
video_prefix_len = len(ftyp) + 150 * 1024 * 1024

info = embedded_zip_info(video_path)
check("issue1 识别视频前缀内嵌 ZIP", info is not None and info[0] == video_prefix_len, str(info))
# 直接 7z 看开头确实不认识（模拟用户遇到的“直接打不开”）
direct_code, direct_entries, _ = SZ.list_entries(video_path, "")
if direct_code == OK and direct_entries:
    print(f"[INFO] 本机 7z 能直接扫描 150MB 前缀（code={direct_code}, entries={len(direct_entries)}），仍验证走最短内嵌切分路径")
res = SZ.smart_open(video_path, [])
check("issue1 smart_open 兼容无密码阶段", res["code"] == OK and res["mode"] == "embedded"
      and res["real_format"] == "zip" and len(res["entries"]) >= 2,
      f"code={res['code']} mode={res['mode']} fmt={res['real_format']} entries={len(res['entries'])}")
res2 = SZ.smart_open(video_path, ["123"])
check("issue1 smart_open 命中密码 123", res2["code"] == OK and res2["matched_password"] == "123"
      and res2["mode"] == "embedded",
      f"code={res2['code']} pwd={res2['matched_password']} mode={res2['mode']}")
out1 = os.path.join(WORK, "out_video")
ok, code, pwd, msg = extract_matches(res2["archive_used"], out1, ["123"])
check("issue1 解压视频内嵌 ZIP 内容完整", ok, f"code={code} pwd={pwd} msg={msg[:80]}")

# 尾部追加杂数据也应只切精确 ZIP 段
tail_path = os.path.join(WORK, "伪装视频带尾巴.mp4")
with open(tail_path, "wb") as out:
    out.write(b"VIDEO" * 10000)
    with open(base_zip, "rb") as f:
        out.write(f.read())
    out.write("下载后追加的中文".encode("utf-8") * 20)
res3 = SZ.smart_open(tail_path, [])
check("issue1 带尾部杂数据也能识别内嵌 ZIP", res3["code"] == OK and res3["mode"] == "embedded",
      f"code={res3['code']} mode={res3['mode']}")

# ---------------- issue #2: 插字分卷 ----------------
vol_dir = os.path.join(WORK, "polluted_vol")
os.makedirs(vol_dir, exist_ok=True)
big_src = os.path.join(vol_dir, "data.bin")
with open(big_src, "wb") as f:
    f.write(os.urandom(2 * 1024 * 1024 + 12345))  # 约 2MB，1MB 一卷 → 3 卷
base_vol = os.path.join(vol_dir, "OP452.7z")
r = subprocess.run([exe7, "a", "-t7z", "-mx1", "-v1m", base_vol, big_src],
                   capture_output=True)
check("issue2 生成标准 7z 分卷样本", r.returncode == 0, r.stderr.decode("utf-8", "ignore")[:120])
std_parts = sorted(f for f in os.listdir(vol_dir) if f.startswith("OP452.7z."))
check("issue2 标准分卷样本卷数", len(std_parts) >= 2, str(std_parts))
os.remove(big_src)
for f in std_parts:
    num = f.rsplit(".", 1)[1]
    os.rename(os.path.join(vol_dir, f), os.path.join(vol_dir, f"OP452.7z.删除汉字部分{num}"))
polluted_first = os.path.join(vol_dir, "OP452.7z.删除汉字部分001")
check("issue2 parse 插字分卷", parse_polluted_volume(os.path.basename(polluted_first)) ==
      ("OP452.7z", "删除汉字部分", 1))
res_vol = SZ.smart_open(polluted_first, [])
check("issue2 smart_open 插字分卷", res_vol["code"] == OK and res_vol.get("volume_renamed")
      and res_vol["entries"],
      f"code={res_vol['code']} mode={res_vol['mode']} entries={len(res_vol['entries'])}")
check("issue2 已自动改成标准卷名", os.path.isfile(os.path.join(vol_dir, "OP452.7z.001"))
      and not os.path.exists(polluted_first))
out2 = os.path.join(WORK, "out_vol")
ok, code, pwd, msg = extract_matches(res_vol["archive_used"], out2, [], want="data.bin")
check("issue2 插字分卷解压成功", ok, f"code={code} msg={msg[:80]}")
# 解压后大文件大小一致
if ok:
    got = os.path.getsize(os.path.join(out2, "data.bin"))
    check("issue2 分卷解压字节数一致", got == 2 * 1024 * 1024 + 12345, str(got))

# ---------------- issue #3: 文件夹递归扫描 ----------------
scan_dir = os.path.join(WORK, "scan_root")
os.makedirs(os.path.join(scan_dir, "子目录", "更深"), exist_ok=True)
os.makedirs(os.path.join(scan_dir, "分卷目录"), exist_ok=True)
shutil.copy2(base_zip, os.path.join(scan_dir, "子目录", "a.zip"))
shutil.copy2(base_zip, os.path.join(scan_dir, "子目录", "更深", "改名.dat"))
shutil.copy2(enc_zip, os.path.join(scan_dir, "密码包.mp4"))  # 普通zip改名mp4：头识别可认
with open(os.path.join(scan_dir, "普通文档.txt"), "w", encoding="utf-8") as f:
    f.write("not archive")
# 一个插字分卷组，只应返回第一卷
for i, f in enumerate(sorted(x for x in os.listdir(vol_dir) if x.startswith("OP452.7z.")), 1):
    shutil.copy2(os.path.join(vol_dir, f),
                 os.path.join(scan_dir, "分卷目录", f"OP452.7z.删除汉字部分{i:03d}"))
found, truncated = collect_archives_in_dir(scan_dir)
names = [os.path.relpath(p, scan_dir) for p in found]
check("issue3 递归找到所有子目录压缩包", len(found) == 4 and not truncated, str(names))
check("issue3 识别改成 .dat 的伪装压缩包",
      any(n.endswith("改名.dat") for n in names), str(names))
check("issue3 插字分卷只收第一卷且已整理",
      any("OP452.7z.001" in n for n in names)
      and not any("删除汉字部分" in n for n in names), str(names))
deduped = dedupe_volume_inputs(found)
check("issue3 批量路径去重保序", len(deduped) == len(found), f"{len(deduped)} vs {len(found)}")

cleanup_temps()
if failures:
    print(f"\n失败 {len(failures)} 项：{failures}")
    sys.exit(1)
print("\n全部通过")
