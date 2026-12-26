package com.tabula.v3

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.di.cardMemoryCacheKey
import com.tabula.v3.ui.components.ArchiveSheetListProbe
import com.tabula.v3.ui.components.CardLiveBadgeObservation
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import kotlinx.coroutines.runBlocking
import org.junit.Test

class ReverseHandoffDeviceTest : ViewerGlassDeviceFixture() {
    @Test fun shufflePlain() = exercise(SwipeStyle.SHUFFLE, glass = false)
    @Test fun shuffleGlass() = exercise(SwipeStyle.SHUFFLE, glass = true)
    @Test fun drawPlain() = exercise(SwipeStyle.DRAW, glass = false)
    @Test fun drawGlass() = exercise(SwipeStyle.DRAW, glass = true)
    @Test fun shuffleEarlyTermination() = exercise(SwipeStyle.SHUFFLE, glass = true, early = true)
    @Test fun drawEarlyTermination() = exercise(SwipeStyle.DRAW, glass = true, early = true)

    private enum class Phase {
        STABLE, RAPID, EARLY_UP, EARLY_CANCEL, EARLY_MULTITOUCH;

        val expectsSheet: Boolean get() = this != EARLY_CANCEL && this != EARLY_MULTITOUCH
    }

    private data class InputTime(val down: Long, val up: Long, val secondPointerAt: Long? = null)
    private data class ArchiveTrace(val stream: String, val openedKey: String?)
    private data class DownTrace(val target: String, val settled: String)

    private fun exercise(style: SwipeStyle, glass: Boolean, early: Boolean = false) {
        requireDedicatedCandidate()
        val albumManager = AlbumManager.getInstance(ctx)
        val bin = RecycleBinManager.getInstance(ctx)
        val baselineHistory = runBlocking { OrganizerHistory.read(ctx) }
        val baselineBin = runBlocking { bin.readRecycleBinForReview() }
        val baselineJournal = runBlocking { bin.pendingDeletionUris() }
        check(baselineBin.isEmpty() && baselineJournal.isEmpty())
        check(albumManager.getLastPendingArchive() == null)
        val oldStyle = prefs.swipeStyle
        val oldSelection = prefs.tagSelectionMode
        try {
            prefs.swipeStyle = style
            prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
            ins.runOnMainSync {
                CardLiveBadgeProbe.enabled = true
                ArchiveSheetListProbe.enabled = true
            }
            startDeck(glass, FixtureTone.BRIGHT, FixtureTone.DARK)
            val original = openCard()
            exitViewer(glass)
            val next = otherFixture(original)
            val rows = runBlocking { LocalImageRepository(ctx).loadAllData().allImages }
            val originals = listOf(original.uri, next.uri)
            check(rows.map { it.uri }.toSet() == originals.toSet())
            val versionKey = cardMemoryCacheKey(rows.single { it.uri == original.uri })
            val bytes = originals.associateWith(::readBytes)
            val forward = if (style == SwipeStyle.DRAW) 1 else -1
            val originalRect = settled(original)
            val screenBottom = displayBounds().bottom
            val label = "$style glass=$glass"

            val phases = if (early) {
                listOf(Phase.STABLE, Phase.EARLY_UP, Phase.EARLY_CANCEL, Phase.EARLY_MULTITOUCH, Phase.STABLE)
            } else {
                listOf(Phase.STABLE, Phase.RAPID)
            }
            for (phase in phases) {
                horizontal(settled(original), forward)
                val nextRect = settled(next)
                resetTrace()
                val reverse = horizontal(nextRect, -forward)
                // Stable control proves the down coordinates, archive wiring and source.
                // In the rapid case avoid querying either UI or probe between input streams.
                if (phase == Phase.STABLE) settled(original)
                val down = downSwipe(originalRect, nextRect, screenBottom, phase)
                val interval = down.down - reverse.up
                var trace = archiveTrace()
                Log.i(TAG, "$label $phase reverseEnd=${reverse.up} downStart=${down.down} " +
                    "gapMs=$interval original=${original.name}/${original.identity} next=${next.identity} stream=${trace.stream}")
                val observedDown = awaitDown(down.down)
                if (phase != Phase.STABLE) {
                    check(observedDown.settled == "null") {
                        "$label $phase did not sample the transition: gapMs=$interval down=$observedDown"
                    }
                    check(observedDown.target == original.name) {
                        "$label $phase DOWN targeted $observedDown, expected ${original.name}"
                    }
                } else {
                    check(observedDown.settled == original.name) {
                        "$label control gesture began on the wrong settled card: $observedDown"
                    }
                }
                if (phase == Phase.EARLY_UP) verifyEarlyUp(down, screenBottom)
                if (phase.expectsSheet) {
                    await("$phase archive window for returning original", timeoutMs = 5_000, diagnostics = {
                        "gapMs=$interval down=$observedDown trace=${archiveTrace()} front=${badge()}"
                    }) {
                        trace = archiveTrace()
                        trace.openedKey != null && visible("选择相册")
                    }
                    check(trace.openedKey == versionKey) {
                        "$label $phase sheet bound ${trace.openedKey}, expected $versionKey"
                    }
                    ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    await("$phase archive dismissed") { !visible("选择相册") }
                    if (phase == Phase.EARLY_UP) {
                        SystemClock.sleep(550L)
                        check(!visible("选择相册")) { "$phase archive reopened after dismissal" }
                    }
                } else {
                    SystemClock.sleep(650L)
                    trace = archiveTrace()
                    check(trace.openedKey == null && !visible("选择相册")) {
                        "$label $phase unexpectedly opened a sheet: $trace"
                    }
                    val secondPointerAt = down.secondPointerAt
                    if (secondPointerAt != null) {
                        check(Regex("event=$secondPointerAt type=\\S+ pointers=2 front=null")
                            .containsMatchIn(trace.stream)) {
                            "$label $phase did not observe two pointers during the handoff: $trace"
                        }
                    }
                    // Compose can cancel pointerInput without delivering a terminal pointer event.
                    if (phase == Phase.EARLY_CANCEL) {
                        val terminal = Regex("(?:event|up)=${down.up} .*?front=(\\S+)")
                            .find(trace.stream)?.groupValues?.get(1)
                        check(terminal == null || terminal == "null") {
                            "$label $phase cancelled after the handoff settled: $trace"
                        }
                        Log.i(TAG, "$label $phase cancelAt=${down.up} composeTerminalFront=$terminal")
                    }
                }
                check(albumManager.getLastPendingArchive() == null)
                settled(original)
                check(openCard().identity == original.identity) { "$label $phase returned to a different photo" }
                if (early) {
                    val viewerRow = runBlocking {
                        LocalImageRepository(ctx).loadAllData().allImages.single { it.uri == original.uri }
                    }
                    check(cardMemoryCacheKey(viewerRow) == versionKey) { "$label $phase viewer media version changed" }
                }
                exitViewer(glass)
                settled(original)
                Log.i(TAG, "$label $phase opened=${trace.openedKey} gapMs=$interval down=$observedDown " +
                    "viewer=${original.identity}")
            }
            check(runBlocking { LocalImageRepository(ctx).loadAllData().allImages } == rows)
            bytes.forEach { (uri, content) -> check(readBytes(uri).contentEquals(content)) }
            check(albumManager.getLastPendingArchive() == null)
            check(runBlocking {
                bin.readRecycleBinForReview() == baselineBin && bin.pendingDeletionUris() == baselineJournal &&
                    OrganizerHistory.read(ctx) == baselineHistory
            })
        } finally {
            resetTrace()
            ins.runOnMainSync {
                ArchiveSheetListProbe.enabled = false
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
            prefs.swipeStyle = oldStyle
            prefs.tagSelectionMode = oldSelection
        }
    }

    private fun exitViewer(glass: Boolean) {
        if (glass) closeViewer() else {
            ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitForViewerToClose()
        }
    }

    private fun visible(label: String) = nodes().any {
        it.isVisibleToUser && it.packageName?.toString() == ctx.packageName &&
            (it.text?.toString() == label || it.contentDescription?.toString() == label)
    }

    private fun resetTrace() = ins.runOnMainSync {
        ArchiveSheetListProbe.stream = ""
        ArchiveSheetListProbe.incoming = null
        ArchiveSheetListProbe.openedPhotoKey = null
    }

    private fun archiveTrace(): ArchiveTrace {
        var result: ArchiveTrace? = null
        ins.runOnMainSync {
            result = ArchiveTrace(ArchiveSheetListProbe.stream, ArchiveSheetListProbe.openedPhotoKey)
        }
        return checkNotNull(result)
    }

    private fun awaitDown(whenMs: Long): DownTrace {
        var result: DownTrace? = null
        val marker = Regex("down=$whenMs pos=.*? target=(\\S+) settled=(\\S+)")
        await("archive handoff observed actual DOWN $whenMs", timeoutMs = 3_000, diagnostics = {
            "trace=${archiveTrace()} front=${badge()}"
        }) {
            result = marker.find(archiveTrace().stream)?.let { DownTrace(it.groupValues[1], it.groupValues[2]) }
            result != null
        }
        return checkNotNull(result)
    }

    private fun verifyEarlyUp(input: InputTime, screenBottom: Int) {
        val release = Regex("up=${input.up} dy=([0-9.]+) front=(\\S+)")
        var observed: MatchResult? = null
        await("early UP ${input.up} reached the handoff detector", timeoutMs = 2_000, diagnostics = {
            "durationMs=${input.up - input.down} trace=${archiveTrace()}"
        }) {
            observed = release.find(archiveTrace().stream)
            observed != null
        }
        val (_, displacement, front) = checkNotNull(observed).groupValues
        check(front == "null" && displacement.toFloat() > screenBottom * 0.05f) {
            "UP must exceed the archive drag threshold while no front card is settled: ${archiveTrace()}"
        }
    }

    private fun badge(): CardLiveBadgeObservation? {
        var result: CardLiveBadgeObservation? = null
        ins.runOnMainSync { result = CardLiveBadgeProbe.active?.invoke() }
        return result
    }

    private fun settled(photo: PhotoFixture): Rect {
        var result: Rect? = null
        var last: CardLiveBadgeObservation? = null
        await("front ${photo.identity} settled and decoded", diagnostics = { "front=$last" }) {
            ins.runOnMainSync {
                last = CardLiveBadgeProbe.active?.invoke()
                val card = last ?: return@runOnMainSync
                val rect = card.imageWindow ?: return@runOnMainSync
                if (card.photoUri == photo.uri.toString() && card.settled && card.photoDecoded && activity.hasWindowFocus()) {
                    val screen = IntArray(2)
                    val window = IntArray(2)
                    activity.window.decorView.getLocationOnScreen(screen)
                    activity.window.decorView.getLocationInWindow(window)
                    result = Rect(rect.left, rect.top, rect.right, rect.bottom).apply {
                        offset(screen[0] - window[0], screen[1] - window[1])
                    }
                }
            }
            result?.isEmpty == false
        }
        return checkNotNull(result)
    }

    private fun horizontal(rect: Rect, direction: Int): InputTime {
        val reach = rect.width() * direction / 3
        return injectSwipe(rect.centerX() - reach, rect.centerY(), rect.centerX() + reach, rect.centerY(), 12, 22)
    }

    private fun downSwipe(a: Rect, b: Rect, screenBottom: Int, phase: Phase): InputTime {
        val common = Rect(a).apply { check(intersect(b)) }
        val x = common.centerX()
        val start = common.top + common.height() / 4
        val end = minOf(screenBottom - 80, start + common.height() * 4 / 5)
        check(end > start)
        return when (phase) {
            Phase.STABLE, Phase.RAPID -> injectSwipe(x, start, x, end, 12, 18)
            Phase.EARLY_UP, Phase.EARLY_CANCEL, Phase.EARLY_MULTITOUCH ->
                injectSwipe(x, start, x, end, 2, 7, phase)
        }
    }

    private fun injectSwipe(
        fromX: Int, fromY: Int, toX: Int, toY: Int, steps: Int, interval: Long,
        phase: Phase? = null
    ): InputTime {
        val start = SystemClock.uptimeMillis()
        fun event(action: Int, x: Int, y: Int, at: Long, count: Int = 1) {
            val motion = if (phase != Phase.EARLY_MULTITOUCH) {
                MotionEvent.obtain(start, at, action, x.toFloat(), y.toFloat(), 0)
            } else {
                val properties = Array(count) { index ->
                    MotionEvent.PointerProperties().apply {
                        id = index
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    }
                }
                val coordinates = Array(count) { index ->
                    MotionEvent.PointerCoords().apply {
                        this.x = x.toFloat() + index * 30
                        this.y = y.toFloat()
                        pressure = 1f
                        size = 1f
                    }
                }
                MotionEvent.obtain(start, at, action, count, properties, coordinates,
                    0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            }
            try {
                motion.source = InputDevice.SOURCE_TOUCHSCREEN
                check(ins.uiAutomation.injectInputEvent(motion, true)) { "Input failed action=$action at $at" }
            } finally {
                motion.recycle()
            }
        }
        event(MotionEvent.ACTION_DOWN, fromX, fromY, at = start)
        var secondPointerAt: Long? = null
        if (phase == Phase.EARLY_MULTITOUCH) {
            secondPointerAt = SystemClock.uptimeMillis()
            event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                fromX, fromY, secondPointerAt, count = 2)
        }
        val count = if (secondPointerAt == null) 1 else 2
        for (step in 1..steps) {
            SystemClock.sleep(interval)
            event(MotionEvent.ACTION_MOVE, fromX + (toX - fromX) * step / steps,
                fromY + (toY - fromY) * step / steps, SystemClock.uptimeMillis(), count)
        }
        if (secondPointerAt != null) {
            event(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                toX, toY, SystemClock.uptimeMillis(), count = 2)
        }
        val end = SystemClock.uptimeMillis()
        val action = if (phase == Phase.EARLY_CANCEL) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
        event(action, toX, toY, at = end)
        return InputTime(start, end, secondPointerAt)
    }

    private fun requireDedicatedCandidate() {
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName == "com.tabula.v3.glass45.rc1")
        check(ins.context.packageName == "${ctx.packageName}.test")
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1")
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        val options = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        checkNotNull(ctx.contentResolver.query(collection, arrayOf(MediaStore.MediaColumns._ID), options, null)).use {
            check(it.count == 0) { "A dedicated empty image table is required" }
        }
    }

    private fun readBytes(uri: Uri): ByteArray =
        checkNotNull(ctx.contentResolver.openInputStream(uri)).use { it.readBytes() }

    private companion object {
        const val TAG = "ReverseHandoff"
    }
}
