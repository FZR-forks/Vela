package app.vela.ui.map

import app.vela.ui.AppTune
import kotlin.math.floor
import kotlin.math.max

/**
 * How often the followed drive camera is moved (SPEC 4.7, Frame rate). Each step draws the whole map,
 * and a 120 Hz screen would draw it 120 times a second for a road that moves a third of a pixel a
 * frame. The camera steps at [FPS], and at [FPS_SLOW] while little moves on screen or the phone is
 * warm ([HeatCap.warm]). A pinch that keeps following the car steps at [FPS_PINCH] throughout. A map
 * that has left the car steps at the same rates while it stands still ([RestingView]) and gets every
 * display frame while it moves.
 */
internal class DriveFramePacer {
    /** Little moves on screen. */
    var slow = false
        private set
    private var calmS = 0.0

    /** The last step moved the picture by [pxPerS] pixels a second, over [dtS] seconds. */
    fun moved(pxPerS: Double, dtS: Double) {
        val limit = AppTune.value("driveSlowPx", SLOW_PX).coerceIn(0.0, 200.0)
        when {
            pxPerS > limit * SLOW_OUT -> { slow = false; calmS = 0.0 }
            pxPerS < limit -> { calmS += dtS; if (calmS >= SLOW_AFTER_S) slow = true }
            else -> calmS = 0.0
        }
    }

    /** The time from one step to the next on a [hz] screen, in ns; 0 takes every display frame. [hand]:
     *  a pinch zooms the followed map. */
    fun stepNs(hz: Float, warm: Boolean, hand: Boolean = false): Long {
        if (hand) return stepNs(hz, AppTune.value("pinchFps", FPS_PINCH).coerceIn(0.0, 240.0))
        val full = AppTune.value("driveFps", FPS).coerceIn(0.0, 240.0)
        if (full < 1.0) return 0L
        val fps = if (slow || warm) minOf(full, AppTune.value("driveFpsSlow", FPS_SLOW).coerceIn(15.0, 240.0)) else full
        return stepNs(hz, fps)
    }

    fun reset() {
        slow = false
        calmS = 0.0
    }

    companion object {
        const val FPS = 60.0
        const val FPS_SLOW = 30.0

        /** Even gaps matter more under the fingers than a rate the phone cannot hold: at 120 a pinch
         *  ran between 66 and 107 frames a second on a Pixel 8 Pro, and at 38 to 41 on a warm one. */
        const val FPS_PINCH = 60.0

        /** Below this many pixels a second a step at [FPS_SLOW] moves the picture 1.5 px or less. */
        const val SLOW_PX = 45.0

        /** The full rate comes back at once, at this many times [SLOW_PX]. */
        const val SLOW_OUT = 1.3
        const val SLOW_AFTER_S = 1.0

        /** Whole display frames, rounded so the rate is never under [fps]. */
        fun stepNs(hz: Float, fps: Double): Long =
            if (hz <= 0f || fps < 1.0) 0L else (max(1.0, floor(hz / fps + 0.05)) * 1e9 / hz).toLong()

        /** Whether a step of [stepNs] is due [sinceNs] after the last on a [hz] screen. The wait ends half
         *  a display frame early, so one that comes a little soon still counts. */
        fun due(sinceNs: Long, stepNs: Long, hz: Float): Boolean = sinceNs >= stepNs - (0.5e9 / hz).toLong()
    }
}
