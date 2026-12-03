package io.github.lynlioss.klang.spotify

import android.content.Context
import android.os.ParcelFileDescriptor
import app.lynli.klang.importing.*
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.util.UUID
import kotlin.math.abs

/** Fast native YouTube Innertube video search (returns full video IDs, durations, and 16:9 thumbnails in ~250ms). */
internal object YouTubePodcastSearch {
    suspend fun search(query: String): List<JSONObject> {
        val body = JSONObject().put("context", JSONObject().put("client", JSONObject()
            .put("clientName", "WEB").put("clientVersion", "2.20260401.01.00")
            .put("hl", "en").put("gl", "US")))
            .put("query", query.take(500))
        val response = JSONObject(ImportHttp.postJson(
            "https://www.youtube.com/youtubei/v1/search?prettyPrint=false", body.toString(),
        ))
        return parseSearch(response)
    }

    suspend fun searchOrEmpty(query: String): List<JSONObject> = try {
        withTimeout(6_000) { search(query) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        emptyList()
    }

    internal fun parseSearch(response: JSONObject): List<JSONObject> {
        val results = mutableListOf<JSONObject>()
        fun visit(value: Any?, depth: Int) {
            if (depth > 36 || results.size >= 25) return
            when (value) {
                is JSONObject -> {
                    val renderer = value.optJSONObject("videoRenderer")
                    if (renderer != null) parseVideo(renderer)?.let(results::add)
                    else value.keys().forEach { visit(value.opt(it), depth + 1) }
                }
                is JSONArray -> for (i in 0 until value.length()) visit(value.opt(i), depth + 1)
            }
        }
        visit(response, 0)
        return results.distinctBy { it.optString("id") }
    }

    private fun parseVideo(renderer: JSONObject): JSONObject? {
        val id = renderer.optString("videoId").takeIf { it.matches(Regex("[A-Za-z0-9_-]{11}")) } ?: return null
        val title = textOf(renderer.optJSONObject("title")).takeIf { it.isNotBlank() } ?: return null
        val channel = textOf(renderer.optJSONObject("ownerText"))
            .ifBlank { textOf(renderer.optJSONObject("longBylineText")) }
            .ifBlank { textOf(renderer.optJSONObject("shortBylineText")) }
        val durationText = renderer.optJSONObject("lengthText")?.optString("simpleText").orEmpty()
            .ifBlank { textOf(renderer.optJSONObject("lengthText")) }
        val durationSec = parseDurationSeconds(durationText)
        if (durationSec <= 0) return null
        val thumbs = renderer.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val thumbUrl = bestThumbnailUrl(thumbs) ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg"
        return JSONObject().put("id", id).put("title", title).put("channel", channel).put("uploader", channel)
            .put("duration", durationSec.toDouble()).put("thumbnail", thumbUrl)
            .apply { if (thumbs != null) put("thumbnails", thumbs) }
    }

    private fun textOf(obj: JSONObject?): String {
        if (obj == null) return ""
        val simple = obj.optString("simpleText")
        if (simple.isNotBlank()) return simple
        val runs = obj.optJSONArray("runs") ?: return ""
        return buildString {
            for (i in 0 until runs.length()) append(runs.optJSONObject(i)?.optString("text").orEmpty())
        }
    }

    internal fun parseDurationSeconds(text: String): Long {
        val cleaned = text.trim()
        if (!cleaned.matches(Regex("\\d{1,3}(:\\d{2}){1,2}"))) return 0L
        return cleaned.split(':').fold(0L) { acc, part -> acc * 60L + part.toLong() }
    }
}

internal fun bestThumbnailUrl(thumbnails: JSONArray?, fallback: String? = null): String? {
    val best = thumbnails?.objects()?.maxByOrNull { it.optInt("width") * it.optInt("height") }
        ?.optString("url")?.substringBefore('?')?.takeIf { it.startsWith("https://") }
    return best ?: fallback?.substringBefore('?')?.takeIf { it.startsWith("https://") }
}

/** Long episodes use title, show and duration checks; music matching's short-song tolerances don't apply. */
internal class PodcastRecordings(private val context: Context) {
    private val streams = LinkedHashMap<String, JSONObject>()
    private val infos = LinkedHashMap<String, Pair<Long, JSONObject>>()
    private val db get() = RecordingDatabase.get(context)

    fun clearCache() {
        synchronized(streams) { streams.clear() }
        synchronized(infos) { infos.clear() }
    }

    /** Batch-resolve YouTube 16:9 thumbnails for a page of podcast episodes without spawning Python/yt-dlp. */
    suspend fun resolveThumbnails(items: List<JSONObject>): Map<String, String> = coroutineScope {
        if (items.isEmpty()) return@coroutineScope emptyMap()
        val ids = items.mapNotNull { it.optString("id").takeIf(String::isNotBlank) }
        val cached = db.podcastMatches(ids)
        val result = java.util.concurrent.ConcurrentHashMap<String, String>()
        cached.forEach { (id, match) ->
            val thumb = match.thumbnail ?: "https://i.ytimg.com/vi/${match.videoId}/hqdefault.jpg"
            result[id] = thumb
        }
        val missing = items.filter { it.optString("id").let { id -> id.isNotBlank() && !result.containsKey(id) } }
        if (missing.isEmpty()) return@coroutineScope result.toMap()

        // Step 1: One fast show-level YouTube search matches recent episodes in a single 250ms HTTP request.
        val byShow = missing.groupBy { it.optString("album").trim() }
        val stillMissing = mutableListOf<JSONObject>()
        for ((showName, episodes) in byShow) {
            if (showName.isBlank()) {
                stillMissing += episodes
                continue
            }
            val showResults = YouTubePodcastSearch.searchOrEmpty(showName)
            for (episode in episodes) {
                val epId = episode.optString("id")
                val best = showResults.mapNotNull { candidate -> podcastMatchScore(episode, candidate)?.let { it to candidate } }
                    .maxByOrNull { it.first }?.second
                if (best != null) {
                    val videoId = best.optString("id")
                    val thumb = bestThumbnailUrl(best.optJSONArray("thumbnails"), best.optString("thumbnail"))
                        ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                    db.savePodcastMatch(epId, videoId, thumb, hasVideo = true)
                    result[epId] = thumb
                } else {
                    stillMissing += episode
                }
            }
        }

        // Step 2: Targeted parallel native searches for remaining visible episodes (bounded to 12 per request).
        val gate = Semaphore(4)
        stillMissing.take(12).map { episode ->
            async {
                gate.withPermit {
                    val epId = episode.optString("id")
                    val query = "${episode.optString("album")} ${episode.optString("title")}".trim()
                    val found = YouTubePodcastSearch.searchOrEmpty(query)
                    val best = found.mapNotNull { candidate -> podcastMatchScore(episode, candidate)?.let { it to candidate } }
                        .maxByOrNull { it.first }?.second ?: return@withPermit
                    val videoId = best.optString("id")
                    val thumb = bestThumbnailUrl(best.optJSONArray("thumbnails"), best.optString("thumbnail"))
                        ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
                    db.savePodcastMatch(epId, videoId, thumb, hasVideo = true)
                    result[epId] = thumb
                }
            }
        }.awaitAll()
        result.toMap()
    }

    suspend fun resolve(item: JSONObject, processId: String, refresh: Boolean = false, quality: String = "auto"): JSONObject {
        val episodeId = item.getString("id")
        val requestedQuality = normalizePodcastQuality(quality)
        val revision = AccountVault.get(context).revision("youtube")
        val key = "$episodeId:$revision:$requestedQuality"
        synchronized(streams) {
            if (refresh) streams.remove(key)
            streams[key]?.takeIf { it.optLong("expiresAt") > System.currentTimeMillis() + 60_000 }?.let { return JSONObject(it.toString()) }
        }

        suspend fun ytDlpExtract(url: String, flat: Boolean = false) = runInterruptible {
            ImportEngine.initializePlayback(context)
            YouTubeSession.withCookies(context) { ImportEngine.playbackInfo(context, url, flat, it, video = true) }
        }

        suspend fun loadVideoInfo(videoId: String): JSONObject? {
            if (!refresh) {
                synchronized(infos) {
                    infos[videoId]?.takeIf { System.currentTimeMillis() - it.first < 20 * 60_000 }
                        ?.let { return JSONObject(it.second.toString()) }
                }
            }
            val nativeInfo = if (!YouTubeSession.connected(context)) {
                try {
                    withTimeout(4_500) { YouTubeAudio.videoInfo(videoId) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            } else null
            val info = nativeInfo ?: try {
                ytDlpExtract("https://www.youtube.com/watch?v=$videoId")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } ?: return null
            synchronized(infos) {
                infos[videoId] = System.currentTimeMillis() to JSONObject(info.toString())
                while (infos.size > 24) infos.remove(infos.keys.first())
            }
            return info
        }

        val candidateIds = mutableListOf<String>()
        // 1. Check durable match cache first (0ms!).
        db.podcastMatch(episodeId)?.videoId?.let { candidateIds += it }

        // 2. Fast native HTTP YouTube search (~250ms, no Python/yt-dlp startup!).
        if (candidateIds.isEmpty()) {
            val query = "${item.optString("album")} ${item.getString("title")}".trim().take(500)
            val nativeResults = YouTubePodcastSearch.searchOrEmpty(query)
            candidateIds += nativeResults.mapNotNull { candidate ->
                podcastMatchScore(item, candidate)?.let { it to candidate.optString("id") }
            }.sortedByDescending { it.first }.map { it.second }.filter { it.matches(Regex("[A-Za-z0-9_-]{11}")) }.take(3)
        }

        // 3. Fallback to yt-dlp search only if native search returned no matching candidates.
        if (candidateIds.isEmpty()) {
            val query = "${item.optString("album")} ${item.getString("title")}".trim().take(500)
            val ytDlpResults = ytDlpExtract("ytsearch8:$query", flat = true).optJSONArray("entries")?.objects().orEmpty()
            candidateIds += ytDlpResults.mapNotNull { candidate ->
                podcastMatchScore(item, candidate)?.let { it to candidate.optString("id") }
            }.sortedByDescending { it.first }.map { it.second }.filter { it.matches(Regex("[A-Za-z0-9_-]{11}")) }.take(3)
        }

        for (videoId in candidateIds.distinct()) {
            currentCoroutineContext().ensureActive()
            val info = loadVideoInfo(videoId) ?: continue
            if (podcastMatchScore(item, info) == null) continue
            val selection = selectPodcastQuality(info, requestedQuality) ?: continue
            val primaryHeaders = extractHttpHeaders(info, selection.primaryFormat)
            // Probe native URL quickly so we fall back cleanly if CDN rejects it.
            if (info.optBoolean("nativePlayback")) {
                val ok = runCatching {
                    withTimeout(5_000) {
                        YouTubeAudio.probeUrl(selection.primaryFormat.getString("url"), primaryHeaders)
                        selection.videoFormat?.let { vf ->
                            YouTubeAudio.probeUrl(vf.getString("url"), extractHttpHeaders(info, vf))
                        }
                    }
                }.isSuccess
                if (!ok) {
                    // If adaptive video URL was rejected, try progressive MP4 from the same native info before spawning yt-dlp.
                    val prog = if (requestedQuality != "audio" && selection.videoFormat != null) selectPodcastVideo(info) else null
                    if (prog != null) {
                        val progOk = runCatching {
                            withTimeout(5_000) { YouTubeAudio.probeUrl(prog.getString("url"), extractHttpHeaders(info, prog)) }
                        }.isSuccess
                        if (progOk) {
                            val h = prog.optInt("height")
                            val progSelection = PodcastQualitySelection(prog, null, hasVideo = true, selectedId = requestedQuality, formatLabel = "${h}p video")
                            return buildStreamResult(episodeId, videoId, info, progSelection, key)
                        }
                    }
                    synchronized(infos) { infos.remove(videoId) }
                    val fallbackInfo = try {
                        ytDlpExtract("https://www.youtube.com/watch?v=$videoId")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        continue
                    }
                    synchronized(infos) { infos[videoId] = System.currentTimeMillis() to JSONObject(fallbackInfo.toString()) }
                    val fallbackSelection = selectPodcastQuality(fallbackInfo, requestedQuality) ?: continue
                    return buildStreamResult(episodeId, videoId, fallbackInfo, fallbackSelection, key)
                }
            }
            return buildStreamResult(episodeId, videoId, info, selection, key)
        }
        error("No full episode with a matching title and duration is available on YouTube.")
    }

    private fun buildStreamResult(episodeId: String, videoId: String, info: JSONObject, selection: PodcastQualitySelection, cacheKeySlot: String): JSONObject {
        val url = selection.primaryFormat.getString("url")
        val headers = extractHttpHeaders(info, selection.primaryFormat)
        val expires = URI(url).rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("expire=") }
            ?.substringAfter('=')?.toLongOrNull()?.times(1000) ?: System.currentTimeMillis() + 5 * 60_000
        val thumb = bestThumbnailUrl(info.optJSONArray("thumbnails"), info.optString("thumbnail"))
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        val qualities = availablePodcastQualities(info)
        val hasAnyVideo = qualities.any { !it.optBoolean("audioOnly") && it.optString("id") != "auto" }
        db.savePodcastMatch(episodeId, videoId, thumb, hasAnyVideo)

        val stream = JSONObject()
            .put("url", url)
            .put("headers", headers)
            .put("video", selection.hasVideo)
            .put("format", selection.formatLabel)
            .put("selectedQuality", selection.selectedId)
            .put("qualities", JSONArray(qualities))
            .put("source", "youtube")
            .put("expiresAt", expires)
            .put("cacheKey", recordingCacheKey(videoId, selection.primaryFormat))
            .put("info", info)
            .put("videoFormat", selection.primaryFormat.getString("format_id"))
            .put("recordingMetadata", JSONObject().put("id", videoId).put("title", info.optString("title"))
                .put("artist", info.optString("channel")).put("durationMs", (info.optDouble("duration") * 1000).toLong())
                .put("thumbnail", thumb))
        selection.videoFormat?.let { vf ->
            stream.put("videoUrl", vf.getString("url"))
            stream.put("videoHeaders", extractHttpHeaders(info, vf))
        }
        synchronized(streams) {
            streams[cacheKeySlot] = JSONObject(stream.toString())
            while (streams.size > 32) streams.remove(streams.keys.first())
        }
        return stream
    }

    suspend fun download(item: JSONObject, output: ParcelFileDescriptor, processId: String, progress: (JSONObject) -> Unit): JSONObject {
        val directory = File(context.cacheDir, "podcast-downloads/${UUID.randomUUID()}").apply { mkdirs() }
        try {
            progress(JSONObject().put("phase", "matching"))
            runInterruptible { ImportEngine.initializePlayback(context) }
            val stream = resolve(item, processId, quality = "auto")
            val info = stream.getJSONObject("info")
            val metadata = File(directory, "source.json").apply { writeText(info.toString()) }
            val progressive = selectPodcastVideo(info)
            val formatArg = progressive?.optString("format_id")?.takeIf { it.isNotBlank() } ?: stream.getString("videoFormat")
            val request = ImportEngine.request().apply {
                addOption("--load-info-json", metadata.absolutePath); addOption("--no-playlist")
                addOption("-f", formatArg); addOption("-o", File(directory, "episode.%(ext)s").absolutePath)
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
            return JSONObject().put("extension", file.extension).put("song", CatalogCodec.importJson(JSONObject(item.toString()).put("video", progressive != null)))
                .put("recording", "https://www.youtube.com/watch?v=${info.getString("id")}")
        } finally { directory.deleteRecursively() }
    }
}

private fun extractHttpHeaders(info: JSONObject, format: JSONObject): JSONObject {
    val headers = JSONObject()
    for (source in listOfNotNull(info.optJSONObject("http_headers"), format.optJSONObject("http_headers"))) {
        for (header in source.keys()) {
            if (header.lowercase() in setOf("user-agent", "referer", "origin", "accept", "accept-language")) {
                headers.put(header, source.getString(header))
            }
        }
    }
    return headers
}

internal data class PodcastQualitySelection(
    val primaryFormat: JSONObject,
    val videoFormat: JSONObject?,
    val hasVideo: Boolean,
    val selectedId: String,
    val formatLabel: String,
)

internal fun normalizePodcastQuality(quality: String?): String = when (val clean = quality?.trim()?.lowercase()) {
    null, "", "auto" -> "auto"
    "audio", "audio_only", "0" -> "audio"
    else -> clean.removeSuffix("p").toIntOrNull()?.takeIf { it in 144..2160 }?.toString() ?: "auto"
}

private fun isValidGoogleVideoUrl(format: JSONObject): Boolean {
    val uri = runCatching { URI(format.optString("url")) }.getOrNull() ?: return false
    return uri.scheme == "https" && uri.host?.endsWith(".googlevideo.com") == true && uri.userInfo == null &&
        format.optString("protocol", "https") == "https" && !format.optBoolean("has_drm") && !format.has("fragments")
}

internal fun selectPodcastVideo(info: JSONObject): JSONObject? = info.optJSONArray("formats")?.objects().orEmpty().filter {
    isValidGoogleVideoUrl(it) && it.optString("ext") == "mp4" &&
        it.optString("vcodec") !in setOf("", "none") && it.optString("acodec") !in setOf("", "none") &&
        it.optInt("height") <= 720
}.maxByOrNull { it.optInt("height") }

private fun progressiveVideoFormats(info: JSONObject): List<JSONObject> = info.optJSONArray("formats")?.objects().orEmpty().filter {
    isValidGoogleVideoUrl(it) && it.optString("ext") == "mp4" &&
        it.optString("vcodec") !in setOf("", "none") && it.optString("acodec") !in setOf("", "none") &&
        it.optInt("height") in 144..2160
}

private fun adaptiveVideoFormats(info: JSONObject): List<JSONObject> = info.optJSONArray("formats")?.objects().orEmpty().filter {
    isValidGoogleVideoUrl(it) && it.optString("ext") in setOf("mp4", "webm") &&
        it.optString("vcodec") !in setOf("", "none") && it.optString("acodec") in setOf("", "none") &&
        it.optInt("height") in 144..1080
}

private fun bestAudioFormat(info: JSONObject): JSONObject? = runCatching {
    val audio = selectOriginalAudio(info)
    info.getJSONArray("formats").objects().first { it.optString("format_id") == audio.id }
}.getOrNull()

internal fun availablePodcastQualities(info: JSONObject): List<JSONObject> {
    val audio = bestAudioFormat(info)
    val progressiveHeights = progressiveVideoFormats(info).map { it.optInt("height") }.toSet()
    val adaptiveHeights = if (audio != null) adaptiveVideoFormats(info).map { it.optInt("height") }.toSet() else emptySet()
    val allHeights = (progressiveHeights + adaptiveHeights).filter { it in setOf(144, 240, 360, 480, 720, 1080) || it in 144..1080 }
        .sortedDescending()
    val list = mutableListOf<JSONObject>()
    if (allHeights.isNotEmpty()) {
        list += JSONObject().put("id", "auto").put("label", "Auto").put("audioOnly", false)
        allHeights.forEach { height ->
            list += JSONObject().put("id", height.toString()).put("label", "${height}p").put("height", height).put("audioOnly", false)
        }
    }
    if (audio != null || progressiveHeights.isNotEmpty()) {
        list += JSONObject().put("id", "audio").put("label", "Audio only").put("audioOnly", true)
    }
    return list
}

internal fun selectPodcastQuality(info: JSONObject, requestedQuality: String): PodcastQualitySelection? {
    val audio = bestAudioFormat(info)
    val progressive = progressiveVideoFormats(info)
    val adaptive = adaptiveVideoFormats(info)

    fun pickBestAdaptive(targetHeight: Int): JSONObject? = adaptive
        .filter { it.optInt("height") == targetHeight }
        .sortedWith(compareByDescending<JSONObject> { it.optString("ext") == "mp4" && it.optString("vcodec").startsWith("avc1") }
            .thenByDescending { it.optDouble("tbr", 0.0) })
        .firstOrNull()

    if (requestedQuality == "audio") {
        val chosen = audio ?: return null
        return PodcastQualitySelection(chosen, null, hasVideo = false, selectedId = "audio", formatLabel = "Podcast audio")
    }

    if (requestedQuality == "auto") {
        // Prefer progressive 720p/360p for instant single-stream startup, or adaptive 720p if progressive is missing/lower.
        val prog720 = progressive.filter { it.optInt("height") in 480..720 }.maxByOrNull { it.optInt("height") }
        if (prog720 != null) {
            return PodcastQualitySelection(prog720, null, hasVideo = true, selectedId = "auto", formatLabel = "${prog720.optInt("height")}p video")
        }
        if (audio != null) {
            val adapt720 = pickBestAdaptive(720) ?: adaptive.filter { it.optInt("height") <= 720 }.maxByOrNull { it.optInt("height") }
            if (adapt720 != null) {
                return PodcastQualitySelection(audio, adapt720, hasVideo = true, selectedId = "auto", formatLabel = "${adapt720.optInt("height")}p video")
            }
        }
        val anyProg = progressive.maxByOrNull { it.optInt("height") }
        if (anyProg != null) {
            return PodcastQualitySelection(anyProg, null, hasVideo = true, selectedId = "auto", formatLabel = "${anyProg.optInt("height")}p video")
        }
        val fallbackAudio = audio ?: return null
        return PodcastQualitySelection(fallbackAudio, null, hasVideo = false, selectedId = "audio", formatLabel = "Podcast audio")
    }

    val targetHeight = requestedQuality.toIntOrNull()
    if (targetHeight != null) {
        progressive.firstOrNull { it.optInt("height") == targetHeight }?.let { prog ->
            return PodcastQualitySelection(prog, null, hasVideo = true, selectedId = targetHeight.toString(), formatLabel = "${targetHeight}p video")
        }
        if (audio != null) {
            pickBestAdaptive(targetHeight)?.let { vf ->
                return PodcastQualitySelection(audio, vf, hasVideo = true, selectedId = targetHeight.toString(), formatLabel = "${targetHeight}p video")
            }
        }
        // Fallback to closest height <= targetHeight if exact resolution is unavailable.
        val fallbackProg = progressive.filter { it.optInt("height") <= targetHeight }.maxByOrNull { it.optInt("height") }
        if (fallbackProg != null) {
            val h = fallbackProg.optInt("height")
            return PodcastQualitySelection(fallbackProg, null, hasVideo = true, selectedId = h.toString(), formatLabel = "${h}p video")
        }
        if (audio != null) {
            val fallbackAdapt = adaptive.filter { it.optInt("height") <= targetHeight }.maxByOrNull { it.optInt("height") }
                ?: adaptive.minByOrNull { abs(it.optInt("height") - targetHeight) }
            if (fallbackAdapt != null) {
                val h = fallbackAdapt.optInt("height")
                return PodcastQualitySelection(audio, fallbackAdapt, hasVideo = true, selectedId = h.toString(), formatLabel = "${h}p video")
            }
        }
    }
    return selectPodcastQuality(info, "auto")
}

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
