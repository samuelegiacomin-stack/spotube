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

package org.spotube.spotube.core.audioplayer

import org.spotube.plugin_interfaces.plugin_apis.audio.StreamProtocol
import org.spotube.spotube.core.di.injectLogger
import org.spotube.spotube.modules.blacklist.BlacklistRepository
import org.spotube.spotube.modules.library.local_tracks.media.LocalMediaCacheRepository
import org.spotube.spotube.modules.plugin.PluginProvider
import org.spotube.spotube.modules.settings.SettingsProvider
import org.spotube.spotube.PlatformType
import org.spotube.spotube.getPlatform
import org.spotube.spotube.core.network.DeviceConnectivity
import org.spotube.spotube.core.server.PlaybackProxyEndpoint
import org.spotube.spotube.core.server.StreamingUrlRepository
import kotlinx.coroutines.withTimeoutOrNull
import org.spotube.spotube.core.server.isPlaybackProxyUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

class DeviceAudioPlayerQueue(
    private val audioPlayer: AudioPlayerInterface,
    private val settingsProvider: SettingsProvider,
    private val repository: QueueStateRepository,
    private val pluginProvider: PluginProvider,
    private val blacklistRepository: BlacklistRepository,
    private val playbackEndpoint: PlaybackProxyEndpoint) : AudioPlayerQueue, KoinComponent {

    private val logger by injectLogger<DeviceAudioPlayerQueue>()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val entryByMediaUrl = MutableStateFlow<Map<String, QueueEntry>>(emptyMap())
    override fun findStreamingTrack(trackId: String): QueueEntry.StreamingTrack? =
        entryByMediaUrl.value.values.filterIsInstance<QueueEntry.StreamingTrack>()
            .firstOrNull { it.track.id == trackId }
    private val currentCollectionEntryState = MutableStateFlow<QueueCollectionEntry?>(null)
    private val collectionHistoryState = MutableStateFlow<List<QueueCollectionEntry>>(emptyList())

    private val collectionLoadLock = Mutex()
    private val expandingSeed = MutableStateFlow<List<QueueEntry>?>(null)

    private var isRestoringPersistedState = true
    private val restorationJob: Job
    private val restoredTrackWarmup: Job

    // Eagerly: callers read `.value` (the stream proxy looks up the track it's asked to play,
    // Jam follows the room). With WhileSubscribed, `.value` went stale whenever nothing on
    // screen was collecting, so the proxy answered "not in the queue" (404) for new tracks.
    override val queueFlow: StateFlow<List<QueueEntry>> = combine(
        audioPlayer.playlistFlow,
        entryByMediaUrl) { playlist, knownEntries ->
        playlist.map { mediaItem ->
            knownEntries[mediaItem.url] ?: mediaItem.toFallbackQueueEntry()
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val currentQueueEntryFlow: StateFlow<QueueEntry?> = combine(
        audioPlayer.currentMediaItemFlow,
        entryByMediaUrl) { mediaItem, knownEntries ->
        mediaItem?.let { knownEntries[it.url] ?: it.toFallbackQueueEntry() }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    override val currentCollectionEntryFlow: StateFlow<QueueCollectionEntry?> =
        currentCollectionEntryState.asStateFlow()

    override val collectionHistoryFlow: StateFlow<List<QueueCollectionEntry>> =
        collectionHistoryState.asStateFlow()

    init {
        logger.d { "Initializing DeviceAudioPlayerQueue" }
        restorationJob = scope.launch {
            logger.d { "Starting restoration of persisted queue state" }
            try {
                restorePersistedState()
                logger.d { "Persisted queue state restoration completed" }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.e(e) { "Could not restore persisted queue state" }
            } finally {
                isRestoringPersistedState = false
            }
        }

        restoredTrackWarmup = scope.launch {
            if (getPlatform().type != PlatformType.IOS) return@launch
            restorationJob.join()
            if (!DeviceConnectivity.online.value) return@launch
            val media = audioPlayer.currentMediaItemFlow.value ?: return@launch
            val restored = entryByMediaUrl.value[media.url] as? QueueEntry.StreamingTrack ?: return@launch
            if (!isPlaybackProxyUrl(media.url)) return@launch
            try {
                withTimeoutOrNull(7_500) { get<StreamingUrlRepository>().resolveStreamInfo(restored.track) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.d { "Could not warm the restored track: " + error::class.simpleName }
            }
        }

        scope.launch {
            combine(audioPlayer.playlistFlow, audioPlayer.currentMediaItemFlow, audioPlayer.shuffleModeFlow) {
                _, _, _ -> Unit
            }.collect { persistQueueStateIfReady() }
        }

        scope.launch {
            combine(
                audioPlayer.currentMediaItemFlow,
                audioPlayer.playlistFlow,
                audioPlayer.loopStateFlow,
                expandingSeed,
            ) { currentMedia, playlist, loopState, seed ->
                Triple(currentMedia, playlist, loopState).takeIf { seed == null }
            }.collect {
                val (currentMedia, playlist, loopState) = it ?: return@collect
                if (currentMedia == null || playlist.isEmpty()) return@collect
                if (loopState == LoopState.ALL) return@collect

                val currentIndex = playlist.indexOfFirst { it.url == currentMedia.url }
                if (currentIndex < 0) return@collect

                val tracksAfterCurrent = playlist.size - currentIndex - 1
                if (tracksAfterCurrent <= 0) {
                    handleQueueCompletion()
                }
            }
        }
    }

    override val supportsProgressiveCollections: Boolean get() = audioPlayer is SeamlessPlaylistUpdater

    override val isShuffling: Boolean get() = audioPlayer.shuffleModeFlow.value

    override fun finishCollectionExpansion(seed: List<QueueEntry>) {
        expandingSeed.update { if (it === seed) null else it }
    }

    override suspend fun completeCollection(
        seed: List<QueueEntry>,
        entries: List<QueueEntry>,
        collection: QueueCollectionEntry,
    ): Boolean {
        val updater = audioPlayer as? SeamlessPlaylistUpdater ?: return false
        if (expandingSeed.value !== seed || currentCollectionEntryState.value != collection) return false
        val expectedUrls = resolveMediaItems(seed).map { it.first.url }
        val resolved = resolveMediaItems(entries)
        val accepted = collectionLoadLock.withLock {
            if (expandingSeed.value !== seed || currentCollectionEntryState.value != collection) return@withLock false
            // Publish metadata before the engine exposes any of these proxy URLs.
            entryByMediaUrl.update { it + entriesByUrl(resolved) }
            updater.replacePlaylistKeepingCurrent(expectedUrls, resolved.map { it.first })
        }
        if (accepted) persistQueueStateIfReady()
        return accepted
    }

    override suspend fun load(
        entries: List<QueueEntry>,
        autoPlay: Boolean,
        startPosition: Int,
        collectionEntry: QueueCollectionEntry?,
    ) = loadEntries(entries, autoPlay, startPosition, collectionEntry, shuffle = false, expanding = false)

    override suspend fun loadCollection(
        entries: List<QueueEntry>, startPosition: Int, collection: QueueCollectionEntry,
        shuffle: Boolean, expanding: Boolean,
    ) = loadEntries(entries, true, startPosition, collection, shuffle, expanding)

    private suspend fun loadEntries(
        entries: List<QueueEntry>, autoPlay: Boolean, startPosition: Int,
        collectionEntry: QueueCollectionEntry?, shuffle: Boolean, expanding: Boolean,
    ) {
        logger.i { "Loading queue with ${entries.size} entries, autoPlay=$autoPlay, startPosition=$startPosition" }
        stopRestoration()
        val resolved = resolveMediaItems(entries)
        val mediaItems = resolved.map { it.first }
        if (mediaItems.isEmpty()) {
            logger.w { "load: no valid media items after filtering blanks" }
        }
        val normalizedStartPosition =
            if (mediaItems.isEmpty()) 0 else startPosition.coerceIn(0, mediaItems.lastIndex)
        logger.d { "Normalized start position: $startPosition -> $normalizedStartPosition" }
        collectionLoadLock.withLock {
            if (expanding) expandingSeed.value = entries
            entryByMediaUrl.value = entriesByUrl(resolved)
            updateCollectionContext(collectionEntry)
            if (shuffle) audioPlayer.loadShuffled(mediaItems, autoPlay, normalizedStartPosition)
            else audioPlayer.load(mediaItems, autoPlay, normalizedStartPosition)
            if (!expanding) expandingSeed.value = null
        }
        persistQueueStateIfReady()
        logger.i { "Queue loaded successfully" }
    }

    override suspend fun addToQueue(entry: QueueEntry) {
        restorationJob.join()
        val mediaItem = entry.toMediaItem() ?: run {
            logger.w { "addToQueue: skipping entry with blank url" }
            return
        }
        logger.d { "Adding entry to queue: ${mediaItem.title}" }
        entryByMediaUrl.update { it + (mediaItem.url to entry.withMediaUrl(mediaItem.url)) }
        audioPlayer.addMediaItem(mediaItem)
        persistQueueStateIfReady()
        logger.d { "Entry added successfully" }
    }

    override suspend fun addAllToQueue(entries: List<QueueEntry>, collectionEntry: QueueCollectionEntry?) {
        if (entries.isEmpty()) {
            logger.d { "addAllToQueue called with empty list, skipping" }
            return
        }

        logger.i { "Adding ${entries.size} entries to queue" }
        restorationJob.join()
        val resolved = resolveMediaItems(entries)
        val mediaItems = resolved.map { it.first }
        if (mediaItems.isEmpty()) {
            logger.w { "addAllToQueue: all entries had blank urls, skipping" }
            return
        }
        entryByMediaUrl.update { it + entriesByUrl(resolved) }

        updateCollectionContext(collectionEntry)

        audioPlayer.addMediaItems(mediaItems)

        persistQueueStateIfReady()
        logger.d { "All entries added successfully" }
    }

    override suspend fun addAllAfterCurrent(entries: List<QueueEntry>) {
        if (entries.isEmpty()) {
            logger.d { "addAllAfterCurrent called with empty list, skipping" }
            return
        }

        logger.i { "Adding ${entries.size} entries after current position" }
        restorationJob.join()
        val resolved = resolveMediaItems(entries)
        val mediaItems = resolved.map { it.first }
        if (mediaItems.isEmpty()) {
            logger.w { "addAllAfterCurrent: all entries had blank urls, skipping" }
            return
        }
        entryByMediaUrl.update { it + entriesByUrl(resolved) }

        audioPlayer.insertMediaItemsAtNextIndex(mediaItems)

        persistQueueStateIfReady()
        logger.d { "All entries added after current successfully" }
    }

    override suspend fun removeFromQueue(entry: QueueEntry) {
        val mediaUrl = entry.toMediaItem()?.url ?: return
        removeFromQueueByMediaUrl(mediaUrl)
    }

    override suspend fun removeFromQueueByMediaUrl(mediaUrl: String) {
        val mediaItem = audioPlayer.playlistFlow.value.firstOrNull { it.url == mediaUrl }
        if (mediaItem == null) {
            logger.w { "Attempted to remove non-existent media item: $mediaUrl" }
            return
        }
        logger.d { "Removing media item from queue: ${mediaItem.title}" }
        audioPlayer.removeMediaItem(mediaItem)
        entryByMediaUrl.update { it - mediaUrl }
        persistQueueStateIfReady()
        logger.d { "Media item removed successfully" }
    }

    override suspend fun move(fromIndex: Int, toIndex: Int) {
        logger.d { "Moving queue item from index $fromIndex to $toIndex" }
        audioPlayer.moveMediaItem(fromIndex, toIndex)
        persistQueueStateIfReady()
        logger.d { "Queue item moved successfully" }
    }

    override suspend fun jumpTo(index: Int, autoPlay: Boolean) {
        val queueSize = audioPlayer.playlistFlow.value.size
        if (queueSize == 0) {
            logger.w { "jumpTo called with empty queue" }
            return
        }

        val normalizedIndex = index.coerceIn(0, queueSize - 1)
        logger.d { "Jumping to queue index $index (normalized: $normalizedIndex), autoPlay=$autoPlay" }
        audioPlayer.jumpTo(normalizedIndex)
        if (autoPlay) {
            audioPlayer.play()
        }
        persistQueueStateIfReady()
    }

    override suspend fun reloadCurrent() {
        val current = currentQueueEntryFlow.value ?: run {
            logger.w { "reloadCurrent called with no current entry" }
            return
        }
        val queue = queueFlow.value

        // Using separate current index entry as the current track's source url has changed so it won't match
        val index = queue.indexOfFirst { entry ->
            when (entry) {
                is QueueEntry.StreamingTrack if current is QueueEntry.StreamingTrack ->
                    entry.track.id == current.track.id

                is QueueEntry.LocalTrack if current is QueueEntry.LocalTrack ->
                    entry.url == current.url && entry.name == current.name

                else -> false
            }
        }
        if (index < 0) {
            logger.w { "reloadCurrent: current entry not found in queue" }
            return
        }
        logger.i { "Reloading current track at queue index $index" }
        jumpTo(index, autoPlay = true)
    }

    override suspend fun clear() {
        logger.i { "Clearing queue and collection history" }
        stopRestoration()
        collectionLoadLock.withLock {
            entryByMediaUrl.value = emptyMap()
            currentCollectionEntryState.value = null
            collectionHistoryState.value = emptyList()
            audioPlayer.load(emptyList(), autoPlay = false, startPosition = 0)
            expandingSeed.value = null
        }
        repository.clearState()
        logger.i { "Queue cleared successfully" }
    }

    override suspend fun getQueue(): List<QueueEntry> {
        val knownEntries = entryByMediaUrl.value
        return audioPlayer.playlistFlow.value.map { mediaItem ->
            knownEntries[mediaItem.url] ?: mediaItem.toFallbackQueueEntry()
        }
    }

    override suspend fun getCurrentQueueEntry(): QueueEntry? {
        val mediaItem = audioPlayer.currentMediaItemFlow.value ?: return null
        return entryByMediaUrl.value[mediaItem.url] ?: mediaItem.toFallbackQueueEntry()
    }

    override suspend fun getCurrentCollectionEntry(): QueueCollectionEntry? {
        return currentCollectionEntryState.value
    }

    override suspend fun getCollectionHistory(): List<QueueCollectionEntry> {
        return collectionHistoryState.value
    }

    private var isFetchingRecommendations = false
    private var endlessPlaybackSuppressed = false

    override fun setEndlessPlaybackSuppressed(suppressed: Boolean) {
        endlessPlaybackSuppressed = suppressed
    }

    private suspend fun handleQueueCompletion() {
        if (isFetchingRecommendations || endlessPlaybackSuppressed || expandingSeed.value != null) return

        val settings = settingsProvider.settingsState.value ?: return
        if (!settings.enableEndlessPlayback) return

        val queue = getQueue()
        val streamingTracks = queue.filterIsInstance<QueueEntry.StreamingTrack>()
        if (streamingTracks.isEmpty()) return

        val seedTracks = if (streamingTracks.size <= 5) {
            streamingTracks
        } else {
            val shuffled = streamingTracks.shuffled(Random)
            shuffled.take(5)
        }

        val seedTrackIds = seedTracks.map { it.track.id }
        if (seedTrackIds.isEmpty()) return
        val requestedMedia = audioPlayer.currentMediaItemFlow.value?.url ?: return
        val requestedCollection = currentCollectionEntryState.value

        isFetchingRecommendations = true
        logger.i { "Endless playback: fetching recommendations with ${seedTrackIds.size} seed tracks" }

        val metadataService = pluginProvider.selectedMetadataPlugin.value ?: run {
            logger.w { "Endless playback: no metadata plugin available" }
            isFetchingRecommendations = false
            return
        }

        try {
            val recommendations = metadataService.use {
                metadataTrackAPI.recommendationsBasedOnTracks(seedTrackIds, limit = 20)
            }

            if (recommendations.isEmpty()) {
                logger.w { "Endless playback: no recommendations returned" }
                isFetchingRecommendations = false
                return
            }

            val blacklistedTrackIds = blacklistRepository.blacklistedTracks.first().map { it.id }.toSet()
            val blacklistedArtistIds = blacklistRepository.blacklistedArtists.first().map { it.id }.toSet()

            val filteredRecommendations = recommendations.filter { track ->
                val trackBlacklisted = track.id in blacklistedTrackIds
                val artistBlacklisted = track.artists.any { it.id in blacklistedArtistIds }
                !trackBlacklisted && !artistBlacklisted
            }

            if (filteredRecommendations.isEmpty()) {
                logger.w { "Endless playback: all recommendations were blacklisted" }
                isFetchingRecommendations = false
                return
            }

            val newEntries = filteredRecommendations.map { track ->
                QueueEntry.StreamingTrack(track = track, url = "")
            }

            logger.i { "Endless playback: adding ${newEntries.size} recommended tracks to queue" }
            // Recommendations can arrive after the final item ended, or after the user
            // selected another collection. Resume only the same finished queue.
            if (audioPlayer.currentMediaItemFlow.value?.url != requestedMedia ||
                currentCollectionEntryState.value != requestedCollection || endlessPlaybackSuppressed ||
                expandingSeed.value != null) return
            val resolved = resolveMediaItems(newEntries)
            if (audioPlayer.currentMediaItemFlow.value?.url != requestedMedia ||
                currentCollectionEntryState.value != requestedCollection || endlessPlaybackSuppressed ||
                expandingSeed.value != null) return
            entryByMediaUrl.update { it + entriesByUrl(resolved) }
            audioPlayer.appendAutomaticMediaItems(resolved.map { it.first })
            audioPlayer.continueAfterQueueEnd(requestedMedia)
            persistQueueStateIfReady()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            logger.e(e) { "Endless playback: failed to fetch recommendations" }
        } finally {
            isFetchingRecommendations = false
        }
    }

    /** An explicit selection wins over startup restoration, including a restore awaiting the server. */
    private suspend fun stopRestoration() {
        restoredTrackWarmup.cancel()
        restorationJob.cancelAndJoin()
        // A job cancelled before it starts does not execute its finally block.
        isRestoringPersistedState = false
    }

    private suspend fun restorePersistedState() {
        val state = repository.getPersistedState()
        if (state == null) {
            logger.d { "No persisted state found" }
            return
        }

        logger.i { "Restoring persisted state with ${state.entries.size} entries, currentIndex=${state.currentIndex}" }
        currentCollectionEntryState.value = state.currentCollectionEntry
        collectionHistoryState.value = state.collectionHistory.ifEmpty {
            state.currentCollectionEntry?.let(::listOf) ?: emptyList()
        }

        if (state.entries.isEmpty()) {
            logger.d { "Persisted state has no entries" }
            return
        }

        val restoredByIndex = withLocalCovers(state.entries).mapIndexedNotNull { index, entry ->
            entry.toMediaItem()?.let { index to (it to entry) }
        }
        val restored = restoredByIndex.map { it.second }
        if (restored.isEmpty()) {
            logger.w { "restorePersistedState: all entries had blank urls" }
            return
        }
        val mediaItems = restored.map { it.first }
        entryByMediaUrl.value = entriesByUrl(restored)
        val indices = restoredByIndex.withIndex().associate { (index, restored) -> restored.first to index }
        val normalizedStartPosition = indices[state.currentIndex]
            ?: state.currentIndex.coerceIn(0, mediaItems.lastIndex)
        audioPlayer.restoreQueue(PlaybackQueueSnapshot(
            mediaItems, normalizedStartPosition, state.shuffleEnabled,
            state.priorityIndices.mapNotNull(indices::get),
        ))
        logger.i { "Persisted state restored successfully" }
    }

    /**
     * Converts each entry once. Looking every item's entry up again by converting the whole list
     * per item was quadratic: ~900k suspending conversions to start a 1353-track playlist.
     */
    private suspend fun resolveMediaItems(entries: List<QueueEntry>): List<Pair<MediaItem, QueueEntry>> =
        entries.mapNotNull { entry -> entry.toMediaItem()?.let { it to entry.withMediaUrl(it.url) } }

    private fun QueueEntry.withMediaUrl(mediaUrl: String): QueueEntry = when (this) {
        is QueueEntry.StreamingTrack -> if (url == mediaUrl) this else copy(url = mediaUrl)
        is QueueEntry.LocalTrack -> this
    }

    /** First entry wins for a repeated url, as before. */
    private fun entriesByUrl(resolved: List<Pair<MediaItem, QueueEntry>>): Map<String, QueueEntry> = buildMap {
        resolved.forEach { (item, entry) -> if (item.url !in this) put(item.url, entry) }
    }

    /** Local covers aren't persisted with the queue; look them up in the local media index. */
    private suspend fun withLocalCovers(entries: List<QueueEntry>): List<QueueEntry> {
        if (entries.none { it is QueueEntry.LocalTrack }) return entries
        val covers = runCatching {
            get<LocalMediaCacheRepository>().cacheFlow.first().folders
                .flatMap { it.tracks }
                .mapNotNull { track -> track.coverBytes?.let { track.path to it } }
                .toMap()
        }.getOrElse {
            logger.w(it) { "Couldn't read local media index for queue covers" }
            emptyMap()
        }
        if (covers.isEmpty()) return entries
        return entries.map { entry ->
            if (entry is QueueEntry.LocalTrack && entry.coverBytes == null) {
                covers[entry.url]?.let { entry.copy(coverBytes = it) } ?: entry
            } else entry
        }
    }

    /**
     * Runs from fire-and-forget collectors on a scope without an exception handler, where a
     * failed write (disk full, I/O error) would otherwise crash the app. Losing one save is fine.
     */
    private suspend fun persistQueueStateIfReady() {
        try {
            persistQueueState()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(e) { "Failed to persist queue state" }
        }
    }

    private suspend fun persistQueueState() {
        if (isRestoringPersistedState) {
            logger.v { "Skipping persist: still restoring persisted state" }
            return
        }

        val snapshot = audioPlayer.queueSnapshot()
        val knownEntries = entryByMediaUrl.value
        val queueEntries = snapshot.entries.map { knownEntries[it.url] ?: it.toFallbackQueueEntry() }
        if (queueEntries.isEmpty()) {
            logger.d { "Persisting queue state: clearing state (queue is empty)" }
            repository.clearState()
            return
        }

        val normalizedCurrentIndex = snapshot.currentIndex.coerceIn(0, queueEntries.lastIndex)

        repository.saveState(
            PersistedQueueState(
                entries = queueEntries,
                currentIndex = normalizedCurrentIndex,
                currentCollectionEntry = currentCollectionEntryState.value,
                collectionHistory = collectionHistoryState.value,
                shuffleEnabled = snapshot.shuffled,
                priorityIndices = snapshot.priorityIndices,
            )
        )
    }

    private fun updateCollectionContext(collectionEntry: QueueCollectionEntry?) {
        if (collectionEntry != null) {
            logger.d { "Updating collection context: ${collectionEntry.id}" }
        } else {
            logger.d { "Clearing collection context" }
        }

        currentCollectionEntryState.value = collectionEntry

        if (collectionEntry == null) return

        collectionHistoryState.update { history ->
            val updated = listOf(collectionEntry) + history.filterNot { it == collectionEntry }
            logger.v { "Collection history updated, size now: ${updated.size}" }
            updated
        }
    }

    private suspend fun QueueEntry.toMediaItem(): MediaItem? {
        return when (this) {
            is QueueEntry.StreamingTrack -> {
                // Persisted loopback URLs belong to an earlier server instance/port.
                val resolvedUrl = if (url.isBlank() || isPlaybackProxyUrl(url)) {
                    buildStreamingUrl(track.id, protocol)
                } else url
                if (resolvedUrl.isBlank()) return null
                MediaItem(
                    title = track.title,
                    artist = track.artists.joinToString(", ") { artist -> artist.name },
                    album = track.album?.title.orEmpty(),
                    duration = track.durationMs.milliseconds,
                    coverURL = artworkUrl.orEmpty(),
                    url = resolvedUrl,
                    protocol = protocol)
            }

            is QueueEntry.LocalTrack -> {
                if (url.isBlank()) return null
                MediaItem(
                    title = name,
                    artist = artists.joinToString(", "),
                    album = album.orEmpty(),
                    duration = duration.milliseconds,
                    coverURL = "",
                    url = url,
                    coverBytes = coverBytes?.takeIf { it.isNotEmpty() })
            }
        }
    }

    private fun MediaItem.toFallbackQueueEntry(): QueueEntry {
        return QueueEntry.LocalTrack(
            name = title,
            artists = artist.split(',').map { it.trim() }.filter { it.isNotEmpty() },
            duration = duration.inWholeMilliseconds,
            album = album.ifBlank { null },
            coverBytes = null,
            url = url)
    }

    private suspend fun buildStreamingUrl(trackId: String, protocol: StreamProtocol): String {
        return playbackEndpoint.url(trackId, protocol)
    }
}
