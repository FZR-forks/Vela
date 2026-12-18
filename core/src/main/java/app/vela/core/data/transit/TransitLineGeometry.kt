package app.vela.core.data.transit

import app.vela.core.model.LatLng
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Pure geometry helpers for the colored transit lines map overlay:
 * - [clipToBox] keeps only the portion of a polyline inside a padded cell box, dropping hundreds
 *   of kilometers of out-of-view intercity track that would otherwise bloat GeoJSON tiling.
 * - [deduplicateCorridors] collapses twin directional tracks (inbound/outbound 5-20 m apart on
 *   subway, S-Bahn, and tram corridors) and overlapping heavy/regional rail routes into one clean
 *   centerline while preserving crossing lines at different angles.
 * - [mergeAndOrient] stitches adjacent stop-to-stop hops of the same track (same kind, tier, and
 *   colors) into continuous ribbons and orients every ribbon canonically so parallel `lineOffset`
 *   strands never flip sides at station seams.
 * - [smoothCurve] simplifies micro-jags and applies Chaikin corner-cutting so both zoomed-out
 *   city views and street-level curves render as smooth Google Maps-style arcs instead of jagged
 *   polylines.
 * - [pointAtFraction] locates the exact arc-length midpoint of a line so line-name pills render as
 *   lightweight point features instead of duplicating full line geometries.
 */
object TransitLineGeometry {

    /** Splits [pts] into runs that enter the box `[south, north] x [west, east]`, keeping one
     *  vertex outside each crossing so lines join seamlessly across neighboring cells. */
    fun clipToBox(pts: List<LatLng>, south: Double, west: Double, north: Double, east: Double): List<List<LatLng>> {
        if (pts.size < 2) return emptyList()
        fun inside(p: LatLng) = p.lat in south..north && p.lng in west..east
        val out = ArrayList<List<LatLng>>()
        var cur = ArrayList<LatLng>()
        for (i in pts.indices) {
            val p = pts[i]
            if (inside(p)) {
                if (cur.isEmpty() && i > 0) cur.add(pts[i - 1])
                cur.add(p)
            } else if (cur.isNotEmpty()) {
                cur.add(p)
                if (cur.size >= 2) out.add(cur)
                cur = ArrayList()
            } else if (i > 0 && segmentIntersectsBox(pts[i - 1], p, south, west, north, east)) {
                out.add(listOf(pts[i - 1], p))
            }
        }
        if (cur.size >= 2) out.add(cur)
        return out
    }

    private fun segmentIntersectsBox(a: LatLng, b: LatLng, south: Double, west: Double, north: Double, east: Double): Boolean {
        val minLat = minOf(a.lat, b.lat); val maxLat = maxOf(a.lat, b.lat)
        val minLng = minOf(a.lng, b.lng); val maxLng = maxOf(a.lng, b.lng)
        return maxLat >= south && minLat <= north && maxLng >= west && minLng <= east
    }

    /** Packs `(yi, xi, bearingBin)` into one Long key for fast allocation-free spatial lookup. */
    private fun dirKey(yi: Int, xi: Int, bin: Int): Long =
        ((yi.toLong() + 1_000_000L) shl 35) or (((xi.toLong() + 1_000_000L) and 0x3FFFFFFFL) shl 3) or (bin.toLong() and 7L)

    private fun undirectedBearingBin(a: LatLng, b: LatLng): Int {
        val k = cos(Math.toRadians((a.lat + b.lat) * 0.5))
        val dy = b.lat - a.lat
        val dx = (b.lng - a.lng) * k
        var deg = Math.toDegrees(atan2(dy, dx)) % 180.0
        if (deg < 0.0) deg += 180.0
        return (deg / 30.0).roundToInt() % 6
    }

    /** Samples `(yi, xi, undirectedBearingBin)` keys along [pts] at roughly [gridLat] (~35 m at 3200). */
    private fun directionalKeys(pts: List<LatLng>, gridLat: Double, gridLng: Double): HashSet<Long> {
        val out = HashSet<Long>(pts.size * 2)
        for (i in 1 until pts.size) {
            val a = pts[i - 1]; val b = pts[i]
            val bin = undirectedBearingBin(a, b)
            val steps = maxOf(
                (abs(b.lat - a.lat) * gridLat).toInt(),
                (abs(b.lng - a.lng) * gridLng).toInt(),
            ).coerceIn(1, 64)
            for (s in 0..steps) {
                val t = s.toDouble() / steps
                val yi = floor((a.lat + (b.lat - a.lat) * t) * gridLat).toInt()
                val xi = floor((a.lng + (b.lng - a.lng) * t) * gridLng).toInt()
                out.add(dirKey(yi, xi, bin))
            }
        }
        return out
    }

    private fun isCoveredDirectional(keys: Set<Long>, covered: Set<Long>, threshold: Double): Boolean {
        if (keys.isEmpty()) return false
        var hits = 0
        for (k in keys) {
            val yi = ((k ushr 35) - 1_000_000L).toInt()
            val xi = (((k ushr 3) and 0x3FFFFFFFL) - 1_000_000L).toInt()
            val bin = (k and 7L).toInt()
            var found = false
            outer@ for (dy in -1..1) {
                for (dx in -1..1) {
                    for (db in -1..1) {
                        val nb = (bin + db + 6) % 6
                        if (dirKey(yi + dy, xi + dx, nb) in covered) {
                            found = true
                            break@outer
                        }
                    }
                }
            }
            if (found) hits++
        }
        return hits.toDouble() / keys.size >= threshold
    }

    /** Collapses twin directional tracks (e.g. eastbound + westbound tracks 5-20 m apart on the
     *  same subway, S-Bahn, or tram corridor) and redundant overlapping heavy/regional rail routes
     *  into one clean centerline per corridor. When twin subway/suburban tracks cover the same hop
     *  (mutual overlap), their line colors and labels merge onto the kept centerline so corridors
     *  never flip color from hop to hop. Crossing lines at different headings are kept. */
    fun deduplicateCorridors(lines: List<Transitous.MapLine>): List<Transitous.MapLine> {
        if (lines.size <= 1) return lines
        val out = ArrayList<Transitous.MapLine>(lines.size)
        val suburbanCovered = HashSet<Long>()

        for (tier in listOf(Transitous.Tier.SUBWAY, Transitous.Tier.SUBURBAN, Transitous.Tier.TRAM, Transitous.Tier.RAIL)) {
            val group = lines.filterTo(ArrayList()) { it.tier == tier }
            if (group.isEmpty()) continue
            // Fullest color bundles and longest stretches establish the corridor centerline first.
            group.sortWith(
                compareByDescending<Transitous.MapLine> { it.colors.size }
                    .thenByDescending { it.points.size },
            )
            val gridLat = if (tier == Transitous.Tier.RAIL) 1800.0 else 3200.0
            val gridLng = if (tier == Transitous.Tier.RAIL) 1200.0 else 2100.0
            val threshold = if (tier == Transitous.Tier.RAIL) 0.78 else 0.72
            val covered = HashSet<Long>()
            val ownerByKey = HashMap<Long, Int>()
            val ownerKeyCount = HashMap<Int, Int>()
            val mergeColors = tier == Transitous.Tier.SUBWAY || tier == Transitous.Tier.SUBURBAN
            for (l in group) {
                val keys = directionalKeys(l.points, gridLat, gridLng)
                if (mergeColors) {
                    val match = matchOwnerDirectional(keys, ownerByKey, threshold)
                    if (match != null) {
                        val (ownerIdx, ownerHits) = match
                        val ownerSize = ownerKeyCount[ownerIdx] ?: Int.MAX_VALUE
                        // Mutual overlap (>= 45% of the kept hop): same stop-to-stop stretch on an
                        // opposite or parallel track, so merge colors/labels instead of dropping them.
                        if (ownerHits * 20 >= ownerSize * 9 && (l.colors.isNotEmpty() || l.labels.isNotEmpty())) {
                            val existing = out[ownerIdx]
                            val mergedColors = dedupeSimilarColors((existing.colors + l.colors).distinct().sorted())
                                .take(Transitous.MAX_LINE_COLORS)
                            val mergedLabels = (existing.labels + l.labels).distinctBy { it.first }
                                .sortedWith(compareBy<Pair<String, String>>({ it.first.toIntOrNull() == null }, { it.first.toIntOrNull() ?: 0 }, { it.first }))
                                .take(Transitous.MAX_LABELS)
                            out[ownerIdx] = existing.copy(colors = mergedColors, labels = mergedLabels)
                        }
                        continue
                    }
                } else if (isCoveredDirectional(keys, covered, threshold)) {
                    continue
                }
                // Uncolored regional/intercity rail running on the exact same viaduct as S-Bahn
                // would only smear behind the S-Bahn's colored strands.
                if (tier == Transitous.Tier.RAIL && l.colors.isEmpty() && suburbanCovered.isNotEmpty()) {
                    val fine = directionalKeys(l.points, 3200.0, 2100.0)
                    if (isCoveredDirectional(fine, suburbanCovered, 0.75)) continue
                }
                if (tier == Transitous.Tier.TRAM && covered.isNotEmpty()) {
                    val runs = trimCoveredRuns(l.points, covered, gridLat, gridLng)
                    for (run in runs) {
                        covered.addAll(directionalKeys(run, gridLat, gridLng))
                        out.add(l.copy(points = run))
                    }
                    continue
                }
                val idx = out.size
                covered.addAll(keys)
                if (mergeColors) {
                    for (k in keys) ownerByKey.putIfAbsent(k, idx)
                    ownerKeyCount[idx] = keys.size
                }
                if (tier == Transitous.Tier.SUBURBAN) suburbanCovered.addAll(keys)
                out.add(l)
            }
        }
        return out
    }

    /** Returns `(dominantOwnerIdx, hitsOnThatOwner)` when at least [threshold] of [keys] hit
     *  [ownerByKey], or null otherwise. */
    private fun matchOwnerDirectional(keys: Set<Long>, ownerByKey: Map<Long, Int>, threshold: Double): Pair<Int, Int>? {
        if (keys.isEmpty() || ownerByKey.isEmpty()) return null
        var hits = 0
        var bestOwner = -1
        var bestCount = 0
        val counts = HashMap<Int, Int>(4)
        for (k in keys) {
            val yi = ((k ushr 35) - 1_000_000L).toInt()
            val xi = (((k ushr 3) and 0x3FFFFFFFL) - 1_000_000L).toInt()
            val bin = (k and 7L).toInt()
            var owner = -1
            outer@ for (dy in -1..1) {
                for (dx in -1..1) {
                    for (db in -1..1) {
                        val nb = (bin + db + 6) % 6
                        val found = ownerByKey[dirKey(yi + dy, xi + dx, nb)]
                        if (found != null) {
                            owner = found
                            break@outer
                        }
                    }
                }
            }
            if (owner >= 0) {
                hits++
                val c = (counts[owner] ?: 0) + 1
                counts[owner] = c
                if (c > bestCount) {
                    bestCount = c
                    bestOwner = owner
                }
            }
        }
        return if (hits.toDouble() / keys.size >= threshold && bestOwner >= 0) bestOwner to bestCount else null
    }

    private fun isSegmentCovered(a: LatLng, b: LatLng, covered: Set<Long>, gridLat: Double, gridLng: Double): Boolean {
        val bin = undirectedBearingBin(a, b)
        val steps = maxOf(
            (abs(b.lat - a.lat) * gridLat).toInt(),
            (abs(b.lng - a.lng) * gridLng).toInt(),
        ).coerceIn(1, 32)
        var hits = 0
        for (s in 0..steps) {
            val t = s.toDouble() / steps
            val yi = floor((a.lat + (b.lat - a.lat) * t) * gridLat).toInt()
            val xi = floor((a.lng + (b.lng - a.lng) * t) * gridLng).toInt()
            var found = false
            outer@ for (dy in -1..1) {
                for (dx in -1..1) {
                    if (dirKey(yi + dy, xi + dx, bin) in covered) {
                        found = true
                        break@outer
                    }
                }
            }
            if (found) hits++
        }
        return hits * 4 >= (steps + 1) * 3
    }

    /** Splits [pts] into uncovered sub-runs, keeping one bridging segment on each side where a
     *  branch leaves or rejoins a shared street so tram intersections meet flush without gaps. */
    private fun trimCoveredRuns(pts: List<LatLng>, covered: Set<Long>, gridLat: Double, gridLng: Double): List<List<LatLng>> {
        if (pts.size < 2) return emptyList()
        val segCovered = BooleanArray(pts.size - 1) { i ->
            isSegmentCovered(pts[i], pts[i + 1], covered, gridLat, gridLng)
        }
        val keep = BooleanArray(segCovered.size) { i ->
            !segCovered[i] ||
                (i > 0 && !segCovered[i - 1]) ||
                (i + 1 < segCovered.size && !segCovered[i + 1])
        }
        val out = ArrayList<List<LatLng>>()
        var cur = ArrayList<LatLng>()
        for (i in keep.indices) {
            if (keep[i]) {
                if (cur.isEmpty()) cur.add(pts[i])
                cur.add(pts[i + 1])
            } else if (cur.size >= 2) {
                out.add(cur)
                cur = ArrayList()
            }
        }
        if (cur.size >= 2) out.add(cur)
        return out
    }

    private data class GroupKey(
        val kind: Transitous.Kind,
        val tier: Transitous.Tier,
        val colors: List<String>,
    )

    // ~15 m snap grid bridges station-platform track gaps without joining separate streets.
    private fun snapKey(p: LatLng): Long {
        val yi = (p.lat * 7_500.0).roundToLong() + 100_000_000L
        val xi = (p.lng * 7_500.0).roundToLong() + 100_000_000L
        return (yi shl 32) or (xi and 0xFFFFFFFFL)
    }

    /** Stitches adjacent stretches that share an endpoint (~15 m) and identical `(kind, tier,
     *  canonical sorted colors)` into continuous polylines, then orients every polyline canonically
     *  and aligns touching multi-color chains so parallel strands stay on a consistent side. */
    fun mergeAndOrient(lines: List<Transitous.MapLine>): List<Transitous.MapLine> {
        if (lines.isEmpty()) return emptyList()
        val grouped = LinkedHashMap<GroupKey, MutableList<Transitous.MapLine>>()
        for (l in lines) {
            if (l.points.size < 2) continue
            val canonicalColors = dedupeSimilarColors(l.colors.distinct().sorted()).take(Transitous.MAX_LINE_COLORS)
            grouped.getOrPut(GroupKey(l.kind, l.tier, canonicalColors)) { ArrayList() }.add(l.copy(colors = canonicalColors))
        }
        val out = ArrayList<Transitous.MapLine>(lines.size)
        for ((key, group) in grouped) {
            if (group.size == 1) {
                val only = group[0]
                out.add(only.copy(points = orientCanonical(only.points)))
                continue
            }
            val n = group.size
            val used = BooleanArray(n)
            val adj = HashMap<Long, MutableList<Int>>(n * 2)
            for (i in 0 until n) {
                val pts = group[i].points
                adj.getOrPut(snapKey(pts.first())) { ArrayList(2) }.add(i)
                adj.getOrPut(snapKey(pts.last())) { ArrayList(2) }.add(i)
            }
            for (seed in 0 until n) {
                if (used[seed]) continue
                used[seed] = true
                val chain = ArrayList<LatLng>(group[seed].points)
                val labels = LinkedHashMap<String, String>()
                group[seed].labels.forEach { (name, c) -> labels.putIfAbsent(name, c) }
                var hops = 1

                while (hops < MAX_STITCH_HOPS && chain.size < MAX_STITCH_POINTS) {
                    val tailKey = snapKey(chain.last())
                    val next = pickNeighbor(adj[tailKey], used) ?: break
                    used[next] = true
                    val np = group[next].points
                    if (snapKey(np.first()) == tailKey) {
                        for (k in 1 until np.size) chain.add(np[k])
                    } else {
                        for (k in np.lastIndex - 1 downTo 0) chain.add(np[k])
                    }
                    group[next].labels.forEach { (name, c) -> labels.putIfAbsent(name, c) }
                    hops++
                }

                val prefix = ArrayList<LatLng>()
                while (hops < MAX_STITCH_HOPS && chain.size + prefix.size < MAX_STITCH_POINTS) {
                    val head = if (prefix.isEmpty()) chain.first() else prefix.last()
                    val headKey = snapKey(head)
                    val prev = pickNeighbor(adj[headKey], used) ?: break
                    used[prev] = true
                    val pp = group[prev].points
                    if (snapKey(pp.last()) == headKey) {
                        for (k in pp.lastIndex - 1 downTo 0) prefix.add(pp[k])
                    } else {
                        for (k in 1 until pp.size) prefix.add(pp[k])
                    }
                    group[prev].labels.forEach { (name, c) -> labels.putIfAbsent(name, c) }
                    hops++
                }

                val merged = if (prefix.isEmpty()) chain else {
                    ArrayList<LatLng>(prefix.size + chain.size).apply {
                        for (k in prefix.lastIndex downTo 0) add(prefix[k])
                        addAll(chain)
                    }
                }
                val mergedLabels = labels.entries.map { it.key to it.value }
                    .sortedWith(compareBy<Pair<String, String>>({ it.first.toIntOrNull() == null }, { it.first.toIntOrNull() ?: 0 }, { it.first }))
                    .take(Transitous.MAX_LABELS)
                out.add(Transitous.MapLine(orientCanonical(merged), key.colors, key.kind, mergedLabels, key.tier))
            }
        }
        alignTouchingChains(out)
        return out
    }

    /** Propagates consistent forward direction across touching multi-color chains (~25 m junction
     *  snap) so parallel strands never cross in an X where a branch joins or leaves a curved loop. */
    private fun alignTouchingChains(lines: MutableList<Transitous.MapLine>) {
        val multi = lines.indices.filter { lines[it].colors.size > 1 && lines[it].points.size >= 2 }
        if (multi.size <= 1) return
        fun jKey(p: LatLng): Long {
            val yi = (p.lat * 4_500.0).roundToLong() + 100_000_000L
            val xi = (p.lng * 4_500.0).roundToLong() + 100_000_000L
            return (yi shl 32) or (xi and 0xFFFFFFFFL)
        }
        val byEnd = HashMap<Long, MutableList<Int>>(multi.size * 2)
        for (idx in multi) {
            val pts = lines[idx].points
            byEnd.getOrPut(jKey(pts.first())) { ArrayList(2) }.add(idx)
            byEnd.getOrPut(jKey(pts.last())) { ArrayList(2) }.add(idx)
        }
        val visited = HashSet<Int>(multi.size)
        val queue = ArrayDeque<Int>()
        for (seed in multi) {
            if (!visited.add(seed)) continue
            queue.addLast(seed)
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                val curPts = lines[cur].points
                val curStart = jKey(curPts.first())
                val curEnd = jKey(curPts.last())
                for ((endKey, isTail) in listOf(curEnd to true, curStart to false)) {
                    val neighbors = byEnd[endKey] ?: continue
                    for (nb in neighbors) {
                        if (nb == cur || !visited.add(nb)) continue
                        val nbPts = lines[nb].points
                        val nbStart = jKey(nbPts.first())
                        val nbEnd = jKey(nbPts.last())
                        // Flow continuously: tail->start or start->tail; flip if tail->tail or start->start.
                        val needsFlip = if (isTail) (nbEnd == endKey && nbStart != endKey) else (nbStart == endKey && nbEnd != endKey)
                        if (needsFlip) lines[nb] = lines[nb].copy(points = nbPts.asReversed())
                        queue.addLast(nb)
                    }
                }
            }
        }
    }

    private fun pickNeighbor(candidates: List<Int>?, used: BooleanArray): Int? {
        if (candidates == null) return null
        if (candidates.size > 2) return null
        for (idx in candidates) if (!used[idx]) return idx
        return null
    }

    /** Orients [pts] so the first endpoint precedes the last by `(lat, lng)` (or clockwise for a
     *  closed loop), keeping parallel `lineOffset` strands on a stable side across segments. */
    fun orientCanonical(pts: List<LatLng>): List<LatLng> {
        if (pts.size < 2) return pts
        val a = pts.first(); val b = pts.last()
        val cmp = a.lat.compareTo(b.lat).let { if (it != 0) it else a.lng.compareTo(b.lng) }
        if (cmp < 0) return pts
        if (cmp > 0) return pts.asReversed()
        var area = 0.0
        for (i in 0 until pts.lastIndex) {
            area += (pts[i + 1].lng - pts[i].lng) * (pts[i + 1].lat + pts[i].lat)
        }
        return if (area >= 0.0) pts else pts.asReversed()
    }

    /** Erases micro-jags and switch wiggles with Douglas-Peucker at [simplifyTolM], then rounds
     *  every remaining polygonal elbow into a smooth quadratic B-spline arc via [passes] rounds of
     *  endpoint-preserving Chaikin corner-cutting. */
    fun smoothCurve(pts: List<LatLng>, simplifyTolM: Double, passes: Int = 2): List<LatLng> {
        if (pts.size <= 2) return pts
        var cur = if (simplifyTolM > 0.0) Transitous.simplify(pts, simplifyTolM) else pts
        if (cur.size <= 2 || passes <= 0) return cur
        repeat(passes) {
            if (cur.size <= 2) return cur
            val next = ArrayList<LatLng>(cur.size * 2)
            next.add(cur.first())
            for (i in 0 until cur.lastIndex) {
                val a = cur[i]; val b = cur[i + 1]
                // Leave the very first/last quarter-point close to the pinned ends so junctions join cleanly.
                if (i > 0) {
                    next.add(LatLng(0.75 * a.lat + 0.25 * b.lat, 0.75 * a.lng + 0.25 * b.lng))
                }
                if (i < cur.lastIndex - 1) {
                    next.add(LatLng(0.25 * a.lat + 0.75 * b.lat, 0.25 * a.lng + 0.75 * b.lng))
                }
            }
            next.add(cur.last())
            cur = next
        }
        return cur
    }

    /** Returns the point at [fraction] (in `0.0..1.0`) along the arc length of [pts]. */
    fun pointAtFraction(pts: List<LatLng>, fraction: Double): LatLng {
        if (pts.size <= 1) return pts.first()
        val cosLat = cos(Math.toRadians(pts[0].lat))
        val cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) {
            val dLat = pts[i].lat - pts[i - 1].lat
            val dLng = (pts[i].lng - pts[i - 1].lng) * cosLat
            cum[i] = cum[i - 1] + hypot(dLat, dLng)
        }
        val total = cum.last()
        if (total <= 0.0) return pts[pts.size / 2]
        val target = (total * fraction.coerceIn(0.0, 1.0))
        val i = cum.indexOfFirst { it >= target }.let { if (it <= 0) 1 else it }
        val seg = cum[i] - cum[i - 1]
        if (seg <= 0.0) return pts[i]
        val t = (target - cum[i - 1]) / seg
        return LatLng(
            pts[i - 1].lat + (pts[i].lat - pts[i - 1].lat) * t,
            pts[i - 1].lng + (pts[i].lng - pts[i - 1].lng) * t,
        )
    }

    /** Drops near-identical hex shades on the same corridor (weighted redmean sRGB distance under
     *  [SIMILAR_COLOR_THRESHOLD]) so overlapping services in nearly the same hue collapse into one
     *  crisp strand instead of stacking redundant stripes, while keeping distinct line colors intact. */
    fun dedupeSimilarColors(colors: List<String>): List<String> {
        if (colors.size <= 1) return colors
        val kept = ArrayList<String>(colors.size)
        val keptRgb = ArrayList<IntArray>(colors.size)
        for (hex in colors) {
            val rgb = parseHexRgb(hex)
            if (rgb == null) {
                kept.add(hex)
                continue
            }
            val duplicate = keptRgb.any { k -> redmeanDistSq(k, rgb) < SIMILAR_COLOR_THRESHOLD_SQ }
            if (!duplicate) {
                kept.add(hex)
                keptRgb.add(rgb)
            }
        }
        return kept
    }

    private fun parseHexRgb(hex: String): IntArray? {
        val clean = hex.removePrefix("#")
        if (clean.length != 6) return null
        val r = clean.substring(0, 2).toIntOrNull(16) ?: return null
        val g = clean.substring(2, 4).toIntOrNull(16) ?: return null
        val b = clean.substring(4, 6).toIntOrNull(16) ?: return null
        return intArrayOf(r, g, b)
    }

    private fun redmeanDistSq(a: IntArray, b: IntArray): Double {
        val rMean = (a[0] + b[0]) * 0.5
        val dr = (a[0] - b[0]).toDouble()
        val dg = (a[1] - b[1]).toDouble()
        val db = (a[2] - b[2]).toDouble()
        return (2.0 + rMean / 256.0) * dr * dr + 4.0 * dg * dg + (2.0 + (255.0 - rMean) / 256.0) * db * db
    }

    private const val SIMILAR_COLOR_THRESHOLD_SQ = 95.0 * 95.0
    private const val MAX_STITCH_HOPS = 64
    private const val MAX_STITCH_POINTS = 1024

    private data class CityTramScheme(
        val south: Double,
        val west: Double,
        val north: Double,
        val east: Double,
        val color: String,
        /** True when the city's real-world tram signage and transit maps use one unified network
         *  color even if the GTFS feed assigns per-line diagram colors (e.g. Berlin BVG red,
         *  Vienna Wiener Linien red, Munich MVG red). False when used only as a fallback for feeds
         *  that omit tram colors. */
        val overrideFeed: Boolean,
    )

    private val CITY_TRAM_SCHEMES = listOf(
        // Feeds whose raw GTFS assigns per-line diagram colors even though the city's unified
        // real-world tram signage and transit maps use one brand color (uncolored tram feeds such
        // as Vienna already fall back to transit red globally in VelaMapView).
        // Berlin / Potsdam (BVG/VBB): official BVG tram red
        CityTramScheme(52.33, 13.00, 52.68, 13.77, "#ca1214", overrideFeed = true),
        // Munich (MVG): official MVG tram red
        CityTramScheme(48.05, 11.35, 48.25, 11.73, "#e30613", overrideFeed = true),
    )

    /** Official city tram network color for `(lat, lng)` when the city's public transit scheme
     *  uses a unified tram color (override) or when the GTFS feed leaves tram color blank. */
    fun cityTramColor(lat: Double, lng: Double, feedHasColor: Boolean): String? {
        for (s in CITY_TRAM_SCHEMES) {
            if (lat in s.south..s.north && lng in s.west..s.east) {
                if (s.overrideFeed || !feedHasColor) return s.color
            }
        }
        return null
    }
}
