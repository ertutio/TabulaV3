package com.tabula.v3

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.model.Album
import com.tabula.v3.ui.components.AlbumSelectionSheet
import com.tabula.v3.ui.components.ArchiveDeckPhoto
import com.tabula.v3.ui.components.ArchiveSheetListProbe
import com.tabula.v3.ui.theme.TabulaTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class ArchiveSheetHardwareBitmapDeviceTest {
    @get:Rule val rule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val evidence = File(
        requireNotNull(instrumentation.targetContext.getExternalFilesDir(null)),
        "hardware-bitmap-evidence"
    )

    @Test
    fun hardwareCopiesFollowPhotoAcrossScrollStops() {
        check(evidence.isDirectory || evidence.mkdirs())
        File(evidence, "observations.txt").writeText("sdk=${Build.VERSION.SDK_INT}\n")
        val first = decodeHardwareBitmap(Color.rgb(238, 30, 24))
        val second = decodeHardwareBitmap(Color.rgb(22, 34, 238))
        val showSheet = mutableStateOf(true)
        try {
            check(first !== second && first.config == Bitmap.Config.HARDWARE && second.config == Bitmap.Config.HARDWARE) {
                "Expected two distinct hardware bitmaps, got first=${first.config} second=${second.config}"
            }
            record("inputs first=${first.config} second=${second.config}")
            val screen = requireNotNull(automation.takeScreenshot())
            val bounds = try {
                Rect(0f, 0f, screen.width.toFloat(), screen.height.toFloat())
            } finally {
                screen.recycle()
            }
            val photo = mutableStateOf<ArchiveDeckPhoto?>(ArchiveDeckPhoto(first, bounds))
            val albums = List(42) { index -> Album(id = "hardware-$index", name = "Hardware album $index") }

            instrumentation.runOnMainSync { ArchiveSheetListProbe.enabled = true }
            rule.setContent {
                TabulaTheme(darkTheme = true, liquidGlassEnabled = true) {
                    if (showSheet.value) {
                        AlbumSelectionSheet(
                            albums = albums,
                            allImages = emptyList(),
                            onAlbumSelected = {},
                            onCreateNewAlbum = {},
                            onDismiss = {},
                            deckPhoto = photo.value
                        )
                    }
                }
            }
            rule.waitForIdle()

            val original = awaitRendered("initial", copies = 1, warm = true)
            var previous = original
            val list = rule.onNodeWithTag("archive_album_list")
            repeat(3) { index ->
                list.performTouchInput {
                    swipe(
                        start = Offset(centerX, height * 0.78f),
                        end = Offset(centerX, height * 0.36f),
                        durationMillis = 520L
                    )
                }
                rule.waitForIdle()
                val stop = awaitRendered("scroll-${index + 1}", copies = 1, warm = true, priorStop = previous)
                check(stop.sameModal(original)) { "Archive modal changed while scrolling" }
                previous = stop
            }

            rule.runOnIdle { photo.value = null }
            rule.waitForIdle()
            rule.runOnIdle {
                check(ArchiveSheetListProbe.backdrop?.invoke()?.sampled != true)
                check(ArchiveSheetListProbe.active?.bitmapPreparation()?.ready == false)
                photo.value = ArchiveDeckPhoto(second, bounds)
            }
            rule.waitForIdle()
            val replacement = awaitRendered("replacement", copies = 2, warm = false)
            check(replacement.sameModal(original)) { "Archive modal changed on bitmap replacement" }
            check(replacement.list == previous.list && replacement.backdrop.patch == previous.backdrop.patch) {
                "Bitmap replacement moved the list or sampled patch: before=$previous after=$replacement"
            }
        } finally {
            rule.runOnIdle { showSheet.value = false }
            rule.waitForIdle()
            instrumentation.runOnMainSync { ArchiveSheetListProbe.enabled = false }
            first.recycle()
            second.recycle()
        }
    }

    private data class Render(
        val sheet: ArchiveSheetListProbe.Sheet,
        val list: ArchiveSheetListProbe.Snapshot,
        val preparation: ArchiveSheetListProbe.BitmapPreparation,
        val backdrop: ArchiveSheetListProbe.Backdrop
    ) {
        fun sameModal(other: Render): Boolean = sheet === other.sheet && list.windowToken == other.list.windowToken
    }

    private fun readRender(): Render? {
        var result: Render? = null
        instrumentation.runOnMainSync {
            val sheet = ArchiveSheetListProbe.active ?: return@runOnMainSync
            val list = sheet.snapshot() ?: return@runOnMainSync
            val backdrop = ArchiveSheetListProbe.backdrop?.invoke() ?: return@runOnMainSync
            result = Render(sheet, list, sheet.bitmapPreparation(), backdrop)
        }
        return result
    }

    private fun awaitRendered(label: String, copies: Int, warm: Boolean, priorStop: Render? = null): Render {
        val deadline = SystemClock.uptimeMillis() + 8_000
        var last: Render? = null
        var lastRedMinusBlue: Int? = null
        do {
            rule.waitForIdle()
            val current = readRender()
            last = current
            if (current != null && current.preparation.ready && current.backdrop.sampled) {
                val preparation = current.preparation
                check(preparation.config == Bitmap.Config.HARDWARE &&
                    preparation.attempts == copies && preparation.hardwareCopies == copies) {
                    "$label: expected $copies completed hardware preparations, got $preparation"
                }
                if (priorStop == null || current.list.firstIndex > priorStop.list.firstIndex) {
                    val screenshot = requireNotNull(automation.takeScreenshot())
                    try {
                        val patch = current.backdrop.patch
                        check(patch.left >= 0 && patch.right <= screenshot.width &&
                            patch.top >= 0 && patch.bottom <= screenshot.height && patch.width >= 9 && patch.height > 4) {
                            "$label: sampled patch outside screenshot or too small: $patch"
                        }
                        val x = patch.left + patch.width / 2
                        val y = patch.top + patch.height / 2
                        val pixels = (x - 4..x + 4).map { screenshot.getPixel(it, y) }
                        val red = pixels.map(Color::red).average().toInt()
                        val blue = pixels.map(Color::blue).average().toInt()
                        val delta = red - blue
                        lastRedMinusBlue = delta
                        val expectedColor = if (warm) delta > 30 else delta < -30
                        if (expectedColor && readRender() == current) {
                            File(evidence, "$label.png").outputStream().use {
                                check(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
                            }
                            record("$label $preparation window=${current.list.windowToken} " +
                                "firstIndex=${current.list.firstIndex} firstOffset=${current.list.firstOffset} " +
                                "patch=$patch red=$red blue=$blue")
                            return current
                        }
                    } finally {
                        screenshot.recycle()
                    }
                }
            }
            SystemClock.sleep(80)
        } while (SystemClock.uptimeMillis() < deadline)
        error("$label: rendered sample did not settle, warm=$warm priorIndex=${priorStop?.list?.firstIndex} " +
            "last=$last lastRedMinusBlue=$lastRedMinusBlue")
    }

    private fun decodeHardwareBitmap(color: Int): Bitmap {
        val software = Bitmap.createBitmap(384, 768, Bitmap.Config.ARGB_8888)
        val bytes = try {
            software.eraseColor(color)
            ByteArrayOutputStream().also {
                check(software.compress(Bitmap.CompressFormat.PNG, 100, it))
            }.toByteArray()
        } finally {
            software.recycle()
        }
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_HARDWARE
        }
    }

    private fun record(line: String) {
        Log.i("ArchiveSheetHardware", line)
        File(evidence, "observations.txt").appendText("$line\n")
    }
}
