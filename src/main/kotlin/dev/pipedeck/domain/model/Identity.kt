package dev.pipedeck.domain.model

/** Typed JSON scalar so instance variables keep their type: `1` and `"1"` are different identities. */
sealed interface JsonScalar {
    val json: String

    data class Str(val value: String) : JsonScalar {
        override val json: String
            get() = buildString {
                append('"')
                for (c in value) when {
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c < ' ' -> append("\\u%04x".format(c.code))
                    else -> append(c)
                }
                append('"')
            }
    }

    /** [text] is the number's canonical JSON text. */
    data class Num(val text: String) : JsonScalar {
        override val json: String get() = text
    }

    data class Bool(val value: Boolean) : JsonScalar {
        override val json: String get() = value.toString()
    }

    data object Null : JsonScalar {
        override val json: String get() = "null"
    }

    val display: String
        get() = if (this is Str) value else json
}

/**
 * Identity of a pipeline. A local target alias is never part of the identity; [serverIdentity] must be a
 * canonical server identifier. Instance variables are held in canonical key order.
 */
data class PipelineKey(
    val provider: String,
    val serverIdentity: String,
    val team: String,
    val pipelineId: String?,
    val name: String,
    val instanceVars: Map<String, JsonScalar> = emptyMap(),
) {
    private val sortedVars: Map<String, JsonScalar> = instanceVars.toSortedMap()

    /** Lossless, canonical identifier suitable as a map key. Server-provided id wins when present. */
    val stableId: String by lazy {
        val identity = pipelineId?.let { "id:$it" } ?: "name:$name|vars:${varsJson()}"
        "$provider|$serverIdentity|$team|$identity"
    }

    val displayName: String
        get() = if (sortedVars.isEmpty()) name
        else "$name [" + sortedVars.entries.joinToString(", ") { "${it.key}:${it.value.display}" } + "]"

    private fun varsJson(): String =
        sortedVars.entries.joinToString(",", "{", "}") { (k, v) -> JsonScalar.Str(k).json + ":" + v.json }
}

data class JobKey(val pipeline: PipelineKey, val name: String) {
    val stableId: String get() = pipeline.stableId + "|job:" + name
}

/** Build numbers are only unique per job; [id] is the server identity. */
data class BuildKey(val job: JobKey, val id: String, val number: String) {
    val stableId: String get() = job.stableId + "|build:" + id
    val title: String get() = checkedResource?.let { "Check of $it" } ?: "${job.name} #$number"

    /** The resource whose check this build is, or null for a job build. */
    val checkedResource: String? get() = if (number == CHECK_NUMBER && job.name.startsWith(CHECK_PREFIX)) job.name.removePrefix(CHECK_PREFIX) else null

    companion object {
        private const val CHECK_PREFIX = "check:"
        private const val CHECK_NUMBER = "check"

        /** A resource check build; its job part names the resource (job names cannot contain ':' in Concourse). */
        fun resourceCheck(pipeline: PipelineKey, resource: String, id: String) = BuildKey(JobKey(pipeline, CHECK_PREFIX + resource), id, CHECK_NUMBER)
    }
}
