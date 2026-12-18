package dev.pipedeck.application.notification

import java.time.Duration
import java.time.Instant

/**
 * Keeps one balloon per subject (a pipeline, a workload link) while changes keep coming (decision 103). A change
 * arriving within [window] of the subject's last balloon, while that balloon is still showing, replaces it with one
 * listing everything since, the newest item per id ([idOf], e.g. per job) winning. [H] is the shown balloon; [alive]
 * says whether the user has not closed it yet. Pure apart from the handle, so it can be tested with plain values.
 */
class BalloonMerger<T, H>(
    private val idOf: (T) -> String,
    private val alive: (H) -> Boolean,
    private val window: Duration = WINDOW,
    private val maxItems: Int = MAX_ITEMS,
) {
    private class Open<T, H>(val items: LinkedHashMap<String, T>, var at: Instant, var handle: H?)

    private val open = HashMap<String, Open<T, H>>()

    /** What the balloon for [key] should list after [items] arrive, and the earlier balloon to close (if any). */
    @Synchronized
    fun merge(key: String, items: List<T>, now: Instant): Pair<List<T>, H?> {
        open.entries.removeIf { (_, o) -> Duration.between(o.at, now) > window || o.handle?.let(alive) == false }
        val o = open.getOrPut(key) { Open(LinkedHashMap(), now, null) }
        for (t in items) { val id = idOf(t); o.items.remove(id); o.items[id] = t }
        while (o.items.size > maxItems) o.items.remove(o.items.keys.first())
        o.at = now
        return o.items.values.toList() to o.handle
    }

    /** Records the balloon now showing for [key]. */
    @Synchronized
    fun shown(key: String, handle: H) { open[key]?.handle = handle }

    companion object {
        val WINDOW: Duration = Duration.ofMinutes(5)
        const val MAX_ITEMS = 20
    }
}
