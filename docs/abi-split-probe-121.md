# ABI 分包试产 — 测量报告

本文件记录 #121 的两次测量。**历史记录不随后续复跑改写**：即使数字变化，
各自归属自己那一次构建。

| 索引 | 源码 SHA | run | 结论 |
|---|---|---|---|
| **历史体积结论** | `cd1ea6648af70bcc7c6f8a1ccb69c74743a128fd` | [46565213937](https://github.com/ertutio/TabulaV3/actions/runs/46565213937) | 通用 59,601,358 B / arm64 38,152,067 B，减 21,449,291 B（20.46 MiB / 36.0%） |
| **修订后工作流复跑** | 见 PR 正文顶部索引 | 见 PR 正文顶部索引 | 见下文「修订后复跑」一节 |

---

## 1. 历史体积结论（已审计）

**归属**：源码 `cd1ea6648af70bcc7c6f8a1ccb69c74743a128fd`，
run [46565213937](https://github.com/ertutio/TabulaV3/actions/runs/46565213937)，
`build` 与 `device-smoke` 均 success。

### 1.1 两个 APK

| 项 | 通用包 | arm64-v8a 包 |
|---|---|---|
| 文件字节 | **59,601,358** | **38,152,067** |
| MiB | 56.84 | 36.38 |
| SHA-256 | `bea06dbbbbbd6a9e14b254bf7fc3204ff33da1e417c226f3e8663a133f7fb272` | `91ff2b7aadf21eba55eabb5854e38f4fb09de583ce1fe90e4741395bc611dee0` |
| ZIP 条目数 | 177 | 162 |
| 条目压缩后合计 | 59,404,882 | 38,079,478 |
| 容器差额 | 196,476 | 72,589 |
| 容器差额残差 | 0 | 0 |

### 1.2 减少量

**21,449,291 B = 20.46 MiB = 通用包的 36.0%**

| 组成 | 减少 | 占比 |
|---|---:|---:|
| 条目压缩后字节 | 21,325,404 | 99.42% |
| 容器差额 | 123,887 | 0.58% |

容器差额里对齐 extra 从 164,990 降到 43,061（-121,929）：原生库需 16 KB 页对齐，
删掉 3 个 ABI 后这部分随之消失。所以实际比"只算 .so 字节"多省约 124 KB。

### 1.3 原生库

| ABI | 通用包 | arm64 包 |
|---|---:|---:|
| `arm64-v8a` | 7,524,952 | 7,524,952 |
| `armeabi-v7a` | 5,529,740 | — |
| `x86` | 7,820,568 | — |
| `x86_64` | 7,975,096 | — |
| **合计（20 条 → 5 条）** | **28,850,356** | **7,524,952** |

每 ABI 5 个库：`libandroidx.graphics.path.so`、`libjpeg.so`、`libleptonica.so`、
`libpngx.so`、`libtesseract.so`。arm64 包 `lib/` 下 ABI 集合 = `{arm64-v8a}`，
这 5 个库与通用包同 ABI 逐条字节相同。

### 1.4 模型

| 项 | 两包共同值 |
|---|---|
| `assets/ocr/chi_sim.traineddata` 压缩后 | 1,730,140 |
| 解压后 | 2,469,156 |
| SHA-256 | `a5fcb6f0db1e1d6d8522f39db4e848f05984669172e584e8d76b6b3141e1f730` |

与包内自带 `.sha256` 声明一致；两包逐字节相同。

### 1.5 设备（历史 run 的实际结论）

API 34 / google_apis / x86_64 模拟器：主 ABI `x86_64`，支持列表 `x86_64,arm64-v8a`。
两个 APK 均安装并启动成功（都先卸载再安装）。

| 包 | 安装 | 启动 | TotalTime | WaitTime |
|---|---|---|---|---|
| 通用 | `Success` | `Status: ok` COLD | 1492 | 1499 |
| arm64-v8a | `Success` | `Status: ok` COLD | 1139 | 1258 |

启动耗时只作原始记录：两包各跑一次冷启动且都先卸载，单次样本不能比较性能。

**待验**：离线 OCR、原生 ARM 运行、保留数据的覆盖升级。

---

## 2. 修订后复跑

本轮（收尾）对工作流做了三处修订，复跑结果填在这里。
复跑数字与第 1 节不同时，**第 1 节不改**，各自归属自己的构建。

修订内容：

1. 移除"HEAD 相对 `V4.0.1-preview` 只准改白名单文件"的门槛——该门槛让工作流
   在合入主线后无法复跑。改为：两包从同一 `SOURCE_SHA` 构建，记录实际 SHA，
   版本从 APK 读。
2. `app/build.gradle.kts` 跟随主线：`versionCode` / `versionName` / `RELEASE_DATE`
   与签名配置不再覆盖，只保留 `-Ptabula.abiFilters` 这一个 ABI 开关。
3. 条目比对从"同名"升级为"同内容"：两包共同的 DEX、资源、OCR 模型与
   arm64-v8a 原生库逐项比对解压后 SHA-256，能发现同名但内容不同。
4. 设备摘要改为从当次 `device.txt` 读取主 ABI、支持列表与每个包的状态。

### 复跑记录

_（本节由修订后的 run 填入；历史数字见第 1 节，不受影响。）_

| 项 | 值 |
|---|---|
| 源码 SHA | 待填 |
| run | 待填 |
| 通用包字节 / SHA-256 | 待填 |
| arm64 包字节 / SHA-256 | 待填 |
| 减少量 | 待填 |
| 设备主 ABI / 支持列表 | 待填 |
| 两包安装 / 启动 | 待填 |
| 内容校验（DEX/资源/模型/arm64 库） | 待填 |

---

## 3. 复算方法

```bash
# 逐条目字节账（归档脚本，取自 #105，未改）
python3 tools/apk-abi-probe/analyze_apk.py <apk> out.json

# 两包对比表
python3 tools/apk-abi-probe/compare_packages.py universal.json arm64.json

# 共同条目按内容比对
python3 tools/apk-abi-probe/compare_entry_hashes.py universal.apk arm64.apk

# 设备摘要（从 device.txt 读）
python3 tools/apk-abi-probe/summarize_device.py smoke-*
```

`analyze_apk.py` 自带残差断言：`条目合计 + 容器差额` 必须精确等于文件字节，
不等就直接抛错。两包残差均为 0。

## 4. 边界

- 正式签名与正式发布不在本报告范围。试产用每次运行现生成的一次性测试密钥。
- 本轮无需接手机。原生 ARM 离线 OCR 与保留数据的覆盖升级，留作正式提供
  arm64 下载前的验收项。
