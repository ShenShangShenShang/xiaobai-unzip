# 小白解压 v1.8.2 / 安卓 v2.7.1

## 按设备下载

| 你的设备 | 下载这个文件 |
| --- | --- |
| Windows 10 / 11（64 位） | **XiaoBaiJieya-Windows-10-11-x64.exe** |
| Windows 7（64 位） | **XiaoBaiJieya-Windows-7-x64.exe** |
| Linux（64 位，实验版） | **XiaoBaiJieya-Linux-x86_64.tar.gz** |
| 安卓手机 | **XiaoBaiJieya-Android.apk** |
| Windows 源码 | **XiaoBaiJieya-Windows-Source.zip** |
| 安卓源码 | **XiaoBaiJieya-Android-Source.zip** |

文件名里直接写了 Windows / Linux / Android，看到系统名就知道该下哪个，不用翻说明。

- Windows 版：v1.8.2，单文件 exe，7-Zip 已内置，下载后双击就能用。
- 安卓版：v2.7.1，debug 签名，安装前先卸载旧版本。
- Linux 版：v1.8.2，在 Ubuntu 22.04 x86_64 实机构建。解压后运行 `XiaoBaiJieya-Linux-x86_64`；没有执行权限就先在终端执行 `chmod +x XiaoBaiJieya-Linux-x86_64`。其他发行版可能需要补依赖。

## 说明

- 电脑版 / Linux：v1.8.2；安卓版：v2.7.1
- 安卓 v2.7.1 修复：密码框输入的正确密码没有进入第二次探测/解压，仍拿旧密码本重试，导致正确密码也提示“密码不正确”。
- 新增 1 项密码顺序回归测试，Android 8 个测试类共 47 项通过。
- 解压 / 压缩 / 密码本 / 分卷 / 多层嵌套 / 后缀自动纠正
- 源码开放，但**禁止商用**：PolyForm Noncommercial License 1.0.0
- 反馈与建议：QQ 群 908745038
- 所有文件的 SHA-256 在 `SHA256SUMS.txt` 里
