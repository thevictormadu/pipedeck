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
import kotlinx.coroutines.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Identity of a log stream; the exact build, never "latest". */
data class LogStreamKey(val build: BuildKey)

enum class LogState(val label: String, val active: Boolean) {
    CONNECTING("Connecting…", true),
    LIVE("Live ●", true),
    REPLAYING("Loading historical log…", true),
    COMPLETED("Completed", false),
    STOPPED("Stream stopped (local only)", false),
    DISCONNECTED("Disconnected", false),
    UNAVAILABLE("Unavailable", false),
}

class LogSession(
    val key: LogStreamKey,
    val title: String,
    private val service: PipeDeckService,
    private val parentScope: CoroutineScope,
    maxLines: Int,
) {
    val buffer = LogBuffer(maxLines = maxLines)

    @Volatile var state = LogState.CONNECTING
        private set

    @Volatile var mode: LogMode? = null
        private set

    @Volatile var message: String? = null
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
            ApplicationManager.getApplication().invokeLater({ listeners.forEach { it() } }, ModalityState.any())
        }
    }

    fun start() {
        job?.cancel()
        state = LogState.CONNECTING; message = null
        changed()
        job = parentScope.launch {
            try {
                val info = service.provider.logs(key.build)
                mode = info.mode
                state = if (info.mode == LogMode.LIVE) LogState.LIVE else LogState.REPLAYING
                changed()
                info.events.collect { e ->
                    when (e) {
                        is LogEvent.Chunk -> buffer.append(e.text)
                        LogEvent.Completed -> { buffer.flush(); state = LogState.COMPLETED }
                        is LogEvent.Disconnected -> { buffer.flush(); message = e.reason; state = LogState.DISCONNECTED }
                        is LogEvent.Unavailable -> { message = e.reason; state = LogState.UNAVAILABLE }
                    }
                    changed()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "The log stream failed (${e.javaClass.simpleName})."
                state = LogState.DISCONNECTED
                changed()
            }
        }
    }

    /** Stops local observation only. It never aborts the build or touches the remote process. */
    fun stop() {
        job?.cancel()
        buffer.flush()
        if (state.active) state = LogState.STOPPED
        changed()
    }

    fun reconnect() {
        buffer.clear()
        start()
    }

    /** Clears the locally displayed buffer; remote logs are unaffected. */
    fun clearDisplay() {
        buffer.clear()
        changed()
    }

    fun dispose() {
        job?.cancel()
        listeners.clear()
    }
}

@Service(Service.Level.PROJECT)
class LogSessionManager(private val project: Project) : Disposable {
    private val sessions = HashMap<LogStreamKey, LogSession>()
    private val refs = HashMap<LogStreamKey, Int>()

    /** Returns the existing session for this exact stream, or starts one. Null when the live-session cap is hit. */
    @Synchronized
    fun getOrCreate(key: LogStreamKey, title: String): LogSession? {
        sessions[key]?.let { return it }
        val max = AppSettings.getInstance().state.maxLiveSessions
        if (sessions.values.count { it.state.active } >= max) return null
        val svc = PipeDeckService.getInstance(project)
        val s = LogSession(key, title, svc, svc.scope, AppSettings.getInstance().state.maxRetainedLines.coerceIn(1_000, 100_000))
        sessions[key] = s
        s.start()
        return s
    }

    @Synchronized
    fun attach(key: LogStreamKey) {
        refs[key] = (refs[key] ?: 0) + 1
    }

    /** Called when an editor for the stream closes; the last one stops the local stream. */
    @Synchronized
    fun release(key: LogStreamKey): Boolean {
        val n = (refs[key] ?: 0) - 1
        if (n > 0) {
            refs[key] = n; return false
        }
        refs.remove(key)
        sessions.remove(key)?.dispose()
        return true
    }

    @Synchronized
    fun session(key: LogStreamKey): LogSession? = sessions[key]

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
