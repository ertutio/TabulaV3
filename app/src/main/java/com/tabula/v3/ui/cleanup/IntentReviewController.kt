package com.tabula.v3.ui.cleanup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tabula.v3.data.intent.IntentAssistService
import com.tabula.v3.data.intent.IntentBatchProgress
import com.tabula.v3.data.intent.IntentRecommendation
import com.tabula.v3.data.intent.IntentReviewAccess
import com.tabula.v3.data.intent.IntentReviewSessionStore
import com.tabula.v3.data.intent.IntentTesseractFactory
import com.tabula.v3.data.intent.IntentVerdict
import com.tabula.v3.data.intent.InvalidatableTextAssist
import com.tabula.v3.data.intent.intentIdentityOf
import com.tabula.v3.data.intent.reviewCachePrefix
import kotlinx.coroutines.launch

/** All service changes and request lifetimes belong to the active scan. Never owns selections. */
internal class IntentReviewController(private val session: IntentScanSession) {
    private val preferences = session.preferences
    private val stores = IntentAssistService.entries.associateWith { it.keyStore(session.context) }
    private var permissionRevision by mutableIntStateOf(0)
    private val permissions = IntentReviewAccess(
        preferences.intentAssistService,
        { stores.getValue(it).hasKey() },
        preferences::hasPersistentIntentAssistPermission,
        changed = { permissionRevision++ }
    )
    // The permission state machine is also used by ordinary JVM tests. Observe it once here.
    private val access get() = permissions.also { permissionRevision }
    val service get() = access.service
    val provider get() = service.reviewCachePrefix()
    val enabled get() = access.enabled
    val detailed get() = access.detailed
    val acknowledged get() = access.acknowledged
    val persistent get() = preferences.hasPersistentIntentAssistPermission(service)

    private var assistant: InvalidatableTextAssist? = null
    var summary by mutableStateOf<IntentBatchProgress.ReviewingText?>(null)
    private var counts by mutableStateOf<Map<String, IntentReviewSessionStore.ReviewCounts>>(emptyMap())
    val currentCounts get() = counts[provider]
    var recovered by mutableStateOf<Map<String, IntentVerdict>>(emptyMap())

    // File reads happen only at initialization or after changing a credential.
    var configured by mutableStateOf(stores.mapValues { it.value.hasKey() })
        private set
    var descriptions by mutableStateOf(stores.mapValues { it.value.describeState() })
        private set

    private fun refreshKeys() {
        configured = stores.mapValues { it.value.hasKey() }
        descriptions = stores.mapValues { it.value.describeState() }
    }

    fun saveKey(target: IntentAssistService, key: String): String? {
        val saved = stores.getValue(target).write(key)
        refreshKeys()
        return when {
            !saved -> "Key 未能保存"
            target != service -> "${target.displayName} 的 Key 已保存"
            else -> null
        }
    }

    fun deleteKey(target: IntentAssistService) {
        stores.getValue(target).delete()
        preferences.setPersistentIntentAssistPermission(target, false)
        refreshKeys()
        if (target == service) session.resumeLocalAfterChange()
    }

    private fun ready() = !session.saving() && session.intentScopeIsCurrent(session.intentReviewSource)

    fun select(target: IntentAssistService): String? {
        if (session.saving() || !session.intentMediaReady() || !access.select(target)) return null
        preferences.intentAssistService = target
        session.reanalyzeCurrentBatch()
        return if (enabled) "已切换到 ${target.displayName}，使用已确认的长期授权"
        else "已切换到 ${target.displayName}，文字辅助已关闭"
    }

    fun setPersistent(target: IntentAssistService, allowed: Boolean) {
        if (target != service || session.saving() ||
            (allowed && (!ready() || !stores.getValue(target).hasKey()))
        ) return
        preferences.setPersistentIntentAssistPermission(target, allowed)
        if (allowed) access.acknowledge()
        access.toggle(allowed)
        if (!allowed) session.cancelIntentAnalysis()
        session.reanalyzeCurrentBatch()
    }

    fun acknowledge() = access.acknowledge()

    /** Returns whether the host should open the credential dialog. */
    fun toggle(enabled: Boolean): Boolean {
        if (!ready()) return false
        access.toggle(enabled)
        val missing = enabled && !stores.getValue(service).hasKey()
        session.reanalyzeCurrentBatch()
        return missing
    }

    fun detail(target: IntentAssistService, enabled: Boolean) {
        if (target != service || !ready() || (enabled && !stores.getValue(target).hasKey())) return
        access.detail(enabled)
        if (!enabled) session.cancelIntentAnalysis()
        session.reanalyzeCurrentBatch()
    }

    fun retry() {
        if (!ready() || !stores.getValue(service).hasKey()) return
        clearDetail()
        session.reanalyzeCurrentBatch(retryInterruptedReview = true)
    }

    fun clearDetail() = access.clearDetail()
    fun reset(restorePersistent: Boolean = false) = access.reset(restorePersistent)

    fun start(generation: Int, retry: Boolean): Pair<IntentReviewAccess.Request, InvalidatableTextAssist?> {
        val request = access.request(generation, retry)
        assistant = if (request.allowed) {
            request.service.createAssistant(session.context, session.runtime.generation)
        } else null
        return request to assistant
    }

    fun current(request: IntentReviewAccess.Request, source: Set<String>?): Boolean =
        session.canRunIntentHere() && session.intentScopeIsCurrent(source) &&
            access.current(request, session.runtime.generation.get())

    fun cancel() {
        assistant?.invalidate()
        assistant = null
        summary = null
    }

    fun restore(saved: IntentReviewSessionStore.Saved?) {
        counts = saved?.reviewCounts.orEmpty()
        recovered = saved?.completedReviews?.get(provider).orEmpty()
    }

    suspend fun refresh(
        source: Set<String>,
        requestProvider: String,
        generation: Int,
        nowMillis: Long
    ): Map<String, IntentReviewSessionStore.Review>? {
        val uncertainImages = session.localIntentChecks.values.filter {
            it.verdict.recommendation == IntentRecommendation.UNCERTAIN
        }.map { it.image }
        val records = session.runtime.store.readReviews(
            source, uncertainImages, IntentTesseractFactory.get(session.context).engineId, requestProvider, nowMillis
        )
        if (session.runtime.generation.get() != generation || !session.intentScopeIsCurrent(source) ||
            !session.canRunIntentHere() || requestProvider != provider
        ) return null
        counts = counts + (requestProvider to IntentReviewSessionStore.ReviewCounts(
            completed = records.values.count { it.verdict != null },
            unfinished = records.values.count { it.interrupted }
        ))
        return records
    }

    fun pause(fromHome: Boolean) {
        if (fromHome) {
            if (!session.intentOnHome || !session.activeHome()) return
            recovered = recovered + session.intentScan?.checked.orEmpty()
                .filter { it.verdict.assistantUsed && session.isCurrentHomeReviewPhoto(it.image) }
                .associate { intentIdentityOf(it) to it.verdict }
        } else if (!session.intentMediaReady() || session.saving()) return
        val stopped = summary
        session.cancelIntentAnalysis()
        session.restoreCurrentLocalChecks(keepLocalScan = true, preserveRecoveredReviews = fromHome)
        session.persistIntentReview()
        summary = stopped
        session.intentBatchProgress = IntentBatchProgress.Stopped
        val source = session.intentReviewSource ?: return
        val selectedProvider = provider
        val generation = session.runtime.generation.get()
        session.scope.launch { refresh(source, selectedProvider, generation, System.currentTimeMillis()) }
    }
}
