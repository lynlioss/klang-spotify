package io.github.lynlioss.klang.spotify

import app.lynli.klang.importing.ImportHttp
import app.lynli.klang.importing.selectOriginalAudio
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import app.lynli.klang.importing.objects
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

/** Direct player requests use YumaPlayer's public, unauthenticated client configuration. */
internal object YouTubeAudio {
    private val http = OkHttpClient.Builder().connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS).callTimeout(2, TimeUnit.SECONDS).build()
    private val videoHttp = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS).build()
    private const val AGENT = "com.google.android.apps.youtube.vr.oculus/1.37 (Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1; Cronet/107.0.5284.2)"
    private const val ORIGIN = "https://music.youtube.com"
    internal fun playerRequest(id: String): Request {
        require(id.matches(Regex("[A-Za-z0-9_-]{11}")))
        val context = JSONObject().put("client", JSONObject()
            .put("clientName", "ANDROID_VR").put("clientVersion", "1.37").put("hl", "en").put("gl", "US")
            .put("osName", "Android").put("osVersion", "12").put("deviceMake", "Oculus").put("deviceModel", "Quest 3")
            .put("androidSdkVersion", "32").put("userAgent", AGENT))
            .put("request", JSONObject().put("internalExperimentFlags", JSONArray()).put("useSsl", true))
            .put("user", JSONObject().put("lockedSafetyMode", false))
        val body = JSONObject().put("videoId", id).put("context", context)
        return Request.Builder().url("$ORIGIN/youtubei/v1/player?prettyPrint=false")
            .header("User-Agent", AGENT).header("X-YouTube-Client-Name", "28")
            .header("X-YouTube-Client-Version", "1.37").header("X-Goog-Api-Format-Version", "1")
            .header("Origin", ORIGIN).header("X-Origin", ORIGIN).header("Referer", "$ORIGIN/")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
    }
    suspend fun info(id: String, trace: PlaybackTrace? = null): JSONObject {
        val info = trace.measure("direct_player") {
            val response = JSONObject(ImportHttp.execute(playerRequest(id), http))
            parse(id, response)
        }
        // A direct URL is useful only if the CDN actually permits this client to open it.
        return trace.measure("probe_audio") { playable(info) }
    }

    /** Fast native Innertube extraction for podcasts: returns both progressive MP4 and adaptive video/audio formats. */
    suspend fun videoInfo(id: String): JSONObject {
        val response = JSONObject(ImportHttp.execute(playerRequest(id), videoHttp))
        return parseVideo(id, response)
    }

    suspend fun probeUrl(url: String, headers: JSONObject) {
        val request = Request.Builder().url(url).apply {
            headers.keys().forEach { header(it, headers.getString(it)) }
        }.header("Range", "bytes=0-63").build()
        probe(request, videoHttp)
    }

    internal fun parseVideo(id: String, response: JSONObject): JSONObject {
        val status = response.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
        if (status != "OK") throw DirectAudioException("YouTube player status: ${status.take(40)}")
        val details = response.getJSONObject("videoDetails")
        require(details.getString("videoId") == id && !details.optBoolean("isLiveContent"))
        val duration = details.optString("lengthSeconds").toLongOrNull() ?: 0
        require(duration > 0)
        val streaming = response.getJSONObject("streamingData")
        require(streaming.optJSONArray("licenseInfos").let { it == null || it.length() == 0 })
        val formats = mutableListOf<JSONObject>()
        fun addFormat(format: JSONObject) {
            val mime = format.optString("mimeType")
            val url = format.optString("url")
            if (format.has("signatureCipher") || format.has("cipher") || format.optBoolean("isDrc") ||
                format.has("drmFamilies") || !isAudioUrl(url)) return
            val codecsRaw = Regex("codecs=\"([^\"]+)\"").find(mime)?.groupValues?.get(1) ?: return
            val codecs = codecsRaw.split(',').map { it.trim() }.filter { it.isNotBlank() }
            val isAudioOnly = mime.startsWith("audio/")
            val isVideo = mime.startsWith("video/")
            if (!isAudioOnly && !isVideo) return
            val ext = when {
                mime.contains("mp4") -> if (isAudioOnly) "m4a" else "mp4"
                mime.contains("webm") -> "webm"
                else -> return
            }
            if (isAudioOnly) {
                val track = format.optJSONObject("audioTrack")
                if (track != null && !track.optBoolean("audioIsDefault", true)) return
                val acodec = codecs.firstOrNull() ?: return
                if (acodec != "opus" && !acodec.startsWith("mp4a.")) return
                formats += JSONObject().put("format_id", format.getInt("itag").toString()).put("url", url)
                    .put("ext", ext).put("protocol", "https").put("vcodec", "none").put("acodec", acodec)
                    .put("abr", format.optLong("bitrate") / 1000.0)
                    .put("filesize", format.optString("contentLength")).put("lastModified", format.optString("lastModified"))
                    .put("http_headers", JSONObject().put("User-Agent", AGENT))
            } else {
                val vcodec = codecs.firstOrNull() ?: return
                val acodec = codecs.getOrNull(1) ?: "none"
                val height = format.optInt("height")
                if (height <= 0) return
                // Prefer H.264/VP9/AV1 MP4/WebM supported natively by Android Media3.
                if (!vcodec.startsWith("avc1") && !vcodec.startsWith("vp9") && !vcodec.startsWith("vp09") && !vcodec.startsWith("av01")) return
                formats += JSONObject().put("format_id", format.getInt("itag").toString()).put("url", url)
                    .put("ext", ext).put("protocol", "https").put("vcodec", vcodec).put("acodec", acodec)
                    .put("height", height).put("fps", format.optInt("fps", 30))
                    .put("tbr", format.optLong("bitrate") / 1000.0)
                    .put("filesize", format.optString("contentLength")).put("lastModified", format.optString("lastModified"))
                    .put("http_headers", JSONObject().put("User-Agent", AGENT))
            }
        }
        val progressive = streaming.optJSONArray("formats") ?: JSONArray()
        for (i in 0 until progressive.length()) addFormat(progressive.getJSONObject(i))
        val adaptive = streaming.optJSONArray("adaptiveFormats") ?: JSONArray()
        for (i in 0 until adaptive.length()) addFormat(adaptive.getJSONObject(i))
        require(formats.isNotEmpty()) { "The direct player did not return accessible formats." }
        val thumbnails = details.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
        val bestThumbnail = thumbnails?.objects()?.maxByOrNull { it.optInt("width") * it.optInt("height") }
            ?.optString("url")?.takeIf { it.startsWith("https://") }
        return JSONObject().put("id", id).put("title", details.getString("title"))
            .put("uploader", details.optString("author")).put("channel", details.optString("author"))
            .put("duration", duration).put("formats", JSONArray(formats)).put("nativePlayback", true)
            .put("webpage_url", "https://www.youtube.com/watch?v=$id")
            .put("thumbnail", bestThumbnail ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg")
            .put("thumbnails", thumbnails)
    }

    suspend fun playable(info: JSONObject): JSONObject = accessibleAudio(info, ::probe)

    /** Probe the very same progressive representation and public headers that Klang will open. */
    internal suspend fun accessibleAudio(info: JSONObject, probeAudio: suspend (Request) -> Unit): JSONObject {
        val remaining = info.optJSONArray("formats")?.objects().orEmpty().filter { format ->
            isAudioUrl(format.optString("url")) && format.optString("protocol", "https") == "https" &&
                !format.has("fragments") && format.optString("vcodec") == "none" &&
                format.optString("acodec").let { it == "opus" || it.startsWith("mp4a.") } &&
                !format.optBoolean("has_drm") && format.optString("format_id").isNotBlank()
        }.toMutableList()
        var lastFailure: IOException? = null
        while (remaining.isNotEmpty()) {
            val audio = selectOriginalAudio(JSONObject().put("formats", JSONArray(remaining)))
            val selected = remaining.first { it.getString("format_id") == audio.id }
            val headers = playbackHeaders(info, selected)
            val request = Request.Builder().url(selected.getString("url")).apply {
                headers.keys().forEach { header(it, headers.getString(it)) }
            }.header("Range", "bytes=0-63").build()
            try {
                probeAudio(request)
                // Keep only the validated stream and public matching metadata in the in-memory cache.
                return JSONObject().apply {
                    for (key in listOf("id", "title", "track", "artist", "artists", "channel", "uploader",
                        "album", "duration", "explicit", "thumbnail", "webpage_url", "nativePlayback")) {
                        if (!info.isNull(key)) put(key, info.get(key))
                    }
                    val format = JSONObject().put("http_headers", headers)
                    for (key in listOf("format_id", "url", "vcodec", "acodec", "abr", "tbr", "filesize", "lastModified")) {
                        if (!selected.isNull(key)) format.put(key, selected.get(key))
                    }
                    put("formats", JSONArray().put(format))
                }
            } catch (error: IOException) {
                lastFailure = error
                remaining.remove(selected)
            }
        }
        throw DirectAudioException("YouTube has no accessible progressive audio stream for this recording.", lastFailure)
    }

    private fun playbackHeaders(info: JSONObject, format: JSONObject) = JSONObject().apply {
        for (source in listOfNotNull(info.optJSONObject("http_headers"), format.optJSONObject("http_headers"))) {
            for (key in source.keys()) {
                val name = listOf("User-Agent", "Referer", "Origin", "Accept", "Accept-Language").firstOrNull { it.equals(key, true) } ?: continue
                put(name, source.getString(key))
            }
        }
    }

    internal fun parse(id: String, response: JSONObject): JSONObject {
        val status = response.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
        if (status != "OK") throw DirectAudioException("YouTube player status: ${status.take(40)}")
        val details = response.getJSONObject("videoDetails")
        require(details.getString("videoId") == id && !details.optBoolean("isLiveContent"))
        val duration = details.optString("lengthSeconds").toLongOrNull() ?: 0
        require(duration > 0)
        val streaming = response.getJSONObject("streamingData")
        require(streaming.optJSONArray("licenseInfos").let { it == null || it.length() == 0 })
        val raw = streaming.optJSONArray("adaptiveFormats") ?: JSONArray()
        val formats = (0 until raw.length()).map(raw::getJSONObject).mapNotNull { format ->
            val mime = format.optString("mimeType")
            val url = format.optString("url")
            if (!mime.startsWith("audio/") || format.has("signatureCipher") || format.has("cipher") ||
                format.optBoolean("isDrc") || format.has("drmFamilies") || !isAudioUrl(url)) return@mapNotNull null
            val codec = Regex("codecs=\"([^\"]+)\"").find(mime)?.groupValues?.get(1) ?: return@mapNotNull null
            if (codec != "opus" && !codec.startsWith("mp4a.")) return@mapNotNull null
            val track = format.optJSONObject("audioTrack")
            if (track != null && !track.optBoolean("audioIsDefault", true)) return@mapNotNull null
            JSONObject().put("format_id", format.getInt("itag").toString()).put("url", url).put("vcodec", "none")
                .put("acodec", codec).put("abr", format.optLong("bitrate") / 1000.0)
                .put("filesize", format.optString("contentLength")).put("lastModified", format.optString("lastModified"))
                .put("http_headers", JSONObject().put("User-Agent", AGENT))
        }.sortedBy { it.optDouble("abr") }
        require(formats.isNotEmpty()) { "The direct player did not return accessible audio." }
        return JSONObject().put("id", id).put("title", details.getString("title"))
            .put("uploader", details.optString("author")).put("channel", details.optString("author"))
            .put("duration", duration).put("formats", JSONArray(formats)).put("nativePlayback", true)
            .put("webpage_url", "https://music.youtube.com/watch?v=$id")
            .put("thumbnails", details.optJSONObject("thumbnail")?.optJSONArray("thumbnails"))
    }
    private fun isAudioUrl(value: String): Boolean = runCatching {
        val uri = URI(value)
        value.length <= 16_384 && uri.scheme == "https" && uri.userInfo == null &&
            uri.host?.endsWith(".googlevideo.com") == true
    }.getOrDefault(false)
    private suspend fun probe(request: Request, client: OkHttpClient = http): Unit = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resumeWith(Result.failure(e)) }
            override fun onResponse(call: Call, response: Response) {
                val result = runCatching { response.use {
                    if (!it.isSuccessful) throw DirectAudioException("Direct audio HTTP ${it.code}")
                    val prefix = it.body?.byteStream()?.readNBytes(12) ?: byteArrayOf()
                    if (!isProgressiveAudio(prefix)) throw DirectAudioException("YouTube returned an invalid audio container.")
                } }
                if (continuation.isActive) continuation.resumeWith(result)
            }
        })
    }
}

internal fun isProgressiveAudio(prefix: ByteArray): Boolean =
    prefix.size >= 12 && (prefix.copyOfRange(4, 8).decodeToString() == "ftyp" ||
        prefix.take(4) == listOf(0x1a.toByte(), 0x45.toByte(), 0xdf.toByte(), 0xa3.toByte()))

internal class DirectAudioException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Reuse audio bytes after a URL refresh only when the encoded recording/version is identical. */
internal fun recordingCacheKey(id: String, format: JSONObject): String? {
    val query = runCatching { URI(format.getString("url")).rawQuery.orEmpty().split('&')
        .associate { it.substringBefore('=') to it.substringAfter('=', "") } }.getOrDefault(emptyMap())
    val length = (query["clen"] ?: format.optString("filesize")).toLongOrNull()?.takeIf { it > 0 } ?: return null
    val version = (query["lmt"] ?: format.optString("lastModified")).toLongOrNull()?.takeIf { it > 0 } ?: return null
    return "youtube:$id:${format.getString("format_id")}:$length:$version"
}
