/* Copyright (C) 2026 Spotube Contributors
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.spotube.spotube.modules.playlist

import kotlinx.coroutines.test.runTest
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationResult
import org.spotube.plugin_interfaces.plugin_apis.metadata.common.PaginationStrategy
import org.spotube.plugin_interfaces.plugin_apis.metadata.playlist.MetadataPlaylist
import org.spotube.plugin_interfaces.plugin_apis.metadata.track.MetadataTrack
import org.spotube.plugin_interfaces.plugin_apis.metadata.user.MetadataUser
import org.spotube.spotube.modules.library.playlist.scanPlaylistForTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaylistMembershipTest {
    @Test
    fun membershipContinuesPastAnEmptyProviderPage() = runTest {
        val next = PaginationStrategy.Offset(100, 100)
        val requested = mutableListOf<PaginationStrategy>()
        val isMember = scanPlaylistForTrack("spotify:track:track2") { cursor ->
            requested += cursor
            if (cursor == next) PaginationResult(listOf(track("track2")), 101, null)
            else PaginationResult(emptyList(), 101, next)
        }
        assertTrue(isMember)
        assertEquals(listOf<PaginationStrategy>(PaginationStrategy.Offset(0, 100), next), requested)
    }

    @Test
    fun hiddenSuggestionsKeepDatesAndTheProvidersNextPage() {
        val next = PaginationStrategy.Offset(3, 3)
        val page = PaginationResult(
            listOf(track("hide"), track("keep"), track("hide")),
            10,
            next,
            itemAddedAt = listOf("first", "second", "third"),
        )
        val visible = page.withoutHiddenRecommendations(setOf("hide"))
        assertEquals(listOf("keep"), visible.items.map { it.id })
        assertEquals(listOf("second"), visible.itemAddedAt)
        assertEquals(next, visible.nextPagination)
        assertEquals(10, visible.totalCount)
    }

    @Test
    fun onlyAPlaylistOwnedBySpotifyGetsTheDiscoverWeeklyAction() {
        val spotify = MetadataUser("spotify", "spotify", "Spotify", emptyList(), "spotify:user:spotify")
        val playlist = MetadataPlaylist("my-weekly", "Discover Weekly", null, emptyList(), 30, null, spotify)
        assertTrue(playlist.isSpotifyDiscoverWeekly())
        assertFalse(playlist.copy(owner = spotify.copy(id = "friend", externalUri = "spotify:user:friend"))
            .isSpotifyDiscoverWeekly())
        assertFalse(playlist.copy(title = "Other playlist").isSpotifyDiscoverWeekly())
    }

    private fun track(id: String) = MetadataTrack(
        id = id, title = id, durationMs = 0, trackNumber = null, discNumber = null,
        artists = emptyList(), album = null, thumbnails = null, explicit = null,
        popularity = null, isrcCode = null, externalUri = "spotify:track:$id",
    )
}
