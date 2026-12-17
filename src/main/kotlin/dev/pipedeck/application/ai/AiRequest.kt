package dev.pipedeck.application.ai

import dev.pipedeck.application.logs.LogSearch

/** Exactly what one summary sends: the masked excerpt inside the fixed prompt (decision 76). Never stored. */
class AiRequest(val source: AiSource, val excerpt: LogExcerpt.Excerpt, val maskedValues: Int, val prompt: String) {
    val promptBytes: Int get() = prompt.toByteArray(Charsets.UTF_8).size

    companion object {
        /** Masks the whole log first (so multi-line secrets are caught), then cuts the excerpt from the masked lines. */
        fun prepare(source: AiSource, lines: List<String>): AiRequest {
            val redacted = LogRedactor.redact(lines.joinToString("\n"))
            val masked = if (lines.isEmpty()) emptyList() else redacted.text.split('\n')
            val excerpt = LogExcerpt.build(masked, LogSearch.errorLines(masked))
            return AiRequest(source, excerpt, redacted.masked, AiPrompt.build(source, excerpt))
        }

        /** Events: warnings first, then rendered as lines; the tail budget keeps the most relevant ones. */
        fun prepareEvents(source: AiSource, events: List<dev.pipedeck.application.workload.KubeEventInfo>): AiRequest =
            prepare(source, AiPrompt.eventLines(events).reversed())
    }
}
