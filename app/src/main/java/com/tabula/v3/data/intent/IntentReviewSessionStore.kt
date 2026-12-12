package com.tabula.v3.data.intent

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.util.Base64
import android.util.Log
import com.tabula.v3.data.cleanup.cleanupIdentityKey
import com.tabula.v3.data.model.ImageFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Device-local review progress. The caller supplies today's accessible, eligible media. */
class IntentReviewSessionStore internal constructor(context: Context) {
    data class Saved(
        val checked: List<IntentCandidate>,
        val selections: Map<String, ImageFile>,
        val cursor: String?,
        val reviewCounts: Map<String, ReviewCounts>,
        val changedMediaKeys: Set<String>,
        val completedReviews: Map<String, Map<String, IntentVerdict>>,
        val protectedSelectionCount: Int = 0,
        val unavailableSelectionCount: Int = 0
    )

    data class ReviewCounts(val completed: Int = 0, val unfinished: Int = 0)
    data class Review(val verdict: IntentVerdict?, val interrupted: Boolean = verdict == null)

    private val app = context.applicationContext
    private val helper = object : SQLiteOpenHelper(app, File(app.noBackupFilesDir, FILE_NAME).path, null, 2) {
        override fun onConfigure(db: SQLiteDatabase) {
            // The pending marker must reach disk before the caller can send.
            db.execSQL("PRAGMA synchronous = FULL")
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE session (
                    id INTEGER PRIMARY KEY CHECK (id = 1), source TEXT NOT NULL,
                    cursor_key TEXT, engine TEXT, rules INTEGER
                )
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE local_check (
                    identity TEXT PRIMARY KEY, fingerprint TEXT NOT NULL, date_added INTEGER NOT NULL,
                    ordinal INTEGER NOT NULL, selected INTEGER NOT NULL, verdict TEXT
                )
                """.trimIndent()
            )
            db.execSQL(CREATE_REVIEW)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            check(oldVersion == 1 && newVersion == 2) {
                "No review session migration from $oldVersion to $newVersion"
            }
            db.execSQL("ALTER TABLE review RENAME TO review_v1")
            db.execSQL(CREATE_REVIEW)
            db.execSQL(
                """INSERT INTO review (identity, fingerprint, date_added, provider, engine, rules, verdict)
                    SELECT identity, fingerprint, date_added, provider, engine, rules, verdict FROM review_v1"""
            )
            db.execSQL("DROP TABLE review_v1")
        }
    }

    suspend fun activate(sourceKeys: Set<String>): Boolean = onDisk(false) { db ->
        val source = sourceFingerprint(sourceKeys)
        if (db.activeSource() != source) {
            db.clearLocalSession()
            db.insertOrThrow("session", null, ContentValues().apply {
                put("id", 1)
                put("source", source)
            })
        }
        true
    }

    suspend fun save(
        sourceKeys: Set<String>,
        checked: List<IntentCandidate>,
        selections: Map<String, ImageFile>,
        cursor: String?,
        engineId: String,
        aggressive: Boolean = false,
        isCurrent: () -> Boolean = { true }
    ): Boolean = onDisk(false) { db ->
        if (db.activeSource() != sourceFingerprint(sourceKeys) || !isCurrent()) return@onDisk false
        db.delete("local_check", null, null)
        val savedKeys = mutableSetOf<String>()
        // A checked row carries its selection and position in the scan.
        checked.forEachIndexed { ordinal, candidate ->
            val image = candidate.image
            val key = cleanupIdentityKey(image)
            if (image.deletedAt != 0L || candidate.verdict.assistantUsed || !savedKeys.add(key)) {
                return@forEachIndexed
            }
            val selected = candidate.verdict.isSelectable && selections[key]?.let {
                it.dateAdded == image.dateAdded && mediaFingerprint(it) == mediaFingerprint(image)
            } == true
            db.insertLocal(image, ordinal, selected, candidate.verdict)
        }
        // A selected photo awaiting a local recheck can outlive a stale verdict.
        selections.values.forEach { image ->
            if (image.deletedAt == 0L && savedKeys.add(cleanupIdentityKey(image))) {
                db.insertLocal(image, checked.size, selected = true, verdict = null)
            }
        }
        db.update("session", ContentValues().apply {
            put("cursor_key", cursor?.takeIf { it in savedKeys })
            put("engine", engineId)
            put("rules", localRulesVersion(aggressive))
        }, null, null)
        isCurrent()
    }

    /** An edit is valid only for the same source, recognition policy and version of this photo. */
    internal suspend fun saveSelection(
        sourceKeys: Set<String>,
        candidate: IntentCandidate,
        selected: Boolean,
        engineId: String,
        aggressive: Boolean = false
    ): CheckpointResult {
        if (selected && !candidate.verdict.isSelectable) return CheckpointResult.STALE
        return editCheckedRow(sourceKeys, candidate.image, engineId, aggressive, selected)
    }

    internal suspend fun saveCursor(
        sourceKeys: Set<String>,
        image: ImageFile,
        engineId: String,
        aggressive: Boolean = false
    ) = editCheckedRow(sourceKeys, image, engineId, aggressive, selected = null)

    private suspend fun editCheckedRow(
        sourceKeys: Set<String>,
        image: ImageFile,
        engineId: String,
        aggressive: Boolean,
        selected: Boolean?
    ): CheckpointResult = onDisk(CheckpointResult.FAILED) { db ->
        if (image.deletedAt != 0L) return@onDisk CheckpointResult.STALE
        val key = cleanupIdentityKey(image)
        db.rawQuery(
            "SELECT engine, rules FROM session WHERE source = ?", arrayOf(sourceFingerprint(sourceKeys))
        ).use { session ->
            if (!session.moveToFirst()) return@onDisk CheckpointResult.STALE
            if (session.isNull(0)) return@onDisk CheckpointResult.NEEDS_SNAPSHOT
            val version = if (aggressive) -session.getInt(1) else session.getInt(1)
            if (session.getString(0) != engineId || !IntentRules.canReuseEvidence(version)) {
                return@onDisk CheckpointResult.STALE
            }
        }
        db.rawQuery(
            "SELECT identity, fingerprint, date_added, verdict, selected FROM local_check WHERE identity = ?",
            arrayOf(key)
        ).use { row ->
            if (!row.moveToFirst()) return@onDisk CheckpointResult.NEEDS_SNAPSHOT
            if (!row.matches(image)) return@onDisk CheckpointResult.STALE
            val verdict = decodeVerdict(row.getString(3)) ?: return@onDisk CheckpointResult.NEEDS_SNAPSHOT
            if (selected != false && !verdict.isSelectable) return@onDisk CheckpointResult.STALE
            if (selected != null && selected == (row.getInt(4) == 1)) return@onDisk CheckpointResult.SAVED
        }
        val updated = if (selected == null) {
            db.update("session", ContentValues().apply { put("cursor_key", key) }, "id = 1", null)
        } else {
            db.update("local_check", ContentValues().apply { put("selected", selected) },
                "identity = ?", arrayOf(key))
        }
        if (updated == 1) CheckpointResult.SAVED else CheckpointResult.FAILED
    }

    suspend fun restore(
        sourceKeys: Set<String>,
        images: List<ImageFile>,
        engineId: String,
        nowMillis: Long,
        activeProvider: String? = null,
        aggressive: Boolean = false
    ): Saved? = onDisk(null) { db ->
        val session = db.rawQuery(
            "SELECT cursor_key, engine, rules FROM session WHERE source = ?",
            arrayOf(sourceFingerprint(sourceKeys))
        ).use { row ->
            if (!row.moveToFirst()) return@onDisk null
            val version = if (aggressive) -row.getInt(2) else row.getInt(2)
            row.getString(0) to (row.getString(1) == engineId && IntentRules.canReuseEvidence(version))
        }
        val accessible = accessibleImages(images)
        val checked = mutableListOf<IntentCandidate>()
        val selections = mutableMapOf<String, ImageFile>()
        var cursor: String? = null
        val changedMediaKeys = mutableSetOf<String>()
        var protectedSelectionCount = 0
        var unavailableSelectionCount = 0
        db.rawQuery(
            "SELECT identity, fingerprint, date_added, selected, verdict FROM local_check ORDER BY ordinal",
            null
        ).use { rows ->
            while (rows.moveToNext()) {
                val key = rows.getString(0)
                val image = accessible[key]
                if (image == null || !rows.matches(image)) {
                    if (image != null) changedMediaKeys += key
                    if (rows.getInt(3) == 1) unavailableSelectionCount++
                    continue
                }
                val verdict = decodeVerdict(rows.getString(4))
                if (verdict?.isSelectable != false) {
                    if (rows.getInt(3) == 1) selections[key] = image
                    if (session.first == key) cursor = key
                } else if (rows.getInt(3) == 1) {
                    protectedSelectionCount++
                }
                if (session.second && verdict?.isFresh(nowMillis) == true && !verdict.assistantUsed) {
                    checked += IntentCandidate(image, verdict, image.dateAdded)
                }
            }
        }
        val uncertain = checked.asSequence()
            .filter { it.verdict.recommendation == IntentRecommendation.UNCERTAIN }
            .map { it.image }
            .associateBy(::cleanupIdentityKey)
        val counts = mutableMapOf<String, ReviewCounts>()
        val completedReviews = mutableMapOf<String, MutableMap<String, IntentVerdict>>()
        db.forEachReview(uncertain, provider = null) { rows, image ->
            val key = rows.getString(0)
            val review = rows.review(image, engineId, nowMillis) ?: return@forEachReview
            val provider = rows.getString(3)
            val previous = counts[provider] ?: ReviewCounts()
            val verdict = review.verdict
            when {
                review.interrupted -> counts[provider] = previous.copy(unfinished = previous.unfinished + 1)
                verdict != null -> {
                    counts[provider] = previous.copy(completed = previous.completed + 1)
                    completedReviews.getOrPut(provider) { mutableMapOf() }[key] = verdict
                }
            }
            if (provider == activeProvider && verdict?.isSelectable == false) {
                if (selections.remove(key) != null) protectedSelectionCount++
                if (cursor == key) cursor = null
            }
        }
        Saved(checked, selections, cursor, counts, changedMediaKeys, completedReviews,
            protectedSelectionCount, unavailableSelectionCount)
    }

    /**
     * Only a full batch open may retire picks. A ranking query sees a subset and stays read-only.
     * The caller holds the persistence queue from restore through this edit. Keep all evidence so
     * granting access again can reuse an unchanged photo without reselecting it.
     */
    internal suspend fun discardInvalidPicks(
        sourceKeys: Set<String>, saved: Saved, isCurrent: () -> Boolean
    ): Boolean = onDisk(false) { db ->
        if (!isCurrent() || db.activeSource() != sourceFingerprint(sourceKeys)) return@onDisk false
        val invalid = mutableListOf<String>()
        db.rawQuery("SELECT identity FROM local_check WHERE selected = 1", null).use { rows ->
            while (rows.moveToNext()) {
                val key = rows.getString(0)
                if (key !in saved.selections) invalid += key
            }
        }
        if (invalid.size != saved.protectedSelectionCount + saved.unavailableSelectionCount) return@onDisk false
        val deselect = ContentValues().apply { put("selected", false) }
        for (key in invalid) {
            if (db.update("local_check", deselect, "identity = ?", arrayOf(key)) != 1) return@onDisk false
        }
        if (saved.cursor == null) db.execSQL("UPDATE session SET cursor_key = NULL WHERE id = 1")
        isCurrent()
    }

    suspend fun readReview(
        sourceKeys: Set<String>,
        image: ImageFile,
        engineId: String,
        provider: String,
        nowMillis: Long
    ): Review? = onDisk(null) { db ->
        if (image.deletedAt != 0L || db.activeSource() != sourceFingerprint(sourceKeys)) return@onDisk null
        db.rawQuery(
            "$REVIEW_QUERY WHERE $REVIEW_KEY",
            reviewKey(image, provider)
        ).use { row -> if (row.moveToFirst()) row.review(image, engineId, nowMillis) else null }
    }

    suspend fun readReviews(
        sourceKeys: Set<String>,
        images: List<ImageFile>,
        engineId: String,
        provider: String,
        nowMillis: Long
    ): Map<String, Review> = onDisk(emptyMap()) { db ->
        if (db.activeSource() != sourceFingerprint(sourceKeys)) return@onDisk emptyMap()
        val accessible = accessibleImages(images)
        buildMap {
            db.forEachReview(accessible, provider) { row, image ->
                row.review(image, engineId, nowMillis)?.let { put(row.getString(0), it) }
            }
        }
    }

    suspend fun writeReview(
        sourceKeys: Set<String>,
        image: ImageFile,
        engineId: String,
        provider: String,
        verdict: IntentVerdict?,
        retryPending: Boolean = false,
        isCurrent: () -> Boolean
    ): Boolean = onDisk(false) { db ->
        if (image.deletedAt != 0L || db.activeSource() != sourceFingerprint(sourceKeys) || !isCurrent()) {
            return@onDisk false
        }
        val values = imageValues(image).apply {
            put("provider", provider)
            put("engine", engineId)
            put("rules", REVIEW_POLICY_VERSION)
            put("verdict", verdict?.let(::encodeVerdict))
        }
        val inserted = db.insertWithOnConflict("review", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1L
        val updated = if (!inserted && (verdict != null || retryPending)) {
            val key = reviewKey(image, provider)
            // Keep a completed answer immutable. A retry can change the engine on an unfinished row.
            if (verdict == null) db.update("review", values, "$REVIEW_KEY AND verdict IS NULL", key) == 1
            else db.update(
                "review", values, "$REVIEW_KEY AND verdict IS NULL AND engine = ? AND rules = ?",
                key + arrayOf(engineId, REVIEW_POLICY_VERSION.toString())
            ) == 1
        } else {
            false
        }
        (inserted || updated) && isCurrent()
    } && isCurrent()

    suspend fun clear() {
        onDisk(Unit) {
            it.delete("review", null, null)
            it.clearLocalSession()
        }
    }

    internal fun close() = helper.close()

    private fun SQLiteDatabase.clearLocalSession() {
        delete("local_check", null, null)
        delete("session", null, null)
    }

    private fun SQLiteDatabase.activeSource(): String? =
        rawQuery("SELECT source FROM session", null).use { if (it.moveToFirst()) it.getString(0) else null }

    private fun SQLiteDatabase.insertLocal(image: ImageFile, ordinal: Int, selected: Boolean, verdict: IntentVerdict?) {
        insertOrThrow("local_check", null, imageValues(image).apply {
            put("ordinal", ordinal)
            put("selected", selected)
            put("verdict", verdict?.let(::encodeVerdict))
        })
    }

    private fun imageValues(image: ImageFile) = ContentValues().apply {
        put("identity", cleanupIdentityKey(image))
        put("fingerprint", mediaFingerprint(image))
        put("date_added", image.dateAdded)
    }

    private fun accessibleImages(images: List<ImageFile>) =
        images.asSequence().filter { it.deletedAt == 0L }.associateBy(::cleanupIdentityKey)

    private fun SQLiteDatabase.forEachReview(
        images: Map<String, ImageFile>,
        provider: String?,
        consume: (Cursor, ImageFile) -> Unit
    ) {
        images.keys.chunked(500).forEach { keys ->
            val placeholders = List(keys.size) { "?" }.joinToString(",")
            val condition = if (provider == null) "" else " AND provider = ?"
            val args = if (provider == null) keys else keys + provider
            rawQuery("$REVIEW_QUERY WHERE identity IN ($placeholders)$condition", args.toTypedArray()).use { rows ->
                while (rows.moveToNext()) {
                    consume(rows, images.getValue(rows.getString(0)))
                }
            }
        }
    }

    private fun reviewKey(image: ImageFile, provider: String) =
        arrayOf(cleanupIdentityKey(image), mediaFingerprint(image), image.dateAdded.toString(), provider)

    // A local rule change still rechecks eligibility before any saved review is shown.
    private val REVIEW_POLICY_VERSION = 1

    private fun localRulesVersion(aggressive: Boolean) =
        if (aggressive) -IntentRules.RULES_VERSION else IntentRules.RULES_VERSION

    private fun Cursor.matches(image: ImageFile) =
        getString(1) == mediaFingerprint(image) && getLong(2) == image.dateAdded

    private fun Cursor.review(image: ImageFile, engineId: String, nowMillis: Long): Review? {
        if (!matches(image)) return null
        val verdict = if (getString(4) == engineId && getInt(5) == REVIEW_POLICY_VERSION) {
            decodeVerdict(getString(6))?.takeIf { it.isFresh(nowMillis) }
        } else {
            null
        }
        // An unusable completed answer does not become an interrupted request.
        return Review(verdict, interrupted = isNull(6))
    }

    private fun IntentVerdict.isFresh(nowMillis: Long): Boolean =
        (expiry != ExpiryState.STILL_VALID || deadlineMillis?.let { it > nowMillis } != false) &&
            recheckAtMillis?.let { it > nowMillis } != false

    private suspend fun <T> onDisk(fallback: T, action: (SQLiteDatabase) -> T): T =
        withContext(Dispatchers.IO) {
            try {
                val db = helper.writableDatabase
                db.beginTransactionNonExclusive()
                try {
                    action(db).also { if (it != false) db.setTransactionSuccessful() }
                } finally {
                    db.endTransaction()
                }
            } catch (error: SQLiteException) {
                Log.w("IntentReviewSession", "Review session operation failed: ${error.javaClass.simpleName}")
                fallback
            }
        }

    private fun sourceFingerprint(keys: Set<String>): String =
        hash(keys.sorted().joinToString("") { "${it.length}:$it" })

    private fun mediaFingerprint(image: ImageFile) = hash(IntentCommitGuard.contentDigest(image))

    private fun hash(input: String): String =
        Base64.encodeToString(
            MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP
        )

    private fun encodeVerdict(verdict: IntentVerdict): String = JSONObject()
        .put("category", verdict.category.name)
        .put("recommendation", verdict.recommendation.name)
        .put("expiry", verdict.expiry.name)
        .put("reason", IntentTextSanitizer.sanitizeReason(verdict.reason))
        .put("signals", JSONArray(verdict.signals.map { it.name }))
        .put("confidence", verdict.ocrConfidence.takeIf { it.isFinite() }?.toDouble() ?: 0.0)
        .put("deadline", verdict.deadlineMillis)
        .put("assisted", verdict.assistantUsed)
        .put("recheck", verdict.recheckAtMillis)
        .toString()

    private fun decodeVerdict(encoded: String?): IntentVerdict? {
        if (encoded == null) return null
        return try {
            val json = JSONObject(encoded)
            val signals = json.getJSONArray("signals")
            IntentVerdict(
                category = IntentCategory.valueOf(json.getString("category")),
                recommendation = IntentRecommendation.valueOf(json.getString("recommendation")),
                expiry = ExpiryState.valueOf(json.getString("expiry")),
                reason = json.getString("reason"),
                signals = (0 until signals.length()).map { IntentSignal.valueOf(signals.getString(it)) }.toSet(),
                ocrConfidence = json.getDouble("confidence").toFloat(),
                deadlineMillis = json.takeUnless { it.isNull("deadline") }?.getLong("deadline"),
                assistantUsed = json.getBoolean("assisted"),
                recheckAtMillis = json.takeUnless { it.isNull("recheck") }?.getLong("recheck")
            ).withCurrentProtection()
        } catch (error: JSONException) {
            null
        } catch (error: IllegalArgumentException) {
            null
        }
    }

    private companion object {
        const val FILE_NAME = "intent-review-session.db"
        const val REVIEW_QUERY = "SELECT identity, fingerprint, date_added, provider, engine, rules, verdict FROM review"
        const val REVIEW_KEY = "identity = ? AND fingerprint = ? AND date_added = ? AND provider = ?"
        const val CREATE_REVIEW = """
            CREATE TABLE review (
                identity TEXT NOT NULL, fingerprint TEXT NOT NULL, date_added INTEGER NOT NULL,
                provider TEXT NOT NULL, engine TEXT NOT NULL, rules INTEGER NOT NULL, verdict TEXT,
                PRIMARY KEY (identity, fingerprint, date_added, provider)
            )
        """
    }
}
