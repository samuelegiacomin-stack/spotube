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

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * iOS player. Playback is done by MobileVLCKit through [NativePlayerEngine]; AVPlayer misreports the
 * duration of some fragmented MP4 streams (doubling it, which leaves the second half silent).
 * The engine plays a single URL, so the playlist, loop, shuffle and auto-advance live here.
 */
class SingleMediaAudioPlayer(
    val context: Any,
    private val engine: NativePlayerEngine,
    private val mediaSession: PlayerMediaSession,
) : AudioPlayerInterface, SeamlessPlaylistUpdater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()

    @kotlin.concurrent.Volatile
    private var disposed = false
    @kotlin.concurrent.Volatile
    private var generation = 0L
    @kotlin.concurrent.Volatile
    private var completionHandled = false

    private val originalPlaylist = mutableListOf<MediaItem>()
    private val currentPlaylist = mutableListOf<MediaItem>()
    // Each manual insertion owns its MediaItem instance, even when two entries share a URL.
    private val priorityQueue = mutableListOf<MediaItem>()
    private val manualAdditions = mutableListOf<MediaItem>()
    private var currentIndex = -1
    private var shuffleEnabled = false

    // The engine holds media only after the first play(); until then a requested start position
    // is kept here and handed over with the media.
    private var engineHasMedia = false
    private var pendingStartMs = 0L
    private var pendingSkip: Job? = null
    @kotlin.concurrent.Volatile
    private var playRequested = false
    private var interrupted = false
    private var inBackground = false
    private var canRetryAfterResume = false
    private var foregroundCheck: Job? = null

    private val _playerState = MutableStateFlow(PlayerState.IDLE)
    private val _currentMediaItem = MutableStateFlow<MediaItem?>(null)
    private val _playlist = MutableStateFlow<List<MediaItem>>(emptyList())
    private val _duration = MutableStateFlow(Duration.ZERO)
    private val _position = MutableStateFlow(Duration.ZERO)
    private val _bufferingPosition = MutableStateFlow(Duration.ZERO)
    private val _loopState = MutableStateFlow(LoopState.NONE)
    private val _shuffleMode = MutableStateFlow(false)
    private val _playbackSpeed = MutableStateFlow(1.0f)
    private val _volume = MutableStateFlow(1.0f)
    private val _completion = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val _error = MutableSharedFlow<Throwable>(extraBufferCapacity = 1)

    override val playerStateFlow: StateFlow<PlayerState> = _playerState.asStateFlow()
    override val currentMediaItemFlow: StateFlow<MediaItem?> = _currentMediaItem.asStateFlow()
    override val playlistFlow: StateFlow<List<MediaItem>> = _playlist.asStateFlow()
    override val durationFlow: StateFlow<Duration> = _duration.asStateFlow()
    override val positionFlow: StateFlow<Duration> = _position.asStateFlow()
    override val bufferingPositionFlow: StateFlow<Duration> = _bufferingPosition.asStateFlow()
    override val loopStateFlow: StateFlow<LoopState> = _loopState.asStateFlow()
    override val shuffleModeFlow: StateFlow<Boolean> = _shuffleMode.asStateFlow()
    override val playbackSpeedFlow: StateFlow<Float> = _playbackSpeed.asStateFlow()
    override val volumeFlow: StateFlow<Float> = _volume.asStateFlow()
    override val completionFlow: Flow<Unit> = _completion.asSharedFlow()
    override val errorFlow: Flow<Throwable> = _error.asSharedFlow()

    private fun listenerFor(token: Long) = object : NativePlayerListener {
        override fun onState(state: NativePlayerState) {
            if (disposed || token != generation) return
            if (!playRequested && state != NativePlayerState.IDLE && state != NativePlayerState.PAUSED) return
            when (state) {
                NativePlayerState.IDLE -> if (!completionHandled) _playerState.tryEmit(PlayerState.IDLE)
                NativePlayerState.OPENING,
                NativePlayerState.BUFFERING -> _playerState.tryEmit(PlayerState.BUFFERING)
                NativePlayerState.PLAYING -> {
                    _playerState.tryEmit(PlayerState.PLAYING)
                    mediaSession.update(
                        _currentMediaItem.value,
                        _position.value.inWholeMilliseconds / 1000.0,
                        _duration.value.inWholeMilliseconds / 1000.0,
                        true)
                }
                NativePlayerState.PAUSED -> {
                    _playerState.tryEmit(PlayerState.PAUSED)
                    mediaSession.update(
                        _currentMediaItem.value,
                        _position.value.inWholeMilliseconds / 1000.0,
                        _duration.value.inWholeMilliseconds / 1000.0,
                        false)
                }
                NativePlayerState.ENDED -> scope.launch {
                    lock.withLock {
                        if (!disposed && token == generation && !completionHandled) {
                            completionHandled = true
                            onMediaEndedLocked()
                        }
                    }
                }
            }
        }

        override fun onTime(positionMs: Long) {
            if (disposed || token != generation || positionMs < 0) return
            _position.tryEmit(positionMs.milliseconds)
            mediaSession.update(
                _currentMediaItem.value,
                positionMs / 1000.0,
                _duration.value.inWholeMilliseconds / 1000.0,
                _playerState.value == PlayerState.PLAYING)
        }

        override fun onDuration(durationMs: Long) {
            if (disposed || token != generation || durationMs <= 0) return
            _duration.tryEmit(durationMs.milliseconds)
        }

        override fun onError(message: String) {
            scope.launch {
                lock.withLock {
                    if (disposed || token != generation) return@withLock

                    retireNativeMediaLocked()
                    if (!playRequested || interrupted || inBackground) return@withLock
                    if (canRetryAfterResume) {
                        canRetryAfterResume = false
                        resumePlaybackLocked()
                    } else {
                        playRequested = false
                        _playerState.value = PlayerState.IDLE
                        _error.tryEmit(IllegalStateException("VLC playback error: $message"))
                    }
                }
            }
        }
    }

    init {
        engine.setListener(listenerFor(generation))
        mediaSession.configure(
            onPlay = { scope.launch { play() } },
            onPause = { scope.launch { pause() } },
            onSeek = { seconds -> scope.launch { seekTo(seconds.seconds) } },
            onNext = { scope.launch { skipToNext() } },
            onPrevious = { scope.launch { skipToPrevious() } })
        mediaSession.observePlaybackEnvironment { event ->
            scope.launch(start = CoroutineStart.UNDISPATCHED) { onPlaybackEnvironmentChanged(event) }
        }
    }

    internal suspend fun onPlaybackEnvironmentChanged(event: PlaybackEnvironmentEvent) = lock.withLock {
        if (disposed) return@withLock
        when (event) {
            PlaybackEnvironmentEvent.InterruptionBegan -> {
                if (interrupted) return@withLock
                interrupted = true
                retireNativeMediaLocked()
            }
            PlaybackEnvironmentEvent.InterruptionResumable, PlaybackEnvironmentEvent.InterruptionEnded -> {
                if (!interrupted) return@withLock
                interrupted = false
                if (playRequested && event == PlaybackEnvironmentEvent.InterruptionResumable) {
                    canRetryAfterResume = true
                    resumePlaybackLocked()
                } else {
                    playRequested = false
                }
            }
            PlaybackEnvironmentEvent.Background -> {
                inBackground = true
                foregroundCheck?.cancel()
            }
            PlaybackEnvironmentEvent.Foreground -> {
                if (!inBackground) return@withLock
                inBackground = false
                canRetryAfterResume = true
                if (playRequested && !interrupted) checkForegroundPlaybackLocked()
            }
            PlaybackEnvironmentEvent.MediaServicesReset -> {
                playRequested = false
                interrupted = false
                canRetryAfterResume = true
                retireNativeMediaLocked()
            }
        }
    }

    private fun retireNativeMediaLocked() {
        cancelPendingSkipLocked()
        foregroundCheck?.cancel()
        generation++
        pendingStartMs = _position.value.inWholeMilliseconds
        if (engineHasMedia) {
            engine.setListener(null)
            engine.stop()
        }
        engineHasMedia = false
        _bufferingPosition.value = Duration.ZERO
        if (_currentMediaItem.value != null) _playerState.value = PlayerState.PAUSED
        mediaSession.update(_currentMediaItem.value, pendingStartMs / 1000.0,
            _duration.value.inWholeMilliseconds / 1000.0, false)
    }

    private fun checkForegroundPlaybackLocked() {
        if (pendingSkip == null && (!engineHasMedia || _playerState.value == PlayerState.PAUSED ||
                _playerState.value == PlayerState.IDLE)) {
            if (engineHasMedia) retireNativeMediaLocked()
            resumePlaybackLocked()
            return
        }
        val token = generation
        val position = _position.value
        foregroundCheck?.cancel()
        foregroundCheck = scope.launch {
            delay(2_400)
            lock.withLock {
                if (disposed || token != generation || !playRequested || interrupted || inBackground ||
                    _position.value != position) return@withLock
                foregroundCheck = null
                canRetryAfterResume = false
                retireNativeMediaLocked()
                resumePlaybackLocked()
            }
        }
    }

    private fun resumePlaybackLocked() {
        if (interrupted) return
        mediaSession.activate()
        if (engineHasMedia) engine.play() else loadCurrentIntoEngineLocked(autoPlay = true)
    }

    /** Loads [currentPlaylist] at [currentIndex] into the engine. Caller holds [lock]. */
    private fun loadCurrentIntoEngineLocked(autoPlay: Boolean) {
        cancelPendingSkipLocked()
        val item = currentPlaylist.getOrNull(currentIndex) ?: return
        playRequested = autoPlay
        if (interrupted) {
            _playerState.value = PlayerState.PAUSED
            return
        }
        generation++
        completionHandled = false
        engine.setListener(listenerFor(generation))
        val startMs = pendingStartMs
        pendingStartMs = 0L
        engineHasMedia = true
        _playerState.tryEmit(PlayerState.BUFFERING)
        _position.tryEmit(startMs.milliseconds)
        _bufferingPosition.tryEmit(Duration.ZERO)
        _duration.tryEmit(item.duration)
        engine.load(item.url, autoPlay, startMs)
    }

    /** Switches to [index] and starts it. Caller holds [lock]. */
    private fun playIndexLocked(index: Int) {
        selectIndexLocked(index)
        _playerState.tryEmit(PlayerState.BUFFERING)
        val item = currentPlaylist[currentIndex]
        _currentMediaItem.tryEmit(item)
        mediaSession.update(item, 0.0, item.duration.inWholeMilliseconds / 1000.0, false)
        pendingStartMs = 0L
        _position.value = Duration.ZERO
        loadCurrentIntoEngineLocked(autoPlay = true)
    }

    private fun cancelPendingSkipLocked() {
        pendingSkip?.cancel()
        pendingSkip = null
    }

    /** Start an isolated skip immediately, coalescing commands while a load is opening. */
    private fun skipToIndexLocked(index: Int) {
        if (pendingSkip == null && _playerState.value != PlayerState.BUFFERING) {
            playIndexLocked(index)
            return
        }
        if (pendingSkip == null) {
            generation++
            engineHasMedia = false
            engine.stop()
        }
        selectIndexLocked(index)
        val item = currentPlaylist[currentIndex]
        pendingStartMs = 0L
        _position.value = Duration.ZERO
        _bufferingPosition.value = Duration.ZERO
        _duration.value = item.duration
        _currentMediaItem.value = item
        _playerState.value = PlayerState.BUFFERING
        mediaSession.update(item, 0.0, item.duration.inWholeMilliseconds / 1000.0, false)

        cancelPendingSkipLocked()
        pendingSkip = scope.launch {
            delay(85)
            lock.withLock {
                if (disposed || pendingSkip != coroutineContext[Job]) return@withLock
                pendingSkip = null
                loadCurrentIntoEngineLocked(autoPlay = true)
            }
        }
    }

    private fun selectIndexLocked(index: Int) {
        val selected = currentPlaylist[index]
        val priorityIndex = priorityQueue.indexOfFirst { it === selected }
        if (priorityIndex >= 0) priorityQueue.subList(0, priorityIndex + 1).clear()
        currentIndex = index
        if (priorityQueue.isNotEmpty() && placePriorityAfterSelectionLocked(selected)) {
            _playlist.value = currentPlaylist.toList()
        }
    }

    private fun MediaItem.isPriority() = priorityQueue.any { it === this }

    /** Keep the manual queue together when shuffle changes or the user jumps to a track. */
    private fun placePriorityAfterSelectionLocked(selected: MediaItem): Boolean {
        if (priorityQueue.isEmpty()) return false
        if (priorityQueue.indices.all { currentPlaylist.getOrNull(currentIndex + 1 + it) === priorityQueue[it] })
            return false

        removePendingFrom(currentPlaylist)
        currentIndex = currentPlaylist.indexOfOccurrence(selected)
        currentPlaylist.addAll(currentIndex + 1, priorityQueue)
        return true
    }

    private fun removePendingFrom(playlist: MutableList<MediaItem>) {
        if (priorityQueue.isEmpty()) return
        val pendingByUrl = priorityQueue.groupBy { it.url }
        playlist.removeAll { item -> pendingByUrl[item.url]?.any { it === item } == true }
    }

    private fun onMediaEndedLocked() {
        if (disposed || currentPlaylist.isEmpty()) return
        _completion.tryEmit(Unit)
        when {
            _loopState.value == LoopState.ONE -> playIndexLocked(currentIndex.coerceAtLeast(0))
            currentIndex < currentPlaylist.lastIndex -> playIndexLocked(currentIndex + 1)
            _loopState.value == LoopState.ALL -> playIndexLocked(0)
            else -> {
                playRequested = false
                _playerState.tryEmit(PlayerState.COMPLETED)
                engineHasMedia = false
            }
        }
    }

    override suspend fun play() {
        lock.withLock {
            if (disposed || currentPlaylist.isEmpty()) return
            interrupted = false
            playRequested = true
            if (currentIndex !in currentPlaylist.indices) {
                currentIndex = 0
                _currentMediaItem.tryEmit(currentPlaylist[0])
            }
            resumePlaybackLocked()
        }
    }

    override suspend fun pause() {
        lock.withLock {
            if (disposed) return
            val wasPlaying = playRequested
            playRequested = false
            if (pendingSkip != null || _playerState.value == PlayerState.BUFFERING) {
                retireNativeMediaLocked()
            } else if (wasPlaying || _playerState.value == PlayerState.COMPLETED) {
                engine.pause()
                _playerState.value = PlayerState.PAUSED
            }
        }
    }

    override suspend fun stop() {
        lock.withLock {
            if (disposed) return
            playRequested = false
            cancelPendingSkipLocked()
            generation++
            engine.stop()
            mediaSession.deactivate()
            mediaSession.update(
                _currentMediaItem.value,
                0.0,
                _duration.value.inWholeMilliseconds / 1000.0,
                false)
            engineHasMedia = false
            pendingStartMs = 0L
            _position.tryEmit(Duration.ZERO)
            _playerState.tryEmit(PlayerState.IDLE)
        }
    }

    override suspend fun seekTo(position: Duration) {
        lock.withLock {
            if (disposed) return
            val maxMs = _duration.value.inWholeMilliseconds
            val targetMs = if (maxMs > 0) {
                position.inWholeMilliseconds.coerceIn(0, maxMs)
            } else {
                position.inWholeMilliseconds.coerceAtLeast(0)
            }
            if (engineHasMedia) engine.seekTo(targetMs) else pendingStartMs = targetMs
            _position.tryEmit(targetMs.milliseconds)
        }
    }

    override suspend fun loop(state: LoopState) {
        lock.withLock {
            if (disposed) return
            _loopState.tryEmit(state)
        }
    }

    override suspend fun shuffle(enabled: Boolean) {
        lock.withLock {
            if (disposed || currentPlaylist.isEmpty() || shuffleEnabled == enabled) return

            val currentItem = currentPlaylist.getOrNull(currentIndex)
            val rebuilt = if (enabled) {
                if (currentItem != null) {
                    val remaining = originalPlaylist.toMutableList()
                    val index = remaining.indexOfOccurrence(currentItem)
                    if (index >= 0) remaining.removeAt(index)
                    listOf(currentItem) + remaining.shuffled()
                } else {
                    originalPlaylist.shuffled()
                }
            } else {
                originalPlaylist.toList()
            }

            currentPlaylist.clear()
            currentPlaylist.addAll(rebuilt)
            shuffleEnabled = enabled
            _shuffleMode.tryEmit(enabled)
            currentIndex = currentPlaylist.indexOfOccurrence(currentItem).coerceAtLeast(0)
            currentItem?.let { placePriorityAfterSelectionLocked(it) }
            _playlist.tryEmit(currentPlaylist.toList())
            _currentMediaItem.tryEmit(currentPlaylist.getOrNull(currentIndex))
        }
    }

    override suspend fun replacePlaylistKeepingCurrent(
        expectedUrls: List<String>,
        playlist: List<MediaItem>,
    ): Boolean = lock.withLock {
        if (disposed) return@withLock false
        fun isManual(item: MediaItem) = manualAdditions.any { it === item }
        val currentUrls = currentPlaylist.filterNot(::isManual).map { it.url }
        if (currentUrls != expectedUrls &&
            (!shuffleEnabled || currentUrls.sorted() != expectedUrls.sorted())) return@withLock false
        val current = currentPlaylist.getOrNull(currentIndex) ?: return@withLock false
        val anchor = if (isManual(current)) {
            currentPlaylist.take(currentIndex).lastOrNull { !isManual(it) }
        } else current
        val occurrence = originalPlaylist.take(originalPlaylist.indexOfOccurrence(anchor).coerceAtLeast(0))
            .count { !isManual(it) && it.url == anchor?.url }
        val matchingIndices = playlist.indices.filter { playlist[it].url == anchor?.url }
        val anchorIndex = matchingIndices.getOrNull(occurrence) ?: matchingIndices.firstOrNull() ?: -1
        if (anchor != null && anchorIndex < 0) return@withLock false
        val history = currentPlaylist.filter { isManual(it) && !it.isPriority() && it !== current }
        originalPlaylist.clear()
        originalPlaylist.addAll(playlist)
        if (anchorIndex >= 0 && anchor != null) originalPlaylist[anchorIndex] = anchor
        val selectedIndex = if (isManual(current)) {
            originalPlaylist.addAll(anchorIndex + 1, history + current)
            anchorIndex + 1 + history.size
        } else {
            originalPlaylist.addAll(anchorIndex, history)
            anchorIndex + history.size
        }
        originalPlaylist.addAll(selectedIndex + 1, priorityQueue)
        currentPlaylist.clear()
        if (shuffleEnabled) {
            val remaining = originalPlaylist.toMutableList()
            currentPlaylist.add(remaining.removeAt(selectedIndex))
            currentPlaylist.addAll(remaining.shuffled())
            currentIndex = 0
        } else {
            currentPlaylist.addAll(originalPlaylist)
            currentIndex = selectedIndex
        }
        placePriorityAfterSelectionLocked(current)
        // Do not touch engine, generation, position or playback state.
        _playlist.value = currentPlaylist.toList()
        // A very short seed may end before pagination finishes. Explicit pause/stop
        // change the state, so only a natural queue end can resume the new successor.
        if (_playerState.value == PlayerState.COMPLETED && currentIndex < currentPlaylist.lastIndex) {
            playIndexLocked(currentIndex + 1)
        }
        true
    }

    override suspend fun load(
        playlist: List<MediaItem>,
        autoPlay: Boolean,
        startPosition: Int,
    ) = loadPlaylist(playlist, autoPlay, startPosition, shuffle = false)

    override suspend fun loadShuffled(playlist: List<MediaItem>, autoPlay: Boolean, startPosition: Int) =
        loadPlaylist(playlist, autoPlay, startPosition, shuffle = true)

    override suspend fun queueSnapshot(): PlaybackQueueSnapshot = lock.withLock {
        val selected = currentPlaylist.getOrNull(currentIndex)
        val snapshot = originalPlaylist.snapshotFor(selected, shuffleEnabled)
        if (priorityQueue.isEmpty()) return@withLock snapshot
        val indicesByUrl = originalPlaylist.withIndex().groupBy { it.value.url }
        snapshot.copy(priorityIndices = priorityQueue.mapNotNull { item ->
            indicesByUrl[item.url]?.firstOrNull { it.value === item }?.index
        })
    }

    override suspend fun restoreQueue(snapshot: PlaybackQueueSnapshot) =
        loadPlaylist(snapshot.entries, false, snapshot.currentIndex, snapshot.shuffled, snapshot.priorityIndices)

    private suspend fun loadPlaylist(
        playlist: List<MediaItem>, autoPlay: Boolean, startPosition: Int, shuffle: Boolean,
        priorityIndices: List<Int> = emptyList(),
    ) {
        lock.withLock {
            if (disposed) return

            cancelPendingSkipLocked()
            playRequested = false
            originalPlaylist.clear()
            priorityQueue.clear()
            manualAdditions.clear()
            generation++
            originalPlaylist.addAll(playlist)
            currentPlaylist.clear()
            val selectedIndex = if (playlist.isEmpty()) -1 else startPosition.coerceIn(0, playlist.lastIndex)
            shuffleEnabled = shuffle && selectedIndex >= 0
            if (shuffleEnabled) {
                val remaining = playlist.toMutableList()
                currentPlaylist.add(remaining.removeAt(selectedIndex))
                currentPlaylist.addAll(remaining.shuffled())
            } else {
                currentPlaylist.addAll(playlist)
            }
            currentIndex = if (shuffleEnabled) 0 else selectedIndex
            priorityIndices.distinct().filter { it != selectedIndex }.mapNotNullTo(priorityQueue) {
                originalPlaylist.getOrNull(it)
            }
            playlist.getOrNull(selectedIndex)?.let { placePriorityAfterSelectionLocked(it) }
            _shuffleMode.tryEmit(shuffleEnabled)
            _playlist.tryEmit(currentPlaylist.toList())

            if (!autoPlay || currentPlaylist.isEmpty()) engine.stop()
            engineHasMedia = false
            pendingStartMs = 0L
            _position.tryEmit(Duration.ZERO)
            _bufferingPosition.tryEmit(Duration.ZERO)

            if (currentPlaylist.isEmpty()) {
                currentIndex = -1
                _currentMediaItem.tryEmit(null)
                _playerState.tryEmit(PlayerState.IDLE)
                _duration.tryEmit(Duration.ZERO)
                mediaSession.update(null, 0.0, 0.0, false)
                return
            }

            _currentMediaItem.tryEmit(currentPlaylist[currentIndex])
            _duration.tryEmit(currentPlaylist[currentIndex].duration)
            mediaSession.update(
                _currentMediaItem.value,
                0.0,
                _duration.value.inWholeMilliseconds / 1000.0,
                false)

            if (autoPlay) {
                loadCurrentIntoEngineLocked(autoPlay = true)
            } else {
                _playerState.tryEmit(PlayerState.PAUSED)
            }
        }
    }

    override suspend fun addMediaItem(mediaItem: MediaItem) = addMediaItems(listOf(mediaItem))

    override suspend fun addMediaItems(mediaItems: List<MediaItem>) = enqueueLocked(mediaItems, playNext = false)

    override suspend fun appendAutomaticMediaItems(mediaItems: List<MediaItem>) {
        lock.withLock {
            if (disposed || mediaItems.isEmpty()) return
            originalPlaylist.addAll(mediaItems)
            currentPlaylist.addAll(mediaItems)
            _playlist.value = currentPlaylist.toList()
        }
    }

    override suspend fun insertMediaItemAtNextIndex(mediaItem: MediaItem) =
        insertMediaItemsAtNextIndex(listOf(mediaItem))

    override suspend fun insertMediaItemsAtNextIndex(mediaItems: List<MediaItem>) =
        enqueueLocked(mediaItems, playNext = true)

    private suspend fun enqueueLocked(mediaItems: List<MediaItem>, playNext: Boolean) = lock.withLock {
        if (disposed || mediaItems.isEmpty()) return@withLock
        val selected = currentPlaylist.getOrNull(currentIndex)
        val additions = mediaItems.map { item ->
            val existing = if (playNext) priorityQueue.indexOfFirst { it.url == item.url } else -1
            if (existing >= 0) {
                priorityQueue.removeAt(existing)
            } else {
                item.copy().also {
                    originalPlaylist.add(it)
                    currentPlaylist.add(it)
                    manualAdditions.add(it)
                }
            }
        }
        priorityQueue.addAll(if (playNext) 0 else priorityQueue.size, additions)
        if (selected == null) {
            currentIndex = 0
            val first = currentPlaylist.first()
            priorityQueue.removeAll { it === first }
            _currentMediaItem.value = first
            _duration.value = first.duration
        }
        val current = currentPlaylist[currentIndex]
        removePendingFrom(originalPlaylist)
        originalPlaylist.addAll(originalPlaylist.indexOfOccurrence(current) + 1, priorityQueue)
        placePriorityAfterSelectionLocked(current)
        _playlist.value = currentPlaylist.toList()
    }

    override suspend fun removeMediaItem(mediaItem: MediaItem) {
        lock.withLock {
            if (disposed || currentPlaylist.isEmpty()) return

            originalPlaylist.removeAll { it.url == mediaItem.url }
            priorityQueue.removeAll { it.url == mediaItem.url }
            manualAdditions.removeAll { it.url == mediaItem.url }
            val currentUrl = _currentMediaItem.value?.url
            val removedCurrent = currentUrl == mediaItem.url
            if (removedCurrent) {
                cancelPendingSkipLocked()
                generation++
            }
            val removalIndices = currentPlaylist.withIndex()
                .filter { it.value.url == mediaItem.url }
                .map { it.index }
            if (removalIndices.isEmpty()) return

            // Items before the playing one shift it down, so keep the index on the same item.
            val removedBefore = removalIndices.count { it < currentIndex }
            removalIndices.asReversed().forEach { currentPlaylist.removeAt(it) }

            if (currentPlaylist.isEmpty()) {
                currentIndex = -1
                _currentMediaItem.tryEmit(null)
                engine.stop()
                engineHasMedia = false
                _playerState.tryEmit(PlayerState.IDLE)
            } else if (removedCurrent) {
                currentIndex = currentIndex.coerceIn(0, currentPlaylist.lastIndex)
                _currentMediaItem.tryEmit(currentPlaylist[currentIndex])
                engine.stop()
                engineHasMedia = false
                _playerState.tryEmit(PlayerState.IDLE)
            } else {
                currentIndex = (currentIndex - removedBefore).coerceIn(0, currentPlaylist.lastIndex)
            }

            _playlist.tryEmit(currentPlaylist.toList())
        }
    }

    override suspend fun moveMediaItem(fromIndex: Int, toIndex: Int) {
        lock.withLock {
            if (disposed) return
            if (fromIndex !in currentPlaylist.indices || toIndex !in currentPlaylist.indices || fromIndex == toIndex) return

            val selected = currentPlaylist[currentIndex]
            val item = currentPlaylist.removeAt(fromIndex)
            currentPlaylist.add(toIndex, item)
            currentIndex = currentPlaylist.indexOfOccurrence(selected)

            if (priorityQueue.isNotEmpty()) {
                val ordered = currentPlaylist.filter { it.isPriority() }
                priorityQueue.clear()
                priorityQueue.addAll(ordered)
                placePriorityAfterSelectionLocked(selected)
            }
            if (!shuffleEnabled) {
                originalPlaylist.clear()
                originalPlaylist.addAll(currentPlaylist)
            }

            _playlist.tryEmit(currentPlaylist.toList())
            _currentMediaItem.tryEmit(currentPlaylist.getOrNull(currentIndex))
        }
    }

    override suspend fun skipToNext() {
        lock.withLock {
            if (disposed || currentPlaylist.isEmpty()) return
            skipToIndexLocked((currentIndex + 1).coerceAtMost(currentPlaylist.lastIndex))
        }
    }

    override suspend fun continueAfterQueueEnd(expectedUrl: String) {
        lock.withLock {
            if (!disposed && _playerState.value == PlayerState.COMPLETED &&
                _currentMediaItem.value?.url == expectedUrl && currentIndex < currentPlaylist.lastIndex) {
                playIndexLocked(currentIndex + 1)
            }
        }
    }

    override suspend fun skipToPrevious() {
        lock.withLock {
            if (disposed || currentPlaylist.isEmpty()) return
            skipToIndexLocked((currentIndex - 1).coerceAtLeast(0))
        }
    }

    override suspend fun jumpTo(index: Int) {
        lock.withLock {
            if (disposed || index !in currentPlaylist.indices) return
            playIndexLocked(index)
        }
    }

    override suspend fun setVolume(volume: Float) {
        lock.withLock {
            if (disposed) return
            val clamped = volume.coerceIn(0f, 1f)
            engine.setVolume(clamped)
            _volume.tryEmit(clamped)
        }
    }

    override suspend fun setPlaybackSpeed(speed: Float) {
        lock.withLock {
            if (disposed) return
            val clamped = speed.coerceIn(0.25f, 4f)
            engine.setRate(clamped)
            _playbackSpeed.tryEmit(clamped)
        }
    }

    override fun isDisposed(): Boolean = disposed

    override fun dispose() {
        if (disposed) return
        disposed = true
        engine.setListener(null)
        engine.destroy()
        mediaSession.deactivate()
        mediaSession.clear()
        scope.cancel()

        originalPlaylist.clear()
        currentPlaylist.clear()
        priorityQueue.clear()
        manualAdditions.clear()
        currentIndex = -1
        engineHasMedia = false

        _playerState.tryEmit(PlayerState.IDLE)
        _currentMediaItem.tryEmit(null)
        _playlist.tryEmit(emptyList())
        _duration.tryEmit(Duration.ZERO)
        _position.tryEmit(Duration.ZERO)
        _bufferingPosition.tryEmit(Duration.ZERO)
    }
}
