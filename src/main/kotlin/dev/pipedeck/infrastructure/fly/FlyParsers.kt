package dev.pipedeck.infrastructure.fly

import com.google.gson.JsonParser
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** A saved Fly target as listed by `fly targets`. Tokens are never read; only the expiry Fly prints. */
data class FlyTarget(val name: String, val url: String, val team: String, val expiry: Instant?) {
    fun expired(now: Instant) = expiry != null && !expiry.isAfter(now)
}

data class FlyUser(val userName: String, val teams: Map<String, List<String>>, val isAdmin: Boolean = false) {
    fun canSee(team: String) = isAdmin || team in teams
}

/** Parsers for Fly 8.x output; return null when the output does not look like the checked format. */
object FlyParsers {
    private val EXPIRY = DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss z", Locale.ROOT)
    private val HEADERS = listOf("name", "url", "team", "expiry")

    /**
     * Parses `fly targets --print-table-headers`. Fly pads columns to the widest value, so the header offsets locate
     * each column even if a value is empty. Returns null if the header is not the known one.
     */
    fun targets(text: String): List<FlyTarget>? {
        val lines = text.replace("\r", "").lines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return null
        val header = lines.first()
        if (header.trim().split(Regex("\\s+")) != HEADERS) return null
        val starts = HEADERS.map { header.indexOf(it) }
        if (starts.zipWithNext().any { (a, b) -> a < 0 || b <= a }) return null
        return lines.drop(1).map { line ->
            fun col(i: Int): String {
                val from = starts[i].coerceAtMost(line.length)
                val to = if (i + 1 < starts.size) starts[i + 1].coerceAtMost(line.length) else line.length
                return line.substring(from, to).trim()
            }
            FlyTarget(col(0), col(1), col(2), expiry(col(3)))
        }.filter { it.name.isNotEmpty() }
    }

    fun expiry(text: String): Instant? = try {
        ZonedDateTime.parse(text, EXPIRY).toInstant()
    } catch (_: Exception) {
        null // "n/a" or an unrecognised date: treat as unknown, never as valid-forever or expired
    }

    fun userinfo(json: String): FlyUser? = try {
        val o = JsonParser.parseString(json).asJsonObject
        val teams = o.getAsJsonObject("teams")?.entrySet()?.associate { (k, v) -> k to v.asJsonArray.map { it.asString } }.orEmpty()
        FlyUser(o.get("user_name")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(), teams, o.get("is_admin")?.takeIf { it.isJsonPrimitive }?.asBoolean == true)
    } catch (_: Exception) {
        null
    }
}
