package com.tabula.v3.data.duplicate

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.PerceptualHash
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.security.MessageDigest

/** Synthetic 9x8 screenshots deliberately share a horizontal gradient but have different content. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VisualCandidateQualityTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private fun png(name: String, content: Int): File {
        val b = Bitmap.createBitmap(9, 8, Bitmap.Config.ARGB_8888)
        for (y in 0 until 8) for (x in 0 until 9) {
            // Alter a cell while preserving the horizontal ordering in every row.
            val v = 20 + x * 20 + if (x == 4 && y == 3) content else 0
            b.setPixel(x, y, android.graphics.Color.rgb(v, v, v))
        }
        return File(context.cacheDir, name).also { f -> f.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }; b.recycle() }
    }
    private fun hash(f: File): Long = runBlocking {
        val result = PerceptualHash.computeDHash(context, Uri.fromFile(f))
        assertTrue("hash failed: $result", result is PerceptualHash.HashResult.Success)
        (result as PerceptualHash.HashResult.Success).hash
    }
    private fun photo(id: Long, album: String, date: Long) = ImageFile(
        id=id, uri=Uri.parse("content://media/external_primary/images/media/$id"),
        displayName="$id.png", dateModified=date, size=1000L, width=9, height=8,
        bucketDisplayName=album, volumeName="external_primary")
    private fun sha(f: File) = MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    @Test fun decodedDifferentContentTiesExactCopyButIsNotExactDeleteEvidence() {
        val a=png("quality-a.png", 0); val copy=File(context.cacheDir,"quality-copy.png").also { a.copyTo(it, overwrite=true) }
        val different=png("quality-b.png", 10)
        val ha=hash(a); val hc=hash(copy); val hb=hash(different)
        assertEquals(0, PerceptualHash.hammingDistance(ha, hc))
        assertEquals(0, PerceptualHash.hammingDistance(ha, hb))
        assertNotEquals(sha(a), sha(different))
        val source=photo(1,"Camera",100); val exact=photo(3,"Archive",200); val other=photo(2,"Screenshots",300)
        val pairs=listOf(DuplicateRules.VisualCandidate(source,exact,0), DuplicateRules.VisualCandidate(source,other,0))
        assertEquals(listOf(2L,3L), DuplicateRules.rankVisualCandidates(pairs).map { it.other.id })
        assertEquals(listOf(3L,2L), DuplicateRules.visualCandidatesFor(source,listOf(exact,other)) { _,_ -> 0 }.map { it.other.id })
        val versions=mapOf(source to DuplicateRules.ContentVersion(sha(a),a.length()), exact to DuplicateRules.ContentVersion(sha(copy),copy.length()), other to DuplicateRules.ContentVersion(sha(different),different.length()))
        val findings=DuplicateRules.findExactDuplicates(versions,setOf("external_primary|1"))
        assertEquals(listOf(3L),findings.single().duplicates.map { it.id })
    }

    @Test fun cutoffAcceptsTenRejectsElevenAcrossMetadata() {
        val a=photo(1,"Camera",1); val b=photo(2,"Archive",999999); val c=photo(3,"Other",2)
        val result=DuplicateRules.visualCandidatesFor(a,listOf(c,b)) { _, other -> if (other.id==2L) 10 else 11 }
        assertEquals(listOf(2L), result.map { it.other.id })
        assertEquals(listOf(10),result.map { it.hammingDistance })
    }
}
