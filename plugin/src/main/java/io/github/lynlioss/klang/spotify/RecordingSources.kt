package io.github.lynlioss.klang.spotify

import android.content.Context
import android.os.ParcelFileDescriptor
import app.lynli.klang.importing.*
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.UUID

internal class RecordingSources private constructor(private val context: Context) {
    private val streams = LinkedHashMap<String, JSONObject>(16, .75f, true)
    private val matches = RecordingDatabase.get(context)
    private val locks = RecordingLocks()
    private val prefs get() = context.getSharedPreferences("source_preferences", Context.MODE_PRIVATE)
    suspend fun resolve(item: JSONObject, processId: String, refresh: Boolean = false, playback: Boolean = true, forDownload: Boolean = false,
        trace: PlaybackTrace? = null): JSONObject {
        if (playback) BackgroundMatches.playbackStarted()
        try {
            require(item.optBoolean("available", true) && !item.optBoolean("local")) { "This Spotify item isn't available for matching." }
            val vault = AccountVault.get(context)
            fun revisions() = Triple(vault.revision("spotify"), vault.revision("qobuz"), vault.revision("youtube"))
            val account = revisions()
            val preference = playbackPreference(prefs.getString("source", null), vault.qobuzConnected())
            val format = prefs.getInt("qobuzFormat", 27)
            val key = item.getString("id") + ":" + preference + ":" + format +
                ":" + account.first + ":" + account.second + ":" + account.third
            val generation = matches.generation
            val waiting = trace?.start("wait_for_recording")
            try {
                return locks.withRecording(key) {
                    waiting?.invoke("ok")
                    trace.measure("resolve_audio") resolve@{
                        if (!forDownload) synchronized(streams) {
                            if (refresh) streams.remove(key)
                            streams[key]?.takeIf { it.optLong("expiresAt") > System.currentTimeMillis() + 60_000 }
                                ?.let { return@resolve trace.measure("saved_stream_url") { JSONObject(it.toString()) } }
                        }
                        val result = withTimeout(45_000) {
                            val qobuz = if (preference != "youtube") try {
                                trace.measure("qobuz_lookup") {
                                    QobuzSource(context).resolve(JSONObject(item.toString()).put("qobuzFormat", format))
                                }
                            } catch (cancelled: CancellationException) { throw cancelled } catch (e: Exception) {
                                if (preference == "qobuz") throw e else null
                            } else null
                            qobuz ?: if (preference == "qobuz") error("Qobuz has no accessible matching recording for this song.")
                                else youtube(item, processId, account.first, generation, forDownload, trace)
                        }
                        require(account == revisions()) { "The playback account changed. Retry this song." }
                        if (!forDownload) synchronized(streams) {
                            if (generation != matches.generation) return@resolve result
                            streams[key] = JSONObject(result.toString())
                            while (streams.size > 128) streams.remove(streams.keys.first())
                        }
                        result
                    }
                }
            } finally { waiting?.invoke("cancelled") }
        } finally { if (playback) BackgroundMatches.playbackFinished() }
    }
    private suspend fun youtube(item: JSONObject, processId: String, account: String, generation: Long, forDownload: Boolean, trace: PlaybackTrace?): JSONObject {
        val song = CatalogCodec.importSong(item)
        val saved = trace.measure("look_up_recording") { runCatching { matches.candidates(song, account) }.getOrDefault(emptyList()) }
        val recording = findRecording(song, saved + YouTubeCatalog.cachedAlbum(song), searchCatalog = {
            val catalog = withTimeoutOrNull(5_000) { trace.measure("search_youtube_music") { YouTubeCatalog.searchOrEmpty(song) } }.orEmpty()
            val ranked = rankedRecordings(song, catalog)
            // A match survives a timeout, denied URL, or cancellation while opening its audio.
            runCatching { matches.saveCandidates(item, account, ranked, generation) }
            ranked
        }, searchVideos = {
            playbackInfo("ytsearch5:${song.artist} ${song.title} official audio", processId, flat = true, trace = trace)
                .optJSONArray("entries")?.objects().orEmpty()
        }, extract = { url ->
            if (forDownload) runInterruptible {
                YouTubeSession.withCookies(context) { ImportEngine.info(url, processId, cookies = it) }
            } else trace.measure("check_recording") { fastExtract(url, processId, trace) }
        })
        trace.measure("save_recording") { runCatching { matches.saveVerified(item, account, recording, generation) } }
        val audio = selectOriginalAudio(recording)
        if (forDownload) return JSONObject().put("source", "youtube").put("format", audio.description).put("info", recording)
        val formats = recording.getJSONArray("formats")
        val selected = (0 until formats.length()).map(formats::getJSONObject).first { it.optString("format_id") == audio.id }
        val url = selected.getString("url")
        require(URI(url).scheme == "https")
        val expire = URI(url).rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("expire=") }
            ?.substringAfter('=')?.toLongOrNull()?.times(1000) ?: System.currentTimeMillis() + 10 * 60_000
        return JSONObject().put("url", url).put("headers", selected.getJSONObject("http_headers")).put("source", "youtube")
            .put("format", audio.description).put("expiresAt", expire).put("info", recording)
            .put("cacheKey", recordingCacheKey(recording.getString("id"), selected))
            .put("recordingMetadata", JSONObject().put("id", recording.getString("id")).put("title", recording.optString("track", recording.optString("title")))
                .put("artist", recording.optString("artist")).put("album", recording.optString("album")).put("durationMs", (recording.optDouble("duration", 0.0) * 1000).toLong()))
    }
    /** Native HTTPS audio can resolve before a Python process starts. Both paths keep recording checks. */
    private suspend fun fastExtract(url: String, processId: String, trace: PlaybackTrace?): JSONObject {
        suspend fun extracted(): JSONObject {
            val info = playbackInfo(url, processId, trace = trace)
            return trace.measure("probe_audio") { YouTubeAudio.playable(info) }
        }
        if (YouTubeSession.connected(context)) return extracted()
        return withFastPlaybackFallback(
            direct = { YouTubeAudio.info(url.substringAfter("v="), trace) },
            fallback = { extracted() },
            onDirectFailure = { error ->
                // Never log signed stream URLs, Spotify metadata or account credentials.
                val reason = (error as? DirectAudioException)?.message ?: error.javaClass.simpleName
                android.util.Log.i("KlangSpotifyPlayback", "Direct audio fallback: $reason")
            },
        )
    }
    private suspend fun playbackInfo(url: String, processId: String, flat: Boolean = false, trace: PlaybackTrace? = null): JSONObject {
        // Initialization can be retried after an interrupted install or transient I/O failure.
        trace.measure("start_extractor") { runInterruptible { ImportEngine.initializePlayback(context) } }
        return trace.measure(if (flat) "search_youtube" else "extract_audio") {
            try {
                withTimeout(22_000) {
                    runInterruptible {
                        YouTubeSession.withCookies(context) { ImportEngine.info(url, processId, flat, playback = true, cookies = it) }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                throw java.io.InterruptedIOException("The recording request timed out.")
            } catch (error: com.yausername.youtubedl_android.YoutubeDLException) {
                val detail = error.message.orEmpty()
                val message = when {
                    detail.contains("sign in", true) || detail.contains("login", true) -> throw PlaybackAccessException(
                        if (YouTubeSession.connected(context)) "YouTube refused the saved session. Update it in Spotify Sync settings."
                        else "YouTube requires sign-in on this connection. Add your YouTube session in Spotify Sync settings.",
                        "login_required")
                    detail.contains("429") -> throw PlaybackAccessException(
                        "YouTube is limiting playback requests. Try again in a few minutes.", "rate_limited")
                    detail.contains("private", true) || detail.contains("unavailable", true) -> "This recording is unavailable on YouTube."
                    else -> "YouTube did not return a playable audio stream for this recording."
                }
                throw YouTubePlaybackException(message)
            } finally { ImportEngine.stop(processId) }
        }
    }

    fun clearCache() { synchronized(streams) { streams.clear() } }
    suspend fun download(item: JSONObject, output: ParcelFileDescriptor, processId: String,
        progress: (JSONObject) -> Unit): JSONObject {
        val directory = File(context.cacheDir, "source-downloads/${UUID.randomUUID()}").apply { mkdirs() }
        try {
            progress(JSONObject().put("phase", "matching"))
            runInterruptible { ImportEngine.initialize(context) }
            runInterruptible { ImportEngine.refreshExtractor(context) }
            val stream = resolve(item, processId, forDownload = true)
            val info = stream.getJSONObject("info")
            val song = CatalogCodec.importSong(item)
            tagInfo(info, song)
            val audio = selectOriginalAudio(info)
            val source = File(directory, "source.json").apply { writeText(info.toString()) }
            val request = ImportEngine.request().apply {
                addOption("--load-info-json", source.absolutePath); addOption("--no-playlist")
                addOption("-f", audio.id); addOption("--postprocessor-args", STREAM_COPY_ARGUMENTS)
                addOption("--extract-audio"); addOption("--audio-format", "best")
                addOption("--embed-metadata"); addOption("--embed-thumbnail"); addOption("--convert-thumbnails", "jpg")
                addOption("--concurrent-fragments", 8); addOption("--http-chunk-size", "1M")
                addOption("--fragment-retries", 5); addOption("--abort-on-unavailable-fragments")
                addOption("--newline"); addOption("--no-mtime"); addOption("-o", File(directory, "audio.%(ext)s").absolutePath)
            }
            var last = 0L
            runInterruptible {
                YoutubeDL.execute(request, processId) { percent, eta, line ->
                    val tagging = listOf("[ExtractAudio]", "[Metadata]", "[EmbedThumbnail]").any(line::startsWith)
                    val now = System.currentTimeMillis()
                    if (now - last >= 300 || tagging) {
                        last = now
                        progress(JSONObject().put("phase", if (tagging) "tagging" else "downloading")
                            .put("progress", (percent / 100).coerceIn(0f, 1f)).put("eta", eta).put("audioFormat", stream.optString("format")))
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            val file = directory.listFiles()?.firstOrNull { it.name.startsWith("audio.") && it.extension in listOf("flac", "m4a", "opus", "ogg", "mp3") && it.length() > 0 }
                ?: error("The recording download didn't produce a playable file.")
            require(file.length() <= 512L * 1024 * 1024) { "The recording exceeds the download size limit." }
            ParcelFileDescriptor.AutoCloseOutputStream(output).use { destination -> file.inputStream().use { it.copyTo(destination) } }
            return JSONObject().put("extension", file.extension).put("song", CatalogCodec.importJson(item))
                .put("audioFormat", stream.optString("format")).put("recording", info.optString("webpage_url"))
        } finally { directory.deleteRecursively() }
    }
    companion object {
        // Klang unbinds after each RPC. Keep temporary stream URLs for subsequent seeks.
        private var instance: RecordingSources? = null
        @Synchronized fun get(context: Context) = instance ?: RecordingSources(context.applicationContext).also { instance = it }
    }
}

/** Keep the native path cheap and ensure it finishes before starting the yt-dlp process. */
internal suspend fun <T> withFastPlaybackFallback(
    timeoutMs: Long = 4_500,
    direct: suspend () -> T,
    fallback: suspend () -> T,
    onDirectFailure: (Exception) -> Unit = {},
): T {
    try {
        return withTimeout(timeoutMs) { direct() }
    } catch (cancelled: CancellationException) {
        currentCoroutineContext().ensureActive()
        onDirectFailure(cancelled)
        return fallback()
    } catch (error: Exception) {
        onDirectFailure(error)
        return fallback()
    }
}

internal class YouTubePlaybackException(message: String) : java.io.IOException(message)
