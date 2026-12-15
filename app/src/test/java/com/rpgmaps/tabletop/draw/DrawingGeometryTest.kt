package com.rpgmaps.tabletop.draw

import com.rpgmaps.tabletop.display.protocol.DrawKind
import com.rpgmaps.tabletop.display.protocol.Drawing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawingGeometryTest {

    private fun drawing(kind: DrawKind, vararg pts: Float, width: Float = 4f) =
        Drawing(1, kind, "#FFFFFFFF", width, pts.toList())

    @Test
    fun `the eraser catches a line near it and misses one far away`() {
        val line = drawing(DrawKind.PEN, 0f, 0f, 100f, 0f)
        assertTrue(line.isHit(50f, 5f, tolerance = 4f))   // 5 <= 4 + width/2
        assertFalse(line.isHit(50f, 7f, tolerance = 4f))
        assertTrue("past the end, within reach of the cap", line.isHit(103f, 0f, tolerance = 2f))
    }

    @Test
    fun `a pen dot can be erased`() {
        assertTrue(drawing(DrawKind.PEN, 10f, 10f).isHit(12f, 10f, tolerance = 1f))
    }

    @Test
    fun `shapes are hit on their outline, not inside`() {
        val rect = drawing(DrawKind.RECT, 0f, 0f, 100f, 60f)
        assertTrue(rect.isHit(100f, 30f, tolerance = 1f))
        assertFalse(rect.isHit(50f, 30f, tolerance = 1f))

        val oval = drawing(DrawKind.OVAL, 0f, 0f, 100f, 60f)
        assertTrue(oval.isHit(50f, 0f, tolerance = 1f))   // top of the ellipse
        assertTrue(oval.isHit(100f, 30f, tolerance = 1f)) // right of the ellipse
        assertFalse(oval.isHit(50f, 30f, tolerance = 1f))
        assertFalse("the box corner is outside the ellipse", oval.isHit(0f, 0f, tolerance = 1f))
    }

    @Test
    fun `an arrow can be erased by its head`() {
        val arrow = drawing(DrawKind.ARROW, 0f, 0f, 200f, 0f, width = 5f)
        val head = arrowHead(0f, 0f, 200f, 0f, 5f)!!
        assertTrue(arrow.isHit(head[0], head[1], tolerance = 0.5f))
    }

    @Test
    fun `the arrowhead scales with width but never outgrows the shaft`() {
        val head = arrowHead(0f, 0f, 200f, 0f, width = 5f)!!
        // 4x width back from the tip, splayed 28 degrees either side.
        assertEquals(200f - 20f * kotlin.math.cos(Math.toRadians(28.0)).toFloat(), head[0], 0.01f)
        assertEquals(head[1], -head[3], 0.01f)

        val stubby = arrowHead(0f, 0f, 10f, 0f, width = 10f)!!
        val length = kotlin.math.hypot(stubby[0] - 10f, stubby[1])
        assertEquals("half the shaft at most", 5f, length, 0.01f)
    }

    @Test
    fun `a zero length arrow has no head`() {
        assertNull(arrowHead(3f, 3f, 3f, 3f, 5f))
        assertNotNull(arrowHead(3f, 3f, 4f, 3f, 5f))
    }

    // --- select, move, resize --------------------------------------------

    @Test
    fun `bounds cover every point of a pen line`() {
        val line = drawing(DrawKind.PEN, 10f, 50f, 40f, 20f, 25f, 80f)
        assertEquals(DrawingBounds(10f, 20f, 40f, 80f), line.bounds())
    }

    @Test
    fun `a corner of the frame grips that corner and the inside grips the body`() {
        // Frame is the box grown by width/2 (2) + pad (8): -10..110 by -10..60.
        val rect = drawing(DrawKind.RECT, 0f, 0f, 100f, 50f)
        assertEquals(Grip.TOP_LEFT, rect.gripAt(-8f, -9f, pad = 8f, reach = 5f))
        assertEquals(Grip.BOTTOM_RIGHT, rect.gripAt(112f, 61f, pad = 8f, reach = 5f))
        assertEquals(Grip.MOVE, rect.gripAt(50f, 25f, pad = 8f, reach = 5f))
        assertNull(rect.gripAt(300f, 25f, pad = 8f, reach = 5f))
    }

    @Test
    fun `moving shifts every point`() {
        val arrow = drawing(DrawKind.ARROW, 0f, 0f, 10f, 20f)
        assertEquals(listOf(5f, -3f, 15f, 17f), arrow.dragged(Grip.MOVE, 5f, -3f, 1f).pts)
    }

    @Test
    fun `a corner scales about the opposite corner`() {
        val pen = drawing(DrawKind.PEN, 0f, 0f, 50f, 25f, 100f, 50f)
        // Bottom-right dragged out to (200, 150): twice as wide, three times as tall.
        val bigger = pen.dragged(Grip.BOTTOM_RIGHT, 100f, 100f, 1f)
        assertEquals(listOf(0f, 0f, 100f, 75f, 200f, 150f), bigger.pts)
        // Top-left dragged in by (50, 25): the bottom-right corner stays put.
        val smaller = pen.dragged(Grip.TOP_LEFT, 50f, 25f, 1f)
        assertEquals(listOf(50f, 25f, 75f, 37.5f, 100f, 50f), smaller.pts)
        assertEquals(4f, smaller.width)
    }

    @Test
    fun `a resize cannot squash a shape below the minimum, and can mirror it`() {
        val rect = drawing(DrawKind.RECT, 0f, 0f, 100f, 100f)
        val squashed = rect.dragged(Grip.BOTTOM_RIGHT, -100f, 0f, minSize = 10f)
        assertEquals(10f, squashed.bounds()!!.width, 0.001f)
        val mirrored = rect.dragged(Grip.BOTTOM_RIGHT, -150f, 0f, minSize = 10f)
        assertEquals(DrawingBounds(-50f, 0f, 0f, 100f), mirrored.bounds())
    }

    @Test
    fun `a level arrow stretches along its length and is not stretched across it`() {
        val arrow = drawing(DrawKind.ARROW, 0f, 10f, 100f, 10f)
        assertEquals(listOf(0f, 10f, 150f, 10f), arrow.dragged(Grip.BOTTOM_RIGHT, 50f, 40f, 1f).pts)
    }
}
