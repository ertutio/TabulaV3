# 构建工具链升级候选（关联 #105）

盘点基线：`origin/master` = `759277b9`（2026-12-01）。核对此文档时远端已到 `beadc1f9`（#127 只新增
`benchmark/results/offline-ocr-124/**`），`gradle/`、`build.gradle.kts`、`app/build.gradle.kts`、
`settings.gradle.kts`、`gradle.properties` 在 `759277b9..beadc1f9` 区间**无任何变化**，版本事实不受影响。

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

### 2.6 既有红灯：35 MB 体积门（与工具链无关，但会污染升级信号）

run 46453471739 的 `Verify release identity and shrinking` 步骤失败。按该 run 的日志，badging 已经打出
`package: name='com.tabula.v3' versionCode='6' versionName='3.4'`，之后才报 exit 1；仓库自己在
`737035bf`（2026-11-27）的提交说明里把这一步的失败点写清楚了：
`test -s app/build/outputs/mapping/release/mapping.txt` 是**通过**的（213,509,068 B），
挂在 `test "$(stat -c %s "$APK")" -lt 35000000`——**35 MB 是 OCR native 落地之前的旧基线**。

`737035bf` 只修了 `verify-liquid-glass-backdrop.yml` 一个文件，把体积门换成"native 库集合 + 4 ABI + 70 MB 粗上限"。
另外四个工作流仍留着裸的 35 MB 断言：

| 工作流 | 行 | 现状 |
| --- | --- | --- |
| `build-photo-sharing.yml` | 44 | 未修 |
| `build-recycle-bin-consistency.yml` | 38 | 未修 |
| `build-volume-confirmation.yml` | 39 | 未修（就是 46453471739 那次） |
| `publish-release.yml` | 105 | 未修（正式发布门禁） |

**这四条与工具链无关，但在升级 PR 之前必须先处理**：否则升级 PR 的 R8 Release 门禁红，
你无法区分是 AGP 变了还是旧断言在响。这条不在本 PR 范围内，只是必须让下一位执行者知道。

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
合入 master 后会自己重新预热缓存（PR 阶段不会，见第 7 节）。

### 3.5 回退

回退的目标是**把文件恢复到升级前**，不是"用新版本再生成一遍"。重新生成会再写一次模板，
可能引入与升级无关的差异（例如再换一次 `gradlew` 的注释块），让 revert 的 diff 说不清。

```bash
# 已合入：先 revert 升级提交，再按升级前的提交恢复四个 wrapper 文件与两个 catalog 行
git revert --no-edit <upgrade-commit>
git checkout <upgrade-commit>^ -- \
  gradle/wrapper/gradle-wrapper.properties \
  gradle/wrapper/gradle-wrapper.jar \
  gradlew gradlew.bat \
  gradle/libs.versions.toml build.gradle.kts
git diff --stat <upgrade-commit>^ -- gradle/ gradlew gradlew.bat build.gradle.kts
# 期望：无输出（文件与升级前逐字节一致）
```

- 只想退 AGP 不退 Gradle：AGP 退回 8.9.1 时**要恢复 R8 覆盖行**，否则 R8 会掉回 8.9.32，
  Kotlin 2.3 的元数据警告会重新出现。Kotlin 2.3.10 可以留着（AGP 8.2.2 起都在范围内）。
- 未合入：删分支即可；本 PR 未改任何版本文件，无需回退。

---

## 4. 兼容矩阵

### 4.1 现行组合（`759277b9`）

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
| **R8 Release** | `:app:testReleaseUnitTest :app:assembleRelease` | `app-release-unsigned.apk`（无签名 env）/ `app-release.apk`（注入 `TABULA_KEYSTORE_FILE`）；`app/build/outputs/mapping/release/mapping.txt` | mapping 非空、`# compiler_version:` 为 8.13.19、非 debuggable、有签名时 `apksigner verify` 通过；`minifyReleaseWithR8` 实际执行过一次（6.2）。**体积按 2.6 处理，不要用裸 35 MB 断言** |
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
**"到底哪个 R8 跑了"的权威证据**，比 classpath 推断可靠：

```bash
set -euo pipefail

# 强制真正执行，避免 FROM-CACHE / UP-TO-DATE 冒充验收
bash tools/run-ci-gradle.sh --no-daemon --stacktrace :app:minifyReleaseWithR8 --rerun 2>&1 | tee /tmp/r8.log
# 注意：这里不用 `|| true`；run-ci-gradle.sh 内部 set -euo pipefail + PIPESTATUS，
# Gradle 失败会以非零码传出，tee 不会掩盖它。
# 若单独跑该任务因缺少上游输入而失败，退回整条链：把 `:app:minifyReleaseWithR8 --rerun`
# 换成 `:app:assembleRelease --rerun-tasks`，其余判据不变。

LOG=/tmp/r8.log
MAP=app/build/outputs/mapping/release/mapping.txt

# c1. 任务行必须出现，且必须是"实际执行"形态
grep -E '^> Task :app:minifyReleaseWithR8' "$LOG"

# c2. 不得是被缓存/跳过形态（不用 `$` 锚定行尾，避免 CRLF 输出让判据假绿/假红）
if grep -qE '^> Task :app:minifyReleaseWithR8 (FROM-CACHE|UP-TO-DATE|NO-SOURCE)' "$LOG"; then
  echo 'FAIL: R8 did not actually execute (cached or up to date)' >&2
  exit 1
fi

# c3. 实际加载的 R8 版本（来自 R8 自己写的 mapping 头）
grep -E '^# compiler_version: ' "$MAP"
grep -qE '^# compiler_version: 8\.13\.19' "$MAP"

# c4. 覆盖行删除后仍要有 R8 产物
test -s "$MAP"
```

**如何从原始日志区分三种状态**（这是 c2 那条判据的依据）：

| 日志行 | 含义 | 能不能算"R8 跑过" |
| --- | --- | --- |
| `> Task :app:minifyReleaseWithR8` | 本次真实执行 | ✅ |
| `> Task :app:minifyReleaseWithR8 FROM-CACHE` | 从 build cache 恢复产物（`gradle.properties:4` 开了 `org.gradle.caching=true`） | ❌ 只能说明缓存里有产物 |
| `> Task :app:minifyReleaseWithR8 UP-TO-DATE` | 输入未变，跳过 | ❌ |
| `> Task :app:minifyReleaseWithR8 NO-SOURCE` | 无输入（`isMinifyEnabled = true` 时不该出现） | ❌ 异常 |

`--rerun` 是 Gradle 的内置任务选项，只重跑命令行上点名的任务（Gradle 用户手册
"Forcing tasks to execute"：`--rerun-tasks` 强制整个依赖图，`--rerun` 只针对指定任务）；
本仓库当前没有任何工作流用过这两个开关，所以引入时不会与既有配置冲突。

**失败必须能传到 CI**：`tools/run-ci-gradle.sh` 的 `set -euo pipefail` + `${PIPESTATUS[@]}`
保证 Gradle 非零码原样退出；在它后面接 `| grep` 时，shell 也要开 `pipefail`，
否则 grep 的退出码会顶替 Gradle 的。上述脚本每段都以 `set -euo pipefail` 开头，就是为了这个。

### 6.3 性能验收绑定到候选提交

`performance-baseline.yml` 的 dispatch 输入名是 `baseline_commit` / `candidate_commit` / `emulator_build`
（都是可选字符串，默认空）。`build_targets.py` 读 `BASE_COMMIT` / `CANDIDATE_COMMIT`，
要求 **40 位小写十六进制**，本地没有该对象时自动 `git fetch origin <sha>`，
然后 `git worktree add --detach` 到该提交构建。

```bash
# 升级前 master（不含升级改动）与升级分支 HEAD（含升级改动），都必须是完整 40 位 SHA
BASE=$(git rev-parse origin/master)                 # 例：beadc1f9...
CAND=$(git rev-parse HEAD)                          # 例：<upgrade-commit>

gh workflow run performance-baseline.yml \
  --repo ertutio/TabulaV3 \
  --ref <升级分支名或 master> \
  -f baseline_commit="$BASE" \
  -f candidate_commit="$CAND" \
  -f emulator_build=16740729
```

`emulator_build=16740729` 是冻结基线用的模拟器 build（见 `benchmark/results/aa-2026-11-13/README.md`），
写死它才能与既有数字同机比较。注意 `push` 触发只匹配 `perf/emulator-baseline-v1` 分支 + `benchmark/**` 路径，
**升级分支只能用 `workflow_dispatch`**；同一 ref 的两次 dispatch 会被 `concurrency` 的
`cancel-in-progress` 互相取消。

**验收时必须核对的东西**（缺一条都不能记通过）：

| 检查 | 怎么查 | 通过条件 |
| --- | --- | --- |
| 候选产物存在 | `gh run download <run-id> -n TabulaPerf-v1-build` | `build-artifacts/candidate/build.json` 存在 |
| 候选 SHA 对得上 | `python -c "import json;print(json.load(open('build-artifacts/candidate/build.json'))['sourceCommit'])"` | 等于 `$CAND` |
| 候选源码树对得上 | 同一文件里的 `sourceTree` | 等于 `git rev-parse "$CAND^{tree}"` |
| 基线 SHA 对得上 | `build-artifacts/baseline/build.json` 的 `sourceCommit` | 等于 `$BASE` |
| APK 摘要自洽 | `run_session.py` 会断言 `appSHA256` / `testSHA256` | 不匹配时脚本直接抛错 |
| 设备测试真的跑了 | 单会话产物 `TabulaPerf-v1-session-a` 解包后是 `session-a/candidate/instrumentation.txt`（`report` job 用 `merge-multiple` 落到 `out/session-a/...`） | 含 `OK (7 tests)`，且不含 `FAILURES!!!` / `INSTRUMENTATION_FAILED` |
| 报告采纳了候选 | `report/baseline.json` 的 `sources.candidate.build.sourceCommit` | 等于 `$CAND`，且 `valid: true` |
| run 链接 | 报告或 PR 评论 | 贴 build / measure A / measure B / report 四个 job 的 run |

**不能算通过的情形**（要写进实施 PR 的报告，别含糊）：

- 只完成"编译 + 安装"：`run_session.py` 对 `OK (7 tests)` 是硬断言，7 条用例少一条就抛
  `RuntimeError: Benchmark instrumentation did not pass all 7 cases`；
- 只有 `build-artifacts/` 没有 `out/`：`report.py` 要求两个会话都有 `baseline`，
  且 `set(rounds['a']) == set(rounds['b'])`，缺候选会被拒；
- `sourceCommit` 与 `$CAND` 不符（例如拿 master 的 HEAD 顶替）；
- 两次会话用了不同 APK（`report.py` 会抛 "Both sessions must use the exact same APKs"）。

**与 4.0.1 预览版基线的关系**：`9904af78905a10e857cf286e3d3cca9aadccc081`（tag `V4.0.1-preview`，
在 `release/v4.0.1-preview` 上，**不是 master 的祖先**）是产品版本口径的预览基线；
`benchmark/protocol-v1.json` 里冻结的 `baselineCommit` 是 `474129ed…`（协议口径的固定基线）。
本轮的候选验收是**"升级前 master SHA ↔ 升级后 SHA"的配对测量**，既不替换 4.0.1 预览基线，
也不改写 `protocol-v1.json` 的 `baselineCommit`。

### 6.4 已知坑（都是实测到的，不是推测）

1. **R8 Release 门禁有四个工作流还是红的，原因与工具链无关**（见 2.6）。
   升级 PR 要么先单独修这四处，要么在报告里明确区分"旧断言红"与"升级引入的红"。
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
- 6.3 的候选绑定检查全部通过，PR 里贴出 run 链接与 `sourceCommit`；
- `git diff --stat` 只含 7 个文件：`gradle/wrapper/gradle-wrapper.properties`、
  `gradle/wrapper/gradle-wrapper.jar`、`gradlew`、`gradlew.bat`、`gradle/libs.versions.toml`、
  `build.gradle.kts`，可选加 `gradle.properties`；
- `git diff origin/master -- app/src` 为空；
- Release APK 体积相对升级前的同一 `-P` 组合变化在 1% 内（超出则说明 R8 行为变了，要单独查）。

---

## 7. PR 阶段的 Maven 429 处理路径

### 7.1 `warm-gradle-cache.yml` 到底什么时候跑

| 触发 | 条件 | 对本升级 PR 是否生效 |
| --- | --- | --- |
| `push` → `master` | paths 含 `**/*.gradle*`、`**/gradle-wrapper.properties`、`gradle/*.versions.toml`、`**/versions.properties`、`.github/workflows/warm-gradle-cache.yml`、`tools/run-ci-gradle.sh`、`tools/tests/test_run_ci_gradle.sh`、`buildSrc/**` | **合入 master 后**才触发 |
| `pull_request` → `master` | paths **只有** `.github/workflows/warm-gradle-cache.yml`、`tools/run-ci-gradle.sh`、`tools/tests/test_run_ci_gradle.sh` | **不触发**：升级 PR 改的是 `gradle/libs.versions.toml` 与 `gradle/wrapper/gradle-wrapper.properties`，不在 PR 的 paths 里 |
| `workflow_dispatch` | 任意分支 | ✅ 这是 PR 阶段唯一可用的预热入口 |

结论：**PR 阶段不会自动预热缓存**；`gradle/*.versions.toml` 只在合入 master 后命中 `push` paths。
所以 PR 执行者遇到冷缓存是正常的，要自己动手。

### 7.2 PR 阶段可以直接照做的三步

```bash
set -euo pipefail

# 1) 先自检重试逻辑本身（秒级，不联网）。期望 exit 0
bash tools/tests/test_run_ci_gradle.sh

# 2) 手动预热：在该分支上跑一次与 master 相同的五条任务，把依赖灌进 setup-java 的 gradle 缓存
gh workflow run warm-gradle-cache.yml --repo ertutio/TabulaV3 --ref <升级分支名>

# 3) 之后再跑构建入口，全部走重试包装脚本
bash tools/run-ci-gradle.sh --no-daemon --stacktrace \
  :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
```

### 7.3 重试脚本覆盖什么、不覆盖什么

`tools/run-ci-gradle.sh` 的规则（读源码逐条核对）：

- 只认三种主机：`repo.maven.apache.org`、`repo1.maven.org`、`plugins.gradle.org`；
- 只认 `Could not (GET|HEAD) '<host>/…' … Received status code 429 from server` 这一种形态，
  且必须出现在 `* What went wrong:` 段落里；
- 最多重试 2 次，间隔 20s、60s；出现 `FAILURE: Build completed with N failures.` 直接放弃（那是编译/测试失败，不是限流）；
- 用 `set -euo pipefail` + `${PIPESTATUS[@]}`，Gradle 非零码原样传出。

**不覆盖的两处，必须单独处理**：

| 主机 | 何时出现 | 脚本会重试吗 | 怎么办 |
| --- | --- | --- | --- |
| `dl.google.com` | 解析 AGP 8.13.2、`builder`、`aapt2` 等 Google Maven 构件 | ❌ | 重跑 job；或先 dispatch `warm-gradle-cache.yml` 把 Google 依赖预热进缓存 |
| `services.gradle.org` | 第 5.1 节 `bash gradlew wrapper` 之后，第一次下载 8.13 发行包 | ❌（且这一步不经过 `run-ci-gradle.sh`） | 重跑该步；`networkTimeout=10000`（10 秒）偏短，网络慢时会先失败 |

Robolectric 的 `android-all` 走 `bash tools/prefetch-robolectric-jar.sh`，脚本自带
"失败只 warning、以 Gradle 结果为准"的契约，不要改成硬断言（仓库里
`verify-ci-prefetch.yml` 专门守这条）。

### 7.4 报告里要写的东西

按 `AGENTS.md` 的要求，限流相关的执行报告需要包含：Actions run 链接、失败的 job 与 step、
首次 429 的主机与依赖、实际 Gradle 命令、日志中出现的重试次数。多条分支同时冷缓存时，
先看默认分支的预热记录，必要时在 `master` 手动 dispatch 一次再重跑。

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
| 2.6 节的四个 35 MB 体积门 | 建议先单独修；不在本计划范围内 |

---

## 10. 待复审确认的两点

1. **第 2.2 节的解读**：把 "AGP 8.9 最大 API 35" 与 "API 36 最低 AGP 8.9.1" 读成"补丁级 backport"，
   据此判定现行组合合规但零余量。如果复审认为该按字面取交集（即 8.9 系列对 36 不予支持），
   那现行组合就是**不合规**，本候选从"卫生性升级"变成"必要修复"，优先级要上调。
2. **第 2.6 节的既有红灯**：四个工作流里的裸 35 MB 体积断言要不要在升级前先单独修掉。
   若同意先修，升级 PR 的 R8 Release 门禁才有区分度；若留到后面，实施 PR 的报告必须显式标注
   "本次红是旧断言，不是升级引入"。
