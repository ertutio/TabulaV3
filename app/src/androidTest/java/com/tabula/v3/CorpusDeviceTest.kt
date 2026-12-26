package com.tabula.v3

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns as M
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

private const val WRITER = "com.tabula.v3.glass44.rc2"
private const val READER = "com.tabula.v3.glass45.rc1"
private const val TAG = "TabulaCorpus"
private val tiers = setOf(180, 1200, 5200)

/**
 * Opt in with corpusAllow=emulator-synthetic, corpusPackage, corpusRun and corpusCount.
 * Keep RC2 installed with its data intact across the A/B run. Never clear its private ledger.
 * Run one method per invocation, e.g. CorpusDeviceTest#seed, then #verify, finally #cleanup.
 */
@RunWith(AndroidJUnit4::class)
class CorpusDeviceTest {
    @Test fun seed() = runCorpus { fixture, count ->
        val interrupt = InstrumentationRegistry.getArguments().getString("corpusInterrupt")?.toInt()
        require(interrupt == null || interrupt in 0 until count)
        fixture.seed(count, interrupt)
    }

    @Test fun verify() = runCorpus { fixture, count -> fixture.verify(count) }

    @Test fun cleanup() = runCorpus { fixture, count -> fixture.cleanup(count) }

    private fun runCorpus(action: (CorpusFixture, Int) -> Unit) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit opt-in required", args.containsKey("corpusAllow"))
        val count = requireNotNull(args.getString("corpusCount")).toInt()
        require(count in tiers)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        action(CorpusFixture(context, requireNotNull(args.getString("corpusRun"))), count)
    }
}

internal class CorpusFixture(private val context: Context, private val run: String) {
    private val resolver = context.contentResolver
    private val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    private val root = "Pictures/Tabula-$run/"
    private val prefix = "tbc-$run-"
    private val ledger get() = File(context.noBackupFilesDir, "corpus-$run.db")

    init {
        require(run.matches(Regex("[a-z0-9]{8,32}")))
        check(Build.HARDWARE == "ranchu" || Build.HARDWARE == "goldfish") { "Emulator only" }
        check(context.packageName in setOf(WRITER, READER))
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        check(context.applicationInfo.uid == android.os.Process.myUid())
        check(MediaStore.VOLUME_EXTERNAL_PRIMARY in MediaStore.getExternalVolumeNames(context))
    }

    private fun requireWriter(count: Int) {
        val args = InstrumentationRegistry.getArguments()
        check(context.packageName == WRITER && args.getString("corpusPackage") == WRITER)
        check(InstrumentationRegistry.getInstrumentation().context.packageName == "$WRITER.test")
        check(args.getString("corpusAllow") == "emulator-synthetic")
        check(args.getString("corpusRun") == run && count in tiers && args.getString("corpusCount") == count.toString())
    }

    private fun name(image: CorpusImage) = prefix + image.index.toString().padStart(5, '0') + "." + image.extension
    private fun path(image: CorpusImage) = root + image.album + "/"
    private fun item(id: Long): Uri = ContentUris.withAppendedId(collection, id)

    private data class Row(val id: Long, val pending: Boolean, val size: Long, val generation: Long)
    private data class Entry(val id: Long?, val sha: ByteArray)

    private fun queryArgs() = Bundle().apply {
        putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
        putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
    }

    // Restrict the query to this run. Unknown, renamed, trashed and duplicate files fail closed.
    private fun rows(count: Int): Map<Int, Row> {
        val result = mutableMapOf<Int, Row>()
        val fields = arrayOf(
            M._ID, M.DISPLAY_NAME, M.RELATIVE_PATH, M.MIME_TYPE, M.OWNER_PACKAGE_NAME,
            M.IS_PENDING, M.IS_TRASHED, M.SIZE, M.GENERATION_MODIFIED
        )
        val args = queryArgs().apply {
            putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${M.RELATIVE_PATH} LIKE ?")
            putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("$root%"))
        }
        requireNotNull(resolver.query(collection, fields, args, null)).use { cursor ->
            while (cursor.moveToNext()) {
                val display = cursor.getString(1)
                val index = display.removePrefix(prefix).substringBefore('.').toIntOrNull()
                check(index != null && index in 0 until count) { "Unexpected entry in $run" }
                val image = CorpusImage(index)
                check(display == name(image) && cursor.getString(2) == path(image)) { "Path conflict at $index" }
                check(cursor.getString(3) == image.mime && cursor.getInt(6) == 0) { "Type or trash conflict at $index" }
                // Android can redact the publisher for a different package. RC2 always checks it.
                if (context.packageName == WRITER) check(cursor.getString(4) == WRITER) { "Owner mismatch at $index" }
                val row = Row(cursor.getLong(0), cursor.getInt(5) == 1, cursor.getLong(7), cursor.getLong(8))
                check(result.put(index, row) == null) { "Duplicate slot $index" }
            }
        }
        return result
    }

    /** Read-only, in index order. Use before timing, never on an interactive hot path. */
    fun photos(count: Int): List<Uri> {
        require(count in tiers)
        val current = rows(count)
        check(current.size == count) { "Expected $count images, got ${current.size}" }
        return List(count) { index ->
            val row = current.getValue(index)
            check(!row.pending && row.size > 0) { "Incomplete image $index" }
            item(row.id)
        }
    }

    private fun SQLiteDatabase.entries(count: Int): Map<Int, Entry> {
        val result = mutableMapOf<Int, Entry>()
        rawQuery("SELECT slot, media, sha FROM images", null).use { cursor ->
            while (cursor.moveToNext()) {
                val index = cursor.getInt(0)
                check(index in 0 until count) { "Ledger exceeds requested tier" }
                result[index] = Entry(if (cursor.isNull(1)) null else cursor.getLong(1), cursor.getBlob(2))
            }
        }
        return result
    }

    private fun checkClaim(index: Int, row: Row, entry: Entry?) {
        // A reserved slot may lack an ID only if interrupted immediately after insert.
        check(entry != null && (entry.id == row.id || (entry.id == null && row.pending))) {
            "No matching private record for $index"
        }
    }

    private fun sha(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun checkBytes(index: Int, row: Row, entry: Entry) {
        val digest = MessageDigest.getInstance("SHA-256")
        val size = requireNotNull(resolver.openInputStream(item(row.id))).use { input ->
            val buffer = ByteArray(32 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
                total += n
            }
            total
        }
        check(size == row.size && digest.digest().contentEquals(entry.sha)) { "Changed content at $index" }
    }

    fun seed(count: Int, interrupt: Int?) {
        requireWriter(count)
        val existing = rows(count)
        check(ledger.exists() || existing.isEmpty()) { "Batch exists without a private ledger" }
        SQLiteDatabase.openOrCreateDatabase(ledger, null).use { db ->
            db.execSQL("CREATE TABLE IF NOT EXISTS images(slot INTEGER PRIMARY KEY, media INTEGER UNIQUE, sha BLOB NOT NULL)")
            val entries = db.entries(count)
            existing.forEach { (index, row) -> checkClaim(index, row, entries[index]) }
            entries.forEach { (index, entry) ->
                check(entry.id == null || index in existing) { "Missing or moved image $index" }
            }
            for (index in 0 until count) {
                val row = existing[index]
                val entry = entries[index]
                if (row != null && !row.pending) {
                    checkBytes(index, row, requireNotNull(entry))
                    continue
                }
                if (index % 25 == 0 || index == existing.size) {
                    check(Environment.getExternalStorageDirectory().usableSpace > 768L * 1024 * 1024) {
                        "Stopped before $index to preserve free space"
                    }
                }
                val image = CorpusImage(index)
                val bytes = image.encode()
                val hash = sha(bytes)
                if (entry == null) {
                    db.insertOrThrow("images", null, ContentValues().apply {
                        put("slot", index)
                        put("sha", hash)
                    })
                } else {
                    check(hash.contentEquals(entry.sha)) { "Generator changed at $index" }
                }
                val uri = if (row == null) {
                    requireNotNull(resolver.insert(collection, ContentValues().apply {
                        put(M.DISPLAY_NAME, name(image))
                        put(M.RELATIVE_PATH, path(image))
                        put(M.MIME_TYPE, image.mime)
                        put(M.IS_PENDING, 1)
                    }))
                } else {
                    checkPartial(row, bytes)
                    item(row.id)
                }
                if (entry?.id == null) {
                    db.execSQL("UPDATE images SET media=? WHERE slot=?", arrayOf<Any>(ContentUris.parseId(uri), index))
                }
                requireNotNull(resolver.openOutputStream(uri, "wt")).use { out ->
                    out.write(bytes, 0, if (interrupt == index) bytes.size / 2 else bytes.size)
                }
                check(interrupt != index) { "INJECTED partial write at $index" }
                val publish = ContentValues().apply { put(M.IS_PENDING, 0) }
                check(resolver.update(uri, publish, null, null) == 1) { "Publish failed at $index" }
                if ((index + 1) % 100 == 0) Log.i(TAG, "$run published ${index + 1}/$count")
            }
            val saved = db.entries(count)
            photos(count).forEachIndexed { i, uri -> check(saved.getValue(i).id == ContentUris.parseId(uri)) }
        }
        Log.i(TAG, "$run SEED_OK count=$count")
    }

    private fun checkPartial(row: Row, expected: ByteArray) {
        check(row.pending)
        requireNotNull(resolver.openInputStream(item(row.id))).use { input ->
            var offset = 0
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                check(offset + n <= expected.size && (0 until n).all { buffer[it] == expected[offset + it] }) {
                    "Pending content does not match the synthetic prefix"
                }
                offset += n
            }
        }
    }

    fun verify(count: Int) {
        requireWriter(count)
        val current = rows(count)
        check(ledger.exists() && current.size == count)
        val digest = MessageDigest.getInstance("SHA-256")
        val entries = SQLiteDatabase.openOrCreateDatabase(ledger, null).use { it.entries(count) }
        val images = List(count) { index ->
            val image = CorpusImage(index)
            val row = current.getValue(index)
            val entry = entries.getValue(index)
            check(!row.pending && row.size > 0)
            checkClaim(index, row, entry)
            checkBytes(index, row, entry)
            requireNotNull(resolver.openFileDescriptor(item(row.id), "r")).use { file ->
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFileDescriptor(file.fileDescriptor, null, bounds)
                check(bounds.outWidth == image.width && bounds.outHeight == image.height && bounds.outMimeType == image.mime) {
                    "Wrong image metadata at $index"
                }
                val preview = BitmapFactory.Options().apply { inSampleSize = 8 }
                requireNotNull(BitmapFactory.decodeFileDescriptor(file.fileDescriptor, null, preview)) {
                    "Decode failed at $index"
                }.recycle()
            }
            digest.update(entry.sha)
            image
        }
        val albums = images.map { it.album }.distinct().size
        check(albums == 128)
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        Log.i(TAG, "$run VERIFY_OK count=$count albums=$albums sha256=$hash bytes=${current.values.sumOf { it.size }} " +
            "min=${current.values.minOf { it.size }} max=${current.values.maxOf { it.size }} " +
            "formats=${images.groupingBy { it.extension }.eachCount()}")
    }

    fun cleanup(count: Int) {
        requireWriter(count)
        val current = rows(count)
        check(ledger.exists()) { "No private ledger" }
        val entries = SQLiteDatabase.openOrCreateDatabase(ledger, null).use { it.entries(count) }
        // An interrupted cleanup can leave gaps. Moved rows must never be followed or erased.
        for ((index, entry) in entries) {
            if (entry.id != null && index !in current) {
                requireNotNull(resolver.query(item(entry.id), arrayOf(M._ID), queryArgs(), null)).use {
                    check(!it.moveToFirst()) { "Image moved out of batch at $index" }
                }
            }
        }
        for ((index, row) in current) {
            val entry = entries.getValue(index)
            checkClaim(index, row, entry)
            if (row.pending) {
                val bytes = CorpusImage(index).encode()
                check(sha(bytes).contentEquals(entry.sha))
                checkPartial(row, bytes)
            } else {
                checkBytes(index, row, entry)
            }
        }
        for ((index, row) in current) {
            val image = CorpusImage(index)
            val guard = "${M.RELATIVE_PATH}=? AND ${M.DISPLAY_NAME}=? AND ${M.GENERATION_MODIFIED}=?"
            val values = arrayOf(path(image), name(image), row.generation.toString())
            check(resolver.delete(item(row.id), guard, values) == 1) { "Delete refused at $index" }
        }
        check(rows(count).isEmpty())
        check(SQLiteDatabase.deleteDatabase(ledger))
        Log.i(TAG, "$run CLEANUP_OK removed=${current.size} remaining=0")
    }
}
