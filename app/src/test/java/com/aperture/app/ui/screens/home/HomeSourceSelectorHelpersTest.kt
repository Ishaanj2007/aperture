package com.aperture.app.ui.screens.home

import com.aperture.app.data.addon.AddonEndpoints
import com.aperture.app.data.addon.AddonHubConfig
import com.aperture.app.data.addon.AddonManifest
import com.aperture.app.data.addon.InstalledAddon
import com.aperture.app.data.addon.StremioCatalogEntry
import com.aperture.app.data.repository.HomeSourceLoadStatus
import com.aperture.app.data.repository.HomeSourceStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeSourceSelectorHelpersTest {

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

    private fun stremioCatalogAddon(id: String) = InstalledAddon(
        manifest = AddonManifest(
            id = id,
            name = "Stremio $id",
            type = AddonManifest.TYPE_STREMIO_HTTP,
            baseUrl = "https://stremio.example",
            stremioResources = listOf("catalog", "stream"),
            stremioCatalogs = listOf(StremioCatalogEntry(type = "movie", id = "top", name = "Top")),
        ),
        isEnabled = true,
    )

    @Test
    fun `buildEligibleHomeSources excludes disabled and stream-only addons while keeping built-ins`() {
        val installed = listOf(
            restAddon("rest_on", enabled = true),
            restAddon("rest_off", enabled = false),
            streamOnlyAddon("stream_only"),
            stremioCatalogAddon("stremio_cat"),
        )

        val ids = buildEligibleHomeSources(installed).map { it.id }

        assertTrue("rest_on" in ids)
        assertTrue("stremio_cat" in ids)
        assertFalse("rest_off" in ids)
        assertFalse("stream_only" in ids)
        assertTrue(AddonHubConfig.ANILIST_ANIME_CATALOG_ID in ids)
        assertTrue(AddonHubConfig.MDBLIST_MOVIES_TV_CATALOG_ID in ids)
        assertTrue(AddonHubConfig.TRAKT_MOVIES_TV_CATALOG_ID in ids)
        assertTrue(AddonHubConfig.SIMKL_MOVIES_TV_CATALOG_ID in ids)
        // Global enabled status of stream-only addon is untouched.
        assertTrue(installed.first { it.manifest.id == "stream_only" }.isEnabled)
    }

    @Test
    fun `toggleDraftSourceSelection adds and removes independently including empty state`() {
        val one = toggleDraftSourceSelection(emptySet(), "rest_on")
        assertEquals(setOf("rest_on"), one)

        val two = toggleDraftSourceSelection(one, "stremio_cat")
        assertEquals(setOf("rest_on", "stremio_cat"), two)

        val backToOne = toggleDraftSourceSelection(two, "rest_on")
        assertEquals(setOf("stremio_cat"), backToOne)

        val empty = toggleDraftSourceSelection(backToOne, "stremio_cat")
        assertTrue(empty.isEmpty())
    }

    @Test
    fun `formatPartialFailureBanner reports only partial failures cleanly`() {
        val allGood = listOf(
            HomeSourceStatus("a", "Source A", HomeSourceLoadStatus.SUCCESS),
        )
        assertNull(formatPartialFailureBanner(allGood))

        val allFailed = listOf(
            HomeSourceStatus("a", "Source A", HomeSourceLoadStatus.FAILED, "err"),
        )
        assertNull(formatPartialFailureBanner(allFailed))

        val oneFailed = listOf(
            HomeSourceStatus("a", "Source A", HomeSourceLoadStatus.SUCCESS),
            HomeSourceStatus("b", "Source B", HomeSourceLoadStatus.FAILED, "secret detail"),
        )
        val singleMsg = formatPartialFailureBanner(oneFailed)
        assertNotNull(singleMsg)
        assertTrue(singleMsg!!.contains("Source B"))
        assertFalse(singleMsg.contains("secret detail"))

        val twoFailed = listOf(
            HomeSourceStatus("a", "Source A", HomeSourceLoadStatus.SUCCESS),
            HomeSourceStatus("b", "Source B", HomeSourceLoadStatus.FAILED),
            HomeSourceStatus("c", "Source C", HomeSourceLoadStatus.FAILED),
        )
        assertTrue(formatPartialFailureBanner(twoFailed)!!.contains("2 sources"))
    }
}
