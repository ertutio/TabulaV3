<p align="center">
  <img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.webp" width="96" alt="Tabula 图标">
</p>

# Tabula V3 · ertutio 维护分支

Tabula 是一款 **Android 12（API 31）及以上**的相册整理工具。可以用卡片滑动处理照片、比较连拍，也可以从指定来源挑出一批截图，按整理目的逐张确认。整理和 OCR 默认在设备上运行。开启可选的文字复核后，符合条件的脱敏 OCR 文字会发送给你选择的服务。

本仓库由 [ertutio](https://github.com/ertutio) 维护，源自 **Doryoku1223** 的 [Tabula V3](https://github.com/Doryoku1223/TabulaV3)。感谢原作者持续维护原项目，并在[上游 README 的「推荐分支」](https://github.com/Doryoku1223/TabulaV3#推荐分支)推荐本分支。

## 下载和反馈

- **正式版**适合日常使用，从[最新正式发布](https://github.com/ertutio/TabulaV3/releases/latest)下载安装 APK。
- **预发布版**用于试用新功能和反馈问题，在[全部发布](https://github.com/ertutio/TabulaV3/releases)中查找标记为 **Pre-release** 的版本。签名、升级要求和已知限制见对应发布说明。
- **报告问题或提出建议**请到[本分支 Issues](https://github.com/ertutio/TabulaV3/issues)。报告问题时，请附应用版本、手机型号、Android 版本、复现步骤和预期结果。截图和日志请先移除个人信息、OCR 原文和 API Key。

## 可以做什么

- **卡片整理和归档**：浏览照片，按相册或月份整理，将照片归入系统相册。可从相近照片中比较连拍，再决定保留哪些。
- **暂存清理和回收站**：限定整理来源，确认后把选中的照片移入回收站。回收站支持恢复，永久删除需另行操作。
- **按整理目的凑一批**：从「设置 → 暂存清理」进入。本地 OCR 和规则会给出候选及理由。你可以在扫描期间开始检查候选，重开同一来源时可恢复仍有效的进度和选择。可选的「快速凑一批」首次启用需下载约 47 MB 的模型与运行组件，下载后在设备上初筛，暂缓的图片可以补扫。
- **系统分享与分享待清**：可以从 Tabula 分享照片，也可以从系统分享面板选 Tabula 中转，转发后回到「分享待清」核对标记。

## 本地处理与联网

| 场景 | 数据如何处理 |
| --- | --- |
| 日常整理、本地 OCR、快速初筛 | 整理、识别与初筛在设备上完成。启用快速初筛时会联网下载组件。 |
| 可选文字复核 | 默认关闭。配置 DeepSeek 或 OpenCode Go 后，可以授权本批复核，也可对选定服务开启长期授权并随时关闭。仅仍待判断、通过本地保护及脱敏检查的条目会向该服务发送符合条件的 OCR 文字。常规复核发送摘要，复核请求不包含原图。 |
| 预发布的详细复核 | 须为当前批次单独授权。服务会收到单张图片中符合外发条件的完整脱敏 OCR 文字。识别到敏感字段或命中本地保护规则的照片留在设备上。重试只发送已登记未完成项的脱敏摘要。 |
| 主动分享与版本检查 | 主动分享时，你选择的接收应用可读取选中的图片。本应用从 GitHub 查询版本，和文字复核授权各自独立。 |

## 开发

项目使用 Kotlin、Jetpack Compose 和仓库自带的 Gradle Wrapper。配置 Android SDK 后，可运行 Debug 构建和单元测试。Windows 使用同名的 Gradle 批处理脚本。

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

[开发路线图](docs/development-roadmap.md) · [OCR 与文字复核设计](docs/intent-batch-review-plan.md)

## 原项目与许可

本仓库保留了 Doryoku1223 的原项目署名及[自定义许可证](LICENSE)。许可证限个人学习和研究等用途，并限制商业使用。原版下载、赞助方式及原作者联系方式见[上游项目](https://github.com/Doryoku1223/TabulaV3)。

现有许可证第 6 条写有「100% 本地处理」。本分支目前提供上述默认关闭、经授权的外部文字复核，关于这项差异的许可说明仍待与原作者确认。
