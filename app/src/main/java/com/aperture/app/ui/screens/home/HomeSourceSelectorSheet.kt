package com.aperture.app.ui.screens.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.aperture.app.data.addon.AddonHubConfig
import com.aperture.app.data.addon.InstalledAddon
import com.aperture.app.data.repository.HomeSourceLoadStatus
import com.aperture.app.data.repository.HomeSourceStatus
import com.aperture.app.ui.components.LocalIsTv
import com.aperture.app.ui.components.PillButton
import com.aperture.app.ui.components.apertureFocusRing
import com.aperture.app.ui.components.aperturePressScale
import com.aperture.app.ui.theme.ApertureColors

internal data class HomeSelectableSource(
    val id: String,
    val title: String,
    val subtitle: String,
    val badge: String,
    val logoUrl: String = "",
    val isBuiltIn: Boolean = false,
)

internal fun buildEligibleHomeSources(installedAddons: List<InstalledAddon>): List<HomeSelectableSource> {
    val addonSources = installedAddons
        .filter { it.isEnabled && it.manifest.isCatalogCapableForHome }
        .map { addon ->
            val manifest = addon.manifest
            val eco = manifest.resolvedEcosystem.displayName
            val logo = manifest.logoUrl.ifBlank {
                manifest.providers.firstOrNull { it.logoUrl.isNotBlank() }?.logoUrl.orEmpty()
            }
            val desc = manifest.description.trim().ifBlank {
                when {
                    manifest.isDirectRestCatalog -> "Direct catalog addon"
                    manifest.isStremioHttp -> "Stremio catalog (${manifest.stremioCatalogs.size})"
                    manifest.isIptvM3u -> "Playlist / Live catalog"
                    else -> "$eco catalog addon"
                }
            }
            HomeSelectableSource(
                id = manifest.id,
                title = AddonHubConfig.displayNameFor(manifest),
                subtitle = desc,
                badge = eco,
                logoUrl = logo,
                isBuiltIn = false,
            )
        }

    val builtIns = listOf(
        HomeSelectableSource(
            id = AddonHubConfig.ANILIST_ANIME_CATALOG_ID,
            title = "AniList · Anime",
            subtitle = "Trending, popular & genre anime discovery",
            badge = "Built-in",
            isBuiltIn = true,
        ),
        HomeSelectableSource(
            id = AddonHubConfig.ANILIST_MANGA_CATALOG_ID,
            title = "AniList · Manga",
            subtitle = "Trending manga catalog & chapter metadata",
            badge = "Built-in",
            isBuiltIn = true,
        ),
        HomeSelectableSource(
            id = AddonHubConfig.MDBLIST_MOVIES_TV_CATALOG_ID,
            title = "MDBList · Movies & TV",
            subtitle = "Watchlist, custom lists & discovery",
            badge = "Tracker",
            isBuiltIn = true,
        ),
        HomeSelectableSource(
            id = AddonHubConfig.TRAKT_MOVIES_TV_CATALOG_ID,
            title = "Trakt · Movies & TV",
            subtitle = "Watchlist, history, favorites & trending",
            badge = "Tracker",
            isBuiltIn = true,
        ),
        HomeSelectableSource(
            id = AddonHubConfig.SIMKL_MOVIES_TV_CATALOG_ID,
            title = "SIMKL · Movies, TV & Anime",
            subtitle = "Watchlist, watching & trending rows",
            badge = "Tracker",
            isBuiltIn = true,
        ),
    )

    return addonSources + builtIns
}

internal fun toggleDraftSourceSelection(current: Set<String>, sourceId: String): Set<String> {
    val clean = sourceId.trim()
    if (clean.isEmpty()) return current
    val next = LinkedHashSet(current)
    if (!next.add(clean)) {
        next.remove(clean)
    }
    return next
}

internal fun formatPartialFailureBanner(statuses: List<HomeSourceStatus>): String? {
    val failed = statuses.filter { it.status == HomeSourceLoadStatus.FAILED }
    if (failed.isEmpty()) return null
    val hasSuccess = statuses.any { it.status == HomeSourceLoadStatus.SUCCESS }
    if (!hasSuccess) return null
    return if (failed.size == 1) {
        "${failed.first().displayName} couldn't load — showing other sources"
    } else {
        "${failed.size} sources couldn't load — showing available results"
    }
}

/**
 * Multi-select Home discovery source selector.
 *
 * Strictly independent of global `InstalledAddon.isEnabled`: toggling a source here
 * updates only `home_feed_source_ids_json` when the user presses Apply.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeSourceSelectorSheet(
    installedAddons: List<InstalledAddon>,
    selectedSourceIds: Set<String>,
    onApply: (Set<String>) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    val isTv = LocalIsTv.current
    val eligibleSources = remember(installedAddons) { buildEligibleHomeSources(installedAddons) }
    var draftSelectedIds by remember(selectedSourceIds) {
        mutableStateOf<Set<String>>(
            selectedSourceIds
                .filter { id -> eligibleSources.any { it.id == id } }
                .toCollection(LinkedHashSet()),
        )
    }

    val content: @Composable () -> Unit = {
        HomeSourceSelectorContent(
            eligibleSources = eligibleSources,
            draftSelectedIds = draftSelectedIds,
            isTv = isTv,
            onToggleSource = { id -> draftSelectedIds = toggleDraftSourceSelection(draftSelectedIds, id) },
            onClearAll = { draftSelectedIds = emptySet() },
            onOpenSettings = onOpenSettings,
            onCancel = onDismiss,
            onApply = { onApply(draftSelectedIds) },
        )
    }

    if (isTv) {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = ApertureColors.Charcoal,
                contentColor = ApertureColors.TextPrimary,
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
                modifier = Modifier
                    .fillMaxWidth(0.72f)
                    .widthIn(max = 760.dp)
                    .padding(vertical = 24.dp),
            ) {
                content()
            }
        }
    } else {
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            containerColor = ApertureColors.Charcoal,
            contentColor = ApertureColors.TextPrimary,
            dragHandle = {
                BottomSheetDefaults.DragHandle(
                    color = ApertureColors.TextTertiary.copy(alpha = 0.42f),
                )
            },
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp)
                    .align(Alignment.CenterHorizontally)
                    .navigationBarsPadding(),
            ) {
                content()
            }
        }
    }
}

@Composable
private fun HomeSourceSelectorContent(
    eligibleSources: List<HomeSelectableSource>,
    draftSelectedIds: Set<String>,
    isTv: Boolean,
    onToggleSource: (String) -> Unit,
    onClearAll: () -> Unit,
    onOpenSettings: () -> Unit,
    onCancel: () -> Unit,
    onApply: () -> Unit,
) {
    val firstItemFocusRequester = remember { FocusRequester() }
    LaunchedEffect(isTv) {
        if (isTv) {
            runCatching { firstItemFocusRequester.requestFocus() }
        }
    }

    val selectedCount = draftSelectedIds.size
    val subtitle = when (selectedCount) {
        0 -> "No sources selected · Playback addons stay active"
        1 -> "1 source selected · Independent of global Settings"
        else -> "$selectedCount sources selected · Combined on Home"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (isTv) 22.dp else 0.dp, bottom = if (isTv) 20.dp else 18.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 22.dp, end = 12.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = "Home sources",
                    style = if (isTv) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.headlineSmall,
                    color = ApertureColors.TextPrimary,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = ApertureColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (draftSelectedIds.isNotEmpty()) {
                TextButton(
                    onClick = onClearAll,
                    modifier = Modifier
                        .apertureFocusRing(shape = RoundedCornerShape(10.dp), borderWidth = 2.dp)
                        .testTag("home_source_clear_button"),
                ) {
                    Text("Clear", color = ApertureColors.TextSecondary)
                }
            }
            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .size(48.dp)
                    .apertureFocusRing(shape = CircleShape, borderWidth = 2.dp)
                    .testTag("home_source_manage_button"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = "Manage addons in Settings",
                    tint = ApertureColors.TextPrimary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = if (isTv) 420.dp else 390.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(if (isTv) 12.dp else 8.dp),
        ) {
            eligibleSources.forEachIndexed { index, source ->
                val isSelected = source.id in draftSelectedIds
                HomeSelectableSourceRow(
                    source = source,
                    isSelected = isSelected,
                    isTv = isTv,
                    onClick = { onToggleSource(source.id) },
                    modifier = Modifier
                        .then(if (index == 0) Modifier.focusRequester(firstItemFocusRequester) else Modifier)
                        .testTag("home_source_item_${source.id}"),
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(top = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PillButton(
                label = "Cancel",
                icon = Icons.Rounded.Close,
                onClick = onCancel,
                prominent = false,
                modifier = Modifier
                    .weight(1f)
                    .testTag("home_source_cancel_button"),
            )
            PillButton(
                label = if (selectedCount > 0) "Apply ($selectedCount)" else "Apply",
                icon = Icons.Rounded.Check,
                onClick = onApply,
                prominent = true,
                modifier = Modifier
                    .weight(1.2f)
                    .testTag("home_source_apply_button"),
            )
        }
    }
}

@Composable
private fun HomeSelectableSourceRow(
    source: HomeSelectableSource,
    isSelected: Boolean,
    isTv: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(18.dp)
    val interaction = remember { MutableInteractionSource() }
    val icon: ImageVector = when {
        source.id == AddonHubConfig.ANILIST_MANGA_CATALOG_ID -> Icons.AutoMirrored.Rounded.MenuBook
        source.id == AddonHubConfig.ANILIST_ANIME_CATALOG_ID -> Icons.Rounded.AutoAwesome
        source.isBuiltIn -> Icons.Rounded.LiveTv
        else -> Icons.Rounded.Extension
    }

    Surface(
        onClick = onClick,
        shape = shape,
        color = if (isSelected) ApertureColors.CharcoalElevated else ApertureColors.SurfaceDark,
        border = if (isSelected) {
            BorderStroke(1.5.dp, ApertureColors.AccentWhite.copy(alpha = 0.85f))
        } else {
            BorderStroke(0.75.dp, Color.White.copy(alpha = 0.08f))
        },
        interactionSource = interaction,
        modifier = modifier
            .fillMaxWidth()
            .aperturePressScale(interaction)
            .apertureFocusRing(shape = shape, borderWidth = 2.dp, interactionSource = interaction)
            .semantics { this.selected = isSelected },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = if (isTv) 68.dp else 58.dp)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(if (isTv) 44.dp else 38.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(if (source.isBuiltIn) ApertureColors.AccentContainer else ApertureColors.Charcoal),
                contentAlignment = Alignment.Center,
            ) {
                if (source.logoUrl.isNotBlank()) {
                    AsyncImage(
                        model = source.logoUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(if (isTv) 44.dp else 38.dp)
                            .clip(RoundedCornerShape(11.dp)),
                    )
                } else {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (source.isBuiltIn) ApertureColors.OnAccentContainer else ApertureColors.TextPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = source.title,
                        style = if (isTv) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleSmall,
                        color = ApertureColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        text = source.badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = ApertureColors.TextTertiary,
                        maxLines = 1,
                    )
                }
                Text(
                    text = source.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = ApertureColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (isTv) {
                Icon(
                    imageVector = if (isSelected) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
                    contentDescription = if (isSelected) "Selected" else "Not selected",
                    tint = if (isSelected) ApertureColors.AccentWhite else ApertureColors.TextTertiary,
                    modifier = Modifier.size(24.dp),
                )
            } else {
                Switch(
                    checked = isSelected,
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = ApertureColors.OnAccent,
                        checkedTrackColor = ApertureColors.AccentWhite,
                        uncheckedThumbColor = ApertureColors.TextSecondary,
                        uncheckedTrackColor = ApertureColors.Charcoal,
                    ),
                )
            }
        }
    }
}
