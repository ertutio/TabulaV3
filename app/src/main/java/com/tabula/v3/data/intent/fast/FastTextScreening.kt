package com.tabula.v3.data.intent.fast

import android.content.Context
import android.os.Build
import android.os.Process
import com.tabula.v3.data.model.ImageFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal object FastTextScreening {
    private val installationMutex = Mutex()

    val downloadBytes: Long get() = ORT.bytes + MODEL.bytes

    fun isSupported(): Boolean = abi() != null

    suspend fun isInstalled(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            val abi = abi() ?: return@withContext false
            failOpen { installationMutex.withLock { installation(context, abi).verifyFiles(abi) } }
        }

    suspend fun download(context: Context, onProgress: (receivedBytes: Long) -> Unit): Boolean =
        withContext(Dispatchers.IO) {
            failOpen {
                val abi = abi() ?: return@failOpen false
                val installed = installation(context, abi)
                installationMutex.withLock {
                    if (installed.verifyFiles(abi)) {
                        onProgress(downloadBytes)
                        return@withLock true
                    }
                    val parent = checkNotNull(installed.parentFile)
                    if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create model directory")
                    val staging = File(parent, "${installed.name}.tmp")
                    staging.deleteRecursively()
                    if (!staging.mkdir()) throw IOException("Cannot create download directory")
                    try {
                        val archive = File(staging, "onnxruntime.aar")
                        downloadVerified(ORT, archive, onProgress)
                        ZipFile(archive).use { zip ->
                            for (library in abi.libraries) {
                                val entry = zip.getEntry("jni/${abi.name}/${library.name}")
                                    ?: throw IOException("Missing ONNX Runtime library")
                                if (entry.size != library.bytes) throw IOException("Unexpected library size")
                                val file = File(staging, library.name)
                                zip.getInputStream(entry).use { copyVerified(it, file, library) }
                                if (!file.setReadOnly()) throw IOException("Cannot make native library read-only")
                            }
                        }
                        if (!archive.delete()) throw IOException("Cannot remove downloaded archive")
                        downloadVerified(MODEL, File(staging, MODEL.name)) { onProgress(ORT.bytes + it) }
                        currentCoroutineContext().ensureActive()
                        if (installed.exists() && !installed.deleteRecursively()) {
                            throw IOException("Cannot replace incomplete model files")
                        }
                        Files.move(staging.toPath(), installed.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        true
                    } finally {
                        staging.deleteRecursively()
                    }
                }
            }
        }

    suspend fun shouldDefer(context: Context, image: ImageFile): Boolean =
        withContext(Dispatchers.IO) {
            val abi = abi() ?: return@withContext false
            val installed = installation(context, abi)
            if (!installed.hasAllFiles(abi)) return@withContext false
            PaddleTextPresenceDetector.get(context).shouldDefer(image) verifiedModel@{
                if (!installed.verifyFiles(abi)) return@verifiedModel null
                FastScreeningNativeLoader.directory = installed
                File(installed, MODEL.name)
            }
        }

    private inline fun failOpen(block: () -> Boolean): Boolean =
        try {
            block()
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }

    private data class Abi(val name: String, val core: Artifact, val jni: Artifact) {
        val libraries = listOf(core, jni)
    }

    private data class Artifact(
        val name: String,
        val bytes: Long,
        val sha256: String,
        val urls: List<String> = emptyList()
    )

    private fun abi(): Abi? {
        val processAbis = if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        return processAbis.firstNotNullOfOrNull { name -> ABIS[name] }
    }

    private fun installation(context: Context, abi: Abi) =
        File(context.noBackupFilesDir, "fast-text-screening/v1-ort-1.28.0-${abi.name}")

    // The directory is only published after checking every file. Keep the settings check cheap
    // and verify content again before using the files, even after a process restart.
    private fun File.hasAllFiles(abi: Abi): Boolean =
        (abi.libraries + MODEL).all { artifact -> File(this, artifact.name).length() == artifact.bytes }

    private suspend fun File.verifyFiles(abi: Abi): Boolean =
        hasAllFiles(abi) && (abi.libraries + MODEL).all { artifact ->
            val file = File(this, artifact.name)
            file.inputStream().use { verifiedCopy(it, null, artifact) }
        }

    private suspend fun downloadVerified(artifact: Artifact, file: File, onProgress: (Long) -> Unit) {
        for (url in artifact.urls) {
            currentCoroutineContext().ensureActive()
            onProgress(0)
            val connection = URL(url).openConnection() as HttpsURLConnection
            try {
                connection.connectTimeout = 12_000
                connection.readTimeout = 15_000
                connection.setRequestProperty("Accept-Encoding", "identity")
                val responseCode = connection.responseCode
                currentCoroutineContext().ensureActive()
                if (responseCode != HttpsURLConnection.HTTP_OK) continue
                val length = connection.contentLengthLong
                if (length >= 0 && length != artifact.bytes) continue
                connection.inputStream.use { copyVerified(it, file, artifact, onProgress) }
                return
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("No verified source served ${artifact.name}")
    }

    private suspend fun copyVerified(
        source: InputStream,
        file: File,
        artifact: Artifact,
        onProgress: (Long) -> Unit = {}
    ) {
        FileOutputStream(file).use { output ->
            if (!verifiedCopy(source, output, artifact, onProgress)) {
                throw IOException("Invalid content for ${artifact.name}")
            }
            output.fd.sync()
        }
    }

    private suspend fun verifiedCopy(
        source: InputStream,
        output: FileOutputStream?,
        artifact: Artifact,
        onProgress: (Long) -> Unit = {}
    ): Boolean {
        val coroutine = currentCoroutineContext()
        val sha256 = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        var lastProgress = 0L
        while (true) {
            coroutine.ensureActive()
            val count = source.read(buffer)
            if (count == -1) break
            total += count
            if (total > artifact.bytes) return false
            sha256.update(buffer, 0, count)
            output?.write(buffer, 0, count)
            if (total - lastProgress >= 256 * 1024 || total == artifact.bytes) {
                onProgress(total)
                lastProgress = total
            }
        }
        return total == artifact.bytes && sha256.digest().joinToString("") { "%02x".format(it) } == artifact.sha256
    }

    private const val ORT_PATH =
        "com/microsoft/onnxruntime/onnxruntime-android/1.28.0/onnxruntime-android-1.28.0.aar"
    private val ORT = Artifact(
        "onnxruntime.aar",
        45_634_470L,
        "f351a0638696f54b35184290dbc001d66daae17281ad0b548d2c70347d53b8a9",
        listOf(
            "https://maven.aliyun.com/repository/central/$ORT_PATH",
            "https://repo.huaweicloud.com/repository/maven/$ORT_PATH",
            "https://repo.maven.apache.org/maven2/$ORT_PATH"
        )
    )

    private const val MODEL_REPOSITORY = "PaddlePaddle/PP-OCRv6_tiny_det_onnx/resolve"
    private val MODEL = Artifact(
        "inference.onnx",
        1_780_590L,
        "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
        listOf(
            "https://modelscope.cn/models/$MODEL_REPOSITORY/7d7f5d128d9309ebf6de4f21f404dd583afdbae3/inference.onnx",
            "https://huggingface.co/$MODEL_REPOSITORY/2ba1506c0380b8f0b03dd142459aac66d4421f6c/inference.onnx"
        )
    )

    private val ABIS = listOf(
        Abi(
            "arm64-v8a",
            Artifact("libonnxruntime.so", 28_637_280L, "f826d8efb03adf0a84f10e7ba408f9d4cd11b0a2ccd8d08aeb0f7451fb50cacc"),
            Artifact("libonnxruntime4j_jni.so", 111_648L, "99db53ca399095cfa17f3f40924b1012a0ff5846c32198e8cef01dd8480f6b45")
        ),
        Abi(
            "armeabi-v7a",
            Artifact("libonnxruntime.so", 20_388_560L, "19e4ab7b9c374d9a3900a6382b2e4978267b8d4b874596c64c8bf49bb7560b47"),
            Artifact("libonnxruntime4j_jni.so", 81_584L, "2ca1f065169a8204cbc8140f14f49db0d67d50a47443ea8fdd5601fa1d8980e2")
        ),
        Abi(
            "x86",
            Artifact("libonnxruntime.so", 34_557_568L, "f089a53f1a02f26cb85fc52626c6a652b04d4a9abe319af64ad8623f2c00739e"),
            Artifact("libonnxruntime4j_jni.so", 93_636L, "f5c7a6d215be84a4660533c63bd631197e1af3e9fa2bbff07873606edd4cc7e9")
        ),
        Abi(
            "x86_64",
            Artifact("libonnxruntime.so", 34_640_104L, "8a31feb45126d981ffac430bd10bc66cfa1036e0864a9fbd80a94121f3085800"),
            Artifact("libonnxruntime4j_jni.so", 100_016L, "064dbef1fe9eab5727974b051d9249f4d4079bd059f7275efb1e2d9fcacb92c4")
        )
    ).associateBy(Abi::name)
}

/** Called only by the adapted Android JNI bridge, after verifying both local libraries. */
internal object FastScreeningNativeLoader {
    var directory: File? = null

    @JvmStatic
    fun loadLibrary(name: String) {
        require(name == "onnxruntime4j_jni")
        val root = checkNotNull(directory)
        System.load(File(root, "libonnxruntime.so").absolutePath)
        System.load(File(root, "libonnxruntime4j_jni.so").absolutePath)
    }
}
