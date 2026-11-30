package app.lynli.klang.importing

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class PythonRuntimeTest {
    private val elf = ByteArray(128) { 1 }.apply {
        this[0] = 0x7f; this[1] = 'E'.code.toByte(); this[2] = 'L'.code.toByte(); this[3] = 'F'.code.toByte()
    }
    private fun fixture(test: (File, File) -> Unit) {
        val directory = Files.createTempDirectory("klang-python-test").toFile()
        val native = File(directory, "native").apply { mkdirs() }
        val python = File(directory, "packages/python").apply { mkdirs() }
        val contents = linkedMapOf(
            "usr/lib/libandroid-support.so" to elf,
            "usr/lib/libpython3.12.so.1.0" to elf,
            "usr/lib/python3.12/codecs.py" to "codecs".toByteArray(),
            "usr/lib/python3.12/os.py" to "os".toByteArray(),
            "usr/lib/python3.12/encodings/__init__.py" to "encodings".toByteArray(),
            "usr/lib/python3.12/ssl.py" to "ssl".toByteArray(),
            "usr/etc/tls/cert.pem" to "certificate".toByteArray(),
        )
        File(native, "libpython.so").apply { writeBytes(elf); setExecutable(true) }
        File(native, "libandroid-support.so").writeBytes(elf)
        ZipOutputStream(File(native, "libpython.zip.so").outputStream()).use { zip ->
            for ((name, bytes) in contents) {
                zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
                File(python, name).apply { parentFile!!.mkdirs(); writeBytes(bytes) }
            }
        }
        try { test(python, native) } finally { directory.deleteRecursively() }
    }

    @Test fun completeExtractedRuntimeMatchesInstalledArchive() = fixture { python, native ->
        assertEquals(emptyList<String>(), pythonRuntimeIssues(python, native))
    }

    @Test fun missingSupportLibraryAndStdlibCannotPassBecauseDirectoryExists() = fixture { python, native ->
        File(python, "usr/lib/libandroid-support.so").delete()
        File(python, "usr/lib/python3.12/encodings/__init__.py").delete()
        File(python, "usr/etc/tls/cert.pem").delete()
        assertEquals(listOf("support-library", "stdlib-encodings", "certificate"), pythonRuntimeIssues(python, native))
    }

    @Test fun supportLibraryMustAlsoBeAdjacentToTheExecutable() = fixture { python, native ->
        File(native, "libandroid-support.so").delete()
        assertEquals(listOf("native-support-library"), pythonRuntimeIssues(python, native))
    }

    @Test fun sameLengthCorruptionInSharedPythonIsDetected() = fixture { python, native ->
        val shared = File(python, "usr/lib/libpython3.12.so.1.0")
        shared.writeBytes(shared.readBytes().apply { this[lastIndex] = 2 })
        assertEquals(listOf("python-library"), pythonRuntimeIssues(python, native))
    }

    @Test fun invalidArchiveDoesNotCountAsAValidExtractedRuntime() = fixture { python, native ->
        File(native, "libpython.zip.so").writeText("not a ZIP archive")
        assertEquals(listOf("runtime-archive"), pythonRuntimeIssues(python, native))
    }

    @Test fun healthyInitializationOnlyInspectsAndProbesOnce() = fixture { python, native ->
        var inspections = 0; var probes = 0; var repairs = 0
        val runtime = PythonRuntime(inspect = { _, _ -> inspections++; emptyList() },
            probe = { executable, environment, timeout ->
                probes++
                assertEquals(File(native, "libpython.so"), executable)
                assertEquals(File(python, "usr").absolutePath, environment["PYTHONHOME"])
                assertEquals(5_000L, timeout)
            })
        repeat(2) { runtime.ensureReady(python, native, native, repair = { repairs++ }) }
        assertEquals(1, inspections); assertEquals(1, probes); assertEquals(0, repairs)
    }

    @Test fun incompleteRuntimeIsRepairedAndRevalidatedBeforeFirstProbe() = fixture { python, native ->
        val calls = mutableListOf<String>()
        var repaired = false
        val runtime = PythonRuntime(inspect = { _, _ -> calls += "inspect"; if (repaired) emptyList() else listOf("support-library") },
            probe = { _, _, _ -> calls += "probe" })
        runtime.ensureReady(python, native, native, repair = { calls += "repair"; repaired = true })
        assertEquals(listOf("inspect", "repair", "inspect", "probe"), calls)
    }

    @Test fun unsuccessfulRepairDoesNotExecutePythonOrLoop() = fixture { python, native ->
        var repairs = 0; var probes = 0
        val runtime = PythonRuntime(inspect = { _, _ -> listOf("support-library") },
            probe = { _, _, _ -> probes++ })
        assertThrows(IOException::class.java) { runtime.ensureReady(python, native, native, repair = { repairs++ }) }
        assertEquals(1, repairs); assertEquals(0, probes)
    }

    @Test fun missingApkCompatibilityLibraryFailsWithoutReextractingPython() = fixture { python, native ->
        var repairs = 0; var probes = 0
        val runtime = PythonRuntime(inspect = { _, _ -> listOf("native-support-library") },
            probe = { _, _, _ -> probes++ })
        assertThrows(IOException::class.java) { runtime.ensureReady(python, native, native, repair = { repairs++ }) }
        assertEquals(0, repairs); assertEquals(0, probes)
    }

    @Test fun preflightUsesTheSameLibrarySearchPathsAsYoutubeDl() = fixture { python, native ->
        val packages = python.parentFile!!
        val environment = pythonRuntimeEnvironment(python, native, native)
        assertEquals(listOf(File(python, "usr/lib"), File(packages, "ffmpeg/usr/lib"),
            File(packages, "aria2c/usr/lib")).joinToString(":") { it.absolutePath }, environment["LD_LIBRARY_PATH"])
        assertEquals(File(python, "usr/etc/tls/cert.pem").absolutePath, environment["SSL_CERT_FILE"])
    }

    @Test fun localVersionProbeAcceptsPythonVersionOutput() {
        assumeTrue(File("/bin/echo").canExecute())
        runPythonVersionProbe(listOf("/bin/echo", "Python 3.12.0"), emptyMap(), 1_000)
    }

    @Test fun localVersionProbeRejectsUnexpectedOutputWithoutExposingIt() {
        assumeTrue(File("/bin/echo").canExecute())
        val error = assertThrows(IOException::class.java) {
            runPythonVersionProbe(listOf("/bin/echo", "private diagnostic value"), emptyMap(), 1_000)
        }
        assertFalse(error.message.orEmpty().contains("private diagnostic value"))
    }

    @Test fun localVersionProbeHasABoundedWait() {
        assumeTrue(File("/bin/sleep").canExecute())
        val started = System.nanoTime()
        assertThrows(IOException::class.java) {
            runPythonVersionProbe(listOf("/bin/sleep", "30"), emptyMap(), 100)
        }
        assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
    }

    @Test fun localVersionProbePreservesInterruption() {
        assumeTrue(File("/bin/sleep").canExecute())
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) {
                runPythonVersionProbe(listOf("/bin/sleep", "30"), emptyMap(), 1_000)
            }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally { Thread.interrupted() }
    }

    @Test fun engineFailurePointsToThePluginWithoutExposingTheCause() {
        val error = ImportEngineException(IOException("private path or token"))
        assertTrue(importError(error).contains("Update the Spotify Sync plugin"))
        assertFalse(importError(error).contains("private path"))
    }
}
