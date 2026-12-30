package com.aperture.app.data.repository

import com.aperture.app.domain.model.HomeSection
import com.aperture.app.domain.model.MediaCategory
import com.aperture.app.domain.model.MediaItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeFeedDeduplicatorTest {

    @Test
    fun `1 same IMDb ID from different addons deduplicates within a section`() {
        val a = MediaItem(
            id = "tt1375666",
            detailPath = "inception-a",
            title = "Inception",
            posterUrl = "https://a.example/poster.jpg",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_a",
        )
        val b = MediaItem(
            id = "movie:tt1375666:en",
            detailPath = "inception-b",
            title = "Inception (2010)",
            posterUrl = "https://b.example/poster.jpg",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_b",
        )

        val deduped = HomeFeedDeduplicator.deduplicateSection(HomeSection("Trending", listOf(a, b)))
        assertEquals(1, deduped.items.size)
        assertEquals("tt1375666", deduped.items[0].canonicalIds["imdb"])
    }

    @Test
    fun `2 same movie with different opaque addon IDs merges via normalized title year and type`() {
        val a = MediaItem(
            id = "mb_100",
            detailPath = "dune-part-two-100",
            title = "Dune: Part Two",
            posterUrl = "https://a.example/1.jpg",
            releaseYear = "2024",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_a",
        )
        val b = MediaItem(
            id = "cs_999",
            detailPath = "dune-2-999",
            title = "Dune Part Two!",
            posterUrl = "https://b.example/2.jpg",
            releaseYear = "2024",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_b",
        )

        val deduped = HomeFeedDeduplicator.deduplicateSection(HomeSection("Popular", listOf(a, b)))
        assertEquals(1, deduped.items.size)
        assertEquals(listOf("addon_a", "addon_b"), deduped.items[0].contributingAddonIds)
    }

    @Test
    fun `3 same title with different release years remains separate`() {
        val original = MediaItem(
            id = "a1",
            title = "Dune",
            posterUrl = "https://example/1984.jpg",
            releaseYear = "1984",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_a",
        )
        val remake = MediaItem(
            id = "a2",
            title = "Dune",
            posterUrl = "https://example/2021.jpg",
            releaseYear = "2021",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_b",
        )

        val deduped = HomeFeedDeduplicator.deduplicateSection(HomeSection("Sci-Fi", listOf(original, remake)))
        assertEquals(2, deduped.items.size)
    }

    @Test
    fun `4 movie and TV show with identical title and year remain separate`() {
        val movie = MediaItem(
            id = "tt1111111",
            title = "Fargo",
            posterUrl = "https://example/movie.jpg",
            releaseYear = "2014",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_a",
        )
        val tv = MediaItem(
            id = "tt1111111",
            title = "Fargo",
            posterUrl = "https://example/tv.jpg",
            releaseYear = "2014",
            category = MediaCategory.TV_SERIES,
            originAddonId = "addon_b",
        )

        val deduped = HomeFeedDeduplicator.deduplicateSection(HomeSection("Featured", listOf(movie, tv)))
        assertEquals(2, deduped.items.size)
        assertNotEquals(HomeFeedDeduplicator.identityKey(movie), HomeFeedDeduplicator.identityKey(tv))
    }

    @Test
    fun `5 two title-only results without canonical ID or release year remain separate`() {
        val a = MediaItem(
            id = "opaque_1",
            title = "Home",
            posterUrl = "https://example/a.jpg",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_a",
        )
        val b = MediaItem(
            id = "opaque_2",
            title = "Home",
            posterUrl = "https://example/b.jpg",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_b",
        )

        assertNull(HomeFeedDeduplicator.identityKey(a))
        assertNull(HomeFeedDeduplicator.identityKey(b))
        val deduped = HomeFeedDeduplicator.deduplicateSection(HomeSection("Misc", listOf(a, b)))
        assertEquals(2, deduped.items.size)
    }

    @Test
    fun `6 rich metadata is merged deterministically with primary taking precedence`() {
        val primary = MediaItem(
            id = "tmdb:693134",
            detailPath = "dune-part-two-slug",
            title = "Dune: Part Two",
            posterUrl = "https://primary/poster.jpg",
            backdropUrl = "",
            releaseYear = "2024",
            rating = "8.8",
            genres = listOf("Sci-Fi"),
            description = "",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_a",
        )
        val secondary = MediaItem(
            id = "tmdb:693134",
            detailPath = "other-slug",
            title = "Dune: Part Two (Alt)",
            posterUrl = "https://secondary/poster.jpg",
            backdropUrl = "https://secondary/backdrop.jpg",
            releaseYear = "2024",
            releaseDate = "2024-03-01",
            rating = "8.2",
            genres = listOf("sci-fi", "Adventure"),
            description = "Paul Atreides unites with Chani and the Fremen.",
            durationSeconds = 9960,
            category = MediaCategory.MOVIE,
            originAddonId = "addon_b",
            canonicalIds = mapOf("imdb" to "tt15239678"),
        )

        val merged = HomeFeedDeduplicator.deduplicateSection(HomeSection("Top", listOf(primary, secondary))).items.single()
        assertEquals("https://primary/poster.jpg", merged.posterUrl)
        assertEquals("https://secondary/backdrop.jpg", merged.backdropUrl)
        assertEquals("8.8", merged.rating)
        assertEquals("2024-03-01", merged.releaseDate)
        assertEquals("Paul Atreides unites with Chani and the Fremen.", merged.description)
        assertEquals(9960, merged.durationSeconds)
        assertEquals(listOf("Sci-Fi", "Adventure"), merged.genres)
        assertEquals("693134", merged.canonicalIds["tmdb"])
        assertEquals("tt15239678", merged.canonicalIds["imdb"])
    }

    @Test
    fun `7 origin addon item id and detailPath are preserved from primary`() {
        val primary = MediaItem(
            id = "item_orig_1",
            detailPath = "slug/orig/1",
            title = "Arrival",
            posterUrl = "https://a/poster.jpg",
            releaseYear = "2016",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_primary",
            originItemId = "item_orig_1",
        )
        val secondary = MediaItem(
            id = "item_other_2",
            detailPath = "slug/other/2",
            title = "Arrival",
            posterUrl = "https://b/poster.jpg",
            releaseYear = "2016",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_secondary",
            originItemId = "item_other_2",
        )

        val merged = HomeFeedDeduplicator.deduplicateSection(HomeSection("Drama", listOf(primary, secondary))).items.single()
        assertEquals("addon_primary", merged.originAddonId)
        assertEquals("item_orig_1", merged.originItemId)
        assertEquals("slug/orig/1", merged.detailPath)
    }

    @Test
    fun `8 contributingAddonIds are unioned without duplicates`() {
        val a = MediaItem(
            id = "tvdb:81189",
            title = "Breaking Bad",
            posterUrl = "https://a/p.jpg",
            category = MediaCategory.TV_SERIES,
            originAddonId = "addon_a",
            contributingAddonIds = listOf("addon_a", "addon_c"),
        )
        val b = MediaItem(
            id = "tvdb:81189",
            title = "Breaking Bad",
            posterUrl = "https://b/p.jpg",
            category = MediaCategory.TV_SERIES,
            originAddonId = "addon_b",
            contributingAddonIds = listOf("addon_c", "addon_d"),
        )

        val merged = HomeFeedDeduplicator.deduplicateSection(HomeSection("Top TV", listOf(a, b))).items.single()
        assertEquals(listOf("addon_a", "addon_c", "addon_b", "addon_d"), merged.contributingAddonIds)
    }

    @Test
    fun `9 same title in different editorial sections remains intact`() {
        val item = MediaItem(
            id = "tt0468569",
            title = "The Dark Knight",
            posterUrl = "https://example/tdk.jpg",
            releaseYear = "2008",
            category = MediaCategory.MOVIE,
            originAddonId = "addon_a",
        )
        val sections = listOf(
            HomeSection("Trending", listOf(item)),
            HomeSection("Popular Movies", listOf(item)),
        )

        val deduped = HomeFeedDeduplicator.deduplicateSections(sections)
        assertEquals(2, deduped.size)
        assertEquals(1, deduped[0].items.size)
        assertEquals(1, deduped[1].items.size)
    }

    @Test
    fun `10 poster URL alone never determines identity`() {
        val sharedPoster = "https://cdn.example/shared-placeholder.jpg"
        val a = MediaItem(
            id = "opaque_x",
            title = "Alpha",
            posterUrl = sharedPoster,
            category = MediaCategory.MOVIE,
            originAddonId = "addon_a",
        )
        val b = MediaItem(
            id = "opaque_y",
            title = "Beta",
            posterUrl = sharedPoster,
            category = MediaCategory.MOVIE,
            originAddonId = "addon_b",
        )

        val deduped = HomeFeedDeduplicator.deduplicateSection(HomeSection("New", listOf(a, b)))
        assertEquals(2, deduped.items.size)
    }
}
