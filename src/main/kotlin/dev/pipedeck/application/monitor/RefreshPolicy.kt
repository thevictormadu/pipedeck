package dev.pipedeck.application.monitor

import kotlin.math.max
import kotlin.math.min

/**
 * When to poll next. Pure so it can be unit-tested.
 *
 * - Visible: the configured interval.
 * - Hidden, but something can notify (subscriptions with notifications on): at most once a minute, so failures
 *   are still reported while the tool window is closed.
 * - Hidden and nothing to notify about: every [IDLE_MS], just to keep the list warm.
 * - After failures: bounded exponential backoff from the active interval, capped at [MAX_BACKOFF_MS].
 * Jitter of up to 10% spreads the load of many IDEs on one server.
 */
object RefreshPolicy {
    const val HIDDEN_WATCHING_MS = 60_000L
    const val IDLE_MS = 300_000L
    const val MAX_BACKOFF_MS = 300_000L

    data class Activity(val visible: Boolean, val watching: Boolean)

    fun intervalMs(baseSeconds: Int, activity: Activity): Long {
        val base = baseSeconds * 1000L
        return when {
            activity.visible -> base
            activity.watching -> max(base, HIDDEN_WATCHING_MS)
            else -> max(base, IDLE_MS)
        }
    }

    fun delayMs(baseSeconds: Int, activity: Activity, failures: Int, jitter: Double): Long {
        val interval = intervalMs(baseSeconds, activity)
        val withBackoff = if (failures == 0) interval else min(interval * (1L shl min(failures, 6)), max(interval, MAX_BACKOFF_MS))
        return withBackoff + (withBackoff * 0.1 * jitter.coerceIn(0.0, 1.0)).toLong()
    }

    /** On becoming visible, refresh at once if the data is older than the visible interval. */
    fun dueOnShow(baseSeconds: Int, sinceLastRefreshMs: Long) = sinceLastRefreshMs >= baseSeconds * 1000L
}
