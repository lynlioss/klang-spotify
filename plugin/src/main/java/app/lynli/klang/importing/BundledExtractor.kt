package app.lynli.klang.importing

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import io.github.lynlioss.klang.spotify.R
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Keep fresh installs usable without a GitHub request on the playback path. */
internal object BundledExtractor {
    const val VERSION = "2026.11.23"
    const val SHA256 = "e8665ed64d6b9172773e812f891fb707a0cb1ee8d9ef4fc1acb00cabee4c5256"

    fun install(context: Context) {
        val binary = File(context.noBackupFilesDir, "youtubedl-android/yt-dlp/yt-dlp")
        installBundledExtractor(binary, YoutubeDL.version(context)) {
            context.resources.openRawResource(R.raw.playback_extractor).use { it.readBytes() }
        }
    }
}

internal fun installBundledExtractor(binary: File, updatedVersion: String?, bundledBytes: () -> ByteArray): Boolean {
    // Preserve a newer daily update installed by the existing updater.
    val updatedDate = updatedVersion?.take(10)?.takeIf { it.matches(Regex("\\d{4}\\.\\d{2}\\.\\d{2}")) }
    if (binary.isFile && binary.length() > 0 && updatedDate != null && updatedDate >= BundledExtractor.VERSION) return false
    fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }
    if (binary.isFile && digest(binary.readBytes()) == BundledExtractor.SHA256) return false
    val bytes = bundledBytes()
    check(digest(bytes) == BundledExtractor.SHA256) { "The bundled audio extractor failed its integrity check." }
    val directory = requireNotNull(binary.parentFile)
    check(directory.isDirectory || directory.mkdirs()) { "Couldn't prepare the audio extractor." }
    val temporary = File.createTempFile("extractor-", ".new", directory)
    try {
        temporary.outputStream().use { it.write(bytes) }
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        // An existing reader keeps its old file; a new reader only sees the complete replacement.
        Files.move(temporary.toPath(), binary.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally { temporary.delete() }
    return true
}
