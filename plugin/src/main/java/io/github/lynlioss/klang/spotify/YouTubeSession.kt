package io.github.lynlioss.klang.spotify

import android.content.Context
import java.io.File
import java.io.InputStream
import java.util.UUID

/** Import only the YouTube portion of a user-selected Netscape cookie file. */
internal fun youtubeCookieJar(input: InputStream, now: Long = System.currentTimeMillis() / 1000): String {
    val limit = 512 * 1024
    val data = input.readNBytes(limit + 1)
    require(data.size <= limit) { "Choose a YouTube cookies.txt file smaller than 512 KiB." }
    var signedIn = false
    val cookies = data.decodeToString().lineSequence().mapNotNull { line ->
        val fields = line.removePrefix("#HttpOnly_").split('\t')
        if (fields.size != 7) return@mapNotNull null
        val domain = fields[0].removePrefix(".").lowercase()
        if (domain !in setOf("youtube.com", "www.youtube.com", "music.youtube.com", "m.youtube.com")) return@mapNotNull null
        val expires = fields[4].toLongOrNull() ?: return@mapNotNull null
        if (expires != 0L && expires <= now || fields[1] !in setOf("TRUE", "FALSE") ||
            fields[3] !in setOf("TRUE", "FALSE") || !fields[2].startsWith('/') || fields[6].isBlank() ||
            fields.any { field -> field.any { it.isISOControl() } }) return@mapNotNull null
        if (fields[5] in setOf("SID", "__Secure-1PSID", "__Secure-3PSID", "LOGIN_INFO")) signedIn = true
        fields.joinToString("\t")
    }.toList()
    require(signedIn) { "This file has no current YouTube sign-in. Export cookies from a signed-in youtube.com session." }
    return cookies.joinToString("\n", prefix = "# Netscape HTTP Cookie File\n", postfix = "\n")
}

internal object YouTubeSession {
    private const val KEY = "youtube_session"
    private var directory: File? = null

    fun connected(context: Context) = AccountVault.get(context).get(KEY) != null
    fun save(context: Context, jar: String?) {
        prepare(context)
        AccountVault.get(context).putAll(mapOf(KEY to jar, "youtube_generation" to UUID.randomUUID().toString()))
        RecordingSources.get(context).clearCache()
    }

    // yt-dlp expects a writable cookie jar. Each invocation gets its own private file. On
    // process restart also remove any file a killed invocation could not clean up.
    @Synchronized fun prepare(context: Context): File = directory ?: File(context.cacheDir, "youtube-session").also {
        it.deleteRecursively()
        check(it.mkdirs()) { "Could not open temporary YouTube session storage." }
        directory = it
    }

    fun <T> withCookies(context: Context, block: (File?) -> T): T {
        val jar = AccountVault.get(context).get(KEY) ?: return block(null)
        val file = File.createTempFile("session-", ".txt", prepare(context))
        try {
            file.writeText(jar)
            return block(file)
        } finally { file.delete() }
    }
}
