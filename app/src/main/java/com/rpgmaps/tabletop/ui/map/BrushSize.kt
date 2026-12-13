package com.rpgmaps.tabletop.ui.map

/**
 * The Reveal/Hide brush size, as a position on its slider (0..1), turned into
 * a radius on a particular map.
 *
 * Relative to the map rather than in map pixels, so the same setting covers
 * the same share of any map whatever its resolution. At the top of the slider
 * the brush is a quarter of the map's shorter side across; at the bottom it is
 * a small dab. The curve is squared so most of the slider's travel goes to the
 * small sizes used for careful reveals, instead of to giant ones.
 */
object BrushSize {
    /** Brush diameter at the top of the slider, as a share of the map's shorter side. */
    const val MAX_DIAMETER = 0.25f

    /** Brush diameter at the bottom of the slider. */
    const val MIN_DIAMETER = 0.008f

    /** Default slider position: a small brush, about 3% of the map across. */
    const val DEFAULT_POSITION = 0.3f

    fun radiusMapPx(position: Float, imageW: Int, imageH: Int): Float {
        val p = position.coerceIn(0f, 1f)
        val diameter = MIN_DIAMETER + (MAX_DIAMETER - MIN_DIAMETER) * p * p
        return (diameter * minOf(imageW, imageH) / 2f).coerceAtLeast(1f)
    }
}
