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
import kotlin.math.abs

/** Long episodes use title, show and duration checks; music matching's short-song tolerances don't apply. */
internal class PodcastRecordings(private val context: Context) {
    private val streams = LinkedHashMap<String, JSONObject>()
    suspend fun resolve(item: JSONObject, processId: String, refresh: Boolean = false): JSONObject {
        val key = item.getString("id") + ":" + AccountVault.get(context).revision("youtube")
        synchronized(streams) {
            if (refresh) streams.remove(key)
            streams[key]?.takeIf { it.optLong("expiresAt") > System.currentTimeMillis() + 60_000 }?.let { return JSONObject(it.toString()) }
        }
        runInterruptible { ImportEngine.initializePlayback(context) }
        suspend fun extract(url: String, flat: Boolean = false) = runInterruptible {
            YouTubeSession.withCookies(context) { ImportEngine.playbackInfo(context, url, flat, it, video = true) }
        }
        val query = "${item.optString("album")} ${item.getString("title")}".take(500)
        val results = extract("ytsearch8:$query", flat = true).optJSONArray("entries")?.objects().orEmpty()
        val candidates = results.mapNotNull { candidate -> podcastMatchScore(item, candidate)?.let { it to candidate } }
            .sortedByDescending { it.first }.take(3)
        for ((_, candidate) in candidates) {
            currentCoroutineContext().ensureActive()
            val id = candidate.optString("id")
            if (!id.matches(Regex("[A-Za-z0-9_-]{11}"))) continue
            val info = try { extract("https://www.youtube.com/watch?v=$id") }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { continue }
            if (podcastMatchScore(item, info) == null) continue
            val format = selectPodcastVideo(info) ?: runCatching {
                val audio = selectOriginalAudio(info)
                info.getJSONArray("formats").objects().first { it.optString("format_id") == audio.id }
            }.getOrNull() ?: continue
            val video = format.optString("vcodec") !in setOf("", "none")
            val url = format.getString("url")
            val headers = JSONObject()
            for (source in listOfNotNull(info.optJSONObject("http_headers"), format.optJSONObject("http_headers"))) {
                for (header in source.keys()) if (header.lowercase() in setOf("user-agent", "referer", "origin", "accept", "accept-language"))
                    headers.put(header, source.getString(header))
            }
            val expires = URI(url).rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("expire=") }
                ?.substringAfter('=')?.toLongOrNull()?.times(1000) ?: System.currentTimeMillis() + 5 * 60_000
            val stream = JSONObject().put("url", url).put("headers", headers).put("video", video)
                .put("format", if (video) "${format.optInt("height")}p video" else "Podcast audio").put("source", "youtube").put("expiresAt", expires)
                .put("cacheKey", recordingCacheKey(id, format)).put("info", info).put("videoFormat", format.getString("format_id"))
                .put("recordingMetadata", JSONObject().put("id", id).put("title", info.optString("title"))
                    .put("artist", info.optString("channel")).put("durationMs", (info.optDouble("duration") * 1000).toLong()))
            synchronized(streams) { streams[key] = JSONObject(stream.toString()); while (streams.size > 32) streams.remove(streams.keys.first()) }
            return stream
        }
        error("No full episode with a matching title and duration is available on YouTube.")
    }
    suspend fun download(item: JSONObject, output: ParcelFileDescriptor, processId: String, progress: (JSONObject) -> Unit): JSONObject {
        val directory = File(context.cacheDir, "podcast-downloads/${UUID.randomUUID()}").apply { mkdirs() }
        try {
            progress(JSONObject().put("phase", "matching"))
            val stream = resolve(item, processId)
            val info = stream.getJSONObject("info")
            val metadata = File(directory, "source.json").apply { writeText(info.toString()) }
            val request = ImportEngine.request().apply {
                addOption("--load-info-json", metadata.absolutePath); addOption("--no-playlist")
                addOption("-f", stream.getString("videoFormat")); addOption("-o", File(directory, "episode.%(ext)s").absolutePath)
                addOption("--no-mtime"); addOption("--newline"); addOption("--max-filesize", "8G")
            }
            runInterruptible {
                YoutubeDL.execute(request, processId) { percent, eta, _ ->
                    progress(JSONObject().put("phase", "downloading").put("progress", (percent / 100).coerceIn(0f, 1f))
                        .put("eta", eta).put("audioFormat", stream.optString("format")))
                }
            }
            currentCoroutineContext().ensureActive()
            val file = directory.listFiles()?.firstOrNull { it.name.startsWith("episode.") && it.extension in setOf("mp4", "m4a", "webm", "opus", "ogg") && it.length() > 0 }
                ?: error("The episode download didn't produce a video file.")
            ParcelFileDescriptor.AutoCloseOutputStream(output).use { destination -> file.inputStream().use { it.copyTo(destination) } }
            return JSONObject().put("extension", file.extension).put("song", CatalogCodec.importJson(JSONObject(item.toString()).put("video", stream.optBoolean("video"))))
                .put("recording", "https://www.youtube.com/watch?v=${info.getString("id")}")
        } finally { directory.deleteRecursively() }
    }
}

internal fun selectPodcastVideo(info: JSONObject): JSONObject? = info.optJSONArray("formats")?.objects().orEmpty().filter {
    val uri = runCatching { URI(it.optString("url")) }.getOrNull()
    uri?.scheme == "https" && uri.host?.endsWith(".googlevideo.com") == true && uri.userInfo == null &&
        it.optString("ext") == "mp4" && it.optString("protocol", "https") == "https" &&
        it.optString("vcodec") !in setOf("", "none") && it.optString("acodec") !in setOf("", "none") &&
        !it.optBoolean("has_drm") && !it.has("fragments") && it.optInt("height") <= 720
}.maxByOrNull { it.optInt("height") }

internal fun podcastMatchScore(episode: JSONObject, candidate: JSONObject): Double? {
    val target = episode.optLong("durationMs") / 1000.0
    val duration = candidate.optDouble("duration", 0.0)
    if (target <= 0 || duration <= 0 || abs(target - duration) > maxOf(60.0, minOf(180.0, target * .05))) return null
    fun tokens(value: String) = value.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").split(' ').filter { it.length > 1 || it.isNotEmpty() && it.all(Char::isDigit) }.toSet()
    val title = tokens(episode.optString("title"))
    if (title.isEmpty()) return null
    val text = tokens(candidate.optString("title"))
    val overlap = title.intersect(text).size.toDouble() / title.size
    if (overlap < .65) return null
    val numbers = title.filter { it.all(Char::isDigit) }
    if (numbers.any { it !in text }) return null
    val show = tokens(episode.optString("album"))
    val channel = tokens(candidate.optString("channel", candidate.optString("uploader"))) + text
    if (show.isNotEmpty() && show.intersect(channel).isEmpty()) return null
    return overlap - abs(target - duration) / target
}
