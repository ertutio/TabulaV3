package com.tabula.v3.data.intent

/**
 * Scope of a text-only request. A retry is a single explicit action. It never grants later scans
 * permission to send text. Neither a service change nor an automatic resume inherits detail access.
 */
internal class IntentReviewAccess(
    initial: IntentAssistService,
    private val hasKey: (IntentAssistService) -> Boolean,
    private val persistent: (IntentAssistService) -> Boolean,
    private val changed: () -> Unit = {}
) {
    private val auth = IntentAssistAuthorization()
    private var revision = 0L
    var service = initial
        private set
    var detailed = false
        private set
    val enabled get() = auth.effective
    val acknowledged get() = auth.noticeAcknowledged

    fun acknowledge() {
        auth.acknowledgeNotice()
        changed()
    }

    fun reset(restorePersistent: Boolean = false) {
        detailed = false
        auth.onRebuild()
        if (restorePersistent) restorePermission()
        invalidate()
    }

    fun select(next: IntentAssistService): Boolean {
        if (!IntentAssistServiceSwitch.revokeForServiceChange(service, next, auth::onRebuild)) return false
        service = next
        detailed = false
        restorePermission()
        invalidate()
        return true
    }

    private fun restorePermission() {
        if (persistent(service) && hasKey(service)) {
            auth.acknowledgeNotice()
            auth.onUserToggle(true)
        }
    }

    fun toggle(enabled: Boolean) {
        detailed = false
        auth.onUserToggle(enabled)
        invalidate()
    }

    fun detail(enabled: Boolean) {
        detailed = enabled
        if (!enabled) auth.onUserToggle(false)
        invalidate()
    }

    fun clearDetail() {
        if (detailed) {
            detailed = false
            invalidate()
        }
    }

    private fun invalidate() {
        revision++
        changed()
    }

    internal data class Request(
        val service: IntentAssistService,
        val generation: Int,
        val revision: Long,
        val detailed: Boolean,
        val allowed: Boolean
    )

    fun request(generation: Int, retry: Boolean = false) = Request(
        service, generation, revision, detailed,
        allowed = (enabled || detailed || retry) && hasKey(service)
    )

    fun current(request: Request, generation: Int): Boolean =
        request.allowed && request.generation == generation && request.service == service &&
            request.revision == revision
}
