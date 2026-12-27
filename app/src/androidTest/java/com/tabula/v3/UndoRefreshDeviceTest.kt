package com.tabula.v3

import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import com.tabula.v3.data.model.Album
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.ui.components.BatchReceipt
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.components.UNDO_SNACKBAR_DURATION_MS
import com.tabula.v3.ui.screens.ActionReport
import com.tabula.v3.ui.screens.DeckProgress
import com.tabula.v3.ui.screens.DeckProgress.Outcome
import com.tabula.v3.ui.screens.DeckScreen
import com.tabula.v3.ui.theme.TabulaTheme
import org.junit.Test

/** Real gestures and Deck. All photos are bundled resources, all business callbacks are spies. */
class UndoRefreshDeviceTest : ViewerGlassDeviceFixture() {
    private enum class Change { MISSING, EDITED, REFRESHING, SAME }
    private val zero = BatchReceipt(0, 0, 0, 0, 0, 0)
    private val target = Album(id = "undo-refresh", name = "撤销测试图集")
    private val batches = mutableListOf<List<ImageFile>>()
    private val writes = mutableListOf<List<ImageFile>>()
    private val progress = DeckProgress { _, tail -> writes.add(tail.toList()) }
    private val selections = mutableListOf<Pair<ImageFile, Album>>()
    private var archiveReport: ActionReport? = null
    private var cancelled = 0
    private var applied: Change? = null
    private var fetches = 0
    private val unexpected = mutableListOf<String>()

    @Test fun removedDuringMark() = exercise(Change.MISSING, archive = false)
    @Test fun editedDuringMark() = exercise(Change.EDITED, archive = false)
    @Test fun removedDuringArchive() = exercise(Change.MISSING, archive = true)
    @Test fun editedDuringArchive() = exercise(Change.EDITED, archive = true)
    @Test fun undoBeforeLibraryReady() = exercise(Change.REFRESHING, archive = false)
    @Test fun identicalRowStillRestores() = exercise(Change.SAME, archive = true)

    private fun exercise(change: Change, archive: Boolean) {
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName == "com.tabula.v3.glass45.rc1")
        check(ins.context.packageName == "${ctx.packageName}.test" &&
            ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1" && Build.HARDWARE in setOf("ranchu", "goldfish"))
        val all = listOf(R.drawable.cat_seq_01, R.drawable.cat_seq_02, R.drawable.cat_seq_03)
            .mapIndexed { index, res ->
                ImageFile(
                    id = index + 1L, uri = Uri.parse("android.resource://${ctx.packageName}/$res"),
                    displayName = "undo-$index.png", dateModified = 1000L, size = 1024L,
                    width = 600, height = 600, bucketDisplayName = "UndoTest", volumeName = "synthetic",
                    relativePath = "Pictures/UndoTest/", dateAdded = 1000L
                )
            }
        val remaining = all.drop(1)
        val revised = listOf(all.first().copy(dateModified = 2000L, size = 2048L)) + remaining
        val snapshot = mutableStateOf<Change?>(null)
        val expected = if (change == Change.SAME) all else remaining
        val undo = if (archive) "撤销" else "撤销单张"
        check(main { !CardLiveBadgeProbe.enabled && CardLiveBadgeProbe.active == null })
        try {
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { host ->
                    CardLiveBadgeProbe.enabled = true
                    host.setContent {
                        val version = snapshot.value
                        val pool = when (version) {
                            Change.MISSING -> remaining
                            Change.EDITED -> revised
                            // Re-read rows in a different order, preserving exact versions.
                            Change.SAME -> all.reversed().map { it.copy() }
                            else -> all
                        }
                        SideEffect { applied = version }
                        TabulaTheme(darkTheme = false, liquidGlassEnabled = true) {
                            DeckScreen(
                                allImages = pool, allImagesForCleanup = pool,
                                libraryReady = version != Change.REFRESHING,
                                isLoading = false, batchSize = all.size, progress = progress,
                                swipeStyle = SwipeStyle.DRAW, tagSelectionMode = TagSelectionMode.LIST_POPUP,
                                albums = listOf(target),
                                getRecommendedBatch = { rows, _ ->
                                    fetches++
                                    progress.begin(RecommendMode.RANDOM_WALK, resumed = false, persist = true)
                                    rows
                                },
                                onBatchChanged = { batches.add(it.toList()) },
                                onAlbumSelect = { row, album, report ->
                                    selections.add(row to album)
                                    archiveReport = report
                                },
                                onUndoAlbumAction = {
                                    cancelled++
                                    archiveReport?.invoke(Outcome.CANCELLED, null)
                                    archiveReport = null
                                },
                                onCommitArchive = { unexpected.add("commit") },
                                onRemove = { pending, _ -> unexpected.add("remove ${pending.image.id}") },
                                onKeep = { unexpected.add("keep ${it.id}") },
                                onNavigateToTrash = { unexpected.add("trash") },
                                onNavigateToSettings = { unexpected.add("settings") }
                            )
                        }
                    }
                }
                val bounds = front(all.first())
                awaitState("original three rows") { writes.lastOrNull() == all && batches.lastOrNull() == all }
                val x = bounds.centerX()
                val y = bounds.centerY()
                val delta = bounds.height() * (if (archive) 1 else -1) / 4
                swipe(x, y - delta, x, y + delta)
                if (archive) {
                    await("list popup") { label("选择相册") != null }
                    var last: Rect? = null
                    await("stable destination") {
                        val current = label(target.name)
                        val stable = current != null && current == last
                        last = current
                        stable
                    }
                    requireNotNull(last).let { tap(it.centerX(), it.centerY()) }
                }
                await("undo offered", diagnostics = ::diagnostics) { label(undo) != null }
                val entered = SystemClock.uptimeMillis()
                awaitState("action pending on first photo") {
                    progress.current?.receipt == zero.copy(pending = 1) && batches.lastOrNull() == remaining
                }
                val from = main { batches.size }
                ins.runOnMainSync { snapshot.value = change }
                awaitState("refreshed snapshot applied") { applied == change }
                check(main {
                    batches.last() == remaining && progress.current?.receipt == zero.copy(pending = 1) &&
                        selections == (if (archive) listOf(all.first() to target) else emptyList()) &&
                        writes.last() == all && unexpected.isEmpty()
                }) { diagnostics() }
                val button = requireNotNull(label(undo)) { diagnostics() }
                tap(button.centerX(), button.centerY())
                awaitState("cancelled without committing") {
                    progress.current?.receipt == zero && archiveReport == null &&
                        cancelled == (if (archive) 1 else 0)
                }
                if (change == Change.REFRESHING) {
                    SystemClock.sleep(250)
                    check(main { writes.all { it == all } && batches.drop(from).all { it == remaining } }) {
                        "Unverified snapshot overwrote checkpoint or put back a stale row: ${diagnostics()}"
                    }
                    ins.runOnMainSync { snapshot.value = Change.MISSING }
                    awaitState("library ready again") { applied == Change.MISSING }
                }
                front(expected.first())
                awaitState("correct batch and persisted order") {
                    batches.lastOrNull() == expected && writes.lastOrNull() == expected
                }
                val wait = entered + UNDO_SNACKBAR_DURATION_MS + 450 - SystemClock.uptimeMillis()
                if (wait > 0) SystemClock.sleep(wait)
                // No accessibility queries run while the old timeout elapses.
                // Check the current window, not UiAutomation's cached pre-tap tree.
                val cached = label(undo)
                val cleared = ins.uiAutomation.clearCache()
                val fresh = label(undo)
                android.util.Log.i("UndoFresh", "cached=$cached cleared=$cleared fresh=$fresh")
                check(fresh == null) { "undo still visible at $fresh ${diagnostics()}" }
                front(expected.first())
                check(main {
                    batches.last() == expected && batches.drop(from).all { it == expected } &&
                        writes.last() == expected && writes.all { it == all || it == expected } &&
                        fetches == 1 && unexpected.isEmpty() && progress.current?.receipt == zero &&
                        selections == (if (archive) listOf(all.first() to target) else emptyList()) &&
                        cancelled == (if (archive) 1 else 0)
                }) { diagnostics() }
            }
            check(main { unexpected.isEmpty() }) { "Action committed on dispose: ${diagnostics()}" }
            println("UndoRefresh $change archive=$archive ${diagnostics()}")
        } finally {
            ins.runOnMainSync {
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
        }
    }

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

    private fun label(text: String) = nodes().firstOrNull {
        it.packageName?.toString() == ctx.packageName && it.isVisibleToUser && it.isEnabled &&
            it.text?.toString() == text
    }?.let(::bounds)?.takeUnless { it.isEmpty }

    private fun diagnostics() = main {
        fun trace(log: List<List<ImageFile>>) = log.map { batch -> batch.map { "${it.id}@${it.dateModified}" } }
        "snapshot=$applied batches=${trace(batches)} writes=${trace(writes)} picks=$fetches " +
            "archive=${selections.size} undoArchive=$cancelled unexpected=$unexpected receipt=${progress.current?.receipt}"
    }

    private fun awaitState(description: String, predicate: () -> Boolean) =
        await(description, diagnostics = ::diagnostics) { main(predicate) }

    private fun <T> main(read: () -> T): T {
        var value: Result<T>? = null
        ins.runOnMainSync { value = runCatching(read) }
        return requireNotNull(value).getOrThrow()
    }
}
