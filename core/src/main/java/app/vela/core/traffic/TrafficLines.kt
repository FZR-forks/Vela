package app.vela.core.traffic

import app.vela.core.util.MvtLines
import app.vela.core.util.MvtWriter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cosh
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Google's traffic colors on the map's own roads. The traffic comes as a picture ([TrafficPicture]);
 * drawn as one it swells and blurs with the zoom, jumps to another thickness at each level and lies
 * beside the road. Here every road of the tile looks across the picture for the bands that run along
 * it, and the tile that goes to the map holds the road's own line, cut where the color changes. The
 * line's width is then the map's to choose, smoothly, at any zoom.
 */
object TrafficLines {
    const val LAYER = "traffic"
    const val LEVEL = "level"
    /** 0 motorway to 5 street. */
    const val RANK = "rank"
    /** The side of the road's line the traffic runs on: 1 right, -1 left, 0 on the line. */
    const val SIDE = "side"
    /** 1 for a carriageway of its own, 0 for one direction of a two-way road. */
    const val ONE_WAY = "one"

    /** 0 for a road the level above has traffic on too; else the road is new with this tile's zoom, 1
     *  on an even zoom and 2 on an odd one. The map brings the new ones in gently ([isNew]). */
    const val NEW = "new"

    private val RANKS = mapOf("motorway" to 0, "trunk" to 1, "primary" to 2, "secondary" to 3, "tertiary" to 4, "minor" to 5)
    /** The lowest tile zoom each rank is in. The map draws each in from nothing at that zoom. */
    val FROM = intArrayOf(5, 5, 8, 10, 12, 14)

    private const val STEP = 4f
    /** Bands wider than this are motorways', which nothing below a trunk road or a ramp takes. */
    private const val WIDE = 13f
    /** A longer run across the road is a band crossing it. */
    private const val CROSSING = 27
    private const val GAP = 9
    /** Bands run together where big roads meet, too wide to tell apart. There a big road takes the
     *  color under its line, over at most this many points. */
    private const val MERGED = 60
    private const val SHORT = 4
    /** Points a line goes on for past the tile's edge, and looks back for its color inside it. */
    private const val SPILL = 6
    private const val SPILL_IN = 4
    /** Ramps come in with this zoom's tiles: below it they lie under their roads' bands. */
    const val RAMPS_FROM = 13
    /** A ramp whose band covers less of it than this has a road's band beside it, not its own. */
    private const val RAMP_SHARE = 0.5f

    class Road(val rank: Int, val ramp: Boolean, val oneWay: Boolean, val x: FloatArray, val y: FloatArray)
    class Piece(val level: Int, val rank: Int, val side: Int, val oneWay: Boolean, val x: FloatArray, val y: FloatArray)

    /**
     * The roads of tile [z]/[x]/[y] in pixels of a picture [size] wide, from the map's own tile
     * [roadZ]/.. that holds it, joined end to end where one simply goes on into the next.
     */
    fun roads(raw: ByteArray, z: Int, x: Int, y: Int, roadZ: Int, size: Int): List<Road> {
        val up = z - roadZ
        val scale = 1 shl up
        val ox = x - ((x shr up) shl up)
        val oy = y - ((y shr up) shl up)
        val pad = size / 32f
        val out = ArrayList<Road>()
        for (l in MvtLines.decodeRaw(raw, "transportation")) {
            val rank = RANKS[l.props["class"]] ?: continue
            val ramp = l.props["ramp"] == "1"
            if (z < FROM[rank] || (ramp && z < RAMPS_FROM)) continue
            val dir = l.props["oneway"]?.toIntOrNull() ?: 0
            val n = l.xy.size / 2
            val px = FloatArray(n); val py = FloatArray(n)
            var inside = false
            for (i in 0 until n) {
                val j = if (dir < 0) n - 1 - i else i
                px[i] = (l.xy[2 * j].toFloat() / l.extent * scale - ox) * size
                py[i] = (l.xy[2 * j + 1].toFloat() / l.extent * scale - oy) * size
            }
            for (i in 1 until n) if (
                maxOf(px[i], px[i - 1]) >= -pad && minOf(px[i], px[i - 1]) <= size + pad &&
                maxOf(py[i], py[i - 1]) >= -pad && minOf(py[i], py[i - 1]) <= size + pad
            ) { inside = true; break }
            if (inside) out += Road(rank, ramp, dir != 0, px, py)
        }
        return join(out)
    }

    /** Joins roads of one kind that meet end to end with no third one there. Shorter ones read badly:
     *  a stretch hidden under a bridge, or one block long, needs its neighbors. */
    internal fun join(roads: List<Road>): List<Road> {
        fun key(x: Float, y: Float) = ((x * 4).roundToInt().toLong() shl 32) xor ((y * 4).roundToInt().toLong() and 0xffffffffL)
        val ends = HashMap<Long, ArrayList<Int>>()
        roads.forEachIndexed { i, r ->
            ends.getOrPut(key(r.x.first(), r.y.first())) { ArrayList(2) } += i
            ends.getOrPut(key(r.x.last(), r.y.last())) { ArrayList(2) } += i
        }
        val used = BooleanArray(roads.size)
        // The one road that goes on from (x, y), and whether it has to be turned around to do so.
        // A one-way road only goes on head to tail.
        fun next(i: Int, x: Float, y: Float, ahead: Boolean): Pair<Int, Boolean>? {
            val there = ends[key(x, y)] ?: return null
            if (there.size != 2) return null
            val j = if (there[0] == i) there[1] else there[0]
            val a = roads[i]; val b = roads[j]
            if (j == i || used[j] || a.rank != b.rank || a.ramp != b.ramp || a.oneWay != b.oneWay) return null
            val starts = key(b.x.first(), b.y.first()) == key(x, y)
            val turned = starts != ahead
            return if (turned && b.oneWay) null else j to turned
        }
        val out = ArrayList<Road>()
        for (i in roads.indices) {
            if (used[i]) continue
            used[i] = true
            val parts = ArrayDeque<Pair<Int, Boolean>>()
            parts += i to false
            for (ahead in listOf(true, false)) {
                var at = i to false
                while (true) {
                    val r = roads[at.first]
                    val last = ahead != at.second
                    at = next(at.first, if (last) r.x.last() else r.x.first(), if (last) r.y.last() else r.y.first(), ahead) ?: break
                    used[at.first] = true
                    if (ahead) parts.addLast(at) else parts.addFirst(at)
                }
            }
            if (parts.size == 1) { out += roads[i]; continue }
            val n = parts.sumOf { roads[it.first].x.size } - (parts.size - 1)
            val px = FloatArray(n); val py = FloatArray(n)
            var k = 0
            parts.forEachIndexed { p, (j, flip) ->
                val r = roads[j]
                for (q in r.x.indices) {
                    if (p > 0 && q == 0) continue
                    val s = if (flip) r.x.size - 1 - q else q
                    px[k] = r.x[s]; py[k] = r.y[s]; k++
                }
            }
            out += Road(roads[i].rank, roads[i].ramp, roads[i].oneWay, px, py)
        }
        return out
    }

    /** Points [STEP] apart along a road, with the direction there. */
    private class Walk(r: Road) {
        val at: FloatArray // distance of each vertex
        val n: Int
        val x: FloatArray; val y: FloatArray; val dx: FloatArray; val dy: FloatArray
        val step: Float
        init {
            at = FloatArray(r.x.size)
            for (i in 1 until at.size) at[i] = at[i - 1] + hypot(r.x[i] - r.x[i - 1], r.y[i] - r.y[i - 1])
            val len = at.last()
            n = maxOf(2, (len / STEP).roundToInt() + 1)
            step = len / (n - 1)
            x = FloatArray(n); y = FloatArray(n); dx = FloatArray(n); dy = FloatArray(n)
            var s = 1
            for (i in 0 until n) {
                val d = i * step
                while (s < at.size - 1 && at[s] < d) s++
                val seg = (at[s] - at[s - 1]).coerceAtLeast(1e-3f)
                val f = ((d - at[s - 1]) / seg).coerceIn(0f, 1f)
                x[i] = r.x[s - 1] + (r.x[s] - r.x[s - 1]) * f
                y[i] = r.y[s - 1] + (r.y[s] - r.y[s - 1]) * f
                dx[i] = (r.x[s] - r.x[s - 1]) / seg; dy[i] = (r.y[s] - r.y[s - 1]) / seg
            }
        }
    }

    /** The bands across one point of a road: each one's middle, right of the road positive. */
    private class Bands(max: Int = MAX) {
        var n = 0
        val mid = FloatArray(max); val wide = FloatArray(max); val level = IntArray(max)
        fun add(m: Float, w: Float, l: Int) { if (n < MAX) { mid[n] = m; wide[n] = w; level[n] = l; n++ } }
        companion object { const val MAX = 6 }
    }

    private val NO_BANDS = Bands(0)

    private fun across(p: TrafficPicture, x: Float, y: Float, dx: Float, dy: Float, reach: Int): Bands {
        val out = Bands()
        var start = 0; var level = 0
        fun close(end: Int) {
            if (level != 0) {
                val w = end - start
                if (w <= CROSSING) out.add((start + end - 1) / 2f, w.toFloat(), level)
            }
            level = 0
        }
        // One pixel past the reach on both sides, so a band the reach cuts still shows its width.
        for (d in -reach - 8..reach + 8) {
            val c = p.at((x - dy * d).roundToInt(), (y + dx * d).roundToInt())
            val core = if (c in 1..4) c else 0
            if (core != level) { close(d); level = core; start = d }
        }
        close(reach + 9)
        return out
    }

    /** Where a tile's row is, meters a pixel. */
    private fun metersPerPixel(z: Int, y: Int, size: Int): Float {
        val my = PI * (1 - 2 * (y + 0.5) / (1 shl z))
        return (40_075_017.0 / cosh(my) / (1 shl z) / size).toFloat()
    }

    fun match(roads: List<Road>, p: TrafficPicture, z: Int, y: Int, mask: TrafficMask = p.mask()): List<Piece> {
        val size = p.width
        // Google's roads and OpenStreetMap's lie up to about 5 m apart.
        val apart = (5f / metersPerPixel(z, y, size)).coerceIn(1.5f, 9f)
        val near = Near(roads, size)
        val walks = roads.map { Walk(it) }
        // Most points have no traffic in sight, and one look at the mask tells which.
        fun reach(big: Boolean) = (if (big) 14 else 10) + apart.roundToInt()
        fun sight(big: Boolean) = mask.grown((reach(big) + 8 + TrafficMask.CELL - 1) / TrafficMask.CELL)
        val wide = sight(true); val narrow = sight(false)
        val seen = roads.mapIndexed { i, r ->
            val reach = reach(r.rank <= 1)
            val w = walks[i]
            val busy = if (r.rank <= 1) wide else narrow
            Array(w.n) { k ->
                if (w.x[k] < -STEP || w.y[k] < -STEP || w.x[k] > size + STEP || w.y[k] > size + STEP) null
                else if (!busy.at(w.x[k], w.y[k])) NO_BANDS
                else across(p, w.x[k], w.y[k], w.dx[k], w.dy[k], reach)
            }
        }
        fun fits(r: Road, b: Bands, i: Int) = b.wide[i] <= WIDE || r.rank <= 1 || r.ramp
        // How far to the side the picture draws a carriageway of its own: the usual distance in this
        // tile, for the big roads and for the rest. Its sign is the side the country drives on.
        val shift = FloatArray(2)
        for (g in 0..1) {
            val all = ArrayList<Float>()
            roads.forEachIndexed { i, r ->
                if (!r.oneWay || (r.rank <= 1) != (g == 0)) return@forEachIndexed
                seen[i].forEach { b ->
                    if (b == null) return@forEach
                    var best = Float.NaN
                    for (k in 0 until b.n) if (fits(r, b, k) && (best.isNaN() || abs(b.mid[k]) < abs(best))) best = b.mid[k]
                    if (!best.isNaN() && abs(best) <= 12f) all += best
                }
            }
            if (all.size >= 12) { all.sort(); shift[g] = all[all.size / 2] }
        }
        val out = ArrayList<Piece>()
        roads.forEachIndexed { i, r ->
            val w = walks[i]
            if (r.oneWay) {
                val s = shift[if (r.rank <= 1) 0 else 1]
                val tol = apart + 4f
                val mid = FloatArray(w.n) { Float.NaN }
                val lvl = IntArray(w.n)
                for (k in 0 until w.n) {
                    val b = seen[i][k] ?: continue
                    var best = -1
                    for (j in 0 until b.n) if (fits(r, b, j) && (best < 0 || abs(b.mid[j] - s) < abs(b.mid[best] - s))) best = j
                    if (best < 0 || abs(b.mid[best] - s) > tol) continue
                    if (near.closer(w.x[k] - w.dy[k] * b.mid[best], w.y[k] + w.dx[k] * b.mid[best], w.dx[k], w.dy[k], i, abs(b.mid[best] - s), shift)) continue
                    mid[k] = b.mid[best]; lvl[k] = b.level[best]
                }
                val side = if (s > 1.2f) 1 else if (s < -1.2f) -1 else 0
                emit(r, w, spill(settle(mid, lvl, w.step, under(p, r, w, s)), seen[i]), side, out)
            } else {
                val left = FloatArray(w.n) { Float.NaN }; val right = FloatArray(w.n) { Float.NaN }
                val ll = IntArray(w.n); val rl = IntArray(w.n)
                for (k in 0 until w.n) {
                    val b = seen[i][k] ?: continue
                    // The two directions are a pair with the road between them.
                    var a = -1; var c = -1; var off = Float.MAX_VALUE
                    for (m in 0 until b.n) for (q in m + 1 until b.n) {
                        val gap = b.mid[q] - b.mid[m]
                        val o = abs(b.mid[q] + b.mid[m]) / 2
                        if (gap in 3f..24f && fits(r, b, m) && fits(r, b, q) && o < off) { off = o; a = m; c = q }
                    }
                    fun taken(j: Int) = near.closer(w.x[k] - w.dy[k] * b.mid[j], w.y[k] + w.dx[k] * b.mid[j], w.dx[k], w.dy[k], i, abs(abs(b.mid[j]) - 4f), shift)
                    if (a >= 0 && off <= apart + 1.5f) {
                        if (!taken(a)) { left[k] = b.mid[a]; ll[k] = b.level[a] }
                        if (!taken(c)) { right[k] = b.mid[c]; rl[k] = b.level[c] }
                        continue
                    }
                    var one = -1
                    for (j in 0 until b.n) if (fits(r, b, j) && (one < 0 || abs(b.mid[j]) < abs(b.mid[one]))) one = j
                    if (one < 0 || abs(b.mid[one]) > apart + 6f || taken(one)) continue
                    val m = b.mid[one]
                    if (m <= 1.5f) { left[k] = m; ll[k] = b.level[one] }
                    if (m >= -1.5f) { right[k] = m; rl[k] = b.level[one] }
                }
                emit(r, w, spill(settle(right, rl, w.step, under(p, r, w, 4f)), seen[i]), 1, out)
                emit(r, w, spill(settle(left, ll, w.step, under(p, r, w, -4f)), seen[i]), -1, out)
            }
        }
        return out
    }

    /** The color under a big road's own line, [off] to its side; null for the rest. */
    private fun under(p: TrafficPicture, r: Road, w: Walk, off: Float): IntArray? {
        if (r.rank > 1 || r.ramp) return null
        return IntArray(w.n) { k ->
            val c = p.at((w.x[k] - w.dy[k] * off).roundToInt(), (w.y[k] + w.dx[k] * off).roundToInt())
            if (c > 0) c and 7 else 0
        }
    }

    /** Keeps the points where the band runs along the road, bridges short stretches where another
     *  road's band or a sign covers it, and drops scraps. */
    internal fun settle(mid: FloatArray, level: IntArray, step: Float, under: IntArray? = null): IntArray {
        val n = mid.size
        val out = IntArray(n)
        val most = 0.4f * step.coerceAtLeast(1f) + 0.6f
        for (i in 0 until n) {
            if (mid[i].isNaN()) continue
            val a = i > 0 && !mid[i - 1].isNaN() && abs(mid[i] - mid[i - 1]) <= most
            val b = i < n - 1 && !mid[i + 1].isNaN() && abs(mid[i] - mid[i + 1]) <= most
            if (a || b) out[i] = level[i]
        }
        // Scraps first, or two of them would be bridged into a line.
        var i = 0
        while (i < n) {
            if (out[i] == 0) { i++; continue }
            var j = i
            while (j < n && out[j] != 0) j++
            if (j - i < minOf(SHORT, (n + 1) / 2)) for (k in i until j) out[k] = 0
            i = j
        }
        i = 0
        while (i < n) {
            if (out[i] != 0) { i++; continue }
            var j = i
            while (j < n && out[j] == 0) j++
            val open = i == 0 || j == n
            if (under != null && j - i in 2..MERGED && (i until j).count { under[it] != 0 } * 10 >= (j - i) * 9) {
                for (k in i until j) out[k] = if (under[k] != 0) under[k] else if (k > 0) out[k - 1] else 0
            } else if ((i > 0 || j < n) && j - i <= (if (open) GAP / 2 else GAP)) {
                val before = if (i > 0) out[i - 1] else out[j]
                val after = if (j < n) out[j] else before
                for (k in i until j) out[k] = if (k - i < (j - i + 1) / 2) before else after
            }
            i = j
        }
        return out
    }

    /** Runs a line on past the tile's edge, where there is no picture ([seen] is null), with the color
     *  it leaves the tile with. The map cuts it off there; a line that ends at the edge ends square to
     *  itself and leaves a notch. */
    private fun spill(level: IntArray, seen: Array<Bands?>): IntArray {
        val n = level.size
        fun from(edge: Int, out: Int) {
            // The last points inside look across the edge too and may have found nothing.
            var last = edge
            while (last in 0 until n && seen[last] != null && level[last] == 0 && abs(last - edge) < SPILL_IN) last -= out
            if (last !in 0 until n || seen[last] == null || level[last] == 0) return
            var k = last + out
            while (k in 0 until n && abs(k - edge) <= SPILL && (seen[k] == null || level[k] == 0)) { level[k] = level[last]; k += out }
        }
        for (k in 1 until n) {
            if (seen[k] == null && seen[k - 1] != null) from(k - 1, 1)
            if (seen[k] != null && seen[k - 1] == null) from(k, -1)
        }
        return level
    }

    private fun emit(r: Road, w: Walk, level: IntArray, side: Int, out: MutableList<Piece>) {
        if (r.ramp && level.count { it != 0 } < w.n * RAMP_SHARE) return
        var i = 0
        while (i < w.n) {
            val l = level[i]
            var j = i
            while (j + 1 < w.n && level[j + 1] == l) j++
            if (l != 0) {
                val from = if (i == 0) 0f else (i - 0.5f) * w.step
                val to = if (j == w.n - 1) w.at.last() else (j + 0.5f) * w.step
                cut(r, w.at, from, to)?.let { (x, y) -> out += Piece(l, r.rank + if (r.ramp) 1 else 0, side, r.oneWay, x, y) }
            }
            i = j + 1
        }
    }

    private fun cut(r: Road, at: FloatArray, from: Float, to: Float): Pair<FloatArray, FloatArray>? {
        if (to - from < 0.5f) return null
        val x = ArrayList<Float>(); val y = ArrayList<Float>()
        fun on(d: Float, s: Int) {
            val f = ((d - at[s - 1]) / (at[s] - at[s - 1]).coerceAtLeast(1e-3f)).coerceIn(0f, 1f)
            x += r.x[s - 1] + (r.x[s] - r.x[s - 1]) * f
            y += r.y[s - 1] + (r.y[s] - r.y[s - 1]) * f
        }
        var s = 1
        while (s < at.size - 1 && at[s] <= from) s++
        on(from, s)
        while (s < at.size - 1 && at[s] < to) { x += r.x[s]; y += r.y[s]; s++ }
        on(to, s)
        return x.toFloatArray() to y.toFloatArray()
    }

    /** Which road a band belongs to where several run side by side. */
    private class Near(val roads: List<Road>, val size: Int) {
        private val cells = HashMap<Int, IntArray>()
        private val count = HashMap<Int, Int>()
        private fun cell(x: Float, y: Float) = ((x / CELL).toInt() + 8) * 4096 + (y / CELL).toInt() + 8

        init {
            roads.forEachIndexed { i, r ->
                for (s in 1 until r.x.size) {
                    val len = hypot(r.x[s] - r.x[s - 1], r.y[s] - r.y[s - 1])
                    val n = (len / (CELL / 2)).toInt() + 1
                    var last = Int.MIN_VALUE
                    for (k in 0..n) {
                        val c = cell(r.x[s - 1] + (r.x[s] - r.x[s - 1]) * k / n, r.y[s - 1] + (r.y[s] - r.y[s - 1]) * k / n)
                        if (c == last) continue
                        last = c
                        val at = count[c] ?: 0
                        val a = cells[c].let { if (it == null) IntArray(8) else if (at + 2 > it.size) it.copyOf(it.size * 2) else it }
                        a[at] = i; a[at + 1] = s
                        cells[c] = a; count[c] = at + 2
                    }
                }
            }
        }

        /** Whether another road running the same way fits the band at ([x], [y]) better than road
         *  [own], which it fits to within [cost]. */
        fun closer(x: Float, y: Float, dx: Float, dy: Float, own: Int, cost: Float, shift: FloatArray): Boolean {
            if (cost < 1.5f) return false
            val cx = (x / CELL).toInt() + 8; val cy = (y / CELL).toInt() + 8
            for (a in cx - 1..cx + 1) for (b in cy - 1..cy + 1) {
                val c = a * 4096 + b
                val list = cells[c] ?: continue
                for (k in 0 until count.getValue(c) step 2) {
                    val i = list[k]
                    if (i == own) continue
                    val r = roads[i]
                    if (r.rank > roads[own].rank + 1) continue
                    val s = list[k + 1]
                    val sx = r.x[s] - r.x[s - 1]; val sy = r.y[s] - r.y[s - 1]
                    val len = hypot(sx, sy)
                    if (len < 0.5f) continue
                    if (abs(sx * dx + sy * dy) / len < 0.9f) continue
                    val t = ((x - r.x[s - 1]) * sx + (y - r.y[s - 1]) * sy) / (len * len)
                    if (t < 0f || t > 1f) continue
                    // Right of that road positive, as a band's middle is.
                    val d = ((y - r.y[s - 1]) * sx - (x - r.x[s - 1]) * sy) / len
                    val fit = if (r.oneWay) abs(d - shift[if (r.rank <= 1) 0 else 1]) else abs(abs(d) - 4f)
                    if (fit + 1f < cost) return true
                }
            }
            return false
        }

        companion object { const val CELL = 24f }
    }

    /** Whether the tile above shows no traffic where [q] runs. [above] is that tile's mask, grown a
     *  little for the bands lying beside their road, [right] and [down] the quarter of it this tile fills, 0 or 1, [size] this tile's width in pixels. */
    fun isNew(q: Piece, above: TrafficMask, right: Int, down: Int, size: Int): Boolean {
        var seen = 0; var all = 0
        for (i in 1 until q.x.size) {
            val dx = q.x[i] - q.x[i - 1]; val dy = q.y[i] - q.y[i - 1]
            val n = (hypot(dx, dy) / 16f).toInt() + 1
            for (k in 0 until n) {
                val f = (k + 0.5f) / n
                val x = q.x[i - 1] + dx * f; val y = q.y[i - 1] + dy * f
                if (x < 0 || y < 0 || x > size || y > size) continue
                all++
                if (above.at((x + right * size) / 2, (y + down * size) / 2)) seen++
            }
        }
        return all > 0 && seen * 2 < all
    }

    /** The pieces as a map tile, [new] the value of [NEW] for each. */
    fun write(pieces: List<Piece>, size: Int, to: MvtWriter = MvtWriter(), new: (Piece) -> Int = { 0 }): MvtWriter {
        val k = MvtWriter.EXTENT.toFloat() / size
        for (q in pieces) {
            val xy = IntArray(q.x.size * 2)
            for (i in q.x.indices) { xy[2 * i] = (q.x[i] * k).roundToInt(); xy[2 * i + 1] = (q.y[i] * k).roundToInt() }
            to.line(LAYER, xy, mapOf(LEVEL to q.level, RANK to q.rank, SIDE to q.side, ONE_WAY to if (q.oneWay) 1 else 0, NEW to new(q)))
        }
        return to
    }
}
