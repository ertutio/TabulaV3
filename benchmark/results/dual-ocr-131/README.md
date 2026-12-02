# 24 张首扫的 Tesseract 双实例实验

在 API 36、2 核 x86_64 云模拟器上，两组正反序配对均完成 24 次识别，缓存命中为零。两个工作实例各处理 12 张，逐图判定与顺序一致，8 张强制保护样本均通过。

| 运行顺序 | 首扫全量 A → B | 进程峰值 RSS A → B | 增幅 |
| --- | --- | --- | --- |
| A→B | 25.178 → 9.874 s | 364048 → 541428 KiB | 48.7% |
| B→A | 14.751 → 9.350 s | 446816 → 564552 KiB | 26.3% |

两组峰值内存增幅均超过预设的 15% 上限，实验止于 24 张。生产继续使用单实例。96 张全量和 ARM64 设备均未测量。

本目录保留最终 run 的原始门槛判定 JSON，含四轮时长、内存、识别重叠和质量比较。实验 HEAD 为 `72838c87627a0f6fbc41118712dfd57320957869`。[实验 PR](https://github.com/ertutio/TabulaV3/pull/131) · [CI](https://github.com/ertutio/TabulaV3/actions/runs/46720277442) · [原始产物](https://github.com/ertutio/TabulaV3/actions/runs/46720277442/artifacts/15524674752)
