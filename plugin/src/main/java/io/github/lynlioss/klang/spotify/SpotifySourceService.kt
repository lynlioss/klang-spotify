package io.github.lynlioss.klang.spotify

import android.app.Service
import android.content.Intent
import android.os.*
import app.lynli.klang.importing.ImportEngine
import app.lynli.klang.importing.ImportEngineException
import app.lynli.klang.importing.PlaybackExtractorTimeout
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** API 1 service. Catalog, source matching and downloads execute entirely under this APK's UID. */
class SpotifySourceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private class Task(val job: Job, val speculative: Boolean, val reply: Messenger, val token: String)
    private val jobs = ConcurrentHashMap<String, Task>()
    private lateinit var catalog: SyncCatalog
    private lateinit var sources: RecordingSources
    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            val output = message.data.getParcelable("output", ParcelFileDescriptor::class.java)
            if (packageManager.getPackagesForUid(message.sendingUid)?.contains(HOST) != true) { output?.close(); return }
            val reply = message.replyTo ?: run { output?.close(); return }
            val token = message.data.getString("token")?.takeIf { it.length in 1..100 } ?: run { output?.close(); return }
            val key = "${message.sendingUid}:$token"
            if (message.what == 3) { jobs.remove(key)?.job?.cancel(); ImportEngine.stop(key); output?.close(); return }
            val command = message.what
            if (command !in listOf(1, 2, 20)) { output?.close(); return }
            val payload = message.data.getString("json").orEmpty()
            if (payload.length > 400_000) { output?.close(); send(reply, 12, token, "Request is too large"); return }
            val request = if (command == 20) runCatching { JSONObject(payload) }.getOrNull() else null
            if (command == 20 && request == null) { output?.close(); send(reply, 12, token, "The source received an invalid request."); return }
            val operation = request?.optString("operation").orEmpty()
            val args = request?.optJSONObject("args") ?: JSONObject()
            // Hosts before the playback flag sent every resolve as foreground; keeping that default is safe.
            val playback = command == 2 || (command == 20 && operation == "stream.resolve" && args.optBoolean("playback", true))
            val speculative = command == 20 && operation == "stream.resolve" && !playback
            if (jobs.containsKey(key)) { output?.close(); return }
            // Prefetch may be dropped, but a real playback request must never wait behind background work.
            if (jobs.size >= MAX_JOBS) {
                if (speculative) { output?.close(); send(reply, 12, token, BUSY); return }
                jobs.entries.firstOrNull { it.value.speculative }?.let { entry ->
                    if (jobs.remove(entry.key) != null) {
                        entry.value.job.cancel(); ImportEngine.stop(entry.key)
                        // Tell the host promptly instead of leaving its prefetch worker waiting.
                        send(entry.value.reply, 12, entry.value.token, BUSY)
                    }
                }
                if (jobs.size >= HARD_JOBS) { output?.close(); send(reply, 12, token, BUSY); return }
            }
            val death = IBinder.DeathRecipient { jobs.remove(key)?.job?.cancel(); ImportEngine.stop(key) }
            try { reply.binder.linkToDeath(death, 0) } catch (_: RemoteException) { output?.close(); return }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val result = when (command) {
                        1 -> withTimeout(300_000) { catalog.preview(payload) }
                        2 -> sources.download(JSONObject(payload), requireNotNull(output), key) { progress -> send(reply, 11, token, progress.toString()) }
                        else -> when (operation) {
                            "stream.prepare" -> {
                                val items = args.getJSONArray("items")
                                require(items.length() <= 100)
                                BackgroundMatches.offer(this@SpotifySourceService, (0 until items.length()).map(items::getJSONObject), 2)
                                JSONObject().put("ok", true)
                            }
                            "stream.resolve" -> withTimeout(50_000) {
                                val trace = if (playback && args.optBoolean("playbackDiagnostics")) PlaybackTrace { diagnostic ->
                                    runCatching {
                                        reply.send(Message.obtain(null, 11).apply {
                                            data = Bundle().apply { putString("token", token); putBundle("diagnostic", diagnostic) }
                                        })
                                    }
                                } else null
                                sources.resolve(args.getJSONObject("item"), key, args.optBoolean("refresh"), playback,
                                    trace = trace, quality = args.optString("quality", "auto")).also { it.remove("info") }
                            }
                            else -> withTimeout(85_000) { catalog.call(operation, args) }
                        }
                    }
                    result(reply, token, result)
                } catch (e: TimeoutCancellationException) {
                    ImportEngine.stop(key)
                    val playing = operation == "stream.resolve"
                    send(reply, 12, token, if (playing) "The music source took too long to return audio. Tap Play to retry."
                        else "The service took too long. Retry this song or refresh the page.", retryable = !playing)
                } catch (e: CancellationException) { ImportEngine.stop(key); throw e }
                catch (e: LinkageError) { send(reply, 12, token, "The audio engine couldn't start. Update Sync.") }
                catch (e: Exception) {
                    send(reply, 12, token, userError(e), retryable = e !is app.lynli.klang.importing.PlaybackAccessException && e !is PlaybackExtractorTimeout)
                }
                finally { output?.close(); jobs.remove(key); runCatching { reply.binder.unlinkToDeath(death, 0) } }
            }
            jobs[key] = Task(job, speculative, reply, token); job.start()
        }
    })
    override fun onCreate() { super.onCreate(); catalog = SyncProviders.catalog(this); sources = RecordingSources.get(this); BackgroundLibrary.schedule(this) }
    override fun onBind(intent: Intent?): IBinder = messenger.binder
    override fun onDestroy() { jobs.keys.forEach(ImportEngine::stop); scope.cancel(); super.onDestroy() }
    private fun send(reply: Messenger, code: Int, token: String, json: String, retryable: Boolean = true) {
        runCatching { reply.send(Message.obtain(null, code).apply { data = Bundle().apply { putString("token", token); putString("json", json); if (!retryable) putBoolean("retryable", false) } }) }
    }
    private suspend fun result(reply: Messenger, token: String, result: JSONObject) {
        val bytes = result.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 16 * 1024 * 1024) { "Response is too large" }
        val pipe = ParcelFileDescriptor.createPipe()
        try {
            reply.send(Message.obtain(null, 10).apply { data = Bundle().apply { putString("token", token); putParcelable("metadata", pipe[0]) } })
            pipe[0].close()
            val cancellation = currentCoroutineContext().job.invokeOnCompletion { runCatching { pipe[1].close() } }
            try { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) } } finally { cancellation.dispose() }
        } finally { pipe.forEach { runCatching { it.close() } } }
    }
    private fun userError(e: Exception): String = when (e) {
        is ImportEngineException, is PlaybackExtractorTimeout -> e.message.orEmpty()
        is app.lynli.klang.importing.PlaybackAccessException, is YouTubePlaybackException, is DirectAudioException -> e.message.orEmpty()
        is moe.rukamori.archivetune.spotify.Spotify.SpotifyException -> when (e.statusCode) {
            401 -> "Spotify login expired. Log in again in the plugin's settings."
            403 -> "Spotify denied this request for your account or this playlist."
            429 -> "Spotify is limiting requests. Try again in ${e.retryAfterSec.coerceAtLeast(1)} seconds."
            412 -> "Spotify changed its web API. Refresh or update the plugin."
            else -> "Spotify couldn't complete the request (${e.statusCode})."
        }
        is IllegalArgumentException, is IllegalStateException -> e.message?.take(300).orEmpty().ifBlank { "The source couldn't complete the request." }
        else -> "The music service couldn't complete the request. Check your connection and retry."
    }
    companion object {
        const val HOST = "io.github.lynlioss.klang"
        private const val MAX_JOBS = 12
        // Foreground work may exceed the soft cap so playback can never be starved by prefetch.
        private const val HARD_JOBS = 20
        private const val BUSY = "The source is busy finishing other songs. Retry in a moment."
    }
}
