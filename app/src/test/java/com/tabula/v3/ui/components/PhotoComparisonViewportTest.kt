package com.tabula.v3.ui.components

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import org.junit.Assert.assertEquals
import org.junit.Test

class PhotoComparisonViewportTest {
    private val viewport = Size(400f, 400f)

    @Test
    fun `landscape and portrait share the same normalized center and fit-relative zoom`() {
        val state = PhotoComparisonViewport(focus = Offset(0.625f, 0.375f), zoom = 2f)
        val landscape = Size(400f, 300f)
        val portrait = Size(300f, 400f)

        assertEquals(Rect(-300f, -25f, 500f, 575f), state.frame(viewport, landscape))
        assertEquals(Rect(-175f, -100f, 425f, 700f), state.frame(viewport, portrait))
        assertEquals(Rect(-300f, -25f, 500f, 575f), state.frame(viewport, landscape))
    }

    @Test
    fun `drag on a letterboxed photo keeps focus on the axis that cannot move`() {
        val state = PhotoComparisonViewport(focus = Offset(0.5f, 0.55f), zoom = 1.25f)
        val panoramic = Size(400f, 100f)
        val portrait = Size(300f, 400f)

        assertEquals(Rect(-50f, 137.5f, 450f, 262.5f), state.frame(viewport, panoramic))
        val dragged = state.transform(viewport, panoramic, Offset(200f, 200f), Offset(-25f, 100f), 1f)
        assertEquals(Rect(-75f, 137.5f, 425f, 262.5f), dragged.frame(viewport, panoramic))
        assertEquals(Rect(12.5f, -75f, 387.5f, 425f), dragged.frame(viewport, portrait))
    }

    @Test
    fun `pinch keeps the point under a moving off-center gesture`() {
        val square = Size(800f, 800f)

        val zoomed = PhotoComparisonViewport().transform(
            viewport, square, Offset(300f, 100f), Offset(-20f, 10f), 2f
        )

        assertEquals(Rect(-320f, -90f, 480f, 710f), zoomed.frame(viewport, square))
    }

    @Test
    fun `zoom and pan stop at supported limits and reset to fit`() {
        val square = Size(800f, 800f)
        val center = Offset(200f, 200f)

        val zoomed = PhotoComparisonViewport().transform(viewport, square, center, Offset.Zero, 10f)
        val moved = zoomed.transform(viewport, square, center, Offset(2000f, -2000f), 1f)

        assertEquals(5f, moved.zoom, 0f)
        assertEquals(Rect(0f, -1600f, 2000f, 400f), moved.frame(viewport, square))
        assertEquals(PhotoComparisonViewport(), moved.transform(viewport, square, center, Offset.Zero, 0.1f))
    }
}
