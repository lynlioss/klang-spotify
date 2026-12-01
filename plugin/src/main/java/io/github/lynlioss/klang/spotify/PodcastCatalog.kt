package io.github.lynlioss.klang.spotify

import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import moe.rukamori.archivetune.spotify.Spotify
import moe.rukamori.archivetune.spotify.SpotifyGraphqlClient
import org.json.JSONArray
import org.json.JSONObject

/** Podcast entities keep their own catalog kinds all the way to Klang. */
internal class PodcastCatalog {
    private fun id(value: String, kind: String) = value.removePrefix("spotify:$kind:").also {
        require(it.matches(Regex("[A-Za-z0-9]{22}"))) { "Invalid $kind ID" }
    }
    private suspend fun get(path: String, query: Map<String, String> = emptyMap()): JSONObject {
        val response = SpotifyGraphqlClient.restClient.get(path) {
            header("Authorization", "Bearer ${Spotify.accessToken}")
            query.forEach { (key, value) -> parameter(key, value) }
        }
        check(response.status.value in 200..299) { "Spotify couldn't load podcasts (${response.status.value}). Refresh your Sync login and retry." }
        return JSONObject(response.bodyAsText())
    }
    suspend fun search(query: String, offset: Int, limit: Int): JSONObject {
        val response = get("search", mapOf("q" to query.take(1000), "type" to "show,episode", "offset" to "$offset", "limit" to "${limit.coerceAtMost(50)}"))
        val shows = response.optJSONObject("shows") ?: JSONObject()
        val episodes = response.optJSONObject("episodes") ?: JSONObject()
        val episodeItems = episodes.optJSONArray("items").objectsOrEmpty()
        val missingShows = episodeItems.filter { !it.has("show") }.map { it.getString("id") }
        val expanded = if (missingShows.isEmpty()) emptyMap() else get("episodes", mapOf("ids" to missingShows.joinToString(",")))
            .optJSONArray("episodes").objectsOrEmpty().associateBy { it.getString("id") }
        val items = shows.optJSONArray("items").objectsOrEmpty().map(::show) + episodeItems.map { episode(expanded[it.optString("id")] ?: it) }
        return CatalogCodec.page("Podcasts", items, offset, maxOf(shows.optInt("total"), episodes.optInt("total")), limit.coerceAtMost(50))
    }
    suspend fun library(kind: String, offset: Int, limit: Int): JSONObject {
        val plural = if (kind == "show") "shows" else "episodes"
        val page = get("me/$plural", mapOf("offset" to "$offset", "limit" to "${limit.coerceAtMost(50)}"))
        val items = page.optJSONArray("items").objectsOrEmpty().mapNotNull { saved ->
            saved.optJSONObject(kind)?.let { if (kind == "show") show(it) else episode(it) }
        }
        return CatalogCodec.page("Your podcasts", items, offset, page.optInt("total"), limit.coerceAtMost(50))
    }
    suspend fun lookup(uri: String, offset: Int, limit: Int): JSONObject {
        if (uri.startsWith("spotify:episode:")) {
            val item = episode(get("episodes/${id(uri, "episode")}"))
            return CatalogCodec.page(item.getString("title"), listOf(item), entity = item)
        }
        val showId = id(uri, "show")
        val raw = get("shows/$showId")
        val entity = show(raw)
        val page = get("shows/$showId/episodes", mapOf("offset" to "$offset", "limit" to "${limit.coerceAtMost(50)}"))
        return CatalogCodec.page(entity.getString("title"), page.optJSONArray("items").objectsOrEmpty().map { episode(it, raw) },
            offset, page.optInt("total"), limit.coerceAtMost(50), entity)
    }
    companion object {
        private fun art(raw: JSONObject): String? = raw.optJSONArray("images").objectsOrEmpty().maxByOrNull {
            it.optInt("width") * it.optInt("height")
        }?.optString("url")?.takeIf { it.startsWith("https://") }
        fun show(raw: JSONObject): JSONObject = JSONObject().put("id", "spotify:show:${raw.getString("id")}")
            .put("kind", "show").put("title", raw.getString("name")).put("subtitle", raw.optString("publisher"))
            .put("description", raw.optString("description")).put("artwork", art(raw)).put("total", raw.optInt("total_episodes"))
            .put("url", "https://open.spotify.com/show/${raw.getString("id")}")
        fun episode(raw: JSONObject, parent: JSONObject? = null): JSONObject {
            val show = parent ?: raw.optJSONObject("show")
            return JSONObject().put("id", "spotify:episode:${raw.getString("id")}").put("kind", "episode")
                .put("title", raw.getString("name")).put("artist", show?.optString("publisher").orEmpty())
                .put("album", show?.optString("name").orEmpty()).put("showId", show?.optString("id")?.let { "spotify:show:$it" }.orEmpty())
                .put("description", raw.optString("description")).put("durationMs", raw.optLong("duration_ms"))
                .put("releaseDate", raw.optString("release_date")).put("explicit", raw.optBoolean("explicit"))
                .put("artwork", art(raw) ?: show?.let(::art)).put("available", raw.optBoolean("is_playable", true))
                // Sync resolves episodes on YouTube, including the recording's video when available.
                .put("video", true).put("url", "https://open.spotify.com/episode/${raw.getString("id")}")
        }
    }
}

private fun JSONArray?.objectsOrEmpty() = this?.let { array -> (0 until array.length()).mapNotNull(array::optJSONObject) }.orEmpty()
