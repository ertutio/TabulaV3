package com.tabula.v3

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.ImageFeatureDetector
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.ui.components.CardLiveBadgeObservation
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.components.UNDO_SNACKBAR_DURATION_MS
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Test

class DeckInterruptionDeviceTest : ViewerGlassDeviceFixture() {
    @Test fun drawPlain() = exercise(SwipeStyle.DRAW, glass = false)
    @Test fun drawGlass() = exercise(SwipeStyle.DRAW, glass = true)
    @Test fun shufflePlain() = exercise(SwipeStyle.SHUFFLE, glass = false)
    @Test fun shuffleGlass() = exercise(SwipeStyle.SHUFFLE, glass = true)

    private fun exercise(style: SwipeStyle, glass: Boolean) {
        check(Build.VERSION.SDK_INT == 35 && ctx.packageName in setOf(
            "com.tabula.v3.glass44.rc2", "com.tabula.v3.glass45.rc1"
        )) { "Use the API 35 emulator and an isolated candidate package" }
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1") { "This test requires a dedicated emulator" }
        check(ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
        check(mediaRows().isEmpty()) { "The emulator image table must be empty before seeding fixtures" }

        val oldStyle = prefs.swipeStyle
        val oldMode = prefs.tagSelectionMode
        val fastMode = ImageFeatureDetector.javaClass.getDeclaredField("fastModeEnabled").apply {
            isAccessible = true
        }
        try {
            prefs.swipeStyle = style
            prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
            ins.runOnMainSync { CardLiveBadgeProbe.enabled = true }
            startDeck(glassEnabled = glass, FixtureTone.BRIGHT, FixtureTone.DARK)

            fun exitViewer() {
                if (glass) closeViewer() else {
                    ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    waitForViewerToClose()
                }
            }

            fun verifyTap(expected: PhotoFixture) {
                val opened = openCard()
                check(opened.identity == expected.identity) {
                    "Viewer opened ${opened.identity}, expected ${expected.identity}"
                }
                exitViewer()
                settledCard("return from viewer", expected)
            }

            val first = openCard()
            exitViewer()
            val second = otherFixture(first)
            val fixtures = listOf(first, second)
            val originalRows = mediaRows()
            check(originalRows.map { "${it.volume}|${it.id}" }.toSet() ==
                fixtures.map { it.identity }.toSet()
            ) { "MediaStore contains a row outside the two synthetic fixtures" }
            val originalDigests = fixtures.map { digest(it.uri) }
            val albums = AlbumManager.getInstance(ctx)
            val bin = RecycleBinManager.getInstance(ctx)
            val originalMappings = albums.mappings.value.toList()
            val originalHistory = runBlocking { OrganizerHistory.read(ctx) }
            val originalBin = runBlocking { bin.readRecycleBinForReview() }
            val originalPendingDeletion = runBlocking { bin.pendingDeletionUris() }
            check(albums.getLastPendingArchive() == null)

            val forward = if (style == SwipeStyle.DRAW) 1 else -1
            val display = displayBounds()
            val offset = IntArray(2)
            ins.runOnMainSync {
                val inWindow = IntArray(2)
                activity.window.decorView.getLocationOnScreen(offset)
                activity.window.decorView.getLocationInWindow(inWindow)
                offset[0] -= inWindow[0]
                offset[1] -= inWindow[1]
            }

            fun checkNoAction() {
                val unexpected = setOf("选择相册", "撤销", "撤销单张")
                check(nodes().none {
                    it.isVisibleToUser && (it.text?.toString() in unexpected ||
                        it.contentDescription?.toString() in unexpected)
                }) { "A horizontal or interrupted gesture opened an archive or undo action" }
                check(albums.getLastPendingArchive() == null) { "Gesture queued an archive" }
            }

            fun interrupt(label: String, travelX: Int = 0, travelY: Int = 0, cancel: Boolean = false) {
                val card = settledCard("before $label", first)
                val image = requireNotNull(card.imageWindow)
                val x = offset[0] + image.left + image.width / 2
                val y = offset[1] + image.top + image.height / 2
                val down = SystemClock.uptimeMillis()
                var ended = false
                val secondX = x + image.width / 7
                val multi = travelY != 0
                var pointers = listOf(x to y)
                try {
                    inject(down, MotionEvent.ACTION_DOWN, pointers)
                    // Add the second finger while the first is still stationary.
                    if (multi) {
                        pointers = listOf(x to y, secondX to y)
                        inject(down, pointerAction(MotionEvent.ACTION_POINTER_DOWN, index = 1), pointers)
                    }
                    for (step in 1..16) {
                        SystemClock.sleep(35)
                        val fingerY = y + travelY * step / 16
                        pointers = if (multi) listOf(x to fingerY, secondX to fingerY)
                            else listOf(x + travelX * step / 16 to fingerY)
                        inject(down, MotionEvent.ACTION_MOVE, pointers)
                    }
                    await("$label engaged the front card", timeoutMs = 2_000) {
                        observation()?.let { it.photoUri == first.uri.toString() && !it.settled } == true
                    }
                    ins.runOnMainSync {
                        check(fastMode.getBoolean(ImageFeatureDetector)) { "Drag did not start for $label" }
                    }
                    if (multi) {
                        inject(down, pointerAction(MotionEvent.ACTION_POINTER_UP, index = 0), pointers)
                        // The original pointer leaves first. The remaining finger stays still.
                        pointers = pointers.drop(1)
                        SystemClock.sleep(180)
                    }
                    val action = if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP
                    inject(down, action, pointers, firstId = if (multi) 1 else 0)
                    ended = true
                } finally {
                    if (!ended) {
                        inject(down, MotionEvent.ACTION_CANCEL, pointers,
                            firstId = if (multi && pointers.singleOrNull()?.first == secondX) 1 else 0)
                    }
                }
                settledCard("after $label", first)
                ins.runOnMainSync {
                    check(!fastMode.getBoolean(ImageFeatureDetector)) { "Fast mode remained on after $label" }
                }
                checkNoAction()
                verifyTap(first)
                println("DeckInterruption $style glass=$glass $label retained ${first.identity}")
            }

            interrupt("early release", travelX = forward * display.width() * 8 / 100)
            val image = requireNotNull(settledCard("before cancellation", first).imageWindow)
            interrupt("ACTION_CANCEL", travelX = forward * image.width * 43 / 100, cancel = true)
            interrupt("second pointer before short down-drag", travelY = display.height() * 3 / 100)
            interrupt("second pointer before short up-drag", travelY = -display.height() * 3 / 100)

            fun changeCard(from: PhotoFixture, to: PhotoFixture, direction: Int) {
                val bounds = requireNotNull(settledCard("before horizontal swipe", from).imageWindow)
                val centerX = offset[0] + bounds.left + bounds.width / 2
                val centerY = offset[1] + bounds.top + bounds.height / 2
                val reach = bounds.width / 4 * direction
                swipe(centerX - reach, centerY, centerX + reach, centerY)
                settledCard("horizontal swipe to ${to.identity}", to)
                checkNoAction()
                verifyTap(to)
                println("DeckInterruption $style glass=$glass ${from.identity} -> ${to.identity}")
            }
            changeCard(first, second, forward)
            changeCard(second, first, -forward)

            // The final snapshot is beyond the time a mistakenly dispatched operation could be pending.
            SystemClock.sleep(UNDO_SNACKBAR_DURATION_MS + 500L)
            checkNoAction()
            check(mediaRows() == originalRows && fixtures.map { digest(it.uri) } == originalDigests) {
                "MediaStore rows, paths or original fixture bytes changed"
            }
            check(albums.mappings.value == originalMappings) { "Album membership changed" }
            runBlocking {
                check(bin.readRecycleBinForReview() == originalBin) { "Recycle bin changed" }
                check(bin.pendingDeletionUris() == originalPendingDeletion) { "Deletion journal changed" }
                check(OrganizerHistory.read(ctx) == originalHistory) { "Organizer history changed" }
            }
        } finally {
            ins.runOnMainSync {
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
            prefs.swipeStyle = oldStyle
            prefs.tagSelectionMode = oldMode
        }
    }

    private fun observation(): CardLiveBadgeObservation? {
        var snapshot: CardLiveBadgeObservation? = null
        ins.runOnMainSync { snapshot = CardLiveBadgeProbe.active?.invoke() }
        return snapshot
    }

    private fun settledCard(label: String, expected: PhotoFixture): CardLiveBadgeObservation {
        var current: CardLiveBadgeObservation? = null
        await("$label: settled ${expected.identity}", diagnostics = { "last=$current" }) {
            current = observation()
            current?.let {
                it.photoUri == expected.uri.toString() && it.settled && it.imageWindow != null && it.photoDecoded
            } == true
        }
        return requireNotNull(current)
    }

    private fun pointerAction(action: Int, index: Int): Int =
        action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)

    private fun inject(down: Long, action: Int, points: List<Pair<Int, Int>>, firstId: Int = 0) {
        val properties = Array(points.size) { index ->
            MotionEvent.PointerProperties().apply {
                id = firstId + index
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coordinates = points.map { (x, y) ->
            MotionEvent.PointerCoords().apply {
                this.x = x.toFloat()
                this.y = y.toFloat()
                pressure = 1f
                size = 1f
            }
        }.toTypedArray()
        val event = MotionEvent.obtain(
            down, SystemClock.uptimeMillis(), action, points.size, properties, coordinates,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        try {
            check(ins.uiAutomation.injectInputEvent(event, true)) {
                "Touch injection rejected action=$action points=$points"
            }
        } finally {
            event.recycle()
        }
    }

    private data class MediaRow(
        val volume: String, val id: Long, val name: String, val path: String,
        val pending: Boolean, val trashed: Boolean
    )

    private fun mediaRows(): Set<MediaRow> {
        val columns = arrayOf(
            MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.IS_TRASHED
        )
        val options = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        val uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        return requireNotNull(ctx.contentResolver.query(uri, columns, options, null)).use { rows ->
            buildSet {
                while (rows.moveToNext()) {
                    add(MediaRow(
                        rows.getString(0), rows.getLong(1), rows.getString(2), rows.getString(3),
                        rows.getInt(4) != 0, rows.getInt(5) != 0
                    ))
                }
            }
        }
    }

    private fun digest(uri: Uri): List<Byte> =
        requireNotNull(ctx.contentResolver.openInputStream(uri)).use {
            MessageDigest.getInstance("SHA-256").digest(it.readBytes()).toList()
        }
}
