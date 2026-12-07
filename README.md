# 小白解压

> 给「不会解压的人」用的傻瓜式解压 / 压缩工具。电脑版 + 手机版 + Linux 版。
> **源码开放，但禁止商用**（PolyForm Noncommercial License 1.0.0）。
> 制作者：**神殇**　反馈与建议：**QQ 群 908745038**
>
> 当前版本：电脑版 **v1.8.2** / 安卓版 **v2.7.2** / Linux **v1.8.2**

## 下载（按设备选）

不用看说明，文件名里直接写了系统。点下面表格里对应的名字即可。

| 你的设备 | 下载这个文件 |
| --- | --- |
| Windows 10 / 11（64 位） | **[XiaoBaiJieya-Windows-10-11-x64.exe](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.7.1/XiaoBaiJieya-Windows-10-11-x64.exe)** |
| Windows 7（64 位） | **[XiaoBaiJieya-Windows-7-x64.exe](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v1.8.2/XiaoBaiJieya-Windows-7-x64.exe)** |
| Linux（64 位） | **[XiaoBaiJieya-Linux-x86_64.tar.gz](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.7.1/XiaoBaiJieya-Linux-x86_64.tar.gz)** |
| 安卓手机 | **[XiaoBaiJieya-Android.apk](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.7.2/XiaoBaiJieya-Android.apk)** |
| Windows 使用说明 | [XiaoBaiJieya-Manual-Windows.txt](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.7.1/XiaoBaiJieya-Manual-Windows.txt) |
| 安卓使用说明 | [XiaoBaiJieya-Manual-Android.txt](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.7.2/XiaoBaiJieya-Manual-Android.txt) |
| 安卓测试报告 | [XiaoBaiJieya-TestReport-Android.txt](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.7.2/XiaoBaiJieya-TestReport-Android.txt) |
| 安卓文件校验值 | [SHA256SUMS.txt](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.7.2/SHA256SUMS.txt) |

- **Windows 版**：单文件 exe，7-Zip 已内置，下载后双击就能用，不用另装任何东西。
- **安卓版**：测试签名，安装前先卸载旧版本；v2.7.2 可直接覆盖 2.7.0 / 2.7.1。
- **Linux 版**：在 Ubuntu 22.04 x86_64 实机构建，内置静态 7zz。解压后运行 `XiaoBaiJieya-Linux-x86_64`；如果没有执行权限，先在终端执行 `chmod +x XiaoBaiJieya-Linux-x86_64`。其他发行版可能需要补 glibc/Tk 依赖。

## 为什么做

起初是因为 Bandizip 免费版的密码本只能存一个密码，多密码要付费。我觉得为这一个功能去付费没有必要，于是自己手搓了一个。

人总是会在某个瞬间，明白自己生来是为什么而存在。于是我想到了那些不会解压缩的小白——他们不会解压，也不会压缩。

我想做一个傻瓜式的、适合小白的解压缩工具。以后做的东西，也尽量服务所有人，而不是少部分人。

所以特意加了多层嵌套解压和自适应纠正压缩包后缀名；压缩、解压尽可能单击化，减少按键次数和选择。

## 它是什么

- **电脑版**：单页界面。拖一个包进来，底下就三个大按钮：`全解` / `解压选中` / `压缩`。可切暗色模式。
- **手机版**：点「选择压缩包」，或从 QQ / 微信 / 浏览器里「用其他应用打开」直接选它；同样支持压缩、分卷、密码本。
- 三端功能对齐：解压、递归剥壳、密码本轮询、7z/zip 压缩、三档压缩、分卷、加密。

## 怎么用

### 电脑版

1. 打开 `XiaoBaiJieya-Windows-10-11-x64.exe`（Win7 用 `XiaoBaiJieya-Windows-7-x64.exe`）。单文件，7-Zip 引擎已内置，不用另装。
2. 把压缩包拖进窗口（也可以点「选择压缩包」，或把文件拖到 exe 图标上）。
3. 想整包解开就点 **全解**；只想解一部分，就在列表里双击勾选，再点 **解压选中**。
4. 要打包就点 **压缩**：添加文件/文件夹 → 选 7z 或 zip → 选档位、是否分卷、密码 → 开始。
5. 结果默认落在 `Download/小白解压/`（或源文件旁，取决于入口）。

### 手机版

1. 安装 `XiaoBaiJieya-Android.apk`，首次进入按提示给「所有文件访问」权限。
2. 点 **选择压缩包**，或在别的应用里「用其他应用打开 → 小白解压」。
3. 解压完在结果卡里点「打开文件夹」；系统认不出文件管理器时，会给出可复制的路径 / 内嵌目录列表。
4. 要压缩点 **新建压缩包（打包）**：添加文件或文件夹 → 格式 / 档位 / 分卷 / 密码 → 开始。

### Linux

```bash
mkdir xiaobai-jieya
tar -xzf XiaoBaiJieya-Linux-x86_64.tar.gz -C xiaobai-jieya
cd xiaobai-jieya
chmod +x XiaoBaiJieya-Linux-x86_64
./XiaoBaiJieya-Linux-x86_64
```

## 功能

### 解压

- 格式：zip / 7z / rar（含 rar5） / tar / gz / bz2 / xz / lz4 / zstd / iso / cab
- 分卷：`xxx.7z.001` 这类，指定第一卷即整组解；缺卷会指出缺哪一卷
- **伪装识别**：后缀被改坏也认——先按原样试，再读文件头判真实格式，仍不行就复制临时副本改名再试（原文件不动）
- **递归解到底**：解出来的还是压缩包就继续拆，最多 5 层，中间包解完即删
- 包内目录树，可只勾一个文件夹/文件解压
- 双进度条：总进度 + 当前文件
- 批量：一次多选/多拖，各自解到源文件旁的同名文件夹

### 密码本

- 条数不限，带备注、命中次数、最近命中时间
- 打开加密包时逐条轮询，命中即记住，下次优先用
- 全没命中才弹框要密码，输对了自动存进来
- 支持导入 txt（每行一条），存在程序目录的 `passwords.json`

### 压缩

- 格式：7z / zip（**不支持创建 rar**，7-Zip 本身没有这个能力）
- 三档：仅储存 / 快速压缩 / 极限压缩
- 线程：自动 `n-1`
- 分卷：100MB / 500MB / 1GB / 4GB / 10GB
- 可选密码（7z 同时加密文件名 `-mhe=on`）

### 界面（v1.8）

- 电脑版：单页 + 底部三个大按钮；右上角一键切换浅色 / 暗色，选择会记住
- 手机版：品牌头、卡片式布局、更大的主按钮；「关于」里写明了制作者、反馈与建议群和仓库地址

## 目录结构

仓库里放完整源码，安装包放 Releases。

```text
.
├─ desktop/           电脑版（Python + Tkinter）
│  ├─ ui.py           单页界面 / 暗色模式
│  ├─ core.py         7-Zip 封装：列表、解压、压缩、密码本
│  ├─ treeutil.py     目录树与解压项计算
│  ├─ test_*.py       自动化测试
│  ├─ build.bat       Win10/11 打包（Python 3.13）
│  ├─ build-win7.bat  Win7 打包（Python 3.9 + PyInstaller 5.13.2）
│  └─ build-linux.sh Linux x86_64 打包（系统 Python 3.10 + 静态 7zz）
└─ android/           手机版（原生 Android，纯 Java）
   ├─ app/src/main/java/com/shenshang/lvxia/
   ├─ app/src/main/res/
   ├─ app/src/test/java/com/shenshang/lvxia/
   └─ app/build.gradle
```

> `desktop/bin/7z.exe` 与 `desktop/bin/7z.dll` 是 7-Zip 官方二进制，已随 `desktop/` 一并纳入仓库；也可以从 7-Zip 官网更新。

## 从源码运行 / 构建

电脑版：

```bat
cd desktop
python -m pip install pyinstaller sv-ttk tkinterdnd2 lz4 zstandard
python ui.py
```

打包单文件 exe：

```bat
python -m PyInstaller --noconfirm --clean -F -w --name "小白解压" ^
  --icon "assets/app.ico" ^
  --add-binary "bin/7z.exe;bin" --add-binary "bin/7z.dll;bin" ^
  --collect-all tkinterdnd2 --collect-all sv_ttk ^
  --hidden-import lz4.frame --hidden-import lz4.block --hidden-import zstandard ^
  ui.py
```

Win7 版把 `python` 换成 `C:\Py39\python.exe`，并加 `--distpath dist_win7 --workpath build_win7`。

手机版：

```bash
cd android
gradle assembleRelease   # JDK 17 + SDK 34
```

## 已知限制

- rar 只能解、不能压（7-Zip 的能力边界）
- Android 没有「打开文件夹」的标准接口，部分系统只会弹网盘；此时用应用内目录列表或复制路径
- 手机版 APK 为测试签名，装之前先卸旧版
- Linux 版在 Ubuntu 22.04 x86_64 实机验证；其他发行版可能需要补 glibc/Tk 依赖

## 开源协议

本项目源码开放，但**禁止任何商业用途**，协议为 [PolyForm Noncommercial License 1.0.0](LICENSE)。

- 允许：个人学习、研究、修改、非商业分享（需保留署名与本协议）
- 禁止：售卖、付费分发、集成进商业产品或商业服务、用本项目提供收费服务
- 商业授权：联系作者（QQ 群 908745038）

## 反馈与建议

有 bug、建议或想加功能，加 QQ 群 **908745038**。
