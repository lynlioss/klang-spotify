package app.lynli.klang.importing

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** Verify the lazy fallback once, before any recording process can use its extracted files. */
internal class PythonRuntime(
    private val inspect: (File, File) -> List<String> = ::pythonRuntimeIssues,
    private val probe: (File, Map<String, String>, Long) -> Unit = ::probePythonRuntime,
    private val timeoutMs: Long = 5_000,
) {
    private var ready = false

    @Synchronized
    fun ensureReady(python: File, native: File, cache: File, repair: () -> Unit,
        report: (String, Boolean) -> Unit = { _, _ -> }) {
        if (ready) return
        report("validate", false)
        var issues = inspect(python, native)
        val extractedIssues = issues.any { it in EXTRACTED_PYTHON_ISSUES }
        if (extractedIssues) {
            report("repair", false)
            repair()
            issues = inspect(python, native)
        }
        if (issues.isNotEmpty()) throw IOException("The bundled Python runtime is incomplete.")
        report("probe", false)
        probe(File(native, "libpython.so"), pythonRuntimeEnvironment(python, native, cache), timeoutMs)
        ready = true
        report("python-ready", true)
    }

    private companion object {
        val EXTRACTED_PYTHON_ISSUES = setOf("support-library", "python-library", "stdlib-codecs", "stdlib-os",
            "stdlib-encodings", "stdlib-ssl", "certificate")
    }
}

/** Compare the critical extracted files with the installed archive, including their CRCs. */
internal fun pythonRuntimeIssues(python: File, native: File): List<String> {
    val executable = File(native, "libpython.so")
    val issues = mutableListOf<String>()
    if (!executable.isFile || !executable.canExecute() || !hasElfHeader(executable)) issues += "python-executable"
    val nativeSupport = File(native, "libandroid-support.so")
    try {
        ZipFile(File(native, "libpython.zip.so")).use { archive ->
            val library = archive.entries().asSequence().firstOrNull {
                it.name.matches(Regex("usr/lib/libpython3\\.\\d+\\.so\\.1\\.0"))
            }
            val version = library?.name?.substringAfter("usr/lib/libpython")?.substringBefore(".so")
                ?: return issues + "python-library-archive"
            val critical = linkedMapOf(
                "support-library" to "usr/lib/libandroid-support.so",
                "python-library" to library.name,
                "stdlib-codecs" to "usr/lib/python$version/codecs.py",
                "stdlib-os" to "usr/lib/python$version/os.py",
                "stdlib-encodings" to "usr/lib/python$version/encodings/__init__.py",
                "stdlib-ssl" to "usr/lib/python$version/ssl.py",
                "certificate" to "usr/etc/tls/cert.pem",
            )
            for ((label, relative) in critical) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException("Python validation interrupted.")
                val expected = archive.getEntry(relative)
                val actual = File(python, relative)
                if (expected == null || !actual.isFile || !actual.canRead() || expected.size <= 0 ||
                    actual.length() != expected.size || fileCrc(actual) != expected.crc ||
                    (relative.endsWith(".so") || label == "python-library") && !hasElfHeader(actual)) {
                    issues += label
                }
            }
            // Android's executable linker may need this DT_NEEDED dependency beside libpython.so
            // before the child process's LD_LIBRARY_PATH is available. Keep the native copy in APK libs.
            val bundledSupport = archive.getEntry("usr/lib/libandroid-support.so")
            if (bundledSupport == null || !nativeSupport.isFile || !nativeSupport.canRead() || !hasElfHeader(nativeSupport) ||
                nativeSupport.length() != bundledSupport.size ||
                fileCrc(nativeSupport) != bundledSupport.crc) issues += "native-support-library"
        }
    } catch (error: InterruptedIOException) {
        throw error
    } catch (_: IOException) {
        issues += "runtime-archive"
    }
    return issues
}

private fun hasElfHeader(file: File): Boolean {
    if (file.length() < 64) return false
    return file.inputStream().use { input ->
        input.readNBytes(4).contentEquals(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
    }
}

private fun fileCrc(file: File): Long {
    val crc = CRC32()
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("Python validation interrupted.")
            val count = input.read(buffer)
            if (count < 0) break
            crc.update(buffer, 0, count)
        }
    }
    return crc.value
}

/** Keep these paths identical to youtubedl-android 0.18.1's execution environment. */
internal fun pythonRuntimeEnvironment(python: File, native: File, cache: File): Map<String, String> {
    val packages = requireNotNull(python.parentFile)
    return mapOf(
        "LD_LIBRARY_PATH" to listOf(File(python, "usr/lib"), File(packages, "ffmpeg/usr/lib"),
            File(packages, "aria2c/usr/lib")).joinToString(":") { it.absolutePath },
        "PYTHONHOME" to File(python, "usr").absolutePath,
        "HOME" to File(python, "usr").absolutePath,
        "SSL_CERT_FILE" to File(python, "usr/etc/tls/cert.pem").absolutePath,
        "TMPDIR" to cache.absolutePath,
        "PATH" to "${System.getenv("PATH").orEmpty()}:${native.absolutePath}",
    )
}

internal fun probePythonRuntime(executable: File, environment: Map<String, String>, timeoutMs: Long) =
    runPythonVersionProbe(listOf(executable.absolutePath, "--version"), environment, timeoutMs)

/** A local version check has no network work and never exports subprocess output to logs or UI. */
internal fun runPythonVersionProbe(command: List<String>, environment: Map<String, String>, timeoutMs: Long) {
    val process = ProcessBuilder(command).redirectErrorStream(true).apply { environment().putAll(environment) }.start()
    try {
        process.outputStream.close()
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) throw IOException("The bundled Python startup timed out.")
        val available = minOf(process.inputStream.available(), 2_048)
        val output = process.inputStream.readNBytes(available).toString(Charsets.UTF_8).trim()
        if (process.exitValue() != 0 || !output.startsWith("Python 3.")) {
            throw IOException("The bundled Python couldn't start (exit ${process.exitValue()}).")
        }
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        throw error
    } finally {
        process.destroy()
        if (process.isAlive) process.destroyForcibly()
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
    }
}
