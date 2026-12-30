package com.aperture.app.data.addon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonHomeSourceSelectionTest {

    private fun restDirectAddon(id: String, enabled: Boolean = true) = InstalledAddon(
        manifest = AddonManifest(
            id = id,
            name = "REST $id",
            type = AddonManifest.TYPE_REST_DIRECT,
            baseUrl = "https://example.com",
            endpoints = AddonEndpoints(searchPath = "/search"),
        ),
        isEnabled = enabled,
    )

    private fun stremioAddon(
        id: String,
        withCatalogs: Boolean,
        enabled: Boolean = true,
    ) = InstalledAddon(
        manifest = AddonManifest(
            id = id,
            name = "Stremio $id",
            type = AddonManifest.TYPE_STREMIO_HTTP,
            baseUrl = "https://stremio.example.com",
            stremioResources = listOf("stream"),
            stremioCatalogs = if (withCatalogs) {
                listOf(StremioCatalogEntry(type = "movie", id = "top", name = "Top Movies"))
            } else {
                emptyList()
            },
        ),
        isEnabled = enabled,
    )

    private fun providerRepoAddon(
        id: String,
        providers: List<AddonProviderEntry>,
        enabled: Boolean = true,
    ) = InstalledAddon(
        manifest = AddonManifest(
            id = id,
            name = "Repo $id",
            type = AddonManifest.TYPE_PROVIDER_REPO,
            baseUrl = "https://repo.example.com",
            providers = providers,
        ),
        isEnabled = enabled,
    )

    private fun embedOnlyAddon(id: String) = InstalledAddon(
        manifest = AddonManifest(
            id = id,
            name = "Embed $id",
            type = AddonManifest.TYPE_REST_EMBED,
            baseUrl = "https://embed.example.com",
        ),
        isEnabled = true,
    )

    @Test
    fun `encode and decode distinguish unset explicit empty and populated sets`() {
        assertNull(AddonHubConfig.decodeHomeFeedSourceIds(null))
        assertEquals(emptySet<String>(), AddonHubConfig.decodeHomeFeedSourceIds("[]"))
        assertEquals(emptySet<String>(), AddonHubConfig.decodeHomeFeedSourceIds(""))
        assertEquals(emptySet<String>(), AddonHubConfig.decodeHomeFeedSourceIds("{bad-json"))

        val encoded = AddonHubConfig.encodeHomeFeedSourceIds(
            linkedSetOf("a", " b ", "", "a", AddonHubConfig.ANILIST_ANIME_CATALOG_ID),
        )
        assertEquals(
            setOf("a", "b", AddonHubConfig.ANILIST_ANIME_CATALOG_ID),
            AddonHubConfig.decodeHomeFeedSourceIds(encoded),
        )
    }

    @Test
    fun `stream-only and non-catalog provider repos are excluded from eligibility`() {
        val streamOnlyStremio = stremioAddon("stream_only_stremio", withCatalogs = false)
        val catalogStremio = stremioAddon("catalog_stremio", withCatalogs = true)
        val embedOnly = embedOnlyAddon("embed_only")
        val streamOnlyRepo = providerRepoAddon(
            "stream_only_repo",
            providers = listOf(
                AddonProviderEntry(
                    id = "p1",
                    name = "Stream Only JS",
                    format = "js",
                    capabilities = listOf("stream", "subtitles"),
                ),
            ),
        )
        val disabledProviderRepo = providerRepoAddon(
            "disabled_prov_repo",
            providers = listOf(
                AddonProviderEntry(id = "p2", name = "Disabled CS3", format = "cs3", isEnabled = false),
            ),
        )
        val catalogRepo = providerRepoAddon(
            "catalog_repo",
            providers = listOf(
                AddonProviderEntry(id = "p3", name = "Enabled CS3", format = "cs3", isEnabled = true),
            ),
        )

        assertFalse(streamOnlyStremio.manifest.isCatalogCapableForHome)
        assertTrue(catalogStremio.manifest.isCatalogCapableForHome)
        assertFalse(embedOnly.manifest.isCatalogCapableForHome)
        assertFalse(streamOnlyRepo.manifest.isCatalogCapableForHome)
        assertFalse(disabledProviderRepo.manifest.isCatalogCapableForHome)
        assertTrue(catalogRepo.manifest.isCatalogCapableForHome)
    }

    @Test
    fun `disabling an addon excludes it effectively and re-enabling restores prior selection`() {
        val saved = setOf("rest_a", "stremio_cat", AddonHubConfig.TRAKT_MOVIES_TV_CATALOG_ID)

        val whileDisabled = listOf(
            restDirectAddon("rest_a", enabled = false),
            stremioAddon("stremio_cat", withCatalogs = true, enabled = true),
        )
        assertEquals(
            setOf("stremio_cat", AddonHubConfig.TRAKT_MOVIES_TV_CATALOG_ID),
            AddonHubConfig.resolveEffectiveHomeSourceIds(saved, whileDisabled),
        )

        val afterReEnabled = listOf(
            restDirectAddon("rest_a", enabled = true),
            stremioAddon("stremio_cat", withCatalogs = true, enabled = true),
        )
        assertEquals(
            saved,
            AddonHubConfig.resolveEffectiveHomeSourceIds(saved, afterReEnabled),
        )
    }

    @Test
    fun `uninstalled addon is excluded without requiring mutation of saved ids`() {
        val saved = setOf("rest_a", "uninstalled_addon")
        val installed = listOf(restDirectAddon("rest_a", enabled = true))

        assertEquals(
            setOf("rest_a"),
            AddonHubConfig.resolveEffectiveHomeSourceIds(saved, installed),
        )
    }

    @Test
    fun `migrateLegacyHomeSourceIds respects built-in mode and eligible legacy addons only`() {
        val installed = listOf(
            restDirectAddon("rest_enabled", enabled = true),
            restDirectAddon("rest_disabled", enabled = false),
            stremioAddon("stream_only", withCatalogs = false, enabled = true),
        )

        // Built-in mode wins when set
        assertEquals(
            setOf(AddonHubConfig.MDBLIST_MOVIES_TV_CATALOG_ID),
            AddonHubConfig.migrateLegacyHomeSourceIds(
                activeHomeAddonId = "rest_enabled",
                activeCatalogAddonId = "rest_enabled",
                homeCatalogMode = AddonHubConfig.MDBLIST_MOVIES_TV_CATALOG_ID,
                installedAddons = installed,
            ),
        )

        // Falls back to activeCatalogAddonId if activeHomeAddonId is disabled or stream-only
        assertEquals(
            setOf("rest_enabled"),
            AddonHubConfig.migrateLegacyHomeSourceIds(
                activeHomeAddonId = "stream_only",
                activeCatalogAddonId = "rest_enabled",
                homeCatalogMode = "",
                installedAddons = installed,
            ),
        )

        // Never migrates a disabled addon
        assertEquals(
            emptySet<String>(),
            AddonHubConfig.migrateLegacyHomeSourceIds(
                activeHomeAddonId = "rest_disabled",
                activeCatalogAddonId = "rest_disabled",
                homeCatalogMode = "",
                installedAddons = installed,
            ),
        )
    }
}
