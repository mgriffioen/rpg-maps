package com.rpgmaps.tabletop

import com.rpgmaps.tabletop.ui.map.TvFit
import org.junit.Assert.assertEquals
import org.junit.Test

class TvFitTest {
    private val tv = 16f / 9f

    @Test
    fun wideMapFillsTheTvExactly() {
        // 1931 x 1086 is 16:9: the TV shows the full height, and so the full width.
        val halfH = TvFit.halfH(1931, 1086, tv)
        assertEquals(543f, halfH, 0.6f)
        assertEquals(1931f, 2 * halfH * tv, 2f)
    }

    @Test
    fun narrowerMapFitsTheHeight() {
        assertEquals(543f, TvFit.halfH(1448, 1086, tv), 0.01f)
    }

    @Test
    fun widerMapFitsTheWidth() {
        // 2:1 map: fitting the height would cut the sides off.
        val halfH = TvFit.halfH(2000, 1000, tv)
        assertEquals(2000f, 2 * halfH * tv, 0.5f)
    }

    @Test
    fun turnedTvUsesItsSideways() {
        // A quarter-turned TV shows 9 across per 16 down: a 4:3 map then fits its width.
        val halfH = TvFit.halfH(1448, 1086, 9f / 16f)
        assertEquals(1448f, 2 * halfH * (9f / 16f), 0.5f)
    }
}
