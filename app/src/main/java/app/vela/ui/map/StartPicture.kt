package app.vela.ui.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PointF
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.vela.core.data.LowRamMode
import app.vela.ui.AppTune
import app.vela.ui.Start
import app.vela.ui.StartCamera
import app.vela.ui.StartView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import java.io.File
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * The map as it stood on the view the app opens at, kept from one start to the next (SPEC 10.2,
 * The start picture). A map that starts has no tile, no label and no shader yet and fills in piece
 * by piece. The picture is on the screen with the first frame, and the live map under it is shown
 * once it is drawn.
 *
 * One file in the cache folder, never in a backup. It holds the bare map: no route, no results and
 * none of the app's own controls.
 */
internal object StartPicture {
    /** [key] is everything that decides how the map looks ([lookKey]). */
    class Shot(val image: ImageBitmap, val view: StartCamera, val key: String)

    val shot = MutableStateFlow<Shot?>(null)

    /** Where the next start would open if the app was left on this view, from the view model. */
    @Volatile var nextStart: ((StartCamera) -> Start?)? = null

    fun on() = AppTune.on("startPicture", true) && !LowRamMode.enabled

    private fun image(c: Context) = File(c.cacheDir, "start-map.jpg")
    private fun about(c: Context) = File(c.cacheDir, "start-map.txt")

    /** Reads the picture on its own thread. Called before the first frame is composed. */
    fun load(context: Context) {
        if (!on()) return
        val app = context.applicationContext
        thread(name = "start-picture") {
            val t0 = SystemClock.elapsedRealtime()
            runCatching {
                val (view, key) = about(app).takeIf { it.exists() }?.readText()?.split('\n', limit = 2)?.takeIf { it.size == 2 } ?: return@thread
                val at = StartCamera.parse(view) ?: return@thread
                val bitmap = decode(image(app)) ?: return@thread
                shot.value = Shot(bitmap.asImageBitmap(), at, key)
                Log.d(TAG, "read ${bitmap.width}x${bitmap.height} in ${SystemClock.elapsedRealtime() - t0} ms")
            }.onFailure { Log.w(TAG, "not read: ${it.javaClass.simpleName}") }
        }
    }

    private fun decode(file: File): Bitmap? =
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(file))
        } else android.graphics.BitmapFactory.decodeFile(file.path)

    /** Writes the picture of [view]. The text goes last and names the look, so a picture cut short
     *  by the end of the process has no text of its own to be shown under. */
    fun save(context: Context, bitmap: Bitmap, view: StartCamera, key: String) {
        val part = File(context.cacheDir, "start-map.part")
        about(context).delete()
        part.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        check(part.renameTo(image(context)))
        app.vela.core.util.AtomicFiles.writeText(about(context), view.encode() + "\n" + key)
    }

    /** Deletes the picture: Clear history and Clear map cache. */
    fun forget(c: Context) {
        about(c).delete()
        image(c).delete()
    }

    const val TAG = "VelaStart"
}

/** Would a start that [next] describes open on [view]? The same zoom, and a center near enough for
 *  the picture to cover most of the screen once it is moved into place. */
internal fun opensOn(next: Start?, view: StartCamera, widthDp: Float, heightDp: Float): Boolean {
    val center = next?.center ?: return false
    if (next.drive) return false
    val (dx, dy) = pictureShift(view, StartCamera(center, next.zoom ?: StartView.HOME_ZOOM)) ?: return false
    return abs(dx) <= widthDp * MAX_SHIFT && abs(dy) <= heightDp * MAX_SHIFT
}

/** How far in dp a picture of [from] sits from the middle of a map that shows [to], or null when
 *  the two are not the same size: the picture is moved, never scaled. */
internal fun pictureShift(from: StartCamera, to: StartCamera): Pair<Float, Float>? {
    if (abs(from.zoom - to.zoom) > SAME_ZOOM) return null
    val world = 512.0 * Math.pow(2.0, to.zoom)
    var dLng = from.center.lng - to.center.lng
    if (dLng > 180) dLng -= 360 else if (dLng < -180) dLng += 360
    fun y(lat: Double) = Math.toRadians(lat.coerceIn(-85.05, 85.05)).let { Math.log(Math.tan(Math.PI / 4 + it / 2)) / (2 * Math.PI) }
    return (dLng / 360 * world).toFloat() to ((y(to.center.lat) - y(from.center.lat)) * world).toFloat()
}

/**
 * The picture over the live map at a start, and the picture taken for the next one.
 *
 * [open] is the view the map is created on and [plain] whether the map shows nothing but itself.
 * The picture follows the live camera and goes at once when that zooms, turns, tilts or moves far,
 * or when anything is opened on the map.
 */
@Composable
internal fun BoxScope.StartPictureLayer(mapView: MapView, map: MapLibreMap?, open: StartCamera?, look: String, plain: Boolean) {
    val mapNow = rememberUpdatedState(map)
    val plainNow = rememberUpdatedState(plain)
    val lookNow = rememberUpdatedState(look)
    val settled = remember(mapView) { SettledClock(mapView) }
    var showing by remember { mutableStateOf(plain && open != null && StartPicture.on()) }
    if (showing && open != null) {
        val shot by StartPicture.shot.collectAsState()
        val density = mapView.resources.displayMetrics.density
        var shift by remember { mutableStateOf<Offset?>(null) }
        var fade by remember { mutableFloatStateOf(1f) }
        fun place(live: StartCamera): Boolean {
            val s = StartPicture.shot.value ?: return true // not read yet
            val d = pictureShift(s.view, live)?.takeIf { s.key == lookNow.value && abs(it.first) * density < s.image.width * MAX_SHIFT && abs(it.second) * density < s.image.height * MAX_SHIFT }
            shift = d?.let { Offset(Math.round(it.first * density).toFloat(), Math.round(it.second * density).toFloat()) }
            return d != null
        }
        remember(shot) { place(open) }
        LaunchedEffect(Unit) {
            val t0 = SystemClock.uptimeMillis()
            var why = "drawn"
            while (true) {
                withFrameNanos { }
                val waited = SystemClock.uptimeMillis() - t0
                if (!plainNow.value) { why = "something opened"; break }
                val live = mapNow.value?.let { liveView(it) }
                if (live != null && !place(live)) { why = "another view"; break }
                if (settled.forMs() >= SETTLED_MS) break
                if (waited > GIVE_UP_MS) { why = "waited long enough"; break }
            }
            if (StartPicture.shot.value != null && shift != null) Log.d(StartPicture.TAG, "gone after ${SystemClock.uptimeMillis() - t0} ms: $why")
            if (why != "another view" && why != "something opened") {
                val from = SystemClock.uptimeMillis()
                while (fade > 0f) { withFrameNanos { }; fade = 1f - (SystemClock.uptimeMillis() - from) / FADE_MS }
            }
            showing = false
            StartPicture.shot.value = null // up to 32 MB
        }
        Canvas(Modifier.matchParentSize()) {
            val s = shot ?: return@Canvas
            val at = shift ?: return@Canvas
            if (s.image.width != size.width.toInt() || s.image.height != size.height.toInt()) return@Canvas
            drawImage(s.image, at, alpha = fade.coerceIn(0f, 1f))
        }
    }
    TakeStartPicture(mapView, mapNow, plainNow, lookNow, settled)
}

/** Takes the picture once per process when the map has stood still on the view the next start opens
 *  at, and again when the app is left on another such view. */
@Composable
private fun TakeStartPicture(
    mapView: MapView,
    map: androidx.compose.runtime.State<MapLibreMap?>,
    plain: androidx.compose.runtime.State<Boolean>,
    look: androidx.compose.runtime.State<String>,
    settled: SettledClock,
) {
    val owner = LocalLifecycleOwner.current
    val taken = remember { arrayOf<Pair<StartCamera, String>?>(null) }
    suspend fun take(): Boolean {
        val m = map.value ?: return false
        val key = look.value
        if (!StartPicture.on() || !plain.value || app.vela.ui.PipMode.active.value) return false
        val view = liveView(m) ?: return false
        val metrics = mapView.resources.displayMetrics
        if (!opensOn(StartPicture.nextStart?.invoke(view), view, mapView.width / metrics.density, mapView.height / metrics.density)) return false
        if (taken[0]?.let { it.second == key && pictureShift(it.first, view)?.let { d -> abs(d.first) + abs(d.second) < 8f } == true } == true) return true
        val surface = surfaceOf(mapView) ?: return false
        val bitmap = copy(surface) ?: return false
        if (liveView(m) != view || look.value != key || !plain.value) return false
        taken[0] = view to key
        val app = mapView.context.applicationContext
        // Outlives the screen: the app may be on its way out.
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { StartPicture.save(app, bitmap, view, key) }.onFailure { Log.w(StartPicture.TAG, "not kept: ${it.javaClass.simpleName}") }
        }
        return true
    }
    LaunchedEffect(mapView) {
        do delay(1_000) while (settled.forMs() < STILL_MS || !take())
    }
    DisposableEffect(owner, mapView) {
        val seen = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE && settled.forMs() >= SETTLED_MS) CoroutineScope(Dispatchers.Main.immediate).launch { take() }
        }
        owner.lifecycle.addObserver(seen)
        onDispose { owner.lifecycle.removeObserver(seen) }
    }
}

/** How long the map has had everything it needs for its view, with no fade under way. */
private class SettledClock(mapView: MapView) {
    private var since = 0L

    init {
        mapView.addOnDidFinishRenderingFrameListener { fully, _, _ -> if (!fully) since = 0L }
        mapView.addOnDidBecomeIdleListener { if (since == 0L) since = SystemClock.uptimeMillis() }
    }

    fun forMs(): Long = if (since == 0L) -1L else SystemClock.uptimeMillis() - since
}

/** The view on the map now, or null when it is turned or tilted, or there is none yet. */
private fun liveView(map: MapLibreMap): StartCamera? {
    val cam = map.cameraPosition
    if (cam.tilt > 0.5 || abs((cam.bearing + 180).mod(360.0) - 180) > 0.1) return null
    val c = runCatching { map.projection.fromScreenLocation(PointF(map.width / 2f, map.height / 2f)) }.getOrNull() ?: return null
    return StartCamera.of(c.latitude, c.longitude, cam.zoom)
}

private fun surfaceOf(v: View): SurfaceView? = when (v) {
    is SurfaceView -> v
    is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { surfaceOf(v.getChildAt(it)) }
    else -> null
}

private suspend fun copy(surface: SurfaceView): Bitmap? {
    if (surface.width <= 0 || surface.height <= 0 || !surface.holder.surface.isValid) return null
    val out = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
    return suspendCancellableCoroutine { done ->
        val ok = runCatching {
            PixelCopy.request(surface, out, { done.resume(if (it == PixelCopy.SUCCESS) out else null) }, android.os.Handler(android.os.Looper.getMainLooper()))
        }.isSuccess
        if (!ok) done.resume(null)
    }
}

private const val SAME_ZOOM = 0.01
private const val MAX_SHIFT = 0.35f
/** Idle this long and the map is taken as drawn: labels fade in over 300 ms and end in an idle. */
private const val SETTLED_MS = 150L
private const val STILL_MS = 3_000L
private const val GIVE_UP_MS = 6_000L
private const val FADE_MS = 160f
