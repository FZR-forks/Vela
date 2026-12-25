package app.vela.offline

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TileKeeperTest {
    private val asked = AtomicInteger()
    private val canceled = AtomicInteger()
    /** Holds the fake host's answers back until a test lets them go. */
    private val gate = CountDownLatch(1)

    private fun many() = okhttp3.Dispatcher().apply { maxRequestsPerHost = 20 }
    private val host = OkHttpClient.Builder().dispatcher(many()).addInterceptor { chain ->
        asked.incrementAndGet()
        while (!gate.await(5, TimeUnit.MILLISECONDS)) if (chain.call().isCanceled()) { canceled.incrementAndGet(); throw IOException("Canceled") }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").header("Cache-Control", "max-age=60")
            .body(chain.request().url.encodedPath.toByteArray().toResponseBody("application/x-protobuf".toMediaType())).build()
    }.build()
    private val map = OkHttpClient.Builder().dispatcher(many()).addInterceptor(TileKeeper).eventListener(TileKeeper.events).build()

    @Before fun set() { TileKeeper.inner = host; TileKeeper.clear() }
    @After fun clean() { gate.countDown(); TileKeeper.inner = null; TileKeeper.clear() }

    private inner class Ask(path: String) : Callback {
        val call: Call = map.newCall(Request.Builder().url("https://tiles.invalid$path").build())
        val over = CountDownLatch(1)
        @Volatile var body: String? = null
        @Volatile var headers: String? = null
        @Volatile var error: IOException? = null
        init { call.enqueue(this) }
        override fun onFailure(call: Call, e: IOException) { error = e; over.countDown() }
        override fun onResponse(call: Call, response: Response) { headers = response.header("Cache-Control"); body = response.body?.string(); over.countDown() }
        fun result(): String? { assertTrue("no answer", over.await(5, TimeUnit.SECONDS)); return body }
    }
    private fun until(what: String, test: () -> Boolean) {
        repeat(500) { if (test()) return; Thread.sleep(5) }
        throw AssertionError("never: $what")
    }

    @Test fun `a tile dropped and asked for again is downloaded once`() {
        val first = Ask("/14/1/2.pbf")
        until("asked") { asked.get() == 1 }
        first.call.cancel()
        assertEquals(null, first.result())
        val second = Ask("/14/1/2.pbf")
        gate.countDown()
        assertEquals("/14/1/2.pbf", second.result())
        assertEquals("max-age=60", second.headers)
        assertEquals(1, asked.get())
        assertEquals(0, canceled.get())
    }

    @Test fun `a tile that came after it was dropped is held for the next request, once`() {
        val first = Ask("/14/3/4.pbf")
        until("asked") { asked.get() == 1 }
        first.call.cancel(); first.result()
        gate.countDown()
        until("held") { TileKeeper.peek("https://tiles.invalid/14/3/4.pbf", 1_000) != null }
        assertEquals("/14/3/4.pbf", Ask("/14/3/4.pbf").result())
        assertEquals(1, asked.get())
        assertEquals("/14/3/4.pbf", Ask("/14/3/4.pbf").result())
        assertEquals(2, asked.get())
    }

    @Test fun `a failed download reaches the map as one it asks again after`() {
        fun fails(with: IOException): IOException? {
            TileKeeper.inner = OkHttpClient.Builder().addInterceptor { throw with }.build()
            return Ask("/14/5/6.pbf").apply { result() }.error
        }
        // MapLibre tells the two kinds apart by class and takes any other for final.
        assertTrue(fails(IOException("stream was reset")) is SocketException)
        assertTrue(fails(java.net.UnknownHostException("tiles")) is SocketException)
        assertTrue(fails(java.net.SocketTimeoutException("timeout")) is InterruptedIOException)
    }

    @Test fun `two requests for one tile share its download`() {
        val a = Ask("/9/1/1.pbf"); val b = Ask("/9/1/1.pbf")
        until("asked") { asked.get() == 1 }
        Thread.sleep(50)
        gate.countDown()
        assertEquals(a.result(), b.result())
        assertEquals(1, asked.get())
    }

    @Test fun `only so many dropped downloads run on, the oldest stops first`() {
        val asks = (0 until 5).map { Ask("/10/$it/0.pbf") } + (5 until 10).map { Ask("/11/$it/0.pbf").also { _ -> Thread.sleep(2) } }
        until("asked") { asked.get() == 10 }
        asks.forEach { it.call.cancel() }
        asks.forEach { it.result() }
        Thread.sleep(50)
        assertEquals(0, canceled.get())
        val more = (0 until 3).map { Ask("/12/$it/0.pbf") }
        until("asked more") { asked.get() == 13 }
        more.forEach { it.call.cancel(); it.result() }
        until("three stopped") { canceled.get() == 3 }
    }

    @Test fun `what is no tile, or asks whether its tile changed, passes through`() {
        gate.countDown()
        fun get(url: String, tag: String? = null) = map.newCall(Request.Builder().url(url).apply { if (tag != null) header("If-None-Match", tag) }.build())
        TileKeeper.inner = OkHttpClient.Builder().addInterceptor { throw IOException("kept") }.build()
        val direct = map.newBuilder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("direct".toResponseBody(null)).build()
        }.build()
        for (r in listOf(get("https://tiles.invalid/style.json"), get("https://tiles.invalid/14/1/2.pbf", "W/1"))) {
            assertEquals("direct", direct.newCall(r.request()).execute().body?.string())
        }
    }
}
