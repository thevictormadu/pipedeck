package dev.pipedeck.infrastructure.fly

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.pipedeck.domain.model.JsonScalar
import java.time.Instant

/** Fields PipeDeck uses from `fly pipelines --json` (Fly 8.x). Pipeline config is never read. */
data class FlyPipeline(
    val id: Long,
    val name: String,
    val team: String,
    val instanceVars: Map<String, JsonScalar>,
    val paused: Boolean,
    val archived: Boolean,
    /** Job groups as configured; only present when the pipeline defines groups. */
    val groups: List<Pair<String, List<String>>>,
    val lastUpdated: Instant?,
)

/** A build from `fly builds --json` or embedded in `fly jobs --json`. [number] is per job; [id] is global. */
data class FlyBuild(
    val id: Long,
    val number: String,
    val status: String,
    val team: String,
    val jobName: String?,
    val pipelineId: Long?,
    val start: Instant?,
    val end: Instant?,
)

data class FlyJob(
    val name: String,
    val pipelineId: Long?,
    val groups: List<String>,
    val paused: Boolean,
    val next: FlyBuild?,
    val finished: FlyBuild?,
    val disableManualTrigger: Boolean = false,
    val inputs: List<dev.pipedeck.domain.model.JobInput> = emptyList(),
)

/** `fly resources --json`. The check [build]'s `plan` is never read (it is pipeline config). */
data class FlyResource(
    val name: String,
    val type: String,
    val lastChecked: Instant?,
    val build: FlyBuild?,
    val pinnedVersion: Map<String, String>?,
    val pinComment: String?,
    val pinnedInConfig: Boolean,
)

/**
 * JSON parsing for the checked Fly 8.x shapes. A response that is not the expected top-level shape is rejected
 * (null) so the caller reports an incompatible CLI; individual malformed entries are skipped and counted.
 */
object FlyJson {
    class Parsed<T>(val items: List<T>, val skipped: Int)

    fun pipelines(json: String): Parsed<FlyPipeline>? = array(json) { o ->
        FlyPipeline(
            id = o.long("id")!!,
            name = o.str("name")!!,
            team = o.str("team_name").orEmpty(),
            instanceVars = vars(o.get("instance_vars")),
            paused = o.bool("paused"),
            archived = o.bool("archived"),
            groups = o.get("groups")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { g ->
                val go = g.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                (go.str("name") ?: return@mapNotNull null) to strings(go.get("jobs"))
            }.orEmpty(),
            lastUpdated = o.long("last_updated")?.let(Instant::ofEpochSecond),
        )
    }

    fun builds(json: String): Parsed<FlyBuild>? = array(json) { build(it) }

    fun jobs(json: String): Parsed<FlyJob>? = array(json) { o ->
        FlyJob(
            name = o.str("name")!!,
            pipelineId = o.long("pipeline_id"),
            groups = strings(o.get("groups")),
            paused = o.bool("paused"),
            next = o.obj("next_build")?.let(::build),
            finished = o.obj("finished_build")?.let(::build),
            // Omitted by the server when false.
            disableManualTrigger = o.bool("disable_manual_trigger"),
            inputs = o.get("inputs")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { e ->
                val io = e.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
                val name = io.str("name") ?: return@mapNotNull null
                dev.pipedeck.domain.model.JobInput(name, io.str("resource") ?: name, io.bool("trigger"), strings(io.get("passed")))
            }.orEmpty(),
        )
    }

    /** `fly resources --json` (the API does not include resource source/config). */
    fun resources(json: String): Parsed<FlyResource>? = array(json) { o ->
        FlyResource(
            name = o.str("name")!!,
            type = o.str("type").orEmpty(),
            lastChecked = o.long("last_checked")?.takeIf { it > 0 }?.let(Instant::ofEpochSecond),
            build = o.obj("build")?.let { runCatching { build(it) }.getOrNull() },
            pinnedVersion = o.obj("pinned_version")?.let(::stringMap),
            pinComment = o.str("pin_comment")?.takeIf { it.isNotBlank() },
            pinnedInConfig = o.bool("pinned_in_config"),
        )
    }

    /** `fly resource-versions --json` for any resource type. */
    fun versions(json: String): Parsed<dev.pipedeck.domain.model.ResourceVersionInfo>? = array(json) { o ->
        dev.pipedeck.domain.model.ResourceVersionInfo(
            id = o.prim("id")!!.asString,
            version = stringMap(o.obj("version")!!),
            metadata = (o.get("metadata")?.takeIf { it.isJsonArray }?.asJsonArray ?: com.google.gson.JsonArray())
                .mapNotNull { m -> m.takeIf { it.isJsonObject }?.asJsonObject?.let { mo -> mo.str("name")?.let { n -> n to mo.str("value").orEmpty() } } }
                .toMap(),
            enabled = o.prim("enabled")?.takeIf { it.isBoolean }?.asBoolean ?: true,
        )
    }

    private fun stringMap(o: JsonObject): Map<String, String> =
        o.entrySet().mapNotNull { (k, v) -> v.takeIf { it.isJsonPrimitive }?.let { k to it.asString } }.toMap()

    /** `fly resource-versions --json` for a Git resource: `version.ref` plus selected metadata (branch, author_date, url). */
    fun gitVersions(json: String): Parsed<dev.pipedeck.domain.model.ResourceVersion>? = array(json) { o ->
        val ref = o.obj("version")!!.str("ref")!!
        val meta = (o.get("metadata")?.takeIf { it.isJsonArray }?.asJsonArray ?: com.google.gson.JsonArray())
            .mapNotNull { m -> m.asJsonObject.let { mo -> mo.str("name")?.let { n -> n to mo.str("value").orEmpty() } } }.toMap()
        dev.pipedeck.domain.model.ResourceVersion(
            revision = ref,
            branch = meta["branch"]?.takeIf { it.isNotBlank() },
            authorDate = meta["author_date"]?.let { gitDate(it) },
            repo = meta["url"]?.let { dev.pipedeck.domain.model.RepoUrls.fromCommitUrl(it) },
        )
    }

    /** Git resource dates look like `2026-12-17 10:20:30 +0000`. */
    private fun gitDate(s: String): Instant? = runCatching {
        java.time.OffsetDateTime.parse(s.trim(), java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss Z")).toInstant()
    }.getOrNull() ?: runCatching { Instant.parse(s.trim()) }.getOrNull()

    private fun build(o: JsonObject) = FlyBuild(
        id = o.long("id")!!,
        number = o.str("name")!!,
        status = o.str("status")!!,
        team = o.str("team_name").orEmpty(),
        jobName = o.str("job_name"),
        pipelineId = o.long("pipeline_id"),
        start = o.long("start_time")?.takeIf { it > 0 }?.let(Instant::ofEpochSecond),
        end = o.long("end_time")?.takeIf { it > 0 }?.let(Instant::ofEpochSecond),
    )

    /**
     * Instance variables keep their JSON type. Nested objects/arrays (allowed by Concourse) are kept as their
     * compact JSON text so identity stays lossless; such pipelines are still listed.
     */
    /** Inputs of `GET /api/v1/builds/ID/resources`; only scalar version fields are kept. */
    fun buildInputs(e: JsonElement): List<dev.pipedeck.domain.model.BuildInput> {
        val inputs = e.takeIf { it.isJsonObject }?.asJsonObject?.get("inputs")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyList()
        return inputs.mapNotNull { i ->
            val o = i.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val name = o.get("name")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
            dev.pipedeck.domain.model.BuildInput(name, (o.get("version")?.takeIf { it.isJsonObject }?.asJsonObject?.let(::stringMap) ?: emptyMap()),
                o.get("first_occurrence")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: false)
        }
    }

    /** Metadata (`name` → `value`) of the version in a versions listing whose fields equal [version] exactly. */
    fun versionMetadata(e: JsonElement, version: Map<String, String>): Map<String, String>? {
        val items = e.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val match = items.firstOrNull { it.isJsonObject && (it.asJsonObject.get("version")?.takeIf { v -> v.isJsonObject }?.asJsonObject?.let(::stringMap) ?: emptyMap<String, String>()) == version }?.asJsonObject ?: return null
        val meta = match.get("metadata")?.takeIf { it.isJsonArray }?.asJsonArray ?: return emptyMap()
        return meta.mapNotNull { m ->
            val o = m.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val k = o.get("name")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null
            k to (o.get("value")?.takeIf { it.isJsonPrimitive }?.asString ?: return@mapNotNull null)
        }.toMap()
    }

    fun vars(e: JsonElement?): Map<String, JsonScalar> {
        if (e == null || !e.isJsonObject) return emptyMap()
        return e.asJsonObject.entrySet().associate { (k, v) -> k to scalar(v) }.toSortedMap()
    }

    private fun scalar(v: JsonElement): JsonScalar = when {
        v.isJsonNull -> JsonScalar.Null
        v.isJsonPrimitive && v.asJsonPrimitive.isBoolean -> JsonScalar.Bool(v.asBoolean)
        v.isJsonPrimitive && v.asJsonPrimitive.isNumber -> JsonScalar.Num(v.asJsonPrimitive.asString)
        v.isJsonPrimitive -> JsonScalar.Str(v.asString)
        else -> JsonScalar.Str(v.toString())
    }

    private fun <T> array(json: String, item: (JsonObject) -> T): Parsed<T>? {
        val root = try {
            JsonParser.parseString(json.ifBlank { return null })
        } catch (_: Exception) {
            return null
        }
        // Fly prints `null` rather than `[]` for some empty results.
        if (root.isJsonNull) return Parsed(emptyList(), 0)
        if (!root.isJsonArray) return null
        var skipped = 0
        val items = root.asJsonArray.mapNotNull { e ->
            try {
                item(e.asJsonObject)
            } catch (_: Exception) {
                skipped++; null
            }
        }
        return Parsed(items, skipped)
    }

    private fun JsonObject.prim(k: String) = get(k)?.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
    private fun JsonObject.str(k: String): String? = prim(k)?.asString
    private fun JsonObject.long(k: String): Long? = prim(k)?.takeIf { it.isNumber }?.asLong
    private fun JsonObject.bool(k: String): Boolean = prim(k)?.takeIf { it.isBoolean }?.asBoolean == true
    private fun JsonObject.obj(k: String): JsonObject? = get(k)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun strings(e: JsonElement?): List<String> =
        e?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { it.takeIf { x -> x.isJsonPrimitive }?.asString }.orEmpty()
}
