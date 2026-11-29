package com.tabula.v3.data.repository

import android.database.Cursor
import android.os.SystemClock
import android.util.Log
import com.tabula.v3.BuildConfig

/** Scoped to one debug-build batch action. No file names or media identifiers are recorded. */
internal class BatchMediaBenchmark private constructor(
    private val action: String,
    private val selected: Int
) {
    private val started = SystemClock.elapsedRealtimeNanos()
    private val queries = mutableListOf<Query>()

    private data class Query(
        val stage: String,
        val rows: Int?,
        val queryNanos: Long,
        val cursorNanos: Long
    )

    fun finish() {
        val elapsed = SystemClock.elapsedRealtimeNanos() - started
        for (query in queries) {
            Log.i(TAG, "action=$action selected=$selected stage=${query.stage} rows=${query.rows} " +
                "queryNs=${query.queryNanos} cursorNs=${query.cursorNanos}")
        }
        Log.i(TAG, "action=$action selected=$selected queries=${queries.size} actionNs=$elapsed")
    }

    companion object {
        private const val TAG = "TabulaMediaBench"

        fun start(action: String, selected: Int): BatchMediaBenchmark? =
            if (BuildConfig.DEBUG) BatchMediaBenchmark(action, selected) else null

        fun <T> measured(
            trace: BatchMediaBenchmark?,
            stage: String,
            open: () -> Cursor?,
            read: (Cursor) -> T
        ): T? {
            if (trace == null) return open()?.use(read)
            val start = SystemClock.elapsedRealtimeNanos()
            var cursorStart = start
            var cursorEnd = start
            var rows: Int? = null
            try {
                val cursor = try {
                    open()
                } finally {
                    cursorStart = SystemClock.elapsedRealtimeNanos()
                    cursorEnd = cursorStart
                }
                return cursor?.use {
                    val result = try {
                        read(it)
                    } finally {
                        cursorEnd = SystemClock.elapsedRealtimeNanos()
                    }
                    // Count outside the timed cursor consumption and preserve the probe result.
                    rows = runCatching { it.count }.getOrNull()
                    result
                }
            } finally {
                trace.queries += Query(stage, rows, cursorStart - start, cursorEnd - cursorStart)
            }
        }
    }
}
