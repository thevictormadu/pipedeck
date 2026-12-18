package dev.pipedeck

import dev.pipedeck.application.workload.ContainerInfo
import dev.pipedeck.application.workload.GoneTest
import dev.pipedeck.application.workload.PodInfo
import dev.pipedeck.application.workload.PodTable
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class PodTableTest {
    private val now = Instant.ofEpochSecond(2_000_000)
    private fun c(ready: Boolean = true, reason: String? = null, restarts: Int = 0, state: String = "running", lastReason: String? = null,
                  lastExit: Int? = null, lastAt: Instant? = null, exit: Int? = null, image: String = "registry.example/team/web:1.4.2") =
        ContainerInfo("app", image, null, ready, restarts, state, reason, null, lastReason, lastExit, lastAt, exitCode = exit)
    private fun pod(n: String, phase: String = "Running", vararg cs: ContainerInfo = arrayOf(c()), current: Boolean = true, hook: String? = null) =
        PodInfo(n, "uid-$n", if (hook == null) "rs" else null, "rs", emptyMap(), phase, cs.toList(), now.minusSeconds(600), false, "node-1", current, hook)

    @Test fun problemsFirstThenCurrentThenName() {
        val rows = PodTable.rows(listOf(
            pod("web-b"), pod("web-a"), pod("web-old", current = false),
            pod("web-crash", cs = arrayOf(c(ready = false, reason = "CrashLoopBackOff", state = "waiting", restarts = 7))),
            pod("web-starting", cs = arrayOf(c(ready = false))),
        ))
        assertEquals(listOf("web-crash", "web-starting", "web-a", "web-b", "web-old"), rows.map { it.name })
        assertEquals(listOf("web-crash", "web-starting"), PodTable.rows(rows.map { it.pod }, unhealthyOnly = true).map { it.name })
        assertNull(PodTable.rows(null).firstOrNull())
    }

    @Test fun cellsShowStatusImageAndLastTermination() {
        val crash = pod("web-crash", cs = arrayOf(c(ready = false, reason = "CrashLoopBackOff", state = "waiting", restarts = 7,
            lastReason = "OOMKilled", lastExit = 137, lastAt = now.minusSeconds(30))))
        assertEquals("CrashLoopBackOff", PodTable.status(crash))
        assertEquals("0/1", PodTable.ready(crash))
        assertEquals("web:1.4.2", PodTable.images(crash))
        assertEquals(PodTable.Termination("OOMKilled", 137, now.minusSeconds(30)), PodTable.lastTermination(crash))
        assertNull(PodTable.lastTermination(pod("ok")))
        assertEquals("Running", PodTable.status(pod("ok")))
    }

    @Test fun helmTestsKeepRememberedPodsLast() {
        val failed = pod("t-conn", "Failed", c(ready = false, state = "terminated", reason = "Error", exit = 1), hook = "test")
        val passed = pod("t-api", "Succeeded", c(ready = false, state = "terminated", reason = "Completed", exit = 0), hook = "test")
        val goneOld = GoneTest(pod("t-old", "Succeeded", hook = "test"), now.minusSeconds(3600))
        val goneDup = GoneTest(passed, now)
        val rows = PodTable.rows(listOf(passed, failed), listOf(goneOld, goneDup))
        assertEquals("a remembered pod that exists again is not listed twice", listOf("t-conn", "t-api", "t-old"), rows.map { it.name })
        assertTrue(rows.last().gone)
        assertEquals("1 (Error)", PodTable.exit(failed))
        assertEquals("0", PodTable.exit(passed))
        assertEquals("Passed", PodTable.result(passed))
        assertEquals(listOf("t-conn"), PodTable.rows(listOf(passed, failed), listOf(goneOld), unhealthyOnly = true).map { it.name })
    }
}
