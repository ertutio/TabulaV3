package com.tabula.v3.data.intent

import android.os.SystemClock
import android.util.Log
import com.tabula.v3.BuildConfig
import java.util.concurrent.atomic.AtomicInteger

/** Release-candidate only. Never include response bodies, exception messages or media identifiers. */
internal class IntentReviewDiagnostic private constructor() {
    private val id = nextId.incrementAndGet()
    private val startedAt = SystemClock.elapsedRealtime()
    @Volatile var httpStatus: Int? = null
    @Volatile var result = "not_started"

    fun finish(storage: String) {
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        // R8 removes informational logs from release APKs.
        Log.w(TAG, "provider=opencode_go attempt=$id http=${httpStatus ?: 0} ms=$elapsed result=$result storage=$storage")
    }

    companion object {
        const val TAG = "TabulaReviewDiag"
        val current = ThreadLocal<IntentReviewDiagnostic?>()
        private val nextId = AtomicInteger()

        fun start(assistant: TextAssist?): IntentReviewDiagnostic? =
            if (BuildConfig.VERSION_CODE == 18 && assistant is OpenCodeGoTextAssist) IntentReviewDiagnostic() else null
    }
}
