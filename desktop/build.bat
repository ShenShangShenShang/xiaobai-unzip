@echo off
chcp 65001 >nul
cd /d "%~dp0"

rem 主版本：Windows 10 / 11（x64）
rem Win7 版请用 build-win7.bat

echo === 安装依赖 ===
python -m pip install --upgrade pip -i https://pypi.tuna.tsinghua.edu.cn/simple
python -m pip install pyinstaller sv-ttk tkinterdnd2 lz4 zstandard -i https://pypi.tuna.tsinghua.edu.cn/simple
if errorlevel 1 goto fail

echo === 打包单文件 exe ===
python -m PyInstaller ^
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
  ui.py
if errorlevel 1 goto fail

echo.
echo === 完成 ===
echo 输出：dist\小白解压.exe
echo 单文件，7-Zip 引擎已内嵌，拷走即可运行
pause
exit /b 0

:fail
echo 打包失败，请检查上面的报错
pause
exit /b 1
