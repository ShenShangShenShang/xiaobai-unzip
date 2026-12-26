# 小白解压

> 给「不会解压的人」用的傻瓜式解压 / 压缩工具。电脑版 + 手机版 + Linux 版。
> **源码开放，但禁止商用**（PolyForm Noncommercial License 1.0.0）。
> 制作者：**神殇**　反馈与建议：**QQ 群 908745038**
>
> 当前版本：电脑版 **v2.10.8** / 安卓版 **v2.10.11** / Linux **v2.8.0**

## 下载（按设备选）

不用看说明，文件名里直接写了系统。点下面表格里对应的名字即可。

| 你的设备 | 下载这个文件 |
| --- | --- |
| Windows 10 / 11（64 位） | **[XiaoBaiJieya-Windows-10-11-x64.exe](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.8.0/XiaoBaiJieya-Windows-10-11-x64.exe)** |
| Windows 7（64 位） | **[XiaoBaiJieya-Windows-7-x64.exe](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v1.8.2/XiaoBaiJieya-Windows-7-x64.exe)** |
| Linux（64 位） | **[XiaoBaiJieya-Linux-x86_64.tar.gz](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.8.0/XiaoBaiJieya-Linux-x86_64.tar.gz)** |
| 安卓手机 | **[XiaoBaiJieya-Android.apk](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.10.11/XiaoBaiJieya-Android.apk)** |
| Windows 使用说明 | [XiaoBaiJieya-Manual-Windows.txt](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.8.0/XiaoBaiJieya-Manual-Windows.txt) |
| 安卓使用说明 | [XiaoBaiJieya-Manual-Android.txt](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.8.0/XiaoBaiJieya-Manual-Android.txt) |
| 安卓测试报告 | [XiaoBaiJieya-TestReport-Android.txt](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.8.0/XiaoBaiJieya-TestReport-Android.txt) |
| 安卓文件校验值 | [SHA256SUMS.txt](https://github.com/ShenShangShenShang/xiaobai-unzip/releases/download/v2.10.11/SHA256SUMS.txt) |

- **Windows 版**：单文件 exe，7-Zip 已内置，下载后双击就能用，不用另装任何东西。
- **安卓版**：正式签名，与旧版同证书，可直接覆盖升级。
- **Linux 版**：在 Ubuntu 22.04 x86_64 实机构建，内置静态 7zz。解压后运行 `XiaoBaiJieya-Linux-x86_64`；如果没有执行权限，先在终端执行 `chmod +x XiaoBaiJieya-Linux-x86_64`。其他发行版可能需要补 glibc/Tk 依赖。

## 为什么做

起初是因为 Bandizip 免费版的密码本只能存一个密码，多密码要付费。我觉得为这一个功能去付费没有必要，于是自己手搓了一个。

人总是会在某个瞬间，明白自己生来是为什么而存在。于是我想到了那些不会解压缩的小白——他们不会解压，也不会压缩。

我想做一个傻瓜式的、适合小白的解压缩工具。以后做的东西，也尽量服务所有人，而不是少部分人。

所以特意加了多层嵌套解压和自适应纠正压缩包后缀名；压缩、解压尽可能单击化，减少按键次数和选择。

## 它是什么

- **电脑版**：左右分栏。左列「选择压缩包」+ 包名 + 解压到 + 两个勾选，底部「全部解压」/「解压选中」；右列直接看包内目录树（子文件夹按层级缩进）。底部通栏三行进度：当前压缩包 → 嵌套层数 → 总进度。可切暗色模式。
- **手机版**：点「选择压缩包」，或从 QQ / 微信 / 浏览器里「用其他应用打开」直接选它；同样支持压缩、分卷（按大小 / 按数量）、嵌套层数、密码本、解压后校验和压缩后校验。
- 三端功能对齐：解压、递归剥壳、密码本轮询、7z/zip 压缩、三档压缩、分卷、加密、批量。安卓版同步了电脑版的默认解压目录 / 默认压缩目录、本次解压到 / 本次压缩到、密码本备注 / 命中次数 / 导入 txt、压缩线程（默认和最高 N-1）、压缩后生成 `.sha256` 与「拖我校验.bat」。

## 怎么用

### 电脑版

1. 打开 `XiaoBaiJieya-Windows-10-11-x64.exe`（Win7 用 `XiaoBaiJieya-Windows-7-x64.exe`）。单文件，7-Zip 引擎已内置，不用另装。
2. 点左上「选择压缩包」，或直接把包拖进窗口（拖到 exe 图标上也行）。一次拖多个 = 批量解压。
3. 想整包解开就点底部 **全部解压**；只想解一部分，就在右侧树里勾选，再点 **解压选中**。
4. 要打包就点 **压缩**：添加文件 / 文件夹 → 选 7z 或 zip → 选档位 → 分卷（不分卷 / 按大小 / 按数量）→ 密码（可从密码本里选）→ 输出位置 → 嵌套层数 → 开始。
5. 结果默认落在桌面（解压页「默认解压目录」/ 压缩页「默认压缩目录」可分别设置，首次默认桌面；留空则回到压缩包 / 源文件旁，「本次解压到」「本次压缩到」仍可每次临时改选）。
6. 正在解压或压缩时又拖进新文件，会自动再开一个窗口干活，不打断手头任务。任务运行中可随时点 **暂停**，再点 **继续** 恢复；只暂停当前任务，不影响电脑上其他程序。点 **取消** 会先弹确认框，确认后停止任务并清理这次已经产生或写到一半的文件和新建目录（输出目录里原本就有的文件不动）。

### 手机版

1. 安装 `XiaoBaiJieya-Android.apk`，首次进入按提示给「所有文件访问」权限。
2. 点 **选择压缩包**，或在别的应用里「用其他应用打开 → 小白解压」。
3. 解压完在结果卡里点「打开文件夹」；系统认不出文件管理器时，会给出可复制的路径 / 内嵌目录列表。
4. 要压缩点 **新建压缩包（打包）**：添加文件或文件夹 → 格式 / 档位 / 分卷 / 密码 → 开始。解压或压缩运行中可点任务卡上的 **暂停 / 继续** 或 **取消**；取消会先弹确认框，确认后清理这次产生的文件和新建目录。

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
- 包内目录树，可只勾一个文件夹/文件解压；子文件夹按层级缩进
- 三行进度：当前压缩包 / 嵌套层数 / 总进度。总进度按层递进（第 1 层到 50%，第 2 层到 66%，第 3 层到 75%），不会每层都从 0 开始
- 批量：一次多选/多拖，各自解到源文件旁的同名文件夹，总进度按包数分段
- **暂停 / 继续**：解压页和压缩页都有暂停按钮，开启后按钮变为「继续」；能真正挂起内置 7-Zip 子进程和拷贝 / 校验循环，取消任务会先恢复再停止。
- **壁纸包**：`.pkg`（Wallpaper Engine 的 scene.pkg）自动识别，能直接列出并解出里面的图片和配置
- 可选「解压后校验」：普通包逐文件比大小和 CRC32，加密包先由 7z 整包自检；勾选「校验通过后删除原压缩包」时会自动开启，校验不过不会删原包
- 可选「穷举简单密码」（默认不勾选）：勾选后密码本没命中时会继续轮询 000–999、连号、重号等 1302 条简单密码池；不勾选时只用常规密码本，批量解压大量压缩包更快

### 密码本

- 条数不限，带备注、命中次数、最近命中时间
- 打开加密包时逐条轮询，命中即记住，下次优先用
- 常见简单密码池默认不参与轮询；只有解压页勾选「穷举简单密码」后才追加，且不写进密码本、不在界面显示，命中并解压成功后才记进常规密码本
- 全没命中才弹框要密码，输对了自动存进来
- 支持导入 txt（每行一条）；默认密码内置于程序，修改记录保存在用户目录 `%APPDATA%\XiaobaiUnzip\passwords.json`，exe 旁边不需要也不生成密码本文件
- 解压页 / 压缩页各自有「默认解压目录」「默认压缩目录」可设置，首次默认桌面；本次解压到 / 本次压缩到仍可临时改选其他位置

### 压缩

- 格式：7z / zip（**不支持创建 rar**，7-Zip 本身没有这个能力）
- 三档：仅储存 / 快速压缩 / 极限压缩
- 线程：默认 N-1，最高可选 N-1（N 为 CPU 线程数），可在压缩页右下角调整
- 分卷两种模式：**按大小**（自己填数字 + 选 KB/MB/GB）或 **按数量**（填分几份，自动均分）
- 嵌套压缩：填层数，压完再套一层，中间层自动删，只留最外层（套层时分卷自动关掉）
- 可选密码（7z 同时加密文件名 `-mhe=on`），密码框右侧可从密码本里挑一条
- 可选生成校验文件（`.sha256` + `拖我校验.bat`）

### 界面（v2.8）

- 电脑版：左右分栏 + 底部通栏进度；暗色为默认，浅色 / 暗色一键切，选择会记住
- 按钮圆角由 PIL 超采样绘制，不是截图贴图；主色暗色 `#4DA3FF`、浅色 `#0F6CBD`
- 手机版：品牌头、卡片式布局、「关于」里写明制作者、反馈群和仓库地址

## 目录结构

仓库里放完整源码，安装包放 Releases。

```text
.
├─ desktop/           电脑版（Python + Tkinter）
│  ├─ ui.py           单页界面 / 暗色模式
│  ├─ core.py         7-Zip 封装：列表、解压、压缩、密码本
│  ├─ treeutil.py     目录树与解压项计算
│  ├─ wepkg.py        Wallpaper Engine 壁纸包（PKGV / scene.pkg）解析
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
- 手机版 APK 为正式签名，可直接覆盖旧版升级
- Linux 版在 Ubuntu 22.04 x86_64 实机验证；其他发行版可能需要补 glibc/Tk 依赖

## 开源协议

本项目源码开放，但**禁止任何商业用途**，协议为 [PolyForm Noncommercial License 1.0.0](LICENSE)。

- 允许：个人学习、研究、修改、非商业分享（需保留署名与本协议）
- 禁止：售卖、付费分发、集成进商业产品或商业服务、用本项目提供收费服务
- **NO CLAUDE**：不向 Anthropic, PBC 及其关联公司、代表其工作的人员和受其资助的研究人员授予任何许可
- 商业授权：联系作者（QQ 群 908745038）

## 反馈与建议

有 bug、建议或想加功能，加 QQ 群 **908745038**。
