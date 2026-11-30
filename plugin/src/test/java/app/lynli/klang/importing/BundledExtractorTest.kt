package app.lynli.klang.importing

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class BundledExtractorTest {
    private fun resource() = java.io.File("src/main/res/raw/playback_extractor").readBytes()

    @Test fun staleAndMissingExtractorsInstallWithoutNetwork() {
        val root = Files.createTempDirectory("extractor").toFile()
        try {
            val binary = java.io.File(root, "yt-dlp/yt-dlp")
            assertTrue(installBundledExtractor(binary, "2025.11.12", ::resource))
            assertArrayEquals(resource(), binary.readBytes())
            assertFalse(installBundledExtractor(binary, null) { error("Already installed") })
            assertEquals(listOf("yt-dlp"), binary.parentFile!!.list()!!.toList())
        } finally { root.deleteRecursively() }
    }

    @Test fun dailyUpdatesNewerThanTheApkArePreserved() {
        val root = Files.createTempDirectory("extractor").toFile()
        try {
            val binary = java.io.File(root, "yt-dlp").apply { writeText("newer extractor") }
            assertFalse(installBundledExtractor(binary, "2026.11.30") { error("Must preserve newer update") })
            assertEquals("newer extractor", binary.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun corruptResourceCannotReplaceTheExistingExtractor() {
        val root = Files.createTempDirectory("extractor").toFile()
        try {
            val binary = java.io.File(root, "yt-dlp").apply { writeText("existing extractor") }
            assertThrows(IllegalStateException::class.java) { installBundledExtractor(binary, null) { byteArrayOf(1, 2, 3) } }
            assertEquals("existing extractor", binary.readText())
        } finally { root.deleteRecursively() }
    }
}
