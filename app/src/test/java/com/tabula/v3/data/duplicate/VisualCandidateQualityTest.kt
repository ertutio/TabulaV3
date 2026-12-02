package com.tabula.v3.data.duplicate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.PerceptualHash
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VisualCandidateQualityTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    /** Larger synthetic template: a monotonic gradient with an independently changed content cell. */
    private fun image(name: String, changed: Boolean = false, scene: Boolean = false, capture: Boolean = false,
                      format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG): File {
        val bitmap = Bitmap.createBitmap(90, 80, Bitmap.Config.ARGB_8888)
        for (y in 0 until 80) for (x in 0 until 90) {
            val column = x / 10
            val value = if (scene) 200 - column * 20 else 20 + column * 20 +
                if (changed && x in 40..49 && y in 30..39) 10 else if (capture && x in 50..59 && y in 50..59) 8 else 0
            bitmap.setPixel(x, y, Color.rgb(value, value, value))
        }
        return File(context.cacheDir, name).also { file ->
            file.outputStream().use { assertTrue(bitmap.compress(format, 90, it)) }
            bitmap.recycle()
        }
    }

    private fun crop(source: File): File {
        val bitmap = android.graphics.BitmapFactory.decodeFile(source.path)
        val cut = Bitmap.createBitmap(bitmap, 1, 1, bitmap.width - 2, bitmap.height - 2)
        return File(context.cacheDir, "quality-crop.png").also { f ->
            f.outputStream().use { assertTrue(cut.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            cut.recycle(); bitmap.recycle()
        }
    }

    private fun hash(f: File): Long = runBlocking {
        val result = PerceptualHash.computeDHash(context, Uri.fromFile(f))
        assertTrue("hash failed: $result", result is PerceptualHash.HashResult.Success)
        (result as PerceptualHash.HashResult.Success).hash
    }
    private fun photo(id: Long, album: String, date: Long) = ImageFile(
        id = id, uri = Uri.parse("content://media/external_primary/images/media/$id"),
        displayName = "$id.png", dateModified = date, size = 1000L, width = 90, height = 80,
        bucketDisplayName = album, volumeName = "external_primary")
    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes())
        .joinToString("") { "%02x".format(it) }

    @Test fun decodedPairsFlowThroughRankingAndExactEvidence() {
        val base = image("quality-base.png")
        val exact = File(context.cacheDir, "quality-copy.png").also { base.copyTo(it, overwrite = true) }
        val jpeg = image("quality-recompressed.jpg", format = Bitmap.CompressFormat.JPEG)
        val cropped = crop(base)
        val differentContent = image("quality-other-content.png", changed = true)
        val otherCapture = image("quality-other-capture.png", capture = true)
        val differentScene = image("quality-different-scene.png", scene = true)
        val files = listOf(exact, jpeg, cropped, differentContent, otherCapture, differentScene)
        val source = photo(1, "Camera", 100)
        val photos = files.indices.map { photo(it.toLong() + 2, if (it % 2 == 0) "Archive" else "Screenshots", 200L + it * 100) }
        val sourceHash = hash(base)
        val distances = photos.zip(files).associate { (p, f) -> p.id to PerceptualHash.hammingDistance(sourceHash, hash(f)) }
        println("Visual candidate actual distances: $distances")
        assertEquals(0, distances.getValue(2))
        assertEquals(0, distances.getValue(5)) // changed content but same monotonic dHash
        assertNotEquals(sha(base), sha(otherCapture))
        assertNotEquals(sha(base), sha(differentContent))
        assertTrue("different scene should not be candidate: $distances", distances.getValue(7) > 10)
        val candidates = DuplicateRules.visualCandidatesFor(source, photos) { _, other -> distances.getValue(other.id) }
        assertEquals(photos.filter { distances.getValue(it.id) <= 10 }.toSet(), candidates.map { it.other }.toSet())
        assertEquals(distances.getValue(5), candidates.single { it.other.id == 5L }.hammingDistance)
        val ranked = DuplicateRules.rankVisualCandidates(candidates.reversed())
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L), ranked.map { it.other.id })
        assertEquals(listOf(6L, 5L, 4L, 3L, 2L),
            DuplicateRules.visualCandidatesFor(source, photos.reversed()) { _, other -> distances.getValue(other.id) }.map { it.other.id })
        val versions = mapOf(source to DuplicateRules.ContentVersion(sha(base), base.length()),
            photos[0] to DuplicateRules.ContentVersion(sha(exact), exact.length()),
            photos[3] to DuplicateRules.ContentVersion(sha(differentContent), differentContent.length()))
        assertEquals(listOf(2L), DuplicateRules.findExactDuplicates(versions, setOf("external_primary|1"))
            .single().duplicates.map { it.id })
    }

    @Test fun cutoffAcceptsTenRejectsElevenAcrossMetadata() {
        val a=photo(1,"Camera",1); val b=photo(2,"Archive",999999); val c=photo(3,"Other",2)
        val result=DuplicateRules.visualCandidatesFor(a,listOf(c,b)) { _, other -> if (other.id==2L) 10 else 11 }
        assertEquals(listOf(2L), result.map { it.other.id })
        assertEquals(listOf(10),result.map { it.hammingDistance })
    }
}
