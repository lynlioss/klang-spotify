package app.lynli.klang.importing

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

internal class PlaybackExtractorTimeout : InterruptedIOException("YouTube took too long to provide an audio stream. Tap Play to retry.")
internal class PlaybackExtractorFailed(val diagnostic: String) : IOException("The YouTube extractor failed.")

/** Redirect output to private files so a helper holding a pipe cannot keep a finished timeout waiting. */
internal fun runPlaybackProcess(
    cache: File,
    command: (File) -> List<String>,
    environment: Map<String, String>,
    timeoutMs: Long,
    killGroup: (Int) -> Unit,
): String {
    val directory = Files.createTempDirectory(cache.toPath(), "audio-extract-").toFile()
    try {
        val pid = File(directory, "pid")
        val output = File(directory, "output")
        val errors = File(directory, "errors")
        val process = ProcessBuilder(command(pid))
            .redirectInput(File("/dev/null"))
            .redirectOutput(output)
            .redirectError(errors)
            .apply { environment().putAll(environment) }
            .start()
        try {
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) throw PlaybackExtractorTimeout()
            if (process.exitValue() != 0) {
                val diagnostic = errors.inputStream().use { it.readNBytes(64 * 1024).decodeToString() }
                throw PlaybackExtractorFailed(diagnostic)
            }
            val limit = 8 * 1024 * 1024
            val data = output.inputStream().use { it.readNBytes(limit + 1) }
            if (data.size > limit) throw IOException("The YouTube extractor returned too much metadata.")
            return data.decodeToString()
        } finally {
            if (process.isAlive) {
                runCatching {
                    if (pid.length() in 1..12) {
                        pid.readText().toIntOrNull()?.takeIf { it > 1 }?.let(killGroup)
                    }
                }
                process.destroyForcibly()
            }
        }
    } finally {
        directory.deleteRecursively()
    }
}

/** Put Python and its JavaScript helper in a dedicated process group before starting extraction. */
internal const val PLAYBACK_PYTHON_BOOTSTRAP =
    "import os, runpy, sys\n" +
    "os.setsid()\n" +
    "with open(sys.argv[1], 'w') as group: group.write(str(os.getpid()))\n" +
    "sys.argv = sys.argv[2:]\n" +
    "runpy.run_path(sys.argv[0], run_name='__main__')"
