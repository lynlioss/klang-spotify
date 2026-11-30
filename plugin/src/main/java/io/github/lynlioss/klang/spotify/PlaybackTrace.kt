package io.github.lynlioss.klang.spotify

import android.os.Bundle
import android.os.SystemClock
import app.lynli.klang.importing.ImportEngineException
import app.lynli.klang.importing.PlaybackAccessException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import java.io.IOException

/** A per-request timeline. The wire format contains fixed stage and result codes. */
internal class PlaybackTrace(private val emit: (Bundle) -> Unit) {
    private var next = 0

    fun start(stage: String): (String) -> Unit {
        val id = ++next
        val start = SystemClock.elapsedRealtime()
        fun report(result: String? = null) {
            emit(Bundle().apply {
                putString("stage", stage)
                putInt("stepId", id)
                putLong("startMs", start)
                if (result != null) {
                    putLong("durationMs", SystemClock.elapsedRealtime() - start)
                    putString("result", result)
                }
            })
        }
        report()
        var finished = false
        return { result ->
            if (!finished) {
                finished = true
                report(result)
            }
        }
    }
}

internal inline fun <T> PlaybackTrace?.measure(stage: String, block: () -> T): T {
    if (this == null) return block()
    val finish = start(stage)
    var result = "ok"
    try {
        return block()
    } catch (error: Throwable) {
        result = playbackTraceResult(error)
        throw error
    } finally {
        finish(result)
    }
}

internal fun playbackTraceResult(error: Throwable): String = when (error) {
    is TimeoutCancellationException, is java.io.InterruptedIOException -> "timeout"
    is CancellationException -> "cancelled"
    is ImportEngineException -> "engine_error"
    is PlaybackAccessException -> error.code
    is DirectAudioException -> when {
        error.message == "YouTube player status: LOGIN_REQUIRED" -> "login_required"
        error.message?.startsWith("YouTube player status:") == true -> "video_unavailable"
        error.cause != null -> playbackTraceResult(requireNotNull(error.cause))
        else -> error.message?.removePrefix("Direct audio HTTP ")?.takeIf { it.matches(Regex("[45][0-9]{2}")) }
            ?.let { "http_$it" } ?: "no_audio"
    }
    is YouTubePlaybackException -> "extraction_failed"
    is IOException -> "network_error"
    else -> "failed"
}
