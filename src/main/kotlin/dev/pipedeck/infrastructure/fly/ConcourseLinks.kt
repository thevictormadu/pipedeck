package dev.pipedeck.infrastructure.fly

import dev.pipedeck.domain.model.BuildKey
import dev.pipedeck.domain.model.JobKey
import dev.pipedeck.domain.model.JsonScalar
import dev.pipedeck.domain.model.PipelineKey
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Concourse web URLs, using only the route Concourse 8 itself prints in build logs:
 * `/teams/T/pipelines/P[/jobs/J[/builds/N] | /resources/R]?vars.KEY=<url-encoded JSON value>`.
 * Returns null instead of guessing when a link can't be built exactly (not Concourse, no http(s) server, a
 * variable name Concourse would read as a nested path, or a value that may be a flattened nested object).
 */
object ConcourseLinks {
    private val PLAIN_KEY = Regex("[A-Za-z0-9_-]+")

    fun pipeline(key: PipelineKey): String? {
        if (key.provider != FlySnapshots.PROVIDER) return null
        val server = key.serverIdentity.trimEnd('/')
        if (!server.startsWith("https://") && !server.startsWith("http://")) return null
        val vars = key.instanceVars.toSortedMap()
        if (vars.any { (k, v) -> !PLAIN_KEY.matches(k) || v.looksNested() }) return null
        val query = vars.entries.joinToString("&") { (k, v) -> "vars.$k=" + enc(v.json) }
        return "$server/teams/${seg(key.team)}/pipelines/${seg(key.name)}" + (if (query.isEmpty()) "" else "?$query")
    }

    fun job(key: JobKey): String? = pipeline(key.pipeline)?.let { insert(it, "/jobs/${seg(key.name)}") }

    fun build(key: BuildKey): String? = key.checkedResource?.let { resource(key.job.pipeline, it) }
        ?: key.number.takeIf { it.isNotBlank() }?.let { n -> job(key.job)?.let { insert(it, "/builds/${seg(n)}") } }

    fun resource(pipeline: PipelineKey, name: String): String? = pipeline(pipeline)?.let { insert(it, "/resources/${seg(name)}") }

    private fun insert(url: String, path: String): String {
        val q = url.indexOf('?')
        return if (q < 0) url + path else url.substring(0, q) + path + url.substring(q)
    }

    private fun JsonScalar.looksNested() = this is JsonScalar.Str && value.trimStart().let { it.startsWith("{") || it.startsWith("[") }

    private fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20")

    private fun seg(s: String) = enc(s)
}
