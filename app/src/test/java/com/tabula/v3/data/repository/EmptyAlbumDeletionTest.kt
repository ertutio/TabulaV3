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
