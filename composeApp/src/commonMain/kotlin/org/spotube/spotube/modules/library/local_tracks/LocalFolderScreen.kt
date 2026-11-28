/* Copyright (C) 2026 Kingkor Roy Tirtho and Spotube Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.spotube.spotube.modules.library.local_tracks

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.composeunstyled.Text
import org.spotube.spotube.core.ui.component.ApplicationMainBar
import org.spotube.spotube.core.jam.JamRole
import org.spotube.spotube.core.jam.JamRoomService
import org.koin.compose.koinInject

@Composable
fun LocalFolderScreen(viewModel: LocalFolderViewModel, onBack: () -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val jam = koinInject<JamRoomService>()
    val role by jam.role.collectAsStateWithLifecycle()
    Column {
        ApplicationMainBar(
            backButton = true,
            title = { Text(state.currentFolder?.name.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) }
        )
        LocalTracksContent(
            state,
            onOpenFolder = {},
            onPlayTrack = viewModel::playTrack,
            onNavigateUp = onBack,
            onPlayFolder = viewModel::playFolder,
            onRequestPermission = {},
            onQueueTrack = if (role == JamRole.Guest) null else viewModel::queueTrack,
            onPlayTrackNext = if (role == JamRole.Guest) null else viewModel::playTrackNext,
            modifier = Modifier.padding(horizontal = 12.dp)
        )
    }
}
