package dev.pipedeck.ui.common

import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.ui.StatusText

/**
 * The one wording for list and table states (decision 105): "Loading builds…" while reading, "Builds could not be
 * read" with the reason above the list and a Try Again link, and a plain sentence (plus optional links) when empty.
 */
object ListStates {
    const val RETRY = "Try Again"

    fun loading(what: String): String = "Loading $what…"

    fun failed(what: String): String = "${what.replaceFirstChar { it.uppercase() }} could not be read"

    /** The line above a list: "Builds could not be read: Network. timeout". */
    fun failureMessage(what: String, reason: String, message: String): String =
        "${failed(what)}: ${listOf(reason, message).filter { it.isNotBlank() }.joinToString(". ")}"
}

fun StatusText.loading(what: String) {
    text = ListStates.loading(what)
}

/** [detail] is a grey second line; [retry] adds a Try Again link. */
fun StatusText.failed(what: String, detail: String? = "See the message above.", retry: (() -> Unit)? = null) {
    text = ListStates.failed(what)
    detail?.let { appendLine(it, SimpleTextAttributes.GRAYED_ATTRIBUTES, null) }
    retry?.let { r -> appendLine(ListStates.RETRY, SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { r() } }
}

fun StatusText.empty(message: String, vararg links: Pair<String, () -> Unit>) {
    text = message
    links.forEach { (label, run) -> appendLine(label, SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { run() } }
}
