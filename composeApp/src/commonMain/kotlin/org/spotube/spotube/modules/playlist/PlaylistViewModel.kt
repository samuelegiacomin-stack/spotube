/*
 * Copyright (C) 2026 Kingkor Roy Tirtho and Spotube Contributors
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

package org.spotube.spotube.modules.playlist

import androidx.lifecycle.ViewModel
import org.spotube.spotube.PlatformType
import org.spotube.spotube.getPlatform
import androidx.lifecycle.viewModelScope
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationStrategy
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.spotube.core.audioplayer.AudioPlayerQueue
import org.spotube.spotube.core.audioplayer.QueueEntry
import org.spotube.spotube.core.di.injectLogger
import org.spotube.spotube.core.playback.CollectionPlaybackHelper
import org.spotube.spotube.core.remote.CollectionPlaybackUiState
import org.spotube.spotube.core.remote.RemoteCollectionType
import org.spotube.spotube.core.remote.RemotePlaybackController
import org.spotube.spotube.core.share.ShareService
import org.spotube.spotube.core.ui.component.TrackOptionsAction
import org.spotube.spotube.core.ui.component.TrackOptionsContext
import org.spotube.spotube.core.ui.component.TrackOptionsState
import org.spotube.spotube.modules.blacklist.BlacklistRepository
import org.spotube.spotube.modules.downloads.DownloadManager
import org.spotube.spotube.modules.downloads.CollectionDownloadService
import org.spotube.spotube.modules.library.LibraryRepository
import org.spotube.spotube.modules.saved_tracks.SavedTracksRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.flowOf
import org.spotube.spotube.core.network.DeviceConnectivity
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import io.github.vinceglb.filekit.PlatformFile
import org.spotube.spotube.modules.library.playlist.PlaylistFormController
import org.spotube.spotube.modules.library.playlist.PlaylistFormData
import org.spotube.spotube.modules.library.playlist.PlaylistFormUiState
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.spotube.spotube.core.playback.loadCollectionPages
import org.koin.core.component.KoinComponent
import org.spotube.spotube.core.i18n.getString
import spotube.composeapp.generated.resources.Res
import spotube.composeapp.generated.resources.common_unknown_error
import spotube.composeapp.generated.resources.playlist_offline_not_available

sealed interface PlaylistScreenState {
    data object Loading : PlaylistScreenState

    sealed interface Data : PlaylistScreenState {
        val playlist: MetadataPlaylist?
        val isSaved: Boolean
        val tracks: List<MetadataTrack>
        val tracksByAddedAt: List<MetadataTrack>?
        val nextPagination: PaginationStrategy?
        val isSaving: Boolean
        val isOffline: Boolean

        data class Loaded(
            override val playlist: MetadataPlaylist? = null,
            override val isSaved: Boolean = false,
            val trackEntries: List<PlaylistTrackEntry> = emptyList(),
            override val nextPagination: PaginationStrategy? = null,
            override val isSaving: Boolean = false,
            override val isOffline: Boolean = false,
        ) : Data {
            override val tracks = trackEntries.map { it.track }
            override val tracksByAddedAt = trackEntries.recentlyAddedTracks()
        }

        data class LoadingMore(val data: Loaded) : Data by data
    }

    data class Error(val message: String) : PlaylistScreenState
}

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistViewModel(
    private val playlistId: String,
    private val repository: PlaylistRepository,
    private val libraryRepository: LibraryRepository,
    private val savedTracksRepository: SavedTracksRepository,
    private val playbackHelper: CollectionPlaybackHelper,
    private val audioPlayerQueue: AudioPlayerQueue,
    private val blacklistRepository: BlacklistRepository,
    private val shareService: ShareService,
    private val downloadManager: DownloadManager,
    private val collectionDownloads: CollectionDownloadService,
    private val remotePlaybackController: RemotePlaybackController) : ViewModel(), KoinComponent {
    private val logger by injectLogger<PlaylistViewModel>()

    private var dataGeneration = 0L
    private var completeTracksJob: Job? = null
    private val _state = MutableStateFlow<PlaylistScreenState>(PlaylistScreenState.Loading)
    val uiState: StateFlow<PlaylistScreenState> = _state.asStateFlow()
    val unavailableTrackIds = combine(_state, downloadManager.completedTrackIds) { state, completed ->
        val data = state as? PlaylistScreenState.Data
        if (data?.isOffline == true) {
            data.tracks.mapNotNull { track -> track.id.takeUnless(completed::contains) }.toSet()
        } else emptySet()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())
    private val downloadCollectionId = "playlist:$playlistId"
    val downloadProgress = collectionDownloads.observe(downloadCollectionId)
        .stateIn(viewModelScope, SharingStarted.Eagerly,
            collectionDownloads.currentProgress(downloadCollectionId))

    /** Loading flags for this screen's play / shuffle / add-to-queue buttons. */
    val playbackUiState: StateFlow<CollectionPlaybackUiState> = remotePlaybackController
        .collectionPlaybackUiState(RemoteCollectionType.Playlist, playlistId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), CollectionPlaybackUiState())
    val savedPlaylistIds
        get() = libraryRepository.savedPlaylistIdsFlow

    private val _currentUserId = MutableStateFlow<String?>(null)
    val currentUserId: StateFlow<String?> = _currentUserId.asStateFlow()

    private val _blacklistedTrackIds = MutableStateFlow<Set<String>>(emptySet())
    val blacklistedTrackIds: StateFlow<Set<String>> = _blacklistedTrackIds.asStateFlow()

    private val _blacklistedArtistIds = MutableStateFlow<Set<String>>(emptySet())
    val blacklistedArtistIds: StateFlow<Set<String>> = _blacklistedArtistIds.asStateFlow()

    private val _tracksToAddToPlaylist = MutableStateFlow<List<MetadataTrack>>(emptyList())
    val tracksToAddToPlaylist = _tracksToAddToPlaylist.asStateFlow()
    private val _showAddToPlaylistPicker = MutableStateFlow(false)
    val showAddToPlaylistPicker: StateFlow<Boolean> = _showAddToPlaylistPicker.asStateFlow()

    val trackOptionsContext: StateFlow<TrackOptionsContext> = combine(
        audioPlayerQueue.queueFlow,
        audioPlayerQueue.currentQueueEntryFlow,
        savedTracksRepository.savedTracksIdsFlow,
        _blacklistedTrackIds,
        _blacklistedArtistIds) { queue, currentEntry, savedIds, blacklistedTracks, blacklistedArtists ->
        TrackOptionsContext(
            currentTrackId = (currentEntry as? QueueEntry.StreamingTrack)?.track?.id,
            queueTrackIds = queue.mapNotNull { entry ->
                (entry as? QueueEntry.StreamingTrack)?.track?.id
            }.toSet(),
            savedTrackIds = savedIds,
            blacklistedTrackIds = blacklistedTracks,
            blacklistedArtistIds = blacklistedArtists)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), TrackOptionsContext())

    init {
        viewModelScope.launch {
            libraryRepository.playlistRevisionFlow.drop(1).collect {
                repository.invalidateCaches()
                loadInitialData()
            }
        }
        viewModelScope.launch {
            combine(
                DeviceConnectivity.online,
                repository.pluginManager.selectedMetadataPlugin
                    .flatMapLatest { it?.loggedInFlow ?: flowOf(false) }
                    .distinctUntilChanged(),
            ) { online, _ -> online }.collectLatest { online ->
                loadInitialData()
                if (online) loadCurrentUser() else _currentUserId.value = null
            }
        }
        blacklistRepository.blacklistedTracks
            .onEach { tracks -> _blacklistedTrackIds.value = tracks.map { it.id }.toSet() }
            .launchIn(viewModelScope)
        blacklistRepository.blacklistedArtists
            .onEach { artists -> _blacklistedArtistIds.value = artists.map { it.id }.toSet() }
            .launchIn(viewModelScope)
    }

    private suspend fun loadCurrentUser() {
        runCatching {
            _currentUserId.value = libraryRepository.currentUser()?.id
        }.onFailure { e ->
            logger.e(e) { "Failed to load current user" }
        }
    }

    private suspend fun loadInitialData() {
        val generation = ++dataGeneration
        completeTracksJob?.cancel()
        _state.value = PlaylistScreenState.Loading
        try {
            if (!DeviceConnectivity.online.value) {
                if (!loadOffline(generation) && generation == dataGeneration) {
                    _state.value = PlaylistScreenState.Error(getString(Res.string.playlist_offline_not_available))
                }
                return
            }
            val (playlistInfo, tracksResult) = coroutineScope {
                val info = async { repository.getPlaylistInfo(playlistId) }
                val tracks = async { repository.getPlaylistTracks(playlistId)?.withPlaylistDates() }
                info.await() to tracks.await()
            }
            if (generation != dataGeneration) return
            _state.value = PlaylistScreenState.Data.Loaded(
                playlist = playlistInfo?.first,
                isSaved = playlistInfo?.second ?: false,
                trackEntries = tracksResult?.items.orEmpty(),
                nextPagination = tracksResult?.nextPagination)
            // Complete in the background so search and reverse order include the tail.
            val initial = _state.value as? PlaylistScreenState.Data.Loaded
            if (initial != null && tracksResult != null) {
                saveOffline(initial)
                if (generation == dataGeneration) loadCompleteTracks()
            }
            tracksResult?.items?.let { savedTracksRepository.isSavedTracks(it.map { item -> item.track.id }) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (generation == dataGeneration) {
                logger.e(error) { "Failed to load playlist" }
                if (!loadOffline(generation) && generation == dataGeneration) {
                    _state.value = PlaylistScreenState.Error(error.message ?: getString(Res.string.common_unknown_error))
                }
            }
        }
    }

    private suspend fun loadOffline(generation: Long): Boolean {
        val (playlist, entries) = repository.getOfflinePlaylist(playlistId) ?: return false
        if (generation != dataGeneration) return false
        _state.value = PlaylistScreenState.Data.Loaded(
            playlist = playlist,
            trackEntries = entries,
            isOffline = true,
        )
        return true
    }

    private suspend fun saveOffline(data: PlaylistScreenState.Data.Loaded) {
        if (getPlatform().type != PlatformType.IOS) return
        val playlist = data.playlist ?: return
        repository.saveOfflinePlaylist(playlist, data.trackEntries, data.nextPagination == null)
    }

    suspend fun loadMoreTracks() {
        val current = _state.value as? PlaylistScreenState.Data.Loaded ?: return
        val pagination = current.nextPagination ?: return
        val generation = dataGeneration
        _state.value = PlaylistScreenState.Data.LoadingMore(current)
        try {
            val result = checkNotNull(repository.getPlaylistTracks(playlistId, pagination)).withPlaylistDates()
            if (generation != dataGeneration) return
            val latest = _state.value as? PlaylistScreenState.Data ?: return
            val updated = current.copy(trackEntries = current.trackEntries + result.items,
                nextPagination = result.nextPagination, isSaving = latest.isSaving)
            _state.value = updated
            saveOffline(updated)
            savedTracksRepository.isSavedTracks(result.items.map { it.track.id })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger.e(error) { "Failed to load more tracks" }
            if (generation == dataGeneration) _state.value = current
        }
    }

    fun loadCompleteTracks() {
        val current = _state.value as? PlaylistScreenState.Data.Loaded ?: return
        if (current.nextPagination == null || completeTracksJob?.isActive == true) return
        val generation = dataGeneration
        _state.value = PlaylistScreenState.Data.LoadingMore(current)
        completeTracksJob = viewModelScope.launch {
            try {
                val entries = loadCollectionPages { repository.getPlaylistTracks(playlistId, it)?.withPlaylistDates() }
                if (generation == dataGeneration) {
                    val latest = _state.value as? PlaylistScreenState.Data ?: return@launch
                    val updated = current.copy(trackEntries = entries, nextPagination = null, isSaving = latest.isSaving)
                    _state.value = updated
                    saveOffline(updated)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.e(error) { "Failed to complete playlist search" }
                if (generation == dataGeneration) {
                    _state.value = current
                }
            }
        }
    }

    fun loadNextTracksPage() {
        viewModelScope.launch { loadMoreTracks() }
    }

    fun toggleSavedPlaylist() {
        if ((_state.value as? PlaylistScreenState.Data)?.isSaving == true) return
        setSaving(true)
        viewModelScope.launch {
            runCatching {
                val isLiked = libraryRepository.isSavedPlaylists(listOf(playlistId)).firstOrNull() ?: false
                if (isLiked) {
                    libraryRepository.removeSavedPlaylists(listOf(playlistId))
                } else {
                    libraryRepository.savePlaylists(listOf(playlistId))
                }
            }.onFailure { e ->
                logger.e(e) { "Failed to toggle saved playlist" }
            }
            setSaving(false)
        }
    }

    private fun setSaving(isSaving: Boolean) {
        _state.update { state ->
            when (state) {
                is PlaylistScreenState.Data.Loaded -> state.copy(isSaving = isSaving)
                is PlaylistScreenState.Data.LoadingMore -> state.copy(data = state.data.copy(isSaving = isSaving))
                else -> state
            }
        }
    }

    fun playPlaylist() = requestPlaylistPlay()

    fun shufflePlayPlaylist() = requestPlaylistPlay(shuffle = true)

    private fun requestPlaylistPlay(shuffle: Boolean = false, startTrack: MetadataTrack? = null) {
        val current = _state.value as? PlaylistScreenState.Data
        val title = current?.playlist?.title ?: "Playlist"
        if (!shuffle && startTrack == null) {
            remotePlaybackController.togglePlaylistPlayback(
                playlistId, title, offline = current?.isOffline == true || !DeviceConnectivity.online.value)
        } else if (current?.isOffline == true) {
            viewModelScope.launch { playbackHelper.playOfflinePlaylist(playlistId, shuffle, startTrack) }
        } else {
            remotePlaybackController.requestCollectionPlay(
                RemoteCollectionType.Playlist, playlistId, title, startTrack = startTrack, shuffle = shuffle,
            )
        }
    }

    fun addPlaylistToQueue() {
        val current = _state.value as? PlaylistScreenState.Data
        if (current?.isOffline == true) {
            viewModelScope.launch { playbackHelper.addPlaylistToQueue(playlistId, offline = true) }
            return
        }
        remotePlaybackController.requestCollectionAddToQueue(RemoteCollectionType.Playlist, playlistId, current?.playlist?.title ?: "Playlist")
    }

    fun playPlaylistNext() {
        val title = (_state.value as? PlaylistScreenState.Data)?.playlist?.title ?: "Playlist"
        remotePlaybackController.requestCollectionPlayNext(RemoteCollectionType.Playlist, playlistId, title)
    }

    fun playPlaylistFromTrack(track: MetadataTrack) = requestPlaylistPlay(startTrack = track)

    fun refresh() {
        viewModelScope.launch {
            repository.invalidateCaches()
            loadInitialData()
        }
    }

    private val editPlaylistForm = PlaylistFormController(viewModelScope, logger)
    val editPlaylistFormState: StateFlow<PlaylistFormUiState> = editPlaylistForm.uiState

    fun showEditPlaylist() = editPlaylistForm.show()

    fun dismissEditPlaylist() = editPlaylistForm.dismiss()

    fun onEditPlaylistImagePicked(file: PlatformFile) = editPlaylistForm.onImagePicked(file)

    fun updatePlaylist(data: PlaylistFormData) {
        editPlaylistForm.submit {
            libraryRepository.updatePlaylist(
                id = playlistId,
                name = data.name,
                description = data.description.ifBlank { null },
                isPublic = data.isPublic,
                isCollaborating = data.isCollaborating,
                imageBase64 = data.imageBase64.ifBlank { null },
                trackIds = null)
            repository.invalidateCaches()
            loadInitialData()
        }
    }

    fun handleTrackOptionsAction(track: MetadataTrack, action: TrackOptionsAction) {
        viewModelScope.launch {
            val isOffline = (_state.value as? PlaylistScreenState.Data)?.isOffline == true
            when (action) {
                TrackOptionsAction.HideRecommendation -> {
                    val current = _state.value as? PlaylistScreenState.Data ?: return@launch
                    if (current.playlist?.isSpotifyDiscoverWeekly() == true) {
                        repository.hideRecommendation(playlistId, track.id)
                        dataGeneration++
                        completeTracksJob?.cancel()
                        val loaded = when (current) {
                            is PlaylistScreenState.Data.Loaded -> current
                            is PlaylistScreenState.Data.LoadingMore -> current.data
                        }
                        val updated = loaded.copy(trackEntries = loaded.trackEntries.filterNot { it.track.id == track.id })
                        _state.value = updated
                        if (!updated.isOffline) loadCompleteTracks()
                    }
                }
                is TrackOptionsAction.StartRadio -> {}
                TrackOptionsAction.PlayNext -> {
                    if (isOffline) {
                        val entries = playbackHelper.offlineEntries(listOf(track))
                        if (entries.isNotEmpty()) audioPlayerQueue.addAllAfterCurrent(entries)
                    } else remotePlaybackController.requestTrackPlayNext(track)
                }

                is TrackOptionsAction.AddToQueue -> {
                    if (isOffline) playbackHelper.offlineEntries(listOf(track)).firstOrNull()
                        ?.let { audioPlayerQueue.addToQueue(it) }
                    else remotePlaybackController.requestTrackAddToQueue(track)
                }

                is TrackOptionsAction.AddToJam -> {
                    remotePlaybackController.addTrackToJam(track)
                }

                is TrackOptionsAction.RemoveFromQueue -> {
                    val queue = audioPlayerQueue.getQueue()
                    queue.find { entry ->
                        (entry as? QueueEntry.StreamingTrack)?.track?.matchesTrack(track) == true
                    }?.let { audioPlayerQueue.removeFromQueue(it) }
                }

                TrackOptionsAction.ToggleFavorite -> savedTracksRepository.toggleSavedTrack(track.id)

                is TrackOptionsAction.Download -> downloadManager.enqueue(track)
                is TrackOptionsAction.ToggleBlacklist -> toggleTrackBlacklist(track)
                is TrackOptionsAction.Share -> {
                    val uri = track.externalUri?.takeIf { it.isNotBlank() }
                    if (uri != null) {
                        shareService.share(uri, track.title)
                    }
                }
                is TrackOptionsAction.AddToPlaylist -> {
                    _tracksToAddToPlaylist.value = listOf(track)
                    _showAddToPlaylistPicker.value = true
                }
            }
        }
    }

    fun addTracksToPlaylist(playlistId: String) {
        viewModelScope.launch {
            runCatching {
                libraryRepository.addTracksToPlaylist(
                    playlistId,
                    _tracksToAddToPlaylist.value.map { it.id })
            }.onFailure { e ->
                logger.e(e) { "Failed to add tracks to playlist" }
            }.onSuccess {
                _showAddToPlaylistPicker.value = false
            }
        }
    }

    fun showAddToPlaylistPicker(tracks: List<MetadataTrack>) {
        _tracksToAddToPlaylist.value = tracks
        _showAddToPlaylistPicker.value = true
    }

    fun dismissAddToPlaylistPicker() {
        _showAddToPlaylistPicker.value = false
    }

    fun downloadTracks(tracks: List<MetadataTrack>) {
        tracks.forEach { track -> downloadManager.enqueue(track) }
    }

    fun downloadPlaylist() {
        val playlist = (_state.value as? PlaylistScreenState.Data)?.playlist
        val offlineEntries = mutableListOf<PlaylistTrackEntry>()
        collectionDownloads.downloadAll(downloadCollectionId) { pagination ->
            val page = repository.getPlaylistTracks(playlistId, pagination)
            if (getPlatform().type == PlatformType.IOS && playlist != null && page != null) {
                offlineEntries.addAll(page.withPlaylistDates().items)
                if (page.nextPagination == null) {
                    repository.saveOfflinePlaylist(playlist, offlineEntries, complete = true)
                }
            }
            page
        }
    }

    fun isTrackBlacklisted(track: MetadataTrack): Boolean {
        val trackIds = _blacklistedTrackIds.value
        val artistIds = _blacklistedArtistIds.value
        return track.id in trackIds || track.artists.any { it.id in artistIds }
    }

    fun toggleTrackBlacklist(track: MetadataTrack) {
        viewModelScope.launch {
            blacklistRepository.toggleTrack(track)
        }
    }

    fun addTracksToJam(tracks: List<MetadataTrack>) {
        remotePlaybackController.addTracksToJam(tracks)
    }

    fun addTracksToQueue(tracks: List<MetadataTrack>) {
        val title = (_state.value as? PlaylistScreenState.Data)?.playlist?.title ?: "Playlist"
        remotePlaybackController.requestTracksAddToQueue(tracks, title)
    }

    fun playTracksNext(tracks: List<MetadataTrack>) {
        val title = (_state.value as? PlaylistScreenState.Data)?.playlist?.title ?: "Playlist"
        remotePlaybackController.requestTracksPlayNext(tracks, title)
    }

    val savedTrackIds
        get() = savedTracksRepository.savedTracksIdsFlow
    private fun MetadataTrack.matchesTrack(other: MetadataTrack): Boolean {
        if (id.isNotBlank() && other.id.isNotBlank()) return id == other.id
        return title == other.title &&
                durationMs == other.durationMs &&
                album?.id == other.album?.id &&
                artists.map { it.id.ifBlank { it.name } } == other.artists.map { it.id.ifBlank { it.name } }
    }
}
