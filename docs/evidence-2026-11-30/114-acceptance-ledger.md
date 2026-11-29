# #114 验收台账（供下一次验收复用）

对象：#114「调整 Android 查看器玻璃与 OCR 批次复核界面」（已 MERGED）。
本台账只**记录已通过的证据**和**因环境中断未完成的任务**，不重新判定、不改代码。

- 最终 HEAD：`b8557e19adbd4c3cea54a57a071bf7dca2d0b1f1`
- 上一轮候选：`483a9006feb75677d3e8f9444d7edd9ec114e630`
- 原复审 HEAD：`c7cb2a8`
- 基线：4.0.1-preview `9904af78905a10e857cf286e3d3cca9aadccc081`

---

## 1. 已通过（可直接复用，不必重跑）

### 1.1 普通查看器 A→B（本机 API 35）

| 项 | 内容 |
|---|---|
| 环境 | Windows 模拟器，Android 15 / API 35，Google APIs x86_64，900×2000，360 dpi，字号 1.0 |
| 操作 | 用真实左滑把浅金竖纹 A 切为深蓝横纹 B；等卡片中心实际显示 B 再打开查看器 |
| 断言 | B 的可见照片名、查看器身份、采样身份三者一致；截图显示两枚按钮随 B 图取样 |
| 附加 | 放大、平移回退、复原后重新采样，均通过 |
| 证据 | `589b25c:final/README.md#普通查看器`，截图 `final/deck/ab-a-bright.png` / `ab-b-dark.png` / `deck-after-swipe.png` |
| 采样 ID | A = `external_primary\|1000000036`；B = `external_primary\|1000000037` |

### 1.2 回收站六步（同机 API 35）

| 阶段 | 页码 | 采样 ID | 截图 |
|---|---|---|---|
| 初始 | 1 / 3 | `external_primary\|1000000038` | `final/recycle/initial.png` |
| 翻页后 | 2 / 3 | `external_primary\|1000000039` | `final/recycle/after-swipe.png` |
| 复原 | 2 / 3 | `external_primary\|1000000039` | `final/recycle/restored.png` |

六步：静止采样、翻页中回退、翻页后恢复、放大回退、拖动回退、复原恢复。
证据：`589b25c:final/README.md#回收站`、`final/recycle-instrumentation.txt`、`final/recycle/audit.txt`。

### 1.3 亮图取样图标对比度（候选 `483a900`）

| 按钮 | 外轮廓采样数 | 基线白色对原相邻底色 | 候选白色对紧贴描边 | 候选描边对同位置原底色 |
|---|---:|---:|---:|---:|
| 关闭 | 167 | 1.27–1.70:1 | 16.26–18.06:1 | 10.08–14.26:1 |
| 分享 | 22 | 1.79–2.42:1 | 13.92–18.06:1 | 6.96–9.70:1 |

两枚图标外轮廓测点均达到 3:1。按钮框 `(630,81)–(738,189)` / `(765,81)–(873,189)`，
各 108×108 px = 48 dp。证据：`c211f5f:contrast/README.md` + `contrast/contrast-pixels.csv`。

### 1.4 深蓝 B 与实点操作（候选 `483a900`）

从 A 左滑至 B 后画面与采样 ID 一致；放大约 3 倍、拖动约 100 px 两阶段均收到
`VIEWER_TRANSFORMED` 并进入实色回退；恢复 `scale=1.0 pan=(0.0,0.0)` 后重新采样；
实点分享打开系统选择器、返回后仍是 B；实点关闭回到 Deck。
证据：`c211f5f:contrast/README.md#设备测试`。

### 1.5 单元测试

| 来源 | 数量 | 结果 |
|---|---:|---|
| 本机 `b8557e1` | 1,210 | 全通过 |
| 云端 `483a900` verify job | — | `Assemble debug and release` / `Assemble instrumented APK` 均 BUILD SUCCESSFUL；探针与摘要脚本 20 + 8 + 9 + 3 = 40 条 Python 测试通过 |

### 1.6 云端已通过的 device job

| run | job | 结果 |
|---|---|---|
| [46289667606](https://github.com/ertutio/TabulaV3/actions/runs/46289667606) `483a900` | `emulator-probe-evidence (31)` | success — `probe(checks=3,failed=0,env=0,success=True)`，exit 0 |
| 同上 | `emulator-viewer-evidence (33)` | success — `viewer(exit=0)`，`OK (1 test)` |
| [46285169967](https://github.com/ertutio/TabulaV3/actions/runs/46285169967) `b8557e1` | `emulator-probe-evidence (31)` | success |
| 同上 | `emulator-viewer-evidence (33)` | success |
| [46277848988](https://github.com/ertutio/TabulaV3/actions/runs/46277848988) `c7cb2a8` | `emulator-probe-evidence (31)` | success |
| 同上 | `emulator-viewer-evidence (33)` | success |

### 1.7 OCR 回归（两条独立 run）

| run | HEAD | 结果 |
|---|---|---|
| [46285192782](https://github.com/ertutio/TabulaV3/actions/runs/46285192782) | `b8557e1` | build + device 双绿，7 项合成素材识别 + 11 项页面流程 |
| [46271556122](https://github.com/ertutio/TabulaV3/actions/runs/46271556122) | `c7cb2a8` | build + device 双绿 |

---

## 2. 未完成（环境中断，不是失败，也不是通过）

三个 run 的失败 job **全部**是 `adb: device offline` / `device not found`，
`env_error=True`、`assertion_failed=False`。工作流自己把这类记成「环境中断」：

```
::warning::API 35 模拟器环境中断，本轮取证未完成——未完成不等于通过
```

### 2.1 逐 job 明细

| run | HEAD | job | 结论 | 中断证据 |
|---|---|---|---|---|
| 46289667606 | `483a900` | `emulator-probe-evidence (33)` | failure | `adb: device offline` ×2；verdict 走 `env_error=True -> exit 2` |
| 46289667606 | `483a900` | `emulator-probe-evidence (35)` | failure | `RuntimeError: adb shell uiautomator dump /sdcard/ui.xml -> 1 / adb: device 'emulator-5554' not found`；`checks` 只有 1 项（install debug apk ok），之后断连 |
| 46289667606 | `483a900` | `emulator-viewer-evidence (35)` | failure | attempt-1 已进到 `viewerBackdropFallsBackWhileScrollingZoomingAndPanning` 启动，attempt-2 `device not found`；`viewer(exit=2)` |
| 46285169967 | `b8557e1` | `emulator-probe-evidence (33)` | failure | 同 `adb: device offline` |
| 46285169967 | `b8557e1` | `emulator-probe-evidence (35)` | failure | 同上 |
| 46285169967 | `b8557e1` | `emulator-viewer-evidence (35)` | failure | 同上 |
| 46277848988 | `c7cb2a8` | `emulator-probe-evidence (33)` | failure | 同上 |
| 46277848988 | `c7cb2a8` | `emulator-probe-evidence (35)` | failure | 同上 |
| 46277848988 | `c7cb2a8` | `emulator-viewer-evidence (35)` | failure | 同上 |

**三个 run 一致**：API 31 探针与 API 33 查看器每次都过；API 33 探针、API 35 查看器、API 35 探针每次都断。
这不是偶发抖动，是这两档镜像在当前 runner 上的稳定问题。

### 2.2 下一次验收要补的 5 个 job

| # | job | 现状 | 建议 |
|---|---|---|---|
| 1 | `emulator-probe-evidence (33)` | 3 个 run 全断在 adb | 重跑；若再断，改用 API 33 的 `google_apis` 而非 `google_apis_playstore` 镜像 |
| 2 | `emulator-probe-evidence (35)` | 3 个 run 全断；`checks` 只到 install | 同上，并保留 `error-summary.json` 作为中断证据 |
| 3 | `emulator-viewer-evidence (35)` | attempt-1 已进测试，attempt-2 断连 | 加大 `adb wait-for-device` 超时 / 在 attempt 之间 `adb kill-server` |
| 4 | API 35 回收站六步 | 本机已过（§1.2），云端从未跑成 | 云端补跑或明确写「仅本机」 |
| 5 | API 35 深浅色对照 | 本机 `c7cb2a8` 已过两种主题各 2 项 | 云端补跑 |

### 2.3 复跑命令

```
gh workflow run verify-liquid-glass.yml --ref <branch>
# 或按 run 页的 Re-run failed jobs（会保留已通过的 verify job）
```

---

## 3. 一条必须保留的判定原则

`483a900` 的 verdict 文件把这件事写死了：

```
INCONSISTENT success=false 但没有失败检查项，按未完成处理
```

也就是说：**`success=false` + `failures=[]` + `env_error=True` → 记「未完成」，
不得记「失败」，更不得记「通过」**。下一次验收沿用同一条。

---

## 4. APK 摘要（复用时不至于装错包）

| 来源 | 应用 APK SHA-256 |
|---|---|
| 4.0.1-preview 基线 `9904af7` | `67F8BE6EA91D4DA26985A4C764DE731A92E750028703495D0E62653744FE9ECA` |
| 4.0.1-preview 界面候选 `4e0aee0` | `C44F7A1844A08A2CF787A14049CE799EE2A7CFD05B74DD59FA0B964A56DF0A93` |
| 原复审版 `c7cb2a8` | `BE55A2EE18BBF3ACA678CC893FFAA4555777D2CAC3756AE630298CC69FD7542E` |
| 最终 HEAD `b8557e1` | `CF64F9105C408CF8BE3DE5B760505CF07115728F389023D27AFCC87C0E9B5A66` |
| 候选 `483a900` | `E62DE2FAB4AB78F2117E27A023D66FCB8533D316521CA9E4E7A6DE6E55A43CF8` |

---

## 5. 与本台账无关但容易混的两件事

- **#113**（副本扫描身份集合）是另一条线，与本台账无文件交集。
- **#112**（OCR 大批量基线）里的 410 张容量测试与 #114 的查看器验收无关，
  它的证据在 `112-capacity-verification.md`。
