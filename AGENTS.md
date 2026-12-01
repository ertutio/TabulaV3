# 云端构建与 Maven 429

新增或修改 GitHub Actions 中的 Gradle 构建步骤时，从仓库根目录调用已有的包装脚本，保留原步骤的任务、参数和环境变量。例如运行 Debug 单测：

```bash
bash tools/run-ci-gradle.sh --no-daemon --stacktrace :app:testDebugUnitTest
```

- **Gradle 依赖解析。** 包装脚本识别 Maven Central 和 Gradle Plugin Portal 的特定 HTTP 429 解析错误，依次等待 20 秒、60 秒，最多重试两次。编译失败、测试断言和设备断连应按原始错误排查。修改重试逻辑后运行 `bash tools/tests/test_run_ci_gradle.sh`。
- **Robolectric 测试期下载。** 使用 Android 14 对应 `android-all-instrumented` JAR 的流程可在单测前运行 `bash tools/prefetch-robolectric-jar.sh`。预取耗尽时脚本给出 warning，继续执行 Gradle 并以实际测试结果为准；避免用 `test -s` 将可选预取变成构建门槛。OCR 批次工作流有独立的三版本 JAR 预取和 `ROBO_ANDROID_ALL_DIR`，修改构建命令时保留这两项。
- **重复限流。** 在执行报告中附上 Actions run 链接、失败的 job 和 step、首次 429 的主机及依赖、实际 Gradle 命令，以及日志中出现的重试次数。多条分支同时遇到 Gradle 冷缓存时，先查看默认分支的缓存预热记录，确有需要时在 `master` 手动触发一次，再重跑受影响的作业。

[Gradle 包装脚本](tools/run-ci-gradle.sh) · [Robolectric 预取脚本](tools/prefetch-robolectric-jar.sh) · [OCR 批次工作流](.github/workflows/verify-intent-batch.yml) · [Gradle 缓存预热工作流](.github/workflows/warm-gradle-cache.yml)
