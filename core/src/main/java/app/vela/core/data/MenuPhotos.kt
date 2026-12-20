package app.vela.core.data

import app.vela.core.model.Photo

/**
 * Pure helpers for the place sheet's Menu tab and gallery category merging.
 *
 * Initial photo loads use the fast `hspqX` RPC, which returns dated photos without gallery
 * categories (`photoCategories` is all null). When the user opens a restaurant's Menu tab (or
 * taps the Photos tab's Menu chip), the WebView gallery walk streams categorized photos back.
 * [mergeCategorized] folds those categorized photos into the existing gallery immediately, even
 * while the streamed batch is still smaller than the initial RPC batch, keeping both categories
 * and posted dates intact.
 */
object MenuPhotos {
    /** Either the place details or the gallery can arrive first. Keep the labeled version. */
    fun mergeDishes(existing: List<Photo>, incoming: List<Photo>): List<Photo> =
        (existing + incoming).sortedBy { it.dishName == null }.distinctBy { it.url.substringBefore('=') }

    data class MergedGallery(
        val urls: List<String>,
        val dates: List<String?>,
        val categories: List<String?>,
    )

    /** Decides whether the place sheet should show a Menu tab. Food and drink places show the tab
     *  right away whenever menu content is already loaded or can be fetched on tap (matching
     *  Google Maps), and keep it mounted while the user is actively viewing it. */
    fun shouldShowMenuTab(
        resolving: Boolean,
        photosHeld: Boolean,
        loadPhotos: Boolean,
        isFoodPlace: Boolean,
        hasMenuPhotos: Boolean,
        hasMenuUrl: Boolean,
        canLoadCategories: Boolean,
        currentlyOnMenu: Boolean,
    ): Boolean {
        if (resolving) return false
        if (hasMenuUrl) return true
        if (!loadPhotos) return false
        if (hasMenuPhotos) return true
        if (photosHeld) return false
        return isFoodPlace && (canLoadCategories || currentlyOnMenu)
    }

    /** Merges [incoming] photos (with [incomingDates]) over an existing gallery, deduping by the
     *  stable FIFE image id (everything before `=`). Non-null categories and dates from either side
     *  are preserved so a partial categorized walk never shrinks the gallery or hides newly found
     *  Menu photos behind an earlier uncategorized RPC batch. */
    fun mergeCategorized(
        existingUrls: List<String>,
        existingDates: List<String?>,
        existingCategories: List<String?>,
        incoming: List<Photo>,
        incomingDates: List<String?>,
    ): MergedGallery {
        fun keyOf(url: String) = url.substringBefore('=')

        val existingByKey = LinkedHashMap<String, Triple<String, String?, String?>>()
        for (i in existingUrls.indices) {
            val u = existingUrls[i]
            val k = keyOf(u)
            if (k !in existingByKey) {
                existingByKey[k] = Triple(u, existingDates.getOrNull(i), existingCategories.getOrNull(i))
            }
        }

        val merged = LinkedHashMap<String, Triple<String, String?, String?>>()
        for (i in incoming.indices) {
            val p = incoming[i]
            val k = keyOf(p.url)
            val prev = existingByKey[k]
            val cur = merged[k]
            val url = p.url
            val date = incomingDates.getOrNull(i) ?: p.postedText ?: cur?.second ?: prev?.second
            val cat = p.category ?: cur?.third ?: prev?.third
            merged[k] = Triple(url, date, cat)
        }
        for ((k, entry) in existingByKey) {
            if (k !in merged) merged[k] = entry
        }

        val urls = ArrayList<String>(merged.size)
        val dates = ArrayList<String?>(merged.size)
        val cats = ArrayList<String?>(merged.size)
        for ((u, d, c) in merged.values) {
            urls += u
            dates += d
            cats += c
        }
        return MergedGallery(urls, dates, cats)
    }
}
