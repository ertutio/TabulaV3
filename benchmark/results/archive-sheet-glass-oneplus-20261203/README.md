# #141 归档弹层与本地 OCR 真机记录

- 设备 OnePlus PLR110，Android API 37。试用包 `com.tabula.v3.recyclebin.test`，APK SHA-256 `128d11f1ab0aba21d75d1f1f326c8de8c8cc3168d819ba3a5cb28f1a4c1bd49a`。
- 测试提交 `025a58d9e735fee4b842dfb42656795ec8b4ba94`，主线 `612eab56f418f4e09b23c6cc51d78b4702551216`。两提交的本地 OCR 路径一致。 [构建产物](https://github.com/ertutio/TabulaV3/actions/runs/46940935742/artifacts/15638343145)
- 占机 20 分 32.6 秒，采集结束后继续清理和回读，超过 20 分钟上限 32.6 秒。96 张合成照片清理并回读，临时试用包及本轮设置已移除，原熄屏时间 300000 ms 恢复。 [清理摘要](cleanup-summary.json)
- 分享中转按维护者要求跳过。

## 归档弹层

从设置页操作实验室开关，回读持久设置。真实 Deck 下滑打开弹层。25 个合成相册、起始视图及向上滑动输入相同，从 (636,2449) 滑到 (636,769)，用时 400 ms。截图复核表明两档均为深色，弹层主体 RGB (28,28,30) 对应深色配置。浅色真机配对未测得。

| 档位 | 有效帧 | 从首个可见相册到滚动后首项 | 截图 | 源数据 |
| --- | ---: | --- | --- | --- |
| 关闭 | 211 | 01 → 08 | [之前](off-before.png) · [之后](off-after.png) | [framestats](raw-framestats.zip) · [窗口分项](off-frames-summary.json) |
| 开启 | 229 | 01 → 07 | [之前](on-before.png) · [之后](on-after.png) | [framestats](raw-framestats.zip) · [窗口分项](on-frames-summary.json) |

每档打开弹层后、滑动前重置 gfxinfo。两次从发起滑动到 framestats 返回分别为 2.016 秒和 2.032 秒。按窗口过滤，Flags=0、IntendedVsync 不早于该窗口重置时间、FrameCompleted 晚于 IntendedVsync 且排除未完成哨兵值。两个同名窗口按顺序分别为关闭 98/113、开启 117/112。仓库现有汇总未过滤重置时间，关闭包含额外一条早于重置的记录。这是应用窗口帧计数，用于确认两档都实际运行，不据此给出流畅度结论。截图上部系统通知已遮挡。

开启时深色弹层标题、相册名和图标均可辨认。选择合成相册 01 后出现归档成功提示，点击撤销后返回真实 Deck，清理前目标相册目录无测试媒体残留。 [深色界面](dark-on.png) · [撤销后](dark-after-undo.png) · [撤销记录](archive-undo.json)

## 本地 OCR

独立试用包无文字辅助 Key，保持关闭。通过「暂存清理 → 按整理目的凑一批」测量 96 张哈希核对过的固定截图。耗时以电脑发出点击到观察到界面状态计，含无障碍轮询开销。

- 冷扫开始前本轮缓存为 0。0.294 秒观察到「正在准备」，3.044 秒首项可勾选，3.280 秒回读该项已勾选。追加结果期间「已选 1 张」持续到完成。最后一屏未再次按照片身份回读该行，保留的证据是初次同项勾选和之后的计数。11.184 秒点击一次「继续扫完」，51.238 秒全扫完成。最终界面报告本地识别 96 张。 [完成截图](cold-complete.png) · [识别日志](cold-intent-benchmark.log)
- 同进程返回、重开同一来源，0.276 秒观察到可操作结果。页面、缓存条目和日志分别确认复用 96 次、额外 OCR 0 次。两次日志 PID 一致。 [完成截图](warm-complete.png) · [识别日志](warm-intent-benchmark.log) · [界面计时](ocr-arm-timings.jsonl)
