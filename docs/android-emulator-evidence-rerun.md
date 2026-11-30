# Android 云端模拟器取证复跑

## 先确认失败阶段

1. 打开 Actions 的失败 job，找到第一条失败命令。记下发生在启动、装包、界面取证还是 instrumentation，并记录当时已经通过的检查数。
2. 记录 runner 镜像和版本、emulator 版本和构建号、系统镜像 API / target / arch / `Pkg.Revision`、设备配置、build fingerprint 及 APK SHA-256。比较配置时，两边使用同一批 APK，同 API、镜像和设备配置，每次只改一个参数。
3. 启动轮询中短暂的 `offline` 以最终是否正常启动为准。测试时发现 ADB 断连后，等到 `get-state` 返回 `device` 才允许有界重试。持续断连时收集主机侧证据，在新实例验证恢复。

## 用原有入口跑

玻璃使用 `verify-liquid-glass-backdrop.yml`，独立运行 API 35 查看器、API 35 探针和 API 33 探针。普通运行也保留 API 33 查看器与 API 31 探针。OCR 使用 `verify-intent-batch.yml` 的设备 job。预览版使用对应版本的设备取证 workflow 和 APK。

```bash
gh workflow run verify-liquid-glass-backdrop.yml -R ertutio/TabulaV3 --ref "$BRANCH"
gh run view "$RUN_ID" -R ertutio/TabulaV3 --json jobs --jq '.jobs[] | [.databaseId,.name,.conclusion]'
gh run view "$RUN_ID" -R ertutio/TabulaV3 --job "$JOB_ID" --log
gh run download "$RUN_ID" -R ertutio/TabulaV3 -p 'Tabula-liquid-glass-*-API*' -D "evidence/$RUN_ID/attempt-1"
```

对于有明确 ADB 断连的 job，下载首次产物后，允许在新 runner 上复跑一次同一 job。保留首次与复跑的 job 链接、耗时和产物。

```bash
gh run rerun "$RUN_ID" -R ertutio/TabulaV3 --job "$JOB_ID"
```

如果已有相同 API、镜像和 APK 的在线实例，可从仓库根目录执行 `API_LEVEL=35 MODE=viewer bash tools/run-emulator-evidence.sh`。跑探针时改为 `MODE=probe`，使用工作流同版 Pillow，并按工作流放置 APK。

## 读结果和产物

| 判定 | 退出码 | 证据 |
| --- | --- | --- |
| `pass` | 0 | 查看器有 `viewer exit=0` 和同轮原始日志中的 `OK (1 test)`，或探针完整结束并通过本 API 的检查 |
| `assertion_failed` | 1 | instrumentation 的 `FAILURES!!!`、JUnit 失败状态 `-2` 或探针记录的失败项。即使随后掉线，断言结果仍保留 |
| `device_offline` | 2 | ADB 传输中断。查看 `adb-transport.txt`、`host-kernel.txt`、首次失败命令和已完成检查 |
| `missing_evidence` | 2 | 日志、退出码、测试 APK 或 summary 缺失或不完整，或 API 33+ 查看器报告 `na` |
| `environment_interrupted` | 2 | 探针明确记录了其他环境中断，查看 summary 中的原始原因 |

玻璃产物包含 `verdict.txt`、`instrumentation-viewer-attempt-*.txt` 或 `api<N>-summary.json`。同时保留可用的截图、UI dump、logcat 和完整 Actions 日志。OCR 与预览版保留各自的 instrumentation 原文和汇总，记录首次结果、是否重试、最终结果、耗时及产物链接。

离线复核玻璃查看器时，将同轮的 `viewer-exit.txt` 和 `instrumentation-viewer.txt` 放在同一目录，并指定实际 API，例如 `python3 tools/summarize-glass-evidence.py --mode viewer --api 35 --viewer-exit <路径>`。API 低于 33 的查看器和探针专用任务允许跳过查看器测试。探针使用 `--mode probe --summary <路径>`。
