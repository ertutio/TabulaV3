#!/usr/bin/env python3
"""汇总 liquid glass 取证结果，输出三态结论：通过 / 断言失败 / 环境中断。

## 为什么要有这个脚本

`verify-liquid-glass-backdrop.yml` 的模拟器 job 里有两份互相独立的证据：

1. **预览页探针**（`tools/run-liquid-glass-preview-probe.py`）写出的
   `api<N>-summary.json`，里面是 `checks[]` 与 `environment_unavailable`；
2. **真实回收站查看器设备测试**写出的 `viewer-exit.txt` 和同轮原始
   `instrumentation-viewer.txt`。

之前的汇总直接内联在 workflow 的 shell 里，用 heredoc 调 python。问题是
heredoc 的结束符被 YAML 缩进带着一起缩进，bash 认不出终止行，整段
shell 会被当成 heredoc 内容吞掉——比"结果语义错误"更隐蔽。

## 三种结论（互不混淆）

| 退出码 | 含义 | PR 上怎么读 |
| --- | --- | --- |
| 0 | 两份证据都通过 | 通过 |
| 1 | 有断言失败 | **失败**，是实现问题，必须修 |
| 2 | 环境中断 / 证据缺失 | **未完成**，不是通过 |

断言失败优先于环境中断：只要有一条断言真的失败，就不能用"模拟器抖动"
把它盖过去。

`summary.success` 为 `null` 表示探针没跑完（增量落盘的半截文件 / 环境中断），
一律按**未完成**处理——只按 `checks` 的失败数判会让半截文件变成假绿。

用法::

    python3 tools/summarize-glass-evidence.py \
        --summary device-results/api33-summary.json \
        --viewer-exit device-results/viewer-exit.txt
"""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

EXIT_PASS = 0
EXIT_ASSERTION_FAILED = 1
EXIT_ENVIRONMENT_INTERRUPTED = 2

VIEWER_EXIT_RE = re.compile(r"^viewer exit=(\d+|na)(?: reason=(\w+))?(?:\s|$)", re.MULTILINE)
VIEWER_FAILURE_RE = re.compile(r"^(?:FAILURES!!!|INSTRUMENTATION_STATUS_CODE: -2)(?:\s|$)", re.MULTILINE)
VIEWER_SUCCESS_RE = re.compile(r"^OK \(1 test\)[ \t]*$", re.MULTILINE)
ADB_TRANSPORT_RE = re.compile(
    r"device offline|device(?: '[^']+')? not found|no devices/emulators found|"
    r"error: closed|protocol fault|connection reset",
    re.IGNORECASE,
)


def read_probe(summary: Path | None) -> tuple[int, str | None, str, list[str]]:
    """返回失败断言数、未完成原因、明细和诊断行。"""
    if summary is None or not summary.is_file():
        return 0, "missing_evidence", "probe(no-summary)", ["探针没有产出 summary 文件"]

    try:
        data = json.loads(summary.read_text(encoding="utf-8"))
    except (OSError, ValueError) as exc:
        return 0, "missing_evidence", f"probe(unreadable:{type(exc).__name__})", [f"summary 读不出来：{exc}"]

    if not isinstance(data, dict) or not isinstance(data.get("checks"), list):
        return 0, "missing_evidence", "probe(invalid-summary)", ["summary 缺少有效检查项"]

    checks = data["checks"]
    valid_checks = [c for c in checks if isinstance(c, dict) and isinstance(c.get("ok"), bool)]
    failed = [c for c in valid_checks if not c["ok"]]
    error = data.get("environment_unavailable")
    reason = None
    lines = [
        f"  FAIL {c.get('step')}: {str(c.get('detail', ''))[:200]}" for c in failed
    ]
    if error:
        reason = "device_offline" if ADB_TRANSPORT_RE.search(str(error)) else "environment_interrupted"
        lines.append(f"ENV_UNAVAILABLE {error}")

    # `success` 是探针自己的结论，三种取值语义不同：
    #   true  = 跑完了、全过
    #   false = 跑完了、有失败
    #   null  = 没跑完（进行中 / 环境中断）
    #
    # 探针每采集一项就增量落盘（防进程被 SIGKILL 丢证据），所以磁盘上
    # 经常是"success=null 且 failed=0"的半截文件。只按 failed 判会让它
    # 变成假绿，因此这里必须显式处理 null。
    # 区分"键不存在"（更早的 summary，那时还没有这个字段）与"显式 null"
    # （本版探针增量落盘的半截文件 / 环境中断）。前者按失败数判，后者一律
    # 判未完成——把半截文件读成通过是比丢证据更糟的假绿。
    has_success = "success" in data
    if has_success:
        success = data.get("success")
        if success is None and reason is None:
            reason = "missing_evidence"
            lines.append("INCOMPLETE probe summary 没有结论（success=null），取证未完成")
    else:
        success = "legacy"
    if success is False and not failed:
        # 探针自己判了失败但没留下失败项：证据自相矛盾，按未完成处理
        reason = reason or "missing_evidence"
        lines.append("INCONSISTENT success=false 但没有失败检查项，按未完成处理")
    if not checks or len(valid_checks) != len(checks) or (
        has_success and not isinstance(success, bool)
    ):
        reason = reason or "missing_evidence"

    detail = (
        f"probe(checks={len(checks)},failed={len(failed)},"
        f"incomplete={reason or 'no'},success={success})"
    )
    return len(failed), reason, detail, lines


def read_viewer(path: Path | None, log: Path | None, allow_skip: bool) -> tuple[str | None, str | None, str]:
    """读退出码与原始输出，返回退出码、未完成原因和明细。"""
    found = VIEWER_EXIT_RE.findall(read_text(path))
    code, reason = found[-1] if found else (None, "")
    if log is None and path is not None:
        log = path.with_name("instrumentation-viewer.txt")
    raw = read_text(log)
    if VIEWER_FAILURE_RE.search(raw) or code == "1":
        return "1", None, "viewer(exit=1)"
    if code == "na":
        if allow_skip:
            return "na", None, "viewer(n/a: API<33 无采样层)"
        return "na", "missing_evidence", "viewer(unexpected n/a)"
    if code == "0" and VIEWER_SUCCESS_RE.search(raw):
        return "0", None, "viewer(exit=0)"
    if reason == "device_offline" or ADB_TRANSPORT_RE.search(raw):
        return "2", "device_offline", "viewer(device_offline)"
    return code, "missing_evidence", f"viewer(exit={code},incomplete)"


def read_text(path: Path | None) -> str:
    try:
        return path.read_text(encoding="utf-8", errors="replace") if path else ""
    except OSError:
        return ""


def classify(assertion_failed: bool, env_error: bool) -> int:
    """断言失败优先：真失败不能被"环境抖动"掩盖。"""
    if assertion_failed:
        return EXIT_ASSERTION_FAILED
    if env_error:
        return EXIT_ENVIRONMENT_INTERRUPTED
    return EXIT_PASS


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="汇总 liquid glass 取证结果")
    ap.add_argument("--summary", type=Path, default=None, help="探针 summary json")
    ap.add_argument("--viewer-exit", type=Path, default=None, help="viewer-exit.txt")
    ap.add_argument("--viewer-log", type=Path, default=None, help="原始 instrumentation 输出，默认与 viewer-exit.txt 同目录")
    ap.add_argument("--api", type=int, help="设备 API，低于 33 时允许跳过查看器测试")
    ap.add_argument(
        "--mode",
        default="all",
        choices=("all", "viewer", "probe"),
        help="本 job 跑的是哪一段；viewer/probe 时只要求对应的那份证据",
    )
    args = ap.parse_args(argv)

    prefix = f"[API {args.api}] " if args.api else ""

    # 拆分 job 之后，一个 job 只跑一段证据。`MODE=viewer` 的 job 里探针
    # 按设计不跑、不产出 summary——此时"没有 summary"不是证据缺失，
    # 而是"本 job 不要求这份证据"。不区分就会把通过误判成未完成
    # （run 45460100076 的 API 33 设备测试 OK (1 test)，却被判 exit=2）。
    expect_probe = args.mode in ("all", "probe")
    expect_viewer = args.mode in ("all", "viewer")

    if expect_probe:
        failed, probe_reason, probe_detail, failed_lines = read_probe(args.summary)
        for line in failed_lines:
            print(line)
    else:
        failed, probe_reason = 0, None
        probe_detail = f"probe(n/a: MODE={args.mode} 本 job 不跑探针)"
        print(probe_detail)

    if expect_viewer:
        viewer_code, viewer_reason, viewer_detail = read_viewer(
            args.viewer_exit, args.viewer_log, allow_skip=args.api is not None and args.api < 33,
        )
    else:
        viewer_code, viewer_reason = "na", None
        viewer_detail = f"viewer(n/a: MODE={args.mode} 本 job 不跑设备测试)"
        print(viewer_detail)

    # `na` 既不贡献失败也不贡献环境中断：API<33 本来就没有采样层，
    # 把它算成"未完成"会让合法的矩阵项永远红。
    assertion_failed = failed > 0 or viewer_code == "1"
    incomplete = {probe_reason, viewer_reason} - {None}
    code = classify(assertion_failed, bool(incomplete))
    result = "pass"
    if assertion_failed:
        result = "assertion_failed"
    elif incomplete:
        result = next(
            reason for reason in ("device_offline", "environment_interrupted", "missing_evidence")
            if reason in incomplete
        )

    print(f"{prefix}probe: {probe_detail}")
    print(f"{prefix}viewer: {viewer_detail}")
    print(f"result={result}")
    print(f"{prefix}incomplete={','.join(sorted(incomplete)) or 'no'} -> exit {code}")
    print(f"{prefix}detail={probe_detail}; {viewer_detail}")
    return code


if __name__ == "__main__":
    sys.exit(main())
