package app.vela.offline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import app.vela.core.VelaConfig
import app.vela.core.config.CalibrationStore
import app.vela.core.data.LowRamMode
import app.vela.core.data.NoGoogle
import app.vela.core.data.google.BrowserHeaders
import app.vela.core.net.GoogleUsage
import app.vela.core.traffic.TrafficIncidents
import app.vela.core.traffic.TrafficLines
import app.vela.core.traffic.TrafficMask
import app.vela.core.traffic.TrafficPicture
import app.vela.core.util.MvtWriter
import app.vela.core.util.Together
import app.vela.ui.AppTune
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * The traffic layer's tiles, made on the phone. MapLibre asks for a vector tile on [HOST]; this
 * reads Google's four traffic pictures one level down, its list of incidents, and the map's own road
 * tile, and answers with the roads cut and leveled by [TrafficLines].
 *
 * A picture drawn as a picture swells as the map zooms and jumps to another thickness at every
 * level, a tile at a time. Lines keep the width the style gives them at any zoom, and the last
 * level, [MAX_ZOOM], serves every closer view without another request.
 */
object TrafficTiles : Interceptor {
    const val HOST = "traffic.vela.invalid"
    /** The number changes with the tile's contents, so an older build's tile is never read back. */
    const val TILES = "https://$HOST/1/{z}/{x}/{y}.pbf"
    const val MIN_ZOOM = 5
    const val MAX_ZOOM = 15
    private const val ROAD_ZOOM = 14
    private const val PICTURE = 512
    private const val TAG = "VelaTraffic"

    private val PATH = Regex("""^/\d+/(\d+)/(\d+)/(\d+)\.pbf$""")
    private val PBF = "application/x-protobuf".toMediaType()

    @Volatile private var google: OkHttpClient? = null
    @Volatile private var roads: OkHttpClient? = null
    /** At most so many at a time: each holds a megabyte of pixels, and the map's own tiles want the
     *  cores too. */
    private val desk = Semaphore(if (LowRamMode.enabled) 2 else (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4))

    /** Told on a worker when a level comes in where the map had none of it yet, just before its
     *  tiles go to the map ([app.vela.ui.map.TrafficLayers]). */
    @Volatile var onNewLevel: ((z: Int) -> Unit)? = null
    private data class Key(val z: Int, val x: Int, val y: Int)
    private class Made(val mask: TrafficMask, val atNs: Long)
    private val made = object : LinkedHashMap<Key, Made>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Made>) = size > MADE_KEPT
    }
    private const val MADE_KEPT = 48
    private val together = Together<Key>({ AppTune.value("trafficTogetherMs", 400.0).coerceIn(0.0, 2000.0).toLong() }) { z, tiles, beganNs ->
        // A level already on the map near here is being filled in or refreshed, not coming in.
        val there = synchronized(made) {
            made.any { (k, m) -> k.z == z && m.atNs < beganNs && tiles.any { abs(it.x - k.x) <= 2 && abs(it.y - k.y) <= 2 } }
        }
        if (!there) onNewLevel?.invoke(z)
    }

    /** [http]: the shared client, which counts a Google request and sends it as the browser would. */
    fun install(context: Context, http: OkHttpClient) {
        google = http
        // A road tile's address changes with every new map, so one kept is good for as long as it
        // is asked for.
        roads = OkHttpClient.Builder()
            .cache(okhttp3.Cache(File(context.cacheDir, "traffic-roads"), 24L shl 20))
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    /** Seconds a tile stays before the map asks for a newer one. */
    private fun fresh() = AppTune.value("trafficFreshSec", 120.0).coerceIn(60.0, 900.0).toInt()

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        if (req.url.host != HOST) return chain.proceed(req)
        val m = PATH.find(req.url.encodedPath)
        val bytes = if (m == null || NoGoogle.enabled) null else {
            val (z, x, y) = m.destructured.toList().map { it.toInt() }
            together.make(z, Key(z, x, y)) { tile(chain.call(), z, x, y) }
        }
        return Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
            .code(if (bytes == null || bytes.isEmpty()) 204 else 200).message("OK")
            .header("Content-Type", PBF.toString())
            .header("Cache-Control", "max-age=${fresh()}")
            .body((bytes ?: ByteArray(0)).toResponseBody(PBF))
            .build()
    }

    /** The tile, or an [IOException] when a part of it did not come, so MapLibre asks again. */
    private fun tile(call: Call, z: Int, x: Int, y: Int): ByteArray {
        val http = google ?: throw IOException("traffic: not ready")
        val cal = CalibrationStore.latest
        val from = System.nanoTime()
        val pictures = quarters(x, y).map { (a, b) -> cal.trafficLineTile(z + 1, a, b) }
        val parts = Parts(http, (pictures + cal.trafficIncidentTiles(z + 1, quarters(x, y))).map(::request))
        val raw = roadTile(z, x, y)
        val roadsIn = System.nanoTime()
        val got = parts.await(call)
        val allIn = System.nanoTime()
        if (raw == null) throw IOException("traffic: no roads")
        if (got.take(4).any { it == null }) throw IOException("traffic: no picture")
        desk.acquire()
        val start = System.nanoTime()
        try {
            if (call.isCanceled()) throw IOException("Canceled")
            val pic = TrafficPicture(2 * PICTURE)
            val row = IntArray(PICTURE)
            for (i in 0 until 4) paint(got[i]!!, pic, (i and 1) * PICTURE, (i shr 1) * PICTURE, row)
            val out = MvtWriter()
            val list = TrafficLines.roads(raw, z, x, y, minOf(z, ROAD_ZOOM), pic.width)
            val mask = pic.mask()
            val above = synchronized(made) {
                made[Key(z, x, y)] = Made(mask.grown(1), System.nanoTime())
                made[Key(z - 1, x shr 1, y shr 1)]?.mask
            }
            TrafficLines.write(TrafficLines.match(list, pic, z, y, mask), pic.width, out) { q ->
                if (above != null && TrafficLines.isNew(q, above, x and 1, y and 1, pic.width)) 1 + (z and 1) else 0
            }
            val incidents = got.drop(4).filterNotNull().flatMap { runCatching { TrafficIncidents.parse(String(it)) }.getOrDefault(emptyList()) }
            TrafficIncidents.write(incidents.distinct(), z, x, y, out)
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                fun ms(a: Long, b: Long) = (b - a) / 1_000_000
                Log.d(TAG, "z$z roads ${ms(from, roadsIn)} ms, all in ${ms(from, allIn)}, waited ${ms(allIn, start)}, made in ${ms(start, System.nanoTime())}, ${list.size} roads")
            }
            return out.bytes()
        } finally {
            desk.release()
        }
    }

    /** The four tiles a level down, left to right and top to bottom. */
    private fun quarters(x: Int, y: Int) = List(4) { 2 * x + (it and 1) to 2 * y + (it shr 1) }

    private fun paint(png: ByteArray, to: TrafficPicture, x: Int, y: Int, row: IntArray) {
        val bmp = BitmapFactory.decodeByteArray(png, 0, png.size, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888; inScaled = false })
            ?: throw IOException("traffic: not a picture")
        try {
            if (bmp.width != PICTURE || bmp.height != PICTURE) throw IOException("traffic: a picture ${bmp.width} wide")
            for (r in 0 until PICTURE) {
                bmp.getPixels(row, 0, PICTURE, 0, r, PICTURE, 1)
                to.put(row, x, y + r, PICTURE)
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun request(url: String): Request {
        val cal = CalibrationStore.latest
        return with(BrowserHeaders) {
            Request.Builder().url(url).browserHeaders(
                ua = cal.userAgent, secChUa = cal.secChUa, referer = "https://www.google.com/",
                accept = "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8",
                fetchDest = "image", fetchMode = "no-cors", fetchSite = "same-origin",
            )
        }.tag(GoogleUsage.Kind::class.java, GoogleUsage.Kind("traffic")).build()
    }

    /** The map's road tile that holds [z]/[x]/[y]: a downloaded region's, else the one the map is
     *  fetching right now, else the kept copy, else the tile host's. */
    private fun roadTile(z: Int, x: Int, y: Int): ByteArray? {
        val rz = minOf(z, ROAD_ZOOM)
        val rx = x shr (z - rz); val ry = y shr (z - rz)
        LocalBasemapTiles.local(rz, rx, ry)?.let { return it }
        val template = runBlocking { RoadNameTileSource.template() } ?: return null
        val url = template.replace("{z}", "$rz").replace("{x}", "$rx").replace("{y}", "$ry")
        TileKeeper.peek(url, 6_000)?.let { return it }
        val client = roads ?: return null
        return try {
            client.newCall(Request.Builder().url(url).header("User-Agent", VelaConfig.VELA_UA).build()).execute().use { r ->
                if (r.isSuccessful) r.body?.bytes() else null
            }
        } catch (e: IOException) {
            null
        }
    }

    /** Several requests at once, read together. A canceled tile takes them all with it. */
    private class Parts(http: OkHttpClient, requests: List<Request>) {
        private val bodies = arrayOfNulls<ByteArray>(requests.size)
        private val left = CountDownLatch(requests.size)
        private val calls = requests.map { http.newCall(it) }

        init {
            calls.forEachIndexed { i, c ->
                c.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = left.countDown()
                    override fun onResponse(call: Call, response: Response) {
                        runCatching { response.use { r -> if (r.isSuccessful) bodies[i] = r.body?.bytes() } }
                        left.countDown()
                    }
                })
            }
        }

        fun await(owner: Call): List<ByteArray?> {
            while (!left.await(100, TimeUnit.MILLISECONDS)) {
                if (owner.isCanceled()) {
                    calls.forEach { it.cancel() }
                    throw IOException("Canceled")
                }
            }
            return bodies.toList()
        }
    }
}
