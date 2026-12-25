package app.vela.ui.map

import app.vela.core.model.LatLng
import app.vela.core.model.TravelMode
import kotlin.math.cos
import kotlin.math.max

/**
 * When the map moves to frame a trip. It frames the trip's ends as directions open, the route's
 * line when that comes, and again for another line or another strip of free map, but only when the
 * picture would change by more than a sliver ([GROW], [SHRINK]): a route whose turns arrive after
 * its line is the same trip, and a second flight to the same view costs a flight's worth of tiles
 * and frames.
 */
internal class TripFit {
    class Box(val south: Double, val west: Double, val north: Double, val east: Double) {
        val latSpan get() = north - south
        val lngSpan get() = east - west
    }

    private var line: List<LatLng>? = null

    /** What the map was last sent to, null with no trip up. */
    var framed: Box? = null
        private set
    private var left = 0
    private var top = 0
    private var bottom = 0

    /** Does the map have to move to show [points] with this much of it covered? When it does,
     *  [framed] is the box to go to, and it counts as shown from here on. */
    fun moves(points: List<LatLng>, leftPx: Int, topPx: Int, bottomPx: Int): Boolean {
        val had = framed?.takeIf { leftPx == left && topPx == top && bottomPx == bottom }
        if (had != null && points === line) return false
        val box = boxOf(points) ?: return false
        line = points
        if (had != null && holds(had, box)) return false
        framed = box
        left = leftPx; top = topPx; bottom = bottomPx
        return true
    }

    /** No trip is up any more: the next one is framed whatever it is. */
    fun reset() {
        line = null
        framed = null
    }

    companion object {
        /** How far past the framed box a line may reach, as a share of the box's longer side. The
         *  fit's own margin still has it on screen. */
        const val GROW = 0.04
        /** How much smaller than the framed box a line may be before it is framed closer. */
        const val SHRINK = 0.15
        /** A flight to a trip. */
        const val FLIGHT_MS = 500

        fun boxOf(points: List<LatLng>): Box? {
            if (points.size < 2) return null
            var s = 90.0; var n = -90.0; var w = 180.0; var e = -180.0
            for (p in points) {
                if (p.lat < s) s = p.lat
                if (p.lat > n) n = p.lat
                if (p.lng < w) w = p.lng
                if (p.lng > e) e = p.lng
            }
            return Box(s, w, n, e)
        }

        /** Does a view framed on [have] still frame [want]? */
        fun holds(have: Box, want: Box): Boolean {
            val lngScale = cos(Math.toRadians((have.south + have.north) / 2))
            val span = max(have.latSpan, have.lngSpan * lngScale)
            val grow = span * GROW
            val inside = want.south >= have.south - grow && want.north <= have.north + grow &&
                (have.west - want.west) * lngScale <= grow && (want.east - have.east) * lngScale <= grow
            return inside && max(want.latSpan, want.lngSpan * lngScale) >= span * (1 - SHRINK)
        }

        /** The ends and stops of the trip being planned while it has no line to frame yet, in the
         *  order they are traveled; empty when there is no such trip. */
        fun ends(s: MapUiState): List<LatLng> {
            if (s.transitNav != null || !s.directionsOpen || s.navigating || s.replaying) return emptyList()
            if (if (s.travelMode == TravelMode.TRANSIT) s.transitPreview != null else s.activeRoute != null) return emptyList()
            val from = listOfNotNull(s.directionsOrigin?.location ?: s.myLocation)
            val place = listOfNotNull(s.selected?.location)
            val stops = s.directionsWaypoints.map { it.location }
            return if (s.directionsReversed) place + stops + from else from + stops + place
        }
    }
}
