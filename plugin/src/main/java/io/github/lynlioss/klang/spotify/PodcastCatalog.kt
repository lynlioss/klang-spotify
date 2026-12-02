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
        check(response.status.value in 200..299) {
            if (response.status.value == 429) "Spotify's podcast catalog is temporarily limiting requests. Try again shortly."
            else "Spotify couldn't load podcasts (${response.status.value}). Refresh your Sync login and retry."
        }
        return JSONObject(response.bodyAsText())
    }
    suspend fun search(query: String, offset: Int, limit: Int): JSONObject {
        val pageSize = limit.coerceIn(1, 50)
        // Use Spotify's web-player catalog queries, the same authenticated GraphQL service
        // used by music search. The public REST /search route does not work with Sync's
        // web-player token on many accounts.
        val showsResponse = JSONObject(Spotify.searchPodcastShows(query, pageSize, offset).toString())
        val episodesResponse = JSONObject(Spotify.searchPodcastEpisodes(query, pageSize, offset).toString())
        val shows = graphqlSection(showsResponse, "podcasts")
        val episodes = graphqlSection(episodesResponse, "episodes")
        val items = graphqlShows(shows) + graphqlEpisodes(episodes)
        return CatalogCodec.page("Podcasts", items, offset.coerceAtLeast(0),
            maxOf(shows.optInt("totalCount"), episodes.optInt("totalCount")), pageSize)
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
        id(uri, "show")
        val response = JSONObject(Spotify.podcastEpisodes(uri, limit.coerceAtMost(100), offset).toString())
        return graphqlShowPage(response, uri, offset, limit.coerceAtMost(100))
    }
    companion object {
        internal fun graphqlShowPage(response: JSONObject, uri: String, offset: Int, limit: Int): JSONObject {
            val podcast = response.optJSONObject("data")?.optJSONObject("podcastUnionV2")
                ?: error("Spotify didn't return this podcast's episodes. Retry the show.")
            val rawShow = JSONObject().put("id", uri.substringAfterLast(':')).put("name", podcast.optString("name"))
                .put("publisher", podcast.optJSONObject("publisher")?.optString("name") ?: podcast.optString("publisher"))
                .put("description", podcast.optString("description"))
                .put("images", podcast.optJSONObject("coverArt")?.optJSONArray("sources") ?: JSONArray())
            val entity = show(rawShow)
            val page = podcast.optJSONObject("episodesV2") ?: JSONObject()
            val items = page.optJSONArray("items").objectsOrEmpty().mapNotNull { wrapper ->
                val raw = wrapper.optJSONObject("entity")?.optJSONObject("data")
                    ?: wrapper.optJSONObject("episode")?.optJSONObject("data")
                    ?: wrapper.optJSONObject("episode")
                    ?: wrapper.optJSONObject("data")
                    ?: wrapper.takeIf { it.optString("__typename") == "Episode" }
                    ?: return@mapNotNull null
                episode(rawEpisode(raw), rawShow)
            }
            return CatalogCodec.page(entity.getString("title"), items, offset, page.optInt("totalCount"),
                limit, entity)
        }

        private fun graphqlSection(response: JSONObject, name: String): JSONObject = response
            .optJSONObject("data")?.optJSONObject("searchV2")?.optJSONObject(name) ?: JSONObject()

        private fun images(raw: JSONObject): JSONArray = raw.optJSONObject("coverArt")
            ?.optJSONArray("sources") ?: JSONArray()

        private fun rawShow(data: JSONObject): JSONObject? {
            if (data.optString("__typename") != "Podcast") return null
            val uri = data.optString("uri")
            val id = uri.substringAfterLast(':').takeIf { it.matches(Regex("[A-Za-z0-9]{22}")) } ?: return null
            return JSONObject().put("id", id).put("name", data.optString("name"))
                .put("publisher", data.optJSONObject("publisher")?.optString("name").orEmpty())
                .put("images", images(data))
        }

        internal fun graphqlShows(section: JSONObject): List<JSONObject> = section.optJSONArray("items").objectsOrEmpty()
            .mapNotNull { wrapper -> rawShow(wrapper.optJSONObject("data") ?: return@mapNotNull null)?.let(::show) }

        internal fun graphqlEpisodes(section: JSONObject): List<JSONObject> = section.optJSONArray("items").objectsOrEmpty()
            .mapNotNull { wrapper ->
                val data = wrapper.optJSONObject("data") ?: return@mapNotNull null
                if (data.optString("__typename") != "Episode") return@mapNotNull null
                val uri = data.optString("uri")
                val id = uri.substringAfterLast(':').takeIf { it.matches(Regex("[A-Za-z0-9]{22}")) } ?: return@mapNotNull null
                val showData = data.optJSONObject("podcastV2")?.optJSONObject("data")
                val rawShow = showData?.let(::rawShow)
                val durationMs = data.optJSONObject("duration")?.optLong("totalMilliseconds") ?: 0L
                val rating = data.optJSONObject("contentRating")?.optString("label")
                val release = data.optJSONObject("releaseDate")?.let { date ->
                    val year = date.optInt("year")
                    if (year <= 0) "" else buildString {
                        append(year.toString().padStart(4, '0'))
                        val month = date.optInt("month")
                        val day = date.optInt("day")
                        if (month > 0) append("-%02d".format(month))
                        if (day > 0) append("-%02d".format(day))
                    }
                }.orEmpty()
                val rawEpisode = JSONObject().put("id", id).put("name", data.optString("name"))
                    .put("duration_ms", durationMs).put("description", data.optString("description"))
                    .put("release_date", release).put("explicit", rating.equals("EXPLICIT", ignoreCase = true))
                    .put("is_playable", data.optJSONObject("playability")?.optBoolean("playable", true) ?: true)
                    .put("images", images(data))
                episode(rawEpisode, rawShow)
            }

        private fun rawEpisode(data: JSONObject): JSONObject = JSONObject()
            .put("id", data.optString("uri").substringAfterLast(':'))
            .put("name", data.optString("name"))
            .put("duration_ms", data.optJSONObject("duration")?.optLong("totalMilliseconds") ?: 0L)
            .put("description", data.optString("description"))
            .put("release_date", data.optJSONObject("releaseDate")?.let { date ->
                val year = date.optInt("year")
                if (year <= 0) "" else buildString {
                    append(year.toString().padStart(4, '0'))
                    val month = date.optInt("month")
                    val day = date.optInt("day")
                    if (month > 0) append("-%02d".format(month))
                    if (day > 0) append("-%02d".format(day))
                }
            }.orEmpty())
            .put("explicit", data.optJSONObject("contentRating")?.optString("label").equals("EXPLICIT", true))
            .put("is_playable", data.optJSONObject("playability")?.optBoolean("playable", true) ?: true)
            .put("images", data.optJSONObject("coverArt")?.optJSONArray("sources") ?: JSONArray())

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
