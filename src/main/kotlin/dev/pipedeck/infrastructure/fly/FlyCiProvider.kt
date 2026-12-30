package dev.pipedeck.infrastructure.fly

import dev.pipedeck.domain.model.*
import dev.pipedeck.domain.ports.*
import dev.pipedeck.infrastructure.concourse.ApiResult
import dev.pipedeck.infrastructure.concourse.ConcourseApi
import dev.pipedeck.infrastructure.concourse.FlyRc
import dev.pipedeck.infrastructure.concourse.FlyRcTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Concourse through the Fly CLI, read-only.
 *
 * List refresh = `fly pipelines --json` per selected team + one `fly builds --json` for all of them (recent builds; the first load covers
 * [INITIAL_WINDOW], later refreshes one page). Status per job is the newest build seen. Pipelines with recent
 * activity are then inspected with `fly jobs -p REF --json` (at most [ENRICH_PER_REFRESH] per refresh, newest
 * first) so their snapshot is complete. Idle pipelines are inspected once in the background ([IDLE_PER_REFRESH]
 * per refresh) and show "No recent activity" until then rather than a guessed state.
 * Opening a pipeline fetches its jobs exactly. Logs arrive in PD-027.
 */
class FlyCiProvider(
    private val cli: FlyCli,
    private val connection: FlyConnection,
    private val target: () -> String,
    /** Comma-separated teams; empty = the target's own team. */
    private val teams: () -> String,
    private val api: ConcourseApi = ConcourseApi(),
    private val flyRc: () -> Map<String, FlyRcTarget> = { FlyRc.load() },
    private val clock: () -> Instant = Instant::now,
) : CiProvider {
    override val displayName = "Fly CLI"
    override val capabilities = ProviderCapabilities(structuredSteps = false, stepLogAttribution = false, buildCommands = true)

    /** [seenBuildId]: newest feed build when fetched; only newer builds of unknown jobs trigger a re-fetch. */
    private class JobsEntry(val jobs: List<FlyJob>, val pipelineUpdated: Instant?, val seenBuildId: Long, val fetchedAt: Instant)

    private fun entry(p: FlyPipeline, jobs: List<FlyJob>) =
        JobsEntry(jobs, p.lastUpdated, feed.values.filter { it.pipelineId == p.id }.maxOfOrNull { it.id } ?: 0, clock())

    private val lock = Mutex()
    private var scopeKey: String? = null
    @Volatile private var scope: FlyScope? = null
    private var scopeCheckedAt: Instant = Instant.EPOCH
    /** Kept when a failure clears [scope], so "Me" does not come and go. */
    @Volatile override var userName: String? = null
        private set
    private var pipelines: List<FlyPipeline> = emptyList()
    private val feed = java.util.concurrent.ConcurrentHashMap<Long, FlyBuild>()
    private var feedLoadedAt: Instant? = null
    private val jobsCache = java.util.concurrent.ConcurrentHashMap<Long, JobsEntry>()
    /** Latest check builds seen in `fly resources`, so their logs open as finished when they are. */
    private val checkBuilds = java.util.concurrent.ConcurrentHashMap<Long, FlyBuild>()

    override suspend fun pipelines(): CiResult<List<PipelineSnapshot>> = lock.withLock {
        val sc = when (val r = scope()) {
            is FlyCall.Failed -> return r.failure.toResult()
            is FlyCall.Ok -> r.value
        }
        val warnings = mutableListOf<String>()
        val (listed, fed) = coroutineScope {
            val p = sc.teams.map { t -> async { t to cli.call(listOf("-t", sc.target.name, "pipelines", "--json") + sc.teamFlag(t), sc.target.name) { FlyJson.pipelines(it) } } }
            val b = async { refreshFeed(sc) }
            p.awaitAll() to b.await()
        }
        // One team failing (e.g. membership removed) must not hide the others; a session problem stops everything.
        val failedTeams = listed.filter { it.second is FlyCall.Failed }
        failedTeams.map { (it.second as FlyCall.Failed).failure }.firstOrNull { it.reason in SESSION }?.let { return failed(it) }
        if (failedTeams.size == listed.size) return failed((listed.first().second as FlyCall.Failed).failure)
        val previous = pipelines
        pipelines = listed.flatMap { (t, r) ->
            when (r) {
                is FlyCall.Ok -> r.value.items.filterNot { it.archived }
                // Keep the last known pipelines of a team that failed this time.
                is FlyCall.Failed -> previous.filter { it.team == t }
            }
        }
        listed.forEach { (_, r) -> if (r is FlyCall.Ok && r.value.skipped > 0) warnings += "${r.value.skipped} pipeline(s) could not be read." }
        failedTeams.forEach { (t, r) -> warnings += "Team $t could not be read (${(r as FlyCall.Failed).failure.reason.title})." }
        when (fed) {
            is FlyCall.Failed -> if (fed.failure.reason in BLOCKING) return failed(fed.failure)
                else warnings += "Recent builds could not be read (${fed.failure.reason.title}); statuses may be out of date."
            is FlyCall.Ok -> warnings += fed.value
        }
        warnings += enrich(sc)
        val now = clock()
        val byPipeline = feed.values.groupBy { it.pipelineId }
        val server = FlyRefs.server(sc.target.url)
        // `fly pipelines` lists in the team's order (fly order-pipelines / order-instanced-pipelines); keep it.
        val snaps = pipelines.mapIndexed { i, p -> FlySnapshots.pipeline(server, p, byPipeline[p.id].orEmpty(), jobsCache[p.id]?.jobs, now).copy(position = i) }
        if (warnings.isEmpty()) CiResult.Success(snaps, now) else CiResult.Partial(snaps, warnings, now)
    }

    override suspend fun pipeline(key: PipelineKey): CiResult<PipelineSnapshot> = lock.withLock {
        val sc = scope ?: return CiResult.Failure(FailureReason.UNKNOWN, "Not connected yet.")
        val p = pipelines.firstOrNull { it.id.toString() == key.pipelineId }
            ?: return CiResult.Failure(FailureReason.UNKNOWN, "This pipeline is no longer listed.")
        when (val r = fetchJobs(sc, p)) {
            is FlyCall.Failed -> return failed(r.failure)
            is FlyCall.Ok -> jobsCache[p.id] = entry(p, r.value)
        }
        val now = clock()
        CiResult.Success(
            FlySnapshots.pipeline(FlyRefs.server(sc.target.url), p, feed.values.filter { it.pipelineId == p.id }, jobsCache[p.id]?.jobs, now)
                .copy(position = pipelines.indexOf(p)),
            now,
        )
    }

    override suspend fun gitResources(pipeline: PipelineKey): CiResult<List<GitResource>> {
        val names = when (val r = resources(pipeline)) {
            is CiResult.Success -> r.data.filter { it.type == "git" }.map { it.name }.sorted()
            is CiResult.Partial -> r.data.filter { it.type == "git" }.map { it.name }.sorted()
            is CiResult.Failure -> return CiResult.Failure(r.reason, r.message, hint = r.hint)
        }
        // The newest version tells which repository and branch each resource tracks; a failure only loses that hint.
        val resources = coroutineScope {
            names.map { n -> async { (resourceVersions(pipeline, n, 1) as? CiResult.Success)?.data?.firstOrNull().let { GitResource(n, it?.repo, it?.branch) } } }.awaitAll()
        }
        return CiResult.Success(resources, clock())
    }

    override suspend fun resources(pipeline: PipelineKey): CiResult<List<ResourceSnapshot>> {
        val sc = scope ?: return CiResult.Failure(FailureReason.UNKNOWN, "Not connected yet.")
        val args = listOf("-t", sc.target.name, "resources", "-p", FlyRefs.pipeline(pipeline), "--json") + sc.teamFlag(pipeline.team)
        return when (val r = cli.call(args, sc.target.name) { FlyJson.resources(it) }) {
            is FlyCall.Failed -> r.failure.toResult()
            is FlyCall.Ok -> {
                if (checkBuilds.size > 5_000) checkBuilds.clear()
                r.value.items.forEach { fr -> fr.build?.let { checkBuilds[it.id] = it } }
                CiResult.Success(r.value.items.map { FlySnapshots.resource(pipeline, it) }, clock())
            }
        }
    }

    override suspend fun versions(pipeline: PipelineKey, resource: String, limit: Int): CiResult<List<ResourceVersionInfo>> {
        val sc = scope ?: return CiResult.Failure(FailureReason.UNKNOWN, "Not connected yet.")
        val args = listOf("-t", sc.target.name, "resource-versions", "-r", FlyRefs.pipeline(pipeline) + "/" + resource, "-c", limit.toString(), "--json") +
            sc.teamFlag(pipeline.team)
        return when (val r = cli.call(args, sc.target.name) { FlyJson.versions(it) }) {
            is FlyCall.Failed -> r.failure.toResult()
            is FlyCall.Ok -> CiResult.Success(r.value.items, clock())
        }
    }

    override suspend fun resourceVersions(pipeline: PipelineKey, resource: String, limit: Int): CiResult<List<ResourceVersion>> {
        val sc = scope ?: return CiResult.Failure(FailureReason.UNKNOWN, "Not connected yet.")
        val args = listOf("-t", sc.target.name, "resource-versions", "-r", FlyRefs.pipeline(pipeline) + "/" + resource, "-c", limit.toString(), "--json") +
            sc.teamFlag(pipeline.team)
        return when (val r = cli.call(args, sc.target.name) { FlyJson.gitVersions(it) }) {
            is FlyCall.Failed -> r.failure.toResult()
            is FlyCall.Ok -> CiResult.Success(r.value.items, clock())
        }
    }

    private class Types(val byName: Map<String, String>, val at: Instant)
    private val resourceTypes = java.util.concurrent.ConcurrentHashMap<String, Types>()

    /**
     * Through the Concourse API with the target's `fly login` token (decision 86): the build's recorded inputs, then
     * for at most [MAX_COMMIT_INPUTS] Git-like ones the matching version's metadata. The token goes only to the
     * server this target and pipeline belong to.
     */
    override suspend fun buildCommits(build: BuildKey, jobInputs: List<JobInput>, linkedResource: String?): CiResult<List<BuildCommit>> {
        val sc = scope ?: return CiResult.Failure(FailureReason.UNKNOWN, "Not connected yet.")
        val pipeline = build.job.pipeline
        if (build.checkedResource != null || !build.id.all(Char::isDigit)) return CiResult.Success(emptyList(), clock())
        val rc = withContext(Dispatchers.IO) { runCatching { flyRc()[sc.target.name] }.getOrNull() }
            ?: return CiResult.Failure(FailureReason.TARGET_MISSING, "Target ${sc.target.name} is not in ~/.flyrc.")
        val server = FlyRefs.server(sc.target.url)
        if (FlyRefs.server(rc.api) != server || pipeline.serverIdentity != server) {
            return CiResult.Failure(FailureReason.UNKNOWN, "The ~/.flyrc API URL does not match this pipeline's server; the token is not sent.")
        }
        fun <T> fail(r: ApiResult<T>): CiResult.Failure<List<BuildCommit>> = when (r) {
            is ApiResult.Unauthorized -> CiResult.Failure(FailureReason.AUTH_EXPIRED,
                "The Concourse API refused the saved token.", hint = "fly -t ${sc.target.name} login")
            is ApiResult.NotFound -> CiResult.Failure(FailureReason.UNKNOWN, "Concourse no longer has this build.")
            is ApiResult.Failed -> CiResult.Failure(
                if (r.timeout) FailureReason.TIMEOUT else if (r.offline) FailureReason.OFFLINE else FailureReason.UNKNOWN, r.message)
            is ApiResult.Ok -> error("not a failure")
        }
        val inputs = when (val r = withContext(Dispatchers.IO) { api.buildResources(rc, build.id) }) {
            is ApiResult.Ok -> FlyJson.buildInputs(r.value)
            else -> return fail(r)
        }
        if (inputs.none { BuildCommits.sha(it.version) != null }) return CiResult.Success(emptyList(), clock())
        val now = clock()
        val types = resourceTypes[pipeline.stableId]?.takeIf { Duration.between(it.at, now) < TYPES_TTL }?.byName
            ?: when (val r = resources(pipeline)) {
                is CiResult.Success -> r.data.associate { it.name to it.type }.also { resourceTypes[pipeline.stableId] = Types(it, now) }
                else -> null
            }
        val chosen = BuildCommits.candidates(inputs, jobInputs, types, linkedResource).take(MAX_COMMIT_INPUTS)
        val vars = pipeline.instanceVars.takeIf { it.isNotEmpty() }?.let { v ->
            if (v.values.any { it is JsonScalar.Str && it.value.trimStart().let { s -> s.startsWith("{") || s.startsWith("[") } }) null
            else v.toSortedMap().entries.joinToString(",", "{", "}") { (k, x) -> JsonScalar.Str(k).json + ":" + x.json }
        }
        val nestedVars = pipeline.instanceVars.isNotEmpty() && vars == null
        val commits = withContext(Dispatchers.IO) {
            chosen.map { (input, resource) ->
                val meta = if (nestedVars) null else when (val r = api.resourceVersion(rc, pipeline.team, pipeline.name, vars, resource, input.version)) {
                    is ApiResult.Ok -> FlyJson.versionMetadata(r.value, input.version)
                    else -> null
                }
                BuildCommits.commit(input, resource, meta)
            }
        }
        return CiResult.Success(commits, clock())
    }

    override suspend fun builds(job: JobKey, limit: Int): CiResult<List<BuildSummary>> {
        val sc = scope ?: return CiResult.Failure(FailureReason.UNKNOWN, "Not connected yet.")
        val args = listOf("-t", sc.target.name, "builds", "-j", FlyRefs.job(job), "-c", limit.toString(), "--json") +
            sc.teamFlag(job.pipeline.team, "-n")
        return when (val r = cli.call(args, sc.target.name) { FlyJson.builds(it) }) {
            is FlyCall.Failed -> r.failure.toResult()
            is FlyCall.Ok -> {
                val now = clock()
                CiResult.Success(
                    r.value.items.filter { it.jobName == job.name }.sortedByDescending { it.id }.map { FlySnapshots.summary(job, it, now) },
                    now,
                )
            }
        }
    }

    /**
     * One confirmed command on the exact job, build, pipeline or resource, in its team. Fly's `rerun-build`,
     * `pin-resource` and `unpin-resource` have no `--team`, so those are refused for other teams rather than run in
     * the wrong one.
     */
    override suspend fun run(command: CiCommand): CiResult<String> {
        val sc = scope ?: return CiResult.Failure(FailureReason.UNKNOWN, "Not connected yet.")
        val t = sc.target.name
        val team = command.pipeline.team
        fun ownTeamOnly(what: String): CiResult.Failure<String>? = if (sc.teamFlag(team).isEmpty()) null else CiResult.Failure(
            FailureReason.UNKNOWN, "Fly can only $what in target $t's own team (${sc.target.team}); do it for team $team in the browser.",
        )
        val p = FlyRefs.pipeline(command.pipeline)
        val args = when (command) {
            is BuildCommand.Trigger -> listOf("-t", t, "trigger-job", "-j", FlyRefs.job(command.job)) + sc.teamFlag(team)
            is BuildCommand.Rerun -> {
                ownTeamOnly("rerun builds")?.let { return it }
                listOf("-t", t, "rerun-build", "-j", FlyRefs.job(command.job), "-b", command.build.number)
            }
            is BuildCommand.Abort -> listOf("-t", t, "abort-build", "-j", FlyRefs.job(command.job), "-b", command.build.number) + sc.teamFlag(team)
            is PipelineCommand.SetPipelinePaused ->
                listOf("-t", t, if (command.paused) "pause-pipeline" else "unpause-pipeline", "-p", p) + sc.teamFlag(team)
            is PipelineCommand.SetJobPaused ->
                listOf("-t", t, if (command.paused) "pause-job" else "unpause-job", "-j", FlyRefs.job(command.job)) + sc.teamFlag(team)
            is PipelineCommand.CheckResource -> listOf("-t", t, "check-resource", "-r", "$p/${command.resource}") + sc.teamFlag(team)
            is PipelineCommand.Pin -> {
                ownTeamOnly("pin resources")?.let { return it }
                listOf("-t", t, "pin-resource", "-r", "$p/${command.resource}", "-v", "${command.versionKey}:${command.versionValue}")
            }
            is PipelineCommand.Unpin -> {
                ownTeamOnly("unpin resources")?.let { return it }
                listOf("-t", t, "unpin-resource", "-r", "$p/${command.resource}")
            }
        }
        val timeout = if (command is PipelineCommand.CheckResource) java.time.Duration.ofSeconds(120) else java.time.Duration.ofSeconds(60)
        return when (val r = cli.write(args, t, timeout)) {
            is FlyCall.Failed -> r.failure.toResult()
            is FlyCall.Ok -> {
                // pipeline(key) rebuilds from the cached listing, so record the new state instead of waiting for the next poll.
                if (command is PipelineCommand.SetPipelinePaused) lock.withLock {
                    pipelines = pipelines.map { if (it.id.toString() == command.pipeline.pipelineId) it.copy(paused = command.paused) else it }
                }
                CiResult.Success(outcome(command, r.value), clock())
            }
        }
    }

    override suspend fun steps(build: BuildKey): StepsResult =
        StepsResult.Unsupported("Fly does not report structured steps")

    /**
     * The whole log of a build via `fly watch -b ID [--timestamps]` (replayed from the start, then followed while it runs). Mode is
     * Live unless the build is known to be finished; the build's status always comes from the API, not the stream.
     */
    override fun logs(build: BuildKey, timestamps: Boolean): LogStreamInfo {
        val sc = scope ?: return LogStreamInfo(LogMode.HISTORICAL, flowOf(LogEvent.Unavailable("Not connected yet. Refresh the pipeline list first.")))
        val id = build.id.toLongOrNull()
            ?: return LogStreamInfo(LogMode.HISTORICAL, flowOf(LogEvent.Unavailable("Unknown build id.")))
        val known = feed[id] ?: checkBuilds[id] ?: jobsCache.values.asSequence().flatMap { it.jobs }.flatMap { listOfNotNull(it.next, it.finished) }.firstOrNull { it.id == id }
        val finished = known?.let { StatusNormalizer.build(it.status).isCompleted } == true
        val args = listOf("-t", sc.target.name, "watch", "-b", id.toString()) + (if (timestamps) listOf("--timestamps") else emptyList()) +
            sc.teamFlag(build.job.pipeline.team)
        return LogStreamInfo(if (finished) LogMode.HISTORICAL else LogMode.LIVE, FlyLogs.events(cli.stream(args), sc.target.name))
    }

    // ---- internals ------------------------------------------------------------------------------------------

    /** Fly prints `started PIPELINE/JOB #N` for trigger and rerun; abort prints a confirmation line. */
    internal fun outcome(command: CiCommand, output: String): String {
        val started = Regex("""started \S+ #(\S+)""").find(output)?.groupValues?.get(1)
        return when (command) {
            is BuildCommand.Abort -> "Abort requested for #${command.build.number}"
            is BuildCommand -> started?.let { "Started #$it" } ?: "Requested; the new build appears after the next refresh"
            is PipelineCommand.SetPipelinePaused -> if (command.paused) "Pipeline paused" else "Pipeline unpaused"
            is PipelineCommand.SetJobPaused -> if (command.paused) "${command.job.name} paused" else "${command.job.name} unpaused"
            // `check-resource` waits for the check and ends with its status word.
            is PipelineCommand.CheckResource -> output.lines().lastOrNull { it.isNotBlank() }?.trim()
                ?.takeIf { it in setOf("succeeded", "failed", "errored", "aborted") }
                ?.let { "Check of ${command.resource} $it" } ?: "Check of ${command.resource} requested"
            is PipelineCommand.Pin -> "Pinned ${command.resource} to ${command.label}"
            is PipelineCommand.Unpin -> "Unpinned ${command.resource}"
        }
    }

    /** Verified target/team, re-checked periodically and after any failure; caches reset when the scope changes. */
    private suspend fun scope(): FlyCall<FlyScope> {
        val key = "${target()}|${parseTeams(teams())}"
        if (key != scopeKey) {
            scopeKey = key; scope = null; userName = null
            pipelines = emptyList(); feed.clear(); feedLoadedAt = null; jobsCache.clear(); checkBuilds.clear(); resourceTypes.clear()
        }
        val now = clock()
        scope?.takeIf { Duration.between(scopeCheckedAt, now) < SCOPE_RECHECK }?.let { return FlyCall.Ok(it) }
        val r = connection.check(target(), teams())
        if (r is FlyCall.Ok) { scope = r.value; scopeCheckedAt = now; userName = r.value.user.userName.ifBlank { null } }
        return r
    }

    private fun failed(f: FlyFailure): CiResult.Failure<Nothing> {
        scope = null // re-verify the session next time
        return f.toResult()
    }

    private suspend fun fetchBuilds(sc: FlyScope, count: Int, since: Instant?): FlyCall<FlyJson.Parsed<FlyBuild>> {
        // `-n` repeats, so one call covers every selected team.
        val team = if (sc.teams == listOf(sc.target.team)) listOf("--current-team") else sc.teams.flatMap { listOf("-n", it) }
        val window = since?.let { listOf("--since", SINCE.format(it.atZone(ZoneId.systemDefault()))) }.orEmpty()
        return cli.call(listOf("-t", sc.target.name, "builds") + team + listOf("-c", count.toString()) + window + "--json", sc.target.name, timeout = Duration.ofSeconds(60)) {
            FlyJson.builds(it)
        }
    }

    /** Merges the newest builds into [feed]; returns warnings. Catches up with a time window after a gap. */
    private suspend fun refreshFeed(sc: FlyScope): FlyCall<List<String>> {
        val now = clock()
        val warnings = mutableListOf<String>()
        val previousNewest = feed.keys.maxOrNull()
        val first = feedLoadedAt == null
        var r = if (first) fetchBuilds(sc, MAX_WINDOW_BUILDS, now.minus(INITIAL_WINDOW)) else fetchBuilds(sc, PAGE, null)
        var page = (r as? FlyCall.Ok)?.value ?: return r as FlyCall.Failed
        val gap = !first && previousNewest != null && page.items.size >= PAGE && page.items.minOf { it.id } > previousNewest
        if (gap) {
            r = fetchBuilds(sc, MAX_WINDOW_BUILDS, feedLoadedAt!!.minus(Duration.ofMinutes(2)))
            page = (r as? FlyCall.Ok)?.value ?: return r as FlyCall.Failed
        }
        if ((first || gap) && page.items.size >= MAX_WINDOW_BUILDS) {
            warnings += "Only the most recent $MAX_WINDOW_BUILDS builds were loaded; older activity is not shown."
        }
        if (page.skipped > 0) warnings += "${page.skipped} build(s) could not be read."
        // Resource checks have no job: they are not pipeline activity.
        page.items.filter { it.jobName != null }.forEach { feed[it.id] = it }
        prune(now)
        feedLoadedAt = now
        return FlyCall.Ok(warnings)
    }

    private fun prune(now: Instant) {
        val cutoff = now.minus(INITIAL_WINDOW).minus(Duration.ofDays(1))
        feed.values.removeIf { b -> (b.end ?: b.start)?.isBefore(cutoff) == true }
        if (feed.size > MAX_FEED) feed.keys.sorted().take(feed.size - MAX_FEED).forEach { feed.remove(it) }
    }

    private suspend fun fetchJobs(sc: FlyScope, p: FlyPipeline): FlyCall<List<FlyJob>> =
        when (val r = cli.call(listOf("-t", sc.target.name, "jobs", "-p", FlyRefs.pipeline(p.name, p.instanceVars), "--json") + sc.teamFlag(p.team), sc.target.name) { FlyJson.jobs(it) }) {
            is FlyCall.Failed -> r
            is FlyCall.Ok -> FlyCall.Ok(r.value.items)
        }

    @Volatile private var priority: Set<String> = emptySet()

    override fun prioritise(pipelineGroups: Set<String>) { priority = pipelineGroups }

    /** Inspects recently active pipelines whose job list is unknown or may have changed. Returns warnings. */
    private suspend fun enrich(sc: FlyScope): List<String> {
        val activity = feed.values.groupBy { it.pipelineId }
        val stale = pipelines.filter { p ->
            val builds = activity[p.id] ?: return@filter false
            val cached = jobsCache[p.id] ?: return@filter true
            cached.pipelineUpdated != p.lastUpdated || builds.any { b -> b.id > cached.seenBuildId && cached.jobs.none { it.name == b.jobName } }
        }.sortedByDescending { p -> activity[p.id]!!.maxOf { it.id } }
        // Pipelines without recent builds: their last status is loaded once in the background (and again only when
        // the pipeline changes), lower priority than active ones and without a "partial" banner.
        val idle = pipelines.filter { p ->
            p.id !in activity && jobsCache[p.id].let { it == null || it.pipelineUpdated != p.lastUpdated }
        }.sortedByDescending { it.lastUpdated }
        // Pipelines with a build in progress: paused flags, inputs and next builds change while nothing about the
        // pipeline itself does, so their cached job list is read again at most every [BUSY_JOBS_TTL], after the above.
        val now = clock()
        val busy = pipelines.filter { p ->
            val cached = jobsCache[p.id] ?: return@filter false
            p !in stale && activity[p.id].orEmpty().any { StatusNormalizer.build(it.status).isActive } &&
                Duration.between(cached.fetchedAt, now) >= BUSY_JOBS_TTL
        }.sortedBy { jobsCache[it.id]!!.fetchedAt }
        val server = FlyRefs.server(sc.target.url)
        val wanted = priority
        val first = pick(stale, idle, ENRICH_PER_REFRESH, IDLE_PER_REFRESH) { p ->
            FlySnapshots.key(server, p).let { "${it.provider}|${it.serverIdentity}|${it.team}|${it.name}" } in wanted
        }
        val batch = first + busy.take(maxOf(0, minOf(BUSY_PER_REFRESH, ENRICH_PER_REFRESH - first.size)))
        val results = coroutineScope { batch.map { p -> async { p to fetchJobs(sc, p) } }.awaitAll() }
        var failures = 0
        for ((p, r) in results) when (r) {
            is FlyCall.Ok -> jobsCache[p.id] = entry(p, r.value)
            is FlyCall.Failed -> failures++
        }
        jobsCache.keys.retainAll(pipelines.mapTo(HashSet()) { it.id })
        return buildList {
            if (failures > 0) add("Job details of $failures pipeline(s) could not be read.")
            val waiting = stale.count { it !in first }
            if (waiting > 0) add("Loading job details: $waiting more pipeline(s) on the next refresh.")
        }
    }

    companion object {
        /**
         * Which pipelines get their job list read this refresh: prioritised ones (favourites) first, whether active or
         * idle, then the most recently active, then up to [idleLimit] idle ones, [limit] in total.
         */
        internal fun <P> pick(stale: List<P>, idle: List<P>, limit: Int, idleLimit: Int, isPriority: (P) -> Boolean): List<P> {
            val first = (stale.filter(isPriority) + idle.filter(isPriority)).take(limit)
            val active = first + stale.filterNot(isPriority).take(limit - first.size)
            return active + idle.filterNot(isPriority).take(maxOf(0, minOf(idleLimit, limit - active.size)))
        }

        const val MAX_COMMIT_INPUTS = 3
        val TYPES_TTL: Duration = Duration.ofMinutes(10)
        val INITIAL_WINDOW: Duration = Duration.ofDays(7)
        const val MAX_WINDOW_BUILDS = 5000
        const val PAGE = 300
        const val MAX_FEED = 20_000
        const val ENRICH_PER_REFRESH = 24
        const val IDLE_PER_REFRESH = 12
        const val BUSY_PER_REFRESH = 8
        val BUSY_JOBS_TTL: Duration = Duration.ofSeconds(60)
        val SCOPE_RECHECK: Duration = Duration.ofMinutes(10)
        private val SINCE: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val SESSION = setOf(FailureReason.AUTH_EXPIRED, FailureReason.TARGET_MISSING, FailureReason.CLI_MISSING)
        private val BLOCKING = setOf(FailureReason.AUTH_EXPIRED, FailureReason.UNAUTHORIZED, FailureReason.TARGET_MISSING, FailureReason.CLI_MISSING)
    }
}

fun <T> FlyFailure.toResult(): CiResult.Failure<T> = CiResult.Failure(reason, message, hint = hint)
