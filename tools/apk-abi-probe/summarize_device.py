#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""从当次 device.txt 生成设备证据摘要。

Usage: summarize_device.py smoke-dir [smoke-dir ...]

所有数字都从 device.txt / apk.txt 读，不写死任何值：
换一台设备、换一个 ABI、换一次安装结果，摘要跟着变。
"""
import sys
import os
from pathlib import Path


def read_kv(path):
    data = {}
    if not path.is_file():
        return data
    for line in path.read_text(encoding="utf-8").splitlines():
        if "=" in line:
            k, _, v = line.partition("=")
            data[k.strip()] = v.strip()
    return data


def main(dirs):
    runs = []
    for d in dirs:
        p = Path(d)
        if not p.is_dir():
            continue
        runs.append({
            "dir": p.name,
            "label": p.name.replace("smoke-", "", 1),
            "device": read_kv(p / "device.txt"),
            "apk": read_kv(p / "apk.txt"),
        })

    if not runs:
        print("## 设备证据\n\n本次没有产出 device.txt（安装步骤未执行或失败）。")
        return

    # 设备信息在所有包之间应当一致；取第一份有内容的
    dev = next((r["device"] for r in runs if r["device"].get("abi_list")), {})
    main_abi = dev.get("abi", "unknown")
    abi_list = dev.get("abi_list", "unknown")
    sdk = dev.get("sdk", "unknown")
    release = dev.get("release", "unknown")
    model = dev.get("model", "") or "(未报告)"
    is_emu = dev.get("is_emulator", "unknown")

    out = []
    w = out.append
    w("## 设备证据（由当次 device.txt 生成）")
    w("")
    w("| 项 | 值 |")
    w("|---|---|")
    w(f"| 系统 | API {sdk} / Android {release} |")
    w(f"| 机型 | `{model}` |")
    w(f"| 模拟器 | {is_emu} |")
    w(f"| **主 ABI（ro.product.cpu.abi）** | **`{main_abi}`** |")
    w(f"| 支持 ABI 列表（abilist） | `{abi_list}` |")
    w("")

    w("| 包 | 字节 | APK 内 ABI | 本机可装 | 安装 | 启动 | 进程 |")
    w("|---|---:|---|---|---|---|---|")
    for r in sorted(runs, key=lambda x: x["label"]):
        d, a = r["device"], r["apk"]
        status = d.get("status", "no-status")
        install = "Success" if status in (
            "install_and_launch_ok", "launch_failed") else (
            "skipped" if status == "skipped_abi_mismatch" else status)
        launch = "ok" if status == "install_and_launch_ok" else (
            "failed" if status == "launch_failed" else "—")
        # 只有真正装起来跑过的包才有进程号；跳过/失败的不能沿用上一次的 pid
        pid = d.get("pid", "—") if status == "install_and_launch_ok" else "—"
        w(f"| `{r['label']}` | {a.get('bytes', '?')} | `{a.get('apk_abis', '?').strip()}` | "
          f"{d.get('installable_on_this_device', '?')} | {install} | {launch} | "
          f"{pid} |")
    w("")

    # 启动耗时只作原始记录
    timings = []
    for r in sorted(runs, key=lambda x: x["label"]):
        launch_txt = Path(r["dir"]) / "launch.txt"
        if launch_txt.is_file():
            fields = {}
            for line in launch_txt.read_text(encoding="utf-8", errors="replace").splitlines():
                if ":" in line:
                    k, _, v = line.partition(":")
                    fields[k.strip()] = v.strip()
            if "TotalTime" in fields or "WaitTime" in fields:
                timings.append((r["label"], fields.get("LaunchState", "?"),
                                fields.get("TotalTime", "?"), fields.get("WaitTime", "?")))
    if timings:
        w("### 单次启动耗时（原始记录，不作性能结论）")
        w("")
        w("| 包 | LaunchState | TotalTime (ms) | WaitTime (ms) |")
        w("|---|---|---:|---:|")
        for label, state, total, wait in timings:
            w(f"| `{label}` | {state} | {total} | {wait} |")
        w("")
        w("两包各自只跑了一次冷启动，且都先卸载再安装；单次样本不能用来比较性能。")
        w("要谈启动差异需要同机 A/B/A 交替重复。")
        w("")

    # 结论按实际结果生成
    w("### 本次实际结论")
    w("")
    for r in sorted(runs, key=lambda x: x["label"]):
        d = r["device"]
        status = d.get("status", "unknown")
        if status == "install_and_launch_ok":
            w(f"- `{r['label']}`：安装 `Success`，启动 `Status: ok`，进程 {d.get('pid', '?')}。")
        elif status == "skipped_abi_mismatch":
            w(f"- `{r['label']}`：本机不支持该包所需 ABI，跳过（`{d.get('note', '')}`）。")
        else:
            w(f"- `{r['label']}`：`{status}`。")
    w("")

    w("### 待验（本 runner 无法覆盖）")
    w("")
    if main_abi != "arm64-v8a":
        w(f"- **原生 ARM 运行**：本机主 ABI 是 `{main_abi}`"
          f"{'，支持列表虽含 arm64-v8a（转译路径），但进程不是原生 arm64 执行' if 'arm64-v8a' in abi_list else ''}。")
    w("- **离线 OCR**：本步骤只做安装与启动，未构建 test APK，"
      "`chi_sim.traineddata` 解压与 Tesseract init 未在设备上实测。")
    w("- **保留数据的覆盖升级**：脚本每次安装前都先 `adb uninstall`，"
      "所以本次不构成覆盖升级验证。")
    w("")

    print("\n".join(out))


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit("usage: summarize_device.py smoke-dir [smoke-dir ...]")
    main(sys.argv[1:])
