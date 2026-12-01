@echo off
chcp 65001 >nul
cd /d "%~dp0"

rem Windows 7 SP1 (x64) 专用打包脚本
rem Python 3.13 起官方最低系统已是 Windows 10，所以 Win7 版必须用 3.9 打包。
rem PyInstaller 也必须降到 5.13.2，6.x 的 bootloader 在 Win7 上不保证能起。
rem
rem 需要先把 Python 3.9 装到 C:\Py39，没有的话改下面这行路径。

set PY=C:\Py39\python.exe

if not exist "%PY%" (
    echo 找不到 %PY%
    echo 请安装 Python 3.9.13 x64，或修改本脚本里的 PY 路径
    pause
    exit /b 1
)

echo === 安装依赖 ===
"%PY%" -m pip install --upgrade pip -i https://pypi.tuna.tsinghua.edu.cn/simple
"%PY%" -m pip install "pyinstaller==5.13.2" sv-ttk tkinterdnd2 lz4 zstandard -i https://pypi.tuna.tsinghua.edu.cn/simple
if errorlevel 1 goto fail

echo === 打包 Win7 版 ===
"%PY%" -m PyInstaller ^
  --noconfirm --clean ^
  -F -w ^
  --name "小白解压" ^
  --icon "assets\app.ico" ^
  --add-binary "bin\7z.exe;bin" ^
  --add-binary "bin\7z.dll;bin" ^
  --collect-all tkinterdnd2 ^
  --collect-all sv_ttk ^
  --hidden-import lz4.frame ^
  --hidden-import lz4.block ^
  --hidden-import zstandard ^
  --distpath dist_win7 ^
  --workpath build_win7 ^
  ui.py
if errorlevel 1 goto fail

echo.
echo === 完成 ===
echo 输出：dist_win7\小白解压.exe
echo.
echo Win7 机器上第一次运行前还需要系统补丁：
echo   KB2533623   Python 3.9 的运行前提
echo   KB2999226   Universal C Runtime，缺了会报 api-ms-win-crt-*.dll 缺失
echo   或直接装 VC++ 2015-2022 Redistributable x64 一并解决
pause
exit /b 0

:fail
echo 打包失败，请检查上面的报错
pause
exit /b 1
