package app.vela.ui.map

import app.vela.ui.AppTune
import org.maplibre.android.maps.Style
import java.util.WeakHashMap

/**
 * The ground of a drive (SPEC 4.7, Frame rate): land, parks, woods, water and roads. The fills in
 * [LAYERS] say what a piece of land is used for, which a driver does not read off the map, and each is a
 * draw for every tile in view, on every frame.
 *
 * They leave by their maximum zoom, so whatever else shows or hides one (satellite, a map look) keeps
 * its say. A zoom range lays nothing out by itself, and a tile that loads during the drive has no shapes
 * for them, so [apply] goes before a change of visibility in the same source, which lays its tiles out
 * again: the drive's own label and trail layers.
 */
internal object DriveGround {
    /** Below any zoom the map reaches. */
    private const val PARKED = -1f

    val LAYERS = listOf(
        "vela-commercial", "vela-plaza", "vela-pitch", "vela-wetland", "landuse_pitch", "landuse_track",
        "landuse_cemetery", "landuse_hospital", "landuse_school",
    )

    /** The maximum zooms to put back, per loaded style. */
    private val parked = WeakHashMap<Style, Map<String, Float>>()

    /** Main thread. */
    fun apply(style: Style, driving: Boolean) {
        val away = driving && AppTune.on("driveGround", true)
        if (away == (style in parked)) return
        if (away) {
            parked[style] = LAYERS.mapNotNull { id ->
                style.getLayer(id)?.let { l -> (id to l.maxZoom).also { l.maxZoom = PARKED } }
            }.toMap()
        } else {
            parked.remove(style)?.forEach { (id, max) -> style.getLayer(id)?.maxZoom = max }
        }
    }
}
