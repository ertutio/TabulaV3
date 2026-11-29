# PR #114 · 同机画面对照

Windows Android Emulator，Google APIs x86_64，Android 15 / API 35，`sdk_gphone64_x86_64`，900×2000，360 dpi，字号 1.0，宿主 GPU。每个查看器对照使用相同的合成照片、入口、显示位置和主题。

| 版本 | 源码提交 | 实际安装的调试 APK SHA-256 |
| --- | --- | --- |
| 4.0.1-preview 基线，调试版号 `4.0.1-preview-recyclebin-test` | `9904af78905a10e857cf286e3d3cca9aadccc081` | `67F8BE6EA91D4DA26985A4C764DE731A92E750028703495D0E62653744FE9ECA` |
| #114 复审版，调试版号 `3.4-recyclebin-test` | `c7cb2a8c03379fa0f6dbd71e3b0811d0685be4e3` | `BE55A2EE18BBF3ACA678CC893FFAA4555777D2CAC3756AE630298CC69FD7542E` |

| 画面与位置 | 4.0.1-preview | #114 |
| --- | --- | --- |
| 设置页 · 浅色 · 滚动后 | [截图](baseline/settings-light-scrolled.png) | [截图](review/settings-light-scrolled.png) |
| 设置页 · 深色 · 滚动后 | [截图](baseline/settings-dark-scrolled.png) | [截图](review/settings-dark-scrolled.png) |
| 普通查看器 · 浅色 · 棋盘格 | [截图](baseline/light-textured-sampled.png) | [截图](review/light-textured-sampled.png) |
| 普通查看器 · 深色 · 棋盘格 | [截图](baseline/dark-textured-sampled.png) | [截图](review/dark-textured-sampled.png) |
| 普通查看器 · 浅色 · 蓝色条纹 | [截图](baseline/light-dark-letterbox.png) | [截图](review/light-dark-letterbox.png) |
| 普通查看器 · 深色 · 蓝色条纹 | [截图](baseline/dark-dark-letterbox.png) | [截图](review/dark-dark-letterbox.png) |

- **深色设置文字。** 修复版的标题、设置项和右侧次要值可读。滚动后标题栏透出模糊底色。
- **横线。** 基线深色设置分组外缘的亮水平边在修复版变为连续圆角描边。行间细线是分隔线。普通查看器的深蓝图自带水平条纹，进入按钮后呈模糊过渡。
- **浅色图标白框。** 对照位置未见独立包住关闭或分享图标的白框。棋盘格白块在两枚按钮内产生随照片位置变化的高光。浅色设置分组仍可见整组的浅色内容底层。

精确复审 APK 的实点分享打开系统选择器，返回后恢复到同一照片，实点关闭退出查看器。两种主题各有 2 项通过。[浅色日志](review/viewer-light.txt) · [深色日志](review/viewer-dark.txt) · [分享选择器截图](review/light-system-chooser.png)
