package com.tabula.v3

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.mediaIdentityKey
import com.tabula.v3.permission.MediaPermissionPolicy
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.util.zip.ZipFile

/** Publishes synthetic photos and runs the production query without launching an Activity. */
@RunWith(AndroidJUnit4::class)
class GalleryEntryFixturePreflightTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val fixtureName = Regex("tabula-gallery-[0-9]{4}\\.jpg")

    @Test
    fun captureProductionInventory() {
        val context = instrumentation.targetContext
        val level = MediaPermissionPolicy.mediaAccessLevel(Build.VERSION.SDK_INT) { permission ->
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }
        val report = JSONObject()
            .put("package", context.packageName)
            .put("processUid", Process.myUid())
            .put("appUid", context.applicationInfo.uid)
            .put("permission", level.name)
        val target = context.filesDir.resolve("gallery-entry-fixture-preflight.json")
        try {
            check(level == MediaPermissionPolicy.MediaAccessLevel.FULL)
            val repository = LocalImageRepository(context)
            check(runBlocking { repository.loadAllData().allImages.isEmpty() })
            val seeded = JSONArray()
            report.put("seedUris", seeded)
            publishFixtures(context, seeded, report)
            val deadline = SystemClock.elapsedRealtime() + 30_000
            var visible = runBlocking { repository.loadAllData().allImages }
            while (visible.size < seeded.length() && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(250)
                visible = runBlocking { repository.loadAllData().allImages }
            }
            val rows = JSONArray(visible.map { photo ->
                JSONObject().put("name", photo.displayName)
                    .put("identity", photo.mediaIdentityKey())
                    .put("relativePath", photo.relativePath)
                    .put("uri", photo.uri.toString())
            })
            report.put("rows", rows)
        } catch (error: Exception) {
            report.put("queryError", error.toString())
            throw error
        } finally {
            target.writeText(report.toString())
        }
    }

    @Test
    fun cleanPublishedFixtures() {
        val context = instrumentation.targetContext
        val sentinel = requireNotNull(InstrumentationRegistry.getArguments().getString("sentinelName"))
        check(fixtureName.matches(sentinel))
        val permitted = ZipFile(context.filesDir.resolve("gallery-entry-fixtures.zip")).use { archive ->
            archive.entries().asSequence().filterNot { it.isDirectory }.map { entry ->
                "Pictures/" + entry.name
            }.toSet() + "Pictures/TabulaBenchA/$sentinel"
        }
        val rows = runBlocking { LocalImageRepository(context).loadAllData().allImages }
        check(rows.all { it.relativePath + it.displayName in permitted })
        rows.forEach { check(context.contentResolver.delete(it.uri, null, null) == 1) }
    }

    private fun publishFixtures(context: Context, published: JSONArray, report: JSONObject) {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        ZipFile(context.filesDir.resolve("gallery-entry-fixtures.zip")).use { archive ->
            val entries = archive.entries().asSequence().filterNot { it.isDirectory }.toList()
            check(entries.size in setOf(100, 1000))
            for (entry in entries) {
                val (source, name) = entry.name.split("/", limit = 2)
                check(source in setOf("TabulaBenchA", "TabulaBenchB", "TabulaBenchBulk"))
                check(fixtureName.matches(name))
                val item = requireNotNull(resolver.insert(collection, ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/$source/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }))
                val detail = JSONObject().put("uri", item.toString()).put("name", name)
                report.put("currentPublish", detail)
                fun pending(): Int? = resolver.query(item, arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null)?.use {
                    if (it.moveToFirst()) it.getInt(0) else null
                }
                try {
                    detail.put("pendingBefore", pending())
                    detail.put("bytesWritten", 0L)
                    archive.getInputStream(entry).use { file ->
                        requireNotNull(resolver.openOutputStream(item, "w")).use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var bytes = 0L
                            while (true) {
                                val count = file.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                bytes += count
                                detail.put("bytesWritten", bytes)
                            }
                        }
                    }
                    val count = resolver.update(item, ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }, null, null)
                    detail.put("updateCount", count).put("pendingAfter", pending())
                    check(count == 1 && detail.optInt("pendingAfter", -1) == 0)
                } catch (failure: Exception) {
                    runCatching { resolver.delete(item, null, null) }
                    throw failure
                }
                published.put(item.toString())
            }
        }
    }
}
