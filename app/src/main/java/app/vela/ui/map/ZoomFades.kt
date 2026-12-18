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
        "highway-shield-non-us", "road_shield_us", "highway-shield-us-interstate", "vela-exit-shield",
        "airport", "label_other", "label_village", "label_town",
        "poi_r1", "poi_r7", "poi_r20", "poi_transit", "vela-osm-parking",
        "road_one_way_arrow", "road_one_way_arrow_opposite",
    )
    val FILLS = listOf("vela-wetland", "vela-commercial", "vela-pitch", "aeroway_fill")
    /** Detail fill layers whose features arrive at higher tile zooms with minZoom=0 in the base style. */
    val DETAIL_FILLS = listOf(
        "landuse_pitch" to 13.0f,
        "landuse_track" to 13.0f,
        "landuse_cemetery" to 11.8f,
        "landuse_hospital" to 11.8f,
        "landuse_school" to 11.8f,
        "vela-plaza" to 13.6f,
    )
    val LINES = listOf(
        "vela-trails", "vela-bikeroutes", "aeroway_runway", "aeroway_taxiway",
        "road_service_track", "road_service_track_casing",
        "road_minor", "road_minor_casing",
        "road_link", "road_link-1w", "road_link_casing", "road_link_casing-1w",
        "road_motorway_link", "road_motorway_link-1w",
        "road_motorway_link_casing", "road_motorway_link_casing-1w",
        "bridge_street", "bridge_street_casing",
        "bridge_service_track", "bridge_service_track_casing",
        "bridge_link", "bridge_link-1w", "bridge_link_casing", "bridge_link_casing-1w",
        "tunnel_minor", "tunnel_street_casing",
        "tunnel_service_track", "tunnel_service_track_casing",
        "tunnel_link", "tunnel_link-1w", "tunnel_link_casing", "tunnel_link_casing-1w",
        "road_major_rail", "bridge_major_rail", "tunnel_major_rail",
        "boundary_3",
    )

    fun on(): Boolean = app.vela.ui.AppTune.on("zoomFades", true)

    /** 0 at [from], [full] from [span] above it. */
    fun rise(from: Float, full: Float = 1f, span: Float = SPAN): Expression = Expression.interpolate(
        Expression.linear(), Expression.zoom(), Expression.stop(from, 0f), Expression.stop(from + span, full),
    )

    /** [full] up to [from], 0 from [span] above it. */
    fun fall(from: Float, full: Float = 1f, span: Float = SPAN): Expression = Expression.interpolate(
        Expression.linear(), Expression.zoom(), Expression.stop(from, full), Expression.stop(from + span, 0f),
    )

    private fun scalarOpacity(l: FillLayer): Float? {
        val op = l.fillOpacity
        if (op.isExpression) return null
        return op.value ?: 1f
    }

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
                val full = scalarOpacity(l) ?: return@let
                if (l.minZoom > 0f) l.setProperties(PropertyFactory.fillOpacity(rise(l.minZoom, full)))
            }
        }
        DETAIL_FILLS.forEach { (id, from) ->
            (style.getLayer(id) as? FillLayer)?.let { l ->
                val full = scalarOpacity(l) ?: return@let
                l.setProperties(PropertyFactory.fillOpacity(rise(from, full, 0.6f)))
            }
        }
        // Small grass and wood patches enter OpenMapTiles around z10-12; ramp from partial to full
        // opacity so newly revealed neighborhood greens blend softly instead of popping at full saturation.
        (style.getLayer("landcover_grass") as? FillLayer)?.let { l ->
            val full = scalarOpacity(l) ?: return@let
            l.setProperties(
                PropertyFactory.fillOpacity(
                    Expression.interpolate(
                        Expression.linear(), Expression.zoom(),
                        Expression.stop(10.5f, full * 0.4f),
                        Expression.stop(12.4f, full),
                    ),
                ),
            )
        }
        (style.getLayer("landcover_wood") as? FillLayer)?.let { l ->
            val full = scalarOpacity(l) ?: return@let
            l.setProperties(
                PropertyFactory.fillOpacity(
                    Expression.interpolate(
                        Expression.linear(), Expression.zoom(),
                        Expression.stop(10.0f, full * 0.65f),
                        Expression.stop(12.0f, full),
                    ),
                ),
            )
        }
        // Residential tint ends at z12 in Liberty; extend maxZoom slightly and fade out instead of popping.
        (style.getLayer("landuse_residential") as? FillLayer)?.let { l ->
            val full = scalarOpacity(l) ?: return@let
            if (l.maxZoom in 11.5f..12.5f) {
                l.maxZoom = 12.6f
                l.setProperties(PropertyFactory.fillOpacity(fall(11.4f, full, 1.0f)))
            }
        }
        LINES.forEach { id ->
            (style.getLayer(id) as? LineLayer)?.let { l ->
                if (l.minZoom > 0f && !l.lineOpacity.isExpression) {
                    val full = l.lineOpacity.value ?: 1f
                    l.setProperties(PropertyFactory.lineOpacity(rise(l.minZoom, full)))
                }
            }
        }
        (style.getLayer("waterway_other") as? LineLayer)?.let { l ->
            if (!l.lineOpacity.isExpression) {
                val full = l.lineOpacity.value ?: 1f
                l.setProperties(PropertyFactory.lineOpacity(rise(11.6f, full, 0.6f)))
            }
        }
        // Terrain hillshade ends at z16; fade its exaggeration out smoothly over z15.0..16.0.
        (style.getLayer(MapLayerOrder.HILLSHADE) as? org.maplibre.android.style.layers.HillshadeLayer)?.let { l ->
            l.hillshadeExaggerationTransition = org.maplibre.android.style.layers.TransitionOptions(300, 0)
            val ex = l.hillshadeExaggeration
            if (!ex.isExpression) {
                val full = ex.value ?: 0.32f
                l.setProperties(PropertyFactory.hillshadeExaggeration(fall(15.0f, full, 1.0f)))
            }
        }
    }
}
