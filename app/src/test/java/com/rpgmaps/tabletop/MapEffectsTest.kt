package com.rpgmaps.tabletop

import com.rpgmaps.tabletop.data.MapEffects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapEffectsTest {

    private fun bundle(
        w: Int = 1447,
        h: Int = 1087,
        format: String = "rpgmaps-fx",
        version: Int = 1,
        effects: String = """[{"type":"fire","x":740,"y":168}]""",
    ) = """{"format":"$format","version":$version,"name":"Rm 02","map":{"w":$w,"h":$h},"effects":$effects}"""
        .toByteArray()

    private fun problem(check: MapEffects.Check): String =
        (check as? MapEffects.Check.Problem)?.message ?: error("expected a problem, got $check")

    @Test
    fun `a bundle for the same map is accepted`() {
        assertEquals(MapEffects.Check.Ok("Rm 02", 1), MapEffects.check(bundle(), 1447, 1087))
    }

    @Test
    fun `a bundle made on the full image fits its downscaled render`() {
        // Import shrinks big maps; effects are scaled, so only the shape matters.
        val check = MapEffects.check(bundle(w = 4096, h = 3072), 2048, 1536)
        assertTrue(check is MapEffects.Check.Ok)
    }

    @Test
    fun `a bundle for a differently shaped map is refused`() {
        assertTrue(problem(MapEffects.check(bundle(w = 1536, h = 1024), 1447, 1087)).contains("1536 × 1024"))
    }

    @Test
    fun `other files are refused with a plain message`() {
        assertTrue(problem(MapEffects.check("not json".toByteArray(), 100, 100)).contains(".mapfx"))
        assertTrue(problem(MapEffects.check("""{"a":1}""".toByteArray(), 100, 100)).contains(".mapfx"))
        assertTrue(problem(MapEffects.check(bundle(format = "other"), 1447, 1087)).contains(".mapfx"))
    }

    @Test
    fun `a newer format asks for a newer app`() {
        assertTrue(problem(MapEffects.check(bundle(version = 2), 1447, 1087)).contains("newer version"))
    }

    @Test
    fun `a bundle with no effects or no size is refused`() {
        assertTrue(problem(MapEffects.check(bundle(effects = "[]"), 1447, 1087)).contains("no effects"))
        assertTrue(problem(MapEffects.check(bundle(w = 0), 1447, 1087)).contains("size"))
    }
}
