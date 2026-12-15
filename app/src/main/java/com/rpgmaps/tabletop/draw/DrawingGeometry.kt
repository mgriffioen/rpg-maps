package com.rpgmaps.tabletop.draw

import com.rpgmaps.tabletop.display.protocol.ARROW_HEAD_HALF_ANGLE_DEG
import com.rpgmaps.tabletop.display.protocol.ARROW_HEAD_LENGTH_FACTOR
import com.rpgmaps.tabletop.display.protocol.ARROW_HEAD_MAX_FRACTION
import com.rpgmaps.tabletop.display.protocol.DrawKind
import com.rpgmaps.tabletop.display.protocol.Drawing
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * The two barb ends of an arrowhead, as `x0, y0, x1, y1`, for an arrow from
 * ([tailX], [tailY]) to ([tipX], [tipY]). Null for a zero-length arrow, which
 * has no direction to point in.
 *
 * `arrowHead` in receiver/index.html does the same sum, and must: the DM and
 * the table should see the same arrow.
 */
fun arrowHead(tailX: Float, tailY: Float, tipX: Float, tipY: Float, width: Float): FloatArray? {
    val length = hypot(tipX - tailX, tipY - tailY)
    if (length < 0.001f) return null
    val head = minOf(width * ARROW_HEAD_LENGTH_FACTOR, length * ARROW_HEAD_MAX_FRACTION)
    // Pointing back along the shaft, from the tip towards the tail.
    val back = atan2(tailY - tipY, tailX - tipX)
    val spread = ARROW_HEAD_HALF_ANGLE_DEG * PI.toFloat() / 180f
    return floatArrayOf(
        tipX + head * cos(back + spread), tipY + head * sin(back + spread),
        tipX + head * cos(back - spread), tipY + head * sin(back - spread),
    )
}

/**
 * True when ([x], [y]) lies within [tolerance] map pixels of the drawn line --
 * the edge, not the inside, since nothing here is filled. Used by the eraser.
 */
fun Drawing.isHit(x: Float, y: Float, tolerance: Float): Boolean {
    val reach = tolerance + width / 2f
    return outline().any { line -> polylineDistance(line, x, y) <= reach }
}

/**
 * The drawing as polylines of `x, y` pairs. Ovals are approximated closely
 * enough for hit testing; rendering uses the real curve.
 */
internal fun Drawing.outline(): List<FloatArray> {
    val p = pts
    return when (kind) {
        DrawKind.PEN -> if (p.size >= 2) listOf(p.toFloatArray()) else emptyList()
        DrawKind.RECT -> {
            if (p.size < 4) return emptyList()
            listOf(floatArrayOf(p[0], p[1], p[2], p[1], p[2], p[3], p[0], p[3], p[0], p[1]))
        }
        DrawKind.OVAL -> {
            if (p.size < 4) return emptyList()
            val cx = (p[0] + p[2]) / 2f
            val cy = (p[1] + p[3]) / 2f
            val rx = abs(p[2] - p[0]) / 2f
            val ry = abs(p[3] - p[1]) / 2f
            val line = FloatArray((OVAL_SEGMENTS + 1) * 2)
            for (i in 0..OVAL_SEGMENTS) {
                val a = 2f * PI.toFloat() * i / OVAL_SEGMENTS
                line[i * 2] = cx + rx * cos(a)
                line[i * 2 + 1] = cy + ry * sin(a)
            }
            listOf(line)
        }
        DrawKind.ARROW -> {
            if (p.size < 4) return emptyList()
            val shaft = floatArrayOf(p[0], p[1], p[2], p[3])
            val head = arrowHead(p[0], p[1], p[2], p[3], width) ?: return listOf(shaft)
            listOf(shaft, floatArrayOf(head[0], head[1], p[2], p[3], head[2], head[3]))
        }
    }
}

/** Distance from a point to the nearest part of a polyline; a lone point counts. */
internal fun polylineDistance(line: FloatArray, x: Float, y: Float): Float {
    if (line.size < 2) return Float.MAX_VALUE
    if (line.size < 4) return hypot(x - line[0], y - line[1])
    var best = Float.MAX_VALUE
    var i = 0
    while (i + 3 < line.size) {
        best = minOf(best, segmentDistance(x, y, line[i], line[i + 1], line[i + 2], line[i + 3]))
        i += 2
    }
    return best
}

private fun segmentDistance(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
    val dx = bx - ax
    val dy = by - ay
    val lengthSq = dx * dx + dy * dy
    if (lengthSq == 0f) return hypot(px - ax, py - ay)
    val t = (((px - ax) * dx + (py - ay) * dy) / lengthSq).coerceIn(0f, 1f)
    return hypot(px - (ax + t * dx), py - (ay + t * dy))
}

private const val OVAL_SEGMENTS = 64

// --- selecting, moving and resizing -------------------------------------

/** An axis-aligned box in map pixels. */
data class DrawingBounds(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun inflated(by: Float) = DrawingBounds(left - by, top - by, right + by, bottom + by)

    fun contains(x: Float, y: Float): Boolean = x in left..right && y in top..bottom
}

/**
 * The part of a selected drawing a finger took hold of: its body, which
 * moves it, or one of the four corners of its frame, which resizes it about
 * the opposite corner.
 */
enum class Grip { MOVE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT }

/**
 * The box around every point of the drawing -- pen points, shape corners,
 * arrow tail and tip -- ignoring stroke width and arrowhead. Null when it
 * has no points.
 */
fun Drawing.bounds(): DrawingBounds? {
    if (pts.size < 2) return null
    var left = Float.MAX_VALUE
    var top = Float.MAX_VALUE
    var right = -Float.MAX_VALUE
    var bottom = -Float.MAX_VALUE
    var i = 0
    while (i + 1 < pts.size) {
        left = minOf(left, pts[i]); right = maxOf(right, pts[i])
        top = minOf(top, pts[i + 1]); bottom = maxOf(bottom, pts[i + 1])
        i += 2
    }
    return DrawingBounds(left, top, right, bottom)
}

/**
 * The frame drawn around a selected drawing: [bounds] grown by half the
 * stroke, so it clears the line, plus [pad] so it clears the caps and the
 * handles do not sit on the line itself.
 */
fun Drawing.selectionFrame(pad: Float): DrawingBounds? = bounds()?.inflated(width / 2f + pad)

/**
 * What a finger at ([x], [y]) would take hold of on this drawing's frame: a
 * corner handle within [reach] of it, else the body if inside the frame,
 * else nothing. Corners win, so a small drawing can still be resized.
 */
fun Drawing.gripAt(x: Float, y: Float, pad: Float, reach: Float): Grip? {
    val frame = selectionFrame(pad) ?: return null
    val corners = listOf(
        Grip.TOP_LEFT to (frame.left to frame.top),
        Grip.TOP_RIGHT to (frame.right to frame.top),
        Grip.BOTTOM_LEFT to (frame.left to frame.bottom),
        Grip.BOTTOM_RIGHT to (frame.right to frame.bottom),
    )
    val nearest = corners.minBy { (_, c) -> hypot(x - c.first, y - c.second) }
    if (hypot(x - nearest.second.first, y - nearest.second.second) <= reach) return nearest.first
    return if (frame.inflated(reach / 2f).contains(x, y)) Grip.MOVE else null
}

/** The drawing shifted by ([dx], [dy]). */
fun Drawing.translated(dx: Float, dy: Float): Drawing =
    copy(pts = pts.mapIndexed { i, v -> if (i % 2 == 0) v + dx else v + dy })

/**
 * The drawing after a finger holding [grip] has moved ([dx], [dy]) from where
 * it took hold. Always applied to the drawing as it was when the gesture
 * began, never cumulatively, so a resize can pass through zero and back
 * without losing the shape.
 *
 * A corner scales every point about the opposite corner of [bounds], each
 * axis on its own -- dragging past the anchor mirrors the drawing. An axis
 * with no extent (a level arrow, say) cannot be stretched, so it is left
 * alone. The stroke width does not change: a thicker line is the width
 * slider's job. Neither axis shrinks below [minSize], so a shape cannot be
 * squashed into an invisible line by accident.
 */
fun Drawing.dragged(grip: Grip, dx: Float, dy: Float, minSize: Float): Drawing {
    if (grip == Grip.MOVE) return translated(dx, dy)
    val b = bounds() ?: return this
    val left = grip == Grip.TOP_LEFT || grip == Grip.BOTTOM_LEFT
    val top = grip == Grip.TOP_LEFT || grip == Grip.TOP_RIGHT
    // The corner that stays put, and the signed extent from it to the grip.
    val anchorX = if (left) b.right else b.left
    val anchorY = if (top) b.bottom else b.top
    val sx = axisScale(if (left) -b.width else b.width, dx, minSize)
    val sy = axisScale(if (top) -b.height else b.height, dy, minSize)
    return copy(
        pts = pts.mapIndexed { i, v ->
            if (i % 2 == 0) anchorX + (v - anchorX) * sx else anchorY + (v - anchorY) * sy
        },
    )
}

/**
 * The scale that takes an extent of [extent] (signed, from the anchor to the
 * grip) to [extent] + [delta], kept at least [minSize] across.
 */
private fun axisScale(extent: Float, delta: Float, minSize: Float): Float {
    if (abs(extent) < MIN_SCALABLE_EXTENT) return 1f
    val wanted = extent + delta
    val size = maxOf(abs(wanted), minOf(minSize, abs(extent)))
    val sign = if (wanted * extent < 0f) -1f else 1f
    return sign * size / abs(extent)
}

/** Below this, in map pixels, an axis counts as having no extent to scale. */
private const val MIN_SCALABLE_EXTENT = 0.01f
