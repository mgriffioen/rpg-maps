package com.rpgmaps.tabletop.ui.map

/**
 * Framing for "Fit map to screen" once a TV is connected: the whole map inside the TV's
 * box, as large as it will go. A map the TV's shape fills it edge to edge; a
 * narrower one (4:3 on a 16:9 TV) fills the height with bars at the sides; a
 * wider one fills the width, so nothing is ever cut off.
 */
object TvFit {
    /** Half the map height the TV must show; [tvAspect] is map pixels across per pixel down. */
    fun halfH(imageW: Int, imageH: Int, tvAspect: Float): Float {
        val aspect = if (tvAspect.isFinite() && tvAspect > 0f) tvAspect else 16f / 9f
        return maxOf(imageH / 2f, imageW / 2f / aspect)
    }
}
