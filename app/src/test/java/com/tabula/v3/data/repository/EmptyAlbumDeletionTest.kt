package com.tabula.v3.data.repository

import android.os.Environment
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class EmptyAlbumDeletionTest {
    private val manager = SystemAlbumSyncManager.getInstance(RuntimeEnvironment.getApplication())
    private val storage = Environment.getExternalStorageDirectory()
    private val root = File(storage, "Pictures/Tabula").apply { mkdirs() }

    private fun album() = Files.createTempDirectory(root.toPath(), "empty").toFile()
    private fun delete(dir: File) = runBlocking { manager.deleteBucket(dir.relativeTo(storage).path) }

    @Test fun onlyAnExistingEmptyAlbumIsDeleted() {
        val dir = album()
        assertTrue(delete(dir))
        assertFalse(dir.exists())
        assertFalse(delete(dir))
    }

    @Test fun failedRemovalPreservesBothTheUnindexedPhotoAndStoredMetadata() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val dir = album()
        val image = File(dir, ".private.jpg").apply { writeText("untouched") }
        val albums = AlbumManager(app)
        albums.setAlbumExcludedFromRecommend(dir.name, true)
        albums.initialize(preloadedBuckets = emptyList())
        val metadata = File(app.filesDir, "albums_metadata.json")
        val original = metadata.readText()
        assertEquals(0, albums.albums.value.single { it.id == dir.name }.imageCount)

        assertFalse(albums.deleteEmptyAlbum(dir.name))
        assertEquals(original, metadata.readText())
        assertEquals("untouched", image.readText())
        val restarted = AlbumManager(app)
        restarted.initialize(preloadedBuckets = emptyList())
        assertTrue(restarted.isAlbumExcludedFromRecommend(dir.name))
    }

    @Test fun unreadableAlbumListCannotBeTreatedAsAnEmptyMetadataStore() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val dir = album()
        val albums = AlbumManager(app)
        albums.setAlbumExcludedFromRecommend(dir.name, true)
        albums.setAlbumExcludedFromRecommend("sibling", true)
        albums.initialize(preloadedBuckets = emptyList())
        val metadata = File(app.filesDir, "albums_metadata.json")
        val damaged = metadata.readText().dropLast(1)
        metadata.writeText(damaged)

        assertFalse(albums.deleteEmptyAlbum(dir.name))
        assertEquals(damaged, metadata.readText())
        assertTrue(dir.isDirectory)
        assertTrue(albums.isAlbumExcludedFromRecommend("sibling"))
    }

    @Test fun deletingAnEmptyAlbumRemovesOnlyItsSettingsAndKeepsTheSiblingAfterRestart() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val dir = album()
        val albums = AlbumManager(app)
        albums.setAlbumExcludedFromRecommend(dir.name, true)
        albums.setAlbumExcludedFromRecommend("sibling", true)
        albums.initialize(preloadedBuckets = emptyList())
        val metadata = File(app.filesDir, "albums_metadata.json")
        val records = org.json.JSONArray(metadata.readText())
        val sibling = (0 until records.length()).map { records.getJSONObject(it) }
            .single { it.getString("name") == "sibling" }
        sibling.put("futureField", "preserve")
        metadata.writeText(records.toString())

        assertTrue(albums.deleteEmptyAlbum(dir.name))
        assertFalse(dir.exists())
        assertEquals(1, albums.excludedAlbumCount.value)
        assertEquals("preserve", org.json.JSONArray(metadata.readText()).getJSONObject(0).getString("futureField"))
        val restarted = AlbumManager(app)
        restarted.initialize(preloadedBuckets = emptyList())
        assertEquals(setOf("sibling"), restarted.getExcludedAlbumIds())
        assertFalse(restarted.albums.value.any { it.id == dir.name })
    }

    @Test fun obsoleteProjectionCannotResurrectAnAlreadyDeletedEmptyAlbum() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val manager = AlbumManager(app)
        val dir = album()
        manager.setAlbumExcludedFromRecommend(dir.name, true)
        val buckets = emptyList<LocalImageRepository.SystemBucket>()
        manager.publishProjection(manager.prepareProjection(buckets))
        val stale = manager.prepareProjection(buckets)
        assertTrue(manager.albums.value.any { it.name == dir.name })
        assertTrue(manager.deleteEmptyAlbum(dir.name))
        assertFalse(manager.albums.value.any { it.name == dir.name })
        assertFalse(dir.exists())
        manager.publishProjection(stale)
        assertFalse(manager.albums.value.any { it.name == dir.name })
        assertFalse(dir.name in manager.getExcludedAlbumIds())
        val restarted = AlbumManager(app)
        restarted.initialize(buckets)
        assertFalse(restarted.albums.value.any { it.name == dir.name })
    }

    @Test fun conflictingMetadataWriteCannotBeOverwrittenOrReportedAsSuccess() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val file = File(app.filesDir, "albums_metadata.json")
        val albums = AlbumManager(app)
        val dir = album()
        val directory = trackedDirectory(dir)
        val record = """{"name":"${dir.name}","creationId":"first"}"""
        val newer = """[$record,{"name":"added","futureField":"preserve"}]"""
        file.writeText("[$record]")
        assertFalse(albums.removeEmptyAlbumRecord(dir.name, directory) {
            assertTrue(deleteEmptyAlbumDirectory(root, dir))
            file.writeText(newer)
            true
        })
        assertEquals(newer, file.readText())
        assertFalse(dir.exists())
        assertFalse(app.filesDir.listFiles().orEmpty().any { it.name.startsWith("album-removal-") })

        assertFalse(AlbumManager(app).removeEmptyAlbumRecord(dir.name, directory))
        assertEquals(newer, file.readText())
        assertTrue(albums.removeEmptyAlbumRecord(dir.name, directory) {
            error("A verified retry must not delete another directory")
        })
        assertEquals("""[{"name":"added","futureField":"preserve"}]""", file.readText())
    }

    @Test fun retryCannotRemoveARecreatedDirectoryOrDifferentRecord() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val file = File(app.filesDir, "albums_metadata.json")
        val albums = AlbumManager(app)
        val dir = album()
        var mounted = true
        var parentKey = Any()
        val directory = trackedDirectory(dir, fileKey = { parentKey }, mounted = { mounted })
        val original = """[{"name":"${dir.name}","creationId":"first"}]"""
        val afterSiblingChange = original.dropLast(1) + """,{"name":"added"}]"""
        file.writeText(original)
        assertFalse(albums.removeEmptyAlbumRecord(dir.name, directory) {
            assertTrue(deleteEmptyAlbumDirectory(root, dir))
            file.writeText(afterSiblingChange)
            true
        })
        fun unexpectedRemoval(): Boolean = error("A stale retry must not request directory removal")
        mounted = false
        assertFalse(albums.removeEmptyAlbumRecord(dir.name, directory, removeDirectory = ::unexpectedRemoval))
        mounted = true
        assertTrue(dir.mkdir())
        val image = File(dir, "replacement.jpg").apply { writeText("keep") }
        assertFalse(albums.removeEmptyAlbumRecord(dir.name, directory, removeDirectory = ::unexpectedRemoval))
        assertEquals("keep", image.readText())
        assertEquals(afterSiblingChange, file.readText())
        assertTrue(image.delete() && dir.delete())
        val replacement = afterSiblingChange.replace("first", "second")
        file.writeText(replacement)
        assertFalse(albums.removeEmptyAlbumRecord(dir.name, directory, removeDirectory = ::unexpectedRemoval))
        assertEquals(replacement, file.readText())
        file.writeText(afterSiblingChange)
        parentKey = Any()
        assertFalse(albums.removeEmptyAlbumRecord(dir.name, directory, removeDirectory = ::unexpectedRemoval))
        assertEquals(afterSiblingChange, file.readText())
    }

    // Windows JDK's WindowsFileAttributes.fileKey() always returns null. Simulate the
    // identity source only; directory reads, absence checks and removal use real files.
    private fun trackedDirectory(
        dir: File, fileKey: (java.nio.file.Path) -> Any = { "test-root" }, mounted: () -> Boolean = { true }
    ) = EmptyAlbumDirectory(root, dir, fileKey, mounted)

    @Test fun failedDirectoryRemovalOrAmbiguousMetadataNeverPublishesATentativeChange() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val file = File(app.filesDir, "albums_metadata.json")
        val albums = AlbumManager(app)
        val original = """[{"name":"empty"},{"name":"sibling"}]"""
        file.writeText(original)
        val directory = trackedDirectory(File(root, "empty"))
        assertFalse(albums.removeEmptyAlbumRecord("empty", directory) { false })
        assertEquals(original, file.readText())
        for (uncertain in listOf("""[{"name":"empty"},{"name":"empty"}]""", original + "[]")) {
            file.writeText(uncertain)
            assertFalse(albums.removeEmptyAlbumRecord("empty", directory) { error("Must not remove a directory") })
            assertEquals(uncertain, file.readText())
        }
    }

    @Test fun aHiddenPhotoDoesNotMakeAnEmptyAlbum() {
        val dir = album()
        val photo = File(dir, ".私密.jpg").apply { writeText("hidden image") }
        assertFalse(delete(dir))
        assertEquals("hidden image", photo.readText())
    }

    @Test fun neverDeleteMarkersOrSidecarsEvenIfTheyAreEmpty() {
        val dir = album()
        val files = listOf(".nomedia", ".tabula_album", ".photo.xmp").map {
            File(dir, it).apply { createNewFile() }
        }
        assertFalse(delete(dir))
        assertTrue(files.all(File::isFile))
    }

    @Test fun hiddenDirectoryAndOrdinaryMediaAreKept() {
        val dir = album()
        val child = File(dir, ".assets").apply { mkdir() }
        assertFalse(delete(dir))
        assertTrue(child.isDirectory)
        val other = album()
        val image = File(other, "photo.jpg").apply { writeText("ordinary image") }
        assertFalse(delete(other))
        assertEquals("ordinary image", image.readText())
    }

    @Test fun aFileAtTheAlbumPathIsNeverAnEmptyDirectory() {
        val dir = album()
        val file = File(dir.parentFile, dir.name + "-replaced").apply { writeText("replacement") }
        assertFalse(delete(file))
        assertEquals("replacement", file.readText())
    }

    @Test fun listingFailureDoesNotAuthorizeDeletion() {
        val dir = album()
        val inaccessible = object : File(dir.path) {
            override fun listFiles(): Array<File>? = null
        }
        assertFalse(deleteEmptyAlbumDirectory(root, inaccessible))
        assertTrue(dir.isDirectory)
    }

    @Test fun newFileAfterEnumerationStopsDirectoryRemoval() {
        val dir = album()
        val late = File(dir, "late.jpg")
        val raced = object : File(dir.path) {
            override fun listFiles(): Array<File>? = super.listFiles().also { late.writeText("new") }
        }
        assertFalse(deleteEmptyAlbumDirectory(root, raced))
        assertEquals("new", late.readText())
    }

    @Test fun leaveUnrelatedAndLinkedFoldersAlone() {
        val outside = Files.createTempDirectory(storage.toPath(), "other").toFile()
        assertFalse(delete(outside))
        val alias = File(root, "alias")
        Files.createSymbolicLink(alias.toPath(), outside.toPath())
        assertFalse(delete(alias))
        assertTrue(alias.isDirectory)
        assertTrue(outside.isDirectory)
    }
}
