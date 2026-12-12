package com.tabula.v3.data.duplicate

import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.mediaIdentityKey
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.function.Supplier
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class DuplicateRecheckReadsTest {
    private val resolver = RuntimeEnvironment.getApplication().contentResolver
    private val calculator = ContentDigestCalculator(resolver)
    private val payload = ByteArray(128 * 1024) { (it * 31).toByte() }
    private val opened = mutableListOf<Uri>()
    private var bytesRead = 0L

    private fun photo(id: Long, volume: String = "external_primary"): ImageFile {
        val uri = Uri.parse("content://media/$volume/images/media/$id")
        val row = ImageFile(id, uri, "p$id.jpg", 1L, payload.size.toLong(), 320, 240, "Shots", volumeName = volume)
        wire(row, payload)
        return row
    }

    private fun wire(photo: ImageFile, data: ByteArray?) {
        shadowOf(resolver).registerInputStreamSupplier(photo.uri, Supplier<InputStream?> {
            if (data == null) throw SecurityException("withdrawn")
            opened.add(photo.uri)
            object : ByteArrayInputStream(data) {
                override fun close() { bytesRead += data.size - available() }
            }
        })
    }

    private val batch = (1L..100L).map { photo(it) }
    private val main = batch.first()
    private val copy = photo(main.id, "removable")
    private val mainKey = main.mediaIdentityKey()
    private val evidence = mapOf(mainKey to listOf(copy))
    private val library = setOf(copy.mediaIdentityKey())

    private fun checkReads(
        scenario: String, requested: List<ImageFile>, hints: Map<String, List<ImageFile>>,
        expected: List<ImageFile>, stop: Boolean
    ) = runBlocking {
        val verdict = DuplicateReverify.verifyFresh(requested, hints, library, calculator)
        println("DUP-RECHECK case=$scenario selected=${requested.size} streams=${opened.size} bytes=$bytesRead stop=${verdict.shouldStop}")
        assertEquals(stop, verdict.shouldStop)
        assertEquals(if (stop) setOf(mainKey) else emptySet(), verdict.invalidatedKeys)
        assertEquals(expected.map { it.uri }.toSet(), opened.toSet())
        assertEquals(expected.size, opened.size)
        assertEquals(expected.size * payload.size.toLong(), bytesRead)
    }

    @Test fun noEvidence() = checkReads("none", batch, emptyMap(), emptyList(), false)

    @Test fun onlyOneOfOneHundredHasEvidence() =
        checkReads("mixed", batch, evidence, listOf(main, copy), false)

    @Test fun sameSizeReplacementStillStopsDeletion() {
        wire(copy, payload.clone().apply { this[lastIndex]++ })
        checkReads("changed", batch, evidence, listOf(main, copy), true)
    }

    @Test fun copyWithoutItsOwnHintStillBelongsToTheDeleteSet() =
        checkReads("both", batch + copy, evidence, listOf(main, copy), true)

    @Test fun withdrawnAccessStillStopsDeletion() {
        wire(copy, null)
        checkReads("withdrawn", batch, evidence, listOf(main), true)
    }

    @Test fun twoMainsSharingTheSameCopyOpenItOnlyOnce() = runBlocking {
        val other = batch.last()
        val pair = evidence + (other.mediaIdentityKey() to listOf(copy))
        val verdict = DuplicateReverify.verifyFresh(batch, pair, library, calculator)
        assertFalse(verdict.shouldStop)
        assertEquals(3, opened.size)
        assertEquals(setOf(main.uri, copy.uri, other.uri), opened.toSet())
    }
}
