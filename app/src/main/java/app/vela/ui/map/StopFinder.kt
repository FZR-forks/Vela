package app.vela.ui.map

import app.vela.core.data.MapDataSource
import app.vela.core.data.RouteCorridor
import app.vela.core.model.LatLng
import app.vela.core.model.Place
import app.vela.core.model.distanceTo
import app.vela.core.nav.DetourEstimate
import app.vela.core.nav.RouteProjection
import app.vela.core.nav.StopOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

/**
 * Finding a stop during a drive: what to look for, then the places along the road ahead as pins on
 * the map with the time each adds, then one of them looked at closely before it joins the drive.
 * Null in [MapUiState] while no search is open. Nothing here changes the drive until [StopFinderControl.confirm].
 */
data class StopFinder(
    /** The search under way or shown. Blank on the first step, where the driver says what for. */
    val query: String = "",
    /** The words in the search field. */
    val text: String = "",
    val searching: Boolean = false,
    val failed: Boolean = false,
    /** The places are up and what each adds to the trip is still being worked out. */
    val pricing: Boolean = false,
    val places: List<Place> = emptyList(),
    /** The place being looked at. */
    val pickedId: String? = null,
    /** What a real route through a place answered, by place id. */
    val checks: Map<String, StopCheck> = emptyMap(),
    /** Bumped each time the map should look somewhere else, and at what. */
    val frameTick: Int = 0,
    val look: Look = Look.ALL,
    /** The search has taken the camera off the car, to look at the places. */
    val tookCamera: Boolean = false,
    /** The map has shown these places already: the next view of them is a glide from this one. */
    val framed: Boolean = false,
) {
    enum class Look {
        /** The car and the places nearest to it. */
        ALL,
        /** The picked place and the stretch of the route it sits on. */
        PLACE,
        /** The picked place was tapped on the map: that view stays, unless a sheet covers the place. */
        TAPPED,
    }

    val picked: Place? get() = pickedId?.let { id -> places.firstOrNull { it.id == id } }
    val pickedIndex: Int get() = if (pickedId == null) -1 else places.indexOfFirst { it.id == pickedId }

    /** Whole minutes [p] adds: the route through it when that has been asked, else the open
     *  router's detour. 0 is on the way; null is not known. */
    fun minutes(p: Place): Int? = checks[p.id]?.minutes ?: detourMinutes(p)

    companion object {
        /** Under this a place is on the way: the figure is not exact enough to call it a minute. */
        const val ON_THE_WAY_S = 30

        fun detourMinutes(p: Place): Int? = p.detourSeconds?.let { if (it < ON_THE_WAY_S) 0 else (it / 60.0).roundToInt().coerceAtLeast(1) }

        /** The order of the list once the detours are known: [ranked] (least detour first) with the
         *  places closed now after the rest. */
        fun ordered(ranked: List<Place>): List<Place> {
            val (closed, open) = ranked.partition { it.openNow == false }
            return open + closed
        }

        /** The places the first view frames. */
        const val FRAME_PLACES = 10

        /**
         * What the map frames when places land: the car, the nearest [FRAME_PLACES] of [places] and
         * the road [ahead] as far as the last of them. On a long trip the places reach some 200 km
         * ahead, and a view of them all shows none of them.
         */
        fun frame(car: LatLng?, ahead: List<LatLng>, places: List<Place>): List<LatLng> {
            val near = places.sortedBy { it.distanceMeters ?: Double.MAX_VALUE }.take(FRAME_PLACES)
            val reach = near.maxOfOrNull { it.distanceMeters ?: 0.0 } ?: 0.0
            val road = ArrayList<LatLng>()
            var gone = 0.0
            for (i in ahead.indices) {
                if (i > 0) gone += ahead[i - 1].distanceTo(ahead[i])
                if (gone > reach) break
                road += ahead[i]
            }
            return listOfNotNull(car) + road + near.map { it.location }
        }

        /** How much of the route shows before and after a place looked at. */
        const val STRETCH_M = 1_500.0

        /** The place at [at] and the road [ahead] [STRETCH_M] either side of where it is nearest:
         *  the way off the route and back on. */
        fun closeUp(ahead: List<LatLng>, at: LatLng): List<LatLng> {
            if (ahead.size < 2) return listOf(at)
            val cum = RouteProjection.cumulative(ahead)
            val along = RouteProjection.alongMeters(ahead, cum, at, Double.MAX_VALUE) ?: return listOf(at)
            val stretch = ahead.filterIndexed { i, _ -> cum[i] in along - STRETCH_M..along + STRETCH_M }
            return listOf(at, RouteProjection.pointAt(ahead, cum, along - STRETCH_M), RouteProjection.pointAt(ahead, cum, along + STRETCH_M)) + stretch
        }
    }
}

/** One route through a place, asked while it was being looked at. */
data class StopCheck(
    /** Whole minutes it adds, 0 on the way, null when the answer could not be compared. */
    val minutes: Int?,
    val line: List<LatLng>,
)

/**
 * The stop search's side of the view model. Construct it above `init` like the other helpers.
 *
 * The places show as soon as the search answers and their times land after, so a slow open router
 * costs the times and never the places.
 */
internal class StopFinderControl(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<MapUiState>,
    private val dataSource: MapDataSource,
    private val host: Host,
) {
    interface Host {
        /** Where the drive ends. */
        val destination: LatLng?
        /** Add [query] to the recent searches. */
        fun remember(query: String)
        /** The places for [query] beside [route], in travel order. Throws when the search failed. */
        suspend fun along(query: String, route: List<LatLng>): List<Place>
        /** [places] with the fuel prices that come from elsewhere (UK). */
        suspend fun fuel(places: List<Place>): List<Place>
        fun stopsAhead(): List<LatLng>
        fun isStop(p: Place): Boolean
        fun add(p: Place)
        fun remove(p: Place)
    }

    private var searchJob: Job? = null
    private var checkJob: Job? = null

    private inline fun edit(crossinline change: (StopFinder) -> StopFinder) =
        state.update { s -> s.stopFinder?.let { s.copy(stopFinder = change(it)) } ?: s }

    fun open() {
        if (!state.value.navigating) return
        state.update { it.copy(stopFinder = StopFinder(), navTapCandidate = null, navTapDetourMin = null) }
    }

    /** Leave the search. The camera goes back to the car when the search had taken it away. */
    fun close() {
        cancel()
        state.update { s ->
            val f = s.stopFinder ?: return@update s
            if (!f.tookCamera) s.copy(stopFinder = null)
            else s.copy(stopFinder = null, navCameraDetached = false, inNavOverview = false, navRecenterAsk = s.navRecenterAsk + 1)
        }
    }

    /** Stop what is out without touching the state: the drive's end drops that itself. */
    fun cancel() {
        searchJob?.cancel(); searchJob = null
        checkJob?.cancel(); checkJob = null
    }

    /** Back: from a place to the list, from anything else to the drive. */
    fun back() { if (state.value.stopFinder?.pickedId != null) unpick() else close() }

    /** A tap on the bare map: puts down the place being looked at, or an unused search. */
    fun mapTapped() {
        val f = state.value.stopFinder ?: return
        if (f.pickedId != null) unpick() else if (f.query.isBlank()) close()
    }

    fun type(text: String) = edit { it.copy(text = text) }

    /** Back to the first step to look for something else, with the words kept. The places stay on
     *  the map until the next search. */
    fun change() {
        cancel()
        edit { it.copy(text = it.query, query = "", searching = false, failed = false, pricing = false, pickedId = null) }
    }

    fun search(query: String) {
        val q = query.trim()
        val s = state.value
        val line = s.activeRoute?.polyline
        if (q.isEmpty() || !s.navigating || line == null || line.size < 2) return
        cancel()
        host.remember(q)
        // Only the road ahead counts, and the distances run from the car.
        val route = RouteCorridor.ahead(line, s.nav.traveledM)
        state.update {
            val was = it.stopFinder
            it.copy(stopFinder = StopFinder(query = q, text = q, searching = true, frameTick = was?.frameTick ?: 0, tookCamera = was?.tookCamera == true))
        }
        searchJob = scope.launch {
            val along = try {
                host.along(q, route).filterNot { it.permanentlyClosed }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                edit { it.copy(searching = false, failed = true) }
                return@launch
            }
            state.update { st ->
                val f = st.stopFinder ?: return@update st
                val next = f.copy(searching = false, pricing = along.isNotEmpty(), places = along, frameTick = f.frameTick + 1, look = StopFinder.Look.ALL)
                // The places own the camera, as the overview does: the drive goes on under it.
                if (along.isEmpty()) st.copy(stopFinder = next)
                else st.copy(stopFinder = next.copy(tookCamera = true), navCameraDetached = true, inNavOverview = false, previewStepIndex = null)
            }
            if (along.isEmpty()) return@launch
            launch {
                val filled = host.fuel(along)
                if (filled !== along) {
                    val by = filled.associateBy { it.id }
                    edit { f -> f.copy(places = f.places.map { p -> if (p.fuelPrice != null) p else p.copy(fuelPrice = by[p.id]?.fuelPrice) }) }
                }
            }
            // Unstructured, so the wait ends on time: the request is a blocking read, which a
            // timeout cannot interrupt, and it retries once.
            val asked = CoroutineScope(Dispatchers.IO).async { dataSource.detourAlongRoute(route, along) }
            val ranked = withTimeoutOrNull(PRICE_TIMEOUT_MS) { asked.await() } ?: run { asked.cancel(); null }
            edit { f -> priced(f, ranked) }
        }
    }

    /** Look at [id]: its card and its route on the map. The drive is not touched. [tapped]: its pin
     *  was, so the map is already where the driver is looking. */
    fun pick(id: String, tapped: Boolean = false) {
        val p = state.value.stopFinder?.places?.firstOrNull { it.id == id } ?: return
        edit { it.copy(pickedId = id, framed = true, frameTick = it.frameTick + 1, look = if (tapped) StopFinder.Look.TAPPED else StopFinder.Look.PLACE) }
        check(p)
    }

    /** The place [by] rows along the list from the one being looked at, round its ends. */
    fun step(by: Int) {
        val f = state.value.stopFinder ?: return
        val i = f.pickedIndex
        if (i < 0 || f.places.size < 2) return
        pick(f.places[Math.floorMod(i + by, f.places.size)].id)
    }

    /** Back to the list, and to the view of all the places when the map had gone to this one. */
    fun unpick() {
        checkJob?.cancel()
        edit {
            if (it.look == StopFinder.Look.PLACE) it.copy(pickedId = null, frameTick = it.frameTick + 1, look = StopFinder.Look.ALL)
            else it.copy(pickedId = null)
        }
    }

    fun isStop(p: Place): Boolean = host.isStop(p)

    /** The place being looked at joins the drive, or leaves it when it is a stop already. */
    fun confirm() {
        val p = state.value.stopFinder?.picked ?: return
        close()
        if (host.isStop(p)) host.remove(p) else host.add(p)
    }

    /** One route through [p], traffic and all, against the drive's own live time. Asked once the
     *  driver rests on a place, so stepping through the list does not ask for each one passed. */
    private fun check(p: Place) {
        checkJob?.cancel()
        if (host.isStop(p) || state.value.stopFinder?.checks?.containsKey(p.id) == true) return
        checkJob = scope.launch {
            delay(CHECK_SETTLE_MS)
            val s = state.value
            val from = s.myLocation ?: return@launch
            val dest = host.destination ?: s.activeRoute?.polyline?.lastOrNull() ?: return@launch
            val baseline = s.nav.remainingDuration
            val stops = host.stopsAhead()
            val at = StopOrder.slot(s.activeRoute, s.nav.traveledM, stops, p.location)
            val route = withTimeoutOrNull(CHECK_TIMEOUT_MS) {
                runCatching {
                    dataSource.directions(
                        from, dest, s.travelMode, stops.take(at) + p.location + stops.drop(at),
                        s.avoidTolls, s.avoidHighways, s.avoidFerries,
                    )
                }.getOrNull()?.firstOrNull()
            }
            ensureActive()
            if (route == null) return@launch
            val via = route.durationInTrafficSeconds ?: route.durationSeconds
            edit { it.copy(checks = it.checks + (p.id to StopCheck(DetourEstimate.minutesFor(baseline, via), route.polyline))) }
        }
    }

    companion object {
        /** The longest the detours are waited for. The places are up all the while. */
        private const val PRICE_TIMEOUT_MS = 12_000L
        private const val CHECK_SETTLE_MS = 350L
        private const val CHECK_TIMEOUT_MS = 8_000L

        /** [f] with the detours in [ranked] (null: none came). The list takes their order, unless
         *  the driver is already looking at a place: then each row only gains its time. */
        internal fun priced(f: StopFinder, ranked: List<Place>?): StopFinder {
            if (ranked == null) return f.copy(pricing = false)
            val shown = f.places.associateBy { it.id }
            // The price is laid on the shown place: a fuel price may have landed on it meanwhile.
            fun merged(p: Place) = shown[p.id]?.copy(detourSeconds = p.detourSeconds, distanceMeters = p.distanceMeters)
            val places = if (f.pickedId == null) StopFinder.ordered(ranked).mapNotNull(::merged)
            else ranked.associateBy { it.id }.let { by -> f.places.map { p -> by[p.id]?.let(::merged) ?: p } }
            return f.copy(pricing = false, places = places)
        }
    }
}

/** Where the stop search's sheet begins, for the map to frame its places above. */
internal object StopFinderEdge {
    /** The sheet's top edge in window px; 0 while it is not up. */
    val topPx = androidx.compose.runtime.mutableIntStateOf(0)

    /** Its right edge: in landscape the speed box sits just past it, as it does past the drive's bar. */
    val rightPx = androidx.compose.runtime.mutableIntStateOf(0)

    /** Room for a bubble above its place, and around the edges, in dp. */
    private const val PIN_DP = 44
    private const val EDGE_DP = 36

    /**
     * What a view of the places keeps clear, in px: left, top, right, bottom. Portrait: the turn
     * card above and the sheet below. Landscape ([leftPx] is the drive's column): both are in the
     * column, and the rest of the map is free. A map too short for the two keeps a strip open.
     */
    fun padding(widthPx: Int, heightPx: Int, leftPx: Int, bannerPx: Int, sheetTopPx: Int, density: Float): IntArray {
        val edge = (EDGE_DP * density).toInt()
        val pin = (PIN_DP * density).toInt()
        if (leftPx > 0) return intArrayOf(leftPx + edge, edge + pin, edge, edge)
        val top = bannerPx.coerceIn(0, heightPx / 2) + pin
        val below = if (sheetTopPx in 1 until heightPx) heightPx - sheetTopPx else heightPx / 3
        val bottom = (below + edge / 2).coerceAtMost((heightPx * 0.9f).toInt() - top).coerceAtLeast(0)
        return intArrayOf(edge, top, edge, bottom)
    }
}

/** The found places as pins, in the list's order, so a pin's index is its place's. */
@androidx.compose.runtime.Composable
internal fun foundStopMarkers(f: StopFinder): List<MapMarker> = f.places.map { p ->
    val picked = p.id == f.pickedId
    MapMarker(
        p.name, p.location, p.category, rating = p.rating, fuelPrice = p.fuelPrice, placeType = p.placeType, picked = picked,
        // A picked place whose time is not known still stands out: its bubble waits with dots.
        stopLabel = f.minutes(p)?.let { app.vela.ui.nav.stopMinutesText(it) } ?: if (picked) "…" else null,
    )
}

/** The route through the found place being looked at, as the map takes an alternate; its index is
 *  no route's, so a tap on it picks nothing. */
internal fun foundStopLine(state: MapUiState): List<Pair<Int, List<LatLng>>> {
    val f = state.stopFinder ?: return emptyList()
    val line = f.pickedId?.let { f.checks[it] }?.line ?: return emptyList()
    return listOf(-1 to line)
}

/** What the map should frame for the search as it stands; null when it has nothing to show. */
internal fun stopFrameOf(state: MapUiState): StopFrame? {
    val f = state.stopFinder ?: return null
    if (f.places.isEmpty()) return null
    val ahead = RouteCorridor.ahead(state.activeRoute?.polyline.orEmpty(), state.nav.traveledM)
    val picked = f.picked
    if (f.look == StopFinder.Look.ALL || picked == null) return StopFrame(f.frameTick, StopFinder.frame(state.myLocation, ahead, f.places), cut = !f.framed)
    return StopFrame(f.frameTick, StopFinder.closeUp(ahead, picked.location), only = picked.location.takeIf { f.look == StopFinder.Look.TAPPED })
}
