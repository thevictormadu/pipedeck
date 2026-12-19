package dev.pipedeck.application.monitor

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.pipedeck.domain.model.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant

/**
 * Last successfully observed pipelines, kept on disk so a restarted IDE can show something useful while the first
 * refresh runs. Contains only snapshot metadata (names, instance variables, build ids/numbers/statuses/times):
 * no logs, tokens, commands or URLs beyond the server identity. One file per scope (data source, target, team).
 */
class LastKnownCache(private val dir: Path) {
    data class Entry(val savedAt: Instant, val pipelines: List<PipelineSnapshot>)

    fun load(scope: String): Entry? = try {
        val file = file(scope)
        if (!Files.isRegularFile(file)) null else LastKnownCodec.decode(Files.readString(file), scope)
    } catch (_: Exception) {
        null
    }

    fun save(scope: String, entry: Entry) {
        try {
            Files.createDirectories(dir)
            val tmp = Files.createTempFile(dir, "last-known", ".tmp")
            Files.writeString(tmp, LastKnownCodec.encode(scope, entry))
            Files.move(tmp, file(scope), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            // A cache that cannot be written only costs the warm start.
        }
    }

    private fun file(scope: String): Path {
        val hash = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
        return dir.resolve("last-known-$hash.json")
    }
}

/** Versioned JSON form of [LastKnownCache.Entry]. Unknown versions or another scope decode to null. */
object LastKnownCodec {
    private const val VERSION = 1

    fun encode(scope: String, e: LastKnownCache.Entry): String = GsonBuilder().disableHtmlEscaping().serializeNulls().create().toJson(JsonObject().apply {
        addProperty("version", VERSION)
        addProperty("scope", scope)
        addProperty("savedAt", e.savedAt.toEpochMilli())
        add("pipelines", JsonArray().apply { e.pipelines.forEach { add(pipeline(it)) } })
    })

    fun decode(text: String, scope: String): LastKnownCache.Entry? {
        val o = JsonParser.parseString(text).asJsonObject
        if (o["version"]?.asInt != VERSION || o["scope"]?.asString != scope) return null
        return LastKnownCache.Entry(
            Instant.ofEpochMilli(o["savedAt"].asLong),
            o["pipelines"].asJsonArray.map { pipeline(it.asJsonObject) },
        )
    }

    private fun pipeline(p: PipelineSnapshot) = JsonObject().apply {
        val k = p.key
        addProperty("provider", k.provider); addProperty("server", k.serverIdentity); addProperty("team", k.team)
        k.pipelineId?.let { addProperty("id", it) }
        addProperty("name", k.name)
        add("vars", JsonObject().apply { k.instanceVars.forEach { (n, v) -> add(n, JsonParser.parseString(v.json)) } })
        addProperty("paused", p.paused); addProperty("archived", p.archived)
        addProperty("complete", p.jobsComplete); addProperty("observedAt", p.observedAt.toEpochMilli())
        if (p.position != Int.MAX_VALUE) addProperty("position", p.position)
        add("jobs", JsonArray().apply {
            p.jobs.forEach { j ->
                add(JsonObject().apply {
                    addProperty("name", j.key.name)
                    add("groups", JsonArray().apply { j.groups.forEach { add(it) } })
                    j.latest?.let { add("latest", build(it)) }
                    j.lastCompleted?.let { add("lastCompleted", build(it)) }
                })
            }
        })
    }

    private fun build(b: BuildSummary) = JsonObject().apply {
        addProperty("id", b.key.id); addProperty("number", b.key.number); addProperty("status", b.status.name)
        b.startedAt?.let { addProperty("start", it.toEpochMilli()) }
        b.finishedAt?.let { addProperty("end", it.toEpochMilli()) }
        addProperty("observedAt", b.observedAt.toEpochMilli())
        b.revision?.let { addProperty("revision", it) }
    }

    private fun pipeline(o: JsonObject): PipelineSnapshot {
        val key = PipelineKey(
            o["provider"].asString, o["server"].asString, o["team"].asString, o["id"]?.asString, o["name"].asString,
            o["vars"].asJsonObject.entrySet().associate { (n, v) -> n to scalar(v) },
        )
        return PipelineSnapshot(
            key, o["paused"].asBoolean, o["archived"].asBoolean,
            o["jobs"].asJsonArray.map { je ->
                val j = je.asJsonObject
                val jk = JobKey(key, j["name"].asString)
                JobSnapshot(jk, j["groups"].asJsonArray.map { it.asString }, j.obj("latest")?.let { build(jk, it) }, j.obj("lastCompleted")?.let { build(jk, it) })
            },
            o["complete"].asBoolean, Instant.ofEpochMilli(o["observedAt"].asLong),
            o["position"]?.asInt ?: Int.MAX_VALUE,
        )
    }

    private fun build(job: JobKey, o: JsonObject) = BuildSummary(
        BuildKey(job, o["id"].asString, o["number"].asString),
        BuildStatus.valueOf(o["status"].asString),
        o["start"]?.asLong?.let(Instant::ofEpochMilli), o["end"]?.asLong?.let(Instant::ofEpochMilli),
        Instant.ofEpochMilli(o["observedAt"].asLong), o["revision"]?.asString,
    )

    private fun scalar(v: JsonElement): JsonScalar = when {
        v.isJsonNull -> JsonScalar.Null
        v.asJsonPrimitive.isBoolean -> JsonScalar.Bool(v.asBoolean)
        v.asJsonPrimitive.isNumber -> JsonScalar.Num(v.asJsonPrimitive.asString)
        else -> JsonScalar.Str(v.asString)
    }

    private fun JsonObject.obj(k: String) = get(k)?.takeIf { it.isJsonObject }?.asJsonObject
}
