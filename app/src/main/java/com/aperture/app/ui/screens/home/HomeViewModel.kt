package com.aperture.app.ui.screens.home

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aperture.app.data.addon.AddonContentCategory
import com.aperture.app.data.addon.AddonHubConfig
import com.aperture.app.data.addon.AddonRepository
import com.aperture.app.data.addon.AniListMediaType
import com.aperture.app.data.addon.AniListMetadataClient
import com.aperture.app.data.addon.InstalledAddon
import com.aperture.app.data.addon.NuvioJsRunner
import com.aperture.app.data.addon.StremioHttpClient
import com.aperture.app.data.addon.TvAddonTransferServer
import com.aperture.app.data.addon.TvTransferState
import com.aperture.app.data.addon.supportedCategories
import com.aperture.app.data.extension.NativeExtensionManager
import com.aperture.app.data.local.LibraryItemEntity
import com.aperture.app.data.local.WatchProgressEntity
import com.aperture.app.data.preferences.AddonWatchAttribution
import com.aperture.app.data.preferences.AddonWatchHistoryRepository
import com.aperture.app.data.preferences.HiddenCategoriesRepository
import com.aperture.app.data.preferences.UserPreferencesRepository
import com.aperture.app.data.remote.MediaApiConfig
import com.aperture.app.data.repository.HomeFeedAggregator
import com.aperture.app.data.repository.HomeSourceLoadStatus
import com.aperture.app.data.repository.HomeSourceStatus
import com.aperture.app.data.repository.LibraryRepository
import com.aperture.app.data.repository.MediaRepository
import com.aperture.app.data.tracker.MdblistClient
import com.aperture.app.data.tracker.SimklClient
import com.aperture.app.data.tracker.TraktClient
import com.aperture.app.domain.model.ContentSafetyFilter
import com.aperture.app.domain.model.HomeFeed
import com.aperture.app.domain.model.HomeSection
import com.aperture.app.domain.model.LocalGenreCatalog
import com.aperture.app.domain.model.MediaCategory
import com.aperture.app.domain.model.MediaItem
import com.aperture.app.ui.navigation.AppLifecycleCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class HomeUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val feed: HomeFeed? = null,
    val error: String? = null,
    val selectedFilter: String = "All",
    val isLoadingFilter: Boolean = false,
    val filteredItems: List<MediaItem> = emptyList(),
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val mediaRepository: MediaRepository,
    private val libraryRepository: LibraryRepository,
    private val preferencesRepository: UserPreferencesRepository,
    private val hiddenCategoriesRepository: HiddenCategoriesRepository,
    private val addonWatchHistoryRepository: AddonWatchHistoryRepository,
    private val appLifecycleCoordinator: AppLifecycleCoordinator,
    private val addonRepository: AddonRepository,
    private val tvAddonTransferServer: TvAddonTransferServer,
    private val stremioHttpClient: StremioHttpClient,
    private val aniListMetadataClient: AniListMetadataClient,
    private val mdblistClient: MdblistClient,
    private val traktClient: TraktClient,
    private val simklClient: SimklClient,
    private val nativeExtensionManager: NativeExtensionManager,
    private val nuvioJsRunner: NuvioJsRunner,
) : ViewModel() {

    private val homeFeedAggregator = HomeFeedAggregator()

    private val _homeSourceStatuses = MutableStateFlow<List<HomeSourceStatus>>(emptyList())
    val homeSourceStatuses: StateFlow<List<HomeSourceStatus>> = _homeSourceStatuses.asStateFlow()

    val tvTransferState: StateFlow<TvTransferState> = tvAddonTransferServer.state

    fun startQrTransferServer() {
        tvAddonTransferServer.start()
    }

    fun stopQrTransferServer() {
        tvAddonTransferServer.stop()
    }

    fun approvePendingNativeTransfers() {
        tvAddonTransferServer.approvePendingNativeTransfers()
    }

    fun skipPendingNativeTransfers() {
        tvAddonTransferServer.skipPendingNativeTransfers()
    }

    val hiddenCategories: StateFlow<List<String>> = hiddenCategoriesRepository.hiddenCategories
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val hiddenCategoryKeys: StateFlow<Set<String>> = hiddenCategoriesRepository.hiddenCategoryKeys
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    val installedAddons: StateFlow<List<InstalledAddon>> = addonRepository.addons
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val addonAttributions: StateFlow<Map<String, AddonWatchAttribution>> =
        addonWatchHistoryRepository.attributions
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val _hasLoadedAddons = MutableStateFlow(false)
    val hasLoadedAddons: StateFlow<Boolean> = _hasLoadedAddons.asStateFlow()

    val activeCatalogAddon: StateFlow<InstalledAddon?> = combine(
        addonRepository.addons,
        addonRepository.activeCatalogAddonId,
    ) { list, activeId ->
        val enabledDirect = list.filter { it.isEnabled && it.manifest.isDirectRestCatalog }
        AddonHubConfig.selectPreferredDirectCatalogAddon(enabledDirect, activeId)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val activeHomeAddon: StateFlow<InstalledAddon?> = combine(
        addonRepository.addons,
        addonRepository.activeCatalogAddonId,
        addonRepository.activeHomeAddonId,
    ) { list, catalogId, homeId ->
        val enabled = list.filter { it.isEnabled }
        AddonHubConfig.selectPreferredAddon(
            enabled = enabled,
            activeHomeAddonId = homeId,
            activeCatalogAddonId = catalogId,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val homeCatalogMode: StateFlow<String> = combine(
        preferencesRepository.preferences.map { it.homeCatalogMode },
        addonRepository.addons,
    ) { mode, addons -> AddonHubConfig.effectiveCatalogMode(mode, addons) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** Phase 1 persisted Home feed source IDs (independent of InstalledAddon.isEnabled). */
    val savedHomeFeedSourceIds: StateFlow<Set<String>> = addonRepository.homeFeedSourceIds
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Effective eligible Home sources (intersected with enabled catalog-capable addons & built-ins). */
    val effectiveHomeSourceIds: StateFlow<Set<String>> = combine(
        addonRepository.homeFeedSourceIdsState,
        addonRepository.addons,
        addonRepository.activeHomeAddonId,
        addonRepository.activeCatalogAddonId,
        homeCatalogMode,
    ) { savedState, addons, activeHomeId, activeCatalogId, mode ->
        if (savedState == null) {
            AddonHubConfig.migrateLegacyHomeSourceIds(
                activeHomeAddonId = activeHomeId,
                activeCatalogAddonId = activeCatalogId,
                homeCatalogMode = mode,
                installedAddons = addons,
            )
        } else {
            HomeFeedAggregator.resolveEligibleSourceIds(savedState, addons)
        }
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    fun setHomeFeedSourceIds(ids: Set<String>) {
        viewModelScope.launch {
            addonRepository.setHomeFeedSourceIds(ids)
        }
    }

    fun toggleHomeFeedSource(sourceId: String, selected: Boolean) {
        viewModelScope.launch {
            addonRepository.toggleHomeFeedSource(sourceId, selected)
        }
    }

    fun selectHomeCatalogMode(mode: String) {
        viewModelScope.launch {
            preferencesRepository.updateHomeCatalogMode(mode.trim())
        }
    }

    fun selectActiveCatalogAddon(addonId: String) {
        viewModelScope.launch {
            val target = installedAddons.value.firstOrNull { it.manifest.id == addonId } ?: return@launch
            if (!target.isEnabled) {
                addonRepository.setAddonEnabled(addonId, true)
            }
            if (target.manifest.isDirectRestCatalog) {
                addonRepository.setActiveCatalogAddonId(addonId)
            }
            addonRepository.setActiveHomeAddonId(addonId)
            preferencesRepository.updateHomeCatalogMode("")
        }
    }

    fun selectActiveHomeAddon(addonId: String) {
        viewModelScope.launch {
            val target = installedAddons.value.firstOrNull { it.manifest.id == addonId } ?: return@launch
            if (!target.isEnabled) {
                addonRepository.setAddonEnabled(addonId, true)
            }
            addonRepository.setActiveHomeAddonId(addonId)
            if (target.manifest.isDirectRestCatalog) {
                addonRepository.setActiveCatalogAddonId(addonId)
            }
            preferencesRepository.updateHomeCatalogMode("")
        }
    }

    fun enableAddon(addonId: String) {
        viewModelScope.launch {
            addonRepository.setAddonEnabled(addonId, true)
        }
    }

    fun setAddonEnabled(addonId: String, enabled: Boolean) {
        viewModelScope.launch {
            addonRepository.setAddonEnabled(addonId, enabled)
        }
    }

    fun setProviderEnabled(addonId: String, providerId: String, enabled: Boolean) {
        viewModelScope.launch {
            addonRepository.setProviderEnabled(addonId, providerId, enabled)
        }
    }

    fun setAllProvidersEnabled(addonId: String, enabled: Boolean) {
        viewModelScope.launch {
            addonRepository.setAllProvidersEnabled(addonId, enabled)
        }
    }

    fun installAddonFromUrl(
        url: String,
        ecosystemHint: String = "",
        onResult: (Result<InstalledAddon>) -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = addonRepository.installFromUrl(url, ecosystemHint = ecosystemHint)
            result.onSuccess { installed ->
                addonRepository.setActiveHomeAddonId(installed.manifest.id)
                if (installed.manifest.isDirectRestCatalog) {
                    addonRepository.setActiveCatalogAddonId(installed.manifest.id)
                }
                preferencesRepository.updateHomeCatalogMode("")
            }
            onResult(result)
        }
    }

    fun installAddonFromJson(
        rawJson: String,
        ecosystemHint: String = "",
        onResult: (Result<InstalledAddon>) -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = addonRepository.installFromJson(rawJson, ecosystemHint = ecosystemHint)
            result.onSuccess { installed ->
                addonRepository.setActiveHomeAddonId(installed.manifest.id)
                if (installed.manifest.isDirectRestCatalog) {
                    addonRepository.setActiveCatalogAddonId(installed.manifest.id)
                }
                preferencesRepository.updateHomeCatalogMode("")
            }
            onResult(result)
        }
    }

    fun installAddonFromUri(
        uri: Uri,
        ecosystemHint: String = "",
        onResult: (Result<InstalledAddon>) -> Unit = {},
    ) {
        viewModelScope.launch {
            val result = addonRepository.installFromUri(uri, ecosystemHint = ecosystemHint)
            result.onSuccess { installed ->
                addonRepository.setActiveHomeAddonId(installed.manifest.id)
                if (installed.manifest.isDirectRestCatalog) {
                    addonRepository.setActiveCatalogAddonId(installed.manifest.id)
                }
                preferencesRepository.updateHomeCatalogMode("")
            }
            onResult(result)
        }
    }

    private val feedStates = mutableMapOf<MediaApiConfig.TabId, MutableStateFlow<HomeUiState>>()
    private val filterCache = mutableMapOf<Pair<MediaApiConfig.TabId, String>, List<MediaItem>>()
    private val tabLoadJobs = mutableMapOf<MediaApiConfig.TabId, Job>()
    private val lastRefreshTriggerAtMs = mutableMapOf<MediaApiConfig.TabId, Long>()

    private val allowNsfwFlow = preferencesRepository.preferences
        .map { it.allowNsfwContent }
        .distinctUntilChanged()

    @Volatile
    private var currentAllowNsfw: Boolean = false

    init {
        viewModelScope.launch {
            allowNsfwFlow.collect { allowed ->
                currentAllowNsfw = allowed
            }
        }
        viewModelScope.launch {
            hiddenCategoriesRepository.hiddenCategoryKeys.drop(1).collect { hiddenKeys ->
                feedStates.values.forEach { stateFlow ->
                    val cur = stateFlow.value
                    val curFeed = cur.feed ?: return@forEach
                    val filtered = curFeed.sections.filterNot {
                        HiddenCategoriesRepository.normalize(it.title) in hiddenKeys
                    }
                    if (filtered.size != curFeed.sections.size) {
                        stateFlow.value = cur.copy(feed = curFeed.copy(sections = filtered))
                    }
                }
            }
        }
        viewModelScope.launch {
            allowNsfwFlow.drop(1).collect { allowed ->
                filterCache.clear()
                if (!allowed) {
                    feedStates.values.forEach { stateFlow ->
                        val cur = stateFlow.value
                        val sanitizedFeed = cur.feed?.let { feed ->
                            feed.copy(
                                featuredBanners = feed.featuredBanners.filter { ContentSafetyFilter.isSafe(it) },
                                sections = feed.sections.mapNotNull { sec ->
                                    if (ContentSafetyFilter.isNsfwText(sec.title)) return@mapNotNull null
                                    val safeItems = sec.items.filter { ContentSafetyFilter.isSafe(it) }
                                    if (safeItems.isEmpty()) null else sec.copy(items = safeItems)
                                },
                            )
                        }
                        stateFlow.value = cur.copy(
                            feed = sanitizedFeed,
                            filteredItems = cur.filteredItems.filter { ContentSafetyFilter.isSafe(it) },
                        )
                    }
                }
                feedStates.keys.toList().forEach { tabId ->
                    loadTab(tabId, forceRefresh = true)
                }
            }
        }
        viewModelScope.launch {
            addonRepository.addons.collect {
                _hasLoadedAddons.value = true
            }
        }
        viewModelScope.launch {
            val savedMode = runCatching { preferencesRepository.preferences.first().homeCatalogMode }.getOrDefault("")
            addonRepository.migrateLegacyHomeFeedSourceIdsIfUnset(savedMode)
        }
        viewModelScope.launch {
            effectiveHomeSourceIds
                .drop(1)
                .collect { nextSourceIds ->
                    mediaRepository.clearApiCache()
                    filterCache.clear()
                    if (nextSourceIds.isEmpty()) {
                        tabLoadJobs.values.forEach { it.cancel() }
                        _homeSourceStatuses.value = emptyList()
                        feedStates.values.forEach { stateFlow ->
                            stateFlow.value = stateFlow.value.copy(
                                feed = null,
                                filteredItems = emptyList(),
                                isLoading = false,
                                isRefreshing = false,
                                isLoadingFilter = false,
                                error = null,
                            )
                        }
                    } else {
                        feedStates.keys.toList().forEach { tabId ->
                            loadTab(tabId, forceRefresh = true)
                        }
                    }
                }
        }
        viewModelScope.launch {
            combine(addonRepository.addons, addonRepository.activeCatalogAddonId) { list, activeId ->
                val enabledDirect = list.filter { it.isEnabled && it.manifest.isDirectRestCatalog }
                val activeAddon = enabledDirect.firstOrNull { it.manifest.id == activeId } ?: enabledDirect.firstOrNull()
                val direct = activeAddon?.manifest
                if (direct == null) {
                    ""
                } else {
                    buildString {
                        append(direct.id).append('|')
                        append(direct.version).append('|')
                        append(activeAddon.lastRefreshedAtMs).append('|')
                        append(direct.baseUrl).append('|')
                        append(direct.endpoints.searchPath).append('|')
                        append(direct.endpoints.detailPath).append('|')
                        append(direct.endpoints.homePath).append('|')
                        append(direct.endpoints.trendingPath).append('|')
                        append(direct.endpoints.popularPath).append('|')
                        append(direct.endpoints.latestPath).append('|')
                        append(direct.endpoints.streamPath).append('|')
                        append(direct.endpoints.embedPageTemplate).append('|')
                        append(direct.allowedEmbedHosts.joinToString(","))
                    }
                }
            }
                .distinctUntilChanged()
                .drop(1)
                .collect { activeSignature ->
                    mediaRepository.clearApiCache()
                    filterCache.clear()
                    if (activeSignature.isEmpty()) {
                        feedStates.values.forEach { stateFlow ->
                            stateFlow.value = stateFlow.value.copy(
                                feed = null,
                                filteredItems = emptyList(),
                                isLoading = false,
                                isRefreshing = false,
                                isLoadingFilter = false,
                                error = null,
                            )
                        }
                    } else {
                        feedStates.values.forEach { stateFlow ->
                            stateFlow.value = stateFlow.value.copy(
                                feed = null,
                                filteredItems = emptyList(),
                                isLoading = true,
                                error = null,
                            )
                        }
                        feedStates.keys.toList().forEach { tabId ->
                            loadTab(tabId, forceRefresh = true)
                        }
                    }
                }
        }
        viewModelScope.launch {
            appLifecycleCoordinator.reopenEvents.collect {
                val now = System.currentTimeMillis()
                val last = lastRefreshTriggerAtMs[MediaApiConfig.TabId.ALL] ?: 0L
                val activeJob = tabLoadJobs[MediaApiConfig.TabId.ALL]
                if (now - last >= 1500L || activeJob?.isActive != true) {
                    loadTab(MediaApiConfig.TabId.ALL, forceRefresh = true)
                }
            }
        }
        stateForTab(MediaApiConfig.TabId.ALL)
    }

    val continueWatching: StateFlow<List<WatchProgressEntity>> =
        combine(
            libraryRepository.observeContinueWatching(),
            addonWatchHistoryRepository.attributions,
            activeCatalogAddon,
            allowNsfwFlow,
        ) { list, attributions, activeAddon, allowNsfw ->
            val targetId = activeAddon?.manifest?.id.orEmpty()
            val addonScoped = list.filter { entry ->
                AddonWatchHistoryRepository.belongsToAddon(
                    entry = entry,
                    targetAddonId = targetId,
                    isDirectRestCatalog = true,
                    attributions = attributions,
                )
            }
            if (allowNsfw) addonScoped else addonScoped.filter { ContentSafetyFilter.isSafeMetadata(it.title, it.detailPath) }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val recentlyWatched: StateFlow<List<MediaItem>> =
        combine(
            libraryRepository.observeHistory(),
            addonWatchHistoryRepository.attributions,
            activeCatalogAddon,
            allowNsfwFlow,
        ) { list, attributions, activeAddon, allowNsfw ->
            val targetId = activeAddon?.manifest?.id.orEmpty()
            list.filter { entry ->
                AddonWatchHistoryRepository.belongsToAddon(
                    entry = entry,
                    targetAddonId = targetId,
                    isDirectRestCatalog = true,
                    attributions = attributions,
                )
            }.distinctBy { it.subjectId }.take(15).map { entry ->
                MediaItem(
                    id = entry.subjectId,
                    detailPath = entry.detailPath,
                    title = entry.title,
                    posterUrl = entry.posterUrl,
                    backdropUrl = entry.backdropUrl,
                    category = MediaCategory.fromSubjectType(entry.categoryValue),
                )
            }.let { items ->
                if (allowNsfw) items else items.filter { ContentSafetyFilter.isSafe(it) }
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val watchlistItems: StateFlow<List<MediaItem>> =
        combine(libraryRepository.observeWatchlist(), allowNsfwFlow) { list, allowNsfw ->
            list.map { it.toMediaItem() }.let { items ->
                if (allowNsfw) items else items.filter { ContentSafetyFilter.isSafe(it) }
            }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun filterChipsForTab(tabId: MediaApiConfig.TabId): List<String> =
        LocalGenreCatalog.filterChipsForTab(tabId)

    fun stateForTab(tabId: MediaApiConfig.TabId): StateFlow<HomeUiState> {
        val flow = feedStates.getOrPut(tabId) {
            MutableStateFlow(HomeUiState(isLoading = true)).also {
                loadTab(tabId, forceRefresh = true)
            }
        }
        return flow.asStateFlow()
    }

    fun loadTab(tabId: MediaApiConfig.TabId, forceRefresh: Boolean = false) {
        val flow = feedStates.getOrPut(tabId) { MutableStateFlow(HomeUiState()) }
        if (forceRefresh) {
            lastRefreshTriggerAtMs[tabId] = System.currentTimeMillis()
        }
        tabLoadJobs[tabId]?.cancel()
        tabLoadJobs[tabId] = viewModelScope.launch {
            if (forceRefresh) {
                filterCache.keys.removeAll { it.first == tabId }
                if (flow.value.feed != null) {
                    flow.value = flow.value.copy(isRefreshing = true, error = null)
                } else {
                    flow.value = flow.value.copy(isLoading = true, isRefreshing = true, error = null)
                }
            } else if (flow.value.feed == null) {
                flow.value = flow.value.copy(isLoading = true, error = null)
            }

            val selectedIds = effectiveHomeSourceIds.value
            val installed = installedAddons.value
            val singleRestOnly = selectedIds.size == 1 &&
                installed.any { it.isEnabled && it.manifest.id == selectedIds.first() && it.manifest.isDirectRestCatalog }

            if (selectedIds.size > 1 || (selectedIds.size == 1 && !singleRestOnly)) {
                val displayNames = selectedIds.associateWith { id ->
                    when (id) {
                        AddonHubConfig.ANILIST_ANIME_CATALOG_ID -> "AniList Anime"
                        AddonHubConfig.ANILIST_MANGA_CATALOG_ID -> "AniList Manga"
                        AddonHubConfig.MDBLIST_MOVIES_TV_CATALOG_ID -> "MDBList"
                        AddonHubConfig.TRAKT_MOVIES_TV_CATALOG_ID -> "Trakt"
                        AddonHubConfig.SIMKL_MOVIES_TV_CATALOG_ID -> "SIMKL"
                        else -> installed.firstOrNull { it.manifest.id == id }
                            ?.let { AddonHubConfig.displayNameFor(it.manifest) }
                            ?: id
                    }
                }
                homeFeedAggregator.aggregate(
                    sourceIds = selectedIds,
                    sourceDisplayNames = displayNames,
                    allowNsfw = currentAllowNsfw,
                    forceRefresh = forceRefresh,
                    fetcher = { sourceId, allowNsfw, refresh ->
                        fetchHomeSourceFeed(
                            sourceId = sourceId,
                            tabId = tabId,
                            allowNsfw = allowNsfw,
                            forceRefresh = refresh,
                            installed = installed,
                        )
                    },
                ).collect { snapshot ->
                    _homeSourceStatuses.value = snapshot.sourceStatuses
                    val hiddenKeys = hiddenCategoryKeys.value
                    val visibleFeed = if (hiddenKeys.isEmpty()) {
                        snapshot.feed
                    } else {
                        snapshot.feed.copy(
                            sections = snapshot.feed.sections.filterNot {
                                HiddenCategoriesRepository.normalize(it.title) in hiddenKeys
                            },
                        )
                    }
                    val hasContent = visibleFeed.featuredBanners.isNotEmpty() ||
                        visibleFeed.sections.any { it.items.isNotEmpty() }
                    val allFailed = snapshot.isComplete &&
                        snapshot.sourceStatuses.isNotEmpty() &&
                        snapshot.sourceStatuses.all { it.status == HomeSourceLoadStatus.FAILED }
                    val currentFilter = flow.value.selectedFilter
                    flow.value = flow.value.copy(
                        isLoading = !snapshot.isComplete && !hasContent,
                        isRefreshing = !snapshot.isComplete && hasContent,
                        feed = if (hasContent || !snapshot.isComplete) visibleFeed else null,
                        error = if (allFailed) "Unable to load selected Home sources." else null,
                    )
                    if (snapshot.isComplete && currentFilter != "All" && hasContent) {
                        selectFilter(tabId, currentFilter, forceReload = forceRefresh)
                    }
                }
                return@launch
            }

            if (selectedIds.isEmpty()) {
                _homeSourceStatuses.value = emptyList()
                flow.value = flow.value.copy(
                    isLoading = false,
                    isRefreshing = false,
                    feed = null,
                    error = null,
                )
                return@launch
            }

            mediaRepository.observeHomeFeed(tabId, forceRefresh = forceRefresh).collect { result ->
                result
                    .onSuccess { feed ->
                        val hiddenKeys = hiddenCategoryKeys.value
                        val visibleFeed = if (hiddenKeys.isEmpty()) {
                            feed
                        } else {
                            feed.copy(
                                sections = feed.sections.filterNot {
                                    HiddenCategoriesRepository.normalize(it.title) in hiddenKeys
                                },
                            )
                        }
                        val currentFilter = flow.value.selectedFilter
                        flow.value = flow.value.copy(
                            isLoading = false,
                            feed = visibleFeed,
                            error = null,
                        )
                        if (currentFilter != "All") {
                            selectFilter(tabId, currentFilter, forceReload = forceRefresh)
                        }
                    }
                    .onFailure { err ->
                        flow.value = flow.value.copy(
                            isLoading = false,
                            isRefreshing = false,
                            error = err.message ?: "Network error",
                        )
                    }
            }
            flow.value = flow.value.copy(
                isLoading = false,
                isRefreshing = false,
            )
        }
    }

    fun removeContinueWatchingItem(
        entry: WatchProgressEntity,
        onRemoved: (WatchProgressEntity) -> Unit = {},
    ) {
        viewModelScope.launch {
            libraryRepository.removeProgressEntry(entry.key)
            onRemoved(entry)
        }
    }

    fun removeRecentlyWatchedItem(
        item: MediaItem,
        onRemoved: (List<WatchProgressEntity>) -> Unit = {},
    ) {
        viewModelScope.launch {
            val removed = libraryRepository.removeRecentlyWatched(item.id)
            onRemoved(removed)
        }
    }

    fun restoreProgressEntries(entries: List<WatchProgressEntity>) {
        viewModelScope.launch {
            libraryRepository.restoreProgressEntries(entries)
        }
    }

    fun hideCategory(title: String) {
        viewModelScope.launch {
            hiddenCategoriesRepository.hideCategory(title)
            val norm = HiddenCategoriesRepository.normalize(title)
            feedStates.values.forEach { stateFlow ->
                val cur = stateFlow.value
                val resetFilter = HiddenCategoriesRepository.normalize(cur.selectedFilter) == norm
                val curFeed = cur.feed
                val nextFeed = curFeed?.let { f ->
                    val nextSections = f.sections.filterNot { HiddenCategoriesRepository.normalize(it.title) == norm }
                    if (nextSections.size != f.sections.size) f.copy(sections = nextSections) else f
                }
                if (resetFilter || nextFeed !== curFeed) {
                    stateFlow.value = cur.copy(
                        feed = nextFeed,
                        selectedFilter = if (resetFilter) "All" else cur.selectedFilter,
                        filteredItems = if (resetFilter) emptyList() else cur.filteredItems,
                        isLoadingFilter = if (resetFilter) false else cur.isLoadingFilter,
                    )
                }
            }
        }
    }

    fun restoreCategory(title: String) {
        viewModelScope.launch {
            hiddenCategoriesRepository.restoreCategory(title)
            mediaRepository.clearFeedCacheOnly()
            feedStates.keys.toList().forEach { tabId ->
                loadTab(tabId, forceRefresh = true)
            }
        }
    }

    fun restoreAllHiddenCategories() {
        viewModelScope.launch {
            hiddenCategoriesRepository.restoreAll()
            mediaRepository.clearFeedCacheOnly()
            feedStates.keys.toList().forEach { tabId ->
                loadTab(tabId, forceRefresh = true)
            }
        }
    }

    fun selectFilter(tabId: MediaApiConfig.TabId, filterLabel: String, forceReload: Boolean = false) {
        val flow = feedStates.getOrPut(tabId) { MutableStateFlow(HomeUiState()) }
        if (filterLabel == "All") {
            flow.value = flow.value.copy(
                selectedFilter = "All",
                isLoadingFilter = false,
                filteredItems = emptyList(),
            )
            return
        }

        val cacheKey = tabId to filterLabel
        if (!forceReload) {
            filterCache[cacheKey]?.let { cached ->
                flow.value = flow.value.copy(
                    selectedFilter = filterLabel,
                    isLoadingFilter = false,
                    filteredItems = cached,
                )
                return
            }
        }

        val allLoadedSections = buildList {
            flow.value.feed?.sections?.let { addAll(it) }
            feedStates.values.forEach { stateFlow ->
                stateFlow.value.feed?.sections?.let { addAll(it) }
            }
        }
        val localMatches = allLoadedSections
            .flatMap { sec ->
                if (sec.title.contains(filterLabel, ignoreCase = true)) {
                    sec.items
                } else {
                    sec.items.filter { item ->
                        LocalGenreCatalog.matches(item, filterLabel, sec.title)
                    }
                }
            }
            .let { items -> if (currentAllowNsfw) items else items.filter { ContentSafetyFilter.isSafe(it) } }
            .distinctBy { it.id }

        flow.value = flow.value.copy(
            selectedFilter = filterLabel,
            isLoadingFilter = localMatches.isEmpty(),
            filteredItems = localMatches,
        )

        viewModelScope.launch {
            mediaRepository.browseSpecificCategory(tabId, filterLabel)
                .onSuccess { fetched ->
                    val merged = (localMatches + fetched)
                        .let { items -> if (currentAllowNsfw) items else items.filter { ContentSafetyFilter.isSafe(it) } }
                        .distinctBy { it.id }
                    if (merged.isNotEmpty()) {
                        filterCache[cacheKey] = merged
                    }
                    if (flow.value.selectedFilter == filterLabel) {
                        flow.value = flow.value.copy(
                            isLoadingFilter = false,
                            filteredItems = merged,
                        )
                    }
                }
                .onFailure {
                    if (flow.value.selectedFilter == filterLabel) {
                        flow.value = flow.value.copy(isLoadingFilter = false)
                    }
                }
        }
    }

    private suspend fun fetchHomeSourceFeed(
        sourceId: String,
        tabId: MediaApiConfig.TabId,
        allowNsfw: Boolean,
        forceRefresh: Boolean,
        installed: List<InstalledAddon>,
    ): HomeFeed {
        return when (sourceId) {
            AddonHubConfig.ANILIST_ANIME_CATALOG_ID -> {
                val ani = aniListMetadataClient.fetchHomeFeed(
                    mediaType = AniListMediaType.ANIME,
                    allowNsfwContent = allowNsfw,
                )
                HomeFeed(featuredBanners = ani.banners, sections = ani.sections)
            }
            AddonHubConfig.ANILIST_MANGA_CATALOG_ID -> {
                val ani = aniListMetadataClient.fetchHomeFeed(
                    mediaType = AniListMediaType.MANGA,
                    allowNsfwContent = allowNsfw,
                )
                HomeFeed(featuredBanners = ani.banners, sections = ani.sections)
            }
            AddonHubConfig.MDBLIST_MOVIES_TV_CATALOG_ID -> {
                val (banners, sections) = mdblistClient.fetchHomeFeed().getOrThrow()
                HomeFeed(featuredBanners = banners, sections = sections)
            }
            AddonHubConfig.TRAKT_MOVIES_TV_CATALOG_ID -> {
                val (banners, sections) = traktClient.fetchHomeFeed().getOrThrow()
                HomeFeed(featuredBanners = banners, sections = sections)
            }
            AddonHubConfig.SIMKL_MOVIES_TV_CATALOG_ID -> {
                val (banners, sections) = simklClient.fetchHomeFeed().getOrThrow()
                HomeFeed(featuredBanners = banners, sections = sections)
            }
            else -> {
                val addon = installed.firstOrNull { it.isEnabled && it.manifest.id == sourceId }
                    ?: throw IllegalStateException("Source is not enabled.")
                val manifest = addon.manifest
                when {
                    manifest.isDirectRestCatalog -> {
                        var lastFeed: HomeFeed? = null
                        var lastErr: Throwable? = null
                        mediaRepository.observeHomeFeed(tabId, forceRefresh = forceRefresh).collect { res ->
                            res.onSuccess { lastFeed = it }.onFailure { lastErr = it }
                        }
                        lastFeed ?: throw (lastErr ?: IllegalStateException("Empty REST catalog."))
                    }
                    manifest.isStremioHttp -> {
                        val (banners, sections) = stremioHttpClient.fetchHomeFeed(
                            manifest = manifest,
                            allowNsfwContent = allowNsfw,
                            allowedCategories = manifest.supportedCategories(),
                        )
                        HomeFeed(featuredBanners = banners, sections = sections)
                    }
                    manifest.isProviderRepo -> {
                        val enabledProviders = manifest.providers.filter { it.isEnabled && it.isCatalogCapableForHome }
                        val sections = mutableListOf<HomeSection>()
                        for (prov in enabledProviders) {
                            if (prov.format.equals("cs3", ignoreCase = true) &&
                                nativeExtensionManager.hasExecutableExtension(manifest.id, prov.id)
                            ) {
                                val cs3Sections = nativeExtensionManager.getHomePage(manifest.id, prov.id)
                                    .getOrDefault(emptyList())
                                    .mapNotNull { sec ->
                                        val items = sec.items.map { native ->
                                            MediaItem(
                                                id = native.url.ifBlank { native.title },
                                                detailPath = native.url,
                                                title = native.title,
                                                posterUrl = native.posterUrl,
                                                releaseYear = native.year?.toString().orEmpty(),
                                                rating = native.rating.orEmpty(),
                                                category = when (native.type.lowercase()) {
                                                    "tvseries", "series", "tv" -> MediaCategory.TV_SERIES
                                                    "anime" -> MediaCategory.ANIME
                                                    else -> MediaCategory.MOVIE
                                                },
                                                originAddonId = manifest.id,
                                                originItemId = native.url.ifBlank { native.title },
                                            )
                                        }
                                        if (items.isEmpty()) null else HomeSection(sec.name, items)
                                    }
                                sections.addAll(cs3Sections)
                            } else if (prov.format.equals("js", ignoreCase = true)) {
                                val jsSections = nuvioJsRunner.fetchJsHomeSections(manifest, prov)
                                    .getOrDefault(emptyList())
                                    .mapNotNull { sec ->
                                        val items = sec.items.map { js ->
                                            MediaItem(
                                                id = js.id,
                                                detailPath = js.url.ifBlank { js.id },
                                                title = js.title,
                                                posterUrl = js.cover,
                                                description = js.description,
                                                category = when (js.type.lowercase()) {
                                                    "tv", "series" -> MediaCategory.TV_SERIES
                                                    "anime" -> MediaCategory.ANIME
                                                    "manga" -> MediaCategory.MANGA
                                                    "novel" -> MediaCategory.NOVEL
                                                    else -> MediaCategory.MOVIE
                                                },
                                                originAddonId = manifest.id,
                                                originItemId = js.id,
                                            )
                                        }
                                        if (items.isEmpty()) null else HomeSection(sec.title, items)
                                    }
                                sections.addAll(jsSections)
                            }
                        }
                        val banners = sections.flatMap { it.items }
                            .distinctBy { it.id }
                            .filter { it.backdropUrl.isNotBlank() || it.posterUrl.isNotBlank() }
                            .take(5)
                        HomeFeed(featuredBanners = banners, sections = sections)
                    }
                    else -> HomeFeed(emptyList(), emptyList())
                }
            }
        }
    }

    fun resolveAddonMediaTarget(item: MediaItem): Pair<String, MediaItem>? =
        resolveHomeMediaTarget(
            item = item,
            attributions = addonAttributions.value,
            installedAddons = installedAddons.value,
        )

    fun resolveAddonProgressTarget(entry: WatchProgressEntity): Pair<String, MediaItem>? {
        val attrs = addonAttributions.value
        val addons = installedAddons.value
        val (addonId, sourceId) = AddonWatchHistoryRepository.resolveAddonTarget(
            subjectId = entry.subjectId,
            detailPath = entry.detailPath,
            attributions = attrs,
            installedAddons = addons,
        ) ?: return null
        val resolvedDetailPath = attrs[entry.subjectId]?.sourceDetailPath?.takeIf { it.isNotBlank() }
            ?: entry.detailPath
        return addonId to MediaItem(
            id = sourceId,
            detailPath = resolvedDetailPath,
            title = entry.title,
            posterUrl = entry.posterUrl,
            backdropUrl = entry.backdropUrl,
            category = MediaCategory.fromSubjectType(entry.categoryValue),
        )
    }

    private fun LibraryItemEntity.toMediaItem(): MediaItem = MediaItem(
        id = subjectId,
        detailPath = detailPath,
        title = title,
        posterUrl = posterUrl,
        backdropUrl = backdropUrl,
        releaseYear = releaseYear,
        rating = rating,
        genres = genresCsv.split(",").filter { it.isNotBlank() },
        category = MediaCategory.fromSubjectType(categoryValue),
    )

    companion object {
        /**
         * Resolves click navigation for an aggregated Home item:
         *  - If `originAddonId` points to an enabled REST_DIRECT addon, returns `null` so
         *    Home routes to standard `DetailsScreen` with its valid `detailPath` slug.
         *  - If `originAddonId` points to a non-REST_DIRECT addon (Stremio, CS3, JS, etc.),
         *    routes directly to that addon's detail view with preserved `originItemId` and `detailPath`.
         *  - Otherwise falls back to existing `AddonWatchHistoryRepository` attributions.
         */
        internal fun resolveHomeMediaTarget(
            item: MediaItem,
            attributions: Map<String, AddonWatchAttribution>,
            installedAddons: List<InstalledAddon>,
        ): Pair<String, MediaItem>? {
            val originId = item.originAddonId.trim()
            if (originId.isNotEmpty() && !AddonHubConfig.isBuiltInCatalog(originId)) {
                val matchedAddon = installedAddons.firstOrNull { it.isEnabled && it.manifest.id == originId }
                if (matchedAddon != null) {
                    return if (matchedAddon.manifest.isDirectRestCatalog) {
                        null
                    } else {
                        val targetItemId = item.originItemId.ifBlank { item.id }
                        originId to item.copy(id = targetItemId, detailPath = item.detailPath)
                    }
                }
            }
            val (addonId, sourceId) = AddonWatchHistoryRepository.resolveAddonTarget(
                subjectId = item.id,
                detailPath = item.detailPath,
                attributions = attributions,
                installedAddons = installedAddons,
            ) ?: return null
            val resolvedDetailPath = attributions[item.id]?.sourceDetailPath?.takeIf { it.isNotBlank() }
                ?: item.detailPath
            return addonId to item.copy(id = sourceId, detailPath = resolvedDetailPath)
        }
    }
}
