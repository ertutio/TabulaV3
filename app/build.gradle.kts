import java.io.InputStream
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarInputStream
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.animation.ExperimentalAnimationApi",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=coil.annotation.ExperimentalCoilApi"
        )
    }
}

android {
    namespace = "com.tabula.v3"
    compileSdk = 36

    // #121 试产：按 ABI 的下载包体积评估。
    //
    // 只加一个可选开关，其余构建输入（代码、R8 规则、资源、OCR 模型、版本号、
    // 签名配置）全部跟随主线，本文件不覆盖其中任何一项。
    //
    //   不传                    → 不写 abiFilters，产物是通用包（与主线一致）
    //   -Ptabula.abiFilters=arm64-v8a → 只打 arm64-v8a
    //
    // 用 Gradle 属性而不是环境变量，避免与 TABULA_* 那组签名变量混淆。
    val requestedAbiFilters: List<String>? = providers.gradleProperty("tabula.abiFilters")
        .orNull
        ?.split(',')
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() }

    defaultConfig {
        applicationId = "com.tabula.v3"
        minSdk = 31
        targetSdk = 36
        versionCode = 16
        versionName = "4.0.9-preview"
        buildConfigField("String", "RELEASE_DATE", "\"2026.12.05\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        if (requestedAbiFilters != null) {
            ndk {
                abiFilters.clear()
                abiFilters.addAll(requestedAbiFilters)
            }
        }
    }

    val releaseKeystore = System.getenv("TABULA_KEYSTORE_FILE")
    if (!releaseKeystore.isNullOrBlank()) {
        signingConfigs.create("forkRelease") {
            storeFile = file(releaseKeystore)
            storePassword = requireNotNull(System.getenv("TABULA_STORE_PASSWORD"))
            keyAlias = requireNotNull(System.getenv("TABULA_KEY_ALIAS"))
            keyPassword = requireNotNull(System.getenv("TABULA_KEY_PASSWORD"))
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".recyclebin.test"
            versionNameSuffix = "-recyclebin-test"
        }
        release {
            if (!releaseKeystore.isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("forkRelease")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }


    buildFeatures {
        compose = true
        buildConfig = true
    }

    // 单元测试的 Robolectric 运行参数。
    //
    // 为什么需要：Robolectric 在测试期按 `@Config(sdk = ...)` 去 Maven Central 下
    // android-all jar；CI runner 会被 429 限流，失败表现是**与本次改动无关的既有测试**
    // 报 MavenArtifactFetcher IOException（run 45585761735 实测 5 条）。
    // CI 先把 jar 预取到 $ROBO_ANDROID_ALL_DIR，这里把它转发进 fork 出来的测试 JVM
    // 并开启 offline 模式；本地没设这个环境变量时不加任何参数，行为不变。
    testOptions {
        unitTests.all {
            val roboDir = System.getenv("ROBO_ANDROID_ALL_DIR")
            if (!roboDir.isNullOrBlank()) {
                it.systemProperty("robolectric.offline", "true")
                it.systemProperty("robolectric.dependency.dir", roboDir)
            }
        }
    }

    // JVM 单测与设备测试共用的测试侧工具。
    //
    // 动机：批次日志解析这类逻辑原先只写在 androidTest 里，写错了要跑五分钟
    // 模拟器才暴露（见 BatchLogLine 的注释）。放进 sharedTest 后两边都能用，
    // JVM 上秒级就能钉住。
    //
    // #94：合成样图（50 张 PNG + 金标准）同时作为 androidTest 的 assets，
    // 让设备测试跑的是与 JVM 单测同一批文件，避免两份数据走样。
    sourceSets {
        getByName("test").java.srcDir("src/sharedTest/java")
        getByName("androidTest") {
            java.srcDir("src/sharedTest/java")
            assets.srcDirs("src/test/resources")
        }
    }
}


// Use only the Java JNI bridge from this AAR. Its manifest and native libraries must never
// be inputs to Android packaging. The same exact AAR is an optional runtime download.
val fastScreeningOrtAar by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

val fastScreeningOrtBridge = layout.buildDirectory.file("generated/fastScreening/onnxruntime-bridge.jar")
val prepareFastScreeningOrtBridge by tasks.registering(PrepareFastScreeningOrtBridge::class) {
    runtimeAar.from(fastScreeningOrtAar)
    licenseFile.set(layout.projectDirectory.file("src/main/java/com/tabula/v3/data/intent/fast/onnxruntime-license.txt"))
    bridgeJar.set(fastScreeningOrtBridge)
}

abstract class PrepareFastScreeningOrtBridge : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val runtimeAar: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val licenseFile: RegularFileProperty

    @get:OutputFile
    abstract val bridgeJar: RegularFileProperty

    @TaskAction
    fun prepare() {
        val aar = runtimeAar.singleFile
        val sha256 = MessageDigest.getInstance("SHA-256")
        aar.inputStream().use { input: InputStream ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val size = input.read(buffer)
                if (size == -1) break
                sha256.update(buffer, 0, size)
            }
        }
        check(sha256.digest().joinToString("") { "%02x".format(it) } ==
            "f351a0638696f54b35184290dbc001d66daae17281ad0b548d2c70347d53b8a9") {
            "Unexpected ONNX Runtime Android AAR"
        }

        // ORT 1.28's Android loader ignores native-path properties. Redirect its one
        // System.loadLibrary(String) call to the app's verified, absolute-path loader.
        var adaptedCalls = 0
        val output = bridgeJar.get().asFile
        output.parentFile.mkdirs()
        ZipFile(aar).use { archive ->
            JarInputStream(archive.getInputStream(archive.getEntry("classes.jar"))).use { classes ->
                JarOutputStream(output.outputStream()).use { bridge ->
                    bridge.putNextEntry(JarEntry("META-INF/onnxruntime-license.txt").apply { time = 0 })
                    licenseFile.get().asFile.inputStream().use { it.copyTo(bridge) }
                    bridge.closeEntry()
                    while (true) {
                        val entry = classes.nextJarEntry ?: break
                        if (entry.isDirectory) continue
                        bridge.putNextEntry(JarEntry(entry.name).apply { time = 0 })
                        if (entry.name == "ai/onnxruntime/OnnxRuntime.class") {
                            val reader = ClassReader(classes.readBytes())
                            val writer = ClassWriter(reader, 0)
                            reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
                                override fun visitMethod(
                                    access: Int,
                                    name: String,
                                    descriptor: String,
                                    signature: String?,
                                    exceptions: Array<out String>?
                                ): MethodVisitor {
                                    val method = super.visitMethod(access, name, descriptor, signature, exceptions)
                                    if (name != "load" || descriptor != "(Ljava/lang/String;)V") return method
                                    return object : MethodVisitor(Opcodes.ASM9, method) {
                                        override fun visitMethodInsn(
                                            opcode: Int,
                                            owner: String,
                                            name: String,
                                            descriptor: String,
                                            isInterface: Boolean
                                        ) {
                                            val useVerifiedLoader = opcode == Opcodes.INVOKESTATIC &&
                                                owner == "java/lang/System" && name == "loadLibrary" &&
                                                descriptor == "(Ljava/lang/String;)V"
                                            // Only the first call is on the Android path.
                                            val target = if (useVerifiedLoader && adaptedCalls == 0) {
                                                adaptedCalls++
                                                "com/tabula/v3/data/intent/fast/FastScreeningNativeLoader"
                                            } else owner
                                            super.visitMethodInsn(opcode, target, name, descriptor, isInterface)
                                        }
                                    }
                                }
                            }, 0)
                            bridge.write(writer.toByteArray())
                        } else {
                            classes.copyTo(bridge)
                        }
                        bridge.closeEntry()
                    }
                }
            }
        }
        check(adaptedCalls == 1) { "ONNX Runtime Android load entry point changed" }
    }
}

dependencies {
    add(fastScreeningOrtAar.name, "com.microsoft.onnxruntime:onnxruntime-android:1.28.0@aar")
    implementation(files(fastScreeningOrtBridge).builtBy(prepareFastScreeningOrtBridge))
    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.exifinterface)

    // Compose
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.animation)
    implementation(libs.androidx.foundation)
    implementation(libs.androidx.material.icons.extended)

    // Coil - High Performance Image Loading
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)

    // Konfetti - Celebration Animation
    implementation(libs.konfetti.compose)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.lifecycle.process)
    
    // Media Session (for Fluid Cloud)
    implementation(libs.androidx.media)

    // #94 本地中文 OCR：Tesseract4Android（Apache-2.0）+ tessdata_fast/chi_sim（Apache-2.0）。
    // 选它而不是 ML Kit：完全离线、零遥测，与 LICENSE「不上传任何照片或个人信息」一致；
    // 代价是每个 ABI 约 7MB 原生库 + 2.4MB 模型（实测数字见
    // docs/intent-ocr-evaluation-2026-11-25.md）。见 readme 中的「体积」一节。
    implementation(libs.tesseract4android)

    // Debug
    debugImplementation(libs.androidx.ui.tooling)

    // Tests
    testImplementation(libs.junit)
    // C4/T07 任务 E：防抖时序确定性验证用（与 coroutines 同版本，仅测试作用域）
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    androidTestImplementation("androidx.test:runner:1.6.2")
    // #87 审计：真实选片界面（BurstSelectionScreen）的 Compose 界面测试
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}

