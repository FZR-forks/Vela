package app.vela.core.data

import app.vela.core.model.MenuItem
import app.vela.core.model.MenuSection
import app.vela.core.model.Photo
import app.vela.core.model.PlaceMenu
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI

/**
 * Pure helpers for the place sheet's Menu tab, gallery category merging, and parsing structured
 * menu payloads scraped from Google's public place menu panel.
 */
object MenuPhotos {
    private val json = Json { ignoreUnknownKeys = true }
    private val SIZE_SUFFIX = Regex("=[wshpc]\\d+[^=]*$")
    private val POPULAR_WORD = Regex("^popular$", RegexOption.IGNORE_CASE)
    private val PRICE_PATTERN = Regex(
        """^(?:[€$£¥₹₩₪₽₺₱฿₫]|CHF|USD|EUR|GBP|CAD|AUD|NZD|JPY|CNY|KRW|INR|PLN|CZK|SEK|NOK|DKK|RON|HUF|BRL|MXN|SGD|HKD|TWD|THB|ZAR|AED|SAR|CA\$|US\$|A\$|HK\$|S\$|R\$|Rs\.?|kr\.?|zł|Kč|Ft)\s*\d[\d.,\s]*$""" +
            """|^\d[\d.,\s]*(?:[€$£¥₹₩₪₽₺₱฿₫]|CHF|EUR|USD|GBP|PLN|CZK|SEK|NOK|DKK|RON|HUF|kr\.?|zł|Kč|Ft)$""",
        RegexOption.IGNORE_CASE,
    )

    /** Either named dish highlights or unnamed visitor food photos can arrive first. Keep the
     *  labeled/popular version and preserve Google's highlight ordering first. */
    fun mergeDishes(existing: List<Photo>, incoming: List<Photo>): List<Photo> {
        val byKey = LinkedHashMap<String, Photo>()
        for (p in existing + incoming) {
            val k = p.url.substringBefore('=')
            val prev = byKey[k]
            if (prev == null) {
                byKey[k] = p
            } else {
                byKey[k] = Photo(
                    url = if (p.dishName != null) p.url else prev.url,
                    postedText = prev.postedText ?: p.postedText,
                    category = prev.category ?: p.category,
                    dishName = prev.dishName ?: p.dishName,
                    popular = prev.popular || p.popular,
                )
            }
        }
        return byKey.values.sortedBy { it.dishName == null }
    }

    /** Merges menu page scans from `hspqX` and the menu overlay without duplicates, preserving
     *  posted dates from whichever copy carries them. */
    fun mergeMenuPages(existing: List<Photo>, incoming: List<Photo>): List<Photo> {
        val byKey = LinkedHashMap<String, Photo>()
        for (p in existing + incoming) {
            val k = p.url.substringBefore('=')
            val prev = byKey[k]
            if (prev == null) {
                byKey[k] = p
            } else if (prev.postedText == null && p.postedText != null) {
                byKey[k] = prev.copy(postedText = p.postedText)
            }
        }
        return byKey.values.toList()
    }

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
        hasMenuSections: Boolean = false,
        canLoadCategories: Boolean,
        currentlyOnMenu: Boolean,
    ): Boolean {
        if (resolving) return false
        if (hasMenuUrl || hasMenuSections) return true
        if (!loadPhotos) return false
        if (hasMenuPhotos) return true
        if (photosHeld) return false
        return isFoodPlace && (canLoadCategories || currentlyOnMenu)
    }

    /** Builds the Google Search query used to pull the exact place's Knowledge Panel and Menu
     *  panel (paired with `ludocid`). Includes the city/locality when not already in [name] so
     *  chains and common names resolve unambiguously. */
    fun buildSearchMenuQuery(name: String, address: String?): String {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return ""
        val locality = extractLocality(address)
        val alreadyNamed = locality != null && (
            cleanName.contains(locality, ignoreCase = true) ||
                (locality.contains('-') && locality.substringBefore('-').trim().let {
                    it.length >= 4 && cleanName.contains(it, ignoreCase = true)
                })
            )
        val withLoc = if (locality != null && !alreadyNamed) "$cleanName $locality" else cleanName
        return "$withLoc menu"
    }

    private fun extractLocality(address: String?): String? {
        if (address.isNullOrBlank()) return null
        val parts = address.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        // In "Waldstr. 57, 76133 Karlsruhe, Germany" or "123 Main St, San Francisco, CA 94105, USA":
        // pick the second part (strip leading/trailing postal code digits) when there are 2+ parts.
        val raw = when {
            parts.size >= 2 -> parts[1]
            else -> parts.firstOrNull()
        } ?: return null
        val stripped = raw.replace(Regex("""^\d{4,6}\s+"""), "")
            .replace(Regex("""\s+\d{4,6}$"""), "")
            .trim()
        return stripped.takeIf { it.length >= 2 && it.any(Char::isLetter) }
    }

    /** Splits a long section heading like "PIZZA NORMAL | 32CM - Alle Pizzen sind..." into
     *  (title, subtitle). Short hyphenated titles stay intact as a single title. */
    fun splitSectionHeading(raw: String): Pair<String, String?> {
        val clean = raw.replace('\u00A0', ' ').replace(Regex("\\s+"), " ").trim()
        val match = Regex("""\s+[-–]\s+""").find(clean) ?: return clean to null
        val head = clean.substring(0, match.range.first).trim()
        val tail = clean.substring(match.range.last + 1).trim()
        return if (head.isNotEmpty() && tail.length >= 12) head to tail else clean to null
    }

    /** Parses the ordered leaf text strings from a structured menu item row into
     *  (name, price, description, popular). Works across currencies and languages without
     *  hardcoding class names. */
    fun parseMenuLeaves(leaves: List<String>, photoUrl: String? = null): MenuItem? {
        val cleaned = leaves.map { it.replace('\u00A0', ' ').trim() }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return null
        var popular = false
        val kept = mutableListOf<String>()
        for (leaf in cleaned) {
            if (POPULAR_WORD.matches(leaf)) popular = true
            else kept += leaf
        }
        if (kept.isEmpty()) return null
        val name = kept.first()
        var price: String? = null
        val descParts = mutableListOf<String>()
        for (i in 1 until kept.size) {
            val part = kept[i]
            if (price == null && part.length <= 24 && PRICE_PATTERN.matches(part)) {
                price = part
            } else if (!part.equals(name, ignoreCase = true)) {
                descParts += part
            }
        }
        val desc = descParts.joinToString(" · ").ifBlank { null }
        val photo = validPhotoUrl(photoUrl, "=w300-h300-k-no")
        return MenuItem(name = name, description = desc, price = price, photoUrl = photo, popular = popular)
    }

    /** Parses the JSON payload produced by the menu scraper into a [PlaceMenu]. */
    fun parseSearchMenuPayload(rawJson: String): PlaceMenu {
        val obj = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull() ?: return PlaceMenu()
        val menuUrl = validHttpUrl(obj["menuUrl"]?.jsonPrimitive?.contentOrNull)
        val provider = obj["provider"]?.jsonPrimitive?.contentOrNull
            ?.replace('\u00A0', ' ')?.replace(Regex("\\s+"), " ")?.trim()?.ifBlank { null }

        val menuPages = (obj["menuPages"] as? JsonArray).orEmpty().mapNotNull { el ->
            val u = validPhotoUrl((el as? JsonPrimitive)?.contentOrNull, "=w1024-h768") ?: return@mapNotNull null
            Photo(url = u)
        }.distinctBy { it.url.substringBefore('=') }

        val highlights = (obj["highlights"] as? JsonArray).orEmpty().mapNotNull { el ->
            val item = el as? JsonObject ?: return@mapNotNull null
            val u = validPhotoUrl(item["img"]?.jsonPrimitive?.contentOrNull, "=w600-h750-k-no") ?: return@mapNotNull null
            val dish = item["name"]?.jsonPrimitive?.contentOrNull?.replace('\u00A0', ' ')?.trim()?.ifBlank { null }
            val popular = item["popular"]?.jsonPrimitive?.booleanOrNull == true
            Photo(url = u, dishName = dish, popular = popular)
        }.distinctBy { it.url.substringBefore('=') }

        val sections = (obj["sections"] as? JsonArray).orEmpty().mapNotNull { el ->
            val sec = el as? JsonObject ?: return@mapNotNull null
            val rawTitle = sec["title"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (rawTitle.isBlank()) return@mapNotNull null
            val (title, subtitle) = splitSectionHeading(rawTitle)
            val items = (sec["items"] as? JsonArray).orEmpty().mapNotNull { itemEl ->
                val itemObj = itemEl as? JsonObject ?: return@mapNotNull null
                val leaves = (itemObj["leaves"] as? JsonArray).orEmpty().mapNotNull {
                    (it as? JsonPrimitive)?.contentOrNull
                }
                val img = itemObj["img"]?.jsonPrimitive?.contentOrNull
                parseMenuLeaves(leaves, img)
            }
            if (items.isEmpty()) null else MenuSection(title = title, subtitle = subtitle, items = items)
        }

        return PlaceMenu(
            menuUrl = menuUrl,
            menuPages = menuPages,
            highlights = highlights,
            provider = provider,
            sections = sections,
        )
    }

    fun validHttpUrl(value: String?): String? = value?.trim()?.takeIf {
        val uri = runCatching { URI(it) }.getOrNull()
        uri?.scheme in setOf("https", "http") && !uri?.host.isNullOrEmpty()
    }

    private fun validPhotoUrl(value: String?, sizeSuffix: String): String? {
        val u = validHttpUrl(value) ?: return null
        val host = runCatching { URI(u).host.orEmpty() }.getOrDefault("")
        if (!host.endsWith(".googleusercontent.com") && host != "googleusercontent.com") return null
        if (u.contains("streetviewpixels") || Regex("""/a[/-]|ACg8oc|ALV-""").containsMatchIn(u)) return null
        return if (SIZE_SUFFIX.containsMatchIn(u)) u.replace(SIZE_SUFFIX, sizeSuffix) else u + sizeSuffix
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
