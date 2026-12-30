package com.aperture.app.data.repository

import com.aperture.app.domain.model.HomeSection
import com.aperture.app.domain.model.MediaCategory
import com.aperture.app.domain.model.MediaItem
import java.util.Locale

/**
 * Deterministic, section-scoped media identity and deduplication helper for
 * aggregated Home discovery feeds.
 *
 * Identity priority (always scoped by media type):
 *  1. IMDb ID (`tt...`) + media type
 *  2. TMDB ID + media type (only when explicitly supplied or prefixed `tmdb:<id>`)
 *  3. TVDB ID + media type (only when explicitly supplied or prefixed `tvdb:<id>`)
 *  4. Other explicit canonical IDs (e.g., `anilist`, `mal`, `kitsu`) + media type
 *  5. Normalized title + 4-digit release year + media type
 *
 * Items without reliable identity (e.g., title-only with no canonical ID or year)
 * are never merged. Poster URLs are never used for identity.
 */
object HomeFeedDeduplicator {

    private val IMDB_REGEX = Regex("""\b(tt\d{6,10})\b""", RegexOption.IGNORE_CASE)
    private val PREFIXED_ID_REGEX = Regex("""\b(tmdb|tvdb|anilist|mal|kitsu):([A-Za-z0-9_-]+)\b""", RegexOption.IGNORE_CASE)
    private val YEAR_REGEX = Regex("""\b((?:19|20)\d{2})\b""")
    private val NON_ALNUM_REGEX = Regex("""[^a-z0-9\s]+""")
    private val MULTISPACE_REGEX = Regex("""\s+""")

    fun deduplicateSections(sections: List<HomeSection>): List<HomeSection> =
        sections.map(::deduplicateSection)

    fun deduplicateSection(section: HomeSection): HomeSection {
        if (section.items.size <= 1) return section
        val result = ArrayList<MediaItem>(section.items.size)
        val indexByKey = LinkedHashMap<String, Int>()

        for (item in section.items) {
            val keys = candidateIdentityKeys(item)
            if (keys.isEmpty()) {
                // Ambiguous item without reliable identity: keep distinct.
                result.add(withNormalizedAttribution(item))
                continue
            }
            val existingIndex = keys.firstNotNullOfOrNull { indexByKey[it] }
            if (existingIndex == null) {
                val newIndex = result.size
                val normalized = withNormalizedAttribution(item)
                result.add(normalized)
                candidateIdentityKeys(normalized).forEach { indexByKey[it] = newIndex }
            } else {
                val merged = mergeItems(result[existingIndex], item)
                result[existingIndex] = merged
                candidateIdentityKeys(merged).forEach { indexByKey[it] = existingIndex }
            }
        }
        return section.copy(items = result)
    }

    fun identityKey(item: MediaItem): String? = candidateIdentityKeys(item).firstOrNull()

    fun candidateIdentityKeys(item: MediaItem): List<String> {
        val typeKey = mediaTypeKey(item.category)
        val ids = extractCanonicalIds(item)
        val keys = ArrayList<String>(ids.size + 1)

        ids["imdb"]?.let { keys.add("imdb:$it:$typeKey") }
        ids["tmdb"]?.let { keys.add("tmdb:$it:$typeKey") }
        ids["tvdb"]?.let { keys.add("tvdb:$it:$typeKey") }

        ids.entries
            .filter { it.key != "imdb" && it.key != "tmdb" && it.key != "tvdb" }
            .sortedBy { it.key }
            .forEach { (k, v) -> keys.add("$k:$v:$typeKey") }

        val normalizedTitle = normalizeTitle(item.title)
        val year = extractReleaseYear(item)
        if (normalizedTitle.isNotEmpty() && year != null) {
            keys.add("title:$normalizedTitle:$year:$typeKey")
        }
        return keys
    }

    fun extractCanonicalIds(item: MediaItem): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        item.canonicalIds.forEach { (rawKey, rawVal) ->
            val key = rawKey.trim().lowercase(Locale.ROOT)
            val value = rawVal.trim().lowercase(Locale.ROOT)
            if (key.isNotEmpty() && value.isNotEmpty()) {
                out[key] = value
            }
        }
        if ("imdb" !in out) {
            val imdb = IMDB_REGEX.find(item.id)?.groupValues?.getOrNull(1)
                ?: IMDB_REGEX.find(item.detailPath)?.groupValues?.getOrNull(1)
            if (!imdb.isNullOrBlank()) {
                out["imdb"] = imdb.lowercase(Locale.ROOT)
            }
        }
        for (candidate in listOf(item.id, item.detailPath)) {
            if (candidate.isBlank()) continue
            for (match in PREFIXED_ID_REGEX.findAll(candidate)) {
                val key = match.groupValues[1].lowercase(Locale.ROOT)
                val value = match.groupValues[2].lowercase(Locale.ROOT)
                if (key !in out && value.isNotEmpty()) {
                    out[key] = value
                }
            }
        }
        return out
    }

    private fun mergeItems(primary: MediaItem, incoming: MediaItem): MediaItem {
        val mergedCanonicalIds = LinkedHashMap<String, String>()
        mergedCanonicalIds.putAll(extractCanonicalIds(primary))
        extractCanonicalIds(incoming).forEach { (k, v) ->
            mergedCanonicalIds.putIfAbsent(k, v)
        }

        val mergedContributors = collectContributors(primary, incoming)
        val mergedGenres = mergeGenres(primary.genres, incoming.genres)

        val originAddon = primary.originAddonId.ifBlank { incoming.originAddonId }
        val originItem = if (primary.originAddonId.isNotBlank()) {
            primary.originItemId.ifBlank { primary.id }
        } else {
            incoming.originItemId.ifBlank { incoming.id }
        }

        return primary.copy(
            detailPath = primary.detailPath.ifBlank { incoming.detailPath },
            posterUrl = primary.posterUrl.ifBlank { incoming.posterUrl },
            backdropUrl = primary.backdropUrl.ifBlank { incoming.backdropUrl },
            releaseYear = primary.releaseYear.ifBlank { incoming.releaseYear },
            releaseDate = primary.releaseDate.ifBlank { incoming.releaseDate },
            rating = primary.rating.ifBlank { incoming.rating },
            genres = mergedGenres,
            description = primary.description.ifBlank { incoming.description },
            durationSeconds = if (primary.durationSeconds > 0) primary.durationSeconds else incoming.durationSeconds,
            country = primary.country.ifBlank { incoming.country },
            cornerBadge = primary.cornerBadge.ifBlank { incoming.cornerBadge },
            hasResource = primary.hasResource || incoming.hasResource,
            contentRating = primary.contentRating.ifBlank { incoming.contentRating },
            restrictLevel = primary.restrictLevel.ifBlank { incoming.restrictLevel },
            tags = primary.tags.ifBlank { incoming.tags },
            originAddonId = originAddon,
            originItemId = originItem,
            contributingAddonIds = mergedContributors,
            canonicalIds = mergedCanonicalIds,
        )
    }

    private fun withNormalizedAttribution(item: MediaItem): MediaItem {
        val contributors = collectContributors(item)
        val ids = extractCanonicalIds(item)
        val resolvedOriginItem = if (item.originAddonId.isNotBlank()) {
            item.originItemId.ifBlank { item.id }
        } else {
            item.originItemId
        }
        return if (
            contributors == item.contributingAddonIds &&
            ids == item.canonicalIds &&
            resolvedOriginItem == item.originItemId
        ) {
            item
        } else {
            item.copy(
                originItemId = resolvedOriginItem,
                contributingAddonIds = contributors,
                canonicalIds = ids,
            )
        }
    }

    private fun collectContributors(vararg items: MediaItem): List<String> {
        val out = LinkedHashSet<String>()
        for (item in items) {
            item.originAddonId.trim().takeIf { it.isNotEmpty() }?.let(out::add)
            item.contributingAddonIds.forEach { raw ->
                raw.trim().takeIf { it.isNotEmpty() }?.let(out::add)
            }
        }
        return out.toList()
    }

    private fun mergeGenres(primary: List<String>, incoming: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        val out = ArrayList<String>()
        for (g in primary + incoming) {
            val clean = g.trim()
            if (clean.isEmpty()) continue
            val norm = clean.lowercase(Locale.ROOT)
            if (seen.add(norm)) out.add(clean)
        }
        return out
    }

    private fun mediaTypeKey(category: MediaCategory): String = when (category) {
        MediaCategory.MOVIE -> "movie"
        MediaCategory.TV_SERIES -> "tv_series"
        MediaCategory.ANIME -> "anime"
        MediaCategory.MANGA -> "manga"
        MediaCategory.NOVEL -> "novel"
        MediaCategory.SPORTS -> "sports"
        MediaCategory.ALL -> "all"
    }

    private fun normalizeTitle(raw: String): String =
        raw.trim()
            .lowercase(Locale.ROOT)
            .replace(NON_ALNUM_REGEX, " ")
            .replace(MULTISPACE_REGEX, " ")
            .trim()

    private fun extractReleaseYear(item: MediaItem): String? =
        YEAR_REGEX.find(item.releaseYear)?.groupValues?.getOrNull(1)
            ?: YEAR_REGEX.find(item.releaseDate)?.groupValues?.getOrNull(1)
}
