# 小白解压 v1.8.2 / 安卓 v2.7.2

## 按设备下载

| 你的设备 | 下载这个文件 |
| --- | --- |
| Windows 10 / 11（64 位） | **XiaoBaiJieya-Windows-10-11-x64.exe** |
| Windows 7（64 位） | **XiaoBaiJieya-Windows-7-x64.exe** |
| Linux（64 位，实验版） | **XiaoBaiJieya-Linux-x86_64.tar.gz** |
| 安卓手机 | **XiaoBaiJieya-Android.apk** |
| 安卓使用说明 | **XiaoBaiJieya-Manual-Android.txt** |
| 安卓测试报告 | **XiaoBaiJieya-TestReport-Android.txt** |
| 安卓文件校验值 | **SHA256SUMS.txt** |

文件名里直接写了 Windows / Linux / Android，看到系统名就知道该下哪个，不用翻说明。

- Windows 版：v1.8.2，单文件 exe，7-Zip 已内置，下载后双击就能用。
- 安卓版：v2.7.2（versionCode 21），测试签名；与 2.7.0 / 2.7.1 同证书，可直接覆盖升级。
- Linux 版：v1.8.2，在 Ubuntu 22.04 x86_64 实机构建。解压后运行 `XiaoBaiJieya-Linux-x86_64`；没有执行权限就先在终端执行 `chmod +x XiaoBaiJieya-Linux-x86_64`。其他发行版可能需要补依赖。

## 本次更新（安卓 v2.7.2）

- 修复中文文件名 ZIP：新增纯 Java `ZipEngine`，直接读 ZIP 中央目录原始文件名字节，UTF-8 优先、GBK 兜底；中文目录和多层目录正确还原。
- 修复中文文件名 tar.gz：新增 `TarGzEngine`，按 UTF-8 读 tar 头；并修正 `probeRobust` 对中文 tar.gz 的误判。
- 修复加密 ZIP 密码本：`ZipEngine` 集成 `zip4j`，支持 ZipCrypto / AES，按密码本顺序试密码，命中后回写。
- 版本号改为读取 `BuildConfig.VERSION_NAME`；损坏包提示更明确，不再崩溃。
- 单元测试 50 项全部通过；UI 验收覆盖中文 ZIP、7z、tar.gz、损坏包、密码本加密 ZIP、输出目录。

## APK 信息

- 文件：`XiaoBaiJieya-Android.apk`
- 大小：8,648,028 字节（约 8.25 MiB）
- SHA-256：`3D22E060AFE1C8352C5609FAD614385A746CB5CC2EBDB8780FE8A2BE2C063C7A`

## 说明

- 解压 / 压缩 / 密码本 / 分卷 / 多层嵌套 / 后缀自动纠正
- 源码开放，但**禁止商用**：PolyForm Noncommercial License 1.0.0
- 反馈与建议：QQ 群 908745038
