package com.tabula.v3

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.intent.fast.FastTextScreening
import com.tabula.v3.data.model.ImageFile
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FastTextScreeningDeviceTest {
    @Test
    fun downloadsVerifiedEngineAndRunsRealAndroidInference() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scratch = checkNotNull(File(context.cacheDir, "fast-screening-device-fixtures").apply {
            if (!isDirectory) check(mkdirs())
        })
        val plain = File(scratch, "plain.jpg")
        val letters = File(scratch, "letters.jpg")
        try {
            writeFixture(plain, hasText = false)
            writeFixture(letters, hasText = true)
            assertTrue(FastTextScreening.isSupported())
            assertFalse("Fresh emulator must start without optional downloads", FastTextScreening.isInstalled(context))
            assertFalse("Absent models must keep regular OCR", FastTextScreening.shouldDefer(context, image(plain, 1L)))
            assertTrue("Official runtime and weights must download and verify", FastTextScreening.download(context) {})
            assertTrue(FastTextScreening.isInstalled(context))
            assertTrue("Real native inference must identify the uniform fixture", FastTextScreening.shouldDefer(context, image(plain, 1L)))
            assertFalse("Visible text must continue to OCR", FastTextScreening.shouldDefer(context, image(letters, 2L)))
        } finally {
            plain.delete()
            letters.delete()
            scratch.delete()
        }
        Unit
    }

    private fun writeFixture(destination: File, hasText: Boolean) {
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            if (hasText) {
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 44f
                }
                canvas.drawText("PAID ORDER 123456", 30f, 140f, paint)
                canvas.drawText("TOTAL 248.00", 30f, 220f, paint)
            }
            destination.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun image(file: File, id: Long) = ImageFile(
        id = id,
        uri = Uri.fromFile(file),
        displayName = file.name,
        dateModified = file.lastModified(),
        size = file.length(),
        width = 640,
        height = 480,
        bucketDisplayName = null
    )
}
