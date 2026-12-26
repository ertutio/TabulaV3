package com.tabula.v3

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.TagSelectionMode
import com.tabula.v3.data.repository.AlbumManager
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Run seed after the 4.3 overlay seed, then verify after the 4.5 overlay resume. */
@RunWith(AndroidJUnit4::class)
class FreezeDataTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val context = ins.targetContext
    private val gallery = LocalImageRepository(context)
    private val albums = AlbumManager.getInstance(context)
    private val bin = RecycleBinManager.getInstance(context)
    private val preferences = AppPreferences(context)
    private val state = File(context.filesDir, "freeze-data-seed.json")

    @Before
    fun isolatedEmulatorOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("freezeData") == "true")
        check(BuildConfig.DEBUG && context.packageName == "com.tabula.v3.freeze45")
        check(Build.VERSION.SDK_INT == 35 && shell("getprop ro.kernel.qemu").trim() == "1")
        check(context.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED)
    }

    @Test
    fun seed() = runBlocking {
        assertEquals(26, BuildConfig.VERSION_CODE)
        check(!state.exists())
        val originals = gallery.getAllImages()
        check(originals.size == 52 && originals.all { it.relativePath == "DCIM/TabulaOverlay/" })
        val recycled = bin.loadRecycleBin().single()
        check(originals.any { it.uri == recycled.uri } && recycled.deletedAt > 0)
        val originalSnapshot = snapshot(originals)

        val sourceUri = insertSource()
        val source = gallery.getAllImages().single { it.uri == sourceUri }
        val target = albums.createAlbum(DESTINATION, color = TAG_COLOR)
        albums.hideAlbum(SOURCE)
        preferences.tagSelectionMode = TagSelectionMode.FIXED_TAP
        preferences.tagsPerRow = 6
        val pending = albums.queueImageToAlbum(
            source.id, source.uri.toString(), target.id, target.name, copyTarget = target.copyTarget
        )
        val receipt = albums.commitPendingArchiveWithReceipt(pending.id)
        assertEquals(AlbumManager.ArchiveCommitOutcome.COMMITTED, receipt.outcome)
        check(receipt.evidenceRecorded && !receipt.reused)
        val destination = Uri.parse(requireNotNull(receipt.destinationUri))
        val all = gallery.getAllImages()
        val copy = all.single { it.uri == destination }
        assertEquals(54, all.size)
        assertEquals(originalSnapshot, snapshot(all.filter { it.uri != sourceUri && it.uri != destination }))
        check(sourceUri != destination && copy.bucketDisplayName == DESTINATION)
        assertEquals(digest(sourceUri), digest(destination))

        val expected = JSONObject()
            .put("media", snapshot(all))
            .put("source", sourceUri.toString())
            .put("destination", destination.toString())
            .put("recycled", recycled.uri.toString())
            .put("recycledName", recycled.displayName)
            .put("deletedAt", recycled.deletedAt)
            .put("credential", credential(sourceUri))
        verifyAlbumState(expected)
        state.writeText(expected.toString())
        println("freeze-data seed version=26 originals=53 copies=1 records=1")
    }

    @Test
    fun verify() = runBlocking {
        assertEquals(27, BuildConfig.VERSION_CODE)
        val expected = JSONObject(state.readText())
        albums.initialize() // Load the persisted source ledger in this new process, as MainActivity does.
        assertEquals(expected.getString("media"), snapshot(gallery.getAllImages()))
        verifyAlbumState(expected)
        val recycled = bin.loadRecycleBin().single()
        assertEquals(expected.getString("recycled"), recycled.uri.toString())
        assertEquals(expected.getString("recycledName"), recycled.displayName)
        assertEquals(expected.getLong("deletedAt"), recycled.deletedAt)

        val activity = ins.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            tap("回收站")
            tap(recycled.displayName)
            tap("恢复")
            val deadline = SystemClock.uptimeMillis() + 10_000
            while (bin.loadRecycleBin().isNotEmpty() && SystemClock.uptimeMillis() < deadline) {
                SystemClock.sleep(100)
            }
            assertEquals("Restored record still in recycle bin", emptyList<ImageFile>(), bin.loadRecycleBin())
            check(gallery.loadAllData().allImages.any { it.uri == recycled.uri })
            assertEquals(expected.getString("media"), snapshot(gallery.getAllImages()))
            verifyAlbumState(expected)
            println("freeze-data verify version=27 originals=53 copies=1 records=0 restoredViaUi=true")
        } finally {
            ins.runOnMainSync { activity.finish() }
        }
    }

    private suspend fun verifyAlbumState(expected: JSONObject) {
        val source = Uri.parse(expected.getString("source"))
        val destination = Uri.parse(expected.getString("destination"))
        val target = albums.getAllAlbums().single { it.id == DESTINATION }
        assertEquals(DESTINATION, target.name)
        assertEquals(TAG_COLOR, target.color)
        assertEquals(1, target.imageCount)
        check(albums.getHiddenAlbums().single { it.id == SOURCE }.isHidden)
        assertEquals(setOf("TabulaOverlay"), preferences.pinnedAlbumNames)
        assertEquals(TagSelectionMode.FIXED_TAP, preferences.tagSelectionMode)
        assertEquals(6, preferences.tagsPerRow)
        assertEquals(listOf(source), albums.getSourceImagesForAlbum(DESTINATION))
        assertEquals(listOf(source), albums.getAllSourceImages())
        check(albums.getLastPendingArchive() == null)
        val proof = albums.copyEvidenceStore.loadAll().getValue(source.toString())
        assertEquals(destination.toString(), proof.destinationUri)
        assertEquals(DESTINATION, proof.albumId)
        assertEquals(digest(source), proof.sha256Hex)
        assertEquals(expected.getString("credential"), credential(source))
        assertEquals(listOf(source), albums.getCleanableUrisForAlbum(DESTINATION).sourceUris)
    }

    private suspend fun credential(source: Uri): String {
        val ledger = albums.copyEvidenceStore.loadAll()
        val proof = ledger.getValue(source.toString())
        assertEquals(setOf(source.toString()), ledger.keys)
        return JSONArray(listOf(proof.destinationUri, proof.byteCount, proof.sha256Hex,
            proof.albumId, proof.recordedAt)).toString()
    }

    private fun snapshot(rows: List<ImageFile>): String = JSONArray(rows.sortedBy { it.uri.toString() }.map {
        JSONArray(listOf(it.uri.toString(), it.id, it.volumeName, it.relativePath, it.displayName,
            it.size, digest(it.uri)))
    }).toString()

    private fun digest(uri: Uri): String {
        val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun insertSource(): Uri {
        val resolver = context.contentResolver
        val uri = requireNotNull(resolver.insert(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "freeze-data-source.png")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/$SOURCE/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        ))
        val bitmap = Bitmap.createBitmap(160, 240, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xffb18030.toInt())
            requireNotNull(resolver.openOutputStream(uri)).use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
        check(resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null) == 1)
        return uri
    }

    private fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(
        ins.uiAutomation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun find(node: AccessibilityNodeInfo?, label: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isVisibleToUser && (node.text?.toString() == label || node.contentDescription?.toString() == label)) {
            return node
        }
        for (index in 0 until node.childCount) {
            find(node.getChild(index), label)?.let { return it }
        }
        return null
    }

    private fun tap(label: String) {
        val deadline = SystemClock.uptimeMillis() + 15_000
        var stable: Rect? = null
        while (SystemClock.uptimeMillis() < deadline) {
            val node = find(ins.uiAutomation.rootInActiveWindow, label)
            if (node != null) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                if (bounds.isEmpty || bounds != stable) {
                    stable = bounds
                    SystemClock.sleep(350)
                    continue
                }
                shell("input tap ${bounds.centerX()} ${bounds.centerY()}")
                return
            }
            SystemClock.sleep(100)
        }
        error("Missing UI element: $label")
    }

    private companion object {
        const val SOURCE = "TabulaFreezeOriginal"
        const val DESTINATION = "TabulaFreezeArchive"
        const val TAG_COLOR = 0xFF81C784L
    }
}
