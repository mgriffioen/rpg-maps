package com.rpgmaps.tabletop.ui.map

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.rpgmaps.tabletop.RpgMapsApplication
import com.rpgmaps.tabletop.data.SavedView
import com.rpgmaps.tabletop.data.db.MapEntity
import com.rpgmaps.tabletop.data.AppSettings
import com.rpgmaps.tabletop.display.protocol.AnimateMessage
import com.rpgmaps.tabletop.display.protocol.BlankMessage
import com.rpgmaps.tabletop.display.protocol.DrawKind
import com.rpgmaps.tabletop.display.protocol.DrawSetMessage
import com.rpgmaps.tabletop.display.protocol.DrawUpsertMessage
import com.rpgmaps.tabletop.display.protocol.Drawing
import com.rpgmaps.tabletop.display.protocol.FogOp
import com.rpgmaps.tabletop.display.protocol.FogShape
import com.rpgmaps.tabletop.display.protocol.GridMessage
import com.rpgmaps.tabletop.display.protocol.MapAnnounced
import com.rpgmaps.tabletop.display.protocol.MARK_DURATION_MS
import com.rpgmaps.tabletop.display.protocol.MarkMessage
import com.rpgmaps.tabletop.display.protocol.RotationMessage
import com.rpgmaps.tabletop.display.protocol.ViewportMessage
import com.rpgmaps.tabletop.draw.DrawingLayer
import com.rpgmaps.tabletop.draw.Grip
import com.rpgmaps.tabletop.draw.dragged
import com.rpgmaps.tabletop.draw.gripAt
import com.rpgmaps.tabletop.fog.FogEditor
import com.rpgmaps.tabletop.fog.FogMask
import com.rpgmaps.tabletop.ui.library.application
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot

/** What a one-finger drag on the map does. Two fingers always pan and zoom. */
enum class MapTool { PAN, REVEAL, HIDE, PING, DRAW }

/** True for the tools that edit the fog mask, as opposed to moving or marking. */
val MapTool.editsFog: Boolean
    get() = this == MapTool.REVEAL || this == MapTool.HIDE

/**
 * True for the tools where one finger changes the map rather than moving it.
 * Those must not fall back to panning after a pinch: lifting one of the two
 * fingers would otherwise drag the map unexpectedly.
 */
val MapTool.usesFinger: Boolean
    get() = editsFog || this == MapTool.DRAW

/**
 * What the Draw tool does. [kind] is what it puts down -- null for the eraser
 * and for select, which move and remove what is already there.
 */
enum class DrawTool(val kind: DrawKind?) {
    SELECT(null),
    PEN(DrawKind.PEN),
    RECT(DrawKind.RECT),
    OVAL(DrawKind.OVAL),
    ARROW(DrawKind.ARROW),
    ERASER(null),
}

/**
 * How close, in screen pixels, the eraser has to pass to a line to remove it.
 * In screen pixels so it feels the same size under the finger at any zoom.
 */
const val ERASER_RADIUS_PX: Float = 22f

/**
 * Screen-pixel sizes for the select tool's frame, so it handles the same at
 * any zoom: the gap between a drawing and its frame, the drawn radius of a
 * corner handle, and how near a finger has to land to take hold of one.
 */
const val SELECTION_PAD_PX: Float = 10f
const val SELECTION_HANDLE_RADIUS_PX: Float = 9f
const val SELECTION_HANDLE_REACH_PX: Float = 32f

/**
 * A ping still animating on the DM's canvas.
 *
 * Held here as well as sent over the wire so the tablet shows the same marker
 * at the same moment; nothing comes back from the receiver to drive it.
 */
data class ActivePing(val x: Float, val y: Float, val startedAt: Long)

/** A view of the map, in map pixels. Matches the wire viewport exactly. */
data class ViewState(val cx: Float, val cy: Float, val halfH: Float)

/** An unsaved grid, previewed on the DM canvas while a dialog is open. */
data class GridPreview(val pxPerSquare: Float, val offsetX: Float, val offsetY: Float)

class MapViewModel(
    private val app: RpgMapsApplication,
    private val mapId: String,
) : ViewModel() {

    val map: StateFlow<MapEntity?> = app.repository.observeMap(mapId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val displayStatuses = app.displayHub.statuses

    // --- pixels -----------------------------------------------------------

    var mapImage by mutableStateOf<ImageBitmap?>(null)
        private set

    var fogImage by mutableStateOf<ImageBitmap?>(null)
        private set

    /**
     * Bumped whenever the fog bitmap is drawn into. Reading it inside a draw
     * scope is what makes Compose repaint; the bitmap itself is mutated in
     * place and never swapped.
     */
    var fogVersion by mutableIntStateOf(0)
        private set

    private var editor: FogEditor? = null

    private val _loading = MutableStateFlow(true)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    // --- DM viewport ------------------------------------------------------

    var view by mutableStateOf(ViewState(0f, 0f, 500f))
        private set

    /** DM canvas size in pixels, reported by the map canvas as it lays out. */
    private var canvasW = 1f
    private var canvasH = 1f

    // --- tools ------------------------------------------------------------

    var tool by mutableStateOf(MapTool.PAN)

    // Private setters so every change goes through updateBrush*, which also
    // persists the value. A bare assignment would silently not be remembered.
    /** Slider position 0..1; the radius follows from the map's size, see [BrushSize]. */
    var brushSize by mutableStateOf(BrushSize.DEFAULT_POSITION)
        private set

    /** The brush radius on this map, in map pixels. */
    val brushRadiusMapPx: Float
        get() {
            val entity = map.value ?: return 20f
            return BrushSize.radiusMapPx(brushSize, entity.imageW, entity.imageH)
        }
    var brushSoftness by mutableStateOf(0.35f)
        private set

    /**
     * What a drag paints with: freehand, or a dragged-out rectangle/ellipse.
     * Independent of [tool] -- each shape can either reveal or hide.
     */
    var fogShape by mutableStateOf(FogShape.BRUSH)
        private set

    // update*, not set*: `setFogShape(FogShape)` is the JVM signature Kotlin
    // already generates for the property, and declaring both is a platform
    // declaration clash. tools/check-declaration-clashes.sh catches this.
    fun updateFogShape(shape: FogShape) {
        if (shapeStart != null) cancelShape()
        fogShape = shape
    }

    /** Corners of the shape being dragged out, in map pixels. Null when idle. */
    var shapeStart by mutableStateOf<Pair<Float, Float>?>(null)
        private set
    var shapeEnd by mutableStateOf<Pair<Float, Float>?>(null)
        private set

    var canUndo by mutableStateOf(false)
        private set
    var canRedo by mutableStateOf(false)
        private set

    // --- drawings ---------------------------------------------------------

    private var drawingLayer = DrawingLayer()

    /** False until the saved drawings are read, so a failed open never overwrites them. */
    private var drawingsLoaded = false

    /** Every drawing to paint, including the one under the finger. */
    var drawings by mutableStateOf<List<Drawing>>(emptyList())
        private set

    var drawTool by mutableStateOf(DrawTool.PEN)
        private set

    /** `#AARRGGBB`, exactly as it goes on the wire. */
    var drawColor by mutableStateOf(AppSettings.DEFAULT_DRAW_COLOR)
        private set

    /**
     * Line width in *screen* pixels. Converted to map pixels at the zoom the
     * line is drawn at, so a line looks as thick as the DM chose while drawing
     * it, then scales with the map like everything else on it.
     */
    var drawWidth by mutableStateOf(AppSettings.DEFAULT_DRAW_WIDTH)
        private set

    /** Where the eraser is, in map pixels, while a finger is erasing. */
    var eraserAt by mutableStateOf<Pair<Float, Float>?>(null)
        private set

    /** The drawing the select tool has picked, by id so it survives edits. */
    var selectedDrawingId by mutableStateOf<Long?>(null)
        private set

    /**
     * The selected drawing as it is now, or null -- also once undo or the
     * eraser has taken it away. Only meaningful with the select tool.
     */
    val selectedDrawing: Drawing?
        get() = selectedDrawingId?.let { id -> drawings.firstOrNull { it.id == id } }

    // update*, not set*: see updateFogShape.
    fun updateDrawTool(value: DrawTool) {
        cancelDraw()
        drawTool = value
        if (value != DrawTool.SELECT) selectedDrawingId = null
    }

    fun updateDrawColor(value: String) {
        drawColor = value
        viewModelScope.launch { app.settings.setDrawColor(value) }
    }

    fun updateDrawWidth(value: Float) {
        drawWidth = value
        viewModelScope.launch { app.settings.setDrawWidth(value) }
    }

    // --- what the players see --------------------------------------------

    /**
     * When true the TV holds its current framing while the DM moves around
     * freely. Being able to check a corridor three rooms ahead without
     * dragging the players' view along is the single most requested thing in
     * every VTT, so it is here from the start.
     */
    var tvFrozen by mutableStateOf(false)
        private set

    /** The region the TV is showing, for the outline drawn on the DM canvas. */
    var tvView by mutableStateOf<ViewState?>(null)
        private set

    var blanked by mutableStateOf(false)
        private set

    /** Whether this map has an effects bundle; the Animate chip only shows if so. */
    var hasEffects by mutableStateOf(false)
        private set

    /** The Animate switch: whether the TV plays the map's effects. */
    var animating by mutableStateOf(true)
        private set

    var gridEnabled by mutableStateOf(false)
        private set

    /**
     * Two independent quarter-turns, because they answer different questions.
     *
     * [tvRotationQuarters] is how the TV is standing. Turning it makes a
     * landscape signal fill a screen stood on its end. It moves the player view
     * only -- the tablet is in your hands and you orient that by turning it.
     *
     * [mapRotationQuarters] is which way the map artwork should face. That
     * belongs to the map rather than to either screen, so it turns **both**
     * together.
     *
     * The receiver only ever needs the sum, so the wire protocol still carries
     * a single value: see [playerTotalQuarters].
     */
    var tvRotationQuarters by mutableStateOf(0)
        private set

    var mapRotationQuarters by mutableStateOf(0)
        private set

    /** What the player view draws at: both turns composed. */
    val playerTotalQuarters: Int
        get() = (mapRotationQuarters + tvRotationQuarters).mod(4)

    /**
     * Turns the TV. Deliberately leaves the viewport alone: this canvas is not
     * rotating, so its framing must not move. The receiver re-frames itself
     * around whichever of its own axes is vertical after the turn, which is
     * precisely what fills a screen standing on its end.
     */
    // The TV turning changes which way its long side runs across the map, and
    // so how far this canvas must zoom out to keep all of it in view -- see
    // fitExtentFor. The viewport itself, and so the TV's framing, is untouched.
    fun rotateTv(delta: Int) {
        tvRotationQuarters = (tvRotationQuarters + delta).mod(4)
        app.displayHub.setRotation(RotationMessage(playerTotalQuarters))
        viewModelScope.launch { app.settings.setRotationQuarters(tvRotationQuarters) }
    }

    /**
     * Turns the map on both screens. Unlike [rotateTv] this one *does* move
     * this canvas, so the framing has to be rescaled: a quarter turn swaps
     * which screen axis halfH is measured against, and leaving it alone would
     * silently change the zoom.
     */
    fun rotateMap(delta: Int) {
        val extentBefore = fitExtentFor(canvasW, canvasH)
        mapRotationQuarters = (mapRotationQuarters + delta).mod(4)
        val extentAfter = fitExtentFor(canvasW, canvasH)
        if (extentBefore > 0f && extentAfter > 0f) {
            applyView(view.copy(halfH = view.halfH * (extentAfter / extentBefore)))
        }
        app.displayHub.setRotation(RotationMessage(playerTotalQuarters))
        viewModelScope.launch { app.settings.setMapRotationQuarters(mapRotationQuarters) }
    }

    // --- pings ------------------------------------------------------------

    var activePings by mutableStateOf<List<ActivePing>>(emptyList())
        private set

    /**
     * Bumped every animation frame while a ping is alive. The canvas reads it
     * for the same reason it reads [fogVersion]: to be told to draw again when
     * nothing it draws *from* has changed identity.
     */
    var pingFrame by mutableStateOf(0)
        private set

    private var pingJob: Job? = null

    /**
     * Marks a spot for the players, at a screen position on this canvas.
     *
     * Works with the TV frozen and while a shape is half-drawn, because it
     * touches neither: it is a one-shot message, not a change to what is being
     * displayed.
     */
    fun ping(screenX: Float, screenY: Float) {
        val entity = map.value ?: return
        val (mx, my) = screenToMap(screenX, screenY)
        // A tap past the edge of the artwork is a miss, not a ping in the void.
        if (mx < 0f || my < 0f || mx > entity.imageW || my > entity.imageH) return

        activePings = activePings + ActivePing(mx, my, SystemClock.elapsedRealtime())
        app.displayHub.sendMark(MarkMessage(mx, my))
        runPingAnimation()
    }

    /** Drives the canvas while pings are alive, and stops when the last expires. */
    private fun runPingAnimation() {
        if (pingJob?.isActive == true) return
        pingJob = viewModelScope.launch {
            while (activePings.isNotEmpty()) {
                val now = SystemClock.elapsedRealtime()
                activePings = activePings.filter { now - it.startedAt < MARK_DURATION_MS }
                pingFrame++
                delay(PING_FRAME_MS)
            }
        }
    }

    // --- calibration ------------------------------------------------------

    /**
     * While true, a one-finger drag measures a distance instead of painting.
     * Typing a pixel count is not something anyone can do by eye, so
     * calibration works by dragging across a square the DM can actually see.
     */
    var calibrating by mutableStateOf(false)
        private set

    /** Both ends of the measuring line, in map pixels. */
    var measureStart by mutableStateOf<Pair<Float, Float>?>(null)
        private set
    var measureEnd by mutableStateOf<Pair<Float, Float>?>(null)
        private set

    /**
     * Candidate grid drawn on the DM canvas while the calibration or alignment
     * dialog is open, so the offset sliders can be judged against the map art
     * instead of adjusted blind.
     */
    var gridPreview by mutableStateOf<GridPreview?>(null)
        private set

    fun previewGrid(pxPerSquare: Float, offsetX: Float, offsetY: Float) {
        gridPreview = if (pxPerSquare > 1f) GridPreview(pxPerSquare, offsetX, offsetY) else null
    }

    fun clearGridPreview() {
        gridPreview = null
    }

    val measuredMapPx: Float
        get() {
            val a = measureStart ?: return 0f
            val b = measureEnd ?: return 0f
            return hypot(b.first - a.first, b.second - a.second)
        }

    fun startCalibration() {
        calibrating = true
        measureStart = null
        measureEnd = null
        tool = MapTool.PAN
    }

    fun cancelCalibration() {
        calibrating = false
        measureStart = null
        measureEnd = null
        gridPreview = null
    }

    fun beginMeasure(screenX: Float, screenY: Float) {
        measureStart = screenToMap(screenX, screenY)
        measureEnd = measureStart
    }

    fun updateMeasure(screenX: Float, screenY: Float) {
        measureEnd = screenToMap(screenX, screenY)
    }

    private var strokeFlushJob: Job? = null
    private var fogSaveJob: Job? = null
    private var drawFlushJob: Job? = null
    private var drawingsSaveJob: Job? = null

    init {
        viewModelScope.launch { load() }
    }

    private suspend fun load() {
        _loading.value = true
        try {
            val entity = app.repository.getMap(mapId)
            if (entity == null) {
                _error.value = "That map is no longer in the library."
                return
            }

            val settings = app.settings.flow.first()
            brushSize = settings.brushSize
            brushSoftness = settings.brushSoftness
            drawColor = settings.drawColor
            drawWidth = settings.drawWidth

            val bitmap = app.repository.loadDisplayBitmap(mapId)
            if (bitmap == null) {
                _error.value = "The image file for this map is missing or unreadable."
                return
            }
            mapImage = bitmap.asImageBitmap()

            val fogPng = app.repository.readFogPng(mapId)
            val mask = FogMask.fromPngOrHidden(fogPng, entity.fogW, entity.fogH)
            editor = FogEditor(mask)
            fogImage = mask.bitmap.asImageBitmap()

            drawingLayer = DrawingLayer(app.repository.readDrawings(mapId))
            drawingsLoaded = true
            refreshDrawings()

            gridEnabled = entity.gridEnabled
            tvRotationQuarters = settings.rotationQuarters
            mapRotationQuarters = settings.mapRotationQuarters
            animating = settings.animateMaps
            savedView = app.repository.readView(mapId)
            view = savedView?.let { restoredView(entity, it) } ?: defaultView(entity)

            app.repository.markOpened(mapId)
            present(entity)
        } catch (e: Exception) {
            _error.value = e.message ?: "Could not open this map."
        } catch (e: OutOfMemoryError) {
            _error.value = "Not enough memory to open this map."
        } finally {
            _loading.value = false
        }
    }

    /** Hands the map to every display sink and starts mirroring state. */
    private suspend fun present(entity: MapEntity) {
        val bytes = app.repository.readDisplayBytes(mapId) ?: return
        val currentEditor = editor ?: return
        val effects = app.repository.readEffects(mapId)
        hasEffects = effects != null

        // Seed the hub with this map's framing first: presentMap pushes full
        // state asynchronously and will include whatever viewport is set.
        app.displayHub.setRotation(RotationMessage(playerTotalQuarters))
        app.displayHub.setAnimate(AnimateMessage(animating))
        pushGrid(entity)
        pushViewport(force = true)

        app.displayHub.presentMap(
            announcement = MapAnnounced(
                mapId = entity.id,
                name = entity.name,
                imageW = entity.imageW,
                imageH = entity.imageH,
                fogW = entity.fogW,
                fogH = entity.fogH,
                imageRevision = 0, // the hub assigns the real revision
            ),
            image = bytes,
            fogSeq = currentEditor.revision,
            // Encoding happens on the main thread on purpose: the mask is
            // mutated from there too, and a one-off frame hitch on connect is
            // a better trade than a torn snapshot mid-stroke.
            fogSnapshotProvider = {
                withContext(Dispatchers.Main) { editor?.mask?.toPng() }
            },
            drawingsProvider = {
                withContext(Dispatchers.Main) { drawingLayer.visible }
            },
            effects = effects,
        )
    }

    // --- canvas plumbing --------------------------------------------------

    fun onCanvasSized(width: Float, height: Float) {
        if (width <= 0f || height <= 0f) return
        val first = canvasW == 1f && canvasH == 1f
        canvasW = width
        canvasH = height
        if (first) map.value?.let { entity ->
            view = savedView?.let { restoredView(entity, it) } ?: defaultView(entity)
        }
    }

    /** This canvas's aspect as the map sees it, i.e. after the map turn. */
    private fun dmAspect(): Float {
        val aspect =
            if (mapRotationQuarters % 2 == 0) canvasW / canvasH else canvasH / canvasW
        return if (aspect.isFinite() && aspect > 0f) aspect else 16f / 9f
    }

    /**
     * Width over height of the players' screen as reported by the receiver,
     * or null until one connects. Mirrored from the hub into Compose state so
     * the canvas redraws when a TV with a different shape connects.
     */
    var receiverAspect by mutableStateOf<Float?>(null)
        private set

    /** Whether the DM has moved the map since it opened; an untouched fit is not saved. */
    private var viewTouched = false

    // Declared after the property it writes: viewModelScope starts this on
    // Main.immediate, so it runs during construction, and a StateFlow emits
    // at once on collect.
    init {
        viewModelScope.launch {
            displayStatuses.collect { list ->
                val aspect = list.firstOrNull { it.receiverW > 0 && it.receiverH > 0 }
                    ?.let { it.receiverW.toFloat() / it.receiverH.toFloat() }
                val changed = aspect != receiverAspect
                receiverAspect = aspect
                // The TV can connect, or report its shape, after the map opened
                // fitted to this tablet. Re-fit to it then, unless the DM has
                // framed the map already.
                if (changed && aspect != null && savedView == null && !viewTouched && !_loading.value) {
                    map.value?.let { entity ->
                        view = defaultView(entity)
                        if (!tvFrozen) pushViewport()
                    }
                }
            }
        }
    }


    /**
     * The TV's aspect as the map sees it: how many map pixels it shows across
     * for every one it shows vertically. A quarter turn of the player view
     * swaps the receiver's axes. 16:9 until a receiver says otherwise.
     */
    val tvAspectOnMap: Float
        get() {
            val raw = receiverAspect ?: (16f / 9f)
            return if (playerTotalQuarters % 2 == 0) raw else 1f / raw
        }

    /**
     * The extent, in screen pixels of a [width] x [height] canvas, that
     * `2 * halfH` map pixels are drawn across.
     *
     * Normally that is just the axis halfH governs. But both screens share
     * halfH and each widens to its own shape, so a 16:9 TV shows more along
     * its long side than a portrait tablet's map area does -- and that extra
     * fell off this canvas, under the top bar, where the DM could not see what
     * the players were looking at. So when a TV is connected the canvas also
     * zooms out far enough for the TV's long side to fit: this view is then
     * always a complete preview of the TV, with a little extra map beside the
     * outline rather than TV picture missing past the edge.
     */
    fun fitExtentFor(width: Float, height: Float): Float {
        val evenTurn = mapRotationQuarters % 2 == 0
        val framing = if (evenTurn) height else width
        if (receiverAspect == null) return framing
        val across = if (evenTurn) width else height
        return minOf(framing, across / tvAspectOnMap)
    }

    /** Screen pixels per map pixel at the current zoom. */
    fun scale(): Float = fitExtentFor(canvasW, canvasH) / (2f * view.halfH.coerceAtLeast(1f))

    /**
     * Undoes the map turn on a screen-space delta, turning a finger movement
     * back into a movement across the map. Written as quarter-turn cases
     * rather than trigonometry so it stays exact.
     */
    private fun unrotate(dx: Float, dy: Float): Pair<Float, Float> = when (mapRotationQuarters) {
        1 -> dy to -dx
        2 -> -dx to -dy
        3 -> -dy to dx
        else -> dx to dy
    }

    fun screenToMap(x: Float, y: Float): Pair<Float, Float> {
        val s = scale()
        val (mx, my) = unrotate((x - canvasW / 2f) / s, (y - canvasH / 2f) / s)
        return (view.cx + mx) to (view.cy + my)
    }

    // --- viewport ---------------------------------------------------------

    fun pan(dxScreen: Float, dyScreen: Float) {
        val s = scale()
        val (mdx, mdy) = unrotate(dxScreen / s, dyScreen / s)
        applyView(view.copy(cx = view.cx - mdx, cy = view.cy - mdy))
    }

    /** Pinch zoom about a screen-space focal point, so the map stays put under the fingers. */
    fun zoomAround(factor: Float, focusX: Float, focusY: Float) {
        if (factor <= 0f || !factor.isFinite()) return
        val (mx, my) = screenToMap(focusX, focusY)
        val newHalfH = clampHalfH(view.halfH / factor)
        val s = fitExtentFor(canvasW, canvasH) / (2f * newHalfH)
        val (ox, oy) = unrotate((focusX - canvasW / 2f) / s, (focusY - canvasH / 2f) / s)
        applyView(ViewState(cx = mx - ox, cy = my - oy, halfH = newHalfH))
    }

    /**
     * The single place the viewport changes: clamps, stores, and mirrors to the
     * TV unless it is frozen.
     *
     * Not called `setView` -- that is the JVM signature Kotlin already
     * generates for the `view` property's (private) setter, and declaring both
     * is a platform declaration clash.
     */
    private fun applyView(next: ViewState) {
        val entity = map.value ?: return
        view = ViewState(
            cx = next.cx.coerceIn(0f, entity.imageW.toFloat()),
            cy = next.cy.coerceIn(0f, entity.imageH.toFloat()),
            halfH = clampHalfH(next.halfH),
        )
        if (!tvFrozen) pushViewport()
        viewTouched = true
        scheduleViewSave()
    }

    /** Where this map was left last time, read on open. Null: open it fitted. */
    private var savedView: SavedView? = null
    private var viewSaveJob: Job? = null

    private fun restoredView(entity: MapEntity, saved: SavedView) = ViewState(
        cx = saved.cx.coerceIn(0f, entity.imageW.toFloat()),
        cy = saved.cy.coerceIn(0f, entity.imageH.toFloat()),
        halfH = saved.halfH.coerceIn(MIN_HALF_H, entity.imageH.toFloat()),
    )

    /** Remembers the framing once the DM stops moving the map, so it reopens here. */
    private fun scheduleViewSave() {
        viewSaveJob?.cancel()
        viewSaveJob = viewModelScope.launch {
            delay(VIEW_SAVE_DEBOUNCE_MS)
            saveView()
        }
    }

    private suspend fun saveView() {
        val v = view
        val saved = SavedView(v.cx, v.cy, v.halfH)
        savedView = saved
        app.repository.writeView(mapId, saved)
    }

    private fun clampHalfH(value: Float): Float {
        val entity = map.value ?: return value
        val max = entity.imageH.toFloat()
        return value.coerceIn(MIN_HALF_H, max)
    }

    fun fitToScreen() {
        val entity = map.value ?: return
        applyView(defaultView(entity))
    }

    /**
     * How a map is framed when it has no saved framing, and by "Fit map to
     * screen": filling the TV's box exactly (see [TvFit]) once a TV is
     * connected, else this canvas with a little air around it.
     */
    private fun defaultView(entity: MapEntity): ViewState =
        if (receiverAspect != null) {
            ViewState(entity.imageW / 2f, entity.imageH / 2f, TvFit.halfH(entity.imageW, entity.imageH, tvAspectOnMap))
        } else {
            fitViewFor(entity, dmAspect())
        }

    private fun fitViewFor(entity: MapEntity, aspect: Float): ViewState {
        val safeAspect = if (aspect.isFinite() && aspect > 0f) aspect else 16f / 9f
        // Vertical half-extent that also fits the full width at this aspect.
        val halfH = maxOf(entity.imageH / 2f, (entity.imageW / 2f) / safeAspect)
        return ViewState(entity.imageW / 2f, entity.imageH / 2f, halfH * FIT_MARGIN)
    }

    fun toggleFreezeTv() {
        tvFrozen = !tvFrozen
        if (!tvFrozen) pushViewport()
    }

    /** Sends the DM's current framing to the TV without unfreezing. */
    fun pushViewToTv() {
        pushViewport(force = true)
    }

    private fun pushViewport(force: Boolean = false) {
        if (tvFrozen && !force) return
        val current = view
        tvView = current
        app.displayHub.setViewport(ViewportMessage(current.cx, current.cy, current.halfH))
    }

    /**
     * Frames the map so one battle square renders at one real inch on the TV,
     * which is what makes a 28 mm miniature stand correctly on its square.
     *
     * Needs three things: the map's calibration, the TV's pixel dimensions
     * (which the receiver reports on connect) and its physical diagonal (which
     * the DM enters in settings).
     */
    suspend fun scaleToLife(): String {
        val entity = map.value ?: return "No map loaded."
        if (entity.pxPerSquare <= 0f) {
            return "Calibrate this map first so it knows how big a square is."
        }
        val status = displayStatuses.value.firstOrNull { it.receiverW > 0 && it.receiverH > 0 }
            ?: return "No player display connected yet."

        val diagonalInches = app.settings.flow.first().tvDiagonalInches
        if (diagonalInches <= 0f) return "Set the TV size in display settings first."

        val diagonalPx = hypot(status.receiverW.toFloat(), status.receiverH.toFloat())
        val tvPpi = diagonalPx / diagonalInches
        // One square must occupy one inch, i.e. tvPpi screen pixels.
        val screenPxPerMapPx = tvPpi / entity.pxPerSquare
        // Under a quarter turn the receiver frames on its width, so that is the
        // extent halfH has to be measured against. The diagonal above is
        // rotation-invariant, so only this line needs to know.
        val framingPx = if (playerTotalQuarters % 2 == 0) {
            status.receiverH.toFloat()
        } else {
            status.receiverW.toFloat()
        }
        val halfH = (framingPx / 2f) / screenPxPerMapPx

        val wasFrozen = tvFrozen
        tvFrozen = false
        applyView(view.copy(halfH = clampHalfH(halfH)))
        tvFrozen = wasFrozen
        pushViewport(force = true)

        return "Scaled to life on a %.0f\" screen".format(diagonalInches)
    }

    // --- fog --------------------------------------------------------------

    fun startStroke(screenX: Float, screenY: Float) {
        val entity = map.value ?: return
        val currentEditor = editor ?: return
        if (!tool.editsFog) return

        val (fx, fy) = mapToFog(entity, screenX, screenY)
        currentEditor.startStroke(
            reveal = tool == MapTool.REVEAL,
            radius = brushRadiusFog(entity),
            softness = brushSoftness,
            x = fx,
            y = fy,
        )
        recordEdit(Layer.FOG)
        startFlushing()
    }

    fun extendStroke(screenX: Float, screenY: Float) {
        val entity = map.value ?: return
        val currentEditor = editor ?: return
        val (fx, fy) = mapToFog(entity, screenX, screenY)
        currentEditor.addPoint(fx, fy)
    }

    fun endStroke() {
        strokeFlushJob?.cancel()
        strokeFlushJob = null
        val currentEditor = editor ?: return
        currentEditor.endStroke()?.let { op ->
            app.displayHub.sendFogOps(currentEditor.revision, listOf(op))
            fogVersion++
        }
        refreshHistoryFlags()
        scheduleFogSave()
    }

    /**
     * Draws and broadcasts buffered points on a timer while a stroke is live.
     * The same op object is applied here and sent over the wire, so the
     * tablet and the TV cannot drift apart.
     */
    private fun startFlushing() {
        strokeFlushJob?.cancel()
        strokeFlushJob = viewModelScope.launch {
            while (isActive) {
                val currentEditor = editor ?: break
                currentEditor.flush()?.let { op ->
                    app.displayHub.sendFogOps(currentEditor.revision, listOf(op))
                    fogVersion++
                }
                delay(STROKE_FLUSH_MS)
            }
        }
    }

    private fun brushRadiusFog(entity: MapEntity): Float =
        (brushRadiusMapPx * entity.fogW / entity.imageW.toFloat()).coerceAtLeast(1f)

    private fun mapToFog(entity: MapEntity, screenX: Float, screenY: Float): Pair<Float, Float> {
        val (mx, my) = screenToMap(screenX, screenY)
        return (mx * entity.fogW / entity.imageW) to (my * entity.fogH / entity.imageH)
    }

    // --- shapes -----------------------------------------------------------

    fun beginShape(screenX: Float, screenY: Float) {
        if (!tool.editsFog || fogShape == FogShape.BRUSH) return
        shapeStart = screenToMap(screenX, screenY)
        shapeEnd = shapeStart
    }

    fun updateShape(screenX: Float, screenY: Float) {
        if (shapeStart == null) return
        shapeEnd = screenToMap(screenX, screenY)
    }

    /** Abandons the in-progress shape, e.g. when a second finger starts a pinch. */
    fun cancelShape() {
        shapeStart = null
        shapeEnd = null
    }

    /** Commits the dragged shape as one undoable op and mirrors it to the TV. */
    fun endShape() {
        val entity = map.value
        val currentEditor = editor
        val start = shapeStart
        val end = shapeEnd
        cancelShape()
        if (entity == null || currentEditor == null || start == null || end == null) return
        if (fogShape == FogShape.BRUSH || !tool.editsFog) return

        val (x0, y0) = mapToFogPoint(entity, start)
        val (x1, y1) = mapToFogPoint(entity, end)
        // A tap rather than a drag: nothing to fill.
        if (abs(x1 - x0) < 1f || abs(y1 - y0) < 1f) return

        val op = FogOp(
            reveal = tool == MapTool.REVEAL,
            radius = 0f,
            softness = brushSoftness,
            pts = listOf(x0, y0, x1, y1),
            shape = fogShape,
        )
        val seq = currentEditor.applyOnce(op)
        recordEdit(Layer.FOG)
        fogVersion++
        app.displayHub.sendFogOps(seq, listOf(op))
        refreshHistoryFlags()
        scheduleFogSave()
    }

    private fun mapToFogPoint(entity: MapEntity, point: Pair<Float, Float>): Pair<Float, Float> =
        (point.first * entity.fogW / entity.imageW) to (point.second * entity.fogH / entity.imageH)

    fun revealAll() = fill(fogged = false)

    fun hideAll() = fill(fogged = true)

    private fun fill(fogged: Boolean) {
        val currentEditor = editor ?: return
        val seq = currentEditor.fill(fogged)
        recordEdit(Layer.FOG)
        fogVersion++
        app.displayHub.sendFogFill(seq, fogged)
        refreshHistoryFlags()
        scheduleFogSave()
    }

    // --- drawing --------------------------------------------------------

    /**
     * Opens a line, shape or arrow -- or an erase, a move or a resize -- under
     * the finger. False when the finger landed on nothing the select tool can
     * take hold of: that gesture is the canvas's to pan with.
     */
    fun beginDraw(screenX: Float, screenY: Float): Boolean {
        if (tool != MapTool.DRAW) return false
        if (drawTool == DrawTool.SELECT) return beginSelectDrag(screenX, screenY)
        val kind = drawTool.kind
        if (kind == null) {
            drawingLayer.beginErase()
            eraseAt(screenX, screenY)
            return true
        }
        val (mx, my) = screenToMap(screenX, screenY)
        drawingLayer.begin(kind, drawColor, drawWidth / scale(), mx, my)
        refreshDrawings()
        startDrawFlushing()
        return true
    }

    /** What the finger holds of the selected drawing, while moving or resizing it. */
    private var editGrip: Grip? = null

    /** Where, in map pixels, the finger took hold. */
    private var editFrom: Pair<Float, Float> = 0f to 0f

    /**
     * A handle or the body of the selected drawing takes priority, so a
     * drawing on top of another can still be dragged by its frame. Otherwise
     * the topmost line under the finger is selected and moved straight away;
     * a touch on empty map drops the selection.
     */
    private fun beginSelectDrag(screenX: Float, screenY: Float): Boolean {
        val (mx, my) = screenToMap(screenX, screenY)
        val s = scale()
        val grip = drawingLayer.items.firstOrNull { it.id == selectedDrawingId }
            ?.gripAt(mx, my, pad = SELECTION_PAD_PX / s, reach = SELECTION_HANDLE_REACH_PX / s)
            ?: drawingLayer.hitTest(mx, my, ERASER_RADIUS_PX / s)?.let { hit ->
                selectedDrawingId = hit.id
                Grip.MOVE
            }
        val id = selectedDrawingId
        if (grip == null || id == null || !drawingLayer.beginEdit(id)) {
            selectedDrawingId = null
            return false
        }
        editGrip = grip
        editFrom = mx to my
        startDrawFlushing()
        return true
    }

    fun updateDraw(screenX: Float, screenY: Float) {
        editGrip?.let { grip ->
            val (mx, my) = screenToMap(screenX, screenY)
            val (fromX, fromY) = editFrom
            val minSize = MIN_RESIZE_PX / scale()
            drawingLayer.updateEdit { it.dragged(grip, mx - fromX, my - fromY, minSize) }
            refreshDrawings()
            return
        }
        if (drawTool == DrawTool.ERASER) {
            eraseAt(screenX, screenY)
            return
        }
        val (mx, my) = screenToMap(screenX, screenY)
        drawingLayer.extend(mx, my, minStep = PEN_MIN_STEP_PX / scale())
        refreshDrawings()
    }

    /** Commits what the finger drew, or closes the erase, as one undo step. */
    fun endDraw() {
        stopDrawFlushing()
        if (editGrip != null) {
            editGrip = null
            val result = drawingLayer.commitEdit()
            result.message?.let { app.displayHub.sendDrawing(it) }
            refreshDrawings()
            if (result.changed) drawingsEdited()
            return
        }
        if (eraserAt != null || drawTool == DrawTool.ERASER) {
            eraserAt = null
            if (drawingLayer.endErase()) drawingsEdited()
            return
        }
        val message = drawingLayer.commit() ?: return
        app.displayHub.sendDrawing(message)
        refreshDrawings()
        if (message is DrawUpsertMessage) drawingsEdited()
    }

    /** Abandons a half-drawn shape, e.g. when a second finger starts a pinch. */
    fun cancelDraw() {
        stopDrawFlushing()
        if (editGrip != null) {
            editGrip = null
            drawingLayer.cancelEdit()?.let { app.displayHub.sendDrawing(it) }
        }
        eraserAt = null
        if (drawingLayer.endErase()) drawingsEdited()
        drawingLayer.cancel()?.let { app.displayHub.sendDrawing(it) }
        refreshDrawings()
    }

    private fun eraseAt(screenX: Float, screenY: Float) {
        val (mx, my) = screenToMap(screenX, screenY)
        eraserAt = mx to my
        drawingLayer.eraseAt(mx, my, ERASER_RADIUS_PX / scale())?.let {
            app.displayHub.sendDrawing(it)
            refreshDrawings()
        }
    }

    /** Removes every drawing from this map, undoably. */
    fun clearDrawings() {
        cancelDraw()
        if (!drawingLayer.clear()) return
        app.displayHub.sendDrawing(DrawSetMessage(emptyList()))
        refreshDrawings()
        drawingsEdited()
    }

    /**
     * Streams the drawing under the finger on the same 40 ms beat as fog
     * strokes, so the players watch a line being drawn rather than seeing it
     * appear all at once.
     */
    private fun startDrawFlushing() {
        drawFlushJob?.cancel()
        drawFlushJob = viewModelScope.launch {
            while (isActive) {
                drawingLayer.flush()?.let { app.displayHub.sendDrawing(it) }
                delay(STROKE_FLUSH_MS)
            }
        }
    }

    private fun stopDrawFlushing() {
        drawFlushJob?.cancel()
        drawFlushJob = null
    }

    private fun refreshDrawings() {
        drawings = drawingLayer.visible
    }

    private fun drawingsEdited() {
        recordEdit(Layer.DRAWINGS)
        refreshHistoryFlags()
        scheduleDrawingsSave()
    }

    private fun scheduleDrawingsSave() {
        drawingsSaveJob?.cancel()
        drawingsSaveJob = viewModelScope.launch {
            delay(FOG_SAVE_DEBOUNCE_MS)
            app.repository.writeDrawings(mapId, drawingLayer.items)
        }
    }

    // --- history ----------------------------------------------------------

    /** The two things undo can step back through. */
    private enum class Layer { FOG, DRAWINGS }

    /**
     * Which layer each undo step belongs to, oldest first.
     *
     * Fog and drawings keep their own snapshots -- a PNG and a list are not
     * the same kind of thing -- but the DM has one pair of undo and redo
     * buttons and expects them to step back through *whatever they did last*.
     * These two queues are that shared timeline; each layer only knows how
     * to undo its own steps.
     */
    private val undoOrder = ArrayDeque<Layer>()
    private val redoOrder = ArrayDeque<Layer>()

    /** Notes a new edit on [layer], which ends the redo future on both layers. */
    private fun recordEdit(layer: Layer) {
        undoOrder.addLast(layer)
        while (undoOrder.size > MAX_UNDO_ORDER) undoOrder.removeFirst()
        redoOrder.clear()
        // The edited layer has already dropped its own redo branch.
        when (layer) {
            Layer.FOG -> drawingLayer.clearRedo()
            Layer.DRAWINGS -> editor?.clearRedo()
        }
    }

    fun undo() {
        cancelDraw()
        val layer = takeLayer(undoOrder, ::canUndoLayer) ?: return
        if (undoLayer(layer)) redoOrder.addLast(layer)
        refreshHistoryFlags()
    }

    fun redo() {
        cancelDraw()
        val layer = takeLayer(redoOrder, ::canRedoLayer) ?: return
        if (redoLayer(layer)) undoOrder.addLast(layer)
        refreshHistoryFlags()
    }

    /**
     * The layer whose step comes next. Entries whose layer has no history
     * left -- the fog trims its snapshots to 30 -- are skipped rather than
     * swallowing a tap; if the timeline runs dry first, any layer that still
     * has something to give is used.
     */
    private fun takeLayer(order: ArrayDeque<Layer>, has: (Layer) -> Boolean): Layer? {
        while (order.isNotEmpty()) {
            val layer = order.removeLast()
            if (has(layer)) return layer
        }
        return Layer.entries.firstOrNull(has)
    }

    private fun canUndoLayer(layer: Layer): Boolean = when (layer) {
        Layer.FOG -> editor?.canUndo == true
        Layer.DRAWINGS -> drawingLayer.canUndo
    }

    private fun canRedoLayer(layer: Layer): Boolean = when (layer) {
        Layer.FOG -> editor?.canRedo == true
        Layer.DRAWINGS -> drawingLayer.canRedo
    }

    private fun undoLayer(layer: Layer): Boolean = when (layer) {
        Layer.FOG -> {
            val currentEditor = editor
            val seq = currentEditor?.undo()
            if (currentEditor != null && seq != null) {
                fogVersion++
                // Undo cannot be expressed as an op, so the whole mask goes over.
                app.displayHub.sendFogSnapshot(seq, currentEditor.mask.toPng())
                scheduleFogSave()
                true
            } else {
                false
            }
        }
        Layer.DRAWINGS -> drawingLayer.undo().also { if (it) drawingsRestored() }
    }

    private fun redoLayer(layer: Layer): Boolean = when (layer) {
        Layer.FOG -> {
            val currentEditor = editor
            val seq = currentEditor?.redo()
            if (currentEditor != null && seq != null) {
                fogVersion++
                app.displayHub.sendFogSnapshot(seq, currentEditor.mask.toPng())
                scheduleFogSave()
                true
            } else {
                false
            }
        }
        Layer.DRAWINGS -> drawingLayer.redo().also { if (it) drawingsRestored() }
    }

    /** After undo or redo the list is small, so it simply goes over whole. */
    private fun drawingsRestored() {
        app.displayHub.sendDrawing(DrawSetMessage(drawingLayer.visible))
        refreshDrawings()
        scheduleDrawingsSave()
    }

    private fun refreshHistoryFlags() {
        canUndo = editor?.canUndo == true || drawingLayer.canUndo
        canRedo = editor?.canRedo == true || drawingLayer.canRedo
    }

    /** Coalesces rapid edits into one write instead of hammering flash. */
    private fun scheduleFogSave() {
        fogSaveJob?.cancel()
        fogSaveJob = viewModelScope.launch {
            delay(FOG_SAVE_DEBOUNCE_MS)
            saveFogNow()
        }
    }

    suspend fun saveFogNow() {
        val png = withContext(Dispatchers.Main) { editor?.mask?.toPng() } ?: return
        app.repository.writeFogPng(mapId, png)
    }

    // --- grid, calibration, curtain ---------------------------------------

    fun toggleGrid() {
        val entity = map.value ?: return
        gridEnabled = !gridEnabled
        viewModelScope.launch {
            app.repository.updateMap(entity.copy(gridEnabled = gridEnabled))
            pushGrid(entity.copy(gridEnabled = gridEnabled))
        }
    }

    /**
     * Records how big a battle square is by having the DM drag across one
     * known square. [distanceMapPx] is that drag length; [squares] lets them
     * span several squares for better precision.
     */
    fun calibrate(distanceMapPx: Float, squares: Float, offsetX: Float, offsetY: Float) {
        val entity = map.value ?: return
        if (distanceMapPx <= 1f || squares <= 0f) return
        val perSquare = distanceMapPx / squares
        viewModelScope.launch {
            val updated = entity.copy(
                pxPerSquare = perSquare,
                gridOffsetX = offsetX,
                gridOffsetY = offsetY,
                gridEnabled = true,
            )
            app.repository.updateMap(updated)
            gridEnabled = true
            pushGrid(updated)
            cancelCalibration()
        }
    }

    /** Nudges the grid so its lines land on the ones drawn into the map art. */
    fun setGridOffset(offsetX: Float, offsetY: Float) {
        val entity = map.value ?: return
        viewModelScope.launch {
            val updated = entity.copy(gridOffsetX = offsetX, gridOffsetY = offsetY)
            app.repository.updateMap(updated)
            pushGrid(updated)
        }
    }

    private fun pushGrid(entity: MapEntity) {
        app.displayHub.setGrid(
            GridMessage(
                enabled = entity.gridEnabled && entity.pxPerSquare > 1f,
                pxPerSquare = entity.pxPerSquare,
                offsetX = entity.gridOffsetX,
                offsetY = entity.gridOffsetY,
            )
        )
    }

    fun toggleAnimate() {
        animating = !animating
        app.displayHub.setAnimate(AnimateMessage(animating))
        viewModelScope.launch { app.settings.setAnimateMaps(animating) }
    }

    fun toggleBlank() {
        blanked = !blanked
        viewModelScope.launch {
            val text = app.settings.flow.first().blankText
            app.displayHub.setBlank(BlankMessage(blanked, text))
        }
    }

    // Named update* rather than set*: `setBrushSoftness(Float)` is the JVM
    // signature Kotlin generates for the property itself, so declaring both
    // would be a platform declaration clash.

    fun updateBrushSize(value: Float) {
        brushSize = value.coerceIn(0f, 1f)
        viewModelScope.launch { app.settings.setBrushSize(brushSize) }
    }

    fun updateBrushSoftness(value: Float) {
        brushSoftness = value
        viewModelScope.launch { app.settings.setBrushSoftness(value) }
    }

    fun consumeError() {
        _error.value = null
    }

    override fun onCleared() {
        super.onCleared()
        strokeFlushJob?.cancel()
        fogSaveJob?.cancel()
        drawFlushJob?.cancel()
        drawingsSaveJob?.cancel()
        viewSaveJob?.cancel()
        if (viewTouched && !_loading.value && map.value != null) {
            val v = view
            app.appScope.launch { app.repository.writeView(mapId, SavedView(v.cx, v.cy, v.halfH)) }
        }
        // Best effort: the scope is already cancelled, so use the app scope.
        val currentEditor = editor
        if (currentEditor != null) {
            val png = currentEditor.mask.toPng()
            app.appScope.launch { app.repository.writeFogPng(mapId, png) }
        }
        if (drawingsLoaded) {
            val items = drawingLayer.items
            app.appScope.launch { app.repository.writeDrawings(mapId, items) }
        }
    }

    companion object {
        /** Deepest zoom, in map pixels of visible half-height. */
        private const val MIN_HALF_H = 40f

        /** A little air around the map when fitting it to the screen. */
        private const val FIT_MARGIN = 1.04f

        /** 25 Hz: smooth to watch, and well within what a Chromecast absorbs. */
        private const val STROKE_FLUSH_MS = 40L

        private const val FOG_SAVE_DEBOUNCE_MS = 1_200L

        private const val VIEW_SAVE_DEBOUNCE_MS = 800L

        /** ~60 Hz, so the ping animation is smooth under the finger. */
        private const val PING_FRAME_MS = 16L

        /**
         * Screen pixels a finger must move before a pen line gains a point.
         * Finer than the eye can see, coarse enough to drop the jitter of a
         * resting finger.
         */
        private const val PEN_MIN_STEP_PX = 1.5f

        /** In screen pixels: how small a resize can squash a drawing. */
        private const val MIN_RESIZE_PX = 12f

        /** Room for both layers' full histories, 30 fog + 50 drawing steps. */
        private const val MAX_UNDO_ORDER = 100

        fun factory(mapId: String): ViewModelProvider.Factory = viewModelFactory {
            initializer { MapViewModel(application(this), mapId) }
        }
    }
}
