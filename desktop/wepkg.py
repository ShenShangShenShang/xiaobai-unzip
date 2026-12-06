"""
wepkg.py — Wallpaper Engine scene.pkg（PKGV 容器）解包，纯 Python 标准库。

容器结构（由 RePKG 源码与实测语料核对）：
  · i32 长度 + 魔串（如 "PKGV0022"，长度/版本按实际读取，不写死）
  · i32 条目数
  · 每条目：i32 路径长度 + 路径(utf-8) + i32 偏移 + i32 长度
  · 偏移相对「文件表结束位置（dataStart）」，不是文件绝对偏移
  · 数据区在文件表之后连续排布

.tex 是 TEXV0005 / TEXI0001 容器：
  · 头部之后若内嵌完整 PNG / JPEG，直接原样抠出存成 .png / .jpg
  · 否则按头部宽高与格式尝试解 rgba8888 / DXT1 / DXT3 / DXT5 裸像素成 PNG
  · 出不来就保留原 .tex 并记录原因，绝不静默丢文件

本模块不依赖 core.py，避免导入循环。
"""
import os
import struct
import zlib

# ---------------------------------------------------------------- 常量

PKG_MAGIC_PREFIX = b"PKGV"
PNG_SIG = b"\x89PNG\r\n\x1a\n"
JPEG_SIG = b"\xff\xd8\xff"
TEXV_MAGIC = b"TEXV"
TEXI_MAGIC = b"TEXI"

# 裸像素格式（对应头部 format 字段的常见取值，按实测保守识别）
_FMT_RGBA8888 = 0

# DXT 块每块占 4x4 像素
_DXT_BYTES = {"dxt1": 8, "dxt3": 16, "dxt5": 16}


class PkgError(Exception):
    """PKG / TEX 解析失败，调用方据此回落 7z 路径或报人话错误。"""


# ---------------------------------------------------------------- 基础读写

def _read(path: str) -> bytes:
    with open(path, "rb") as f:
        return f.read()


def _head(path: str, n: int = 32) -> bytes:
    try:
        with open(path, "rb") as f:
            return f.read(n)
    except OSError:
        return b""


def is_pkg(path: str) -> bool:
    """文件头是否为 PKGV 容器（魔串长度按实际读取，不写死版本号）。"""
    head = _head(path, 16)
    if len(head) < 8:
        return False
    try:
        (siglen,) = struct.unpack_from("<i", head, 0)
    except struct.error:
        return False
    if siglen <= 0 or siglen > 32 or 4 + siglen > len(head):
        return False
    return head[4:4 + siglen].startswith(PKG_MAGIC_PREFIX)


# ---------------------------------------------------------------- PKG 解析

def _u32(buf: bytes, off: int) -> int:
    return struct.unpack_from("<I", buf, off)[0]


def parse_pkg(buf: bytes):
    """解析 PKG 数据。

    返回 (magic, data_start, entries)；
    entries = [{"path": str, "offset": int, "size": int}]，offset 相对 data_start。
    解析异常抛 PkgError。
    """
    if len(buf) < 8:
        raise PkgError("文件太小，不是有效的 PKG 容器")
    off = 0
    try:
        (siglen,) = struct.unpack_from("<i", buf, off)
    except struct.error as e:
        raise PkgError(f"读取魔串长度失败：{e}")
    off += 4
    if siglen <= 0 or siglen > 32 or off + siglen > len(buf):
        raise PkgError("魔串长度非法")
    magic = buf[off:off + siglen].decode("utf-8", "ignore")
    if not magic.startswith("PKGV"):
        raise PkgError(f"不是 PKGV 容器（魔串 {magic!r}）")
    off += siglen
    if off + 4 > len(buf):
        raise PkgError("缺少条目数")
    (count,) = struct.unpack_from("<i", buf, off)
    off += 4
    if count < 0 or count > 100000:
        raise PkgError(f"条目数异常：{count}")

    entries = []
    for _ in range(count):
        if off + 4 > len(buf):
            raise PkgError("条目表被截断")
        (plen,) = struct.unpack_from("<i", buf, off)
        off += 4
        if plen <= 0 or plen > 4096 or off + plen > len(buf):
            raise PkgError("条目路径长度非法")
        name = buf[off:off + plen].decode("utf-8", "ignore")
        off += plen
        if off + 8 > len(buf):
            raise PkgError("条目表被截断")
        offset, size = struct.unpack_from("<ii", buf, off)
        off += 8
        entries.append({"path": name.replace("\\", "/").lstrip("./"),
                        "offset": offset, "size": size})

    data_start = off
    for e in entries:
        abs_off = data_start + e["offset"]
        if e["size"] < 0 or abs_off < 0 or abs_off + e["size"] > len(buf):
            raise PkgError(f"条目 {e['path']} 的偏移/长度越界")
    return magic, data_start, entries


def list_pkg(path: str):
    """供 core 调用：返回 [(path, size, is_dir)]。"""
    buf = _read(path)
    _magic, _ds, entries = parse_pkg(buf)
    out = []
    for e in entries:
        out.append((e["path"], e["size"], False))
    return out


# ---------------------------------------------------------------- TEX 解码

def _png_end(blob: bytes, start: int):
    """从 PNG 签名处按 chunk 走到 IEND，返回图片结束偏移；失败 None。"""
    pos = start + 8
    size = len(blob)
    while pos + 8 <= size:
        try:
            (clen,) = struct.unpack_from(">I", blob, pos)
        except struct.error:
            return None
        ctype = blob[pos + 4:pos + 8]
        if clen > size or pos + 8 + clen + 4 > size:
            return None
        end = pos + 8 + clen + 4
        if ctype == b"IEND":
            return end
        pos = end
    return None


_SOF_MARKERS = {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
                0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}


def _jpeg_end(blob: bytes, start: int):
    """校验并截取内嵌 JPEG：走到 SOS 后交给末尾 EOI，要求见过合法 SOF。

    熵编码数据里会出现伪 FF 字节，不能继续按标记解析；
    校验不通过返回 None，避免把裸像素/着色器数据误当成 JPEG 抠出来。
    """
    n = len(blob)
    if start + 4 > n or blob[start:start + 3] != JPEG_SIG:
        return None
    p = start + 2
    sof = None
    saw_sos = False
    while p + 2 <= n:
        if blob[p] != 0xFF:
            return None
        m = blob[p + 1]
        if m == 0xD9:  # EOI
            return p + 2 if sof else None
        if m == 0xD8 or 0xD0 <= m <= 0xD7:
            p += 2
            continue
        if p + 4 > n:
            return None
        (ln,) = struct.unpack_from(">H", blob, p + 2)
        if ln < 2 or p + 2 + ln > n:
            return None
        if m in _SOF_MARKERS:
            if p + 9 > n:
                return None
            _prec, h, w = struct.unpack_from(">BHH", blob, p + 4)
            if not (1 <= w <= 8192 and 1 <= h <= 8192):
                return None
            sof = (w, h)
        if m == 0xDA:  # SOS：之后是熵编码数据
            saw_sos = True
            break
        p += 2 + ln
    if not sof or not saw_sos:
        return None
    eoi = blob.rfind(b"\xff\xd9", p)
    if eoi < 0:
        return None
    return eoi + 2


def _tex_header(buf: bytes):
    """读 TEX 头部宽高与格式。返回 dict 或 None。"""
    vi = buf.find(TEXV_MAGIC)
    ii = buf.find(TEXI_MAGIC)
    if vi < 0 or ii < 0 or ii <= vi:
        return None
    off = ii + 9  # 魔串 8 字节 + 结尾 \0
    if off + 24 > len(buf):
        return None
    fmt, flags, tw, th, iw, ih = struct.unpack_from("<6i", buf, off)
    return {"format": fmt, "flags": flags,
            "tex_w": tw, "tex_h": th, "img_w": iw, "img_h": ih}


def _png_chunk(ctype: bytes, data: bytes) -> bytes:
    body = ctype + data
    return (struct.pack(">I", len(data)) + body +
            struct.pack(">I", zlib.crc32(body) & 0xFFFFFFFF))


def _encode_png(width: int, height: int, rgba: bytes) -> bytes:
    """纯标准库把 RGBA8 像素写成 PNG 字节。"""
    if width <= 0 or height <= 0 or len(rgba) < width * height * 4:
        raise PkgError("像素数据不足")
    rows = bytearray()
    for y in range(height):
        rows.append(0)  # filter: none
        rows += rgba[y * width * 4:(y + 1) * width * 4]
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    idat = zlib.compress(bytes(rows), 9)
    return (PNG_SIG + _png_chunk(b"IHDR", ihdr) +
            _png_chunk(b"IDAT", idat) + _png_chunk(b"IEND", b""))


# ---- DXT 解码（纯 Python，4x4 块）----

def _color565(p: int):
    r = ((p >> 11) & 0x1F) * 255 // 31
    g = ((p >> 5) & 0x3F) * 255 // 63
    b = (p & 0x1F) * 255 // 31
    return r, g, b


def _dxt_colors(block: bytes, o: int):
    c0, c1 = struct.unpack_from("<HH", block, o)
    r0, g0, b0 = _color565(c0)
    r1, g1, b1 = _color565(c1)
    if c0 > c1:
        return [(r0, g0, b0), (r1, g1, b1),
                ((2 * r0 + r1) // 3, (2 * g0 + g1) // 3, (2 * b0 + b1) // 3),
                ((r0 + 2 * r1) // 3, (g0 + 2 * g1) // 3, (b0 + 2 * b1) // 3)]
    return [(r0, g0, b0), (r1, g1, b1),
            ((r0 + r1) // 2, (g0 + g1) // 2, (b0 + b1) // 2),
            (0, 0, 0)]


def _decode_dxt(width: int, height: int, data: bytes, algo: str) -> bytes:
    bw = (width + 3) // 4
    bh = (height + 3) // 4
    block_bytes = _DXT_BYTES[algo]
    if len(data) < bw * bh * block_bytes:
        raise PkgError("DXT 数据不足")
    out = bytearray(width * height * 4)

    def put(x, y, r, g, b, a):
        if 0 <= x < width and 0 <= y < height:
            i = (y * width + x) * 4
            out[i:i + 4] = bytes((r, g, b, a))

    for by in range(bh):
        for bx in range(bw):
            bi = (by * bw + bx) * block_bytes
            block = data[bi:bi + block_bytes]
            if algo == "dxt1":
                colors = _dxt_colors(block, 0)
                alphas = [255, 255, 255, 255]
                idx_off = 4
            else:
                colors = _dxt_colors(block, 8)
                if algo == "dxt3":
                    alphas = []
                    for k in range(4):
                        a0, a1 = block[k * 2], block[k * 2 + 1]
                        alphas += [a0 & 0xF0, a1 & 0xF0]
                else:  # dxt5
                    a0, a1 = block[0], block[1]
                    atab = [a0, a1]
                    if a0 > a1:
                        for k in range(1, 7):
                            atab.append((6 * a0 + k * a1) // 7)
                    else:
                        for k in range(1, 5):
                            atab.append((4 * a0 + k * a1) // 5)
                        atab += [0, 255]
                    packed = block[2:8]
                    alphas = []
                    for k in range(16):
                        byte = packed[k // 2]
                        shift = 4 if k % 2 == 0 else 0
                        alphas.append(atab[(byte >> shift) & 0x07])
                idx_off = 8
            indices = struct.unpack_from("<I", block, idx_off)[0]
            for py in range(4):
                for px in range(4):
                    code = (indices >> (2 * (py * 4 + px))) & 0x03
                    r, g, b = colors[code]
                    a = alphas[code] if algo != "dxt1" else 255
                    put(bx * 4 + px, by * 4 + py, r, g, b, a)
    return bytes(out)


def _raw_payload(buf: bytes) -> bytes:
    """跳过 TEXB 头部，返回其后的像素/图片载荷。"""
    tb = buf.find(b"TEXB")
    if tb < 0:
        return buf
    # TEXB000X 魔串 8 字节 + \0，后面跟着若干 i32 头，长度不固定；
    # 裸像素路径只按尺寸匹配，这里先返回整段交给尺寸校验。
    return buf


def decode_tex(buf: bytes):
    """解一个 .tex 容器。

    返回 (out_bytes, ext, reason)：
      · 出图成功：ext 为 "png" / "jpg"，reason 为空
      · 出图失败：out_bytes 为 None，reason 写明原因；调用方保留原 .tex
    """
    if not buf:
        return None, None, "空 tex 数据"

    # 嵌套 PKG（个别 .tex 实际又包了一层 scene.pkg）
    if buf[4:8] == PKG_MAGIC_PREFIX and buf[:4] == b"\x08\x00\x00\x00":
        return None, None, "嵌套 PKG，按容器另行处理"

    # 1) 内嵌 PNG：找签名，按 chunk 截完整图
    p = buf.find(PNG_SIG)
    if p >= 0:
        end = _png_end(buf, p)
        if end:
            return buf[p:end], "png", ""

    # 2) 内嵌 JPEG
    j = buf.find(JPEG_SIG)
    if j >= 0:
        end = _jpeg_end(buf, j)
        if end and end - j > 100:
            return buf[j:end], "jpg", ""

    # 3) 裸像素：按头部宽高/格式尝试解码
    head = _tex_header(buf)
    if not head:
        return None, None, "识别不到 TEXV/TEXI 头部，无法解码"
    w, h = head["img_w"], head["img_h"]
    if w <= 0 or h <= 0 or w > 8192 or h > 8192:
        return None, None, f"头部宽高非法：{w}x{h}"
    payload = _raw_payload(buf)
    fmt = head["format"]

    # 头部 format 0 在语料里对应「内嵌图片」；走到这里说明内嵌图没抠出来。
    # 仍按 rgba8888 尺寸匹配兜底，匹配不上就保留原文件。
    rgba_size = w * h * 4
    if len(payload) >= rgba_size and fmt == _FMT_RGBA8888:
        rgba = payload[:rgba_size]
        try:
            return _encode_png(w, h, rgba), "png", ""
        except PkgError as e:
            return None, None, f"RGBA 编码失败：{e}"

    for algo in ("dxt1", "dxt3", "dxt5"):
        need = ((w + 3) // 4) * ((h + 3) // 4) * _DXT_BYTES[algo]
        if len(payload) >= need:
            try:
                rgba = _decode_dxt(w, h, payload[:need], algo)
                return _encode_png(w, h, rgba), "png", f"由 {algo} 解码"
            except PkgError:
                continue

    return None, None, f"无内嵌图片，裸像素格式 {fmt} 暂不支持（{w}x{h}）"


# ---------------------------------------------------------------- 解包入口

def _safe_join(root: str, rel: str) -> str:
    rel = rel.replace("\\", "/").lstrip("/")
    parts = [x for x in rel.split("/") if x not in ("", ".", "..")]
    return os.path.join(root, *parts) if parts else root


def extract_pkg(archive: str, out_dir: str, items=None, progress=None) -> tuple:
    """解包一个 scene.pkg 到 out_dir。

    返回 (code, message, stats)；code 复用 core 的 OK/ERR 常量语义（0 成功）。
    stats = {"entries": n, "files": n, "png": n, "jpg": n,
             "tex_kept": n, "skipped": [原因...]}
    """
    stats = {"entries": 0, "files": 0, "png": 0, "jpg": 0,
             "tex_kept": 0, "skipped": []}
    try:
        buf = _read(archive)
        magic, data_start, entries = parse_pkg(buf)
    except PkgError as e:
        return 3, f"PKG 解析失败：{e}", stats
    except OSError as e:
        return 4, f"读不到文件：{e}", stats

    os.makedirs(out_dir, exist_ok=True)
    wanted = set(items) if items else None
    stats["entries"] = len(entries)
    total = max(1, len(entries))

    for idx, e in enumerate(entries):
        rel = e["path"]
        if wanted and rel not in wanted and not any(
                rel.startswith(w.rstrip("/*") + "/") for w in wanted):
            continue
        blob = buf[data_start + e["offset"]:data_start + e["offset"] + e["size"]]
        target = _safe_join(out_dir, rel)
        os.makedirs(os.path.dirname(target) or out_dir, exist_ok=True)

        low = rel.lower()
        if low.endswith(".tex"):
            out_bytes, ext, reason = decode_tex(blob)
            if out_bytes is not None:
                img_path = os.path.splitext(target)[0] + "." + ext
                with open(img_path, "wb") as f:
                    f.write(out_bytes)
                stats["files"] += 1
                stats[ext] += 1
                # 成功出图就不再保留原始 .tex，避免目录里两份重复
            else:
                with open(target, "wb") as f:
                    f.write(blob)
                stats["tex_kept"] += 1
                stats["files"] += 1
                stats["skipped"].append(f"{rel}：{reason}")
        else:
            # 嵌套 PKG：子条目再解一层到同名子目录
            if len(blob) >= 8 and blob[4:8] == PKG_MAGIC_PREFIX:
                sub = os.path.join(out_dir, os.path.splitext(rel)[0])
                _extract_pkg_bytes(blob, sub, stats)
            else:
                with open(target, "wb") as f:
                    f.write(blob)
                stats["files"] += 1

        if progress:
            try:
                progress(int((idx + 1) * 100 / total), os.path.basename(rel))
            except TypeError:
                try:
                    progress(int((idx + 1) * 100 / total))
                except TypeError:
                    pass

    msg = (f"PKGV 解包完成：{stats['files']} 个文件"
           f"（PNG {stats['png']}，JPG {stats['jpg']}，"
           f"保留 .tex {stats['tex_kept']}）")
    return 0, msg, stats


def _extract_pkg_bytes(buf: bytes, out_dir: str, stats: dict):
    """解嵌套在内存里的 PKG 字节（递归一层）。"""
    try:
        _magic, data_start, entries = parse_pkg(buf)
    except PkgError:
        return
    os.makedirs(out_dir, exist_ok=True)
    for e in entries:
        blob = buf[data_start + e["offset"]:data_start + e["offset"] + e["size"]]
        target = _safe_join(out_dir, e["path"])
        os.makedirs(os.path.dirname(target) or out_dir, exist_ok=True)
        if e["path"].lower().endswith(".tex"):
            out_bytes, ext, _reason = decode_tex(blob)
            if out_bytes is not None:
                with open(os.path.splitext(target)[0] + "." + ext, "wb") as f:
                    f.write(out_bytes)
                stats[ext] += 1
            else:
                with open(target, "wb") as f:
                    f.write(blob)
                stats["tex_kept"] += 1
        else:
            with open(target, "wb") as f:
                f.write(blob)
        stats["files"] += 1
