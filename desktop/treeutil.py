"""treeutil.py — 界面纯逻辑（不依赖 Tk，可单测）"""
import os
import re


def human_size(n: int) -> str:
    if n < 1024:
        return f"{n} B"
    n = float(n)
    for unit in ("KB", "MB", "GB", "TB"):
        n /= 1024.0
        if n < 1024:
            return f"{n:.1f} {unit}"
    return f"{n:.1f} PB"


def build_tree_rows(entries):
    """
    把条目列表转成可插入 Treeview 的行。
    返回 [(parent, iid, text, is_dir, size_text)]，parent 为空表示顶层。
    """
    rows = []
    inserted = set()
    for e in entries:
        parts = [p for p in str(e.path).replace("\\", "/").strip("/").split("/") if p]
        for i in range(len(parts)):
            sub = "/".join(parts[: i + 1])
            if sub in inserted:
                continue
            parent = "/".join(parts[:i]) if i > 0 else ""
            is_last = (i == len(parts) - 1)
            is_dir = e.is_dir if is_last else True
            text = ("📁 " if is_dir else "📄 ") + parts[i]
            size_text = "" if is_dir else human_size(e.size)
            rows.append((parent, sub, text, is_dir, size_text))
            inserted.add(sub)
    return rows


def collect_extract_items(checked, dir_map):
    """
    checked: 被勾选的 iid 集合
    dir_map: {iid: is_dir}
    返回传给 7z 的参数列表；目录用 path/*，被父目录覆盖的子项自动去重。
    """
    items = []
    for iid in sorted(checked):
        items.append(iid + "/*" if dir_map.get(iid) else iid)

    def covered(it):
        base = it[:-2] if it.endswith("/*") else it
        for other in items:
            if other == it or not other.endswith("/*"):
                continue
            o = other[:-2]
            if base != o and (base + "/").startswith(o + "/"):
                return True
        return False

    return [it for it in items if not covered(it)]


_STRIP_SUFS = (".001", ".002", ".003", ".7z", ".zip", ".rar", ".lz4", ".zst",
               ".zstd", ".gz", ".gzip", ".bz2", ".xz", ".lzma", ".tar", ".cab", ".z",
               ".mp4", ".mkv", ".avi", ".mov", ".wmv", ".flv", ".webm", ".m4v")

_KNOWN_ARC = r"7z|zip|rar|tar|gz|gzip|bz2|xz|lzma|lz4|zst|zstd|cab|tgz"


def default_out_dir(archive: str, entries=None, base_dir=None) -> str:
    """默认解压到哪。

    规则：
      · 包里只有一个文件、没有目录 → 直接摊在默认输出目录里，不套文件夹
      · 其余情况 → 默认输出目录下按包名建文件夹
      · 没设 base_dir 时，默认输出目录就是压缩包所在目录（旧规则）

    后缀可能被改成任何模样（.zip删除、.rar.lz4，甚至整个删掉），
    所以「剥后缀」只是尽力美化；万一算出来的路径跟源文件重名，
    改成「原名_解压」，绝不覆盖。
    """
    ap = os.path.abspath(archive)
    d = os.path.abspath(base_dir) if base_dir else os.path.dirname(ap)
    raw = os.path.basename(ap)

    # 单文件就直接放出来，不建文件夹
    if entries is not None:
        files = [e for e in entries if not getattr(e, "is_dir", False)]
        has_dir = any(getattr(e, "is_dir", False) for e in entries)
        if len(files) == 1 and not has_dir:
            return d

    stem = raw

    # 已知压缩后缀后面还拖着多余字符：截到后缀为止（xxx.zip删除 → xxx.zip）
    m = re.search(r"(?i)^(.+\.(?:" + _KNOWN_ARC + r"))(.*)$", stem)
    if m and m.group(2):
        stem = m.group(1)

    # 一层层剥尾巴上的压缩后缀
    changed = True
    while changed:
        changed = False
        low = stem.lower()
        for suf in _STRIP_SUFS:
            if low.endswith(suf) and len(stem) > len(suf):
                stem = stem[: -len(suf)]
                changed = True
                break

    if not stem.strip():
        stem = raw or "解压输出"

    out = os.path.join(d, stem)

    # 撞名兜底：不跟源文件重名
    if os.path.normcase(out) == os.path.normcase(ap):
        out = os.path.join(d, stem + "_解压")
        n = 2
        while os.path.normcase(out) == os.path.normcase(ap):
            out = os.path.join(d, f"{stem}_解压{n}")
            n += 1
    return out


def suggest_out_file(first_source: str, fmt: str = "7z", base_dir=None) -> str:
    base = os.path.basename(first_source.rstrip("\\/")) or "archive"
    for suf in (".7z", ".zip", ".rar"):
        if base.lower().endswith(suf):
            base = base[: -len(suf)]
            break
    d = os.path.abspath(base_dir) if base_dir else os.path.dirname(os.path.abspath(first_source))
    return os.path.join(d, base + "." + fmt)
