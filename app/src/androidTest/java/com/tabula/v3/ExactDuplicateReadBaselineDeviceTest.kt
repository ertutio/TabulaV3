package com.tabula.v3

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.duplicate.DuplicateDigestReadProbe
import com.tabula.v3.data.duplicate.DuplicateDigestReadProbe.Stage
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import com.tabula.v3.data.repository.mediaIdentityKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class ExactDuplicateReadBaselineDeviceTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val ui = PartialSelectionUi
    private val inserted = mutableListOf<Uri>()
    private var recycledFixture: ImageFile? = null

    @Before
    fun setUp() {
        check(Build.HARDWARE in setOf("ranchu", "goldfish"))
        check(InstrumentationRegistry.getArguments().getString("allowSyntheticMediaProbe") == "true")
        AppPreferences(ctx).apply {
            hasCompletedOnboarding = true
            hasAcknowledgedDisclaimer = true
        }
        DuplicateReverifyTestHook.reset()
        DuplicateReverifyTestHook.disarmGate()
    }

    @After
    fun cleanUp(): Unit = runBlocking {
        DuplicateDigestReadProbe.stop()
        DuplicateReverifyTestHook.disarmGate()
        recycledFixture?.let { RecycleBinManager.getInstance(ctx).removeFromRecycleBin(it) }
        inserted.forEach { ctx.contentResolver.delete(it, null, null) }
    }

    @Test
    fun visibleHintAndBeforeDeleteReadOriginalStreams(): Unit = runBlocking {
        val repository = LocalImageRepository(ctx)
        val bin = RecycleBinManager.getInstance(ctx)
        assertTrue("Fresh emulator gallery required", repository.loadAllData().allImages.isEmpty())
        assertTrue("Fresh emulator recycle bin required", bin.loadRecycleBin().isEmpty())

        val originalBytes = jpegOfSize(Color.RED, SHARED_SIZE)
        val changedBytes = jpegOfSize(Color.BLUE, SHARED_SIZE)
        check(!originalBytes.contentEquals(changedBytes))
        val target = insert("exact-baseline-target.jpg", originalBytes)
        val exactCopy = insert("exact-baseline-copy.jpg", originalBytes)
        val sameSize = insert("exact-baseline-same-size.jpg", changedBytes)
        val otherSize = insert("exact-baseline-other-size.jpg", jpegOfSize(Color.GREEN, OTHER_SIZE))
        val rows = awaitRows(repository)
        val targetImage = rows.getValue(target)
        assertEquals(SHARED_SIZE.toLong(), targetImage.size)
        assertEquals(SHARED_SIZE.toLong(), rows.getValue(exactCopy).size)
        assertEquals(SHARED_SIZE.toLong(), rows.getValue(sameSize).size)
        assertEquals(OTHER_SIZE.toLong(), rows.getValue(otherSize).size)
        bin.addAllToRecycleBin(listOf(targetImage))
        recycledFixture = targetImage
        val targetAndCopy = mapOf(targetImage.uri to "target", rows.getValue(exactCopy).uri to "exact-copy")

        DuplicateDigestReadProbe.start()
        ui.launch()
        ui.waitFor("设置")
        ui.tap("回收站")
        ui.waitFor("项待处理")
        val bounds = Rect()
        ui.waitFor(targetImage.displayName).getBoundsInScreen(bounds)
        check(!bounds.isEmpty)
        val center = "${bounds.centerX()} ${bounds.centerY()}"
        ui.shell("input swipe $center $center 1200")
        ui.waitFor("已选 1 项")
        ui.waitFor("其中 1 张还留有字节相同的副本")
        val hintReads = assertReads(Stage.HINT_SCAN, targetAndCopy + (rows.getValue(sameSize).uri to "same-size"))
        assertTrue(DuplicateReverifyTestHook.snapshot().isEmpty())

        // Keep the originally shown evidence, then change only the copy while the real delete
        // callback is paused just before digest I/O. The expected rejection preserves the files.
        DuplicateReverifyTestHook.armGate()
        try {
            ui.tap("删除所选")
            ui.await("delete reached pre-digest gate", { DuplicateReverifyTestHook.hasReachedGate() })
            assertTrue(DuplicateDigestReadProbe.snapshot().none { it.stage == Stage.DELETE_RECHECK })
            write(exactCopy, changedBytes)
            assertTrue(requireNotNull(ctx.contentResolver.openInputStream(exactCopy)).use {
                it.readBytes().contentEquals(changedBytes)
            })
        } finally {
            DuplicateReverifyTestHook.openGate()
        }
        ui.await("actual pre-delete verdict", { DuplicateReverifyTestHook.snapshot().isNotEmpty() })
        val verdict = DuplicateReverifyTestHook.snapshot().single()
        val targetKey = targetImage.mediaIdentityKey()
        assertEquals(setOf(targetKey), verdict.targetKeys)
        assertFalse(verdict.passed)
        assertEquals(setOf(targetKey), verdict.invalidatedKeys)
        assertEquals(0, verdict.remainingHintKeys)
        val recheckReads = assertReads(Stage.DELETE_RECHECK, targetAndCopy)
        DuplicateDigestReadProbe.stop()
        assertEquals(listOf(targetKey), bin.loadRecycleBin().map { it.mediaIdentityKey() })
        assertTrue(requireNotNull(ctx.contentResolver.openInputStream(target)).use {
            it.readBytes().contentEquals(originalBytes)
        })
        val repeated = hintReads.map { it.uri }.toSet().intersect(recheckReads.map { it.uri }.toSet())
        assertEquals(targetAndCopy.keys, repeated)
        Log.i(TAG, "result stage=repeated streams=${repeated.size} bytes=${recheckReads.sumOf { it.bytes }}")
    }

    private fun assertReads(stage: Stage, expected: Map<Uri, String>): List<DuplicateDigestReadProbe.Read> {
        val reads = DuplicateDigestReadProbe.snapshot().filter { it.stage == stage }
        assertEquals("$stage exact stream identities", expected.keys, reads.map { it.uri }.toSet())
        assertEquals("$stage attempts", expected.size, reads.size)
        assertEquals("$stage successful opens", expected.size, reads.count { it.opened })
        assertTrue("$stage read file bytes from the actual stream", reads.all { it.bytes == SHARED_SIZE.toLong() })
        reads.forEach {
            Log.i(TAG, "read stage=$stage role=${expected.getValue(it.uri)} opened=${it.opened} bytes=${it.bytes}")
        }
        Log.i(TAG, "result stage=$stage attempts=${reads.size} streams=${reads.count { it.opened }} " +
            "bytes=${reads.sumOf { it.bytes }}")
        return reads
    }

    private suspend fun awaitRows(repository: LocalImageRepository): Map<Uri, ImageFile> {
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            val images = repository.loadAllData().allImages.associateBy { it.uri }
            if (images.size == inserted.size && inserted.all { it in images }) {
                val resolved = inserted.associateWith { images.getValue(it) }
                if (resolved.values.all { it.size > 0L && it.actualWidth == 64 && it.actualHeight == 64 }) {
                    return resolved
                }
            }
            delay(150)
        }
        error("Four published fixture rows did not become readable through the gallery")
    }

    private fun insert(name: String, bytes: ByteArray): Uri {
        val uri = requireNotNull(ctx.contentResolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/ExactDuplicateReadBaseline/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ))
        inserted += uri
        write(uri, bytes)
        assertEquals(1, ctx.contentResolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null))
        return uri
    }

    private fun write(uri: Uri, bytes: ByteArray) {
        requireNotNull(ctx.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
    }

    /** Put padding inside standard JPEG comment segments so MediaStore sees a valid full file. */
    private fun jpegOfSize(color: Int, size: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val jpeg = try {
            bitmap.eraseColor(color)
            ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
        return ByteArrayOutputStream(size).use { stream ->
            stream.write(jpeg, 0, 2) // SOI
            var padding = size - jpeg.size
            while (padding > 0) {
                val segment = if (padding <= 32_000) padding else minOf(32_000, padding - 4)
                check(segment >= 4)
                val length = segment - 2
                stream.write(0xff)
                stream.write(0xfe)
                stream.write(length shr 8)
                stream.write(length and 0xff)
                stream.write(ByteArray(segment - 4))
                padding -= segment
            }
            stream.write(jpeg, 2, jpeg.size - 2)
            stream.toByteArray().also { check(it.size == size) }
        }
    }

    companion object {
        private const val TAG = "ExactDuplicateRead"
        private const val SHARED_SIZE = 128 * 1024
        private const val OTHER_SIZE = 192 * 1024
    }
}
