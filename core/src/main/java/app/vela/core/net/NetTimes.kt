package app.vela.core.net

import android.util.Log
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.Protocol
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * How long each request took and where the time went, one log line per request, for a developer who
 * asks (`adb shell setprop log.tag.VelaNet DEBUG`; read per request). A line holds the host, the
 * kind of request and times, never a path past the first plain word or any query: a Google path
 * holds what was typed, and a router's the coordinates.
 */
object NetTimes : EventListener.Factory {
    const val TAG = "VelaNet"

    override fun create(call: Call): EventListener =
        if (runCatching { Log.isLoggable(TAG, Log.DEBUG) }.getOrDefault(false)) Times() else EventListener.NONE

    /** What may be said of a request: a Google one by its kind, another by its host and first word. */
    internal fun nameOf(host: String, path: String, query: String?): String =
        if (GoogleUsage.isGoogle(host)) "google ${GoogleUsage.kindOf(host, path, query)}"
        else host + (path.split('/').getOrNull(1)?.takeIf { w -> w.isNotEmpty() && w.all { it in 'a'..'z' || it == '-' || it == '_' } }?.let { "/$it" } ?: "")

    private class Times : EventListener() {
        private val t0 = System.nanoTime()
        private var dns = 0L
        private var dnsMs = 0L
        private var dial = 0L
        private var dialMs = 0L
        private var firstMs = -1L
        private var bytes = 0L
        private var code = 0
        private var proto = ""

        private fun since(ns: Long) = (System.nanoTime() - ns) / 1_000_000
        override fun dnsStart(call: Call, domainName: String) { dns = System.nanoTime() }
        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<java.net.InetAddress>) { dnsMs += since(dns) }
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) { if (dial == 0L) dial = System.nanoTime() }
        override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) { dialMs = since(dial) }
        override fun connectionAcquired(call: Call, connection: Connection) { proto = connection.protocol().toString() }
        override fun secureConnectEnd(call: Call, handshake: Handshake?) { dialMs = since(dial) }
        override fun responseHeadersEnd(call: Call, response: Response) { firstMs = since(t0); code = response.code }
        override fun responseBodyEnd(call: Call, byteCount: Long) { bytes = byteCount }
        override fun callEnd(call: Call) = say(call, "$code")
        override fun callFailed(call: Call, ioe: IOException) = say(call, if (call.isCanceled()) "canceled" else ioe.javaClass.simpleName)

        private fun say(call: Call, how: String) {
            val u = call.request().url
            Log.d(
                TAG,
                "${nameOf(u.host, u.encodedPath, u.encodedQuery)}: $how in ${since(t0)} ms" +
                    (if (firstMs >= 0) " (name $dnsMs, connect $dialMs, first byte $firstMs, $bytes B, $proto)" else ""),
            )
        }
    }
}
