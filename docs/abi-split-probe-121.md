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

| 项 | 值 |
|---|---|
| 源码 SHA | `e342cbd1f6197b291a575e1caed7f4a6ab01d7b4` |
| run | [46668931127](https://github.com/ertutio/TabulaV3/actions/runs/46668931127)（`build` + `device-smoke` 均 success） |
| 通用包 | **59,634,118 B** · `2348cd0c2a50938362340ffca38b4739d171b682cbcd265ff7c33dae6913a739` |
| arm64 包 | **38,184,827 B** · `8fbe2c02c92821f14387f820e948c758bdc6abdc245d54e946ecbf133150c817` |
| 减少量 | **21,449,291 B = 20.46 MiB = 36.0%** |
| 版本（从 APK 读） | `com.tabula.v3` / versionCode 6 / versionName `3.4` |
| 设备主 ABI / 支持列表 | `x86_64` / `x86_64,arm64-v8a` |
| 两包安装 / 启动 | 均 `Success` / `Status: ok`（COLD） |
| 内容校验 | DEX 2、资源 83、OCR 模型 2、arm64 库 5 —— 逐条 SHA-256 全一致，同名不同内容 0 |

#### 与历史结论的关系

| 项 | 历史（`cd1ea66`） | 复跑（`e342cbd`） | 差 |
|---|---:|---:|---:|
| 通用包 | 59,601,358 | 59,634,118 | +32,760 |
| arm64 包 | 38,152,067 | 38,184,827 | +32,760 |
| **减少量** | **21,449,291** | **21,449,291** | **0** |

两包各多 32,760 B，减少量**精确不变**。原因是基底从 `V4.0.1-preview` 换到了
当前 master：两包都多出同样大小的版本/资源元数据，而原生库与容器对齐的差额不变。
这正说明「减少量由 ABI 裁剪决定，与基底版本无关」。

**历史数字不改**：第 1 节仍是 `cd1ea66` 那次构建的记录，本节是 `e342cbd` 的记录。

#### 复跑中发现并修掉的两处

1. `compare_packages.py` 的报告抬头把基底写死成 `V4.0.1-preview`，换基底后是错的，
   已改为不写具体 SHA（由 `BUILD.txt` 与 PR 索引给出）。
2. `summarize_device.py` 在包被跳过时仍会沿用上一次的 `pid`，已改为只有
   `install_and_launch_ok` 才输出进程号。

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
