package com.aperture.app.data.repository

import com.aperture.app.BuildConfig
import com.aperture.app.data.addon.AddonHubConfig
import com.aperture.app.data.addon.InstalledAddon
import com.aperture.app.domain.model.ContentSafetyFilter
import com.aperture.app.domain.model.HomeFeed
import com.aperture.app.domain.model.HomeSection
import com.aperture.app.domain.model.MediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

enum class HomeSourceLoadStatus {
    LOADING,
    SUCCESS,
    EMPTY,
    FAILED,
}

data class HomeSourceStatus(
    val sourceId: String,
    val displayName: String,
    val status: HomeSourceLoadStatus,
    val message: String = "",
)

data class HomeAggregationSnapshot(
    val feed: HomeFeed,
    val sourceStatuses: List<HomeSourceStatus>,
    val isComplete: Boolean,
)

fun interface HomeSourceFetcher {
    suspend fun fetch(sourceId: String, allowNsfw: Boolean, forceRefresh: Boolean): HomeFeed
}

/**
 * Concurrently fetches, sanitizes, and merges catalog Home feeds from multiple
 * selected Home sources.
 *
 * - Bounded concurrency via [Semaphore]
 * - Per-source timeout and error isolation (one failure never cancels other sources)
 * - Proper [CancellationException] propagation
 * - Progressive emission as each source completes
 * - Deterministic section order and Phase 2 [HomeFeedDeduplicator] merging
 * - Strict [ContentSafetyFilter] and `BuildConfig.SAFE_ONLY` enforcement
 */
class HomeFeedAggregator(
    private val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
    private val perSourceTimeoutMs: Long = DEFAULT_PER_SOURCE_TIMEOUT_MS,
) {
    private data class SourceOutcome(
        val sourceId: String,
        val feed: HomeFeed,
        val status: HomeSourceLoadStatus,
        val message: String = "",
    )

    fun aggregate(
        sourceIds: Set<String>,
        sourceDisplayNames: Map<String, String> = emptyMap(),
        allowNsfw: Boolean,
        forceRefresh: Boolean = false,
        fetcher: HomeSourceFetcher,
    ): Flow<HomeAggregationSnapshot> = channelFlow {
        val orderedIds = sourceIds
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        if (orderedIds.isEmpty()) {
            send(
                HomeAggregationSnapshot(
                    feed = HomeFeed(emptyList(), emptyList()),
                    sourceStatuses = emptyList(),
                    isComplete = true,
                ),
            )
            return@channelFlow
        }

        val effectiveAllowNsfw = allowNsfw && !BuildConfig.SAFE_ONLY
        val outcomes = LinkedHashMap<String, SourceOutcome>(orderedIds.size)
        for (id in orderedIds) {
            outcomes[id] = SourceOutcome(
                sourceId = id,
                feed = HomeFeed(emptyList(), emptyList()),
                status = HomeSourceLoadStatus.LOADING,
            )
        }

        fun buildSnapshot(isComplete: Boolean): HomeAggregationSnapshot {
            val statuses = orderedIds.map { id ->
                val out = outcomes.getValue(id)
                HomeSourceStatus(
                    sourceId = id,
                    displayName = sourceDisplayNames[id].orEmpty().ifBlank { id },
                    status = out.status,
                    message = out.message,
                )
            }
            val successfulFeeds = orderedIds.mapNotNull { id ->
                val out = outcomes.getValue(id)
                if (out.status == HomeSourceLoadStatus.SUCCESS) out.feed else null
            }
            val merged = mergeFeeds(successfulFeeds, isSingleSourceRequest = orderedIds.size == 1)
            return HomeAggregationSnapshot(
                feed = merged,
                sourceStatuses = statuses,
                isComplete = isComplete,
            )
        }

        // Emit initial LOADING state immediately so UI can render progress before sources finish.
        send(buildSnapshot(isComplete = false))

        val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
        val resultsChannel = Channel<SourceOutcome>(capacity = orderedIds.size)

        for (sourceId in orderedIds) {
            launch {
                val outcome = semaphore.withPermit {
                    fetchOneSource(
                        sourceId = sourceId,
                        allowNsfw = effectiveAllowNsfw,
                        forceRefresh = forceRefresh,
                        fetcher = fetcher,
                    )
                }
                resultsChannel.send(outcome)
            }
        }

        repeat(orderedIds.size) { completedIndex ->
            val outcome = resultsChannel.receive()
            outcomes[outcome.sourceId] = outcome
            val isComplete = completedIndex == orderedIds.lastIndex
            send(buildSnapshot(isComplete = isComplete))
        }
        resultsChannel.close()
    }

    private suspend fun fetchOneSource(
        sourceId: String,
        allowNsfw: Boolean,
        forceRefresh: Boolean,
        fetcher: HomeSourceFetcher,
    ): SourceOutcome {
        return try {
            val fetched = withTimeoutOrNull(perSourceTimeoutMs) {
                fetcher.fetch(sourceId, allowNsfw, forceRefresh)
            } ?: return SourceOutcome(
                sourceId = sourceId,
                feed = HomeFeed(emptyList(), emptyList()),
                status = HomeSourceLoadStatus.FAILED,
                message = "Source timed out.",
            )

            val attributed = sanitizeAndAttribute(
                sourceId = sourceId,
                feed = fetched,
                allowNsfw = allowNsfw,
            )
            val hasContent = attributed.featuredBanners.isNotEmpty() ||
                attributed.sections.any { it.items.isNotEmpty() }
            SourceOutcome(
                sourceId = sourceId,
                feed = attributed,
                status = if (hasContent) HomeSourceLoadStatus.SUCCESS else HomeSourceLoadStatus.EMPTY,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            SourceOutcome(
                sourceId = sourceId,
                feed = HomeFeed(emptyList(), emptyList()),
                status = HomeSourceLoadStatus.FAILED,
                message = "Unable to load this source.",
            )
        }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENCY = 4
        const val DEFAULT_PER_SOURCE_TIMEOUT_MS = 12_000L
        private const val MAX_MERGED_BANNERS = 10

        fun resolveEligibleSourceIds(
            savedHomeSourceIds: Set<String>,
            installedAddons: List<InstalledAddon>,
        ): Set<String> = AddonHubConfig.resolveEffectiveHomeSourceIds(savedHomeSourceIds, installedAddons)

        internal fun sanitizeAndAttribute(
            sourceId: String,
            feed: HomeFeed,
            allowNsfw: Boolean,
        ): HomeFeed {
            val banners = feed.featuredBanners
                .filter { allowNsfw || ContentSafetyFilter.isSafe(it) }
                .map { attributeItem(sourceId, it) }

            val sections = feed.sections.mapNotNull { sec ->
                if (!allowNsfw && ContentSafetyFilter.isNsfwText(sec.title)) {
                    return@mapNotNull null
                }
                val safeItems = sec.items
                    .filter { allowNsfw || ContentSafetyFilter.isSafe(it) }
                    .map { attributeItem(sourceId, it) }
                if (safeItems.isEmpty()) null else sec.copy(items = safeItems)
            }
            return feed.copy(featuredBanners = banners, sections = sections)
        }

        internal fun mergeFeeds(
            orderedFeeds: List<HomeFeed>,
            isSingleSourceRequest: Boolean,
        ): HomeFeed {
            if (orderedFeeds.isEmpty()) return HomeFeed(emptyList(), emptyList())
            if (isSingleSourceRequest && orderedFeeds.size == 1) {
                return orderedFeeds.first()
            }

            val rawBanners = orderedFeeds.flatMap { it.featuredBanners }
            val mergedBanners = if (rawBanners.isEmpty()) {
                emptyList()
            } else {
                HomeFeedDeduplicator.deduplicateSection(
                    HomeSection(title = "__featured_banners__", items = rawBanners),
                ).items.take(MAX_MERGED_BANNERS)
            }

            val grouped = LinkedHashMap<String, HomeSection>()
            for (feed in orderedFeeds) {
                for (section in feed.sections) {
                    if (section.items.isEmpty()) continue
                    val normTitle = normalizeSectionTitle(section.title)
                    val existing = grouped[normTitle]
                    if (existing == null) {
                        grouped[normTitle] = section
                    } else {
                        grouped[normTitle] = existing.copy(
                            items = existing.items + section.items,
                            styleTemplate = existing.styleTemplate ?: section.styleTemplate,
                        )
                    }
                }
            }

            val mergedSections = HomeFeedDeduplicator.deduplicateSections(grouped.values.toList())
            val trendingTitle = orderedFeeds.firstNotNullOfOrNull { it.trendingTitle.takeIf(String::isNotBlank) }.orEmpty()
            return HomeFeed(
                featuredBanners = mergedBanners,
                sections = mergedSections,
                trendingTitle = trendingTitle,
            )
        }

        private fun attributeItem(sourceId: String, item: MediaItem): MediaItem {
            val resolvedOriginAddon = item.originAddonId.ifBlank { sourceId }
            val resolvedOriginItem = item.originItemId.ifBlank { item.id }
            val contributors = buildList {
                if (resolvedOriginAddon.isNotBlank()) add(resolvedOriginAddon)
                item.contributingAddonIds.forEach { id ->
                    val clean = id.trim()
                    if (clean.isNotEmpty() && clean !in this) add(clean)
                }
            }
            return item.copy(
                originAddonId = resolvedOriginAddon,
                originItemId = resolvedOriginItem,
                contributingAddonIds = contributors,
            )
        }

        private fun normalizeSectionTitle(title: String): String =
            title.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
    }
}
