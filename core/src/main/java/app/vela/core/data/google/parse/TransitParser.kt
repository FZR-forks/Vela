package app.vela.core.data.google.parse

import app.vela.core.data.CalibrationNeededException
import app.vela.core.data.google.GoogleResponse
import app.vela.core.data.google.arr
import app.vela.core.data.google.at
import app.vela.core.data.google.dbl
import app.vela.core.data.google.int
import app.vela.core.data.google.long
import app.vela.core.data.google.str
import app.vela.core.model.LatLng
import app.vela.core.model.TransitItinerary
import app.vela.core.model.TransitLine
import app.vela.core.model.TransitMode
import app.vela.core.model.TransitStep
import app.vela.core.model.TransitStopTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Parses the public-transit (`!3e3`) directions payload that Google embeds in
 * the maps SPA's `APP_INITIALIZATION_STATE` (we read it through a real WebView —
 * OkHttp gets a bot-degraded, driving-only reply, exactly like photos).
 *
 * Schema calibrated against a live Davis→Sacramento capture (2026-06-18):
 *   trips         `root[0][1]`        (array of trip options + trailing metadata)
 *   per trip, the SUMMARY node is `trip[0]`; `trip[1][0][1]` holds the per-stop
 *   leg tree (board/alight/intermediate stops, delay, headsign, agency phone,
 *   alerts — see [parseSteps]). Within the summary `s`:
 *     distance    `s[2][1]`           ("15.0 miles")
 *     duration    `s[3][1]`           ("45 min")
 *     departure   `s[5][0]` = [epochSec, tz, "6:10 AM", …]
 *     arrival     `s[5][1]` = [epochSec, tz, "6:55 AM", …]
 *     agency      `s[6][4][0][0]`     ("Amtrak Chartered Vehicle")
 *     lines       line nodes shaped  ["<name>", <int>, "#fill", "#textcolor"]
 *                 scattered through `s[14]` (the mode/line badge subtree); we
 *                 walk for them rather than pin a brittle per-leg index, since
 *                 Google interleaves mode-icon facets with line facets there.
 *
 * Every field is null-safe: a drifted index degrades one itinerary, it doesn't
 * crash the list. `parse` throws [CalibrationNeededException] only when the
 * whole shape has moved (0 itineraries parsed), which the UI surfaces as a
 * non-fatal "needs calibration" notice.
 */
object TransitParser {

    /** Parse a raw `)]}'`-guarded directions body (what the WebView reads out of
     *  `APP_INITIALIZATION_STATE`). Kept here so `:app` — which has no JSON lib —
     *  can hand over the string and stay out of kotlinx.serialization. [origin]/[dest]
     *  (the trip endpoints) anchor the first/last walk legs for on-demand walk directions. */
    fun parse(body: String, origin: LatLng? = null, dest: LatLng? = null): List<TransitItinerary> =
        parse(GoogleResponse.parse(body), origin, dest)

    fun parse(root: JsonElement, origin: LatLng? = null, dest: LatLng? = null): List<TransitItinerary> {
        val trips = root.at(0, 1).arr()
            ?: throw CalibrationNeededException("transit trips (root[0][1])")
        val parsed = trips.mapNotNull { runCatching { parseItinerary(it, origin, dest) }.getOrNull() }
            .filter { it.durationText != null || it.departureText != null }
        if (parsed.isEmpty()) throw CalibrationNeededException("transit: 0 itineraries parsed")
        return parsed
    }

    private fun parseItinerary(trip: JsonElement, origin: LatLng?, dest: LatLng?): TransitItinerary {
        val t = trip.at(0) ?: trip // the trip's summary node
        val dep = t.at(5, 0)
        val arr = t.at(5, 1)
        val legsEl = trip.at(1, 0, 1)
        // The ride legs (those carrying a stop block at leg[5]) hold the operating agency's phone
        // and any service alerts; a walk leg has neither.
        val rideLegs = legsEl.arr()?.filter { it.at(5).arr() != null }.orEmpty()
        val agencyNode = rideLegs.firstNotNullOfOrNull { it.at(0, 6, 4, 0) }
        val steps = assignWalkEndpoints(parseSteps(legsEl), origin, dest)
        return TransitItinerary(
            departureEpochSec = dep.at(0).long(),
            arrivalEpochSec = arr.at(0).long(),
            departureText = clock(dep),
            arrivalText = clock(arr),
            durationText = t.at(3, 1).str(),
            distanceText = t.at(2, 1).str(),
            agency = t.at(6, 4, 0, 0).str() ?: agencyNode.at(0).str(),
            agencyPhone = agencyNode.at(4).str(),
            alerts = rideLegs.flatMap { parseAlerts(it.at(0, 9)) }.distinct(),
            fare = parseFare(t),
            // trip[13] = [seconds, "10 min", seconds]: how often the service runs, present only
            // where the lines have a headway (checked on London, New York and SF trips).
            frequencyText = trip.at(13, 1).str()?.takeIf { (trip.at(13, 0).long() ?: 0L) in 60L..10_800L },
            lines = ridesOnBadges(t.at(14), steps)
                ?: withRideColors(mergeAlternativeLines(parseLines(t.at(14)), steps.mapNotNull { it.line?.name }), steps),
            steps = steps,
        )
    }

    /** The summary badges as Google groups them, one line per ride of [steps]; see [badgeRides].
     *  Null when they do not line up with the rides. */
    internal fun ridesOnBadges(badges: JsonElement?, steps: List<TransitStep>): List<TransitLine>? {
        val ridden = steps.mapNotNull { it.line }
        val rides = badgeRides(badges)?.takeIf { ridden.isNotEmpty() && it.size == ridden.size } ?: return null
        return rides.mapIndexed { i, choices ->
            val own = ridden[i]
            // The icon of a line drawn as a bullet names no vehicle; its leg does.
            val lines = withRideColors(choices, steps).map { if (it.mode == TransitMode.GENERIC) it.copy(mode = own.mode) else it }
            oneLine(lines, lines.firstOrNull { it.name == own.name } ?: return null)
        }
    }

    /** The [choices] for one ride as one line in the colors of the one [ridden]. */
    private fun oneLine(choices: List<TransitLine>, ridden: TransitLine): TransitLine =
        if (choices.size == 1) ridden
        else ridden.copy(name = choices.joinToString(" / ") { it.name }, choices = choices)

    /** The badge row read entry by entry: the lines that can be taken for each ride, in order.
     *  An entry is tagged by its first number: 1 a walk, 4 a vehicle icon, 5 a line (a colored
     *  name, or an icon that is the line's own), 9 a change to the next part of the trip, 10 "or
     *  this line". A vehicle icon stands until the next one, so it is sent once for S1, S2, S3.
     *  Null when the row is not made of such entries. */
    internal fun badgeRides(badges: JsonElement?): List<List<TransitLine>>? {
        val entries = badges.arr() ?: return null
        if (entries.any { it.at(0).int() == null }) return null
        val rides = mutableListOf(mutableListOf<TransitLine>())
        var vehicle: JsonElement? = null
        var bullet: JsonElement? = null // a line's own icon, waiting for the name that may follow it
        fun add(name: String, fill: String? = null, ink: String? = null, lineIcon: String? = null) {
            val icon = bullet ?: vehicle
            if (rides.last().none { it.name == name }) rides.last() += TransitLine(
                name, modeOfIcons(listOfNotNull(icon.at(2, 1).str())), fill?.takeIf { it.startsWith("#") }, ink?.takeIf { it.startsWith("#") },
                networkIcon = if (lineIcon == null) signOf(icon) else null, lineIcon = lineIcon,
            )
            bullet = null
        }
        fun flush() = bullet?.let { add(it.at(2, 1).str()!!.substringAfterLast('/').removeSuffix(".png"), lineIcon = signOf(it)) }
        for (e in entries) when (e.at(0).int()) {
            9 -> { flush(); rides += mutableListOf<TransitLine>(); vehicle = null }
            10 -> flush()
            4 -> { flush(); vehicle = e }
            5 -> {
                val name = e.at(1, 0).str()?.trim()?.takeIf { it.length in 1..60 }
                if (name != null) add(name, e.at(1, 2).str(), e.at(1, 3).str())
                else { flush(); bullet = e.takeIf { it.at(2, 1).str()?.let { f -> "/" in f && f.endsWith(".png") } == true } }
            }
        }
        flush()
        return rides.filter { it.isNotEmpty() }
    }

    /** A network's own icon starts with its country: `de-sbahn.png`, `us-ny-mta/A.png`. The generic
     *  ones (`rail2.png`) do not, and Vela has its own glyphs for those. */
    private val OWN_ICON = Regex("^[a-z]{2}[a-z0-9]*[-/].+")

    /** The address of an icon entry's picture when it is a network's own, on Google's static host. */
    private fun signOf(entry: JsonElement?): String? {
        if (entry.at(2, 1).str()?.let(OWN_ICON::matches) != true) return null
        return entry.at(2, 4, 0, 0).str()?.takeIf { it.startsWith("//maps.gstatic.com/") && it.endsWith(".svg") }?.let { "https:$it" }
    }

    /** Reconcile the summary badges against the REAL ride legs (issue #234): a direct connection
     *  served by interchangeable lines carries every alternative as its own badge (S1, S11, S12),
     *  and rendering them sequentially read as a journey with transfers. When the badges
     *  outnumber the rides, cluster each badge onto its nearest ride (by document order around
     *  the position where that ride's own line appears) and merge each cluster into one
     *  line in the ridden line's colors that keeps every choice - Google's "any of these"
     *  presentation. For a badge row [badgeRides] cannot read.
     *  Any ride line missing from the badges means the shapes don't line up; keep the original
     *  list rather than guess. */
    internal fun mergeAlternativeLines(lines: List<TransitLine>, rideNames: List<String>): List<TransitLine> {
        if (rideNames.isEmpty() || lines.size <= rideNames.size) return lines
        var searchFrom = 0
        val matchIdx = rideNames.map { name ->
            val i = (searchFrom until lines.size).firstOrNull { lines[it].name == name } ?: return lines
            searchFrom = i + 1
            i
        }
        val groups = List(rideNames.size) { mutableListOf<TransitLine>() }
        lines.forEachIndexed { i, line ->
            val g = matchIdx.indices.minByOrNull { k -> kotlin.math.abs(i - matchIdx[k]) } ?: 0
            groups[g].add(line)
        }
        return groups.mapIndexed { k, group ->
            oneLine(group, lines[matchIdx[k]])
        }
    }

    /** A summary line with no colors takes the ones its ride leg carries, so the card and the
     *  steps draw it alike. */
    internal fun withRideColors(lines: List<TransitLine>, steps: List<TransitStep>): List<TransitLine> =
        lines.map { l ->
            if (l.colorHex != null) l
            else steps.firstNotNullOfOrNull { s -> s.line?.takeIf { it.name == l.name && it.colorHex != null } }
                ?.let { l.copy(colorHex = it.colorHex, textColorHex = it.textColorHex) } ?: l
        }

    /** Give each WALK leg its start/end coordinates so the UI can fetch turn-by-turn walking
     *  directions on demand: from the previous ride's alight stop (or the trip origin) to the next
     *  ride's board stop (or the trip destination). */
    private fun assignWalkEndpoints(steps: List<TransitStep>, origin: LatLng?, dest: LatLng?): List<TransitStep> {
        if (steps.none { it.line == null }) return steps
        return steps.mapIndexed { i, step ->
            if (step.line != null) step else {
                val from = (i - 1 downTo 0).firstNotNullOfOrNull { steps[it].alightStop?.location } ?: origin
                val to = (i + 1..steps.lastIndex).firstNotNullOfOrNull { steps[it].boardStop?.location } ?: dest
                step.copy(walkFrom = from, walkTo = to)
            }
        }
    }

    /** Service alerts on a ride leg: `leg[0][9]` is an array whose entries carry a
     *  human title at `[2]` ("Route 9 / 9A - Southbound Midtown Detour"). */
    private fun parseAlerts(node: JsonElement?): List<String> =
        node.arr()?.mapNotNull { it.at(2).str()?.takeIf { s -> s.length in 4..140 } }.orEmpty()

    private val FARE = Regex("""^(?:[$€£¥]\s?\d[\d.,]*(?:\s?[-–]\s?[$€£¥]?\d[\d.,]*)?|\d[\d,]*\s?[円元₩])$""")

    /** Best-effort fare: scan the trip summary for a currency-shaped string. Many US
     *  agencies (Miami-Dade here) send none, so this is usually null — Google itself
     *  then shows only "Tickets and information" + a phone, which we surface instead. */
    private fun parseFare(t: JsonElement): String? {
        var found: String? = null
        fun walk(n: JsonElement) {
            if (found != null) return
            when (n) {
                is JsonArray -> n.forEach(::walk)
                else -> n.str()?.trim()?.let { if (FARE.matches(it)) found = it }
            }
        }
        walk(t)
        return found
    }

    /** The ordered legs (walk/ride) for the drill-down — they live at
     *  `trip[1][0][1]` in the SAME payload (no extra RPC). Each leg's summary is
     *  `leg[0]` (duration `[3][1]`, distance `[2][1]`, mode/line badge `[14]`,
     *  headsign `[14][2][1][0]`). A RIDE leg also carries the full stop block at
     *  `leg[5]`: board `[5][0]`, alight `[5][1]`, stop count `[5][2]`, and the
     *  ordered intermediate stops `[5][7]` — each stop node holding name `[0]`,
     *  agency code `[1]`, and real-time/scheduled call-time tuples. Calibrated
     *  against a live Miami→Aventura capture (2026-07-07). */
    private fun parseSteps(legs: JsonElement?): List<TransitStep> {
        val arr = legs.arr() ?: return emptyList()
        return arr.mapNotNull { runCatching { parseStep(it) }.getOrNull() }
            .filter { it.durationText != null || it.line != null }
    }

    private fun parseStep(leg: JsonElement): TransitStep {
        val sum = leg.at(0) ?: leg
        // The whole leg is handed over for mode inference: the generic vehicle icon
        // ("subway2.png") sits OUTSIDE the badge node, so [14] alone cannot tell a subway from
        // anything else (issue #284, live NYC capture).
        val line = parseLines(sum.at(14), leg).firstOrNull()?.let { l ->
            // The icon beside the name is this line's own; the leg's others include the walks'.
            val own = badgeRides(sum.at(14))?.firstOrNull()?.firstOrNull { it.name == l.name }
            l.copy(mode = own?.mode?.takeIf { it != TransitMode.GENERIC } ?: l.mode, networkIcon = own?.networkIcon, lineIcon = own?.lineIcon)
        }
        val stops = leg.at(5) // present on ride legs only
        val board = parseStopTime(stops.at(0))
        val alight = parseStopTime(stops.at(1))
        val times = collectTimes(leg)
        return TransitStep(
            mode = line?.mode ?: TransitMode.WALK,
            durationText = sum.at(3, 1).str(),
            distanceText = sum.at(2, 1).str(),
            line = line,
            departText = board?.timeText ?: (if (line != null) times.firstOrNull() else null),
            arriveText = alight?.timeText ?: (if (line != null) times.lastOrNull() else null),
            // The destination is the badge entry tagged 7. It used to be read by position
            // ([14][2]), which on a line with a service type is that type ("Rapid", tag 15).
            // One character is a real destination in Japanese and Chinese.
            headsign = (tagged(sum.at(14), 7) ?: sum.at(14, 2).takeIf { it.at(0).long() != 15L }.at(1, 0).str())?.takeIf { it.length in 1..80 },
            boardStop = board,
            alightStop = alight,
            numStops = stops.at(2).long()?.toInt()?.takeIf { it in 1..500 },
            delayText = delayText(stops.at(0)),
            intermediateStops = stops.at(7).arr()?.mapNotNull { parseStopTime(it) }.orEmpty(),
        )
    }

    /** One stop node → name + code + shown/scheduled call time. A node carries up to
     *  four time tuples ([epochSec, tz, "h:mm AM", …]): real-time arrival/departure at
     *  `[2]`/`[3]`, timetable arrival/departure at `[7]`/`[8]`. We show the real-time
     *  value and keep the timetable one only when it differs (a delay). */
    private fun parseStopTime(node: JsonElement?): TransitStopTime? {
        val n = node ?: return null
        val name = n.at(0).str()?.takeIf { it.isNotBlank() } ?: return null
        // Formatted from the tuple's own epoch and zone, as the clock in use (discussion #637).
        val realtime = clock(n.at(2)) ?: clock(n.at(3))
        val scheduled = clock(n.at(7)) ?: clock(n.at(8))
        val lat = n.at(4, 2).dbl(); val lng = n.at(4, 3).dbl()
        return TransitStopTime(
            name = name,
            code = n.at(1).str()?.takeIf { it.isNotBlank() },
            timeText = realtime ?: scheduled,
            scheduledText = scheduled?.takeIf { realtime != null && it != realtime },
            location = if (lat != null && lng != null) LatLng(lat, lng) else null,
        )
    }

    /** "5 min late" / "2 min early" from a stop node's real-time vs timetable epoch. */
    private fun delayText(node: JsonElement?): String? {
        val n = node ?: return null
        val realtime = n.at(2, 0).long() ?: n.at(3, 0).long() ?: return null
        val scheduled = n.at(7, 0).long() ?: n.at(8, 0).long() ?: return null
        val diffMin = ((realtime - scheduled) / 60.0).roundToInt()
        return app.vela.core.i18n.DelayText.of(diffMin)
    }

    /** A time tuple, `[epochSec, "Area/City", text, utcOffsetSec, ...]`, as the clock in use shows
     *  it. The page is fetched in the app's language (issue #674) and its text follows that
     *  ("4:54 AM" in English, "4:54" in Japanese), so the number is what is read; the text is
     *  the fallback for a tuple without one. The time is placed by Google's own UTC offset first:
     *  the zone's rules on a phone without time zone updates can be a year old, and a region that
     *  changed its daylight time rules then shows every time an hour off. */
    internal fun clock(t: JsonElement?): String? {
        val epoch = t.at(0).long()
        if (epoch != null && epoch > 1_000_000_000L) {
            val zone = t.at(3).long()?.let { runCatching { java.time.ZoneOffset.ofTotalSeconds(it.toInt()) }.getOrNull() }
                ?: t.at(1).str()?.let { runCatching { java.time.ZoneId.of(it) }.getOrNull() }
            if (zone != null) return app.vela.core.data.ClockFormat.at(epoch, zone)
        }
        return app.vela.core.data.ClockFormat.show(t.at(2).str())
    }

    /** The first string of the badge entry tagged [tag] (`[[5,[name,..]],[15,[type]],[7,[headsign]]]`). */
    private fun tagged(badge: JsonElement?, tag: Long): String? =
        badge.arr()?.firstOrNull { it.at(0).long() == tag }?.at(1, 0).str()

    private fun isTimeTuple(n: JsonElement): Boolean =
        n is JsonArray && (n.at(0).long() ?: 0L) > 1_000_000_000L && n.at(1).str()?.contains('/') == true

    private val TIME = Regex("""^\d{1,2}:\d{2}(?:[\s\u00A0\u202F]?[AP]M)?$""")

    /** Every call time in a leg, in document order (board first, alight last): the time tuples
     *  by their shape, else a bare clock string. */
    private fun collectTimes(leg: JsonElement): List<String> {
        val out = ArrayList<String>()
        fun walk(n: JsonElement) {
            when {
                isTimeTuple(n) -> clock(n)?.let { out.add(it) }
                n is JsonArray -> n.forEach(::walk)
                else -> n.str()?.let { if (TIME.matches(it)) out.add(app.vela.core.data.ClockFormat.show(it) ?: it) }
            }
        }
        walk(leg)
        return out
    }

    /** Walk the badge subtree for transit-line nodes — `["<name>", <int>,
     *  "#fill", "#text"]` — collecting them in document order, de-duplicated by
     *  name. Walk legs carry no such node, so a walk-only segment contributes
     *  nothing here (matching Google's compact card, which shows only the lines). */
    /** Test seam for [parseLines] - the badge/mode shapes are the part that drifts with Google. */
    internal fun parseLinesForTest(badges: JsonElement?, leg: JsonElement?) = parseLines(badges, leg)

    /** Test seam for [guessMode]. */
    internal fun guessModeForTest(leg: JsonElement) = guessMode(leg)

    private fun parseLines(badges: JsonElement?, leg: JsonElement? = null): List<TransitLine> {
        val root = badges.arr() ?: return emptyList()
        // The mode-icon facet ("bus2.png") sits in a sibling node of the line facet, not inside
        // it, so derive one dominant vehicle class for the leg and apply it to the lines
        // (correct for single-mode trips, a sane approximation for mixed ones).
        val mode = guessMode(leg ?: root)
        val out = ArrayList<TransitLine>()
        val seen = HashSet<String>()
        fun walk(n: JsonElement, inLineFacet: Boolean = false) {
            val a = n as? JsonArray ?: return
            val name = a.getOrNull(0).str()
            val fill = a.getOrNull(2).str()
            // A line the agency gives no color is `[5, ["448", 1]]`: the line facet (5) holding a
            // name with no fill. The trip summary carries such a line that way while its own leg
            // gives it a white fill, so the card left it out and the steps showed it (issue #888).
            val bare = inLineFacet && fill == null && (a.getOrNull(0) as? JsonPrimitive)?.isString == true && a.getOrNull(1).int() != null
            // length 1..60: single-digit route numbers ("9", "5") are real bus lines; the
            // `["name", int, "#fill", "#text"]` node shape + a "#…" fill keeps that from over-matching.
            if (name != null && name.length in 1..60 && (fill?.startsWith("#") == true || bare) && seen.add(name)) {
                out.add(
                    TransitLine(
                        name = name.trim(),
                        mode = mode,
                        colorHex = fill?.takeIf { it.startsWith("#") },
                        textColorHex = a.getOrNull(3).str()?.takeIf { it.startsWith("#") },
                    )
                )
            }
            val lineFacet = (a.getOrNull(0) as? JsonPrimitive)?.let { !it.isString && it.intOrNull == 5 } == true
            a.forEachIndexed { i, c -> walk(c, lineFacet && i == 1) }
        }
        walk(root)
        // A line drawn as a BULLET rather than a text pill carries no color badge at all - the
        // whole identity is an agency-scoped icon. New York's subway is the case that exposed this
        // (issue #284): every subway leg parsed to no line, which made it fall through to WALK and
        // render as an empty walking step, while buses (which do get a text pill) were fine.
        // A per-LEG node carries one line, so the first bullet is the line. The trip SUMMARY
        // (leg == null) carries every ridden line, and a subway trip's bullets are all it has:
        // keeping only the first showed a two-line trip as one line on the card people pick from,
        // and a bus-plus-subway trip as the bus alone (review 2026-09-12). Pills already seen win.
        if (leg == null) {
            iconLineNames(root).forEach { name -> if (seen.add(name)) out.add(TransitLine(name = name, mode = mode)) }
        } else if (out.isEmpty()) iconLineName(root)?.let { name ->
            out.add(TransitLine(name = name, mode = mode))
        }
        return out
    }

    /** Every agency-scoped line bullet in [root], in document order, distinct; see [iconLineName]. */
    private fun iconLineNames(root: JsonElement): List<String> {
        val out = LinkedHashSet<String>()
        // An icon entry `[5,null,[3,"<operator>/<code>.png",..]]` followed at once by a text entry
        // `[5,["<line name>",1,"#fill","#text"]]` is ONE line drawn as icon plus name (Japan:
        // "jp2ltr-v2/nankai/KOYA.png" then "高野線"). Its file name is not a second line; adding it
        // put "KOYA", "MAIN", "NH" beside the real names (issue #674). An icon with no name after
        // it (a New York subway bullet) is the line's only identity and is kept.
        fun isIcon(e: JsonElement?): Boolean {
            val a = e as? JsonArray ?: return false
            val icon = (a.getOrNull(2) as? JsonArray)?.getOrNull(1).str() ?: return false
            return a.getOrNull(1).str() == null && a.getOrNull(1) !is JsonArray && icon.endsWith(".png") && "/" in icon
        }
        fun isPill(e: JsonElement?): Boolean {
            val pill = (e as? JsonArray)?.getOrNull(1) as? JsonArray ?: return false
            return pill.getOrNull(0).str() != null && (pill.getOrNull(2).str()?.startsWith("#") == true || pill.getOrNull(1).int() != null)
        }
        fun walk(n: JsonElement) {
            when (n) {
                is JsonArray -> n.forEachIndexed { i, c -> if (!(isIcon(c) && isPill(n.getOrNull(i + 1)))) walk(c) }
                else -> {
                    val v = n.str()
                    if (v != null && v.endsWith(".png") && !v.startsWith("//") && "/" in v) {
                        val name = v.substringAfterLast('/').removeSuffix(".png").trim()
                        if (name.isNotEmpty() && name.length <= 12) out.add(name)
                    }
                }
            }
        }
        walk(root)
        return out.toList()
    }

    /**
     * The line name carried as an agency icon, e.g. `us-ny-mta/2.png` -> "2".
     *
     * The AGENCY PREFIX is what separates a line bullet from the generic vehicle icon: a line icon
     * is scoped to its operator ("us-ny-mta/2.png"), while the mode icon is a bare filename
     * ("subway2.png", "bus2.png", "walk.png"). Without that rule a bus leg would invent a line
     * called "bus2".
     *
     * Read from the filename rather than the human label beside it ("2 Line") because the filename
     * is language-neutral - the label is localized and would yield "2 Ligne" / "2 Línea".
     */
    private fun iconLineName(root: JsonElement): String? {
        var best: String? = null
        fun walk(n: JsonElement) {
            when (n) {
                is JsonArray -> n.forEach(::walk)
                else -> {
                    val v = n.str()
                    if (best == null && v != null && v.endsWith(".png") && !v.startsWith("//") && "/" in v) {
                        val name = v.substringAfterLast('/').removeSuffix(".png").trim()
                        if (name.isNotEmpty() && name.length <= 12) best = name
                    }
                }
            }
        }
        walk(root)
        return best
    }

    /** Infer the vehicle class from the icon FILENAMES in the subtree ("bus2.png", "tram.png",
     *  "rail.png", "subway2.png", "ferry.png"). Vehicle classes are tested before WALK: line nodes
     *  only exist for ridden segments, so a trip whose badges mention both "walk" and "bus" is a
     *  bus trip with a walk leg. */
    private fun guessMode(node: JsonElement): TransitMode {
        // ICON FILENAMES ONLY, never arbitrary strings (issue #284). The old version scanned every
        // short string in the subtree, so a stop or headsign containing a mode word decided the
        // vehicle: a New York "2" train to FLATBUSH Av matched "bus" - and bus is tested first -
        // so a subway leg was reported as a bus. Columbus, Bushwick and Brisbane are the same trap.
        // Filenames are language-neutral and Google names them per mode: bus2.png, subway2.png,
        // rail.png, tram.png, ferry.png, walk.png.
        val icons = ArrayList<String>()
        fun walk(n: JsonElement) {
            when (n) {
                is JsonArray -> n.forEach(::walk)
                else -> n.str()?.let {
                    if (it.endsWith(".png") || it.endsWith(".svg")) icons += it
                }
            }
        }
        walk(node)
        return modeOfIcons(icons)
    }

    private fun modeOfIcons(icons: List<String>): TransitMode {
        // Keep only the filename: an agency line icon (us-ny-mta/2.png) must not contribute its
        // operator name to the mode guess.
        val names = icons.map { it.substringAfterLast('/').lowercase() }
        val s = names.joinToString(" ")
        // Agency-scoped line icons ("jp2ltr-v2/osaka-metro/M.png"), kept apart from the filenames:
        // they are consulted only when no generic vehicle icon names the mode (see below).
        val a = icons.filter { it.endsWith(".png") && !it.startsWith("//") && "/" in it }.joinToString(" ").lowercase()
        return when {
            "bus" in s -> TransitMode.BUS
            "subway" in s -> TransitMode.SUBWAY
            "tram" in s -> TransitMode.TRAM
            "rail" in s || "train" in s -> TransitMode.TRAIN
            "ferry" in s -> TransitMode.FERRY
            // A network with an icon of its own names itself and no vehicle: de-sbahn, de-db (long
            // distance), de-metro, at-wiener-linien-metro, us-sf-bart.
            "sbahn" in s || "de-db" in s -> TransitMode.TRAIN
            "metro" in s || "ubahn" in s || "underground" in s || "bart." in s -> TransitMode.SUBWAY
            // JAPAN (issue #674): a ridden leg there carries NO generic vehicle icon, only the
            // operator's own ("jp-jr-shinkansen-blue.png", "jp2ltr-v2/jr-west-kansai/A.png"), and
            // the walk icons of the transfers around it, so every train drew as a walk. The
            // vehicle word beside the icon is in the page's language, so the icon path decides:
            // a metro or subway operator is a subway, the lettered rail lines and JR are trains.
            "shinkansen" in s -> TransitMode.TRAIN
            a.contains("metro") || a.contains("subway") -> TransitMode.SUBWAY
            a.contains("jp2ltr") || a.contains("jp-jr") -> TransitMode.TRAIN
            // A line icon with no mode anyone named is still something you ride.
            // A walk only when no other icon is there: an icon nobody can classify is a ride too.
            names.isNotEmpty() && names.all { it.startsWith("walk") || it.startsWith("maneuver") } -> TransitMode.WALK
            else -> TransitMode.GENERIC
        }
    }
}
