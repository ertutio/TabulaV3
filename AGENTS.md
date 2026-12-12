# 云端构建与 Maven 429

新增或修改 GitHub Actions 中的 Gradle 构建步骤时，从仓库根目录调用已有的包装脚本，保留原步骤的任务、参数和环境变量。例如运行 Debug 单测：

```bash
bash tools/run-ci-gradle.sh --no-daemon --stacktrace :app:testDebugUnitTest
```

- **Gradle 依赖解析。** 包装脚本识别 Maven Central 和 Gradle Plugin Portal 的特定 HTTP 429 解析错误，依次等待 20 秒、60 秒，最多重试两次。编译失败、测试断言和设备断连应按原始错误排查。修改重试逻辑后运行 `bash tools/tests/test_run_ci_gradle.sh`。
- **Robolectric 测试期下载。** 完整 Android 单测在 Gradle 前使用 `./.github/actions/robolectric`，包括 OCR 批次工作流原来的三版本预取。脚本按 `tools/robolectric-android-all.sha256` 校验 Android 14、9 和 4.4 的 JAR。全部通过才把平铺目录写入 `ROBO_ANDROID_ALL_DIR` 并供测试 JVM 离线使用。缺件或校验失败只告警并允许测试自行解析。不要把可选预取变成构建门槛。升级 Robolectric 或更换 SDK 时同步核验版本与校验和，再用 `bash tools/tests/test_prefetch_best_effort.sh` 复验。
- **重复限流。** 在执行报告中附上 Actions run 链接、失败的 job 和 step、首次 429 的主机及依赖、实际 Gradle 命令，以及日志中出现的重试次数。多条分支同时遇到 Gradle 冷缓存时，先查看默认分支的缓存预热记录，确有需要时在 `master` 手动触发一次，再重跑受影响的作业。

[Gradle 包装脚本](tools/run-ci-gradle.sh) · [Robolectric 预取脚本](tools/prefetch-robolectric-jar.sh) · [OCR 批次工作流](.github/workflows/verify-intent-batch.yml) · [Gradle 缓存预热工作流](.github/workflows/warm-gradle-cache.yml)

## 完整依赖缓存与离线检查

- GitHub Actions 中构建 Android 项目的作业在检出当前源码后使用 `./.github/actions/android-build`。只读取 `tabula-android-v1-` 下的 Gradle 模块和发行包。完整键未命中时，先尝试同一 wrapper 的上一份快照，没有可用快照再回退到 setup-java 的旧缓存。
- 只有 `warm-gradle-cache.yml` 在 Debug、设备测试、Release 和两种单测运行时的离线构建通过后保存完整键。PR 不发布这个键。变更依赖时可以在目标分支先执行一次手动预热，再在同一分支勾选 `offline_only` 单独复验。复验要求新 runner 精确命中，不能用部分缓存代替。分支预热结果对其他普通分支不可见。
- Gradle 离线检查不覆盖 SDK 镜像、单独缓存的 Robolectric 运行时、外部 OCR 模型或所有历史版本。不要移除这些独立资源的检查。检查 CI 改动可运行 `bash tools/tests/test_run_ci_gradle.sh`、`bash tools/tests/test_prefetch_best_effort.sh` 与 `bash tools/tests/test_prefetch_then_gradle.sh`。最后一项会临时注入一个必失败用例，单独运行，避免与其他 Gradle 测试重叠。

三条历史验证工作流的体积检查统一调用 `tools/check-universal-release.py`。4.1.0 起只对比四种 ABI、原压缩方式、已压缩代码的未签名通用包。以 4.1.0 的 60,068,774 字节为基线，留出 1 MiB 增量用于日常迭代，超过时检查具体增长项。分架构包和已签名包单独核对。
