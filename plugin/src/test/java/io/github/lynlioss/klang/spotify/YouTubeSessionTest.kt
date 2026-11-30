package io.github.lynlioss.klang.spotify

import org.junit.Assert.*
import org.junit.Test

class YouTubeSessionTest {
    private fun cookie(domain: String, name: String, expiry: Long = 200) =
        "$domain\tTRUE\t/\tTRUE\t$expiry\t$name\ttest-value"

    @Test fun keepsOnlyUnexpiredYoutubeCookies() {
        val valid = cookie(".youtube.com", "__Secure-3PSID")
        val raw = listOf("# Netscape HTTP Cookie File", "#HttpOnly_$valid", cookie(".google.com", "SID"),
            cookie(".notyoutube.com", "SID"), cookie(".youtube.com", "OLD", 50)).joinToString("\n")
        assertEquals("# Netscape HTTP Cookie File\n$valid\n", youtubeCookieJar(raw.byteInputStream(), 100))
    }
    @Test fun rejectsMissingExpiredOrOversizedSessions() {
        for (raw in listOf(cookie(".youtube.com", "PREF"), cookie(".youtube.com", "SID", 1),
            cookie(".example.com", "SID"), "a".repeat(512 * 1024 + 1))) {
            assertThrows(IllegalArgumentException::class.java) { youtubeCookieJar(raw.byteInputStream(), 100) }
        }
    }
}
