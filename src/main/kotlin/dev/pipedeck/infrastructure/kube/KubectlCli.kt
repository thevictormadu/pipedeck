package dev.pipedeck.infrastructure.kube

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.pipedeck.infrastructure.cli.CommandResult
import dev.pipedeck.infrastructure.cli.CommandRunner
import dev.pipedeck.infrastructure.cli.CommandSpec
import dev.pipedeck.infrastructure.cli.Executables
import dev.pipedeck.infrastructure.cli.StreamEvent
import dev.pipedeck.domain.ports.LogEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import dev.pipedeck.infrastructure.fly.FlyErrors
import java.io.File
import java.nio.file.Path
import java.time.Duration

/** An explicit kubeconfig context and namespace. Every cluster command names both; the current context is never used. */
data class KubeScope(val context: String, val namespace: String) {
    override fun toString() = "$context / $namespace"

    companion object {
        private val DNS_LABEL = Regex("[a-z0-9]([-a-z0-9]*[a-z0-9])?")
        private val DNS_SUBDOMAIN = Regex("[a-z0-9]([-a-z0-9.]*[a-z0-9])?")

        fun validNamespace(n: String) = n.length <= 63 && DNS_LABEL.matches(n)

        /** Kubeconfig context names are free-form (ARNs contain ':' and '/'); only flag-like or control characters are refused. */
        fun validContext(c: String) = c.isNotBlank() && c.length <= 253 && !c.startsWith("-") && c.none { it.isISOControl() }

        fun validName(n: String) = n.length <= 253 && DNS_SUBDOMAIN.matches(n)

        private val LABEL_KEY = Regex("""([a-z0-9]([-a-z0-9.]*[a-z0-9])?/)?[A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?""")
        private val LABEL_VALUE = Regex("""([A-Za-z0-9]([-A-Za-z0-9_.]*[A-Za-z0-9])?)?""")

        /** Equality-only label selector `k=v,k2=v2` with valid label keys and values (nothing else can be expressed). */
        fun validSelector(s: String) = s.isNotEmpty() && s.length <= 1024 && s.split(',').all { term ->
            val parts = term.split('=')
            parts.size == 2 && parts[0].length <= 317 && LABEL_KEY.matches(parts[0]) && parts[1].length <= 63 && LABEL_VALUE.matches(parts[1])
        }

        fun selector(labels: Map<String, String>): String? =
            labels.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }.takeIf { labels.isNotEmpty() && validSelector(it) }

        fun of(context: String, namespace: String): KubeScope? =
            KubeScope(context.trim(), namespace.trim()).takeIf { validContext(it.context) && validNamespace(it.namespace) }
    }
}

/**
 * The only resource types PipeDeck reads. [byNameOnly]: read one object by name when the user clicks it, never listed
 * or polled (ConfigMaps and Secrets the Deployment references, owner decisions 71 and 74).
 */
enum class KubeResource(val arg: String, val label: String, val byNameOnly: Boolean = false) {
    DEPLOYMENTS("deployments", "Deployments"),
    REPLICASETS("replicasets", "ReplicaSets"),
    PODS("pods", "Pods"),
    EVENTS("events", "Events"),
    SERVICES("services", "Services"),
    HTTPROUTES("httproutes.gateway.networking.k8s.io", "HTTPRoutes"),
    LEASES("leases.coordination.k8s.io", "Leases"),
    CONFIGMAPS("configmaps", "ConfigMaps", byNameOnly = true),
    SECRETS("secrets", "Secrets", byNameOnly = true),
    /** HNC's per-namespace `hierarchy` object (parent and children), read by name only for namespace discovery (decision 87). */
    HIERARCHY("hierarchyconfigurations.hnc.x-k8s.io", "Namespace hierarchy", byNameOnly = true),
}

enum class KubeFailureKind(val title: String) {
    KUBECTL_MISSING("kubectl not found"),
    CONTEXT_MISSING("Context not found"),
    AUTH("Not signed in to the cluster"),
    FORBIDDEN("Not allowed"),
    NOT_FOUND("Not found"),
    UNSUPPORTED("Not available on this cluster"),
    NO_PREVIOUS("No previous container"),
    UNREACHABLE("Cluster unreachable"),
    TIMEOUT("Timed out"),
    REJECTED("Refused by PipeDeck"),
    UNKNOWN("Unexpected error"),
}

/** [hint] is a command the user may run themselves in a terminal (never run by PipeDeck). */
data class KubeFailure(val kind: KubeFailureKind, val message: String, val hint: String? = null)

sealed interface KubeCall<out T> {
    data class Ok<T>(val value: T) : KubeCall<T>
    data class Failed(val failure: KubeFailure) : KubeCall<Nothing>
}

/** Interprets kubectl 1.x diagnostics (captured from real runs, see docs/kubernetes-capability.md). */
object KubeErrors {
    private val KLOG = Regex("""^[EIWF]\d{4} [\d:.]+\s+\d+ \S+:\d+\] """)
    private val PLUGIN = Regex("""executable (\S+) not found""")

    fun classify(result: CommandResult, scope: KubeScope?): KubeFailure? = when (result) {
        is CommandResult.LaunchFailed -> KubeFailure(KubeFailureKind.KUBECTL_MISSING, "Could not run kubectl: ${FlyErrors.sanitize(result.message)}")
        is CommandResult.TimedOut -> KubeFailure(KubeFailureKind.TIMEOUT, "kubectl did not answer within ${result.elapsed.seconds}s")
        is CommandResult.OutputLimitExceeded -> KubeFailure(KubeFailureKind.UNKNOWN, "kubectl returned more than ${result.limitBytes / (1024 * 1024)} MB; the response was ignored")
        is CommandResult.Exited -> if (result.exitCode == 0) null else classifyText(result.stderr, scope)
    }

    fun classifyText(stderr: String, scope: KubeScope?): KubeFailure {
        val t = stderr.lowercase()
        val ctx = scope?.context
        val retry = scope?.let { "kubectl --context ${it.context} -n ${it.namespace} get pods" }
        return when {
            Regex("""context "[^"]*" does not exist""").containsMatchIn(t) || "context was not found" in t ->
                KubeFailure(KubeFailureKind.CONTEXT_MISSING, "Context \"${ctx.orEmpty()}\" is not in your kubeconfig", "kubectl config get-contexts")
            PLUGIN.containsMatchIn(stderr) ->
                KubeFailure(KubeFailureKind.AUTH, "The kubeconfig sign-in plugin \"${PLUGIN.find(stderr)!!.groupValues[1]}\" was not found. Set the kubectl path to where it can be found, or install it.")
            "getting credentials" in t || "unauthorized" in t || "must be logged in" in t || "token has expired" in t || "refresh token" in t ->
                KubeFailure(KubeFailureKind.AUTH, "Not signed in to \"${ctx.orEmpty()}\", or the credentials expired", retry)
            "forbidden" in t -> KubeFailure(KubeFailureKind.FORBIDDEN, firstLine(stderr).replace(Regex("""^Error from server \(Forbidden\):\s*"""), ""))
            "doesn't have a resource type" in t || "no matches for kind" in t ->
                KubeFailure(KubeFailureKind.UNSUPPORTED, "This cluster does not have that resource type")
            "previous terminated container" in t -> KubeFailure(KubeFailureKind.NO_PREVIOUS, "The container has not restarted, so there is no previous log")
            "(notfound)" in t || ("error from server" in t && " not found" in t) -> KubeFailure(KubeFailureKind.NOT_FOUND, firstLine(stderr).replace(Regex("""^Error from server \(NotFound\):\s*"""), ""))
            "deadline exceeded" in t || "unable to return a response in the time allotted" in t || "client.timeout" in t ->
                KubeFailure(KubeFailureKind.TIMEOUT, "The cluster did not answer in time")
            "connection refused" in t || "no such host" in t || "i/o timeout" in t || "network is unreachable" in t ||
                "tls handshake timeout" in t || "dial tcp" in t -> KubeFailure(KubeFailureKind.UNREACHABLE, "Cannot reach the cluster for \"${ctx.orEmpty()}\"")
            else -> KubeFailure(KubeFailureKind.UNKNOWN, firstLine(stderr).ifEmpty { "kubectl failed without a message" })
        }
    }

    /** First meaningful line, without klog prefixes; URLs reduced to scheme and host, tokens hidden. */
    private fun firstLine(stderr: String): String = FlyErrors.sanitize(
        stderr.lineSequence().map { KLOG.replace(it, "").trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().removePrefix("error: "),
    )
}

/**
 * Defence in depth: every argv is checked against the read-only allowlist before a process starts. Cluster commands
 * must name `--context` and `--namespace`; no write verbs, `exec`, `port-forward`, all-namespaces, listed secrets or
 * `config use-context` / `set-*`.
 */
internal object KubeReadOnly {
    private val RESOURCES = KubeResource.entries.map { it.arg }.toSet()
    private val BY_NAME_ONLY = KubeResource.entries.filter { it.byNameOnly }.map { it.arg }.toSet()

    fun allows(args: List<String>): Boolean {
        var i = 0
        var context = false
        var namespace = false
        while (i < args.size && args[i].startsWith("-")) {
            when {
                args[i] == "--context" && i + 1 < args.size && KubeScope.validContext(args[i + 1]) -> { context = true; i += 2 }
                args[i] == "--namespace" && i + 1 < args.size && KubeScope.validNamespace(args[i + 1]) -> { namespace = true; i += 2 }
                Regex("""--request-timeout=\d+s""").matches(args[i]) -> i++
                else -> return false
            }
        }
        val rest = args.drop(i)
        return when (rest.firstOrNull()) {
            "version" -> !namespace && rest.drop(1).let { it == listOf("--client", "-o", "json") || (context && it == listOf("-o", "json")) }
            "config" -> !context && !namespace && rest.drop(1) == listOf("get-contexts", "-o", "name")
            "get" -> context && namespace && getArgs(rest.drop(1))
            "logs" -> context && namespace && logArgs(rest.drop(1))
            else -> false
        }
    }

    private fun getArgs(a: List<String>): Boolean {
        if (a.isEmpty() || a[0] !in RESOURCES) return false
        val named = a.size >= 2 && !a[1].startsWith("-")
        if (a[0] in BY_NAME_ONLY && !named) return false
        var tail = if (named) { if (!KubeScope.validName(a[1])) return false; a.drop(2) } else a.drop(1)
        tail.firstOrNull()?.takeIf { it.startsWith("--selector=") }?.let { sel ->
            if (a.size >= 2 && !a[1].startsWith("-")) return false
            if (!KubeScope.validSelector(sel.removePrefix("--selector="))) return false
            tail = tail.drop(1)
        }
        return tail == listOf("-o", "json")
    }

    /**
     * One pod (`POD [-c C] …`) or the pods of one Deployment (`--selector=… -c C … --prefix --max-log-requests=N`, never
     * `--previous`, and always with an explicit container and tail).
     */
    private fun logArgs(a: List<String>): Boolean {
        if (a.isEmpty()) return false
        val bySelector = a[0].startsWith("--selector=")
        if (bySelector) { if (!KubeScope.validSelector(a[0].removePrefix("--selector="))) return false }
        else if (!KubeScope.validName(a[0])) return false
        var i = 1
        var container = false
        var tail = false
        while (i < a.size) {
            when {
                a[i] == "-c" && i + 1 < a.size && KubeScope.validName(a[i + 1]) -> { container = true; i += 2 }
                a[i] == "--previous" && !bySelector -> i++
                a[i] in setOf("--follow", "--timestamps") -> i++
                Regex("""--tail=\d+""").matches(a[i]) -> { tail = true; i++ }
                bySelector && a[i] == "--prefix" -> i++
                bySelector && Regex("""--max-log-requests=\d{1,2}""").matches(a[i]) -> i++
                else -> return false
            }
        }
        return !bySelector || (container && tail)
    }
}

/**
 * One exact container log: never "latest pod"; a replaced pod is a different request.
 * With [selector] set it is instead the [container] of every pod matching the Deployment's selector at start
 * (`--prefix`ed per pod, [tail] lines each); [pod] is then only a label.
 */
data class KubeLogRequest(
    val pod: String, val container: String, val previous: Boolean, val follow: Boolean, val tail: Int, val timestamps: Boolean = false,
    val selector: String? = null, val maxRequests: Int = 0,
) {
    init {
        require(!(previous && follow)) { "A previous container log cannot be followed" }
        require(selector == null || !previous) { "Previous logs are per pod" }
    }
}

/**
 * Turns a `kubectl logs` process into log events. Exit 0 is the end of the log (for a follow stream: the container
 * stopped or the connection closed). Errors are classified; none is retried automatically, because a retry re-reads
 * only the last lines and could silently show another container instance.
 */
object KubeLogs {
    fun events(stream: Flow<StreamEvent>, scope: KubeScope, r: KubeLogRequest): Flow<LogEvent> = flow {
        var received = false
        stream.collect { e ->
            when (e) {
                is StreamEvent.Output -> { received = received || e.text.isNotEmpty(); emit(LogEvent.Chunk(e.text)) }
                is StreamEvent.LaunchFailed -> emit(LogEvent.Unavailable("Could not run kubectl: ${FlyErrors.sanitize(e.message)}"))
                is StreamEvent.Exited -> if (e.exitCode == 0) emit(LogEvent.Completed) else {
                    val text = message(KubeErrors.classifyText(e.stderr, scope), scope, r)
                    emit(if (received) LogEvent.Disconnected(text, retryable = false) else LogEvent.Unavailable(text))
                }
            }
        }
    }

    fun message(f: KubeFailure, scope: KubeScope, r: KubeLogRequest): String = if (r.selector != null) when (f.kind) {
        KubeFailureKind.NOT_FOUND -> "No pod of ${r.pod} has a container ${r.container} in ${scope.namespace}, or the pods were replaced. Reconnect to read the current pods."
        else -> "${f.kind.title}: ${f.message}" + (f.hint?.let { ". You can run: $it" } ?: "")
    } else when (f.kind) {
        KubeFailureKind.NO_PREVIOUS -> "Container ${r.container} in ${r.pod} has not restarted, so there is no previous log."
        KubeFailureKind.NOT_FOUND -> "Pod ${r.pod} or container ${r.container} no longer exists in ${scope.namespace}. " +
            "PipeDeck does not switch to a replacement pod; open a current pod from the pipeline's RUNTIME section."
        else -> "${f.kind.title}: ${f.message}" + (f.hint?.let { ". You can run: $it" } ?: "")
    }
}

/**
 * Read-only kubectl. Uses the user's kubeconfig as is: never switches or edits contexts, never reads secrets.
 * The child PATH includes kubectl's own folder and common install folders so kubeconfig sign-in plugins
 * (e.g. kubelogin, aws) resolve when the IDE was started without the shell's PATH.
 */
class KubectlCli(private val runner: CommandRunner, private val pathOverride: () -> String?) {

    fun executable(): Executables.Resolution = Executables.resolve("kubectl", pathOverride())

    suspend fun clientVersion(): KubeCall<String> =
        call(listOf("version", "--client", "-o", "json"), null, Duration.ofSeconds(10)) { gitVersion(it, "clientVersion") }

    /** Local only: context names from the kubeconfig. */
    suspend fun contexts(): KubeCall<List<String>> =
        call(listOf("config", "get-contexts", "-o", "name"), null, Duration.ofSeconds(10)) { out -> out.lines().map { it.trim() }.filter { it.isNotEmpty() } }

    suspend fun serverVersion(context: String): KubeCall<String> =
        call(listOf("--context", context, TIMEOUT_FLAG, "version", "-o", "json"), KubeScope(context, "")) { gitVersion(it, "serverVersion") }

    /** `get RESOURCE [NAME | --selector=k=v,…] -o json` in exactly [scope]. */
    suspend fun get(scope: KubeScope, resource: KubeResource, name: String? = null, selector: String? = null): KubeCall<JsonObject> =
        call(scoped(scope) + listOfNotNull("get", resource.arg, name, selector?.let { "--selector=$it" }) + listOf("-o", "json"), scope) {
            runCatching { JsonParser.parseString(it).asJsonObject }.getOrNull()
        }

    /**
     * `logs POD -c CONTAINER --tail=N [--previous | --follow] [--timestamps]` for exactly one pod and container, or
     * `logs --selector=… -c CONTAINER --tail=N [--follow] [--timestamps] --prefix --max-log-requests=N` for a Deployment's pods.
     * A follow stream has no request timeout (kubectl would cut the stream); cancelling the flow kills the process.
     */
    fun logs(scope: KubeScope, request: KubeLogRequest): Flow<LogEvent> {
        val args = listOf("--context", scope.context, "--namespace", scope.namespace) + (if (request.follow) emptyList() else listOf(TIMEOUT_FLAG)) +
            listOf("logs", request.selector?.let { "--selector=$it" } ?: request.pod, "-c", request.container, "--tail=${request.tail}") +
            listOfNotNull("--previous".takeIf { request.previous }, "--follow".takeIf { request.follow }, "--timestamps".takeIf { request.timestamps }) +
            (if (request.selector != null) listOf("--prefix", "--max-log-requests=${request.maxRequests}") else emptyList())
        if (!KubeReadOnly.allows(args)) return flowOf(LogEvent.Unavailable("PipeDeck only runs read-only kubectl commands with an explicit context and namespace"))
        val exe = when (val r = executable()) {
            is Executables.Resolution.Found -> r.path
            is Executables.Resolution.NotFound -> return flowOf(LogEvent.Unavailable(r.message))
        }
        val spec = CommandSpec(exe, args, timeout = Duration.ofSeconds(60), maxStderrBytes = 16 * 1024, env = environment(exe))
        return KubeLogs.events(runner.stream(spec), scope, request)
    }

    internal fun scoped(scope: KubeScope) = listOf("--context", scope.context, "--namespace", scope.namespace, TIMEOUT_FLAG)

    internal fun environment(exe: Path, pathEnv: String? = System.getenv("PATH")): Map<String, String> {
        val dirs = listOfNotNull(exe.parent?.toString()) + pathEnv.orEmpty().split(File.pathSeparatorChar).filter { it.isNotBlank() } + Executables.commonDirs()
        return mapOf("PATH" to dirs.distinct().joinToString(File.pathSeparator))
    }

    private suspend fun <T> call(args: List<String>, scope: KubeScope?, timeout: Duration = Duration.ofSeconds(25), parse: (String) -> T?): KubeCall<T> {
        if (!KubeReadOnly.allows(args)) return KubeCall.Failed(KubeFailure(KubeFailureKind.REJECTED, "PipeDeck only runs read-only kubectl commands with an explicit context and namespace"))
        val exe = when (val r = executable()) {
            is Executables.Resolution.Found -> r.path
            is Executables.Resolution.NotFound -> return KubeCall.Failed(KubeFailure(KubeFailureKind.KUBECTL_MISSING, r.message))
        }
        val result = runner.run(CommandSpec(exe, args, timeout = timeout, env = environment(exe)))
        KubeErrors.classify(result, scope)?.let { return KubeCall.Failed(it) }
        return parse((result as CommandResult.Exited).stdoutText)?.let { KubeCall.Ok(it) }
            ?: KubeCall.Failed(KubeFailure(KubeFailureKind.UNKNOWN, "Unrecognised output from kubectl ${args.firstOrNull { !it.startsWith("-") && it != scope?.context && it != scope?.namespace }}"))
    }

    private fun gitVersion(json: String, key: String): String? =
        runCatching { JsonParser.parseString(json).asJsonObject.getAsJsonObject(key).get("gitVersion").asString }.getOrNull()

    companion object {
        /** kubectl's own server-side timeout, shorter than the process timeout so its message is reported. */
        const val TIMEOUT_FLAG = "--request-timeout=20s"
    }
}
