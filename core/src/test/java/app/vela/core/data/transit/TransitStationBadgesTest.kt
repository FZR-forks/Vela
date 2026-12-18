package app.vela.core.data.transit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitStationBadgesTest {

    @Test fun berlinStationsClassifyIntoGoogleHierarchyAndGermanSigns() {
        val hbf = TransitStationBadges.classifyStop(
            listOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "REGIONAL_RAIL"),
            TransitStationBadges.Region.DE,
        )
        assertEquals(TransitStationBadges.Tier.HUB, hbf.tier)
        assertEquals(0f, hbf.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_DE_DB, hbf.iconId)

        val gesundbrunnen = TransitStationBadges.classifyStop(
            listOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "REGIONAL_RAIL", "SUBURBAN", "SUBWAY"),
            TransitStationBadges.Region.DE,
        )
        assertEquals(TransitStationBadges.Tier.HUB, gesundbrunnen.tier)
        assertEquals(0f, gesundbrunnen.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_DE_S_DB, gesundbrunnen.iconId)

        val alex = TransitStationBadges.classifyStop(
            listOf("REGIONAL_RAIL", "SUBURBAN", "SUBWAY", "TRAM"),
            TransitStationBadges.Region.DE,
        )
        assertEquals(TransitStationBadges.Tier.SUBURBAN, alex.tier)
        assertEquals(2f, alex.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_DE_TRAIN_SU, alex.iconId)

        val friedrichstr = TransitStationBadges.classifyStop(
            listOf("REGIONAL_RAIL", "SUBURBAN"),
            TransitStationBadges.Region.DE,
        )
        assertEquals(TransitStationBadges.Tier.HUB, friedrichstr.tier)
        assertEquals(1f, friedrichstr.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_DE_TRAIN_S, friedrichstr.iconId)

        val sbahnTram = TransitStationBadges.classifyStop(listOf("SUBURBAN", "TRAM"), TransitStationBadges.Region.DE)
        assertEquals(TransitStationBadges.Tier.SUBURBAN, sbahnTram.tier)
        assertEquals(2f, sbahnTram.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_DE_S_TRAM, sbahnTram.iconId)

        val sbahn = TransitStationBadges.classifyStop(listOf("SUBURBAN"), TransitStationBadges.Region.DE)
        assertEquals(TransitStationBadges.Tier.SUBURBAN, sbahn.tier)
        assertEquals(2f, sbahn.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_DE_S, sbahn.iconId)

        val ubahn = TransitStationBadges.classifyStop(listOf("SUBWAY"), TransitStationBadges.Region.DE)
        assertEquals(TransitStationBadges.Tier.METRO, ubahn.tier)
        assertEquals(3f, ubahn.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_DE_U, ubahn.iconId)

        val interchange = TransitStationBadges.classifyStop(listOf("SUBURBAN", "SUBWAY"), TransitStationBadges.Region.DE)
        assertEquals(TransitStationBadges.Tier.SUBURBAN, interchange.tier)
        assertEquals(TransitStationBadges.ICON_DE_SU, interchange.iconId)

        val tram = TransitStationBadges.classifyStop(listOf("TRAM", "BUS"), TransitStationBadges.Region.DE)
        assertEquals(TransitStationBadges.Tier.TRAM, tram.tier)
        assertEquals(4f, tram.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_TRAM, tram.iconId)

        val bus = TransitStationBadges.classifyStop(listOf("BUS"), TransitStationBadges.Region.DE)
        assertEquals(TransitStationBadges.Tier.BUS, bus.tier)
        assertEquals(5f, bus.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_BUS, bus.iconId)
    }

    @Test fun karlsruheTramTrainGetsTrainSBahnTramInsteadOfDbLogo() {
        val hbf = TransitStationBadges.classifyStop(
            listOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "REGIONAL_RAIL", "SUBURBAN"),
            TransitStationBadges.Region.DE,
        )
        assertEquals(TransitStationBadges.Tier.HUB, hbf.tier)
        assertEquals(0f, hbf.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_DE_S_DB, hbf.iconId)

        val tramTrain = TransitStationBadges.classifyStop(
            listOf("REGIONAL_RAIL", "TRAM"),
            TransitStationBadges.Region.DE,
        )
        assertEquals(TransitStationBadges.Tier.SUBURBAN, tramTrain.tier)
        assertEquals(2.5f, tramTrain.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_DE_TRAIN_S_TRAM, tramTrain.iconId)

        val regionalOnly = TransitStationBadges.classifyStop(
            listOf("REGIONAL_RAIL"),
            TransitStationBadges.Region.DE,
        )
        assertEquals(TransitStationBadges.Tier.HUB, regionalOnly.tier)
        assertEquals(1f, regionalOnly.sortKey, 0.001f)
        assertEquals(TransitStationBadges.ICON_TRAIN, regionalOnly.iconId)
    }

    @Test fun regionalSignFamiliesMatchAustriaUkFranceNordicsAndGlobal() {
        assertEquals(
            TransitStationBadges.ICON_AT_U,
            TransitStationBadges.classifyStop(listOf("SUBWAY"), TransitStationBadges.Region.AT).iconId,
        )
        assertEquals(
            TransitStationBadges.ICON_AT_HUB_S,
            TransitStationBadges.classifyStop(listOf("REGIONAL_RAIL", "SUBURBAN"), TransitStationBadges.Region.AT).iconId,
        )
        assertEquals(
            TransitStationBadges.ICON_HUB,
            TransitStationBadges.classifyStop(listOf("HIGHSPEED_RAIL", "SUBURBAN"), TransitStationBadges.Region.CH).iconId,
        )
        assertEquals(
            TransitStationBadges.ICON_GB_TUBE,
            TransitStationBadges.classifyStop(listOf("SUBWAY"), TransitStationBadges.Region.GB_LONDON).iconId,
        )
        assertEquals(
            TransitStationBadges.ICON_GB_TUBE_RAIL,
            TransitStationBadges.classifyStop(listOf("REGIONAL_RAIL", "SUBWAY"), TransitStationBadges.Region.GB_LONDON).iconId,
        )
        assertEquals(
            TransitStationBadges.ICON_FR_M_RER,
            TransitStationBadges.classifyStop(listOf("SUBWAY", "SUBURBAN"), TransitStationBadges.Region.FR_PARIS).iconId,
        )
        assertEquals(
            TransitStationBadges.ICON_NORDIC_T,
            TransitStationBadges.classifyStop(listOf("SUBWAY"), TransitStationBadges.Region.NORDIC_T).iconId,
        )
        assertEquals(
            TransitStationBadges.ICON_EU_M,
            TransitStationBadges.classifyStop(listOf("SUBWAY"), TransitStationBadges.Region.METRO_M_RED).iconId,
        )
        assertEquals(
            TransitStationBadges.ICON_DK_S,
            TransitStationBadges.classifyStop(listOf("SUBURBAN"), TransitStationBadges.Region.DK).iconId,
        )
        assertEquals(
            TransitStationBadges.ICON_HUB,
            TransitStationBadges.classifyStop(listOf("LONG_DISTANCE"), TransitStationBadges.Region.GLOBAL).iconId,
        )
    }

    @Test fun polygonRegionBeatsCrossBorderFeedPrefixAndRefinesLondonParis() {
        // International MAV / ZSR feed calling at Berlin Hbf must still resolve to DE via polygon.
        assertEquals(
            TransitStationBadges.Region.DE,
            TransitStationBadges.resolveRegion(
                TransitStationBadges.Region.DE,
                listOf("hu-mav_1:008065969_0", "sk-zsr_8011160"),
                52.525,
                13.369,
            ),
        )
        // Without polygon, dominant feed prefix still resolves cleanly.
        assertEquals(
            TransitStationBadges.Region.GB_LONDON,
            TransitStationBadges.resolveRegion(
                null,
                listOf("gb-dft_940GZZLUKSX"),
                51.5308,
                -0.1238,
            ),
        )
        assertEquals(
            TransitStationBadges.Region.GB,
            TransitStationBadges.resolveRegion(
                TransitStationBadges.Region.GB,
                emptyList(),
                53.4808,
                -2.2426,
            ),
        )
        assertEquals(
            TransitStationBadges.Region.FR_PARIS,
            TransitStationBadges.resolveRegion(
                TransitStationBadges.Region.FR,
                emptyList(),
                48.8566,
                2.3522,
            ),
        )
    }

    @Test fun isStationStopFiltersOutBusesForCityZooms() {
        assertTrue(TransitStationBadges.isStationStop(listOf("HIGHSPEED_RAIL"), includeTrams = false))
        assertTrue(TransitStationBadges.isStationStop(listOf("SUBURBAN"), includeTrams = false))
        assertTrue(TransitStationBadges.isStationStop(listOf("SUBWAY"), includeTrams = false))
        assertFalse(TransitStationBadges.isStationStop(listOf("TRAM"), includeTrams = false))
        assertTrue(TransitStationBadges.isStationStop(listOf("TRAM"), includeTrams = true))
        assertFalse(TransitStationBadges.isStationStop(listOf("BUS"), includeTrams = true))
    }
}
