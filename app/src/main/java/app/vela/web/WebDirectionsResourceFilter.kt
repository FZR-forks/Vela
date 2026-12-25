package app.vela.web

/**
 * Blocks heavy visual subresources (map tiles, photos, fonts, icons, stylesheets, media) inside the
 * hidden pages nobody sees. [WebDirectionsFetcher] reads the JSON payload in
 * `window.APP_INITIALIZATION_STATE`. The others ([HiddenWebView.shouldBlockResource]) read a page's
 * elements, picture addresses included, and some need its layout: a list that loads by being
 * scrolled keeps the stylesheets. Scripts and the page's own requests always pass.
 */
internal object WebDirectionsResourceFilter {
    private val BLOCKED_HOSTS = listOf(
        "fonts.googleapis.com",
        "fonts.gstatic.com",
        "ggpht.com",
        "streetviewpixels-pa.googleapis.com",
        "googleusercontent.com",
    )
    private val TILE_HOST_PREFIXES = listOf("khms", "geo0.", "geo1.", "geo2.", "geo3.", "cbks")
    private val BLOCKED_PATH_PREFIXES = listOf("/maps/vt", "/vt/")
    private val BLOCKED_EXTENSIONS = listOf(
        ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico",
        ".woff", ".woff2", ".ttf", ".otf", ".eot",
        ".mp4", ".webm",
    )

    fun shouldBlock(host: String?, path: String?, isMainFrame: Boolean, keepStyles: Boolean = false): Boolean {
        if (isMainFrame) return false
        val h = host?.lowercase().orEmpty()
        val p = path?.lowercase().orEmpty()
        if (BLOCKED_HOSTS.any { h == it || h.endsWith(".$it") }) return true
        if (TILE_HOST_PREFIXES.any { h.startsWith(it) }) return true
        if (BLOCKED_PATH_PREFIXES.any { p.startsWith(it) }) return true
        if (BLOCKED_EXTENSIONS.any { p.endsWith(it) }) return true
        if (!keepStyles && p.endsWith(".css")) return true
        return false
    }
}
