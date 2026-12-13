package com.rpgmaps.tabletop.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.rpgmaps.tabletop.ui.map.BrushSize
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/** App-wide preferences. Per-map settings live on [com.rpgmaps.tabletop.data.db.MapEntity]. */
class AppSettings(private val context: Context) {

    data class Snapshot(
        val displayMaxDim: Int = ImageImporter.DEFAULT_DISPLAY_MAX_DIM,
        /** Physical diagonal of the table TV, used by scale-to-life mode. */
        val tvDiagonalInches: Float = 43f,
        /** Reveal/Hide brush slider position, 0..1; see [com.rpgmaps.tabletop.ui.map.BrushSize]. */
        val brushSize: Float = BrushSize.DEFAULT_POSITION,
        val brushSoftness: Float = 0.35f,
        val blankText: String = "",
        val serverPort: Int = DEFAULT_PORT,
        /**
         * Quarter-turns clockwise applied to both the player view and the DM's
         * own canvas, 0..3.
         *
         * Global rather than per-map because it models where the DM sits
         * relative to a TV lying flat on the table, which does not change from
         * one map to the next. Keeping it out of the database also avoids a
         * schema migration on a library people already have maps in.
         */
        val rotationQuarters: Int = 0,
        /**
         * Quarter-turns applied to the map artwork itself, on both screens.
         * Separate from [rotationQuarters]: that one says how the TV is
         * standing, this one says which way the map should face on it.
         */
        val mapRotationQuarters: Int = 0,
        /** `#AARRGGBB`, as it goes on the wire. */
        val drawColor: String = DEFAULT_DRAW_COLOR,
        /** Screen pixels on the DM's canvas at the moment a line is drawn. */
        val drawWidth: Float = DEFAULT_DRAW_WIDTH,
        /** Order of maps and folders in the library. */
        val librarySort: LibrarySort = LibrarySort.DEFAULT,
        /**
         * Whether a map's effects (fire, smoke, bobbing lily pads...) play on
         * the TV. Global, like rotation: it is about the TV that runs them,
         * and a slow TV stick is slow for every map.
         */
        val animateMaps: Boolean = true,
        /**
         * Frame each map to the TV's box rather than to the tablet's screen:
         * the whole map as large as the TV allows. See [com.rpgmaps.tabletop.ui.map.TvFit].
         */
        val fitToTv: Boolean = false,
    )

    val flow: Flow<Snapshot> = context.settingsStore.data.map { p ->
        Snapshot(
            displayMaxDim = p[KEY_DISPLAY_MAX_DIM] ?: ImageImporter.DEFAULT_DISPLAY_MAX_DIM,
            tvDiagonalInches = p[KEY_TV_DIAGONAL] ?: 43f,
            brushSize = (p[KEY_BRUSH_SIZE] ?: BrushSize.DEFAULT_POSITION).coerceIn(0f, 1f),
            brushSoftness = p[KEY_BRUSH_SOFTNESS] ?: 0.35f,
            blankText = p[KEY_BLANK_TEXT] ?: "",
            serverPort = p[KEY_SERVER_PORT] ?: DEFAULT_PORT,
            rotationQuarters = (p[KEY_ROTATION] ?: 0).mod(4),
            mapRotationQuarters = (p[KEY_MAP_ROTATION] ?: 0).mod(4),
            drawColor = p[KEY_DRAW_COLOR] ?: DEFAULT_DRAW_COLOR,
            drawWidth = p[KEY_DRAW_WIDTH] ?: DEFAULT_DRAW_WIDTH,
            librarySort = LibrarySort.fromKey(p[KEY_LIBRARY_SORT]),
            animateMaps = p[KEY_ANIMATE_MAPS] ?: true,
            fitToTv = p[KEY_FIT_TO_TV] ?: false,
        )
    }

    suspend fun setDisplayMaxDim(value: Int) = put(KEY_DISPLAY_MAX_DIM, value)
    suspend fun setTvDiagonalInches(value: Float) = put(KEY_TV_DIAGONAL, value)
    suspend fun setBrushSize(value: Float) = put(KEY_BRUSH_SIZE, value.coerceIn(0f, 1f))
    suspend fun setBrushSoftness(value: Float) = put(KEY_BRUSH_SOFTNESS, value)
    suspend fun setBlankText(value: String) = put(KEY_BLANK_TEXT, value)
    suspend fun setServerPort(value: Int) = put(KEY_SERVER_PORT, value)
    suspend fun setRotationQuarters(value: Int) = put(KEY_ROTATION, value.mod(4))
    suspend fun setMapRotationQuarters(value: Int) = put(KEY_MAP_ROTATION, value.mod(4))
    suspend fun setDrawColor(value: String) = put(KEY_DRAW_COLOR, value)
    suspend fun setDrawWidth(value: Float) = put(KEY_DRAW_WIDTH, value)
    // Stored by name, so reordering the enum cannot change anyone's choice.
    suspend fun setLibrarySort(value: LibrarySort) = put(KEY_LIBRARY_SORT, value.name)
    suspend fun setAnimateMaps(value: Boolean) = put(KEY_ANIMATE_MAPS, value)
    suspend fun setFitToTv(value: Boolean) = put(KEY_FIT_TO_TV, value)

    private suspend fun <T> put(key: Preferences.Key<T>, value: T) {
        context.settingsStore.edit { it[key] = value }
    }

    companion object {
        /** Well above 1024 so no root privileges are needed, and easy to type. */
        const val DEFAULT_PORT = 8770

        /** Red: reads against almost any map art, and means "look here". */
        const val DEFAULT_DRAW_COLOR = "#FFE53935"
        const val DEFAULT_DRAW_WIDTH = 8f

        private val KEY_DISPLAY_MAX_DIM = intPreferencesKey("display_max_dim")
        private val KEY_TV_DIAGONAL = floatPreferencesKey("tv_diagonal_inches")
        // A new key rather than reusing "brush_radius_map_px": that one held map
        // pixels, which read as a slider position would be a giant brush.
        private val KEY_BRUSH_SIZE = floatPreferencesKey("brush_size")
        private val KEY_BRUSH_SOFTNESS = floatPreferencesKey("brush_softness")
        private val KEY_BLANK_TEXT = stringPreferencesKey("blank_text")
        private val KEY_SERVER_PORT = intPreferencesKey("server_port")
        private val KEY_ROTATION = intPreferencesKey("rotation_quarters")
        private val KEY_MAP_ROTATION = intPreferencesKey("map_rotation_quarters")
        private val KEY_DRAW_COLOR = stringPreferencesKey("draw_color")
        private val KEY_DRAW_WIDTH = floatPreferencesKey("draw_width")
        private val KEY_LIBRARY_SORT = stringPreferencesKey("library_sort")
        private val KEY_ANIMATE_MAPS = booleanPreferencesKey("animate_maps")
        private val KEY_FIT_TO_TV = booleanPreferencesKey("fit_to_tv")
    }
}
