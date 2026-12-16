package app.vela.ui.map

import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.FillLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer

/**
 * Basemap layers that come in over part of a zoom level. A layer is drawn from its `minzoom` up and
 * dropped whole below it, with none of the fade a label gets when it loses its place, so every
 * street name (or sports field, or trail) of the view came and went in one frame as the zoom
 * crossed the line. Here the opacity starts at 0 on that line and is full [SPAN] above it.
 * The opacity reads the zoom alone, so no label is placed again for it. Dial `zoomFades` 0 for the
 * hard edges.
 */
internal object ZoomFades {
    const val SPAN = 0.4f

    val LABELS = listOf(
        "highway-name-path", "highway-name-minor", "highway-name-major", "waterway_line_label",
        "highway-shield-non-us", "road_shield_us", "highway-shield-us-interstate",
        "airport", "label_other", "label_village", "label_town",
        "poi_r1", "poi_r7", "poi_r20", "poi_transit",
        "road_one_way_arrow", "road_one_way_arrow_opposite",
    )
    val FILLS = listOf("vela-wetland", "vela-commercial", "vela-pitch", "aeroway_fill")
    val LINES = listOf("vela-trails", "vela-bikeroutes", "aeroway_runway", "aeroway_taxiway")

    fun on(): Boolean = app.vela.ui.AppTune.on("zoomFades", true)

    /** 0 at [from], [full] from [SPAN] above it. */
    fun rise(from: Float, full: Float = 1f): Expression = Expression.interpolate(
        Expression.linear(), Expression.zoom(), Expression.stop(from, 0f), Expression.stop(from + SPAN, full),
    )

    /** After a palette, which sets the fills' opacities flat, and after the last `minZoom` change. */
    fun apply(style: StyleLayers) {
        if (!on()) return
        LABELS.forEach { id ->
            (style.getLayer(id) as? SymbolLayer)?.let { l ->
                if (l.minZoom > 0f) l.setProperties(PropertyFactory.textOpacity(rise(l.minZoom)), PropertyFactory.iconOpacity(rise(l.minZoom)))
            }
        }
        FILLS.forEach { id ->
            (style.getLayer(id) as? FillLayer)?.let { l ->
                val full = l.fillOpacity.takeIf { it.isValue }?.value ?: return@let
                if (l.minZoom > 0f) l.setProperties(PropertyFactory.fillOpacity(rise(l.minZoom, full)))
            }
        }
        LINES.forEach { id ->
            (style.getLayer(id) as? LineLayer)?.let { l ->
                if (l.minZoom > 0f) l.setProperties(PropertyFactory.lineOpacity(rise(l.minZoom)))
            }
        }
    }
}
