package com.tabula.v3

import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Choreographer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import com.tabula.v3.data.balance.PendingDelete
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.ui.components.BatchReceipt
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.components.UNDO_SNACKBAR_DURATION_MS
import com.tabula.v3.ui.screens.ActionReport
import com.tabula.v3.ui.screens.DeckProgress
import com.tabula.v3.ui.screens.DeckScreen
import com.tabula.v3.ui.theme.TabulaTheme
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Test

/**
 * Real Deck, gestures and snackbar clock. The recommendation, persistence and bin boundaries
 * are in-memory spies. Uses only packaged artwork: no MediaStore read, write or delete request.
 */
class ModeBoundaryDeviceTest : ViewerGlassDeviceFixture() {
    private val first = RecommendMode.RANDOM_WALK
    private val second = RecommendMode.SIMILAR
    private val zero = BatchReceipt(0, 0, 0, 0, 0, 0)
    private val key = mutableIntStateOf(0)
    private var appliedKey = -1
    private val recommendations = mutableListOf<RecommendMode>()
    private val writes = mutableListOf<Pair<RecommendMode, List<Long>>>()
    private val batches = mutableListOf<List<Long>>()
    private val cooldown = CopyOnWriteArrayList<List<Long>>() // Called on IO.
    private val removes = mutableListOf<PendingDelete>()
    private var report: ActionReport? = null
    private var receiptAtRefresh: BatchReceipt? = null
    private var unexpected = false
    private val progress = DeckProgress { mode, rows -> writes.add(mode to rows.map { it.id }) }

    @Test fun timeoutWaitsForWriteBeforeModeRefresh() = exercise(undo = false)
    @Test fun undoDoesNotInsertOldPhotoIntoNewMode() = exercise(undo = true)

    @Test
    fun manualNextRejectsLateRecommendationFromReplacedLibrary() {
        checkTestDevice()
        val rows = testPhotos()
        val old = rows.take(3)
        val obsolete = rows.drop(3)
        val removed = obsolete.first()
        val fresh = obsolete.drop(1)
        val oldIds = old.map { it.id }
        val freshIds = fresh.map { it.id }
        val replaced = rows.filterNot { it == removed }
        val completedOld = zero.copy(reviewed = old.size)
        val library = mutableStateOf(rows)
        var appliedLibrary: List<ImageFile>? = null
        val requests = mutableListOf<List<ImageFile>>()
        val finishStale = CompletableDeferred<Unit>()
        val finishFresh = CompletableDeferred<Unit>()
        var staleReturned = false
        var advances = 0
        val fronts = linkedSetOf<String>()
        val watchFront = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                CardLiveBadgeProbe.active?.invoke()?.photoUri?.let(fronts::add)
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        fun raceState() = diagnostics() + main {
            " inputs=${requests.map { batch -> batch.map { it.id } }}" +
                " returned=$staleReturned advances=$advances rendered=$fronts"
        }
        fun awaitRaceState(description: String, condition: () -> Boolean) =
            await(description, diagnostics = ::raceState) { main(condition) }

        check(main { !CardLiveBadgeProbe.enabled && CardLiveBadgeProbe.active == null })
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { host ->
                    CardLiveBadgeProbe.enabled = true
                    progress.begin(first, resumed = false, persist = true)
                    host.setContent {
                        val snapshot = library.value
                        SideEffect { appliedLibrary = snapshot }
                        TabulaTheme(darkTheme = false, liquidGlassEnabled = true) {
                            DeckScreen(
                                allImages = snapshot, allImagesForCleanup = snapshot,
                                libraryReady = true, libraryIsCurrent = { true },
                                batchSize = old.size, isLoading = false, progress = progress, swipeStyle = SwipeStyle.DRAW,
                                getRecommendedBatch = { eligible, _ ->
                                    requests.add(eligible)
                                    when (requests.size) {
                                        1 -> old
                                        2 -> {
                                            finishStale.await()
                                            staleReturned = true
                                            obsolete
                                        }
                                        3 -> {
                                            finishFresh.await()
                                            eligible.filter { it.id !in oldIds }
                                        }
                                        else -> error("Unexpected recommendation attempt ${requests.size}")
                                    }
                                },
                                onBatchAdvanced = {
                                    advances++
                                    progress.begin(first, resumed = false, persist = true)
                                },
                                onBatchChanged = { published -> batches.add(published.map { it.id }) },
                                onRemove = { _, _ -> unexpected = true },
                                onNavigateToSettings = { unexpected = true },
                                onNavigateToTrash = { unexpected = true }
                            )
                        }
                    }
                }
                val original = checkNotNull(main { progress.current })
                old.forEach { photo -> advance(front(photo)) }
                await("old completion receipt is ready", diagnostics = ::raceState) {
                    nextBatchButton() != null && visibleText("已处理 ${old.size} 张照片")
                }
                awaitRaceState("old completion is durable") {
                    original.receipt == completedOld && writes.lastOrNull() == (first to emptyList<Long>()) &&
                        batches.lastOrNull() == oldIds && requests == listOf(rows) && advances == 0
                }
                val savedOldWrites = main { writes.toList() }
                val initialPublicationCount = main { batches.size }
                tapNextBatch()
                awaitRaceState("second request suspended with old rows") { requests == listOf(rows, rows) }

                // Only swap the media lists. Permission readiness and the recommendation
                // refresh key stay unchanged, and the completed batch itself remains valid.
                main {
                    Choreographer.getInstance().postFrameCallback(watchFront)
                    library.value = replaced
                }
                awaitRaceState("replacement library applied before returning the stale result") {
                    appliedLibrary === replaced && progress.current === original &&
                        original.receipt == completedOld && writes == savedOldWrites
                }
                finishStale.complete(Unit)
                await("obsolete request rejected, or fresh request entered", diagnostics = ::raceState) {
                    main { staleReturned } && (main { advances != 0 || requests.size >= 3 } || nextBatchButton() != null)
                }
                check(main {
                    advances == 0 && progress.current === original && original.receipt == completedOld &&
                        writes == savedOldWrites && batches.drop(initialPublicationCount).all { it == oldIds } &&
                        removed.uri.toString() !in fronts
                }) { "Obsolete result was published: ${raceState()}" }
                if (main { requests.size == 2 }) {
                    check(visibleText("已处理 ${old.size} 张照片"))
                    tapNextBatch()
                }
                awaitRaceState("retry uses exactly the replacement library") {
                    requests == listOf(rows, rows, replaced) && advances == 0 &&
                        progress.current === original && writes == savedOldWrites
                }

                finishFresh.complete(Unit)
                val firstFresh = front(fresh.first())
                awaitRaceState("one fresh batch published with an empty receipt") {
                    advances == 1 && batches.lastOrNull() == freshIds &&
                        writes == savedOldWrites + (first to freshIds) &&
                        progress.current !== original && progress.current?.receipt == zero
                }
                advance(firstFresh)
                front(fresh.last())
                awaitRaceState("only the new batch advances") {
                    advances == 1 && original.receipt == completedOld &&
                        progress.current?.receipt == zero.copy(reviewed = 1) &&
                        writes == savedOldWrites + listOf(first to freshIds, first to freshIds.drop(1)) &&
                        batches.drop(initialPublicationCount).all { it == freshIds } &&
                        removed.uri.toString() !in fronts && !unexpected
                }
                println("ModeBoundary manual next refreshed advances=$advances ${raceState()}")
            }
        } finally {
            main {
                Choreographer.getInstance().removeFrameCallback(watchFront)
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
        }
    }

    private fun visibleText(text: String) = nodes().any {
        it.packageName?.toString() == ctx.packageName && it.isVisibleToUser && it.text?.toString() == text
    }

    private fun nextBatchButton(): Rect? = nodes().asSequence().filter {
        it.packageName?.toString() == ctx.packageName && it.isVisibleToUser && it.text?.toString() == "再来一组"
    }.mapNotNull { text ->
        generateSequence(text) { it.parent }.firstOrNull { it.isClickable && it.isEnabled && it.isVisibleToUser }
    }.firstOrNull()?.let(::bounds)?.takeUnless { it.isEmpty }

    private fun tapNextBatch() {
        var target: Rect? = null
        await("enabled next batch action") {
            target = nextBatchButton()
            target != null
        }
        checkNotNull(target).let { tap(it.centerX(), it.centerY()) }
    }

    @Test
    fun cancelledModeChangeRetriesOnRefreshedLibrary() {
        checkTestDevice()
        val all = testPhotos()
        val old = all.take(3)
        val refreshed = all.reversed()
        val next = refreshed.take(3)
        val oldIds = old.map { it.id }
        val nextIds = next.map { it.id }
        val reviewed = zero.copy(reviewed = 1)
        val oldWrites = listOf(first to oldIds, first to oldIds.drop(1))
        val initial = LibraryState(ready = true, rows = all)
        val library = mutableStateOf(initial)
        var appliedLibrary: LibraryState? = null
        val inputs = mutableListOf<List<Long>>()
        val kept = mutableListOf<ImageFile>()
        var cancelled = 0
        fun refreshDiagnostics() = diagnostics() + main {
            " inputs=$inputs cancelled=$cancelled kept=${kept.map { it.id }}"
        }
        fun awaitRefresh(description: String, condition: () -> Boolean) =
            await(description, diagnostics = ::refreshDiagnostics) { main(condition) }
        fun applyLibrary(state: LibraryState) {
            ins.runOnMainSync { library.value = state }
            awaitRefresh("library snapshot applied") { appliedLibrary == state }
        }

        check(main { !CardLiveBadgeProbe.enabled && CardLiveBadgeProbe.active == null })
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { host ->
                    CardLiveBadgeProbe.enabled = true
                    host.setContent {
                        val refresh = key.intValue
                        val snapshot = library.value
                        SideEffect {
                            appliedKey = refresh
                            appliedLibrary = snapshot
                        }
                        TabulaTheme(darkTheme = false, liquidGlassEnabled = true) {
                            DeckScreen(
                                allImages = snapshot.rows, allImagesForCleanup = snapshot.rows,
                                libraryReady = snapshot.ready,
                                libraryIsCurrent = { library.value === snapshot && snapshot.ready },
                                batchSize = 3, isLoading = false,
                                progress = progress, swipeStyle = SwipeStyle.DRAW,
                                recommendModeRefreshKey = refresh,
                                getRecommendedBatch = { rows, size ->
                                    val mode = if (refresh == 0) first else second
                                    recommendations.add(mode)
                                    inputs.add(rows.map { it.id })
                                    if (recommendations == listOf(first, second)) {
                                        try {
                                            awaitCancellation()
                                        } finally {
                                            cancelled++
                                        }
                                    }
                                    val result = if (mode == first) rows.take(size)
                                    else rows.filter { it.id !in oldIds }.take(size)
                                    progress.begin(mode, resumed = false, persist = true)
                                    result
                                },
                                onBatchChanged = { rows -> batches.add(rows.map { it.id }) },
                                onKeep = { kept.add(it) },
                                onRemove = { _, _ -> unexpected = true },
                                onNavigateToSettings = { unexpected = true },
                                onNavigateToTrash = { unexpected = true }
                            )
                        }
                    }
                }
                val firstCard = front(old.first())
                awaitRefresh("old batch persisted") { writes.lastOrNull() == (first to oldIds) }
                val original = requireNotNull(main { progress.current })
                advance(firstCard)
                front(old[1])
                awaitRefresh("old batch has a settled review") {
                    original.receipt == reviewed && writes == oldWrites && kept == listOf(old.first())
                }
                ins.runOnMainSync { key.intValue++ }
                awaitRefresh("replacement request suspended on the original snapshot") {
                    recommendations == listOf(first, second) && inputs.last() == all.map { it.id }
                }

                // Match MainActivity's same-permission refresh: the prior image rows are
                // retained while the next media revision is pending, then replaced on apply.
                applyLibrary(initial.copy(ready = false))
                awaitRefresh("refresh cancelled the in-flight request without committing it") {
                    cancelled == 1 && progress.current === original && original.receipt == reviewed &&
                        writes == oldWrites && batches.lastOrNull() == oldIds
                }
                val applied = LibraryState(ready = true, rows = refreshed)
                applyLibrary(applied)
                awaitRefresh("unchanged mode key retries against refreshed rows") {
                    appliedKey == 1 && recommendations == listOf(first, second, second) &&
                        inputs.last() == refreshed.map { it.id }
                }
                front(next.first())
                val newWrites = oldWrites + (second to nextIds)
                val replacement = requireNotNull(main { progress.current })
                awaitRefresh("replacement persisted with an empty receipt") {
                    replacement !== original && replacement.mode == second &&
                        replacement.receipt == zero && original.receipt == reviewed &&
                        writes == newWrites && batches.lastOrNull() == nextIds
                }

                applyLibrary(applied.copy(ready = false))
                applyLibrary(initial)
                advance(front(next.first()))
                front(next[1])
                awaitRefresh("refresh preserves the new front and only its receipt advances") {
                    progress.current === replacement && replacement.receipt == reviewed &&
                        original.receipt == reviewed && writes == newWrites + (second to nextIds.drop(1)) &&
                        kept == listOf(old.first(), next.first()) && cancelled == 1 &&
                        recommendations == listOf(first, second, second) &&
                        batches.dropWhile { it != nextIds }.all { it == nextIds } && !unexpected
                }
            }
        } finally {
            ins.runOnMainSync {
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
        }
    }

    private data class LibraryState(val ready: Boolean, val rows: List<ImageFile>)

    private fun advance(card: Rect) {
        val reach = card.width() / 4
        swipe(card.centerX() - reach, card.centerY(), card.centerX() + reach, card.centerY())
    }

    private fun checkTestDevice() {
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName == "com.tabula.v3.glass45.rc1")
        check(ins.context.packageName == "${ctx.packageName}.test" &&
            ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1" && Build.HARDWARE in setOf("ranchu", "goldfish"))
    }

    private fun testPhotos() =
        listOf(R.drawable.cat_seq_01, R.drawable.cat_seq_02, R.drawable.cat_seq_03,
            R.drawable.cat_seq_04, R.drawable.cat_seq_05, R.drawable.cat_seq_06).mapIndexed { index, res ->
            ImageFile(
                id = index + 1L, uri = Uri.parse("android.resource://${ctx.packageName}/$res"),
                displayName = "mode-$index.png", dateModified = 1000L, size = 1024L,
                width = 600, height = 600, bucketDisplayName = "ModeTest", volumeName = "synthetic"
            )
        }

    private fun exercise(undo: Boolean) {
        checkTestDevice()
        val all = testPhotos()
        val old = all.take(3)
        val next = all.drop(3)
        val oldIds = old.map { it.id }
        val nextIds = next.map { it.id }
        val pending = zero.copy(pending = 1)
        val settled = if (undo) zero else zero.copy(reviewed = 1, binned = 1)
        check(main { !CardLiveBadgeProbe.enabled && CardLiveBadgeProbe.active == null })
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { host ->
                    CardLiveBadgeProbe.enabled = true
                    host.setContent {
                        val refresh = key.intValue
                        SideEffect { appliedKey = refresh }
                        TabulaTheme(darkTheme = false, liquidGlassEnabled = true) {
                            DeckScreen(
                                allImages = all, batchSize = 3, isLoading = false,
                                progress = progress, swipeStyle = SwipeStyle.DRAW,
                                recommendModeRefreshKey = refresh,
                                getRecommendedBatch = { _, _ ->
                                    val mode = if (refresh == 0) first else second
                                    if (mode == second) receiptAtRefresh = progress.current?.receipt
                                    recommendations.add(mode)
                                    progress.begin(mode, resumed = false, persist = true)
                                    if (mode == first) old else next
                                },
                                onRemoveFromCooldown = { rows -> cooldown.add(rows.map { it.id }) },
                                onBatchChanged = { rows -> batches.add(rows.map { it.id }) },
                                onRemove = { pendingDelete, result ->
                                    removes.add(pendingDelete)
                                    report = result // Deliberately leave the write outstanding.
                                },
                                onNavigateToSettings = { unexpected = true },
                                onNavigateToTrash = { unexpected = true }
                            )
                        }
                    }
                }
                val card = front(old.first())
                awaitState("first saved order") { writes.lastOrNull() == (first to oldIds) }
                val original = requireNotNull(main { progress.current })
                val x = card.centerX()
                swipe(x, card.top + card.height() * 7 / 10, x, card.top + card.height() / 9)
                await("real pending snackbar") { undoButton() != null }
                val entered = SystemClock.uptimeMillis()
                awaitState("old row held for undo") {
                    original.receipt == pending && batches.lastOrNull() == oldIds.drop(1)
                }
                ins.runOnMainSync { key.intValue++ }
                awaitState("refresh applied while pending") { appliedKey == 1 }
                // Let the refresh effect actually run; checking immediately at assignment
                // would pass even if the effect consumed the new key too early.
                front(old[1])
                SystemClock.sleep(200)
                fun held() = main {
                    progress.current === original && original.receipt == pending &&
                        recommendations == listOf(first) && cooldown.isEmpty() &&
                        batches.lastOrNull() == oldIds.drop(1) && writes.all { it == (first to oldIds) }
                }
                check(held() && main { removes.isEmpty() }) { "Refresh overtook undo: ${diagnostics()}" }
                if (undo) {
                    val button = requireNotNull(undoButton())
                    tap(button.centerX(), button.centerY())
                } else {
                    awaitState("single timeout callback") { removes.size == 1 }
                    await("timeout dismissed the snackbar") { undoButton() == null }
                    SystemClock.sleep(350)
                    check(held()) { "Refresh overtook the outstanding IO result: ${diagnostics()}" }
                    val action = main { removes.single() }
                    check(action.image == old.first() && action.originalIndex == 0)
                    ins.runOnMainSync { requireNotNull(report).invoke(DeckProgress.Outcome.BINNED, null) }
                }
                val newFront = front(next.first())
                awaitState("new mode persisted in the expected order") {
                    writes.lastOrNull() == (second to nextIds) && batches.lastOrNull() == nextIds
                }
                // Observe beyond the original timeout. Also inject a late duplicate completion
                // when testing expiry; the old token must never affect the replacement batch.
                if (!undo) ins.runOnMainSync { requireNotNull(report).invoke(DeckProgress.Outcome.FAILED, "late") }
                val remaining = entered + UNDO_SNACKBAR_DURATION_MS + 500 - SystemClock.uptimeMillis()
                if (remaining > 0) SystemClock.sleep(remaining)
                val expectedWrites = buildList {
                    add(first to oldIds)
                    if (!undo) add(first to oldIds.drop(1))
                    add(second to nextIds)
                }
                check(main {
                    original.receipt == settled && receiptAtRefresh == settled &&
                        progress.current !== original && progress.current?.mode == second &&
                        progress.current?.receipt == zero && recommendations == listOf(first, second) &&
                        writes == expectedWrites && removes.size == (if (undo) 0 else 1) &&
                        cooldown.toList() == listOf(oldIds.drop(if (undo) 1 else 2)) &&
                        batches.dropWhile { it != nextIds }.all { it == nextIds } && !unexpected
                }) { "Settlement crossed mode boundary: ${diagnostics()}" }
                // No accessibility queries run while the old timeout elapses.
                // Check the current window, not UiAutomation's cached pre-tap tree.
                val cached = undoButton()
                val cleared = ins.uiAutomation.clearCache()
                val fresh = undoButton()
                android.util.Log.i("UndoFresh", "cached=$cached cleared=$cleared fresh=$fresh")
                check(fresh == null) { "undo still visible at $fresh ${diagnostics()}" }
                front(next.first())
                advance(newFront)
                front(next[1])
                awaitState("only the new mode advances") {
                    writes == expectedWrites + (second to nextIds.drop(1)) &&
                        progress.current?.receipt == zero.copy(reviewed = 1)
                }
                println("ModeBoundary undo=$undo ${diagnostics()}")
            }
        } finally {
            ins.runOnMainSync {
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
        }
    }

    private fun undoButton() = nodes().firstOrNull {
        it.packageName?.toString() == ctx.packageName && it.isVisibleToUser && it.isEnabled &&
            it.text?.toString() == "撤销单张"
    }?.let(::bounds)?.takeUnless { it.isEmpty }

    private fun front(expected: ImageFile): Rect {
        var result: Rect? = null
        awaitState("settled front ${expected.id}") {
            val state = CardLiveBadgeProbe.active?.invoke()
            val area = state?.imageWindow
            if (area != null && state.photoUri == expected.uri.toString() && state.settled &&
                state.photoDecoded && area.width > 0 && area.height > 0) {
                result = Rect(area.left, area.top, area.right, area.bottom)
            }
            result != null
        }
        return requireNotNull(result)
    }

    private fun diagnostics() = main {
        "key=$appliedKey requests=$recommendations writes=$writes batches=$batches " +
            "cooldown=$cooldown removed=${removes.map { it.image.id }} atRefresh=$receiptAtRefresh " +
            "receipt=${progress.current?.receipt} front=${CardLiveBadgeProbe.active?.invoke()?.photoUri}"
    }

    private fun awaitState(description: String, predicate: () -> Boolean) =
        await(description, diagnostics = ::diagnostics) { main(predicate) }

    private fun <T> main(read: () -> T): T {
        var value: Result<T>? = null
        ins.runOnMainSync { value = runCatching(read) }
        return requireNotNull(value).getOrThrow()
    }
}
