package app.vela.ui.map

import app.vela.core.model.LatLng
import app.vela.core.model.distanceTo
import app.vela.ui.AppTune

/**
 * How far out the drive camera sits (SPEC 4.7, Nav camera): three fixed views, as Google Maps'
 * drive has, held steady between changes.
 *
 * - City: [ZOOM_CITY], tilted. About a kilometer of road fits between the arrow and the turn card.
 * - Fast road: [ZOOM_FAST], tilted, from [FAST_IN_MPS] until the car is back under [FAST_OUT_MPS].
 * - The turn: from [near] on, [ZOOM_TURN] with the camera at [TILT_TURN_DEG], nearly from above, so
 *   the junction's shape shows.
 *
 * City and turn lie inside one whole zoom level on purpose. Every tile in view is laid out again
 * when the camera crosses a whole level, and a zoom that followed the speed crossed one at every
 * stop and start. A walk or a ride keeps the close, speed-following zoom ([closeZoom]), and so does a
 * drive with the `driveWide` dial at 0.
 */
internal class DriveCamera {
    /** On a fast road, by the speed and its hysteresis. */
    private var fast = false

    /** The maneuver the turn view is on for, and the distance it came on at; null while it is off. */
    private var nearFor: LatLng? = null
    private var nearFromM = 0.0

    /** The zoom at [speedMps] with no turn near. Per frame; keeps the fast-road state. */
    fun zoom(speedMps: Double, drive: Boolean): Double {
        if (!drive || !wide()) return closeZoom(speedMps)
        fast = if (fast) speedMps > FAST_OUT_MPS else speedMps >= FAST_IN_MPS
        return if (fast) AppTune.value("driveZoomFast", ZOOM_FAST).coerceIn(13.0, 19.0)
        else AppTune.value("driveZoomCity", ZOOM_CITY).coerceIn(13.0, 19.0)
    }

    /**
     * Whether the camera takes the turn view for [target], the next maneuver, seen from [from] at
     * [speedMps]. It comes on [NEAR_S] of travel out, held to [NEAR_MIN_M]..[NEAR_MAX_M], and stays
     * for that maneuver while the car slows toward it, until the car is [NEAR_KEEP] times as far as
     * where it came on.
     */
    fun near(target: LatLng?, from: LatLng, speedMps: Double, drive: Boolean): Boolean {
        if (target == null || !drive || !wide() || !AppTune.on("driveTurnView", true)) {
            nearFor = null
            return false
        }
        return nearAt(target, from.distanceTo(target), speedMps)
    }

    internal fun nearAt(target: LatLng, distM: Double, speedMps: Double): Boolean {
        if (nearFor === target) {
            if (distM <= nearFromM * NEAR_KEEP) return true
            nearFor = null
            return false
        }
        val reach = nearReachM(speedMps)
        if (distM > reach) {
            nearFor = null
            return false
        }
        nearFor = target
        nearFromM = reach
        return true
    }

    /** The drive ended: the next one starts in the city view. */
    fun reset() {
        fast = false
        nearFor = null
    }

    companion object {
        // Google Maps 25.36 on a 1080 x 2400 px, 420 dpi emulator, a mock drive in Davis, the camera
        // fitted from where a corner at a known distance sat on screen: zoom 16.16 and tilt 53 from
        // 1,100 to 590 m before the turn (residual 4.6 px), 16.36 and 20.5 from 380 to 90 m (8.9 px).
        // On I-80 at 29 m/s an exit 4.5 km ahead showed above the turn card, about zoom 15.45 at
        // that tilt.
        const val ZOOM_CITY = 16.05
        const val ZOOM_FAST = 15.45
        const val ZOOM_TURN = 16.4
        const val TILT_TURN_DEG = 25.0

        /** Speeds, m/s, where the fast-road view comes on (81 km/h) and goes off (61 km/h). */
        const val FAST_IN_MPS = 22.5
        const val FAST_OUT_MPS = 17.0

        /** The turn view comes on this many seconds before the turn, within these meters. */
        const val NEAR_S = 20.0
        const val NEAR_MIN_M = 200.0
        const val NEAR_MAX_M = 500.0
        const val NEAR_KEEP = 1.3

        fun nearReachM(speedMps: Double): Double = (speedMps * NEAR_S).coerceIn(NEAR_MIN_M, NEAR_MAX_M)

        /** The dial that puts the close camera back for drives. */
        fun wide(): Boolean = AppTune.on("driveWide", true)

        fun turnZoom(): Double = AppTune.value("driveZoomTurn", ZOOM_TURN).coerceIn(13.0, 19.0)

        /** The close camera: 18.5 at a standstill to 15.8 at 30 m/s. */
        fun closeZoom(speedMps: Double): Double = 18.5 - (speedMps.coerceIn(0.0, 30.0) / 30.0) * (18.5 - 15.8)
    }
}
