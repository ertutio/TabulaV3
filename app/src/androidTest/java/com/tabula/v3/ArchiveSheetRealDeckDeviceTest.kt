package com.tabula.v3

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ContentUris
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.preferences.ThemeMode
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.AlbumUsageTracker
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.data.repository.SystemAlbumSyncManager
import com.tabula.v3.data.repository.DeckCheckpointStore
import com.tabula.v3.ui.components.archiveAlbumKey
import com.tabula.v3.ui.components.ArchiveSheetListProbe
import com.tabula.v3.ui.components.GenieDeleteAnimTestHook
import com.tabula.v3.ui.components.FixedTagRequest
import com.tabula.v3.ui.components.UNDO_SNACKBAR_DURATION_MS
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class ArchiveSheetRealDeckDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation
    private val out = File(requireNotNull(context.getExternalFilesDir(null)), "archive-glass-evidence")
    private val nonce = UUID.randomUUID().toString().take(8)
    private val args = InstrumentationRegistry.getArguments()
    private val mode = args.getString("archiveMode")
    private val direct = TagSelectionMode.entries.find { it.name == mode }
    private val fixtureKeys = mutableMapOf<Int, String>()
    private val albumPrefix = if (direct == null) "Archive bench " else "QA$nonce "
    private val glass = args.getString("archiveGlass", "true").toBooleanStrict()
    private val case = args.getString("archiveCase", "undo")
    private val sheetTitle = "选择相册"
    private val deckHint = "↓ 下滑选择图集"
    private val observeNativeList = Build.VERSION.SDK_INT >= 35

    @Test
    fun realDeckArchiveEvidence() {
        require(case in listOf("undo", "commit", "sequence", "reuse", "reuseCommit", "switch", "failure", "cancel", "hidden", "fallback"))
        require(case == "undo" || direct == TagSelectionMode.FIXED_TAP)
        val indices = when {
            direct == null -> 1..25
            case == "hidden" -> 0..1
            else -> 1..1
        }
        val undoOnly = mode == "undo"
        val paired = mode == "paired" || undoOnly
        out.mkdirs()
        File(out, "diagnostics.txt").writeText("")
        File(out, "scrolls.txt").writeText("")
        File(out, "conditions.txt").writeText(
            if (mode == "window") "mode=window glass=$glass run=$nonce style=${args.getString("archiveStyle")} fast=${args.getString("fast")}"
            else if (direct != null || mode == "tour") "sdk=${Build.VERSION.SDK_INT} mode=$mode case=$case glass=$glass fixtureAlbums=${indices.count()}"
            else "sdk=${Build.VERSION.SDK_INT}\nmode=${if (paired) "paired" else "probe"}\n" +
                "requested=${if (paired) "off,on" else "off"}\neffectiveOn=${paired && Build.VERSION.SDK_INT >= 35}\n" +
                "windowObservation=${if (Build.VERSION.SDK_INT >= 34) "clearCache" else "resetSameServiceInfo"}\n" +
                "scrollObservation=${if (observeNativeList) "focusedModalLazyListState" else "freshAccessibilityTree"}\n" +
                "scene=real Deck swipe to archive; archive sheet; light paired frames; 25 fixture albums\n"
        )
        val serviceInfo = automation.serviceInfo
        val previousFlags = serviceInfo.flags
        serviceInfo.flags = previousFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = serviceInfo

        val prefs = AppPreferences(context)
        val originalTheme = prefs.themeMode
        val originalGlass = prefs.liquidGlassLabEnabled
        val originalTagMode = prefs.tagSelectionMode
        val originalStyle = prefs.swipeStyle
        val originalRecommend = prefs.recommendMode
        val originalOnboarding = prefs.hasCompletedOnboarding
        val originalDisclaimer = prefs.hasAcknowledgedDisclaimer
        val manager = AlbumManager.getInstance(context)
        val albumIds = mutableListOf<String>()
        val media = mutableListOf<Uri>()
        try {
            instrumentation.runOnMainSync { ArchiveSheetListProbe.enabled = observeNativeList }
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
            prefs.recommendMode = RecommendMode.RANDOM_WALK
            val permission = if (Build.VERSION.SDK_INT >= 33) "android.permission.READ_MEDIA_IMAGES"
                else "android.permission.READ_EXTERNAL_STORAGE"
            shell("pm grant ${context.packageName} $permission")
            phase("media-insert")
            val warmPhoto = insertPhoto().also(media::add)
            runBlocking {
                manager.initialize()
                for (index in indices) {
                    check(manager.albums.value.none { it.id == albumName(index) }) { "Fixture name already in use" }
                    val album = manager.createAlbum(albumName(index))
                    albumIds += album.id
                    fixtureKeys[index] = archiveAlbumKey(album)
                }
                if (case == "hidden") manager.hideAlbum(albumName(0))
            }
            if (direct != null) {
                val cool = insertPhoto(warm = false).also(media::add)
                prefs.tagSelectionMode = direct
                args.getString("archiveStyle")?.let {
                    prefs.swipeStyle = com.tabula.v3.data.preferences.SwipeStyle.valueOf(it)
                    check(prefs.swipeStyle.name == it)
                }
                record("style=${prefs.swipeStyle}")
                prefs.liquidGlassLabEnabled = glass
                prefs.themeMode = ThemeMode.LIGHT
                val oldFailure = SystemAlbumSyncManager.debugForceArchiveCopyFailure
                try {
                    SystemAlbumSyncManager.debugForceArchiveCopyFailure = case == "failure"
                    FixedTagRequest.forceFallbackForTest = case == "fallback"
                    ActivityScenario.launch(MainActivity::class.java).use {
                        exerciseArchive(direct, manager, warmPhoto, cool, media)
                    }
                } finally {
                    FixedTagRequest.forceFallbackForTest = false
                    SystemAlbumSyncManager.debugForceArchiveCopyFailure = oldFailure
                }
                return
            }
            if (mode == "window") {
                insertPhoto(warm = false).also(media::add)
                prefs.swipeStyle = com.tabula.v3.data.preferences.SwipeStyle.valueOf(args.getString("archiveStyle","DRAW"))
                prefs.liquidGlassLabEnabled = glass
                prefs.themeMode = ThemeMode.LIGHT
                if (args.getString("fast") in listOf("direct", "short")) {
                    ArchiveSheetListProbe.incoming = null
                    ArchiveSheetListProbe.stream = ""
                }
                record("style=${prefs.swipeStyle}")
                ActivityScenario.launch(MainActivity::class.java).use {
                    val first = deckPalette("window")
                    windowProfile(first, prefs.swipeStyle.name == "DRAW")
                    check(manager.getLastPendingArchive() == null)
                }
                return
            }
            if (mode == "timed") {
                val immediate = args.getString("immediate") == "ready"
                if (immediate) prefs.swipeStyle = com.tabula.v3.data.preferences.SwipeStyle.DRAW
                record("style=${prefs.swipeStyle}")
                insertPhoto(warm = false).also(media::add)
                prefs.liquidGlassLabEnabled = true
                prefs.themeMode = ThemeMode.LIGHT
                ActivityScenario.launch(MainActivity::class.java).use {
                    val first = deckPalette("timed")
                    profileSheet(first, "first")
                    profileSheet(first, "again")
                    if (immediate) {
                        profileSheet(!first, "switched", changeCard = true)
                    } else {
                        val screen = Rect().also(waitForWindow("card", deckHint).window::getBoundsInScreen)
                        val y = screen.centerY()
                        shell("input swipe ${screen.centerX()} $y ${screen.width()/14} $y 420")
                        if (runCatching { deckPalette("left", !first, 2500) }.isFailure) {
                            shell("input swipe ${screen.centerX()} $y ${screen.width()*13/14} $y 420")
                            deckPalette("right", !first, 4000)
                        }
                        profileSheet(!first, "switched")
                    }
                }
                return
            }
            if (mode == "tour") {
                prefs.liquidGlassLabEnabled = glass
                prefs.themeMode = if (args.getString("archiveDark") == "true") ThemeMode.DARK else ThemeMode.LIGHT
                ActivityScenario.launch(MainActivity::class.java).use {
                    deckPalette("tour")
                    captureDeck("tour-deck").recycle()
                    sheetTour(openSheet("tour"), manager, glass && observeNativeList)
                }
                return
            }
            phase("fixture-ready")
            val off = if (undoOnly) emptyList() else measure("off", false, if (paired) 3 else 1, prefs)
            if (paired) {
                if (!undoOnly) {
                    val on = measure("on", true, 3, prefs)
                    val changed = off.zip(on).count { (a, b) -> a != b }
                    record("title rendering changed pixels=$changed out of ${off.size}/${on.size}")
                    check(off.size == on.size && (Build.VERSION.SDK_INT >= 35 || changed == 0)) {
                        "Unexpected API ${Build.VERSION.SDK_INT} title surface comparison: $changed"
                    }
                }
                prefs.themeMode = ThemeMode.DARK
                prefs.liquidGlassLabEnabled = false
                ActivityScenario.launch(MainActivity::class.java).use {
                    screenshot("dark-off", openSheet("dark-off"))
                    check(readBackdrop()?.sampled != true)
                }
                val coolPhoto = insertPhoto(warm = false).also(media::add)
                // The preceding one-photo session can resume without the newly inserted fixture.
                DeckCheckpointStore.get(context).save(prefs.recommendMode, emptyList())
                prefs.liquidGlassLabEnabled = true
                ActivityScenario.launch(MainActivity::class.java).use {
                    val first = deckPalette("first fixture")
                    val reference = captureDeck("first-deck")
                    var window = openSheet("dark-on")
                    screenshot("dark-on", window)
                    if (undoOnly && observeNativeList) {
                        sheetTour(window, manager, expand = true)
                        window = openSheet("dark-reopened")
                    }
                    val firstPatch = if (observeNativeList && !undoOnly) readPatch("dark-first", reference) else null
                    reference.recycle()
                    if (firstPatch != null) {
                        check(firstPatch.isWarm() == first)
                        verifyBitmapReuse("dark-first")
                    }
                    else if (!undoOnly) check(readBackdrop()?.sampled != true)
                    shell("input keyevent KEYCODE_BACK")
                    val deck = waitForWindow("switch Deck photo", deckHint)
                    val screen = Rect().also(deck.window::getBoundsInScreen)
                    val x = screen.centerX()
                    val y = screen.centerY()
                    val distance = (screen.width() * .42).toInt()
                    shell("input swipe $x $y ${x - distance} $y 420")
                    if (runCatching { deckPalette("left swipe", !first, 3_000) }.isFailure) {
                        shell("input swipe $x $y ${x + distance} $y 420")
                    }
                    val second = deckPalette("second fixture", !first)
                    val newReference = captureDeck("second-deck")
                    window = openSheet("dark-after-switch")
                    screenshot("dark-after-switch", window)
                    if (firstPatch != null) {
                        val secondPatch = readPatch("dark-second", newReference)
                        check(secondPatch.bounds == firstPatch.bounds && secondPatch.isWarm() == second)
                        verifyBitmapReuse("dark-second")
                    } else if (!undoOnly) check(readBackdrop()?.sampled != true)
                    newReference.recycle()
                    val album = visibleRows(window.root).minBy { it.first }
                    tap(bounds(album.second))
                    waitForWindow("archive selection", "待归档至「${albumName(album.first)}」")
                    check(targetWindow(sheetTitle) == null) { "sheet remained open after archive selection" }
                    phase("archive-undo")
                    val selected = if (second) warmPhoto else coolPhoto
                    val photoId = ContentUris.parseId(selected)
                    val albumId = albumIds[album.first - 1]
                    val action = requireNotNull(manager.getLastPendingArchive()) { "archive was not queued" }
                    check(action.imageId == photoId && action.imageUri == selected.toString() &&
                        action.albumId == albumId) { "archive selected an unexpected photo or album: $action" }
                    record("selected ${albumName(album.first)} and observed actual Deck archive confirmation")
                    waitForWindow("undo archive", "撤销").let { undo ->
                        tap(bounds(requireNotNull(find(undo.root, "撤销"))))
                    }
                    waitForWindow("after archive undo", deckHint)
                    val until = SystemClock.uptimeMillis() + 5_000
                    while (manager.getLastPendingArchive()?.id == action.id) {
                        check(SystemClock.uptimeMillis() < until) { "archive undo did not remove fixture $photoId from $albumId" }
                        SystemClock.sleep(100)
                    }
                    check(deckPalette("undo restored fixture", second) == second)
                    check(runBlocking { manager.getImageIdsForAlbum(albumId).isEmpty() })
                    record("archive queued and undo canceled for media=$photoId album=$albumId")
                }
            }
        } finally {
            instrumentation.runOnMainSync {
                ArchiveSheetListProbe.enabled = false
                ArchiveSheetListProbe.active = null
                ArchiveSheetListProbe.backdrop = null
            }
            val restoreInfo = automation.serviceInfo
            restoreInfo.flags = previousFlags
            automation.serviceInfo = restoreInfo
            prefs.themeMode = originalTheme
            prefs.liquidGlassLabEnabled = originalGlass
            prefs.tagSelectionMode = originalTagMode
            prefs.swipeStyle = originalStyle
            prefs.recommendMode = originalRecommend
            prefs.hasCompletedOnboarding = originalOnboarding
            prefs.hasAcknowledgedDisclaimer = originalDisclaimer
            media.forEach { runCatching { context.contentResolver.delete(it, null, null) } }
            runBlocking {
                if (case == "hidden" && albumName(0) in albumIds) manager.unhideAlbum(albumName(0))
                albumIds.forEach { runCatching { manager.deleteAlbum(it) } }
            }
        }
    }

    private fun bytes(uri: Uri) = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }

    private fun copies(album: String): Map<Uri, String> {
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return requireNotNull(context.contentResolver.query(
            collection, arrayOf("_id", "_display_name"), "relative_path = ?",
            arrayOf("Pictures/Tabula/$album/"), null
        )).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) put(ContentUris.withAppendedId(collection, cursor.getLong(0)), cursor.getString(1))
            }
        }
    }

    private fun await(label: String, condition: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 6_000
        while (!condition()) {
            check(SystemClock.uptimeMillis() < end) { label }
            SystemClock.sleep(75)
        }
    }

    // DRAW deals to the right. Left on its first card is a no-op, so it cannot prove cancellation.
    private fun advanceX(area: Rect): Int =
        area.left + area.width() * (if (AppPreferences(context).swipeStyle.name == "DRAW") 13 else 1) / 14

    private fun exerciseArchive(
        entry: TagSelectionMode, manager: AlbumManager, warm: Uri, cool: Uri, media: MutableList<Uri>
    ) {
        val album = albumName(1)
        val originals = listOf(warm, cool).associateWith(::bytes)
        val firstWarm = deckPalette("direct fixture")
        val first = if (firstWarm) warm else cool
        val second = if (firstWarm) cool else warm
        val tracker = AlbumUsageTracker.getInstance(context)
        fun history() = runBlocking { OrganizerHistory.read(context).filter { it.title.endsWith(" · $album") } }
        fun uses() = tracker.getAlbumStats(album)?.totalCount ?: 0
        check(copies(album).isEmpty() && uses() == 0 && history().isEmpty())
        check(manager.getLastPendingArchive() == null && manager.getSourceImagesForAlbum(album).isEmpty())
        val existing = if (case == "reuse" || case == "reuseCommit") {
            insertPhoto(firstWarm, "Pictures/Tabula/$album/").also {
                media += it
                check(bytes(it).contentEquals(originals.getValue(first)))
            }
        } else null
        record("before source=$first second=$second existing=$existing album=$album case=$case glass=$glass")
        fun switchPages() {
            val deck = waitForWindow("before gallery", "图库")
            tap(bounds(requireNotNull(find(deck.root, "图库"))))
            val gallery = waitForWindow("gallery", "暂存清理")
            captureDeck("gallery").recycle()
            tap(bounds(requireNotNull(find(gallery.root, "卡片"))))
            waitForWindow("returned", "选择图集")
            deckPalette("returned", if (case == "cancel") firstWarm else !firstWarm)
            captureDeck("returned").recycle()
        }
        fun select(expected: Uri): AlbumManager.PendingArchive? {
            val deck = waitForWindow("ready", "卡片")
            val area = Rect().also(deck.window::getBoundsInScreen)
            val previous = manager.getLastPendingArchive()?.id
            when (entry) {
                TagSelectionMode.FIXED_TAP -> {
                    if (case == "hidden") {
                        val ordered = manager.albums.value.filter { it.id in setOf(albumName(0), album) }
                        check(ordered.map { it.id } == listOf(albumName(0), album) && ordered.first().isHidden)
                        check(find(deck.root, albumName(0))?.isVisibleToUser != true)
                        record("before tap hidden=${ordered.first().id} then visible=$album")
                    }
                    val target = bounds(requireNotNull(find(deck.root, album)))
                    check(!target.isEmpty && target.bottom < bounds(requireNotNull(find(deck.root, "卡片"))).top)
                    if (case == "cancel") {
                        check(!GenieDeleteAnimTestHook.holdNextStart)
                        GenieDeleteAnimTestHook.holdNextStart = true
                        try {
                            tap(target)
                            await("Genie never entered hold") { !GenieDeleteAnimTestHook.holdNextStart }
                            val y = area.centerY()
                            shell("input swipe ${area.centerX()} $y ${advanceX(area)} $y 420")
                            SystemClock.sleep(400)
                            captureDeck("held-after-drag").recycle()
                            check(manager.getLastPendingArchive() == null)
                            record("Genie held through drag, no pending action")
                            switchPages()
                            return null
                        } finally {
                            GenieDeleteAnimTestHook.holdNextStart = false
                        }
                    }
                    tap(target)
                }
                TagSelectionMode.LIST_POPUP -> {
                    val window = openSheet("single", minimumRows = 1)
                    screenshot("single", window)
                    tap(bounds(visibleRows(window.root).single().second))
                }
                TagSelectionMode.SWIPE_AUTO -> {
                    touchSwipe(area.centerX(), area.height() * 3 / 10, area.height() * 6 / 10) {
                        SystemClock.sleep(400)
                        captureDeck("$entry-moving").recycle()
                    }
                }
            }
            await("New archive not queued for $expected") {
                manager.getLastPendingArchive()?.let { it.id != previous } == true
            }
            val action = requireNotNull(manager.getLastPendingArchive())
            record("queued action=${action.id} source=${action.imageUri} target=${action.albumId}")
            check(action.albumId == album && action.imageId == ContentUris.parseId(expected) &&
                action.imageUri == expected.toString())
            waitForWindow("archive confirmation", "待归档至「$album」")
            return action
        }
        try {
            captureDeck("$entry-start").recycle()
            val initial = select(first)
            val sequence = case == "sequence"
            if (sequence) {
                deckPalette("next", !firstWarm)
                check(manager.getLastPendingArchive()?.id == requireNotNull(initial).id)
                select(second)
            }
            if (case != "cancel") {
                waitForWindow("direct undo", "撤销")
                captureDeck("$entry-undo").recycle()
            }
            val undoRequested = case == "fallback" || case == "undo" || case == "reuse" || sequence
            if (undoRequested) {
                val undo = waitForWindow("ready to undo", "撤销")
                tap(bounds(requireNotNull(find(undo.root, "撤销"))))
                await("Undo did not clear pending archive") { manager.getLastPendingArchive() == null }
                deckPalette("restored", if (sequence) !firstWarm else firstWarm)
            } else if (case == "switch") {
                switchPages()
            }
            val committed = case in setOf("commit", "reuseCommit", "sequence", "switch", "hidden")
            val title = when {
                case == "failure" -> "未能确认归档成功"
                committed && existing != null -> "已复用副本"
                committed -> "已新建副本"
                else -> null
            }
            SystemClock.sleep(UNDO_SNACKBAR_DURATION_MS + 1_200)
            if (title != null) await("No terminal history for $album") { history().isNotEmpty() }
            instrumentation.waitForIdleSync()
            val after = copies(album)
            val members = runBlocking { manager.getImageIdsForAlbum(album) }
            val sources = manager.getSourceImagesForAlbum(album)
            val ledger = runBlocking { manager.copyEvidenceStore.loadAll().filterKeys { it in originals.keys.map(Uri::toString) } }
            val log = history().map { it.title }
            record("after copies=$after members=$members sources=$sources ledger=$ledger usage=${uses()} history=$log")
            check(manager.getLastPendingArchive() == null && targetWindow("撤销") == null)
            originals.forEach { (uri, data) -> check(bytes(uri).contentEquals(data)) }
            if (undoRequested || case == "cancel") deckPalette("after timeout", if (sequence) !firstWarm else firstWarm)
            check(members.sorted() == after.keys.map(ContentUris::parseId).sorted())
            check(after.size == if (committed || existing != null) 1 else 0)
            if (existing != null) check(after.keys.single() == existing)
            after.keys.forEach { check(bytes(it).contentEquals(originals.getValue(first))) }
            check(uses() == if (committed) 1 else 0)
            check(sources == if (committed) listOf(first) else emptyList())
            check(log == listOfNotNull(title?.let { "$it · $album" }))
            if (case == "hidden") {
                val hidden = albumName(0)
                check(copies(hidden).isEmpty() && manager.getSourceImagesForAlbum(hidden).isEmpty())
                check(tracker.getAlbumStats(hidden) == null)
                check(runBlocking { OrganizerHistory.read(context).none { it.title.endsWith(" · $hidden") } })
                record("hidden=$hidden has no copies, sources, usage or history")
            }
            if (committed) {
                val evidence = ledger.values.single()
                check(ledger.keys.single() == first.toString() && evidence.albumId == album &&
                    Uri.parse(evidence.destinationUri) == after.keys.single())
            } else check(ledger.isEmpty())
            captureDeck("$entry-final").recycle()
            if (case == "cancel") {
                // A held animation can still paint the old photo while all gestures stay blocked.
                val deck = waitForWindow("after cancellation", "选择图集")
                val area = Rect().also(deck.window::getBoundsInScreen)
                val y = area.centerY()
                shell("input swipe ${area.centerX()} $y ${advanceX(area)} $y 420")
                deckPalette("gesture unlocked after cancellation", !firstWarm)
                captureDeck("unlocked-next").recycle()
                check(manager.getLastPendingArchive() == null && copies(album).isEmpty() && history().isEmpty())
                record("After cancellation a real swipe advanced to $second")
            }
            phase("$entry $case glass=$glass verified")
        } finally {
            // Only remove our own generated, byte-verified fixtures after all observations.
            val targets = if (case == "hidden") listOf(albumName(0), album) else listOf(album)
            targets.flatMap { copies(it).entries }.forEach { (uri, name) ->
                val source = when (name) {
                    photoName(true) -> warm
                    photoName(false) -> cool
                    else -> null
                }
                if (source != null && uri !in media && bytes(uri).contentEquals(originals.getValue(source))) media += uri
            }
            targets.filter { tracker.getAlbumStats(it) != null }.forEach(tracker::clearAlbumRecords)
            runBlocking { manager.clearDeletedUris(originals.keys.map(Uri::toString).toSet()) }
        }
    }

    private fun sheetTour(initial: AppWindow, manager: AlbumManager, expand: Boolean) {
        fun settled(label: String): AppWindow {
            SystemClock.sleep(600)
            val sheet = waitForWindow(label, sheetTitle)
            check(sheet.window.id == initial.window.id)
            screenshot(label, sheet)
            instrumentation.runOnMainSync {
                ArchiveSheetListProbe.active?.let { probe ->
                    val info = probe.rowCounts()
                    record("$label complete=${info.first} partial=${info.second}")
                }
            }
            return sheet
        }
        val normal = settled("tour-normal")
        val before = visibleRows(normal.root).size
        if (expand) {
            tap(bounds(requireNotNull(find(normal.root, "展开相册列表"))))
            val expanded = settled("tour-expanded")
            val more = visibleRows(expanded.root).size
            check(more > before) { "Expanded sheet still shows $more rows, before=$before" }
            record("visible rows normal=$before expanded=$more")
            tap(bounds(requireNotNull(find(expanded.root, "收起相册列表"))))
            val collapsed = settled("tour-collapsed")
            check(visibleRows(collapsed.root).size == before && find(collapsed.root, "展开相册列表") != null)
        }
        val list = waitForScrollWindow("tour", 0, initial.window.id)
        val rows = list.rows
        val anchor = if (observeNativeList) requireNotNull(readNativeList()) else null
        touchSwipe(bounds(list.scrollable).centerX(), bounds(rows[rows.lastIndex - 1].second).centerY(),
            bounds(rows.first().second).centerY()) {}
        val moved = settled("tour-scrolled")
        if (anchor != null) {
            val later = requireNotNull(awaitNativeList("tour moved") { it.sameModal(anchor) && it.hasAdvancedFrom(anchor) })
            record("scroll before=${anchor.describe()} after=${later.describe()}")
        } else {
            check(visibleRows(moved.root).maxOf { it.first } > rows.maxOf { it.first })
        }
        shell("input keyevent KEYCODE_BACK")
        waitForWindow("tour-back", deckHint)
        await("Archive sheet still open") { targetWindow(sheetTitle) == null }
        check(manager.getLastPendingArchive() == null)
        captureDeck("tour-back").recycle()
        if (args.getString("archiveDrag") == "true") {
            val reopened = openSheet("drag")
            val title = bounds(requireNotNull(find(reopened.root, sheetTitle)))
            val area = Rect().also(reopened.window::getBoundsInScreen)
            touchSwipe(area.centerX(), title.centerY(), area.bottom - 180) {}
            await("drag did not dismiss") { targetWindow(sheetTitle) == null }
            waitForWindow("drag closed", deckHint)
            check(manager.getLastPendingArchive() == null)
            record("drag dismissed without archive")
        }
        captureDeck("tour-closed").recycle()
        phase("sheet tour passed")
    }

    private data class Patch(val bounds: androidx.compose.ui.unit.IntRect, val red: Int, val blue: Int) {
        fun isWarm(): Boolean {
            check(abs(red - blue) > 30) { "wrong photo palette: $this" }
            return red > blue
        }
    }

    private fun captureDeck(label: String): Bitmap {
        val bitmap = requireNotNull(automation.takeScreenshot())
        File(out, "$label.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return bitmap
    }

    private fun deckPalette(label: String, expected: Boolean? = null, timeout: Long = 10_000): Boolean {
        val until = SystemClock.uptimeMillis() + timeout
        var previous: Boolean? = null
        do {
            val bitmap = requireNotNull(automation.takeScreenshot())
            val pixel = try { bitmap.getPixel(bitmap.width / 2, bitmap.height / 2) }
            finally { bitmap.recycle() }
            val delta = Color.red(pixel) - Color.blue(pixel)
            val current = (delta > 0).takeIf { abs(delta) > 65 }
            if (current != null && current == previous && (expected == null || current == expected)) return current
            previous = current
            SystemClock.sleep(120)
        } while (SystemClock.uptimeMillis() < until)
        error("$label did not show the expected Deck fixture palette (expected=$expected last=$previous)")
    }

    private fun readBackdrop(): ArchiveSheetListProbe.Backdrop? {
        var reading: ArchiveSheetListProbe.Backdrop? = null
        instrumentation.runOnMainSync { reading = ArchiveSheetListProbe.backdrop?.invoke() }
        return reading
    }

    private fun verifyBitmapReuse(label: String) {
        var preparation: ArchiveSheetListProbe.BitmapPreparation? = null
        instrumentation.runOnMainSync {
            preparation = ArchiveSheetListProbe.active?.bitmapPreparation?.invoke()
        }
        val state = requireNotNull(preparation) { "$label: no modal bitmap preparation" }
        record("$label bitmap preparation=$state")
        val expectedCopies = if (state.config == Bitmap.Config.HARDWARE) 1 else 0
        check(state.ready && state.attempts == 1 && state.hardwareCopies == expectedCopies) {
            "$label: expected one preparation ($expectedCopies hardware copies); got $state"
        }
    }

    private fun readPatch(label: String, deck: Bitmap? = null): Patch {
        val until = SystemClock.uptimeMillis() + 8_000
        var reading = readBackdrop()
        while (reading?.sampled != true && SystemClock.uptimeMillis() < until) {
            SystemClock.sleep(80)
            reading = readBackdrop()
        }
        check(reading?.sampled == true) { "$label: photo patch not painted, last=$reading" }
        val patch = reading.patch
        val source = reading.source
        check(patch.left > source.left && patch.top > source.top &&
            patch.right < source.right && patch.bottom < source.bottom &&
            patch.width > 0 && patch.height > 0) { "$label: sample escaped photo $reading" }
        fun greenDelta(bitmap: Bitmap): Double {
            fun half(from: Int, to: Int): Double = (from until to).map { x ->
                Color.green(bitmap.getPixel(x, patch.top + 3))
            }.average()
            return half(patch.left + patch.width / 8, patch.left + patch.width / 3) -
                half(patch.right - patch.width / 3, patch.right - patch.width / 8)
        }
        val deckDelta = deck?.let(::greenDelta)
        check(deckDelta == null || abs(deckDelta) > 18)
        val visibleBy = SystemClock.uptimeMillis() + 2_000
        var last: Patch? = null
        var lastLandmark: Double? = null
        do {
            val screenshot = requireNotNull(automation.takeScreenshot())
            try {
                val points = buildList {
                    for (y in patch.top + 2 until patch.bottom - 2) {
                        for (x in patch.left + patch.width / 4 until patch.right - patch.width / 4) {
                            add(screenshot.getPixel(x, y))
                        }
                    }
                }
                check(points.isNotEmpty())
                val result = Patch(patch, points.map(Color::red).average().toInt(), points.map(Color::blue).average().toInt())
                val patchDelta = deckDelta?.let { greenDelta(screenshot) }
                last = result
                lastLandmark = patchDelta
                if (readBackdrop() == reading && abs(result.red - result.blue) > 30 &&
                    (deckDelta == null || (patchDelta != null && abs(patchDelta) > 8 && deckDelta * patchDelta > 0))
                ) {
                    if (deckDelta != null) record("$label spatial landmark at $patch: deck=$deckDelta sampled=$patchDelta")
                    save(screenshot, "sample-$label")
                    record("$label source=$source patch=$result pixels=" + points.size)
                    return result
                }
                if (SystemClock.uptimeMillis() >= visibleBy) save(screenshot, "sample-$label-failure")
            } finally {
                screenshot.recycle()
            }
            SystemClock.sleep(80)
        } while (SystemClock.uptimeMillis() <= visibleBy + 80)
        error("$label: sampled pixels did not settle at $patch: $last, deck=$deckDelta sampled=$lastLandmark")
    }

    private fun measure(label: String, enabled: Boolean, rounds: Int, prefs: AppPreferences): List<Int> {
        prefs.themeMode = ThemeMode.LIGHT
        prefs.liquidGlassLabEnabled = enabled
        return ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var deckToken: IBinder? = null
            if (observeNativeList) scenario.onActivity { deckToken = it.window.decorView.windowToken }
            phase("$label Deck")
            var window = openSheet(label)
            phase("$label modal visible")
            var measuredModal: NativeArchiveList? = null
            var firstModal: NativeArchiveList? = null
            val initialPatch = if (enabled && observeNativeList) {
                readPatch("warm-light").also {
                    check(it.isWarm())
                    verifyBitmapReuse("warm-light")
                }
            } else {
                check(readBackdrop()?.sampled != true)
                null
            }
            val pixels = screenshot(label, window)
            File(out, "$label-memory.txt").writeText(shell("dumpsys meminfo ${context.packageName}"))
            phase("$label initial render verified")
            shell("dumpsys gfxinfo ${context.packageName} reset")
            try {
                repeat(rounds) { round ->
                    if (round != 0 && !observeNativeList) {
                        shell("input keyevent KEYCODE_BACK")
                        waitForWindow("$label-$round Deck", deckHint)
                        check(targetWindow(sheetTitle) == null) { "prior archive sheet still visible" }
                        window = openSheet("$label-$round")
                    }
                    val roundWindow = waitForScrollWindow(label, round, window.window.id)
                    val before = roundWindow.rows
                    val first = before.first()
                    val list = roundWindow.scrollable
                    val listBounds = bounds(list)
                    val from = bounds(before[before.lastIndex - 1].second).centerY()
                    // Scroll toward the end without pulling the bottom sheet down at list start.
                    val to = if (observeNativeList) {
                        bounds(before[before.lastIndex - 3].second).centerY()
                    } else bounds(before[1].second).centerY()
                    val x = listBounds.centerX()
                    check(from - to > 120 && listBounds.contains(x, from) && listBounds.contains(x, to)) {
                        "too little visible list for a real swipe"
                    }
                    record("$label round=$round window=${window.window.id} list=$listBounds " +
                        "actions=${list.actionList.map { it.id }} swipe=$x,$from->$x,$to before=${rowPositions(before)}")
                    val nativeBefore = if (observeNativeList) {
                        requireNotNull(awaitNativeList("binding archive window ${window.window.id}") {
                            it.snapshot.windowToken != requireNotNull(deckToken) &&
                                it.snapshot.visibleItems.any { row -> row.key == fixtureKeys.getValue(first.first) }
                        }) { "archive list did not bind to focused modal ${window.window.id}" }
                    } else null
                    if (nativeBefore != null) record("$label round=$round native before=${nativeBefore.describe()}")
                    if (nativeBefore != null) {
                        val initialModal = firstModal
                        if (initialModal == null) firstModal = nativeBefore
                        else check(nativeBefore.sameModal(initialModal)) { "archive sheet remounted between scrolls" }
                    }
                    touchSwipe(x, from, to) {
                        if (initialPatch != null) {
                            val moving = readBackdrop()
                            check(moving?.sampled == true && moving.patch == initialPatch.bounds) {
                                "title background lost alignment during list motion"
                            }
                            if (round == rounds - 1) {
                                val frame = requireNotNull(automation.takeScreenshot())
                                val rect = initialPatch.bounds
                                val colors = (rect.left + rect.width / 4 until rect.right - rect.width / 4).map {
                                    val pixel = frame.getPixel(it, rect.top + 3)
                                    Color.red(pixel) - Color.blue(pixel)
                                }
                                val delta = colors.average()
                                save(frame, "$label-during-scroll")
                                record("moving frame sampled area red-blue=$delta")
                                check(delta > 30) { "warm title lost its photo during scroll ($delta)" }
                            }
                        }
                    }
                    val advancedTo = if (nativeBefore != null) {
                        val moved = awaitNativeList("after physical swipe in window ${window.window.id}") {
                            it.sameModal(nativeBefore) && it.hasAdvancedFrom(nativeBefore)
                        }
                        measuredModal = moved
                        record("$label round=$round native after=${moved?.describe()}")
                        moved?.firstAlbum()
                    } else {
                        val moved = observeRows(window.window.id, first.first, 6_000)
                        record("$label round=$round after=${rowPositions(moved)}")
                        moved.firstOrNull()?.first?.takeIf { it > first.first }
                    }
                    if (advancedTo == null) {
                        automation.takeScreenshot()?.let { save(it, "$label-physical-scroll-failure") }
                        error("$label round $round no verified album advance after physical scroll from ${first.first}")
                    }
                    val movement = if (nativeBefore != null) {
                        val after = requireNotNull(measuredModal).snapshot
                        "viewport=${nativeBefore.snapshot.firstIndex}:${nativeBefore.snapshot.firstOffset}" +
                            "->${after.firstIndex}:${after.firstOffset}"
                    } else "firstAlbum=${first.first}->$advancedTo"
                    File(out, "scrolls.txt").appendText("$label round=$round $movement\n")
                    if (initialPatch != null) {
                        check(readPatch("warm-stopped-${round + 1}").isWarm())
                        verifyBitmapReuse("warm-stopped-${round + 1}")
                    }
                }
            } finally {
                val frames = File(out, "$label-framestats.txt")
                frames.writeText(shell("dumpsys gfxinfo ${context.packageName} framestats"))
            }
            val finalModal = measuredModal
            val sameModal = if (finalModal != null) {
                readNativeList()?.sameModal(finalModal) == true
            } else {
                targetWindow(windowId = window.window.id) != null
            }
            check(sameModal) { "archive modal changed after the measured scroll" }
            if (initialPatch != null) check(readPatch("warm-after-scroll").isWarm())
            save(requireNotNull(automation.takeScreenshot()), "$label-after-scroll")
            pixels
        }
    }

    private data class AppWindow(val window: AccessibilityWindowInfo, val root: AccessibilityNodeInfo)

    private inner class NativeArchiveList(
        val source: ArchiveSheetListProbe.Sheet,
        val snapshot: ArchiveSheetListProbe.Snapshot
    ) {
        fun firstAlbum(): Int? = snapshot.visibleItems.sortedBy { it.index }.firstNotNullOfOrNull { row ->
            fixtureKeys.entries.singleOrNull { it.value == row.key }?.key
        }

        fun sameModal(other: NativeArchiveList): Boolean =
            source === other.source && snapshot.windowToken == other.snapshot.windowToken

        fun hasAdvancedFrom(before: NativeArchiveList): Boolean {
            val previous = before.snapshot
            val anchorAdvanced = snapshot.firstIndex > previous.firstIndex ||
                (snapshot.firstIndex == previous.firstIndex && snapshot.firstOffset > previous.firstOffset)
            if (!anchorAdvanced) return false
            return previous.visibleItems.any { old ->
                snapshot.visibleItems.any { current ->
                    current.index == old.index && current.key == old.key && old.offset - current.offset >= 48
                }
            }
        }

        fun describe(): String = "token=${snapshot.windowToken} firstIndex=${snapshot.firstIndex} " +
            "offset=${snapshot.firstOffset} visible=${snapshot.visibleItems}"
    }

    private fun readNativeList(): NativeArchiveList? {
        var result: NativeArchiveList? = null
        instrumentation.runOnMainSync {
            val sheet = ArchiveSheetListProbe.active
            val snapshot = sheet?.snapshot()
            if (sheet != null && snapshot != null) result = NativeArchiveList(sheet, snapshot)
        }
        return result
    }

    private fun awaitNativeList(label: String, matches: (NativeArchiveList) -> Boolean): NativeArchiveList? {
        val end = SystemClock.uptimeMillis() + 6_000
        var last: NativeArchiveList? = null
        while (SystemClock.uptimeMillis() < end) {
            last = readNativeList()
            if (last != null && matches(last)) return last
            SystemClock.sleep(150)
        }
        record("$label timed out; last native observation=${last?.describe()}")
        return null
    }

    private fun windowProfile(first: Boolean, draw: Boolean) {
        val rect = Rect().also(waitForWindow("front", deckHint).window::getBoundsInScreen)
        val x = rect.centerX()
        val y = rect.centerY()
        val endX = if (draw) rect.width()*13/14 else rect.width()/14
        val fast = args.getString("fast", "normal")
        fun forward() = shell("input swipe $x $y $endX $y 420")
        fun ready() = await("front switched and usable") {
            val root = targetWindow(deckHint)?.root ?: return@await false
            find(root, photoName(!first))?.isVisibleToUser == true &&
                find(root, "分享当前照片")?.isEnabled == true
        }
        for (label in listOf("first", "again", "switch")) {
            val changed = label == "switch"
            val warm = if (changed) !first else first
            if (changed && fast == "normal") {
                forward()
                ready()
                deckPalette("next", warm)
            }
            SystemClock.sleep(450)
            shell("dumpsys gfxinfo ${context.packageName} reset")
            val times = mutableMapOf<String, Long>()
            val callback = object : android.view.Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    val now = SystemClock.uptimeMillis()
                    val sheet = ArchiveSheetListProbe.active
                    if (sheet != null) {
                        times.putIfAbsent("mounted", now)
                        if ("focus" !in times && sheet.snapshot()?.visibleItems?.isNotEmpty() == true)
                            times["focus"] = now
                        if (sheet.bitmapPreparation().ready) times.putIfAbsent("bitmap", now)
                        if (ArchiveSheetListProbe.backdrop?.invoke()?.sampled == true)
                            times.putIfAbsent("draw", now)
                    }
                    if ("draw" !in times || "focus" !in times)
                        android.view.Choreographer.getInstance().postFrameCallback(this)
                }
            }
            val down = "input swipe $x ${rect.height()*30/100} $x ${rect.height()*86/100} 400"
            instrumentation.runOnMainSync { android.view.Choreographer.getInstance().postFrameCallback(callback) }
            val start: Long
            try {
                if (changed && fast == "ready") { forward(); ready() }
                start = SystemClock.uptimeMillis()
                if (changed && fast in listOf("direct", "baseline", "short")) {
                    forward()
                    val release = SystemClock.uptimeMillis()
                    val duration = if (args.getString("earlyRelease") == "true") "32" else "110"
                    shell(if (fast == "short") down.removeSuffix("400") + duration else down)
                    times["release"] = release
                }
                else shell(down)
                SystemClock.sleep((start + 3500 - SystemClock.uptimeMillis()).coerceAtLeast(0))
            } finally {
                instrumentation.runOnMainSync { android.view.Choreographer.getInstance().removeFrameCallback(callback) }
            }
            val elapsed = SystemClock.uptimeMillis()-start
            File(out, "$label-window.txt").writeText(shell("dumpsys gfxinfo ${context.packageName} framestats"))
            record("window $label start=$start elapsed=$elapsed warm=$warm fast=$fast ${times.mapValues { it.value-start }}")
            if (changed) {
                if (fast in listOf("direct", "short")) record("incoming=${ArchiveSheetListProbe.incoming} expected=${photoName(warm)}")
                if (fast in listOf("direct", "short")) {
                    record("stream=${ArchiveSheetListProbe.stream}")
                    check(ArchiveSheetListProbe.incoming == photoName(warm))
                }
            }
            check("draw" in times && "focus" in times) { "panel not ready $label" }
            val patch = requireNotNull(readBackdrop()).patch
            val shot = captureDeck("window-$label")
            val pixel = shot.getPixel(patch.center.x,patch.center.y)
            shot.recycle()
            val diff = Color.red(pixel)-Color.blue(pixel)
            record("delta=$diff expected=${photoName(warm)}")
            check(abs(diff)>30 && (diff>0)==warm)
            shell("input keyevent KEYCODE_BACK")
            await("dismiss") { targetWindow(sheetTitle)==null && readBackdrop()==null }
            check(deckPalette("back")==warm)
        }
        File(out, "post-memory.txt").writeText(shell("dumpsys meminfo ${context.packageName}"))
    }

    private fun profileSheet(warm: Boolean, label: String, changeCard: Boolean = false) {
        val area = Rect().also(waitForWindow(label, deckHint).window::getBoundsInScreen)
        val x = area.centerX()
        val top = area.height() * 30 / 100
        val bottom = area.height() * 86 / 100
        shell("dumpsys gfxinfo ${context.packageName} reset")
        val stamps = java.util.concurrent.ConcurrentHashMap<String, Long>()
        val armed = java.util.concurrent.atomic.AtomicBoolean(true)
        val callback = object : android.view.Choreographer.FrameCallback {
            override fun doFrame(time: Long) {
                if (!armed.get()) return
                val now = SystemClock.uptimeMillis()
                val sheet = ArchiveSheetListProbe.active
                if (sheet != null) {
                    stamps.putIfAbsent("mounted", now)
                    val prep = sheet.bitmapPreparation()
                    if (prep.ready) stamps.putIfAbsent("ready", now)
                    if (sheet.snapshot() != null) stamps.putIfAbsent("focused", now)
                    if (ArchiveSheetListProbe.backdrop?.invoke()?.sampled == true) stamps.putIfAbsent("drawn", now)
                }
                android.view.Choreographer.getInstance().postFrameCallback(this)
            }
        }
        instrumentation.runOnMainSync { android.view.Choreographer.getInstance().postFrameCallback(callback) }
        var release = 0L
        var start = 0L
        var shots = 0
        var worst = 0L
        var wrong = 0
        try {
            if (changeCard) {
                val y = area.centerY()
                shell("input swipe $x $y ${area.left + area.width()*13/14} $y 420")
                release = SystemClock.uptimeMillis()
                await("next DRAW card and enabled share") {
                    val root = targetWindow(deckHint)?.root ?: return@await false
                    find(root, photoName(warm))?.isVisibleToUser == true &&
                        find(root, "分享当前照片")?.isEnabled == true
                }
            }
            start = SystemClock.uptimeMillis()
            automation.executeShellCommand("input swipe $x $top $x $bottom 400").use {
                while (SystemClock.uptimeMillis() - start < 6500) {
                    val tick = SystemClock.uptimeMillis()
                    val shot = automation.takeScreenshot() ?: continue
                    val now = SystemClock.uptimeMillis()
                    worst = maxOf(worst, now-tick)
                    shots++
                    // Light sheet crossing the lower card, then the title over the front photo.
                    val edge = shot.getPixel(area.width()/24, area.height() * 65 / 100)
                    val sample = shot.getPixel(x, area.height() * 33 / 100)
                    shot.recycle()
                    if (Color.blue(edge) > 205 && Color.red(edge) > 205 && Color.green(edge) > 205 &&
                        stamps.containsKey("mounted")) stamps.putIfAbsent("visible", now)
                    val delta = Color.red(sample)-Color.blue(sample)
                    if (stamps.containsKey("visible") &&
                        minOf(Color.red(sample), Color.blue(sample)) > 85 && abs(delta) >= 30) {
                        if ((delta > 0) != warm) wrong++
                        else {
                            stamps.putIfAbsent("tint", now)
                            if (stamps.containsKey("drawn")) { stamps["color"] = now; break }
                        }
                    }
                    SystemClock.sleep(12)
                }
            }
        } finally { armed.set(false) }
        var prep: ArchiveSheetListProbe.BitmapPreparation? = null
        instrumentation.runOnMainSync { prep = ArchiveSheetListProbe.active?.bitmapPreparation?.invoke() }
        if (changeCard) record("right release to new card and swipe=${start-release} ms")
        record("time $label warm=$warm ${stamps.mapValues { it.value-start }} shots=$shots captureMax=$worst wrong=$wrong prep=$prep")
        File(out, "$label-frames.txt").writeText(shell("dumpsys gfxinfo ${context.packageName} framestats"))
        check(stamps.containsKey("color") && wrong == 0)
        shell("input keyevent KEYCODE_BACK")
        await("close after timing") { targetWindow(sheetTitle) == null }
        SystemClock.sleep(350)
    }

    private fun openSheet(stage: String, minimumRows: Int = 3): AppWindow {
        val deck = waitForWindow("$stage Deck", deckHint)
        val bar = Rect().also(deck.window::getBoundsInScreen)
        check(!bar.isEmpty)
        val x = bar.centerX()
        val top = bar.top + (bar.height() * .30).toInt()
        val bottom = bar.top + (bar.height() * .86).toInt()
        shell("input swipe $x $top $x $bottom 400")
        var sheet = waitForWindow("$stage sheet", sheetTitle)
        check(sheet.window.id != deck.window.id) { "archive UI did not open in its modal window" }
        val sheetId = sheet.window.id
        val readyBy = SystemClock.uptimeMillis() + 5_000
        while (visibleRows(sheet.root).size < minimumRows && SystemClock.uptimeMillis() < readyBy) {
            SystemClock.sleep(100)
            targetWindow(windowId = sheetId)?.let { sheet = it }
        }
        check(visibleRows(sheet.root).size >= minimumRows) { "archive window did not have fixture list rows" }
        record("$stage Deck=${deck.window.id} sheet=${sheet.window.id} owner=${sheet.root.packageName} title=$sheetTitle rows=${visibleRows(sheet.root).map { it.first }}")
        return sheet
    }

    private data class ScrollWindow(
        val rows: List<Pair<Int, AccessibilityNodeInfo>>,
        val scrollable: AccessibilityNodeInfo
    )

    private fun waitForScrollWindow(label: String, round: Int, windowId: Int): ScrollWindow {
        val end = SystemClock.uptimeMillis() + 6_000
        var observation = "no matching focused or active window"
        do {
            val current = targetWindow(windowId = windowId) { observation = it }
            if (current != null) {
                val rows = visibleRows(current.root).sortedBy { bounds(it.second).centerY() }
                val list = scrollableList(current.root)
                if (rows.size >= 4 && list != null) return ScrollWindow(rows, list)
                val title = find(current.root, sheetTitle)
                observation = "owner=${current.root.packageName} titlePresent=${title != null} " +
                    "titleVisible=${title?.isVisibleToUser} rows=${rows.size} scrollable=${list != null}"
            }
            SystemClock.sleep(100)
        } while (SystemClock.uptimeMillis() < end)
        val windows = automation.windows.joinToString { window ->
            "id=${window.id} type=${window.type} active=${window.isActive} focused=${window.isFocused}"
        }
        val failure = "$label round=${round + 1} window=$windowId timeout ($observation) windows=[$windows]"
        record(failure)
        automation.takeScreenshot()?.let { save(it, "$label-round-${round + 1}-window-timeout") }
        error(failure)
    }

    private fun targetWindow(
        title: String? = null,
        windowId: Int? = null,
        onUnavailable: (String) -> Unit = {}
    ): AppWindow? {
        require(title != null || windowId != null)
        // A scrolled Dialog can keep serving cached descendants from its previous viewport.
        if (Build.VERSION.SDK_INT >= 34) {
            automation.clearCache()
        } else {
            // Android 12 clears the client cache when it reapplies these unchanged settings.
            automation.serviceInfo = automation.serviceInfo
        }
        val candidates = automation.windows.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && (it.isFocused || it.isActive) &&
                (windowId == null || it.id == windowId)
        }
        for (window in candidates) {
            val root = window.root
            if (root?.packageName?.toString() == context.packageName && root != null &&
                (title == null || find(root, title)?.isVisibleToUser == true)
            ) return AppWindow(window, root)
            onUnavailable(if (root == null) "window present but root missing" else "owner=${root.packageName}")
        }
        if (candidates.isEmpty()) onUnavailable("no matching focused or active window")
        return null
    }

    private fun waitForWindow(stage: String, title: String): AppWindow {
        val end = SystemClock.uptimeMillis() + 25_000
        while (SystemClock.uptimeMillis() < end) {
            targetWindow(title)?.let { return it }
            SystemClock.sleep(180)
        }
        record("$stage timeout title=$title windows=" + automation.windows.joinToString { window ->
            "id=${window.id} type=${window.type} owner=${window.root?.packageName} active=${window.isActive} focused=${window.isFocused}"
        })
        automation.takeScreenshot()?.let { save(it, "failure") }
        error("$stage: no focused/active Tabula window showing $title")
    }

    private fun allNodes(node: AccessibilityNodeInfo): Sequence<AccessibilityNodeInfo> = sequence {
        yield(node)
        for (index in 0 until node.childCount) node.getChild(index)?.let { yieldAll(allNodes(it)) }
    }

    private fun find(root: AccessibilityNodeInfo, label: String) = allNodes(root).firstOrNull {
        it.text?.toString() == label || it.contentDescription?.toString() == label
    }

    private fun visibleRows(root: AccessibilityNodeInfo): List<Pair<Int, AccessibilityNodeInfo>> =
        allNodes(root).mapNotNull { node ->
            val name = node.text?.toString() ?: node.contentDescription?.toString() ?: return@mapNotNull null
            val index = name.takeIf { it.startsWith(albumPrefix) }?.removePrefix(albumPrefix)?.toIntOrNull()
                ?: return@mapNotNull null
            if (!node.isVisibleToUser || bounds(node).isEmpty) null else index to node
        }.distinctBy { it.first }.toList()

    private fun scrollableList(root: AccessibilityNodeInfo) = allNodes(root).firstOrNull { node ->
        node.isVisibleToUser && node.isScrollable && visibleRows(node).size >= 3
    }

    private fun rowPositions(rows: List<Pair<Int, AccessibilityNodeInfo>>) =
        rows.map { (index, node) -> "$index@${bounds(node).top}" }

    private fun observeRows(windowId: Int, previousFirst: Int, timeoutMs: Long): List<Pair<Int, AccessibilityNodeInfo>> {
        val end = SystemClock.uptimeMillis() + timeoutMs
        var rows = emptyList<Pair<Int, AccessibilityNodeInfo>>()
        while (SystemClock.uptimeMillis() < end) {
            val current = targetWindow(windowId = windowId)
            if (current != null) {
                rows = visibleRows(current.root).sortedBy { bounds(it.second).centerY() }
                if (rows.firstOrNull()?.first?.let { it > previousFirst } == true) break
            }
            SystemClock.sleep(150)
        }
        return rows
    }

    private fun touchSwipe(x: Int, fromY: Int, toY: Int, during: () -> Unit) {
        val downTime = SystemClock.uptimeMillis()
        for (step in 0..16) {
            val action = when (step) {
                0 -> MotionEvent.ACTION_DOWN
                16 -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val y = fromY + (toY - fromY) * step / 16f
            val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x.toFloat(), y, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(automation.injectInputEvent(event, true)) { "archive touch injection rejected: step=$step y=$y" }
            } finally {
                event.recycle()
            }
            SystemClock.sleep(25)
            if (step == 8) during()
        }
        record("archive touch injection accepted all 17 events")
    }

    private fun albumName(index: Int) = "$albumPrefix${index.toString().padStart(2, '0')}"
    private fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also(node::getBoundsInScreen)
    private fun tap(rect: Rect) = shell("input tap ${rect.centerX()} ${rect.centerY()}")
    private fun phase(label: String) {
        record("phase=$label")
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\nphase=$label\n") })
    }

    private fun record(line: String) = File(out, "diagnostics.txt").appendText("$line\n")

    private fun screenshot(label: String, window: AppWindow): List<Int> {
        val title = bounds(requireNotNull(find(window.root, sheetTitle)))
        val bitmap = requireNotNull(automation.takeScreenshot())
        check(title.intersect(0, 0, bitmap.width, bitmap.height))
        val colors = IntArray(title.width() * title.height())
        bitmap.getPixels(colors, 0, title.width(), title.left, title.top, title.width(), title.height())
        val tones = colors.map { color -> (color shr 16) and 0xff }
        save(bitmap, label)
        check(abs(tones.max() - tones.min()) >= 90) { "$label: title pixels lack visible light/dark separation" }
        // The expand action shortens only the glass title node. Compare the same
        // leading glyph region in both themes, retaining the full-node contrast check.
        val width = (96 * context.resources.displayMetrics.density).toInt()
        check(title.width() >= width)
        return List(width * title.height()) { i -> colors[(i / width) * title.width() + i % width] }
    }

    private fun save(bitmap: Bitmap, label: String) {
        try { File(out, "$label.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }

    private fun photoName(warm: Boolean) = "archive-deck-$nonce-${if (warm) "warm" else "cool"}.jpg"

    private fun insertPhoto(warm: Boolean = true, path: String = "Pictures/ArchiveBench/"): Uri {
        val resolver = context.contentResolver
        val photo = requireNotNull(resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, photoName(warm))
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, path)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            val image = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(image)
                val paint = Paint()
                if (warm) {
                    canvas.drawColor(0xffed2514.toInt())
                    paint.color = 0xffed7b14.toInt()
                    canvas.drawRect(160f, 0f, 320f, 240f, paint)
                    paint.color = 0x20900010
                    for (x in 0 until 320 step 38) canvas.drawRect(x.toFloat(), 0f, x + 12f, 240f, paint)
                } else {
                    canvas.drawColor(0xff147bed.toInt())
                    paint.color = 0xff1420ed.toInt()
                    canvas.drawRect(160f, 0f, 320f, 240f, paint)
                    paint.color = 0x20001090
                    for (y in 0 until 240 step 34) canvas.drawRect(0f, y.toFloat(), 320f, y + 11f, paint)
                }
                requireNotNull(resolver.openOutputStream(photo)).use {
                    check(image.compress(Bitmap.CompressFormat.JPEG, 88, it))
                }
            } finally { image.recycle() }
            check(resolver.update(photo, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null) == 1)
            return photo
        } catch (failure: Exception) {
            runCatching { resolver.delete(photo, null, null) }
            throw failure
        }
    }

    private fun shell(command: String): String = automation.executeShellCommand(command).use { result ->
        FileInputStream(result.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
    }
}
