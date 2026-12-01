package app.lynli.klang.importing

import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PlaybackProcessDeviceTest {
    @Test fun startsInstalledExtractorAndKillsAStalledProcessGroup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        ImportEngine.initializePlayback(context)
        val base = File(context.noBackupFilesDir, "youtubedl-android")
        val native = File(context.applicationInfo.nativeLibraryDir)
        val environment = pythonRuntimeEnvironment(File(base, "packages/python"), native, context.cacheDir)
        fun command(pid: File, target: File, vararg args: String) =
            listOf(File(native, "libpython.so").absolutePath, "-c", PLAYBACK_PYTHON_BOOTSTRAP,
                pid.absolutePath, target.absolutePath) + args

        val version = runPlaybackProcess(context.cacheDir, { pid ->
            command(pid, File(base, "yt-dlp/yt-dlp"), "--version")
        }, environment, 10_000, { Os.kill(-it, OsConstants.SIGKILL) })
        assertTrue(version.trim().matches(Regex("[0-9]{4}\\.[0-9]{2}\\.[0-9]{2}.*")))

        val stalled = File.createTempFile("extractor-test-", ".py", context.cacheDir)
        try {
            stalled.writeText("import time\ntime.sleep(30)\n")
            var killed = false
            assertThrows(PlaybackExtractorTimeout::class.java) {
                runPlaybackProcess(context.cacheDir, { command(it, stalled) }, environment, 2_000, {
                    Os.kill(-it, OsConstants.SIGKILL)
                    killed = true
                })
            }
            assertTrue("The playback watchdog must terminate the entire process group", killed)
        } finally { stalled.delete() }
    }
}
