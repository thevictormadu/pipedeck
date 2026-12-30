package dev.pipedeck.application.monitor

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import dev.pipedeck.application.filter.Attention
import dev.pipedeck.application.presentation.PipelinePresentation
import dev.pipedeck.application.inbox.InboxItem
import dev.pipedeck.application.inbox.InboxReducer
import dev.pipedeck.application.inbox.InboxState
import dev.pipedeck.application.notification.PipeDeckNotifier
import dev.pipedeck.application.settings.AppSettings
import dev.pipedeck.infrastructure.cli.ProcessCommandRunner
import dev.pipedeck.infrastructure.fly.FlyCiProvider
import dev.pipedeck.infrastructure.fly.FlyCli
import dev.pipedeck.infrastructure.fly.FlyConnection
import dev.pipedeck.application.settings.ProjectSettings
import dev.pipedeck.domain.model.*
import dev.pipedeck.domain.ports.CiProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

data class PipelineView(val snapshot: PipelineSnapshot, val summary: PipelineSummary) {
    val key: PipelineKey get() = snapshot.key
    val jobNames: List<String> get() = snapshot.jobs.map { it.key.name }
}

enum class Phase { LOADING, READY, FAILED }

/** A user-started `fly login` (decision 58). */
sealed interface LoginState {
    data object Idle : LoginState
    /** Fly is waiting for the browser sign-in; [url] reopens the page if the browser did not open. */
    data class Waiting(val target: String, val url: String?) : LoginState
    data class Failed(val message: String) : LoginState
}

sealed interface StepHint {
    data object Loading : StepHint
    data class Failed(val stepName: String) : StepHint
    data class Unavailable(val reason: String) : StepHint
}

data class MonitorState(
    val phase: Phase = Phase.LOADING,
    val pipelines: List<PipelineView> = emptyList(),
    val inbox: InboxState = InboxState(),
    val lastSuccess: Instant? = null,
    val failure: CiResult.Failure<*>? = null,
    val warnings: List<String> = emptyList(),
    val monitoringPaused: Boolean = false,
    val refreshing: Boolean = false,
    /** [pipelines] are the last known status from a previous session; no refresh has succeeded yet. */
    val restored: Boolean = false,
) {
    /** Data is shown but is not confirmed by the latest refresh: it must not be presented as fresh. */
    val stale: Boolean get() = lastSuccess != null && (failure != null || restored)
}

/**
 * Project-level source of truth for pipelines and the inbox. Polls the provider on a supervised coroutine,
 * never overlaps refreshes, backs off on errors and publishes immutable snapshots.
 */
@Service(Service.Level.PROJECT)
class PipeDeckService(private val project: Project, private val cs: CoroutineScope) : Disposable {
    private val job = SupervisorJob(cs.coroutineContext[Job])
    val scope = CoroutineScope(job + Dispatchers.Default)

    private val settings get() = AppSettings.getInstance()
    private val prefs get() = ProjectSettings.getInstance(project)
    private val flyCli = FlyCli(ProcessCommandRunner(maxConcurrent = 3)) { AppSettings.getInstance().state.flyPath }
    private val fly = FlyCiProvider(flyCli, FlyConnection(flyCli), { settings.state.flyTarget }, { settings.state.flyTeam })

    /** Synthetic data injected by tests; production always reads Concourse through Fly. */
    @Volatile
    private var testProvider: CiProvider? = null
    private val isSynthetic: Boolean get() = testProvider != null

    @org.jetbrains.annotations.TestOnly
    fun useProviderForTests(p: CiProvider, parent: Disposable) {
        testProvider = p
        com.intellij.openapi.util.Disposer.register(parent) { testProvider = null }
    }

    /** Web UI links; null when the provider has no verified route for it (always for synthetic test data). */
    fun webUrl(key: PipelineKey): String? = if (isSynthetic) null else dev.pipedeck.infrastructure.fly.ConcourseLinks.pipeline(key)
    fun webUrl(key: dev.pipedeck.domain.model.JobKey): String? = if (isSynthetic) null else dev.pipedeck.infrastructure.fly.ConcourseLinks.job(key)
    fun webUrl(key: dev.pipedeck.domain.model.BuildKey): String? = if (isSynthetic) null else dev.pipedeck.infrastructure.fly.ConcourseLinks.build(key)
    fun resourceUrl(key: PipelineKey, resource: String): String? = if (isSynthetic) null else dev.pipedeck.infrastructure.fly.ConcourseLinks.resource(key, resource)
    val provider: CiProvider get() = testProvider ?: fly

    /** Trigger/rerun/abort, pause, check and pin are offered only when turned on in settings and supported by the data source (decision 74). */
    val buildCommandsEnabled: Boolean get() = settings.state.buildCommandsEnabled && provider.capabilities.buildCommands

    /** Where a build command goes, for the confirmation. */
    /** Build commits through the Concourse API (decision 86): the user turned it on. */
    val buildCommitsEnabled: Boolean get() = settings.state.concourseApiEnabled

    private val commitCache = java.util.concurrent.ConcurrentHashMap<String, List<dev.pipedeck.domain.model.BuildCommit>>()
    private val commitLimit = kotlinx.coroutines.sync.Semaphore(2)

    /**
     * Commits [build] used, or null when turned off. Finished builds are cached (their inputs never change); at most
     * two lookups run at once. Failures are returned, not cached, so the next request retries.
     */
    suspend fun buildCommits(build: dev.pipedeck.domain.model.BuildSummary, job: dev.pipedeck.domain.model.JobSnapshot?): CiResult<List<dev.pipedeck.domain.model.BuildCommit>>? {
        if (!buildCommitsEnabled) return null
        val id = build.key.stableId
        commitCache[id]?.let { return CiResult.Success(it, java.time.Instant.now()) }
        val linked = bindings()[dev.pipedeck.application.presentation.PipelinePresentation.pipelineGroupKey(build.key.job.pipeline)]?.resource?.takeIf { it.isNotBlank() }
        val r = commitLimit.withPermit {
            commitCache[id]?.let { return@withPermit CiResult.Success(it, java.time.Instant.now()) }
            provider.buildCommits(build.key, job?.inputs.orEmpty(), linked)
        }
        // A running build may still be fetching an input, so only finished builds' answers are kept.
        if (r is CiResult.Success && build.status.isCompleted) {
            if (commitCache.size > 2_000) commitCache.clear()
            commitCache[id] = r.data
        }
        return r
    }

    // ---- environment locks (decision 102) -------------------------------------------------------------------

    /** Commits of running builds looked up to name a lock's holder; a found commit never changes. */
    private val lockCommits = java.util.concurrent.ConcurrentHashMap<String, List<dev.pipedeck.domain.model.BuildCommit>>()
    private val lockLookups = java.util.concurrent.ConcurrentHashMap<String, java.time.Instant>()
    /** Per pipeline group, jobs seen holding one of its environment locks: their running builds probably wait for it. */
    private val lockJobs = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()

    /**
     * The running build in pipeline group [group] holding [lock], matched by the commit at the end of the holder
     * identity. Needs build commits (decision 86); missing commits are looked up in the background (at most every
     * 2 minutes per build) and listeners are notified when they arrive.
     */
    fun lockHolder(lock: dev.pipedeck.application.workload.EnvLock, group: String): dev.pipedeck.domain.model.BuildSummary? {
        if (lock.commit == null || !buildCommitsEnabled) return null
        val now = java.time.Instant.now()
        val candidates = state.pipelines.filter { PipelinePresentation.pipelineGroupKey(it.key) == group }.flatMap { v ->
            v.snapshot.jobs.mapNotNull { j -> j.latest?.takeIf { it.status.isActive && it.startedAt != null }?.let { it to j } }
        }.mapNotNull { (b, j) ->
            val id = b.key.stableId
            val known = commitCache[id] ?: lockCommits[id]
            if (known == null && lockLookups[id]?.let { java.time.Duration.between(it, now) < java.time.Duration.ofMinutes(2) } != true) {
                lockLookups[id] = now
                scope.launch {
                    val r = try { buildCommits(b, j) } catch (e: CancellationException) { throw e } catch (e: Exception) { null }
                    if (r is CiResult.Success && r.data.isNotEmpty()) {
                        if (lockCommits.size > 500) lockCommits.clear()
                        lockCommits[id] = r.data
                        touch()
                    }
                }
            }
            known?.let { b to it }
        }
        val jobs = lockJobs.getOrPut(group) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
        return dev.pipedeck.application.workload.EnvLocks.holder(lock, candidates, jobs)?.also { jobs += it.key.job.name }
    }

    /** What a running build has to do with its pipeline's environment locks, for the job row and the log header. */
    data class LockNote(
        val lock: dev.pipedeck.application.workload.EnvLock,
        val environment: String,
        val holder: dev.pipedeck.domain.model.BuildSummary?,
        /** This build holds the lock. */
        val holds: Boolean,
    )

    /**
     * For a running [build]: it holds a lock of a workload linked to its pipeline, or another build holds one and this
     * build's job is one seen holding it before (so it probably waits). Null otherwise, or when the lock was last
     * read more than 2 minutes ago.
     */
    fun lockNote(build: dev.pipedeck.domain.model.BuildSummary): LockNote? {
        if (!kubernetesEnabled || !build.status.isActive) return null
        val group = PipelinePresentation.pipelineGroupKey(build.key.job.pipeline)
        val now = java.time.Instant.now()
        for (b in workloadBindings(group)) {
            val (locks, at) = if (b.isRelease) workloads.release(b.id)?.let { it.locks to it.observedAt } ?: continue
                else workloads.snapshot(b.id)?.let { it.locks to it.observedAt } ?: continue
            if (java.time.Duration.between(at, now) > java.time.Duration.ofMinutes(2)) continue
            for (lock in locks.orEmpty().filter { it.holder != null }) {
                val holder = lockHolder(lock, group)
                if (holder?.key == build.key) return LockNote(lock, b.environment, holder, holds = true)
                val usesLock = build.key.job.name == holder?.key?.job?.name || build.key.job.name in lockJobs[group].orEmpty()
                if (usesLock && build.status == dev.pipedeck.domain.model.BuildStatus.RUNNING) return LockNote(lock, b.environment, holder, holds = false)
            }
        }
        return null
    }

    /** Reads the workloads linked to [build]'s pipeline when due, so [lockNote] stays current (no-op within the poll interval). */
    fun requestLocks(build: dev.pipedeck.domain.model.BuildSummary) {
        if (!kubernetesEnabled || !build.status.isActive || state.monitoringPaused) return
        workloadBindings(PipelinePresentation.pipelineGroupKey(build.key.job.pipeline)).forEach { workloads.request(it, light = true) }
    }

    fun cachedBuildCommits(build: dev.pipedeck.domain.model.BuildKey): List<dev.pipedeck.domain.model.BuildCommit>? =
        if (buildCommitsEnabled) commitCache[build.stableId] else null

    val commandTarget: String get() = "Fly target ${settings.state.flyTarget}"

    /** Runs one confirmed command, then refreshes the pipeline so the change shows. Never retried. */
    suspend fun runCommand(command: dev.pipedeck.domain.ports.CiCommand): CiResult<String> {
        val r = try {
            provider.run(command)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            thisLogger().warn("Command failed", e)
            CiResult.Failure(FailureReason.UNKNOWN, "The command could not be run.")
        }
        if (isSynthetic) scope.launch { refreshOnce() } else refreshPipeline(command.pipeline)
        return r
    }

    /** Finds pipelines that build this project's repositories (suggestions only; the user links them). */
    val discovery = dev.pipedeck.application.correlation.ProjectDiscovery(scope, { provider.gitResources(it) }, { touch() })

    /** Follows the user's pushes until Concourse detects them (bounded; read-only `resource-versions`). */
    val commits = dev.pipedeck.application.correlation.CommitTracker(
        scope,
        { p, r -> provider.resourceVersions(p, r, dev.pipedeck.application.correlation.CommitTracker.VERSION_WINDOW) },
        { touch() },
        paused = { state.monitoringPaused },
        onDetected = { keys -> keys.forEach(::refreshPipeline) },
    )

    /** Builds of linked pipelines that may relate to the user's recent pushes (decision 53). */
    fun relatedBuilds(): List<dev.pipedeck.application.correlation.RelatedBuild> =
        dev.pipedeck.application.correlation.RelatedBuilds.find(commits.tracks, state.pipelines.map { it.snapshot })
    private var repoStates: List<dev.pipedeck.domain.model.RepoState>? = null

    @Volatile
    var state = MonitorState(monitoringPaused = !AppSettings.getInstance().state.monitoringEnabled)
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val refreshMutex = Mutex()
    private val generation = java.util.concurrent.atomic.AtomicInteger()
    private var consecutiveFailures = 0
    private var autoRetryBlocked = false
    /** ~/.flyrc's modification time when signing in became necessary; a change means someone ran `fly login`. */
    @Volatile private var flyrcStampWhenBlocked: Long? = null
    private var lastRefreshStart = 0L
    private val notified = HashSet<String>()
    private var started = false
    private val lastKnown = LastKnownCache(com.intellij.openapi.application.PathManager.getSystemDir().resolve("pipedeck"))
    private var lastSavedAt = 0L
    @Volatile
    private var unsaved: Pair<String, LastKnownCache.Entry>? = null

    @Volatile
    private var visible = true

    /** Scope of the last-known cache; null for synthetic test data, which is never cached. */
    private val cacheScope: String?
        get() = settings.state.takeIf { !isSynthetic && it.flyTarget.isNotBlank() }?.let { "fly|${it.flyTarget}|${dev.pipedeck.infrastructure.fly.parseTeams(it.flyTeam).joinToString(",")}" }

    @Synchronized
    fun start() {
        if (started) return
        started = true
        restoreLastKnown()
        scope.launch { loop() }
        scope.launch { watchWorkloads() }
        kubeDiscovery.addListener(this) { touch(); if (!kubeDiscovery.scanning) autoLinkWorkloads() }
        ApplicationManager.getApplication().invokeLater({
            repoStates = dev.pipedeck.infrastructure.vcs.ProjectBranches.states(project)
            dev.pipedeck.infrastructure.vcs.ProjectBranches.subscribe(project, this) { onRepositoryChanged() }
            readGitEmails()
        }, project.disposed)
    }

    /** The Git emails that may be on the user's own commits, for "Me" in the author filter (decision 122). */
    @Volatile private var gitEmails: Set<String> = emptySet()

    private fun readGitEmails() {
        scope.launch(Dispatchers.IO) {
            val emails = dev.pipedeck.infrastructure.vcs.ProjectBranches.userEmails(project)
            if (emails != gitEmails) { gitEmails = emails; touch() }
        }
    }

    /** Starts following a commit only on a real push (HEAD unchanged, upstream moved to it); never on pull/fetch. */
    private fun onRepositoryChanged() {
        val now = dev.pipedeck.infrastructure.vcs.ProjectBranches.states(project)
        val before = repoStates
        repoStates = now
        if (before?.map { it.rootPath } != now.map { it.rootPath }) readGitEmails()
        if (before == null) return
        dev.pipedeck.domain.model.RepoChanges.diff(before, now).filterIsInstance<dev.pipedeck.domain.model.RepoChange.Pushed>().forEach { push ->
            val root = now.firstOrNull { it.rootPath == push.rootPath } ?: return@forEach
            if (prefs.state.linkedPipelines.isEmpty()) return@forEach
            val instances = state.pipelines.groupBy({ PipelinePresentation.pipelineGroupKey(it) }, { it.key })
            val (targets, unbound) = dev.pipedeck.application.correlation.CommitTargets.select(
                push.rootPath, now.size == 1, push.upstream.substringAfter('/'), bindings(), instances,
            )
            if (targets.isEmpty() && unbound.isEmpty()) return@forEach
            commits.start(push.rootPath, root.rootName, push.revision, push.upstream, targets, unbound)
        }
    }

    /** Tool window shown/hidden: hidden windows poll less often; showing it refreshes stale data at once. */
    fun setVisible(shown: Boolean) {
        if (visible == shown) return
        visible = shown
        val base = settings.state.refreshSeconds.coerceIn(AppSettings.MIN_REFRESH_SECONDS, AppSettings.MAX_REFRESH_SECONDS)
        if (shown && RefreshPolicy.dueOnShow(base, System.currentTimeMillis() - lastRefreshStart)) wake.trySend(Unit)
    }

    private fun activity() = RefreshPolicy.Activity(
        visible = visible,
        watching = settings.state.notificationMode != dev.pipedeck.application.settings.NotificationMode.OFF && prefs.state.subscribed.isNotEmpty(),
    )

    /** Shows the previous session's pipelines (clearly marked) until the first refresh of this scope succeeds. */
    private fun restoreLastKnown() {
        val key = cacheScope ?: return
        val gen = generation.get()
        scope.launch(Dispatchers.IO) {
            val entry = lastKnown.load(key) ?: return@launch
            synchronized(this@PipeDeckService) {
                if (gen != generation.get() || state.lastSuccess != null) return@launch
                publish(state.copy(
                    phase = Phase.READY, restored = true, lastSuccess = entry.savedAt,
                    pipelines = entry.pipelines.map { PipelineView(it, PipelineSummary.of(it)) },
                ))
            }
        }
    }

    private fun saveLastKnown(snaps: List<PipelineSnapshot>, at: Instant) {
        val key = cacheScope ?: return
        val entry = LastKnownCache.Entry(at, snaps)
        val now = System.currentTimeMillis()
        if (now - lastSavedAt < SAVE_SPACING_MS) {
            unsaved = key to entry // written on the next save or when the project closes
            return
        }
        lastSavedAt = now
        unsaved = null
        scope.launch(Dispatchers.IO) { lastKnown.save(key, entry) }
    }

    fun addListener(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    private fun publish(newState: MonitorState) {
        state = newState
        ApplicationManager.getApplication().invokeLater({ listeners.forEach { it() } }, ModalityState.any(), project.disposed)
    }

    /** Re-notifies listeners without changing state, e.g. after a display setting changed. */
    fun touch() = update { it }

    private fun update(f: (MonitorState) -> MonitorState) {
        synchronized(this) { publish(f(state)) }
    }

    // ---- polling -----------------------------------------------------------------------------------------

    private suspend fun loop() {
        while (currentCoroutineContext().isActive) {
            if (!state.monitoringPaused && !autoRetryBlocked) {
                refreshOnce()
            }
            val base = settings.state.refreshSeconds.coerceIn(AppSettings.MIN_REFRESH_SECONDS, AppSettings.MAX_REFRESH_SECONDS)
            val stamp = flyrcStampWhenBlocked
            if (autoRetryBlocked && stamp != null) {
                // Signed out: only Fly's file time is checked (never its contents), so a login in a terminal is picked up.
                withTimeoutOrNull(FLYRC_CHECK_MS) { wake.receive() }
                if (autoRetryBlocked && flyrcStamp() != stamp) { autoRetryBlocked = false; consecutiveFailures = 0 }
                continue
            }
            withTimeoutOrNull(RefreshPolicy.delayMs(base, activity(), consecutiveFailures, Random.nextDouble())) { wake.receive() }
        }
    }

    /** A refresh worked: forget a failed sign-in attempt (it may have been finished in a terminal). */
    private fun signedIn() {
        flyrcStampWhenBlocked = null
        if (login is LoginState.Failed) login = LoginState.Idle
    }

    private fun flyrcStamp(): Long = try {
        java.nio.file.Files.getLastModifiedTime(dev.pipedeck.infrastructure.concourse.FlyRc.path()).toMillis()
    } catch (e: Exception) { 0L }

    /** Manual refresh. Obeys a minimum spacing so repeated clicks cannot hammer the server. */
    fun refreshNow() {
        if (System.currentTimeMillis() - lastRefreshStart < MIN_MANUAL_SPACING_MS && !autoRetryBlocked) return
        autoRetryBlocked = false
        consecutiveFailures = 0
        scope.launch { refreshOnce(); wake.trySend(Unit) }
    }

    fun setMonitoringPaused(paused: Boolean) {
        update { it.copy(monitoringPaused = paused) }
        wake.trySend(Unit)
        // The tool window's pause/resume button may be changed from elsewhere (e.g. the banner's Resume link).
        com.intellij.ide.ActivityTracker.getInstance().inc()
    }

    /** Settings changed (e.g. scenario): drop in-flight results and everything derived from the old scope. */
    fun resetScope() {
        generation.incrementAndGet()
        commitCache.clear()
        synchronized(this) {
            consecutiveFailures = 0; autoRetryBlocked = false; notified.clear()
            lastSavedAt = 0
            unsaved = null
            publish(MonitorState(monitoringPaused = state.monitoringPaused))
        }
        discovery.reset()
        commits.reset()
        prBranches.clear()
        restoreLastKnown()
        scope.launch { refreshOnce() }
    }

    private suspend fun refreshOnce() {
        refreshMutex.withLock {
            val gen = generation.get()
            lastRefreshStart = System.currentTimeMillis()
            update { it.copy(refreshing = true) }
            val result = try {
                provider.prioritise(prefs.state.favourites.toSet())
                provider.pipelines()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CiResult.Failure(FailureReason.UNKNOWN, "Unexpected error while refreshing (${e.javaClass.simpleName})")
            }
            if (gen != generation.get()) return
            when (result) {
                is CiResult.Success -> { signedIn(); apply(result.data, emptyList(), result.fetchedAt) }
                is CiResult.Partial -> { signedIn(); apply(result.data, result.warnings, result.fetchedAt) }
                is CiResult.Failure -> {
                    consecutiveFailures++
                    autoRetryBlocked = result.reason in NON_RETRYABLE
                    flyrcStampWhenBlocked = if (result.reason in SIGN_IN && !isSynthetic) flyrcStamp() else null
                    update {
                        it.copy(
                            phase = if (it.lastSuccess == null) Phase.FAILED else it.phase,
                            failure = result, refreshing = false,
                        )
                    }
                }
            }
        }
    }

    private fun apply(snaps: List<PipelineSnapshot>, warnings: List<String>, at: Instant) {
        consecutiveFailures = 0
        autoRetryBlocked = false
        val views = snaps.map { PipelineView(it, PipelineSummary.of(it)) }
        migrateFavourites(views)
        val old = state
        val update = InboxReducer.reduce(old.inbox, InboxReducer.observe(snaps), at)
        publish(
            old.copy(
                phase = Phase.READY, pipelines = views, inbox = update.state, lastSuccess = at,
                failure = null, warnings = warnings, refreshing = false, restored = false,
            ),
        )
        saveLastKnown(snaps, at)
        scanNamespaces()
        resolvePrBranches(views)
        val related = notifyRelated()
        notifyChanges(update.changed.filter { it.build.key.stableId !in related })
        if (discovery.state.phase == dev.pipedeck.application.correlation.DiscoveryPhase.IDLE) {
            ApplicationManager.getApplication().invokeLater({
                val roots = dev.pipedeck.infrastructure.vcs.ProjectBranches.states(project)
                val groups = discoveryGroups(); val excluded = discoveryExcluded()
                scope.launch(Dispatchers.IO) {
                    val subs = roots.flatMap { dev.pipedeck.application.correlation.NameShortlist.subprojects(java.io.File(it.rootPath)) }
                    discovery.quick(groups, roots, excluded, subs)
                }
            }, project.disposed)
        }
    }

    private fun discoveryGroups(): Map<String, dev.pipedeck.application.correlation.ProjectDiscovery.Group> =
        state.pipelines.groupBy { PipelinePresentation.pipelineGroupKey(it) }.mapValues { (_, views) ->
            dev.pipedeck.application.correlation.ProjectDiscovery.Group(
                views.first().key, views.any { v -> v.key.instanceVars.keys.any { PipelinePresentation.isBranchKey(it) } },
            )
        }

    private fun discoveryExcluded() = prefs.state.linkedPipelines.keys + prefs.state.dismissedDiscoveries

    /** Verified suggestions not yet linked or dismissed. */
    fun discoverySuggestions() = discoveryExcluded().let { ex -> discovery.state.found.filter { it.groupKey !in ex } }

    /** [fresh]: re-check pipelines checked before and show dismissed ones again (explicit menu request). */
    fun scanAllForProject(fresh: Boolean = false) {
        if (fresh) prefs.state.dismissedDiscoveries.clear()
        discovery.full(discoveryGroups(), dev.pipedeck.infrastructure.vcs.ProjectBranches.states(project), discoveryExcluded(), fresh)
    }

    fun linkDiscovered(found: List<dev.pipedeck.application.correlation.DiscoveredLink>) =
        setBindings(bindings() + found.associate { it.groupKey to dev.pipedeck.application.correlation.PipelineBinding(it.branch, it.rootPath, it.resource) })

    fun dismissDiscovered(found: List<dev.pipedeck.application.correlation.DiscoveredLink>) {
        found.forEach { if (it.groupKey !in prefs.state.dismissedDiscoveries) prefs.state.dismissedDiscoveries += it.groupKey }
        touch()
    }

    private val relatedNotified = HashSet<String>()

    /**
     * Notifies finished builds related to a followed push (any outcome: following a push is an explicit request) unless
     * notifications are off. Returns the ids of all finished related builds so the generic balloon is not repeated.
     */
    private fun notifyRelated(): Set<String> {
        val related = relatedBuilds()
        val finished = related.filter { it.build.status.isCompleted }.mapTo(HashSet()) { it.build.key.stableId }
        if (settings.state.notificationMode == dev.pipedeck.application.settings.NotificationMode.OFF) return finished
        val due = synchronized(relatedNotified) {
            dev.pipedeck.application.notification.RelatedNotifications.due(related, relatedNotified).also { d -> d.forEach { relatedNotified += it.build.key.stableId } }
        }
        if (due.isNotEmpty()) PipeDeckNotifier.notifyRelated(project, due)
        return finished
    }

    private fun notifyChanges(changed: List<InboxItem>) {
        val subscribed = prefs.state.subscribed.toSet()
        val fresh = changed.filter {
            it.pipeline.stableId in subscribed &&
                dev.pipedeck.application.notification.NotificationPolicy.shouldNotify(settings.state.notificationMode, it) &&
                notified.add(it.eventKey + "|" + it.status)
        }
        if (fresh.isNotEmpty()) PipeDeckNotifier.notify(project, fresh)
    }

    // ---- attention: favourites, subscriptions, read state --------------------------------------------------

    val attention: Attention get() = Attention(prefs.state.favourites.toSet(), prefs.state.subscribed.toSet(), prefs.state.linkedPipelines.toMap(), prBranches.branches(),
        dev.pipedeck.application.correlation.PrAuthors.of(prBranches.pullRequests(), dev.pipedeck.application.correlation.Me.of(provider.userName, gitEmails)))

    /** Head branches of linked pull-request instances, for "My branch" (decision 90). */
    val prBranches = dev.pipedeck.application.correlation.PrBranchResolver(
        scope, { provider.resources(it) }, { p, r -> provider.versions(p, r, 1) }, { touch() },
    )

    /**
     * The pull request [key] builds (decision 106): as its PR resource reports it, else guessed from the `pr`
     * instance variable and the pipeline's linked Git root (its `upstream` remote, else `origin`, else the only root).
     */
    fun pullRequest(key: PipelineKey): dev.pipedeck.domain.model.PullRequest? {
        val number = dev.pipedeck.domain.model.PullRequests.numberOf(key.instanceVars)
        prBranches.pullRequest(key)?.let { pr ->
            return if (pr.url != null || number == null) pr.copy(number = pr.number ?: number)
            else pr.copy(number = pr.number ?: number, url = guessedPrUrl(key, number), guessed = true)
        }
        number ?: return null
        val url = guessedPrUrl(key, number)
        return dev.pipedeck.domain.model.PullRequest(number, url = url, guessed = url != null)
    }

    private fun guessedPrUrl(key: PipelineKey, number: String): String? {
        val roots = repoStates.orEmpty()
        val linked = prefs.state.linkedRoots[PipelinePresentation.pipelineGroupKey(key)]
        val root = roots.firstOrNull { it.rootPath == linked } ?: roots.singleOrNull() ?: return null
        val repo = listOf("upstream", "origin").firstNotNullOfOrNull { n -> root.remotes.firstOrNull { it.name == n }?.id }
            ?: root.upstreamRepo ?: root.repoIds.firstOrNull() ?: return null
        return dev.pipedeck.domain.model.PullRequests.guessUrl(repo, number)
    }

    /** Instances of linked pipelines with a PR variable, or without a branch one: only these can be pull-request instances. */
    private fun resolvePrBranches(views: List<PipelineView>) {
        val linked = prefs.state.linkedPipelines.keys
        if (linked.isEmpty()) return
        val activity = views.associate { it.key.stableId to it.summary.lastActivityAt }
        prBranches.request(
            views.map { it.key }.filter { k ->
                val vars = k.instanceVars.keys
                vars.isNotEmpty() && (vars.any(PipelinePresentation::isPrKey) || vars.none(PipelinePresentation::isBranchKey)) &&
                    PipelinePresentation.pipelineGroupKey(k) in linked
            },
        ) { activity[it.stableId] }
    }

    fun isLinked(groupKey: String) = groupKey in prefs.state.linkedPipelines

    fun setLinked(groupKey: String, linked: Boolean) {
        if (linked) prefs.state.linkedPipelines.putIfAbsent(groupKey, "")
        else { prefs.state.linkedPipelines.remove(groupKey); prefs.state.linkedRoots.remove(groupKey); prefs.state.linkedResources.remove(groupKey) }
        resolvePrBranches(state.pipelines)
        update { it }
    }

    fun bindings(): Map<String, dev.pipedeck.application.correlation.PipelineBinding> = prefs.state.let { s ->
        s.linkedPipelines.mapValues { (k, branch) ->
            dev.pipedeck.application.correlation.PipelineBinding(branch, s.linkedRoots[k].orEmpty(), s.linkedResources[k].orEmpty())
        }
    }

    fun setBindings(bindings: Map<String, dev.pipedeck.application.correlation.PipelineBinding>) {
        prefs.state.linkedPipelines = bindings.mapValues { it.value.branch }.toMutableMap()
        prefs.state.linkedRoots = bindings.filterValues { it.rootPath.isNotBlank() }.mapValues { it.value.rootPath }.toMutableMap()
        prefs.state.linkedResources = bindings.filterValues { it.resource.isNotBlank() }.mapValues { it.value.resource }.toMutableMap()
        resolvePrBranches(state.pipelines)
        update { it }
        persist()
    }

    // ---- Fly login (user-started only) -----------------------------------------------------------------------

    private val flyLogin = dev.pipedeck.infrastructure.fly.FlyLogin(ProcessCommandRunner(maxConcurrent = 1, maxStreams = 1), flyCli::executable)
    private var loginJob: Job? = null

    /** Set by "Paste Token…" before Fly has printed its address; the dialog opens once it has (UI only). */
    @Volatile var pasteWhenReady = false

    /** Why the last pasted token could not be handed to Fly; null when it was (or none was pasted). */
    @Volatile var pasteError: String? = null
        private set

    fun setPasteError(message: String?) { pasteError = message; touch() }

    /** Shape of the last pasted token handed to Fly, for the error text if Concourse rejects it. Never the token. */
    @Volatile private var pastedShape: String? = null

    @Volatile
    var login: LoginState = LoginState.Idle
        private set

    /** The target whose session must be renewed; null without a configured target. */
    val loginTarget: String? get() = settings.state.flyTarget.takeIf { !isSynthetic && it.isNotBlank() }

    /** Runs `fly -t TARGET login -b` after an explicit click: Fly opens the browser and saves the session itself. */
    @Synchronized
    fun startLogin() {
        val target = loginTarget ?: return
        if (login is LoginState.Waiting) return
        login = LoginState.Waiting(target, null)
        pastedShape = null
        pasteError = null
        touch()
        loginJob = scope.launch {
            val outcome = flyLogin.login(target) { url -> login = LoginState.Waiting(target, url); touch() }
            login = when (outcome) {
                dev.pipedeck.infrastructure.fly.FlyLogin.Outcome.Success -> LoginState.Idle
                dev.pipedeck.infrastructure.fly.FlyLogin.Outcome.TimedOut -> LoginState.Failed("Login was not completed within 5 minutes.")
                is dev.pipedeck.infrastructure.fly.FlyLogin.Outcome.Failed ->
                    LoginState.Failed(outcome.message + (pastedShape?.let {
                        " PipeDeck passed Fly the pasted token as \"$it\". After `fly logout` the browser can still show the revoked token: " +
                            "log out of the Concourse web UI (or use a private window) and sign in again to get a new one."
                    } ?: ""))
            }
            pastedShape = null
            touch()
            if (outcome == dev.pipedeck.infrastructure.fly.FlyLogin.Outcome.Success) {
                lastRefreshStart = 0
                refreshNow()
            }
        }
    }

    /**
     * Hands a token copied from the Concourse sign-in page to the waiting `fly login` (decision 108). Clears [token].
     * Returns an error message, or null when Fly took it (the login then finishes as after a browser sign-in).
     */
    fun submitToken(token: CharArray): String? {
        try {
            val url = (login as? LoginState.Waiting)?.url ?: return "Fly is not waiting for a sign-in. Start it again."
            return when (val d = flyLogin.deliverToken(url, token)) {
                is dev.pipedeck.infrastructure.fly.FlyLogin.Delivery.Sent -> { pastedShape = d.shape; null }
                is dev.pipedeck.infrastructure.fly.FlyLogin.Delivery.Rejected -> d.message
            }
        } finally {
            token.fill('\u0000')
        }
    }

    /** Stops the local `fly login` process; nothing on the server changes. */
    @Synchronized
    fun cancelLogin() {
        loginJob?.cancel()
        loginJob = null
        pasteWhenReady = false
        pasteError = null
        login = LoginState.Idle
        touch()
    }

    // ---- Kubernetes workload links (read-only) -------------------------------------------------------------

    /** Read-only kubectl; at most 2 `get` commands at a time; log streams are capped by the live-log limit (max 10). */
    val kubectl = dev.pipedeck.infrastructure.kube.KubectlCli(ProcessCommandRunner(maxConcurrent = 2, maxStreams = 10)) { AppSettings.getInstance().state.kubectlPath }

    val kubernetesEnabled: Boolean get() = AppSettings.getInstance().state.kubernetesEnabled

    fun workloadBindings(groupKey: String? = null): List<dev.pipedeck.application.workload.WorkloadBinding> =
        dev.pipedeck.application.workload.WorkloadBindingStore.read(prefs.state.workloadBindings)
            .filter { groupKey == null || it.pipelineGroup == groupKey }

    /** Adds or replaces a binding; returns an error message instead when it is invalid or a duplicate. */
    fun saveWorkloadBinding(b: dev.pipedeck.application.workload.WorkloadBinding): String? {
        val all = dev.pipedeck.application.workload.WorkloadBindingStore.read(prefs.state.workloadBindings)
        val next = dev.pipedeck.application.workload.WorkloadBindingStore.upsert(all, b).getOrElse { return it.message }
        prefs.state.workloadBindings = next.map { dev.pipedeck.application.workload.WorkloadBindingStore.write(it) }.toMutableList()
        thisLogger().info("PipeDeck workload link saved (${next.size} links in ${project.name})")
        update { it }
        persist()
        return null
    }

    fun removeWorkloadBinding(id: String) {
        prefs.state.workloadBindings.removeIf { it.id == id }
        prefs.state.watchedWorkloads.remove(id)
        workloadAlerts.forget(id)
        thisLogger().info("PipeDeck workload link removed (${prefs.state.workloadBindings.size} left)")
        workloads.forget(id)
        update { it }
        persist()
    }

    private val workloadAlerts = dev.pipedeck.application.workload.WorkloadAlerts()

    /**
     * Live observations of bound workloads: fetched while a detail tab shows them (PD-062), and every
     * [WORKLOAD_WATCH_INTERVAL] in the background for links with health notifications on (PD-066).
     */
    val workloads = dev.pipedeck.application.workload.WorkloadMonitor(scope, { kubectl }, { touch() }, onSnapshot = ::onWorkloadSnapshot)

    fun isWorkloadWatched(id: String) = id in prefs.state.watchedWorkloads

    /** Health notifications are opt-in per link, because watching reads the cluster in the background. */
    fun setWorkloadWatched(b: dev.pipedeck.application.workload.WorkloadBinding, on: Boolean) {
        val w = prefs.state.watchedWorkloads
        if (on) { if (b.id !in w) w += b.id } else w.remove(b.id)
        workloadAlerts.forget(b.id)
        update { it }
        persist()
        if (on && kubernetesEnabled) workloads.request(b, light = true)
    }

    /** Background reads only for watched links, only while Kubernetes, monitoring and notifications are on. */
    private suspend fun watchWorkloads() {
        while (currentCoroutineContext().isActive) {
            if (kubernetesEnabled && !state.monitoringPaused &&
                settings.state.notificationMode != dev.pipedeck.application.settings.NotificationMode.OFF) {
                val watched = prefs.state.watchedWorkloads.toSet()
                if (watched.isNotEmpty()) workloadBindings().filter { it.id in watched }.forEach { workloads.request(it, light = true) }
            }
            delay(WORKLOAD_WATCH_INTERVAL_MS)
        }
    }

    private fun onWorkloadSnapshot(s: dev.pipedeck.application.workload.WorkloadSnapshot) {
        if (!isWorkloadWatched(s.binding.linkId)) return
        // A release's stubs are scaled to 0 and back by its tests; that is not news.
        if (s.binding.id != s.binding.linkId && s.deployment?.desired == 0) return
        val pipeline = state.pipelines.firstOrNull { PipelinePresentation.pipelineGroupKey(it) == s.binding.pipelineGroup }?.key
        val name = pipeline?.name ?: s.binding.pipelineGroup.substringAfterLast('|')
        val alert = workloadAlerts.observe(s, settings.state.notificationMode, name) ?: return
        ApplicationManager.getApplication().invokeLater({ PipeDeckNotifier.notifyWorkload(project, alert, pipeline) }, project.disposed)
    }

    /** Namespace discovery (HNC) and Deployment-name listings, shared by all projects and kept across restarts. */
    val kubeDiscovery: dev.pipedeck.application.workload.KubeDiscoveryService
        get() = dev.pipedeck.application.workload.KubeDiscoveryService.getInstance()

    /** Deployment listings of the configured namespaces, for link suggestions (cached, read-only). */
    val workloadFinder = dev.pipedeck.application.workload.WorkloadFinder(scope, { kubectl }, { touch() }, listings = kubeDiscovery)

    data class WorkloadSuggestions(
        val suggestions: List<dev.pipedeck.application.workload.WorkloadSuggestion>,
        val loading: Boolean,
        /** Namespaces whose Deployments could not be listed, with the reason. */
        val failures: Map<String, dev.pipedeck.infrastructure.kube.KubeFailure>,
        val namespaces: List<String>,
        /** How many more namespaces were searched because HNC discovery found them. */
        val discoveredCount: Int = 0,
    )

    /**
     * Suggested links for [key]: Deployments named like the pipeline in the configured namespaces (Settings), minus
     * ones already linked or dismissed. Null when Kubernetes is off or no context/namespace is configured.
     */
    fun workloadSuggestions(key: PipelineKey): WorkloadSuggestions? {
        val s = AppSettings.getInstance().state
        if (!kubernetesEnabled || s.kubeContext.isBlank()) return null
        val namespaces = dev.pipedeck.application.workload.KubeNamespaces.parse(s.kubeNamespace)
        if (namespaces.isEmpty()) return null
        val listings = workloadFinder.listings(s.kubeContext, namespaces)
        // Discovered namespaces come from the background scan's cache only; opening a tab never lists them.
        val extra = kubeDiscovery.extraNamespaces(s.kubeContext, namespaces)
        val extraListings = extra.mapNotNull { ns -> dev.pipedeck.infrastructure.kube.KubeScope.of(s.kubeContext, ns)?.let { kubeDiscovery[it] }?.let { ns to it } }.toMap()
        val extraFound = extraListings.mapNotNull { (ns, l) -> l.names?.let { ns to it } }.toMap()
        val group = PipelinePresentation.pipelineGroupKey(key)
        val linked = linkedTargets(workloadBindings(group))
        val dismissed = prefs.state.dismissedWorkloadSuggestions.filter { it.startsWith("$group|") }.map { it.removePrefix("$group|") }.toSet()
        val found = listings.mapNotNull { (ns, l) -> l?.names?.let { ns to it } }.toMap()
        val releases = (listings.mapNotNull { (ns, l) -> l?.releases?.let { ns to it } } + extraListings.mapNotNull { (ns, l) -> l.releases?.let { ns to it } }).toMap()
        val list = dev.pipedeck.application.workload.WorkloadSuggest.rank(key.name, stringVars(key), s.kubeContext, found + extraFound, releases)
            .map { if (it.namespace in found) it else it.copy(discovered = true) }
            .filter { it.id !in linked && it.id !in dismissed }
            // Same score: the user's own namespaces first.
            .sortedWith(compareByDescending<dev.pipedeck.application.workload.WorkloadSuggestion> { it.score }.thenBy { it.discovered })
        return WorkloadSuggestions(
            list, namespaces.any { workloadFinder.loading(s.kubeContext, it) } || kubeDiscovery.scanning,
            listings.mapNotNull { (ns, l) -> l?.failure?.let { ns to it } }.toMap(), namespaces, extra.size,
        )
    }

    /** "context|namespace|deployment" of every Deployment already linked, including those seen in linked releases. */
    private fun linkedTargets(bindings: List<dev.pipedeck.application.workload.WorkloadBinding>): Set<String> = bindings.flatMap { b ->
        listOf("${b.context}|${b.namespace}|${b.name}") +
            (if (b.isRelease) workloads.release(b.id)?.deployments.orEmpty().map { "${b.context}|${b.namespace}|${it.binding.name}" }
                // A Deployment link already covers that Deployment's release (it becomes a release link when edited).
                else listOfNotNull(workloads.snapshot(b.id)?.deployment?.release?.let { "${b.context}|${b.namespace}|$it" }))
    }.toSet()

    private fun stringVars(key: PipelineKey) = key.instanceVars.mapValues { (_, v) -> (v as? dev.pipedeck.domain.model.JsonScalar.Str)?.value ?: v.json }

    /** Starts the background discovery scan when its cache is stale (or always when [force]: "Rediscover now"). */
    fun scanNamespaces(force: Boolean = false) {
        val s = AppSettings.getInstance().state
        if (!kubernetesEnabled || s.kubeContext.isBlank()) return
        val namespaces = dev.pipedeck.application.workload.KubeNamespaces.parse(s.kubeNamespace)
        kubeDiscovery.scan(s.kubeContext, namespaces, force)
        autoLinkWorkloads()
    }

    private val autoLinking = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Links pipelines without a manual link to Deployments with exactly their name in the namespaces the user listed
     * (never in merely discovered ones), after a read-only verify. Each link is made once: if the user removes it,
     * PipeDeck does not make it again (decision 87).
     */
    private fun autoLinkWorkloads() {
        val s = AppSettings.getInstance().state
        if (!kubernetesEnabled || s.kubeContext.isBlank() || state.pipelines.isEmpty()) return
        val own = dev.pipedeck.application.workload.KubeNamespaces.parse(s.kubeNamespace)
        val ownListings = own.mapNotNull { ns -> dev.pipedeck.infrastructure.kube.KubeScope.of(s.kubeContext, ns)?.let { kubeDiscovery[it] }?.takeIf { it.names != null }?.let { ns to it } }.toMap()
        val found = ownListings.mapValues { it.value.names!! }
        val releases = ownListings.mapNotNull { (ns, l) -> l.releases?.let { ns to it } }.toMap()
        if (found.isEmpty()) return
        val done = prefs.state.autoLinkedWorkloads.toSet()
        val todo = state.pipelines.groupBy { PipelinePresentation.pipelineGroupKey(it) }.flatMap { (group, views) ->
            val bindings = workloadBindings(group)
            if (bindings.any { it.provenance != dev.pipedeck.application.workload.WorkloadBinding.PROVENANCE_AUTO }) return@flatMap emptyList()
            val linked = linkedTargets(bindings)
            val dismissed = prefs.state.dismissedWorkloadSuggestions.filter { it.startsWith("$group|") }.map { it.removePrefix("$group|") }.toSet()
            val key = views.first().key
            dev.pipedeck.application.workload.WorkloadSuggest.rank(key.name, stringVars(key), s.kubeContext, found, releases)
                .filter { it.exact && it.id !in linked && it.id !in dismissed && "$group|${it.id}" !in done }
                .take(MAX_AUTO_LINKS_PER_PIPELINE).map { group to it }
        }
        if (todo.isEmpty() || !autoLinking.compareAndSet(false, true)) return
        scope.launch {
            val made = mutableListOf<String>()
            try {
                for ((group, sg) in todo) {
                    val scope = dev.pipedeck.infrastructure.kube.KubeScope.of(sg.context, sg.namespace) ?: continue
                    val b = if (sg.release) {
                        val v = dev.pipedeck.application.workload.ReleaseVerifier.verify(kubeDiscovery.backgroundKubectl(), scope, sg.deployment)
                        if (v !is dev.pipedeck.application.workload.Verification.ReleaseVerified) continue
                        dev.pipedeck.application.workload.WorkloadBinding(
                            id = java.util.UUID.randomUUID().toString(), pipelineGroup = group, job = null,
                            environment = sg.environment ?: sg.namespace, context = sg.context, namespace = sg.namespace, name = v.facts.name,
                            container = null, uid = null, verifiedAt = Instant.now(), kind = dev.pipedeck.application.workload.WorkloadBinding.KIND_RELEASE,
                            provenance = dev.pipedeck.application.workload.WorkloadBinding.PROVENANCE_AUTO,
                        )
                    } else {
                    val v = dev.pipedeck.application.workload.WorkloadVerifier.verify(kubeDiscovery.backgroundKubectl(), scope, sg.deployment)
                    val facts = (v as? dev.pipedeck.application.workload.Verification.Verified)?.facts ?: continue
                    dev.pipedeck.application.workload.WorkloadBinding(
                        id = java.util.UUID.randomUUID().toString(), pipelineGroup = group, job = null,
                        environment = sg.environment ?: sg.namespace, context = sg.context, namespace = sg.namespace, name = facts.name,
                        container = facts.containers.singleOrNull(), uid = facts.uid, verifiedAt = Instant.now(),
                        provenance = dev.pipedeck.application.workload.WorkloadBinding.PROVENANCE_AUTO,
                    )
                    }
                    ApplicationManager.getApplication().invokeAndWait({
                        if (saveWorkloadBinding(b) == null) { prefs.state.autoLinkedWorkloads += "$group|${sg.id}"; made += "${sg.label} (${sg.namespace})" }
                    }, com.intellij.openapi.application.ModalityState.any())
                }
            } finally {
                autoLinking.set(false)
            }
            if (made.isNotEmpty()) {
                thisLogger().info("PipeDeck linked ${made.size} workloads automatically")
                ApplicationManager.getApplication().invokeLater({ PipeDeckNotifier.notifyAutoLinked(project, made) }, project.disposed)
            }
        }
    }

    fun dismissWorkloadSuggestion(key: PipelineKey, id: String) {
        prefs.state.dismissedWorkloadSuggestions += "${PipelinePresentation.pipelineGroupKey(key)}|$id"
        update { it }
        persist()
    }

    /** Asks for a fresh observation of [b]; ignored when Kubernetes is off. */
    fun requestWorkload(b: dev.pipedeck.application.workload.WorkloadBinding, force: Boolean = false) {
        if (kubernetesEnabled) workloads.request(b, force)
    }

    /**
     * Writes project settings soon after a user change (links, favourites, subscriptions) instead of only on a clean
     * IDE exit, so a crash or forced quit does not lose them.
     */
    private fun persist() {
        if (!ApplicationManager.getApplication().isUnitTestMode) com.intellij.ide.SaveAndSyncHandler.getInstance().scheduleProjectSave(project)
    }

    /** Favourites are per pipeline (all its instances); subscriptions are per instance. */
    fun isFavourite(key: PipelineKey) = PipelinePresentation.pipelineGroupKey(key) in prefs.state.favourites
    fun isSubscribed(key: PipelineKey) = key.stableId in prefs.state.subscribed

    fun toggleFavourite(key: PipelineKey) = toggleFavouriteGroup(PipelinePresentation.pipelineGroupKey(key))

    fun toggleFavouriteGroup(groupKey: String) {
        val p = prefs.state
        if (!p.favourites.remove(groupKey)) p.favourites += groupKey
        update { it }
        persist()
    }

    /** Favourites saved per instance (before favourites moved to the pipeline level) become pipeline favourites. */
    private fun migrateFavourites(views: List<PipelineView>) {
        val p = prefs.state
        if (p.favourites.none(::isInstanceId)) return
        val byId = views.associateBy { it.key.stableId }
        val migrated = p.favourites.map { f -> if (isInstanceId(f)) byId[f]?.let { PipelinePresentation.pipelineGroupKey(it.key) } ?: f else f }.distinct()
        if (migrated != p.favourites) p.favourites = migrated.toMutableList()
    }

    private fun isInstanceId(id: String) = id.split('|').getOrNull(3)?.let { it.startsWith("id:") || it.startsWith("name:") } == true

    fun removeFavouriteById(id: String) {
        prefs.state.favourites.remove(id)
        update { it }
        persist()
    }

    fun toggleSubscribed(key: PipelineKey) {
        val p = prefs.state
        if (!p.subscribed.remove(key.stableId)) p.subscribed += key.stableId
        update { it }
        persist()
    }

    /** Favourites whose pipeline is not visible any more; never silently remapped. */
    fun missingFavourites(): List<String> {
        val s = state
        if (s.lastSuccess == null || s.failure != null || s.restored) return emptyList()
        val known = s.pipelines.map { PipelinePresentation.pipelineGroupKey(it.key) }.toSet()
        // Only favourites of the server/team being shown can be "missing"; others belong to another scope.
        val scopes = s.pipelines.map { with(it.key) { "$provider|$serverIdentity|$team|" } }.toSet()
        return prefs.state.favourites.filter { id -> id !in known && scopes.any { id.startsWith(it) } }
    }

    /** Clears the locally kept activity history; the next refresh forms a fresh read baseline. */
    fun clearActivityHistory() {
        notified.clear()
        update { it.copy(inbox = InboxState()) }
    }

    /** Pipelines with at least one unread activity item. */
    fun unreadPipelineIds(): Set<String> = state.inbox.items.values.filter { it.unread }.mapTo(HashSet()) { it.pipeline.stableId }

    fun markPipelinesRead(pipelineIds: Set<String>) {
        val keys = state.inbox.items.values.filter { it.unread && it.pipeline.stableId in pipelineIds }.map { it.eventKey }
        if (keys.isNotEmpty()) markRead(keys, true)
    }

    /** Re-flags the most recent activity of a pipeline as unread. */
    fun markPipelineUnread(pipelineId: String) {
        state.inbox.ordered.firstOrNull { it.pipeline.stableId == pipelineId }?.let { markRead(listOf(it.eventKey), false) }
    }

    fun markRead(keys: Collection<String>, read: Boolean) = update { it.copy(inbox = InboxReducer.markRead(it.inbox, keys, read)) }

    private val stepHints = java.util.concurrent.ConcurrentHashMap<String, StepHint>()

    /** Failed step for a problem build, fetched lazily and cached; null for builds that did not fail. */
    fun stepHint(build: BuildSummary): StepHint? {
        if (!build.status.isProblem) return null
        val id = build.key.stableId
        stepHints[id]?.let { return it }
        if (stepHints.putIfAbsent(id, StepHint.Loading) != null) return stepHints[id]
        scope.launch {
            val hint = try {
                when (val r = provider.steps(build.key)) {
                    is StepsResult.Available -> r.steps.firstNotNullOfOrNull { it.firstFailed() }
                        ?.let { StepHint.Failed(it.displayName) } ?: StepHint.Unavailable("no failed step recorded")
                    is StepsResult.Unsupported -> StepHint.Unavailable(r.reason)
                    is StepsResult.Unavailable -> StepHint.Unavailable(r.reason)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                StepHint.Unavailable("step details could not be read")
            }
            stepHints[id] = hint
            update { it }
        }
        return StepHint.Loading
    }

    /**
     * Fetches one pipeline exactly (e.g. all jobs when its details open) and replaces its row. Inbox/notifications
     * are left to the regular refresh so the two never disagree about what is new.
     */
    fun refreshPipeline(key: PipelineKey) {
        if (isSynthetic) return // synthetic snapshots are always complete
        val gen = generation.get()
        scope.launch {
            val r = try {
                provider.pipeline(key)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            val snap = when (r) {
                is CiResult.Success -> r.data
                is CiResult.Partial -> r.data
                is CiResult.Failure -> return@launch
            }.let { s -> if (s.position != Int.MAX_VALUE) s else s.copy(position = view(key)?.snapshot?.position ?: s.position) }
            if (gen != generation.get()) return@launch
            update { st ->
                st.copy(pipelines = st.pipelines.map { if (it.key.stableId == snap.key.stableId) PipelineView(snap, PipelineSummary.of(snap)) else it })
            }
            notifyRelated()
        }
    }

    fun view(key: PipelineKey): PipelineView? = state.pipelines.firstOrNull { it.key.stableId == key.stableId }

    override fun dispose() {
        unsaved?.let { (key, entry) -> lastKnown.save(key, entry) }
        job.cancel()
        listeners.clear()
    }

    companion object {
        const val MIN_MANUAL_SPACING_MS = 2_000L
        const val SAVE_SPACING_MS = 60_000L
        /** Background health reads per watched link: 3 kubectl gets (Deployment, ReplicaSets, pods) per minute. */
        const val WORKLOAD_WATCH_INTERVAL_MS = 60_000L
        /** A pipeline deployed to many environments still gets at most this many automatic links per pass. */
        const val MAX_AUTO_LINKS_PER_PIPELINE = 6
        private const val FLYRC_CHECK_MS = 3_000L
        private val SIGN_IN = setOf(FailureReason.AUTH_EXPIRED, FailureReason.TARGET_MISSING)
        private val NON_RETRYABLE = setOf(
            FailureReason.AUTH_EXPIRED, FailureReason.UNAUTHORIZED, FailureReason.CLI_MISSING,
            FailureReason.INCOMPATIBLE_CLI, FailureReason.TARGET_MISSING,
        )

        fun getInstance(project: Project): PipeDeckService = project.getService(PipeDeckService::class.java)
    }
}
