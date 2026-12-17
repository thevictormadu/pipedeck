package dev.pipedeck.application.workload

import com.google.gson.JsonObject
import dev.pipedeck.infrastructure.kube.KubeCall
import dev.pipedeck.infrastructure.kube.KubeFailure
import dev.pipedeck.infrastructure.kube.KubeFailureKind
import dev.pipedeck.infrastructure.kube.KubeResource
import dev.pipedeck.infrastructure.kube.KubeScope
import dev.pipedeck.infrastructure.kube.KubectlCli
import java.time.Instant

/** One ConfigMap as read; values are kept only in the editor tab showing them (never cached, logged or stored). */
data class ConfigMapData(
    val name: String,
    val data: Map<String, String>,
    /** binaryData keys with their decoded size; contents are not shown. */
    val binary: Map<String, Int>,
    val immutable: Boolean,
    val resourceVersion: String?,
    val created: Instant?,
)

/** Read-only access to the ConfigMaps a linked Deployment references (owner decision 71). */
object WorkloadConfigMaps {
    suspend fun load(cli: KubectlCli, scope: KubeScope, name: String): KubeCall<ConfigMapData> {
        if (!KubeScope.validName(name)) return KubeCall.Failed(KubeFailure(KubeFailureKind.REJECTED, "\"$name\" is not a valid ConfigMap name"))
        return when (val r = cli.get(scope, KubeResource.CONFIGMAPS, name)) {
            is KubeCall.Failed -> if (r.failure.kind == KubeFailureKind.NOT_FOUND)
                KubeCall.Failed(r.failure.copy(message = "ConfigMap $name does not exist in ${scope.namespace}")) else r
            is KubeCall.Ok -> parse(r.value)?.let { KubeCall.Ok(it) }
                ?: KubeCall.Failed(KubeFailure(KubeFailureKind.UNKNOWN, "Unrecognised ConfigMap data for $name"))
        }
    }

    internal fun parse(o: JsonObject): ConfigMapData? = runCatching {
        val meta = o.getAsJsonObject("metadata")
        fun strings(key: String) = o.getAsJsonObject(key)?.entrySet()?.associate { (k, v) -> k to (if (v.isJsonNull) "" else v.asString) }.orEmpty()
        ConfigMapData(
            name = meta.get("name").asString,
            data = strings("data").toSortedMap(),
            binary = strings("binaryData").mapValues { (_, v) -> v.length / 4 * 3 - v.takeLast(2).count { it == '=' } }.toSortedMap(),
            immutable = o.get("immutable")?.takeIf { it.isJsonPrimitive }?.asBoolean == true,
            resourceVersion = meta.get("resourceVersion")?.asString,
            created = meta.get("creationTimestamp")?.asString?.let { runCatching { Instant.parse(it) }.getOrNull() },
        )
    }.getOrNull()

    private val PLAIN_KEY = Regex("[A-Za-z0-9._-]+")
    private val gson = com.google.gson.GsonBuilder().disableHtmlEscaping().create()

    /**
     * YAML for a read-only tab: a header saying where and when it was read, then `data` with multi-line values as
     * block scalars (chomping kept exact) and single-line values JSON-quoted, then binaryData keys with sizes only.
     */
    fun render(cm: ConfigMapData, scope: KubeScope, readAt: Instant, usages: List<String>): String = buildString {
        append("# ConfigMap ").append(cm.name).append(" · ").append(scope.namespace).append(" · ").append(scope.context).append('\n')
        append("# Read-only copy read ").append(readAt).append(cm.resourceVersion?.let { " (resourceVersion $it)" } ?: "")
            .append(if (cm.immutable) " · immutable" else "").append(". Reopen to read again.\n")
        if (usages.isNotEmpty()) append("# Used by the Deployment as: ").append(usages.joinToString(", ")).append('\n')
        append("# Values may be sensitive: PipeDeck does not store or log them.\n")
        append("data:")
        if (cm.data.isEmpty()) append(" {}\n") else append('\n')
        for ((k, v) in cm.data) {
            append("  ").append(key(k)).append(':')
            if ('\n' !in v || v.any { it.isISOControl() && it != '\n' && it != '\t' }) { append(' ').append(gson.toJson(v)).append('\n'); continue }
            val trailing = v.length - v.trimEnd('\n').length
            val chomp = when (trailing) { 0 -> "-"; 1 -> ""; else -> "+" }
            // Content is indented 2 beyond the key; say so explicitly when the first line itself starts with a space or is empty.
            val indicator = if (v.first() == ' ' || v.first() == '\n') "2" else ""
            append(" |").append(indicator).append(chomp).append('\n')
            val body = if (trailing > 0) v.dropLast(1) else v
            for (line in body.split('\n')) append(if (line.isEmpty()) "" else "    $line").append('\n')
        }
        if (cm.binary.isNotEmpty()) {
            append("binaryData:  # contents not shown\n")
            for ((k, size) in cm.binary) append("  ").append(key(k)).append(": ").append(gson.toJson("<$size bytes>")).append('\n')
        }
    }

    private fun key(k: String) = if (PLAIN_KEY.matches(k) && k.first().isLetter()) k else gson.toJson(k)
}
