package com.tabula.v3.data.intent

import android.content.SharedPreferences
import android.os.Looper
import android.util.Log
import com.tabula.v3.BuildConfig
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * 分类结果缓存。
 *
 * 缓存的内容**只有**分类、档位、过期状态、脱敏理由和信号集合；不存 OCR 原文、
 * 不存验证码/提取码/链接，也不存任何图片或缩略图。这一点由 [IntentCachedVerdict] 的字段
 * 强制约束（没有 rawText 之类的槽位）。
 *
 * 失效条件（任一变化即重算）：
 * 1. 媒体内容变化：`size` 或 `dateModified` 变了（同一 ID 被重新写入/编辑）；
 * 2. 规则版本变化：[IntentRules.RULES_VERSION]；
 * 3. 引擎/模型版本变化：`engineId`（换 OCR 引擎或换语言包）；
 * 4. 文字辅助开关变化：开/关 DeepSeek 辅助会算出不同结果，用 `assistTag` 区分；
 * 5. 权限撤回：移除该条目，下次读取时重新判定。
 * 6. 原判定仍有效且有明确截止时间，或本地规则的重判时间已到：重新判定。
 */
class IntentVerdictCache(
    private val prefs: SharedPreferences,
    internal val maxEntries: Int = MAX_ENTRIES
) {
    private val revision = synchronized(revisions) { revisions.getOrPut(prefs) { AtomicLong() } }

    internal data class Write(
        val identityKey: String,
        val verdict: IntentVerdict,
        val mediaFingerprint: String
    )

    internal class PreparedWrite(
        internal val revision: Long,
        internal val editor: SharedPreferences.Editor,
        internal val counts: String
    )

    /** 一条缓存记录。字段刻意最小化。 */
    data class IntentCachedVerdict(
        val category: IntentCategory,
        val recommendation: IntentRecommendation,
        val expiry: ExpiryState,
        val reason: String,
        val signals: Set<IntentSignal>,
        val ocrConfidence: Float,
        val deadlineMillis: Long?,
        val assistantUsed: Boolean,
        /** 媒体身份+内容的指纹：`volume|id|size|dateModified`。 */
        val mediaFingerprint: String,
        val rulesVersion: Int,
        val engineId: String,
        val assistTag: String,
        val recheckAtMillis: Long?
    )

    fun read(
        identityKey: String,
        mediaFingerprint: String,
        engineId: String,
        assistTag: String,
        nowMillis: Long = System.currentTimeMillis()
    ): IntentVerdict? = readEntry(
        prefs.getString(keyOf(identityKey, assistTag), null) ?: prefs.getString(keyOf(identityKey), null),
        mediaFingerprint, engineId, assistTag, nowMillis
    )

    // Capture on the analyzer's first background read, then keep the inputs across segments
    // even when a segment write evicts later hits.
    internal fun snapshotReader(): (String, String, String, String, Long) -> IntentVerdict? {
        val entries by lazy { prefs.all }
        return { identityKey, fingerprint, engineId, assistTag, nowMillis ->
            readEntry((entries[keyOf(identityKey, assistTag)] ?: entries[keyOf(identityKey)]) as? String,
                fingerprint, engineId, assistTag, nowMillis)
        }
    }

    private fun readEntry(
        raw: String?,
        mediaFingerprint: String,
        engineId: String,
        assistTag: String,
        nowMillis: Long
    ): IntentVerdict? {
        val cached = raw?.let(::decode) ?: return null
        val deadlineHasPassed = cached.expiry == ExpiryState.STILL_VALID &&
            cached.deadlineMillis != null && cached.deadlineMillis <= nowMillis
        val recheckIsDue = cached.recheckAtMillis != null && cached.recheckAtMillis <= nowMillis
        val fresh = !deadlineHasPassed && !recheckIsDue && cached.mediaFingerprint == mediaFingerprint &&
            IntentRules.canReuseEvidence(cached.rulesVersion) &&
            cached.engineId == engineId &&
            cached.assistTag == assistTag
        return if (fresh) {
            IntentVerdict(
                category = cached.category,
                recommendation = cached.recommendation,
                expiry = cached.expiry,
                reason = cached.reason,
                signals = cached.signals,
                ocrConfidence = cached.ocrConfidence,
                deadlineMillis = cached.deadlineMillis,
                assistantUsed = cached.assistantUsed,
                recheckAtMillis = cached.recheckAtMillis
            ).withCurrentProtection()
        } else {
            null
        }
    }

    fun write(identityKey: String, verdict: IntentVerdict, mediaFingerprint: String, engineId: String, assistTag: String) {
        writeBatch(listOf(Write(identityKey, verdict, mediaFingerprint)), engineId, assistTag)
    }

    internal fun writeBatch(
        writes: List<Write>,
        engineId: String,
        assistTag: String,
        beforeApply: () -> Unit = {}
    ) {
        if (writes.isEmpty()) return
        while (!applyPreparedWrite(prepareWriteBatch(writes, engineId, assistTag), beforeApply)) {
            // Another cache writer changed the eviction order. Prepare again from its new snapshot.
        }
    }

    internal fun prepareWriteBatch(writes: List<Write>, engineId: String, assistTag: String): PreparedWrite {
        val started = System.nanoTime()
        // Read the revision before copying the preferences. If a writer starts during the copy,
        // applyPreparedWrite will observe its new revision under the same lock as that writer.
        val expectedRevision = revision.get()
        val all = prefs.all
        val pending = LinkedHashMap<String, Write>()
        writes.forEach { write ->
            val key = keyOf(write.identityKey, assistTag)
            pending.remove(key)
            pending[key] = write
        }
        val prefix = keyPrefix(assistTag)
        val olderKeys = all.keys.filter { it.startsWith(prefix) && it !in pending }
        val surplus = olderKeys.size + pending.size - maxEntries
        val evicted = if (surplus > 0) {
            // 新写入的条目比快照里的条目更新。同一批的写入按候选顺序淘汰。
            (olderKeys.sortedWith(compareBy<String> { key ->
                (all[key] as? String)?.substringBefore(SEP)?.toLongOrNull() ?: Long.MAX_VALUE
            }.thenBy { it }) + pending.keys).take(surplus).toSet()
        } else {
            emptySet()
        }
        val editor = prefs.edit()
        evicted.forEach { if (it in all) editor.remove(it) }
        // 4.0.6 stored assisted and local verdicts in the same slot. Preserve any
        // durable assisted answer before a new local check replaces that slot.
        if (keyPrefix(assistTag) == KEY_PREFIX) {
            (pending.keys + evicted).forEach { key ->
                val legacy = all[key] as? String ?: return@forEach
                val entry = decode(legacy) ?: return@forEach
                if (entry.assistantUsed && entry.assistTag.endsWith("-on")) {
                    val migratedKey = keyOf(key.removePrefix(KEY_PREFIX), entry.assistTag)
                    if (migratedKey !in all) editor.putString(migratedKey, legacy)
                }
            }
        }
        val writtenAt = System.currentTimeMillis()
        pending.forEach { (key, write) ->
            if (key in evicted) return@forEach
            val verdict = write.verdict
            val entry = IntentCachedVerdict(
                category = verdict.category,
                recommendation = verdict.recommendation,
                expiry = verdict.expiry,
                reason = verdict.reason,
                signals = verdict.signals,
                ocrConfidence = verdict.ocrConfidence,
                deadlineMillis = verdict.deadlineMillis,
                assistantUsed = verdict.assistantUsed,
                mediaFingerprint = write.mediaFingerprint,
                rulesVersion = IntentRules.RULES_VERSION,
                engineId = engineId,
                assistTag = assistTag,
                recheckAtMillis = verdict.recheckAtMillis
            )
            editor.putString(key, encode(entry, writtenAt))
        }
        val counts = if (BuildConfig.DEBUG) {
            " existing=${all.size} incoming=${pending.size} evicted=${evicted.size}"
        } else ""
        if (BuildConfig.DEBUG) logWritePhase("prepare", started, counts)
        return PreparedWrite(expectedRevision, editor, counts)
    }

    internal fun applyPreparedWrite(prepared: PreparedWrite, beforeApply: () -> Unit = {}): Boolean =
        synchronized(prefs) {
            if (revision.get() != prepared.revision) return@synchronized false
            beforeApply()
            val started = System.nanoTime()
            prepared.editor.apply()
            revision.incrementAndGet()
            if (BuildConfig.DEBUG) logWritePhase("apply", started, prepared.counts)
            true
        }

    private fun logWritePhase(phase: String, started: Long, counts: String = "") {
        Log.i(
            "IntentBatchCache",
            "$phase thread=${Thread.currentThread().name} main=${Looper.myLooper() == Looper.getMainLooper()}" +
                "$counts elapsedUs=${(System.nanoTime() - started) / 1_000}"
        )
    }

    /** 移除陈旧条目（例如权限被撤回、目录已不可访问）。下次读取返回 null。 */
    fun invalidate(identityKey: String) = invalidate(setOf(identityKey))

    internal fun invalidate(identities: Set<String>) = synchronized(prefs) {
        val editor = prefs.edit()
        identities.forEach { editor.remove(keyOf(it)) }
        prefs.all.keys.filter { it.startsWith(ASSIST_PREFIX) && it.substringAfter(':') in identities }
            .forEach { editor.remove(it) }
        editor.apply()
        revision.incrementAndGet()
        Unit
    }

    /** 全量清空（换 OCR 引擎、用户主动清除分析结果时用）。 */
    fun clear() = synchronized(prefs) {
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(KEY_PREFIX) || it.startsWith(ASSIST_PREFIX) }
            .forEach { editor.remove(it) }
        editor.apply()
        revision.incrementAndGet()
        Unit
    }

    /** 当前缓存条目数（测试与设置页展示用）。 */
    fun size(): Int = prefs.all.keys.count { it.startsWith(KEY_PREFIX) }

    /** 在缓存的媒体身份键集合（测量与诊断用；identityKey = `卷|ID`）。 */
    fun retainedIdentityKeys(): Set<String> = prefs.all.keys
        .filter { it.startsWith(KEY_PREFIX) }
        .map { it.removePrefix(KEY_PREFIX) }
        .toSet()

    // ---------------- 编码 ----------------

    private fun keyPrefix(assistTag: String): String =
        if (assistTag.endsWith("-on") || assistTag.endsWith("-pending")) "$ASSIST_PREFIX$assistTag:" else KEY_PREFIX

    private fun keyOf(identityKey: String, assistTag: String = ""): String =
        keyPrefix(assistTag) + identityKey

    /**
     * 极简编码：用不会出现在这些枚举名/理由里的分隔符 `\u0001`，避免引入 JSON 依赖。
     * 理由文本在写入前已经过 [IntentTextSanitizer]，不会带控制字符。
     */
    private fun encode(e: IntentCachedVerdict, writtenAt: Long): String = listOf(
        writtenAt.toString(),
        e.category.name,
        e.recommendation.name,
        e.expiry.name,
        e.reason,
        e.signals.joinToString(",") { it.name },
        e.ocrConfidence.toString(),
        e.deadlineMillis?.toString() ?: "",
        if (e.assistantUsed) "1" else "0",
        e.mediaFingerprint,
        e.rulesVersion.toString(),
        e.engineId,
        e.assistTag,
        e.recheckAtMillis?.toString() ?: ""
    ).joinToString(SEP)

    private fun decode(raw: String): IntentCachedVerdict? {
        val parts = raw.split(SEP)
        if (parts.size !in 13..14) return null
        return try {
            IntentCachedVerdict(
                category = IntentCategory.valueOf(parts[1]),
                recommendation = IntentRecommendation.valueOf(parts[2]),
                expiry = ExpiryState.valueOf(parts[3]),
                reason = parts[4],
                signals = parts[5].split(",").filter { it.isNotBlank() }
                    .map { IntentSignal.valueOf(it) }.toSet(),
                ocrConfidence = parts[6].toFloatOrNull() ?: 0f,
                deadlineMillis = parts[7].toLongOrNull(),
                assistantUsed = parts[8] == "1",
                mediaFingerprint = parts[9],
                rulesVersion = parts[10].toIntOrNull() ?: -1,
                engineId = parts[11],
                assistTag = parts[12],
                recheckAtMillis = parts.getOrNull(13)?.toLongOrNull()
            )
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    companion object {
        private val revisions = WeakHashMap<SharedPreferences, AtomicLong>()
        private const val ASSIST_PREFIX = "intent_assisted_"
        private const val KEY_PREFIX = "intent_verdict_"
        private const val SEP = "\u0001"
        /** 上限：只保留最近若干张的判定，避免把偏好文件撑大。 */
        const val MAX_ENTRIES = 1_200

        /** 媒体内容指纹：尺寸 + 修改时间，同一 ID 被覆盖也会失效。 */
        fun mediaFingerprint(volumeName: String?, id: Long, size: Long, dateModified: Long): String =
            "${volumeName.orEmpty()}|$id|$size|$dateModified"
    }
}
