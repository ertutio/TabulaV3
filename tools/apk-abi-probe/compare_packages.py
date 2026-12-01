#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Compare two APK accounting JSON files produced by the archived #105
analyze_apk.py (benchmark/results/v4.0.1-preview-apk/analyze_apk.py).

Usage: python compare_packages.py UNIVERSAL.json ARM64.json

Reads only the two JSON files; emits a Markdown report on stdout.
Every number is taken from the archived script's output, nothing is hand-typed.
"""
import sys, json

if len(sys.argv) < 3:
    sys.exit("usage: compare_packages.py UNIVERSAL.json ARM64.json")

u = json.load(open(sys.argv[1], encoding="utf-8"))
a = json.load(open(sys.argv[2], encoding="utf-8"))

MIB = 1024.0 * 1024.0


def f(n):
    return f"{n:,}"


def mib(n):
    return f"{n / MIB:.2f}"


def pct(part, whole):
    return f"{part / whole * 100:.2f}%" if whole else "—"


def lib_files(apk):
    """All lib/<abi>/<name>.so entries with their compressed size."""
    out = []
    for base, per_abi in apk.get("lib_matrix", {}).items():
        for abi, csize in per_abi.items():
            out.append((abi, base, csize))
    return sorted(out)


out = []
w = out.append

w("# ABI 拆分试产 — 两包字节账对比")
w("")
w("两包同基底（`9904af78905a10e857cf286e3d3cca9aadccc081` / `V4.0.1-preview`）、")
w("同一次 CI 运行、同一把临时测试密钥。唯一差异是 `-Ptabula.abiFilters`。")
w("数字全部来自归档脚本 `analyze_apk.py` 的输出，未手改。")
w("")
w("## 1. 总览")
w("")
w("| 项 | 通用包 | arm64-v8a 包 | 差额 |")
w("|---|---:|---:|---:|")
w(f"| 文件字节 | {f(u['bytes'])} | {f(a['bytes'])} | "
  f"-{f(u['bytes'] - a['bytes'])} |")
w(f"| 文件字节（MiB） | {mib(u['bytes'])} | {mib(a['bytes'])} | "
  f"**-{mib(u['bytes'] - a['bytes'])} MiB** |")
w(f"| 条目压缩后合计 | {f(u['sum_compressed'])} | {f(a['sum_compressed'])} | "
  f"-{f(u['sum_compressed'] - a['sum_compressed'])} |")
w(f"| 解压后合计 | {f(u['sum_uncompressed'])} | {f(a['sum_uncompressed'])} | "
  f"-{f(u['sum_uncompressed'] - a['sum_uncompressed'])} |")
w(f"| 条目数 | {u['entry_count']} | {a['entry_count']} | "
  f"{a['entry_count'] - u['entry_count']} |")
w(f"| 容器差额 | {f(u['overhead_total'])} | {f(a['overhead_total'])} | "
  f"-{f(u['overhead_total'] - a['overhead_total'])} |")
w(f"| 容器差额残差 | {u['overhead_residual']} | {a['overhead_residual']} | — |")
w("")
w(f"- 通用包 SHA-256：`{u['sha256']}`")
w(f"- arm64 包 SHA-256：`{a['sha256']}`")
w("")

# ---- ABI sets ----
w("## 2. ABI 范围核对")
w("")
uabis = sorted(u.get("per_abi", {}))
aabis = sorted(a.get("per_abi", {}))
w(f"- 通用包 `lib/` 下的 ABI（{len(uabis)}）：{', '.join(f'`{x}`' for x in uabis)}")
w(f"- arm64 包 `lib/` 下的 ABI（{len(aabis)}）：{', '.join(f'`{x}`' for x in aabis)}")
w(f"- 结论：arm64 包{'只含目标架构 ✅' if aabis == ['arm64-v8a'] else 'ABI 范围异常 ❌'}")
w("")

# ---- per ABI table ----
w("## 3. 按 ABI 的条目字节")
w("")
w("| ABI | 通用包 | arm64 包 | 差额 |")
w("|---|---:|---:|---:|")
for abi in uabis:
    uc = u["per_abi"][abi]["csize"]
    ac = a["per_abi"].get(abi, {}).get("csize", 0)
    w(f"| `{abi}` | {f(uc)} | {f(ac)} | -{f(uc - ac)} |")
w(f"| **合计** | {f(u['buckets']['native_lib']['csize'])} | "
  f"{f(a['buckets']['native_lib']['csize'])} | "
  f"-{f(u['buckets']['native_lib']['csize'] - a['buckets']['native_lib']['csize'])} |")
w("")

# ---- native lib roster ----
w("## 4. 原生库名单")
w("")
w("| ABI | 库 | 通用包 | arm64 包 |")
w("|---|---|---:|---:|")
u_libs = {(abi, base): c for abi, base, c in lib_files(u)}
a_libs = {(abi, base): c for abi, base, c in lib_files(a)}
for (abi, base) in sorted(set(u_libs) | set(a_libs)):
    uc = u_libs.get((abi, base))
    ac = a_libs.get((abi, base))
    w(f"| `{abi}` | `{base}` | {f(uc) if uc is not None else '—'} | "
      f"{f(ac) if ac is not None else '—'} |")
w("")

# ---- preserved libs on arm64 ----
u_arm64 = {(abi, b): c for (abi, b), c in u_libs.items() if abi == "arm64-v8a"}
a_arm64 = {(abi, b): c for (abi, b), c in a_libs.items() if abi == "arm64-v8a"}
same = u_arm64 == a_arm64
w(f"- arm64-v8a 的库集合与逐条字节在两包间{'完全一致 ✅' if same else '存在差异 ❌'} "
  f"（{len(a_arm64)} 条）")
w("")

# ---- OCR model ----
w("## 5. OCR 模型")
w("")
um = u.get("ocr_models", [])
am = a.get("ocr_models", [])
w("| 路径 | 通用包（压缩后） | arm64 包（压缩后） |")
w("|---|---:|---:|")
for path, csize, usize in um:
    ac = next((c for p, c, _ in am if p == path), None)
    w(f"| `{path}` | {f(csize)} | {f(ac) if ac is not None else '—'} |")
w("")
umap = {p: (c, z) for p, c, z in um}
amap = {p: (c, z) for p, c, z in am}
w(f"- 模型条目集合{'一致 ✅' if set(umap) == set(amap) else '不一致 ❌'}")
if umap and set(umap) == set(amap):
    identical = all(umap[p] == amap[p] for p in umap)
    w(f"- 逐条压缩后/解压后字节{'完全一致 ✅' if identical else '存在差异 ❌'}")
w("")

# ---- bucket diff ----
w("## 6. 分桶对照")
w("")
w("| 分类 | 通用包 | arm64 包 | 差额 |")
w("|---|---:|---:|---:|")
for key in u["buckets"]:
    uc = u["buckets"][key]["csize"]
    ac = a["buckets"].get(key, {}).get("csize", 0)
    label = {"native_lib": "原生库", "dex": "DEX", "res": "资源",
             "ocr_model": "OCR 模型", "assets_other": "其他 assets",
             "other": "其他", "signature_files": "签名文件"}.get(key, key)
    w(f"| {label} | {f(uc)} | {f(ac)} | -{f(uc - ac)} |")
w(f"| **条目合计** | {f(u['sum_compressed'])} | {f(a['sum_compressed'])} | "
  f"-{f(u['sum_compressed'] - a['sum_compressed'])} |")
w("")

# ---- overhead ----
w("## 7. 容器差额拆分")
w("")
w("| 组成 | 通用包 | arm64 包 | 差额 |")
w("|---|---:|---:|---:|")
for key in u["overhead_parts"]:
    uc = u["overhead_parts"][key]
    ac = a["overhead_parts"].get(key, 0)
    label = {"local_headers_excluding_extra": "本地文件头（不含 extra）",
             "local_header_extra": "本地文件头 extra（对齐）",
             "inter_entry_gaps": "条目间间隙",
             "pre_signing_block_padding": "Signing Block 前置填充",
             "apk_signing_block_v2_v3": "APK Signing Block",
             "central_directory": "Central Directory",
             "eocd_plus_comment": "EOCD"}.get(key, key)
    w(f"| {label} | {f(uc)} | {f(ac)} | -{f(uc - ac)} |")
w(f"| **合计** | {f(u['overhead_total'])} | {f(a['overhead_total'])} | "
  f"-{f(u['overhead_total'] - a['overhead_total'])} |")
w("")

# ---- attribution ----
w("## 8. 体积减少归因")
w("")
saved = u["bytes"] - a["bytes"]
saved_comp = u["sum_compressed"] - a["sum_compressed"]
saved_over = u["overhead_total"] - a["overhead_total"]
w(f"实测减少 **{f(saved)} 字节 = {mib(saved)} MiB**。拆开看：")
w("")
w(f"- 条目压缩后字节减少 {f(saved_comp)}（{pct(saved_comp, saved)}）")
w(f"- 容器差额减少 {f(saved_over)}（{pct(saved_over, saved)}）")
w("")
w("容器差额那一部分主要来自被删掉的 3 个 ABI 的本地头与对齐 extra——")
w("原生库需要 16 KB 页对齐，删掉后这部分随之消失。")
w("")

# ---- residuals assertion ----
w("## 9. 自校验")
w("")
ok = True
for name, apk in (("通用包", u), ("arm64 包", a)):
    r = apk["overhead_residual"]
    good = r == 0
    ok = ok and good
    w(f"- {name} 容器差额残差 = {r} {'✅' if good else '❌'}")
    s = apk["sum_compressed"] + apk["overhead_total"] == apk["bytes"]
    ok = ok and s
    w(f"- {name} 条目合计 + 容器差额 = 文件字节 {'✅' if s else '❌'}")
w("")
w(f"整体：{'全部通过 ✅' if ok else '存在不通过项 ❌'}")
w("")

print("\n".join(out))
