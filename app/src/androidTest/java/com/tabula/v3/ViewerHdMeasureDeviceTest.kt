package com.tabula.v3

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class ViewerHdMeasureDeviceTest : ViewerGlassDeviceFixture() {
    @Test
    fun measureViewer() {
        val mode = InstrumentationRegistry.getArguments().getString("viewerMeasure", "pilot")
        require(mode == "pilot" || mode == "full") { "Invalid viewerMeasure: $mode" }
        mark("entry mode=$mode")
        useLargeMeasurementPhotos = true
        val tones = if (mode == "pilot") arrayOf(FixtureTone.BRIGHT)
            else arrayOf(FixtureTone.BRIGHT, FixtureTone.DARK)
        startDeck(glassEnabled = true, *tones)
        val screen = displayBounds()
        mark("begin mode=$mode screen=${screen.width()}x${screen.height()} density=${ctx.resources.displayMetrics.density} landscape=4096x2304 portrait=2304x4096")
        val before = draws().size
        mark("open_start phase=cold")
        val first = openCard()
        awaitDraw(first, before)
        measure(first, "cold")
        closeViewer()
        val beforeReopen = draws().size
        mark("open_start phase=warm photo=${first.identity}")
        val reopened = openCard()
        assertEquals("Reopen must use same photo", first.identity, reopened.identity)
        awaitDraw(reopened, beforeReopen)
        measure(reopened, "warm")
        closeViewer()
        if (mode == "full") {
            val other = otherFixture(first)
            val readings = File(requireNotNull(ctx.getExternalFilesDir("viewer-glass-evidence")), "hd-advance.txt")
            advanceCard(first, other, readings)
            val beforeNext = draws().size
            mark("open_start phase=next photo=${other.identity}")
            val next = openCard()
            assertEquals("Next card must open other photo", other.identity, next.identity)
            awaitDraw(next, beforeNext)
            measure(next, "next")
            closeViewer()
            val beforeNextReopen = draws().size
            mark("open_start phase=next_warm photo=${next.identity}")
            val nextReopened = openCard()
            assertEquals("Next photo reopen must preserve identity", next.identity, nextReopened.identity)
            awaitDraw(nextReopened, beforeNextReopen)
            measure(nextReopened, "next_warm")
            closeViewer()
        }
        mark("complete mode=$mode")
    }

    private fun measure(photo: PhotoFixture, phase: String) {
        val dimensions = if (photo.tone == FixtureTone.BRIGHT) "4096x2304" else "2304x4096"
        mark("stage=open phase=$phase photo=${photo.identity} input=$dimensions")
        restored(photo)
        settle("open", phase, photo)
        val screen = displayBounds()
        mark("gesture=double_tap phase=$phase photo=${photo.identity} x=${screen.centerX()} y=${screen.centerY()}")
        zoomIn()
        val zoom = waitForAudit { it["photo"] == photo.identity && it.scale >= 2.9f && it["reason"] == "VIEWER_TRANSFORMED" }
        transformed(zoom)
        settle("zoom", phase, photo)
        mark("gesture=pan phase=$phase photo=${photo.identity} x=${screen.centerX()} y=${screen.centerY()} dx=${screen.width() / 6}")
        panPhoto()
        val pan = waitForAudit { it["photo"] == photo.identity && it.scale >= 2.9f &&
            (abs(it.panX - zoom.panX) >= 8f || abs(it.panY - zoom.panY) >= 8f) }
        transformed(pan)
        settle("pan", phase, photo)
        mark("gesture=restore phase=$phase photo=${photo.identity}")
        restoreZoom()
        restored(photo)
        settle("restore", phase, photo)
    }

    private fun transformed(audit: Audit) {
        assertEquals("fallback", audit["path"])
        assertEquals("VIEWER_TRANSFORMED", audit["reason"])
        assertEquals("false", audit["sampled"])
    }

    private fun restored(photo: PhotoFixture) {
        val audit = waitForAudit { it["photo"] == photo.identity && it["sampled"] == "true" &&
            it["ready"] == "true" && abs(it.scale - 1f) <= 0.01f &&
            abs(it.panX) <= 0.5f && abs(it.panY) <= 0.5f }
        assertEquals("glass", audit["path"])
        assertEquals(audit["rev"], audit["drawrev"])
    }

    private fun settle(stage: String, phase: String, photo: PhotoFixture) {
        mark("window_start stage=$stage phase=$phase photo=${photo.identity}")
        SystemClock.sleep(1000)
        mark("window_end stage=$stage phase=$phase photo=${photo.identity}")
    }

    private fun draws(): List<String> {
        val fd = ins.uiAutomation.executeShellCommand("logcat -d -s ViewerHdMeasure:I '*:S'")
        return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { reader ->
            reader.readLines().filter { it.contains("draw id=") }
        }
    }

    private fun awaitDraw(photo: PhotoFixture, previousCount: Int) {
        var verified: String? = null
        await("new image draw for ${photo.identity}", 30_000) {
            val lines = draws()
            verified = if (lines.size > previousCount) lines.drop(previousCount).firstOrNull {
                it.contains("photo=${photo.identity} ") && it.contains("bitmap=") && it.contains("fitted=")
            } else null
            verified != null
        }
        mark("first_verified_draw photo=${photo.identity} evidence=${requireNotNull(verified)}")
    }

    private fun mark(value: String) {
        Log.i("ViewerHdMeasure", "test uptime=${SystemClock.uptimeMillis()} $value")
    }
}
