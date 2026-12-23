package com.tabula.v3.data.repository

import android.content.Context
import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal enum class BinHealth(val label: String) {
    CURRENT("可撤销"), PENDING("等待系统处理"), MISSING("原图已缺失"),
    CHANGED("照片信息已变化"), UNKNOWN("无法核实，请检查权限或存储卡")
}

internal fun binHealth(row: ImageFile, pending: Set<Uri>, verification: DeletionVerification,
                       visible: ImageFile?): BinHealth = when {
    row.uri in pending -> BinHealth.PENDING
    row.volumeName.isNullOrBlank() || isAggregateMediaUri(row.uri) ||
        row.uri in verification.unknown -> BinHealth.UNKNOWN
    row.uri in verification.deleted && visible == null -> BinHealth.MISSING
    row.uri !in verification.existing || visible == null -> BinHealth.UNKNOWN
    row.copy(deletedAt = 0, dateAdded = 0) != visible.copy(dateAdded = 0) -> BinHealth.CHANGED
    else -> BinHealth.CURRENT
}

internal data class HistoryItem(val time: Long, val title: String, val detail: String,
                                val rows: List<ImageFile> = emptyList())

internal object OrganizerHistory {
    private val lock = Any()
    private fun prefs(context: Context) = context.getSharedPreferences("organizer_history", Context.MODE_PRIVATE)
    private fun events(context: Context) = JSONArray(prefs(context).getString("events", "[]") ?: "[]")

    suspend fun record(context: Context, title: String, detail: String) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            runCatching {
                val old = events(context)
                val next = JSONArray().put(JSONObject().put("at", System.currentTimeMillis())
                    .put("title", title.take(300)).put("detail", detail.take(512)))
                repeat(minOf(99, old.length())) { next.put(old.getJSONObject(it)) }
                prefs(context).edit().putString("events", next.toString()).commit()
            }.getOrDefault(false)
        }
    }

    suspend fun read(context: Context): List<HistoryItem> = withContext(Dispatchers.IO) {
        val events = synchronized(lock) { events(context) }
        val log = List(events.length()) {
            val event = events.getJSONObject(it)
            HistoryItem(event.getLong("at"), event.getString("title"), event.getString("detail"))
        }
        val bin = RecycleBinManager.getInstance(context)
        val rows = bin.readRecycleBinForReview()
        val pending = bin.pendingDeletionUris().toSet()
        val state = FileOperationManager(context).verifyDeletionState(rows.map { it.uri })
        val visible = LocalImageRepository(context).visibleRestoreRows(rows)
        val groups = rows.groupBy { it.deletedAt }.map { (time, batch) ->
            val health = batch.groupBy { binHealth(it, pending, state, visible[it.mediaIdentityKey()]) }
            val summary = health.entries.joinToString(" · ") { (status, photos) ->
                "${status.label} ${photos.size} 张"
            }
            HistoryItem(time, "移入回收站 · ${batch.size} 张",
                batch.take(3).joinToString("、") { it.displayName } + (if (batch.size > 3) "…" else "") +
                    "\n" + summary, health[BinHealth.CURRENT].orEmpty())
        }
        (log + groups).sortedByDescending { it.time }
    }
}
