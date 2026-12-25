package app.vela.ui.map

import android.opengl.EGL14
import android.opengl.EGLExt
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.Choreographer
import android.view.Display
import android.view.Surface
import android.view.SurfaceView
import app.vela.ui.AppTune
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.ceil
import kotlin.math.max
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.renderer.MapRenderer

/**
 * One picture per step of the followed drive camera (SPEC 4.7, Frame rate), of a drive's map that has left
 * the car and stands still ([RestingView]), and of the browsed map under a gesture and its fling
 * ([GesturePace]).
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
 *
 * A picture is shown a set time after the step it draws, not when it happens to be ready: the time a
 * frame takes changes from one to the next, and a picture shown as soon as it is done comes one refresh
 * early or late. The frame carries its time to the screen's compositor, which holds it until then.
 */
internal class MapDrawGate {
    private val lock = ReentrantLock()
    private val opened = lock.newCondition()
    private var steps = 0L
    private var drawn = 0L
    private var goNs = System.nanoTime()
    private var stepShowNs = 0L

    /** When the frame being drawn is to be shown, or [AT_ONCE]. The render thread's own. */
    private var showNs = AT_ONCE
    private var stamped = false

    /** The frame after the last wait draws a step. The render thread's own. */
    private var drawing = false

    /** From a display frame's time to a moment the screen changes, in ns ([readScreen]). */
    private var phaseNs = 0L
    private var refreshNs = 0L

    private var surfaceView: SurfaceView? = null
    private var askedOf: Surface? = null
    private var askedHz = 0f

    /** The longest wait, in ns; 0 lets every frame through. */
    @Volatile private var holdNs = 0L
    private var stepNs = 0L // the drive camera's step
    private var handNs = 0L // a gesture's step, on a map no drive camera moves

    /** A gesture has the map ([holdHand]). */
    val underHand get() = handNs > 0L

    /** Told on the render thread, after each frame that drew a step, how long the frame took in ns. */
    @Volatile var drew: ((Long) -> Unit)? = null

    /** Hangs the gate on [mapView]'s renderer. False when it has none that can be reached. */
    fun attach(mapView: MapView): Boolean = runCatching {
        surfaceView = (0 until mapView.childCount).firstNotNullOfOrNull { mapView.getChildAt(it) as? SurfaceView }
        // A private field, found by its type: the shrinker renames it.
        val field = MapView::class.java.declaredFields.first { MapRenderer::class.java.isAssignableFrom(it.type) }
        field.isAccessible = true
        val renderer = field.get(mapView) as MapRenderer
        val wait = Runnable { await() }
        // Runs after the frame is drawn and before it is handed to the screen.
        val afterFrame = MapLibreMap.OnFpsChangedListener {
            stamp()
            if (holdNs > 0L) renderer.queueEvent(wait)
        }
        renderer.queueEvent(Runnable { renderer.setOnFpsChangedListener(afterFrame) })
    }.isSuccess

    /** The camera steps every [stepNs] from now on; 0 takes the gate away. */
    fun hold(stepNs: Long) {
        this.stepNs = stepNs
        if (stepNs == 0L && askedHz != 0f) askHz(0f)
        setHold()
    }

    /** A gesture draws the map every [stepNs] from now on, while no drive camera does; 0 ends that. */
    fun holdHand(stepNs: Long) {
        handNs = stepNs
        setHold()
    }

    private fun setHold() {
        val ns = when {
            stepNs == 0L -> (handNs * WAIT_STEPS).toLong()
            AppTune.on("driveGate", true) -> (stepNs * WAIT_STEPS).toLong()
            else -> 0L
        }
        if (ns == holdNs) return
        holdNs = ns
        lock.withLock { opened.signalAll() }
    }

    /** Asks the screen for [hz] while the map draws at a pace of its own; 0 takes that back. A hint: the
     *  system weighs it against the rest of the screen, and does not switch where that would flicker. */
    private fun askHz(hz: Float) {
        if (Build.VERSION.SDK_INT < 30) return
        val surface = surfaceView?.holder?.surface?.takeIf { it.isValid } ?: return
        if (hz == askedHz && surface === askedOf) return
        if (runCatching { surface.setFrameRate(hz, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT) }.isSuccess) {
            askedHz = hz
            askedOf = surface
        }
    }

    /** Reads the timing of a screen at [hz], for the show times, and asks it for the drive's rate. On the
     *  main thread, about once a second while the camera is paced: a new surface has to be asked again. */
    fun readScreen(display: Display?, hz: Float) {
        if (stepNs > 0L) askHz(AppTune.value("driveScreenHz", SCREEN_HZ).coerceIn(0.0, 240.0).toFloat())
        refreshNs = (1e9 / hz).toLong()
        if (Build.VERSION.SDK_INT >= 33) {
            Choreographer.getInstance().postVsyncCallback { d ->
                phaseNs = d.preferredFrameTimeline.expectedPresentationTimeNanos - d.frameTimeNanos
            }
        } else {
            phaseNs = -(display?.appVsyncOffsetNanos ?: 0L)
        }
    }

    /** The camera has been moved for the display frame of [frameNs], on the main thread. MapLibre hands
     *  the move to the render thread from the main looper, after the callback that made it; a message at
     *  the front of the queue runs right after that. */
    fun stepped(frameNs: Long) {
        if (holdNs == 0L) return
        val roomMs = if (stepNs > 0L) AppTune.value("driveShowMs", SHOW_MS) else AppTune.value("gestureShowMs", HAND_SHOW_MS)
        val roomNs = (roomMs.coerceIn(0.0, 100.0) * 1e6).toLong()
        val show = showAtNs(frameNs, phaseNs, refreshNs, if (roomNs > 0L) (if (stepNs > 0L) stepNs else handNs) + roomNs else 0L)
        val msg = Message.obtain(main) { open(show) }
        msg.isAsynchronous = true // a pending layout pass does not hold it
        main.sendMessageAtFrontOfQueue(msg)
    }

    fun open(showAtNs: Long = AT_ONCE) = lock.withLock {
        steps++
        stepShowNs = showAtNs
        opened.signalAll()
    }

    /** On the render thread: returns once the camera has stepped since the last frame, or the hold is
     *  over, counted from the last return, so the time the frame took is part of it. */
    fun await() = lock.withLock {
        if (drawing) drew?.invoke(System.nanoTime() - goNs)
        try {
            while (steps == drawn) {
                val left = goNs + holdNs - System.nanoTime()
                if (holdNs == 0L || left <= 0L) break
                opened.awaitNanos(left)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        drawing = steps != drawn
        showNs = if (drawing) stepShowNs else AT_ONCE
        drawn = steps
        goNs = System.nanoTime()
    }

    /** On the render thread: the time the frame just drawn is to be shown at. It stays set for every
     *  later frame, so it is taken back when one has none. */
    private fun stamp() {
        val at = if (holdNs > 0L) showNs else AT_ONCE
        if (at == AT_ONCE && !stamped) return
        val surface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        if (surface == null || surface == EGL14.EGL_NO_SURFACE) return
        EGLExt.eglPresentationTimeANDROID(EGL14.eglGetCurrentDisplay(), surface, at)
        stamped = at != AT_ONCE
    }

    companion object {
        /** How many steps' time a frame waits for a camera that does not step. */
        const val WAIT_STEPS = 1.5

        /** From a step to its picture on the screen: one step's time to draw it in, and this many ms for
         *  the camera's own work and the compositor. The slower the steps, the lower the phone clocks
         *  itself and the longer a frame takes (14 ms at 30 a second on a Pixel 8 Pro, 19 in a
         *  picture-in-picture window). A picture that is later is shown when it is ready. */
        const val SHOW_MS = 16.6

        /** The same for a gesture: the picture follows the finger, so it gets the step's time and little
         *  more. */
        const val HAND_SHOW_MS = 4.0

        /** The refresh rate asked of the screen while the camera is paced. Every step is then a whole
         *  refresh, and the app's own frame callbacks come half as often as at 120. */
        const val SCREEN_HZ = 60.0

        /** No time of its own (`NATIVE_WINDOW_TIMESTAMP_AUTO`). */
        const val AT_ONCE = Long.MIN_VALUE

        /** The first moment the screen changes that is [lagNs] or more after [frameNs], less half a
         *  refresh, so the picture is ready for that change whichever side of it the clocks fall. */
        fun showAtNs(frameNs: Long, phaseNs: Long, refreshNs: Long, lagNs: Long): Long {
            if (refreshNs <= 0L || lagNs <= 0L) return AT_ONCE
            val frames = max(0.0, ceil((lagNs - phaseNs).toDouble() / refreshNs - 0.05)).toLong()
            return frameNs + phaseNs + frames * refreshNs - refreshNs / 2
        }

        private val main by lazy { Handler(Looper.getMainLooper()) }
    }
}
