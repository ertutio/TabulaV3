package com.tabula.v3

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StagedCleanupGlassEdgeDeviceTest {
    @Test
    fun actualPageSamplesActionTrayEdge() {
        val page = StagedCleanupPageFlowTest()
        page.setUp()
        try {
            page.glassEdgeEvidence()
        } finally {
            page.cleanUp()
        }
    }
}
