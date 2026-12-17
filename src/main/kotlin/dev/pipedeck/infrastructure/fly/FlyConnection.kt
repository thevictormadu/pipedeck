package dev.pipedeck.infrastructure.fly

import dev.pipedeck.domain.model.FailureReason
import java.time.Instant

/** The resolved, verified scope for Fly calls: one target and one or more of the user's teams. */
data class FlyScope(val target: FlyTarget, val teams: List<String>, val user: FlyUser) {
    /** `--team`/`-n` is only passed for teams other than the one the target logged in with. */
    fun teamFlag(team: String, flag: String = "--team") = if (team != target.team) listOf(flag, team) else emptyList()
}

/** Teams from the settings field: comma separated, blanks ignored, order kept. */
fun parseTeams(text: String): List<String> = text.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

/**
 * Verifies a target before any pipeline request: it exists locally, its saved token has not expired according to
 * Fly, the server accepts it, and the user can see every chosen team. Login is never attempted.
 */
class FlyConnection(private val cli: FlyCli, private val clock: () -> Instant = Instant::now) {

    /** [teamsText]: comma-separated teams; empty = the team the target was logged in with. */
    suspend fun check(targetName: String, teamsText: String): FlyCall<FlyScope> {
        if (targetName.isBlank()) return FlyCall.Failed(
            FlyFailure(FailureReason.TARGET_MISSING, "No Fly target selected. Choose one in Settings | Tools | PipeDeck.", "fly targets"),
        )
        val targets = when (val r = cli.targets()) {
            is FlyCall.Failed -> return r
            is FlyCall.Ok -> r.value
        }
        val target = targets.firstOrNull { it.name == targetName } ?: return FlyCall.Failed(
            FlyFailure(FailureReason.TARGET_MISSING, "Fly target \"$targetName\" does not exist. Choose another target in Settings | Tools | PipeDeck.", "fly targets"),
        )
        // Fly's own expiry: avoids a pointless network call when the token is known to have expired.
        if (target.expired(clock())) return FlyCall.Failed(loginNeeded(targetName))
        val user = when (val r = cli.userinfo(targetName)) {
            is FlyCall.Failed -> return r
            is FlyCall.Ok -> r.value
        }
        val teams = parseTeams(teamsText).ifEmpty { listOf(target.team) }
        val unknown = teams.filterNot { user.canSee(it) }
        if (unknown.isNotEmpty()) return FlyCall.Failed(
            FlyFailure(
                FailureReason.UNAUTHORIZED,
                "You are not a member of ${if (unknown.size == 1) "team" else "teams"} ${unknown.joinToString { "\"$it\"" }} on \"$targetName\". " +
                    "Your teams: ${user.teams.keys.sorted().joinToString().ifEmpty { "none" }}.",
            ),
        )
        return FlyCall.Ok(FlyScope(target, teams, user))
    }

    companion object {
        fun loginNeeded(target: String) =
            FlyFailure(FailureReason.AUTH_EXPIRED, "Your Fly session for \"$target\" has expired. Log in from a terminal, then retry.", "fly -t $target login")
    }
}
