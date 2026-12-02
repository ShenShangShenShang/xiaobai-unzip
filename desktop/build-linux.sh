#!/usr/bin/env bash
# 小白解压 · Linux x86_64 构建脚本（Ubuntu 22.04 实机验证）
# 注意：必须用系统自带 Python（/usr/bin/python3），不要用 uv/pyenv 管理的
# Python；后者自带的 Tk 可能与 X11/XCB 链接不完整，创建 Entry 控件会崩。
set -euo pipefail
cd "$(dirname "$0")"

PYTHON="${PYTHON:-/usr/bin/python3}"
VENV=".build-venv"
BUILD_TOOLS=".build-tools"
SEVENZ="${SEVENZ:-}"

if ! command -v "$PYTHON" >/dev/null 2>&1; then
  echo "找不到 Python：$PYTHON" >&2
  exit 1
fi
if ! "$PYTHON" -c 'import tkinter' >/dev/null 2>&1; then
  echo "缺少 Tk：请先执行 sudo apt-get install python3-tk" >&2
  exit 1
fi

if [ -z "$SEVENZ" ]; then
  SEVENZ="$(command -v 7zz || true)"
fi
if [ -z "$SEVENZ" ] || [ ! -x "$SEVENZ" ]; then
  mkdir -p "$BUILD_TOOLS"
  if [ ! -x "$BUILD_TOOLS/7zz" ]; then
    echo "未找到 7zz，下载 7-Zip 26.02 Linux x64 静态引擎……"
    curl -L --fail --retry 3 -o "$BUILD_TOOLS/7z.tar.xz" \
      "https://www.7-zip.org/a/7z2602-linux-x64.tar.xz"
    tar -xJf "$BUILD_TOOLS/7z.tar.xz" -C "$BUILD_TOOLS"
    cp "$BUILD_TOOLS/7zzs" "$BUILD_TOOLS/7zz"
    chmod +x "$BUILD_TOOLS/7zz"
  fi
  SEVENZ="$BUILD_TOOLS/7zz"
fi

"$PYTHON" -m venv "$VENV"
"$VENV/bin/pip" install --no-cache-dir --disable-pip-version-check \
  pyinstaller sv-ttk tkinterdnd2 lz4 zstandard

rm -rf build dist
"$VENV/bin/python" -m PyInstaller --noconfirm --clean -F -w --name "小白解压" \
  --collect-all tkinterdnd2 --collect-all sv_ttk \
  --hidden-import lz4.frame --hidden-import lz4.block --hidden-import zstandard \
  --add-binary "$SEVENZ:bin" \
  ui.py

rm -rf build "小白解压.spec"
tar -C dist -czf "小白解压-linux-x86_64.tar.gz" "小白解压"
echo "构建完成：dist/小白解压"
echo "发布包：小白解压-linux-x86_64.tar.gz"
