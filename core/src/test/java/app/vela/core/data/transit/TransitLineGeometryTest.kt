package app.vela.core.data.transit

import app.vela.core.model.LatLng
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransitLineGeometryTest {

    @Test fun clipToBoxDropsOutOfBoxTailAndKeepsBoundaryCrossing() {
        // Long line running across the Davis / Sacramento box (38.50..38.60, -121.80..-121.70).
        val pts = listOf(
            LatLng(38.10, -121.75),
            LatLng(38.40, -121.75),
            LatLng(38.52, -121.75),
            LatLng(38.58, -121.75),
            LatLng(38.80, -121.75),
            LatLng(39.20, -121.75),
        )
        val clipped = TransitLineGeometry.clipToBox(pts, 38.50, -121.80, 38.60, -121.70)
        assertEquals(1, clipped.size)
        // Keeps the two inside points plus one boundary vertex on each side.
        assertEquals(4, clipped[0].size)
        assertEquals(LatLng(38.40, -121.75), clipped[0].first())
        assertEquals(LatLng(38.80, -121.75), clipped[0].last())
    }

    @Test fun deduplicateCorridorsDropsOverlappingHeavyRailCopiesAndKeepsSubway() {
        val corridor = (0..10).map { LatLng(38.540 + it * 0.002, -121.740) }
        val coloredRail = Transitous.MapLine(corridor, listOf("#cc0000"), Transitous.Kind.TRAIN, tier = Transitous.Tier.RAIL)
        val dupRail1 = Transitous.MapLine(corridor, emptyList(), Transitous.Kind.TRAIN, tier = Transitous.Tier.RAIL)
        val dupRail2 = Transitous.MapLine(corridor.asReversed(), emptyList(), Transitous.Kind.TRAIN, tier = Transitous.Tier.RAIL)
        val subway = Transitous.MapLine(corridor, listOf("#0055cc"), Transitous.Kind.METRO, tier = Transitous.Tier.SUBWAY)

        val out = TransitLineGeometry.deduplicateCorridors(listOf(dupRail1, coloredRail, dupRail2, subway))
        val railOut = out.filter { it.tier == Transitous.Tier.RAIL }
        assertEquals("overlapping heavy rail copies collapse to one", 1, railOut.size)
        assertEquals("colored rail beats uncolored copy", listOf("#cc0000"), railOut[0].colors)
        assertEquals("subway is untouched", 1, out.count { it.tier == Transitous.Tier.SUBWAY })
    }

    @Test fun deduplicateCorridorsCollapsesTwinDirectionalTracksButKeepsCrossingLines() {
        // Eastbound and westbound S-Bahn tracks 8 m apart along the same corridor.
        val eastbound = (0..10).map { LatLng(38.54500, -121.750 + it * 0.002) }
        val westbound = (0..10).map { LatLng(38.54507, -121.750 + it * 0.002) }.asReversed()
        // A perpendicular north-south S-Bahn crossing at 90 degrees must be kept.
        val crossing = (0..10).map { LatLng(38.535 + it * 0.002, -121.740) }

        val lines = listOf(
            Transitous.MapLine(eastbound, listOf("#0066ad", "#eb7405"), Transitous.Kind.TRAIN, tier = Transitous.Tier.SUBURBAN),
            Transitous.MapLine(westbound, listOf("#0066ad", "#eb7405"), Transitous.Kind.TRAIN, tier = Transitous.Tier.SUBURBAN),
            Transitous.MapLine(crossing, listOf("#da6ba2"), Transitous.Kind.TRAIN, tier = Transitous.Tier.SUBURBAN),
        )
        val out = TransitLineGeometry.deduplicateCorridors(lines)
        assertEquals("twin opposite-direction track drops while crossing track stays", 2, out.size)
    }

    @Test fun smoothCurvePreservesEndpointsAndRoundsSharpCorner() {
        val corner = listOf(
            LatLng(38.540, -121.750),
            LatLng(38.540, -121.740),
            LatLng(38.550, -121.740),
        )
        val smoothed = TransitLineGeometry.smoothCurve(corner, simplifyTolM = 0.0, passes = 2)
        assertEquals(corner.first(), smoothed.first())
        assertEquals(corner.last(), smoothed.last())
        assertTrue("Chaikin smoothing inserts intermediate curve points", smoothed.size > corner.size)
        // Corner vertex itself is cut smoothly inside the turn, not retained as a sharp 90-degree spike.
        assertTrue(smoothed.none { it == corner[1] })
    }

    @Test fun mergeAndOrientStitchesOppositeDirectionHopsIntoConsistentRibbon() {
        val a = LatLng(38.540, -121.740)
        val b = LatLng(38.545, -121.740)
        val c = LatLng(38.550, -121.740)
        // First hop runs south->north, second hop runs north->south (opposite orientation).
        val hop1 = Transitous.MapLine(listOf(a, b), listOf("#0077b6", "#f58220"), Transitous.Kind.TRAIN, tier = Transitous.Tier.SUBURBAN)
        val hop2 = Transitous.MapLine(listOf(c, b), listOf("#0077b6", "#f58220"), Transitous.Kind.TRAIN, tier = Transitous.Tier.SUBURBAN)

        val merged = TransitLineGeometry.mergeAndOrient(listOf(hop1, hop2))
        assertEquals(1, merged.size)
        assertEquals(listOf(a, b, c), merged[0].points)
        assertTrue(merged[0].points.first().lat < merged[0].points.last().lat)
    }

    @Test fun orientCanonicalMatchesRegardlessOfInputDirection() {
        val forward = listOf(LatLng(38.54, -121.74), LatLng(38.55, -121.73), LatLng(38.56, -121.72))
        assertEquals(
            TransitLineGeometry.orientCanonical(forward),
            TransitLineGeometry.orientCanonical(forward.asReversed()),
        )
    }

    @Test fun pointAtFractionFindsMidpointAlongArcLength() {
        val pts = listOf(LatLng(38.540, -121.740), LatLng(38.550, -121.740), LatLng(38.560, -121.740))
        val mid = TransitLineGeometry.pointAtFraction(pts, 0.5)
        assertEquals(38.550, mid.lat, 1e-4)
        assertEquals(-121.740, mid.lng, 1e-4)
    }

    @Test fun deduplicateCorridorsTrimsSharedTramAvenueAndKeepsUniqueBranch() {
        // Tram A runs north-south up an avenue; Tram B shares the lower half (10 m parallel track)
        // and then branches east. Only Tram B's unique eastern branch should remain.
        val tramA = (0..10).map { LatLng(38.540 + it * 0.001, -121.7400) }
        val tramB = (0..5).map { LatLng(38.540 + it * 0.001, -121.7401) } +
            (1..5).map { LatLng(38.545, -121.7401 + it * 0.001) }

        val out = TransitLineGeometry.deduplicateCorridors(
            listOf(
                Transitous.MapLine(tramA, listOf("#ca1214"), Transitous.Kind.METRO, tier = Transitous.Tier.TRAM),
                Transitous.MapLine(tramB, listOf("#ca1214"), Transitous.Kind.METRO, tier = Transitous.Tier.TRAM),
            ),
        )
        assertEquals(2, out.size)
        assertEquals(tramA.size, out[0].points.size)
        // Trimmed branch starts at the junction and runs east, not duplicating the lower avenue.
        assertTrue(out[1].points.size < tramB.size)
        assertEquals(tramB.last(), out[1].points.last())
    }

    @Test fun deduplicateCorridorsMergesOppositeDirectionColorsIntoKeptCenterline() {
        // Inbound track carries green S2 and outbound track 8 m away carries pink S1 on the same hop.
        val inbound = (0..10).map { LatLng(38.54500, -121.750 + it * 0.002) }
        val outbound = (0..10).map { LatLng(38.54507, -121.750 + it * 0.002) }.asReversed()

        val out = TransitLineGeometry.deduplicateCorridors(
            listOf(
                Transitous.MapLine(inbound, listOf("#007734"), Transitous.Kind.TRAIN, tier = Transitous.Tier.SUBURBAN),
                Transitous.MapLine(outbound, listOf("#da6ba2"), Transitous.Kind.TRAIN, tier = Transitous.Tier.SUBURBAN),
            ),
        )
        assertEquals(1, out.size)
        assertEquals(listOf("#007734", "#da6ba2"), out[0].colors)
    }

    @Test fun mergeAndOrientCanonicalizesColorOrderSoHopsStitchAndNeverFlipSlots() {
        val a = LatLng(38.540, -121.740)
        val b = LatLng(38.545, -121.740)
        val c = LatLng(38.550, -121.740)
        // Adjacent hops carry the same two colors in opposite order from the feed.
        val hop1 = Transitous.MapLine(listOf(a, b), listOf("#eb7405", "#0066ad"), Transitous.Kind.TRAIN, tier = Transitous.Tier.SUBURBAN)
        val hop2 = Transitous.MapLine(listOf(b, c), listOf("#0066ad", "#eb7405"), Transitous.Kind.TRAIN, tier = Transitous.Tier.SUBURBAN)

        val merged = TransitLineGeometry.mergeAndOrient(listOf(hop1, hop2))
        assertEquals(1, merged.size)
        assertEquals(listOf("#0066ad", "#eb7405"), merged[0].colors)
        assertEquals(listOf(a, b, c), merged[0].points)
    }

    @Test fun dedupeSimilarColorsCollapsesNearIdenticalShadesAndKeepsDistinctLines() {
        // Near-duplicate Ringbahn greens and browns collapse to one strand each.
        val ring = TransitLineGeometry.dedupeSimilarColors(listOf("#66aa22", "#66b055", "#ad5937", "#cb6418"))
        assertEquals(listOf("#66aa22", "#ad5937"), ring)
        // All four distinct Stadtbahn colors (blue, orange, purple, maroon) stay separate.
        val stadtbahn = listOf("#0066ad", "#816da6", "#992746", "#eb7405")
        assertEquals(stadtbahn, TransitLineGeometry.dedupeSimilarColors(stadtbahn))
    }

    @Test fun cityTramColorOverridesUnifiedFeedsAndLeavesOtherCitiesAlone() {
        // Berlin BVG and Munich MVG trams use unified official red even when GTFS sends diagram colors.
        assertEquals("#ca1214", TransitLineGeometry.cityTramColor(52.5218, 13.4038, feedHasColor = true))
        assertEquals("#e30613", TransitLineGeometry.cityTramColor(48.1351, 11.5820, feedHasColor = true))
        // Cities without a unified override (e.g. Zurich, SF, Vienna) keep feed colors or global fallback.
        assertEquals(null, TransitLineGeometry.cityTramColor(47.3769, 8.5417, feedHasColor = true))
        assertEquals(null, TransitLineGeometry.cityTramColor(48.2082, 16.3738, feedHasColor = false))
        assertEquals(null, TransitLineGeometry.cityTramColor(38.5449, -121.7405, feedHasColor = true))
    }
}
