package dev.pipedeck.application.logs

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.pipedeck.application.monitor.PipeDeckService
import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.domain.model.BuildKey
import dev.pipedeck.domain.ports.LogEvent
import dev.pipedeck.domain.ports.LogMode
import dev.pipedeck.domain.ports.LogStreamInfo
import kotlinx.coroutines.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Identity of a log stream; the exact build, never "latest". Other sources (pod logs) use their own exact keys. */
data class LogStreamKey(val build: BuildKey)

enum class LogState(val label: String, val active: Boolean) {
    CONNECTING("Connecting…", true),
    LIVE("Live ●", true),
    REPLAYING("Loading historical log…", true),
    RECONNECTING("Reconnecting…", true),
    COMPLETED("Completed", false),
    STOPPED("Stream stopped (local only)", false),
    DISCONNECTED("Disconnected", false),
    UNAVAILABLE("Unavailable", false),
}

/**
 * One exact build log. Lost connections are retried automatically ([retryDelaysMs]; the count resets whenever new
 * output arrives); each retry replays from the start and [ReplayFilter] drops what was already shown. Failures the
 * user must fix (expired login) are not retried. Only the local stream is ever stopped, never the build.
 */
class LogSession(
    val key: Any,
    val title: String,
    private val open: () -> LogStreamInfo,
    private val parentScope: CoroutineScope,
    maxLines: Int,
    private val dispatch: (() -> Unit) -> Unit = { r -> ApplicationManager.getApplication().invokeLater(r, ModalityState.any()) },
    /** Called when a live stream ends, so the build status is re-read from the API rather than the log. */
    private val onLiveEnded: () -> Unit = {},
    private val retryDelaysMs: List<Long> = listOf(2_000, 5_000, 15_000),
) {
    val buffer = LogBuffer(maxLines = maxLines)
    private val replay = ReplayFilter()

    @Volatile var state = LogState.CONNECTING
        private set

    @Volatile var mode: LogMode? = null
        private set

    @Volatile var message: String? = null
        private set

    /** Connections opened for the current load (1 = no reconnect yet). */
    @Volatile var connections = 0
        private set

    private var job: Job? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val scheduled = AtomicBoolean()

    fun addListener(parent: Disposable, l: () -> Unit) {
        listeners += l
        Disposer.register(parent) { listeners -= l }
    }

    private fun changed() {
        if (!scheduled.compareAndSet(false, true)) return
        parentScope.launch {
            delay(100) // batch bursts of lines
            scheduled.set(false)
            dispatch { listeners.forEach { it() } }
        }
    }

    private sealed interface Outcome {
        data object Completed : Outcome
        data class Failed(val reason: String, val retryable: Boolean) : Outcome
        data object Mismatch : Outcome
    }

    private class MismatchSignal : RuntimeException(null, null, false, false)

    fun start() {
        job?.cancel()
        state = LogState.CONNECTING; message = null; connections = 0
        changed()
        job = parentScope.launch { run() }
    }

    private suspend fun run() {
        var failures = 0
        var reloaded = false
        while (true) {
            val before = replay.received
            val outcome = connectOnce()
            when (outcome) {
                Outcome.Completed -> {
                    buffer.flush(); state = LogState.COMPLETED; changed()
                    if (mode == LogMode.LIVE) onLiveEnded()
                    return
                }
                Outcome.Mismatch -> {
                    // The server's replay differs from what was shown; reload once from scratch rather than splice.
                    if (reloaded) { fail("The log changed while reconnecting. Use Reconnect to reload it."); return }
                    reloaded = true
                    buffer.clear(); replay.reset()
                    message = "The log was reloaded after reconnecting."
                }
                is Outcome.Failed -> {
                    if (replay.received > before) failures = 0
                    if (!outcome.retryable || failures >= retryDelaysMs.size) { fail(outcome.reason); return }
                    message = "${outcome.reason} Reconnecting (attempt ${failures + 1} of ${retryDelaysMs.size})…"
                    state = LogState.RECONNECTING; changed()
                    delay(retryDelaysMs[failures])
                    failures++
                }
            }
        }
    }

    private fun fail(reason: String) {
        buffer.flush()
        message = reason
        state = if (replay.received > 0 || buffer.lineCount > 0) LogState.DISCONNECTED else LogState.UNAVAILABLE
        changed()
    }

    private suspend fun connectOnce(): Outcome {
        var outcome: Outcome = Outcome.Failed("The log stream ended unexpectedly.", true)
        try {
            val info = open()
            connections++
            mode = info.mode
            replay.beginReplay()
            if (state != LogState.RECONNECTING || !replay.isSkipping) state = if (info.mode == LogMode.LIVE) LogState.LIVE else LogState.REPLAYING
            changed()
            info.events.collect { e ->
                when (e) {
                    is LogEvent.Chunk -> when (val r = replay.accept(e.text)) {
                        is ReplayFilter.Result.Pass -> if (r.text.isNotEmpty()) {
                            if (state == LogState.RECONNECTING) state = if (mode == LogMode.LIVE) LogState.LIVE else LogState.REPLAYING
                            buffer.append(r.text)
                            if (message?.contains("Reconnecting") == true) message = null
                        }
                        ReplayFilter.Result.Mismatch -> throw MismatchSignal()
                    }
                    LogEvent.Completed -> outcome = if (replay.isSkipping) Outcome.Mismatch else Outcome.Completed
                    is LogEvent.Disconnected -> outcome = Outcome.Failed(e.reason, e.retryable)
                    is LogEvent.Unavailable -> outcome = Outcome.Failed(e.reason, e.retryable)
                }
                changed()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: MismatchSignal) {
            return Outcome.Mismatch
        } catch (e: Exception) {
            return Outcome.Failed("The log stream failed (${e.javaClass.simpleName}).", true)
        }
        if (outcome == Outcome.Completed && state == LogState.RECONNECTING) state = LogState.REPLAYING
        return outcome
    }

    /** Stops local observation only. It never aborts the build or touches the remote process. */
    fun stop() {
        job?.cancel()
        buffer.flush()
        if (state.active) state = LogState.STOPPED
        changed()
    }

    /** Reloads the whole log from the start. */
    fun reconnect() {
        buffer.clear(); replay.reset()
        start()
    }

    /** Clears the locally displayed buffer; remote logs are unaffected. */
    fun clearDisplay() {
        buffer.clear()
        changed()
    }

    /** Cancels the local stream (and so its process); waits for it in tests. */
    suspend fun disposeAndJoin() { val j = job; dispose(); j?.join() }

    fun dispose() {
        job?.cancel()
        listeners.clear()
        buffer.discardSpill()
    }
}

@Service(Service.Level.PROJECT)
class LogSessionManager(private val project: Project) : Disposable {
    private val sessions = HashMap<Any, LogSession>()
    private val refs = HashMap<Any, Int>()
    private val spillDir = LogSpill.defaultDir()

    init {
        com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread { LogSpill.cleanUp(spillDir) }
    }

    /** Returns the existing session for this exact stream, or starts one. Null when the live-session cap is hit. */
    @Synchronized
    fun getOrCreate(key: LogStreamKey, title: String): LogSession? {
        val svc = PipeDeckService.getInstance(project)
        return getOrCreate(key) { lines ->
            LogSession(key, title, { svc.provider.logs(key.build, AppSettings.getInstance().state.logTimestamps) }, svc.scope, lines, onLiveEnded = { svc.refreshPipeline(key.build.job.pipeline) })
        }
    }

    /**
     * Any exact stream (build or pod log). Build and pod logs share the live-stream cap. [create] receives the
     * retained-line limit.
     */
    @Synchronized
    fun getOrCreate(key: Any, create: (maxLines: Int) -> LogSession): LogSession? {
        sessions[key]?.let { return it }
        val max = AppSettings.getInstance().state.maxLiveSessions
        if (sessions.values.count { it.state.active } >= max) return null
        val s = create(AppSettings.getInstance().state.maxRetainedLines.coerceIn(1_000, 100_000))
        s.buffer.spillTo(LogSpill(spillDir))
        sessions[key] = s
        s.start()
        return s
    }

    @Synchronized
    fun attach(key: Any) {
        refs[key] = (refs[key] ?: 0) + 1
    }

    /** Called when an editor for the stream closes; the last one stops the local stream. */
    @Synchronized
    fun release(key: Any): Boolean {
        val n = (refs[key] ?: 0) - 1
        if (n > 0) {
            refs[key] = n; return false
        }
        refs.remove(key)
        sessions.remove(key)?.dispose()
        return true
    }

    @Synchronized
    fun session(key: Any): LogSession? = sessions[key]

    /** Reloads every open build log, e.g. after the timestamp setting changed. */
    @Synchronized
    fun reconnectBuildLogs() = sessions.filterKeys { it is LogStreamKey }.values.forEach { it.reconnect() }

    @Synchronized
    fun activeCount(): Int = sessions.values.count { it.state.active }

    @Synchronized
    override fun dispose() {
        sessions.values.forEach { it.dispose() }
        sessions.clear(); refs.clear()
    }

    companion object {
        fun getInstance(project: Project): LogSessionManager = project.getService(LogSessionManager::class.java)
    }
}
