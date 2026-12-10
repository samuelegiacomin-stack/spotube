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

package org.spotube.spotube.core.playback

import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.spotube.core.audioplayer.AudioPlayerQueue
import org.spotube.spotube.core.audioplayer.QueueCollectionEntry
import org.spotube.spotube.core.audioplayer.QueueEntry
import org.spotube.spotube.modules.album.AlbumRepository
import org.spotube.spotube.modules.artist.ArtistRepository
import org.spotube.spotube.modules.blacklist.BlacklistRepository
import org.spotube.spotube.modules.playlist.PlaylistRepository
import org.spotube.spotube.modules.saved_tracks.SavedTracksRepository
import org.spotube.spotube.core.remote.RemoteCollectionType
import kotlin.random.Random
import org.spotube.spotube.core.network.DeviceConnectivity
import org.spotube.spotube.modules.downloads.DownloadManager

class CollectionPlaybackHelper(
    private val albumRepository: AlbumRepository,
    private val playlistRepository: PlaylistRepository,
    private val savedTracksRepository: SavedTracksRepository,
    private val artistRepository: ArtistRepository,
    private val audioPlayerQueue: AudioPlayerQueue,
    private val blacklistRepository: BlacklistRepository,
    private val downloadManager: DownloadManager,
) {
    private val progressive = ProgressiveCollectionPlayback(audioPlayerQueue, ::filterPlayable)

    private suspend fun filterPlayable(tracks: List<MetadataTrack>): List<QueueEntry> {
        val trackIds = blacklistRepository.getTracksSnapshot().map { it.id }.toSet()
        val artistIds = blacklistRepository.getArtistsSnapshot().map { it.id }.toSet()
        return tracks.filterNot { isTrackBlacklisted(it, trackIds, artistIds) }
            .map { QueueEntry.StreamingTrack(track = it, url = "") }
    }

    suspend fun playAlbum(albumId: String, shuffle: Boolean = false) {
        if (!shuffle && audioPlayerQueue.isAlbumPlaying(albumId)) return
        val playShuffled = shuffle || audioPlayerQueue.isShuffling
        val collection = QueueCollectionEntry.Album(albumId)
        if (progressive.play(collection, playShuffled) { albumRepository.getAlbumTracks(albumId, it) }) return
        val entries = fetchAllAlbumTracks(albumId)
        if (entries.isNotEmpty()) {
            val start = if (playShuffled) Random.nextInt(entries.size) else 0
            audioPlayerQueue.loadCollection(entries, start, collection, playShuffled)
        }
    }

    suspend fun addAlbumToQueue(albumId: String) {
        val entries = fetchAllAlbumTracks(albumId)
        if (entries.isNotEmpty()) {
            audioPlayerQueue.addAllToQueue(
                entries,
                collectionEntry = QueueCollectionEntry.Album(albumId))
        }
    }

    suspend fun playAlbumNext(albumId: String) {
        val entries = fetchAllAlbumTracks(albumId)
        if (entries.isNotEmpty()) {
            audioPlayerQueue.addAllAfterCurrent(entries)
        }
    }

    suspend fun playAlbumFromTrack(albumId: String, track: MetadataTrack) {
        // Tapping an item already in this collection must not refetch every page first.
        if (audioPlayerQueue.isAlbumPlaying(albumId)) {
            val queueIndex = audioPlayerQueue.getQueue().indexOfFirst { entry ->
                (entry as? QueueEntry.StreamingTrack)?.track?.matchesTrack(track) == true
            }
            if (queueIndex >= 0) {
                audioPlayerQueue.jumpTo(queueIndex)
                return
            }
        }
        if (progressive.play(QueueCollectionEntry.Album(albumId), audioPlayerQueue.isShuffling, track) { albumRepository.getAlbumTracks(albumId, it) }) return
        val entries = fetchAllAlbumTracks(albumId)
        if (entries.isEmpty()) return

        val startPosition = entries.indexOfFirst { entry ->
            (entry as? QueueEntry.StreamingTrack)?.track?.matchesTrack(track) == true
        }.coerceAtLeast(0)

        audioPlayerQueue.loadCollection(entries, startPosition, QueueCollectionEntry.Album(albumId), audioPlayerQueue.isShuffling)
    }

    suspend fun playPlaylist(playlistId: String, shuffle: Boolean = false) {
        if (!DeviceConnectivity.online.value) {
            playOfflinePlaylist(playlistId, shuffle)
            return
        }
        if (!shuffle && audioPlayerQueue.isPlaylistPlaying(playlistId)) return
        val playShuffled = shuffle || audioPlayerQueue.isShuffling
        val collection = QueueCollectionEntry.Playlist(playlistId)
        if (progressive.play(collection, playShuffled) { playlistRepository.getPlaylistTracks(playlistId, it) }) return
        val entries = fetchAllPlaylistTracks(playlistId)
        if (entries.isNotEmpty()) {
            val start = if (playShuffled) Random.nextInt(entries.size) else 0
            audioPlayerQueue.loadCollection(entries, start, collection, playShuffled)
        }
    }

    suspend fun addPlaylistToQueue(playlistId: String, offline: Boolean = !DeviceConnectivity.online.value) {
        val entries = if (offline) fetchOfflinePlaylistTracks(playlistId) else fetchAllPlaylistTracks(playlistId)
        if (entries.isNotEmpty()) {
            audioPlayerQueue.addAllToQueue(
                entries,
                collectionEntry = QueueCollectionEntry.Playlist(playlistId))
        }
    }

    suspend fun playPlaylistNext(playlistId: String) {
        val entries = if (DeviceConnectivity.online.value) fetchAllPlaylistTracks(playlistId)
            else fetchOfflinePlaylistTracks(playlistId)
        if (entries.isNotEmpty()) {
            audioPlayerQueue.addAllAfterCurrent(entries)
        }
    }

    suspend fun playPlaylistFromTrack(playlistId: String, track: MetadataTrack) {
        if (!DeviceConnectivity.online.value) {
            playOfflinePlaylist(playlistId, startTrack = track)
            return
        }
        // Tapping an item already in this collection must not refetch every page first.
        if (audioPlayerQueue.isPlaylistPlaying(playlistId)) {
            val queueIndex = audioPlayerQueue.getQueue().indexOfFirst { entry ->
                (entry as? QueueEntry.StreamingTrack)?.track?.matchesTrack(track) == true
            }
            if (queueIndex >= 0) {
                audioPlayerQueue.jumpTo(queueIndex)
                return
            }
        }
        if (progressive.play(QueueCollectionEntry.Playlist(playlistId), audioPlayerQueue.isShuffling, track) { playlistRepository.getPlaylistTracks(playlistId, it) }) return
        val entries = fetchAllPlaylistTracks(playlistId)
        if (entries.isEmpty()) return

        val startPosition = entries.indexOfFirst { entry ->
            (entry as? QueueEntry.StreamingTrack)?.track?.matchesTrack(track) == true
        }.coerceAtLeast(0)

        audioPlayerQueue.loadCollection(entries, startPosition, QueueCollectionEntry.Playlist(playlistId), audioPlayerQueue.isShuffling)
    }

    suspend fun playOfflinePlaylist(playlistId: String, shuffle: Boolean = false, startTrack: MetadataTrack? = null) {
        val entries = fetchOfflinePlaylistTracks(playlistId)
        if (entries.isEmpty()) return
        val playShuffled = shuffle || audioPlayerQueue.isShuffling
        val start = if (startTrack != null) {
            entries.indexOfFirst { it.track.matchesTrack(startTrack) }.takeIf { it >= 0 } ?: return
        } else if (playShuffled) Random.nextInt(entries.size) else 0
        audioPlayerQueue.loadCollection(entries, start, QueueCollectionEntry.Playlist(playlistId), playShuffled)
    }

    private suspend fun fetchOfflinePlaylistTracks(playlistId: String): List<QueueEntry.StreamingTrack> {
        val (_, tracks) = playlistRepository.getOfflinePlaylist(playlistId) ?: return emptyList()
        return offlineEntries(tracks.map { it.track })
    }

    internal suspend fun offlineEntries(tracks: List<MetadataTrack>): List<QueueEntry.StreamingTrack> {
        val paths = downloadManager.downloadedTrackPaths(tracks.map { it.id }.toSet())
        return filterPlayable(tracks).filterIsInstance<QueueEntry.StreamingTrack>()
            .mapNotNull { entry -> paths[entry.track.id]?.let { entry.copy(url = it) } }
    }

    suspend fun playSavedTracks(shuffle: Boolean = false) {
        if (!shuffle && audioPlayerQueue.isSavedTracksPlaying()) return
        val playShuffled = shuffle || audioPlayerQueue.isShuffling
        val collection = QueueCollectionEntry.SavedTracks
        if (progressive.play(collection, playShuffled) { savedTracksRepository.getSavedTracks(it) }) return
        val entries = fetchAllSavedTracks()
        if (entries.isNotEmpty()) {
            val start = if (playShuffled) Random.nextInt(entries.size) else 0
            audioPlayerQueue.loadCollection(entries, start, collection, playShuffled)
        }
    }

    suspend fun playArtistTopTracks(artistId: String) {
        val entries = fetchArtistTopTracks(artistId)
        if (entries.isNotEmpty()) {
            audioPlayerQueue.load(
                entries = entries,
                autoPlay = true,
                startPosition = 0,
                collectionEntry = null)
        }
    }

    suspend fun addArtistTopTracksToQueue(artistId: String) {
        val entries = fetchArtistTopTracks(artistId)
        if (entries.isNotEmpty()) {
            audioPlayerQueue.addAllToQueue(entries)
        }
    }

    suspend fun playArtistTopTracksNext(artistId: String) {
        val entries = fetchArtistTopTracks(artistId)
        if (entries.isNotEmpty()) {
            audioPlayerQueue.addAllAfterCurrent(entries)
        }
    }

    suspend fun addSavedTracksToQueue() {
        val entries = fetchAllSavedTracks()
        if (entries.isNotEmpty()) {
            audioPlayerQueue.addAllToQueue(
                entries,
                collectionEntry = QueueCollectionEntry.SavedTracks)
        }
    }

    suspend fun playSavedTracksFromTrack(track: MetadataTrack) {
        if (audioPlayerQueue.isSavedTracksPlaying()) {
            val index = audioPlayerQueue.getQueue().indexOfFirst {
                (it as? QueueEntry.StreamingTrack)?.track?.matchesTrack(track) == true
            }
            if (index >= 0) {
                audioPlayerQueue.jumpTo(index)
                return
            }
        }
        if (progressive.play(QueueCollectionEntry.SavedTracks, audioPlayerQueue.isShuffling, track) { savedTracksRepository.getSavedTracks(it) }) return
        val entries = fetchAllSavedTracks()
        if (entries.isEmpty()) return

        val queue = audioPlayerQueue.getQueue()
        val queueIndex = queue.indexOfFirst { entry ->
            (entry as? QueueEntry.StreamingTrack)?.track?.matchesTrack(track) == true
        }
        if (queueIndex >= 0) {
            audioPlayerQueue.jumpTo(queueIndex)
            return
        }

        val startPosition = entries.indexOfFirst { entry ->
            (entry as? QueueEntry.StreamingTrack)?.track?.matchesTrack(track) == true
        }.coerceAtLeast(0)

        audioPlayerQueue.loadCollection(entries, startPosition, QueueCollectionEntry.SavedTracks, audioPlayerQueue.isShuffling)
    }

    private suspend fun fetchAllAlbumTracks(albumId: String): List<QueueEntry> {
        val allTracks = loadCollectionPages { albumRepository.getAlbumTracks(albumId, it) }

        val blacklistedTrackIds = blacklistRepository.getTracksSnapshot().map { it.id }.toSet()
        val blacklistedArtistIds = blacklistRepository.getArtistsSnapshot().map { it.id }.toSet()

        val filteredTracks = allTracks.filter { track ->
            !isTrackBlacklisted(track, blacklistedTrackIds, blacklistedArtistIds)
        }
        return filteredTracks.map { track ->
            QueueEntry.StreamingTrack(track = track, url = "")
        }
    }

    private suspend fun fetchAllPlaylistTracks(playlistId: String): List<QueueEntry> {
        val allTracks = loadCollectionPages { playlistRepository.getPlaylistTracks(playlistId, it) }

        val blacklistedTracks = blacklistRepository.getTracksSnapshot()
        val blacklistedArtists = blacklistRepository.getArtistsSnapshot()
        val blacklistedTrackIds = blacklistedTracks.map { it.id }.toSet()
        val blacklistedArtistIds = blacklistedArtists.map { it.id }.toSet()

        val filteredTracks = allTracks.filter { track ->
            !isTrackBlacklisted(track, blacklistedTrackIds, blacklistedArtistIds)
        }
        
        return filteredTracks.map { track ->
            QueueEntry.StreamingTrack(track = track, url = "")
        }
    }

    /**
     * Resolves the tracks of a collection without loading them into the local
     * queue — used to suggest a collection into a jam session from a guest.
     */
    suspend fun resolveCollectionTracks(type: RemoteCollectionType, id: String): List<MetadataTrack> =
        when (type) {
            RemoteCollectionType.Playlist -> fetchAllPlaylistTracks(id).asTracks()
            RemoteCollectionType.Album -> fetchAllAlbumTracks(id).asTracks()
            RemoteCollectionType.ArtistTopTracks -> fetchArtistTopTracks(id).asTracks()
            RemoteCollectionType.SavedTracks -> fetchAllSavedTracks().asTracks()
        }

    private fun List<QueueEntry>.asTracks(): List<MetadataTrack> =
        mapNotNull { (it as? QueueEntry.StreamingTrack)?.track }

    private suspend fun fetchAllSavedTracks(): List<QueueEntry> {
        val allTracks = loadCollectionPages { savedTracksRepository.getSavedTracks(it) }

        val blacklistedTrackIds = blacklistRepository.getTracksSnapshot().map { it.id }.toSet()
        val blacklistedArtistIds = blacklistRepository.getArtistsSnapshot().map { it.id }.toSet()

        val filteredTracks = allTracks.filter { track ->
            !isTrackBlacklisted(track, blacklistedTrackIds, blacklistedArtistIds)
        }
        return filteredTracks.map { track ->
            QueueEntry.StreamingTrack(track = track, url = "")
        }
    }

    private suspend fun fetchArtistTopTracks(artistId: String): List<QueueEntry> {
        val tracks = artistRepository.topTracks(artistId).orEmpty()
        val blacklistedTrackIds = blacklistRepository.getTracksSnapshot().map { it.id }.toSet()
        val blacklistedArtistIds = blacklistRepository.getArtistsSnapshot().map { it.id }.toSet()
        return tracks
            .filter { track -> !isTrackBlacklisted(track, blacklistedTrackIds, blacklistedArtistIds) }
            .map { track -> QueueEntry.StreamingTrack(track = track, url = "") }
    }

    private fun isTrackBlacklisted(
        track: MetadataTrack,
        blacklistedTrackIds: Set<String>,
        blacklistedArtistIds: Set<String>): Boolean {
        return track.id in blacklistedTrackIds || track.artists.any { it.id in blacklistedArtistIds }
    }

    private fun MetadataTrack.matchesTrack(other: MetadataTrack): Boolean {
        if (id.isNotBlank() && other.id.isNotBlank()) {
            return id == other.id
        }

        return title == other.title &&
                durationMs == other.durationMs &&
                album?.id == other.album?.id &&
                artists.map { it.id.ifBlank { it.name } } == other.artists.map { it.id.ifBlank { it.name } }
    }
}
