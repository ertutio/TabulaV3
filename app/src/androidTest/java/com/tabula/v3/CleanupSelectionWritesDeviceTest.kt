package com.tabula.v3

import android.content.ContentValues
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.os.SystemClock
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.intent.ExpiryState
import com.tabula.v3.data.intent.IntentCandidate
import com.tabula.v3.data.intent.IntentCategory
import com.tabula.v3.data.intent.IntentRecommendation
import com.tabula.v3.data.intent.IntentReviewSessionStore
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.IntentVerdict
import com.tabula.v3.data.intent.OcrResult
import com.tabula.v3.data.intent.TextRecognizer
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.repository.LocalImageRepository
import com.tabula.v3.data.repository.RecycleBinManager
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Real screen, fixed checked rows, no recognition or network. Disposable test package only. */
@RunWith(AndroidJUnit4::class)
class CleanupSelectionWritesDeviceTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val ui = PartialSelectionUi
    private val dbPath = File(ctx.noBackupFilesDir, "intent-review-session.db")
    private val evidence = File(ctx.filesDir, "selection-writes")
    private val side = InstrumentationRegistry.getArguments().getString("selectionSide")
    private val directory = "DCIM/CheckedSamples/"
    private val source = setOf("external_primary|dcim/checkedsamples")
    private val engine = "fixed-checked-1000"
    private val expected = File(ctx.filesDir, "selection-expected")
    private val time = { SystemClock.elapsedRealtime() }

    @Before
    fun isolatedEmulatorOnly() {
        assumeTrue(side == "old" || side == "new")
        check(BuildConfig.DEBUG && ctx.packageName == "com.tabula.v3.recyclebin.test")
        check(ui.shell("getprop ro.kernel.qemu").trim() == "1")
    }

    private suspend fun photos() = LocalImageRepository(ctx).getAllImages()
        .filter { it.relativePath.equals(directory, ignoreCase = true) }
        .sortedWith(compareByDescending<com.tabula.v3.data.model.ImageFile> { it.dateAdded }.thenByDescending { it.id })

    @Test
    fun createFixtures() = runBlocking {
        check(photos().isEmpty())
        val sample = Bitmap.createBitmap(100, 160, Bitmap.Config.ARGB_8888)
        sample.eraseColor(0xffe1e9f3.toInt())
        val bytes = ByteArrayOutputStream().use {
            check(sample.compress(Bitmap.CompressFormat.PNG, 100, it))
            it.toByteArray()
        }
        sample.recycle()
        val resolver = ctx.contentResolver
        repeat(1000) { index ->
            val uri = checkNotNull(resolver.insert(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "checked-$index.png")
                    put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, directory)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
            ))
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(bytes) }
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                null, null) == 1)
        }
        assertEquals(1000, photos().size)
    }

    private fun SQLiteDatabase.beginAudit() {
        execSQL("CREATE TABLE IF NOT EXISTS probe_write(kind TEXT)")
        execSQL("DELETE FROM probe_write")
        listOf("INSERT", "DELETE", "UPDATE").forEach { event ->
            execSQL("CREATE TRIGGER IF NOT EXISTS probe_$event AFTER $event ON local_check " +
                "BEGIN INSERT INTO probe_write VALUES ('$event'); END")
        }
        execSQL("CREATE TRIGGER IF NOT EXISTS probe_cursor AFTER UPDATE ON session " +
            "BEGIN INSERT INTO probe_write VALUES ('session'); END")
    }

    private fun SQLiteDatabase.count(event: String): Int =
        rawQuery("SELECT count(*) FROM probe_write WHERE kind = ?", arrayOf(event)).use {
            check(it.moveToFirst())
            it.getInt(0)
        }

    private fun SQLiteDatabase.picks(): Set<String> = buildSet {
        rawQuery("SELECT identity FROM local_check WHERE selected=1", null).use { rows ->
            while (rows.moveToNext()) add(rows.getString(0))
        }
    }

    private fun SQLiteDatabase.cursor() = rawQuery("SELECT cursor_key FROM session", null).use {
        check(it.moveToFirst())
        it.getString(0)
    }

    // API 36 may keep the old button text in the accessibility cache after a successful
    // deselection. Refresh the tree on both sides, without tapping a row a second time.
    private fun awaitCount(label: String) {
        ui.await(label, {
            if (android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
            ui.find(ins.uiAutomation.rootInActiveWindow, label) != null
        })
    }

    private fun current() = ui.waitFor("当前候选 checked-")
    private fun name() = current().contentDescription.toString().substringAfter("当前候选 ")

    // Compose exposes the checkbox as a sibling of the filename, not a named parent.
    private fun firstSelectedRow(allowed: Set<String>): Pair<AccessibilityNodeInfo, String>? {
        fun walk(node: AccessibilityNodeInfo?): Pair<AccessibilityNodeInfo, String>? {
            if (node == null || !node.isVisibleToUser) return null
            if (node.isClickable) {
                val labels = (0 until node.childCount).mapNotNull {
                    node.getChild(it)?.contentDescription?.toString()
                }
                val file = labels.firstOrNull { it in allowed }
                if (file != null && "已选中" in labels) return node to file
            }
            for (i in 0 until node.childCount) walk(node.getChild(i))?.let { return it }
            return null
        }
        return walk(ins.uiAutomation.rootInActiveWindow)
    }

    @Test
    fun measureTwelveSelections() = runBlocking {
        val images = photos()
        assertEquals(1000, images.size)
        val identity = images.associate { it.displayName to cleanupIdentityKey(it) }
        val prefs = AppPreferences(ctx)
        prefs.hasCompletedOnboarding = true
        prefs.hasAcknowledgedDisclaimer = true
        prefs.hasStagedCleanupSourceChoice = true
        prefs.stagedCleanupSourceKeys = source
        val verdict = IntentVerdict(IntentCategory.EXPIRED_COUPON, IntentRecommendation.RECOMMEND,
            ExpiryState.EXPIRED, "优惠已过截止时间", deadlineMillis = 1)
        val store = IntentReviewSessionStore(ctx)
        check(store.activate(source))
        store.save(source, images.map { IntentCandidate(it, verdict, it.dateAdded) }, emptyMap(), null, engine)
        store.close()
        IntentTesseractFactory.override(object : TextRecognizer {
            override val isAvailable = true
            override val engineId = engine
            override suspend fun recognize(bitmap: Bitmap): OcrResult = error("All local checks were saved")
            override fun close() = Unit
        })
        evidence.writeText("side=$side\n")
        try {
            ins.startActivitySync(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ui.waitFor("回收站", timeoutMs = 60000)
            ui.tap("设置")
            ui.tap("暂存清理")
            ui.waitFor("换来源")
            ui.tap(if (side == "old") "按整理目的凑一批" else "按内容")
            ui.waitFor("本地检查完成", timeoutMs = 60000)
            val picked = linkedSetOf<String>()
            val uiTimes = mutableListOf<Long>()
            val persistedTimes = mutableListOf<Long>()
            SQLiteDatabase.openDatabase(dbPath.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                val initialKey = identity.getValue(name())
                ui.await("initial cursor", { db.cursor() == initialKey })
                assertTrue(db.picks().isEmpty())
                db.beginAudit()
                repeat(10) {
                    val card = current()
                    val file = card.contentDescription.toString().substringAfter("当前候选 ")
                    check(picked.add(identity.getValue(file)))
                    val action = card.actionList.single { it.label?.toString() == "加入待清" }
                    val started = time()
                    check(card.performAction(action.id))
                    awaitCount("待清单 · ${picked.size} 张")
                    ui.await("next card", { name() != file })
                    uiTimes += time() - started
                    val cursor = identity.getValue(name())
                    ui.await("selection + cursor", { db.picks() == picked && db.cursor() == cursor })
                    persistedTimes += time() - started
                }
                val cursor = identity.getValue(name())
                ui.tap("待清单 · 10 张")
                awaitCount("移入回收站（10 张）")
                repeat(2) {
                    val remaining = identity.filterValues { it in picked }.keys
                    ui.await("visible selected row", { firstSelectedRow(remaining) != null })
                    val (row, file) = checkNotNull(firstSelectedRow(remaining))
                    check(picked.remove(identity.getValue(file)))
                    val started = time()
                    ui.clickNode(row, "uncheck")
                    awaitCount("移入回收站（${picked.size} 张）")
                    uiTimes += time() - started
                    ui.await("deselection", { db.picks() == picked })
                    persistedTimes += time() - started
                }
                val inserts = db.count("INSERT")
                val deletes = db.count("DELETE")
                val updates = db.count("UPDATE")
                val sessionUpdates = db.count("session")
                val full = inserts / images.size
                val metrics = "inserts=$inserts deletes=$deletes updates=$updates snapshots=$full " +
                    "sessionUpdates=$sessionUpdates transactions=${sessionUpdates + updates} " +
                    "uiObservedMs=$uiTimes persistedObservedMs=$persistedTimes"
                evidence.appendText(metrics + "\n")
                assertEquals(if (side == "old") 12000 else 0, inserts)
                assertEquals(inserts, deletes)
                assertEquals(if (side == "old") 0 else 12, updates)
                assertEquals(10 + full, sessionUpdates)
                assertEquals(8, picked.size)
                assertEquals(cursor, db.cursor())
                assertEquals(picked, db.picks())
                expected.writeText((listOf(cursor) + picked).joinToString("\n"))
            }
            assertTrue(RecycleBinManager.getInstance(ctx).loadRecycleBin().isEmpty())
        } catch (error: Throwable) {
            ui.dumpTree("write-measure-failure")
            ui.saveScreenshot("write-measure-failure")
            throw error
        } finally {
            IntentTesseractFactory.override(null)
        }
    }

    @Test
    fun inspectAfterForceStop() = runBlocking {
        val images = photos()
        val saved = checkNotNull(IntentReviewSessionStore(ctx).restore(source, images, engine, System.currentTimeMillis()))
        val keys = expected.readLines()
        assertEquals(1000, saved.checked.size)
        assertEquals(8, saved.selections.size)
        assertEquals(keys.drop(1).toSet(), saved.selections.keys)
        assertEquals(keys.first(), saved.cursor)
        evidence.appendText("reopened=1000 chosen=8 cursorMatched=true\n")
    }
}
