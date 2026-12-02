"""界面纯逻辑自测"""
import sys, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from core import Entry
from treeutil import build_tree_rows, collect_extract_items, default_out_dir, suggest_out_file, human_size

E = lambda p, d=False, s=0: Entry(path=p, is_dir=d, size=s)

entries = [
    E("photos", True),
    E("photos/2024", True),
    E("photos/2024/a.txt", False, 8),
    E("photos/2024/b.txt", False, 8),
    E("docs", True),
    E("docs/c.txt", False, 6),
    E("root.txt", False, 5),
]


def check(name, cond, extra=""):
    print(("  [PASS] " if cond else "  [FAIL] ") + name + (("  " + str(extra)) if extra and not cond else ""))


print("=== 1. 建树 ===")
rows = build_tree_rows(entries)
parents = {r[1]: r[0] for r in rows}
check("顶层 3 个", sum(1 for r in rows if r[0] == "") == 3, [r[1] for r in rows if r[0] == ""])
check("photos/2024 挂在 photos 下", parents.get("photos/2024") == "photos")
check("photos/2024/a.txt 挂在 photos/2024 下", parents.get("photos/2024/a.txt") == "photos/2024")
check("目录标记正确", [r[3] for r in rows if r[1] == "photos"][0] is True)
check("文件大小已格式化", [r[4] for r in rows if r[1] == "root.txt"][0] == "5 B")
check("全部节点唯一", len(set(r[1] for r in rows)) == len(rows))

print("\n=== 2. 勾选 → 解压参数 ===")
dir_map = {r[1]: r[3] for r in rows}
items = collect_extract_items({"photos"}, dir_map)
check("勾目录 → photos/*", items == ["photos/*"], items)

items = collect_extract_items({"photos", "photos/2024/a.txt"}, dir_map)
check("勾目录+其子文件 → 子项被去重", items == ["photos/*"], items)

items = collect_extract_items({"photos/2024/a.txt", "docs/c.txt"}, dir_map)
check("勾两个文件 → 两条路径", set(items) == {"photos/2024/a.txt", "docs/c.txt"}, items)

items = collect_extract_items({"docs", "root.txt"}, dir_map)
check("混合勾选", set(items) == {"docs/*", "root.txt"}, items)

print("\n=== 3. 默认输出目录 ===")
check("普通包", default_out_dir("/a/b/movie.7z").endswith("movie"), default_out_dir("/a/b/movie.7z"))
check("分卷包去掉 .001", default_out_dir("/a/b/movie.7z.001").endswith("movie"), default_out_dir("/a/b/movie.7z.001"))
check("zip 分卷", default_out_dir("/a/b/x.zip.001").endswith("x"), default_out_dir("/a/b/x.zip.001"))
check("无后缀文件", default_out_dir("/a/b/weird").endswith("weird_解压"), default_out_dir("/a/b/weird"))

print("\n=== 4. 压缩输出建议 ===")
check("7z 后缀", suggest_out_file("/a/b/photos.7z", "7z").endswith("photos.7z"))
check("文件夹名", suggest_out_file("/a/b/mydir", "7z").endswith("mydir.7z"), suggest_out_file("/a/b/mydir", "7z"))

print("\n=== 5. 大小格式化 ===")
check("1.5 MB", human_size(1572864) == "1.5 MB", human_size(1572864))
check("2 TB", human_size(2 * 1024 ** 4) == "2.0 TB", human_size(2 * 1024 ** 4))

print("\n界面纯逻辑用例结束。")
