package dev.pipedeck.application.logs

import java.io.BufferedWriter
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant

/**
 * The whole log of one stream in a temporary file, for logs longer than the in-memory limit (decision 101). Started
 * by [LogBuffer] only when it first drops a line, so short logs never touch the disk. The file is readable by the
 * owner only, reset when the log reloads and deleted when the log tab closes (and at exit). Not thread-safe; the
 * buffer calls it under its lock.
 */
class LogSpill(private val dir: Path, private val maxBytes: Long = DEFAULT_MAX_BYTES) {
    data class Info(val path: Path, val lines: Long, val bytes: Long, val capped: Boolean)

    private var out: BufferedWriter? = null
    var path: Path? = null
        private set
    private var lines = 0L
    private var bytes = 0L
    var capped = false
        private set
    /** Set when the file could not be written; spilling stops and the log stays memory-only. */
    var failure: String? = null
        private set

    val active: Boolean get() = out != null

    fun begin(retained: Collection<String>) {
        if (out != null || failure != null || closed) return
        try {
            Files.createDirectories(dir)
            val posix = "posix" in FileSystems.getDefault().supportedFileAttributeViews()
            val p = if (posix) Files.createTempFile(dir, "log-", ".log", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            else Files.createTempFile(dir, "log-", ".log")
            p.toFile().deleteOnExit()
            path = p
            out = Files.newBufferedWriter(p)
            retained.forEach(::write)
        } catch (e: IOException) {
            fail(e)
        }
    }

    fun write(line: String) {
        val w = out ?: return
        if (capped) return
        try {
            val n = line.length + 1L
            if (bytes + n > maxBytes) {
                capped = true
                w.write("… [PipeDeck: the full log copy stops here at ${maxBytes / (1024 * 1024)} MB]\n")
                return
            }
            w.write(line); w.write("\n")
            lines++; bytes += n
        } catch (e: IOException) {
            fail(e)
        }
    }

    /** Flushes and describes the file; null when nothing was spilled. */
    fun info(): Info? {
        val p = path ?: return null
        try { out?.flush() } catch (e: IOException) { fail(e); return null }
        return Info(p, lines, bytes, capped)
    }

    /** Deletes the file; a later [begin] starts a new one. */
    fun reset() {
        try { out?.close() } catch (_: IOException) {}
        path?.let { try { Files.deleteIfExists(it) } catch (_: IOException) {} }
        out = null; path = null; lines = 0; bytes = 0; capped = false; failure = null
    }

    private var closed = false

    /** Deletes the file for good; text still arriving from a stopping stream is not written. */
    fun close() { reset(); closed = true }

    private fun fail(e: IOException) {
        val f = "The full log could not be written to disk (${e.javaClass.simpleName})."
        reset()
        failure = f
    }

    companion object {
        const val DEFAULT_MAX_BYTES = 1024L * 1024 * 1024

        /** In the IDE's system folder, never in the project. */
        fun defaultDir(): Path = Path.of(com.intellij.openapi.application.PathManager.getSystemPath(), "pipedeck", "logs")

        /** Removes files left by a crashed IDE; recent ones may belong to another open IDE instance. */
        fun cleanUp(dir: Path, olderThan: Duration = Duration.ofDays(1), now: Instant = Instant.now()) {
            if (!Files.isDirectory(dir)) return
            try {
                Files.list(dir).use { s ->
                    s.filter { it.fileName.toString().startsWith("log-") && Files.getLastModifiedTime(it).toInstant().isBefore(now.minus(olderThan)) }
                        .forEach { try { Files.deleteIfExists(it) } catch (_: IOException) {} }
                }
            } catch (_: IOException) {}
        }
    }
}
