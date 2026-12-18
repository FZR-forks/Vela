package app.vela.core.search

import app.vela.core.model.LatLng
import app.vela.core.model.Place
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SingleResultTest {
    private val one = Place(id = "p1", name = "Karlsruhe Hauptbahnhof", location = LatLng(48.9935, 8.4017))
    private val two = Place(id = "p2", name = "Karlsruhe Marktplatz", location = LatLng(49.0092, 8.4040))

    @Test
    fun `single result opens directly on a normal search`() {
        assertEquals(one, SingleResult.directHit(listOf(one)))
    }

    @Test
    fun `empty or multiple results stay in the results list`() {
        assertNull(SingleResult.directHit(emptyList()))
        assertNull(SingleResult.directHit(listOf(one, two)))
    }

    @Test
    fun `single result stays in the list when picking, navigating, filtering, or offering branches`() {
        val list = listOf(one)
        assertNull(SingleResult.directHit(list, picking = true))
        assertNull(SingleResult.directHit(list, navigating = true))
        assertNull(SingleResult.directHit(list, alongRoute = true))
        assertNull(SingleResult.directHit(list, narrowedToView = true))
        assertNull(SingleResult.directHit(list, openNowFiltered = true))
        assertNull(SingleResult.directHit(list, hasOtherBranches = true))
    }
}
