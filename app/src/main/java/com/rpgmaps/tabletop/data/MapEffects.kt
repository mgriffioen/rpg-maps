package com.rpgmaps.tabletop.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.abs

/**
 * Checks a `.mapfx` effects bundle before it is attached to a map.
 *
 * The tablet never draws effects itself -- the player view does (see
 * docs/ANIMATION.md) -- so this only has to catch the mistakes worth a clear
 * message: a file that is not a bundle at all, one from a newer version of the
 * format, or one made for a different map. Effects are placed in the pixels of
 * the image they were made on and scaled to this map's render, so a bundle for
 * a differently shaped image would put the fire in the wrong place.
 */
object MapEffects {

    const val FORMAT = "rpgmaps-fx"
    const val VERSION = 1

    /** Far above any real bundle (Rm 02's is about 650 KB), well below trouble. */
    const val MAX_BYTES = 8 * 1024 * 1024

    /** How far apart the two images' shapes may be before it is a different map. */
    const val ASPECT_TOLERANCE = 0.02

    sealed interface Check {
        data class Ok(val name: String, val effectCount: Int) : Check
        data class Problem(val message: String) : Check
    }

    private val json = Json { ignoreUnknownKeys = true }

    fun check(bytes: ByteArray, mapW: Int, mapH: Int): Check {
        if (bytes.size > MAX_BYTES) return Check.Problem("That file is too big to be a map effects file.")
        val root = runCatching { json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) }.getOrNull()
            as? JsonObject ?: return Check.Problem("That isn't a map effects (.mapfx) file.")

        val format = runCatching { root["format"]?.jsonPrimitive?.content }.getOrNull()
        if (format != FORMAT) return Check.Problem("That isn't a map effects (.mapfx) file.")
        val version = runCatching { root["version"]?.jsonPrimitive?.intOrNull }.getOrNull() ?: 0
        if (version > VERSION) return Check.Problem("That effects file needs a newer version of RPG Maps.")

        val size = root["map"] as? JsonObject
        val w = runCatching { size?.get("w")?.jsonPrimitive?.intOrNull }.getOrNull() ?: 0
        val h = runCatching { size?.get("h")?.jsonPrimitive?.intOrNull }.getOrNull() ?: 0
        if (w <= 0 || h <= 0) return Check.Problem("That effects file doesn't say what size of map it is for.")

        val effects = root["effects"] as? JsonArray
        if (effects.isNullOrEmpty()) return Check.Problem("That effects file has no effects in it.")

        if (mapW > 0 && mapH > 0) {
            val mine = mapW.toDouble() / mapH
            val theirs = w.toDouble() / h
            if (abs(theirs - mine) / mine > ASPECT_TOLERANCE) {
                return Check.Problem("Those effects were made for a $w × $h map, a different shape from this one.")
            }
        }

        val name = runCatching { root["name"]?.jsonPrimitive?.content }.getOrNull().orEmpty()
        return Check.Ok(name, effects.size)
    }
}
