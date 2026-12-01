package com.tabula.v3.data.intent

import android.content.Context
import com.tabula.v3.BuildConfig
import com.tabula.v3.data.model.ImageFile
import java.util.TimeZone
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Test-only switch. Both modes use the real entry, analyzer, decode and rules. */
internal object IntentOcrExperiment {
    @Volatile private var session: Session? = null

    @Synchronized
    fun start(session: Session) {
        check(BuildConfig.DEBUG && this.session == null)
        this.session = session
    }

    @Synchronized
    fun stop() {
        session?.close()
        session = null
    }

    fun current(): Session? = if (BuildConfig.DEBUG) session else null

    data class Sample(
        val image: ImageFile,
        val worker: Int,
        val decodedWidth: Int,
        val decodedHeight: Int,
        val decodeNanos: Long,
        val nativeStartNanos: Long,
        val nativeEndNanos: Long,
        val result: OcrResult
    )

    class Session(
        val parallelism: Int,
        val nowMillis: Long,
        val timeZone: TimeZone,
        val onSample: (Sample) -> Unit,
        val onSegment: (IntentBatchAnalyzer.Analysis) -> Unit
    ) {
        init { require(parallelism in 1..2) }

        private val execution = Mutex()
        private var run: Run? = null
        private var closed = false

        @Synchronized
        fun open(context: Context): Run {
            check(!closed)
            run?.close()
            return Run(context.applicationContext, this, execution).also { run = it }
        }

        @Synchronized
        fun closeRun() {
            run?.close()
            run = null
        }

        @Synchronized
        fun close() {
            closed = true
            closeRun()
        }
    }

    class Run internal constructor(
        context: Context,
        val session: Session,
        private val execution: Mutex
    ) {
        private val data by lazy { TesseractTextRecognizer.prepareTrainedData(context, "chi_sim") }
        private val workers = List(session.parallelism) { index ->
            val executor = Executors.newSingleThreadExecutor { Thread(it, "tabula-ocr-${index + 1}") }
            Worker(executor, TesseractTextRecognizer(context, preparedData = { data }))
        }
        private val lifetime = OcrRunLifetime { workers.forEach(Worker::close) }

        suspend fun <T> segment(block: suspend () -> T): T = execution.withLock {
            lifetime.begin(currentCoroutineContext().job)
            try {
                block()
            } finally {
                lifetime.end()
            }
        }

        suspend fun initialize(): Boolean {
            // Initialize in a fixed order. Both costs are included in the first segment.
            for (worker in workers) {
                if (!withContext(worker.dispatcher) {
                        currentCoroutineContext().ensureActive()
                        lifetime.ensureOpen()
                        worker.recognizer.isAvailable
                    }) return false
            }
            return true
        }

        suspend fun <T> recognize(workerIndex: Int, block: suspend (TesseractTextRecognizer) -> T): T {
            val worker = workers[workerIndex - 1]
            return withContext(worker.dispatcher) {
                currentCoroutineContext().ensureActive()
                lifetime.ensureOpen()
                block(worker.recognizer)
            }
        }

        fun isOpen() = lifetime.isOpen()

        fun ensureOpen() = lifetime.ensureOpen()

        fun <T> whileOpen(action: () -> T): T = lifetime.whileOpen(action)

        fun close() = lifetime.close()

        private class Worker(
            private val executor: java.util.concurrent.ExecutorService,
            val recognizer: TesseractTextRecognizer
        ) {
            val dispatcher = executor.asCoroutineDispatcher()

            fun close() {
                executor.execute {
                    try {
                        recognizer.close()
                    } finally {
                        dispatcher.close()
                    }
                }
            }
        }
    }
}

/** Close requests can race with a segment, but resource release follows its structured children. */
internal class OcrRunLifetime(private val release: () -> Unit) {
    private var active: Job? = null
    private var closed = false

    @Synchronized fun begin(job: Job) {
        ensureOpen()
        check(active == null)
        active = job
    }

    @Synchronized fun <T> whileOpen(action: () -> T): T {
        ensureOpen()
        return action()
    }

    @Synchronized fun isOpen() = !closed

    @Synchronized fun ensureOpen() {
        if (closed) throw CancellationException("OCR experiment run closed")
    }

    @Synchronized fun end() {
        check(active != null)
        active = null
        if (closed) release()
    }

    @Synchronized fun close() {
        if (closed) return
        closed = true
        val job = active
        if (job == null) release()
        else job.cancel(CancellationException("OCR experiment run closed"))
    }
}

internal suspend fun <T> orderedOcrPair(
    first: suspend () -> T,
    second: suspend () -> T
): Pair<T, T> = coroutineScope {
    val earlier = async { first() }
    val later = async { second() }
    earlier.await() to later.await()
}
