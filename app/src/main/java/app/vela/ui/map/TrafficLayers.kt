package app.vela.ui.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import app.vela.core.traffic.TrafficIncidents
import app.vela.core.traffic.TrafficLines
import app.vela.core.traffic.TrafficPicture
import app.vela.offline.TrafficTiles
import java.lang.ref.WeakReference
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.expressions.Expression.get
import org.maplibre.android.style.expressions.Expression.interpolate
import org.maplibre.android.style.expressions.Expression.linear
import org.maplibre.android.style.expressions.Expression.literal
import org.maplibre.android.style.expressions.Expression.match
import org.maplibre.android.style.expressions.Expression.product
import org.maplibre.android.style.expressions.Expression.stop
import org.maplibre.android.style.expressions.Expression.zoom
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.layers.TransitionOptions
import org.maplibre.android.style.sources.TileSet
import org.maplibre.android.style.sources.VectorSource

/**
 * The traffic layer as lines on the map's own roads ([TrafficTiles]): a darker edge, the color on
 * top of it, and the incident signs. Every width reads the zoom alone, so a pinch thins or widens
 * the lines a little each frame and a new tile looks like the one it replaces.
 */
internal object TrafficLayers {
    const val EDGE = "vela-traffic-edge"
    const val INCIDENTS = "vela-traffic-incidents"
    private const val SRC = "vela-traffic-lines-src"

    /** The lines by [TrafficLines.NEW]: the roads the level above had, and those new on an even and on
     *  an odd zoom. The new ones have layers of their own to come in with, two because the level
     *  they follow is still on the map then, with its own new ones. */
    internal val LINES = listOf(MapLayerOrder.TRAFFIC, "vela-traffic-even", "vela-traffic-odd")
    internal val EDGES = listOf(EDGE, "vela-traffic-even-edge", "vela-traffic-odd-edge")
    private const val RANKS = 6

    /** Line width in dp by zoom, motorway first. The zooms are whole: MapLibre works a width that
     *  also depends on the road out at whole zooms and draws the ones between from those. */
    private val WIDTHS = listOf(
        5 to floatArrayOf(1.2f, 1.0f, 0f, 0f, 0f, 0f),
        8 to floatArrayOf(1.8f, 1.5f, 1.0f, 0f, 0f, 0f),
        10 to floatArrayOf(2.3f, 2.0f, 1.5f, 1.0f, 0f, 0f),
        12 to floatArrayOf(2.8f, 2.5f, 2.0f, 1.6f, 1.1f, 0f),
        14 to floatArrayOf(3.6f, 3.2f, 2.7f, 2.3f, 1.9f, 1.5f),
        16 to floatArrayOf(5.0f, 4.6f, 3.9f, 3.5f, 3.1f, 2.6f),
        18 to floatArrayOf(7.0f, 6.5f, 5.8f, 5.3f, 4.8f, 4.2f),
        20 to floatArrayOf(10f, 9.5f, 8.5f, 8.0f, 7.5f, 7.0f),
    )
    private const val EDGE_DP = 0.7f

    /** How far beside the road's line a direction runs, in widths: a two-way road's, and a
     *  carriageway's own, whose twin lies too close to it when zoomed out. */
    private val ASIDE = listOf(5 to 0.62f, 15 to 0.68f, 17 to 0.85f, 20 to 1.0f)
    private val ASIDE_ONE_WAY = listOf(5 to 0.58f, 12 to 0.55f, 15 to 0f)

    private class Look(val fill: IntArray, val edge: IntArray)
    private val LIGHT = Look(
        intArrayOf(0xff16e098.toInt(), 0xffffcf43.toInt(), 0xfff34d41.toInt(), 0xffa82626.toInt()),
        intArrayOf(0xff049c65.toInt(), 0xffe3a81a.toInt(), 0xffb3342b.toInt(), 0xff712222.toInt()),
    )
    private val DARK = Look(
        intArrayOf(0xff388e3c.toInt(), 0xfff9a825.toInt(), 0xffe53935.toInt(), 0xffa01212.toInt()),
        intArrayOf(0xff242f3e.toInt(), 0xff242f3e.toInt(), 0xff242f3e.toInt(), 0xff242f3e.toInt()),
    )

    fun on(): Boolean = app.vela.ui.AppTune.on("trafficLines", true)

    private fun lerp(at: List<Pair<Int, Float>>, z: Int): Float {
        val hi = at.firstOrNull { it.first >= z } ?: return at.last().second
        val lo = at.last { it.first <= z || it == at.first() }
        if (hi.first <= lo.first) return lo.second
        return lo.second + (hi.second - lo.second) * (z - lo.first) / (hi.first - lo.first)
    }

    internal fun width(rank: Int, z: Int): Float = lerp(WIDTHS.map { (at, w) -> at to w[rank] }, z)

    /** A line value by zoom, worked out for each rank at every whole zoom. */
    private fun byRank(value: (rank: Int, z: Int) -> Expression): Expression = interpolate(
        linear(), zoom(),
        *(5..20).map { z ->
            stop(z, match(get(TrafficLines.RANK), value(0, z), *(1 until RANKS).map { r -> stop(r, value(r, z)) }.toTypedArray()))
        }.toTypedArray(),
    )

    private fun color(c: IntArray) = match(
        get(TrafficLines.LEVEL), Expression.color(c[0]),
        stop(TrafficPicture.SLOW, Expression.color(c[1])), stop(TrafficPicture.HEAVY, Expression.color(c[2])), stop(TrafficPicture.JAM, Expression.color(c[3])),
    )

    private fun line(id: String, new: Int, extra: Float, colors: IntArray) = LineLayer(id, SRC).apply {
        sourceLayer = TrafficLines.LAYER
        setFilter(Expression.eq(get(TrafficLines.NEW), literal(new)))
        setProperties(
            PropertyFactory.lineColor(color(colors)),
            PropertyFactory.lineWidth(byRank { r, z -> literal(width(r, z) + if (width(r, z) > 0f) extra else 0f) }),
            PropertyFactory.lineOffset(
                byRank { r, z ->
                    product(
                        get(TrafficLines.SIDE),
                        match(get(TrafficLines.ONE_WAY), literal(width(r, z) * lerp(ASIDE, z)), stop(1, literal(width(r, z) * lerp(ASIDE_ONE_WAY, z)))),
                    )
                },
            ),
            // The big roads on top, and of two colors on one road the worse.
            PropertyFactory.lineSortKey(Expression.sum(product(get(TrafficLines.RANK), literal(-10)), get(TrafficLines.LEVEL))),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            PropertyFactory.lineCap(Property.LINE_CAP_BUTT),
        )
    }

    private var lastDark: Boolean? = null

    fun ensure(style: Style, on: Boolean, dark: Boolean, density: Float) {
        val present = style.getLayer(MapLayerOrder.TRAFFIC) is LineLayer
        if (!on) {
            if (present) remove(style)
            return
        }
        val look = if (dark) DARK else LIGHT
        if (present) {
            if (lastDark == dark) return
            for (id in LINES) (style.getLayer(id) as? LineLayer)?.setProperties(PropertyFactory.lineColor(color(look.fill)))
            for (id in EDGES) (style.getLayer(id) as? LineLayer)?.setProperties(PropertyFactory.lineColor(color(look.edge)))
            lastDark = dark
            return
        }
        lastDark = dark
        if (style.getSource(SRC) == null) {
            val tiles = TileSet("2.2.0", TrafficTiles.TILES).apply {
                minZoom = TrafficTiles.MIN_ZOOM.toFloat(); maxZoom = TrafficTiles.MAX_ZOOM.toFloat()
            }
            // Old in two minutes, so not worth a place in the map's store.
            style.addSource(VectorSource(SRC, tiles).apply { isVolatile = true; prefetchZoomDelta = 2 })
        }
        // Bottom up: every edge, then every line, the roads that were there before above the new ones.
        style.place(line(EDGE, 0, 2 * EDGE_DP, look.edge), MapLayerOrder.traffic(StyleStack(style)))
        style.addLayerAbove(line(LINES[0], 0, 0f, look.fill), EDGE)
        for (new in 1..2) {
            style.addLayerBelow(line(EDGES[new], new, 2 * EDGE_DP, look.edge), EDGE)
            style.addLayerBelow(line(LINES[new], new, 0f, look.fill), LINES[0])
        }
        onMap = WeakReference(style)
        TrafficTiles.onNewLevel = { z -> main.postAtFrontOfQueue { bringIn(z) } }
        for ((kind, img) in SIGNS) if (style.getImage(img) == null) style.addImage(img, sign(kind, density))
        style.place(
            SymbolLayer(INCIDENTS, SRC).apply {
                sourceLayer = TrafficIncidents.LAYER
                minZoom = 9f
                setProperties(
                    PropertyFactory.iconImage(
                        match(get(TrafficIncidents.KIND), literal(SIGNS.getValue(TrafficIncidents.OTHER)), *SIGNS.map { (k, img) -> stop(k, literal(img)) }.toTypedArray()),
                    ),
                    PropertyFactory.iconSize(interpolate(linear(), zoom(), stop(9, 0.62f), stop(13, 0.8f), stop(16, 1f))),
                    PropertyFactory.iconPadding(1f),
                )
            },
            MapLayerOrder.incidents(StyleStack(style)),
        )
    }

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var onMap: WeakReference<Style>? = null

    /** Level [z] is about to go to the map: its new roads start from nothing. Once a frame has seen
     *  that they are eased in; set together, the map would only see the last value. */
    private fun bringIn(z: Int) {
        val ms = app.vela.ui.AppTune.value("trafficFadeMs", FADE_MS).coerceIn(0.0, 1000.0).toLong()
        if (ms == 0L) return
        val which = 1 + (z and 1)
        ease(which, 0f, 0)
        main.postDelayed({ ease(which, 1f, ms) }, HIDDEN_MS)
    }

    private fun ease(which: Int, opacity: Float, ms: Long) {
        val style = onMap?.get()?.takeIf { it.isFullyLoaded } ?: return
        for (id in listOf(LINES[which], EDGES[which])) (style.getLayer(id) as? LineLayer)?.apply {
            lineOpacityTransition = TransitionOptions(ms, 0)
            setProperties(PropertyFactory.lineOpacity(opacity))
        }
    }

    private const val FADE_MS = 250.0
    /** From hiding a level's new roads to easing them in: its tiles are laid out in this time. */
    private const val HIDDEN_MS = 80L

    fun remove(style: Style) {
        for (id in listOf(INCIDENTS) + LINES + EDGES) style.removeLayer(id)
        style.getSource(SRC)?.let { runCatching { style.removeSource(it) } }
        lastDark = null
    }

    private val SIGNS = mapOf(
        TrafficIncidents.CLOSED to "vela-incident-closed", TrafficIncidents.CRASH to "vela-incident-crash",
        TrafficIncidents.WORKS to "vela-incident-works", TrafficIncidents.OTHER to "vela-incident-other",
    )

    /** A sign 22 dp across: a white ring, the sign's color, and what it stands for. */
    private fun sign(kind: Int, density: Float): Bitmap {
        val s = Math.round(22 * density)
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888).apply { this.density = Math.round(density * 160) }
        val c = Canvas(bmp)
        c.scale(s / 22f, s / 22f)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.WHITE; c.drawCircle(11f, 11f, 10.5f, p)
        val works = kind == TrafficIncidents.WORKS || kind == TrafficIncidents.OTHER
        p.color = if (works) 0xffffbc2a.toInt() else 0xffec1a1a.toInt(); c.drawCircle(11f, 11f, 9f, p)
        val ink = if (works) 0xff202124.toInt() else Color.WHITE
        p.color = ink
        when (kind) {
            TrafficIncidents.CLOSED -> c.drawRoundRect(RectF(5.5f, 9.6f, 16.5f, 12.4f), 0.8f, 0.8f, p)
            TrafficIncidents.WORKS -> { // a barrier: two boards on two posts
                c.drawRoundRect(RectF(5f, 7f, 17f, 10.2f), 0.6f, 0.6f, p)
                c.drawRoundRect(RectF(5f, 11.6f, 17f, 13.4f), 0.6f, 0.6f, p)
                c.drawRect(6.8f, 10f, 8.2f, 16f, p); c.drawRect(13.8f, 10f, 15.2f, 16f, p)
                p.color = 0xffffbc2a.toInt()
                for (x in listOf(6.6f, 10.2f, 13.8f)) c.drawPath(Path().apply { moveTo(x + 1.3f, 7f); lineTo(x + 2.7f, 7f); lineTo(x + 1.4f, 10.2f); lineTo(x, 10.2f); close() }, p)
            }
            TrafficIncidents.CRASH -> { // a car from the front
                c.drawPath(Path().apply { moveTo(7.6f, 6.4f); lineTo(14.4f, 6.4f); lineTo(16.2f, 10.4f); lineTo(5.8f, 10.4f); close() }, p)
                c.drawRoundRect(RectF(5.2f, 9.8f, 16.8f, 14.2f), 1f, 1f, p)
                c.drawRect(6.2f, 13.6f, 8.4f, 16f, p); c.drawRect(13.6f, 13.6f, 15.8f, 16f, p)
                p.color = 0xffec1a1a.toInt()
                c.drawCircle(7.7f, 12f, 1f, p); c.drawCircle(14.3f, 12f, 1f, p)
            }
            else -> { c.drawRoundRect(RectF(9.9f, 5f, 12.1f, 12.6f), 1f, 1f, p); c.drawCircle(11f, 15.4f, 1.3f, p) }
        }
        return bmp
    }
}
