package io.github.lynlioss.klang.spotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Test

class SyncProvidersTest {
    @Test fun spotifyIsTheOnlyCatalogAvailableInThisRelease() {
        assertEquals(listOf("spotify", "youtube-music", "soundcloud", "apple-music", "tidal"), SyncProviders.all.map { it.id })
        assertEquals(listOf("Spotify", "YouTube Music", "SoundCloud", "Apple Music", "Tidal"), SyncProviders.all.map { it.title })
        assertNotNull(SyncProviders.spotify.catalog)
        assertEquals(listOf("spotify"), SyncProviders.all.filter { it.available }.map { it.id })
        assertFalse(SyncProviders.all.filter { it.id != "spotify" }.any { it.available })
    }
}
