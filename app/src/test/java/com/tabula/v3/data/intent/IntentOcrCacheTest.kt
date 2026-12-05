package com.tabula.v3.data.intent

import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class IntentOcrCacheTest {
    private val context = RuntimeEnvironment.getApplication()
    private val fileName = "intent-ocr-v1.db"
    private val engine = "local-v1"
    private val result = OcrResult.Success(listOf("第一张截图", "第二行"), 0.875f)

    @Test
    fun reopenRetainsAllRecognitionResultsPastOldCapacity() {
        IntentOcrCache(context).use { store ->
            (1..1201).forEach { index -> store.write(engine, "photo-$index", result) { true } }
        }

        assertTrue(File(context.noBackupFilesDir, fileName).isFile)
        assertFalse(File(context.cacheDir, fileName).exists())
        IntentOcrCache(context).use { store ->
            (1..1201).forEach { index -> assertEquals(result, store.read(engine, "photo-$index")) }
            assertNull(store.read("another-engine", "photo-1"))
        }
    }

    @Test
    fun importsTheLegacyCacheOnceAndClearDoesNotRestoreIt() {
        val legacyFile = File(context.cacheDir, fileName)
        SQLiteDatabase.openOrCreateDatabase(legacyFile, null).use { db ->
            db.execSQL(
                """CREATE TABLE recognition (
                    sequence INTEGER PRIMARY KEY AUTOINCREMENT,
                    fingerprint TEXT NOT NULL UNIQUE, engine TEXT NOT NULL,
                    lines TEXT NOT NULL, confidence REAL NOT NULL
                )"""
            )
            db.execSQL(
                "INSERT INTO recognition (fingerprint, engine, lines, confidence) VALUES (?, ?, ?, ?)",
                arrayOf<Any>("legacy", engine, "[\"第一张截图\",\"第二行\"]", 0.875)
            )
            db.version = 1
        }

        IntentOcrCache(context).use { store ->
            assertEquals(result, store.read(engine, "legacy"))
        }
        assertFalse(legacyFile.exists())
        IntentOcrCache(context).use { store ->
            assertEquals(result, store.read(engine, "legacy"))
            store.clear()
        }
        IntentOcrCache(context).use { store -> assertNull(store.read(engine, "legacy")) }
    }
}
