package com.rpgmaps.tabletop.data

import kotlinx.serialization.Serializable

/** A map's last framing on the tablet, in map pixels, so it reopens where it was left. */
@Serializable
data class SavedView(val cx: Float, val cy: Float, val halfH: Float)
