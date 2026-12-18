package app.vela.core.data.transit

/**
 * Data-driven regional transit station badge selection matching Google Maps' transit layer:
 *
 * - Classifies every stop from its GTFS [Transitous.MapStop.modes] into a visual tier (`HUB`,
 *   `SUBURBAN`, `METRO`, `TRAM`, `BUS`) and priority sort key (`0f` for long-distance/high-speed
 *   hubs, `1f` for regional rail hubs, `2f` for suburban/S-Bahn, `3f` for subway/U-Bahn, `4f` for
 *   trams, `5f` for buses) so major rail hubs always win collision at city zooms (1 mi / z10.4+).
 * - Maps the stop's country/region (resolved from bundled `RegionPolys` boundaries or the GTFS
 *   feed's ISO country prefix, never hardcoded station names) to the local public transit sign
 *   family (for example Germany `S`/`U`/`DB`, Austria blue `U`/`S`, UK Underground roundel &
 *   National Rail, France `M`/`RER`, European red `M`, Nordic `T`, Danish `S`/`M`, and Google
 *   Maps' universal slate badges elsewhere).
 */
object TransitStationBadges {

    enum class Region {
        DE,
        AT,
        CH,
        GB_LONDON,
        GB,
        FR_PARIS,
        FR,
        DK,
        NORDIC_T,
        METRO_M_RED,
        GLOBAL,
    }

    enum class Tier(val tag: String) {
        HUB("hub"),
        SUBURBAN("suburban"),
        METRO("metro"),
        TRAM("tram"),
        BUS("bus"),
    }

    data class Spec(
        val tier: Tier,
        val sortKey: Float,
        val iconId: String,
    )

    // Universal Google Maps-style transit icon IDs
    const val ICON_HUB = "vela-transit-hub"
    const val ICON_TRAIN = "vela-transit-stop-train"
    const val ICON_METRO = "vela-transit-stop-metro"
    const val ICON_TRAM = "vela-transit-stop-tram"
    const val ICON_BUS = "vela-transit-stop"
    const val ICON_TRAIN_TRAM = "vela-transit-train-tram"

    // Regional station sign IDs (rendered cleanly on Canvas by PoiIcons)
    const val ICON_DE_S = "vela-sign-de-s"
    const val ICON_DE_U = "vela-sign-de-u"
    const val ICON_DE_SU = "vela-sign-de-su"
    const val ICON_DE_S_TRAM = "vela-sign-de-s-tram"
    const val ICON_DE_TRAIN_S = "vela-sign-de-train-s"
    const val ICON_DE_TRAIN_U = "vela-sign-de-train-u"
    const val ICON_DE_TRAIN_SU = "vela-sign-de-train-su"
    const val ICON_DE_TRAIN_S_TRAM = "vela-sign-de-train-s-tram"
    const val ICON_DE_DB = "vela-sign-de-db"
    const val ICON_DE_S_DB = "vela-sign-de-sdb"
    const val ICON_DE_U_DB = "vela-sign-de-udb"

    const val ICON_AT_U = "vela-sign-at-u"
    const val ICON_AT_S = "vela-sign-at-s"
    const val ICON_AT_US = "vela-sign-at-us"
    const val ICON_AT_HUB_S = "vela-sign-at-hub-s"

    const val ICON_GB_TUBE = "vela-sign-gb-tube"
    const val ICON_GB_RAIL = "vela-sign-gb-rail"
    const val ICON_GB_TUBE_RAIL = "vela-sign-gb-tube-rail"

    const val ICON_FR_M = "vela-sign-fr-m"
    const val ICON_FR_RER = "vela-sign-fr-rer"
    const val ICON_FR_M_RER = "vela-sign-fr-m-rer"

    const val ICON_DK_S = "vela-sign-dk-s"
    const val ICON_DK_M = "vela-sign-dk-m"

    const val ICON_NORDIC_T = "vela-sign-nordic-t"
    const val ICON_EU_M = "vela-sign-eu-m"

    /** Ordered list of catalog region polygon IDs inspected by `RegionPolys` to identify the
     *  applicable regional transit signage family. More specific metro regions come first. */
    val POLYGON_REGIONS: List<Pair<String, Region>> = listOf(
        "france-ile-de-france" to Region.FR_PARIS,
        "germany" to Region.DE,
        "austria" to Region.AT,
        "switzerland" to Region.CH,
        "great-britain" to Region.GB,
        "france" to Region.FR,
        "denmark" to Region.DK,
        "sweden" to Region.NORDIC_T,
        "norway" to Region.NORDIC_T,
        "italy" to Region.METRO_M_RED,
        "spain" to Region.METRO_M_RED,
        "netherlands" to Region.METRO_M_RED,
        "belgium" to Region.METRO_M_RED,
        "poland" to Region.METRO_M_RED,
        "czech-republic" to Region.METRO_M_RED,
        "hungary" to Region.METRO_M_RED,
        "portugal" to Region.METRO_M_RED,
        "greece" to Region.METRO_M_RED,
        "finland" to Region.METRO_M_RED,
        "romania" to Region.METRO_M_RED,
        "bulgaria" to Region.METRO_M_RED,
    )

    private val ISO_PREFIX_REGION: Map<String, Region> = mapOf(
        "de" to Region.DE,
        "at" to Region.AT,
        "ch" to Region.CH,
        "gb" to Region.GB,
        "uk" to Region.GB,
        "fr" to Region.FR,
        "dk" to Region.DK,
        "se" to Region.NORDIC_T,
        "no" to Region.NORDIC_T,
        "it" to Region.METRO_M_RED,
        "es" to Region.METRO_M_RED,
        "nl" to Region.METRO_M_RED,
        "be" to Region.METRO_M_RED,
        "pl" to Region.METRO_M_RED,
        "cz" to Region.METRO_M_RED,
        "hu" to Region.METRO_M_RED,
        "pt" to Region.METRO_M_RED,
        "gr" to Region.METRO_M_RED,
        "fi" to Region.METRO_M_RED,
        "ro" to Region.METRO_M_RED,
        "bg" to Region.METRO_M_RED,
    )

    /** Resolves the regional transit signage family from an already-matched [polygonRegion] (from
     *  `RegionPolys`), refining Greater London / Paris sub-regions by coordinates, or falling back
     *  to the dominant GTFS feed ISO country prefix in [stopIds] when polygons are unavailable. */
    fun resolveRegion(
        polygonRegion: Region?,
        stopIds: List<String>,
        lat: Double,
        lng: Double,
    ): Region {
        val base = polygonRegion ?: dominantPrefixRegion(stopIds) ?: Region.GLOBAL
        return refineMetroSubRegion(base, lat, lng)
    }

    private fun refineMetroSubRegion(base: Region, lat: Double, lng: Double): Region = when (base) {
        Region.GB -> if (lat in 51.28..51.70 && lng in -0.52..0.34) Region.GB_LONDON else Region.GB
        Region.FR -> if (lat in 48.55..49.12 && lng in 1.90..2.80) Region.FR_PARIS else Region.FR
        else -> base
    }

    private fun dominantPrefixRegion(stopIds: List<String>): Region? {
        if (stopIds.isEmpty()) return null
        val counts = HashMap<Region, Int>(4)
        var best: Region? = null
        var bestCount = 0
        for (id in stopIds) {
            val dash = id.indexOf('-')
            if (dash != 2) continue
            val r = ISO_PREFIX_REGION[id.substring(0, 2).lowercase()] ?: continue
            val c = (counts[r] ?: 0) + 1
            counts[r] = c
            if (c > bestCount) {
                bestCount = c
                best = r
            }
        }
        return best
    }

    /** True when [modes] contains a rail/metro station mode (and tram when [includeTrams] is true),
     *  used to skip dense bus stops during city-level fetches (1 mi to 1000 ft). */
    fun isStationStop(modes: List<String>, includeTrams: Boolean): Boolean {
        for (m in modes) {
            when (Transitous.tierOf(m)) {
                Transitous.Tier.RAIL, Transitous.Tier.SUBURBAN, Transitous.Tier.SUBWAY -> return true
                Transitous.Tier.TRAM -> if (includeTrams) return true
                null -> Unit
            }
        }
        return false
    }

    /** Classifies a GTFS stop complex from its [modes] and [region] into tier, collision priority
     *  sort key, and regional (or universal) badge icon ID. */
    fun classifyStop(modes: List<String>, region: Region): Spec {
        var hasMainline = false
        var hasRegionalRail = false
        var hasSuburban = false
        var hasSubway = false
        var hasTram = false
        for (m in modes) {
            when (m) {
                "HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL" -> hasMainline = true
                "REGIONAL_RAIL", "REGIONAL_FAST_RAIL", "RAIL", "TRANSIT" -> hasRegionalRail = true
                "SUBURBAN" -> hasSuburban = true
                "SUBWAY", "METRO" -> hasSubway = true
                "TRAM", "LIGHT_RAIL", "FUNICULAR", "CABLE_CAR", "AERIAL_LIFT" -> hasTram = true
            }
        }
        // Tram-train / Stadtbahn stops (REGIONAL_RAIL + TRAM without mainline intercity service,
        // such as Karlsruhe's KVV/AVG network) sit in the suburban tier so they yield to true
        // mainline rail hubs (Hauptbahnhof) at 1 mi and never get a national DB mainline badge.
        val tramTrain = hasRegionalRail && hasTram && !hasMainline
        val tier = when {
            hasMainline -> Tier.HUB
            hasRegionalRail && !tramTrain -> Tier.HUB
            hasSuburban || tramTrain -> Tier.SUBURBAN
            hasSubway -> Tier.METRO
            hasTram -> Tier.TRAM
            else -> Tier.BUS
        }
        val sortKey = when {
            hasMainline -> 0f
            hasRegionalRail && !tramTrain -> 1f
            hasSuburban -> 2f
            tramTrain -> 2.5f
            hasSubway -> 3f
            hasTram -> 4f
            else -> 5f
        }
        val iconId = pickIcon(region, hasMainline, hasRegionalRail, hasSuburban, hasSubway, hasTram)
        return Spec(tier = tier, sortKey = sortKey, iconId = iconId)
    }

    private fun pickIcon(
        region: Region,
        hasMainline: Boolean,
        hasRegionalRail: Boolean,
        hasSuburban: Boolean,
        hasSubway: Boolean,
        hasTram: Boolean,
    ): String {
        val hasRail = hasMainline || hasRegionalRail
        if (!hasRail && !hasSuburban && !hasSubway) {
            return if (hasTram) ICON_TRAM else ICON_BUS
        }
        return when (region) {
            Region.DE -> when {
                // Only true long-distance/high-speed/night-rail hubs wear the red DB mainline box.
                hasMainline && hasSuburban -> ICON_DE_S_DB
                hasMainline && hasSubway -> ICON_DE_U_DB
                hasMainline -> ICON_DE_DB
                // Regional rail + urban rapid transit combinations (no DB box).
                hasRegionalRail && hasSuburban && hasSubway -> ICON_DE_TRAIN_SU
                hasRegionalRail && hasTram -> ICON_DE_TRAIN_S_TRAM
                hasRegionalRail && hasSuburban -> ICON_DE_TRAIN_S
                hasRegionalRail && hasSubway -> ICON_DE_TRAIN_U
                hasRegionalRail -> ICON_TRAIN
                // Urban S-Bahn / U-Bahn / Tram interchanges.
                hasSuburban && hasSubway -> ICON_DE_SU
                hasSuburban && hasTram -> ICON_DE_S_TRAM
                hasSuburban -> ICON_DE_S
                else -> ICON_DE_U
            }
            Region.AT -> when {
                hasMainline && hasSuburban -> ICON_AT_HUB_S
                hasMainline -> ICON_HUB
                hasRegionalRail && hasTram -> ICON_TRAIN_TRAM
                hasRegionalRail && hasSuburban -> ICON_AT_HUB_S
                hasRegionalRail -> ICON_TRAIN
                hasSubway && hasSuburban -> ICON_AT_US
                hasSubway -> ICON_AT_U
                hasSuburban && hasTram -> ICON_TRAIN_TRAM
                else -> ICON_AT_S
            }
            Region.CH -> when {
                hasMainline -> ICON_HUB
                (hasRegionalRail || hasSuburban) && hasTram -> ICON_TRAIN_TRAM
                hasRegionalRail || hasSuburban -> ICON_TRAIN
                else -> ICON_METRO
            }
            Region.GB_LONDON -> when {
                hasRail && hasSubway -> ICON_GB_TUBE_RAIL
                hasSubway -> ICON_GB_TUBE
                hasRail || hasSuburban -> ICON_GB_RAIL
                else -> ICON_TRAIN
            }
            Region.GB -> when {
                hasRail || hasSuburban -> ICON_GB_RAIL
                else -> ICON_EU_M
            }
            Region.FR_PARIS -> when {
                hasSubway && hasSuburban -> ICON_FR_M_RER
                hasMainline -> ICON_HUB
                hasRegionalRail && hasTram -> ICON_TRAIN_TRAM
                hasRegionalRail -> ICON_TRAIN
                hasSuburban -> ICON_FR_RER
                else -> ICON_FR_M
            }
            Region.FR -> when {
                hasMainline -> ICON_HUB
                hasRegionalRail && hasTram -> ICON_TRAIN_TRAM
                hasRegionalRail -> ICON_TRAIN
                hasSubway -> ICON_FR_M
                else -> ICON_TRAIN
            }
            Region.DK -> when {
                hasMainline -> ICON_HUB
                hasRegionalRail && hasTram -> ICON_TRAIN_TRAM
                hasRegionalRail -> ICON_TRAIN
                hasSuburban -> ICON_DK_S
                else -> ICON_DK_M
            }
            Region.NORDIC_T -> when {
                hasMainline -> ICON_HUB
                hasRegionalRail && hasTram -> ICON_TRAIN_TRAM
                hasRegionalRail -> ICON_TRAIN
                hasSubway -> ICON_NORDIC_T
                else -> ICON_TRAIN
            }
            Region.METRO_M_RED -> when {
                hasMainline -> ICON_HUB
                hasRegionalRail && hasTram -> ICON_TRAIN_TRAM
                hasRegionalRail -> ICON_TRAIN
                hasSubway -> ICON_EU_M
                else -> ICON_TRAIN
            }
            Region.GLOBAL -> when {
                hasMainline -> ICON_HUB
                (hasRegionalRail || hasSuburban) && hasTram -> ICON_TRAIN_TRAM
                hasRegionalRail || hasSuburban -> ICON_TRAIN
                else -> ICON_METRO
            }
        }
    }

    /** Offline OSM basemap fallback (`vela-osm-stations`): maps OSM `poi` railway subclasses to
     *  the matching regional sign so stations keep local icons even without live GTFS coverage. */
    fun osmStationIcon(subclass: String, region: Region): String = when (subclass) {
        "tram_stop" -> ICON_TRAM
        "subway", "light_rail", "monorail" -> when (region) {
            Region.DE -> ICON_DE_U
            Region.AT -> ICON_AT_U
            Region.GB_LONDON -> ICON_GB_TUBE
            Region.FR_PARIS, Region.FR -> ICON_FR_M
            Region.DK -> ICON_DK_M
            Region.NORDIC_T -> ICON_NORDIC_T
            Region.METRO_M_RED, Region.GB -> ICON_EU_M
            Region.CH, Region.GLOBAL -> ICON_METRO
        }
        else -> when (region) {
            Region.DE -> ICON_DE_S
            Region.AT -> ICON_AT_S
            Region.GB_LONDON, Region.GB -> ICON_GB_RAIL
            Region.FR_PARIS -> ICON_FR_RER
            Region.DK -> ICON_DK_S
            else -> ICON_TRAIN
        }
    }
}
