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

    @Test fun qualitySelectionSupportsProgressiveAdaptiveAndAudioOnly() {
        fun prog(height: Int, id: String) = JSONObject().put("format_id", id)
            .put("url", "https://r1.googlevideo.com/videoplayback?itag=$id")
            .put("ext", "mp4").put("protocol", "https").put("vcodec", "avc1.64001f").put("acodec", "mp4a.40.2").put("height", height)
        fun adaptVideo(height: Int, id: String) = JSONObject().put("format_id", id)
            .put("url", "https://r1.googlevideo.com/videoplayback?itag=$id")
            .put("ext", "mp4").put("protocol", "https").put("vcodec", "avc1.640028").put("acodec", "none").put("height", height).put("tbr", height * 3.0)
        val audio = JSONObject().put("format_id", "140")
            .put("url", "https://r1.googlevideo.com/videoplayback?itag=140")
            .put("ext", "m4a").put("protocol", "https").put("vcodec", "none").put("acodec", "mp4a.40.2").put("abr", 128.0)
        val info = JSONObject().put("formats", JSONArray()
            .put(prog(360, "18")).put(adaptVideo(720, "136")).put(adaptVideo(1080, "137")).put(audio))

        val qualities = availablePodcastQualities(info).map { it.getString("id") }
        assertEquals(listOf("auto", "1080", "720", "360", "audio"), qualities)

        val hd1080 = selectPodcastQuality(info, "1080")!!
        assertTrue(hd1080.hasVideo)
        assertEquals("140", hd1080.primaryFormat.getString("format_id"))
        assertEquals("137", hd1080.videoFormat!!.getString("format_id"))

        val sd360 = selectPodcastQuality(info, "360")!!
        assertTrue(sd360.hasVideo)
        assertEquals("18", sd360.primaryFormat.getString("format_id"))
        assertNull(sd360.videoFormat)

        val audioOnly = selectPodcastQuality(info, "audio")!!
        assertFalse(audioOnly.hasVideo)
        assertEquals("140", audioOnly.primaryFormat.getString("format_id"))
        assertNull(audioOnly.videoFormat)
    }

    @Test fun nativeYouTubeSearchParsesVideoRenderersAndThumbnails() {
        val renderer = JSONObject().put("videoId", "abc12345678")
            .put("title", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Science Hour: The ocean with Sam 42"))))
            .put("ownerText", JSONObject().put("runs", JSONArray().put(JSONObject().put("text", "Science Hour"))))
            .put("lengthText", JSONObject().put("simpleText", "2:00:00"))
            .put("thumbnail", JSONObject().put("thumbnails", JSONArray()
                .put(JSONObject().put("url", "https://i.ytimg.com/vi/abc12345678/hqdefault.jpg?sqp=1").put("width", 480).put("height", 360))
                .put(JSONObject().put("url", "https://i.ytimg.com/vi/abc12345678/maxresdefault.jpg?sqp=1").put("width", 1280).put("height", 720))))
        val response = JSONObject().put("contents", JSONObject().put("videoRenderer", renderer))
        val parsed = YouTubePodcastSearch.parseSearch(response)
        assertEquals(1, parsed.size)
        assertEquals("abc12345678", parsed[0].getString("id"))
        assertEquals(7200.0, parsed[0].getDouble("duration"), 0.01)
        assertEquals("https://i.ytimg.com/vi/abc12345678/maxresdefault.jpg", parsed[0].getString("thumbnail"))
    }

    @Test fun filtersVideoOnlyCreatorChannelsWhileKeepingAudioAndMixedPodcasts() {
        assertTrue(PodcastCatalog.isVideoOnlyCreatorShow("VIDEO", null))
        assertTrue(PodcastCatalog.isVideoOnlyCreatorShow(null, "CREATOR_VIDEO"))
        assertFalse(PodcastCatalog.isVideoOnlyCreatorShow("AUDIO", null))
        assertFalse(PodcastCatalog.isVideoOnlyCreatorShow("MIXED", null))
        assertFalse(PodcastCatalog.isVideoOnlyCreatorShow(null, null))

        assertTrue(PodcastCatalog.isVideoOnlyCreatorEpisode("VIDEO", "VIDEO", false, null, 900_000L, fromHome = true))
        assertTrue(PodcastCatalog.isVideoOnlyCreatorEpisode("AUDIO", "AUDIO", true, null, 3_600_000L, fromHome = true))
        assertTrue(PodcastCatalog.isVideoOnlyCreatorEpisode("AUDIO", "AUDIO", false, "TRAILER", 120_000L, fromHome = false))
        assertFalse(PodcastCatalog.isVideoOnlyCreatorEpisode("MIXED", "MIXED", false, "FULL", 5_400_000L, fromHome = true))
        assertFalse(PodcastCatalog.isVideoOnlyCreatorEpisode("AUDIO", "AUDIO", false, "FULL", 900_000L, fromHome = true))
    }
}
