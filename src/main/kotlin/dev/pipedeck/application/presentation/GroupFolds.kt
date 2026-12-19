package dev.pipedeck.application.presentation

/**
 * Which pipeline groups are open. Groups start collapsed (only the header shows) and the user opens the ones they
 * care about; only those are remembered, so new groups arrive collapsed too. [related] is the "Related to your push"
 * group, which starts open and is not remembered.
 */
class GroupFolds(expanded: Collection<String>, private val related: String) {
    private val open = expanded.toMutableSet()
    private var relatedClosed = false

    operator fun contains(key: String?): Boolean = when (key) {
        null -> false
        related -> relatedClosed
        else -> key !in open
    }

    fun toggle(key: String) {
        if (key == related) relatedClosed = !relatedClosed
        else if (!open.remove(key)) open += key
    }

    fun expand(key: String) { if (key == related) relatedClosed = false else open += key }
    fun expandAll(keys: Collection<String>) { open += keys; relatedClosed = false }
    /** Collapses every pipeline group; the related group keeps its state. */
    fun collapseAll() = open.clear()
    fun persisted(): MutableList<String> = open.sorted().toMutableList()
}
