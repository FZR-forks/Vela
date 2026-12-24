package app.vela.ui.map

import app.vela.core.traffic.TrafficLines
import org.junit.Assert.assertTrue
import org.junit.Test

class TrafficLayersTest {
    @Test fun `every road's line only grows as the map zooms in, a little a level`() {
        for (rank in 0..5) for (z in TrafficLines.FROM[rank] until 20) {
            val a = TrafficLayers.width(rank, z); val b = TrafficLayers.width(rank, z + 1)
            assertTrue("rank $rank at $z", b >= a)
            if (a > 0.9f) assertTrue("rank $rank at $z: $a to $b", b / a < 1.5f)
        }
    }

    @Test fun `a bigger road's line is never thinner`() {
        for (z in 5..20) for (rank in 0 until 5) assertTrue(TrafficLayers.width(rank, z) >= TrafficLayers.width(rank + 1, z))
    }
}
