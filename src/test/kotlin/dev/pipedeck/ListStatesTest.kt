package dev.pipedeck

import dev.pipedeck.ui.common.ListStates
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ListStatesTest {
    @Test
    fun `one wording for loading and failures`() {
        assertEquals("Loading builds…", ListStates.loading("builds"))
        assertEquals("Builds could not be read", ListStates.failed("builds"))
        assertEquals("Resources could not be read: Network. timed out", ListStates.failureMessage("resources", "Network", "timed out"))
        assertEquals("Pods could not be read: Unknown", ListStates.failureMessage("pods", "Unknown", ""))
    }

    /** Lists and tables go through ListStates; the old ad-hoc phrasing must not come back. */
    @Test
    fun `sources use the shared states`() {
        val banned = listOf(
            Regex("""emptyText\.text\s*=\s*"Loading"""),
            Regex("""emptyText\.text\s*=\s*if"""),
            Regex("""could not be loaded"""),
            Regex("""[a-z] unavailable""""),
            Regex("""see the message above""""),
        )
        val offenders = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            f.readLines().withIndex().filter { (_, line) -> banned.any { it.containsMatchIn(line) } }
                .map { (i, line) -> "${f.name}:${i + 1}: ${line.trim()}" }
        }.toList()
        assertTrue(offenders.joinToString("\n"), offenders.isEmpty())
    }
}
