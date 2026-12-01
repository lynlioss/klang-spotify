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
}
