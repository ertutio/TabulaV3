package com.tabula.v3.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ViewerDecodeDimensionTest {
    @Test fun noDecodeBeforeBothViewportDimensionsAreKnown() {
        assertNull(viewerDecodeDimension(0, 0, 8192, 1f))
        assertNull(viewerDecodeDimension(1080, 0, 8192, 1f))
        assertNull(viewerDecodeDimension(Int.MAX_VALUE, 1080, 8192, 1f))
    }

    @Test fun fullSizeRequestOnFirstLayoutAndCappedDestinationOnDoubleTap() {
        assertEquals(2400, viewerDecodeDimension(1080, 2400, 8192, 1f))
        assertEquals(4096, viewerDecodeDimension(2400, 1080, 8192, 3f))
        assertEquals(3600, viewerDecodeDimension(1080, 2400, 3600, 2f))
        assertEquals(3000, viewerDecodeDimension(1080, 2400, 0, 1.25f))
        assertEquals(640, viewerDecodeDimension(1080, 2400, 640, Float.NaN))
        assertEquals(1080, viewerDecodeDimension(720, 1080, 8192, .98f))
    }
}
