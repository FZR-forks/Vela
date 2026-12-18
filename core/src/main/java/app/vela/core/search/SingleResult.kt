package app.vela.core.search

import app.vela.core.model.Place

/**
 * Decides whether a search answer should open its single place directly on the map instead of
 * staying in the results list (matching Google Maps).
 *
 * A single hit opens directly when the user ran a normal search and there is nothing else to
 * browse or filter on the list. It stays in the list while picking a route endpoint or stop,
 * navigating or searching along a route, narrowing to the current map view ("Search this area"),
 * filtering by "Open now", or offering a "Show other locations" row for a chain branch.
 */
object SingleResult {
    fun directHit(
        places: List<Place>,
        picking: Boolean = false,
        navigating: Boolean = false,
        alongRoute: Boolean = false,
        narrowedToView: Boolean = false,
        openNowFiltered: Boolean = false,
        hasOtherBranches: Boolean = false,
    ): Place? {
        if (places.size != 1) return null
        if (picking || navigating || alongRoute || narrowedToView || openNowFiltered || hasOtherBranches) return null
        return places.first()
    }
}
