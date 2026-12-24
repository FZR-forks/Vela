package app.vela.ui.map

import app.vela.ui.AppTune
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.FillExtrusionLayer
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.HeatmapLayer
import org.maplibre.android.style.layers.Layer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonOptions
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.FeatureCollection
import java.util.WeakHashMap

/**
 * Takes a GeoJSON source with nothing in it out of the frame (SPEC 6.3, MapLibre behavior).
 *
 * For every source with a layer in its zoom range MapLibre works out the tiles in view, on every
 * frame, holds an empty tile for each, and runs the source's layers over them. Vela keeps some forty
 * sources, most of them empty at any one time. While a source is empty its layers' maximum zoom is
 * [PARKED], below any the map reaches, and MapLibre skips both. A zoom range is not a layout
 * property, so parking a source and bringing it back lay nothing out.
 *
 * Feed a source through [feed] and this follows. Main thread only.
 */
internal object IdleSources {
    private const val PARKED = -1f

    /** One loaded style: which sources hold data, and the maximum zooms to put back. */
    private class Sheet {
        val filled = HashMap<String, Boolean>()
        val parked = HashMap<String, List<Pair<String, Float>>>()
        var layersOf: Map<String, List<String>> = emptyMap()
        /** A source was made since the last [settle]. */
        var fresh = false
    }

    private val sheets = WeakHashMap<Style, Sheet>()

    /** [source] was just made. Its layers come after it, so one with nothing in it is parked by [settle]. */
    fun made(style: Style, source: String, empty: Boolean) {
        sheets.getOrPut(style) { Sheet() }.run { filled[source] = !empty; parked -= source; fresh = fresh || empty }
    }

    /** Parks what was made empty and never fed. After a pass that adds sources and layers. */
    fun settle(style: Style) {
        val sheet = sheets[style]?.takeIf { it.fresh } ?: return
        sheet.fresh = false
        if (!AppTune.on("idleSources", true)) return
        index(style, sheet)
        for ((source, full) in sheet.filled) if (!full && source !in sheet.parked) park(style, sheet, source)
    }

    /** [source] is about to hold data, or nothing ([empty]). False when it holds nothing already, so
     *  there is nothing to send. */
    fun fed(style: Style, source: String, empty: Boolean): Boolean {
        val sheet = sheets.getOrPut(style) { Sheet() }
        val was = sheet.filled.put(source, !empty)
        if (!empty) {
            sheet.parked.remove(source)?.forEach { (id, max) -> style.getLayer(id)?.maxZoom = max }
            return true
        }
        if (was == false) return false
        if (AppTune.on("idleSources", true)) {
            if (source !in sheet.layersOf) index(style, sheet)
            park(style, sheet, source)
        }
        return true
    }

    private fun index(style: Style, sheet: Sheet) {
        sheet.layersOf = style.layers.groupBy({ sourceOf(it) }, { it.id })
    }

    private fun park(style: Style, sheet: Sheet, source: String) {
        val layers = sheet.layersOf[source] ?: return
        sheet.parked[source] = layers.mapNotNull { id ->
            style.getLayer(id)?.let { l -> (id to l.maxZoom).also { l.maxZoom = PARKED } }
        }
    }

    private fun sourceOf(l: Layer): String = when (l) {
        is SymbolLayer -> l.sourceId
        is LineLayer -> l.sourceId
        is FillLayer -> l.sourceId
        is CircleLayer -> l.sourceId
        is FillExtrusionLayer -> l.sourceId
        is HeatmapLayer -> l.sourceId
        else -> ""
    }
}

/** Adds a GeoJSON source holding [data]. An empty one is out of the frame until it is fed ([IdleSources]). */
internal fun Style.addFedSource(id: String, options: GeoJsonOptions = GeoJsonOptions(), data: FeatureCollection? = null) {
    addSource(if (data == null) GeoJsonSource(id, options) else GeoJsonSource(id, data, options))
    IdleSources.made(this, id, data?.features().isNullOrEmpty())
}

/** Gives the GeoJSON source [id] its data. An empty one is taken out of the frame ([IdleSources]). */
internal fun Style.feed(id: String, data: FeatureCollection) {
    val source = getSourceAs<GeoJsonSource>(id) ?: return
    if (IdleSources.fed(this, id, data.features().isNullOrEmpty())) source.setGeoJson(data)
}
