package com.tabula.v3.data.repository

import android.net.Uri
import com.tabula.v3.data.model.ImageFile

/**
 * C1-T03-LEGACY-AGGREGATE-DELETE（升级兼容）：主分支代回收记录为「已知卷名 +
 * 聚合 external URI」。两卷同数值 ID 记录并存时该 URI 无法唯一确认身份——
 * 永久删除与对账必须先分区：确认失败的 URI 保留记录并停止操作，不得双删。
 * 规则：卷限定 URI（新代际）直接确认；聚合 URI 按引用记录的已知卷解析比对，
 * 全部引用记录卷未知（T03 前数据）保持旧行为视为确认，解析失败或卷不一致
 * 视为未确认。不重写 URI 后宣称核验成功。
 */
internal fun isAggregateMediaUri(uri: Uri): Boolean =
    uri.toString().contains("/external/")

internal suspend fun partitionByConfirmedIdentity(
    uris: List<Uri>,
    records: List<ImageFile>,
    resolveVolume: suspend (Uri) -> String?
): Pair<List<Uri>, List<Uri>> {
    val confirmed = mutableListOf<Uri>()
    val unconfirmed = mutableListOf<Uri>()
    for (uri in uris.distinct()) {
        val knownVolumes = records.filter { it.uri == uri }.mapNotNull { it.volumeName }.distinct()
        if (!isAggregateMediaUri(uri) || knownVolumes.isEmpty()) {
            confirmed += uri
            continue
        }
        val resolved = resolveVolume(uri)
        if (resolved != null && knownVolumes.all { it == resolved }) {
            confirmed += uri
        } else {
            unconfirmed += uri
        }
    }
    return confirmed to unconfirmed
}

/**
 * Records have already passed partitionByConfirmedIdentity. Legacy aggregate URIs may refer
 * to a volume-specific row. A record without volume metadata must have one unambiguous match.
 */
internal fun matchVisibleRestoreRows(
    records: List<ImageFile>,
    visible: List<ImageFile>
): Map<String, ImageFile> {
    val byId = visible.groupBy { it.id }
    return buildMap {
        records.forEach { record ->
            val row = byId[record.id]?.singleOrNull { candidate ->
                candidate.volumeName != null &&
                    (record.volumeName == null || candidate.volumeName == record.volumeName) &&
                    (isAggregateMediaUri(record.uri) || candidate.uri == record.uri)
            }
            if (row != null) put(record.mediaIdentityKey(), row)
        }
    }
}

class RecycleBinCommitException(val physicallyDeleted: Set<Uri>, cause: Exception) :
    Exception("照片已处理，但回收站记录未保存；已停止后续删除，请重试核对", cause)

/** Recovery only queries and commits records: it must never launch another delete request. */
internal suspend fun reconcileRecycleBinDeletion(
    manager: RecycleBinManager,
    resolveVolume: suspend (Uri) -> String? = { null },
    verify: suspend (List<Uri>) -> DeletionVerification
): DeletionVerification = manager.withPendingOwnership { pending, busy ->
    if (pending.isEmpty()) {
        return@withPendingOwnership DeletionVerification(emptySet(), emptySet(), busy)
    }
    val records = manager.loadRecycleBin()
    val (confirmed, unconfirmed) = partitionByConfirmedIdentity(pending, records, resolveVolume)
    val state = verify(confirmed)
    // Ambiguous and currently owned records stay in the journal. A waiting
    // restore must not report either as available, even if the row still exists.
    manager.finishDeletion(state.deleted, state.unknown, covered = confirmed.toSet())
    DeletionVerification(state.deleted, state.existing, state.unknown + unconfirmed + busy)
}

/** Compare the persisted version. Older receipts lack DATE_ADDED and may use
 * the aggregate URI. The provider must still identify one unambiguous row. */
private fun matchesRecycleRow(receipt: ImageFile, row: ImageFile): Boolean {
    val knownVolume = receipt.volumeName
    return row.volumeName != null && (knownVolume == null || knownVolume == row.volumeName) &&
        (receipt.uri == row.uri || isAggregateMediaUri(receipt.uri)) &&
        (receipt.dateAdded == 0L || receipt.dateAdded == row.dateAdded) &&
        (receipt.relativePath == null || receipt.relativePath == row.relativePath) &&
        receipt.copy(uri = row.uri, volumeName = row.volumeName, relativePath = row.relativePath,
            deletedAt = 0L, dateAdded = row.dateAdded) == row
}

internal fun matchesRecycleSelection(
    selected: List<ImageFile>,
    visible: Map<String, ImageFile>
): Boolean = selected.isNotEmpty() && selected.size == visible.size && selected.all { receipt ->
    visible[receipt.mediaIdentityKey()]?.let { matchesRecycleRow(receipt, it) } == true
}

/** A missing gallery row alone can also mean a trashed, pending or inaccessible photo.
 * Only an independent, volume-specific absence check may retire a receipt locally. */
private suspend fun prepareRecycleBatch(
    batch: List<Uri>,
    snapshot: List<ImageFile>,
    manager: RecycleBinManager,
    resolveVolume: suspend (Uri) -> String?,
    verify: suspend (List<Uri>) -> DeletionVerification,
    visibleRows: suspend (List<ImageFile>) -> Map<String, ImageFile>,
    fullAccessRevision: () -> Int?,
    onMissing: (List<ImageFile>) -> Unit
): List<Uri> {
    if (batch.isEmpty()) return emptyList()
    // A system confirmation may refresh access between batches. Require one
    // uninterrupted full-access revision only for this batch's absence check.
    val revision = fullAccessRevision()
    val live = manager.loadRecycleBin()
    val (confirmed, _) = partitionByConfirmedIdentity(batch, live, resolveVolume)
    val selected = snapshot.groupBy { it.uri }
    val current = live.groupBy { it.uri }
    val identityCounts = live.groupingBy { it.mediaIdentityKey() }.eachCount()
    val candidates = confirmed.mapNotNull { uri ->
        val receipt = selected[uri]?.singleOrNull() ?: return@mapNotNull null
        receipt.takeIf {
            identityCounts[it.mediaIdentityKey()] == 1 && current[uri]?.singleOrNull()?.isSameRecycleRecord(it) == true
        }
    }
    if (candidates.isEmpty()) return emptyList()
    val visible = visibleRows(candidates)
    val invisible = candidates.filter { receipt ->
        receipt.mediaIdentityKey() !in visible &&
            !receipt.volumeName.isNullOrBlank() && !isAggregateMediaUri(receipt.uri) &&
            receipt.uri == imageItemUri(receipt.volumeName, receipt.id)
    }
    if (invisible.isNotEmpty() && revision != null && fullAccessRevision() == revision) {
        val presence = verify(invisible.map { it.uri })
        val missing = invisible.filter { receipt ->
            receipt.uri in presence.deleted && receipt.uri !in presence.unknown && receipt.uri !in presence.existing
        }
        // The restore transaction rechecks pending ownership and the exact recycle
        // receipt under the write lock. Never report a rejected/stale removal.
        if (missing.isNotEmpty()) {
            val dropped = manager.removeBatchRecords(emptyList(), missing) {
                fullAccessRevision() == revision
            }.missing
            if (dropped.isNotEmpty()) onMissing(dropped)
        }
    }
    return candidates.filter { receipt ->
        visible[receipt.mediaIdentityKey()]?.let { matchesRecycleRow(receipt, it) } == true
    }.map { it.uri }
}

/** Shared by the recycle-bin UI and recovery regression tests. */
internal suspend fun deleteRecycleBinSelection(
    uris: List<Uri>,
    manager: RecycleBinManager,
    request: suspend (List<Uri>) -> FileOperationManager.DeleteResult,
    permission: suspend (FileOperationManager.DeleteResult.NeedsPermission) -> Boolean,
    verify: suspend (List<Uri>) -> DeletionVerification,
    resolveVolume: suspend (Uri) -> String? = { null },
    onRecovered: suspend (DeletionVerification) -> Unit = {},
    selectedRecords: List<ImageFile>? = null,
    verifySelection: suspend (List<ImageFile>) -> Boolean = { true },
    visibleRows: (suspend (List<ImageFile>) -> Map<String, ImageFile>)? = null,
    fullAccessRevision: () -> Int? = { null },
    onMissing: (List<ImageFile>) -> Unit = {},
    onDeleted: suspend (Set<Uri>) -> Unit = {}
): BatchDeleteSummary<Uri> {
    // Capture the selection before recovery and hold it across prompts and splits.
    val snapshot = selectedRecords ?: manager.loadRecycleBin()
    val recovered = reconcileRecycleBinDeletion(manager, resolveVolume, verify)
    onRecovered(recovered)
    val dropped = mutableSetOf<Uri>()
    val excluded = mutableSetOf<Uri>()
    // A pending UNKNOWN has an unresolved earlier request. Only reconciliation may
    // release it; another request could also clear its journal on error or denial.
    val summary = deleteInBatches(
        items = uris.filterNot { it in recovered.deleted || it in recovered.unknown },
        deleteBatch = { batch ->
            val ready = if (visibleRows == null) batch else {
                // Splitting an invalid Android request must not retry omitted records.
                val candidates = prepareRecycleBatch(batch - excluded, snapshot, manager,
                    resolveVolume, verify, visibleRows, fullAccessRevision) { removed ->
                    dropped.addAll(removed.map { it.uri })
                    onMissing(removed)
                }
                excluded.addAll(batch - candidates.toSet())
                candidates
            }
            if (ready.isEmpty()) BatchDeleteResult.Completed(emptySet())
            else deleteRecycleBinBatch(ready, manager, request, permission, verify, resolveVolume,
                snapshot) { receipts ->
                verifySelection(receipts) && (visibleRows == null ||
                    matchesRecycleSelection(receipts, visibleRows(receipts)))
            }
        },
        onDeleted = onDeleted
    )
    // Report only selected unresolved items, rather than every historical UNKNOWN.
    return summary.copy(remaining = (summary.remaining - dropped) + uris.toSet().intersect(recovered.unknown))
}

internal suspend fun deleteRecycleBinBatch(
    uris: List<Uri>,
    manager: RecycleBinManager,
    request: suspend (List<Uri>) -> FileOperationManager.DeleteResult,
    permission: suspend (FileOperationManager.DeleteResult.NeedsPermission) -> Boolean,
    verify: suspend (List<Uri>) -> DeletionVerification,
    resolveVolume: suspend (Uri) -> String? = { null },
    selectedRecords: List<ImageFile>? = null,
    verifySelection: suspend (List<ImageFile>) -> Boolean = { true }
): BatchDeleteResult<Uri> {
    // 升级兼容：聚合 URI 身份无法唯一确认（跨卷同 ID 记录共享同一 URI）时
    // 保留全部记录并停止操作——不写日志、不发删除请求。
    val live = manager.loadRecycleBin()
    val (confirmedUris, unconfirmedUris) =
        partitionByConfirmedIdentity(uris, live, resolveVolume)
    if (unconfirmedUris.isNotEmpty()) {
        // canSplit=true：deleteInBatches 拆分隔离后，已确认项照常删除，未确认项
        // 单独成批再次失败并留在 remaining——避免一条无法确认的死记录永久阻断
        // 整批清空；未确认记录本身保留并停止操作。
        return BatchDeleteResult.Failed(
            "部分照片身份无法确认（可能来自其他存储卷的同名项），已保留记录并停止其删除",
            canSplit = true
        )
    }
    val requested = confirmedUris.toSet()
    val selected = (selectedRecords ?: live).filter { it.uri in requested }
    val changed = BatchDeleteResult.Failed("照片或回收记录已变化，已停止删除，请重新核对")
    if (requested.isEmpty() || selected.mapTo(mutableSetOf()) { it.uri } != requested ||
        selected.size != requested.size || !verifySelection(selected)
    ) return changed
    return manager.withPendingOwnership(selected) { owned, _ ->
        if (owned.isEmpty()) return@withPendingOwnership changed
        val state = when (val result = request(confirmedUris)) {
            is FileOperationManager.DeleteResult.Error -> {
                manager.finishDeletion(emptySet(), covered = confirmedUris.toSet())
                return@withPendingOwnership result.asBatchFailure()
            }
            is FileOperationManager.DeleteResult.Success ->
                DeletionVerification(result.deleted, confirmedUris.toSet() - result.deleted, emptySet())
            is FileOperationManager.DeleteResult.NeedsPermission -> {
                if (!permission(result)) {
                    manager.finishDeletion(emptySet(), covered = confirmedUris.toSet())
                    return@withPendingOwnership BatchDeleteResult.Cancelled
                }
                verify(result.pendingUris)
            }
        }
        try {
            manager.finishDeletion(state.deleted, state.unknown, covered = confirmedUris.toSet())
        } catch (e: RecycleBinPersistenceException) {
            throw RecycleBinCommitException(state.deleted, e)
        }
        BatchDeleteResult.Completed(
            state.deleted,
            if (state.unknown.isEmpty()) null else "部分照片无法确认删除结果，请检查完整照片访问权限和存储卷后重试核对"
        )
    }
}
