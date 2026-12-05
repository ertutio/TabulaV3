package com.tabula.v3.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

class IntentCardOrderTest {
    @Test
    fun laterCandidatesAppendWithoutMovingTheCurrentPhoto() {
        val order = IntentCardOrder(listOf("a", "b"), index = 1)
        val updated = order.update(setOf("a", "b", "c"), listOf("c", "a"))
        assertEquals(listOf("a", "b", "c"), updated.keys)
        assertEquals("b", updated.keys[updated.index])
    }

    @Test
    fun newPreferredPhotoComesBeforeUnseenUncertainWithoutMovingCurrent() {
        val order = IntentCardOrder(listOf("visited", "current", "uncertain"), index = 1)
        val updated = order.update(
            setOf("visited", "current", "uncertain", "recommended"),
            published = listOf("recommended", "uncertain"),
            preferred = listOf("recommended")
        )
        assertEquals(listOf("visited", "current", "recommended", "uncertain"), updated.keys)
        assertEquals("current", updated.keys[updated.index])
    }

    @Test
    fun unavailablePhotosAreDroppedAndTheCursorStaysInRange() {
        val order = IntentCardOrder(listOf("a", "b", "c"), index = 1)
        val withoutFirst = order.update(setOf("b", "c"), listOf("c"))
        assertEquals(listOf("b", "c"), withoutFirst.keys)
        assertEquals(0, withoutFirst.index)
        val withoutCurrent = order.update(setOf("c"), listOf("c"))
        assertEquals(listOf("c"), withoutCurrent.keys)
        assertEquals(0, withoutCurrent.index)
        assertEquals(IntentCardOrder(), order.update(emptySet(), emptyList()))
    }
}
