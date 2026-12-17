package dev.pipedeck

import dev.pipedeck.TestData.build
import dev.pipedeck.TestData.pipeline
import dev.pipedeck.application.logs.LogSession
import dev.pipedeck.application.logs.LogState
import dev.pipedeck.application.logs.LogStreamKey
import dev.pipedeck.application.logs.ReplayFilter
import dev.pipedeck.domain.model.BuildStatus
import dev.pipedeck.domain.model.JobKey
import dev.pipedeck.domain.ports.LogEvent
import dev.pipedeck.domain.ports.LogMode
import dev.pipedeck.domain.ports.LogStreamInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class LogSessionTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val key = LogStreamKey(build(JobKey(pipeline("web"), "test"), 1, BuildStatus.RUNNING).key)

    @After fun tearDown() = scope.cancel()

    private fun session(vararg connections: List<LogEvent>, mode: LogMode = LogMode.LIVE, ended: () -> Unit = {}): Pair<LogSession, AtomicInteger> {
        val opened = AtomicInteger()
        val s = LogSession(key, "t", { _ ->
            val events = connections[minOf(opened.getAndIncrement(), connections.size - 1)]
            LogStreamInfo(mode, flow { events.forEach { emit(it) } })
        }, scope, 1_000, dispatch = { it() }, onLiveEnded = ended, retryDelaysMs = listOf(5, 5, 5))
        return s to opened
    }

    private fun LogSession.await(): LogSession = also {
        runBlocking { withTimeout(5_000) { while (state.active) delay(10) } }
    }

    private fun chunks(vararg s: String) = s.map { LogEvent.Chunk(it) }

    @Test fun reconnectReplaysWithoutDuplicatingLines() {
        var ended = 0
        val (s, opened) = session(
            chunks("one\ntw") + LogEvent.Disconnected("Server unreachable."),
            // Fly replays from the start, split differently.
            chunks("on", "e\ntwo\nthr", "ee\n") + LogEvent.Completed,
            ended = { ended++ },
        )
        s.start(); s.await()
        assertEquals(LogState.COMPLETED, s.state)
        assertEquals(listOf("one", "two", "three"), s.buffer.snapshot())
        assertEquals(2, opened.get())
        assertEquals("a live log that ends re-reads the build status", 1, ended)
    }

    @Test fun differentReplayReloadsCleanly() {
        val (s, _) = session(
            chunks("one\ntwo\n") + LogEvent.Disconnected("lost"),
            chunks("ONE\ntwo\nthree\n") + LogEvent.Completed,
        )
        s.start(); s.await()
        assertEquals(LogState.COMPLETED, s.state)
        assertEquals(listOf("ONE", "two", "three"), s.buffer.snapshot())
        assertEquals("The log was reloaded after reconnecting.", s.message)
    }

    @Test fun loginProblemsAreNotRetriedAndRetriesAreBounded() {
        val (auth, authOpened) = session(chunks("a\n") + LogEvent.Disconnected("Authentication expired", retryable = false))
        auth.start(); auth.await()
        assertEquals(LogState.DISCONNECTED, auth.state)
        assertEquals(1, authOpened.get())

        // Nothing new arrives on any retry: gives up after the configured attempts.
        val (flaky, opened) = session(listOf(LogEvent.Unavailable("Server unreachable.", retryable = true)))
        flaky.start(); flaky.await()
        assertEquals(LogState.UNAVAILABLE, flaky.state)
        assertEquals(4, opened.get())
        assertEquals("Server unreachable.", flaky.message)
    }

    @Test fun progressResetsTheRetryBudget() {
        val drops = (1..5).map { n -> chunks((1..n).joinToString("") { "l$it\n" }) + LogEvent.Disconnected("lost") }
        val (s, opened) = session(*(drops + listOf(chunks((1..6).joinToString("") { "l$it\n" }) + LogEvent.Completed)).toTypedArray())
        s.start(); s.await()
        assertEquals(LogState.COMPLETED, s.state)
        assertEquals(6, opened.get())
        assertEquals((1..6).map { "l$it" }, s.buffer.snapshot())
    }

    @Test fun replayFilterChecksTheWholePrefix() {
        val f = ReplayFilter()
        assertEquals(ReplayFilter.Result.Pass("abc"), f.accept("abc"))
        f.beginReplay()
        assertEquals(ReplayFilter.Result.Pass(""), f.accept("a"))
        assertEquals(ReplayFilter.Result.Pass("d"), f.accept("bcd"))
        f.beginReplay()
        assertEquals(ReplayFilter.Result.Mismatch, f.accept("abXd"))
    }
}
