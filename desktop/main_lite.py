# -*- coding: utf-8 -*-
"""小白解压 · 电脑精简版入口。

精简版不带 Wallpaper Engine 壁纸包解析（wepkg），
启动前先把版本标记设成 lite，ui.py 里就不会导入 wepkg。
"""
import os

os.environ["XBYJ_EDITION"] = "lite"

import ui  # noqa: E402

if __name__ == "__main__":
    ui.main()