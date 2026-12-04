package com.tabula.v3.data.intent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.tabula.v3.data.model.ImageFile
import java.io.File
import org.json.JSONArray
import org.json.JSONException

/** Reusable recognition results in Android's private, non-backed-up cache directory. */
class IntentOcrCache internal constructor(
    context: Context,
    private val capacity: Int = 1200
) : AutoCloseable {
    private val database = object : SQLiteOpenHelper(
        context, File(context.cacheDir, "intent-ocr-v1.db").absolutePath, null, 1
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
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE recognition")
            onCreate(db)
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
                db.execSQL(
                    """DELETE FROM recognition WHERE sequence <= (
                        SELECT sequence FROM recognition ORDER BY sequence DESC LIMIT 1 OFFSET ?
                    )""", arrayOf<Any>(capacity)
                )
                db.setTransactionSuccessful()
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
            val removed = cached - accessible
            removed.chunked(500).forEach { keys ->
                val placeholders = List(keys.size) { "?" }.joinToString(",")
                db.delete("recognition", "fingerprint IN ($placeholders)", keys.toTypedArray())
            }
        }
    }

    @Synchronized
    fun clear() {
        bestEffort { database.writableDatabase.delete("recognition", null, null) }
    }

    @Synchronized
    override fun close() = database.close()

    companion object {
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
