package com.tabula.v3.data.intent

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.net.Uri
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class IntentReviewSessionStoreTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val source = setOf("screenshots", "downloads")
    private val engine = "local-v1"
    private val now = 15_000L
    private val local = IntentVerdict(
        IntentCategory.UNCERTAIN,
        IntentRecommendation.UNCERTAIN,
        ExpiryState.UNKNOWN,
        "文字太少或太模糊"
    )
    private val completed = local.copy(
        recommendation = IntentRecommendation.LOWER_PRIORITY,
        reason = "文字辅助判断为低优先级",
        assistantUsed = true
    )

    @Test
    fun reopensFull1964PhotoScanWithFreshSelectionsAndCursor() = runBlocking {
        val images = (1L..1964L).map(::image)
        val selected = images.filter { it.id % 3L == 0L }.associateBy(::cleanupIdentityKey)
        val last = cleanupIdentityKey(images.last())
        val store = IntentReviewSessionStore(context)
        assertTrue(store.activate(source))
        store.save(source, images.map { candidate(it) }, selected, last, engine)
        store.close()

        val fresh = images.map { it.copy(displayName = "Updated display name", relativePath = "Fresh/path/") }
        val reopened = IntentReviewSessionStore(context)
        val saved = requireNotNull(reopened.restore(source.reversed().toSet(), fresh, engine, now))
        assertEquals(fresh, saved.checked.map { it.image })
        assertEquals(fresh.filter { it.id % 3L == 0L }.associateBy(::cleanupIdentityKey), saved.selections)
        assertEquals(last, saved.cursor)
        val recognizer = object : TextRecognizer {
            override val isAvailable = true
            override val engineId = engine
            override suspend fun recognize(bitmap: Bitmap): OcrResult = error("Restored photos must not be recognized")
            override fun close() = Unit
        }
        val cache = IntentVerdictCache(context.getSharedPreferences("reopen-empty-cache", Context.MODE_PRIVATE))
        val resumed = IntentBatchAnalyzer(context, recognizer, cache).analyze(
            fresh, 10, now, previouslyChecked = saved.checked, reviewSession = reopened, reviewSource = source
        )
        assertEquals(fresh, resumed.checkedCandidates.map { it.image })
        assertEquals(0, resumed.ocrAttemptCount)
        assertEquals(0, resumed.assistRequestCount)
        reopened.close()
    }

    @Test
    fun rejectsChangedMissingAndProtectedImagesAndKeepsSelectionsForRecheck() = runBlocking {
        val images = (1L..7L).map(::image)
        val store = IntentReviewSessionStore(context)
        assertTrue(store.activate(source))
        val checks = listOf(
            candidate(images[0], local.copy(expiry = ExpiryState.STILL_VALID, deadlineMillis = now)),
            candidate(images[1], local.copy(recheckAtMillis = now)),
            candidate(images[2]),
            candidate(images[3]),
            candidate(images[4]),
            candidate(images[5], local.copy(category = IntentCategory.PROTECTED, recommendation = IntentRecommendation.KEEP)),
            candidate(images[6])
        )
        store.save(source, checks, images.associateBy(::cleanupIdentityKey), cleanupIdentityKey(images[5]), engine)
        val current = listOf(
            images[0],
            images[1],
            images[2].copy(size = 999L),
            images[3].copy(dateAdded = 999L),
            images[5],
            images[6].copy(deletedAt = now)
        )
        val saved = requireNotNull(store.restore(source, current, engine, now))
        assertEquals(listOf(6L), saved.checked.map { it.image.id })
        assertEquals(setOf(1L, 2L), saved.selections.values.map { it.id }.toSet())
        assertNull(saved.cursor)
        assertEquals(setOf(cleanupIdentityKey(images[2]), cleanupIdentityKey(images[3])), saved.changedMediaKeys)

        val changedEngine = requireNotNull(store.restore(source, current, "local-v2", now - 1))
        assertTrue(changedEngine.checked.isEmpty())
        assertEquals(saved.selections, changedEngine.selections)
        store.close()
    }

    @Test
    fun pendingAndCompletedReopenWithSeparateProviderAndExactMediaIdentity() = runBlocking {
        val first = image(1)
        val second = image(2)
        val other = image(3)
        val store = IntentReviewSessionStore(context)
        assertTrue(store.activate(source))
        store.save(source, listOf(first, second, other).map { candidate(it) }, emptyMap(), null, engine)
        assertTrue(store.writeReview(source, first, engine, "one", null) { true })
        assertFalse(store.writeReview(source, first, engine, "one", null) { true })
        assertTrue(store.writeReview(source, first, engine, "one", null, retryPending = true) { true })
        assertTrue(store.writeReview(source, second, engine, "one", null) { true })
        assertTrue(store.writeReview(source, second, engine, "one", completed) { true })
        assertFalse(store.writeReview(source, second, engine, "one", null) { true })
        assertTrue(store.writeReview(source, second, engine, "two", null) { true })
        assertFalse(store.writeReview(source, first, engine, "one", completed) { false })
        store.close()

        val reopened = IntentReviewSessionStore(context)
        assertEquals(IntentReviewSessionStore.Review(null), reopened.readReview(source, first, engine, "one", now))
        assertEquals(completed, reopened.readReview(source, second, engine, "one", now)?.verdict)
        assertNull(reopened.readReview(source, other, engine, "one", now))
        assertNull(reopened.readReview(source, first.copy(dateAdded = 999L), engine, "one", now))
        val engineMismatch = reopened.readReview(source, second, "local-v2", "one", now)
        assertNotNull(engineMismatch)
        assertNull(engineMismatch?.verdict)
        assertEquals(false, engineMismatch?.interrupted)
        assertEquals(
            mapOf(cleanupIdentityKey(second) to IntentReviewSessionStore.Review(null)),
            reopened.readReviews(source, listOf(first, second), engine, "two", now)
        )
        assertEquals(
            mapOf("one" to IntentReviewSessionStore.ReviewCounts(1, 1), "two" to IntentReviewSessionStore.ReviewCounts(0, 1)),
            reopened.restore(source, listOf(first, second, other), engine, now)?.reviewCounts
        )
        reopened.close()
    }

    @Test
    fun onlyTheActiveProviderMayRemoveASelectionOrCursorOnRestore() = runBlocking {
        val photo = image(1)
        val key = cleanupIdentityKey(photo)
        val store = IntentReviewSessionStore(context)
        assertTrue(store.activate(source))
        store.save(source, listOf(candidate(photo)), mapOf(key to photo), key, engine)
        assertTrue(store.writeReview(source, photo, engine, "one", null) { true })
        assertTrue(store.writeReview(
            source, photo, engine, "one", completed.copy(recommendation = IntentRecommendation.KEEP)
        ) { true })
        assertTrue(store.writeReview(source, photo, engine, "two", null) { true })
        assertTrue(store.writeReview(source, photo, engine, "two", completed) { true })

        val second = requireNotNull(store.restore(source, listOf(photo), engine, now, activeProvider = "two"))
        assertEquals(mapOf(key to photo), second.selections)
        assertEquals(key, second.cursor)
        val first = requireNotNull(store.restore(source, listOf(photo), engine, now, activeProvider = "one"))
        assertTrue(first.selections.isEmpty())
        assertNull(first.cursor)
        store.close()
    }

    @Test
    fun narrowingAccessRollsBackIfTheSourceOrGenerationChangesAndKeepsReviewEvidence() = runBlocking {
        val photos = listOf(image(1), image(2), image(3))
        val keys = photos.associateBy(::cleanupIdentityKey)
        val store = IntentReviewSessionStore(context)
        assertTrue(store.activate(source))
        assertTrue(store.save(source, photos.map { candidate(it) }, keys, cleanupIdentityKey(photos.last()), engine))
        assertTrue(store.writeReview(source, photos.last(), engine, "one", completed) { true })
        val firstOnly = requireNotNull(store.restore(source, photos.take(1), engine, now))
        assertEquals(2, firstOnly.unavailableSelectionCount)
        assertFalse(store.discardInvalidPicks(setOf("different"), firstOnly) { true })
        var checks = 0
        assertFalse(store.discardInvalidPicks(source, firstOnly) { ++checks == 1 })
        assertEquals(2, checks)
        val before = requireNotNull(store.restore(source, photos, engine, now))
        assertEquals(keys.keys, before.selections.keys)
        assertEquals(cleanupIdentityKey(photos.last()), before.cursor)
        assertTrue(store.discardInvalidPicks(source, firstOnly) { true })
        val after = requireNotNull(store.restore(source, photos, engine, now))
        assertEquals(firstOnly.selections.keys, after.selections.keys)
        assertNull(after.cursor)
        assertEquals(before.checked, after.checked)
        assertEquals(completed, store.readReview(source, photos.last(), engine, "one", now)?.verdict)
        store.close()
    }

    @Test
    fun switchingSourcePreservesReviewsForMatchingMediaAndClearingErasesThem() = runBlocking {
        val photo = image(1)
        val unfinished = image(2)
        val nextSource = setOf("other source")
        val store = IntentReviewSessionStore(context)
        assertTrue(store.activate(source))
        store.save(source, listOf(candidate(photo)), emptyMap(), null, engine)
        assertTrue(store.writeReview(source, photo, engine, "one", completed) { true })
        assertTrue(store.writeReview(source, unfinished, engine, "one", null) { true })
        assertTrue(store.activate(nextSource))
        store.save(source, listOf(candidate(photo)), emptyMap(), null, engine)
        assertFalse(store.writeReview(source, photo, engine, "one", completed) { true })
        assertNull(store.restore(source, listOf(photo), engine, now))
        assertNull(store.readReview(source, photo, engine, "one", now))
        store.close()

        val reopened = IntentReviewSessionStore(context)
        assertTrue(requireNotNull(reopened.restore(nextSource, listOf(photo), engine, now)).checked.isEmpty())
        assertEquals(completed, reopened.readReview(nextSource, photo, engine, "one", now)?.verdict)
        assertEquals(true, reopened.readReview(nextSource, unfinished, engine, "one", now)?.interrupted)
        assertFalse(reopened.writeReview(nextSource, photo, engine, "one", null) { true })
        assertFalse(reopened.writeReview(nextSource, unfinished, engine, "one", null) { true })
        assertFalse(reopened.writeReview(nextSource, photo, engine, "one", completed.copy(reason = "迟到的回复")) { true })
        assertNull(reopened.readReview(nextSource, photo, engine, "two", now))
        assertTrue(reopened.readReviews(nextSource, listOf(photo.copy(deletedAt = now)), engine, "one", now).isEmpty())
        reopened.save(nextSource, listOf(candidate(photo)), emptyMap(), null, engine)
        assertEquals(
            mapOf("one" to IntentReviewSessionStore.ReviewCounts(completed = 1)),
            reopened.restore(nextSource, listOf(photo), engine, now)?.reviewCounts
        )
        reopened.clear()
        assertFalse(reopened.writeReview(nextSource, photo, engine, "one", null) { true })
        assertTrue(reopened.activate(source))
        assertNull(reopened.readReview(source, photo, engine, "one", now))
        assertNull(reopened.readReview(source, unfinished, engine, "one", now))
        reopened.close()
    }

    @Test
    fun reviewSchemaMigrationKeepsOldRowsAndAllowsAnotherVersionOfTheSameMedia() = runBlocking {
        val first = image(1)
        val second = image(2)
        val store = IntentReviewSessionStore(context)
        assertTrue(store.activate(source))
        store.save(source, listOf(candidate(first), candidate(second)), emptyMap(), null, engine)
        assertTrue(store.writeReview(source, first, engine, "one", completed) { true })
        assertTrue(store.writeReview(source, second, engine, "one", null) { true })
        store.close()

        // Rebuild the review table with the shipped v1 schema while retaining its encoded rows.
        val database = File(context.noBackupFilesDir, "intent-review-session.db")
        SQLiteDatabase.openDatabase(database.absolutePath, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.execSQL("ALTER TABLE review RENAME TO fixture_rows")
            db.execSQL(
                """CREATE TABLE review (
                    identity TEXT NOT NULL, fingerprint TEXT NOT NULL, date_added INTEGER NOT NULL,
                    provider TEXT NOT NULL, engine TEXT NOT NULL, rules INTEGER NOT NULL, verdict TEXT,
                    PRIMARY KEY (provider, identity)
                )"""
            )
            db.execSQL("INSERT INTO review SELECT * FROM fixture_rows")
            db.execSQL("DROP TABLE fixture_rows")
            db.version = 1
        }

        val reopened = IntentReviewSessionStore(context)
        val restored = requireNotNull(reopened.restore(source, listOf(first, second), engine, now))
        assertEquals(mapOf("one" to IntentReviewSessionStore.ReviewCounts(1, 1)), restored.reviewCounts)
        val replacement = first.copy(dateAdded = first.dateAdded + 1)
        assertTrue(reopened.readReviews(source, listOf(replacement), engine, "one", now).isEmpty())
        assertTrue(reopened.writeReview(source, replacement, engine, "one", null) { true })
        assertEquals(completed, reopened.readReview(source, first, engine, "one", now)?.verdict)
        assertEquals(true, reopened.readReview(source, replacement, engine, "one", now)?.interrupted)
        reopened.close()
    }

    private fun <T> database(action: (SQLiteDatabase) -> T): T {
        val path = File(context.noBackupFilesDir, "intent-review-session.db").absolutePath
        return SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READWRITE).use(action)
    }

    @Test
    fun twelveEditsTouchOnlyTwelveRowsAndReopenWithEightSelections() = runBlocking {
        val images = (1L..1000L).map(::image)
        val checks = images.map { candidate(it) }
        val store = IntentReviewSessionStore(context)
        assertTrue(store.activate(source))
        assertTrue(store.save(source, checks, emptyMap(), null, engine))
        database { db ->
            db.execSQL("CREATE TABLE touched(op TEXT)")
            for (event in listOf("INSERT", "DELETE", "UPDATE")) {
                db.execSQL("CREATE TRIGGER audit_$event AFTER $event ON local_check " +
                    "BEGIN INSERT INTO touched VALUES ('$event'); END")
            }
        }
        val keys = images.take(8).associateBy(::cleanupIdentityKey)
        for (item in checks.take(10)) {
            assertEquals(CheckpointResult.SAVED, store.saveSelection(source, item, true, engine))
        }
        for (item in checks.subList(8, 10)) {
            assertEquals(CheckpointResult.SAVED, store.saveSelection(source, item, false, engine))
        }
        assertEquals(CheckpointResult.SAVED, store.saveSelection(source, checks.first(), true, engine))
        assertEquals(CheckpointResult.SAVED, store.saveCursor(source, images[10], engine))
        store.close()
        database { db ->
            db.rawQuery("SELECT op, count(*) FROM touched GROUP BY op", null).use { rows ->
                assertTrue(rows.moveToFirst())
                assertEquals("UPDATE", rows.getString(0))
                assertEquals(12, rows.getInt(1))
                assertFalse(rows.moveToNext())
            }
        }
        val reopened = IntentReviewSessionStore(context)
        val saved = requireNotNull(reopened.restore(source, images, engine, now))
        assertEquals(keys, saved.selections)
        assertEquals(cleanupIdentityKey(images[10]), saved.cursor)
        assertEquals(1000, saved.checked.size)
        reopened.close()
    }

    @Test
    fun editsCheckVersionIdentitySourceAndAuthorityAndFailClosedOnBrokenWrites() = runBlocking {
        val photo = image(7)
        val protected = image(8)
        val checks = listOf(candidate(photo), candidate(protected, local.copy(
            category = IntentCategory.EXPIRED_COUPON, expiry = ExpiryState.STILL_VALID,
            recommendation = IntentRecommendation.LOWER_PRIORITY, deadlineMillis = now + 1000
        )))
        val store = IntentReviewSessionStore(context)
        assertTrue(store.activate(source))
        assertEquals(CheckpointResult.NEEDS_SNAPSHOT, store.saveSelection(source, checks[0], true, engine))
        assertTrue(store.save(source, checks, emptyMap(), null, engine))
        assertEquals(CheckpointResult.STALE, store.saveSelection(setOf("wrong"), checks[0], true, engine))
        assertEquals(CheckpointResult.STALE, store.saveSelection(source, checks[0], true, "different"))
        assertEquals(CheckpointResult.STALE, store.saveSelection(source, checks[0], true, engine, aggressive = true))
        assertEquals(CheckpointResult.STALE, store.saveCursor(source, photo.copy(dateAdded = 30), engine))
        assertEquals(CheckpointResult.STALE, store.saveSelection(source, candidate(photo.copy(size = 3)), true, engine))
        assertEquals(CheckpointResult.STALE, store.saveSelection(source, candidate(protected), true, engine))
        assertEquals(CheckpointResult.NEEDS_SNAPSHOT,
            store.saveSelection(source, candidate(photo.copy(volumeName = "USB")), true, engine))
        assertEquals(CheckpointResult.NEEDS_SNAPSHOT, store.saveCursor(source, image(9), engine))
        database { db ->
            db.execSQL("CREATE TRIGGER failure BEFORE UPDATE ON local_check BEGIN SELECT RAISE(ABORT,'full'); END")
        }
        assertEquals(CheckpointResult.FAILED, store.saveSelection(source, checks[0], true, engine))
        val saved = requireNotNull(store.restore(source, listOf(photo, protected), engine, now))
        assertTrue(saved.selections.isEmpty())
        assertNull(saved.cursor)
        assertEquals(2, saved.checked.size)
        store.close()
    }

    @Test
    fun lateFullSnapshotCannotOverwriteNewerEditAndReopenFencesThePreviousScope() = runBlocking {
        val queue = IntentReviewPersistence()
        val store = IntentReviewSessionStore(context)
        val images = listOf(image(1), image(2))
        val checks = images.map { candidate(it) }
        assertTrue(store.activate(source))
        assertTrue(store.save(source, checks, emptyMap(), null, engine))
        val delayed = queue.nextRevision()
        assertEquals(CheckpointResult.SAVED, queue.write(queue.nextRevision()) {
            store.saveSelection(source, checks.first(), true, engine)
        })
        assertEquals(CheckpointResult.STALE, queue.write(delayed) {
            store.save(source, checks, emptyMap(), null, engine)
            CheckpointResult.SAVED
        })
        val staleCursor = queue.nextRevision()
        assertTrue(queue.exclusive { store.activate(source) })
        assertEquals(CheckpointResult.STALE, queue.write(staleCursor) {
            store.saveCursor(source, images[1], engine)
        })
        val selected = requireNotNull(store.restore(source, images, engine, now))
        assertEquals(setOf(cleanupIdentityKey(images.first())), selected.selections.keys)
        assertNull(selected.cursor)
        var checksOfGeneration = 0
        assertFalse(store.save(source, emptyList(), emptyMap(), null, engine) { ++checksOfGeneration < 2 })
        assertEquals(selected, store.restore(source, images, engine, now))
        store.close()
    }

    private fun image(id: Long) = ImageFile(
        id = id,
        uri = Uri.parse("content://media/external_primary/images/media/$id"),
        displayName = "Private filename $id",
        dateModified = 20L,
        size = 5L,
        width = 120,
        height = 240,
        bucketDisplayName = "Private album",
        volumeName = "external_primary",
        relativePath = "Private/path/",
        dateAdded = 10L
    )

    private fun candidate(photo: ImageFile, verdict: IntentVerdict = local) =
        IntentCandidate(photo, verdict, photo.dateAdded)
}
