# #126 普通照片查看器高清解码测量归档

**已归档：云端测量在双击前中断，高清解码优化暂缓**

两轮均使用 API 36 Google APIs x86_64 镜像 revision 7、Pixel 6、SwiftShader、系统默认动画倍率和 4096×2304 横图，经真实 Deck 入口执行。两轮均确认照片 `external_primary|17` 进入 Deck 当前批次，首卡可见标记未出现。模拟器在主动清理前以 `SIGSEGV` 退出。ADB instrumentation 均返回 255。

| 被测 SHA | 实际 Emulator | 镜像 revision | 最后成功阶段（UTC） | 宿主退出 | Actions 原始证据 |
| --- | --- | --- | --- | --- | --- |
| `0db269d9949701bfe9fee54e2ead06a032e46d31` | 37.3.10.0 / 16970787 | 7（SDK 日志 `x86_64-36_r07.zip`） | 2026-12-01 17:23:14.959，`currentBatch=1` | `SIGSEGV (-11)` | [运行](https://github.com/ertutio/TabulaV3/actions/runs/46701690965/job/142836665536) · [产物](https://github.com/ertutio/TabulaV3/actions/runs/46701690965/artifacts/15515024037) |
| `4c7c5e1052bcda4e42ab02109f853cfe2e33a489` | 37.2.13.0 / 16740729 | 7（启动步骤打印） | 2026-12-01 17:40:08.341，`currentBatch=1` | `SIGSEGV (-11)` | [运行](https://github.com/ertutio/TabulaV3/actions/runs/46704910930/job/142848254739) · [产物](https://github.com/ertutio/TabulaV3/actions/runs/46704910930/artifacts/15519845033) |

## 随仓库保留的原始文件

| Emulator build | 宿主生命周期 | 设备端 Deck 阶段 | ADB instrumentation 状态 |
| --- | --- | --- | --- |
| 16970787 | [emulator-lifecycle](viewer-hd-126-16970787-emulator-lifecycle.txt) | [pilot-logcat](viewer-hd-126-16970787-pilot-logcat.txt) | [pilot-exit](viewer-hd-126-16970787-pilot-exit.txt) |
| 16740729 | [emulator-lifecycle](viewer-hd-126-16740729-emulator-lifecycle.txt) | [pilot-logcat](viewer-hd-126-16740729-pilot-logcat.txt) | [pilot-exit](viewer-hd-126-16740729-pilot-exit.txt) |

这些文件来自各轮产物中的同名文件，文件名前缀仅用于区分 build。宿主日志记录 ISO 8601 UTC 时间。设备日志保留 logcat 的原始时间和测试 uptime。

两轮均没有完整双击窗口，实际解码完成次数、未绘制的解码结果数和 HD 绘制次数均未测得。两次崩溃不足以判定新版模拟器回归，横竖图完整测量未启动。未来出现可复现的真机缩放卡顿，或有能稳定走完双击的测量环境时，从本归档续做。
