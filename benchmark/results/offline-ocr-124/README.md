# 离线中文 OCR 引擎实验 #124

生产继续使用 Tesseract4Android 4.8.0 和 tessdata_fast 中文模型。PP-OCRv5 Mobile 在本次适配方式下让四张应保留的长文进入可手动勾选的待定档，触发质量门，实验在页面速度配对前结束。[实验 PR](https://github.com/ertutio/TabulaV3/pull/124)

## 逐图结果

在 API 36 x86_64 云模拟器上，两种引擎读取同一张解码后的合成截图，使用相同判定规则和时间。7 张小样的档位和关键日期均符合预期。96 张扩展集中，两侧各有 88 张返回文字，8 张返回空结果。20 张强制保护样本均获保护，44 张的推荐档位发生变化。[7 张原始记录](seven.jsonl) · [96 张原始记录](expanded96.jsonl)

| 引擎 | 建议清理 | 低优先级 | 待定 | 保留 |
|---|---:|---:|---:|---:|
| Tesseract | 44 | 6 | 16 | 30 |
| PP-OCRv5 Mobile | 10 | 0 | 54 | 32 |

| 阻断样本 | 原档位 → 候选档位 | 候选页置信度（约） |
|---|---|---:|
| news-article-01.png | 保留 → 待定 | 0.252 |
| news-article-02.png | 保留 → 待定 | 0.252 |
| news-article-01-hires-dup.png | 保留 → 待定 | 0 |
| news-article-02-hires-dup.png | 保留 → 待定 | 0 |

适配器取最低行置信度作为整页分数，空白行计零。四张长文的分数均低于分类门槛 0.45，进入默认未勾选的待定档。结论适用于本次模型、分数转换和分类规则组合。质量实测提交为 `f47760b03a48862dc021c6bdbb00208cf4efbf4c`，最终复审提交为 `72b6e6637d65fc7a19a1b66814259988d26daee4`。[质量运行](https://github.com/ertutio/TabulaV3/actions/runs/46680565382) · [模型及运行时来源](https://github.com/ertutio/TabulaV3/blob/f47760b03a48862dc021c6bdbb00208cf4efbf4c/docs/ppocr-experiment-sources.md)

## 耗时和包体

Tesseract 的一次 96 张冷扫中，首张可勾选用时 22.629 秒，全量完成用时 71.511 秒。四段共用一个识别器，首段解压一次、初始化一次，后三段的初始化次数均为零。候选引擎的页面 A/B 耗时和峰值内存未测得。基线实测提交为 `44dc4000cd351cb2510c57def881f877c21a5ed0`。[冷扫原始记录](tesseract-cold-scan.json) · [基线运行](https://github.com/ertutio/TabulaV3/actions/runs/46670756240)

同一质量作业中，通用 Debug APK 从 112,994,913 字节增至 348,385,954 字节。常规 Release 在实验参数开启和关闭时，177 个 ZIP 条目的内容哈希逐项一致。候选在断网首装后完成识别，三项停止、切换来源和退后台的迟到结果回归通过。[质量作业产物](https://github.com/ertutio/TabulaV3/actions/runs/46680565382/artifacts/15507073927)
