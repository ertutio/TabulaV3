package com.tabula.v3

import android.accessibilityservice.AccessibilityService
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Local-only; run on a dedicated device with the desired theme already set. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class ViewerGlassReviewDeviceTest : ViewerGlassDeviceFixture() {
    private val theme: String
        get() = (InstrumentationRegistry.getArguments().getString("reviewTheme") ?: "unspecified")
            .also { require(it.matches(Regex("[A-Za-z0-9_-]+"))) }

    @Test
    fun texturedViewerTransformShareAndClose() {
        startDeck(true, FixtureTone.HIGH_CONTRAST)
        val photo = openCard()
        sampled(photo)
        shot("$theme-textured-sampled")
        zoomIn()
        val zoom = waitForAudit { it.scale >= 2.9f && it["reason"] == "VIEWER_TRANSFORMED" }
        assertEquals(photo.identity, zoom["photo"])
        assertEquals("fallback", zoom["path"])
        assertEquals("false", zoom["sampled"])
        assertEquals("false", zoom["ready"])
        shot("$theme-textured-transformed")
        restoreZoom()
        sampled(photo)
        shot("$theme-textured-restored")

        val share = bounds(waitForControlAction("分享当前照片"))
        tap(share.centerX(), share.centerY())
        val deadline = SystemClock.uptimeMillis() + 15000
        var chooser = false
        while (SystemClock.uptimeMillis() < deadline && !chooser) {
            val dump = ParcelFileDescriptor.AutoCloseInputStream(
                ins.uiAutomation.executeShellCommand("dumpsys activity activities")
            ).bufferedReader().use { it.readText() }
            chooser = dump.lineSequence().any {
                (it.contains("mResumedActivity") || it.contains("topResumedActivity")) &&
                    it.contains("ChooserActivity")
            }
            if (!chooser) SystemClock.sleep(200)
        }
        assertTrue("Android chooser did not become the resumed activity", chooser)
        shot("$theme-system-chooser")
        assertTrue(ins.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        sampled(photo)
        shot("$theme-after-chooser")
        closeViewer()
    }

    @Test
    fun darkLetterboxViewer() {
        startDeck(true, FixtureTone.DARK)
        val photo = openCard()
        sampled(photo)
        shot("$theme-dark-letterbox")
        closeViewer()
    }

    private fun sampled(photo: PhotoFixture) {
        val audit = waitForAudit {
            it["photo"] == photo.identity && it["sampled"] == "true" && it["ready"] == "true" &&
                abs(it.scale - 1f) <= 0.01f && abs(it.panX) <= 0.5f && abs(it.panY) <= 0.5f
        }
        assertEquals("glass", audit["path"])
        assertEquals("Ok", audit["effect"])
    }
}
