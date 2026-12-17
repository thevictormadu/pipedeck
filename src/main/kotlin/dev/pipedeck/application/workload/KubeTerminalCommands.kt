package dev.pipedeck.application.workload

/**
 * Commands typed (never run) into an IDE Terminal tab for a linked workload (decision 75). Always explicit
 * `--context` and `-n`, so the user's kubeconfig current context does not matter. The user presses Enter.
 */
object KubeTerminalCommands {
    fun deployment(kubectl: String, b: WorkloadBinding): String =
        "${exe(kubectl)} ${scope(b)} get deployment ${quote(b.name)} -o wide"

    fun exec(kubectl: String, b: WorkloadBinding, pod: String, container: String): String =
        "${exe(kubectl)} ${scope(b)} exec -it ${quote(pod)} -c ${quote(container)} -- sh"

    private fun scope(b: WorkloadBinding) = "--context ${quote(b.context)} -n ${quote(b.namespace)}"

    /** A custom kubectl path from Settings is used as is; otherwise the user's shell finds `kubectl`. */
    private fun exe(path: String) = if (path.isBlank()) "kubectl" else quote(path)

    private val SAFE = Regex("[A-Za-z0-9._:/@=+,-]+")

    /** POSIX single quotes for anything outside a conservative safe set. */
    fun quote(s: String): String = if (SAFE.matches(s)) s else "'" + s.replace("'", "'\\''") + "'"
}
