package com.tabula.v3.data.repository

import android.content.Context
import android.net.Uri
import com.tabula.v3.data.balance.SourceBalanceRules
import com.tabula.v3.data.cache.ImageHashCache
import com.tabula.v3.data.model.ImageFile
import com.tabula.v3.data.preferences.AppPreferences
import com.tabula.v3.data.preferences.RecommendMode
import com.tabula.v3.data.preferences.WalkSamplingStrategy
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RecommendationAcceptanceTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val prefs get() = AppPreferences(context)
    private val pickRecords get() = context.getSharedPreferences("tabula_pick_timestamps", Context.MODE_PRIVATE)
    private val groupRecords get() = context.getSharedPreferences("tabula_similar_groups", Context.MODE_PRIVATE)

    @Test fun rejectedRandomBatchKeepsCooldownAndIntentForTheAcceptedRetry() = runBlocking {
        prefs.recommendMode = RecommendMode.RANDOM_WALK
        prefs.walkSamplingStrategy = WalkSamplingStrategy.UNIFORM
        val engine = RecommendationEngine(context)
        val intended = listOf(photo(1, folder = "Screenshots"), photo(2, folder = "Screenshots"))
        val previouslyPicked = photo(3)
        val pool = intended + listOf(previouslyPicked, photo(4), photo(5), photo(6))
        prefs.recordImagesPickedByIdentity(listOf(previouslyPicked.mediaIdentityKey()))
        engine.acceptRoundIntent(SourceBalanceRules.sourceKeyOf(intended.first()))
        val before = pickRecords.all
        val oldIndex = prefs.getPickCooldownIndex()
        val intent = engine.roundIntent
        val callerThread = Thread.currentThread()
        var checks = 0

        expectCancellation("stale random batch") {
            engine.getRecommendedBatchWithGroup(pool, 2, checkCurrent = {
                checks++
                assertEquals(callerThread, Thread.currentThread())
                assertEquals(before, pickRecords.all)
                assertEquals(intent, engine.roundIntent)
                throw CancellationException("stale random batch")
            })
        }
        assertEquals(1, checks)
        assertEquals(before, pickRecords.all)
        assertEquals(intent, engine.roundIntent)

        val retry = engine.getRecommendedBatchWithGroup(pool, 2, checkCurrent = {
            checks++
            assertEquals(callerThread, Thread.currentThread())
            assertEquals(before, pickRecords.all)
            assertEquals(intent, engine.roundIntent)
        })
        assertEquals(2, checks)
        assertEquals(intended.toSet(), retry.images.toSet())
        assertFalse(engine.roundIntent.isActive)
        val after = prefs.getPickCooldownIndex()
        assertEquals(oldIndex.byIdentityKey[previouslyPicked.mediaIdentityKey()],
            after.byIdentityKey[previouslyPicked.mediaIdentityKey()])
        assertEquals(intended.map { it.mediaIdentityKey() }.toSet(),
            after.byIdentityKey.keys - oldIndex.byIdentityKey.keys)
        assertEquals(oldIndex.byLegacyBareId, after.byLegacyBareId)
    }

    @Test fun rejectedSmallPoolDoesNotClearOldCooldownOrMigrateLegacyRecords() = runBlocking {
        prefs.recommendMode = RecommendMode.RANDOM_WALK
        val engine = RecommendationEngine(context)
        val unique = photo(42)
        val duplicateA = photo(43)
        val duplicateB = photo(43, volume = "ABCD-1234")
        val stored = photo(99)
        seedLegacy(unique.id)
        seedLegacy(duplicateA.id)
        prefs.recordImagesPickedByIdentity(listOf(stored.mediaIdentityKey()))
        val before = pickRecords.all

        expectCancellation("stale small pool") {
            engine.getRecommendedBatchWithGroup(listOf(unique, duplicateA), 5,
                identityCandidates = listOf(unique, duplicateA, duplicateB),
                checkCurrent = { throw CancellationException("stale small pool") })
        }
        assertEquals(before, pickRecords.all)
        val rejected = prefs.getPickCooldownIndex()
        assertEquals(setOf(unique.id, duplicateA.id), rejected.byLegacyBareId.keys)
        assertEquals(setOf(stored.mediaIdentityKey()), rejected.byIdentityKey.keys)

        // A later accepted, non-small pool may migrate only the uniquely resolvable ID.
        val expanded = listOf(unique, duplicateA, duplicateB, photo(70), photo(71), photo(72))
        val accepted = engine.getRecommendedBatchWithGroup(expanded, 2)
        assertEquals(2, accepted.images.size)
        assertTrue(accepted.images.all { it.id in 70L..72L })
        val migrated = prefs.getPickCooldownIndex()
        assertEquals(setOf(duplicateA.id), migrated.byLegacyBareId.keys)
        assertEquals(rejected.byLegacyBareId[unique.id], migrated.byIdentityKey[unique.mediaIdentityKey()])
        assertEquals(rejected.byIdentityKey[stored.mediaIdentityKey()], migrated.byIdentityKey[stored.mediaIdentityKey()])
        assertFalse(duplicateA.mediaIdentityKey() in migrated.byIdentityKey)
        assertFalse(duplicateB.mediaIdentityKey() in migrated.byIdentityKey)
    }

    @Test fun acceptedPartialLibraryKeepsUniqueVisibleLegacyRecordAndCoolsNewPicks() = runBlocking {
        prefs.recommendMode = RecommendMode.RANDOM_WALK
        val engine = RecommendationEngine(context)
        val visibleLegacy = photo(42)
        val available = listOf(photo(60), photo(61), photo(62))
        val visibleLibrary = listOf(visibleLegacy) + available
        seedLegacy(visibleLegacy.id)
        val oldIndex = prefs.getPickCooldownIndex()

        val result = engine.getRecommendedBatchWithGroup(
            visibleLibrary, 2, identityCandidates = visibleLibrary, canMigrateLegacy = { false }
        )

        val newKeys = result.images.map { it.mediaIdentityKey() }.toSet()
        assertEquals(2, newKeys.size)
        assertTrue(result.images.all { it in available })
        val current = prefs.getPickCooldownIndex()
        assertEquals(oldIndex.byLegacyBareId, current.byLegacyBareId)
        assertEquals(newKeys, current.byIdentityKey.keys)
        assertFalse(visibleLegacy.mediaIdentityKey() in current.byIdentityKey)
    }

    @Test fun acceptedBatchUsesCurrentFullIdentityPoolToDecideLegacyMigration() = runBlocking {
        prefs.recommendMode = RecommendMode.RANDOM_WALK
        val engine = RecommendationEngine(context)
        val original = photo(42)
        val otherVolume = photo(42, volume = "ABCD-1234")
        val available = (60L..64L).map { photo(it) }
        val candidates = listOf(original) + available
        seedLegacy(original.id)
        val before = prefs.getPickCooldownIndex()
        var currentIdentityPool = candidates
        val capturedIdentityPool = currentIdentityPool
        var accepted = false

        val first = engine.getRecommendedBatchWithGroup(
            candidates, 1, identityCandidates = capturedIdentityPool,
            canMigrateLegacy = { currentIdentityPool === capturedIdentityPool },
            checkCurrent = {
                // An extra row outside the recommendation candidates changes the FULL identity pool,
                // while checks on the recommended rows can still accept the proposal.
                currentIdentityPool = capturedIdentityPool + otherVolume
                accepted = true
            }
        ).images.single()
        assertTrue(accepted && first in available)
        val afterRefresh = prefs.getPickCooldownIndex()
        assertEquals(before.byLegacyBareId, afterRefresh.byLegacyBareId)
        assertEquals(setOf(first.mediaIdentityKey()), afterRefresh.byIdentityKey.keys)

        val second = engine.getRecommendedBatchWithGroup(
            candidates, 1, identityCandidates = currentIdentityPool, canMigrateLegacy = { true }
        ).images.single()
        assertTrue(second in available && second != first)
        val ambiguous = prefs.getPickCooldownIndex()
        assertEquals(before.byLegacyBareId, ambiguous.byLegacyBareId)
        assertEquals(setOf(first.mediaIdentityKey(), second.mediaIdentityKey()), ambiguous.byIdentityKey.keys)

        currentIdentityPool = candidates
        val third = engine.getRecommendedBatchWithGroup(
            candidates, 1, identityCandidates = currentIdentityPool, canMigrateLegacy = { true }
        ).images.single()
        assertTrue(third in available && third != first && third != second)
        val unique = prefs.getPickCooldownIndex()
        assertTrue(unique.byLegacyBareId.isEmpty())
        assertEquals(before.byLegacyBareId[original.id], unique.byIdentityKey[original.mediaIdentityKey()])
        assertFalse(otherVolume.mediaIdentityKey() in unique.byIdentityKey)
        assertEquals(ambiguous.byIdentityKey.keys + third.mediaIdentityKey() + original.mediaIdentityKey(),
            unique.byIdentityKey.keys)
    }

    @Test fun acceptedNarrowSmallPoolKeepsExistingCooldownAndStillReturnsFreshPhoto() = runBlocking {
        prefs.recommendMode = RecommendMode.RANDOM_WALK
        val engine = RecommendationEngine(context)
        val visibleLegacy = photo(42)
        val visiblePicked = photo(43)
        val hiddenPicked = photo(43, volume = "ABCD-1234")
        val fresh = photo(44)
        val visibleLibrary = listOf(visibleLegacy, visiblePicked, fresh)
        seedLegacy(visibleLegacy.id)
        prefs.recordImagesPickedByIdentity(listOf(visiblePicked, hiddenPicked).map { it.mediaIdentityKey() })
        val before = prefs.getPickCooldownIndex()

        val result = engine.getRecommendedBatchWithGroup(
            visibleLibrary, 5, identityCandidates = visibleLibrary, canMigrateLegacy = { false }
        )

        assertEquals(fresh, result.images.first())
        assertEquals(visibleLibrary.toSet(), result.images.toSet())
        val after = prefs.getPickCooldownIndex()
        assertEquals(before.byLegacyBareId, after.byLegacyBareId)
        assertEquals(before.byIdentityKey, after.byIdentityKey - fresh.mediaIdentityKey())
        assertTrue(fresh.mediaIdentityKey() in after.byIdentityKey)
    }

    @Test fun rejectedSimilarGroupRemainsAvailableUntilAccepted() = runBlocking {
        prefs.recommendMode = RecommendMode.SIMILAR
        val engine = RecommendationEngine(context)
        val members = listOf(photo(10), photo(11))
        val group = SimilarGroup(members, members.first().dateModified, members.last().dateModified)
        val cache = RecommendationEngine::class.java.getDeclaredField("similarGroupsCache")
            .apply { isAccessible = true }.get(engine) as SimilarGroupsCache
        cache.store(listOf(group), members, System.currentTimeMillis())
        val oldGroups = groupRecords.all
        val oldPicks = pickRecords.all
        var checks = 0

        expectCancellation("stale similar group") {
            engine.getRecommendedBatchWithGroup(members, 2, checkCurrent = {
                checks++
                assertEquals(oldGroups, groupRecords.all)
                throw CancellationException("stale similar group")
            })
        }
        assertEquals(1, checks)
        assertEquals(oldGroups, groupRecords.all)
        assertEquals(oldPicks, pickRecords.all)
        assertEquals(group, engine.getNextSimilarGroup(members))

        val retry = engine.getRecommendedBatchWithGroup(members, 2, checkCurrent = {
            checks++
            assertEquals(oldGroups, groupRecords.all)
        })
        assertEquals(2, checks)
        assertEquals(group, retry.group)
        assertEquals(members, retry.images)
        assertTrue(prefs.isSimilarGroupInCooldown(group.id))
        assertEquals(oldPicks, pickRecords.all)
    }

    @Test fun cancelledSimilarProviderReadDoesNotFallBackOrConsumeIntent() = runBlocking {
        prefs.recommendMode = RecommendMode.SIMILAR
        ImageHashCache.getInstance(context).clearAll()
        val engine = RecommendationEngine(context)
        val members = listOf(photo(20), photo(21))
        engine.acceptRoundIntent(SourceBalanceRules.sourceKeyOf(members.first()))
        val oldIntent = engine.roundIntent
        val oldGroups = groupRecords.all
        val oldPicks = pickRecords.all
        val reads = AtomicInteger()
        val resolver = shadowOf(context.contentResolver)
        members.forEach { photo ->
            resolver.registerInputStreamSupplier(photo.uri, Supplier {
                reads.incrementAndGet()
                throw CancellationException("synthetic provider cancelled during similarity")
            })
        }

        expectCancellation("synthetic provider cancelled during similarity") {
            engine.getRecommendedBatchWithGroup(members, 1, checkCurrent = {
                fail("A cancelled similarity query must not reach result acceptance")
            })
        }
        assertTrue(reads.get() > 0)
        assertEquals(oldIntent, engine.roundIntent)
        assertEquals(oldPicks, pickRecords.all)
        assertEquals(oldGroups, groupRecords.all)
        assertNotNull(engine.consumeRoundIntent())
    }

    private suspend fun expectCancellation(message: String, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected cancellation: $message")
        } catch (error: CancellationException) {
            assertEquals(message, error.message)
        }
    }

    private fun seedLegacy(id: Long) {
        check(pickRecords.edit().putLong("time_$id", System.currentTimeMillis())
            .putInt("days_$id", 24).commit())
    }

    private fun photo(id: Long, folder: String = "Camera", volume: String = "external_primary") = ImageFile(
        id = id,
        uri = Uri.parse("content://media/$volume/images/media/$id"),
        displayName = "photo_$id.jpg",
        dateModified = 1_700_000_000_000L + id,
        size = 4_096L,
        width = 64,
        height = 64,
        bucketDisplayName = folder,
        volumeName = volume,
        relativePath = "DCIM/$folder/"
    )
}
