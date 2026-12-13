package com.rpgmaps.tabletop

import com.rpgmaps.tabletop.data.SavedView
import com.rpgmaps.tabletop.display.protocol.DisplayJson
import com.rpgmaps.tabletop.ui.map.BrushSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrushSizeTest {

    @Test
    fun largestBrushIsAQuarterOfTheShorterSideAcross() {
        val r = BrushSize.radiusMapPx(1f, 1448, 1086)
        assertEquals(1086 * 0.25f / 2f, r, 0.01f)
    }

    @Test
    fun sizeFollowsTheMapNotItsResolution() {
        val small = BrushSize.radiusMapPx(0.5f, 1024, 768)
        val big = BrushSize.radiusMapPx(0.5f, 2048, 1536)
        assertEquals(small * 2f, big, 0.01f)
    }

    @Test
    fun mostOfTheSliderIsSmallBrushes() {
        val max = BrushSize.radiusMapPx(1f, 1448, 1086)
        // Halfway up the slider is still well under a third of the largest size.
        assertTrue(BrushSize.radiusMapPx(0.5f, 1448, 1086) < max / 3f)
        // And the bottom is smaller than the old minimum of 15 map pixels.
        assertTrue(BrushSize.radiusMapPx(0f, 1448, 1086) < 15f)
    }

    @Test
    fun outOfRangePositionsAreClamped() {
        assertEquals(BrushSize.radiusMapPx(1f, 800, 600), BrushSize.radiusMapPx(3f, 800, 600), 0f)
        assertEquals(BrushSize.radiusMapPx(0f, 800, 600), BrushSize.radiusMapPx(-1f, 800, 600), 0f)
    }

    @Test
    fun savedViewRoundTrips() {
        val v = SavedView(512.5f, 300f, 120f)
        val json = DisplayJson.encodeToString(SavedView.serializer(), v)
        assertEquals(v, DisplayJson.decodeFromString(SavedView.serializer(), json))
    }
}
