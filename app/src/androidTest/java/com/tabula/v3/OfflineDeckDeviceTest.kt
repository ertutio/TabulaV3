package com.tabula.v3

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.OrganizerHistory
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.ui.components.CardLiveBadgeObservation
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** Run on an empty candidate emulator with its network disconnected by the caller. */
class OfflineDeckDeviceTest : ViewerGlassDeviceFixture() {
    private data class Fixture(val uri: Uri, val bytes: ByteArray, val valid: Boolean)

    @Test fun emptyLibrary() = exercise(emptyList()) { _, _ ->
        await("empty deck and its navigation") {
            visible("没有找到照片") && visible("回收站") && visible("设置")
        }
    }

    @Test fun failedStartupCanRetryAfterDismissingDialog() = exerciseFailedStartup(dismissDialog = true)

    @Test fun failedStartupCanRetryFromDialog() = exerciseFailedStartup(dismissDialog = false)

    private fun exerciseFailedStartup(dismissDialog: Boolean) {
        try {
            exercise(listOf(true), beforeLaunch = { MediaLoadTestHook.failNextRead() }) { scenario, photos ->
                await("first library load error dialog") {
                    visible("重试") && (visible("未能加载照片") || visible("回收站记录未能读取"))
                }
                MediaLoadTestHook.armOnce()
                val retryLabel = if (dismissDialog) {
                    ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    await("dismissed dialog leaves a retry and no false empty library", diagnostics = {
                        val labels = nodes().filter { it.isVisibleToUser }
                            .mapNotNull { (it.text ?: it.contentDescription)?.toString() }.distinct()
                        "labels=$labels parkedRows=${MediaLoadTestHook.parkedRows()}"
                    }) {
                        !visible("重试") && visible("未能加载照片") && visible("重新加载") &&
                            !visible("没有找到照片") && !hasFrontPhoto()
                    }
                    val observeUntil = SystemClock.uptimeMillis() + 750L
                    while (SystemClock.uptimeMillis() < observeUntil) {
                        check(MediaLoadTestHook.parkedRows() == -1) { "Dismissal automatically scanned media" }
                        check(visible("重新加载") && !visible("没有找到照片") && !hasFrontPhoto())
                        SystemClock.sleep(75L)
                    }
                    "重新加载"
                } else {
                    "重试"
                }
                check(MediaLoadTestHook.parkedRows() == -1)
                tapRetry(retryLabel)
                await("explicit retry scans the owned photo") { MediaLoadTestHook.parkedRows() == 1 }
                MediaLoadTestHook.release()
                openAndReturn(scenario, photos.single())
                await("successful retry clears the error and empty states") {
                    !visible("重试") && !visible("重新加载") && !visible("未能加载照片") &&
                        !visible("回收站记录未能读取") && !visible("没有找到照片")
                }
            }
        } finally {
            MediaLoadTestHook.reset()
        }
    }

    private fun hasFrontPhoto(): Boolean {
        var hasPhoto = false
        ins.runOnMainSync { hasPhoto = !CardLiveBadgeProbe.active?.invoke()?.photoUri.isNullOrBlank() }
        return hasPhoto
    }

    private fun tapRetry(label: String) {
        val node = nodes().first {
            it.isVisibleToUser && it.isEnabled &&
                (it.text?.toString() == label || it.contentDescription?.toString() == label)
        }
        val button = bounds(node)
        check(!button.isEmpty)
        tap(button.centerX(), button.centerY())
    }

    @Test fun singlePhotoAndLandscape() = exercise(listOf(true)) { scenario, photos ->
        val photo = photos.single()
        openAndReturn(scenario, photo)
        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        await("landscape Activity with a laid-out window") {
            var landscape = false
            scenario.onActivity {
                val window = it.windowManager.currentWindowMetrics.bounds
                landscape = it.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE &&
                    window.width() > window.height()
            }
            landscape
        }
        openAndReturn(scenario, photo)
    }

    @Test fun damagedPhotoCanExit() = exercise(listOf(false)) { scenario, photos ->
        val photo = photos.single()
        openAndReturn(scenario, photo)
        openAndReturn(scenario, photo)
    }

    @Test fun damagedPhotoDoesNotBlockNextCard() = exercise(listOf(false, true)) { scenario, photos ->
        val damaged = photos.single { !it.valid }
        val healthy = photos.single { it.valid }
        val initialUri = settled().photoUri
        val first = photos.single { it.uri.toString() == initialUri }
        if (first == healthy) advance(scenario, labeled = healthy, direction = -1)
        openAndReturn(scenario, damaged)
        advance(scenario, labeled = damaged, direction = if (first == damaged) -1 else 1)
        openAndReturn(scenario, healthy)
    }

    private fun exercise(
        validity: List<Boolean>,
        beforeLaunch: () -> Unit = {},
        verify: (ActivityScenario<MainActivity>, List<Fixture>) -> Unit
    ) {
        check(Build.VERSION.SDK_INT in setOf(31, 34, 35) && ctx.packageName in setOf(
            "com.tabula.v3.glass44.rc2", "com.tabula.v3.glass45.rc1"
        )) { "Use a dedicated API 31, 34, or 35 emulator and an isolated candidate package" }
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            ins.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1") { "Only a dedicated emulator may run this test" }
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
            else Manifest.permission.READ_EXTERNAL_STORAGE
        check(ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) { "Grant $permission" }
        check(mediaRows().isEmpty()) { "The emulator must have an empty image table" }

        val oldOnboarding = prefs.hasCompletedOnboarding
        val oldDisclaimer = prefs.hasAcknowledgedDisclaimer
        val oldRecommendation = prefs.recommendMode
        val oldGlass = prefs.liquidGlassLabEnabled
        val oldSwipe = prefs.swipeStyle
        val oldFastScreening = prefs.intentFastScreeningEnabled
        val oldRanking = prefs.preferHomeIntentRanking
        val oldContinue = prefs.continueIntentOnHome
        val previousHistory = runBlocking { OrganizerHistory.read(ctx) }
        val bin = RecycleBinManager.getInstance(ctx)
        val previousBin = runBlocking { bin.readRecycleBinForReview() }
        val previousPendingDeletion = runBlocking { bin.pendingDeletionUris() }
        val owned = mutableListOf<Fixture>()
        val folder = "Pictures/TabulaOffline-${UUID.randomUUID()}/"
        try {
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            prefs.recommendMode = RecommendMode.RANDOM_WALK
            prefs.liquidGlassLabEnabled = true
            prefs.swipeStyle = SwipeStyle.SHUFFLE
            prefs.intentFastScreeningEnabled = false
            prefs.preferHomeIntentRanking = false
            prefs.continueIntentOnHome = false
            ins.runOnMainSync { CardLiveBadgeProbe.enabled = true }
            validity.forEachIndexed { index, valid ->
                owned += seed(folder, "offline-photo-$index.jpg", valid)
            }
            val before = mediaRows()
            check(before.keys == owned.map { it.uri }.toSet())
            beforeLaunch()
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                verify(scenario, owned)
                check(!visible("选择相册") && !visible("撤销") && !visible("撤销单张"))
                check(AlbumManager.getInstance(ctx).getLastPendingArchive() == null)
            }
            check(mediaRows() == before) { "Deck interaction changed image rows" }
            owned.forEach { check(readBytes(it.uri).contentEquals(it.bytes)) }
            runBlocking {
                check(OrganizerHistory.read(ctx) == previousHistory)
                check(bin.readRecycleBinForReview() == previousBin)
                check(bin.pendingDeletionUris() == previousPendingDeletion)
            }
            println("OfflineDeck API=${Build.VERSION.SDK_INT} fixtures=$validity mediaPreserved=true")
        } finally {
            try {
                owned.forEach { ctx.contentResolver.delete(it.uri, null, null) }
            } finally {
                ins.runOnMainSync {
                    CardLiveBadgeProbe.enabled = false
                    CardLiveBadgeProbe.active = null
                }
                prefs.hasCompletedOnboarding = oldOnboarding
                prefs.hasAcknowledgedDisclaimer = oldDisclaimer
                prefs.recommendMode = oldRecommendation
                prefs.liquidGlassLabEnabled = oldGlass
                prefs.swipeStyle = oldSwipe
                prefs.intentFastScreeningEnabled = oldFastScreening
                prefs.preferHomeIntentRanking = oldRanking
                prefs.continueIntentOnHome = oldContinue
            }
        }
    }

    private fun visible(label: String): Boolean = nodes().any {
        it.isVisibleToUser && (it.text?.toString() == label || it.contentDescription?.toString() == label)
    }

    private fun settled(fixture: Fixture? = null): CardLiveBadgeObservation {
        var current: CardLiveBadgeObservation? = null
        await("settled card ${fixture?.uri ?: ""}", timeoutMs = 45_000, diagnostics = { "last=$current" }) {
            ins.runOnMainSync { current = CardLiveBadgeProbe.active?.invoke() }
            current?.let { card ->
                card.settled && card.imageWindow?.let { it.width > 0 && it.height > 0 } == true &&
                    (fixture == null || (card.photoUri == fixture.uri.toString() && card.photoDecoded == fixture.valid))
            } == true
        }
        return requireNotNull(current)
    }

    private fun openAndReturn(scenario: ActivityScenario<MainActivity>, fixture: Fixture) {
        val card = requireNotNull(settled(fixture).imageWindow)
        val (x, y) = screenCenter(scenario, card.left + card.width / 2, card.top + card.height / 2)
        val identity = "viewer_overlay:${MediaStore.VOLUME_EXTERNAL_PRIMARY}|${fixture.uri.lastPathSegment}"
        tap(x, y)
        await("viewer for ${fixture.uri}") { visible(identity) && visible("分享当前照片") }
        val exitAction: String
        if (Build.VERSION.SDK_INT < 35) {
            check(!visible("关闭")) { "The legacy device used the liquid-glass viewer" }
            exitAction = "BACK"
            ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        } else {
            val audit = if (fixture.valid) waitForAudit {
                it["photo"] == identity.removePrefix("viewer_overlay:") &&
                    it["pager"] == "true" && it.scale == 1f &&
                    (it["sampled"] != "true" || it["ready"] == "true")
            } else null
            val (close, share) = stableViewerControls(scenario, identity)
            exitAction = "touch=(${close.centerX()},${close.centerY()}) close=$close share=$share audit=$audit"
            println("OfflineDeck viewerReady uri=${fixture.uri} $exitAction")
            tap(close.centerX(), close.centerY())
        }
        await("single-action viewer exit for ${fixture.uri}", diagnostics = { exitAction }) {
            nodes().none {
                val description = it.contentDescription?.toString().orEmpty()
                description.startsWith("viewer_overlay:") || description == "关闭" || description.startsWith("AUDIT ")
            }
        }
        settled(fixture)
        println("OfflineDeck viewerExited uri=${fixture.uri} action=$exitAction")
    }

    private fun stableViewerControls(
        scenario: ActivityScenario<MainActivity>,
        identity: String
    ): Pair<Rect, Rect> {
        val screen = Rect()
        scenario.onActivity {
            val metrics = it.windowManager.currentWindowMetrics
            screen.set(metrics.bounds)
            screen.top += metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top
        }
        var previous: Pair<Rect, Rect>? = null
        var lastOverlay: Rect? = null
        await("stable close and share controls for $identity", diagnostics = {
            "overlay=$lastOverlay controls=$previous screen=$screen"
        }) {
            val overlay = control(identity)
            lastOverlay = overlay?.let(::bounds)
            val close = viewerActionBounds("关闭")
            val share = viewerActionBounds("分享当前照片")
            val current = if (close != null && share != null) close to share else null
            val photoWindow = lastOverlay
            val stable = current != null && current == previous && photoWindow != null &&
                listOf(current.first, current.second).all { !it.isEmpty && screen.contains(it) && photoWindow.contains(it) } &&
                !Rect.intersects(current.first, current.second)
            previous = current
            stable
        }
        return requireNotNull(previous)
    }

    private fun viewerActionBounds(label: String): Rect? {
        return nodes().asSequence()
            .filter { it.isVisibleToUser && it.contentDescription?.toString() == label }
            .map { generateSequence(it) { node -> node.parent }.toList() }
            .filter { chain -> chain.any { it.contentDescription?.toString()?.startsWith("viewer_overlay:") == true } }
            .mapNotNull { chain ->
                chain.firstOrNull { node ->
                    node.isEnabled && node.isVisibleToUser && node.isClickable &&
                        node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                }
            }
            .map(::bounds)
            .distinct()
            .singleOrNull()
    }

    private fun advance(scenario: ActivityScenario<MainActivity>, labeled: Fixture, direction: Int) {
        val card = requireNotNull(settled(labeled).imageWindow)
        val (x, y) = screenCenter(scenario, card.left + card.width / 2, card.top + card.height / 2)
        val reach = card.width / 4 * direction
        swipe(x - reach, y, x + reach, y)
    }

    private fun screenCenter(scenario: ActivityScenario<MainActivity>, x: Int, y: Int): Pair<Int, Int> {
        val screen = IntArray(2)
        val window = IntArray(2)
        scenario.onActivity {
            it.window.decorView.getLocationOnScreen(screen)
            it.window.decorView.getLocationInWindow(window)
        }
        return (screen[0] - window[0] + x) to (screen[1] - window[1] + y)
    }

    private data class Row(val path: String, val pending: Boolean, val trashed: Boolean)

    private fun mediaRows(): Map<Uri, Row> {
        val media = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val columns = arrayOf(
            MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.IS_PENDING, MediaStore.MediaColumns.IS_TRASHED
        )
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
        }
        return requireNotNull(ctx.contentResolver.query(media, columns, args, null)).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) {
                    val volume = MediaStore.Images.Media.getContentUri(cursor.getString(0))
                    val uri = ContentUris.withAppendedId(volume, cursor.getLong(1))
                    put(uri, Row(cursor.getString(2), cursor.getInt(3) != 0, cursor.getInt(4) != 0))
                }
            }
        }
    }

    private fun seed(folder: String, name: String, valid: Boolean): Fixture {
        val data = if (valid) jpeg() else "Broken local JPEG fixture data".toByteArray()
        val media = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val resolver = ctx.contentResolver
        val uri = requireNotNull(resolver.insert(media, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        try {
            requireNotNull(resolver.openOutputStream(uri)).use { it.write(data) }
            check(resolver.update(uri, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null) == 1)
            val decoded = requireNotNull(resolver.openInputStream(uri)).use { BitmapFactory.decodeStream(it) }
            try {
                check((decoded != null) == valid) { "Unexpected decode result for fixture $uri" }
            } finally {
                decoded?.recycle()
            }
            return Fixture(uri, data, valid)
        } catch (failure: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw failure
        }
    }

    private fun jpeg(): ByteArray {
        val bitmap = Bitmap.createBitmap(192, 256, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(0xff559a70.toInt())
            val output = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
            output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun readBytes(uri: Uri): ByteArray =
        requireNotNull(ctx.contentResolver.openInputStream(uri)).use { it.readBytes() }
}
