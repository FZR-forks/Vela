package app.vela.offline

import android.util.Log
import app.vela.core.data.LowDataMode
import app.vela.core.data.LowRamMode
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.EventListener
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * Lets a map tile's download finish when MapLibre drops it. The engine cancels every tile it is
 * still waiting for each time the zoom crosses a whole level, and past an archive's last level it
 * then asks for the very same address again: through a pinch from street to building level one tile
 * was started over four to seven times and arrived only once the fingers were still.
 *
 * This sits first in MapLibre's HTTP client. A tile request joins the download already under way for
 * its address, or starts one on [inner], where the rest of the client's hooks are. Canceling the
 * request only stops the waiting. A download nobody waits for runs on ([strays] at most, the oldest
 * is stopped first) and its reply is held for the next request, once, up to [HOLD_BYTES] and
 * [HOLD_MS]: a delivered tile is in MapLibre's own store and is not held here.
 */
object TileKeeper : Interceptor {
    private const val TAG = "VelaTiles"
    private const val HOLD_MS = 60_000L
    private val HOLD_BYTES get() = if (LowRamMode.enabled) 2L shl 20 else 8L shl 20

    /** A tile address: anything that ends in `/z/x/y` and a tile's file type. */
    private val TILE = Regex("""/\d+/\d+/\d+\.(pbf|png|jpg|webp)$""")

    /** The client the downloads run on. Set before the first request. */
    @Volatile var inner: OkHttpClient? = null

    class Kept(val code: Int, val message: String, val headers: Headers, val type: MediaType?, val bytes: ByteArray, val at: Long)

    private class Job(val url: String) {
        lateinit var call: Call
        val fromNs = System.nanoTime()
        val waiting = HashSet<CountDownLatch>()
        var done = false
        var kept: Kept? = null
        var error: IOException? = null
    }

    private val lock = Any()
    private val jobs = HashMap<String, Job>()
    private val strays = LinkedHashSet<Job>()
    private val held = LinkedHashMap<String, Kept>()
    private var heldBytes = 0L
    private val latches = ConcurrentHashMap<Call, CountDownLatch>()

    /** Requests that found their tile under way or held, for the log and the tests. */
    @Volatile var joined = 0
        private set

    private fun strayLimit() = when {
        !app.vela.ui.AppTune.on("tileKeeper", true) -> 0
        LowDataMode.enabled -> 3
        else -> 10
    }

    /** Wakes the waiting request when MapLibre cancels it. For the client this is installed in. */
    val events = object : EventListener() {
        override fun canceled(call: Call) { latches.remove(call)?.countDown() }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val client = inner
        if (client == null || req.method != "GET" || !TILE.containsMatchIn(req.url.encodedPath) ||
            req.header("If-None-Match") != null || req.header("If-Modified-Since") != null || req.header("Range") != null
        ) return chain.proceed(req)
        val latch = CountDownLatch(1)
        latches[chain.call()] = latch
        try {
            if (chain.call().isCanceled()) throw IOException("Canceled")
            val job: Job
            synchronized(lock) {
                take(req.url.toString())?.let { joined++; return reply(req, it) }
                job = join(client, req)
                job.waiting += latch
                strays -= job
            }
            latch.await()
            synchronized(lock) {
                job.waiting -= latch
                val kept = job.kept
                if (kept != null && !chain.call().isCanceled()) return reply(req, kept)
                if (!job.done) stray(job)
                else if (kept != null && job.waiting.isEmpty()) hold(job.url, kept)
                throw job.error?.let(::failure) ?: IOException("Canceled")
            }
        } finally {
            latches.remove(chain.call())
        }
    }

    /** [e] as one that MapLibre asks again after: a timeout, or else a lost connection. It takes a plain
     *  [IOException], such as a reset stream or a reply cut short, for final, and the tile stays missing. */
    private fun failure(e: IOException): IOException =
        (if (e is InterruptedIOException) InterruptedIOException(e.message) else SocketException(e.message)).apply { initCause(e) }

    /** The tile at [url] if it is on its way or held, waiting for it at most [ms]; null otherwise.
     *  For Vela's own readers, which then need no second download of a tile the map is fetching. */
    fun peek(url: String, ms: Long): ByteArray? {
        val latch = CountDownLatch(1)
        val job = synchronized(lock) {
            held[url]?.let { return it.bytes.takeIf { _ -> it.code == 200 } }
            (jobs[url] ?: return null).also { it.waiting += latch; strays -= it }
        }
        latch.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS)
        synchronized(lock) {
            job.waiting -= latch
            if (!job.done) stray(job)
            return job.kept?.takeIf { it.code == 200 }?.bytes
        }
    }

    /** With [lock] held: the download under way for [req]'s address, or a new one. */
    private fun join(client: OkHttpClient, req: Request): Job {
        val url = req.url.toString()
        jobs[url]?.let { joined++; return it }
        val job = Job(url)
        jobs[url] = job
        job.call = client.newCall(req)
        job.call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = finish(job, null, e)
            override fun onResponse(call: Call, response: Response) {
                val kept = try {
                    response.use { r ->
                        val body = r.body
                        Kept(r.code, r.message, r.headers, body?.contentType(), body?.bytes() ?: ByteArray(0), System.currentTimeMillis())
                    }
                } catch (e: IOException) {
                    return finish(job, null, e)
                }
                finish(job, kept, null)
            }
        })
        return job
    }

    private fun finish(job: Job, kept: Kept?, error: IOException?) = synchronized(lock) {
        job.done = true
        job.kept = kept
        job.error = error
        if (jobs[job.url] === job) jobs.remove(job.url)
        strays -= job
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            // The level alone: a tile's address says where the map is.
            val z = TILE.find(job.url)?.value?.split('/')?.get(1)
            Log.d(TAG, "z$z ${job.url.toHttpUrlOrNull()?.host} ${kept?.let { "${it.code}, ${it.bytes.size / 1024} KB" } ?: error?.message} in ${(System.nanoTime() - job.fromNs) / 1_000_000} ms, ${job.waiting.size} waiting; ${jobs.size} under way, ${strays.size} kept")
        }
        if (job.waiting.isEmpty()) { if (kept != null) hold(job.url, kept) } else job.waiting.forEach { it.countDown() }
        Unit
    }

    /** With [lock] held: nobody waits for [job] any more. */
    private fun stray(job: Job) {
        if (job.waiting.isNotEmpty()) return
        strays += job
        while (strays.size > strayLimit()) {
            val old = strays.first()
            strays -= old
            if (jobs[old.url] === old) jobs.remove(old.url)
            old.call.cancel()
        }
    }

    private fun hold(url: String, kept: Kept) {
        if (kept.code !in listOf(200, 204) || kept.bytes.size > HOLD_BYTES / 4) return
        held.remove(url)?.let { heldBytes -= it.bytes.size }
        held[url] = kept
        heldBytes += kept.bytes.size
        val now = System.currentTimeMillis()
        val it = held.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (heldBytes <= HOLD_BYTES && now - e.value.at < HOLD_MS) break
            heldBytes -= e.value.bytes.size
            it.remove()
        }
    }

    private fun take(url: String): Kept? = held.remove(url)?.also { heldBytes -= it.bytes.size }?.takeIf { System.currentTimeMillis() - it.at < HOLD_MS }

    /** Lets go of what is held (memory is short, or a test starts over). */
    fun clear() = synchronized(lock) { held.clear(); heldBytes = 0 }

    private fun reply(req: Request, k: Kept): Response = Response.Builder()
        .request(req).protocol(Protocol.HTTP_1_1).code(k.code).message(k.message).headers(k.headers)
        .body(k.bytes.toResponseBody(k.type))
        .build()
}
