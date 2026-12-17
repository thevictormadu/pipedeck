package dev.pipedeck.infrastructure.fly

import dev.pipedeck.infrastructure.cli.Executables
import java.nio.file.Path

/** Finds an absolute, executable `fly` (see [Executables]). */
object FlyExecutable {
    sealed interface Resolution {
        data class Found(val path: Path, val fromOverride: Boolean) : Resolution
        data class NotFound(val message: String) : Resolution
    }

    fun resolve(
        override: String?,
        pathEnv: String? = System.getenv("PATH"),
        home: String = System.getProperty("user.home"),
        windows: Boolean = Executables.isWindows(),
    ): Resolution = when (val r = Executables.resolve("fly", override, pathEnv, home, windows)) {
        is Executables.Resolution.Found -> Resolution.Found(r.path, r.fromOverride)
        is Executables.Resolution.NotFound -> Resolution.NotFound(r.message)
    }
}
