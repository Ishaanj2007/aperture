package com.aperture.app.ui.screens.home

import com.aperture.app.data.addon.AddonEndpoints
import com.aperture.app.data.addon.AddonHubConfig
import com.aperture.app.data.addon.AddonManifest
import com.aperture.app.data.addon.InstalledAddon
import com.aperture.app.data.addon.StremioCatalogEntry
import com.aperture.app.data.repository.HomeFeedAggregator
import com.aperture.app.data.repository.HomeSourceLoadStatus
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeViewModelIntegrationTest {

    private fun restAddon(id: String, enabled: Boolean = true) = InstalledAddon(
        manifest = AddonManifest(
            id = id,
            name = "REST $id",
            type = AddonManifest.TYPE_REST_DIRECT,
            baseUrl = "https://rest.example",
            endpoints = AddonEndpoints(searchPath = "/search"),
        ),
        isEnabled = enabled,
    )

    private fun stremioCatalogAddon(id: String, enabled: Boolean = true) = InstalledAddon(
        manifest = AddonManifest(
            id = id,
            name = "Stremio $id",
            type = AddonManifest.TYPE_STREMIO_HTTP,
            baseUrl = "https://stremio.example",
            stremioResources = listOf("catalog", "meta", "stream"),
            stremioCatalogs = listOf(StremioCatalogEntry(type = "movie", id = "top", name = "Top")),
        ),
        isEnabled = enabled,
    )

    private fun streamOnlyAddon(id: String) = InstalledAddon(
        manifest = AddonManifest(
            id = id,
            name = "StreamOnly $id",
            type = AddonManifest.TYPE_STREMIO_HTTP,
            baseUrl = "https://stream.example",
            stremioResources = listOf("stream"),
            stremioCatalogs = emptyList(),
        ),
        isEnabled = true,
    )

    @Test
    fun `multiple selected sources aggregate and disabled addons are excluded`() = runBlocking {
        val installed = listOf(
            restAddon("rest_a", enabled = true),
            stremioCatalogAddon("stremio_b", enabled = true),
            stremioCatalogAddon("stremio_disabled", enabled = false),
            streamOnlyAddon("stream_only_c"),
        )
        val saved = linkedSetOf("rest_a", "stremio_b", "stremio_disabled", "stream_only_c")
        val effective = HomeFeedAggregator.resolveEligibleSourceIds(saved, installed)
        assertEquals(setOf("rest_a", "stremio_b"), effective)

        val aggregator = HomeFeedAggregator()
        val final = aggregator.aggregate(
            sourceIds = effective,
            allowNsfw = false,
            fetcher = { id, _, _ ->
                if (id == "rest_a") {
                    HomeFeed(emptyList(), listOf(HomeSection("Trending", listOf(MediaItem(id = "tt1000001", detailPath = "slug-a", title = "Movie A", posterUrl = "https://a/1.jpg", category = MediaCategory.MOVIE)))))
                } else {
                    HomeFeed(emptyList(), listOf(HomeSection("Trending", listOf(MediaItem(id = "tt1000002", detailPath = "slug-b", title = "Movie B", posterUrl = "https://b/2.jpg", category = MediaCategory.MOVIE)))))
                }
            },
        ).toList().last()

        assertEquals(listOf("tt1000001", "tt1000002"), final.feed.sections.single().items.map { it.id })
        // Stream-only addon remains globally enabled for PlaybackProvider.
        assertTrue(installed.first { it.manifest.id == "stream_only_c" }.isEnabled)
    }

    @Test
    fun `empty selection produces complete empty feed snapshot`() = runBlocking {
        val final = HomeFeedAggregator().aggregate(
            sourceIds = emptySet(),
            allowNsfw = false,
            fetcher = { _, _, _ -> error("should not fetch") },
        ).toList().last()

        assertTrue(final.isComplete)
        assertTrue(final.sourceStatuses.isEmpty())
        assertTrue(final.feed.sections.isEmpty())
    }

    @Test
    fun `resolveHomeMediaTarget routes non-REST items to origin addon and preserves detailPath`() {
        val installed = listOf(
            restAddon("rest_a", enabled = true),
            stremioCatalogAddon("stremio_b", enabled = true),
        )

        val stremioItem = MediaItem(
            id = "tt1375666",
            detailPath = "movie/tt1375666",
            title = "Inception",
            posterUrl = "https://example/p.jpg",
            originAddonId = "stremio_b",
            originItemId = "stremio_orig_1375666",
        )
        val stremioTarget = HomeViewModel.resolveHomeMediaTarget(stremioItem, emptyMap(), installed)
        assertNotNull(stremioTarget)
        assertEquals("stremio_b", stremioTarget!!.first)
        assertEquals("stremio_orig_1375666", stremioTarget.second.id)
        assertEquals("movie/tt1375666", stremioTarget.second.detailPath)

        val restItem = MediaItem(
            id = "12345",
            detailPath = "dune-part-two",
            title = "Dune: Part Two",
            posterUrl = "https://example/d.jpg",
            originAddonId = "rest_a",
            originItemId = "12345",
        )
        // REST_DIRECT items return null so HomeScreen navigates to standard DetailsScreen.
        assertNull(HomeViewModel.resolveHomeMediaTarget(restItem, emptyMap(), installed))
    }

    @Test
    fun `one failing source does not break other sources and cancellation propagates`() = runBlocking {
        val aggregator = HomeFeedAggregator()
        val final = aggregator.aggregate(
            sourceIds = linkedSetOf("ok_src", "bad_src"),
            allowNsfw = false,
            fetcher = { id, _, _ ->
                if (id == "bad_src") throw RuntimeException("boom")
                HomeFeed(emptyList(), listOf(HomeSection("Hits", listOf(MediaItem(id = "tt1234567", detailPath = "ok", title = "Ok", posterUrl = "https://x/1.jpg")))))
            },
        ).toList().last()

        assertEquals(HomeSourceLoadStatus.SUCCESS, final.sourceStatuses[0].status)
        assertEquals(HomeSourceLoadStatus.FAILED, final.sourceStatuses[1].status)
        assertEquals(1, final.feed.sections.single().items.size)

        var cancelled: Throwable? = null
        val job = launch(Dispatchers.Default) {
            try {
                aggregator.aggregate(
                    sourceIds = setOf(AddonHubConfig.ANILIST_ANIME_CATALOG_ID),
                    allowNsfw = false,
                    fetcher = { _, _, _ ->
                        delay(5_000)
                        HomeFeed(emptyList(), emptyList())
                    },
                ).toList()
            } catch (t: Throwable) {
                cancelled = t
                throw t
            }
        }
        delay(30)
        job.cancel()
        job.join()
        assertTrue(cancelled is CancellationException)
        assertFalse(final.feed.sections.isEmpty())
    }
}
