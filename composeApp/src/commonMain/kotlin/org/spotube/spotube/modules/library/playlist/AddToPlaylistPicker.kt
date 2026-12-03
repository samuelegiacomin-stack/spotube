/*
 * Copyright (C) 2026 Kingmor Roy Tirtho and Spotube Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.spotube.spotube.modules.library.playlist

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.composeunstyled.Text
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import org.spotube.millennium.composables.MillenniumButton
import org.spotube.millennium.composables.MillenniumButtonStyle
import org.spotube.millennium.composables.MillenniumIcon
import org.spotube.millennium.composables.MillenniumTextField
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.spotube.core.ui.component.AdaptiveDialogBottomSheet
import org.spotube.spotube.core.ui.misc.itemsWithUniqueKeys
import org.spotube.spotube.core.ui.theming.AppTheme
import org.spotube.spotube.resources.iconsax.Iconsax
import org.spotube.spotube.resources.iconsax.IconsaxAddSquare
import org.spotube.spotube.resources.iconsax.IconsaxCheckSquare
import org.spotube.spotube.resources.iconsax.IconsaxFilterSearch
import spotube.composeapp.generated.resources.*

@Composable
fun AddToPlaylistPicker(
    visible: Boolean,
    currentUserId: String?,
    onDismiss: () -> Unit,
    onPlaylistSelected: (String) -> Unit = {},
    modifier: Modifier = Modifier,
    trackId: String? = null,
) {
    if (!visible) return

    val viewModel: PlaylistPickerViewModel = koinViewModel()
    val loaded by viewModel.uiState.collectAsStateWithLifecycle()
    val state = loaded.takeIf { it.trackId == trackId } ?: PlaylistPickerState(trackId = trackId)
    val managed = trackId != null
    val isBusy = state.saving || state.pendingPlaylistId != null

    LaunchedEffect(currentUserId, trackId) {
        viewModel.load(currentUserId, trackId)
    }

    val title = stringResource(
        if (managed) Res.string.playlist_manage_track_membership else Res.string.library_add_to_playlist_title,
    )
    AdaptiveDialogBottomSheet(
        onDismiss = { if (!isBusy) onDismiss() },
        modifier = modifier,
        dialogTitle = title,
        title = { Text(title, style = AppTheme.typography.headlineSmall) },
        actions = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                MillenniumButton(
                    onClick = onDismiss,
                    enabled = !isBusy,
                    style = MillenniumButtonStyle.Secondary,
                ) { Text(stringResource(Res.string.common_cancel)) }
                if (managed) {
                    MillenniumButton(
                        enabled = !isBusy && state.edits.isNotEmpty(),
                        onClick = { viewModel.saveMembership(onDismiss) },
                    ) { Text(stringResource(Res.string.common_save)) }
                }
            }
        },
    ) {
        Column(modifier = Modifier.fillMaxWidth().height(400.dp)) {
            state.error?.let { Text(it, color = AppTheme.colors.error) }
            if (isBusy) {
                Text(stringResource(if (managed) Res.string.playlist_membership_saving else Res.string.playlist_write_pending))
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MillenniumIcon(
                    imageVector = Iconsax.IconsaxFilterSearch,
                    contentDescription = stringResource(Res.string.library_add_to_playlist_search_content_description),
                )
                MillenniumTextField(
                    state = viewModel.query,
                    modifier = Modifier.weight(1f),
                    placeholder = stringResource(Res.string.library_add_to_playlist_search_placeholder),
                )
            }
            PlaylistPickerContent(
                state = state,
                managed = managed,
                enabled = !isBusy,
                onPlaylistSelected = if (managed) viewModel::toggleMembership else onPlaylistSelected,
            )
        }
    }
}

@Composable
private fun PlaylistPickerContent(
    state: PlaylistPickerState,
    managed: Boolean,
    enabled: Boolean,
    onPlaylistSelected: (String) -> Unit,
) {
    when {
        state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(Res.string.library_add_to_playlist_loading))
        }
        state.playlists.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(Res.string.library_add_to_playlist_empty))
        }
        else -> LazyColumn(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            itemsWithUniqueKeys(state.playlists, id = { it.id }) { playlist ->
                val selected = state.edits[playlist.id] ?: state.membership[playlist.id]
                PlaylistPickerRow(
                    playlist = playlist,
                    count = state.counts[playlist.id],
                    managed = managed,
                    selected = selected,
                    unavailable = playlist.id in state.unavailable,
                    enabled = enabled,
                    onClick = { onPlaylistSelected(playlist.id) },
                )
            }
        }
    }
}

@Composable
private fun PlaylistPickerRow(
    playlist: MetadataPlaylist,
    count: Int?,
    managed: Boolean,
    selected: Boolean?,
    unavailable: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val rowAction = if (managed) {
        Modifier.toggleable(
            value = selected == true,
            enabled = enabled && selected != null,
            role = Role.Checkbox,
            onValueChange = { onClick() },
        )
    } else Modifier.clickable(enabled = enabled, onClick = onClick)
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .then(rowAction).padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val imageUrl = playlist.thumbnails.firstOrNull()?.url
        if (imageUrl != null) {
            AsyncImage(
                model = imageUrl,
                contentDescription = null,
                modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)),
                contentScale = ContentScale.Crop,
            )
        } else {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                Text(playlist.title.take(1).uppercase(), style = AppTheme.typography.titleMedium)
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = playlist.title,
                style = AppTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = when {
                    managed && unavailable -> stringResource(Res.string.playlist_membership_unavailable)
                    managed && selected == null -> stringResource(Res.string.playlist_membership_checking)
                    count != null -> pluralStringResource(Res.plurals.library_local_tracks_count, count, count)
                    else -> stringResource(Res.string.playlist_count_unknown)
                },
                style = AppTheme.typography.bodySmall,
                color = AppTheme.colors.onSurfaceVariant,
            )
        }
        if (managed && selected != null) {
            MillenniumIcon(
                imageVector = if (selected) Iconsax.IconsaxCheckSquare else Iconsax.IconsaxAddSquare,
                contentDescription = null,
                tint = if (selected) AppTheme.colors.primary else AppTheme.colors.onSurfaceVariant,
            )
        }
    }
}
