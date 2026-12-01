package io.github.lynlioss.klang.spotify

import android.content.Context
import androidx.annotation.DrawableRes
import org.json.JSONObject

/** Catalog adapters return the same track metadata consumed by the shared recording engine. */
internal interface SyncCatalog {
    suspend fun call(operation: String, args: JSONObject): JSONObject
    suspend fun preview(link: String): JSONObject
}

internal data class SyncProvider(
    val id: String,
    val title: String,
    @param:DrawableRes val logo: Int,
    val catalog: ((Context) -> SyncCatalog)? = null,
) {
    val available: Boolean get() = catalog != null
}

internal object SyncProviders {
    // Keep Spotify's installed and catalog identities stable across the rebrand.
    val spotify = SyncProvider("spotify", "Spotify", R.drawable.provider_spotify, ::SpotifyCatalog)
    val all = listOf(
        spotify,
        SyncProvider("youtube-music", "YouTube Music", R.drawable.provider_youtubemusic),
        SyncProvider("soundcloud", "SoundCloud", R.drawable.provider_soundcloud),
        SyncProvider("apple-music", "Apple Music", R.drawable.provider_applemusic),
        SyncProvider("tidal", "Tidal", R.drawable.provider_tidal),
    )

    fun catalog(context: Context, id: String = spotify.id): SyncCatalog =
        requireNotNull(all.singleOrNull { it.id == id }?.catalog) { "This service isn't available yet." }(context)
}
