package app.vela.core.data

import app.vela.core.model.Photo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuPhotosTest {
    @Test
    fun `food places show Menu tab when categories can load on tap`() {
        assertTrue(
            MenuPhotos.shouldShowMenuTab(
                resolving = false,
                photosHeld = false,
                loadPhotos = true,
                isFoodPlace = true,
                hasMenuPhotos = false,
                hasMenuUrl = false,
                canLoadCategories = true,
                currentlyOnMenu = false,
            ),
        )
        assertFalse(
            MenuPhotos.shouldShowMenuTab(
                resolving = false,
                photosHeld = false,
                loadPhotos = true,
                isFoodPlace = false,
                hasMenuPhotos = false,
                hasMenuUrl = false,
                canLoadCategories = true,
                currentlyOnMenu = false,
            ),
        )
        assertFalse(
            MenuPhotos.shouldShowMenuTab(
                resolving = true,
                photosHeld = false,
                loadPhotos = true,
                isFoodPlace = true,
                hasMenuPhotos = true,
                hasMenuUrl = true,
                canLoadCategories = true,
                currentlyOnMenu = false,
            ),
        )
    }

    @Test
    fun `Menu tab stays visible while user is viewing it or when a menu link exists`() {
        assertTrue(
            MenuPhotos.shouldShowMenuTab(
                resolving = false,
                photosHeld = false,
                loadPhotos = true,
                isFoodPlace = true,
                hasMenuPhotos = false,
                hasMenuUrl = false,
                canLoadCategories = false,
                currentlyOnMenu = true,
            ),
        )
        assertTrue(
            MenuPhotos.shouldShowMenuTab(
                resolving = false,
                photosHeld = true,
                loadPhotos = false,
                isFoodPlace = true,
                hasMenuPhotos = false,
                hasMenuUrl = true,
                canLoadCategories = false,
                currentlyOnMenu = false,
            ),
        )
    }

    @Test
    fun `merging a smaller categorized batch preserves existing RPC photos and dates`() {
        val existingUrls = listOf(
            "https://lh3.googleusercontent.com/p/IMG1=w1024-h768",
            "https://lh3.googleusercontent.com/p/IMG2=w1024-h768",
            "https://lh3.googleusercontent.com/p/IMG3=w1024-h768",
        )
        val existingDates = listOf("May 2026", "April 2026", null)
        val existingCats = listOf<String?>(null, null, null)

        val incoming = listOf(
            Photo("https://lh3.googleusercontent.com/p/IMG1=w600-h450", category = "Menu"),
            Photo("https://lh3.googleusercontent.com/p/IMG4=w600-h450", category = "Menu"),
        )
        val merged = MenuPhotos.mergeCategorized(
            existingUrls = existingUrls,
            existingDates = existingDates,
            existingCategories = existingCats,
            incoming = incoming,
            incomingDates = listOf(null, "June 2026"),
        )

        assertEquals(4, merged.urls.size)
        assertEquals(listOf("Menu", "Menu", null, null), merged.categories)
        assertEquals(listOf("May 2026", "June 2026", "April 2026", null), merged.dates)
    }
}
