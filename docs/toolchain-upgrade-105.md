# 构建工具链升级候选（关联 #105）

基线：`origin/master` = `759277b9`（2026-12-01）。本文件只做**盘点与选型**，不改任何版本文件。

目的：让下一位执行者不必重新核对官方表，直接按第 5 节的指令做一次范围明确、可回退的
Gradle / AGP 升级 PR。

**结论先行**

| 项 | 结论 |
| --- | --- |
| 现行组合是否在官方范围内 | **是**。Gradle 8.11.1 / AGP 8.9.1 / Kotlin 2.3.0 / JDK 17 / compileSdk 36 逐项落在官方表内 |
| 那为什么还要动 | 现行组合有两处结构性偏离：① `compileSdk 36` 恰好压在 AGP 的官方下限（8.9.1），零余量；② D8/R8 靠 `buildscript` 里一行手写覆盖（8.13.19）盖住 AGP 8.9.1 自带的 8.9.32，这行没人管就会随 AGP 漂移 |
| 唯一候选 | **Gradle 8.11.1 → 8.13、AGP 8.9.1 → 8.13.2、删除 R8 覆盖行**。Kotlin、JDK、compileSdk、全部依赖不动 |
| 为什么是它 | 升到 8.13.2 后 R8 原生就是 8.13.19（Kotlin 2.3 要求的那个版本），覆盖行可以整块删掉；同时换回 `compileSdk 36.1` 的余量。三处改动，一处逻辑删除，零 API 变更 |
| 回退 | 单 commit revert + `./gradlew wrapper --gradle-version 8.11.1` 重生成 wrapper jar |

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

复现方式见第 7 节。这张表是"升到 8.13.2 就能删覆盖行"这条判断的唯一依据。

**覆盖行是怎么生效的（本轮实测，值得单独说清楚）**：`builder-8.9.1.jar` 把 R8 的类**重打包进自己的 jar**
（`com/android/tools/r8/R8.class` 就在里面），并没有以 Maven 依赖的形式声明 `com.android.tools:r8`。
所以 `build.gradle.kts:9` 那一行不是"版本仲裁获胜"，而是**往 buildscript classpath 前面塞了一个同包名的 jar，
靠类路径顺序盖住 builder 里的副本**。`./gradlew buildEnvironment` 的输出印证了顺序：

```
classpath
+--- com.android.tools:r8:8.13.19          <-- 排第一
+--- com.android.application:com.android.application.gradle.plugin:8.9.1
     \--- com.android.tools.build:gradle:8.9.1
          ...
```

含义有两层：
1. 删掉这行，R8 **一定**回到 8.9.32，不会有别的机制兜底；
2. 这种"同包名覆盖"没有任何版本约束保护——`r8:8.13.19` 与 `builder:8.9.1` 谁先谁后由声明顺序决定，
   将来谁在这个 `buildscript` 块里加一行就可能把顺序打乱。这正是"应该把它变成结构保证"的论据。


---

## 2. 官方核对：当前组合 vs 官方范围

### 2.1 逐项判定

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

### 2.3 第 7 行：AGP 上限的两张表写法不一致

- Google 的表写 **"8.2.2–8.13"**（未写补丁位）；
- Kotlin 的表写 **"8.2.2–8.13.0"**（写了补丁位）。

对候选版本 AGP **8.13.2** 来说，按 Google 的写法在范围内，按 Kotlin 的字面写法超了 2 个补丁。
Kotlin 官方原文（[Configure a Gradle project](https://kotlinlang.org/docs/gradle-configure-project.html)）：
"You can also use Gradle and AGP versions up to the latest releases, but if you do, keep in mind that you might
encounter deprecation warnings or some new features might not work."
这条差异是本候选**唯一需要接受的风险**，第 3.3 节给了处置规则。

### 2.4 "仓库曾经构建成功" ≠ "官方声明支持"

分开记，不要互相顶替：

| 证据类型 | 具体证据 | 能证明什么 | 不能证明什么 |
| --- | --- | --- | --- |
| 官方声明 | 2.1 节 10 行 | 组合在设计上被支持 | 不保证本仓库的用法（配置缓存、R8 覆盖、benchmark overlay）没坑 |
| 仓库构建成功 | run [46453471739](https://github.com/ertutio/TabulaV3/actions/runs/46453471739)（`9863acf`，2026-11-30）：构建步骤 `:app:testReleaseUnitTest :app:assembleRelease :app:assembleDebug :app:assembleDebugAndroidTest` → **BUILD SUCCESSFUL**（4m50s），`:app:minifyReleaseWithR8` 实际执行，日志中 `parsing kotlin metadata` 出现 **0** 次。**该 run 整体是 failure，但红在后面那条旧体积断言上**（见 2.5） | 现行组合在本仓库真的能跑通 R8 Release | 不证明覆盖行是"官方推荐做法"；也不证明换 AGP 后仍然绿 |
| 仓库构建成功 | run [46675848242](https://github.com/ertutio/TabulaV3/actions/runs/46675848242)（`541694b`，2026-12-01）：两次 `:app:assembleRelease`（通用 + `-Ptabula.abiFilters=arm64-v8a`）均 success，R8 任务 `FROM-CACHE` / `UP-TO-DATE`；`device-smoke` job 也 success | 覆盖行在当前 AGP 上稳定生效 | 同上 |
| 仓库构建成功 | run [46675885113](https://github.com/ertutio/TabulaV3/actions/runs/46675885113)（`0704ecd`）：`:app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest :app:compileDebugUnitTestKotlin :app:compileReleaseUnitTestKotlin` 全绿 | 四条构建入口都在现组合下可用 | 不含设备测试与性能基线 |

### 2.5 既有红灯：35 MB 体积门（与工具链无关，但会污染升级信号）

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
| Gradle | 8.11.1 | **8.13** | 改 wrapper + 重生成 wrapper jar + 钉 sha256 |
| AGP | 8.9.1 | **8.13.2** | 改 catalog 一行 |
| D8 / R8 | 8.13.19（覆盖） | **8.13.19（AGP 自带）** | 删除 `buildscript` 整块 |
| Kotlin / compose 插件 | 2.3.0 | 2.3.0 | 不动 |
| JDK | 17 | 17 | 不动 |
| compileSdk / targetSdk / minSdk | 36 / 36 / 31 | 同 | 不动 |
| Compose BOM、Coil、Media3、OCR | — | 同 | 不动（各自任务） |

### 3.2 为什么先动这一组

1. **它是唯一能"做减法"的升级。** 仓库里唯一一处手写的工具链覆盖就是 R8 那行；
   AGP 8.13.2 原生自带 8.13.19，升上去之后这行可以从"必须维护"变成"不存在"。
   其他任何升级方向（Kotlin、Compose、Coil…）都是加变量。
2. **它同时换回 compileSdk 余量。** 8.13 支持到 API 36.1，现行 8.9.1 只能到 36 且是补丁级 backport（2.2 节）。
3. **它不碰应用代码。** 改动全部落在构建配置；`app/src`、资源、R8 规则、签名配置一字不动，
   所以性能基线的"源码树哈希不变"这条前置条件自动成立。
4. **代价可量化。** 三处改动，其中一处是纯删除，没有 AGP DSL 迁移
   （仓库没有用 `applicationVariants` / `finalizeDsl` / `androidComponents`，见第 6.4 节）。

### 3.3 哪些必须一起动

**必须同一次改完**（拆开必然有一半是坏的）：

- Gradle 与 AGP：AGP 8.11 起最低 Gradle 就是 **8.13**，AGP 8.13.2 配 Gradle 8.11.1 直接不满足官方下限。
- AGP 与 R8 覆盖行：删覆盖行的前提是 AGP 自带 8.13.19，只有 8.13.2 满足。

**默认不动，只允许按下面这条规则动一次**：

- Kotlin 2.3.0 → 2.3.10：**仅当** CI 明确报 KGP 与 AGP 8.13.2 不兼容（例如
  `The Android Gradle plugin version X is not supported by the Kotlin Gradle plugin`）时才提。
  此时 compose 插件靠 `version.ref = "kotlin"` 自动跟随，不需要第二处修改。
  除此之外任何 Kotlin 版本变动都超出本候选范围。

### 3.4 涉及的文件

| 文件 | 改法 |
| --- | --- |
| `gradle/wrapper/gradle-wrapper.properties:3` | `gradle-8.11.1-bin.zip` → `gradle-8.13-bin.zip`；新增 `distributionSha256Sum` |
| `gradle/wrapper/gradle-wrapper.jar` | 用 `./gradlew wrapper` 重生成（不要手改二进制） |
| `gradle/libs.versions.toml:3` | `agp = "8.9.1"` → `agp = "8.13.2"` |
| `build.gradle.kts:2-11` | 删除整个 `buildscript { … }` 块 |
| `gradle.properties:15`（可选） | 删掉 `org.gradle.unsafe.configuration-cache=true`——8.13 仍认这个旧名且不告警，但已被标记为将来移除（[升级指南](https://docs.gradle.org/8.13/userguide/upgrading_version_8.html)）。与升级无因果关系，可单独决定 |

**不需要改**：任何 `.github/workflows/*`。没有工作流固定 Gradle 版本，也没有固定 AGP；
`warm-gradle-cache.yml` 的 `paths` 已包含 `**/*.gradle*` 与 `gradle/*.versions.toml`，
合入后会自己重新预热缓存。

### 3.5 回退

- 未合入：删分支即可。
- 已合入：`git revert <sha>`，然后 **必须** 再跑一次
  `./gradlew wrapper --gradle-version 8.11.1 --distribution-type bin`，
  否则 `gradle-wrapper.jar` 还停在新版本上，`distributionUrl` 与 jar 会不一致。
- 只想退 AGP 不退 Gradle：AGP 退回 8.9.1 时**要恢复 R8 覆盖行**，否则 R8 会掉回 8.9.32，
  Kotlin 2.3 的元数据警告会重新出现。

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
| Kotlin / compose 插件 | 2.3.0 / 2.3.0 | AGP 8.2.2–8.13 | 合规 |
| JDK | 17（CI temurin） | 17–17 | 合规 |
| Build Tools | 35.0.0（CI 装） | ≥35.0.0 | 合规 |
| compileSdk / targetSdk | 36 / 36 | 36 需 AGP ≥8.9.1 | 合规 |
| jvmTarget | 17 | 与 JDK 17 一致 | 合规 |

### 4.2 候选组合

| 组件 | 值 | 官方约束 | 位置 |
| --- | --- | --- | --- |
| Gradle | 8.13 | AGP 8.13 要求 ≥8.13 | 压线（但 8.13 是该行唯一要求） |
| AGP | 8.13.2 | API 36 要求 ≥8.9.1；上限 36.1 | **有余量** |
| D8 / R8 | 8.13.19（自带） | Kotlin 2.3 要求 8.13.19 | **精确命中，无需覆盖** |
| Kotlin / compose 插件 | 2.3.0 / 2.3.0 | Google 表：8.2.2–8.13 ✅；Kotlin 表：8.2.2–8.13.0 ⚠️ 超 2 补丁 | 唯一风险点 |
| JDK | 17 | 17–17 | 合规 |
| Build Tools | 35.0.0 | ≥35.0.0 | 合规 |
| compileSdk | 36 | 36 需 ≥8.9.1 | 合规 |
| jvmTarget | 17 | 一致 | 合规 |

一句话读法：**候选把 4.1 里三处"压线 / 人工维持"换成"有余量 / 结构保证"，代价是 Kotlin 表上的 2 个补丁位超出。**

---

## 5. 可复制的实施指令

在干净仓库根目录执行。前置：JDK 17、`ANDROID_HOME` 已指向装了 `platforms;android-36` 与 `build-tools;35.0.0` 的 SDK。

```bash
set -euo pipefail

# 0) 从最新 master 开分支
git fetch origin master
git switch -c build/toolchain-gradle813-agp8132-105 origin/master

# 1) Gradle 8.11.1 -> 8.13（跑两次：第一次改 URL，第二次用新版本重生成 wrapper jar）
sed -i 's|gradle-8.11.1-bin.zip|gradle-8.13-bin.zip|' gradle/wrapper/gradle-wrapper.properties
./gradlew wrapper --gradle-version 8.13 --distribution-type bin
./gradlew wrapper --gradle-version 8.13 --distribution-type bin

# 2) 钉住发行包校验和（官方值，取自 services.gradle.org），插在 distributionUrl 下一行
sed -i '/^distributionUrl=/a distributionSha256Sum=20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78' \
  gradle/wrapper/gradle-wrapper.properties
grep -n 'distributionUrl\|distributionSha256Sum' gradle/wrapper/gradle-wrapper.properties

# 3) AGP 8.9.1 -> 8.13.2
sed -i 's/^agp = "8.9.1"$/agp = "8.13.2"/' gradle/libs.versions.toml
grep -n '^agp = ' gradle/libs.versions.toml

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

# 5) 四个入口（与 CI 同参数）
bash tools/run-ci-gradle.sh --no-daemon --stacktrace \
  :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
bash tools/run-ci-gradle.sh --no-daemon --stacktrace \
  :app:compileDebugUnitTestKotlin :app:compileReleaseUnitTestKotlin
bash tools/run-ci-gradle.sh --no-daemon --stacktrace \
  :app:testReleaseUnitTest :app:assembleRelease

# 6) 确认覆盖行真的没了：buildEnvironment 里不应再出现独立的 com.android.tools:r8
bash tools/run-ci-gradle.sh --no-daemon -q buildEnvironment \
  | grep -E 'com\.android\.tools(:|\.build:)(r8|builder)' || true

# 7) R8 产物检查（注意：不要用裸 35 MB 体积断言，见 6.2 第 1 条）
APK=app/build/outputs/apk/release/app-release-unsigned.apk
test -s app/build/outputs/mapping/release/mapping.txt
test "$(stat -c %s "$APK")" -lt 70000000            # 粗上限，只兜误打包大资源
"$ANDROID_HOME/build-tools/35.0.0/aapt" dump badging "$APK" | grep -F "package: name='com.tabula.v3'"
"$ANDROID_HOME/build-tools/35.0.0/aapt" dump badging "$APK" | grep -q '^application-debuggable' \
  && { echo "debuggable!"; exit 1; } || true
python3 - "$APK" <<'PY'                             # native 库集合与 4 ABI，同 737035bf 的判据
import sys, zipfile
want = {"libandroidx.graphics.path.so", "libjpeg.so", "libleptonica.so", "libpngx.so", "libtesseract.so"}
names = [n for n in zipfile.ZipFile(sys.argv[1]).namelist() if n.startswith("lib/") and n.endswith(".so")]
libs = {n.rsplit("/", 1)[1] for n in names}
abis = {n.split("/")[1] for n in names}
print("native ok:", sorted(libs), "abis:", sorted(abis))
assert libs == want, libs ^ want
assert len(abis) == 4, abis
PY
```

回退：

```bash
git revert --no-edit <commit>
./gradlew wrapper --gradle-version 8.11.1 --distribution-type bin
# 只退 AGP 时：把 classpath("com.android.tools:r8:8.13.19") 那一行加回去
```

---

## 6. 后续实施 PR 要跑的验收入口

### 6.1 四个入口

| 入口 | 命令 / 工作流 | 产物 | 判据 |
| --- | --- | --- | --- |
| **Debug** | `:app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest`（`verify-*.yml` 的通用形态） | `app/build/outputs/apk/debug/app-debug.apk`、`…/androidTest/debug/app-debug-androidTest.apk` | 单测 failures=0、errors=0；两个 APK 均产出 |
| **R8 Release** | `:app:testReleaseUnitTest :app:assembleRelease` | `app-release-unsigned.apk`（无签名 env）/ `app-release.apk`（注入 `TABULA_KEYSTORE_FILE`）；`app/build/outputs/mapping/release/mapping.txt` | mapping 非空、非 debuggable、有签名时 `apksigner verify` 通过；日志中 `parsing kotlin metadata` 应为 0 行。**体积按 6.2 第 1 条处理，不要用裸 35 MB 断言** |
| **设备测试 APK** | `:app:assembleDebugAndroidTest` → `adb install -r`（`verify-burst-selection.yml` 的形态） | `app-debug.apk` + `app-debug-androidTest.apk` | API 36 / google_apis / x86_64，pixel_6 与 pixel_4 两个 profile 均安装成功、用例通过 |
| **性能基线** | `python benchmark/scripts/build_targets.py`（`performance-baseline.yml` 的 build job） | `build-artifacts/<label>/{app.apk,test.apk,build.json}` | 走 `:app:assembleBenchmark :macrobenchmark:assembleBenchmark`；`mapping/benchmark/mapping.txt` 非空；`app/src/main` 树哈希与检出时一致；app 非 debuggable |

### 6.2 已知坑（都是本轮实测到的，不是推测）

1. **R8 Release 门禁有四个工作流还是红的，原因与工具链无关。** `build-photo-sharing.yml:44`、
   `build-recycle-bin-consistency.yml:38`、`build-volume-confirmation.yml:39`、`publish-release.yml:105`
   仍在断言 `test "$(stat -c %s "$APK")" -lt 35000000`；含 OCR native 的 Release APK 实测约 56.6–59.6 MB，
   必然失败。`737035bf` 已在 `verify-liquid-glass-backdrop.yml` 里把它换成"native 库集合 + 4 ABI + 70 MB 粗上限"，
   另外四处没跟上。**升级 PR 要么先单独修这四处，要么在报告里明确区分"旧断言红"与"升级引入的红"。**
2. **`build_targets.py` 依赖一个字符串锚点。** 它在 `app/build.gradle.kts` 里找唯一一处
   `    compileOptions {` 并插入 benchmark buildType；当前全文只有 1 处（`app/build.gradle.kts:87`）。
   升级 PR **不要顺手改这个文件的结构**，否则性能基线构建会直接 `RuntimeError: App build structure changed`。
3. **`build_targets.py` 会把 `benchmark/macrobenchmark` 复制进临时 worktree 并追加 `include(":macrobenchmark")`。**
   它调的是临时 worktree 里的 `tools/run-ci-gradle.sh`，所以 wrapper 升级会跟着走——这是期望行为，不用额外处理。
4. **没有 buildSrc / build-logic**，也没有 `applicationVariants` / `finalizeDsl` / `androidComponents` 用法，
   所以 AGP 8.10 起那条 `finalizeDsl` 参数化类型的源码级破坏性变更
   （[API updates](https://developer.android.com/build/releases/gradle-plugin-api-updates)）对本仓库无影响。
   唯一用到的实验属性是 `benchmark/macrobenchmark/build.gradle.kts:26` 的
   `experimentalProperties["android.experimental.self-instrumenting"]`，8.12.0 起布尔写法的 issue 已修。
5. **配置缓存是开的**（`gradle.properties:5`）。Gradle 8.13 与 8.11.1 在这条上行为一致，
   但如果升级后出现 configuration cache 报错，先看是不是 `org.gradle.unsafe.configuration-cache`（第 15 行）与新名同时存在导致的口径混乱。

### 6.3 实施 PR 的完成定义

- 第 6.1 节四个入口全绿，且 R8 日志里 Kotlin 元数据警告为 0；
- `git diff --stat` 只含 4 个文件（wrapper properties、wrapper jar、catalog、根 build 脚本），
  可选加 `gradle.properties` 一行；
- `git diff origin/master -- app/src` 为空；
- Release APK 体积相对升级前的同一 `-P` 组合变化在 1% 内（超出则说明 R8 行为变了，要单独查）。

---

## 7. 取证方法（可复现）

**各 AGP 自带的 R8 版本**（第 1.3 节那张表的来源）：

```bash
v=8.13.2
curl -sLo /tmp/b.jar "https://dl.google.com/dl/android/maven2/com/android/tools/build/builder/$v/builder-$v.jar"
unzip -p /tmp/b.jar com/android/tools/r8/Version.class \
  | grep -aoE '[0-9]+\.[0-9]+\.[0-9]+' | sort -u
# 期望输出：8.13.19
```

同一个 jar 里 `com/android/tools/r8/D8.class` 与 `com/android/tools/r8/R8.class` 并存，
这证明覆盖 `com.android.tools:r8` 会同时换掉 dexer 与 shrinker。

**Gradle 发行包校验和**：

```bash
curl -s https://services.gradle.org/distributions/gradle-8.13-bin.zip.sha256
# 20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78
```

**仓库侧版本事实**（一次性看全）：

```bash
git show origin/master:gradle/libs.versions.toml | sed -n '1,16p'
git show origin/master:gradle/wrapper/gradle-wrapper.properties
git show origin/master:build.gradle.kts
git show origin/master:app/build.gradle.kts | sed -n '9,24p;41,46p;76,92p'
git show origin/master:gradle.properties | sed -n '1,15p'
```

---

## 8. 明确不在本任务内

| 项 | 归属 |
| --- | --- |
| Compose BOM `2024.12.01` → 新版、Material3 / Foundation / animation 跟进 | Compose UI 任务 |
| Coil `2.7.0` → 2.8.x | 图片加载任务 |
| Media3 `1.5.1` | 播放任务（顺带记录：该版本在 `libs.versions.toml:11,51-52` 有声明，但 `app/src` 下无任何 `androidx.media3` 引用，属未使用声明，不在本轮处理） |
| Tesseract4Android `4.8.0` / tessdata | OCR 引擎任务 |
| Kotlin 2.3.0 → 2.3.10+ | 仅按第 3.3 节的例外规则处理，否则独立任务 |
| `compileSdk` 36 → 36.1 / 37 | 本轮只换余量，不消费余量 |

---

## 9. 待复审确认的三点

1. **第 2.2 节的解读**：把 "AGP 8.9 最大 API 35" 与 "API 36 最低 AGP 8.9.1" 读成"补丁级 backport"，
   据此判定现行组合合规但零余量。如果复审认为该按字面取交集（即 8.9 系列对 36 不予支持），
   那现行组合就是**不合规**，本候选从"卫生性升级"变成"必要修复"，优先级要上调。
2. **第 3.3 节的 Kotlin 例外规则**：AGP 8.13.2 是否接受 KGP 2.3.0（超 Kotlin 表 2 个补丁位）。
   接受就按候选执行；不接受就把 `kotlin` 一起提到 2.3.10，改一行。
3. **第 2.5 节的既有红灯**：四个工作流里的裸 35 MB 体积断言要不要在升级前先单独修掉。
   若同意先修，升级 PR 的 R8 Release 门禁才有区分度；若留到后面，实施 PR 的报告必须显式标注
   "本次红是旧断言，不是升级引入"。
