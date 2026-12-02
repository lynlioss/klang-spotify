package io.github.lynlioss.klang.spotify

import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class PodcastRecordingsTest {
    private val episode get() = JSONObject().put("title", "The ocean with Sam 42").put("album", "Science Hour").put("durationMs", 7_200_000)
    private fun candidate(title: String = "Science Hour: The ocean with Sam 42", duration: Double = 7200.0) =
        JSONObject().put("title", title).put("duration", duration).put("channel", "Science Hour")
    @Test fun matchesFullEpisodesAndRejectsClipsAndWrongEpisodeNumbers() {
        assertNotNull(podcastMatchScore(episode, candidate()))
        assertNull(podcastMatchScore(episode, candidate(duration = 300.0)))
        assertNull(podcastMatchScore(episode, candidate(title = "Science Hour: The ocean with Sam 41")))
        assertNull(podcastMatchScore(episode.put("title", "The ocean with Sam 4"), candidate(title = "Science Hour: The ocean with Sam 5")))
        assertNull(podcastMatchScore(episode, candidate().put("channel", "Other show").put("title", "The ocean with Sam 42")))
    }
    @Test fun videoSelectionRequiresBothTracksAndAProgressivePublicVideoUrl() {
        fun format(height: Int) = JSONObject().put("url", "https://r1.googlevideo.com/videoplayback?x=1")
            .put("ext", "mp4").put("protocol", "https").put("vcodec", "avc1").put("acodec", "mp4a.40.2").put("height", height)
        val formats = JSONArray().put(format(360)).put(format(720)).put(format(1080))
            .put(format(720).put("acodec", "none")).put(format(720).put("url", "http://r1.googlevideo.com/video"))
        assertEquals(720, selectPodcastVideo(JSONObject().put("formats", formats))!!.getInt("height"))
        assertNull(selectPodcastVideo(JSONObject().put("formats", JSONArray().put(format(720).put("acodec", "none")))))
    }
    @Test fun episodeCodecPreservesShowIdentityAndLongDuration() {
        val rawShow = JSONObject().put("id", "showid").put("name", "Science Hour").put("publisher", "Sam")
        val raw = JSONObject().put("id", "episodeid").put("name", "The ocean").put("duration_ms", 9_000_000)
            .put("description", "Exploring the deep sea").put("release_date", "2026-12-01")
        val episode = PodcastCatalog.episode(raw, rawShow)
        assertEquals("episode", episode.getString("kind"))
        assertEquals("spotify:show:showid", episode.getString("showId"))
        assertEquals(9_000_000, episode.getLong("durationMs").toInt())
        assertEquals("Science Hour", episode.getString("album"))
    }
    @Test fun graphqlPodcastSearchMapsShowsAndLongEpisodes() {
        val artwork = JSONArray().put(JSONObject().put("url", "https://i.scdn.co/image/show").put("width", 640).put("height", 640))
        val rawShow = JSONObject().put("__typename", "Podcast").put("uri", "spotify:show:1234567890123456789012")
            .put("name", "Science Hour").put("publisher", JSONObject().put("name", "Sam"))
            .put("coverArt", JSONObject().put("sources", artwork))
        val shows = PodcastCatalog.graphqlShows(JSONObject().put("items", JSONArray().put(JSONObject()
            .put("__typename", "PodcastResponseWrapper").put("data", rawShow))))
        assertEquals(1, shows.size)
        assertEquals("spotify:show:1234567890123456789012", shows.single().getString("id"))
        assertEquals("Science Hour", shows.single().getString("title"))

        val rawEpisode = JSONObject().put("__typename", "Episode").put("uri", "spotify:episode:abcdefghijklmnopqrstuv")
            .put("name", "The ocean").put("duration", JSONObject().put("totalMilliseconds", 9_000_000))
            .put("podcastV2", JSONObject().put("data", rawShow))
            .put("coverArt", JSONObject().put("sources", artwork))
        val episodes = PodcastCatalog.graphqlEpisodes(JSONObject().put("items", JSONArray().put(JSONObject()
            .put("__typename", "EpisodeResponseWrapper").put("data", rawEpisode))))
        assertEquals(1, episodes.size)
        assertEquals("spotify:episode:abcdefghijklmnopqrstuv", episodes.single().getString("id"))
        assertEquals("spotify:show:1234567890123456789012", episodes.single().getString("showId"))
        assertEquals(9_000_000L, episodes.single().getLong("durationMs"))
        assertEquals("https://i.scdn.co/image/show", episodes.single().getString("artwork"))
    }

    @Test fun graphqlShowEpisodesMapsThePodcastUnionPageWithoutTheRateLimitedRestRoute() {
        val artwork = JSONArray().put(JSONObject().put("url", "https://i.scdn.co/image/show").put("width", 640).put("height", 640))
        val rawShow = JSONObject().put("name", "Science Hour").put("publisher", JSONObject().put("name", "Sam"))
            .put("description", "A show about the sea")
            .put("coverArt", JSONObject().put("sources", artwork))
        val rawEpisode = JSONObject().put("uri", "spotify:episode:abcdefghijklmnopqrstuv").put("name", "The ocean")
            .put("duration", JSONObject().put("totalMilliseconds", 9_000_000))
            .put("description", "Exploring the deep sea")
            .put("releaseDate", JSONObject().put("year", 2026).put("month", 12).put("day", 1))
            .put("contentRating", JSONObject().put("label", "EXPLICIT"))
            .put("playability", JSONObject().put("playable", true))
            .put("coverArt", JSONObject().put("sources", artwork))
        val response = JSONObject().put("data", JSONObject().put("podcastUnionV2", rawShow.put("episodesV2",
            JSONObject().put("totalCount", 27).put("items", JSONArray().put(JSONObject()
                .put("entity", JSONObject().put("data", rawEpisode)))))))

        val page = PodcastCatalog.graphqlShowPage(response, "spotify:show:1234567890123456789012", offset = 10, limit = 1)
        val entity = page.getJSONObject("entity")
        val episode = page.getJSONArray("items").getJSONObject(0)
        assertEquals("Science Hour", entity.getString("title"))
        assertEquals("spotify:episode:abcdefghijklmnopqrstuv", episode.getString("id"))
        assertEquals("spotify:show:1234567890123456789012", episode.getString("showId"))
        assertEquals("2026-12-01", episode.getString("releaseDate"))
        assertEquals(9_000_000L, episode.getLong("durationMs"))
        assertTrue(episode.getBoolean("explicit"))
        assertEquals(27, page.getInt("total"))
        assertEquals(10, page.getInt("offset"))
    }
}
