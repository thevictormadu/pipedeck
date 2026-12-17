package dev.pipedeck.infrastructure.fly

import dev.pipedeck.domain.model.FailureReason
import java.time.Instant

/** The resolved, verified scope for Fly calls: one target and one team. */
data class FlyScope(val target: FlyTarget, val team: String, val user: FlyUser)

/**
 * Verifies a target before any pipeline request: it exists locally, its saved token has not expired according to
 * Fly, the server accepts it, and the user can see the chosen team. Login is never attempted.
 */
class FlyConnection(private val cli: FlyCli, private val clock: () -> Instant = Instant::now) {

    suspend fun check(targetName: String, teamOverride: String): FlyCall<FlyScope> {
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
        val team = teamOverride.trim().ifEmpty { target.team }
        if (!user.canSee(team)) return FlyCall.Failed(
            FlyFailure(FailureReason.UNAUTHORIZED, "You are not a member of team \"$team\" on \"$targetName\". Your teams: ${user.teams.keys.sorted().joinToString().ifEmpty { "none" }}."),
        )
        return FlyCall.Ok(FlyScope(target, team, user))
    }

    companion object {
        fun loginNeeded(target: String) =
            FlyFailure(FailureReason.AUTH_EXPIRED, "Your Fly session for \"$target\" has expired. Log in from a terminal, then retry.", "fly -t $target login")
    }
}
