# 参与 Tabula 开发

[报告问题或提建议](https://github.com/ertutio/TabulaV3/issues/new/choose)前，可以先搜索已有讨论。涉及安全和隐私的问题请[私下报告](SECURITY.md)。

## 在本地验证

准备 JDK 17 和 Android SDK 36，在仓库根目录运行以下命令。

```sh
bash ./gradlew :app:assembleDebug :app:testDebugUnitTest
```

Windows 可用 `gradlew.bat :app:assembleDebug :app:testDebugUnitTest`。调试包有独立的应用数据，但仍能操作授权范围内的真实照片。测试归档、恢复和删除时请使用模拟器或专门准备的测试图片。

## 提交改动

从本仓库的 `master` 创建分支，提交 PR 时确认目标是 **ertutio/TabulaV3 的 master**。每次聚焦一个能独立验证的问题，说明用户能看到的变化和验证结果。修复缺陷时，尽量附上能复现原问题的测试。

每个面向 `master` 的 PR 都会运行 `Tabula PR checks`，构建调试包并执行单元测试。涉及图库权限、手势、进程恢复或覆盖升级时，请另附相应的设备验证结果，没测的项目也请标明。可参考[清理流程及回归测试](docs/cleanup-session.md)和[构建约定](AGENTS.md)。

截图和日志请先脱敏。不要提交签名文件、服务密钥或个人相册内容。
