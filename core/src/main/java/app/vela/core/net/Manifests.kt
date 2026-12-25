package app.vela.core.net

import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * The lists of what is published (which regions have a map archive, a road file, a camera file),
 * kept in the cache folder with the server's own mark for each (its ETag). A start asks for five
 * or six of them, 100 to 300 KB each and unchanged for days: asked with the mark, the server
 * answers "not changed" in place of the file.
 *
 * Two callers of one address wait for one request, and a copy checked less than [FRESH_MS] ago
 * needs none.
 */
object Manifests {
    /** [checked]: the server was asked just now. False for a kept copy handed out as it is. */
    class Read(val text: String, val checked: Boolean)

    /** Where the copies go. Null (a unit test, before the app starts) keeps nothing. */
    @Volatile var dir: File? = null

    private const val FRESH_MS = 60_000L
    /** An old copy older than this is not handed out: a whole month of publishing is in between. */
    private const val OLD_MAX_MS = 30L * 24 * 3600 * 1000
    /** An old copy younger than this is not asked about again. */
    private const val RECHECK_MS = 60L * 60 * 1000
    /** Larger files are not kept (the list of grid cells is 25 MB and read by downloads only). */
    private const val MAX_BYTES = 2_000_000

    private val locks = ConcurrentHashMap<String, Any>()

    /**
     * [url]'s text, from the server or, when it says nothing changed, from the kept copy. Throws
     * what the request throws, or an error for an answer that is not a success.
     *
     * [mayBeOld] is for what the map draws: a kept copy is handed out at once, however long ago it
     * was checked, and the check runs behind it for the next reader. A download and an update
     * check leave it off.
     */
    fun read(http: OkHttpClient, url: String, mayBeOld: Boolean = false, agent: String? = null, now: () -> Long = System::currentTimeMillis): Read {
        val file = fileOf(url) ?: return Read(http.newCall(request(url, null, agent)).execute().use(::body), true)
        if (mayBeOld) kept(file)?.let { k ->
            val age = now() - k.checkedAt
            if (age in 0..OLD_MAX_MS) {
                if (age > RECHECK_MS) recheck(http, url, file, k.tag, agent, now)
                return Read(k.text(), age <= RECHECK_MS)
            }
        }
        synchronized(locks.getOrPut(url) { Any() }) {
            val k = kept(file)
            if (k != null && now() - k.checkedAt in 0..FRESH_MS) return Read(k.text(), true)
            return Read(http.newCall(request(url, k?.tag, agent)).execute().use { settle(it, file, k, now) }, true)
        }
    }

    private fun recheck(http: OkHttpClient, url: String, file: File, tag: String, agent: String?, now: () -> Long) {
        if (locks.putIfAbsent("recheck $url", Any()) != null) return // one is out
        http.newCall(request(url, tag, agent)).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { locks.remove("recheck $url") }
            override fun onResponse(call: Call, response: Response) {
                synchronized(locks.getOrPut(url) { Any() }) { runCatching { response.use { settle(it, file, kept(file), now) } } }
                locks.remove("recheck $url")
            }
        })
    }

    private fun request(url: String, tag: String?, agent: String?) = Request.Builder().url(url).apply {
        if (tag != null) header("If-None-Match", tag)
        if (agent != null) header("User-Agent", agent)
    }.build()

    private fun body(r: Response): String {
        if (!r.isSuccessful) error("HTTP ${r.code}")
        return r.body!!.string()
    }

    private fun settle(r: Response, file: File, had: Kept?, now: () -> Long): String {
        if (r.code == 304 && had != null) {
            file.setLastModified(now())
            return had.text()
        }
        val text = body(r)
        val tag = r.header("ETag")
        if (tag.isNullOrBlank() || '\n' in tag || text.length > MAX_BYTES) file.delete() else runCatching {
            file.parentFile?.mkdirs()
            app.vela.core.util.AtomicFiles.writeText(file, "$tag\n$text")
            file.setLastModified(now())
        }
        return text
    }

    /** One file: the mark on its first line, then the text. Its date is when it was last checked. */
    private class Kept(val tag: String, private val file: File) {
        val checkedAt = file.lastModified()
        fun text(): String = file.readText().substring(tag.length + 1)
    }

    private fun kept(file: File): Kept? =
        runCatching { file.bufferedReader().use { it.readLine() } }.getOrNull()?.let { Kept(it, file) }

    private fun fileOf(url: String): File? {
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
        return File(dir ?: return null, sha.take(12).joinToString("") { "%02x".format(it) })
    }
}
