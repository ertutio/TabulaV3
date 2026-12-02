package com.tabula.v3.data.duplicate

import android.net.Uri
import com.tabula.v3.BuildConfig

/** Opt-in instrumentation of the existing SHA-256 reads. Only debug device tests arm it. */
internal object DuplicateDigestReadProbe {
    enum class Stage { HINT_SCAN, DELETE_RECHECK }

    data class Read(val stage: Stage, val uri: Uri, val opened: Boolean, val bytes: Long)

    private var recording: MutableList<Read>? = null

    @Synchronized
    fun start() {
        if (BuildConfig.DEBUG) recording = mutableListOf()
    }

    @Synchronized
    fun stop() {
        recording = null
    }

    @Synchronized
    fun snapshot(): List<Read> = recording.orEmpty().toList()

    @Synchronized
    fun observer(stage: Stage): ((Uri, Boolean, Long) -> Unit)? {
        val active = recording ?: return null
        return { uri, opened, bytes ->
            synchronized(this) {
                if (recording === active) active.add(Read(stage, uri, opened, bytes))
            }
        }
    }
}
