package com.tabula.v3.data.intent

import android.net.Uri
import com.tabula.v3.data.intent.IntentRecommendation.KEEP
import com.tabula.v3.data.intent.IntentRecommendation.LOWER_PRIORITY
import com.tabula.v3.data.intent.IntentRecommendation.RECOMMEND
import com.tabula.v3.data.intent.IntentRecommendation.UNCERTAIN
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.ui.screens.IntentCardOrder
import com.tabula.v3.ui.screens.IntentCardPool
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class HomeIntentRankerTest {

    @Test
    fun sortsEligibleRecommendationsThenLowerPriorityAndDeduplicatesBeforeLimiting() {
        val deadline = photo(1)
        val ended = photo(2)
        val recent = photo(3)
        val higherId = photo(4)
        val otherVolume = photo(1, "ABCD-1234")
        val lower = photo(5)
        val candidates = listOf(
            check(lower, LOWER_PRIORITY, savedAt = 100, deadline = 1),
            check(recent, RECOMMEND, savedAt = 20),
            check(deadline, LOWER_PRIORITY, savedAt = 100),
            check(ended, RECOMMEND, savedAt = 10, expiry = ExpiryState.EXPIRED),
            check(deadline, RECOMMEND, savedAt = 5, deadline = 1),
            check(deadline, RECOMMEND, savedAt = 5, deadline = 1),
            check(otherVolume, RECOMMEND, savedAt = 4, deadline = 1),
            check(higherId, RECOMMEND, savedAt = 20),
            check(photo(6), RECOMMEND, savedAt = 21)
        )
        val eligible = listOf(lower, otherVolume, higherId, recent, ended, deadline)

        assertEquals(
            listOf(deadline, otherVolume, ended, higherId, recent, lower),
            HomeIntentRanker.rank(eligible, candidates, limit = 6)
        )
        assertEquals(
            listOf(deadline, otherVolume),
            HomeIntentRanker.rank(eligible, candidates, limit = 2)
        )
    }

    @Test
    fun usesCurrentRowsAndOmitsUncertainProtectedAndReplacedMedia() {
        val current = photo(1).copy(displayName = "renamed.png")
        val replaced = photo(2).copy(size = 4096L)
        val uncertain = photo(3)
        val protected = photo(4)
        val eligible = listOf(current, replaced, uncertain, protected, photo(5))
        val candidates = listOf(
            check(photo(1), LOWER_PRIORITY),
            check(photo(2), RECOMMEND),
            check(uncertain, UNCERTAIN),
            check(protected, KEEP),
            check(photo(5, "ABCD-1234"), RECOMMEND)
        )

        assertEquals(listOf(current), HomeIntentRanker.rank(eligible, candidates, limit = 10))
        assertEquals(emptyList<ImageFile>(), HomeIntentRanker.rank(eligible, candidates, limit = 0))
    }

    @Test
    fun changingOnlyInsertionTimeRequiresFreshEvidenceBeforeHomeCanPromoteAPhoto() {
        val before = photo(4).copy(dateAdded = 1000)
        val after = before.copy(dateAdded = 2000)
        val live = photo(3)
        val old = listOf(check(before, RECOMMEND), check(live, RECOMMEND))
        assertEquals(listOf(live), HomeIntentRanker.rank(listOf(after, live), old, limit = 10))
    }

    @Test
    fun threeSurfacesUseTheSameOrderAcrossVolumesAndProtectOldCachedCoupons() {
        val valid = check(photo(31), LOWER_PRIORITY, expiry = ExpiryState.STILL_VALID)
        val coupon = valid.copy(verdict = valid.verdict.copy(category = IntentCategory.EXPIRED_COUPON))
        val checks = (1L..12L).map { check(photo(it), RECOMMEND, savedAt = it) } +
            check(photo(1, "USB"), RECOMMEND, savedAt = 1) +
            check(photo(30), RECOMMEND, deadline = 3) + check(photo(14), LOWER_PRIORITY) + coupon
        val library = checks.map { it.image }
        val home = HomeIntentRanker.rank(library, checks.reversed(), limit = 20)
        val batch = IntentBatchBuilder.assembleCandidates(checks, 10)
        val pool = IntentCardPool(checks)
        val cards = pool.publish(IntentCardOrder(), null).keys.map { pool.byKey.getValue(it).image }
        assertEquals(15, home.size)
        assertEquals(30L, cards.first().id)
        assertEquals(home, cards)
        assertEquals(cards.take(10), batch.ordered.map { it.image })
        assertEquals(KEEP, batch.excluded.single().verdict.recommendation)
        assertEquals(KEEP, IntentBatchBuilder.applyAssist(coupon.verdict,
            AssistSuggestion(LOWER_PRIORITY, "旧图")).recommendation)
    }

    @Test
    fun newRankingOnlyChangesUnseenCardsAndRemovesUnavailableOrNowProtectedOnes() {
        val first = check(photo(1), UNCERTAIN)
        val second = check(photo(2), UNCERTAIN)
        val fresh = check(photo(3), RECOMMEND)
        val pool = IntentCardPool(listOf(first, second, fresh))
        val current = IntentCardOrder(listOf("external_primary|1", "external_primary|2"), 1)
        val ranked = pool.publish(current, null)
        assertEquals(current.keys + "external_primary|3", ranked.keys)
        assertEquals(1, ranked.index)
        val back = ranked.moveTo(0)
        assertEquals(ranked.keys, pool.publish(back, null).keys)
        val after = IntentCardPool(listOf(second, fresh, check(second.image, KEEP))).publish(ranked, null)
        assertEquals(listOf("external_primary|3"), after.keys)
        assertEquals(0, after.index)
        assertEquals("external_primary|2", pool.publish(IntentCardOrder(), "external_primary|2")
            .let { it.keys[it.index] })
    }

    private fun check(
        image: ImageFile,
        recommendation: IntentRecommendation,
        savedAt: Long = 0L,
        deadline: Long? = null,
        expiry: ExpiryState = if (deadline == null) ExpiryState.UNKNOWN else ExpiryState.EXPIRED
    ) = IntentCandidate(
        image = image,
        verdict = IntentVerdict(
            category = IntentCategory.UNCERTAIN,
            recommendation = recommendation,
            reason = "test",
            expiry = expiry,
            deadlineMillis = deadline
        ),
        savedAtMillis = savedAt
    )

    private fun photo(id: Long, volume: String = "external_primary") = ImageFile(
        id = id,
        uri = Uri.parse("content://media/$volume/images/media/$id"),
        displayName = "$id.png",
        dateModified = 1000L,
        size = 1024L,
        width = 720,
        height = 1280,
        bucketDisplayName = "Screenshots",
        volumeName = volume
    )
}
