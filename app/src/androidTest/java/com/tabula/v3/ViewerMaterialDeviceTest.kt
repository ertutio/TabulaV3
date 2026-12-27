package com.tabula.v3

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@SdkSuppress(minSdkVersion = 35)
class ViewerMaterialDeviceTest : ViewerGlassDeviceFixture() {
    private val run = InstrumentationRegistry.getArguments().getString("materialRun") ?: "manual"
    private val dir by lazy {
        require(run.matches(Regex("[a-zA-Z0-9_-]+")))
        requireNotNull(ctx.getExternalFilesDir("materials-$run"))
    }
    private val readings get() = File(dir, "audit.txt")

    @Test fun bright() = photograph(FixtureTone.BRIGHT)
    @Test fun dark() = photograph(FixtureTone.DARK)
    @Test fun highContrast() = photograph(FixtureTone.HIGH_CONTRAST)
    @Test fun reading() = photograph(FixtureTone.TEXT)
    @Test fun blackBars() = photograph(FixtureTone.WIDE)

    @Test
    fun longPressCancellationAcrossPhotos() {
        startDeck(true, FixtureTone.BRIGHT, FixtureTone.DARK)
        val first = openCard()
        verifyCancellation(first)
        closeViewer()
        val next = otherFixture(first)
        advanceCard(first, next, readings)
        assertEquals(next, openCard())
        verifyCancellation(next)
        zoomIn()
        waitForAudit { it["photo"] == next.identity && it.scale >= 2.9f && it["sampled"] == "false" }
        panPhoto()
        restoreZoom()
        awaitSample(next)
        closeViewer(useAccessibilityAction = true)
    }

    private fun photograph(tone: FixtureTone) {
        startDeck(true, tone)
        val photo = openCard()
        assertEquals(tone, photo.tone)
        val audit = awaitSample(photo)
        assertNull(control("材质 · 基线"))
        val close = controlBounds("关闭")
        val share = controlBounds("分享当前照片")
        assertTrue("Close and share overlap: $close / $share", !Rect.intersects(close, share))
        capture("$tone-Regular", close)
        readings.appendText("$tone close=$close share=$share $audit\n")
        closeViewer(useAccessibilityAction = true)
    }

    private fun verifyCancellation(photo: PhotoFixture) {
        val start = awaitSample(photo)
        val close = controlBounds("关闭")
        val share = controlBounds("分享当前照片")
        val down = SystemClock.uptimeMillis()
        touch(down, MotionEvent.ACTION_DOWN, close.centerX(), close.centerY())
        try {
            for (step in -4..4) {
                SystemClock.sleep(80)
                touch(down, MotionEvent.ACTION_MOVE, close.centerX() + step * close.width() / 14, close.centerY())
            }
            capture("${photo.tone}-held", close)
        } finally {
            touch(down, MotionEvent.ACTION_CANCEL, close.centerX(), close.centerY())
        }
        val end = awaitSample(photo)
        assertEquals(close, controlBounds("关闭"))
        assertEquals(share, controlBounds("分享当前照片"))
        SystemClock.sleep(600)
        capture("${photo.tone}-cancelled", close)
        readings.appendText("${photo.tone} cancelled close=$close share=$share start=$start end=$end\n")
    }

    private fun awaitSample(photo: PhotoFixture): Audit = waitForAudit {
        it["photo"] == photo.identity && it["sampled"] == "true" && it["ready"] == "true" &&
            it["effect"] == "Ok" && it["rev"] == it["drawrev"]
    }

    private fun controlBounds(label: String): Rect = bounds(waitForControlAction(label))

    private fun capture(name: String, close: Rect) {
        val image = requireNotNull(ins.uiAutomation.takeScreenshot())
        try {
            File(dir, "$name.png").outputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            // The outlined close glyph must retain both bright ink and its dark edge.
            val radius = close.width() / 5
            var light = 0
            var dark = 0
            for (y in close.centerY() - radius..close.centerY() + radius) {
                for (x in close.centerX() - radius..close.centerX() + radius) {
                    val pixel = image.getPixel(x, y)
                    if (minOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) >= 220) light++
                    if (maxOf(Color.red(pixel), Color.green(pixel), Color.blue(pixel)) <= 45) dark++
                }
            }
            assertTrue("$name close glyph: light=$light dark=$dark", light > 0 && dark > 0)
        } finally {
            image.recycle()
        }
    }
}
