# 暂存清理的会话与回归检查

适用于「按内容」和「凑一批」。普通首页划卡和「按时间」沿用各自的操作方式。建议先读 [页面会话](../app/src/main/java/com/tabula/v3/ui/cleanup/IntentScanSession.kt) 和 [选择快照](../app/src/main/java/com/tabula/v3/data/intent/IntentScan.kt)。

## 如何定位问题

| 现象 | 首先检查 | 必须保留的行为 |
| --- | --- | --- |
| 返回后丢勾选、回到第一张 | `IntentScanSession`、`IntentScanRecovery`、`IntentReviewPersistence` | 同一来源先恢复有效检查、选择和游标。取消更换来源保留旧会话。确认不同来源会替换活动会话。 |
| 中断后重扫 | `IntentScanRunner`、`IntentBatchAnalyzer`、`IntentReviewSessionStore` | 区分完成的本地检查、已发布的分段判定和还在识别的照片。已完成的检查可以多于最后一个完整分段。取消后的迟到结果不能写回。 |
| 切换服务重复发请求 | `IntentReviewController`、`IntentReviewAccess`、`IntentReviewSessionStore` | 本地 OCR 可跨服务复用。复核记录分别读写，授权分别核对。发出请求前先写未完成记录，恢复不会自动重发已登记的中断项。 |
| 仍在有效期的优惠券被推荐 | `IntentRules`、`IntentVerdict.withCurrentProtection`、`IntentBatchBuilder` | 到期前临时排除。版本 4 允许读取兼容的版本 3 证据，按当前规则保护。改规则时重新核对证据兼容范围。 |
| 划错照片、结果顺序跳动 | `IntentCardPool`、`IntentCardOrder`、`HomeIntentRanker` | 已看和当前照片保持位置，重新排序未看部分。手势带回照片身份。首页只在用户允许时使用现有建议。 |
| 无法提交、撤销影响了其他记录 | `waitingSelections`、`IntentBatchCommit`、`IntentCommitController` | 只等待勾选中仍待复核的照片。提交前再查可见性、卷、ID、版本、来源、长期保留与回收站状态。只用本次新增的身份和删除时间撤销。 |

`MainActivity` 提供权限和图库版本、生命周期、导航、系统操作与页面绑定。选择只在会话维护一份。扫描换代会取消旧任务。已在回收站锁内取得写入资格的操作仍须发布实际回执，即使原页面已离开。

## 4.2.0 的按时间与分享待清

| 行为 | 入口与边界 |
| --- | --- |
| 进入待清 | `CleanupShortcutActivity` 只转发两个固定目的地。主页面不会继承静态快捷入口的清空任务标志。首次授权、引导、使用前须知和本次媒体快照生效后再消费。 |
| 卡片 | `CleanupCardDeck` 复用主页手势，`CleanupCardReview` 维护本次浏览与可撤销编辑。时间页使用 `StagedCleanupState` 里的勾选。分享页仅保留本次界面中原图与标记均未变的选项。横滑、上滑、返回和点开大图都不会写回收站。 |
| 确认移入 | `CleanupMoveGuard` 只重查所选 MediaStore 行。应用失去权限、替换照片或找不到照片时，停止提交并刷新。照片身份为存储卷和 ID，复核同时比较元数据。 |
| 分享标记 | `RelayRecycleTransaction` 核对确认记录，整批写一次回收站并读回，最后按原标记内容移除。重新分享的标记不随旧记录删除。移除未成功时，用户可从记录列表重试。 |
| 本地进度 | 按时间和分享待清的划卡只做本次选择。OCR 检查点与服务复核是按内容的独立功能。回到「凑一批」沿用原来的有效进度。 |

## 数据与授权

- OCR 原文、判定、会话与各服务复核记录的有效条件不同。保留原有指纹格式，并在恢复选择、首页排序和提交时另查存入时间。不要为了切换服务或改排序清除图库缓存。
- 旧原文指纹没有存入时间。会话发现同一卷与 ID 的照片版本变化时，重新检查前须让对应的原文和各服务的旧判定失效。即使马上退出、解码失败或换服务，也不能用上一张照片的文字发起复核。检查失败不要把旧文字当作候补。若系统提供的全部版本信息都相同，仅凭媒体元数据无法发现内容替换。
- 首页排序只读取部分候选，不能据此撤销选择。打开完整清理会话时才按当前授权范围和保护规则取消失效勾选，保留检查结果供权限恢复后复用。
- 勾选和游标走独立的行更新。完整检查点、增量和来源激活共用写入顺序。尚未入库的行补存检查点，不能用旧任务覆盖较新的选择。
- 「回首页继续检查」控制已有任务，「首页优先显示建议」控制下一批排序。进入后台仍暂停。摘要长期授权仅适用于对应服务，详细复核限本批。仅用模拟传输测试，禁止把原文、图片内容或密钥写入诊断。
- 清空合成夹具的辅助函数仅用于一次性测量环境。升级验证须沿用旧安装的数据，禁止卸载或清除应用数据。

## 如何复验

先在仓库根目录运行相关单测和设备测试编译。构建依赖处理见 [AGENTS.md](../AGENTS.md)。

```bash
bash tools/run-ci-gradle.sh --no-daemon :app:testDebugUnitTest --tests '*Intent*' --tests '*StagedCleanup*' --tests '*RecycleBin*' :app:assembleDebugAndroidTest
```

以下均为手动触发的 GitHub Actions。选择实际候选分支并记录运行的提交。使用隔离 Debug 包和全新 API 36 模拟器。

| 变动 | 工作流 | 选择的输入 |
| --- | --- | --- |
| 按时间、分享清理与图集 | [暂存清理](../.github/workflows/verify-staged-cleanup.yml) | 分别选 `continuity`、`cards` 和 `shortcut`。最后一组从全新安装、未授权的状态启动。 |
| 列表与玻璃 | 同上 | 选 `rows`，开启 `glass_checks`。核对每组构建的照片数、末图点击和颜色采样。 |
| 旧数据、判定兼容、授权记录 | [升级对照](../.github/workflows/upgrade-verification.yml) | 默认从 V4.0.10 起跑。单独开启 `from_410` 从 V4.1.0 起跑。两轮分别核对 seed、同版 control、upgraded 和 resume 的检查、选择、复核和重试计数。 |
| 勾选、游标写入 | 同上 | 单独开启 `measure_selection_writes`，检查三组旧新对照和强停重开结果。 |
| 界面与排版 | 同上 | 单独开启 `compare_cleanup_ui`，核对浅色、窄屏深色大字和无结果。 |
| 暂停、恢复、等待项、提交撤销 | [批次测试](../.github/workflows/verify-intent-batch.yml) | 开启 `run_recovery_only`。 |
| 系统部分授权与跨卷 | 同上 | 单独开启 `run_partial_ocr`，同时运行完整页面回归。 |
| 识别和排序 | 同上 | 单独开启 `run_scan_all_96`，逐图对照手动继续与连续扫描、首段提前显示与常规显示。 |
| 按时间与按内容的效果 | 同上 | 同时开启 `run_recovery_only` 和 `run_cleanup_value`。50 张合成图使用真实本地 OCR，模拟文字回复固定为 NONE，不能用来评价模型。 |

升级工作流同一分支的不同模式应顺序执行，后发任务会取消前一个。每次以实际产物和断言判断结果，未完成的场次保留为未完成。
