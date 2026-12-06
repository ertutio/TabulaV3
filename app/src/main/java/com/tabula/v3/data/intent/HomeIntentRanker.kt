package com.tabula.v3.data.intent

import com.tabula.v3.data.model.ImageFile

/** 从首页当前候选池中挑出有已验证意向结果的图片。 */
internal object HomeIntentRanker {
    fun rank(
        eligibleImages: List<ImageFile>,
        validatedCandidates: List<IntentCandidate>,
        limit: Int
    ): List<ImageFile> {
        if (limit <= 0 || eligibleImages.isEmpty() || validatedCandidates.isEmpty()) return emptyList()

        val eligibleByIdentity = eligibleImages.associateBy(IntentBatchBuilder::cleanupIdentity)
        val matching = validatedCandidates.mapNotNull { candidate ->
            val recommendation = candidate.verdict.recommendation
            if (recommendation != IntentRecommendation.RECOMMEND &&
                recommendation != IntentRecommendation.LOWER_PRIORITY
            ) return@mapNotNull null

            val image = eligibleByIdentity[IntentBatchBuilder.cleanupIdentity(candidate.image)]
                ?: return@mapNotNull null
            if (IntentCommitGuard.contentDigest(image) != IntentCommitGuard.contentDigest(candidate.image)) {
                return@mapNotNull null
            }
            candidate.copy(image = image)
        }

        return IntentBatchBuilder.assembleCandidates(matching, matching.size).ordered.asSequence()
            .map { it.image }
            .distinctBy(IntentBatchBuilder::cleanupIdentity)
            .take(limit)
            .toList()
    }
}
