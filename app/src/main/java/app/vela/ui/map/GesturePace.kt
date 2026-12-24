package app.vela.ui.map

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import android.view.View
import androidx.annotation.RequiresApi
import app.vela.ui.AppTune
import kotlin.math.floor
import kotlin.math.max

/**
 * How often the browsed map is drawn under a gesture and its fling (SPEC 4.7, Nav camera). A picture takes longer
 * than one refresh of a 120 Hz screen, and by a different amount each time, so a map drawn as fast as
 * it goes shows one picture for one refresh, the next for three. [FPS] pictures a second, evenly
 * spaced, is what Google Maps draws on the same screen. A phone whose pictures take longer than that
 * gets one display frame more for each, up to [LONGEST_MS].
 */
internal class GesturePacer {
    private val took = LongArray(WINDOW)
    private var count = 0
    private var frames = 0 // display frames a step takes, kept for the next gesture

    /** What most pictures take, in ns; 0 until enough have been drawn. */
    @Volatile private var mostTakeNs = 0L

    /** A picture took [ns] to draw. On the render thread. */
    fun drew(ns: Long) {
        took[count++ % WINDOW] = ns
        if (count >= WINDOW && count % 4 == 0) mostTakeNs = took.sortedArray()[WINDOW * 4 / 5]
    }

    /** The time from one step to the next on a [hz] screen, in ns; 0 leaves the map to draw as it asks. */
    fun stepNs(hz: Float): Long {
        val fps = AppTune.value("gestureFps", FPS).coerceIn(0.0, 240.0)
        if (fps < 1.0 || hz <= 0f) return 0L
        val refresh = 1e9 / hz
        val least = max(1, floor(hz / fps + 0.05).toInt())
        val most = max(least, floor(LONGEST_MS * 1e6 / refresh + 0.05).toInt())
        var n = frames.coerceIn(least, most)
        val need = mostTakeNs
        if (need > 0L) {
            while (n < most && need > n * refresh * FULL) n++
            while (n > least && need < (n - 1) * refresh * ROOMY) n--
        }
        frames = n
        return (n * refresh).toLong()
    }

    companion object {
        const val FPS = 60.0
        const val LONGEST_MS = 25.0
        private const val WINDOW = 15

        /** The share of a step most pictures may fill, and how little of the next shorter step they must
         *  fill for it to come back. Far apart, so the pace does not change to and fro in one gesture. */
        private const val FULL = 0.95
        private const val ROOMY = 0.75
    }
}

/** Steps and draws the map at [GesturePacer]'s rate through [gate], and has Android run the map's
 *  threads fast enough for it ([GestureBoost]). On the main thread, but for [drew]. */
internal class GesturePace(private val gate: MapDrawGate, private val view: View) {
    private val pacer = GesturePacer()
    private val boost = if (Build.VERSION.SDK_INT >= 31) GestureBoost(view.context) else null
    private var stepNs = 0L
    private var hz = 60f
    private var lastNs = 0L

    /** The gesture under way is paced here. */
    var on = false
        private set

    /** A finger is down. [followed]: a drive camera moves the map, at a pace of its own. */
    fun begin(followed: Boolean) {
        if (on) return
        gate.drew = ::drew
        if (followed) return
        hz = view.display?.refreshRate?.takeIf { it > 1f } ?: 60f
        stepNs = pacer.stepNs(hz)
        if (stepNs == 0L) return
        on = true
        lastNs = 0L
        gate.readScreen(view.display, hz)
        gate.holdHand(stepNs)
    }

    fun due(frameNs: Long): Boolean = DriveFramePacer.due(frameNs - lastNs, stepNs, hz)

    /** The map has moved for the display frame of [frameNs]. */
    fun stepped(frameNs: Long) {
        lastNs = frameNs
        val now = pacer.stepNs(hz)
        if (now > 0L && now != stepNs) {
            stepNs = now
            gate.holdHand(now)
        }
        gate.stepped(frameNs)
    }

    /** The fingers are up and the fling is over. */
    fun end() {
        gate.drew = null
        if (!on) return
        on = false
        gate.holdHand(0L)
    }

    private fun drew(ns: Long) {
        if (ns > LONG_NS) return // a stop, not a picture
        if (on) pacer.drew(ns)
        if (boost != null && Build.VERSION.SDK_INT >= 31 && !HeatCap.warm) boost.drew(ns)
    }

    private companion object {
        const val LONG_NS = 200_000_000L
    }
}

/**
 * Tells Android how long the map's threads may take for a picture and how long they took, so it
 * raises the clocks within a gesture ([PerformanceHintManager], from Android 12). By itself it goes by
 * how busy a core has been, and a gesture is over before that shows. The hints stop with the gesture, and a warm phone
 * gives none. On the render thread.
 */
@RequiresApi(31)
private class GestureBoost(private val context: Context) {
    private var session: PerformanceHintManager.Session? = null
    private var tid = 0
    private var targetNs = 0L

    fun drew(ns: Long) {
        val want = (AppTune.value("gestureBoostMs", TARGET_MS).coerceIn(0.0, 100.0) * 1e6).toLong()
        if (want == 0L) return
        runCatching {
            val me = Process.myTid()
            if (me != tid) {
                tid = me
                targetNs = want
                session?.close()
                // The main thread's id is the process's: it moves the camera.
                session = context.getSystemService(PerformanceHintManager::class.java)?.createHintSession(intArrayOf(me, Process.myPid()), want)
            }
            val s = session ?: return
            if (want != targetNs) { targetNs = want; s.updateTargetWorkDuration(want) }
            s.reportActualWorkDuration(ns)
        }
    }

    private companion object {
        /** Under a step at 60 a second, so the pictures that take longest still make it. */
        const val TARGET_MS = 10.0
    }
}
