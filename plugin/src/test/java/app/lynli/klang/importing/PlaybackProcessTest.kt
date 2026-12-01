package app.lynli.klang.importing

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PlaybackProcessTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun slowExtractorHitsItsDeadlineAndReleasesTemporaryFiles() {
        val groups = mutableListOf<Int>()
        val start = System.nanoTime()
        assertThrows(PlaybackExtractorTimeout::class.java) {
            runPlaybackProcess(temp.root, ::stuckProcess, emptyMap(), 500, groups::add)
        }
        assertEquals(1, groups.size)
        assertTrue((System.nanoTime() - start) / 1_000_000 < 3_000)
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun readingTheResponseDoesNotWaitOnTheExtractorsChildren() {
        val output = runPlaybackProcess(temp.root, {
            listOf("sh", "-c", "sleep 1 & printf response")
        }, emptyMap(), 5_000, {})
        assertEquals("response", output)
        assertTrue(temp.root.listFiles().orEmpty().isEmpty())
    }

    @Test fun cancellingAPlaybackRequestReleasesTheProcessGroup() = runBlocking {
        val group = CompletableDeferred<Int>()
        val process = launch(Dispatchers.IO) {
            runInterruptible {
                runPlaybackProcess(temp.root, ::stuckProcess, emptyMap(), 30_000) { group.complete(it) }
            }
        }
        try {
            withTimeout(5_000) {
                while (temp.root.listFiles().orEmpty().none { File(it, "pid").length() > 0 }) delay(10)
                process.cancelAndJoin()
                assertTrue(group.await() > 1)
            }
            assertTrue(temp.root.listFiles().orEmpty().isEmpty())
        } finally { process.cancel() }
    }

    private fun stuckProcess(pid: File): List<String> =
        listOf("sh", "-c", "echo \$\$ | tr -d '\\n' > \"\$1\"; exec sleep 10", "test-extractor", pid.absolutePath)
}
