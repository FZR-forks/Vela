package app.vela.core.nav

import app.vela.core.model.LatLng
import app.vela.core.model.TransitStep
import app.vela.core.model.distanceTo
import kotlin.math.cos
import kotlin.math.hypot

/**
 * Where a rider is on a transit leg (issue #880), for the guidance notification and the live
 * vertical timeline: how many stops are left, where the live dot sits along the colored bar, and
 * when to warn that the next stop is theirs.
 */
object TransitProgress {
    /** With no stop list on the leg, the warning comes this close to the alighting stop. */
    const val ALERT_M = 600.0

    /** Farther than this from every stop/segment of a ride, GPS is treated as not yet on the leg. */
    const val OFF_ROUTE_M = 5_000.0

    /** Within this distance of a later ride's route (and outside it on the current leg), guidance
     *  catches up automatically (e.g. after GPS returns from a tunnel or starting mid-ride). */
    const val CATCHUP_M = 250.0

    /** Where the rider sits along one ride leg's stop chain `[board, *intermediates, alight]`. */
    data class LiveRideProgress(
        /** Stop index in `[board, *intermediates, alight]` that the rider is at or just passed. */
        val stopIndex: Int,
        /** Position between [stopIndex] and `stopIndex + 1` (`0f` at the stop, `0.5f` midway). */
        val segmentFraction: Float,
        /** Total stops in the chain (board + intermediates + alight). */
        val stopCount: Int,
        /** Stops remaining until the alighting stop (0 at it). */
        val stopsLeft: Int,
        /** True when the next stop is the alighting stop. */
        val nextIsYours: Boolean,
        /** Name of the nearest stop on the leg. */
        val nearestStopName: String?,
    )

    /** The leg's stops in order: boarding, the ones in between, alighting, those with a place. */
    private fun stops(step: TransitStep) =
        (listOfNotNull(step.boardStop) + step.intermediateStops + listOfNotNull(step.alightStop)).filter { it.location != null }

    /**
     * Stops left to ride on [step] from [here]: the stops after the one nearest the phone, the
     * alighting stop included, 0 at it. Without a position, or with no stop list, the leg's own
     * stop count. Null for a walk, or when nothing says.
     */
    fun stopsLeft(step: TransitStep, here: LatLng?): Int? {
        if (step.line == null) return null
        val s = stops(step)
        if (here == null || s.size < 2) return step.numStops
        val nearest = s.indices.minByOrNull { here.distanceTo(s[it].location!!) } ?: return step.numStops
        return s.size - 1 - nearest
    }

    /** Whether to warn "get off at the next stop" on [step] at [here]: one stop left by the stop
     *  list, or, with no stop list, within [ALERT_M] of the alighting stop. */
    fun nextIsYours(step: TransitStep, here: LatLng?): Boolean {
        if (step.line == null || here == null) return false
        if (stops(step).size >= 3) return stopsLeft(step, here) == 1
        val end = step.alightStop?.location ?: return false
        return here.distanceTo(end) <= ALERT_M
    }

    /** Project [here] onto [step]'s ordered stop chain so the live timeline can dim passed stops
     *  and place the rider's location dot on the exact stop or midway between two stations.
     *  Returns null for walks, when [here] is null, when fewer than two stops have coordinates, or
     *  when [here] is farther than [OFF_ROUTE_M] from the leg. */
    fun ridePosition(step: TransitStep, here: LatLng?): LiveRideProgress? {
        if (step.line == null || here == null) return null
        val all = listOfNotNull(step.boardStop) + step.intermediateStops + listOfNotNull(step.alightStop)
        val located = all.mapIndexedNotNull { idx, st -> st.location?.let { idx to st } }
        if (located.size < 2) return null

        var bestSeg = 0
        var bestT = 0f
        var bestDist = Double.MAX_VALUE
        for (i in 0 until located.lastIndex) {
            val a = located[i].second.location!!
            val b = located[i + 1].second.location!!
            val (t, d) = projectSegment(here, a, b)
            if (d < bestDist) {
                bestDist = d
                bestSeg = i
                bestT = t
            }
        }
        if (bestDist > OFF_ROUTE_M) return null

        val idxA = located[bestSeg].first
        val idxB = located[bestSeg + 1].first
        val (stopIdx, frac) = when {
            bestT <= 0.08f -> idxA to 0f
            bestT >= 0.92f -> idxB to 0f
            else -> idxA to bestT
        }
        val nearest = if (bestT >= 0.5f) located[bestSeg + 1] else located[bestSeg]
        val left = (located.lastIndex - (if (bestT >= 0.5f) bestSeg + 1 else bestSeg)).coerceAtLeast(0)
        return LiveRideProgress(
            stopIndex = stopIdx,
            segmentFraction = frac,
            stopCount = all.size,
            stopsLeft = left,
            nextIsYours = nextIsYours(step, here),
            nearestStopName = nearest.second.name,
        )
    }

    /** If [here] has already moved onto a later ride leg (e.g. GPS returned mid-ride after a
     *  tunnel, or Start was tapped after boarding), return that leg's index; else null. Never moves
     *  backward and never triggers while still close to [currentIndex]. */
    fun locateForwardLeg(steps: List<TransitStep>, here: LatLng?, currentIndex: Int): Int? {
        if (here == null || currentIndex !in steps.indices || currentIndex >= steps.lastIndex) return null
        val curDist = minDistanceToStep(steps[currentIndex], here)
        if (curDist <= CATCHUP_M) return null
        for (i in (currentIndex + 1)..steps.lastIndex) {
            val s = steps[i]
            if (s.line == null) continue
            val locStops = stops(s)
            if (locStops.size < 2) continue
            // Only catch up into a ride once past its boarding stop (closer to a later stop or
            // midway along its segments) so standing near a transfer hub never skips a walk.
            var bestD = Double.MAX_VALUE
            var bestPos = 0f
            for (k in 0 until locStops.lastIndex) {
                val (t, d) = projectSegment(here, locStops[k].location!!, locStops[k + 1].location!!)
                if (d < bestD) {
                    bestD = d
                    bestPos = k + t
                }
            }
            if (bestD <= CATCHUP_M && bestPos >= 0.25f) return i
        }
        return null
    }

    private fun minDistanceToStep(step: TransitStep, here: LatLng): Double {
        if (step.line == null) {
            val a = step.walkFrom
            val b = step.walkTo
            return when {
                a != null && b != null -> projectSegment(here, a, b).second
                b != null -> here.distanceTo(b)
                a != null -> here.distanceTo(a)
                else -> Double.MAX_VALUE
            }
        }
        val s = stops(step)
        if (s.size < 2) return s.firstOrNull()?.location?.let { here.distanceTo(it) } ?: Double.MAX_VALUE
        var best = Double.MAX_VALUE
        for (i in 0 until s.lastIndex) {
            val d = projectSegment(here, s[i].location!!, s[i + 1].location!!).second
            if (d < best) best = d
        }
        return best
    }

    /** Project [p] onto segment [a]->[b] in local meters; returns `(t in 0..1, distanceMeters)`. */
    private fun projectSegment(p: LatLng, a: LatLng, b: LatLng): Pair<Float, Double> {
        val mPerDegLat = 111_320.0
        val mPerDegLng = mPerDegLat * cos(Math.toRadians((a.lat + b.lat) * 0.5))
        val ax = 0.0
        val ay = 0.0
        val bx = (b.lng - a.lng) * mPerDegLng
        val by = (b.lat - a.lat) * mPerDegLat
        val px = (p.lng - a.lng) * mPerDegLng
        val py = (p.lat - a.lat) * mPerDegLat
        val len2 = bx * bx + by * by
        val t = if (len2 <= 1e-6) 0.0 else ((px * bx + py * by) / len2).coerceIn(0.0, 1.0)
        val dx = px - (ax + t * bx)
        val dy = py - (ay + t * by)
        return t.toFloat() to hypot(dx, dy)
    }
}
