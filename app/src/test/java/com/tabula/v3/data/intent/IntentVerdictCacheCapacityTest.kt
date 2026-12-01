package com.tabula.v3.data.intent

import com.tabula.v3.data.model.ImageFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class IntentVerdictCacheCapacityTest {
    private val fixture = IntentVerdictCacheReopenFixture(
        metricsPrefix = "intent-cache-capacity",
        fixedWriteOrder = true
    )
    private val capacities = listOf(400, 800, 1_200)

    @Before
    fun setUp() = fixture.setUp()

    @Test
    fun sameThousandPhotosReopenedThreeTimes() = runBlocking {
        assertEquals(1_200, IntentVerdictCache.MAX_ENTRIES)
        val images = (0 until 1_000).map { fixture.photo(200_000L + it) }
        val expectedWarmMisses = listOf(600, 200, 0)
        capacities.zip(expectedWarmMisses).forEach { (capacity, expected) ->
            val env = fixture.Env("capacity_same_$capacity", capacity = capacity)
            val first = env.audit("1000-cold", images)
            assertEquals(1_000, first.coldMisses)
            assertEquals(minOf(1_000, capacity), first.retainedAfter.size)
            (1..3).forEach { round ->
                val warm = env.audit("1000-warm-$round", images)
                assertEquals(expected, warm.misses)
                assertEquals(expected, warm.capacityMisses)
            }
        }
    }

    @Test
    fun alternatingOverlappingSources() = runBlocking {
        val a = (0 until 300).map { fixture.photo(400_000L + it) }
        val b = a.drop(100) + (0 until 200).map { fixture.photo(450_000L + it) }
        measureSwitches("union-500", a, b, overlap = 200, firstReturnMisses = listOf(100, 0, 0))

        val largeA = (0 until 700).map { fixture.photo(800_000L + it) }
        val largeB = largeA.drop(400) + (0 until 500).map { fixture.photo(850_000L + it) }
        measureSwitches("union-1200", largeA, largeB, overlap = 300, firstReturnMisses = listOf(700, 400, 0))
    }

    private suspend fun measureSwitches(
        label: String,
        a: List<ImageFile>,
        b: List<ImageFile>,
        overlap: Int,
        firstReturnMisses: List<Int>
    ) {
        capacities.zip(firstReturnMisses).forEach { (capacity, expectedReturn) ->
            val env = fixture.Env("capacity_${label}_$capacity", capacity = capacity)
            val a1 = env.audit("$label-A1", a)
            val b1 = env.audit("$label-B1", b)
            assertEquals(a.size, a1.coldMisses)
            assertEquals(overlap, b1.hits)
            assertEquals(b.size - overlap, b1.coldMisses)

            val a2 = env.audit("$label-A2", a)
            val b2 = env.audit("$label-B2", b)
            val a3 = env.audit("$label-A3", a)
            assertEquals(expectedReturn, a2.misses)
            listOf(a2, b2, a3).forEach { switched ->
                assertEquals(switched.misses, switched.capacityMisses)
                if (a.size + b.size - overlap <= capacity) assertEquals(0, switched.misses)
            }
        }
    }

    @Test
    fun oneContentEditStillRequiresRecognitionAtEveryCapacity() = runBlocking {
        val images = (0 until 10).map { fixture.photo(900_000L + it) }
        val edited = images.toMutableList()
        edited[0] = fixture.photo(900_000L, sizeDelta = 1)
        capacities.forEach { capacity ->
            val env = fixture.Env("capacity_edit_$capacity", capacity = capacity)
            assertEquals(10, env.audit("edit-before", images).coldMisses)
            val reopened = env.audit("edit-after", edited)
            assertEquals(9, reopened.hits)
            assertEquals(1, reopened.staleMisses)
            assertEquals(0, reopened.capacityMisses)
            assertEquals(0, reopened.evictedNow.size)
        }
    }
}
