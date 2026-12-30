package com.aperture.app.data.repository

import com.aperture.app.domain.model.HomeFeed
import com.aperture.app.domain.model.HomeSection
import com.aperture.app.domain.model.MediaCategory
import com.aperture.app.domain.model.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class HomeFeedAggregatorTest {

    private fun movie(
        id: String,
        title: String,
        year: String = "2024",
        poster: String = "https://example.com/$id.jpg",
        backdrop: String = "",
        description: String = "",
        genres: List<String> = emptyList(),
        rating: String = "",
        category: MediaCategory = MediaCategory.MOVIE,
    ) = MediaItem(
        id = id,
        detailPath = "slug/$id",
        title = title,
        posterUrl = poster,
        backdropUrl = backdrop,
        releaseYear = year,
        description = description,
        genres = genres,
        rating = rating,
        category = category,
    )

    @Test
    fun `1 multiple sources successfully aggregate in deterministic order`() = runBlocking {
        val aggregator = HomeFeedAggregator()
        val snapshots = aggregator.aggregate(
            sourceIds = linkedSetOf("src_a", "src_b"),
            sourceDisplayNames = mapOf("src_a" to "Source A", "src_b" to "Source B"),
            allowNsfw = false,
            fetcher = { id, _, _ ->
                when (id) {
                    "src_a" -> {
                        delay(40)
                        HomeFeed(
                            featuredBanners = listOf(movie("tt0000001", "Alpha")),
                            sections = listOf(HomeSection("Trending", listOf(movie("tt0000001", "Alpha")))),
                        )
                    }
                    else -> {
                        HomeFeed(
                            featuredBanners = listOf(movie("tt0000002", "Beta")),
                            sections = listOf(HomeSection("Trending", listOf(movie("tt0000002", "Beta")))),
                        )
                    }
                }
            },
        ).toList()

        assertTrue(snapshots.first().sourceStatuses.all { it.status == HomeSourceLoadStatus.LOADING })
        val final = snapshots.last()
        assertTrue(final.isComplete)
        assertTrue(final.sourceStatuses.all { it.status == HomeSourceLoadStatus.SUCCESS })
        // Deterministic ordering: src_a items appear before src_b items even though src_b finished first.
        val trendingIds = final.feed.sections.single().items.map { it.id }
        assertEquals(listOf("tt0000001", "tt0000002"), trendingIds)
    }

    @Test
    fun `2 one source failure does not break successful sources`() = runBlocking {
        val aggregator = HomeFeedAggregator()
        val final = aggregator.aggregate(
            sourceIds = linkedSetOf("good", "bad"),
            allowNsfw = false,
            fetcher = { id, _, _ ->
                if (id == "bad") throw IllegalStateException("internal stack secret")
                HomeFeed(emptyList(), listOf(HomeSection("Popular", listOf(movie("tt1111111", "Good Movie")))))
            },
        ).toList().last()

        assertTrue(final.isComplete)
        assertEquals(HomeSourceLoadStatus.SUCCESS, final.sourceStatuses[0].status)
        assertEquals(HomeSourceLoadStatus.FAILED, final.sourceStatuses[1].status)
        assertFalse(final.sourceStatuses[1].message.contains("secret"))
        assertEquals(1, final.feed.sections.single().items.size)
    }

    @Test
    fun `3 slow source does not prevent fast source from emitting progressively`() = runBlocking {
        val aggregator = HomeFeedAggregator()
        val snapshots = aggregator.aggregate(
            sourceIds = linkedSetOf("fast", "slow"),
            allowNsfw = false,
            fetcher = { id, _, _ ->
                if (id == "slow") {
                    delay(120)
                    HomeFeed(emptyList(), listOf(HomeSection("Slow Row", listOf(movie("tt2222222", "Slow")))))
                } else {
                    HomeFeed(emptyList(), listOf(HomeSection("Fast Row", listOf(movie("tt1111111", "Fast")))))
                }
            },
        ).toList()

        val intermediate = snapshots.firstOrNull { !it.isComplete && it.feed.sections.isNotEmpty() }
        assertTrue("Expected progressive intermediate snapshot", intermediate != null)
        assertEquals(listOf("Fast Row"), intermediate!!.feed.sections.map { it.title })
        assertEquals(HomeSourceLoadStatus.SUCCESS, intermediate.sourceStatuses[0].status)
        assertEquals(HomeSourceLoadStatus.LOADING, intermediate.sourceStatuses[1].status)
        assertEquals(listOf("Fast Row", "Slow Row"), snapshots.last().feed.sections.map { it.title })
    }

    @Test
    fun `4 cancellation propagates cleanly`() = runBlocking {
        val aggregator = HomeFeedAggregator()
        var thrown: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                aggregator.aggregate(
                    sourceIds = setOf("src_a", "src_b"),
                    allowNsfw = false,
                    fetcher = { _, _, _ ->
                        delay(5_000)
                        HomeFeed(emptyList(), emptyList())
                    },
                ).toList()
            } catch (t: Throwable) {
                thrown = t
                throw t
            }
        }
        delay(40)
        job.cancel()
        job.join()
        assertTrue("Expected CancellationException, got $thrown", thrown is CancellationException)
    }

    @Test
    fun `5 concurrency remains bounded by maxConcurrency`() = runBlocking {
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val aggregator = HomeFeedAggregator(maxConcurrency = 2)
        val ids = (1..6).map { "s$it" }.toCollection(LinkedHashSet())

        val final = aggregator.aggregate(
            sourceIds = ids,
            allowNsfw = false,
            fetcher = { id, _, _ ->
                val cur = active.incrementAndGet()
                peak.updateAndGet { prev -> maxOf(prev, cur) }
                delay(35)
                active.decrementAndGet()
                HomeFeed(emptyList(), listOf(HomeSection("Row $id", listOf(movie("tt000000${id.last()}", "Item $id")))))
            },
        ).toList().last()

        assertTrue(final.isComplete)
        assertTrue("Expected peak concurrency <= 2, got ${peak.get()}", peak.get() <= 2)
        assertEquals(6, final.feed.sections.size)
    }

    @Test
    fun `6 duplicate media across sources merges using Phase 2 logic`() = runBlocking {
        val aggregator = HomeFeedAggregator()
        val final = aggregator.aggregate(
            sourceIds = linkedSetOf("src_a", "src_b"),
            allowNsfw = false,
            fetcher = { id, _, _ ->
                if (id == "src_a") {
                    HomeFeed(
                        emptyList(),
                        listOf(HomeSection("Trending", listOf(movie("tt1375666", "Inception", year = "2010")))),
                    )
                } else {
                    HomeFeed(
                        emptyList(),
                        listOf(
                            HomeSection(
                                "Trending",
                                listOf(
                                    movie(
                                        id = "movie:tt1375666",
                                        title = "Inception",
                                        year = "2010",
                                        description = "A thief steals corporate secrets.",
                                        rating = "8.8",
                                    ),
                                ),
                            ),
                        ),
                    )
                }
            },
        ).toList().last()

        val item = final.feed.sections.single().items.single()
        assertEquals("src_a", item.originAddonId)
        assertEquals("tt1375666", item.originItemId)
        assertEquals("slug/tt1375666", item.detailPath)
        assertEquals("A thief steals corporate secrets.", item.description)
        assertEquals("8.8", item.rating)
        assertEquals(listOf("src_a", "src_b"), item.contributingAddonIds)
    }

    @Test
    fun `7 movies and TV shows remain distinct`() = runBlocking {
        val aggregator = HomeFeedAggregator()
        val final = aggregator.aggregate(
            sourceIds = linkedSetOf("src_a", "src_b"),
            allowNsfw = false,
            fetcher = { id, _, _ ->
                if (id == "src_a") {
                    HomeFeed(emptyList(), listOf(HomeSection("Top", listOf(movie("tt9999999", "Fargo", "2014", category = MediaCategory.MOVIE)))))
                } else {
                    HomeFeed(emptyList(), listOf(HomeSection("Top", listOf(movie("tt9999999", "Fargo", "2014", category = MediaCategory.TV_SERIES)))))
                }
            },
        ).toList().last()

        assertEquals(2, final.feed.sections.single().items.size)
    }

    @Test
    fun `8 content safety filtering blocks adult items and sections`() = runBlocking {
        val aggregator = HomeFeedAggregator()
        val final = aggregator.aggregate(
            sourceIds = setOf("src_a"),
            allowNsfw = false,
            fetcher = { _, _, _ ->
                HomeFeed(
                    featuredBanners = listOf(
                        movie("safe_1", "Interstellar", year = "2014"),
                        movie("nsfw_1", "Adult Film", year = "2024", genres = listOf("Erotic")),
                    ),
                    sections = listOf(
                        HomeSection("18+ Specials", listOf(movie("safe_2", "Normal Title"))),
                        HomeSection(
                            "Trending",
                            listOf(
                                movie("safe_3", "Arrival", year = "2016"),
                                movie("nsfw_2", "Some Hentai", year = "2023", genres = listOf("Hentai")),
                            ),
                        ),
                    ),
                )
            },
        ).toList().last()

        assertEquals(listOf("safe_1"), final.feed.featuredBanners.map { it.id })
        assertEquals(listOf("Trending"), final.feed.sections.map { it.title })
        assertEquals(listOf("safe_3"), final.feed.sections.single().items.map { it.id })
    }

    @Test
    fun `9 empty source produces EMPTY status`() = runBlocking {
        val aggregator = HomeFeedAggregator()
        val final = aggregator.aggregate(
            sourceIds = setOf("empty_src"),
            allowNsfw = false,
            fetcher = { _, _, _ -> HomeFeed(emptyList(), emptyList()) },
        ).toList().last()

        assertTrue(final.isComplete)
        assertEquals(HomeSourceLoadStatus.EMPTY, final.sourceStatuses.single().status)
        assertTrue(final.feed.sections.isEmpty())
    }

    @Test
    fun `10 single-source selection preserves original editorial sections and trendingTitle`() = runBlocking {
        val aggregator = HomeFeedAggregator()
        val input = HomeFeed(
            featuredBanners = listOf(movie("b1", "Banner 1")),
            sections = listOf(
                HomeSection("Row One", listOf(movie("m1", "First")), styleTemplate = "hero"),
                HomeSection("Row One", listOf(movie("m2", "Second")), styleTemplate = "grid"),
            ),
            trendingTitle = "Hot Now",
        )
        val final = aggregator.aggregate(
            sourceIds = setOf("solo"),
            allowNsfw = false,
            fetcher = { _, _, _ -> input },
        ).toList().last()

        assertEquals("Hot Now", final.feed.trendingTitle)
        assertEquals(2, final.feed.sections.size)
        assertEquals("hero", final.feed.sections[0].styleTemplate)
        assertEquals("grid", final.feed.sections[1].styleTemplate)
        assertEquals("solo", final.feed.sections[0].items.single().originAddonId)
    }
}
