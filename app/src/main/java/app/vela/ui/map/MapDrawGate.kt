package app.vela.ui.map

import android.os.Handler
import android.os.Looper
import android.os.Message
import app.vela.ui.AppTune
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.renderer.MapRenderer

/**
 * One picture per step of the followed drive camera (SPEC 4.7, Frame rate).
 *
 * After every frame that did not place the labels again (it does so every 300 ms), and for 300 ms after
 * every paint change, MapLibre asks itself for another. So a camera that steps 30 times a second is
 * drawn 120 times on a 120 Hz screen, most of them the same picture again. The gate holds the render
 * thread after a frame until the camera has stepped ([stepped]), or for [WAIT_STEPS] steps'
 * time when it does not, so a map that stands still finishes its fades and its tiles.
 *
 * The wait is an event on the render thread's own queue, which that thread runs after it has shown
 * the frame and before it starts the next. MapLibre's cap (`setMaximumFps`) sleeps before the frame is
 * shown, and on a clock of its own, which drops a camera step now and then. A call that waits on the
 * render thread (a feature query) waits no longer than the gate does.
 */
internal class MapDrawGate {
    private val lock = ReentrantLock()
    private val opened = lock.newCondition()
    private var steps = 0L
    private var drawn = 0L
    private var goNs = System.nanoTime()

    /** The longest wait, in ns; 0 lets every frame through. */
    @Volatile private var holdNs = 0L

    /** Hangs the gate on [mapView]'s renderer. False when it has none that can be reached. */
    fun attach(mapView: MapView): Boolean = runCatching {
        // A private field, found by its type: the shrinker renames it.
        val field = MapView::class.java.declaredFields.first { MapRenderer::class.java.isAssignableFrom(it.type) }
        field.isAccessible = true
        val renderer = field.get(mapView) as MapRenderer
        val wait = Runnable { await() }
        val afterFrame = MapLibreMap.OnFpsChangedListener { if (holdNs > 0L) renderer.queueEvent(wait) }
        renderer.queueEvent(Runnable { renderer.setOnFpsChangedListener(afterFrame) })
    }.isSuccess

    /** The camera steps every [stepNs] from now on; 0 takes the gate away. */
    fun hold(stepNs: Long) {
        val ns = if (stepNs > 0L && AppTune.on("driveGate", true)) (stepNs * WAIT_STEPS).toLong() else 0L
        if (ns == holdNs) return
        holdNs = ns
        lock.withLock { opened.signalAll() }
    }

    /** The camera has been moved, on the main thread. MapLibre hands the move to the render thread from
     *  the main looper, after the callback that made it; a message at the front of the queue runs right
     *  after that. */
    fun stepped() {
        if (holdNs == 0L) return
        val msg = Message.obtain(main, ::open)
        msg.isAsynchronous = true // a pending layout pass does not hold it
        main.sendMessageAtFrontOfQueue(msg)
    }

    fun open() = lock.withLock {
        steps++
        opened.signalAll()
    }

    /** On the render thread: returns once the camera has stepped since the last frame, or the hold is
     *  over, counted from the last return, so the time the frame took is part of it. */
    fun await() = lock.withLock {
        try {
            while (steps == drawn) {
                val left = goNs + holdNs - System.nanoTime()
                if (holdNs == 0L || left <= 0L) break
                opened.awaitNanos(left)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        drawn = steps
        goNs = System.nanoTime()
    }

    companion object {
        /** How many steps' time a frame waits for a camera that does not step. */
        const val WAIT_STEPS = 1.5

        private val main by lazy { Handler(Looper.getMainLooper()) }
    }
}
