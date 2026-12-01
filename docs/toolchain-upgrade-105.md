# 构建工具链升级候选（关联 #105）

盘点基线：`origin/master` = `759277b9`（2026-12-01）。核对此文档时远端已到 `92f5ec84`
（#117、#127 等），但所有工具链相关文件在 `759277b9..92f5ec84` 区间逐字节无变化，
版本事实不受影响。

> `759277b9` 只是**历史版本盘点锚点**，不是任何一次升级的 BASE。BASE / CAND 由实施分支
> 自己的提交历史推导（6.3.1），不要从这里抄。

本文件只做**盘点与选型**，不改任何版本文件。

目的：让下一位执行者不必重新核对官方表，直接按第 5 节的指令做一次范围明确、可回退的
Gradle / AGP / Kotlin 升级 PR。

**结论先行**

| 项 | 结论 |
| --- | --- |
| 现行组合是否在官方范围内 | **是**。Gradle 8.11.1 / AGP 8.9.1 / Kotlin 2.3.0 / JDK 17 / compileSdk 36 逐项落在官方表内 |
| 那为什么还要动 | 现行组合有三处结构性偏离：① `compileSdk 36` 恰好压在 AGP 官方下限（8.9.1），零余量；② D8/R8 靠 `buildscript` 里一行手写覆盖（8.13.19）盖住 AGP 8.9.1 自带的 8.9.32；③ Kotlin 2.3.0 的 KGP 测试上界是 AGP **8.13.0**，比候选 AGP 低两个补丁位 |
| 唯一候选 | **Gradle 8.11.1 → 8.13、AGP 8.9.1 → 8.13.2、Kotlin 与 Compose 插件 2.3.0 → 2.3.10、删除 R8 覆盖行**。JDK、compileSdk、全部依赖不动 |
| 为什么是它 | 升到 8.13.2 后 AGP 自带 R8 就是 8.13.19，覆盖行整块删除；Kotlin 提到 2.3.10 后 KGP 的 AGP 上界变为 **9.0.0**，候选从"超测试范围"变成"落在两表交集内"；同时换回 `compileSdk 36.1` 的余量 |
| 回退 | 按升级提交**恢复文件**（`git checkout <升级提交>^ -- gradle/wrapper gradlew gradlew.bat`），不要重跑 wrapper 生成 |

---

## 1. 实际生效的版本，以及它是谁决定的

### 1.0 BASE 与 CAND：由实施分支推导，不预置

**BASE 和 CAND 都是实施分支上的属性，不是文档里钉死的常量。** 定义只有两条：

| 角色 | 定义 |
| --- | --- |
| **BASE** | 实施分支上**第一个升级提交的父提交** |
| **CAND** | 实施分支上**最后一个升级提交** |

"升级提交"= 变更路径与工具链清单有交集的提交（清单见 3.4）。两者都解析成**完整 40 位 SHA** 再使用。
推导脚本与逐项校验见 6.3.1，那里同时检查：二者不同、`BASE` 是 `CAND` 的祖先、
`BASE..CAND` 的每个路径都在清单内。

**`759277b9` 不是 BASE，只是历史版本盘点锚点。** 它记录的是本计划写作时（2026-12-01）
`origin/master` 的版本事实，用于 1.1–1.3、2.1、4.1 那些"现行组合"的表。等实施 PR 真的开分支时，
master 早已前进，`759277b9` 既不是那个分支的起点，也不是任何一个升级提交的父提交。
把它当 BASE 会让"升级前 vs 升级后"的配对测量跨越一堆无关提交。

同理，`origin/master` 也不能直接当 BASE：分支落后 master 时它与分支 HEAD 没有祖先关系，
`git diff` 会把 master 上别人的改动一并列进来。真正的 BASE 只能从**分支自己的提交历史**里取。

### 1.1 仓库声明（改这些文件才叫"升版本"）

| 组件 | 生效值 | 声明位置 | 说明 |
| --- | --- | --- | --- |
| Gradle | 8.11.1 | `gradle/wrapper/gradle-wrapper.properties:3` | 只有 wrapper 决定；26 个工作流里没有任何 `gradle-version` 固定 |
| AGP | 8.9.1 | `gradle/libs.versions.toml:3` | `com.android.application` 的 version.ref |
| Kotlin（KGP） | 2.3.0 | `gradle/libs.versions.toml:4` | `org.jetbrains.kotlin.android` |
| Compose 编译插件 | 2.3.0 | `gradle/libs.versions.toml` `[plugins]` | `org.jetbrains.kotlin.plugin.compose` 复用 `kotlin` 的 ref，**与 KGP 同版，不能单独动** |
| D8 / R8（实际生效） | 8.13.19 | `build.gradle.kts:9` | `classpath("com.android.tools:r8:8.13.19")`，覆盖 AGP 自带版本 |
| compileSdk / targetSdk / minSdk | 36 / 36 / 31 | `app/build.gradle.kts:23,44,43` | `benchmark/macrobenchmark/build.gradle.kts:12,14,15` 同值 |
| jvmTarget / Java 源目标 | 17 / 17 | `app/build.gradle.kts:11,88,89` | `benchmark/macrobenchmark/build.gradle.kts:8` 同为 17 |
| 配置缓存 | 开（两行） | `gradle.properties:5,15` | 第 15 行是配置缓存转正（Gradle 8.0）之前的旧名 `org.gradle.unsafe.configuration-cache` |
| 启动脚本 | `gradlew` / `gradlew.bat` | 仓库根 | **`gradlew` 的 git mode 是 `100644`（无执行位）**，Linux 上必须 `bash gradlew` |

`gradlew` 没有执行位这一条是本轮实测的：

```bash
git ls-files -s gradlew gradlew.bat
# 100644 05215d18... 0	gradlew
# 100644 25da30db... 0	gradlew.bat
```

仓库现有调用方式也全是 `bash ./gradlew`（21 处在工作流里，1 处在 `tools/run-ci-gradle.sh:9` 的
`bash ./gradlew --console=plain "$@"`），本计划新增的命令同样只用 `bash gradlew`。

### 1.2 CI 选择（不写进仓库，换 runner 就可能变）

| 项 | CI 取值 | 出处 | 说明 |
| --- | --- | --- | --- |
| JDK | Temurin 17 | 26/26 个工作流 `actions/setup-java` + `java-version: '17'`（共 29 处，多 job 工作流重复） | 仓库里没有 `toolchain` / `JAVA_HOME` 覆盖，本地与 CI 一致靠约定 |
| Android platform | `platforms;android-36` | 25/26 个工作流的 `sdkmanager` 步骤（例外：`sign-preview-apk.yml` 只装 build-tools） | 与 `compileSdk = 36` 对应 |
| Build Tools | `build-tools;35.0.0` | 26/26 个工作流 | 也是 AGP 8.9–8.13 官方表列的 35.0.0 |
| runner | `ubuntu-24.04` | 全部工作流 | — |
| 模拟器镜像 | API 36 / google_apis / x86_64 / pixel_6、pixel_4 | `verify-burst-selection.yml`、`performance-baseline.yml` | `build-volume-confirmation.yml` 另有 API 37 矩阵 |

### 1.3 D8 / R8 与 AGP 的绑定关系（本轮实测，不是引述）

D8 和 R8 在**同一个构件**里：`com.android.tools.build:builder` 内嵌 `com/android/tools/r8/` 包，
`D8.class` 与 `R8.class` 并存。所以覆盖 `com.android.tools:r8` 等于同时换掉 dexer 和 shrinker。

各 AGP 自带版本（从 `builder-<v>.jar` 的 `com/android/tools/r8/Version.class` 常量读出）：

| AGP | 自带 R8 |
| --- | --- |
| 8.9.1（现行） | 8.9.32 |
| 8.9.3 | 8.9.35 |
| 8.10.1 | 8.10.24 |
| 8.11.2 | 8.11.26 |
| 8.12.3 | 8.12.22 |
| 8.13.0 | 8.13.6 |
| 8.13.1 | 8.13.17 |
| **8.13.2** | **8.13.19** |

复现方式见第 8 节。这张表是"升到 8.13.2 就能删覆盖行"这条判断的唯一依据，与官方发布说明
（AGP 8.13 说明写 "Android Gradle plugin 8.13.2 uses R8 8.13.19 which supports Kotlin 2.3"）
互相印证。

**覆盖行是怎么生效的（本轮实测，值得单独说清楚）**：`builder-8.9.1.jar` 把 R8 的类**重打包进自己的 jar**
（`com/android/tools/r8/R8.class` 就在里面），并没有以 Maven 依赖的形式声明 `com.android.tools:r8`。
所以 `build.gradle.kts:9` 那一行不是"版本仲裁获胜"，而是**往 buildscript classpath 前面塞了一个同包名的 jar，
靠类路径顺序盖住 builder 里的副本**。`bash gradlew buildEnvironment` 的输出印证了顺序：

```
classpath
+--- com.android.tools:r8:8.13.19          <-- 排第一
+--- com.android.application:com.android.application.gradle.plugin:8.9.1
     \--- com.android.tools.build:gradle:8.9.1
          ...
```

含义有两层：

1. 删掉这行，R8 **一定**回到 AGP 自带版本，不会有别的机制兜底；
2. 这种"同包名覆盖"没有任何版本约束保护——`r8:8.13.19` 与 `builder:8.9.1` 谁先谁后由声明顺序决定，
   将来谁在这个 `buildscript` 块里加一行就可能把顺序打乱。这正是"应该把它变成结构保证"的论据。

---

## 2. 官方核对

### 2.1 现行组合逐项判定

| # | 当前组合 | 官方范围 / 最低要求 | 判定 | 来源 |
| --- | --- | --- | --- | --- |
| 1 | Gradle 8.11.1 ↔ AGP 8.9.1 | AGP 8.9 最低 Gradle **8.11.1**；AGP 8.10 同为 8.11.1；AGP 8.11/8.12/8.13 最低 **8.13** | ✅ 精确压线（无余量） | [about-agp](https://developer.android.com/build/releases/about-agp) |
| 2 | compileSdk 36 ↔ AGP 8.9.1 | API 36 → 最低 AGP **8.9.1**；API 36.1 → 8.13.0；API 37 → 9.1.1 | ✅ 精确压线（无余量） | [about-agp](https://developer.android.com/build/releases/about-agp) |
| 3 | AGP 8.9 自述最大 API | AGP 8.9 release notes 写 **"maximum API level … is API level 35"** | ⚠️ 与第 2 行字面冲突 | [agp-8-9-0-release-notes](https://developer.android.com/build/releases/agp-8-9-0-release-notes) |
| 4 | AGP 8.x ↔ JDK | 8.9 / 8.10 / 8.11 / 8.12 / 8.13 的兼容表都把 JDK 写成 **17 / 17**（最低 / 默认） | ✅ | 各版 release notes 兼容表 |
| 5 | Kotlin 2.3.0 ↔ AGP | Kotlin 2.3 要求 AGP **8.2.2–8.13** | ✅ 8.9.1 在区间内 | [kotlin-support](https://developer.android.com/build/kotlin-support) |
| 6 | Kotlin 2.3.0 ↔ D8/R8 | Kotlin 2.3 要求 R8 **8.13.19**（且 9.x 中 9.0.28 之前不支持 Kotlin 2.3） | ✅ 覆盖行正是 8.13.19 | [kotlin-support](https://developer.android.com/build/kotlin-support) |
| 7 | KGP 2.3.0 ↔ Gradle / AGP | Gradle **7.6.3–9.0.0**、AGP **8.2.2–8.13.0** | ✅（AGP 上限写法见 2.3 节） | [Kotlin: configure a Gradle project](https://kotlinlang.org/docs/gradle-configure-project.html) |
| 8 | Gradle 8.11.1 ↔ JVM | 运行 Gradle 需 JVM **8–23**，24+ 不支持 | ✅ 17 | [Gradle 8.13 compatibility](https://docs.gradle.org/8.13/userguide/compatibility.html)（8.11.1 同文） |
| 9 | Build Tools 35.0.0 | AGP 8.9–8.13 兼容表最低均为 **35.0.0** | ✅ | 各版 release notes 兼容表 |
| 10 | Compose 编译插件 ↔ Kotlin | Kotlin 2.0 起随 Kotlin 同版发布，不再需要 `kotlinCompilerExtensionVersion` | ✅ 同为 2.3.0 | [kotlin-support](https://developer.android.com/build/kotlin-support) |

### 2.2 第 3 行那条字面冲突，怎么读

官方同时说了两件事：

- `about-agp` 的 API 表：**API 36 → 最低 AGP 8.9.1**；
- AGP 8.9.0 的 release notes：**AGP 8.9 支持的最高 API 是 35**。

两者的差别落在补丁版本上：8.9.1 的 fixed issues 里有
"Backporting of `android.os.Build.VERSION_CODES_FULL` incorrect for Baklava"
（Baklava = Android 16 = API 36）。也就是说 **API 36 支持是 8.9.1 补进去的，不是 8.9.0 设计时就有的**。

这是我对两段官方文本的解读，不是官方原话。它的实践含义只有一个：**AGP 8.9.1 对 compileSdk 36 的支持是"刚好够用"，
不是"为 36 设计"**，所以 `compileSdk` 一旦往上走（36.1 或 37），AGP 必须跳到 8.13.0 或 9.1.1，
没有中间档。这也是第 3 节选 AGP 8.13.2 而不是 8.9.3 的理由之一。

### 2.3 候选组合逐项判定（与 2.1 同一套表，换成候选值）

| # | 候选组合 | 官方范围 / 最低要求 | 判定 | 来源 |
| --- | --- | --- | --- | --- |
| 1' | Gradle 8.13 ↔ AGP 8.13.2 | AGP 8.13 最低 Gradle **8.13** | ✅ 压线（该行唯一要求） | [about-agp](https://developer.android.com/build/releases/about-agp) |
| 2' | compileSdk 36 ↔ AGP 8.13.2 | API 36 需 ≥8.9.1；AGP 8.13 上限 **36.1** | ✅ 有余量 | [about-agp](https://developer.android.com/build/releases/about-agp) · [agp-8-13-0-release-notes](https://developer.android.com/build/releases/agp-8-13-0-release-notes) |
| 5' | Kotlin 2.3.10 ↔ AGP 8.13.2 | KGP 2.3.10 的 AGP 范围 **8.2.2–9.0.0** | ✅ 在区间内（8.13.2 < 9.0.0） | [Kotlin: configure a Gradle project](https://kotlinlang.org/docs/gradle-configure-project.html) |
| 7' | KGP 2.3.10 ↔ Gradle 8.13 | KGP 2.3.10 的 Gradle 范围 **7.6.3–9.0.0** | ✅ 在区间内 | 同上 |
| 6' | Kotlin 2.3 ↔ R8 | Kotlin **2.3 线**要求 R8 **8.13.19**；AGP 8.13.2 **自带 8.13.19** | ✅ 精确命中，覆盖行可删 | [kotlin-support](https://developer.android.com/build/kotlin-support) · [agp-8-13-0-release-notes](https://developer.android.com/build/releases/agp-8-13-0-release-notes) |
| 4' | AGP 8.13 ↔ JDK | 兼容表 **17 / 17** | ✅ 17 | [agp-8-13-0-release-notes](https://developer.android.com/build/releases/agp-8-13-0-release-notes) |
| 9' | Build Tools 35.0.0 | AGP 8.13 兼容表最低 35.0.0 | ✅ | 同上 |

**两条必须分开的官方声明**（很容易被混成一条）：

| 声明 | 说的是什么 | 出处 |
| --- | --- | --- |
| "Kotlin 2.3 需要 R8 8.13.19" | **Kotlin 侧的要求**：Kotlin 2.3 生成的类文件，D8/R8 至少要是 8.13.19 | [kotlin-support](https://developer.android.com/build/kotlin-support) 的 Kotlin↔R8 表 |
| "AGP 8.13.2 uses R8 8.13.19" | **AGP 侧的事实**：8.13.2 这个补丁版本捆绑了哪个 R8 | [agp-8-13-0-release-notes](https://developer.android.com/build/releases/agp-8-13-0-release-notes) 的 "Kotlin 2.3 support" 段 |

前者决定"必须 ≥8.13.19"，后者决定"8.13.2 恰好满足、8.13.0/8.13.1 不满足"。两条都对上，
删覆盖行才成立。第 8 节给了在 `builder-8.13.2.jar` 里直接读版本号的复核方法。

### 2.4 为什么 Kotlin 也要动到 2.3.10

Kotlin 兼容表按 KGP 补丁版本给区间（本轮从 kotlinlang 表格读出的前几行）：

| KGP | Gradle 范围 | AGP 范围 |
| --- | --- | --- |
| 2.3.20–2.3.21 | 7.6.3–9.3.0 | 8.2.2–9.0.0 |
| **2.3.10** | **7.6.3–9.0.0** | **8.2.2–9.0.0** |
| 2.3.0（现行） | 7.6.3–9.0.0 | **8.2.2–8.13.0** |

AGP 8.13.2 对 2.3.0 来说超了 2 个补丁位；对 2.3.10 来说在区间内。Kotlin 官方对"超出测试范围"的措辞是
"You can also use Gradle and AGP versions up to the latest releases, but if you do, keep in mind that you
might encounter deprecation warnings or some new features might not work."

也就是说：**把 Kotlin 提到 2.3.10，候选组合就从"需要接受一条超范围风险"变成"全部落在两表交集内"**，
而代价只是改一行 catalog（Compose 插件靠 `version.ref` 自动跟随）。这是本轮统一版本的实际依据，
不是"顺手升一下"。

### 2.5 "仓库曾经构建成功" ≠ "官方声明支持"

分开记，不要互相顶替：

| 证据类型 | 具体证据 | 能证明什么 | 不能证明什么 |
| --- | --- | --- | --- |
| 官方声明 | 2.1 / 2.3 两张表 | 组合在设计上被支持 | 不保证本仓库的用法（配置缓存、R8 覆盖、benchmark overlay）没坑 |
| 仓库构建成功 | run [46453471739](https://github.com/ertutio/TabulaV3/actions/runs/46453471739)（`9863acf`，2026-11-30）：构建步骤 `:app:testReleaseUnitTest :app:assembleRelease :app:assembleDebug :app:assembleDebugAndroidTest` → **BUILD SUCCESSFUL**（4m50s），`:app:minifyReleaseWithR8` 实际执行，日志中 `parsing kotlin metadata` 出现 **0** 次。**该 run 整体是 failure，但红在后面那条旧体积断言上**（见 2.6） | 现行组合在本仓库真的能跑通 R8 Release | 不证明覆盖行是"官方推荐做法"；也不证明换 AGP 后仍然绿 |
| 仓库构建成功 | run [46675848242](https://github.com/ertutio/TabulaV3/actions/runs/46675848242)（`541694b`，2026-12-01）：两次 `:app:assembleRelease`（通用 + `-Ptabula.abiFilters=arm64-v8a`）均 success，R8 任务 `FROM-CACHE` / `UP-TO-DATE`；`device-smoke` job 也 success | 覆盖行在当前 AGP 上稳定生效 | 同上；且 `FROM-CACHE` 不算"R8 真的跑过"，见 6.2 |
| 仓库构建成功 | run [46675885113](https://github.com/ertutio/TabulaV3/actions/runs/46675885113)（`0704ecd`）：`:app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest :app:compileDebugUnitTestKotlin :app:compileReleaseUnitTestKotlin` 全绿 | 四条构建入口都在现组合下可用 | 不含设备测试与性能基线 |

### 2.6 历史 35 MB 体积门：统一处理口径

**这一节是全文对 35 MB 门的唯一定义，其余小节只引用、不另立说法。**

事实：run 46453471739 的 `Verify release identity and shrinking` 步骤失败。按该 run 的日志，badging 已经打出
`package: name='com.tabula.v3' versionCode='6' versionName='3.4'`，之后才报 exit 1；仓库自己在
`737035bf`（2026-11-27）的提交说明里把这一步的失败点写清楚了：
`test -s app/build/outputs/mapping/release/mapping.txt` 是**通过**的（213,509,068 B），
挂在 `test "$(stat -c %s "$APK")" -lt 35000000`——**35 MB 是 OCR native 落地之前的旧基线**，
含 OCR native 的 Release APK 实测约 56.6–59.6 MB，任何基于当前 master 的提交都会红。

`737035bf` 只修了 `verify-liquid-glass-backdrop.yml`，把这条断言换成
"native 库集合逐项比对 + ABI 数量 = 4 + 70 MB 粗上限"。另四个工作流仍留着裸的 35 MB 断言
（本轮在 `92f5ec84` 上复核，行号未变）：

| 工作流 | 行 | 现状 |
| --- | --- | --- |
| `build-photo-sharing.yml` | 44 | 未修 |
| `build-recycle-bin-consistency.yml` | 38 | 未修 |
| `build-volume-confirmation.yml` | 39 | 未修（就是 46453471739 那次） |
| `publish-release.yml` | 105 | 未修（正式发布门禁） |

**统一口径（一条规则，三个后果）**：

1. **升级 PR 不改这四个工作流。** 它们属于 CI 断言维护，混进工具链 PR 会让
   "AGP 变了"和"断言变了"两种变量同时出现，diff 说不清。
2. **升级 PR 的 R8 Release 验收不引用这四个工作流中的任何一个**，改用 6.1/6.2 自建的判据
   （`minifyReleaseWithR8` 任务行 + `mapping.txt` 头 + 非 debuggable + 有签名时 `apksigner verify`），
   这些判据与 APK 体积无关，因此不会被旧断言污染。7.3 的下游工作流选择表也按这条排除。
3. **如果确实要拿这四个工作流之一当门禁**（例如 `publish-release.yml`），必须在同一 PR 里
   先按 `737035bf` 的口径改掉那条断言，并在报告中写明"先修断言、再看结果"。
   不修就引用，等于把一条已知必红的检查记成升级回归。

一句话：**门禁不用它们就不用修它们；要用就必须先修。** 不存在"先跑跑看红了再说"的中间态。

---

## 3. 唯一候选

### 3.1 候选

| 组件 | 现在 | 候选 | 动作 |
| --- | --- | --- | --- |
| Gradle | 8.11.1 | **8.13** | wrapper 任务（带 sha256 参数）跑两次 |
| AGP | 8.9.1 | **8.13.2** | 改 catalog 一行 |
| Kotlin（KGP） | 2.3.0 | **2.3.10** | 改 catalog 一行 |
| Compose 编译插件 | 2.3.0 | **2.3.10** | 不用改，`version.ref = "kotlin"` 自动跟随 |
| D8 / R8 | 8.13.19（手写覆盖） | **8.13.19（AGP 自带）** | 删除 `buildscript` 整块 |
| JDK | 17 | 17 | 不动 |
| compileSdk / targetSdk / minSdk | 36 / 36 / 31 | 同 | 不动 |
| Compose BOM、Coil、Media3、OCR | — | 同 | 不动（各自任务） |

### 3.2 为什么先动这一组

1. **它是唯一能"做减法"的升级。** 仓库里唯一一处手写的工具链覆盖就是 R8 那行；
   AGP 8.13.2 原生自带 8.13.19，升上去之后这行可以从"必须维护"变成"不存在"。
   其他任何升级方向（Compose、Coil…）都是加变量。
2. **它同时换回 compileSdk 余量。** 8.13 支持到 API 36.1，现行 8.9.1 只能到 36 且是补丁级 backport（2.2 节）。
3. **Kotlin 那一步不是可选项。** 只升 AGP 不升 Kotlin，候选会落在 KGP 2.3.0 的测试范围外（2.4 节）；
   提到 2.3.10 之后三项全部落在交集内，代价是一行 catalog。
4. **它不碰应用代码。** 改动全部落在构建配置；`app/src`、资源、R8 规则、签名配置一字不动，
   所以性能基线的"源码树哈希不变"这条前置条件自动成立。
5. **代价可量化。** 四个文件、其中一处是纯删除，没有 AGP DSL 迁移
   （仓库没有用 `applicationVariants` / `finalizeDsl` / `androidComponents`，见 6.4 第 4 条）。

### 3.3 哪些必须一起动

**必须同一次改完**（拆开必然有一半是坏的）：

- Gradle ↔ AGP：AGP 8.11 起最低 Gradle 就是 **8.13**，AGP 8.13.2 配 Gradle 8.11.1 直接不满足官方下限。
- AGP ↔ Kotlin：KGP 2.3.0 的 AGP 上界是 8.13.0；只升 AGP 会让组合超出测试范围。
- AGP ↔ R8 覆盖行：删覆盖行的前提是 AGP 自带 8.13.19，只有 8.13.2 满足。
- Kotlin ↔ Compose 插件：同一个 `version.ref`，不可能只动一个。

**可以不一起动的**：JDK（仍 17）、compileSdk（仍 36）、Build Tools（仍 35.0.0）、任何应用依赖。

### 3.4 涉及的文件

| 文件 | 改法 |
| --- | --- |
| `gradle/wrapper/gradle-wrapper.properties` | 由 wrapper 任务重写（键会按字母序重排，`distributionSha256Sum` 由参数写入） |
| `gradle/wrapper/gradle-wrapper.jar` | 由 wrapper 任务重写（**必须跑第二次才是 8.13 的 JAR**，见 5.1） |
| `gradlew` / `gradlew.bat` | 由 wrapper 任务重写（第一次由 8.11.1 写成 8.11.1 模板，第二次才是 8.13 模板） |
| `gradle/libs.versions.toml:3` | `agp = "8.9.1"` → `agp = "8.13.2"` |
| `gradle/libs.versions.toml:4` | `kotlin = "2.3.0"` → `kotlin = "2.3.10"` |
| `build.gradle.kts:2-11` | 删除整个 `buildscript { … }` 块 |
| `gradle.properties:15`（可选） | 删掉 `org.gradle.unsafe.configuration-cache=true`——8.13 仍认这个旧名且不告警，但已被标记为将来移除（[升级指南](https://docs.gradle.org/8.13/userguide/upgrading_version_8.html)）。与升级无因果关系，可单独决定 |

**不需要改**：任何 `.github/workflows/*`。没有工作流固定 Gradle 版本，也没有固定 AGP 或 Kotlin；
`warm-gradle-cache.yml` 的 `push` paths 已包含 `**/*.gradle*` 与 `gradle/*.versions.toml`，
合入 master 后会自己重新预热缓存。**PR 阶段不会触发任何工作流**（含预热），
手动顺序见 7.1–7.3。

### 3.5 回退

回退的目标是**把文件恢复到升级前**，不是"用新版本再生成一遍"。重新生成会再写一次模板，
可能引入与升级无关的差异（例如再换一次 `gradlew` 的注释块），让 revert 的 diff 说不清。

```bash
set -euo pipefail
UPG=${UPG:?请先 export UPG=<升级提交的完整 SHA>}

# 已合入：先 revert 升级提交，再按升级前的提交恢复 wrapper 文件与版本文件
git revert --no-edit "$UPG"
git checkout "$UPG^" -- \
  gradle/wrapper/gradle-wrapper.properties \
  gradle/wrapper/gradle-wrapper.jar \
  gradlew gradlew.bat \
  gradle/libs.versions.toml build.gradle.kts
git diff --stat "$UPG^" -- gradle/ gradlew gradlew.bat build.gradle.kts
# 期望：无输出（文件与升级前逐字节一致）
```

- 只想退 AGP 不退 Gradle：AGP 退回 8.9.1 时**要恢复 R8 覆盖行**，否则 R8 会掉回 8.9.32，
  Kotlin 2.3 的元数据警告会重新出现。Kotlin 2.3.10 可以留着（AGP 8.2.2 起都在范围内）。
- 未合入：删分支即可；本 PR 未改任何版本文件，无需回退。

---

## 4. 兼容矩阵

### 4.1 现行组合（历史盘点：`759277b9`）

| 组件 | 值 | 官方约束 | 位置 |
| --- | --- | --- | --- |
| Gradle | 8.11.1 | AGP 8.9 要求 ≥8.11.1 | 压线 |
| AGP | 8.9.1 | API 36 要求 ≥8.9.1 | 压线 |
| AGP 自述 API 上限 | 35 | 与上一行冲突，按 2.2 节解读 | 冲突 |
| D8 / R8 | 8.13.19（手写覆盖） | Kotlin 2.3 要求 8.13.19 | 合规但靠人工 |
| AGP 自带 R8 | 8.9.32 | 低于 Kotlin 2.3 要求 | 被覆盖掉 |
| Kotlin / compose 插件 | 2.3.0 / 2.3.0 | KGP 2.3.0：Gradle 7.6.3–9.0.0、AGP 8.2.2–8.13.0 | 合规 |
| JDK | 17（CI temurin） | 17–17 | 合规 |
| Build Tools | 35.0.0（CI 装） | ≥35.0.0 | 合规 |
| compileSdk / targetSdk | 36 / 36 | 36 需 AGP ≥8.9.1 | 合规 |
| jvmTarget | 17 | 与 JDK 17 一致 | 合规 |

### 4.2 候选组合

| 组件 | 值 | 官方约束 | 位置 |
| --- | --- | --- | --- |
| Gradle | 8.13 | AGP 8.13 要求 ≥8.13 | 压线（该行唯一要求） |
| AGP | 8.13.2 | API 36 要求 ≥8.9.1；AGP 8.13 上限 36.1 | **有余量** |
| D8 / R8 | 8.13.19（AGP 自带） | Kotlin 2.3 要求 8.13.19 | **精确命中，无需覆盖** |
| Kotlin / compose 插件 | 2.3.10 / 2.3.10 | KGP 2.3.10：Gradle 7.6.3–9.0.0、AGP 8.2.2–9.0.0 | **在区间内** |
| JDK | 17 | 17–17 | 合规 |
| Build Tools | 35.0.0 | ≥35.0.0 | 合规 |
| compileSdk | 36 | 36 需 ≥8.9.1 | 合规 |
| jvmTarget | 17 | 一致 | 合规 |

一句话读法：**候选把 4.1 里四处"压线 / 人工维持 / 超测试范围"全部换成"有余量 / 结构保证 / 在区间内"，
且不新增任何应用侧依赖。**

---

## 5. 可复制的实施指令

在干净仓库根目录执行。前置：JDK 17、`ANDROID_HOME` 已指向装了 `platforms;android-36` 与 `build-tools;35.0.0` 的 SDK。
所有 Gradle 调用一律 `bash gradlew`（`gradlew` 无执行位，见 1.1）。

### 5.1 Wrapper：一次命令、两次执行、SHA-256 先于下载

关键点是**用 `--gradle-distribution-sha256-sum` 把校验和写进 properties，而不是事后再 `sed` 追加**。
wrapper 任务在写 properties 时就把这个值一起写进去，所以**新发行包第一次被下载时就已经带校验**
（下载发生在下一次 `bash gradlew` 解析 8.13 时）。事后追加的顺序是反的：第一次下载无校验。

```bash
set -euo pipefail

# 第 1 次：由现有的 8.11.1 执行，写出 8.13 的 properties（含 SHA-256）与脚本
bash gradlew wrapper \
  --gradle-version 8.13 \
  --distribution-type bin \
  --gradle-distribution-sha256-sum 20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78

# 第 2 次：命令逐字相同，但此时已由 8.13 执行，JAR 与脚本才换成 8.13 的模板
bash gradlew wrapper \
  --gradle-version 8.13 \
  --distribution-type bin \
  --gradle-distribution-sha256-sum 20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78
```

**为什么必须跑第二次（本轮实测）**：第 1 次执行后，`gradlew` 从 182 行 / 5615 B 变成 252 行 / 8762 B，
`gradlew.bat` 从 2826 B 变成 2966 B，`gradle-wrapper.properties` 被按字母序重写，
**而 `gradle-wrapper.jar` 的 sha256 前后完全相同（`2db75c40…`）**——但它的 mtime 变了，
说明它被重写过、只是写进去的仍是**正在运行的那个 Gradle（8.11.1）自带的 JAR**。
只跑一次就提交，等于把 8.11.1 的 JAR 混在 8.13 的 properties 里。

> 取证条件说明：本沙箱到 `services.gradle.org` 的分发下载被阻断（`curl -r 0-2000000` 返回 0 字节），
> 所以"第 2 次执行后 JAR 变成 8.13 的"这一步**未能在此实测**。上面能确证的是
> "第 1 次不改 JAR 内容"与"必须用新版本再跑一次"这两条；实施 PR 请以 5.1 末尾的四处核对为准。

**跑完必须核对的四处实际差异**（不要只看 properties）：

```bash
# 1) properties：键会按字母序重排，distributionSha256Sum 在 distributionUrl 之前
cat gradle/wrapper/gradle-wrapper.properties
grep -n 'distributionUrl\|distributionSha256Sum\|validateDistributionUrl' gradle/wrapper/gradle-wrapper.properties

# 2) 实际生效的版本（由 JAR + properties 共同决定）
bash gradlew --version | sed -n '1,8p'
# 期望 Gradle 8.13

# 3) JAR 是否真的被换掉（与升级前的 2db75c40… 不同才说明换了）
sha256sum gradle/wrapper/gradle-wrapper.jar

# 4) 两个启动脚本的实际差异（行数与关键行）
git diff --stat -- gradlew gradlew.bat gradle/wrapper/
git diff -- gradlew | head -40
```

`distributionSha256Sum` 的官方值取自 `https://services.gradle.org/distributions/gradle-8.13-bin.zip.sha256`，
复核命令见第 8 节。

### 5.2 版本与 R8 覆盖

```bash
set -euo pipefail

# 3) AGP 8.9.1 -> 8.13.2，Kotlin 2.3.0 -> 2.3.10（compose 插件跟随 kotlin 的 ref，不用改）
sed -i 's/^agp = "8\.9\.1"$/agp = "8.13.2"/; s/^kotlin = "2\.3\.0"$/kotlin = "2.3.10"/' gradle/libs.versions.toml
grep -nE '^(agp|kotlin) = ' gradle/libs.versions.toml

# 4) 删掉 R8 覆盖块（AGP 8.13.2 自带 8.13.19）
python - <<'PY'
from pathlib import Path
p = Path("build.gradle.kts")
lines = p.read_text(encoding="utf-8").splitlines(keepends=True)
i = next(k for k, l in enumerate(lines) if l.startswith("buildscript {"))
j = next(k for k in range(i, len(lines)) if lines[k].rstrip("\r\n") == "}")
del lines[i:j + 1]
while i < len(lines) and lines[i].strip() == "":
    del lines[i]
p.write_text("".join(lines), encoding="utf-8")
PY
cat build.gradle.kts   # 应该只剩 plugins { … }
```

### 5.3 构建入口

```bash
set -euo pipefail

bash tools/run-ci-gradle.sh --no-daemon --stacktrace \
  :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
bash tools/run-ci-gradle.sh --no-daemon --stacktrace \
  :app:compileDebugUnitTestKotlin :app:compileReleaseUnitTestKotlin
bash tools/run-ci-gradle.sh --no-daemon --stacktrace \
  :app:testReleaseUnitTest :app:assembleRelease
```

R8 的三项硬判据不放在这里，单独见 6.2——那一段的每条命令都会在失败时以非零码退出，
不允许用 `|| true` 兜。

---

## 6. 后续实施 PR 要跑的验收入口

### 6.1 四个入口

| 入口 | 命令 / 工作流 | 产物 | 判据 |
| --- | --- | --- | --- |
| **Debug** | `:app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest`（`verify-*.yml` 的通用形态） | `app/build/outputs/apk/debug/app-debug.apk`、`…/androidTest/debug/app-debug-androidTest.apk` | 单测 failures=0、errors=0；两个 APK 均产出 |
| **R8 Release** | `:app:testReleaseUnitTest :app:assembleRelease` | `app-release-unsigned.apk`（无签名 env）/ `app-release.apk`（注入 `TABULA_KEYSTORE_FILE`）；`app/build/outputs/mapping/release/mapping.txt` | mapping 非空、`# compiler_version:` 为 8.13.19、非 debuggable、有签名时 `apksigner verify` 通过；`minifyReleaseWithR8` 实际执行过一次（6.2）。**不引用任何 35 MB 门禁**，口径见 2.6 |
| **设备测试 APK** | `:app:assembleDebugAndroidTest` → `adb install -r`（`verify-burst-selection.yml` 的形态） | `app-debug.apk` + `app-debug-androidTest.apk` | API 36 / google_apis / x86_64，pixel_6 与 pixel_4 两个 profile 均安装成功、用例通过 |
| **性能基线** | `performance-baseline.yml` 的 `workflow_dispatch`（输入见 6.3） | `build-artifacts/{baseline,candidate}/{app.apk,test.apk,build.json}`、`report/baseline.json` | 候选 `build.json.sourceCommit` 等于候选 SHA；两会话均 `OK (7 tests)`；报告 `valid: true` |

### 6.2 R8 必须能"红"：三条判据

上一版的 `buildEnvironment | grep … || true` 是错的：`|| true` 会把 grep 的失败吞掉，
于是"覆盖行还在"和"覆盖行没了"都返回 0，判据永远绿。下面三条都写成失败即非零退出。

**(a) 显式覆盖必须已从构建脚本移除**

```bash
set -euo pipefail
if grep -n 'com\.android\.tools:r8' build.gradle.kts; then
  echo 'FAIL: explicit R8 override still declared in build.gradle.kts' >&2
  exit 1
fi
echo 'OK: no explicit R8 override in build.gradle.kts'
```

**(b) 候选构建实际加载的 R8 来源**

`buildEnvironment` 是"声明了哪些依赖"，不是"运行时用了哪个 jar"，所以它只能证明覆盖行没了；
真正的版本由 (c) 的 `mapping.txt` 头给出。两条都要跑：

```bash
set -euo pipefail
bash tools/run-ci-gradle.sh --no-daemon -q buildEnvironment > /tmp/be.txt

# 独立声明必须消失（不锚定行首：覆盖行出现在哪个层级取决于 buildscript 结构）
if grep -qE 'com\.android\.tools:r8:' /tmp/be.txt; then
  echo 'FAIL: standalone com.android.tools:r8 still on the buildscript classpath' >&2
  exit 1
fi
# AGP 必须升到候选版本（这是 R8 8.13.19 的来源）
grep -E 'com\.android\.tools\.build:(gradle|builder):8\.13\.2' /tmp/be.txt
```

**(c) 实际执行的 R8 版本 + 至少真实执行一次**

R8 会把自身版本写进 mapping 文件的头部（本轮在 `com/android/tools/r8/naming/x1.class` 里
读到了 `# compiler: `、`# compiler_version: 8.13.19` 这两个格式串）。所以 mapping 头是
**"到底哪个 R8 跑了"的权威证据**，比 classpath 推断可靠。

**原始日志必须留档，判据跑在"去掉行末 `\r`"的副本上。** Gradle 在 Windows 与部分 CI 输出里
行尾是 CRLF，`grep -Fx` 会因为看不见的 `\r` 匹配失败；反过来 `grep -E ...$` 又可能因 `\r`
导致 `$` 不成立而假绿。所以固定成两步：原文件不动，副本做规范化，判据只看副本。

```bash
set -euo pipefail

LOG_RAW=/tmp/r8-raw.log      # 原始日志：留档，不加工
LOG=/tmp/r8.log              # 判据用的副本

# 强制真正执行，避免 FROM-CACHE / UP-TO-DATE 冒充验收
bash tools/run-ci-gradle.sh --no-daemon --stacktrace :app:minifyReleaseWithR8 --rerun 2>&1 | tee "$LOG_RAW"
# 不用 `|| true`：run-ci-gradle.sh 内部 set -euo pipefail + PIPESTATUS，Gradle 非零码会传出。
# 若单跑该任务因缺上游输入而失败，把 `:app:minifyReleaseWithR8 --rerun` 换成
# `:app:assembleRelease --rerun-tasks`，其余判据不变。

# 副本：去 ANSI 颜色码与行末 \r（$'\033' 是 bash 的 ANSI-C 引用，sed 才认）
sed -e $'s/\033\\[[0-9;]*m//g' -e 's/\r$//' "$LOG_RAW" > "$LOG"

MAP=app/build/outputs/mapping/release/mapping.txt

# c1. 完整任务行必须精确存在（-Fx = 整行、字面量）。
#     只匹配这一行，不匹配 :app:minifyReleaseWithR8AndroidTest 之类的前缀相同的任务。
if ! grep -Fxq '> Task :app:minifyReleaseWithR8' "$LOG"; then
  echo "FAIL: R8 未实际执行；该任务行为: $(grep -F '> Task :app:minifyReleaseWithR8' "$LOG" | head -1 || echo '<缺失>')" >&2
  exit 1
fi

# c2. mapping 头的版本必须精确等于 8.13.19（同样整行匹配）
VER=$(sed -e 's/\r$//' "$MAP" | grep -F '# compiler_version:' | head -1 || true)
[ "$VER" = '# compiler_version: 8.13.19' ] || {
  echo "FAIL: mapping 版本不符: ${VER:-<缺失>}" >&2
  exit 1
}

# c3. 覆盖行删除后仍要有 R8 产物
test -s "$MAP"
echo "OK: R8 实际执行且版本为 8.13.19"
```

**五种日志样例必须验证判据能区分**（本轮全部实跑过，样例都带 CRLF）：

| 样例 | 该任务行 | 期望 | 实测 |
| --- | --- | --- | --- |
| 正常执行 | `> Task :app:minifyReleaseWithR8` | PASS | ✅ PASS |
| 跳过 | `> Task :app:minifyReleaseWithR8 SKIPPED` | FAIL | ✅ FAIL（回显该行） |
| 缓存命中 | `> Task :app:minifyReleaseWithR8 FROM-CACHE` | FAIL | ✅ FAIL |
| 输入未变 | `> Task :app:minifyReleaseWithR8 UP-TO-DATE` | FAIL | ✅ FAIL |
| 无输入 | `> Task :app:minifyReleaseWithR8 NO-SOURCE` | FAIL | ✅ FAIL |

边界样例也验过：同名不同任务 `…R8AndroidTest` → FAIL（`-Fx` 挡住了前缀误配）；
带 ANSI 颜色码的同一行 → PASS（副本已剥色）；同一日志里既有 `UP-TO-DATE` 又有真执行 → PASS
（`-Fx` 找的是"存在一行完全等于该串"）。mapping 侧：`8.9.32` → FAIL，缺失 → FAIL。

**如何从原始日志区分状态**（c1/c2 的语义依据）：

| 日志行 | 含义 | 能不能算"R8 跑过" |
| --- | --- | --- |
| `> Task :app:minifyReleaseWithR8` | 本次真实执行 | ✅ |
| `> Task :app:minifyReleaseWithR8 SKIPPED` | 被跳过（`onlyIf` 或命令行排除） | ❌ |
| `> Task :app:minifyReleaseWithR8 FROM-CACHE` | 从 build cache 恢复（`gradle.properties:4` 开了 `org.gradle.caching=true`） | ❌ 只能说明缓存里有产物 |
| `> Task :app:minifyReleaseWithR8 UP-TO-DATE` | 输入未变，跳过 | ❌ |
| `> Task :app:minifyReleaseWithR8 NO-SOURCE` | 无输入（`isMinifyEnabled = true` 时不该出现） | ❌ 异常 |

`--rerun` 是 Gradle 的内置任务选项，只重跑命令行上点名的任务（Gradle 用户手册
"Forcing tasks to execute"：`--rerun-tasks` 强制整个依赖图，`--rerun` 只针对指定任务）；
本仓库当前没有任何工作流用过这两个开关，所以引入时不会与既有配置冲突。

**失败必须能传到 CI**：`tools/run-ci-gradle.sh` 的 `set -euo pipefail` + `${PIPESTATUS[@]}`
保证 Gradle 非零码原样退出；在它后面接 `| grep` 时，shell 也要开 `pipefail`，
否则 grep 的退出码会顶替 Gradle 的。上述脚本每段都以 `set -euo pipefail` 开头，就是为了这个。

### 6.3 性能验收绑定到候选提交

#### 6.3.1 从实施分支推导 BASE 与 CAND

**不预置 BASE。** BASE = 第一个升级提交的父提交，CAND = 最后一个升级提交。
脚本先取分支的 fork point（`git merge-base origin/master HEAD`）限定范围，
再按"变更路径与工具链清单有交集"筛出升级提交，取首尾。全程不出现 `759277b9`。

```bash
set -euo pipefail

# 工具链清单：与 3.4 的「涉及的文件」逐项对应
ALLOWLIST=(
  'gradle/wrapper/gradle-wrapper.properties'
  'gradle/wrapper/gradle-wrapper.jar'
  'gradlew'
  'gradlew.bat'
  'gradle/libs.versions.toml'
  'build.gradle.kts'
  'gradle.properties'
)
is_toolchain() {
  local p=$1 a
  for a in "${ALLOWLIST[@]}"; do [ "$p" = "$a" ] && return 0; done
  return 1
}

FORK=$(git merge-base origin/master HEAD)
FIRST=""; LAST=""
while IFS= read -r c; do
  [ -z "$c" ] && continue
  touches=0
  while IFS= read -r p; do
    [ -n "$p" ] && is_toolchain "$p" && { touches=1; break; }
  done <<< "$(git diff-tree --no-commit-id --name-only -r "$c")"
  [ "$touches" = 1 ] || continue
  [ -z "$FIRST" ] && FIRST=$c
  LAST=$c
done < <(git rev-list --reverse "$FORK..HEAD")

[ -n "$FIRST" ] && [ -n "$LAST" ] || { echo "FAIL: 分支上没有工具链升级提交" >&2; exit 1; }

BASE=$(git rev-parse --verify "$FIRST^")
CAND=$(git rev-parse --verify "$LAST")
echo "FIRST=$FIRST"; echo "LAST=$LAST"; echo "BASE=$BASE"; echo "CAND=$CAND"

# 1) 二者不同
[ "$BASE" != "$CAND" ] || { echo "FAIL: BASE 与 CAND 相同" >&2; exit 1; }

# 2) BASE 是 CAND 的祖先
git merge-base --is-ancestor "$BASE" "$CAND" || { echo "FAIL: BASE 不是 CAND 的祖先" >&2; exit 1; }

# 3) BASE..CAND 的每个变更路径都必须在清单内
bad=0
while IFS= read -r p; do
  [ -z "$p" ] && continue
  if is_toolchain "$p"; then
    echo "  ok   $p"
  else
    echo "  BAD  $p" >&2
    bad=1
  fi
done <<< "$(git diff --name-only "$BASE" "$CAND")"
[ "$bad" = 0 ] || { echo "FAIL: BASE..CAND 含清单外路径" >&2; exit 1; }

echo "OK: BASE..CAND 全部在工具链清单内"
```

**本地验证（用临时分支从 `92f5ec84` 造两个连续升级提交）**：

```bash
git worktree add --detach /tmp/upgrade-sim 92f5ec84
cd /tmp/upgrade-sim && git switch -c tmp/upgrade-sim
# 提交 1：只改 gradle/libs.versions.toml（AGP 8.9.1 → 8.13.2）
# 提交 2：只改 gradle/wrapper/gradle-wrapper.properties 与 build.gradle.kts（删 buildscript 块）
```

实跑结果（本轮真跑过，不是示意）：

| 场景 | BASE | CAND | 结果 | 退出码 |
| --- | --- | --- | --- | --- |
| 两个连续升级提交 | `92f5ec842b6d14a21838e12023f302c46043bf91` | `d0e41fca…` | 三个路径全部 `ok` | **0** |
| 同上，但第三个升级提交里夹带 `app/build.gradle.kts` | 仍 `92f5ec84…` | `f81d9687…` | `BAD app/build.gradle.kts` | **1** |
| 两个升级提交中间插一个只改 `app/` 的提交 | 仍 `92f5ec84…` | `e8836336…` | `BAD app/build.gradle.kts` | **1** |

三种情况里 BASE 都精确落在 `92f5ec84`——即**第一个升级提交的父提交**，而不是任何预置常量。

#### 6.3.2 从同一个 run 下载四份产物

`performance-baseline.yml` 的 dispatch 输入名是 `baseline_commit` / `candidate_commit` / `emulator_build`
（都是可选字符串，默认空）。`build_targets.py` 读 `BASE_COMMIT` / `CANDIDATE_COMMIT`，
要求 40 位小写十六进制，本地没有该对象时自动 `git fetch origin <sha>`，
然后 `git worktree add --detach` 到该提交构建。

```bash
gh workflow run performance-baseline.yml \
  --repo ertutio/TabulaV3 \
  --ref "$BR" \
  -f baseline_commit="$BASE" \
  -f candidate_commit="$CAND" \
  -f emulator_build=16740729
```

`$BR` 是升级分支名（或 `master`），与 7.3 的预热同 ref。

`emulator_build=16740729` 是冻结基线用的模拟器 build（见 `benchmark/results/aa-2026-11-13/README.md`）。
`push` 触发只匹配 `perf/emulator-baseline-v1` 分支 + `benchmark/**` 路径，**升级分支只能 dispatch**；
同一 ref 的两次 dispatch 会被 `concurrency` 的 `cancel-in-progress` 互相取消。

**四份产物必须来自同一个 run，每次下到全新的 `mktemp -d` 目录**（不复用旧目录，避免上一轮的残留
把缺失伪装成齐全）：

```bash
set -euo pipefail
RUN=${RUN:?请先 export RUN=<performance-baseline.yml 的 run id>}
DIR=$(mktemp -d "${TMPDIR:-/tmp}/tabula-perf-$RUN.XXXXXX")
echo "DIR=$DIR"

gh run download "$RUN" --repo ertutio/TabulaV3 -n TabulaPerf-v1-build     -D "$DIR/build"
gh run download "$RUN" --repo ertutio/TabulaV3 -n TabulaPerf-v1-session-a -D "$DIR/session-a"
gh run download "$RUN" --repo ertutio/TabulaV3 -n TabulaPerf-v1-session-b -D "$DIR/session-b"
gh run download "$RUN" --repo ertutio/TabulaV3 -n TabulaPerf-v1-reference -D "$DIR/reference"

# 实际落盘结构（本轮用真实 A/A run 43387329019 核对过）：
#   $DIR/build/{baseline,candidate}/{build.json,app.apk,test.apk} + fixtures/ + protocol.json
#   $DIR/session-a/session-a/{baseline,candidate}/{build.json,instrumentation.txt,...}
#   $DIR/session-b/session-b/{baseline,candidate}/...
#   $DIR/reference/{baseline.json,metrics.csv,README.md}
ls -1 "$DIR"
```

注意三个易错点：`-n` 后面是**产物名**，`-D` 后面是**目录**（`-d` 是废弃写法）；
`session-a` 产物内部**自带一层 `session-a/`**，所以真实路径是 `$DIR/session-a/session-a/...`；
`build/` 下只有 `baseline/` 与 `candidate/` 两个变体目录，不要指望在别处找 `build.json`。

#### 6.3.3 一条命令验收（脚本随文档交付，干净 checkout 可直接跑）

脚本**不做跨目录递归搜索**：路径按 `performance-baseline.yml` 的真实布局写死。
`build/{baseline,candidate}/` 各自要求 `build.json`、`app.apk`、`test.apk` 三件齐全，
两个源码 SHA 分别核对，两份 APK 的 SHA-256 按各自元数据复算；
两个包是否相同**不作判据**（同一份 APK 也可能是合法的 A/A 对照）。

```bash
set -euo pipefail
cat > "$DIR/verify_perf.py" <<'PY'
#!/usr/bin/env python3
"""性能候选验收：一次 run 的四份产物（build / session-a / session-b / reference）。

用法:
  python3 verify_perf.py --run-dir DIR --base BASE_SHA --cand CAND_SHA

布局（按 performance-baseline.yml 的真实路径，不做跨目录递归搜索）:
  DIR/build/{baseline,candidate}/{build.json,app.apk,test.apk}
  DIR/session-a/session-a/{baseline,candidate}/{build.json,instrumentation.txt}
  DIR/session-b/session-b/{baseline,candidate}/{build.json,instrumentation.txt}
  DIR/reference/baseline.json

退出码 0 = 通过；非 0 = 不通过，并列出全部失败原因。
"""
import argparse
import hashlib
import json
import sys
from pathlib import Path

try:  # Windows 控制台默认 GBK，中文报错会乱码
    sys.stdout.reconfigure(encoding="utf-8")
    sys.stderr.reconfigure(encoding="utf-8")
except Exception:
    pass

fails = []


def check(cond, msg):
    if not cond:
        fails.append(msg)
    return cond


def sha256(p):
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--run-dir", required=True)
    ap.add_argument("--base", required=True)
    ap.add_argument("--cand", required=True)
    a = ap.parse_args()
    root = Path(a.run_dir)

    # 1) build/ 下两个变体，三件套必须齐全
    builds = {}
    for label in ("baseline", "candidate"):
        d = root / "build" / label
        for name in ("build.json", "app.apk", "test.apk"):
            check((d / name).is_file(), f"缺少 build/{label}/{name}")
        if all((d / n).is_file() for n in ("build.json", "app.apk", "test.apk")):
            builds[label] = d

    # 2) 元数据：label 与源码 SHA
    metas = {}
    for label, want in (("baseline", a.base), ("candidate", a.cand)):
        if label not in builds:
            continue
        meta = json.loads((builds[label] / "build.json").read_text())
        metas[label] = meta
        check(meta.get("label") == label, f"build/{label}/build.json 的 label 是 {meta.get('label')}")
        check(meta.get("sourceCommit") == want,
              f"build/{label} 的 sourceCommit {meta.get('sourceCommit')} != {want}")
        # 3) 按元数据复算两份 APK 的 SHA-256（各自与自身元数据比对，不比较两个包是否相同）
        for name, key in (("app.apk", "appSHA256"), ("test.apk", "testSHA256")):
            actual = sha256(builds[label] / name)
            check(actual == meta.get(key),
                  f"build/{label}/{name} 的 SHA-256 与元数据 {key} 不符")

    # 4) 两场会话的 build.json 副本必须与 build/ 一致，且候选 instrumentation 通过
    for s in ("a", "b"):
        for label in ("baseline", "candidate"):
            d = root / f"session-{s}" / f"session-{s}" / label
            bj = d / "build.json"
            if check(bj.is_file(), f"缺少 session-{s}/{s}/{label}/build.json"):
                copy = json.loads(bj.read_text())
                if label in metas:
                    check(copy == metas[label],
                          f"session-{s}/{s}/{label}/build.json 与 build/{label}/build.json 不一致")
        f = root / f"session-{s}" / f"session-{s}" / "candidate" / "instrumentation.txt"
        if check(f.is_file(), f"缺少 session-{s}/{s}/candidate/instrumentation.txt"):
            txt = f.read_text(errors="replace")
            check("OK (7 tests)" in txt, f"session-{s} 候选未通过 7 条用例")
            check("FAILURES!!!" not in txt, f"session-{s} 候选出现 FAILURES!!!")
            check("INSTRUMENTATION_FAILED" not in txt, f"session-{s} 候选出现 INSTRUMENTATION_FAILED")

    # 5) 最终报告：valid + 两个 SHA 都对得上
    rb = root / "reference" / "baseline.json"
    if check(rb.is_file(), "缺少 reference/baseline.json"):
        rj = json.loads(rb.read_text())
        check(rj.get("valid") is True, "报告 valid 不是 true")
        src = rj.get("sources") or {}
        for label, want in (("baseline", a.base), ("candidate", a.cand)):
            if check(label in src, f"报告 sources 里没有 {label}"):
                got = src[label]["build"].get("sourceCommit")
                check(got == want, f"报告 {label} SHA 不符: {got} != {want}")
    return report()


def report():
    if fails:
        print(f"FAIL ({len(fails)} 项)")
        for m in fails:
            print("  -", m)
        return 1
    print("PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
PY

python3 "$DIR/verify_perf.py" --run-dir "$DIR" --base "$BASE" --cand "$CAND"
```

验收要点与脚本一一对应：

| 检查 | 依据 |
| --- | --- |
| 四份产物齐全 | `build/{baseline,candidate}/{build.json,app.apk,test.apk}` 逐项 `is_file()` |
| 两个源码 SHA | `build/*/build.json` 的 `label` 与 `sourceCommit`，分别对 BASE / CAND |
| APK 完整性 | 按各自 `appSHA256` / `testSHA256` 复算，篡改一个字节即失败 |
| 会话副本一致 | `session-{a,b}/{a,b}/{baseline,candidate}/build.json` 必须与 `build/` 逐字段相同 |
| A/B 候选设备测试 | 两份 `candidate/instrumentation.txt` 都要 `OK (7 tests)`，且无 `FAILURES!!!` / `INSTRUMENTATION_FAILED` |
| 报告采纳候选 | `reference/baseline.json` 的 `valid` 为 true，`sources.baseline` 与 `sources.candidate` 两个 SHA 都对得上 |

#### 6.3.4 四种样例：缺失的产物必须让验收失败

样例全部在本地构造，不联网也不需要模拟器。先造一份"完整产物"夹具，四个样例都从它派生；
每个样例单独跑、单独打印退出码，互不影响（样例期望失败，所以不能让它中断整段脚本）。

```bash
set -uo pipefail
B=$(printf 'b%.0s' $(seq 40)); C=$(printf 'c%.0s' $(seq 40))

python3 - "$B" "$C" <<'EOF'
import hashlib, json, sys
from pathlib import Path
BASE, CAND = sys.argv[1], sys.argv[2]
root = Path("full")

def write(p, data):
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_bytes(data if isinstance(data, bytes) else data.encode())

for label, sha in (("baseline", BASE), ("candidate", CAND)):
    app = (label + "-app").encode() * 100
    test = (label + "-test").encode() * 100
    write(root / "build" / label / "app.apk", app)
    write(root / "build" / label / "test.apk", test)
    meta = {"label": label, "sourceCommit": sha,
            "appSHA256": hashlib.sha256(app).hexdigest(),
            "testSHA256": hashlib.sha256(test).hexdigest(),
            "testPackage": "com.tabula.v3.benchmark"}
    write(root / "build" / label / "build.json", json.dumps(meta, indent=2))
    for s in ("a", "b"):
        d = root / f"session-{s}" / f"session-{s}" / label
        write(d / "build.json", json.dumps(meta, indent=2))
        write(d / "instrumentation.txt", "OK (7 tests)\n")

src = {l: json.loads((root / "build" / l / "build.json").read_text())
       for l in ("baseline", "candidate")}
write(root / "reference" / "baseline.json",
      json.dumps({"valid": True, "sources": {k: {"build": v} for k, v in src.items()}}, indent=2))
EOF

run() { local name=$1 dir=$2; python3 verify_perf.py --run-dir "$dir" --base "$B" --cand "$C"
        printf '%-4s exit=%d\n' "$name" $?; }

# S1 完整产物：期望 0
run S1 full

# S2 删掉整个 build/，会话里的 build.json 副本仍在：期望 1
rm -rf s2 && cp -r full s2 && rm -rf s2/build && run S2 s2

# S3 篡改候选 app.apk 一个字节：期望 1
rm -rf s3 && cp -r full s3
printf 'X' | dd of=s3/build/candidate/app.apk bs=1 seek=0 conv=notrunc status=none && run S3 s3

# S4 报告 valid=true 但 sources 只剩 baseline：期望 1
rm -rf s4 && cp -r full s4
python3 - <<'EOF'
import json
from pathlib import Path
p = Path('s4/reference/baseline.json')
d = json.loads(p.read_text()); d['sources'].pop('candidate')
p.write_text(json.dumps(d, indent=2))
EOF
run S4 s4
```

本轮把这段**原样抽出执行**（只把 `python3` 指向本机的 `python`），实测输出与退出码：

| 样例 | 期望 | 实测输出 | 退出码 |
| --- | --- | --- | --- |
| **S1** 完整产物 | PASS | `PASS` | **0** |
| **S2** 删 `build/`，只留会话 `build.json` 副本 | FAIL | 6 项：`缺少 build/baseline/build.json` / `app.apk` / `test.apk`，candidate 同样三项 | **1** |
| **S3** 篡改候选 `app.apk` 一个字节 | FAIL | 1 项：`build/candidate/app.apk 的 SHA-256 与元数据 appSHA256 不符` | **1** |
| **S4** 只有 baseline 且 `valid=true` | FAIL | 1 项：`报告 sources 里没有 candidate` | **1** |

三条边界（同一套夹具派生，均已实测）：

| 样例 | 期望 | 实测输出 | 退出码 |
| --- | --- | --- | --- |
| 两包 `app.apk` 字节完全相同（合法的 A/A 对照） | PASS | `PASS` | **0** |
| 会话 `build.json` 副本被改一个 SHA | FAIL | 1 项：`session-b/b/candidate/build.json 与 build/candidate/build.json 不一致` | **1** |
| 缺 `build/baseline/test.apk` | FAIL | 1 项：`缺少 build/baseline/test.apk` | **1** |

S2 是关键：如果脚本还用 `rglob("candidate/build.json")` 之类的跨目录递归搜索，
会话目录里的副本会让它"找到"一份 `build.json` 从而误判通过。删掉 `build/` 之后
真实路径上什么都没有，脚本必须在这里红——这就是把 `find()` 删掉、改按工作流真实路径读取的原因。

真实 run 也回放过：run `43387329019` 的 `reference/baseline.json`（`valid=true`，`sources` 只有
baseline）单独喂给脚本，退出码 **1**，最后一条是 `报告 sources 里没有 candidate`。

#### 6.3.5 与 4.0.1 预览版基线的关系

`9904af78905a10e857cf286e3d3cca9aadccc081`（tag `V4.0.1-preview`，在 `release/v4.0.1-preview` 上，
**不是 master 的祖先**）是产品版本口径的预览基线；`benchmark/protocol-v1.json` 里冻结的
`baselineCommit` 是 `474129ed…`（协议口径的固定基线）。本轮的候选验收是
**"升级前 BASE ↔ 升级后 CAND"的配对测量**，既不替换 4.0.1 预览基线，
也不改写 `protocol-v1.json` 的 `baselineCommit`。A/A run 43387329019 只用于验证
"只有 baseline 的报告会被拒"，**不是**本轮候选验收的证据。

### 6.4 已知坑（都是实测到的，不是推测）

1. **R8 Release 门禁有四个工作流还是红的，原因与工具链无关**（见 2.6）。
   本计划的做法是**不引用它们**（6.1 的 R8 判据自建、与体积无关），所以升级 PR 不需要先改那四处；
   若某个验收确实要用其中之一，按 2.6 的第 3 条先修断言再引用。
2. **`build_targets.py` 依赖一个字符串锚点。** 它在 `app/build.gradle.kts` 里找唯一一处
   `    compileOptions {` 并插入 benchmark buildType；当前全文只有 1 处（`app/build.gradle.kts:87`）。
   升级 PR **不要顺手改这个文件的结构**，否则性能基线构建会直接 `RuntimeError: App build structure changed`。
3. **`build_targets.py` 会在临时 worktree 里调 `tools/run-ci-gradle.sh`**，所以 wrapper 升级会跟着走——
   这是期望行为，不用额外处理；但它也意味着**候选 worktree 的 wrapper 必须是 8.13**，否则测的不是候选。
4. **没有 buildSrc / build-logic**，也没有 `applicationVariants` / `finalizeDsl` / `androidComponents` 用法，
   所以 AGP 8.10 起那条 `finalizeDsl` 参数化类型的源码级破坏性变更
   （[API updates](https://developer.android.com/build/releases/gradle-plugin-api-updates)）对本仓库无影响。
   唯一用到的实验属性是 `benchmark/macrobenchmark/build.gradle.kts:26` 的
   `experimentalProperties["android.experimental.self-instrumenting"]`，8.12.0 起布尔写法的 issue 已修。
5. **配置缓存是开的**（`gradle.properties:5`）。Gradle 8.13 与 8.11.1 在这条上行为一致，
   但如果升级后出现 configuration cache 报错，先看是不是 `org.gradle.unsafe.configuration-cache`（第 15 行）
   与新名同时存在导致的口径混乱。

### 6.5 实施 PR 的完成定义

- 6.1 四个入口全绿，且 6.2 的三条 R8 判据全部通过（含 `# compiler_version: 8.13.19`）；
- 6.3 的候选绑定检查全部通过（6.3.1 的 BASE/CAND 祖先关系 + 6.3.3 的验收脚本 PASS），
  PR 里贴出 run 链接与两个 `sourceCommit`；
- 7.3 的预热 run 与下游构建 run 都已 dispatch 到同一分支并成功，报告里写明两个 run id；
- `git diff --stat "$BASE" "$CAND"` 只含 7 个文件：`gradle/wrapper/gradle-wrapper.properties`、
  `gradle/wrapper/gradle-wrapper.jar`、`gradlew`、`gradlew.bat`、`gradle/libs.versions.toml`、
  `build.gradle.kts`，可选加 `gradle.properties`；
- `git diff --name-only "$BASE" "$CAND" -- app/src` 为空（6.3.1 已自动拦）；
- **体积只作记录、不作门禁**（口径见 2.6）：记录升级前后同一 `-P` 组合的 APK 字节数，
  若变化超过 1% 在报告里说明原因；不设绝对上限，也不引用任何 35 MB 断言。

---

## 7. 云端构建：缓存预热、429 与 PR 阶段可用入口

### 7.1 先看清一件事：这个升级 PR 不会自动触发任何 CI

仓库里 26 个工作流中，只有 3 个带 `pull_request` 触发（逐个核对 `.github/workflows/*.yml`）：

| 工作流 | PR 触发的 paths | 升级 PR 改的文件命中吗 |
| --- | --- | --- |
| `verify-intent-cache-reopen.yml` | `app/src/main/java/com/tabula/v3/data/intent/**`、`app/src/test/.../data/intent/**`、`docs/evidence-2026-12-01/**`、工作流自身 | ❌ |
| `verify-liquid-glass-backdrop.yml` | `app/src/main/java/com/tabula/v3/ui/components/PhysicalLiquidGlass.kt`、`ui/components/liquidglass/**`、`app/src/debug/**`、`app/src/test/.../liquidglass/**`、工作流自身 | ❌ |
| `warm-gradle-cache.yml` | 工作流自身、`tools/run-ci-gradle.sh`、`tools/tests/test_run_ci_gradle.sh` | ❌ |

升级 PR 改的是 `gradle/libs.versions.toml`、`gradle/wrapper/*`、`build.gradle.kts`、`gradlew`、`gradlew.bat`、
（可选）`gradle.properties`，**三个 PR 触发的 paths 一个都不含这些文件**。结论：
**PR 打开后不会自动跑任何构建**，所有验证必须手动 dispatch。

### 7.2 缓存作用域：预热写在哪、谁能读到

GitHub 的缓存按 ref 隔离（[Dependency caching 参考](https://docs.github.com/en/actions/reference/workflows-and-actions/dependency-caching)）：

> Workflow runs can restore caches created in either the current branch or the default branch.
> If a workflow run is triggered for a pull request, it can also restore caches created in the base branch…
> When a cache is created by a workflow run triggered on a pull request, the cache is created for the merge ref
> (`refs/pull/.../merge`)… It cannot be restored by the base branch or other pull requests.

翻译成这次升级的实际含义：

| 预热发生在 | 缓存写入的 ref | 谁能读到 |
| --- | --- | --- |
| `gh workflow run warm-gradle-cache.yml --ref <升级分支>` | `refs/heads/<升级分支>` | **同一分支上的 run**（再次 dispatch 该分支、或 push 到该分支触发的 run） |
| PR 页面上的 run | `refs/pull/N/merge` | 只有这个 PR 的重跑 |
| 合入 master 后的自动预热 | `refs/heads/master` | master 及其所有 PR |

**所以"在分支上手动预热、再跑 PR 检查"这条链是不成立的**——PR run 的 ref 是 merge ref，
读不到 head 分支的缓存。正确顺序是：**预热和依赖它的构建，都必须 dispatch 到同一个分支 ref 上**。

### 7.3 升级分支的正确顺序：先预热成功，再启动依赖它的构建

`warm-gradle-cache.yml` 的实际内容（逐行核对）：`setup-java` 用 `cache: gradle`，
然后跑 `:app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest
:app:compileDebugUnitTestKotlin :app:compileReleaseUnitTestKotlin`，全程走 `tools/run-ci-gradle.sh`。
它没有 `workflow_dispatch` 的输入参数，只有 `--ref` 可选。

#### 7.3.1 拿到"本次"run ID：URL 优先，轮询兜底

**首选：直接读 dispatch 的返回值。** `gh workflow run` 在 github.com 上会拿到
`200 + html_url`，并把 URL 打到 stdout（`cli/cli` v2.102 的 `pkg/cmd/workflow/run/run.go`：
`if response.HtmlURL != "" { fmt.Fprintln(opts.IO.Out, response.HtmlURL) }`，
且该分支不区分 TTY）。所以：

```bash
url=$(gh workflow run warm-gradle-cache.yml --repo ertutio/TabulaV3 --ref "$BR")
RUN_ID=$(sed -n 's#.*/actions/runs/\([0-9][0-9]*\).*#\1#p' <<< "$url" | head -1)
```

`gh 2.102` 还支持 `gh run view` 用的 `--json`，但没有"按 dispatch 返回值取 ID"的开关，
所以 URL 解析就是当前 gh 的确切支持方式。旧 GHE（≤3.20）会回 204 无 body，
此时 `$url` 为空、`$RUN_ID` 也为空——**必须走下面的兜底，不能拿空值去 watch**。

**兜底：dispatch 前记快照，之后有界轮询。** 四个筛选条件缺一不可：

| 条件 | 为什么 |
| --- | --- |
| ID 不在 dispatch 前的快照里 | 排除"上一次的绿灯" |
| `headBranch` = 目标分支 | 排除别的分支上同时跑的同名工作流 |
| `event` = `workflow_dispatch` | 排除 push / pull_request 触发的 run |
| `headSha` = 完整 40 位 HEAD | 排除同一分支上更早提交留下的 run |

选取函数随文档交付，落成文件即可用：

```bash
cat > select_run.py <<'PY'
#!/usr/bin/env python3
"""从一次 gh run list 的 JSON 里选出本次 dispatch 创建的 run。

四条筛选缺一不可：ID 不在 dispatch 前的快照里、event 是 workflow_dispatch、
headBranch 等于目标分支、headSha 等于完整 40 位 HEAD。
输出：唯一命中打印 ID；无命中打印空行（继续轮询）；多条命中打印 AMBIGUOUS:… 并以 3 退出。
"""
import json
import os
import sys

before = {s for s in os.environ.get("BEFORE_IDS", "").split() if s}
branch = os.environ["TARGET_BRANCH"]
sha = os.environ["TARGET_SHA"]

rows = json.load(sys.stdin)
hits = [
    r for r in rows
    if str(r["databaseId"]) not in before
    and r.get("event") == "workflow_dispatch"
    and r.get("headBranch") == branch
    and r.get("headSha") == sha
]
hits.sort(key=lambda r: r["databaseId"])

if len(hits) == 1:
    print(hits[0]["databaseId"])
elif not hits:
    print("")
else:
    print("AMBIGUOUS:" + ",".join(str(r["databaseId"]) for r in hits))
    sys.exit(3)
PY
```

然后 dispatch 与有界轮询：

```bash
set -euo pipefail
REPO=${REPO:?}; WF=${WF:?}; BR=${BR:?}
SHA=$(git rev-parse HEAD)          # 完整 40 位，不用短 SHA
MAX=${MAX:-30}; SLEEP=${SLEEP:-5}

before=$(gh run list --repo "$REPO" --workflow "$WF" --branch "$BR" --limit 100 \
           --json databaseId -q '.[].databaseId' | sort -u || true)

gh workflow run "$WF" --repo "$REPO" --ref "$BR"
RUN_ID=""
for i in $(seq 1 "$MAX"); do
  sleep "$SLEEP"
  RUN_ID=$(gh run list --repo "$REPO" --workflow "$WF" --branch "$BR" \
             --event workflow_dispatch --limit 100 \
             --json databaseId,headSha,headBranch,event \
           | BEFORE_IDS="$before" TARGET_BRANCH="$BR" TARGET_SHA="$SHA" \
             python3 select_run.py)
  [ -n "$RUN_ID" ] && break
done
[ -n "$RUN_ID" ] || { echo "FAIL: 轮询 $MAX 次仍未看到本次 run" >&2; exit 1; }
```

`select_run.py` 的核心判定就是那四条筛选：命中 0 条打空行（继续轮询），命中 1 条打 ID，
**命中多条直接 `exit 3`**（连点两次 dispatch 时不能随便挑一个）。

#### 7.3.2 只有唯一确认之后才 watch

```bash
gh run watch "$RUN_ID" --repo ertutio/TabulaV3 --exit-status
# 非 0 立刻停下：预热没成功时下游只会拿到冷缓存，红的原因会归错
gh workflow run verify-intent-cache-reopen.yml --repo ertutio/TabulaV3 --ref "$BR"
```

`--exit-status` 是 `gh run watch` 的开关（`gh run watch --help`：`--exit-status
Exit with non-zero status if run fails`），没有它 watch 永远返回 0，第 2 步等于没等。

#### 7.3.3 选取逻辑的本地验证

用固定 JSON 夹具喂 `select_run.py`，覆盖"旧绿灯先出现"与"新旧 run 同 SHA"两种坑：

```bash
# 夹具 1：dispatch 前只有两个旧 run（其中一个 workflow_dispatch + success = 旧绿灯）
cat > list_before.json <<'JSON'
[{"databaseId":46600000001,"event":"workflow_dispatch","headBranch":"build/toolchain-105",
  "headSha":"1111111111111111111111111111111111111111","status":"completed","conclusion":"success"},
 {"databaseId":46600000002,"event":"push","headBranch":"build/toolchain-105",
  "headSha":"1111111111111111111111111111111111111111","status":"completed","conclusion":"success"}]
JSON

# 夹具 2：新 run 出现，旧的两个仍在
cat > list_after.json <<'JSON'
[{"databaseId":46700000009,"event":"workflow_dispatch","headBranch":"build/toolchain-105",
  "headSha":"2222222222222222222222222222222222222222","status":"queued","conclusion":""},
 {"databaseId":46600000001,"event":"workflow_dispatch","headBranch":"build/toolchain-105",
  "headSha":"1111111111111111111111111111111111111111","status":"completed","conclusion":"success"},
 {"databaseId":46600000002,"event":"push","headBranch":"build/toolchain-105",
  "headSha":"1111111111111111111111111111111111111111","status":"completed","conclusion":"success"}]
JSON

# 夹具 3：新旧 run 的 headSha 完全相同（同 SHA 重跑），旧的已 success
cat > list_samesha.json <<'JSON'
[{"databaseId":46800000011,"event":"workflow_dispatch","headBranch":"build/toolchain-105",
  "headSha":"2222222222222222222222222222222222222222","status":"queued","conclusion":""},
 {"databaseId":46600000005,"event":"workflow_dispatch","headBranch":"build/toolchain-105",
  "headSha":"2222222222222222222222222222222222222222","status":"completed","conclusion":"success"}]
JSON

SHA=2222222222222222222222222222222222222222
# A：快照 = 夹具 1 里的两个 ID；此刻还没有新 run
BEFORE_IDS="46600000001 46600000002" TARGET_BRANCH=build/toolchain-105 TARGET_SHA=$SHA \
  python3 select_run.py < list_before.json          # 期望：空行
# B：同一快照，新 run 已出现
BEFORE_IDS="46600000001 46600000002" TARGET_BRANCH=build/toolchain-105 TARGET_SHA=$SHA \
  python3 select_run.py < list_after.json           # 期望：46700000009
# C：同 SHA，靠"不在快照里"排除旧的
BEFORE_IDS="46600000005" TARGET_BRANCH=build/toolchain-105 TARGET_SHA=$SHA \
  python3 select_run.py < list_samesha.json         # 期望：46800000011
# C2：快照漏记旧 run 时必须报歧义，不能随便选
BEFORE_IDS="" TARGET_BRANCH=build/toolchain-105 TARGET_SHA=$SHA \
  python3 select_run.py < list_samesha.json         # 期望：AMBIGUOUS:…，exit 3
```

这段是**演示块，不设 `set -e`**：四个断言期望的输出各不相同（其中两个故意非零），
所以整段会以最后一条的退出码 3 结束，这是预期的，不代表脚本有问题。

| 样例 | 夹具 | 期望 | 实测 |
| --- | --- | --- | --- |
| **A** 最初只看到旧绿灯 | 列表里只有 2 个 dispatch 前的 run，无新 run | 空输出，继续轮询 | ✅ 空 + exit 0 |
| **B** 稍后新 run 出现 | 新增 `46700000009`（同分支、同 SHA、`workflow_dispatch`） | 选中它 | ✅ `46700000009` |
| **C** 新旧 run SHA 相同 | 旧 `46600000005`（success）+ 新 `46800000011`（queued），SHA 一致 | 靠"不在快照里"排除旧的，选新的 | ✅ `46800000011` |
| **D** 同 SHA 上有两个新 run | 连点两次 dispatch | 报歧义而非乱选 | ✅ `AMBIGUOUS:46800000020,46800000021`，exit 3 |
| **E** 别的分支有同 SHA 的 run | `headBranch=some/other-branch` | 不抓 | ✅ 空输出 |
| **F** 新 run 始终不出现 | 5 次轮询全是旧列表 | 有界退出 | ✅ `FAIL: 轮询 5 次仍未看到本次 run`，exit 1 |

**下游选谁、不选谁**（这一步很容易选错，逐条核对过）：

| 工作流 | 可 dispatch | 用模拟器 | 含 35 MB 门 | 走 `run-ci-gradle.sh` | 本轮用它吗 |
| --- | --- | --- | --- | --- | --- |
| `warm-gradle-cache.yml` | ✅ | ❌ | ❌ | ✅ | **✅ 预热本身即四条构建入口** |
| `verify-intent-cache-reopen.yml` | ✅ | ❌ | ❌ | ✅ | **✅ 下游构建** |
| `build-test-apk.yml` | ✅ | ❌ | ❌ | ❌（`bash ./gradlew`） | ⚠️ 可用但不建议：绕过了 429 重试 |
| `verify-burst-selection.yml` | ✅ | ✅ | ❌ | ✅ | ❌ 要模拟器，本轮不用 |
| `build-volume-confirmation.yml` | ✅ | ✅ | **✅（第 39 行）** | ✅ | ❌ 见 2.6，不引用 |

`warm-gradle-cache.yml` 的 `warm` job 跑的是
`:app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest
:app:compileDebugUnitTestKotlin :app:compileReleaseUnitTestKotlin`——**它本身就是一次完整的
云端构建**（三种 APK + 两侧单测源码编译），所以"预热成功"已经同时证明了"升级后的构建链能跑通"。
它**不跑单测**，所以 6.1 的 Debug 入口里"单测 failures=0"这一条要靠下游补：
`verify-intent-cache-reopen.yml` 正好跑 `:app:testDebugUnitTest`，且无模拟器、无体积门。
两步合起来才覆盖 6.1 的 Debug 入口。

三个必须注意的点：

1. **`concurrency` 会互相取消。** `warm-gradle-cache.yml` 的组是 `warm-gradle-cache-${{ github.ref }}`、
   `cancel-in-progress: true`；同一分支连开两次预热，后一次会掐掉前一次。所以 7.3.2 的等待不是可选的。
2. **`setup-java` 没有 `restore-keys`。** 源码里写死了
   `// No "restoreKeys" is set, to start with a clear cache after dependency update`，
   缓存键是 `setup-java-<os>-<arch>-gradle-<gradle 文件哈希>`。升级改了
   `gradle/libs.versions.toml` 与 `gradle/wrapper/gradle-wrapper.properties`，
   **哈希必然变**，所以升级后的第一次构建一定是冷缓存——这是设计如此，不是预热失败。
   预热的价值在于"同一升级分支的后续 run 命中"，而不是"升级后的第一次就命中"。
3. **Gradle 发行包走独立的缓存条目**，只按 `**/gradle-wrapper.properties` 哈希
   （`setup-java` 的 `additionalCaches`）。改 wrapper 之后它也会重建一次。

### 7.4 429 时的重试边界

`tools/run-ci-gradle.sh` 的规则（读源码逐条核对）：

- 只认三种主机：`repo.maven.apache.org`、`repo1.maven.org`、`plugins.gradle.org`；
- 只认 `Could not (GET|HEAD) '<host>/…' … Received status code 429 from server` 这一种形态，
  且必须出现在 `* What went wrong:` 段落里；
- 最多重试 2 次，间隔 20s、60s；出现 `FAILURE: Build completed with N failures.` 直接放弃（那是编译/测试失败，不是限流）；
- 用 `set -euo pipefail` + `${PIPESTATUS[@]}`，Gradle 非零码原样传出。

**不覆盖的两处，必须单独处理**：

| 主机 | 何时出现 | 脚本会重试吗 | 怎么办 |
| --- | --- | --- | --- |
| `dl.google.com` | 解析 AGP 8.13.2、`builder`、`aapt2` 等 Google Maven 构件 | ❌ | 重跑该 job；或重跑 7.3 的预热（预热本身也走同一个脚本，同样不重试 Google 主机） |
| `services.gradle.org` | 5.1 节 `bash gradlew wrapper` 之后第一次下载 8.13 发行包 | ❌（这一步不经过 `run-ci-gradle.sh`） | 重跑该步；`networkTimeout=10000`（10 秒）偏短，网络慢时会先失败 |

Robolectric 的 `android-all` 走 `bash tools/prefetch-robolectric-jar.sh`，脚本自带
"失败只 warning、以 Gradle 结果为准"的契约，不要改成硬断言（`verify-ci-prefetch.yml` 专门守这条）。

### 7.5 报告里要写的东西

按 `AGENTS.md` 的要求，限流相关的执行报告需要包含：Actions run 链接、失败的 job 与 step、
首次 429 的主机与依赖、实际 Gradle 命令、日志中出现的重试次数。另外，本轮新增两条必须写：

- 预热 run 的 id 与结论（证明下游用的是暖缓存而不是冷缓存）；
- 下游构建 run 的 `--ref`，与预热一致（否则缓存读不到，红的归因就错了）。

---

## 8. 取证方法（可复现）

**各 AGP 自带的 R8 版本**（1.3 节那张表的来源）：

```bash
v=8.13.2
curl -sLo /tmp/b.jar "https://dl.google.com/dl/android/maven2/com/android/tools/build/builder/$v/builder-$v.jar"
python3 - /tmp/b.jar <<'PY'
import re, sys, zipfile
d = zipfile.ZipFile(sys.argv[1]).read('com/android/tools/r8/Version.class')
print(sorted({m.decode() for m in re.findall(rb'\b\d+\.\d+\.\d+\b', d)}))
PY
# 期望输出：['8.13.19']
```

同一个 jar 里 `com/android/tools/r8/D8.class` 与 `com/android/tools/r8/R8.class` 并存，
这证明覆盖 `com.android.tools:r8` 会同时换掉 dexer 与 shrinker。

**Gradle 发行包校验和**：

```bash
curl -s https://services.gradle.org/distributions/gradle-8.13-bin.zip.sha256
# 20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78
```

**Kotlin 2.3.10 的插件坐标可解析**（三处都应为 200）：

```bash
for u in \
  https://repo1.maven.org/maven2/org/jetbrains/kotlin/kotlin-gradle-plugin/2.3.10/kotlin-gradle-plugin-2.3.10.pom \
  https://repo1.maven.org/maven2/org/jetbrains/kotlin/android/org.jetbrains.kotlin.android.gradle.plugin/2.3.10/org.jetbrains.kotlin.android.gradle.plugin-2.3.10.pom \
  https://repo1.maven.org/maven2/org/jetbrains/kotlin/plugin/compose/org.jetbrains.kotlin.plugin.compose.gradle.plugin/2.3.10/org.jetbrains.kotlin.plugin.compose.gradle.plugin-2.3.10.pom ; do
  printf '%s ' "$(curl -s -o /dev/null -w '%{http_code}' "$u")"; echo "$u"
done
```

**仓库侧版本事实**（一次性看全）：

```bash
git show origin/master:gradle/libs.versions.toml | sed -n '1,16p'
git show origin/master:gradle/wrapper/gradle-wrapper.properties
git show origin/master:build.gradle.kts
git show origin/master:app/build.gradle.kts | sed -n '9,24p;41,46p;76,92p'
git show origin/master:gradle.properties | sed -n '1,15p'
git ls-files -s gradlew gradlew.bat
```

---

## 9. 明确不在本任务内

| 项 | 归属 |
| --- | --- |
| Compose BOM `2024.12.01` → 新版、Material3 / Foundation / animation 跟进 | Compose UI 任务 |
| Coil `2.7.0` → 2.8.x | 图片加载任务 |
| Media3 `1.5.1` | 播放任务（顺带记录：该版本在 `libs.versions.toml:11,51-52` 有声明，但 `app/src` 下无任何 `androidx.media3` 引用，属未使用声明，不在本轮处理） |
| Tesseract4Android `4.8.0` / tessdata | OCR 引擎任务 |
| Kotlin 2.3.10 → 2.3.20+ | 独立任务；本轮只到 2.3.10（2.4 节） |
| `compileSdk` 36 → 36.1 / 37 | 本轮只换余量，不消费余量 |
| 2.6 节的历史 35 MB 门禁 | 按 2.6 的统一口径：本计划不引用它们，因此不在本轮修改范围 |

---

## 10. 待复审确认的两点

1. **第 2.2 节的解读**：把 "AGP 8.9 最大 API 35" 与 "API 36 最低 AGP 8.9.1" 读成"补丁级 backport"，
   据此判定现行组合合规但零余量。如果复审认为该按字面取交集（即 8.9 系列对 36 不予支持），
   那现行组合就是**不合规**，本候选从"卫生性升级"变成"必要修复"，优先级要上调。
2. **第 2.6 节的历史 35 MB 门禁**：按该节的统一口径，升级 PR 既不引用也不修改这四个工作流；
   只有当某次验收确实要拿它们之一当门禁时，才需要在同一 PR 里先按 `737035bf` 的口径改掉那条断言。
