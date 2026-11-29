# PR #114 普通照片查看器亮图复验

本轮只调整普通查看器的两个采样按钮。白色图标外沿新增窄深色描边。对比截图均来自同一台本机 Android 15 / API 35 模拟器，900 × 2000、360 dpi、字号 1.0。两版分别安装后使用同一份设备测试 APK。各版的 A、B 合成照片逐字节一致。

- 基线 `b8557e19adbd4c3cea54a57a071bf7dca2d0b1f1`
- 候选 `483a9006feb75677d3e8f9444d7edd9ec114e630`
- 候选调试 APK SHA-256 `E62DE2FAB4AB78F2117E27A023D66FCB8533D316521CA9E4E7A6DE6E55A43CF8`。[两版及设备测试 APK 摘要](sha256.txt)
- [实际系统指纹、分辨率与字号](device.txt)

## 原图与截图

| 合成原图 | 基线全屏 | 候选全屏 | 关闭局部 | 分享局部 |
| --- | --- | --- | --- | --- |
| [A 浅金竖纹](after/a-bright-fixture.png) | [基线 A](before/a-bright.png) | [候选 A](after/a-bright.png) | [前](before/a-bright-close.png) / [后](after/a-bright-close.png) | [前](before/a-bright-share.png) / [后](after/a-bright-share.png) |
| [B 深蓝横纹](after/b-dark-fixture.png) | [基线 B](before/b-dark.png) | [候选 B](after/b-dark.png) | [前](before/b-dark-close.png) / [后](after/b-dark-close.png) | [前](before/b-dark-share.png) / [后](after/b-dark-share.png) |

## 亮图像素对比

在基线原尺寸截图里，沿高亮原底色上的图标外轮廓选取白色实心像素和向外 2 px 的相邻像素。两版取同一坐标，按 sRGB 相对亮度计算对比度。分享图标的三个内孔不计入外轮廓统计。两版按钮位置一致，关闭框为 `(630,81)–(738,189)`，分享框为 `(765,81)–(873,189)`，均为 108 × 108 px，即 48 dp。

| 按钮 | 外轮廓采样数 | 基线白色对原相邻底色 | 候选白色对紧贴描边 | 候选描边对同位置原底色 |
| --- | ---: | ---: | ---: | ---: |
| 关闭 | 167 | 1.27–1.70:1 | 16.26–18.06:1 | 10.08–14.26:1 |
| 分享 | 22 | 1.79–2.42:1 | 13.92–18.06:1 | 6.96–9.70:1 |

两枚图标的外轮廓测点均达到 3:1。[逐点坐标与 RGB](contrast-pixels.csv) · [测量脚本](measure-pr114-contrast.py)

## 设备测试

- 两版各通过一次同一套端到端用例。候选 A 的可见照片与采样身份均为 `external_primary|1000000028`，实际左滑 Deck 后，打开 B 并确认两者均为 `external_primary|1000000029`。A/B 均为 `sampled=true ready=true effect=Ok`，采样原图位图分别为 324×800 和 360×800。[基线审计](before/contrast-audit.txt) · [候选审计](after/contrast-audit.txt)
- 候选 B 放大约 3 倍，拖动约 100 px，两阶段均收到 `VIEWER_TRANSFORMED` 且进入实色回退。恢复 `scale=1.0 pan=(0.0,0.0)` 后重新采样 B。实点分享打开系统选择器，返回后仍采样 B。实点关闭回到显示 B 的 Deck。[放大](after/b-zoomed.png) · [拖动](after/b-panned.png) · [恢复](after/b-restored.png) · [系统分享](after/system-chooser.png) · [返回 B](after/b-after-chooser.png)
- [基线设备测试](before-instrumentation.txt) · [候选设备测试](after-instrumentation.txt) · [候选开关及触控回归，2 项通过](pilot-instrumentation.txt) · [同机验收测试源码](ViewerContrastReviewDeviceTest.kt)
- 本机 1,210 项单元测试全部通过。[候选云端玻璃 CI](https://github.com/ertutio/TabulaV3/actions/runs/46289667606)
- 基线云端玻璃 CI 中 API 31 探针、API 33 查看器和单元检查通过，API 33 探针及 API 35 查看器、探针发生 `adb: device offline`，记为环境中断。[基线云端日志](https://github.com/ertutio/TabulaV3/actions/runs/46285169967)

第一次候选验收起手看到深蓝 B，测试因固定假设 A 首发而退出。设备脚本随后改为按前景身份定位 A，两版在同机用相同测试包各重跑通过。产品 APK 保持同一散列。
