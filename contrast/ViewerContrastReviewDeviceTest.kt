package com.tabula.v3

import android.accessibilityservice.AccessibilityService
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import java.io.File
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 35)
class ViewerContrastReviewDeviceTest : ViewerGlassDeviceFixture() {
    @Test
    fun brightToDarkWithTransformsShareAndClose() {
        startDeck(true, FixtureTone.BRIGHT, FixtureTone.DARK)
        val dir = requireNotNull(ctx.getExternalFilesDir("viewer-glass-evidence"))
        val auditFile = dir.resolve("contrast-audit.txt")
        auditFile.writeText("")

        val first = openCard()
        val a = if (first.tone == FixtureTone.BRIGHT) {
            first
        } else {
            closeViewer()
            advanceCard(first, otherFixture(first), auditFile)
            openCard()
        }
        assertEquals(FixtureTone.BRIGHT, a.tone)
        recordSample("a-bright", a, dir, auditFile)
        closeViewer()
        advanceCard(a, otherFixture(a), auditFile)

        val b = openCard()
        assertEquals(FixtureTone.DARK, b.tone)
        assertTrue(a.identity != b.identity)
        recordSample("b-dark", b, dir, auditFile)
        zoomIn()
        val zoom = waitForAudit { it.scale >= 2.9f && it["reason"] == "VIEWER_TRANSFORMED" }
        recordFallback("b-zoomed", zoom, b, auditFile)
        panPhoto()
        val pan = waitForAudit { abs(it.panX - zoom.panX) >= 8f || abs(it.panY - zoom.panY) >= 8f }
        recordFallback("b-panned", pan, b, auditFile)
        restoreZoom()
        auditFile.appendText("b-restored ${sampled(b)}\n")
        shot("b-restored")

        val share = bounds(waitForControlAction("分享当前照片"))
        tap(share.centerX(), share.centerY())
        await("system share chooser") {
            ParcelFileDescriptor.AutoCloseInputStream(
                ins.uiAutomation.executeShellCommand("dumpsys activity activities")
            ).bufferedReader().useLines { lines ->
                lines.any { it.contains("ResumedActivity") && it.contains("ChooserActivity") }
            }
        }
        shot("system-chooser")
        auditFile.appendText("share resumed=ChooserActivity\n")
        assertTrue(ins.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
        auditFile.appendText("b-returned ${sampled(b)}\n")
        shot("b-after-chooser")
        closeViewer()
        await("foreground B after real close") { control(b.name) != null }
        auditFile.appendText("close returned to Deck visible=${b.name}\n")
    }

    private fun recordSample(stage: String, photo: PhotoFixture, dir: File, readings: File) {
        val audit = sampled(photo)
        val close = bounds(waitForControlAction("关闭"))
        val share = bounds(waitForControlAction("分享当前照片"))
        assertEquals(108, close.width())
        assertEquals(108, close.height())
        assertEquals(108, share.width())
        assertEquals(108, share.height())
        readings.appendText("$stage visible=${photo.name} close=$close share=$share $audit\n")
        shot(stage)
        requireNotNull(ctx.contentResolver.openInputStream(photo.uri)).use { source ->
            dir.resolve("$stage-fixture.png").outputStream().use { target -> source.copyTo(target) }
        }
    }

    private fun sampled(photo: PhotoFixture): Audit {
        await("visible photo ${photo.name}") { control(photo.name) != null }
        val audit = waitForAudit {
            it["photo"] == photo.identity && it["sampled"] == "true" && it["ready"] == "true" &&
                abs(it.scale - 1f) <= 0.01f && abs(it.panX) <= 0.5f && abs(it.panY) <= 0.5f
        }
        assertEquals("glass", audit["path"])
        assertEquals("Ok", audit["effect"])
        return audit
    }

    private fun recordFallback(stage: String, audit: Audit, photo: PhotoFixture, readings: File) {
        assertEquals(photo.identity, audit["photo"])
        assertEquals("VIEWER_TRANSFORMED", audit["reason"])
        assertEquals("fallback", audit["path"])
        assertEquals("false", audit["sampled"])
        readings.appendText("$stage $audit\n")
        shot(stage)
    }
}
