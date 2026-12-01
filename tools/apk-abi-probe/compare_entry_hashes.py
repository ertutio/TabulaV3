#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""按内容比对两个 APK 的共同条目。

Usage: compare_entry_hashes.py UNIVERSAL.apk ARM64.apk [OUT.txt]

比对范围：
  1. 两个包都有的非 lib/ 条目（DEX、资源、OCR 模型、assets 等）——逐条解压后比 SHA-256；
  2. arm64-v8a 的原生库——两包都该带同一份，同样比 SHA-256。

只比"同名"是不够的：同名不同内容恰恰是这次改动最该被抓住的回归
（例如 abiFilters 写错导致某条资源被换掉）。所以这里逐条解压算哈希。

退出码：0 全一致；1 有不一致（打印差异明细）。
"""
import sys
import zipfile
import hashlib

if len(sys.argv) < 3:
    sys.exit("usage: compare_entry_hashes.py UNIVERSAL.apk ARM64.apk [OUT.txt]")

universal_path, arm64_path = sys.argv[1], sys.argv[2]
out_path = sys.argv[3] if len(sys.argv) > 3 else None


def entry_hashes(path, predicate):
    """Return {name: (sha256, uncompressed_size)} for entries matching predicate."""
    result = {}
    with zipfile.ZipFile(path) as zf:
        for info in zf.infolist():
            if info.is_dir():
                continue
            if not predicate(info.filename):
                continue
            h = hashlib.sha256()
            with zf.open(info) as fh:
                for chunk in iter(lambda: fh.read(1 << 20), b""):
                    h.update(chunk)
            result[info.filename] = (h.hexdigest(), info.file_size)
    return result


def is_shared_non_lib(name):
    return not name.startswith("lib/")


def is_arm64_lib(name):
    return name.startswith("lib/arm64-v8a/")


universal_non_lib = entry_hashes(universal_path, is_shared_non_lib)
arm64_non_lib = entry_hashes(arm64_path, is_shared_non_lib)
universal_arm64_libs = entry_hashes(universal_path, is_arm64_lib)
arm64_arm64_libs = entry_hashes(arm64_path, is_arm64_lib)

lines = []
failures = []


def check(label, left, right):
    only_left = sorted(set(left) - set(right))
    only_right = sorted(set(right) - set(left))
    common = sorted(set(left) & set(right))
    differing = [n for n in common if left[n][0] != right[n][0]]

    lines.append(f"## {label}")
    lines.append("")
    lines.append(f"- 共同条目：{len(common)}")
    lines.append(f"- 仅在通用包：{len(only_left)}")
    lines.append(f"- 仅在 arm64 包：{len(only_right)}")
    lines.append(f"- 同名但内容不同：{len(differing)}")
    lines.append("")

    if only_left:
        failures.append(f"{label}: 仅存在于通用包 {only_left}")
    if only_right:
        failures.append(f"{label}: 仅存在于 arm64 包 {only_right}")
    if differing:
        failures.append(f"{label}: 同名但内容不同 {differing}")
    return common, differing


common_non_lib, diff_non_lib = check(
    "非 lib/ 条目（DEX、资源、OCR 模型、assets）",
    universal_non_lib, arm64_non_lib)
common_libs, diff_libs = check(
    "arm64-v8a 原生库",
    universal_arm64_libs, arm64_arm64_libs)

# 明确点名四类，便于报告引用
def pick(hashes, prefixes):
    return {n: v for n, v in hashes.items() if any(n.startswith(p) for p in prefixes)}


groups = [
    ("DEX", ("classes",)),
    ("资源", ("res/", "resources.arsc", "AndroidManifest.xml")),
    ("OCR 模型", ("assets/ocr/",)),
]
lines.append("## 分类点名")
lines.append("")
lines.append("| 类别 | 条目数 | 逐条哈希一致 |")
lines.append("|---|---:|---|")
for name, prefixes in groups:
    left = pick(universal_non_lib, prefixes)
    right = pick(arm64_non_lib, prefixes)
    same = set(left) == set(right) and all(
        left[n][0] == right[n][0] for n in left if n in right)
    if not same:
        failures.append(f"{name} 分类比对不一致")
    lines.append(f"| {name} | {len(left)} | {'是' if same else '否'} |")
lines.append("")
lines.append(f"| arm64-v8a 原生库 | {len(universal_arm64_libs)} | "
             f"{'是' if not diff_libs and set(universal_arm64_libs) == set(arm64_arm64_libs) else '否'} |")
lines.append("")

# 模型单独给哈希，报告里要引用
model_name = "assets/ocr/chi_sim.traineddata"
if model_name in universal_non_lib:
    lines.append(f"OCR 模型 `{model_name}`：")
    lines.append("")
    lines.append(f"- 通用包 SHA-256：`{universal_non_lib[model_name][0]}`")
    lines.append(f"- arm64 包 SHA-256：`{arm64_non_lib.get(model_name, ('missing', 0))[0]}`")
    lines.append(f"- 解压后字节：{universal_non_lib[model_name][1]}")
    lines.append("")

text = "\n".join(lines)
print(text)

if out_path:
    with open(out_path, "w", encoding="utf-8") as fh:
        fh.write(text + "\n")

if failures:
    print("FAILED:", file=sys.stderr)
    for f in failures:
        print(f"  - {f}", file=sys.stderr)
    sys.exit(1)
print("all shared entries are byte-identical")
