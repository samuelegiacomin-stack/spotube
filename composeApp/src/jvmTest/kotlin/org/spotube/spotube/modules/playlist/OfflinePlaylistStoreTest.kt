/* Copyright (C) 2026 Spotube Contributors. SPDX-License-Identifier: AGPL-3.0-or-later */
package org.spotube.spotube.modules.playlist

import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class OfflinePlaylistStoreTest {
    @Test
    fun completePlaylistKeepsOrderAndDuplicateDatesAcrossRestartAndPartialReads() = runTest {
        val fs = FileSystem.SYSTEM
        val path = Files.createTempDirectory("spotube-playlist-storage").toOkioPath()
        val playlist = MetadataPlaylist("test/list", "Offline", null, emptyList(), 3, null, null)
        val firstDate = Instant.parse("2026-10-12T10:00:00Z")
        val duplicateDate = Instant.parse("2026-11-18T10:00:00Z")
        val alpha = MetadataTrack("a", "Alpha", 2_000, null, null, emptyList(), null, null, null, null, null, null)
        val beta = alpha.copy(id = "b", title = "Beta")
        val entries = listOf(PlaylistTrackEntry(alpha, firstDate), PlaylistTrackEntry(beta, null),
            PlaylistTrackEntry(alpha, duplicateDate))
        try {
            OfflinePlaylistStore(fs, path).save(playlist, entries, complete = true)
            val reopened = OfflinePlaylistStore(fs, path)
            reopened.save(playlist, entries.take(1), complete = false)
            assertEquals(listOf(playlist), reopened.playlists())
            val stored = assertNotNull(reopened.load(playlist.id)).second
            assertEquals(listOf("a", "b", "a"), stored.items.map { it.id })
            assertEquals(entries.map { it.addedAt?.toString() }, stored.addedAt)
            assertTrue(stored.complete)
        } finally {
            fs.deleteRecursively(path)
        }
    }
}
