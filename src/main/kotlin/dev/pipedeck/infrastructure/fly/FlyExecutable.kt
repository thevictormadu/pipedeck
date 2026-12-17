package dev.pipedeck.infrastructure.fly

import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Finds an absolute, executable `fly`. An IDE started from the Dock/Start menu may not have the shell's PATH, so
 * common install locations are checked too. An explicit user path wins and is never silently replaced.
 */
object FlyExecutable {
    sealed interface Resolution {
        data class Found(val path: Path, val fromOverride: Boolean) : Resolution
        data class NotFound(val message: String) : Resolution
    }

    fun resolve(
        override: String?,
        pathEnv: String? = System.getenv("PATH"),
        home: String = System.getProperty("user.home"),
        windows: Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
    ): Resolution {
        override?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val p = Path.of(raw)
            return when {
                !p.isAbsolute -> Resolution.NotFound("The fly path must be absolute: $raw")
                !Files.isRegularFile(p) -> Resolution.NotFound("No file at $raw")
                !Files.isExecutable(p) -> Resolution.NotFound("$raw is not executable")
                else -> Resolution.Found(p.toAbsolutePath().normalize(), true)
            }
        }
        val names = if (windows) listOf("fly.exe") else listOf("fly")
        val dirs = pathEnv.orEmpty().split(File.pathSeparatorChar).filter { it.isNotBlank() } +
            if (windows) emptyList() else listOf("/opt/homebrew/bin", "/usr/local/bin", "$home/bin", "$home/.local/bin")
        for (dir in dirs.distinct()) {
            val d = Path.of(dir)
            // Relative PATH entries (".") depend on the working directory and are not trusted.
            if (!d.isAbsolute) continue
            for (n in names) {
                val c = d.resolve(n)
                if (Files.isRegularFile(c) && Files.isExecutable(c)) return Resolution.Found(c.toAbsolutePath().normalize(), false)
            }
        }
        return Resolution.NotFound("fly was not found on PATH or in common install locations")
    }
}
