package com.tabula.v3.data.relay

import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.repository.mediaIdentityKey
import kotlinx.coroutines.CancellationException

/**
 * 分享待清 → 回收站的事务 seam（#85 审计）。
 *
 * 顺序至关重要（旧实现是反的，写失败会丢标记）：
 *   1. 先写回收站
 *   2. 读回确认目标照片**真的持久化**了
 *   3. 才移除待清标记
 *
 * 失败语义：
 * - 写回收站失败：标记**仍在**，用户能看到、可重试
 * - 写成功但移除标记失败：标记仍在，但回收站已按身份去重，重试
 *   不会重复写；界面如实提示"已进回收站，标记移除失败，可安全重试"
 * - 两步都成功：标记消失、照片在回收站
 *
 * 所有 IO 通过注入的函数完成，测试可精确在任一步注入失败。
 */
class RelayRecycleTransaction(
    private val recycleWrite: suspend (List<ImageFile>) -> Unit,
    private val recycleRead: suspend () -> List<ImageFile>,
    private val markRemove: (Set<RelayMark>) -> Unit,
    private val markRead: () -> ShareRelayStore.LoadResult
) {

    sealed interface Outcome {
        /** 两步都完成 */
        data object Done : Outcome

        /** 回收站写入失败，标记保留，可安全重试 */
        data class RecycleFailed(val reason: String) : Outcome

        /**
         * 回收站已持久化，但标记移除失败。
         * 因回收站按身份去重，重试只会再删标记、不会重复写入。
         */
        data class MarkRemovalFailed(val identityKey: String) : Outcome

        /** 读回没有目标照片：视为写失败，标记保留 */
        data object NotPersisted : Outcome
        data object SelectionChanged : Outcome
    }

    suspend fun execute(mark: RelayMark, image: ImageFile): Outcome =
        executeBatch(listOf(RelayReviewRules.ReviewRow(mark, image, isActionable = true)))

    /** A card review and a single list action use the same verified write, including retries. */
    suspend fun executeBatch(rows: List<RelayReviewRules.ReviewRow>): Outcome {
        val marks = rows.mapTo(linkedSetOf()) { it.mark }
        val images = rows.mapNotNull { it.image }
        val keys = images.mapTo(linkedSetOf()) { it.mediaIdentityKey() }
        if (rows.isEmpty() || keys.size != rows.size ||
            RelayReviewRules.confirmedRows(rows).size != rows.size
        ) return Outcome.RecycleFailed("Unconfirmed, repeated or mismatched photo")

        try {
            val current = (markRead() as? ShareRelayStore.LoadResult.Ok)?.marks?.toSet()
                ?: return Outcome.RecycleFailed("Unreadable share marks")
            if (!current.containsAll(marks)) return Outcome.SelectionChanged
            recycleWrite(images)
            val persisted = recycleRead().associateBy { it.mediaIdentityKey() }
            if (images.any { photo ->
                    val row = persisted[photo.mediaIdentityKey()]
                    row == null || row.uri != photo.uri || row.size != photo.size ||
                        row.dateModified != photo.dateModified
                }
            ) return Outcome.NotPersisted
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Outcome.RecycleFailed(e.message ?: "Recycle operation failed")
        }

        return try {
            markRemove(marks)
            val remaining = (markRead() as? ShareRelayStore.LoadResult.Ok)?.marks
                ?: return Outcome.MarkRemovalFailed(keys.first())
            val failed = remaining.firstOrNull { it in marks }
            if (failed == null) Outcome.Done else Outcome.MarkRemovalFailed(requireNotNull(failed.identityKey))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Outcome.MarkRemovalFailed(keys.first())
        }
    }

    /** 供 UI 如实提示用户。 */
    fun message(outcome: Outcome, added: Int = 1): String = when (outcome) {
        Outcome.Done -> if (added == 0) "所选照片已在回收站" else "$added 张照片已移入回收站，可在回收站恢复"
        Outcome.SelectionChanged -> "照片或分享记录已变化，请重新核对"
        is Outcome.RecycleFailed -> "未能移入回收站，标记已保留，可重试"
        Outcome.NotPersisted -> "回收站未能确认保存，标记已保留，可重试"
        is Outcome.MarkRemovalFailed ->
            "照片已在回收站，但标记未能确认移除；重试只移除标记，不会重复写入"
    }
}
