/*
 * Copyright (C) 2026 Spotube Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.spotube.spotube.modules.library.playlist

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationResult
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationStrategy
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.spotube.core.i18n.getString
import spotube.composeapp.generated.resources.Res
import spotube.composeapp.generated.resources.playlist_membership_unconfirmed
import org.spotube.spotube.modules.library.LibraryRepository

data class PlaylistPickerState(
    val playlists: List<MetadataPlaylist> = emptyList(),
    val loading: Boolean = true,
    val pendingPlaylistId: String? = null,
    val counts: Map<String, Int> = emptyMap(),
    val error: String? = null,
    val trackId: String? = null,
    val membership: Map<String, Boolean> = emptyMap(),
    val edits: Map<String, Boolean> = emptyMap(),
    val unavailable: Set<String> = emptySet(),
    val saving: Boolean = false,
)

class PlaylistPickerViewModel(private val repository: LibraryRepository) : ViewModel() {
    val query = TextFieldState()
    private val state = MutableStateFlow(PlaylistPickerState())
    private var loadJob: Job? = null
    val uiState = combine(state, snapshotFlow { query.text.toString() }, repository.playlistWriteErrorFlow, repository.pendingPlaylistWriteFlow) {
        state, query, writeError, pending ->
        state.copy(playlists = state.playlists.filter {
            query.isBlank() || it.title.contains(query, true) || it.description?.contains(query, true) == true
        }, error = writeError ?: state.error, pendingPlaylistId = pending)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlaylistPickerState())

    fun load(userId: String?, trackId: String? = null) {
        loadJob?.cancel()
        query.clearText()
        state.value = PlaylistPickerState(trackId = trackId)
        loadJob = viewModelScope.launch {
            repository.clearPlaylistWriteError()
            try {
                val playlists = repository.editablePlaylists(userId)
                state.value = PlaylistPickerState(playlists, loading = false, trackId = trackId,
                    counts = playlists.filter { it.trackCount > 0 }.associate { it.id to it.trackCount })
                // Library summaries can omit counts. Show the picker immediately and hydrate
                // unknown counts with bounded parallel reads instead of displaying a fake zero.
                if (trackId != null) {
                    loadMembership(playlists, trackId)
                    return@launch
                }
                val permits = Semaphore(3)
                coroutineScope {
                    playlists.filter { it.trackCount <= 0 }.map { playlist ->
                        async {
                            permits.withPermit {
                                try {
                                    val details = withTimeoutOrNull(8_000) { repository.playlistDetails(playlist.id) }
                                    if (details != null) state.update { current ->
                                        current.copy(counts = current.counts + (playlist.id to details.trackCount))
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) { /* A missing count must not block adding. */ }
                            }
                        }
                    }.awaitAll()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                state.value = PlaylistPickerState(loading = false, error = e.message, trackId = trackId)
            }
        }
    }

    private suspend fun loadMembership(playlists: List<MetadataPlaylist>, trackId: String) = coroutineScope {
        val permits = Semaphore(3)
        playlists.map { playlist ->
            async {
                permits.withPermit {
                    val member = try {
                        withTimeoutOrNull(18_000) { repository.trackIsInPlaylist(playlist.id, trackId) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    state.update { current ->
                        if (member == null) current.copy(unavailable = current.unavailable + playlist.id)
                        else current.copy(membership = current.membership + (playlist.id to member))
                    }
                }
            }
        }.awaitAll()
    }

    fun toggleMembership(playlistId: String) {
        state.update { current ->
            val initial = current.membership[playlistId]
            if (current.saving || initial == null) return@update current
            val edits = if (playlistId in current.edits) current.edits - playlistId
                else current.edits + (playlistId to !initial)
            current.copy(edits = edits, error = null)
        }
    }

    fun saveMembership(onSaved: () -> Unit) {
        val snapshot = state.value
        val trackId = snapshot.trackId ?: return
        if (snapshot.saving || snapshot.edits.isEmpty()) return
        state.value = snapshot.copy(saving = true, error = null)
        viewModelScope.launch {
            try {
                val confirmed = repository.saveTrackPlaylistMembership(trackId, snapshot.edits)
                val errorMessage = if (confirmed.size == snapshot.edits.size) null
                    else getString(Res.string.playlist_membership_unconfirmed)
                state.update { current ->
                    current.copy(
                        membership = current.membership + snapshot.edits.filterKeys { it in confirmed },
                        edits = current.edits - confirmed,
                        error = errorMessage,
                    )
                }
                if (confirmed.size == snapshot.edits.size) onSaved()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = error.message ?: getString(Res.string.playlist_membership_unconfirmed)
                state.update { it.copy(error = message) }
            } finally {
                state.update { it.copy(saving = false) }
            }
        }
    }
}

/** Check past filtered or empty raw pages, using the provider's actual next token. */
internal suspend fun scanPlaylistForTrack(
    trackId: String,
    fetch: suspend (PaginationStrategy) -> PaginationResult<MetadataTrack>,
): Boolean {
    val sought = trackId.removePrefix("spotify:track:")
    var cursor: PaginationStrategy = PaginationStrategy.Offset(0, 100)
    val visited = mutableSetOf<PaginationStrategy>()
    repeat(1_000) {
        check(visited.add(cursor)) { "Playlist pagination did not advance" }
        val page = fetch(cursor)
        if (page.items.any { it.id.removePrefix("spotify:track:") == sought }) return true
        cursor = page.nextPagination ?: return false
    }
    error("Playlist pagination did not finish")
}
