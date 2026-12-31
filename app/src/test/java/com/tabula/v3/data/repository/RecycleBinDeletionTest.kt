package com.tabula.v3.data.repository

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RecycleBinDeletionTest {
    private fun volumePhoto(id: Long) = fixturePhoto(id).copy(
        uri = Uri.parse("content://media/external_primary/images/media/$id"),
        volumeName = "external_primary"
    )

    @Test fun mixedCleanupOnlyRequestsCurrentPhotosAndRetiresConfirmedAbsencesAcrossPrompts() = runBlocking {
        val records = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(records, journal)
        val photos = (1L..102L).map { id ->
            if (id == 5L) fixturePhoto(id).copy(volumeName = "external_primary") else volumePhoto(id)
        }
        val receipts = manager.addBatchToRecycleBin(photos).added
        val missing = receipts.filter { it.id == 1L || it.id == 101L }
        val hidden = receipts[1] // system trash or pending media
        val unknown = receipts[2]
        val changed = receipts[3]
        val ambiguous = receipts[4] // unresolved legacy aggregate URI
        val keep = listOf(hidden, unknown, changed, ambiguous)
        val valid = receipts - missing.toSet() - keep.toSet()
        val requests = mutableListOf<List<Uri>>()
        val removed = mutableListOf<Long>()
        var revision = 1
        var pending = emptyList<Uri>()
        val result = deleteRecycleBinSelection(
            receipts.map { it.uri }, manager,
            selectedRecords = receipts,
            fullAccessRevision = { revision },
            visibleRows = { batch ->
                assertFalse(ambiguous in batch)
                batch.filter { it in valid || it == changed }.associate {
                    it.mediaIdentityKey() to it.copy(deletedAt = 0, size = if (it == changed) 999 else it.size)
                }
            },
            verifySelection = { batch ->
                assertTrue(batch.all { it in valid })
                true
            },
            request = { batch ->
                assertEquals(batch, manager.pendingDeletionUris())
                requests += batch
                pending = batch
                permissionNeeded(batch)
            },
            permission = { revision++; true },
            verify = { batch ->
                if (batch == pending) {
                    pending = emptyList()
                    DeletionVerification(batch.toSet(), emptySet(), emptySet())
                } else {
                    assertTrue(batch.all { it in listOf(hidden.uri, unknown.uri) || it in missing.map { row -> row.uri } })
                    DeletionVerification(batch.intersect(missing.map { it.uri }.toSet()),
                        batch.intersect(setOf(hidden.uri)), batch.intersect(setOf(unknown.uri)))
                }
            },
            onMissing = { batch -> removed.addAll(batch.map { it.id }) }
        )
        assertEquals(listOf(1L, 101L), removed)
        assertEquals(listOf(95, 1), requests.map { it.size })
        assertEquals(valid.map { it.uri }, requests.flatten())
        assertEquals(requests.flatten().toSet(), result.deleted)
        assertEquals(keep.map { it.uri }.toSet(), result.remaining)
        val reopened = RecycleBinManager(records, journal)
        assertEquals(keep, reopened.loadRecycleBin())
        assertTrue(reopened.pendingDeletionUris().isEmpty())
    }

    @Test fun missingCleanupCannotDiscardARecycledAgainOrPendingReceiptOrUseStaleAccess() = runBlocking {
        for (race in listOf("recycled", "pending", "access", "partial", "none")) {
            val records = MemoryRecycleBinStorage()
            val journal = MemoryRecycleBinStorage()
            val manager = RecycleBinManager(records, journal)
            val photo = volumePhoto(1)
            val receipt = manager.addBatchToRecycleBin(listOf(photo)).added.single()
            var current = receipt
            var revision: Int? = if (race == "partial") null else 1
            var removed = 0
            val result = deleteRecycleBinSelection(
                listOf(receipt.uri), manager,
                selectedRecords = listOf(receipt),
                fullAccessRevision = { revision },
                visibleRows = { emptyMap() },
                request = { error("Invisible rows cannot trigger deletion") },
                permission = { error("No prompt for a missing record") },
                verify = { batch ->
                    when (race) {
                        "recycled" -> {
                            manager.removeBatchRecords(listOf(receipt), emptyList())
                            current = manager.addBatchToRecycleBin(listOf(photo)).added.single()
                        }
                        "pending" -> manager.beginDeletion(batch)
                        "access" -> revision = 2
                        "partial" -> error("Cannot confirm missing with partial access")
                    }
                    DeletionVerification(batch.toSet(), emptySet(), emptySet())
                },
                onMissing = { removed += it.size },
                onDeleted = { error("No physical deletion occurred") }
            )
            val reopened = RecycleBinManager(records, journal)
            assertEquals(if (race == "none") 1 else 0, removed)
            assertEquals(if (race == "none") emptyList() else listOf(current), reopened.loadRecycleBin())
            assertEquals(if (race == "none") emptySet() else setOf(receipt.uri), result.remaining)
            assertEquals(if (race == "pending") listOf(receipt.uri) else emptyList(), reopened.pendingDeletionUris())
            assertTrue(result.deleted.isEmpty())
        }
    }

    @Test fun missingCleanupDoesNotBypassDuplicateOrFinalMediaCheckOrReportDeniedPhotos() = runBlocking {
        for (stop in listOf("duplicate", "changed", "denied", "save")) {
            val records = MemoryRecycleBinStorage()
            val journal = MemoryRecycleBinStorage()
            val manager = RecycleBinManager(records, journal)
            val receipts = manager.addBatchToRecycleBin(listOf(volumePhoto(1), volumePhoto(2))).added
            val (missing, valid) = receipts
            var retired = false
            records.failWrite = stop == "save"
            try {
                val result = deleteRecycleBinSelection(
                    receipts.map { it.uri }, manager,
                    selectedRecords = receipts,
                    fullAccessRevision = { 1 },
                    visibleRows = {
                        val row = valid.copy(deletedAt = 0, size = if (retired && stop == "changed") 999 else valid.size)
                        mapOf(valid.mediaIdentityKey() to row)
                    },
                    verifySelection = { assertEquals(listOf(valid), it); stop != "duplicate" },
                    request = { assertEquals("denied", stop); permissionNeeded(it) },
                    permission = { false },
                    verify = {
                        assertEquals(listOf(missing.uri), it)
                        DeletionVerification(it.toSet(), emptySet(), emptySet())
                    },
                    onMissing = { assertEquals(listOf(missing), it); retired = true }
                )
                assertTrue(retired)
                assertEquals(stop == "denied", result.cancelled)
                assertEquals(setOf(valid.uri), result.remaining)
                assertTrue(result.deleted.isEmpty())
            } catch (e: RecycleBinPersistenceException) {
                assertEquals("save", stop)
                assertFalse(retired)
            }
            val reopened = RecycleBinManager(records, journal)
            assertEquals(if (stop == "save") receipts else listOf(valid), reopened.loadRecycleBin())
            assertTrue(reopened.pendingDeletionUris().isEmpty())
        }
    }

    @Test fun activePermissionClaimSurvivesRecoveryAndApprovalDeletesOnlyOnce() = runBlocking {
        assertPermissionClaimSurvivesRecovery(approved = true)
    }

    @Test fun activePermissionClaimSurvivesRecoveryAndDenialAllowsRestore() = runBlocking {
        assertPermissionClaimSurvivesRecovery(approved = false)
    }

    private suspend fun assertPermissionClaimSurvivesRecovery(approved: Boolean) {
        val records = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(records, journal)
        val (selected, legacy) = manager.addBatchToRecycleBin(listOf(volumePhoto(1), volumePhoto(2))).added
        val requests = mutableListOf<List<Uri>>()
        val completed = mutableListOf<Set<Uri>>()
        var resultQueries = 0
        val summary = deleteRecycleBinSelection(
            uris = listOf(selected.uri),
            manager = manager,
            request = {
                requests += it.toList()
                permissionNeeded(it)
            },
            permission = {
                // Simulate an independent old journal entry becoming available while
                // a previously started refresh/restore reaches reconciliation.
                val duringPermission = withTimeout(5_000) {
                    manager.beginDeletion(listOf(legacy.uri))
                    reconcileRecycleBinDeletion(manager) { pending ->
                        assertEquals(listOf(legacy.uri), pending)
                        DeletionVerification(setOf(legacy.uri), emptySet(), emptySet())
                    }
                }
                assertEquals(setOf(legacy.uri), duringPermission.deleted)
                assertEquals(setOf(selected.uri), duringPermission.unknown)
                assertEquals(listOf(selected.uri), manager.pendingDeletionUris())
                val restore = withTimeout(5_000) { manager.removeBatchRecords(listOf(selected), emptyList()) }
                assertTrue(restore.restored.isEmpty())
                assertEquals(0, restore.alreadyRestored)
                assertEquals(listOf(selected), manager.loadRecycleBin())
                approved
            },
            verify = {
                resultQueries++
                assertEquals(listOf(selected.uri), it)
                DeletionVerification(setOf(selected.uri), emptySet(), emptySet())
            },
            selectedRecords = listOf(selected),
            onDeleted = { completed += it }
        )
        assertEquals(listOf(listOf(selected.uri)), requests)
        assertEquals(if (approved) 1 else 0, resultQueries)
        assertEquals(!approved, summary.cancelled)
        assertEquals(if (approved) setOf(selected.uri) else emptySet<Uri>(), summary.deleted)
        assertEquals(if (approved) emptySet<Uri>() else setOf(selected.uri), summary.remaining)
        assertEquals(if (approved) listOf(setOf(selected.uri)) else emptyList<Set<Uri>>(), completed)
        assertTrue(manager.pendingDeletionUris().isEmpty())
        if (!approved) {
            assertEquals(listOf(selected), manager.removeBatchRecords(listOf(selected), emptyList()).restored)
        }
        val reopened = RecycleBinManager(records, journal)
        assertTrue(reopened.loadRecycleBin().isEmpty())
        assertTrue(reopened.pendingDeletionUris().isEmpty())
    }

    @Test fun concurrentRecoveriesDoNotClaimTheSameJournalOrClearANewerRequest() = runBlocking {
        val records = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(records, journal)
        val (old, independent, selected) = manager.addBatchToRecycleBin(
            listOf(volumePhoto(1), volumePhoto(2), volumePhoto(3))
        ).added
        manager.beginDeletion(listOf(old.uri))
        val firstQueryStarted = CompletableDeferred<Unit>()
        val finishFirstQuery = CompletableDeferred<Unit>()
        val first = async {
            reconcileRecycleBinDeletion(manager) { pending ->
                assertEquals(listOf(old.uri), pending)
                firstQueryStarted.complete(Unit)
                finishFirstQuery.await()
                DeletionVerification(emptySet(), pending.toSet(), emptySet())
            }
        }
        try {
            withTimeout(5_000) { firstQueryStarted.await() }
            val result = withTimeout(5_000) {
                manager.beginDeletion(listOf(independent.uri))
                deleteRecycleBinBatch(
                    uris = listOf(selected.uri),
                    manager = manager,
                    request = { permissionNeeded(it) },
                    permission = {
                        val second = reconcileRecycleBinDeletion(manager) { pending ->
                            assertEquals(listOf(independent.uri), pending)
                            DeletionVerification(pending.toSet(), emptySet(), emptySet())
                        }
                        assertEquals(setOf(independent.uri), second.deleted)
                        assertEquals(setOf(old.uri, selected.uri), second.unknown)
                        finishFirstQuery.complete(Unit)
                        assertEquals(setOf(old.uri), first.await().existing)
                        assertEquals(listOf(selected.uri), manager.pendingDeletionUris())
                        assertEquals(listOf(old, selected), manager.loadRecycleBin())
                        false
                    },
                    verify = { error("Denied permission must not run a result query") },
                    selectedRecords = listOf(selected)
                )
            }
            assertEquals(BatchDeleteResult.Cancelled, result)
            assertTrue(RecycleBinManager(records, journal).pendingDeletionUris().isEmpty())
            assertEquals(listOf(old, selected), manager.loadRecycleBin())
        } finally {
            finishFirstQuery.complete(Unit)
        }
    }

    @Test fun requestThrowOrCancellationReleasesClaimForRecoveryInTheSameManager() = runBlocking {
        val failures = listOf(IllegalStateException("Injected request failure"), CancellationException("Request cancelled"))
        for (failure in failures) {
            val records = MemoryRecycleBinStorage()
            val journal = MemoryRecycleBinStorage()
            val manager = RecycleBinManager(records, journal)
            val selected = manager.addBatchToRecycleBin(listOf(volumePhoto(1))).added.single()

            try {
                deleteRecycleBinBatch(
                    uris = listOf(selected.uri),
                    manager = manager,
                    request = { throw failure },
                    permission = { error("Request did not return a permission result") },
                    verify = { error("Request did not return a deletion result") },
                    selectedRecords = listOf(selected)
                )
                fail("Request failure must propagate")
            } catch (caught: Exception) {
                assertSame(failure, caught)
            }

            assertEquals(listOf(selected.uri), manager.pendingDeletionUris())
            assertTrue(manager.removeBatchRecords(listOf(selected), emptyList()).restored.isEmpty())
            val recovered = withTimeout(5_000) {
                reconcileRecycleBinDeletion(manager) { pending ->
                    assertEquals(listOf(selected.uri), pending)
                    DeletionVerification(emptySet(), pending.toSet(), emptySet())
                }
            }
            assertEquals(setOf(selected.uri), recovered.existing)
            assertTrue(recovered.unknown.isEmpty())
            assertTrue(RecycleBinManager(records, journal).pendingDeletionUris().isEmpty())
            assertEquals(listOf(selected), manager.removeBatchRecords(listOf(selected), emptyList()).restored)
        }
    }

    @Test fun cancellingRequestCoroutineReleasesClaimButKeepsItsJournal() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val selected = manager.addBatchToRecycleBin(listOf(volumePhoto(1))).added.single()
        val requested = CompletableDeferred<Unit>()
        val deleting = async {
            deleteRecycleBinBatch(
                uris = listOf(selected.uri),
                manager = manager,
                request = {
                    requested.complete(Unit)
                    awaitCancellation()
                },
                permission = { error("Cancelled request did not return a permission result") },
                verify = { error("Cancelled request did not return a deletion result") },
                selectedRecords = listOf(selected)
            )
        }
        withTimeout(5_000) {
            requested.await()
            deleting.cancelAndJoin()
        }
        assertEquals(listOf(selected.uri), manager.pendingDeletionUris())
        assertEquals(listOf(selected), manager.loadRecycleBin())
        val recovered = withTimeout(5_000) {
            reconcileRecycleBinDeletion(manager) { pending ->
                assertEquals(listOf(selected.uri), pending)
                DeletionVerification(emptySet(), pending.toSet(), emptySet())
            }
        }
        assertEquals(setOf(selected.uri), recovered.existing)
        assertTrue(recovered.unknown.isEmpty())
        assertTrue(manager.pendingDeletionUris().isEmpty())
        assertEquals(listOf(selected), manager.loadRecycleBin())
    }

    private fun permissionNeeded(uris: List<Uri>): FileOperationManager.DeleteResult.NeedsPermission {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val sender = android.app.PendingIntent.getBroadcast(context, 9,
            android.content.Intent("active-bin-delete"), android.app.PendingIntent.FLAG_IMMUTABLE).intentSender
        return FileOperationManager.DeleteResult.NeedsPermission(sender, uris)
    }

    @Test fun restoreDuringSelectionVerificationWinsBeforeDeletionClaim() = runBlocking {
        val records = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(records, journal)
        val photo = volumePhoto(1)
        val selected = manager.addBatchToRecycleBin(listOf(photo)).added.single()
        var checks = 0

        val summary = deleteRecycleBinSelection(
            uris = listOf(selected.uri),
            manager = manager,
            request = { error("Restored receipt must never reach physical deletion") },
            permission = { error("No permission prompt for a restored receipt") },
            verify = { error("No deletion to reconcile") },
            onDeleted = { error("No physical deletion to report") },
            selectedRecords = listOf(selected),
            verifySelection = { receipts ->
                assertEquals(listOf(selected), receipts)
                checks++
                // Deterministic interleaving. A verification performed under the bin lock
                // would prevent the restore from claiming this receipt.
                val restore = withTimeout(5_000) {
                    manager.removeBatchRecords(restorable = listOf(selected), missing = emptyList())
                }
                assertEquals(listOf(selected), restore.restored)
                true
            }
        )

        assertEquals(1, checks)
        assertTrue(summary.deleted.isEmpty())
        assertEquals(setOf(selected.uri), summary.remaining)
        assertFalse(summary.cancelled)
        val reopened = RecycleBinManager(records, journal)
        assertTrue(reopened.loadRecycleBin().isEmpty())
        assertTrue(reopened.pendingDeletionUris().isEmpty())
    }

    @Test fun staleSelectionCannotDeleteSameUriFromNewRecycleBatch() = runBlocking {
        val records = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(records, journal)
        val photo = volumePhoto(1)
        val oldReceipt = manager.addBatchToRecycleBin(listOf(photo)).added.single()
        val restored = manager.removeBatchRecords(restorable = listOf(oldReceipt), missing = emptyList())
        assertEquals(listOf(oldReceipt), restored.restored)
        val newReceipt = manager.addBatchToRecycleBin(listOf(photo)).added.single()
        assertEquals(oldReceipt.uri, newReceipt.uri)
        assertTrue(newReceipt.deletedAt > oldReceipt.deletedAt)
        val before = records.content

        val summary = deleteRecycleBinSelection(
            uris = listOf(oldReceipt.uri),
            manager = manager,
            request = { error("Old receipt must never delete a new recycle record") },
            permission = { error("No permission prompt for a stale receipt") },
            verify = { error("No deletion to reconcile") },
            onDeleted = { error("No physical deletion to report") },
            selectedRecords = listOf(oldReceipt),
            verifySelection = { true }
        )

        assertTrue(summary.deleted.isEmpty())
        assertEquals(setOf(oldReceipt.uri), summary.remaining)
        assertFalse(summary.cancelled)
        assertEquals(before, records.content)
        val reopened = RecycleBinManager(records, journal)
        assertEquals(listOf(newReceipt), reopened.loadRecycleBin())
        assertTrue(reopened.pendingDeletionUris().isEmpty())
    }

    @Test fun deletionClaimBlocksRestoreUntilSystemPermissionIsDenied() = runBlocking {
        val records = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(records, journal)
        val selected = manager.addBatchToRecycleBin(listOf(volumePhoto(1))).added.single()
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val sender = android.app.PendingIntent.getBroadcast(context, 8,
            android.content.Intent("bin-deletion-claim"), android.app.PendingIntent.FLAG_IMMUTABLE).intentSender
        var requests = 0
        var permissionPrompts = 0
        val summary = deleteRecycleBinSelection(
            uris = listOf(selected.uri),
            manager = manager,
            request = { uris ->
                requests++
                assertEquals(listOf(selected.uri), uris)
                // Reopen from persisted storage to prove the claim precedes the request.
                assertEquals(uris, RecycleBinManager(records, journal).pendingDeletionUris())
                val restore = withTimeout(5_000) {
                    manager.removeBatchRecords(restorable = listOf(selected), missing = emptyList())
                }
                assertTrue(restore.restored.isEmpty())
                assertEquals(0, restore.alreadyRestored)
                assertEquals(listOf(selected), manager.loadRecycleBin())
                FileOperationManager.DeleteResult.NeedsPermission(sender, uris)
            },
            permission = {
                permissionPrompts++
                assertEquals(listOf(selected.uri), manager.pendingDeletionUris())
                false
            },
            verify = { error("Do not query the result of an unapproved request") },
            onDeleted = { error("No physical deletion to report") },
            selectedRecords = listOf(selected),
            verifySelection = { true }
        )

        assertEquals(1, requests)
        assertEquals(1, permissionPrompts)
        assertTrue(summary.cancelled)
        assertTrue(summary.deleted.isEmpty())
        assertEquals(setOf(selected.uri), summary.remaining)
        val reopened = RecycleBinManager(records, journal)
        assertTrue(reopened.pendingDeletionUris().isEmpty())
        assertEquals(listOf(selected), reopened.loadRecycleBin())
        assertEquals(listOf(selected), reopened.removeBatchRecords(listOf(selected), emptyList()).restored)
        assertTrue(reopened.loadRecycleBin().isEmpty())
    }

    @Test fun mediaVersionMismatchLeavesSelectedReceiptAndExistingJournalAccurate() = runBlocking {
        val records = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(records, journal)
        val (selected, earlier) = manager.addBatchToRecycleBin(listOf(volumePhoto(1), volumePhoto(2))).added
        manager.beginDeletion(listOf(earlier.uri))
        val recordContents = records.content
        var checks = 0
        var recoveries = 0

        val summary = deleteRecycleBinSelection(
            uris = listOf(selected.uri),
            manager = manager,
            request = { error("An unverified media version must never reach physical deletion") },
            permission = { error("No permission prompt for an unverified version") },
            verify = { pending ->
                assertEquals(listOf(earlier.uri), pending)
                DeletionVerification(emptySet(), emptySet(), pending.toSet())
            },
            onRecovered = { result ->
                recoveries++
                assertEquals(setOf(earlier.uri), result.unknown)
                assertTrue(result.deleted.isEmpty())
            },
            onDeleted = { error("No physical deletion to report") },
            selectedRecords = listOf(selected),
            verifySelection = { receipts ->
                checks++
                assertEquals(listOf(selected), receipts)
                assertEquals(listOf(earlier.uri), manager.pendingDeletionUris())
                false
            }
        )

        assertEquals(1, checks)
        assertEquals(1, recoveries)
        assertTrue(summary.deleted.isEmpty())
        assertEquals(setOf(selected.uri), summary.remaining)
        assertFalse(summary.cancelled)
        assertNotNull(summary.error)
        assertEquals(recordContents, records.content)
        val reopened = RecycleBinManager(records, journal)
        assertEquals(listOf(selected, earlier), reopened.loadRecycleBin())
        assertEquals(listOf(earlier.uri), reopened.pendingDeletionUris())
    }

    private suspend fun mixedSelectionKeepsPendingUnknown(outcome: String) {
        val records = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(records, journal)
        val unknown = volumePhoto(1)
        val other = volumePhoto(2)
        manager.addAllToRecycleBin(listOf(unknown, other))
        manager.beginDeletion(listOf(unknown.uri))
        val requests = mutableListOf<List<Uri>>()
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val sender = android.app.PendingIntent.getBroadcast(context, 3,
            android.content.Intent("mixed-delete"), android.app.PendingIntent.FLAG_IMMUTABLE).intentSender
        val summary = deleteRecycleBinSelection(listOf(unknown.uri, other.uri), manager,
            request = {
                requests += it.toList()
                when (outcome) {
                    "success" -> FileOperationManager.DeleteResult.Success(it.toSet())
                    "error" -> FileOperationManager.DeleteResult.Error("Injected service error", DeleteFailureKind.SERVICE)
                    else -> FileOperationManager.DeleteResult.NeedsPermission(sender, it)
                }
            },
            permission = { false },
            verify = { DeletionVerification(emptySet(), emptySet(), it.toSet()) })
        // Rebuilding the manager must retain both the unresolved record and its old intent.
        val rebuilt = RecycleBinManager(records, journal)
        assertEquals(listOf(unknown.uri), rebuilt.pendingDeletionUris())
        assertEquals(listOf(listOf(other.uri)), requests)
        assertEquals(if (outcome == "success") setOf(other.uri) else emptySet<Uri>(), summary.deleted)
        assertEquals(if (outcome == "success") setOf(unknown.uri) else setOf(unknown.uri, other.uri), summary.remaining)
        assertEquals(outcome == "cancel", summary.cancelled)
        assertEquals(outcome == "error", summary.error != null)
        assertEquals(if (outcome == "success") listOf(unknown.uri) else listOf(unknown.uri, other.uri),
            rebuilt.loadRecycleBin().map { it.uri })
    }

    @Test fun selectedPendingUnknownIsIsolatedFromSuccessfulDeletion() = runBlocking {
        mixedSelectionKeepsPendingUnknown("success")
    }

    @Test fun selectedPendingUnknownSurvivesUnrelatedServiceError() = runBlocking {
        mixedSelectionKeepsPendingUnknown("error")
    }

    @Test fun selectedPendingUnknownSurvivesUnrelatedPermissionCancellation() = runBlocking {
        mixedSelectionKeepsPendingUnknown("cancel")
    }

    @Test fun unselectedPendingUnknownDoesNotCountAsRemaining() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val unknown = volumePhoto(1)
        val selected = volumePhoto(2)
        manager.addAllToRecycleBin(listOf(unknown, selected))
        manager.beginDeletion(listOf(unknown.uri))
        val summary = deleteRecycleBinSelection(listOf(selected.uri), manager,
            request = { FileOperationManager.DeleteResult.Success(it.toSet()) },
            permission = { error("Unexpected permission") },
            verify = { DeletionVerification(emptySet(), emptySet(), it.toSet()) })
        assertEquals(setOf(selected.uri), summary.deleted)
        assertTrue(summary.remaining.isEmpty())
        assertEquals(listOf(unknown.uri), manager.pendingDeletionUris())
    }

    @Test fun pendingUnknownCanLaterResolveExistingOrDeletedWithoutReissuingUnknown() = runBlocking {
        for (wasDeleted in listOf(false, true)) {
            val records = MemoryRecycleBinStorage()
            val journal = MemoryRecycleBinStorage()
            var manager = RecycleBinManager(records, journal)
            val photo = volumePhoto(1)
            manager.addToRecycleBin(photo)
            manager.beginDeletion(listOf(photo.uri))
            val requests = mutableListOf<List<Uri>>()
            val unknown = deleteRecycleBinSelection(listOf(photo.uri), manager,
                request = { requests += it.toList(); FileOperationManager.DeleteResult.Success(it.toSet()) },
                permission = { false },
                verify = { DeletionVerification(emptySet(), emptySet(), it.toSet()) })
            assertTrue(requests.isEmpty())
            assertEquals(setOf(photo.uri), unknown.remaining)
            manager = RecycleBinManager(records, journal)
            val resolved = deleteRecycleBinSelection(listOf(photo.uri), manager,
                request = { requests += it.toList(); FileOperationManager.DeleteResult.Success(it.toSet()) },
                permission = { false },
                verify = {
                    if (wasDeleted) DeletionVerification(it.toSet(), emptySet(), emptySet())
                    else DeletionVerification(emptySet(), it.toSet(), emptySet())
                })
            assertEquals(if (wasDeleted) emptyList<List<Uri>>() else listOf(listOf(photo.uri)), requests)
            assertTrue(resolved.remaining.isEmpty())
            assertTrue(manager.pendingDeletionUris().isEmpty())
            assertTrue(manager.loadRecycleBin().isEmpty())
        }
    }

    @Test fun saveFailureStopsTaskAndRecoveryNeverDeletesAgain() = runBlocking {
        val records = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(records, journal)
        val photo = fixturePhoto(1)
        manager.addToRecycleBin(photo)
        var requests = 0
        try {
            deleteRecycleBinBatch(listOf(photo.uri), manager,
                request = {
                    requests++
                    records.failWrite = true
                    FileOperationManager.DeleteResult.Success(it.toSet())
                }, permission = { error("Unexpected permission") },
                verify = { error("Unexpected query") })
            fail("Must report record commit failure")
        } catch (e: RecycleBinCommitException) {
            assertEquals(setOf(photo.uri), e.physicallyDeleted)
        }
        assertEquals(listOf(photo.uri), manager.pendingDeletionUris())
        assertEquals(listOf(1L), manager.loadRecycleBin().map { it.id })
        records.failWrite = false
        val recovered = reconcileRecycleBinDeletion(manager) {
            DeletionVerification(it.toSet(), emptySet(), emptySet())
        }
        assertEquals(setOf(photo.uri), recovered.deleted)
        assertTrue(manager.loadRecycleBin().isEmpty())
        assertTrue(manager.pendingDeletionUris().isEmpty())
        assertEquals(1, requests)
    }

    @Test fun journalCommitFailureCanBeReconciledIdempotently() = runBlocking {
        val records = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage()
        val manager = RecycleBinManager(records, journal)
        val uri = fixturePhoto(1).uri
        manager.addToRecycleBin(fixturePhoto(1))
        try {
            deleteRecycleBinBatch(listOf(uri), manager, request = {
                journal.failWrite = true
                FileOperationManager.DeleteResult.Success(it.toSet())
            }, permission = { false }, verify = { error("Unused") })
            fail("Journal commit failure must be visible")
        } catch (expected: RecycleBinCommitException) { }
        assertTrue(manager.loadRecycleBin().isEmpty())
        journal.failWrite = false
        reconcileRecycleBinDeletion(manager) { DeletionVerification(it.toSet(), emptySet(), emptySet()) }
        assertTrue(manager.pendingDeletionUris().isEmpty())
        assertTrue(manager.loadRecycleBin().isEmpty())
    }

    @Test fun failedJournalPreparationDoesNotRequestDeletion() = runBlocking {
        val records = MemoryRecycleBinStorage()
        val journal = MemoryRecycleBinStorage().apply { failWrite = true }
        val manager = RecycleBinManager(records, journal)
        manager.addToRecycleBin(fixturePhoto(1))
        try {
            deleteRecycleBinBatch(listOf(fixturePhoto(1).uri), manager,
                request = { fail("No irreversible request before journal"); error("Unused") },
                permission = { false }, verify = { error("Unused") })
            fail("Expected failure")
        } catch (expected: RecycleBinPersistenceException) { }
        assertEquals(1, manager.getRecycleBinCount())
    }

    @Test fun globalErrorsAreNotSplitAndStopAfterOneRequest() = runBlocking {
        for (kind in listOf(DeleteFailureKind.PERMISSION, DeleteFailureKind.SERVICE, DeleteFailureKind.UNKNOWN)) {
            val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
            val photos = (1L..250L).map { fixturePhoto(it) }
            manager.addAllToRecycleBin(photos)
            var calls = 0
            val summary = deleteInBatches(photos.map { it.uri }, deleteBatch = { batch ->
                deleteRecycleBinBatch(batch, manager, request = {
                    calls++
                    FileOperationManager.DeleteResult.Error("Injected global failure", kind)
                }, permission = { false }, verify = { error("Unused") })
            }, onDeleted = { fail("No deleted photos") })
            assertEquals(1, calls)
            assertEquals(250, summary.remaining.size)
            assertEquals(250, manager.getRecycleBinCount())
            assertTrue(manager.pendingDeletionUris().isEmpty())
        }
    }

    @Test fun invalidItemIsIsolatedWithoutLosingOtherRecords() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val photos = (1L..4L).map { fixturePhoto(it) }
        val bad = photos[1].uri
        manager.addAllToRecycleBin(photos)
        val summary = deleteInBatches(photos.map { it.uri }, deleteBatch = { batch ->
            deleteRecycleBinBatch(batch, manager, request = {
                if (bad in it) FileOperationManager.DeleteResult.Error("Invalid URI", DeleteFailureKind.INVALID_REQUEST)
                else FileOperationManager.DeleteResult.Success(it.toSet())
            }, permission = { false }, verify = { error("Unused") })
        }, onDeleted = {})
        assertEquals(setOf(bad), summary.remaining)
        assertEquals(listOf(2L), manager.loadRecycleBin().map { it.id })
    }

    @Test fun recoveryKeepsUnknownAndExistingPhotosDistinct() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val photos = (1L..3L).map { fixturePhoto(it) }
        manager.addAllToRecycleBin(photos)
        manager.beginDeletion(photos.map { it.uri })
        val recovered = reconcileRecycleBinDeletion(manager) {
            DeletionVerification(setOf(photos[0].uri), setOf(photos[1].uri), setOf(photos[2].uri))
        }
        assertEquals(setOf(photos[2].uri), recovered.unknown)
        assertEquals(listOf(2L, 3L), manager.loadRecycleBin().map { it.id })
        assertEquals(listOf(photos[2].uri), manager.pendingDeletionUris())
    }

    @Test fun cancelledCoroutineLeavesJournalForLaterRecovery() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val uri = fixturePhoto(1).uri
        manager.addToRecycleBin(fixturePhoto(1))
        try {
            deleteRecycleBinBatch(listOf(uri), manager,
                request = { throw CancellationException("Activity disposed") },
                permission = { false }, verify = { error("Unused") })
            fail("Cancellation must propagate")
        } catch (expected: CancellationException) { }
        assertEquals(listOf(uri), manager.pendingDeletionUris())
        reconcileRecycleBinDeletion(manager) { DeletionVerification(emptySet(), it.toSet(), emptySet()) }
        assertEquals(1, manager.getRecycleBinCount())
        assertTrue(manager.pendingDeletionUris().isEmpty())
    }

    @Test fun unknownPermissionResultStopsFurtherDeletionAndKeepsJournal() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val photos = (1L..101L).map { fixturePhoto(it) }
        manager.addAllToRecycleBin(photos)
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val sender = android.app.PendingIntent.getBroadcast(context, 1, android.content.Intent("test-delete"),
            android.app.PendingIntent.FLAG_IMMUTABLE).intentSender
        var requests = 0
        val summary = deleteInBatches(photos.map { it.uri }, deleteBatch = { batch ->
            deleteRecycleBinBatch(batch, manager,
                request = { requests++; FileOperationManager.DeleteResult.NeedsPermission(sender, it) },
                permission = { true },
                verify = { DeletionVerification(setOf(it.first()), emptySet(), it.drop(1).toSet()) })
        }, onDeleted = {})
        assertEquals(1, requests)
        assertEquals(1, summary.deleted.size)
        assertNotNull(summary.error)
        assertEquals(99, manager.pendingDeletionUris().size)
        assertEquals(100, manager.getRecycleBinCount())
    }

    @Test fun systemCancellationLeavesRecordsAndClearsUnissuedRecoveryWork() = runBlocking {
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        val photo = fixturePhoto(1)
        manager.addToRecycleBin(photo)
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val sender = android.app.PendingIntent.getBroadcast(context, 2, android.content.Intent("cancel-delete"),
            android.app.PendingIntent.FLAG_IMMUTABLE).intentSender
        val result = deleteRecycleBinBatch(listOf(photo.uri), manager,
            request = { FileOperationManager.DeleteResult.NeedsPermission(sender, it) },
            permission = { false }, verify = { error("Must not verify an unapproved request") })
        assertEquals(BatchDeleteResult.Cancelled, result)
        assertEquals(1, manager.getRecycleBinCount())
        assertTrue(manager.pendingDeletionUris().isEmpty())
    }

    @Test
    fun twoThousandOneRecycleRecordsSplitThroughProductionComposition() = runBlocking {
        // C2/T04 登记候选（回收站入口，仅测试）：2001 条回收站记录经生产组合
        // （deleteRecycleBinSelection = deleteInBatches + deleteRecycleBinBatch，
        // 即回收站 UI 批量清除的实际形态）分批——每请求 ≤100 项、顺序无丢失
        // 重复、逐批授权+核验、已确认 2000 条按批落盘（增量交付 20 次）、
        // 末批服务错误停止且不把整体结果当每项结果。SERVICE 停止后续批与
        // SERVICE 不可拆分分别由 globalErrorsAreNotSplitAndStopAfterOneRequest
        // 与 BatchDeletionTest 套件层钉死，此处不重复。
        val all = (1..2001).map { volumePhoto(it.toLong()) }
        val manager = RecycleBinManager(MemoryRecycleBinStorage(), MemoryRecycleBinStorage())
        manager.addAllToRecycleBin(all)

        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val sender = android.app.PendingIntent.getBroadcast(context, 7,
            android.content.Intent("recycle-bin-2001"), android.app.PendingIntent.FLAG_IMMUTABLE).intentSender
        val requests = mutableListOf<List<Uri>>()
        val delivered = mutableListOf<Set<Uri>>()

        val summary = deleteRecycleBinSelection(
            uris = all.map { it.uri },
            manager = manager,
            request = { uris ->
                requests += uris
                if (uris.size == 1) {
                    // 末批（1 条）服务错误：不可拆分失败并停止。
                    FileOperationManager.DeleteResult.Error("删除服务不可用", DeleteFailureKind.SERVICE)
                } else {
                    FileOperationManager.DeleteResult.NeedsPermission(sender, uris)
                }
            },
            permission = { true },
            verify = { DeletionVerification(it.toSet(), emptySet(), emptySet()) },
            onDeleted = { delivered += it }
        )

        val allUris = all.map { it.uri }
        assertEquals(21, requests.size)
        assertEquals((1..20).map { 100 }, requests.take(20).map { it.size })
        assertEquals(1, requests.last().size)
        assertEquals(allUris, requests.flatten())
        // 按项结果逐批更新回收站记录：前 2000 条已出站，仅末条留存；无悬挂 journal。
        assertEquals(allUris.dropLast(1).toSet(), summary.deleted)
        assertEquals(setOf(allUris[2000]), summary.remaining)
        assertEquals(false, summary.cancelled)
        assertEquals("删除服务不可用", summary.error)
        assertEquals(20, delivered.size)
        assertEquals(allUris.dropLast(1), delivered.flatten())
        assertEquals(2000, delivered.flatten().toSet().size)
        assertEquals(listOf(allUris[2000]), manager.loadRecycleBin().map { it.uri })
        assertTrue(manager.pendingDeletionUris().isEmpty())
    }
}
