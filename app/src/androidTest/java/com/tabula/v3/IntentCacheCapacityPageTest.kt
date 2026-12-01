package com.tabula.v3

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IntentCacheCapacityPageTest {
    @Test
    fun measuresPairedCacheCapacities() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("intentCapacityOrder") || args.containsKey("intentCapacityCandidates"))
        val benchmark = IntentBatchPageBenchmark()
        try {
            benchmark.setUp()
            benchmark.measurePaired(
                order = args.getString("intentCapacityOrder"),
                candidateCount = args.getString("intentCapacityCandidates")?.toIntOrNull()
            ) { capacity -> MainActivity.intentVerdictCapacityForBenchmark = capacity }
        } finally {
            benchmark.cleanUp()
        }
    }
}
