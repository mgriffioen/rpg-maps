package com.rpgmaps.tabletop.ui.map

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import com.rpgmaps.tabletop.display.protocol.DrawKind
import com.rpgmaps.tabletop.display.protocol.Drawing
import com.rpgmaps.tabletop.display.protocol.FogShape
import com.rpgmaps.tabletop.display.protocol.MARK_DURATION_MS
import com.rpgmaps.tabletop.display.protocol.MARK_FADE_TAIL
import com.rpgmaps.tabletop.display.protocol.MARK_PULSES
import com.rpgmaps.tabletop.display.protocol.MARK_RADIUS_FRACTION
import com.rpgmaps.tabletop.draw.arrowHead
import com.rpgmaps.tabletop.draw.selectionFrame
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize

/**
 * The DM's view of the map.
 *
 * Draws the same scene the players get, except fog is translucent here -- the
 * DM needs to see what is behind it in order to decide what to reveal, while
 * the TV renders the identical mask fully opaque.
 */
@Composable
fun MapCanvas(
    viewModel: MapViewModel,
    modifier: Modifier = Modifier,
) {
    val mapImage = viewModel.mapImage
    val fogImage = viewModel.fogImage
    val entity by viewModel.map.collectAsState()

    // The TV's aspect ratio as the map sees it, so the outline matches what it
    // really shows. It follows the TV's total turn -- which includes the map
    // turn this canvas shares.
    val tvAspect = viewModel.tvAspectOnMap

    Box(
        modifier = modifier
            .background(Color(0xFF05070C))
            .onSizeChanged { viewModel.onCanvasSized(it.width.toFloat(), it.height.toFloat()) }
            .pointerInput(viewModel.tool, viewModel.fogShape, viewModel.drawTool) {
                handleMapGestures(viewModel)
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            // Read so Compose repaints when the mask is drawn into. The bitmap
            // is mutated in place, so nothing else would signal a change.
            @Suppress("UNUSED_EXPRESSION")
            viewModel.fogVersion

            // Likewise for the ping animation: the pings themselves do not
            // change, only how long ago they started.
            @Suppress("UNUSED_EXPRESSION")
            viewModel.pingFrame

            val map = entity ?: return@Canvas
            val image = mapImage ?: return@Canvas
            val view = viewModel.view

            // This canvas follows the map turn but not the TV turn: which way
            // the artwork faces is shared, how the TV stands is not.
            val quarters = viewModel.mapRotationQuarters
            // Zoomed out, if need be, so the whole of the TV's view fits.
            val framing = viewModel.fitExtentFor(size.width, size.height)
            val scale = framing / (2f * view.halfH.coerceAtLeast(1f))

            // Reads bottom-up: map centre to the origin, scale, turn, then out
            // to the middle of the canvas.
            withTransform({
                translate(size.width / 2f, size.height / 2f)
                rotate(degrees = quarters * 90f, pivot = Offset.Zero)
                scale(scale, scale, pivot = Offset.Zero)
                translate(-view.cx, -view.cy)
            }) {
                drawImage(
                    image = image,
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(map.imageW, map.imageH),
                )

                // An unsaved grid wins, so the offset sliders can be judged
                // against the map art while their dialog is open.
                val preview = viewModel.gridPreview
                if (preview != null) {
                    drawGrid(
                        pxPerSquare = preview.pxPerSquare,
                        offsetX = preview.offsetX,
                        offsetY = preview.offsetY,
                        width = map.imageW.toFloat(),
                        height = map.imageH.toFloat(),
                        strokeWidth = 1.6f / scale,
                        color = Color(0xFFFFD479),
                        alpha = 0.85f,
                    )
                } else if (viewModel.gridEnabled && map.pxPerSquare > 1f) {
                    drawGrid(
                        pxPerSquare = map.pxPerSquare,
                        offsetX = map.gridOffsetX,
                        offsetY = map.gridOffsetY,
                        width = map.imageW.toFloat(),
                        height = map.imageH.toFloat(),
                        strokeWidth = 1.2f / scale,
                    )
                }

                if (fogImage != null) {
                    drawImage(
                        image = fogImage,
                        dstOffset = IntOffset.Zero,
                        dstSize = IntSize(map.imageW, map.imageH),
                        alpha = DM_FOG_ALPHA,
                        colorFilter = ColorFilter.tint(FOG_TINT, BlendMode.SrcIn),
                    )
                }

                // Over the fog, like a ping: drawings are the DM showing the
                // table something, and one hidden by the mask would look like
                // the pen had failed. The TV draws them in the same place.
                viewModel.drawings.forEach { drawDrawing(it) }

                if (viewModel.tool == MapTool.DRAW && viewModel.drawTool == DrawTool.SELECT) {
                    viewModel.selectedDrawing?.let { selected ->
                        drawSelection(
                            drawing = selected,
                            pad = SELECTION_PAD_PX / scale,
                            strokeWidth = 1.5f / scale,
                            handleRadius = SELECTION_HANDLE_RADIUS_PX / scale,
                        )
                    }
                }

                viewModel.eraserAt?.let { (x, y) ->
                    drawCircle(
                        color = Color.White,
                        radius = ERASER_RADIUS_PX / scale,
                        center = Offset(x, y),
                        alpha = 0.8f,
                        style = Stroke(width = 1.5f / scale),
                    )
                }

                viewModel.tvView?.let { tv ->
                    drawTvOutline(tv, tvAspect, 2.5f / scale, viewModel.tvFrozen)
                }

                drawShapePreview(
                    start = viewModel.shapeStart,
                    end = viewModel.shapeEnd,
                    oval = viewModel.fogShape == FogShape.OVAL,
                    reveal = viewModel.tool == MapTool.REVEAL,
                    strokeWidth = 2.5f / scale,
                )

                // Over the fog rather than under it: a ping is the DM pointing
                // at somewhere, and one swallowed by the mask would just look
                // like the tool had failed.
                if (viewModel.activePings.isNotEmpty()) {
                    val now = SystemClock.elapsedRealtime()
                    viewModel.activePings.forEach { drawPing(it, now, view.halfH) }
                }

                if (viewModel.calibrating) {
                    drawMeasureLine(
                        start = viewModel.measureStart,
                        end = viewModel.measureEnd,
                        strokeWidth = 2.5f / scale,
                        handleRadius = 7f / scale,
                    )
                }
            }
        }
    }
}

private fun DrawScope.drawGrid(
    pxPerSquare: Float,
    offsetX: Float,
    offsetY: Float,
    width: Float,
    height: Float,
    strokeWidth: Float,
    color: Color = Color.White,
    alpha: Float = 0.30f,
) {
    if (pxPerSquare <= 1f) return
    val lineColor = color.copy(alpha = alpha)

    var x = offsetX % pxPerSquare
    while (x <= width) {
        drawLine(lineColor, Offset(x, 0f), Offset(x, height), strokeWidth)
        x += pxPerSquare
    }
    var y = offsetY % pxPerSquare
    while (y <= height) {
        drawLine(lineColor, Offset(0f, y), Offset(width, y), strokeWidth)
        y += pxPerSquare
    }
}

/** Outlines the region the players are currently looking at. */
private fun DrawScope.drawTvOutline(
    tv: ViewState,
    tvAspect: Float,
    strokeWidth: Float,
    frozen: Boolean,
) {
    val halfW = tv.halfH * tvAspect
    drawRect(
        color = if (frozen) Color(0xFFD5A45B) else Color(0xFF9EC5FF),
        topLeft = Offset(tv.cx - halfW, tv.cy - tv.halfH),
        size = Size(halfW * 2f, tv.halfH * 2f),
        style = Stroke(width = strokeWidth),
        alpha = if (frozen) 0.95f else 0.45f,
    )
}

/**
 * Outlines the rectangle or ellipse currently being dragged out, in the colour
 * of what it is about to do -- warm for revealing, cold for hiding back.
 */
private fun DrawScope.drawShapePreview(
    start: Pair<Float, Float>?,
    end: Pair<Float, Float>?,
    oval: Boolean,
    reveal: Boolean,
    strokeWidth: Float,
) {
    if (start == null || end == null) return
    val left = minOf(start.first, end.first)
    val top = minOf(start.second, end.second)
    val width = kotlin.math.abs(end.first - start.first)
    val height = kotlin.math.abs(end.second - start.second)
    if (width < 1f || height < 1f) return

    val color = if (reveal) Color(0xFFFFD479) else Color(0xFF9EC5FF)
    val topLeft = Offset(left, top)
    val size = Size(width, height)
    if (oval) {
        drawOval(color = color, topLeft = topLeft, size = size, style = Stroke(strokeWidth))
        drawOval(color = color, topLeft = topLeft, size = size, alpha = 0.18f)
    } else {
        drawRect(color = color, topLeft = topLeft, size = size, style = Stroke(strokeWidth))
        drawRect(color = color, topLeft = topLeft, size = size, alpha = 0.18f)
    }
}

/**
 * A pulsing marker, drawn in map space.
 *
 * The maths here is duplicated by `drawPings` in receiver/index.html and the
 * two must agree, or the DM and the table watch subtly different animations of
 * the same gesture. Both work from the constants in DisplayMessage.kt.
 *
 * Sized from [halfH] -- the caller's own visible extent -- rather than in map
 * pixels, so it reads the same whatever the zoom, and stays legible on the TV
 * while the DM is scouting somewhere else at a completely different scale.
 */
private fun DrawScope.drawPing(ping: ActivePing, now: Long, halfH: Float) {
    val elapsed = (now - ping.startedAt).toFloat()
    val life = elapsed / MARK_DURATION_MS
    if (life >= 1f) return

    val fade = ((1f - life) / MARK_FADE_TAIL).coerceAtMost(1f)
    val base = MARK_RADIUS_FRACTION * 2f * halfH
    val centre = Offset(ping.x, ping.y)

    // Where this pulse is in its own cycle, so the ring restarts MARK_PULSES
    // times over the lifetime instead of expanding once, slowly.
    val pulseMs = MARK_DURATION_MS.toFloat() / MARK_PULSES
    val phase = (elapsed % pulseMs) / pulseMs

    drawCircle(
        color = PING_COLOR,
        radius = base * (0.5f + 1.6f * phase),
        center = centre,
        alpha = ((1f - phase) * 0.85f * fade).coerceIn(0f, 1f),
        style = Stroke(width = base * 0.16f),
    )
    drawCircle(
        color = PING_COLOR,
        radius = base * 0.42f,
        center = centre,
        alpha = (0.9f * fade).coerceIn(0f, 1f),
    )
}

/**
 * One drawing, in map space. `drawDrawings` in receiver/index.html is the
 * mirror of this: same round caps and joins, same arrowhead from [arrowHead],
 * outlines only.
 */
private fun DrawScope.drawDrawing(d: Drawing) {
    val color = parseArgb(d.color)
    val stroke = Stroke(width = d.width, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val p = d.pts
    when (d.kind) {
        DrawKind.PEN -> {
            if (p.size < 2) return
            if (p.size < 4) {
                drawCircle(color, radius = d.width / 2f, center = Offset(p[0], p[1]))
                return
            }
            val path = Path().apply {
                moveTo(p[0], p[1])
                var i = 2
                while (i + 1 < p.size) {
                    lineTo(p[i], p[i + 1])
                    i += 2
                }
            }
            drawPath(path, color, style = stroke)
        }
        DrawKind.RECT, DrawKind.OVAL -> {
            if (p.size < 4) return
            val topLeft = Offset(minOf(p[0], p[2]), minOf(p[1], p[3]))
            val size = Size(kotlin.math.abs(p[2] - p[0]), kotlin.math.abs(p[3] - p[1]))
            if (d.kind == DrawKind.OVAL) {
                drawOval(color, topLeft, size, style = stroke)
            } else {
                drawRect(color, topLeft, size, style = stroke)
            }
        }
        DrawKind.ARROW -> {
            if (p.size < 4) return
            val path = Path().apply {
                moveTo(p[0], p[1])
                lineTo(p[2], p[3])
                arrowHead(p[0], p[1], p[2], p[3], d.width)?.let { head ->
                    moveTo(head[0], head[1])
                    lineTo(p[2], p[3])
                    lineTo(head[2], head[3])
                }
            }
            drawPath(path, color, style = stroke)
        }
    }
}

/**
 * The select tool's frame: a dashed box around the drawing with a handle at
 * each corner. Light on dark, so it reads over any map art and any line
 * colour. Only the DM sees it -- the TV never hears about selection.
 */
private fun DrawScope.drawSelection(
    drawing: Drawing,
    pad: Float,
    strokeWidth: Float,
    handleRadius: Float,
) {
    val frame = drawing.selectionFrame(pad) ?: return
    val topLeft = Offset(frame.left, frame.top)
    val size = Size(frame.width, frame.height)
    val dash = PathEffect.dashPathEffect(floatArrayOf(6f * strokeWidth, 4f * strokeWidth))
    drawRect(SELECTION_SHADOW, topLeft, size, style = Stroke(width = strokeWidth * 3f))
    drawRect(Color.White, topLeft, size, style = Stroke(width = strokeWidth, pathEffect = dash))
    listOf(
        Offset(frame.left, frame.top),
        Offset(frame.right, frame.top),
        Offset(frame.left, frame.bottom),
        Offset(frame.right, frame.bottom),
    ).forEach { corner ->
        drawCircle(SELECTION_SHADOW, radius = handleRadius + strokeWidth, center = corner)
        drawCircle(Color.White, radius = handleRadius, center = corner)
        drawCircle(SELECTION_ACCENT, radius = handleRadius * 0.45f, center = corner)
    }
}

/** `#AARRGGBB` or `#RRGGBB`; anything unreadable falls back to the default red. */
internal fun parseArgb(value: String): Color =
    runCatching { Color(android.graphics.Color.parseColor(value)) }
        .getOrDefault(Color(0xFFE53935))

/** The calibration ruler the DM drags across a known square. */
private fun DrawScope.drawMeasureLine(
    start: Pair<Float, Float>?,
    end: Pair<Float, Float>?,
    strokeWidth: Float,
    handleRadius: Float,
) {
    if (start == null || end == null) return
    val a = Offset(start.first, start.second)
    val b = Offset(end.first, end.second)
    val color = Color(0xFFFFD479)
    drawLine(color, a, b, strokeWidth)
    drawCircle(color, handleRadius, a)
    drawCircle(color, handleRadius, b)
}

/**
 * One finger paints (or pans, in pan mode); two fingers always pan and zoom.
 *
 * Keeping the pinch gesture available in every mode matters more than it
 * sounds: revealing a corridor means constantly zooming in to brush accurately
 * and back out to see the room, and a DM should never have to change tools to
 * do that.
 */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.handleMapGestures(
    viewModel: MapViewModel,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        var painting = false
        var measuring = false
        var shaping = false
        var drawing = false
        var usedMultiTouch = false

        // How far the finger travelled, to tell a ping tap from a pan drag.
        var travel = 0f

        // Only REVEAL and HIDE edit the mask. PING has to be excluded
        // explicitly: written as `tool != PAN` these branches would start a
        // brush stroke the moment the DM tried to mark a spot.
        val editsFog = viewModel.tool.editsFog
        val usesFinger = viewModel.tool.usesFinger

        if (viewModel.calibrating) {
            measuring = true
            viewModel.beginMeasure(down.position.x, down.position.y)
            down.consume()
        } else if (editsFog && viewModel.fogShape != FogShape.BRUSH) {
            shaping = true
            viewModel.beginShape(down.position.x, down.position.y)
            down.consume()
        } else if (editsFog) {
            painting = true
            viewModel.startStroke(down.position.x, down.position.y)
            down.consume()
        } else if (viewModel.tool == MapTool.DRAW) {
            // The select tool declines a touch on empty map, which then pans.
            drawing = viewModel.beginDraw(down.position.x, down.position.y)
            if (drawing) down.consume()
        }

        while (true) {
            val event = awaitPointerEvent()
            val pressed: List<PointerInputChange> = event.changes.filter { it.pressed }
            if (pressed.isEmpty()) break

            if (pressed.size >= 2) {
                // A second finger converts a brush stroke into a transform.
                if (painting) {
                    viewModel.endStroke()
                    painting = false
                }
                // A second finger means the DM wants to reframe, not to
                // commit the half-drawn shape.
                if (shaping) {
                    viewModel.cancelShape()
                    shaping = false
                }
                // Same for a drawing: a pen line is kept, like a fog stroke,
                // and so is a move or resize, but a half-dragged shape or
                // arrow is dropped.
                if (drawing) {
                    if (viewModel.drawTool.kind == null || viewModel.drawTool == DrawTool.PEN) {
                        viewModel.endDraw()
                    } else {
                        viewModel.cancelDraw()
                    }
                    drawing = false
                }
                measuring = false
                usedMultiTouch = true

                val zoom = event.calculateZoom()
                val pan = event.calculatePan()
                val centroid = event.calculateCentroid()
                if (zoom != 1f && centroid != Offset.Unspecified) {
                    viewModel.zoomAround(zoom, centroid.x, centroid.y)
                }
                if (pan != Offset.Zero) viewModel.pan(pan.x, pan.y)
                event.changes.forEach { it.consume() }
            } else {
                val change = pressed.first()
                when {
                    measuring -> {
                        viewModel.updateMeasure(change.position.x, change.position.y)
                        change.consume()
                    }
                    shaping -> {
                        viewModel.updateShape(change.position.x, change.position.y)
                        change.consume()
                    }
                    painting -> {
                        viewModel.extendStroke(change.position.x, change.position.y)
                        change.consume()
                    }
                    drawing -> {
                        viewModel.updateDraw(change.position.x, change.position.y)
                        change.consume()
                    }
                    // Outside a fog or draw tool a single finger always pans.
                    // Within one it must not resume panning after a pinch --
                    // lifting one finger would otherwise drag the map
                    // unexpectedly.
                    !usesFinger || !usedMultiTouch -> {
                        val delta = change.positionChange()
                        travel += delta.getDistance()
                        viewModel.pan(delta.x, delta.y)
                        change.consume()
                    }
                }
            }
        }

        if (painting) viewModel.endStroke()
        if (shaping) viewModel.endShape()
        if (drawing) viewModel.endDraw()

        // A ping is a tap, so the same gesture still pans when dragged. Using
        // touch slop rather than a zero threshold matters on a tablet held in
        // one hand: a perfectly still finger is not a thing.
        if (viewModel.tool == MapTool.PING &&
            !usedMultiTouch &&
            !measuring &&
            travel <= viewConfiguration.touchSlop
        ) {
            viewModel.ping(down.position.x, down.position.y)
        }
    }
}

private val SELECTION_SHADOW = Color(0x99000000)
private val SELECTION_ACCENT = Color(0xFF3D7BFF)

/** Warm pink: reads as a deliberate mark against dungeon greys and greens. */
private val PING_COLOR = Color(0xFFFF2D6F)

/** Enough to read the terrain through, dark enough to read as "hidden". */
private const val DM_FOG_ALPHA = 0.72f
private val FOG_TINT = Color(0xFF16233A)
