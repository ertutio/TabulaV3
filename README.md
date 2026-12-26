<p align="center">
  <picture>
    <source media="(max-width: 560px)" srcset="docs/readme/cover-compact.webp">
    <img src="docs/readme/cover.webp" width="100%" alt="Tabula · 把相册变成一叠卡片。黑猫标志、Android 首页卡片与深色清理网格">
  </picture>
</p>

<p align="center">
  <strong><a href="https://github.com/ertutio/TabulaV3/releases/latest">下载 APK</a></strong>
  · <a href="docs/release-4.5.0.md">4.5 使用指南</a>
  · <a href="https://github.com/ertutio/TabulaV3/releases">更新记录</a>
  · <a href="https://github.com/ertutio/TabulaV3/issues">反馈</a>
</p>

**Tabula** 是一款单手就能用的 Android 相册整理工具。哪怕相册里有上万张照片，等车时也能随手理几张。

支持 **Android 12 及以上**，无广告。照片整理和文字识别都在本机完成，联网文字复核默认关闭。

## 翻翻旧照片

在首页，**左滑**看下一张，**右滑**翻回来。遇到喜欢的照片，**下滑**收进图集。看到用完的截图，**上滑**放进回收站。

- **随机漫步**会尽量避开刚看过的照片。选「均衡来源」，小相册里的照片也更容易被抽到。
- **相似推荐**把连拍放在一起。用「连拍选片」放大对比，挑出合影里大家都没眨眼的那张。
- **按月份或图集整理**，专心挑完上次旅行的照片。下滑归档时可以搜索图集，最近用过的目标会排在前面；同名图集可查看位置区分。

整理中途离开后，可以继续按图集或月份整理的进度。一组结束后可查看结果、继续下一组或打开整理历史。

Android 15 及以上可在「设置 → 外观 → 界面风格」选择经典或液态玻璃；浅色、深色和跟随系统仍可单独设置。Android 12–14 使用经典风格。

## 清掉用完的截图

长按应用图标打开「暂存清理」。选好截图或下载目录，按天勾选，或点「划卡」逐张看。切换视图会保留勾选。

![暂存清理的三个步骤。按天选图，划卡加入待清单，最后核对并确认移入回收站。](docs/readme/cleanup.webp)

**取件码和过期优惠券**散在不同日期？切到「按内容」试试「凑一批」。它会挑出可能用完的截图，逐张说明理由。你可以边识别边选，下次打开同一来源继续整理。

**临时存图发给朋友**时，先在系统分享面板选 Tabula，再选接收应用。发完就能在「分享待清」里找到记录。如果系统只提供了临时链接，可以手动指定原图或撤销标记。

> 在「暂存清理」和「分享待清」里，上滑只加入待清单，核对后才移入回收站。回收站里的照片可以恢复。**永久删除无法撤销**，也不会经过系统相册的「最近删除」。

## 常见问题

<details>
<summary><strong>下载哪个 APK？能直接升级吗？</strong></summary>

在[最新正式版](https://github.com/ertutio/TabulaV3/releases/latest)的附件里选一个 APK。支持 ARM64 的手机可下载文件名带 `arm64-v8a` 的小包。不确定就选不带这个标记的通用包，两者功能相同。

- **本分支同签名的正式版**可以直接覆盖升级，保留已有的识别缓存和整理进度；不要先卸载。
- **「清图预览」和独立试用包**可以和正式版共存。它们访问同一个手机图库，设置、勾选、回收站记录和识别进度各自保存，不会自动迁移到正式包。
- **原作者的版本**与本分支签名不同，无法直接覆盖。卸载前请先恢复想保留的照片，卸载会清除应用内的记录。

</details>

<details>
<summary><strong>长按图标找不到快捷入口？</strong></summary>

快捷方式取决于手机桌面。从 Tabula 的「设置」里也能找到「暂存清理」和「分享待清」。系统分享面板是否显示 Tabula，由系统和发起分享的应用决定。

</details>

<details>
<summary><strong>哪些数据会留在手机上？什么时候会联网？</strong></summary>

Tabula 只能浏览你授权访问的照片。图集、回收站记录、识别出的文字、判断结果和整理进度保存在本机。清除应用数据也会清除这些记录。

- 首次开启**快速凑一批**时，确认后会下载约 47 MB 的模型和运行组件。初筛在手机上完成，暂缓的图片可以补扫。
- **主动分享**会让你选中的接收应用读取图片。**检查更新**会访问 GitHub，确认后才下载安装包。

**文字复核默认关闭。** 选择 DeepSeek 或 OpenCode Go 并授权后，只有本机仍待判断且通过保护和脱敏检查的文字才会发给该服务。复核请求不含原图、缩略图或文件路径。

- 常规复核发送脱敏摘要，可按批授权。开启长期授权后，所选服务可自动复核后续批次。
- 详细复核会发送符合条件的完整脱敏文字，每批都需单独同意。手动重试只发送已登记但未完成的脱敏摘要。
- API Key 保存在本机，用于向所选服务验证身份。服务可能收费。可在「整理选项 → 服务设置」关闭长期授权，已经发出的请求无法撤回。

自动脱敏可能遗漏私人信息。处理敏感照片时，请在「整理选项 → 文字复核」中选择「仅本地」。

</details>

## 反馈与开发

[报告问题或提建议](https://github.com/ertutio/TabulaV3/issues/new/choose) · [隐私说明](PRIVACY.md) · [贡献指南](CONTRIBUTING.md)

Issues 对所有人公开。请用测试图片复现，隐去私人照片、文件路径、OCR 原文和密钥。涉及越权访问、隐私泄露或其他安全问题，请[私下报告](SECURITY.md)。

<details>
<summary><strong>从源码构建</strong></summary>

项目使用 Kotlin 和 Jetpack Compose。准备 JDK 17 与 Android SDK 36，在仓库根目录运行以下命令。

```sh
bash ./gradlew :app:assembleDebug :app:testDebugUnitTest
```

Windows 使用 `gradlew.bat :app:assembleDebug :app:testDebugUnitTest`。调试包与正式版数据独立。

[开发路线图](docs/development-roadmap.md) · [清理流程与回归测试](docs/cleanup-session.md) · [OCR 与文字复核](docs/intent-batch-review-plan.md)

</details>

## 致谢与许可

本分支由 [ertutio](https://github.com/ertutio) 独立维护，基于 [Doryoku1223](https://github.com/Doryoku1223) 的 [Tabula V3](https://github.com/Doryoku1223/TabulaV3)。感谢原作者的设计与代码，以及对这个分支的[推荐](https://github.com/Doryoku1223/TabulaV3/blob/68c5da1f86e226d35b52998f9621520a64ab8c40/README.md#推荐分支)。

沿用原项目的[自定义许可](LICENSE)，允许个人学习与研究，禁止商业使用。许可第 6 条要求本地处理。本分支提供可选的联网文字复核，授权方式和发送范围见「常见问题」。

[界面截图与摄影署名](docs/readme/credits.md)
