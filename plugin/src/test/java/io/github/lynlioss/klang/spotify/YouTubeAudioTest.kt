package io.github.lynlioss.klang.spotify

import app.lynli.klang.importing.selectOriginalAudio
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*

class YouTubeAudioTest {
    private val videoId = "abcdefghijk"
    private fun format(itag: Int = 251, url: String = "https://r1.googlevideo.com/videoplayback?expire=1900000000") = JSONObject()
        .put("itag", itag).put("mimeType", "audio/webm; codecs=\"opus\"").put("bitrate", 160000).put("url", url)
    private fun response(vararg formats: JSONObject) = JSONObject()
        .put("playabilityStatus", JSONObject().put("status", "OK"))
        .put("videoDetails", JSONObject().put("videoId", videoId).put("title", "Artist - Song")
            .put("author", "Artist - Topic").put("lengthSeconds", "210"))
        .put("streamingData", JSONObject().put("adaptiveFormats", JSONArray(formats.toList())))

    @Test fun directAudioRetainsRecordingAndCodecMetadata() {
        val info = YouTubeAudio.parse(videoId, response(format()))
        assertEquals(videoId, info.getString("id"))
        assertEquals(210L, info.getLong("duration"))
        assertEquals("251", selectOriginalAudio(info).id)
        assertTrue(info.getBoolean("nativePlayback"))
    }
    @Test fun cipherProtectedDrmAndForeignUrlsFallBackToTheExtractor() {
        val rejected = listOf(format().put("signatureCipher", "s=cipher"), format().put("drmFamilies", JSONArray().put("widevine")),
            format(url = "http://r1.googlevideo.com/file"), format(url = "https://googlevideo.com.evil.test/file"),
            format(url = "https://secret@r1.googlevideo.com/file"), format().put("audioTrack", JSONObject().put("audioIsDefault", false)))
        rejected.forEach { format -> assertThrows(IllegalArgumentException::class.java) { YouTubeAudio.parse(videoId, response(format)) } }
    }
    @Test fun unavailableOrWrongRecordingsCannotBeReturnedAsStreams() {
        assertThrows(DirectAudioException::class.java) { YouTubeAudio.parse(videoId,
            response(format()).put("playabilityStatus", JSONObject().put("status", "LOGIN_REQUIRED"))) }
        val wrong = response(format())
        wrong.getJSONObject("videoDetails").put("videoId", "wrongvideo1")
        assertThrows(IllegalArgumentException::class.java) { YouTubeAudio.parse(videoId, wrong) }
        val live = response(format())
        live.getJSONObject("videoDetails").put("isLiveContent", true)
        assertThrows(IllegalArgumentException::class.java) { YouTubeAudio.parse(videoId, live) }
    }
    @Test fun sourceDefaultsAndMigrationRespectConnectedQobuzChoices() {
        assertEquals("youtube", playbackPreference(null, false))
        assertEquals("youtube", playbackPreference(null, true))
        assertEquals("youtube", playbackPreference("auto", false))
        assertEquals("auto", playbackPreference("auto", true))
        assertEquals("qobuz", playbackPreference("qobuz", true))
        assertEquals("youtube", playbackPreference("qobuz", false))
    }
    @Test fun audioByteIdentitySurvivesUrlRefreshButChangesWithEncodingVersion() {
        val first = JSONObject().put("format_id", "251")
            .put("url", "https://r1.googlevideo.com/file?expire=100&clen=4000000&lmt=12345")
        val refreshed = JSONObject(first.toString()).put("url", "https://r2.googlevideo.com/file?expire=200&clen=4000000&lmt=12345")
        assertEquals(recordingCacheKey(videoId, first), recordingCacheKey(videoId, refreshed))
        assertNotEquals(recordingCacheKey(videoId, first), recordingCacheKey(videoId, JSONObject(first.toString()).put("format_id", "140")))
        assertNull(recordingCacheKey(videoId, JSONObject(first.toString()).put("url", "https://r1.googlevideo.com/file?expire=100")))
    }

    @Test fun successfulDirectPlaybackNeverStartsTheHeavyFallback() = runBlocking {
        var fallbacks = 0
        val result = withFastPlaybackFallback(
            direct = { "native audio" },
            fallback = { fallbacks++; "yt-dlp audio" },
        )
        assertEquals("native audio", result)
        assertEquals(0, fallbacks)
    }

    @Test fun failedDirectPlaybackStartsExactlyOneFallbackAfterItFinishes() = runBlocking {
        val order = mutableListOf<String>()
        val result = withFastPlaybackFallback(
            direct = { order += "direct"; throw IllegalStateException("not available") },
            fallback = { order += "fallback"; "yt-dlp audio" },
        )
        assertEquals("yt-dlp audio", result)
        assertEquals(listOf("direct", "fallback"), order)
    }

    @Test fun cancellationNeverStartsTheFallback() = runBlocking {
        var fallbacks = 0
        val task = async {
            withFastPlaybackFallback(
                direct = { awaitCancellation() },
                fallback = { fallbacks++; "yt-dlp audio" },
            )
        }
        yield()
        task.cancelAndJoin()
        assertEquals(0, fallbacks)
    }

    @Test fun directResolutionTimeoutStartsOneFallbackWithoutRunningBothPaths() = runBlocking {
        val order = mutableListOf<String>()
        val result = withFastPlaybackFallback(timeoutMs = 10,
            direct = { try { delay(5_000); "native audio" } finally { order += "direct-finished" } },
            fallback = { order += "fallback"; "yt-dlp audio" },
        )
        assertEquals("yt-dlp audio", result)
        assertEquals(listOf("direct-finished", "fallback"), order)
    }

    @Test fun directRequestKeepsTheUpstreamMusicClientContract() {
        val request = YouTubeAudio.playerRequest(videoId)
        assertEquals("music.youtube.com", request.url.host)
        assertEquals("https://music.youtube.com", request.header("X-Origin"))
        assertEquals("https://music.youtube.com/", request.header("Referer"))
        assertEquals("1", request.header("X-Goog-Api-Format-Version"))
        val buffer = okio.Buffer()
        requireNotNull(request.body).writeTo(buffer)
        val body = JSONObject(buffer.readUtf8())
        assertEquals(videoId, body.getString("videoId"))
        val context = body.getJSONObject("context")
        assertEquals("32", context.getJSONObject("client").get("androidSdkVersion"))
        assertTrue(context.getJSONObject("request").getBoolean("useSsl"))
        assertFalse(context.getJSONObject("user").getBoolean("lockedSafetyMode"))
    }

    @Test fun rejectedPreferredFormatDoesNotDiscardOtherPlayableDirectAudio() = runBlocking {
        val info = YouTubeAudio.parse(videoId, response(format(251), format(250).put("bitrate", 70000)))
        val attempted = mutableListOf<String>()
        info.getJSONArray("formats").let { formats ->
            for (index in 0 until formats.length()) {
                val candidate = formats.getJSONObject(index)
                candidate.put("url", candidate.getString("url") + "&itag=" + candidate.getString("format_id"))
            }
        }
        val result = YouTubeAudio.accessibleAudio(info) { request ->
            val url = request.url.toString()
            attempted += url
            if (url.endsWith("251")) throw DirectAudioException("Direct audio HTTP 403")
        }
        assertEquals(2, attempted.size)
        assertEquals("250", selectOriginalAudio(result).id)
        assertEquals(1, result.getJSONArray("formats").length())
    }

    @Test fun twoValidNetworkStepsFitTheDirectPlaybackBudget() = runBlocking {
        var fallbacks = 0
        val result = withFastPlaybackFallback(
            direct = { delay(1_500); delay(1_100); "native audio" },
            fallback = { fallbacks++; "yt-dlp audio" },
        )
        assertEquals("native audio", result)
        assertEquals(0, fallbacks)
    }

    @Test fun extractorSkipsManifestsAndVerifiesTheHeadersGivenToKlang() = runBlocking {
        val info = YouTubeAudio.parse(videoId, response(format()))
        val direct = info.getJSONArray("formats").getJSONObject(0)
        direct.put("http_headers", JSONObject().put("User-Agent", "required-agent").put("Cookie", "private"))
        info.put("formats", JSONArray().put(direct).put(JSONObject(direct.toString())
            .put("format_id", "hls").put("protocol", "m3u8_native")))
        val result = YouTubeAudio.accessibleAudio(info) { request ->
            assertEquals("required-agent", request.header("User-Agent"))
            assertEquals("bytes=0-63", request.header("Range"))
            assertNull(request.header("Cookie"))
        }
        assertEquals("251", selectOriginalAudio(result).id)
        assertFalse(result.toString().contains("private"))
        assertFalse(isProgressiveAudio("#EXTM3U playlist".toByteArray()))
        assertFalse(isProgressiveAudio("<html>sign in</html>".toByteArray()))
        assertFalse(isProgressiveAudio(byteArrayOf(1)))
        assertTrue(isProgressiveAudio(byteArrayOf(0,0,0,24) + "ftypdash".toByteArray()))
    }
}
