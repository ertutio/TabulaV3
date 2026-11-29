# PR #114 · API 35 查看器验收

源码 `b8557e19adbd4c3cea54a57a071bf7dca2d0b1f1`，调试版号 `3.4-recyclebin-test`。Windows 模拟器，Android 15 / API 35，Google APIs x86_64，900×2000，360 dpi，字号 1.0，宿主 GPU。[设备读数](device.txt) · [源码与两份 APK 的摘要](sha256.txt)

## 普通查看器

A 是浅金色竖纹，媒体 ID `external_primary|1000000036`。退出查看器后实际左滑，屏幕中心连续显示深蓝色水平纹的 B，再次打开查看器。B 的前景照片名、查看器身份和采样身份对应 `external_primary|1000000037`。两张截图上，关闭和分享按钮内的颜色与各自照片及留黑位置一致。

[A 截图](deck/ab-a-bright.png) · [左滑后前景 B](deck/deck-after-swipe.png) · [B 截图](deck/ab-b-dark.png) · [原始读数](deck/ab-audit.txt) · [手势日志](deck-gesture.txt)

普通查看器的另一用例通过放大、拖动回退以及恢复采样。[放大](deck/zoomed-solid.png) · [平移](deck/panned-solid.png) · [恢复](deck/restored-glass.png) · [两项测试日志](deck-instrumentation.txt)

## 回收站

完整六步通过。静止采样、翻页中回退、翻页后恢复采样、放大后回退、拖动后仍回退、复原后重新采样。验证就绪时，同时读取页码、采样 ID 和可见前景夹具，再保存截图。

| 阶段 | 页码 | 采样 ID | 截图 |
| --- | --- | --- | --- |
| 初始 | 1 / 3 | `external_primary|1000000038` | [初始](recycle/initial.png) |
| 翻页后 | 2 / 3 | `external_primary|1000000039` | [翻页后](recycle/after-swipe.png) |
| 复原 | 2 / 3 | `external_primary|1000000039` | [复原](recycle/restored.png) |

[前景文件名、采样和绘制读数](recycle/audit.txt) · [六步测试日志](recycle-instrumentation.txt)
