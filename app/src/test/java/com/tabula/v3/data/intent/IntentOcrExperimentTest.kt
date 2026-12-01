package com.tabula.v3.data.intent

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class IntentOcrExperimentTest {
    @Test fun reversesCompletionButPreservesInputOrderAndDiscardsALateReturnAfterCancel() = runTest {
        val completed = mutableListOf<Int>()
        val published = mutableListOf<Int>()
        val firstMayReturn = CompletableDeferred<Unit>()
        val ordered = launch {
            val (first, second) = orderedOcrPair(
                first = { firstMayReturn.await(); completed += 1; 1 },
                second = { completed += 2; 2 }
            )
            published += listOf(first, second)
        }
        runCurrent()
        assertEquals(listOf(2), completed)
        assertTrue(published.isEmpty())
        firstMayReturn.complete(Unit)
        ordered.join()
        assertEquals(listOf(2, 1), completed)
        assertEquals(listOf(1, 2), published)

        val nativeMayReturn = CompletableDeferred<Unit>()
        var lateNativeReturned = false
        var released = false
        var nextDispatched = false
        val lifetime = OcrRunLifetime { released = true }
        published.clear()
        val canceled = launch {
            lifetime.begin(coroutineContext.job)
            try {
                val (first, second) = orderedOcrPair(
                    first = {
                        withContext(NonCancellable) {
                            nativeMayReturn.await()
                            lateNativeReturned = true
                        }
                        1
                    },
                    second = { 2 }
                )
                published += listOf(first, second)
                nextDispatched = true
            } finally {
                lifetime.end()
            }
        }
        runCurrent()
        lifetime.close()
        runCurrent()
        assertFalse(released)
        assertTrue(published.isEmpty())
        nativeMayReturn.complete(Unit)
        canceled.cancelAndJoin()
        assertTrue(lateNativeReturned)
        assertTrue(released)
        assertTrue(published.isEmpty())
        assertFalse(nextDispatched)
    }
}
