package com.tabula.v3.data.intent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.tabula.v3.data.model.ImageFile
import java.io.File
import org.json.JSONArray
import org.json.JSONException

/** Reusable recognition results in persistent device-local, non-backed-up storage. */
class IntentOcrCache internal constructor(
    context: Context,
    private val capacity: Int? = null
) : AutoCloseable {
    private val legacyDatabase = File(context.cacheDir, FILE_NAME)
    private val database = object : SQLiteOpenHelper(
        context, File(context.noBackupFilesDir, FILE_NAME).absolutePath, null, 1
    ) {
        override fun onConfigure(db: SQLiteDatabase) {
            db.rawQuery("PRAGMA secure_delete = ON", null).use { it.moveToFirst() }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """CREATE TABLE recognition (
                    sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                    fingerprint TEXT NOT NULL UNIQUE,
                    engine TEXT NOT NULL,
                    lines TEXT NOT NULL,
                    confidence REAL NOT NULL
                )"""
            )
            migrateLegacy(db)
        }

        override fun onOpen(db: SQLiteDatabase) {
            // SQLiteOpenHelper has committed creation and the legacy copy by this point.
            if (!db.isReadOnly) SQLiteDatabase.deleteDatabase(legacyDatabase)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            error("No OCR cache migration from $oldVersion to $newVersion")
        }
    }

    private fun migrateLegacy(destination: SQLiteDatabase) {
        if (!legacyDatabase.isFile) return
        try {
            SQLiteDatabase.openDatabase(
                legacyDatabase.absolutePath, null, SQLiteDatabase.OPEN_READONLY, {}
            ).use { legacy ->
                legacy.rawQuery("SELECT fingerprint, engine, lines, confidence FROM recognition", null).use { rows ->
                    while (rows.moveToNext()) {
                        destination.insertOrThrow("recognition", null, ContentValues().apply {
                            put("fingerprint", rows.getString(0))
                            put("engine", rows.getString(1))
                            put("lines", rows.getString(2))
                            put("confidence", rows.getDouble(3))
                        })
                    }
                }
            }
        } catch (_: SQLiteDatabaseCorruptException) {
            // Keep any rows already copied from an unreadable legacy cache.
        }
    }

    @Synchronized
    fun read(engine: String, fingerprint: String): OcrResult? = bestEffort {
        database.readableDatabase.rawQuery(
            "SELECT lines, confidence FROM recognition WHERE fingerprint = ? AND engine = ?",
            arrayOf(fingerprint, engine)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val lines = JSONArray(cursor.getString(0))
            if (lines.length() == 0) OcrResult.Empty
            else OcrResult.Success(List(lines.length()) { lines.getString(it) }, cursor.getFloat(1))
        }
    }

    @Synchronized
    fun write(engine: String, fingerprint: String, result: OcrResult, isCurrent: () -> Boolean) {
        val lines = when (result) {
            is OcrResult.Success -> JSONArray(result.lines).toString()
            OcrResult.Empty -> "[]"
            else -> return
        }
        // Skip oversized entries rather than using truncated text to classify a photo.
        if (lines.length > 64 * 1024 || !isCurrent()) return
        bestEffort {
            val db = database.writableDatabase
            db.beginTransaction()
            try {
                db.insertWithOnConflict("recognition", null, ContentValues().apply {
                    put("fingerprint", fingerprint)
                    put("engine", engine)
                    put("lines", lines)
                    put("confidence", (result as? OcrResult.Success)?.meanConfidence ?: 0f)
                }, SQLiteDatabase.CONFLICT_REPLACE)
                if (capacity != null) {
                    db.execSQL(
                        """DELETE FROM recognition WHERE sequence <= (
                            SELECT sequence FROM recognition ORDER BY sequence DESC LIMIT 1 OFFSET ?
                        )""", arrayOf<Any>(capacity)
                    )
                }
                if (isCurrent()) db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    @Synchronized
    fun retainAccessible(images: List<ImageFile>) {
        bestEffort {
            val db = database.writableDatabase
            val cached = db.rawQuery("SELECT fingerprint FROM recognition", null).use { cursor ->
                buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            if (cached.isEmpty()) return@bestEffort
            val accessible = images.mapTo(mutableSetOf(), ::fingerprint)
            discard(cached - accessible)
        }
    }

    // A known replacement must never fall back to an old snippet if re-recognition fails.
    // Propagate storage errors to the caller before it can use a stale cache hit.
    @Synchronized
    internal fun discard(fingerprints: Set<String>) {
        fingerprints.chunked(500).forEach { keys ->
            val placeholders = List(keys.size) { "?" }.joinToString(",")
            database.writableDatabase.delete("recognition", "fingerprint IN ($placeholders)", keys.toTypedArray())
        }
    }

    @Synchronized
    fun clear() {
        // This also works when a failed migration prevents the durable database from opening.
        SQLiteDatabase.deleteDatabase(legacyDatabase)
        bestEffort { database.writableDatabase.delete("recognition", null, null) }
    }

    @Synchronized
    override fun close() = database.close()

    companion object {
        private const val FILE_NAME = "intent-ocr-v1.db"
        @Volatile private var instance: IntentOcrCache? = null

        fun get(context: Context): IntentOcrCache = instance ?: synchronized(this) {
            instance ?: IntentOcrCache(context.applicationContext).also { instance = it }
        }

        internal fun fingerprint(image: ImageFile): String = IntentVerdictCache.mediaFingerprint(
            image.volumeName, image.id, image.size, image.dateModified
        )
    }

    private inline fun <T> bestEffort(block: () -> T): T? = try {
        block()
    } catch (_: SQLiteException) {
        null
    } catch (_: JSONException) {
        null
    }
}
