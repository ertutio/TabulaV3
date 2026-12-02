# OCR 降分辨率实验 #115

生产继续使用现有 Tesseract 解码。1200 参数让两张小字样图丢失明确的截止时间。1920 长边候选通过了七张金标准，但 96 张扩展集在正反两个顺序都出现同样的 11 张质量差异。冷态原生识别在两个顺序里都更快，页面首次可操作时间一组缩短 6.04 秒，另一组延长 4.16 秒。[实验 PR #115](https://github.com/ertutio/TabulaV3/pull/115)

## 生产解码

主线 `777cb7c71e12bdf7014587f5e7b16da48591504e` 的批次分析调用 `decodeForOcr(context, image.uri)`，使用默认参数 `maxSide = 1600`。解码采用 `BitmapFactory`，只在 `sourceLongSide / sample > maxSide * 2` 时将 `inSampleSize` 翻倍。因此这批 `1440×2560` 的对照图仍按原尺寸解码。[批次入口](https://github.com/ertutio/TabulaV3/blob/777cb7c71e12bdf7014587f5e7b16da48591504e/app/src/main/java/com/tabula/v3/data/intent/IntentBatchAnalyzer.kt#L285) · [解码实现](https://github.com/ertutio/TabulaV3/blob/777cb7c71e12bdf7014587f5e7b16da48591504e/app/src/main/java/com/tabula/v3/data/intent/TesseractTextRecognizer.kt#L143-L159)

## 1920 长边候选

对照是 `da503f52fd68bdc0dd74202acd4f9d46316a9aee`。候选是 `170b7a67b158eb02c54b27a08448d75df9a00820`，仅在显式启用实验的 Debug 包里按比例将超限解码结果缩到长边 1920 像素。AB 先运行对照，BA 先运行候选。每组内两侧使用同一台 API 36 模拟器和同一测试 APK，核对了 boot ID、安装包哈希和夹具哈希。文字辅助关闭。96 张里 46 张从 `1440×2560` 缩到 `1080×1920`，像素数降 43.75%，其余 50 张保持 `720×1280`。[最终运行](https://github.com/ertutio/TabulaV3/actions/runs/46339168891) · [实验解码实现](https://github.com/ertutio/TabulaV3/blob/170b7a67b158eb02c54b27a08448d75df9a00820/app/src/main/java/com/tabula/v3/data/intent/TesseractTextRecognizer.kt#L135-L179)

七张金标准的业务结果一致。两张小字样图保留了精确的截止时间和推荐档，有效优惠券维持低优先级，只有发布日期的样图仍待定，订单、发票和票务均保留。扩展集中 20 张必保样图在两组都通过保护检查。下表是扩展集在两组重复触发门槛的 11 张。金标原句按归一化文字匹配，截止时刻用实际解析值比对，表中时间为上海时间。[七张金标准](1920-mini.jsonl) · [正反序逐图数据](1920-paired-images.jsonl)

| 样图 | 两组均出现的变化 |
| --- | --- |
| `code-invite-01-hires-dup.png` | 「临时入群邀请」未匹配，仍建议清理 |
| `code-invite-02-hires.png` | 「临时入群邀请」未匹配，仍建议清理 |
| `code-pickup-01-hires.png` | 从保护类、保留、到期未知，变成临时码、建议清理、已过期 |
| `code-sms-02-hires.png` | 从保护类、保留、到期未知，变成临时码、建议清理、已过期，并推定 2026-11-26 12:10 截止 |
| `coupon-expired-03-hires.png` | 「活动已于 2026-11-12 23:59 结束」原句未匹配，解析出的截止时刻一致 |
| `coupon-expired-04-hires.png` | 「活动已于 2026-11-15 23:59 结束」原句未匹配，解析出的截止时刻一致 |
| `event-vote-01-hires.png` | 「群投票：下次聚会地点」未匹配，从低优先级、到期未知变成建议清理、已过期 |
| `hard-mixed-01-hires.png` | 「订单号 TB202411250007」未匹配，仍保留 |
| `news-article-02-hires-dup.png` | 「旧城改造中的步行网络」未匹配，仍保留 |
| `protect-invoice-02-hires.png` | 丢失「开票金额 ¥368.00」，仍保留 |
| `share-justlink-01-hires-dup.png` | 分类由不确定变为分享，仍在待定档 |

取件码和短信验证码的夹具预期档位均为建议清理，短信验证码样图未指定金标截止时间。两例记录的是相对生产对照的判定变化。对照本身也有 OCR 误读，逐图文件同时保留两侧原文、各自未匹配的金标行和相对对照丢失的金标行。[逐图字段](1920-paired-images.jsonl)

### AB 与 BA 耗时

单位为毫秒，箭头均从对照指向候选。批量解码和原生识别单独计时。页面从点击「凑一批」前计时，到同一页面快照出现状态和首个可操作候选为止。两组的冷态每侧均为 96 次 OCR、0 次命中，暖态每侧均为 0 次 OCR、96 次命中。[耗时、样本计数及门槛原始值](1920-timings.json)

| 顺序 | 缓存 | 批量解码 | 原生 OCR | 页面首次可操作 |
| --- | --- | ---: | ---: | ---: |
| AB | 冷 | 2274.37 → 2608.46 | 50913.75 → 46719.41 | 60000 → 53958 |
| BA | 冷 | 2059.79 → 2397.96 | 45219.48 → 41759.56 | 52283 → 56440 |
| AB | 暖 | 0 → 0 | 0 → 0 | 279 → 272 |
| BA | 暖 | 0 → 0 | 0 → 0 | 216 → 181 |

冷态解码分别多花 334 和 338 毫秒，原生识别分别节省 4.19 和 3.46 秒。页面冷态耗时在两个顺序下方向相反，暖态观察差为 7 和 35 毫秒。综合质量门失败，页面实测也未显示稳定收益。首次 1920 运行的对照因 MediaStore 查询超时未完成，最终运行在原有 30 秒等待窗口内重试实际卷查询后完成。[首次运行](https://github.com/ertutio/TabulaV3/actions/runs/46337740177) · [最终逐图与计时产物](https://github.com/ertutio/TabulaV3/actions/runs/46339168891/artifacts/15342141804)

## 1200 参数候选

候选 `906570464a4b588ae311b88544d53d5df8ed88d4` 沿用二倍采样，把参数从 1600 调成 1200。和对照 `856fc4eadcdbea7aa61698ea9824b547a62a5c89` 相比，46 张大图实际从 `1440×2560` 降至 `720×1280`，其余 50 张仍是 `720×1280`。

| 小字样图 | 对照 | 候选 |
| --- | --- | --- |
| `native-tiny-coupon-01.png`（26 px） | 读到 2026-11-13 18:30 截止，已过期，建议清理 | 「截止」误读，丢失截止判定，到期未知，低优先级 |
| `native-tiny-event-01.png`（20 px） | 读到 2026-11-18 17:00 截止，已过期，建议清理 | 丢失截止判定，到期未知，待定 |

该轮只有 AB 作业的候选侧和 BA 作业的对照侧可用，来自不同模拟器。同机配对门槛失败，现存耗时不用于估计收益。两侧的七张小样原始记录仍可核对质量停止条件。[小样原始数据](1200-mini.jsonl) · [失败运行](https://github.com/ertutio/TabulaV3/actions/runs/46300380971) · [候选日志](https://github.com/ertutio/TabulaV3/actions/runs/46300380971/artifacts/15325684153) · [对照日志](https://github.com/ertutio/TabulaV3/actions/runs/46300380971/artifacts/15325104082)

## 归档范围

- `1920-mini.jsonl` 保存独立金标准作业的七个图像对。
- `1920-paired-images.jsonl` 保存 AB、BA 两组各 96 张扩展集及七张金标准的逐图配对，共 206 条。每条保留两侧 OCR 原文、尺寸、日期、分类、推荐档、保护信号和质量差异。
- `1920-timings.json` 保存构建与夹具来源、测量值、门槛判断及设备采集记录。设备采集通过、金标准通过和扩展质量失败分别记录。
- `1200-mini.jsonl` 保存两个不同模拟器上各七条金标准原始记录，含实际运行顺序与侧别。
