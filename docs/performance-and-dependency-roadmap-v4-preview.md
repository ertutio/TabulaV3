# Tabula 4.0 预览版之后的性能与依赖计划

## 4.2.0 清理与构建

[测量记录与原始样本](evidence-2026-12-12/cleanup.md)涵盖按时间列表、永久删除前的副本读取和云端验证。相同的 300 张同日或时间未知样本中，首屏组合了 12 张缩略图。100 张没有副本提示的样本，永久删除确认前的额外摘要流由 100 条降到 0 条。云端滚动长尾仍有波动，不能据此承诺具体手机的帧率。OCR 模型、识别分辨率和运行时依赖保持原样。

## 4.0.2 冻结状态

工具链升级、OCR 进度和缓存、图库入口及批量撤销测量已合入。引擎替换、双实例和尺寸实验已归档。生产保留单实例、1600 像素策略和默认 1,200 条缓存。通用 APK 首发，可选 arm64 包待原生离线 OCR 和保数据升级验证。以下保留预览阶段的计划。[交付与测量索引](https://github.com/ertutio/TabulaV3/pull/105)

全局性能对照冻结到已发布的 V4.0.1-preview，应用源码 SHA 为 `9904af78905a10e857cf286e3d3cca9aadccc081`。全局 A/B 显式传入该 SHA 和候选 SHA。单项 OCR 改动用候选的 `master` 基底作对照，避免把已有优化算进本次收益。两类测量都记录工具版本与 APK 摘要。 [V4.0.1-preview](https://github.com/ertutio/TabulaV3/releases/tag/V4.0.1-preview)

## 截至 2026-12-03 的主线状态

回收站视觉版本比对 [#143](https://github.com/ertutio/TabulaV3/pull/143) 已合入（`e75ae775`），视觉候选供人工比对，永久删除前继续按文件大小和新计算的 SHA-256 复核。归档弹层试点 [#141](https://github.com/ertutio/TabulaV3/pull/141) 随后合入（`eee418fc`）。

撤销后列表可见时间与图库首图、回前台和切源的云端测量均已合入。相似组重建与精确副本重复读取已有小样本记录。[#140](https://github.com/ertutio/TabulaV3/pull/140) · [#142](https://github.com/ertutio/TabulaV3/pull/142) · [#144](https://github.com/ertutio/TabulaV3/pull/144) · [#145](https://github.com/ertutio/TabulaV3/pull/145)

一加 PLR110（API 37）在 `025a58d9` 上用 96 张固定截图单轮测量，本地 OCR 路径与当时主线 `612eab56` 一致。点击后 0.294 秒显示准备状态，0.478 秒显示首个数字进度，3.044 秒首张可勾选，51.238 秒全扫完成（含手动继续与页面观测）。同进程重开同来源为 0.276 秒，96 次缓存命中，额外识别 0 次。[一加真机记录与原始数据](https://github.com/ertutio/TabulaV3/blob/82e1a2805313e50b5d2f99b7dc095dc64b476306/benchmark/results/archive-sheet-glass-oneplus-20261203/README.md)

一加 PLR110（API 37）从设置页切换开关，在深色归档弹层完成真实滚动、合成照片归档及撤销。关、开两档分别取得 211、229 条应用窗口有效帧，仅用于确认两档实际运行。API 31 回退已验。浅色真机开关配对未测，维护者已免于本轮补测。[一加真机记录与原始数据](https://github.com/ertutio/TabulaV3/blob/82e1a2805313e50b5d2f99b7dc095dc64b476306/benchmark/results/archive-sheet-glass-oneplus-20261203/README.md)

构建工具链已升级到 Gradle 8.13、AGP 8.13.2、Kotlin 和 Compose 编译插件 2.3.10。OCR 引擎替换、双实例和解码尺寸试验已归档，生产保留单实例及现行 1600 像素策略。[#133](https://github.com/ertutio/TabulaV3/pull/133) · [#127](https://github.com/ertutio/TabulaV3/pull/127) · [#132](https://github.com/ertutio/TabulaV3/pull/132) · [#134](https://github.com/ertutio/TabulaV3/pull/134)

## 开发与验收集中在云端

本地开发环境计划清理，仅保留 Android SDK 等基础设施。性能基线的工具开发与调试集中在云端工作区，APK 构建、Android 模拟器测量和报告生成统一在 GitHub Actions 执行。后续性能 PR 和依赖 PR 的基线对照也沿用这条路径，可以在本地 AVD、Gradle 缓存、测试照片和日志清理后继续推进。

从全新云端 runner 验证流程可以重建。工作流按仓库配置准备 JDK、SDK 和系统镜像，用仓库里的生成器创建合成数据。把基线报告、APK 与环境摘要、原始日志和 trace 上传到 Actions 产物，并在 PR 中记录 run 链接与对应提交。需要长期复现的夹具参数和报告摘要随仓库保存。真机验证留作后续补充。

## 建立基线时的记录

| 项目 | 状态与证据 |
| --- | --- |
| 预览版 A/A | [#111](https://github.com/ertutio/TabulaV3/pull/111) 已合入。API 36 两轮使用同一份 APK 和同一份 96 张 JPEG 夹具。不同宿主上的冷、热启动 TTID 中位数相差 23.1% 和 76.5%，用来判断云端波动。 [原始报告](https://github.com/ertutio/TabulaV3/actions/runs/46059006041/artifacts/15228823615) |
| OCR 进度与缓存 | [#109](https://github.com/ertutio/TabulaV3/pull/109) 已交付进度和停止。[#110](https://github.com/ertutio/TabulaV3/pull/110) 已交付截断前判定的批量缓存及到期重判。12 张合成截图首轮识别 12 张，重开识别 0 张。 [#110 测试产物](https://github.com/ertutio/TabulaV3/actions/runs/46068066343/artifacts/15231644135) |
| 副本候选筛选 | [#113](https://github.com/ertutio/TabulaV3/pull/113) 已合入，筛选复用回收站身份集合。云端 5 万张同尺寸的极端夹具，单独筛选从 97.45 ms 降至 2.17 ms；1,200 张同尺寸候选较多的测试中摘要读取仍占主要耗时。两种模拟器配置的副本与删除前复核测试通过。 [原始产物](https://github.com/ertutio/TabulaV3/actions/runs/46265339244) |
| 大批量 OCR | #112 已合入。API 36 的 96 张冷扫，分析器三轮中位数 54.6 秒，原生识别约占 93%。真实页面冷扫首次可操作用时 56.8 秒，重开 0.18 秒且 96 张全命中。410 张测量在 400 条容量下重开只重识别淘汰的 10 张。大批量测量已改为手动选跑。 [#112](https://github.com/ertutio/TabulaV3/pull/112) · [测量产物](https://github.com/ertutio/TabulaV3/actions/runs/46296346644/artifacts/15325365422) |
| 降分辨率实验 | #115 完成实验，生产解码策略继续使用原配置。1920 px 在两轮同机配对里均缩短原生识别，但真实页面冷扫一快一慢，96 张扩展集两轮均有 11 张文本或判定差异。1200 px 实验也出现小字截止信息丢失。 [#115](https://github.com/ertutio/TabulaV3/pull/115) · [同机配对](https://github.com/ertutio/TabulaV3/actions/runs/46339168891) |

[历史 A/A](../benchmark/results/aa-2026-11-13/README.md) 使用应用提交 `474129ed`，同一构建的两轮热启动中位数相差 42.3%。[历史 OCR 试点](intent-batch-pilot-report-2026-11-25.md) 记录了四 ABI 通用 Release APK 增量约 29.35 MiB。两份历史证据分别保留；ARM 真机的 OCR 耗时和当前分发体积另测。

## 原始测量计划与验收方法

1. 使用现有[手动工作流](../.github/workflows/performance-baseline.yml)、[API 36 云端协议](../benchmark/protocol-v1.json)和 Macrobenchmark。显式传入冻结基线 `baseline_commit`；A/B 同时传入 `candidate_commit`。记录应用与测量工具 SHA、模拟器 build、渲染模式、编译模式、依赖版本与夹具摘要。使用保留 R8 的 Release 派生可测构建及隔离测试环境。
2. 先跑 **A/A** 验证新基线的波动，然后在同一会话、同一模拟器以 **A→B / B→A** 对照候选。两侧使用同一份合成照片、应用设置、权限和缓存条件。报告每项中位数、P95、样本数、两会话差异、原始日志和 trace。当前端动作未命中、帧无有效样本或设备断连时，标明未完成。首轮以可复现为准，积累重复数据后再定合入阈值。
3. 保留现有启动首帧、切牌、摸牌、大图和 PSS 快照。另记**首张照片可见**的时点。新增较大图库的固定夹具，先试 1,000 张并记录来源、回收站和同大小候选的分布。OCR 另用仓库的合成截图，避免把 1,000 张照片逐张识别变成每次 CI 的固定成本。夹具规模根据首轮耗时调整并冻结。
4. 新增三条定向测量。**副本扫描**记录库行数、哈希文件数、读取字节和主线程筛选耗时。**暂存清理与批量撤销**记录打开到候选可操作、提交到可撤销、撤销到列表恢复，以及 MediaStore 查询次数与返回行数。**凑一批**记录首次模型准备、解码和 OCR 次数、命中条数、缓存写入次数、首批可操作耗时。Release 包记录总字节及 ABI、模型资源体积。玻璃关闭作为日常基准，单列开关开启时的查看器试验，采到有效帧后再评价渲染。

### 大批量 OCR 分段扫描的原始验收标准

「凑一批」已有进度和停止。现有分析器逐张识别缓存未命中的候选，等全部检查完再分类、排序和返回；推荐与低优先级的合计 10 张上限在组批时才生效。首个实现沿用现有解码、识别和保护规则，先减少看到可操作结果前必须跑完的 OCR 数量。 [分析器](https://github.com/ertutio/TabulaV3/blob/50fc818d33612defd89855957a49f77fd31552d4/app/src/main/java/com/tabula/v3/data/intent/IntentBatchAnalyzer.kt#L154-L251) · [组批规则](https://github.com/ertutio/TabulaV3/blob/50fc818d33612defd89855957a49f77fd31552d4/app/src/main/java/com/tabula/v3/data/intent/IntentBatchBuilder.kt#L115)

1. **首个实现 PR 交付本地 OCR 分段。** 当文字辅助关闭时，按现有候选顺序处理，每段先以 24 次缓存未命中的 OCR 尝试为试验预算。有效缓存命中直接纳入已检查范围。完成一段即展示该范围的结果、已检查数和剩余数，提供「继续扫描」，首段没有可推荐图片也能继续。命中缓存的重开应可直接恢复结果。同一来源继续时复用已完成段的判定；换来源、权限变化或退出后按现有代际规则丢弃过期任务。仅已检查且经用户确认选中的图片可提交，沿用现有保护和提交前复核。已有勾选按完整媒体身份保留，后续段的新增结果保持未选中。完整扫描结束后，在同一有效图库快照和判定时间下，逐图判定及最终排序应和现行一次扫完一致。主动开启文字辅助时沿用现有授权流程和分析方式。
2. **首项验收复用 #112，手动在 GitHub Actions 的 API 36 模拟器测量。** 用同一份 96 张夹具、同一模拟器内的 A→B 与 B→A 比较实际页面点击到首张可操作、完成扫描和暖态重开的耗时，同时记录首段检查数、解码及 OCR 次数、缓存命中和内存峰值。冷扫首项应在两个顺序中都更早可操作。分别报告完整扫描成本和暖态回归，空结果单列等待到可继续的时间。用既有金标和扩展集核对保护类、过期状态和推荐档位，另验证首段无结果、继续扫描、停止和换来源、部分权限、跨卷同 ID、已选项随范围或权限变化失效。测量无有效样本或 CI 因环境中断时，记录缺口并附原始产物。 [#112 验收入口与夹具](https://github.com/ertutio/TabulaV3/pull/112)
3. **复测大图库反复打开的缓存成本。** 首项验收后，用 410 张和更大候选集按媒体身份统计同批重开与重叠范围切换时的淘汰、重识别和持久化成本。确认淘汰带来可感知的等待后，再单独比较提高当前 400 条上限与调整淘汰策略的效果。仍只持久化脱敏判定，保留原有内容、权限、引擎、规则、到期及辅助服务失效条件。 [缓存实现](https://github.com/ertutio/TabulaV3/blob/50fc818d33612defd89855957a49f77fd31552d4/app/src/main/java/com/tabula/v3/data/intent/IntentVerdictCache.kt#L49-L134)
4. **后续实验评估全量吞吐。** 若首段已明显缩短但用户经常扫完且全量仍慢，再单独对照同分辨率的单实例与最多两个独立 Tesseract 实例，记录整批耗时、内存峰值、取消和逐图判定。现有识别器串行保护同一个原生实例，协程并发依然要排队。只有收益可复现且结果和资源开销通过验收才采用。引擎替换与重新调整解码尺寸暂缓。 [现有原生实例调用](https://github.com/ertutio/TabulaV3/blob/50fc818d33612defd89855957a49f77fd31552d4/app/src/main/java/com/tabula/v3/data/intent/TesseractTextRecognizer.kt#L85-L124)

## 原始代码优化队列

| 顺序 | 源码发现与改法 | 验收重点 |
| --- | --- | --- |
| 已合入 · 副本候选 | [#113](https://github.com/ertutio/TabulaV3/pull/113) 已消除筛选循环内重复构建回收站身份集合。摘要读取若仍是实际图库的主要开销，另测重复文件读取量后再评估有界摘要缓存。 [测量说明](https://github.com/ertutio/TabulaV3/blob/50fc818d33612defd89855957a49f77fd31552d4/docs/evidence-2026-11-28/duplicate-scan-105.md) | 对照候选与提示结果、摘要读取量和筛选耗时。保留跨卷身份、回收站成员不能作留存证据及永久删除前复核。 |
| 优先 · OCR | 做分段扫描与实际入口验收。 | 先缩短首批结果等待，再比较重开和全量完成的成本。 |
| 并行测量 · 批量提交与撤销 | #117 定向测量事务的 MediaStore 查询与批次重建，基线确定后再决定是否按卷和媒体 ID 缩小全库查询。 [#117](https://github.com/ertutio/TabulaV3/pull/117) | 少量选择下报告实际返回行数与两段耗时。覆盖跨卷同 ID、旧聚合 URI、部分权限、系统已入回收站、原文件被改或删、已恢复后重新入站，以及连续两批独立撤销。未能确认的项沿用保守处理。 |
| 已合入来源汇总 · 暂存清理与图库刷新 | #118 已把来源汇总改为单次遍历。纯计算基准改善，真实页面的两种模拟器规格结果方向不一致。后续先测前台快照刷新，再考虑合并刷新或增量查询。 [#118](https://github.com/ertutio/TabulaV3/pull/118) | 大图库入口和切换来源的首次可交互耗时。快速切换只提交最新结果。保留部分授权集合变化、外部编辑或删除、日期跨天、回收站对账及旧扫描晚返回的回归。 |
| 按数据排期 · 大图和相似组 | 普通查看器的高清请求尺寸随动画缩放更新。先数双击、拖动、复原实际触发的请求和解码；如有重复，再试停稳后分档请求。相似推荐已有时间范围和 dHash 缓存，先采相似组重建次数、候选对和哈希命中率，再决定是否细化缓存失效。 [高清请求](../app/src/main/java/com/tabula/v3/ui/components/ViewerOverlay.kt#L638) · [相似组检测](../app/src/main/java/com/tabula/v3/data/repository/SimilarGroupDetector.kt#L110) | 检查高清停稳后的画质、HDR/实况、玻璃采样及回退。相似推荐保留原组身份、冷却和抽样行为。 |

## 依赖升级与发布体积的原始评估

先登记当前版本、官方兼容范围、候选版本和升级原因。核查时使用的 [版本目录](../gradle/libs.versions.toml) 包含 AGP 8.9.1、Kotlin 2.3.0、Compose BOM 2024.12.01、Coil 2.7.0、Media3 1.5.1、协程 1.10.2、Tesseract4Android 4.8.0；[Gradle Wrapper](../gradle/wrapper/gradle-wrapper.properties) 为 8.11.1，应用 minSdk 31、compile/target SDK 36。构建工具链优先核对 Gradle、AGP、JDK、Kotlin、Compose 插件和 D8/R8 的组合，尤其是 Release 构建。候选版本按实施时的官方兼容表和回归结果选定。 [Kotlin 与 AGP 兼容表](https://developer.android.com/build/kotlin-support) · [AGP 发布说明](https://developer.android.com/build/releases/gradle-plugin)

- **按关联拆小 PR。** 构建工具链先独立验证 Debug、Release、R8、设备测试 APK 和现有性能任务。Jetpack / Compose 一组，复测卡片、弹层、回收站与玻璃门控。协程若升级，补取消与旧扫描晚返回。Coil 和 Media3 分开升级，分别复测缩略图缓存、大图、EXIF/HDR、实况播放。涉及跨主版本的迁移单列。
- **OCR 与 APK 体积单独决策。** V4.0.1-preview 发布包为 59,614,169 字节，其中离线模型及四种 ABI 的两项 OCR 原生库合计 48.07%。下一步可试产 arm64 包，实测大小和覆盖升级。把 GitHub 下载体验、设备覆盖、离线模型、R8 和签名/升级兼容都列入决策。需要调整包分发或 OCR 引擎时另开 PR。 [发布版 APK 体积复算](../benchmark/results/v4.0.1-preview-apk/REPORT.md)
- **每组保留可回退的边界。** 附依赖差异、验证过的构建与设备配置、受影响路径的 A/B 结果。性能变化落在 A/A 波动内时，记录为差异未确定。云模拟器先用于代码归因和回归筛查；ARM OCR、GPU 帧耗时、HDR 和实际滑动手感在日后真机补测。

## 接下来

后续按实际图库中可复现的慢点安排优化。通用包作为现有分发方式，若增加可选 arm64 包，先核对原生离线 OCR 与正式签名保数据覆盖升级。[#121](https://github.com/ertutio/TabulaV3/pull/121)
