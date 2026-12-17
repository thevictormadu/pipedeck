package dev.pipedeck.application.correlation

import dev.pipedeck.application.presentation.PipelinePresentation
import dev.pipedeck.domain.model.BuildSummary
import dev.pipedeck.domain.model.CiResult
import dev.pipedeck.domain.model.PipelineKey
import dev.pipedeck.domain.model.PipelineSnapshot
import dev.pipedeck.domain.model.ResourceVersion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant

enum class TargetState { WAITING, DETECTED, OTHER_BRANCH, UNAVAILABLE }

/**
 * One pipeline instance's Git resource followed for a pushed commit. Detection is an exact fact ("Concourse has
 * version X of resource R"). [detectedAfter]..[supersededAfter] is the window in which new builds may have used the
 * commit; [detectedAfter] is null when Concourse already had it at the first check (window start unknown).
 */
data class TrackTarget(
    val pipeline: PipelineKey,
    val resource: String,
    val state: TargetState = TargetState.WAITING,
    val detectedAt: Instant? = null,
    val detectedAfter: Instant? = null,
    val supersededAfter: Instant? = null,
    val note: String? = null,
)

enum class TrackPhase { WAITING, DETECTED, TIMED_OUT, CANCELLED, NOT_FOLLOWED }

data class CommitTrack(
    val id: Long,
    val rootPath: String,
    val rootName: String,
    val revision: String,
    val upstream: String,
    val pushedAt: Instant,
    val deadline: Instant,
    val targets: List<TrackTarget>,
    val phase: TrackPhase = TrackPhase.WAITING,
    /** Linked pipelines of this root without a Git resource chosen, so they cannot be followed. */
    val unbound: List<String> = emptyList(),
) {
    val short: String get() = revision.take(8)
    val branch: String get() = upstream.substringAfter('/')
    val active: Boolean get() = phase == TrackPhase.WAITING || (phase == TrackPhase.DETECTED && targets.any { it.state == TargetState.DETECTED && it.supersededAfter == null })
}

enum class Confidence {
    /** The provider reported this build's input revision equals the commit. Fly does not (decision 49). */
    EXACT,
    /** The build started while the commit was the newest version Concourse had detected: possibly related. */
    CANDIDATE,
}

object CommitTargets {
    /**
     * Pipeline instances to follow for a push of [branch] in [rootPath]: linked pipelines with a Git resource, bound
     * to that root (or unbound in a single-root project). PR instances and instances building another branch are
     * skipped. At most [perPipeline] instances per pipeline and [max] overall.
     */
    fun select(
        rootPath: String, singleRoot: Boolean, branch: String,
        bindings: Map<String, PipelineBinding>, instances: Map<String, List<PipelineKey>>,
        perPipeline: Int = 4, max: Int = 12,
    ): Pair<List<TrackTarget>, List<String>> {
        val forRoot = bindings.filter { (_, b) -> b.rootPath == rootPath || (b.rootPath.isBlank() && singleRoot) }
        // In a multi-root project a linked pipeline without a Git root cannot be followed: say so rather than guess.
        val noRoot = if (singleRoot) emptyMap() else bindings.filter { it.value.rootPath.isBlank() }
        val unbound = (forRoot.filter { it.value.resource.isBlank() } + noRoot).keys.map { it.substringAfterLast('|') }.distinct().sorted()
        val targets = forRoot.filter { it.value.resource.isNotBlank() }.toSortedMap().flatMap { (k, b) ->
            instances[k].orEmpty().filter { p ->
                p.instanceVars.keys.none(PipelinePresentation::isPrKey) &&
                    p.instanceVars.entries.none { (vk, v) -> PipelinePresentation.isBranchKey(vk) && v.display != branch }
            }.take(perPipeline).map { TrackTarget(it, b.resource) }
        }.take(max)
        return targets to unbound
    }
}

object BuildMatcher {
    /**
     * How [build] of [pipeline] relates to [track]: EXACT only when the provider reports the build's revision and it
     * equals the commit; CANDIDATE when the build started inside a detection window; null otherwise (unrelated or
     * unknown). A reported different revision is never a candidate.
     */
    fun classify(pipeline: PipelineKey, build: BuildSummary, track: CommitTrack): Confidence? {
        build.revision?.let { return if (it == track.revision) Confidence.EXACT else null }
        val t = track.targets.firstOrNull { it.pipeline.stableId == pipeline.stableId && it.state == TargetState.DETECTED } ?: return null
        val start = build.startedAt ?: return null
        val from = t.detectedAfter ?: return null
        return if (!start.isBefore(from) && (t.supersededAfter == null || start.isBefore(t.supersededAfter))) Confidence.CANDIDATE else null
    }
}

/** A build of a followed pipeline that relates to a pushed commit, with how sure we are. */
data class RelatedBuild(val pipeline: PipelineKey, val build: BuildSummary, val confidence: Confidence, val track: CommitTrack)

object RelatedBuilds {
    /**
     * Builds of followed pipelines that relate to [tracks]: per track and job, its latest build if related, otherwise
     * its last completed one. A build is attributed to the newest track it relates to (windows of one resource do not
     * overlap, so this only matters for different roots). Exact before candidate, then newest first.
     */
    fun find(tracks: List<CommitTrack>, snapshots: List<PipelineSnapshot>): List<RelatedBuild> {
        val byId = snapshots.associateBy { it.key.stableId }
        val seen = HashSet<String>()
        val out = mutableListOf<RelatedBuild>()
        for (track in tracks.asReversed()) {
            for (target in track.targets.filter { it.state == TargetState.DETECTED }.distinctBy { it.pipeline.stableId }) {
                val snap = byId[target.pipeline.stableId] ?: continue
                snap.jobs.forEach { job ->
                    listOfNotNull(job.latest, job.lastCompleted).distinctBy { it.key.stableId }.firstNotNullOfOrNull { b ->
                        BuildMatcher.classify(snap.key, b, track)?.let { RelatedBuild(snap.key, b, it, track) }
                    }?.takeIf { seen.add(it.build.key.stableId) }?.let(out::add)
                }
            }
        }
        return out.sortedWith(compareBy<RelatedBuild> { it.confidence }.thenByDescending { it.build.startedAt })
    }
}

/**
 * Follows pushed commits until Concourse detects them, with bounded waiting ([timeout]) and cancellation. Polls
 * read-only `resource-versions` every [poll]; keeps polling detected targets until the deadline to notice newer
 * versions (which close the candidate window). Never reports a failure because no build appeared.
 */
class CommitTracker(
    private val scope: CoroutineScope,
    private val versions: suspend (PipelineKey, String) -> CiResult<List<ResourceVersion>>,
    private val onChange: () -> Unit,
    private val paused: () -> Boolean = { false },
    /** Called after each poll with the pipelines whose builds may now relate to a commit (narrow refresh). */
    private val onDetected: (List<PipelineKey>) -> Unit = {},
    private val clock: () -> Instant = Instant::now,
    private val poll: Duration = Duration.ofSeconds(20),
    val timeout: Duration = Duration.ofMinutes(10),
) {
    @Volatile var tracks: List<CommitTrack> = emptyList(); private set
    private val jobs = HashMap<Long, Job>()
    private var nextId = 1L

    /**
     * Starts following [revision]. An older push of the same root is replaced unless Concourse already detected it:
     * then it is kept so its builds stay related, and its window closes when the newer version is detected.
     */
    @Synchronized fun start(rootPath: String, rootName: String, revision: String, upstream: String, targets: List<TrackTarget>, unbound: List<String>): CommitTrack {
        val replaced = tracks.filter { it.rootPath == rootPath && it.targets.none { t -> t.state == TargetState.DETECTED } }
        replaced.forEach { jobs.remove(it.id)?.cancel() }
        val now = clock()
        val t = CommitTrack(nextId++, rootPath, rootName, revision, upstream, now, now.plus(timeout), targets,
            if (targets.isEmpty()) TrackPhase.NOT_FOLLOWED else TrackPhase.WAITING, unbound)
        tracks = (tracks - replaced.toSet() + t).takeLast(MAX_TRACKS)
        jobs.keys.filter { id -> tracks.none { it.id == id } }.forEach { jobs.remove(it)?.cancel() }
        if (targets.isNotEmpty()) jobs[t.id] = scope.launch { run(t.id) }
        onChange()
        return t
    }

    @Synchronized fun cancel(id: Long) {
        jobs.remove(id)?.cancel()
        edit(id) { if (it.phase == TrackPhase.WAITING) it.copy(phase = TrackPhase.CANCELLED) else it }
    }

    @Synchronized fun dismiss(id: Long) {
        jobs.remove(id)?.cancel()
        tracks = tracks.filter { it.id != id }
        onChange()
    }

    @Synchronized fun reset() {
        jobs.values.forEach { it.cancel() }; jobs.clear(); tracks = emptyList(); onChange()
    }

    private fun edit(id: Long, f: (CommitTrack) -> CommitTrack) {
        synchronized(this) { tracks = tracks.map { if (it.id == id) f(it) else it } }
        onChange()
    }

    private fun current(id: Long) = tracks.firstOrNull { it.id == id }

    private suspend fun run(id: Long) {
        var previous: Instant? = null
        try {
            while (true) {
                val t = current(id) ?: return
                if (!clock().isBefore(t.deadline)) break
                if (!paused()) {
                    val polled = scopeAsync(t)
                    val now = clock()
                    edit(id) { tr -> update(tr, polled, previous, now) }
                    previous = now
                    current(id)?.targets?.filter { it.state == TargetState.DETECTED }?.map { it.pipeline }
                        ?.takeIf { it.isNotEmpty() }?.let(onDetected)
                    if (current(id)?.active != true) break
                }
                delay(poll.toMillis())
            }
            edit(id) { tr ->
                if (tr.phase == TrackPhase.WAITING) tr.copy(phase = TrackPhase.TIMED_OUT) else tr
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            synchronized(this) { jobs.remove(id) }
        }
    }

    private suspend fun scopeAsync(t: CommitTrack): Map<Int, CiResult<List<ResourceVersion>>?> = kotlinx.coroutines.coroutineScope {
        t.targets.mapIndexedNotNull { i, target ->
            val needed = target.state == TargetState.WAITING || (target.state == TargetState.DETECTED && target.supersededAfter == null)
            if (!needed) null else i to async {
                try { versions(target.pipeline, target.resource) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            }
        }.map { (i, d) -> i to d }.let { pairs -> pairs.map { it.first }.zip(pairs.map { it.second }.awaitAll()).toMap() }
    }

    companion object {
        const val MAX_TRACKS = 5
        const val VERSION_WINDOW = 10

        /** Pure state transition for one poll; [previous] is the time of the last poll (null on the first). */
        fun update(t: CommitTrack, polled: Map<Int, CiResult<List<ResourceVersion>>?>, previous: Instant?, now: Instant): CommitTrack {
            val targets = t.targets.mapIndexed { i, target ->
                val r = polled[i] ?: return@mapIndexed target
                val list = when (r) {
                    is CiResult.Success -> r.data
                    is CiResult.Partial -> r.data
                    is CiResult.Failure -> return@mapIndexed if (target.state == TargetState.WAITING) target.copy(note = r.message) else target
                }
                val idx = list.indexOfFirst { it.revision == t.revision }
                when (target.state) {
                    TargetState.WAITING -> {
                        val newestBranch = list.firstOrNull()?.branch
                        when {
                            idx >= 0 -> target.copy(
                                state = TargetState.DETECTED, detectedAt = now, detectedAfter = previous, note = null,
                                // Already behind a newer version: the window is closed before it opened.
                                supersededAfter = if (idx > 0) previous ?: now else null,
                            )
                            previous == null && newestBranch != null && newestBranch != t.branch ->
                                target.copy(state = TargetState.OTHER_BRANCH, note = "tracks $newestBranch")
                            else -> target.copy(note = null)
                        }
                    }
                    TargetState.DETECTED -> if (target.supersededAfter == null && idx != 0) target.copy(supersededAfter = previous ?: now) else target
                    else -> target
                }
            }
            val phase = when {
                t.phase != TrackPhase.WAITING -> t.phase
                targets.none { it.state == TargetState.WAITING } && targets.any { it.state == TargetState.DETECTED } -> TrackPhase.DETECTED
                targets.none { it.state == TargetState.WAITING } -> TrackPhase.NOT_FOLLOWED
                else -> TrackPhase.WAITING
            }
            return t.copy(targets = targets, phase = phase)
        }
    }
}
