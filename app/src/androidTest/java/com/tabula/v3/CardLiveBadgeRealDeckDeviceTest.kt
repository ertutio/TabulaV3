package com.tabula.v3

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.ui.unit.IntRect
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.DeckCheckpointStore
import com.tabula.v3.data.preferences.CardStyleMode
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.SwipeStyle
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.preferences.ThemeMode
import com.tabula.v3.ui.components.CardLiveBadgeObservation
import com.tabula.v3.ui.components.CardLiveBadgeProbe
import com.tabula.v3.ui.components.liquidglass.BackdropEffectHealth
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class CardLiveBadgeRealDeckDeviceTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val automation = test.uiAutomation
    private val context = test.targetContext
    private val evidence = File(requireNotNull(context.getExternalFilesDir(null)), "card-live-glass")
    private val resolver = context.contentResolver
    private val fixtureCleanup = CloudFixtureCleanup(context, test)

    @Test
    fun shuffleBetweenPhotos() = measureSameBadgeAndSwipeBetweenPhotos(SwipeStyle.SHUFFLE)

    @Test
    fun drawAndRecallPhotos() = measureSameBadgeAndSwipeBetweenPhotos(SwipeStyle.DRAW)

    private fun measureSameBadgeAndSwipeBetweenPhotos(style: SwipeStyle) {
        evidence.mkdirs()
        val prefs = AppPreferences(context)
        val oldSettings = listOf(
            prefs.themeMode, prefs.liquidGlassLabEnabled, prefs.hasCompletedOnboarding,
            prefs.hasAcknowledgedDisclaimer, prefs.recommendMode, prefs.tagSelectionMode,
            prefs.swipeStyle, prefs.cardStyleMode, prefs.showMotionBadges
        )
        val fixtures = mutableListOf<CloudFixtureCleanup.Fixture>()
        var failure: Throwable? = null
        try {
            test.runOnMainSync { CardLiveBadgeProbe.enabled = true }
            prefs.hasCompletedOnboarding = true
            prefs.hasAcknowledgedDisclaimer = true
            prefs.recommendMode = RecommendMode.RANDOM_WALK
            prefs.tagSelectionMode = TagSelectionMode.LIST_POPUP
            prefs.swipeStyle = style
            prefs.cardStyleMode = CardStyleMode.FIXED
            prefs.showMotionBadges = true
            val permission = if (Build.VERSION.SDK_INT >= 33) "android.permission.READ_MEDIA_IMAGES"
                else "android.permission.READ_EXTERNAL_STORAGE"
            shell("pm grant ${context.packageName} $permission")
            requireEmptyPhotoLibrary()
            putPhoto(0, fixtures)
            putPhoto(1, fixtures)
            val photos = fixtures.map { it.uri }
            for (theme in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) {
                prefs.themeMode = theme
                val off = measure(style, theme, false, prefs, photos)
                val on = measure(style, theme, true, prefs, photos)
                for (photo in photos) {
                    val a = off.getValue(photo.toString())
                    val b = on.getValue(photo.toString())
                    check(a.bounds == b.bounds) { "$theme badge moved for $photo: ${a.bounds} / ${b.bounds}" }
                    val changed = changedPixels(a.pixels, b.pixels)
                    val photoChanged = changedPixels(a.adjacentPhoto, b.adjacentPhoto)
                    val textChanged = a.pixels.zip(b.pixels).count { (p, q) ->
                        (colorDistance(p, android.graphics.Color.WHITE) < 30) !=
                            (colorDistance(q, android.graphics.Color.WHITE) < 30)
                    }
                    val interiorChanged = a.pixels.zip(b.pixels).withIndex().count { (index, pair) ->
                        val x = index % a.bounds.width
                        val y = index / a.bounds.width
                        minOf(x, y, a.bounds.width - 1 - x, a.bounds.height - 1 - y) <= 5 &&
                            colorDistance(pair.first, pair.second) > 6
                    }
                    val expected = Build.VERSION.SDK_INT >= 35
                    // Across Activity launches the unmodified image can be rasterized slightly differently.
                    // Compare against the same-sized photo region immediately beside the badge.
                    check(if (expected) {
                        changed > 10 && interiorChanged > 2 && changed > photoChanged
                    } else {
                        changed <= photoChanged && textChanged == 0
                    }) {
                        "$theme unexpected sample pixels for $photo: badge=$changed, edge=$interiorChanged, " +
                            "plainPhoto=$photoChanged, text=$textChanged"
                    }
                    record("$theme photo=$photo badge=${a.bounds} area=${a.pixels.size} " +
                        "changed=$changed edgeChanged=$interiorChanged plainPhotoChanged=$photoChanged textChanged=$textChanged")
                }
                val a = on.getValue(photos[0].toString()).pixels
                val b = on.getValue(photos[1].toString()).pixels
                check(a.zip(b).count { (p, q) -> colorDistance(p, q) > 20 } > a.size / 6) {
                    "$theme badge did not visibly follow the newly displayed photo"
                }
            }
        } catch (error: Throwable) {
            failure = error
            runCatching {
                automation.takeScreenshot()?.let { save(it, "${style.name.lowercase()}-failure") }
            }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        } finally {
            test.runOnMainSync {
                CardLiveBadgeProbe.enabled = false
                CardLiveBadgeProbe.active = null
            }
            prefs.themeMode = oldSettings[0] as ThemeMode
            prefs.liquidGlassLabEnabled = oldSettings[1] as Boolean
            prefs.hasCompletedOnboarding = oldSettings[2] as Boolean
            prefs.hasAcknowledgedDisclaimer = oldSettings[3] as Boolean
            prefs.recommendMode = oldSettings[4] as RecommendMode
            prefs.tagSelectionMode = oldSettings[5] as TagSelectionMode
            prefs.swipeStyle = oldSettings[6] as SwipeStyle
            prefs.cardStyleMode = oldSettings[7] as CardStyleMode
            prefs.showMotionBadges = oldSettings[8] as Boolean
            var cleanupFailure: Throwable? = null
            for (fixture in fixtures) {
                runCatching { fixtureCleanup.removeFixture(fixture) }.exceptionOrNull()?.let { error ->
                    record("fixture cleanup failed for ${fixture.volume}|${fixture.id}: $error")
                    val prior = failure ?: cleanupFailure
                    if (prior == null) cleanupFailure = error else prior.addSuppressed(error)
                }
            }
            cleanupFailure?.let { throw it }
        }
    }

    private fun measure(
        style: SwipeStyle,
        theme: ThemeMode,
        enabled: Boolean,
        prefs: AppPreferences,
        photos: List<Uri>
    ): Map<String, Capture> {
        prefs.liquidGlassLabEnabled = enabled
        val label = "${style.name.lowercase()}-${theme.name.lowercase()}-${if (enabled) "on" else "off"}"
        val expected = enabled && Build.VERSION.SDK_INT >= 35
        // Each comparison needs both fixtures, not the previous run's remaining card.
        DeckCheckpointStore.get(context).save(prefs.recommendMode, emptyList())
        return ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val screenOffset = IntArray(2)
            scenario.onActivity { activity ->
                val window = IntArray(2)
                activity.window.decorView.getLocationOnScreen(screenOffset)
                activity.window.decorView.getLocationInWindow(window)
                screenOffset[0] -= window[0]
                screenOffset[1] -= window[1]
            }
            var current = waitForCard("$label initial", expected)
            check(photos.any { it.toString() == current.photoUri })
            val labeledPhotos = photos.map(Uri::toString)
            val captures = linkedMapOf(current.photoUri to capture(label, current, screenOffset, photos))
            var direction = if (style == SwipeStyle.DRAW) 1 else -1
            val initial = current.photoUri
            swipe(label, current, screenOffset, direction, captureHeld = true)
            current = waitForCard("$label initial swipe release", expected)
            if (style == SwipeStyle.SHUFFLE && current.photoUri == initial) {
                direction = 1
                swipe(label, current, screenOffset, direction, captureHeld = true)
                current = waitForCard("$label reverse probe release", expected)
            }
            check(current.photoUri != initial && current.photoUri in labeledPhotos) {
                "$label never switched to the other fixture photo"
            }
            captures[current.photoUri] = capture(label, current, screenOffset, photos)
            direction = -direction
            if (current.photoUri != labeledPhotos.first()) {
                swipe(label, current, screenOffset, direction)
                current = waitForCard("$label reset position", expected)
                direction = -direction
            }
            check(current.photoUri == labeledPhotos.first())
            shell("dumpsys gfxinfo ${context.packageName} reset")
            val start = System.nanoTime()
            for (round in 0 until 4) {
                val before = current.photoUri
                swipe(label, current, screenOffset, direction)
                current = waitForCard("$label recovered after switch ${round + 1}", expected)
                check(current.photoUri == labeledPhotos[(round + 1) % 2])
                record("$label release current=$before next=${current.photoUri} settled=${current.settled}")
                direction = -direction
            }
            val end = System.nanoTime()
            val raw = shell("dumpsys gfxinfo ${context.packageName} framestats")
            File(evidence, "$label-framestats.txt").writeText(raw)
            val rows = countFrameRows(raw, start, end)
            record("$label sdk=${Build.VERSION.SDK_INT} requested=$enabled sampled=$expected " +
                "monotonicNs=[$start,$end] scoping=package-wide flags0 rows=$rows gestures=4")
            check(captures.keys == photos.map(Uri::toString).toSet()) { "$label never switched to both fixture photos" }
            check(rows > 0) { "$label no valid frame rows in recorded gesture window" }
            captures
        }
    }

    private fun waitForCard(stage: String, sampled: Boolean): CardLiveBadgeObservation =
        await(stage) { observation ->
            observation.settled && observation.photoDecoded &&
                observation.imageWindow != null && observation.badgeWindow != null &&
                if (sampled) observation.backdrop?.let {
                    it.lastPlan.useSampledBackdrop && it.primaryEffectHealth == BackdropEffectHealth.Ok &&
                        it.primaryHasDrawnCurrentPlan
                } == true else !observation.eligibleSource
        }

    private fun await(
        stage: String,
        timeoutMs: Long = 25_000,
        accepts: (CardLiveBadgeObservation) -> Boolean
    ): CardLiveBadgeObservation {
        val limit = SystemClock.uptimeMillis() + timeoutMs
        var current: CardLiveBadgeObservation? = null
        do {
            test.runOnMainSync { current = CardLiveBadgeProbe.active?.invoke() }
            current?.takeIf(accepts)?.let { return it }
            SystemClock.sleep(42)
        } while (SystemClock.uptimeMillis() < limit)
        val last = current
        record("$stage failed observation=$last plan=${last?.backdrop?.lastPlan} " +
            "effect=${last?.backdrop?.primaryEffectHealth} error=${last?.backdrop?.effectError}")
        error("$stage: missing expected active card observation")
    }

    private fun swipe(
        label: String,
        current: CardLiveBadgeObservation,
        offset: IntArray,
        direction: Int,
        captureHeld: Boolean = false
    ) {
        val image = requireNotNull(current.imageWindow)
        val x = (image.left + image.right) / 2f + offset[0]
        val y = (image.top + image.bottom) / 2f + offset[1]
        val travel = image.width * 0.47f * direction
        val downTime = SystemClock.uptimeMillis()
        try {
            inject(downTime, MotionEvent.ACTION_DOWN, x, y)
            for (step in 1..12) {
                inject(downTime, MotionEvent.ACTION_MOVE, x + travel * step / 12f, y)
                SystemClock.sleep(22)
            }
            val moving = await("$label held swipe", 2_000) { !it.settled }
            check(moving.photoUri == current.photoUri && !moving.eligibleSource && moving.backdrop == null)
            record("$label held direction=$direction photo=${moving.photoUri} settled=false sampled=false")
            if (captureHeld) {
                val held = requireNotNull(automation.takeScreenshot()) { "$label held capture unavailable" }
                val side = if (direction > 0) "right" else "left"
                save(held, "$label-${moving.photoUri.substringAfterLast('/')}-held-$side")
            }
        } finally {
            inject(downTime, MotionEvent.ACTION_UP, x + travel, y)
        }
    }

    private fun inject(downTime: Long, action: Int, x: Float, y: Float) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            check(automation.injectInputEvent(event, true)) { "Deck rejected touch action=$action x=$x y=$y" }
        } finally {
            event.recycle()
        }
    }

    private data class Capture(
        val bounds: IntRect,
        val pixels: IntArray,
        val adjacentPhoto: IntArray
    )

    private fun capture(
        label: String,
        observation: CardLiveBadgeObservation,
        offset: IntArray,
        fixtureUris: List<Uri>
    ): Capture {
        val bounds = requireNotNull(observation.badgeWindow)
        val source = requireNotNull(observation.imageWindow)
        check(source.left < bounds.left && source.top < bounds.top &&
            source.right > bounds.right && source.bottom > bounds.bottom)
        test.runOnMainSync {
            observation.backdrop?.let { backdrop ->
                val plan = backdrop.lastPlan
                check(backdrop.lastGlassWindow == bounds && backdrop.boundsOrNull() == source)
                check(plan.layerWidthPx == bounds.width + 2 * plan.paddingPx)
                check(plan.layerHeightPx == bounds.height + 2 * plan.paddingPx)
                check(plan.layerWidthPx < source.width && plan.layerHeightPx < source.height)
                check(plan.glassOriginInSource.x == bounds.left - source.left &&
                    plan.glassOriginInSource.y == bounds.top - source.top)
                record("$label ${observation.photoUri} source=$source glass=$bounds plan=$plan")
            }
        }
        val rect = Rect(bounds.left + offset[0], bounds.top + offset[1], bounds.right + offset[0], bounds.bottom + offset[1])
        val controlLeft = rect.right + rect.height() / 3
        check(controlLeft + rect.width() <= source.right + offset[0])
        val photoId = observation.photoUri.substringAfterLast('/')
        val name = "$label-$photoId"
        val coolPhoto = photoId == fixtureUris[1].lastPathSegment
        val limit = SystemClock.uptimeMillis() + 3_000L
        var previous: IntArray? = null
        while (true) {
            val rawScreenshot = requireNotNull(automation.takeScreenshot())
            val screenshot = if (rawScreenshot.config == Bitmap.Config.HARDWARE) {
                requireNotNull(rawScreenshot.copy(Bitmap.Config.ARGB_8888, false)).also { rawScreenshot.recycle() }
            } else rawScreenshot
            val pixels = IntArray(rect.width() * rect.height())
            screenshot.getPixels(pixels, 0, rect.width(), rect.left, rect.top, rect.width(), rect.height())
            val readable = pixels.count { colorDistance(it, android.graphics.Color.WHITE) < 30 } > 8
            val expectedPhoto = pixels.count { pixel ->
                val red = (pixel shr 16) and 255
                val blue = pixel and 255
                if (coolPhoto) blue > red + 16 else red > blue + 16
            } > pixels.size / 8
            val visuallySettled = readable && expectedPhoto && previous?.contentEquals(pixels) == true
            if (visuallySettled || SystemClock.uptimeMillis() >= limit) {
                val adjacent = IntArray(pixels.size)
                screenshot.getPixels(adjacent, 0, rect.width(), controlLeft, rect.top, rect.width(), rect.height())
                save(Bitmap.createBitmap(screenshot, rect.left, rect.top, rect.width(), rect.height()), "$name-badge")
                save(screenshot, name)
                record("$name screenshot card=$source badge=$rect readable=$readable " +
                    "sameFixture=$expectedPhoto visuallySettled=$visuallySettled")
                check(visuallySettled) { "$name never displayed two matching badge frames on its fixture photo" }
                return Capture(bounds, pixels, adjacent)
            }
            previous = pixels
            screenshot.recycle()
            SystemClock.sleep(75)
        }
    }

    private fun changedPixels(a: IntArray, b: IntArray): Int =
        a.indices.count { colorDistance(a[it], b[it]) > 6 }

    private fun colorDistance(a: Int, b: Int): Int = maxOf(
        abs(((a shr 16) and 255) - ((b shr 16) and 255)),
        abs(((a shr 8) and 255) - ((b shr 8) and 255)),
        abs((a and 255) - (b and 255))
    )

    private fun countFrameRows(raw: String, start: Long, end: Long): Int {
        var flags = -1
        var intended = -1
        var completed = -1
        return raw.lineSequence().count { line ->
            val cells = line.split(',')
            if (cells.firstOrNull() == "Flags") {
                flags = cells.indexOf("Flags")
                intended = cells.indexOf("IntendedVsync")
                completed = cells.indexOf("FrameCompleted")
                false
            } else if (flags >= 0 && intended >= 0 && completed >= 0) {
                val vsync = cells.getOrNull(intended)?.toLongOrNull() ?: 0
                val finish = cells.getOrNull(completed)?.toLongOrNull() ?: 0
                cells.getOrNull(flags) == "0" && vsync in start..end && finish > vsync && finish < Long.MAX_VALUE
            } else false
        }
    }

    private fun requireEmptyPhotoLibrary() {
        val columns = arrayOf(MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns._ID)
        val images = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val existing = requireNotNull(resolver.query(images, columns, null, null, null)).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add("${cursor.getString(0)}|${cursor.getLong(1)}")
            }
        }
        check(existing.isEmpty()) { "Card test requires an empty emulator photo library. Existing rows: $existing" }
    }

    private fun putPhoto(index: Int, fixtures: MutableList<CloudFixtureCleanup.Fixture>) {
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "card-live-badge-$index.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/CardLiveBadge/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }))
        fixtures += fixtureCleanup.fixture(uri)
        val palette = if (index == 0) intArrayOf(0xffffdf17.toInt(), 0xff1b0b03.toInt())
            else intArrayOf(0xff132ade.toInt(), 0xff28fce2.toInt())
        val pixels = IntArray(480 * 640) { position ->
            val x = position % 480
            val y = position / 480
            palette[if (index == 0) (x / 11 + y / 11) % 2 else (x / 23 + y / 5) % 2]
        }
        val photo = Bitmap.createBitmap(pixels, 480, 640, Bitmap.Config.ARGB_8888)
        val jpeg = ByteArrayOutputStream()
        try { check(photo.compress(Bitmap.CompressFormat.JPEG, 96, jpeg)) }
        finally { photo.recycle() }
        // The real media-feature detector reads the embedded-motion container marker.
        // This fixture exercises the badge, so the trailing payload needs no playable track.
        val trailer = ByteArray(2048)
        byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112, 105, 115, 111, 109).copyInto(trailer)
        requireNotNull(resolver.openOutputStream(uri)).use {
            jpeg.writeTo(it)
            it.write(trailer)
        }
        check(resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1)
    }

    private fun save(bitmap: Bitmap, label: String) {
        try { File(evidence, "$label.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }

    private fun shell(command: String): String = automation.executeShellCommand(command).use { result ->
        FileInputStream(result.fileDescriptor).use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun record(line: String) = File(evidence, "diagnostics.txt").appendText("$line\n")
}
