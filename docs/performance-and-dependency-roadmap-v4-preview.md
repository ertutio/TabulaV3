# Tabula 4.0 预览版之后的性能与依赖计划

性能对照冻结到已发布的 [V4.0.1-preview](https://github.com/ertutio/TabulaV3/releases/tag/V4.0.1-preview)，应用源码 SHA 为 `9904af78905a10e857cf286e3d3cca9aadccc081`。后续 A/B 显式传入该 SHA 和候选 SHA，分别记录测量工具版本与可测 APK 摘要。

目标是缩短大图库里的等待、减少重复读图和计算。当前优先收尾大批量 OCR 基线，再根据实测选一个冷扫优化假设。副本扫描的首项优化已合入，批量提交与撤销的 MediaStore 查询可独立测量。依赖升级在本轮测量之后单独排期。

## 开发与验收集中在云端

本地开发环境计划清理，仅保留 Android SDK 等基础设施。性能基线的工具开发与调试集中在云端工作区，APK 构建、Android 模拟器测量和报告生成统一在 GitHub Actions 执行。后续性能 PR 和依赖 PR 的基线对照也沿用这条路径，可以在本地 AVD、Gradle 缓存、测试照片和日志清理后继续推进。

从全新云端 runner 验证流程可以重建。工作流按仓库配置准备 JDK、SDK 和系统镜像，用仓库里的生成器创建合成数据。把基线报告、APK 与环境摘要、原始日志和 trace 上传到 Actions 产物，并在 PR 中记录 run 链接与对应提交。需要长期复现的夹具参数和报告摘要随仓库保存。真机验证留作后续补充。

## 已完成与待验收

| 项目 | 状态与证据 |
| --- | --- |
| 预览版 A/A | [#111](https://github.com/ertutio/TabulaV3/pull/111) 已合入。API 36 两轮使用同一份 APK 和同一份 96 张 JPEG 夹具。不同宿主上的冷、热启动 TTID 中位数相差 23.1% 和 76.5%，用来判断云端波动。 [原始报告](https://github.com/ertutio/TabulaV3/actions/runs/46059006041/artifacts/15228823615) |
| OCR 进度与缓存 | [#109](https://github.com/ertutio/TabulaV3/pull/109) 已交付进度和停止。[#110](https://github.com/ertutio/TabulaV3/pull/110) 已交付截断前判定的批量缓存及到期重判。12 张合成截图首轮识别 12 张，重开识别 0 张。 [#110 测试产物](https://github.com/ertutio/TabulaV3/actions/runs/46068066343/artifacts/15231644135) |
| 副本候选筛选 | [#113](https://github.com/ertutio/TabulaV3/pull/113) 已合入，筛选复用回收站身份集合。云端 5 万张同尺寸的极端夹具，单独筛选从 97.45 ms 降至 2.17 ms；1,200 张同尺寸候选较多的测试中摘要读取仍占主要耗时。两种模拟器配置的副本与删除前复核测试通过。 [原始产物](https://github.com/ertutio/TabulaV3/actions/runs/46265339244) |
| 大批量 OCR | [#112](https://github.com/ertutio/TabulaV3/pull/112) 待验收。已测 96 张固定夹具，冷轮分析中位数约 53.4 秒，原生识别约占 94%，暖轮 96 张全命中。合入前补实际页面首张可操作时间，修正 410 张缓存留存口径，并把大批测量改为手动选跑。 [测量产物](https://github.com/ertutio/TabulaV3/actions/runs/46164484746/artifacts/15272110512) |

[历史 A/A](../benchmark/results/aa-2026-11-13/README.md) 使用应用提交 `474129ed`，同一构建的两轮热启动中位数相差 42.3%。[历史 OCR 试点](intent-batch-pilot-report-2026-11-25.md) 记录了四 ABI 通用 Release APK 增量约 29.35 MiB。两份历史证据分别保留；ARM 真机的 OCR 耗时和当前分发体积另测。

## 1. 在 GitHub Actions 刷新预览版基线

1. 使用现有[手动工作流](../.github/workflows/performance-baseline.yml)、[API 36 云端协议](../benchmark/protocol-v1.json)和 Macrobenchmark。显式传入冻结基线 `baseline_commit`；A/B 同时传入 `candidate_commit`。记录应用与测量工具 SHA、模拟器 build、渲染模式、编译模式、依赖版本与夹具摘要。使用保留 R8 的 Release 派生可测构建及隔离测试环境。
2. 先跑 **A/A** 验证新基线的波动，然后在同一会话、同一模拟器以 **A→B / B→A** 对照候选。两侧使用同一份合成照片、应用设置、权限和缓存条件。报告每项中位数、P95、样本数、两会话差异、原始日志和 trace。当前端动作未命中、帧无有效样本或设备断连时，标明未完成。首轮以可复现为准，积累重复数据后再定合入阈值。
3. 保留现有启动首帧、切牌、摸牌、大图和 PSS 快照。另记**首张照片可见**的时点。新增较大图库的固定夹具，先试 1,000 张并记录来源、回收站和同大小候选的分布。OCR 另用仓库的合成截图，避免把 1,000 张照片逐张识别变成每次 CI 的固定成本。夹具规模根据首轮耗时调整并冻结。
4. 新增三条定向测量。**副本扫描**记录库行数、哈希文件数、读取字节和主线程筛选耗时。**暂存清理与批量撤销**记录打开到候选可操作、提交到可撤销、撤销到列表恢复，以及 MediaStore 查询次数与返回行数。**凑一批**记录首次模型准备、解码和 OCR 次数、命中条数、缓存写入次数、首批可操作耗时。Release 包记录总字节及 ABI、模型资源体积。玻璃关闭作为日常基准，单列开关开启时的查看器试验，采到有效帧后再评价渲染。

### 优先处理大批量 OCR 的等待

「凑一批」已经显示检查进度并支持停止。候选仍逐张处理，推荐与低优先级的合计上限在组批时生效。冷缓存等待主要取决于未命中图片的识别耗时。

1. 在 #112 用固定夹具补齐实际页面冷扫和重开，记录首张可操作时间、候选数、解码和原生识别耗时、命中与写入。文字辅助关闭。复用现有进度、停止、换来源与迟到结果回归。
2. 下一条优化 PR 只验证一个假设。优先检查大图解码尺寸是否放大了原生识别耗时。用同内容的高、低分辨率样图做配对实验，记录实际解码尺寸、阶段耗时，并与现有方案对比分类、过期状态、保护类结果和推荐档位。以速度与识别质量对照决定是否采用。
3. 若冷扫仍需分段，再评估显式展示已分析范围并允许继续扫描。推荐结果继续遵循现有保护和提交规则。

## 2. 代码优化队列

| 顺序 | 源码发现与改法 | 验收重点 |
| --- | --- | --- |
| 已合入 · 副本候选 | [#113](https://github.com/ertutio/TabulaV3/pull/113) 已消除筛选循环内重复构建回收站身份集合。摘要读取若仍是实际图库的主要开销，另测重复文件读取量后再评估有界摘要缓存。 [测量说明](evidence-2026-11-28/duplicate-scan-105.md) | 对照候选与提示结果、摘要读取量和筛选耗时。保留跨卷身份、回收站成员不能作留存证据及永久删除前复核。 |
| 2 · 批量提交与撤销 | 「凑一批」提交前和批量撤销的核验都调用 `loadAllData()`。它会把全库行转成对象，并派生卡片列表和系统图集。先把这两处改为对本批可确认的卷和媒体 ID 定向查询，按实际结果更新。 [提交](../app/src/main/java/com/tabula/v3/MainActivity.kt#L2939) · [撤销](../app/src/main/java/com/tabula/v3/MainActivity.kt#L1493) · [全库查询](../app/src/main/java/com/tabula/v3/data/repository/LocalImageRepository.kt#L528) | 少量选择下报告返回行数与两段耗时。覆盖跨卷同 ID、旧聚合 URI、部分权限、系统已入回收站、原文件被改或删、已恢复后重新入站，以及连续两批独立撤销。未能确认的项沿用保守处理。 |
| 3 · 暂存清理与图库刷新 | 暂存入口在主线程汇总来源；换范围、跳过或撤销后又筛选全库并按日分组。来源汇总先分桶再展开，随后多次遍历求名称、数量和时间。先把纯计算移到后台，用同一代图库快照复用来源汇总，减少重复遍历。另给回前台的全库快照增加分段计时，确认重扫成本后再评估合并刷新或增量查询。 [清理入口](../app/src/main/java/com/tabula/v3/MainActivity.kt#L1046) · [来源汇总](../app/src/main/java/com/tabula/v3/data/cleanup/StagedCleanupRules.kt#L160) · [前台刷新](../app/src/main/java/com/tabula/v3/MainActivity.kt#L1329) | 大图库入口和切换来源的首次可交互耗时。快速切换只提交最新结果。保留部分授权集合变化、外部编辑或删除、日期跨天、回收站对账及旧扫描晚返回的回归。 |
| 进行中 · OCR | [#110](https://github.com/ertutio/TabulaV3/pull/110) 已交付新判定批量写入、容量控制和按时间重判。#112 完成大批量基线后，优先验证冷扫的单个优化假设。 | 记录冷扫与重开的真实等待、分阶段耗时及识别质量。保留跨卷身份、内容指纹、保护、取消和辅助服务隔离。 |
| 按数据排期 · 大图和相似组 | 普通查看器的高清请求尺寸随动画缩放更新。先数双击、拖动、复原实际触发的请求和解码；如有重复，再试停稳后分档请求。相似推荐已有时间范围和 dHash 缓存，先采相似组重建次数、候选对和哈希命中率，再决定是否细化缓存失效。 [高清请求](../app/src/main/java/com/tabula/v3/ui/components/ViewerOverlay.kt#L638) · [相似组检测](../app/src/main/java/com/tabula/v3/data/repository/SimilarGroupDetector.kt#L110) | 检查高清停稳后的画质、HDR/实况、玻璃采样及回退。相似推荐保留原组身份、冷却和抽样行为。 |

## 3. 依赖升级与发布体积

先登记当前版本、官方兼容范围、候选版本和升级原因。核查时使用的 [版本目录](../gradle/libs.versions.toml) 包含 AGP 8.9.1、Kotlin 2.3.0、Compose BOM 2024.12.01、Coil 2.7.0、Media3 1.5.1、协程 1.10.2、Tesseract4Android 4.8.0；[Gradle Wrapper](../gradle/wrapper/gradle-wrapper.properties) 为 8.11.1，应用 minSdk 31、compile/target SDK 36。构建工具链优先核对 Gradle、AGP、JDK、Kotlin、Compose 插件和 D8/R8 的组合，尤其是 Release 构建。候选版本按实施时的官方兼容表和回归结果选定。 [Kotlin 与 AGP 兼容表](https://developer.android.com/build/kotlin-support) · [AGP 发布说明](https://developer.android.com/build/releases/gradle-plugin)

- **按关联拆小 PR。** 构建工具链先独立验证 Debug、Release、R8、设备测试 APK 和现有性能任务。Jetpack / Compose 一组，复测卡片、弹层、回收站与玻璃门控。协程若升级，补取消与旧扫描晚返回。Coil 和 Media3 分开升级，分别复测缩略图缓存、大图、EXIF/HDR、实况播放。涉及跨主版本的迁移单列。
- **OCR 与 APK 体积单独决策。** 用 4.0 预览版实测通用包和各 ABI 的成本，再比较继续发布通用 APK 与提供按 ABI 构建的下载方案。把 GitHub 下载体验、设备覆盖、离线模型、R8 和签名/升级兼容都列入决策。需要调整包分发或 OCR 引擎时另开 PR。
- **每组保留可回退的边界。** 附依赖差异、验证过的构建与设备配置、受影响路径的 A/B 结果。性能变化落在 A/A 波动内时，记录为差异未确定。云模拟器先用于代码归因和回归筛查；ARM OCR、GPU 帧耗时、HDR 和实际滑动手感在日后真机补测。

## 接下来

1. 收尾 [#112](https://github.com/ertutio/TabulaV3/pull/112)，冻结大批量工作负载和报告口径。
2. 另开一个 OCR 冷扫优化候选，与当前实现做同一云端环境下的速度和质量对照。
3. 定向测量批量提交与撤销的 MediaStore 查询次数与返回行数，再决定是否把查询缩到本批媒体身份。
4. 依赖升级按关联拆分，待本轮性能测量完成后，从兼容范围与收益明确的一组开始。
