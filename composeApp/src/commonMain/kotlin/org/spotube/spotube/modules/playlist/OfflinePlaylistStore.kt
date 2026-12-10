/* Copyright (C) 2026 Spotube Contributors. SPDX-License-Identifier: AGPL-3.0-or-later */
package org.spotube.spotube.modules.playlist

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.encodeUtf8
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.spotube.core.paths.Paths

@Serializable
internal data class OfflinePlaylistTracks(
    val items: List<MetadataTrack>,
    val addedAt: List<String?>,
    val complete: Boolean,
)

/** Metadata for playlists opened on this device. Audio stays in the downloads catalog. */
class OfflinePlaylistStore internal constructor(private val fs: FileSystem, private val directory: Path) {
    constructor(paths: Paths) : this(
        FileSystem.SYSTEM,
        paths.getApplicationDataDirPath().toPath() / "offline-playlists-v1",
    )

    private val mutex = Mutex()
    private val json = Json { ignoreUnknownKeys = true }

    internal suspend fun save(playlist: MetadataPlaylist, entries: List<PlaylistTrackEntry>, complete: Boolean) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                try {
                    fs.createDirectories(directory)
                    val key = playlist.id.encodeUtf8().sha256().hex()
                    val tracks = directory / "$key.tracks"
                    // A first page after restart must not replace a complete offline collection.
                    if (complete || read<OfflinePlaylistTracks>(tracks)?.complete != true) {
                        val snapshot = OfflinePlaylistTracks(
                            items = entries.map(PlaylistTrackEntry::track),
                            addedAt = entries.map { it.addedAt?.toString() },
                            complete = complete,
                        )
                        write(tracks, json.encodeToString(snapshot))
                    }
                    write(directory / "$key.info", json.encodeToString(playlist))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Logger.w(error) { "Could not cache playlist for offline playback" }
                }
            }
        }
    }

    suspend fun playlists(): List<MetadataPlaylist> = withContext(Dispatchers.IO) {
        fs.listOrNull(directory).orEmpty().filter { it.name.endsWith(".info") }
            .mapNotNull { read<MetadataPlaylist>(it) }
            .sortedBy { it.title.lowercase() }
    }

    internal suspend fun load(id: String): Pair<MetadataPlaylist, OfflinePlaylistTracks>? =
        withContext(Dispatchers.IO) {
            val key = id.encodeUtf8().sha256().hex()
            mutex.withLock {
                val playlist = read<MetadataPlaylist>(directory / "$key.info") ?: return@withLock null
                val tracks = read<OfflinePlaylistTracks>(directory / "$key.tracks") ?: return@withLock null
                playlist to tracks
            }
        }

    private inline fun <reified T> read(path: Path): T? = runCatching {
        if (!fs.exists(path)) null else fs.read(path) { json.decodeFromString<T>(readUtf8()) }
    }.getOrNull()

    private fun write(path: Path, contents: String) {
        val temp = directory / (path.name + ".tmp")
        try {
            fs.write(temp) { writeUtf8(contents) }
            fs.atomicMove(temp, path)
        } finally {
            fs.delete(temp, mustExist = false)
        }
    }
}
